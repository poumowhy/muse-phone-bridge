import crypto from 'node:crypto';
import type { IncomingMessage } from 'node:http';
import type { Duplex } from 'node:stream';
import { WebSocket, WebSocketServer, type RawData } from 'ws';
import {
  DeviceStateEventSchema,
  RpcResponseSchema,
  type BridgeErrorCode,
  type DeviceInfo,
  type RpcRequest,
} from './protocol.js';
import { extractBearerOrHeaderToken, timingSafeTokenEqual } from './auth.js';

const DEFAULT_HEARTBEAT_INTERVAL_MS = 25_000;
const DEFAULT_HEARTBEAT_TIMEOUT_MS = 60_000;
const DEFAULT_RPC_TIMEOUT_MS = 15_000;

/**
 * Typed error raised for gateway-level and phone-reported RPC failures.
 */
export class BridgeRpcError extends Error {
  readonly code: BridgeErrorCode;

  constructor(code: BridgeErrorCode, message: string) {
    super(message);
    this.name = 'BridgeRpcError';
    this.code = code;
    Object.setPrototypeOf(this, new.target.prototype);
  }
}

export interface DeviceHubOptions {
  deviceAuthToken: string;
  heartbeatIntervalMs?: number;
  heartbeatTimeoutMs?: number;
}

export interface CallDeviceOptions {
  timeoutMs?: number;
  serialize?: boolean;
}

interface PendingRpc {
  resolve: (value: unknown) => void;
  reject: (reason: unknown) => void;
  timer: ReturnType<typeof setTimeout>;
}

interface DeviceConnection {
  ws: WebSocket;
  info: DeviceInfo;
  lastPongAt: number;
  pending: Map<string, PendingRpc>;
}

function getHeaderValue(
  headers: IncomingMessage['headers'],
  name: string,
): string | undefined {
  const lower = name.toLowerCase();
  for (const [key, value] of Object.entries(headers)) {
    if (key.toLowerCase() !== lower || value === undefined) {
      continue;
    }
    const raw = Array.isArray(value) ? value[0] : value;
    const trimmed = raw?.trim();
    if (trimmed) {
      return trimmed;
    }
  }
  return undefined;
}

function rawDataToUtf8(data: RawData): string {
  if (Buffer.isBuffer(data)) {
    return data.toString('utf8');
  }
  if (Array.isArray(data)) {
    return Buffer.concat(data).toString('utf8');
  }
  return Buffer.from(data).toString('utf8');
}

function rejectUpgrade(
  socket: Duplex,
  statusCode: number,
  statusText: string,
  body: string,
): void {
  socket.on('error', () => {});
  const response =
    `HTTP/1.1 ${statusCode} ${statusText}\r\n` +
    `Connection: close\r\n` +
    `Content-Type: text/plain; charset=utf-8\r\n` +
    `Content-Length: ${Buffer.byteLength(body, 'utf8')}\r\n` +
    `\r\n` +
    body;
  if (!socket.destroyed && socket.writable) {
    socket.end(response);
  } else {
    socket.destroy();
  }
}

/**
 * Manages authenticated Android device WebSocket connections, heartbeats,
 * device metadata, pending RPC tracking, and per-device FIFO execution mutexes.
 */
export class DeviceHub {
  private readonly deviceAuthToken: string;
  private readonly heartbeatIntervalMs: number;
  private readonly heartbeatTimeoutMs: number;
  private readonly wss: WebSocketServer;
  private readonly connections = new Map<string, DeviceConnection>();
  private readonly mutexChains = new Map<string, Promise<void>>();
  private readonly heartbeatTimer: ReturnType<typeof setInterval>;
  private closed = false;
  private closePromise: Promise<void> | undefined;

