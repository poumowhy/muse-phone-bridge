import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import type { AddressInfo } from 'node:net';
import { WebSocket } from 'ws';
import { createGatewayApp, loadConfigFromEnv } from '../src/index.js';
import type { RpcRequest } from '../src/protocol.js';

const MCP_TOKEN = 'test-mcp-bearer-token-123456';
const DEVICE_TOKEN = 'test-device-secret-token-7890';
const API_KEY_HEADER = 'x-api-key';

const EXPECTED_TOOL_NAMES = [
  'phone_list_devices',
  'phone_status',
  'phone_list_apps',
  'phone_launch_app',
  'phone_get_ui_tree',
  'phone_screenshot',
  'phone_tap',
  'phone_tap_element',
  'phone_swipe',
  'phone_input_text',
  'phone_press_key',
  'phone_start_workflow',
  'phone_workflow_status',
  'phone_abort',
] as const;

interface RunningGateway {
  baseUrl: string;
  wsUrl: string;
  close: () => Promise<void>;
  hub: ReturnType<typeof createGatewayApp>['hub'];
}

async function startGateway(options?: {
  stateless?: boolean;
  sessionTtlMs?: number;
  mcpApiKeyHeader?: string;
}): Promise<RunningGateway> {
  const gateway = createGatewayApp({
    port: 0,
    host: '127.0.0.1',
    mcpAuthToken: MCP_TOKEN,
    mcpApiKeyHeader: options?.mcpApiKeyHeader ?? API_KEY_HEADER,
    deviceAuthToken: DEVICE_TOKEN,
    stateless: options?.stateless ?? false,
    sessionTtlMs: options?.sessionTtlMs,
  });

  const server = http.createServer(gateway.app);
  server.on('upgrade', (req, socket, head) => {
    const pathname = new URL(req.url ?? '/', 'http://localhost').pathname;
    if (pathname === '/ws/device') {
      gateway.hub.handleUpgrade(req, socket, head);
    } else {
      socket.destroy();
    }
  });

  await new Promise<void>((resolve) => {
    server.listen(0, '127.0.0.1', () => resolve());
  });

  const { port } = server.address() as AddressInfo;
  const baseUrl = `http://127.0.0.1:${port}`;
  const wsUrl = `ws://127.0.0.1:${port}/ws/device`;

  return {
    baseUrl,
    wsUrl,
    hub: gateway.hub,
    close: async () => {
      await gateway.close();
      await new Promise<void>((resolve, reject) => {
        server.close((err) => (err ? reject(err) : resolve()));
      });
    },
  };
}

function mcpHeaders(extra?: Record<string, string>): Record<string, string> {
  return {
    'Content-Type': 'application/json',
    Accept: 'application/json, text/event-stream',
    Authorization: `Bearer ${MCP_TOKEN}`,
    ...extra,
  };
}

async function parseJsonRpcResponse(res: Response): Promise<Record<string, unknown>> {
  const contentType = res.headers.get('content-type') ?? '';
  const text = await res.text();
  if (contentType.includes('application/json')) {
    return JSON.parse(text) as Record<string, unknown>;
  }
  if (contentType.includes('text/event-stream')) {
    const dataLines = text
      .split(/\r?\n/)
      .filter((line) => line.startsWith('data:'))
      .map((line) => line.slice(5).trim())
      .filter((line) => line.length > 0);
    assert.ok(dataLines.length > 0, `Expected SSE data line in response: ${text}`);
    return JSON.parse(dataLines[dataLines.length - 1]) as Record<string, unknown>;
  }
  throw new Error(`Unexpected response content-type "${contentType}": ${text}`);
}

