import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import type { AddressInfo } from 'node:net';
import { WebSocket } from 'ws';
import { createGatewayApp } from '../src/index.js';
import type { RpcRequest } from '../src/protocol.js';
import { buildPairingBundle } from '../src/cli/pair.js';

const MCP_TOKEN = 'e2e-mcp-secret-token';
const DEVICE_TOKEN = 'e2e-device-secret-token';
const DEVICE_ID = 'pixel-9-e2e';

interface McpToolCallResult {
  isError?: boolean;
  content: Array<{ type: string; text?: string; data?: string; mimeType?: string }>;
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

function delay(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

test('buildPairingBundle converts http/https URLs, strips trailing slashes, preserves base paths, and defaults deviceId', () => {
  const httpsBundle = buildPairingBundle({
    publicBaseUrl: 'https://bridge.example.com///',
    deviceAuthToken: 'dev-secret',
    mcpAuthToken: 'mcp-secret',
    deviceId: 'pixel-fixed',
  });

  assert.deepEqual(httpsBundle, {
    androidAppConfig: {
      wsUrl: 'wss://bridge.example.com/ws/device',
      deviceId: 'pixel-fixed',
      deviceToken: 'dev-secret',
    },
    museConnector: {
      transport: 'streamable_http',
      url: 'https://bridge.example.com/mcp',
      bearerToken: 'mcp-secret',
    },
  });

  const httpWithPathBundle = buildPairingBundle({
    publicBaseUrl: 'http://localhost:3000/custom-base/',
    deviceAuthToken: 'dev-local',
    mcpAuthToken: 'mcp-local',
  });

  assert.equal(httpWithPathBundle.androidAppConfig.wsUrl, 'ws://localhost:3000/custom-base/ws/device');
  assert.equal(httpWithPathBundle.androidAppConfig.deviceToken, 'dev-local');
  assert.match(
    httpWithPathBundle.androidAppConfig.deviceId,
    /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i,
  );
  assert.deepEqual(httpWithPathBundle.museConnector, {
    transport: 'streamable_http',
    url: 'http://localhost:3000/custom-base/mcp',
    bearerToken: 'mcp-local',
  });
});

test('E2E: HTTP MCP client interacts with mock WebSocket phone across all tools, async workflow, and abort lock', async () => {
  const gateway = createGatewayApp({
    port: 0,
    host: '127.0.0.1',
    mcpAuthToken: MCP_TOKEN,
    deviceAuthToken: DEVICE_TOKEN,
    stateless: false,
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
  const bundle = buildPairingBundle({
    publicBaseUrl: `${baseUrl}/`,
    deviceAuthToken: DEVICE_TOKEN,
    mcpAuthToken: MCP_TOKEN,
    deviceId: DEVICE_ID,
  });

  let lockedByUser = false;
  let foregroundPackage = 'com.google.android.apps.nexuslauncher';
  const workflows = new Map<
    string,
    {
      workflowId: string;
      status: 'running' | 'completed';
      completedSteps: number;
      totalSteps: number;
      results: Array<{ stepIndex: number; action: string; ok: boolean }>;
    }
  >();
  const workflowTimers: Array<ReturnType<typeof setTimeout>> = [];

  const phone = await new Promise<WebSocket>((resolve, reject) => {
    const ws = new WebSocket(bundle.androidAppConfig.wsUrl, {
      headers: {
        Authorization: `Bearer ${bundle.androidAppConfig.deviceToken}`,
        'X-Device-Id': bundle.androidAppConfig.deviceId,
        'X-Device-Name': 'Pixel 9 Mock',
      },
    });
    ws.once('open', () => resolve(ws));
    ws.once('error', reject);
  });

  const emitDeviceState = () => {
    phone.send(
      JSON.stringify({
        type: 'device_state',
        payload: {
          deviceId: DEVICE_ID,
          model: 'Pixel 9 Mock',
          androidVersion: '15',
          screenWidth: 1080,
          screenHeight: 2424,
          accessibilityEnabled: true,
          lockedByUser,
          lastSeen: new Date().toISOString(),
        },
      }),
    );
  };

  emitDeviceState();

  phone.on('message', (raw) => {
    const req = JSON.parse(raw.toString('utf8')) as RpcRequest;

    const sendOk = (result: unknown) => {
      phone.send(JSON.stringify({ id: req.id, ok: true, result }));
    };
    const sendErr = (code: string, message: string) => {
      phone.send(JSON.stringify({ id: req.id, ok: false, error: { code, message } }));
    };

    if (req.method === 'status') {
      sendOk({
        deviceId: DEVICE_ID,
        model: 'Pixel 9 Mock',
        androidVersion: '15',
        foregroundPackage,
        protected: false,
        screenWidth: 1080,
        screenHeight: 2424,
        accessibilityEnabled: true,
        lockedByUser,
        lastSeen: new Date().toISOString(),
      });
      return;
    }

    if (req.method === 'abort') {
      lockedByUser = true;
      emitDeviceState();
      sendOk({ aborted: true, lockedByUser: true });
      return;
    }

    if (req.method === 'workflow_status') {
      const wf = workflows.get(String(req.params.workflowId));
      if (!wf) {
        sendErr('INVALID_PARAMS', 'Unknown workflowId');
        return;
      }
      sendOk(wf);
      return;
    }

    if (lockedByUser) {
      sendErr('LOCKED_BY_USER', 'Device locked by user emergency stop');
      return;
    }

    switch (req.method) {
      case 'list_apps':
        sendOk({
          apps: [
            { packageName: 'com.android.chrome', label: 'Chrome' },
            { packageName: 'com.google.android.deskclock', label: 'Clock' },
          ],
        });
        return;
      case 'launch_app':
        foregroundPackage = String(req.params.packageName ?? 'com.google.android.deskclock');
        sendOk({ launched: foregroundPackage });
        return;
      case 'ui_tree':
        sendOk({
          packageName: foregroundPackage,
          nodes: [
            {
              nodeId: 'n1',
              text: 'Alarm',
              desc: 'Alarm tab',
              resourceId: 'com.google.android.deskclock:id/tab_alarm',
              className: 'android.widget.TextView',
              bounds: { left: 40, top: 200, right: 240, bottom: 280 },
              center: { x: 140, y: 240 },
              clickable: true,
              editable: false,
              scrollable: false,
            },
          ],
        });
        return;
      case 'screenshot':
        sendOk({
          mimeType: 'image/jpeg',
          data: '/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAA==',
          screenWidth: 1080,
          screenHeight: 2424,
          imageWidth: 720,
          imageHeight: 1616,
          scaleX: 1.5,
          scaleY: 1.5,
        });
        return;
      case 'tap':
        sendOk({ tapped: { x: req.params.x, y: req.params.y } });
        return;
      case 'tap_element':
        sendOk({ tappedElement: req.params });
        return;
      case 'swipe':
        sendOk({ swiped: true });
        return;
      case 'input_text':
        sendOk({ inputted: req.params.text });
        return;
      case 'press_key':
        sendOk({ pressed: req.params.key });
        return;
      case 'start_workflow': {
        const steps = Array.isArray(req.params.steps) ? req.params.steps : [];
        const waitMs = typeof req.params.waitMs === 'number' ? req.params.waitMs : 10_000;
        const workflowId = 'wf-e2e-1';
        const state = {
          workflowId,
          status: 'running' as const,
          completedSteps: 0,
          totalSteps: steps.length,
          results: [] as Array<{ stepIndex: number; action: string; ok: boolean }>,
        };
        workflows.set(workflowId, state);

        const doneTimer = setTimeout(() => {
          workflows.set(workflowId, {
            workflowId,
            status: 'completed',
            completedSteps: steps.length,
            totalSteps: steps.length,
            results: steps.map((step, index) => ({
              stepIndex: index,
              action: String((step as { action?: unknown }).action ?? 'unknown'),
              ok: true,
            })),
          });
        }, 120);
        workflowTimers.push(doneTimer);

        const replyTimer = setTimeout(() => {
          sendOk(workflows.get(workflowId));
        }, waitMs);
        workflowTimers.push(replyTimer);
        return;
      }
      default:
        sendErr('INVALID_PARAMS', `Unsupported method: ${req.method}`);
    }
  });

  try {
    // Initialize MCP Streamable HTTP session against museConnector.url
    const initRes = await fetch(bundle.museConnector.url, {
      method: 'POST',
      headers: mcpHeaders({ Authorization: `Bearer ${bundle.museConnector.bearerToken}` }),
      body: JSON.stringify({
        jsonrpc: '2.0',
        id: 1,
        method: 'initialize',
        params: {
          protocolVersion: '2025-03-26',
          capabilities: {},
          clientInfo: { name: 'meta-muse-e2e', version: '1.0.0' },
        },
      }),
    });
    assert.equal(initRes.status, 200);
    const sessionId = initRes.headers.get('mcp-session-id');
    assert.ok(sessionId);
    await parseJsonRpcResponse(initRes);

    const initializedRes = await fetch(bundle.museConnector.url, {
      method: 'POST',
      headers: mcpHeaders({
        Authorization: `Bearer ${bundle.museConnector.bearerToken}`,
        'Mcp-Session-Id': sessionId,
      }),
      body: JSON.stringify({ jsonrpc: '2.0', method: 'notifications/initialized' }),
    });
    assert.equal(initializedRes.status, 202);
    await initializedRes.text();

    let rpcId = 2;
    const callTool = async (name: string, args: Record<string, unknown>): Promise<McpToolCallResult> => {
      const res = await fetch(bundle.museConnector.url, {
        method: 'POST',
        headers: mcpHeaders({
          Authorization: `Bearer ${bundle.museConnector.bearerToken}`,
          'Mcp-Session-Id': sessionId,
        }),
        body: JSON.stringify({
          jsonrpc: '2.0',
          id: rpcId++,
          method: 'tools/call',
          params: { name, arguments: args },
        }),
      });
      assert.equal(res.status, 200);
      const body = await parseJsonRpcResponse(res);
      return body.result as McpToolCallResult;
    };

    // Wait briefly for initial device_state event to populate DeviceInfo
    let devicesData: { devices: Array<{ deviceId: string; accessibilityEnabled: boolean }> } = {
      devices: [],
    };
    for (let attempt = 0; attempt < 20; attempt++) {
      const res = await callTool('phone_list_devices', {});
      assert.ok(!res.isError);
      devicesData = JSON.parse(res.content[0]?.text ?? '{}') as typeof devicesData;
      if (devicesData.devices[0]?.accessibilityEnabled) {
        break;
      }
      await delay(20);
    }
    assert.equal(devicesData.devices.length, 1);
    assert.equal(devicesData.devices[0]?.deviceId, DEVICE_ID);
    assert.equal(devicesData.devices[0]?.accessibilityEnabled, true);

    // Happy-path tool coverage
    const appsRes = await callTool('phone_list_apps', { query: 'Clock' });
    assert.ok(!appsRes.isError);
    assert.ok(appsRes.content[0]?.text?.includes('com.google.android.deskclock'));

    const launchRes = await callTool('phone_launch_app', {
      packageName: 'com.google.android.deskclock',
    });
    assert.ok(!launchRes.isError);
    assert.ok(launchRes.content[0]?.text?.includes('com.google.android.deskclock'));

    const uiTreeRes = await callTool('phone_get_ui_tree', { maxDepth: 10, maxNodes: 50 });
    assert.ok(!uiTreeRes.isError);
    assert.ok(uiTreeRes.content[0]?.text?.includes('Alarm'));

    const tapRes = await callTool('phone_tap', { x: 140, y: 240 });
    assert.ok(!tapRes.isError);
    assert.ok(tapRes.content[0]?.text?.includes('140'));

    const tapElRes = await callTool('phone_tap_element', { text: 'Alarm' });
    assert.ok(!tapElRes.isError);
    assert.ok(tapElRes.content[0]?.text?.includes('Alarm'));

    const swipeRes = await callTool('phone_swipe', {
      startX: 500,
      startY: 1600,
      endX: 500,
      endY: 400,
      durationMs: 300,
    });
    assert.ok(!swipeRes.isError);

    const inputRes = await callTool('phone_input_text', {
      text: 'Morning alarm',
      clearFirst: true,
    });
    assert.ok(!inputRes.isError);
    assert.ok(inputRes.content[0]?.text?.includes('Morning alarm'));

    const pressKeyRes = await callTool('phone_press_key', { key: 'home' });
    assert.ok(!pressKeyRes.isError);
    assert.ok(pressKeyRes.content[0]?.text?.includes('home'));

    // phone_screenshot returns MCP image content block + metadata text
    const shotRes = await callTool('phone_screenshot', { maxWidth: 720, quality: 65 });
    assert.ok(!shotRes.isError);
    assert.equal(shotRes.content[0]?.type, 'image');
    assert.equal(shotRes.content[0]?.mimeType, 'image/jpeg');
    assert.equal(shotRes.content[0]?.data, '/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAA==');
    const shotMeta = JSON.parse(shotRes.content[1]?.text ?? '{}') as Record<string, unknown>;
    assert.equal(shotMeta.deviceId, DEVICE_ID);
    assert.equal(shotMeta.scaleX, 1.5);
    assert.equal(shotMeta.scaleY, 1.5);

    // Slow workflow returns running + workflowId, then completes on status poll
    const wfStartRes = await callTool('phone_start_workflow', {
      waitMs: 50,
      steps: [
        { action: 'launch_app', appName: 'Clock' },
        { action: 'sleep', durationMs: 100 },
      ],
    });
    assert.ok(!wfStartRes.isError);
    const wfStartJson = JSON.parse(wfStartRes.content[0]?.text ?? '{}') as {
      workflowId: string;
      status: string;
    };
    assert.equal(wfStartJson.status, 'running');
    assert.ok(wfStartJson.workflowId);

    let wfStatusJson: { workflowId: string; status: string; completedSteps: number } = {
      workflowId: wfStartJson.workflowId,
      status: 'running',
      completedSteps: 0,
    };
    for (let attempt = 0; attempt < 25; attempt++) {
      await delay(25);
      const wfStatusRes = await callTool('phone_workflow_status', {
        workflowId: wfStartJson.workflowId,
      });
      assert.ok(!wfStatusRes.isError);
      wfStatusJson = JSON.parse(wfStatusRes.content[0]?.text ?? '{}') as typeof wfStatusJson;
      if (wfStatusJson.status === 'completed') {
        break;
      }
    }
    assert.equal(wfStatusJson.status, 'completed');
    assert.equal(wfStatusJson.completedSteps, 2);

    // phone_abort engages emergency lock; subsequent phone_tap fails while phone_status succeeds
    const abortRes = await callTool('phone_abort', {});
    assert.ok(!abortRes.isError);

    const lockedTapRes = await callTool('phone_tap', { x: 100, y: 100 });
    assert.equal(lockedTapRes.isError, true);
    assert.ok(lockedTapRes.content[0]?.text?.includes('[LOCKED_BY_USER]'));

    const statusWhileLockedRes = await callTool('phone_status', {});
    assert.ok(!statusWhileLockedRes.isError);
    const statusJson = JSON.parse(statusWhileLockedRes.content[0]?.text ?? '{}') as {
      lockedByUser: boolean;
    };
    assert.equal(statusJson.lockedByUser, true);
  } finally {
    for (const timer of workflowTimers) {
      clearTimeout(timer);
    }
    phone.terminate();
    await gateway.close();
    await new Promise<void>((resolve, reject) => {
      server.close((err) => (err ? reject(err) : resolve()));
    });
  }
});
