import crypto from 'node:crypto';
import express from 'express';
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { StreamableHTTPServerTransport } from '@modelcontextprotocol/sdk/server/streamableHttp.js';
import { isInitializeRequest, type CallToolResult } from '@modelcontextprotocol/sdk/types.js';
import { BridgeRpcError, type DeviceHub } from './deviceHub.js';
import {
  DeviceTargetInputSchema,
  InputTextInputSchema,
  LaunchAppInputSchema,
  ListAppsInputSchema,
  ListDevicesInputSchema,
  PressKeyInputSchema,
  ScreenshotInputSchema,
  StartWorkflowInputSchema,
  SwipeInputSchema,
  TapElementInputSchema,
  TapInputSchema,
  UiTreeInputSchema,
  WorkflowStatusInputSchema,
} from './protocol.js';

export const DEFAULT_SESSION_TTL_MS = 30 * 60 * 1000;
const MAX_SCREENSHOT_BASE64_BYTES = 240 * 1024;
const LATEST_SCREENSHOT_URI = 'musebridge://screenshots/latest';

export interface CachedScreenshot {
  mimeType: string;
  data: string;
  updatedAt: string;
}

export interface McpHttpRouterOptions {
  hub: DeviceHub;
  stateless: boolean;
  sessionTtlMs?: number;
  latestScreenshots?: Map<string, CachedScreenshot>;
}

export type McpHttpRouter = express.Router & {
  close: () => Promise<void>;
};

interface StatefulSession {
  id: string;
  server: McpServer;
  transport: StreamableHTTPServerTransport;
  lastActivityAt: number;
  closing: boolean;
}

function formatToolError(err: unknown): CallToolResult {
  if (err instanceof BridgeRpcError) {
    return {
      isError: true,
      content: [{ type: 'text', text: `[${err.code}] ${err.message}` }],
    };
  }
  const message = err instanceof Error ? err.message : String(err);
  return {
    isError: true,
    content: [{ type: 'text', text: `[INTERNAL] ${message}` }],
  };
}

function jsonTextResult(payload: unknown): CallToolResult {
  return {
    content: [{ type: 'text', text: JSON.stringify(payload ?? { ok: true }, null, 2) }],
  };
}

function compactParams(params: Record<string, unknown>): Record<string, unknown> {
  const cleaned: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined) {
      cleaned[key] = value;
    }
  }
  return cleaned;
}

async function runDeviceTool(
  hub: DeviceHub,
  deviceId: string | undefined,
  method: string,
  params: Record<string, unknown>,
  options?: { timeoutMs?: number; serialize?: boolean },
): Promise<CallToolResult> {
  try {
    const result = await hub.callDevice(deviceId, method, compactParams(params), options);
    return jsonTextResult(result);
  } catch (err) {
    return formatToolError(err);
  }
}

function pickMostRecentScreenshot(
  latestScreenshots: Map<string, CachedScreenshot>,
): CachedScreenshot | undefined {
  let latest: CachedScreenshot | undefined;
  let latestTs = -Infinity;
  for (const entry of latestScreenshots.values()) {
    const ts = Date.parse(entry.updatedAt);
    const comparable = Number.isNaN(ts) ? 0 : ts;
    if (latest === undefined || comparable >= latestTs) {
      latest = entry;
      latestTs = comparable;
    }
  }
  return latest;
}

function getSessionIdHeader(req: express.Request): string | undefined {
  const header = req.headers['mcp-session-id'];
  const raw = Array.isArray(header) ? header[0] : header;
  const trimmed = raw?.trim();
  return trimmed ? trimmed : undefined;
}

function hasInitializeMessage(body: unknown): boolean {
  if (isInitializeRequest(body)) {
    return true;
  }
  return Array.isArray(body) && body.some((item) => isInitializeRequest(item));
}