  constructor(options: DeviceHubOptions) {
    this.deviceAuthToken = options.deviceAuthToken;
    this.heartbeatIntervalMs = options.heartbeatIntervalMs ?? DEFAULT_HEARTBEAT_INTERVAL_MS;
    this.heartbeatTimeoutMs = options.heartbeatTimeoutMs ?? DEFAULT_HEARTBEAT_TIMEOUT_MS;

    if (!Number.isFinite(this.heartbeatIntervalMs) || this.heartbeatIntervalMs <= 0) {
      throw new Error('heartbeatIntervalMs must be a positive number');
    }
    if (!Number.isFinite(this.heartbeatTimeoutMs) || this.heartbeatTimeoutMs <= 0) {
      throw new Error('heartbeatTimeoutMs must be a positive number');
    }

    this.wss = new WebSocketServer({ noServer: true });
    this.heartbeatTimer = setInterval(() => this.runHeartbeat(), this.heartbeatIntervalMs);
    this.heartbeatTimer.unref?.();
  }

  /**
   * Authenticates an incoming HTTP upgrade request and registers the device WebSocket.
   */
  handleUpgrade(req: IncomingMessage, socket: Duplex, head: Buffer): void {
    if (this.closed) {
      rejectUpgrade(socket, 503, 'Service Unavailable', 'Gateway shutting down');
      return;
    }

    const providedToken = extractBearerOrHeaderToken(req.headers);
    if (!timingSafeTokenEqual(providedToken, this.deviceAuthToken)) {
      rejectUpgrade(socket, 401, 'Unauthorized', 'Unauthorized');
      return;
    }

    const deviceId = getHeaderValue(req.headers, 'x-device-id');
    if (!deviceId) {
      rejectUpgrade(socket, 400, 'Bad Request', 'Missing X-Device-Id header');
      return;
    }

    const deviceName = getHeaderValue(req.headers, 'x-device-name');

    this.wss.handleUpgrade(req, socket, head, (ws) => {
      this.registerConnection(ws, deviceId, deviceName);
    });
  }

  /**
   * Returns shallow copies of metadata for all currently connected devices.
   */
  listDevices(): DeviceInfo[] {
    return Array.from(this.connections.values(), (conn) => ({ ...conn.info }));
  }

  /**
   * Resolves an explicit or implicit single-device target ID.
   */
  resolveDeviceId(explicitDeviceId?: string): string {
    const requested = explicitDeviceId?.trim();
    if (requested) {
      if (!this.connections.has(requested)) {
        throw new BridgeRpcError('DEVICE_OFFLINE', `Device "${requested}" is not connected`);
      }
      return requested;
    }

    if (this.connections.size === 0) {
      throw new BridgeRpcError('DEVICE_OFFLINE', 'No Android devices are currently connected');
    }
    if (this.connections.size === 1) {
      const [onlyDeviceId] = this.connections.keys();
      return onlyDeviceId;
    }

    const connectedIds = Array.from(this.connections.keys()).join(', ');
    throw new BridgeRpcError(
      'INVALID_PARAMS',
      `Multiple devices connected (${connectedIds}); please specify deviceId`,
    );
  }

  /**
   * Sends a JSON-RPC request to a connected device, serialized per device by default.
   */
  async callDevice<T = unknown>(
    deviceId: string | undefined,
    method: string,
    params: Record<string, unknown>,
    options?: CallDeviceOptions,
  ): Promise<T> {
    const resolvedId = this.resolveDeviceId(deviceId);
    const timeoutMs = options?.timeoutMs ?? DEFAULT_RPC_TIMEOUT_MS;
    if (!Number.isFinite(timeoutMs) || timeoutMs <= 0) {
      throw new BridgeRpcError('INVALID_PARAMS', 'timeoutMs must be a positive number');
    }
    const effectiveTimeoutMs = Math.max(1, Math.trunc(timeoutMs));
    const serialize = options?.serialize !== false;

    const execute = () => this.sendRpc<T>(resolvedId, method, params, effectiveTimeoutMs);
    if (!serialize) {
      return execute();
    }
    return this.withDeviceLock(resolvedId, execute);
  }