async function initializeSession(baseUrl: string): Promise<string> {
  const res = await fetch(`${baseUrl}/mcp`, {
    method: 'POST',
    headers: mcpHeaders(),
    body: JSON.stringify({
      jsonrpc: '2.0',
      id: 1,
      method: 'initialize',
      params: {
        protocolVersion: '2025-03-26',
        capabilities: {},
        clientInfo: { name: 'test-client', version: '1.0.0' },
      },
    }),
  });
  assert.equal(res.status, 200);
  const sessionId = res.headers.get('mcp-session-id');
  assert.ok(sessionId && sessionId.length > 0, 'Expected Mcp-Session-Id header');
  const body = await parseJsonRpcResponse(res);
  assert.ok(body.result, `Expected initialize result, got ${JSON.stringify(body)}`);

  const notifyRes = await fetch(`${baseUrl}/mcp`, {
    method: 'POST',
    headers: mcpHeaders({ 'Mcp-Session-Id': sessionId }),
    body: JSON.stringify({
      jsonrpc: '2.0',
      method: 'notifications/initialized',
    }),
  });
  assert.equal(notifyRes.status, 202);
  await notifyRes.text();
  return sessionId;
}

function connectMockPhone(wsUrl: string, deviceId = 'pixel-test-1'): Promise<WebSocket> {
  return new Promise<WebSocket>((resolve, reject) => {
    const ws = new WebSocket(wsUrl, {
      headers: {
        Authorization: `Bearer ${DEVICE_TOKEN}`,
        'X-Device-Id': deviceId,
        'X-Device-Name': 'Pixel Test',
      },
    });
    ws.once('open', () => resolve(ws));
    ws.once('error', (err) => reject(err));
  });
}

function delay(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

test('GET /healthz returns ok and online device count without leaking tokens or device IDs', async () => {
  const gw = await startGateway();
  let phone: WebSocket | undefined;
  try {
    const emptyRes = await fetch(`${gw.baseUrl}/healthz`);
    assert.equal(emptyRes.status, 200);
    const emptyText = await emptyRes.text();
    assert.deepEqual(JSON.parse(emptyText), { ok: true, onlineDevices: 0 });
    assert.ok(!emptyText.includes(MCP_TOKEN));
    assert.ok(!emptyText.includes(DEVICE_TOKEN));

    phone = await connectMockPhone(gw.wsUrl, 'secret-device-id-999');
    await delay(30);
    const oneRes = await fetch(`${gw.baseUrl}/healthz`);
    assert.equal(oneRes.status, 200);
    const oneText = await oneRes.text();
    assert.deepEqual(JSON.parse(oneText), { ok: true, onlineDevices: 1 });
    assert.ok(!oneText.includes('secret-device-id-999'));
    assert.ok(!oneText.includes(MCP_TOKEN));
    assert.ok(!oneText.includes(DEVICE_TOKEN));
  } finally {
    phone?.terminate();
    await gw.close();
  }
});

test('enforces Bearer and optional custom header auth (including wrong-length tokens) on POST/GET/DELETE /mcp', async () => {
  const gw = await startGateway();
  try {
    const initBody = JSON.stringify({
      jsonrpc: '2.0',
      id: 1,
      method: 'initialize',
      params: {
        protocolVersion: '2025-03-26',
        capabilities: {},
        clientInfo: { name: 'test', version: '1.0.0' },
      },
    });

    // Missing auth on POST, GET, DELETE
    for (const method of ['POST', 'GET', 'DELETE'] as const) {
      const res = await fetch(`${gw.baseUrl}/mcp`, {
        method,
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json, text/event-stream',
        },
        body: method === 'POST' ? initBody : undefined,
      });
      assert.equal(res.status, 401, `${method} /mcp without auth must return 401`);
      await res.text();
    }

    // Wrong token (same length)
    const sameLengthWrong = 'X'.repeat(MCP_TOKEN.length);
    const wrongRes = await fetch(`${gw.baseUrl}/mcp`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json, text/event-stream',
        Authorization: `Bearer ${sameLengthWrong}`,
      },
      body: initBody,
    });
    assert.equal(wrongRes.status, 401);
    await wrongRes.text();

    // Wrong-length token (short and long)
    for (const badToken of ['short', `${MCP_TOKEN}-extra-chars`]) {
      const res = await fetch(`${gw.baseUrl}/mcp`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json, text/event-stream',
          Authorization: `Bearer ${badToken}`,
        },
        body: initBody,
      });
      assert.equal(res.status, 401);
      await res.text();
    }

    // Custom header succeeds
    const apiKeyRes = await fetch(`${gw.baseUrl}/mcp`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json, text/event-stream',
        [API_KEY_HEADER]: MCP_TOKEN,
      },
      body: initBody,
    });
    assert.equal(apiKeyRes.status, 200);
    await apiKeyRes.text();
  } finally {
    await gw.close();
  }
});

