import { z } from 'zod';

/**
 * Canonical error codes exchanged between the Android companion app and the MCP gateway.
 */
export const BRIDGE_ERROR_CODES = [
  'LOCKED_BY_USER',
  'ABORTED_BY_USER',
  'PROTECTED_PACKAGE',
  'SERVICE_DISABLED',
  'TIMEOUT',
  'INVALID_PARAMS',
  'INTERNAL',
  'DEVICE_OFFLINE',
] as const;

export const BridgeErrorCodeSchema = z.enum(BRIDGE_ERROR_CODES);
export type BridgeErrorCode = (typeof BRIDGE_ERROR_CODES)[number];

/**
 * Live device metadata reported by the Android companion app.
 */
export const DeviceInfoSchema = z.object({
  deviceId: z.string().min(1),
  model: z.string(),
  androidVersion: z.string(),
  screenWidth: z.number().int().nonnegative(),
  screenHeight: z.number().int().nonnegative(),
  accessibilityEnabled: z.boolean(),
  lockedByUser: z.boolean(),
  lastSeen: z.string(),
});
export type DeviceInfo = z.infer<typeof DeviceInfoSchema>;

/**
 * Unsolicited device state event pushed from the phone to the gateway over WebSocket.
 */
export const DeviceStateEventSchema = z.object({
  type: z.literal('device_state'),
  payload: DeviceInfoSchema,
});
export type DeviceStateEvent = z.infer<typeof DeviceStateEventSchema>;

/**
 * Payload returned by `phone_status` (accessible even while locked).
 */
export const DeviceStatusPayloadSchema = z.object({
  deviceId: z.string().min(1),
  model: z.string(),
  androidVersion: z.string(),
  foregroundPackage: z.string().nullable().optional(),
  protected: z.boolean(),
  screenWidth: z.number().int().nonnegative(),
  screenHeight: z.number().int().nonnegative(),
  accessibilityEnabled: z.boolean(),
  lockedByUser: z.boolean(),
  lastSeen: z.string().optional(),
});
export type DeviceStatusPayload = z.infer<typeof DeviceStatusPayloadSchema>;

/**
 * Structured error returned inside a failed JSON-RPC response frame.
 */
export const RpcErrorPayloadSchema = z.object({
  code: BridgeErrorCodeSchema,
  message: z.string(),
});
export type RpcErrorPayload = z.infer<typeof RpcErrorPayloadSchema>;

/**
 * Gateway -> Phone JSON-RPC request frame.
 */
export const RpcRequestSchema = z.object({
  id: z.string().min(1),
  method: z.string().min(1),
  params: z.record(z.unknown()),
  timeoutMs: z.number().int().positive().optional(),
});
export type RpcRequest = z.infer<typeof RpcRequestSchema>;

/**
 * Phone -> Gateway JSON-RPC response frame.
 */
export const RpcResponseSchema = z.discriminatedUnion('ok', [
  z.object({
    id: z.string().min(1),
    ok: z.literal(true),
    result: z.unknown().optional(),
  }),
  z.object({
    id: z.string().min(1),
    ok: z.literal(false),
    error: RpcErrorPayloadSchema,
  }),
]);
export type RpcResponse = z.infer<typeof RpcResponseSchema>;

/**
 * Supported global navigation keys for `phone_press_key` and workflow `press_key` steps.
 */
export const PressKeySchema = z.enum([
  'back',
  'home',
  'recents',
  'notifications',
  'quick_settings',
]);
export type PressKey = z.infer<typeof PressKeySchema>;

/**
 * Declarative step schema for `phone_start_workflow` (discriminated on `"action"`).
 */
export const WorkflowStepSchema = z.discriminatedUnion('action', [
  z.object({
    action: z.literal('launch_app'),
    packageName: z.string().min(1).optional(),
    appName: z.string().min(1).optional(),
  }),
  z.object({
    action: z.literal('wait_for_text'),
    text: z.string().min(1),
    timeoutMs: z.number().int().min(100).max(30000).optional(),
  }),
  z.object({
    action: z.literal('tap_text'),
    text: z.string().min(1),
    index: z.number().int().min(0).optional(),
  }),
  z.object({
    action: z.literal('tap'),
    x: z.number().nonnegative(),
    y: z.number().nonnegative(),
    durationMs: z.number().int().min(1).max(2000).optional(),
  }),
  z.object({
    action: z.literal('swipe'),
    startX: z.number().nonnegative(),
    startY: z.number().nonnegative(),
    endX: z.number().nonnegative(),
    endY: z.number().nonnegative(),
    durationMs: z.number().int().min(100).max(2000).optional(),
  }),
  z.object({
    action: z.literal('input_text'),
    text: z.string(),
    resourceId: z.string().min(1).optional(),
    clearFirst: z.boolean().optional(),
  }),
  z.object({
    action: z.literal('press_key'),
    key: PressKeySchema,
  }),
  z.object({
    action: z.literal('sleep'),
    durationMs: z.number().int().min(0).max(15000),
  }),
]);
export type WorkflowStep = z.infer<typeof WorkflowStepSchema>;