  /**
   * Stops heartbeat checks, terminates active device sockets, and rejects pending RPCs.
   */
  async close(): Promise<void> {
    if (this.closePromise) {
      return this.closePromise;
    }

    this.closed = true;
    clearInterval(this.heartbeatTimer);

    const shutdownError = new BridgeRpcError('DEVICE_OFFLINE', 'Gateway is shutting down');
    for (const conn of [...this.connections.values()]) {
      this.disconnectConnection(conn, shutdownError, true);
    }

    this.closePromise = new Promise<void>((resolve) => {
      this.wss.close(() => resolve());
    });
    return this.closePromise;
  }

  private registerConnection(ws: WebSocket, deviceId: string, deviceName?: string): void {
    if (this.closed) {
      ws.terminate();
      return;
    }

    const now = Date.now();
    const conn: DeviceConnection = {
      ws,
      info: {
        deviceId,
        model: deviceName ?? deviceId,
        androidVersion: 'unknown',
        screenWidth: 0,
        screenHeight: 0,
        accessibilityEnabled: false,
        lockedByUser: false,
        lastSeen: new Date(now).toISOString(),
      },
      lastPongAt: now,
      pending: new Map(),
    };

    const previous = this.connections.get(deviceId);
    // Register the new session before closing the old one so the old close event cannot evict it.
    this.connections.set(deviceId, conn);
    if (previous) {
      this.disconnectConnection(
        previous,
        new BridgeRpcError(
          'DEVICE_OFFLINE',
          `Device "${deviceId}" reconnected; previous session superseded`,
        ),
        false,
      );
    }

    ws.on('pong', () => {
      conn.lastPongAt = Date.now();
      conn.info.lastSeen = new Date().toISOString();
    });

    ws.on('message', (data, isBinary) => {
      this.handleMessage(conn, data, isBinary);
    });

    ws.on('close', () => {
      this.disconnectConnection(
        conn,
        new BridgeRpcError('DEVICE_OFFLINE', `Device "${deviceId}" disconnected`),
        false,
      );
    });

    ws.on('error', () => {
      this.disconnectConnection(
        conn,
        new BridgeRpcError('DEVICE_OFFLINE', `Device "${deviceId}" socket error`),
        false,
      );
    });
  }

  private handleMessage(conn: DeviceConnection, data: RawData, isBinary: boolean): void {
    const nowIso = new Date().toISOString();
    conn.info.lastSeen = nowIso;

    if (isBinary) {
      return;
    }

    let parsed: unknown;
    try {
      parsed = JSON.parse(rawDataToUtf8(data));
    } catch {
      return;
    }

    const stateEvent = DeviceStateEventSchema.safeParse(parsed);
    if (stateEvent.success) {
      const { payload } = stateEvent.data;
      conn.info = {
        deviceId: conn.info.deviceId,
        model: payload.model,
        androidVersion: payload.androidVersion,
        screenWidth: payload.screenWidth,
        screenHeight: payload.screenHeight,
        accessibilityEnabled: payload.accessibilityEnabled,
        lockedByUser: payload.lockedByUser,
        lastSeen: payload.lastSeen || nowIso,
      };
      return;
    }

    const rpcResponse = RpcResponseSchema.safeParse(parsed);
    if (!rpcResponse.success) {
      return;
    }

    const response = rpcResponse.data;
    const pending = conn.pending.get(response.id);
    if (!pending) {
      return;
    }

    conn.pending.delete(response.id);
    clearTimeout(pending.timer);

    if (response.ok) {
      pending.resolve(response.result);
    } else {
      pending.reject(new BridgeRpcError(response.error.code, response.error.message));
    }
  }

