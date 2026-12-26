import test from 'node:test';
import assert from 'node:assert/strict';
import {
  BRIDGE_ERROR_CODES,
  DeviceInfoSchema,
  DeviceStateEventSchema,
  DeviceStatusPayloadSchema,
  InputTextInputSchema,
  LaunchAppInputSchema,
  ListAppsInputSchema,
  ListDevicesInputSchema,
  PressKeyInputSchema,
  RpcRequestSchema,
  RpcResponseSchema,
  ScreenshotInputSchema,
  StartWorkflowInputSchema,
  SwipeInputSchema,
  TapElementInputSchema,
  TapInputSchema,
  UiTreeInputSchema,
  WorkflowStatusInputSchema,
  WorkflowStepSchema,
  DeviceTargetInputSchema,
} from '../src/protocol.js';
import { timingSafeTokenEqual, extractBearerOrHeaderToken } from '../src/auth.js';

test('protocol rejects workflow exceeding 20 steps and waitMs > 15000', () => {
  const tooMany = Array.from({ length: 21 }, () => ({ action: 'sleep' as const, durationMs: 100 }));
  assert.equal(StartWorkflowInputSchema.safeParse({ steps: tooMany }).success, false);
  assert.equal(
    StartWorkflowInputSchema.safeParse({ steps: [{ action: 'sleep', durationMs: 100 }], waitMs: 15001 }).success,
    false,
  );
  assert.equal(SwipeInputSchema.safeParse({ startX: 10, startY: 10, endX: 20, endY: 200, durationMs: 50 }).success, false);
  assert.equal(ScreenshotInputSchema.parse({}).maxWidth, 720);
  assert.equal(ScreenshotInputSchema.parse({}).quality, 65);
});

test('protocol validates error codes, DeviceStateEvent, UiTree defaults, PressKey variants, and all 8 WorkflowStep variants', () => {
  assert.deepEqual(BRIDGE_ERROR_CODES, [
    'LOCKED_BY_USER',
    'ABORTED_BY_USER',
    'PROTECTED_PACKAGE',
    'SERVICE_DISABLED',
    'TIMEOUT',
    'INVALID_PARAMS',
    'INTERNAL',
    'DEVICE_OFFLINE',
  ]);

  const uiDefaults = UiTreeInputSchema.parse({});
  assert.equal(uiDefaults.maxDepth, 18);
  assert.equal(uiDefaults.maxNodes, 220);
  assert.equal(uiDefaults.onlyInteractiveOrText, true);

  assert.equal(SwipeInputSchema.parse({ startX: 0, startY: 10, endX: 0, endY: 500 }).durationMs, 320);
  assert.equal(StartWorkflowInputSchema.parse({ steps: [{ action: 'sleep', durationMs: 50 }] }).waitMs, 10000);

  for (const key of ['back', 'home', 'recents', 'notifications', 'quick_settings'] as const) {
    assert.equal(PressKeyInputSchema.safeParse({ key }).success, true);
  }
  assert.equal(PressKeyInputSchema.safeParse({ key: 'power' }).success, false);

  const steps = [
    { action: 'launch_app', packageName: 'com.example.app' },
    { action: 'wait_for_text', text: 'Continue' },
    { action: 'tap_text', text: 'Continue' },
    { action: 'tap', x: 120, y: 340 },
    { action: 'swipe', startX: 100, startY: 800, endX: 100, endY: 200 },
    { action: 'input_text', text: 'hello' },
    { action: 'press_key', key: 'back' },
    { action: 'sleep', durationMs: 250 },
  ];
  for (const step of steps) {
    assert.equal(WorkflowStepSchema.safeParse(step).success, true);
  }

  const deviceInfo = {
    deviceId: 'dev-1',
    model: 'Pixel 8',
    androidVersion: '14',
    screenWidth: 1080,
    screenHeight: 2400,
    accessibilityEnabled: true,
    lockedByUser: false,
    lastSeen: '2026-12-26T10:00:00.000Z',
  };
  assert.equal(DeviceInfoSchema.safeParse(deviceInfo).success, true);
  assert.equal(DeviceStateEventSchema.safeParse({ type: 'device_state', payload: deviceInfo }).success, true);
  assert.equal(
    DeviceStatusPayloadSchema.safeParse({
      deviceId: 'dev-1',
      model: 'Pixel 8',
      androidVersion: '14',
      foregroundPackage: 'com.example.app',
      protected: false,
      screenWidth: 1080,
      screenHeight: 2400,
      accessibilityEnabled: true,
      lockedByUser: false,
    }).success,
    true,
  );

  assert.equal(RpcRequestSchema.safeParse({ id: 'req-1', method: 'status', params: {} }).success, true);
  assert.equal(RpcResponseSchema.safeParse({ id: 'req-1', ok: true, result: { ok: true } }).success, true);
  assert.equal(
    RpcResponseSchema.safeParse({
      id: 'req-1',
      ok: false,
      error: { code: 'LOCKED_BY_USER', message: 'Locked on device' },
    }).success,
    true,
  );

  // Verify all exported MCP tool input schemas parse valid inputs
  assert.equal(ListDevicesInputSchema.safeParse({}).success, true);
  assert.equal(DeviceTargetInputSchema.safeParse({}).success, true);
  assert.equal(ListAppsInputSchema.safeParse({}).success, true);
  assert.equal(LaunchAppInputSchema.safeParse({ packageName: 'com.example.app' }).success, true);
  assert.equal(TapInputSchema.safeParse({ x: 10, y: 20 }).success, true);
  assert.equal(TapElementInputSchema.safeParse({ text: 'OK' }).success, true);
  assert.equal(InputTextInputSchema.safeParse({ text: 'abc' }).success, true);
  assert.equal(WorkflowStatusInputSchema.safeParse({ workflowId: 'wf-1' }).success, true);
});

test('timingSafeTokenEqual handles unequal lengths safely and extractBearerOrHeaderToken supports Bearer and custom header', () => {
  assert.equal(timingSafeTokenEqual('short', 'much-longer-secret'), false);
  assert.equal(timingSafeTokenEqual(undefined, 'secret-123'), false);
  assert.equal(timingSafeTokenEqual('', 'secret-123'), false);
  assert.equal(timingSafeTokenEqual('secret-123', ''), false);
  assert.equal(timingSafeTokenEqual('secret-123', 'secret-123'), true);
  assert.equal(timingSafeTokenEqual('secret-124', 'secret-123'), false);
  assert.equal(extractBearerOrHeaderToken({ authorization: 'Bearer abc123' }), 'abc123');
  assert.equal(extractBearerOrHeaderToken({ Authorization: 'bearer  abc123 ' }), 'abc123');
  assert.equal(extractBearerOrHeaderToken({ 'X-API-Key': 'xyz789' }, 'x-api-key'), 'xyz789');
  assert.equal(extractBearerOrHeaderToken({ 'x-api-key': ['first', 'second'] }, 'x-api-key'), 'first');
  assert.equal(extractBearerOrHeaderToken({ authorization: 'Basic dXNlcjpwYXNz' }), undefined);
});