function sendJsonRpcError(
  res: express.Response,
  status: number,
  code: number,
  message: string,
  headers?: Record<string, string>,
): void {
  if (res.headersSent) {
    return;
  }
  if (headers) {
    for (const [name, value] of Object.entries(headers)) {
      res.setHeader(name, value);
    }
  }
  res.status(status).json({
    jsonrpc: '2.0',
    error: { code, message },
    id: null,
  });
}

/**
 * Builds an MCP server exposing all 14 phone-control tools and the latest screenshot resource.
 */
export function createPhoneMcpServer(
  hub: DeviceHub,
  latestScreenshots: Map<string, CachedScreenshot>,
): McpServer {
  const server = new McpServer(
    { name: 'muse-phone-bridge', version: '0.1.0' },
    { capabilities: { tools: {}, resources: {} } },
  );

  server.registerResource(
    'latest-screenshot',
    LATEST_SCREENSHOT_URI,
    {
      title: 'Latest Phone Screenshot',
      description: 'Most recently captured screenshot across connected Android devices',
      mimeType: 'image/jpeg',
    },
    async (uri) => {
      const latest = pickMostRecentScreenshot(latestScreenshots);
      if (!latest) {
        return {
          contents: [
            {
              uri: uri.href,
              mimeType: 'text/plain',
              text: 'No screenshot has been captured yet. Call phone_screenshot first.',
            },
          ],
        };
      }
      return {
        contents: [
          {
            uri: uri.href,
            mimeType: latest.mimeType,
            blob: latest.data,
          },
        ],
      };
    },
  );

  server.registerTool(
    'phone_list_devices',
    {
      description: 'List currently connected Android devices and their metadata.',
      inputSchema: ListDevicesInputSchema,
    },
    async () => jsonTextResult({ devices: hub.listDevices() }),
  );

  server.registerTool(
    'phone_status',
    {
      description: 'Fetch current device status, lock state, and foreground package (bypasses action lock).',
      inputSchema: DeviceTargetInputSchema,
    },
    async (args) => runDeviceTool(hub, args.deviceId, 'status', {}, { serialize: false }),
  );

  server.registerTool(
    'phone_list_apps',
    {
      description: 'List installed launchable apps on the Android device.',
      inputSchema: ListAppsInputSchema,
    },
    async (args) =>
      runDeviceTool(hub, args.deviceId, 'list_apps', {
        query: args.query,
        includeSystem: args.includeSystem,
      }),
  );

  server.registerTool(
    'phone_launch_app',
    {
      description: 'Launch an app by packageName or visible appName.',
      inputSchema: LaunchAppInputSchema,
    },
    async (args) => {
      const packageName = args.packageName?.trim() || undefined;
      const appName = args.appName?.trim() || undefined;
      if (!packageName && !appName) {
        return formatToolError(
          new BridgeRpcError('INVALID_PARAMS', 'At least one of packageName or appName is required'),
        );
      }
      return runDeviceTool(hub, args.deviceId, 'launch_app', { packageName, appName });
    },
  );

  server.registerTool(
    'phone_get_ui_tree',
    {
      description: 'Inspect the current Android Accessibility UI hierarchy.',
      inputSchema: UiTreeInputSchema,
    },
    async (args) =>
      runDeviceTool(hub, args.deviceId, 'ui_tree', {
        maxDepth: args.maxDepth,
        maxNodes: args.maxNodes,
        onlyInteractiveOrText: args.onlyInteractiveOrText,
      }),
  );

  server.registerTool(
    'phone_screenshot',
    {
      description: 'Capture a compressed JPEG screenshot and return image data plus screen scaling metadata.',
      inputSchema: ScreenshotInputSchema,
    },
    async (args) => {
      try {
        const resolvedDeviceId = hub.resolveDeviceId(args.deviceId);
        const raw = await hub.callDevice<Record<string, unknown>>(
          resolvedDeviceId,
          'screenshot',
          { maxWidth: args.maxWidth, quality: args.quality },
          { timeoutMs: 25_000 },
        );
        if (!raw || typeof raw !== 'object' || typeof raw.data !== 'string' || !raw.data) {
          return formatToolError(
            new BridgeRpcError('INTERNAL', 'Device returned an invalid screenshot payload'),
          );
        }
        if (Buffer.byteLength(raw.data, 'utf8') > MAX_SCREENSHOT_BASE64_BYTES) {
          return formatToolError(
            new BridgeRpcError(
              'INTERNAL',
              `Screenshot payload exceeds ${MAX_SCREENSHOT_BASE64_BYTES} bytes base64 limit`,
            ),
          );
        }

        const mimeType =
          typeof raw.mimeType === 'string' && raw.mimeType.trim() ? raw.mimeType : 'image/jpeg';
        latestScreenshots.set(resolvedDeviceId, {
          mimeType,
          data: raw.data,
          updatedAt: new Date().toISOString(),
        });

        return {
          content: [
            { type: 'image', data: raw.data, mimeType },
            {
              type: 'text',
              text: JSON.stringify({
                deviceId: resolvedDeviceId,
                screenWidth: raw.screenWidth,
                screenHeight: raw.screenHeight,
                imageWidth: raw.imageWidth,
                imageHeight: raw.imageHeight,
                scaleX: raw.scaleX,
                scaleY: raw.scaleY,
              }),
            },
          ],
        };
      } catch (err) {
        return formatToolError(err);
      }
    },
  );

  server.registerTool(
    'phone_tap',
    {
      description: 'Tap physical screen coordinates (x, y) on the Android device.',
      inputSchema: TapInputSchema,
    },
    async (args) =>
      runDeviceTool(hub, args.deviceId, 'tap', {
        x: args.x,
        y: args.y,
        durationMs: args.durationMs,
      }),
  );

  server.registerTool(
    'phone_tap_element',
    {
      description: 'Find and tap a UI element matching text, content description, or resourceId.',
      inputSchema: TapElementInputSchema,
    },
    async (args) => {
      const text = args.text?.trim() || undefined;
      const desc = args.desc?.trim() || undefined;
      const resourceId = args.resourceId?.trim() || undefined;
      if (!text && !desc && !resourceId) {
        return formatToolError(
          new BridgeRpcError(
            'INVALID_PARAMS',
            'At least one of text, desc, or resourceId is required',
          ),
        );
      }
      return runDeviceTool(hub, args.deviceId, 'tap_element', {
        text,
        desc,
        resourceId,
        index: args.index,
      });
    },
  );

  server.registerTool(
    'phone_swipe',
    {
      description: 'Perform a swipe gesture between two physical screen coordinates.',
      inputSchema: SwipeInputSchema,
    },
    async (args) =>
      runDeviceTool(hub, args.deviceId, 'swipe', {
        startX: args.startX,
        startY: args.startY,
        endX: args.endX,
        endY: args.endY,
        durationMs: args.durationMs,
      }),
  );

  server.registerTool(
    'phone_input_text',
    {
      description: 'Input text into the focused field or a target resourceId.',
      inputSchema: InputTextInputSchema,
    },
    async (args) =>
      runDeviceTool(hub, args.deviceId, 'input_text', {
        text: args.text,
        resourceId: args.resourceId,
        clearFirst: args.clearFirst,
      }),
  );

  server.registerTool(
    'phone_press_key',
    {
      description: 'Trigger a global Android navigation action (back, home, recents, notifications, quick_settings).',
      inputSchema: PressKeyInputSchema,
    },
    async (args) => runDeviceTool(hub, args.deviceId, 'press_key', { key: args.key }),
  );

  server.registerTool(
    'phone_start_workflow',
    {
      description: 'Execute a bounded declarative sequence of up to 20 phone actions on the device.',
      inputSchema: StartWorkflowInputSchema,
    },
    async (args) => {
      const normalizedSteps = [];
      for (let i = 0; i < args.steps.length; i++) {
        const step = args.steps[i];
        if (step.action !== 'launch_app') {
          normalizedSteps.push(step);
          continue;
        }
        const packageName = step.packageName?.trim() || undefined;
        const appName = step.appName?.trim() || undefined;
        if (!packageName && !appName) {
          return formatToolError(
            new BridgeRpcError(
              'INVALID_PARAMS',
              `Workflow step ${i} (launch_app) requires packageName or appName`,
            ),
          );
        }
        normalizedSteps.push({
          action: 'launch_app' as const,
          ...(packageName ? { packageName } : {}),
          ...(appName ? { appName } : {}),
        });
      }
      return runDeviceTool(
        hub,
        args.deviceId,
        'start_workflow',
        {
          steps: normalizedSteps,
          stopOnError: args.stopOnError,
          waitMs: args.waitMs,
        },
        { timeoutMs: 25_000 },
      );
    },
  );

  server.registerTool(
    'phone_workflow_status',
    {
      description: 'Check the status and step results of a running or completed workflow (bypasses action lock).',
      inputSchema: WorkflowStatusInputSchema,
    },
    async (args) =>
      runDeviceTool(
        hub,
        args.deviceId,
        'workflow_status',
        { workflowId: args.workflowId },
        { serialize: false },
      ),
  );

  server.registerTool(
    'phone_abort',
    {
      description:
        'Immediately abort any running workflow on the device and trigger the persistent LOCKED_BY_USER emergency lock, which blocks all remote actions until manually unlocked locally on the phone (bypasses action lock).',
      inputSchema: DeviceTargetInputSchema,
    },
    async (args) => runDeviceTool(hub, args.deviceId, 'abort', {}, { serialize: false }),
  );

  return server;
}