test('stateful mode supports Mcp-Session-Id lifecycle, lists all 14 tools, returns 400/404 properly, and expires idle sessions', async () => {
  const gw = await startGateway({ stateless: false, sessionTtlMs: 120 });
  try {
    // Non-initialize POST without Mcp-Session-Id -> 400
    const missingSidPost = await fetch(`${gw.baseUrl}/mcp`, {
      method: 'POST',
      headers: mcpHeaders(),
      body: JSON.stringify({ jsonrpc: '2.0', id: 2, method: 'tools/list', params: {} }),
    });
    assert.equal(missingSidPost.status, 400);
    await missingSidPost.text();

    // GET / DELETE without Mcp-Session-Id -> 404
    for (const method of ['GET', 'DELETE'] as const) {
      const res = await fetch(`${gw.baseUrl}/mcp`, {
        method,
        headers: mcpHeaders(),
      });
      assert.equal(res.status, 404, `${method} /mcp without session ID must return 404`);
      await res.text();
    }

    // Unknown Mcp-Session-Id -> 404 across POST/GET/DELETE
    for (const method of ['POST', 'GET', 'DELETE'] as const) {
      const res = await fetch(`${gw.baseUrl}/mcp`, {
        method,
        headers: mcpHeaders({ 'Mcp-Session-Id': 'does-not-exist' }),
        body:
          method === 'POST'
            ? JSON.stringify({ jsonrpc: '2.0', id: 3, method: 'tools/list', params: {} })
            : undefined,
      });
      assert.equal(res.status, 404, `${method} /mcp with unknown session ID must return 404`);
      await res.text();
    }

    // Initialize + tools/list returns all 14 tools
    const sessionId = await initializeSession(gw.baseUrl);
    const listRes = await fetch(`${gw.baseUrl}/mcp`, {
      method: 'POST',
      headers: mcpHeaders({ 'Mcp-Session-Id': sessionId }),
      body: JSON.stringify({ jsonrpc: '2.0', id: 4, method: 'tools/list', params: {} }),
    });
    assert.equal(listRes.status, 200);
    const listBody = await parseJsonRpcResponse(listRes);
    const tools = (listBody.result as { tools: Array<{ name: string }> }).tools;
    const toolNames = tools.map((t) => t.name).sort();
    assert.deepEqual(toolNames, [...EXPECTED_TOOL_NAMES].sort());

    // DELETE tears down session; subsequent POST returns 404
    const deleteRes = await fetch(`${gw.baseUrl}/mcp`, {
      method: 'DELETE',
      headers: mcpHeaders({ 'Mcp-Session-Id': sessionId }),
    });
    assert.equal(deleteRes.status, 200);
    await deleteRes.text();

    const afterDeleteRes = await fetch(`${gw.baseUrl}/mcp`, {
      method: 'POST',
      headers: mcpHeaders({ 'Mcp-Session-Id': sessionId }),
      body: JSON.stringify({ jsonrpc: '2.0', id: 5, method: 'tools/list', params: {} }),
    });
    assert.equal(afterDeleteRes.status, 404);
    await afterDeleteRes.text();

    // Idle session TTL expiration -> 404
    const expiringSessionId = await initializeSession(gw.baseUrl);
    await delay(180);
    const expiredRes = await fetch(`${gw.baseUrl}/mcp`, {
      method: 'POST',
      headers: mcpHeaders({ 'Mcp-Session-Id': expiringSessionId }),
      body: JSON.stringify({ jsonrpc: '2.0', id: 6, method: 'tools/list', params: {} }),
    });
    assert.equal(expiredRes.status, 404);
    await expiredRes.text();
  } finally {
    await gw.close();
  }
});