/* -------------------------------------------------------------------------- */
/* MCP Tool Input Schemas (covering all 14 MCP tools)                         */
/* -------------------------------------------------------------------------- */

export const ListDevicesInputSchema = z.object({});
export type ListDevicesInput = z.infer<typeof ListDevicesInputSchema>;

export const DeviceTargetInputSchema = z.object({
  deviceId: z.string().min(1).optional(),
});
export type DeviceTargetInput = z.infer<typeof DeviceTargetInputSchema>;

export const ListAppsInputSchema = z.object({
  query: z.string().optional(),
  includeSystem: z.boolean().default(false),
  deviceId: z.string().min(1).optional(),
});
export type ListAppsInput = z.infer<typeof ListAppsInputSchema>;

export const LaunchAppInputSchema = z.object({
  packageName: z.string().min(1).optional(),
  appName: z.string().min(1).optional(),
  deviceId: z.string().min(1).optional(),
});
export type LaunchAppInput = z.infer<typeof LaunchAppInputSchema>;

export const UiTreeInputSchema = z.object({
  maxDepth: z.number().int().min(1).max(30).default(18),
  maxNodes: z.number().int().min(10).max(400).default(220),
  onlyInteractiveOrText: z.boolean().default(true),
  deviceId: z.string().min(1).optional(),
});
export type UiTreeInput = z.infer<typeof UiTreeInputSchema>;

export const ScreenshotInputSchema = z.object({
  maxWidth: z.number().int().min(240).max(1440).default(720),
  quality: z.number().int().min(20).max(95).default(65),
  deviceId: z.string().min(1).optional(),
});
export type ScreenshotInput = z.infer<typeof ScreenshotInputSchema>;

export const TapInputSchema = z.object({
  x: z.number().nonnegative(),
  y: z.number().nonnegative(),
  durationMs: z.number().int().min(1).max(2000).default(60),
  deviceId: z.string().min(1).optional(),
});
export type TapInput = z.infer<typeof TapInputSchema>;

export const TapElementInputSchema = z.object({
  text: z.string().min(1).optional(),
  desc: z.string().min(1).optional(),
  resourceId: z.string().min(1).optional(),
  index: z.number().int().min(0).default(0),
  deviceId: z.string().min(1).optional(),
});
export type TapElementInput = z.infer<typeof TapElementInputSchema>;

export const SwipeInputSchema = z.object({
  startX: z.number().nonnegative(),
  startY: z.number().nonnegative(),
  endX: z.number().nonnegative(),
  endY: z.number().nonnegative(),
  durationMs: z.number().int().min(100).max(2000).default(320),
  deviceId: z.string().min(1).optional(),
});
export type SwipeInput = z.infer<typeof SwipeInputSchema>;

export const InputTextInputSchema = z.object({
  text: z.string(),
  resourceId: z.string().min(1).optional(),
  clearFirst: z.boolean().default(false),
  deviceId: z.string().min(1).optional(),
});
export type InputTextInput = z.infer<typeof InputTextInputSchema>;

export const PressKeyInputSchema = z.object({
  key: PressKeySchema,
  deviceId: z.string().min(1).optional(),
});
export type PressKeyInput = z.infer<typeof PressKeyInputSchema>;

export const StartWorkflowInputSchema = z.object({
  steps: z.array(WorkflowStepSchema).min(1).max(20),
  stopOnError: z.boolean().default(true),
  waitMs: z.number().int().min(0).max(15000).default(10000),
  deviceId: z.string().min(1).optional(),
});
export type StartWorkflowInput = z.infer<typeof StartWorkflowInputSchema>;

export const WorkflowStatusInputSchema = z.object({
  workflowId: z.string().min(1),
  deviceId: z.string().min(1).optional(),
});
export type WorkflowStatusInput = z.infer<typeof WorkflowStatusInputSchema>;
