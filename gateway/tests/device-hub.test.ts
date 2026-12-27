import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import type { AddressInfo } from 'node:net';
import { WebSocket } from 'ws';
import { DeviceHub, BridgeRpcError } from '../src/deviceHub.js';
import type { DeviceInfo, RpcRequest } from '../src/protocol.js';

const AUTH_TOKEN = 'test-device-secret-token';

interface TestHarness {
  port: number;
  url: string;
  hub: DeviceHub;
  server: http.Server;
  cleanup: () => Promise<void>;
}

async function createHarness(options?: {
  heartbeatIntervalMs?: number;
  heartbeatTimeoutMs?: number;
}): Promise<TestHarness> {
  const hub = new DeviceHub({
    deviceAuthToken: AUTH_TOKEN,
    heartbeatIntervalMs: options?.heartbeatIntervalMs,
    heartbeatTimeoutMs: options?.heartbeatTimeoutMs,
  });

  const server = http.createServer((_req, res) => {
    res.writeHead(404);
    res.end();
  });

  server.on('upgrade', (req, socket, head) => {
    hub.handleUpgrade(req, socket, head);
  });

  await new Promise<void>((resolve) => {
    server.listen(0, '127.0.0.1', () => resolve());
  });

  const { port } = server.address() as AddressInfo;
  const url = `ws://127.0.0.1:${port}/ws/device`;

  const cleanup = async () => {
    await hub.close();
    await new Promise<void>((resolve, reject) => {
      server.close((err) => (err ? reject(err) : resolve()));
    });
  };

  return { port, url, hub, server, cleanup };
}

function connectPhone(
  url: string,
  options?: {
    token?: string | null;
    deviceId?: string | null;
    deviceName?: string;
    autoPong?: boolean;
  },
): Promise<WebSocket> {
  const headers: Record<string, string> = {};
  if (options?.token !== null) {
    headers.Authorization = `Bearer ${options?.token ?? AUTH_TOKEN}`;
  }
  if (options?.deviceId !== null) {
    headers['X-Device-Id'] = options?.deviceId ?? 'phone-1';
  }
  if (options?.deviceName !== undefined) {
    headers['X-Device-Name'] = options.deviceName;
  }

  return new Promise<WebSocket>((resolve, reject) => {
    const ws = new WebSocket(url, {
      headers,
      autoPong: options?.autoPong ?? true,
    });
    ws.once('open', () => resolve(ws));
    ws.once('error', (err) => reject(err));
  });
}

function expectUpgradeStatus(
  url: string,
  headers: Record<string, string>,
  expectedStatus: number,
): Promise<void> {
  return new Promise<void>((resolve, reject) => {
    const ws = new WebSocket(url, { headers });
    let settled = false;

    ws.once('unexpected-response', (_req, res) => {
      settled = true;
      res.resume();
      try {
        assert.equal(res.statusCode, expectedStatus);
        resolve();
      } catch (err) {
        reject(err);
      } finally {
        ws.terminate();
      }
    });

    ws.once('open', () => {
      if (!settled) {
        ws.terminate();
        reject(new Error(`Expected HTTP ${expectedStatus}, but WebSocket opened`));
      }
    });

    ws.once('error', (err) => {
      if (!settled) {
        reject(err);
      }
    });
  });
}

function waitForClose(ws: WebSocket, timeoutMs = 2000): Promise<number> {
  if (ws.readyState === WebSocket.CLOSED) {
    return Promise.resolve(1006);
  }
  return new Promise<number>((resolve, reject) => {
    const timer = setTimeout(() => {
      reject(new Error(`Timed out waiting for WebSocket close after ${timeoutMs}ms`));
    }, timeoutMs);
    ws.once('close', (code) => {
      clearTimeout(timer);
      resolve(code);
    });
  });
}