test('stateless mode handles POST without Mcp-Session-Id and returns 405 for GET and DELETE', async () => {
  const gw = await startGateway({ stateless: true });
  try {
    const initRes = await fetch(`${gw.baseUrl}/mcp`, {
      method: 'POST',
      headers: mcpHeaders(),
      body: JSON.stringify({
        jsonrpc: '2.0',
        id: 1,
        method: 'initialize',
        params: {
          protocolVersion: '2025-03-26',
          capabilities: {},
          clientInfo: { name: 'stateless-client', version: '1.0.0' },
        },
      }),
    });
    assert.equal(initRes.status, 200);
    assert.equal(initRes.headers.get('mcp-session-id'), null);
    await parseJsonRpcResponse(initRes);

    const listRes = await fetch(`${gw.baseUrl}/mcp`, {
      method: 'POST',
      headers: mcpHeaders(),
      body: JSON.stringify({ jsonrpc: '2.0', id: 2, method: 'tools/list', params: {} }),
    });
    assert.equal(listRes.status, 200);
    const listBody = await parseJsonRpcResponse(listRes);
    const tools = (listBody.result as { tools: Array<{ name: string }> }).tools;
    assert.deepEqual(
      tools.map((t) => t.name).sort(),
      [...EXPECTED_TOOL_NAMES].sort(),
    );

    for (const method of ['GET', 'DELETE'] as const) {
      const res = await fetch(`${gw.baseUrl}/mcp`, {
        method,
        headers: mcpHeaders(),
      });
      assert.equal(res.status, 405, `${method} /mcp in stateless mode must return 405`);
      await res.text();
    }
  } finally {
    await gw.close();
  }
});