  private sendRpc<T>(
    deviceId: string,
    method: string,
    params: Record<string, unknown>,
    timeoutMs: number,
  ): Promise<T> {
    const conn = this.connections.get(deviceId);
    if (!conn || conn.ws.readyState !== WebSocket.OPEN) {
      return Promise.reject(
        new BridgeRpcError('DEVICE_OFFLINE', `Device "${deviceId}" is not connected`),
      );
    }

    const request: RpcRequest = {
      id: crypto.randomUUID(),
      method,
      params,
      timeoutMs,
    };

    let serialized: string;
    try {
      serialized = JSON.stringify(request);
    } catch (err) {
      const message = err instanceof Error ? err.message : 'Failed to serialize RPC request';
      return Promise.reject(new BridgeRpcError('INVALID_PARAMS', message));
    }

    return new Promise<T>((resolve, reject) => {
      const timer = setTimeout(() => {
        const pending = conn.pending.get(request.id);
        if (!pending) {
          return;
        }
        conn.pending.delete(request.id);
        pending.reject(
          new BridgeRpcError(
            'TIMEOUT',
            `RPC "${method}" to device "${deviceId}" timed out after ${timeoutMs}ms`,
          ),
        );
      }, timeoutMs);

      conn.pending.set(request.id, {
        resolve: resolve as (value: unknown) => void,
        reject,
        timer,
      });

      try {
        conn.ws.send(serialized, (err) => {
          if (!err) {
            return;
          }
          const pending = conn.pending.get(request.id);
          if (!pending) {
            return;
          }
          conn.pending.delete(request.id);
          clearTimeout(pending.timer);
          pending.reject(
            new BridgeRpcError(
              'DEVICE_OFFLINE',
              `Failed to send RPC "${method}" to device "${deviceId}": ${err.message}`,
            ),
          );
        });
      } catch (err) {
        const pending = conn.pending.get(request.id);
        if (pending) {
          conn.pending.delete(request.id);
          clearTimeout(pending.timer);
          const message = err instanceof Error ? err.message : 'Socket send failed';
          pending.reject(
            new BridgeRpcError(
              'DEVICE_OFFLINE',
              `Failed to send RPC "${method}" to device "${deviceId}": ${message}`,
            ),
          );
        }
      }
    });
  }

  private async withDeviceLock<T>(deviceId: string, fn: () => Promise<T>): Promise<T> {
    const previous = this.mutexChains.get(deviceId) ?? Promise.resolve();
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    const tail = previous.then(() => gate);
    this.mutexChains.set(deviceId, tail);

    await previous;
    try {
      return await fn();
    } finally {
      release();
      if (this.mutexChains.get(deviceId) === tail) {
        this.mutexChains.delete(deviceId);
      }
    }
  }

  private runHeartbeat(): void {
    const now = Date.now();
    for (const conn of [...this.connections.values()]) {
      if (now - conn.lastPongAt >= this.heartbeatTimeoutMs) {
        this.disconnectConnection(
          conn,
          new BridgeRpcError(
            'DEVICE_OFFLINE',
            `Device "${conn.info.deviceId}" missed heartbeat pong for ${this.heartbeatTimeoutMs}ms`,
          ),
          true,
        );
        continue;
      }

      if (conn.ws.readyState === WebSocket.OPEN) {
        try {
          conn.ws.ping();
        } catch {
          this.disconnectConnection(
            conn,
            new BridgeRpcError('DEVICE_OFFLINE', `Device "${conn.info.deviceId}" ping failed`),
            true,
          );
        }
      }
    }
  }

  private disconnectConnection(
    conn: DeviceConnection,
    error: BridgeRpcError,
    terminate: boolean,
  ): void {
    if (this.connections.get(conn.info.deviceId) === conn) {
      this.connections.delete(conn.info.deviceId);
    }

    if (conn.pending.size > 0) {
      const pendingEntries = Array.from(conn.pending.values());
      conn.pending.clear();
      for (const entry of pendingEntries) {
        clearTimeout(entry.timer);
        entry.reject(error);
      }
    }

    if (terminate) {
      if (conn.ws.readyState !== WebSocket.CLOSED) {
        conn.ws.terminate();
      }
      return;
    }

    if (conn.ws.readyState === WebSocket.OPEN || conn.ws.readyState === WebSocket.CONNECTING) {
      conn.ws.close(1000, 'Session closed');
    }
  }
}