function waitForCondition(fn: () => boolean, timeoutMs = 1000): Promise<void> {
  return new Promise<void>((resolve, reject) => {
    const start = Date.now();
    const check = () => {
      if (fn()) {
        resolve();
        return;
      }
      if (Date.now() - start >= timeoutMs) {
        reject(new Error(`Condition not met within ${timeoutMs}ms`));
        return;
      }
      setTimeout(check, 5);
    };
    check();
  });
}

function delay(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

test('rejects unauthenticated WS upgrades with 401 and missing X-Device-Id with 400', async () => {
  const harness = await createHarness();
  try {
    await expectUpgradeStatus(harness.url, { 'X-Device-Id': 'phone-1' }, 401);
    await expectUpgradeStatus(
      harness.url,
      { Authorization: 'Bearer wrong-token', 'X-Device-Id': 'phone-1' },
      401,
    );
    await expectUpgradeStatus(
      harness.url,
      { Authorization: `Bearer ${AUTH_TOKEN}` },
      400,
    );
    await expectUpgradeStatus(
      harness.url,
      { Authorization: `Bearer ${AUTH_TOKEN}`, 'X-Device-Id': '   ' },
      400,
    );
    assert.deepEqual(harness.hub.listDevices(), []);
  } finally {
    await harness.cleanup();
  }
});

test('serializes concurrent RPCs per device, recovers mutex after rejection, and supports serialize:false bypass', async () => {
  const harness = await createHarness();
  const phone = await connectPhone(harness.url, {
    deviceId: 'pixel-9',
    deviceName: 'Pixel 9 Pro',
  });

  try {
    const received: RpcRequest[] = [];
    const handlers = new Map<string, (req: RpcRequest) => void>();

    phone.on('message', (data) => {
      const req = JSON.parse(data.toString('utf8')) as RpcRequest;
      received.push(req);
      handlers.get(req.method)?.(req);
    });

    let releaseFirst!: () => void;
    const firstGate = new Promise<void>((resolve) => {
      releaseFirst = resolve;
    });

    handlers.set('phone_tap', (req) => {
      void firstGate.then(() => {
        phone.send(
          JSON.stringify({
            id: req.id,
            ok: false,
            error: {
              code: 'PROTECTED_PACKAGE',
              message: 'Blocked banking app',
            },
          }),
        );
      });
    });

    handlers.set('phone_status', (req) => {
      phone.send(
        JSON.stringify({
          id: req.id,
          ok: true,
          result: { status: 'unlocked' },
        }),
      );
    });

    handlers.set('phone_press_key', (req) => {
      phone.send(
        JSON.stringify({
          id: req.id,
          ok: true,
          result: { pressed: req.params.key },
        }),
      );
    });

    // Fire two serialize:true calls concurrently.
    const firstPromise = harness.hub.callDevice(
      'pixel-9',
      'phone_tap',
      { x: 100, y: 200 },
      { serialize: true },
    );
    const secondPromise = harness.hub.callDevice<{ pressed: string }>(
      'pixel-9',
      'phone_press_key',
      { key: 'home' },
      { serialize: true },
    );

    await waitForCondition(() => received.length === 1);
    assert.equal(received[0].method, 'phone_tap');
    await delay(30);
    assert.equal(received.length, 1, 'second serialized RPC must wait for first reply');

    // serialize:false bypasses the mutex even while phone_tap is still in flight.
    const statusResult = await harness.hub.callDevice<{ status: string }>(
      'pixel-9',
      'phone_status',
      {},
      { serialize: false },
    );
    assert.deepEqual(statusResult, { status: 'unlocked' });
    assert.deepEqual(
      received.map((r) => r.method),
      ['phone_tap', 'phone_status'],
    );

    // Reject the first RPC; mutex must recover and dispatch the queued second RPC.
    releaseFirst();
    await assert.rejects(
      firstPromise,
      (err: unknown) =>
        err instanceof BridgeRpcError &&
        err.code === 'PROTECTED_PACKAGE' &&
        err.message === 'Blocked banking app',
    );

    const secondResult = await secondPromise;
    assert.deepEqual(secondResult, { pressed: 'home' });
    assert.deepEqual(
      received.map((r) => r.method),
      ['phone_tap', 'phone_status', 'phone_press_key'],
    );
  } finally {
    phone.terminate();
    await harness.cleanup();
  }
});

test('immediately rejects in-flight RPCs with DEVICE_OFFLINE when socket disconnects abruptly', async () => {
  const harness = await createHarness();
  const phone = await connectPhone(harness.url, { deviceId: 'phone-drop' });

  try {
    const requestArrived = new Promise<void>((resolve) => {
      phone.once('message', () => resolve());
    });

    const rpcPromise = harness.hub.callDevice('phone-drop', 'phone_ui_tree', {}, { timeoutMs: 5000 });
    await requestArrived;

    const start = Date.now();
    phone.terminate();

    await assert.rejects(
      rpcPromise,
      (err: unknown) => err instanceof BridgeRpcError && err.code === 'DEVICE_OFFLINE',
    );
    assert.ok(Date.now() - start < 1000, 'should reject promptly instead of waiting for RPC timeout');
    await waitForCondition(() => harness.hub.listDevices().length === 0);
  } finally {
    phone.terminate();
    await harness.cleanup();
  }
});

test('updates device metadata from device_state events and enforces resolveDeviceId rules', async () => {
  const harness = await createHarness();
  let phone1: WebSocket | undefined;
  let phone2: WebSocket | undefined;

  try {
    // 0 devices connected
    assert.throws(
      () => harness.hub.resolveDeviceId(),
      (err: unknown) => err instanceof BridgeRpcError && err.code === 'DEVICE_OFFLINE',
    );
    assert.throws(
      () => harness.hub.resolveDeviceId('missing'),
      (err: unknown) => err instanceof BridgeRpcError && err.code === 'DEVICE_OFFLINE',
    );

    phone1 = await connectPhone(harness.url, {
      deviceId: 'dev-a',
      deviceName: 'Test Phone A',
    });

    await waitForCondition(() => harness.hub.listDevices().length === 1);
    const initial = harness.hub.listDevices()[0];
    assert.equal(initial.deviceId, 'dev-a');
    assert.equal(initial.model, 'Test Phone A');
    assert.equal(initial.screenWidth, 0);
    assert.equal(initial.screenHeight, 0);
    assert.equal(initial.accessibilityEnabled, false);
    assert.equal(initial.lockedByUser, false);
    assert.ok(initial.lastSeen.length > 0);

    // Single device default
    assert.equal(harness.hub.resolveDeviceId(), 'dev-a');
    assert.equal(harness.hub.resolveDeviceId('dev-a'), 'dev-a');

    // Push device_state event (with mismatched payload.deviceId to verify header identity wins)
    const statePayload: DeviceInfo = {
      deviceId: 'spoofed-id',
      model: 'Pixel 8',
      androidVersion: '15',
      screenWidth: 1080,
      screenHeight: 2400,
      accessibilityEnabled: true,
      lockedByUser: true,
      lastSeen: '2026-12-26T10:45:00.000Z',
    };
    phone1.send(JSON.stringify({ type: 'device_state', payload: statePayload }));

    await waitForCondition(() => harness.hub.listDevices()[0]?.model === 'Pixel 8');
    const updated = harness.hub.listDevices()[0];
    assert.deepEqual(updated, {
      ...statePayload,
      deviceId: 'dev-a',
    });

    // Connect a second device; implicit resolution must fail with INVALID_PARAMS
    phone2 = await connectPhone(harness.url, {
      deviceId: 'dev-b',
      deviceName: 'Test Phone B',
    });
    await waitForCondition(() => harness.hub.listDevices().length === 2);

    assert.throws(
      () => harness.hub.resolveDeviceId(),
      (err: unknown) => err instanceof BridgeRpcError && err.code === 'INVALID_PARAMS',
    );
    assert.equal(harness.hub.resolveDeviceId('dev-b'), 'dev-b');
  } finally {
    phone1?.terminate();
    phone2?.terminate();
    await harness.cleanup();
  }
});

test('superseding reconnect closes old socket, rejects old pending RPCs, and preserves new connection', async () => {
  const harness = await createHarness();
  const oldPhone = await connectPhone(harness.url, {
    deviceId: 'reconnecting-dev',
    deviceName: 'Old Session',
  });
  let newPhone: WebSocket | undefined;

  try {
    const oldReqArrived = new Promise<void>((resolve) => {
      oldPhone.once('message', () => resolve());
    });
    const oldRpc = harness.hub.callDevice('reconnecting-dev', 'phone_status', {}, { timeoutMs: 5000 });
    await oldReqArrived;

    const oldClosed = waitForClose(oldPhone);
    const oldRpcRejected = assert.rejects(
      oldRpc,
      (err: unknown) => err instanceof BridgeRpcError && err.code === 'DEVICE_OFFLINE',
    );
    newPhone = await connectPhone(harness.url, {
      deviceId: 'reconnecting-dev',
      deviceName: 'New Session',
    });

    await Promise.all([oldClosed, oldRpcRejected]);

    // Ensure delayed close event of oldPhone did not evict newPhone
    await delay(20);
    const devices = harness.hub.listDevices();
    assert.equal(devices.length, 1);
    assert.equal(devices[0].deviceId, 'reconnecting-dev');
    assert.equal(devices[0].model, 'New Session');

    newPhone.on('message', (data) => {
      const req = JSON.parse(data.toString('utf8')) as RpcRequest;
      newPhone?.send(JSON.stringify({ id: req.id, ok: true, result: { session: 'new' } }));
    });
    const res = await harness.hub.callDevice<{ session: string }>('reconnecting-dev', 'phone_status', {});
    assert.deepEqual(res, { session: 'new' });
  } finally {
    oldPhone.terminate();
    newPhone?.terminate();
    await harness.cleanup();
  }
});

test('heartbeat timeout terminates unresponsive socket and keeps responsive socket alive', async () => {
  const harness = await createHarness({
    heartbeatIntervalMs: 30,
    heartbeatTimeoutMs: 90,
  });

  const silentPhone = await connectPhone(harness.url, {
    deviceId: 'silent-phone',
    autoPong: false,
  });
  const healthyPhone = await connectPhone(harness.url, {
    deviceId: 'healthy-phone',
    autoPong: true,
  });

  try {
    const silentClosed = waitForClose(silentPhone, 1500);
    const reqArrived = new Promise<void>((resolve) => {
      silentPhone.once('message', () => resolve());
    });
    const pendingRpc = harness.hub.callDevice('silent-phone', 'phone_status', {}, { timeoutMs: 5000 });
    const pendingRpcRejected = assert.rejects(
      pendingRpc,
      (err: unknown) => err instanceof BridgeRpcError && err.code === 'DEVICE_OFFLINE',
    );
    await reqArrived;

    await Promise.all([silentClosed, pendingRpcRejected]);

    // Wait beyond timeout to verify healthyPhone remains connected
    await delay(60);
    const remaining = harness.hub.listDevices();
    assert.equal(remaining.length, 1);
    assert.equal(remaining[0].deviceId, 'healthy-phone');
  } finally {
    silentPhone.terminate();
    healthyPhone.terminate();
    await harness.cleanup();
  }
});

test('rejects RPC with TIMEOUT when device does not reply within timeoutMs', async () => {
  const harness = await createHarness();
  const phone = await connectPhone(harness.url, { deviceId: 'slow-phone' });

  try {
    await assert.rejects(
      harness.hub.callDevice('slow-phone', 'phone_ui_tree', {}, { timeoutMs: 40 }),
      (err: unknown) => err instanceof BridgeRpcError && err.code === 'TIMEOUT',
    );
  } finally {
    phone.terminate();
    await harness.cleanup();
  }
});