test('enforces tool validation guards, caches screenshot resource, formats BridgeRpcError, and bypasses mutex on control tools', async () => {
  const gw = await startGateway({ stateless: false });
  const phone = await connectMockPhone(gw.wsUrl, 'phone-ctrl');
  let releaseTap!: () => void;
  const tapGate = new Promise<void>((resolve) => {
    releaseTap = resolve;
  });
  const seenRequests: RpcRequest[] = [];
  let nextScreenshotData = 'ZmFrZS1qcGVn';

  phone.on('message', (data) => {
    const req = JSON.parse(data.toString('utf8')) as RpcRequest;
    seenRequests.push(req);
    if (req.method === 'screenshot') {
      phone.send(
        JSON.stringify({
          id: req.id,
          ok: true,
          result: {
            mimeType: 'image/jpeg',
            data: nextScreenshotData,
            screenWidth: 1080,
            screenHeight: 2400,
            imageWidth: 720,
            imageHeight: 1600,
            scaleX: 1.5,
            scaleY: 1.5,
          },
        }),
      );
      return;
    }
    if (req.method === 'launch_app' || req.method === 'tap_element' || req.method === 'start_workflow') {
      phone.send(
        JSON.stringify({
          id: req.id,
          ok: true,
          result: { ok: true, method: req.method, params: req.params },
        }),
      );
      return;
    }
    if (req.method === 'tap') {
      void tapGate.then(() => {
        phone.send(
          JSON.stringify({
            id: req.id,
            ok: false,
            error: {
              code: 'LOCKED_BY_USER',
              message: 'Emergency stop active',
            },
          }),
        );
      });
      return;
    }
    if (req.method === 'status') {
      phone.send(
        JSON.stringify({
          id: req.id,
          ok: true,
          result: { deviceId: 'phone-ctrl', lockedByUser: true },
        }),
      );
      return;
    }
    if (req.method === 'workflow_status') {
      phone.send(
        JSON.stringify({
          id: req.id,
          ok: true,
          result: { workflowId: req.params.workflowId, state: 'aborted' },
        }),
      );
      return;
    }
    if (req.method === 'abort') {
      phone.send(
        JSON.stringify({
          id: req.id,
          ok: true,
          result: { aborted: true },
        }),
      );
    }
  });

  try {
    const sessionId = await initializeSession(gw.baseUrl);
    const callTool = async (id: number, name: string, args: Record<string, unknown>) => {
      const res = await fetch(`${gw.baseUrl}/mcp`, {
        method: 'POST',
        headers: mcpHeaders({ 'Mcp-Session-Id': sessionId }),
        body: JSON.stringify({
          jsonrpc: '2.0',
          id,
          method: 'tools/call',
          params: { name, arguments: args },
        }),
      });
      assert.equal(res.status, 200);
      const body = await parseJsonRpcResponse(res);
      return body.result as {
        isError?: boolean;
        content: Array<{ type: string; text?: string; data?: string; mimeType?: string }>;
      };
    };

    // phone_list_devices works directly via hub
    const devicesRes = await callTool(10, 'phone_list_devices', {});
    assert.ok(!devicesRes.isError);
    assert.ok(devicesRes.content[0]?.text?.includes('phone-ctrl'));

    // Resource before any screenshot returns helpful text
    const emptyReadRes = await fetch(`${gw.baseUrl}/mcp`, {
      method: 'POST',
      headers: mcpHeaders({ 'Mcp-Session-Id': sessionId }),
      body: JSON.stringify({
        jsonrpc: '2.0',
        id: 11,
        method: 'resources/read',
        params: { uri: 'musebridge://screenshots/latest' },
      }),
    });
    assert.equal(emptyReadRes.status, 200);
    const emptyReadBody = await parseJsonRpcResponse(emptyReadRes);
    const emptyContents = (emptyReadBody.result as { contents: Array<{ text?: string }> }).contents;
    assert.ok(emptyContents[0]?.text?.toLowerCase().includes('no screenshot'));

    // Validation guards (empty and whitespace-only targets)
    const launchEmpty = await callTool(12, 'phone_launch_app', {});
    assert.equal(launchEmpty.isError, true);
    assert.ok(launchEmpty.content[0]?.text?.includes('INVALID_PARAMS'));

    const launchBlank = await callTool(21, 'phone_launch_app', {
      packageName: '   ',
      appName: '\t ',
    });
    assert.equal(launchBlank.isError, true);
    assert.ok(launchBlank.content[0]?.text?.includes('INVALID_PARAMS'));

    const launchNormalized = await callTool(22, 'phone_launch_app', {
      packageName: '   ',
      appName: '  Settings  ',
    });
    assert.ok(!launchNormalized.isError);
    const launchReq = seenRequests.find((r) => r.method === 'launch_app');
    assert.deepEqual(launchReq?.params, { appName: 'Settings' });

    const tapElementEmpty = await callTool(13, 'phone_tap_element', {});
    assert.equal(tapElementEmpty.isError, true);
    assert.ok(tapElementEmpty.content[0]?.text?.includes('INVALID_PARAMS'));

    const tapElementBlank = await callTool(23, 'phone_tap_element', {
      text: '  ',
      desc: '\n',
      resourceId: '   ',
    });
    assert.equal(tapElementBlank.isError, true);
    assert.ok(tapElementBlank.content[0]?.text?.includes('INVALID_PARAMS'));

    const tapElementNormalized = await callTool(24, 'phone_tap_element', {
      text: '   ',
      desc: '  Send  ',
      resourceId: ' ',
    });
    assert.ok(!tapElementNormalized.isError);
    const tapElementReq = seenRequests.find((r) => r.method === 'tap_element');
    assert.deepEqual(tapElementReq?.params, { desc: 'Send', index: 0 });

    const badWorkflow = await callTool(14, 'phone_start_workflow', {
      steps: [{ action: 'launch_app' }],
    });
    assert.equal(badWorkflow.isError, true);
    assert.ok(badWorkflow.content[0]?.text?.includes('INVALID_PARAMS'));

    const blankWorkflow = await callTool(25, 'phone_start_workflow', {
      steps: [{ action: 'launch_app', packageName: '   ', appName: '  ' }],
    });
    assert.equal(blankWorkflow.isError, true);
    assert.ok(blankWorkflow.content[0]?.text?.includes('INVALID_PARAMS'));

    const normalizedWorkflow = await callTool(26, 'phone_start_workflow', {
      steps: [{ action: 'launch_app', packageName: '   ', appName: '  Settings  ' }],
    });
    assert.ok(!normalizedWorkflow.isError);
    const wfReq = seenRequests.find((r) => r.method === 'start_workflow');
    assert.deepEqual(wfReq?.params.steps, [{ action: 'launch_app', appName: 'Settings' }]);

    // Oversized screenshot (> 240 * 1024 bytes base64) is rejected and not cached
    nextScreenshotData = 'A'.repeat(240 * 1024 + 1);
    const oversizedShot = await callTool(27, 'phone_screenshot', {});
    assert.equal(oversizedShot.isError, true);
    assert.ok(oversizedShot.content[0]?.text?.includes('INTERNAL'));

    const stillEmptyReadRes = await fetch(`${gw.baseUrl}/mcp`, {
      method: 'POST',
      headers: mcpHeaders({ 'Mcp-Session-Id': sessionId }),
      body: JSON.stringify({
        jsonrpc: '2.0',
        id: 28,
        method: 'resources/read',
        params: { uri: 'musebridge://screenshots/latest' },
      }),
    });
    assert.equal(stillEmptyReadRes.status, 200);
    const stillEmptyReadBody = await parseJsonRpcResponse(stillEmptyReadRes);
    const stillEmptyContents = (
      stillEmptyReadBody.result as { contents: Array<{ text?: string }> }
    ).contents;
    assert.ok(stillEmptyContents[0]?.text?.toLowerCase().includes('no screenshot'));

    // Valid screenshot returns image + dimension metadata and updates latest resource
    nextScreenshotData = 'ZmFrZS1qcGVn';
    const shotRes = await callTool(15, 'phone_screenshot', {});
    assert.ok(!shotRes.isError);
    const shotReq = seenRequests.find((r) => r.method === 'screenshot');
    assert.equal(shotReq?.timeoutMs, 25000);
    assert.equal(shotRes.content[0]?.type, 'image');
    assert.equal(shotRes.content[0]?.mimeType, 'image/jpeg');
    assert.equal(shotRes.content[0]?.data, 'ZmFrZS1qcGVn');
    const shotMeta = JSON.parse(shotRes.content[1]?.text ?? '{}') as Record<string, unknown>;
    assert.equal(shotMeta.screenWidth, 1080);
    assert.equal(shotMeta.screenHeight, 2400);
    assert.equal(shotMeta.imageWidth, 720);
    assert.equal(shotMeta.imageHeight, 1600);
    assert.equal(shotMeta.scaleX, 1.5);
    assert.equal(shotMeta.scaleY, 1.5);

    const readRes = await fetch(`${gw.baseUrl}/mcp`, {
      method: 'POST',
      headers: mcpHeaders({ 'Mcp-Session-Id': sessionId }),
      body: JSON.stringify({
        jsonrpc: '2.0',
        id: 16,
        method: 'resources/read',
        params: { uri: 'musebridge://screenshots/latest' },
      }),
    });
    assert.equal(readRes.status, 200);
    const readBody = await parseJsonRpcResponse(readRes);
    const readContents = (
      readBody.result as { contents: Array<{ mimeType?: string; blob?: string }> }
    ).contents;
    assert.equal(readContents[0]?.mimeType, 'image/jpeg');
    assert.equal(readContents[0]?.blob, 'ZmFrZS1qcGVn');

    // Control calls bypass serialized tap mutex, and BridgeRpcError formats cleanly
    const tapPromise = callTool(17, 'phone_tap', { x: 100, y: 200 });
    await delay(30);
    const statusRes = await callTool(18, 'phone_status', {});
    const wfStatusRes = await callTool(19, 'phone_workflow_status', { workflowId: 'wf-1' });
    const abortRes = await callTool(20, 'phone_abort', {});
    assert.ok(!statusRes.isError);
    assert.ok(!wfStatusRes.isError);
    assert.ok(!abortRes.isError);

    releaseTap();
    const tapRes = await tapPromise;
    assert.equal(tapRes.isError, true);
    assert.equal(tapRes.content[0]?.text, '[LOCKED_BY_USER] Emergency stop active');
  } finally {
    phone.terminate();
    await gw.close();
  }
});