/**
 * Creates an Express router implementing MCP Streamable HTTP in stateful or stateless mode.
 */
export function createMcpHttpRouter(options: McpHttpRouterOptions): McpHttpRouter {
  const { hub, stateless } = options;
  const sessionTtlMs = options.sessionTtlMs ?? DEFAULT_SESSION_TTL_MS;
  if (!Number.isFinite(sessionTtlMs) || sessionTtlMs <= 0) {
    throw new Error('sessionTtlMs must be a positive number');
  }

  const latestScreenshots = options.latestScreenshots ?? new Map<string, CachedScreenshot>();
  const router = express.Router() as McpHttpRouter;
  const sessions = new Map<string, StatefulSession>();
  let routerClosed = false;
  let closePromise: Promise<void> | undefined;

  const destroySession = async (session: StatefulSession): Promise<void> => {
    if (sessions.get(session.id) === session) {
      sessions.delete(session.id);
    }
    if (session.closing) {
      return;
    }
    session.closing = true;
    await Promise.allSettled([session.transport.close(), session.server.close()]);
  };

  const getActiveSession = (sessionId: string): StatefulSession | undefined => {
    const session = sessions.get(sessionId);
    if (!session) {
      return undefined;
    }
    if (Date.now() - session.lastActivityAt >= sessionTtlMs) {
      void destroySession(session);
      return undefined;
    }
    return session;
  };

  let reaperTimer: ReturnType<typeof setInterval> | undefined;
  if (!stateless) {
    const reaperIntervalMs = Math.max(10, Math.min(60_000, Math.floor(sessionTtlMs / 2)));
    reaperTimer = setInterval(() => {
      const now = Date.now();
      for (const session of [...sessions.values()]) {
        if (now - session.lastActivityAt >= sessionTtlMs) {
          void destroySession(session);
        }
      }
    }, reaperIntervalMs);
    reaperTimer.unref?.();
  }

  router.post('/', async (req, res) => {
    if (routerClosed) {
      sendJsonRpcError(res, 503, -32000, 'MCP gateway is shutting down');
      return;
    }

    if (stateless) {
      const server = createPhoneMcpServer(hub, latestScreenshots);
      const transport = new StreamableHTTPServerTransport({
        sessionIdGenerator: undefined,
      });
      let cleanedUp = false;
      const cleanup = () => {
        if (cleanedUp) {
          return;
        }
        cleanedUp = true;
        void Promise.allSettled([transport.close(), server.close()]);
      };
      res.once('close', cleanup);

      try {
        await server.connect(transport);
        await transport.handleRequest(req, res, req.body);
      } catch (err) {
        cleanup();
        const message = err instanceof Error ? err.message : 'Internal server error';
        sendJsonRpcError(res, 500, -32603, message);
      }
      return;
    }

    const sessionId = getSessionIdHeader(req);
    if (sessionId) {
      const session = getActiveSession(sessionId);
      if (!session) {
        sendJsonRpcError(res, 404, -32001, 'Session not found');
        return;
      }
      session.lastActivityAt = Date.now();
      try {
        await session.transport.handleRequest(req, res, req.body);
      } catch (err) {
        const message = err instanceof Error ? err.message : 'Internal server error';
        sendJsonRpcError(res, 500, -32603, message);
      }
      return;
    }

    if (!hasInitializeMessage(req.body)) {
      sendJsonRpcError(res, 400, -32000, 'Bad Request: Mcp-Session-Id header is required');
      return;
    }

    const server = createPhoneMcpServer(hub, latestScreenshots);
    let session: StatefulSession | undefined;
    const transport = new StreamableHTTPServerTransport({
      sessionIdGenerator: () => crypto.randomUUID(),
      onsessioninitialized: (newSessionId) => {
        session = {
          id: newSessionId,
          server,
          transport,
          lastActivityAt: Date.now(),
          closing: false,
        };
        sessions.set(newSessionId, session);
      },
      onsessionclosed: (closedSessionId) => {
        const existing = sessions.get(closedSessionId);
        if (existing) {
          sessions.delete(closedSessionId);
          void destroySession(existing);
        }
      },
    });
    transport.onclose = () => {
      if (session) {
        void destroySession(session);
      }
    };

    try {
      await server.connect(transport);
      await transport.handleRequest(req, res, req.body);
      if (!session) {
        await Promise.allSettled([transport.close(), server.close()]);
      }
    } catch (err) {
      if (session) {
        await destroySession(session);
      } else {
        await Promise.allSettled([transport.close(), server.close()]);
      }
      const message = err instanceof Error ? err.message : 'Internal server error';
      sendJsonRpcError(res, 500, -32603, message);
    }
  });

  const handleSessionMethod = async (req: express.Request, res: express.Response): Promise<void> => {
    if (routerClosed) {
      sendJsonRpcError(res, 503, -32000, 'MCP gateway is shutting down');
      return;
    }

    if (stateless) {
      sendJsonRpcError(res, 405, -32000, 'Method not allowed in stateless mode.', {
        Allow: 'POST',
      });
      return;
    }

    const sessionId = getSessionIdHeader(req);
    if (!sessionId) {
      sendJsonRpcError(res, 404, -32001, 'Session not found');
      return;
    }

    const session = getActiveSession(sessionId);
    if (!session) {
      sendJsonRpcError(res, 404, -32001, 'Session not found');
      return;
    }

    session.lastActivityAt = Date.now();
    try {
      await session.transport.handleRequest(req, res);
    } catch (err) {
      const message = err instanceof Error ? err.message : 'Internal server error';
      sendJsonRpcError(res, 500, -32603, message);
    }
  };

  router.get('/', handleSessionMethod);
  router.delete('/', handleSessionMethod);

  router.close = async (): Promise<void> => {
    if (closePromise) {
      return closePromise;
    }
    routerClosed = true;
    if (reaperTimer) {
      clearInterval(reaperTimer);
      reaperTimer = undefined;
    }
    const active = [...sessions.values()];
    closePromise = Promise.allSettled(active.map((session) => destroySession(session))).then(
      () => undefined,
    );
    return closePromise;
  };

  return router;
}