test('loadConfigFromEnv reads defaults, stateless flag, and rejects missing tokens', () => {
  const saved = { ...process.env };
  try {
    delete process.env.PORT;
    delete process.env.HOST;
    delete process.env.MCP_AUTH_TOKEN;
    delete process.env.MCP_API_KEY_HEADER;
    delete process.env.DEVICE_AUTH_TOKEN;
    delete process.env.MCP_STATELESS;
    delete process.env.PUBLIC_BASE_URL;

    assert.throws(() => loadConfigFromEnv(), /MCP_AUTH_TOKEN/);

    process.env.MCP_AUTH_TOKEN = 'mcp-secret';
    assert.throws(() => loadConfigFromEnv(), /DEVICE_AUTH_TOKEN/);

    process.env.DEVICE_AUTH_TOKEN = 'device-secret';
    const defaults = loadConfigFromEnv();
    assert.equal(defaults.port, 3000);
    assert.equal(defaults.host, '0.0.0.0');
    assert.equal(defaults.mcpAuthToken, 'mcp-secret');
    assert.equal(defaults.deviceAuthToken, 'device-secret');
    assert.equal(defaults.stateless, false);
    assert.equal(defaults.mcpApiKeyHeader, undefined);
    assert.equal(defaults.publicBaseUrl, undefined);

    process.env.PORT = '8787';
    process.env.HOST = '127.0.0.1';
    process.env.MCP_API_KEY_HEADER = 'x-api-key';
    process.env.MCP_STATELESS = 'true';
    process.env.PUBLIC_BASE_URL = 'https://bridge.example.com';
    const custom = loadConfigFromEnv();
    assert.equal(custom.port, 8787);
    assert.equal(custom.host, '127.0.0.1');
    assert.equal(custom.mcpApiKeyHeader, 'x-api-key');
    assert.equal(custom.stateless, true);
    assert.equal(custom.publicBaseUrl, 'https://bridge.example.com');
  } finally {
    process.env = saved;
  }
});

test('loadConfigFromEnv rejects identical MCP_AUTH_TOKEN and DEVICE_AUTH_TOKEN', () => {
  const saved = { ...process.env };
  try {
    process.env.MCP_AUTH_TOKEN = 'shared-secret-token-value';
    process.env.DEVICE_AUTH_TOKEN = 'shared-secret-token-value';
    assert.throws(() => loadConfigFromEnv(), /must be distinct/i);

    process.env.MCP_AUTH_TOKEN = '  shared-secret-token-value  ';
    process.env.DEVICE_AUTH_TOKEN = 'shared-secret-token-value';
    assert.throws(() => loadConfigFromEnv(), /must be distinct/i);
  } finally {
    process.env = saved;
  }
});
