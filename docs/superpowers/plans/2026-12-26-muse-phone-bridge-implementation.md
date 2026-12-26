# Muse Phone Bridge Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a complete two-part Meta Muse Android control plugin (`gateway/` Node.js Streamable HTTP MCP Server + `android-app/` Kotlin Accessibility Companion App) enabling mobile Meta Muse to inspect UI trees, take screenshots, dispatch gestures, launch apps, and run safe bounded workflows on an Android 11+ phone over an outbound WebSocket tunnel.

**Architecture:** The Android companion app connects outbound via authenticated WebSocket (`WSS /ws/device`) to the Node.js gateway, enforcing a persisted Emergency Stop latch, multi-window whole-package protection, and a floating emergency-stop pill. The gateway exposes an authenticated MCP Streamable HTTP endpoint (`POST/GET/DELETE /mcp`) with stateful `Mcp-Session-Id` support (and optional stateless fallback) for Meta Muse's Custom Connector, serializing UI-mutating RPCs per device and running multi-step workflows asynchronously to stay well within cloud HTTP timeout limits.

**Tech Stack:**
- Gateway (`gateway/`): Node.js 26, TypeScript, Express, `@modelcontextprotocol/sdk`, `ws`, `zod`, `tsx`, `node:test`
- Android App (`android-app/`): Kotlin, Jetpack Compose (Material 3), `AccessibilityService`, `OkHttp` WebSocket, `kotlinx.serialization`, `minSdk = 30`, `targetSdk = 35`, JDK 17 + Gradle CI
- Deploy (`deploy/`, `.github/workflows/`): Docker + Caddy (HTTPS), Cloudflare Tunnel (`cloudflared`) quick-start, GitHub Actions APK build

**Spec:** `docs/superpowers/specs/2026-12-26-muse-phone-bridge-design.md`

## Global Constraints

- Android minimum SDK: `minSdk = 30` (Android 11+), `targetSdk = 35`, CI JDK `17` (`android-app/` builds and JUnit tests run in GitHub Actions because the local Windows host lacks Android SDK/Gradle).
- Gateway runtime: Node.js `v26.15.0+` TypeScript ESM; dependencies strictly `@modelcontextprotocol/sdk`, `express`, `ws`, `zod` (plus `@types/*`, `tsx`, `typescript` devDeps).
- Dual isolated auth tokens in `.env`: `MCP_AUTH_TOKEN` (Muse -> Gateway) and `DEVICE_AUTH_TOKEN` (Phone -> Gateway), always compared with `crypto.timingSafeEqual`; never expose tokens or device IDs on `GET /healthz`.
- MCP transport: stateful Streamable HTTP (`POST/GET/DELETE /mcp` with `Mcp-Session-Id`, 30-minute idle session TTL) by default, with `MCP_STATELESS=true` switch; `GET /healthz` returns `{ ok: true, onlineDevices }`.
- Workflow & screenshot bounds: `phone_start_workflow` max `20` steps, default `waitMs = 10000` (max `15000`), total workflow timeout `90000` ms; `phone_screenshot` default `maxWidth = 720`, `quality = 65` JPEG, hard base64 cap `240 * 1024` bytes, >=700ms capture throttle, always closing `HardwareBuffer`.
- UI tree pruning bounds: `maxDepth = 18`, `maxNodes = 220`, `onlyInteractiveOrText = true` default; `phone_swipe` `durationMs` clamped to `100..2000` ms.
- Safety invariants: Emergency Stop sets `isAborted = true` and persists `isLocked = true` in `SharedPreferences` (`LOCKED_BY_USER` for all tools except `phone_status` & `phone_list_devices`; unlock only via local phone button); whole-package protection scans all visible non-system windows in `AccessibilityService.windows`; `com.musebridge.agent` is permanently un-editable/protected; notification has two separate buttons (`急停锁定 / 恢复控制` and `断开连接`); local audit log retains the latest `200` entries.
- No ad-watching/VIP-farming, paywall/CAPTCHA/anti-bot bypass, root, or Xposed logic anywhere in codebase or examples.

## Review Focus

1. **Split-screen / PiP / overlay hiding a protected app behind an unprotected active window:** `SafetyPolicyManager` must fail-closed (`PROTECTED_PACKAGE`) if *any* visible non-system-bar/IME window in `service.windows` matches the protected set, even when `rootInActiveWindow` is an unprotected app. *(Pinned by test in Task 6)*
2. **Concurrent MCP calls or phone drop mid-RPC:** `DeviceHub` must serialize per-device RPCs cleanly (releasing the mutex even on rejection/timeout) and immediately reject all in-flight RPCs if the device WebSocket closes. *(Pinned by test in Task 2)*
3. **Auth timing/length mismatches & invalid/expired `Mcp-Session-Id`:** Auth middleware must return `401` safely for unequal-length tokens without throwing in `timingSafeEqual`; `POST/GET/DELETE /mcp` with unknown/expired session IDs must return `404` cleanly. *(Pinned by test in Task 3)*
4. **Screenshot throttle (`<700ms`) & oversized payload (`>240 KB` base64):** `ScreenCapturer` must enforce >=700ms throttling, close `HardwareBuffer` in `finally`, and automatically downscale/reduce JPEG quality once when encoded base64 exceeds `240 * 1024` bytes. *(Pinned by test in Task 7)*
5. **Emergency Stop triggered mid-workflow & across app restart:** `WorkflowRunner` must stop before executing the next step (`ABORTED_BY_USER`/`LOCKED_BY_USER`), `LockStateStore` must persist `lockedByUser = true` across service recreation, and only `phone_status`/`phone_list_devices` remain accessible while locked. *(Pinned by tests in Task 6 & Task 8)*

---

## File Structure

### Subsystem A: Gateway & Deployment (`gateway/`, `deploy/`)
- `gateway/package.json` — ESM package manifest, scripts (`build`, `test`, `start`, `dev`, `pair`), dependencies
- `gateway/tsconfig.json` — strict TypeScript configuration targeting NodeNext/ES2023
- `gateway/.env.example` — `PORT`, `HOST`, `MCP_AUTH_TOKEN`, `MCP_API_KEY_HEADER`, `DEVICE_AUTH_TOKEN`, `MCP_STATELESS`, `PUBLIC_BASE_URL`
- `gateway/src/protocol.ts` — shared Zod schemas and TS types for JSON-RPC frames, error codes, 14 MCP tool inputs, and 8 workflow step variants
- `gateway/src/auth.ts` — constant-time token comparison (`timingSafeEqual`) & Express/WebSocket auth helpers
- `gateway/src/deviceHub.ts` — WebSocket server (`/ws/device`), connected device registry, 25s/60s heartbeat, per-device FIFO mutex, pending RPC map with timeout & disconnect rejection
- `gateway/src/mcpServer.ts` — MCP tool registration (`McpServer`), `StreamableHTTPServerTransport` session store (30-min idle reaper + stateless mode), latest screenshot cache (`musebridge://screenshots/latest`)
- `gateway/src/index.ts` — Express app bootstrap (`POST/GET/DELETE /mcp`, `GET /healthz`), HTTP upgrade delegation to `DeviceHub`, graceful shutdown
- `gateway/src/cli/pair.ts` — generates `{ wsUrl, deviceId, deviceToken }` pairing JSON & prints Meta Muse Custom Connector instructions
- `gateway/tests/*.test.ts` — `node:test` suites covering protocol validation, auth, `DeviceHub` concurrency/heartbeat, stateful+stateless MCP HTTP routes, and full Gateway<->MockPhone E2E flow
- `deploy/Dockerfile`, `deploy/docker-compose.yml`, `deploy/Caddyfile.example`, `deploy/cloudflared-quickstart.md`, `README.md`

### Subsystem B: Android Companion App & CI (`android-app/`, `.github/workflows/`)
- `.github/workflows/build-android-apk.yml` — JDK 17 CI running `./gradlew testDebugUnitTest assembleDebug` (via `gradle/actions/setup-gradle`) and uploading `app-debug.apk`
- `android-app/settings.gradle.kts`, `android-app/build.gradle.kts`, `android-app/gradle/wrapper/gradle-wrapper.properties`, `android-app/gradle.properties`, `android-app/app/build.gradle.kts`
- `android-app/app/src/main/AndroidManifest.xml`, `res/xml/accessibility_service_config.xml`, `res/values/strings.xml`, `res/values/themes.xml`
- `android-app/app/src/main/java/com/musebridge/agent/protocol/BridgeProtocol.kt` — Kotlin `@Serializable` models matching `gateway/src/protocol.ts`
- `android-app/app/src/main/java/com/musebridge/agent/safety/LockStateStore.kt` — persisted `SharedPreferences` lock & abort state
- `android-app/app/src/main/java/com/musebridge/agent/safety/SafetyPolicyManager.kt` — permanent self-protection (`com.musebridge.agent`), editable defaults, visible-window package scanning (`service.windows`)
- `android-app/app/src/main/java/com/musebridge/agent/safety/AuditLogStore.kt` — ring-buffered JSON persistence of latest 200 tool calls
- `android-app/app/src/main/java/com/musebridge/agent/accessibility/UiTreeExtractor.kt` — recursive node pruner (depth <=18, nodes <=220, visible & interactive/text filter)
- `android-app/app/src/main/java/com/musebridge/agent/accessibility/ScreenCapturer.kt` — API 30+ `takeScreenshot`, >=700ms throttle, `HardwareBuffer.close()`, JPEG resize & `<=240 KB` base64 step-down
- `android-app/app/src/main/java/com/musebridge/agent/accessibility/GestureExecutor.kt` — coordinate bounds check, tap/swipe dispatch (`durationMs` clamped 100..2000), node `ACTION_CLICK` / fallback tap, `ACTION_SET_TEXT`, `performGlobalAction`
- `android-app/app/src/main/java/com/musebridge/agent/accessibility/MuseAccessibilityService.kt` — binds `AccessibilityService` lifecycle, foreground package tracking, exposes safe execution facade
- `android-app/app/src/main/java/com/musebridge/agent/network/WorkflowRunner.kt` — bounded async workflow runner (<=20 steps, <=90s, step-level abort & lock checks, status store)
- `android-app/app/src/main/java/com/musebridge/agent/network/RpcDispatcher.kt` — maps incoming gateway RPC methods to safety checks, accessibility actions, audit logging, and workflow runner
- `android-app/app/src/main/java/com/musebridge/agent/network/GatewayWebSocketClient.kt` — OkHttp WSS client with exponential backoff & clean disconnect
- `android-app/app/src/main/java/com/musebridge/agent/service/BridgeForegroundService.kt` — persistent foreground notification with split `急停锁定 / 恢复控制` and `断开连接` actions
- `android-app/app/src/main/java/com/musebridge/agent/service/FloatingStopOverlay.kt` — `SYSTEM_ALERT_WINDOW` pill showing active/locked state with one-tap Emergency Stop / Unlock
- `android-app/app/src/main/java/com/musebridge/agent/ui/*.kt` — Jetpack Compose screens (`MainActivity`, pairing config importer, permission & battery checklist, protected apps manager, audit log viewer)
- `android-app/app/src/test/java/com/musebridge/agent/*.kt` — JVM unit tests for protocol, safety policy, lock persistence, UI tree pruning, screenshot size cap, and workflow runner

---

### Task 1: Gateway Scaffolding, Config, Auth & Wire Protocol

**Files:**
- Create: `gateway/package.json`
- Create: `gateway/tsconfig.json`
- Create: `gateway/.env.example`
- Create: `gateway/src/protocol.ts`
- Create: `gateway/src/auth.ts`
- Test: `gateway/tests/protocol-auth.test.ts`

**Interfaces:**
- Produces (`gateway/src/protocol.ts`):
  - `BRIDGE_ERROR_CODES`: `readonly ['LOCKED_BY_USER', 'ABORTED_BY_USER', 'PROTECTED_PACKAGE', 'SERVICE_DISABLED', 'TIMEOUT', 'INVALID_PARAMS', 'INTERNAL', 'DEVICE_OFFLINE']`
  - `BridgeErrorCode`, `RpcRequest`, `RpcResponse`, `DeviceInfo`, `DeviceStatusPayload`
  - `WorkflowStepSchema` (discriminated union of `launch_app | wait_for_text | tap_text | tap | swipe | input_text | press_key | sleep`)
  - `StartWorkflowInputSchema` (max 20 steps, `waitMs` 0..15000 default 10000), `SwipeInputSchema` (`durationMs` 100..2000 default 320), `ScreenshotInputSchema` (`maxWidth` 240..1440 default 720, `quality` 20..95 default 65), `UiTreeInputSchema` (`maxDepth` 1..30 default 18, `maxNodes` 10..400 default 220, `onlyInteractiveOrText` default true), `PressKeyInputSchema` (`back | home | recents | notifications | quick_settings`)
- Produces (`gateway/src/auth.ts`):
  - `timingSafeTokenEqual(provided: string | undefined, expected: string): boolean`
  - `extractBearerOrHeaderToken(headers: Record<string, string | string[] | undefined>, customHeader?: string): string | undefined`

- [ ] **Step 1: Initialize `gateway/` package manifest, TypeScript config, and `.env.example`**

Create `gateway/package.json` (`"type": "module"`, scripts `build: "tsc"`, `test: "tsx --test tests/*.test.ts"`, `start: "node dist/index.js"`, `dev: "tsx watch src/index.ts"`, `pair: "tsx src/cli/pair.ts"`), `gateway/tsconfig.json`, and `gateway/.env.example`, then run `npm install` in `gateway/`.

- [ ] **Step 2: Write the failing test in `gateway/tests/protocol-auth.test.ts`**

```ts
import test from 'node:test';
import assert from 'node:assert/strict';
import { StartWorkflowInputSchema, SwipeInputSchema, ScreenshotInputSchema } from '../src/protocol.js';
import { timingSafeTokenEqual, extractBearerOrHeaderToken } from '../src/auth.js';

test('protocol rejects workflow exceeding 20 steps and waitMs > 15000', () => {
  const tooMany = Array.from({ length: 21 }, () => ({ action: 'sleep' as const, durationMs: 100 }));
  assert.equal(StartWorkflowInputSchema.safeParse({ steps: tooMany }).success, false);
  assert.equal(StartWorkflowInputSchema.safeParse({ steps: [{ action: 'sleep', durationMs: 100 }], waitMs: 15001 }).success, false);
  assert.equal(SwipeInputSchema.safeParse({ startX: 10, startY: 10, endX: 20, endY: 200, durationMs: 50 }).success, false);
  assert.equal(ScreenshotInputSchema.parse({}).maxWidth, 720);
  assert.equal(ScreenshotInputSchema.parse({}).quality, 65);
});

test('timingSafeTokenEqual handles unequal lengths safely and extractBearerOrHeaderToken supports Bearer and custom header', () => {
  assert.equal(timingSafeTokenEqual('short', 'much-longer-secret'), false);
  assert.equal(timingSafeTokenEqual('secret-123', 'secret-123'), true);
  assert.equal(extractBearerOrHeaderToken({ authorization: 'Bearer abc123' }), 'abc123');
  assert.equal(extractBearerOrHeaderToken({ 'x-api-key': 'xyz789' }, 'x-api-key'), 'xyz789');
});
```

- [ ] **Step 3: Run test to verify it fails**

Run: `cd gateway && npm test`
Expected: FAIL with module not found for `../src/protocol.js` and `../src/auth.js`.

- [ ] **Step 4: Implement `gateway/src/protocol.ts` and `gateway/src/auth.ts`**

Define all Zod schemas and TS interfaces matching the exact defaults/bounds in `Global Constraints`, and implement constant-time buffer comparison (`Buffer.from(provided)` vs `Buffer.from(expected)` length check before `crypto.timingSafeEqual`) plus case-insensitive Bearer/custom-header extraction.

- [ ] **Step 5: Run test and typecheck to verify pass**

Run: `cd gateway && npx tsc --noEmit && npm test`
Expected: PASS (0 errors, both tests green).

- [ ] **Step 6: Commit**

```bash
git add gateway/package.json gateway/package-lock.json gateway/tsconfig.json gateway/.env.example gateway/src/protocol.ts gateway/src/auth.ts gateway/tests/protocol-auth.test.ts
git commit -m "feat(gateway): add wire protocol schemas and constant-time auth helpers"
```

---

### Task 2: DeviceHub WebSocket Relay, Heartbeat & Per-Device Mutex

**Files:**
- Create: `gateway/src/deviceHub.ts`
- Test: `gateway/tests/device-hub.test.ts`

**Interfaces:**
- Consumes: `RpcRequest`, `RpcResponse`, `DeviceInfo`, `timingSafeTokenEqual`
- Produces (`gateway/src/deviceHub.ts`):
  - `class BridgeRpcError extends Error { readonly code: BridgeErrorCode; constructor(code: BridgeErrorCode, message: string) }`
  - `class DeviceHub`
    - `constructor(options: { deviceAuthToken: string; heartbeatIntervalMs?: number; heartbeatTimeoutMs?: number })`
    - `handleUpgrade(req: IncomingMessage, socket: Duplex, head: Buffer): void`
    - `listDevices(): DeviceInfo[]`
    - `resolveDeviceId(explicitDeviceId?: string): string`
    - `callDevice<T = unknown>(deviceId: string | undefined, method: string, params: Record<string, unknown>, options?: { timeoutMs?: number; serialize?: boolean }): Promise<T>`
    - `close(): Promise<void>`

- [ ] **Step 1: Write the failing test in `gateway/tests/device-hub.test.ts`**

```ts
import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { WebSocket } from 'ws';
import { DeviceHub, BridgeRpcError } from '../src/deviceHub.js';

test('DeviceHub serializes concurrent RPCs per device and rejects pending calls when socket drops', async () => {
  // Start ephemeral HTTP server with DeviceHub upgrade, reject unauthenticated WS (401),
  // connect mock phone with Bearer token + X-Device-Id + X-Device-Name:
  // 1) Fire two serialize:true calls concurrently; assert phone receives 2nd only after replying to 1st,
  //    and verify mutex still releases when 1st rejects with BridgeRpcError('PROTECTED_PACKAGE', ...).
  // 2) Fire an in-flight call, close phone WS abruptly, assert promise rejects promptly with BridgeRpcError('DEVICE_OFFLINE', ...).
});
```

- [ ] **Step 2: Run test to verify it fails**

Run: `cd gateway && npm test`
Expected: FAIL with module not found for `../src/deviceHub.js`.

- [ ] **Step 3: Implement `DeviceHub` in `gateway/src/deviceHub.ts`**

Implement HTTP upgrade auth (`timingSafeTokenEqual` against `deviceAuthToken`, requiring non-empty `X-Device-Id`, responding `401` on invalid auth and closing raw socket), active device tracking (replacing stale connection with same `deviceId`), 25s ping / 60s pong timeout check, per-device FIFO promise chain mutex when `serialize !== false` (using `try/finally` so rejections never wedge the queue), single-device default resolution in `resolveDeviceId`, and immediate pending-RPC cleanup on WebSocket close.

- [ ] **Step 4: Run test to verify it passes**

Run: `cd gateway && npx tsc --noEmit && npm test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add gateway/src/deviceHub.ts gateway/tests/device-hub.test.ts
git commit -m "feat(gateway): implement DeviceHub WebSocket relay, mutex, and heartbeat"
```

---

### Task 3: MCP Streamable HTTP Server, All 14 Tools & Express Entrypoint

**Files:**
- Create: `gateway/src/mcpServer.ts`
- Create: `gateway/src/index.ts`
- Test: `gateway/tests/mcp-http.test.ts`

**Interfaces:**
- Consumes: `DeviceHub`, `BridgeRpcError`, schemas from `protocol.ts`, `extractBearerOrHeaderToken`, `timingSafeTokenEqual`
- Produces (`gateway/src/mcpServer.ts`):
  - `createPhoneMcpServer(hub: DeviceHub, latestScreenshots: Map<string, { mimeType: string; data: string; updatedAt: string }>): McpServer`
  - `createMcpHttpRouter(options: { hub: DeviceHub; stateless: boolean; sessionTtlMs?: number }): express.Router`
- Produces (`gateway/src/index.ts`):
  - `createGatewayApp(config: GatewayConfig): { app: express.Express; hub: DeviceHub; close: () => Promise<void> }`
  - `loadConfigFromEnv(): GatewayConfig`

- [ ] **Step 1: Write the failing test in `gateway/tests/mcp-http.test.ts`**

```ts
import test from 'node:test';
import assert from 'node:assert/strict';
import { createGatewayApp } from '../src/index.js';

test('Gateway enforces Bearer auth (including length mismatch), exposes /healthz without secrets, supports stateful Mcp-Session-Id & 404 on unknown session, and supports stateless fallback', async () => {
  // 1) GET /healthz returns 200 { ok: true, onlineDevices: 0 }
  // 2) POST /mcp without token or wrong-length token returns 401
  // 3) Stateful mode: POST /mcp initialize returns 200 with Mcp-Session-Id header;
  //    tools/list with that session ID returns all 14 tool names (phone_list_devices, phone_status,
  //    phone_list_apps, phone_launch_app, phone_get_ui_tree, phone_screenshot, phone_tap,
  //    phone_tap_element, phone_swipe, phone_input_text, phone_press_key,
  //    phone_start_workflow, phone_workflow_status, phone_abort);
  //    POST /mcp with unknown Mcp-Session-Id returns 404; DELETE /mcp cleans up session.
  // 4) Stateless mode (MCP_STATELESS=true): POST /mcp tools/list succeeds without Mcp-Session-Id; GET /mcp returns 405.
});
```

- [ ] **Step 2: Run test to verify it fails**

Run: `cd gateway && npm test`
Expected: FAIL with module not found for `../src/index.js`.

- [ ] **Step 3: Implement `gateway/src/mcpServer.ts` and `gateway/src/index.ts`**

Register all 14 tools using `@modelcontextprotocol/sdk` (`McpServer` + Zod schemas), register resource `musebridge://screenshots/latest`, return structured MCP errors (`isError: true`) when `BridgeRpcError` is caught (`LOCKED_BY_USER`, `PROTECTED_PACKAGE`, etc.), pass `serialize: false` for read/control-bypass calls (`phone_status`, `phone_workflow_status`, `phone_abort`), configure `StreamableHTTPServerTransport` in stateful mode (`sessionIdGenerator: () => randomUUID()`, session map with 30-min idle reaper, `POST`/`GET`/`DELETE /mcp`) or stateless mode (`sessionIdGenerator: undefined`, `GET`/`DELETE` returning `405`), and wire Express `POST/GET/DELETE /mcp` auth middleware + `/ws/device` HTTP upgrade + `/healthz`.

- [ ] **Step 4: Run test to verify it passes**

Run: `cd gateway && npx tsc --noEmit && npm test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add gateway/src/mcpServer.ts gateway/src/index.ts gateway/tests/mcp-http.test.ts
git commit -m "feat(gateway): add Streamable HTTP MCP server with 14 phone control tools"
```

---

### Task 4: Gateway Pairing CLI, E2E Mock-Phone Verification & Deployment Files

**Files:**
- Create: `gateway/src/cli/pair.ts`
- Create: `deploy/Dockerfile`
- Create: `deploy/docker-compose.yml`
- Create: `deploy/Caddyfile.example`
- Create: `deploy/cloudflared-quickstart.md`
- Create: `README.md`
- Test: `gateway/tests/e2e-mock-phone.test.ts`

**Interfaces:**
- Consumes: `createGatewayApp` (`gateway/src/index.ts`)
- Produces (`gateway/src/cli/pair.ts`):
  - `buildPairingBundle(options: { publicBaseUrl: string; deviceAuthToken: string; mcpAuthToken: string; deviceId?: string }): { androidAppConfig: { wsUrl: string; deviceId: string; deviceToken: string }; museConnector: { transport: 'streamable_http'; url: string; bearerToken: string } }`

- [ ] **Step 1: Write the failing test in `gateway/tests/e2e-mock-phone.test.ts`**

```ts
import test from 'node:test';
import assert from 'node:assert/strict';
import { WebSocket } from 'ws';
import { createGatewayApp } from '../src/index.js';
import { buildPairingBundle } from '../src/cli/pair.js';

test('E2E: Muse MCP client calls phone_screenshot (ImageContent), phone_start_workflow (async running -> status completed), and phone_abort -> LOCKED_BY_USER while phone_status remains readable', async () => {
  // Spin up gateway + mock phone WS client implementing screenshot, start_workflow, workflow_status, abort, status.
  // Verify full MCP tool flow returns image block, async workflowId on slow workflow, and LOCKED_BY_USER enforcement.
  // Also assert buildPairingBundle converts https://host -> wss://host/ws/device and https://host/mcp.
});
```

- [ ] **Step 2: Run test to verify it fails**

Run: `cd gateway && npm test`
Expected: FAIL with module not found for `../src/cli/pair.js`.

- [ ] **Step 3: Implement `gateway/src/cli/pair.ts`, `deploy/*`, and `README.md`**

Implement `buildPairingBundle` & CLI printer (masking or warning when printing secrets to terminal, generating clean copy-pasteable JSON for the Android app), write multi-stage `deploy/Dockerfile`, `deploy/docker-compose.yml` (Gateway + Caddy), `deploy/Caddyfile.example`, `deploy/cloudflared-quickstart.md`, and root `README.md` (with Muse Custom Connector instructions and workspace setup notes).

- [ ] **Step 4: Run full gateway build, tests, and CLI smoke test**

Run: `cd gateway && npm run build && npm test && node dist/cli/pair.js --url https://example.trycloudflare.com --device-token demo-dev --mcp-token demo-mcp`
Expected: Build exits 0, all tests in `gateway/tests/*.test.ts` pass, CLI prints valid pairing JSON.

- [ ] **Step 5: Commit**

```bash
git add gateway/src/cli/pair.ts gateway/tests/e2e-mock-phone.test.ts deploy/ README.md
git commit -m "feat(deploy): add pairing CLI, Docker/Caddy/cloudflared deployment, and E2E test"
```

---

### Task 5: Android Gradle Project Scaffolding, Manifest & GitHub Actions APK CI

**Files:**
- Create: `android-app/settings.gradle.kts`
- Create: `android-app/build.gradle.kts`
- Create: `android-app/gradle.properties`
- Create: `android-app/gradle/wrapper/gradle-wrapper.properties`
- Create: `android-app/app/build.gradle.kts`
- Create: `android-app/app/src/main/AndroidManifest.xml`
- Create: `android-app/app/src/main/res/xml/accessibility_service_config.xml`
- Create: `android-app/app/src/main/res/values/strings.xml`
- Create: `android-app/app/src/main/res/values/themes.xml`
- Create: `android-app/app/src/main/java/com/musebridge/agent/protocol/BridgeProtocol.kt`
- Create: `android-app/app/src/test/java/com/musebridge/agent/BridgeProtocolTest.kt`
- Create: `.github/workflows/build-android-apk.yml`

**Interfaces:**
- Produces (`BridgeProtocol.kt`):
  - `BridgeErrorCodes`, `RpcRequest`, `RpcResponse`, `RpcErrorPayload`, `WorkflowStep` (sealed hierarchy matching gateway `WorkflowStepSchema`), `DeviceInfoPayload`, `UiNodeDto`

- [ ] **Step 1: Create Gradle project files, AndroidManifest, Accessibility XML, and `.github/workflows/build-android-apk.yml`**

Configure `minSdk = 30`, `targetSdk = 35`, `compileSdk = 35`, Compose BOM + Material 3 + OkHttp + `kotlinx-serialization-json` + `kotlinx-coroutines-android`, JUnit4 + MockK/Robolectric or pure JVM dependencies, manifest permissions (`INTERNET`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`, `SYSTEM_ALERT_WINDOW`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `QUERY_ALL_PACKAGES`), Accessibility XML (`canPerformGestures="true"`, `canRetrieveWindowContent="true"`, `canTakeScreenshot="true"`, `flagDefault|flagRetrieveInteractiveWindows`), and GitHub Actions workflow using `actions/checkout@v4`, `actions/setup-java@v4` (`java-version: '17'`), `gradle/actions/setup-gradle@v4` (`gradle-version: '8.11.1'`, running `gradle testDebugUnitTest assembleDebug` in `android-app/`) + `actions/upload-artifact@v4`.

- [ ] **Step 2: Write `BridgeProtocol.kt` and JVM unit test `BridgeProtocolTest.kt`**

Assert round-trip `kotlinx.serialization` JSON decoding/encoding of all 8 `WorkflowStep` action variants and `RpcRequest`/`RpcResponse` frames matching `gateway/src/protocol.ts`.

- [ ] **Step 3: Validate XML/JSON/YAML syntax locally**

Run PowerShell XML parser check on `AndroidManifest.xml`, `accessibility_service_config.xml`, `strings.xml`, `themes.xml` and inspect `.github/workflows/build-android-apk.yml`.
Expected: All XML files parse cleanly with 0 syntax errors. *(Note: Gradle/Android SDK build and JUnit execution run in GitHub Actions CI, as the local Windows host lacks Android SDK/Gradle.)*

- [ ] **Step 4: Commit**

```bash
git add android-app/ .github/workflows/build-android-apk.yml
git commit -m "chore(android): scaffold Kotlin Compose project, protocol models, and APK CI"
```

---

### Task 6: Android SafetyPolicyManager, Persisted LockStateStore & AuditLogStore

**Files:**
- Create: `android-app/app/src/main/java/com/musebridge/agent/safety/LockStateStore.kt`
- Create: `android-app/app/src/main/java/com/musebridge/agent/safety/SafetyPolicyManager.kt`
- Create: `android-app/app/src/main/java/com/musebridge/agent/safety/AuditLogStore.kt`
- Test: `android-app/app/src/test/java/com/musebridge/agent/SafetyPolicyManagerTest.kt`

**Interfaces:**
- Produces (`LockStateStore.kt`):
  - `interface KeyValueStore` (thin abstraction over `SharedPreferences` for pure JVM unit tests)
  - `class LockStateStore(store: KeyValueStore)` with `val isLockedFlow: StateFlow<Boolean>`, `fun isLocked(): Boolean`, `fun triggerEmergencyLock()`, `fun unlockByUser()`, `val isAborted: AtomicBoolean`, `fun clearAbortForManualUnlock()`
- Produces (`SafetyPolicyManager.kt`):
  - `object DefaultProtectedPackages` (`SELF_PACKAGE = "com.musebridge.agent"`, `EDITABLE_DEFAULTS`: banking/payment/Alipay/WeChat/password-managers/`com.android.settings`/package-installer/permission-controller)
  - `class SafetyPolicyManager(store: KeyValueStore)` with `fun getProtectedPackages(): Set<String>`, `fun setPackageProtected(pkg: String, protected: Boolean)` (no-op/returns false if `pkg == SELF_PACKAGE`), `fun evaluateWindows(visibleAppPackages: List<String>, action: GuardedAction): SafetyVerdict` (`Allowed | Blocked(code, reason)`)
- Produces (`AuditLogStore.kt`):
  - `data class AuditEntry(val timestampMs: Long, val method: String, val summary: String, val outcome: String, val durationMs: Long)`
  - `class AuditLogStore(store: KeyValueStore, maxEntries: Int = 200)` with `fun append(entry: AuditEntry)`, `fun list(): List<AuditEntry>`, `fun clear()`

- [ ] **Step 1: Write unit tests in `SafetyPolicyManagerTest.kt`**

Test all critical behaviors using an in-memory `KeyValueStore`:
1. `LockStateStore` persists `isLocked = true` across fresh `LockStateStore(sameStore)` instantiation; only `unlockByUser()` clears it.
2. Split-screen / PiP test (`Review Focus #1`): `visibleAppPackages = listOf("com.example.music", "com.eg.android.AlipayGphone")` returns `Blocked("PROTECTED_PACKAGE", ...)` for `READ_UI`, `SCREENSHOT`, `TAP`, `SWIPE`, `INPUT`, and `LAUNCH_APP` — while `GLOBAL_NAV_EXIT` (`home`/`back`) returns `Allowed` when unlocked and `Blocked("LOCKED_BY_USER", ...)` when locked.
3. `com.musebridge.agent` cannot be removed via `setPackageProtected("com.musebridge.agent", false)`, whereas `com.android.settings` can be toggled off by user preference.
4. `AuditLogStore` trims oldest records once >200 entries are appended.

- [ ] **Step 2: Implement `LockStateStore.kt`, `SafetyPolicyManager.kt`, and `AuditLogStore.kt`**

- [ ] **Step 3: Verify syntax/imports locally**

Run Kotlin file inspection / brace & package checks locally (full `./gradlew testDebugUnitTest` executes in Task 5's CI workflow).

- [ ] **Step 4: Commit**

```bash
git add android-app/app/src/main/java/com/musebridge/agent/safety/ android-app/app/src/test/java/com/musebridge/agent/SafetyPolicyManagerTest.kt
git commit -m "feat(android): implement persisted emergency lock, multi-window package guard, and audit log"
```

---

### Task 7: Accessibility Service Core (`UiTreeExtractor`, `ScreenCapturer`, `GestureExecutor`)

**Files:**
- Create: `android-app/app/src/main/java/com/musebridge/agent/accessibility/UiTreeExtractor.kt`
- Create: `android-app/app/src/main/java/com/musebridge/agent/accessibility/ScreenCapturer.kt`
- Create: `android-app/app/src/main/java/com/musebridge/agent/accessibility/GestureExecutor.kt`
- Create: `android-app/app/src/main/java/com/musebridge/agent/accessibility/MuseAccessibilityService.kt`
- Test: `android-app/app/src/test/java/com/musebridge/agent/AccessibilityComponentsTest.kt`

**Interfaces:**
- Produces (`UiTreeExtractor.kt`):
  - `data class RawUiNode(...)` (decoupled abstraction over `AccessibilityNodeInfo` so JVM unit tests run without Android framework mocks)
  - `object UiTreeExtractor { fun extract(root: RawUiNode?, maxDepth: Int = 18, maxNodes: Int = 220, onlyInteractiveOrText: Boolean = true): List<UiNodeDto> }`
- Produces (`ScreenCapturer.kt`):
  - `class ScreenCapturer(minIntervalMs: Long = 700L, maxBase64Bytes: Int = 240 * 1024, ...)`
  - `suspend fun captureJpegBase64(maxWidth: Int = 720, quality: Int = 65): ScreenshotResult` (throttles calls <700ms apart, closes `HardwareBuffer` in `finally`, scales bitmap & steps down JPEG quality/width once if encoded base64 > `240 * 1024` bytes)
- Produces (`GestureExecutor.kt`):
  - `fun clampSwipeDuration(durationMs: Long): Long` (clamps `100..2000`)
  - `suspend fun tap(x: Float, y: Float, durationMs: Long = 60L): Boolean`
  - `suspend fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long = 320L): Boolean`
  - `fun tapElement(root: AccessibilityNodeInfo?, text: String?, desc: String?, resourceId: String?, index: Int): TapElementResult`
  - `fun inputText(root: AccessibilityNodeInfo?, text: String, resourceId: String?, clearFirst: Boolean): Boolean`
- Produces (`MuseAccessibilityService.kt`):
  - Singleton access via `StateFlow<MuseAccessibilityService?>` (`currentInstance`), `visibleAppPackages()` scanning `windows` excluding system bars/IME, `screenSize()`, `performGlobalNavigation(key)`.

- [ ] **Step 1: Write unit tests in `AccessibilityComponentsTest.kt`**

Test pure-JVM components:
1. `UiTreeExtractor` respects `maxDepth = 18`, `maxNodes = 220`, drops invisible/zero-bounds nodes and empty non-interactive containers, and assigns sequential `n0`, `n1` IDs.
2. `ScreenCapturer` JPEG compression helper enforces `<= 240 * 1024` base64 bytes by stepping down quality/width on high-entropy payloads and enforces `>= 700ms` min interval (`Review Focus #4`).
3. `GestureExecutor` clamps swipe duration to `100..2000` and rejects out-of-bounds tap coordinates.

- [ ] **Step 2: Implement `UiTreeExtractor.kt`, `ScreenCapturer.kt`, `GestureExecutor.kt`, and `MuseAccessibilityService.kt`**

- [ ] **Step 3: Commit**

```bash
git add android-app/app/src/main/java/com/musebridge/agent/accessibility/ android-app/app/src/test/java/com/musebridge/agent/AccessibilityComponentsTest.kt
git commit -m "feat(android): implement AccessibilityService UI extractor, throttled screenshotter, and gesture executor"
```

---

### Task 8: WorkflowRunner, RpcDispatcher, WebSocket Client, Foreground Service & Floating Stop Pill

**Files:**
- Create: `android-app/app/src/main/java/com/musebridge/agent/network/WorkflowRunner.kt`
- Create: `android-app/app/src/main/java/com/musebridge/agent/network/RpcDispatcher.kt`
- Create: `android-app/app/src/main/java/com/musebridge/agent/network/GatewayWebSocketClient.kt`
- Create: `android-app/app/src/main/java/com/musebridge/agent/service/BridgeForegroundService.kt`
- Create: `android-app/app/src/main/java/com/musebridge/agent/service/FloatingStopOverlay.kt`
- Test: `android-app/app/src/test/java/com/musebridge/agent/WorkflowAndDispatcherTest.kt`

**Interfaces:**
- Produces (`WorkflowRunner.kt`):
  - `class WorkflowRunner(lockStore: LockStateStore, safetyPolicy: SafetyPolicyManager, executor: StepExecutor)`
  - `fun startWorkflow(steps: List<WorkflowStep>, stopOnError: Boolean, totalTimeoutMs: Long = 90_000L): String`
  - `suspend fun awaitOrSnapshot(workflowId: String, waitMs: Long): WorkflowStatusDto`
  - `fun getStatus(workflowId: String): WorkflowStatusDto?`
  - `fun abortActive()`
- Produces (`RpcDispatcher.kt`):
  - `suspend fun dispatch(request: RpcRequest): RpcResponse` (handles all 14 RPC methods, checks `LockStateStore` + `SafetyPolicyManager`, records to `AuditLogStore`)
- Produces (`GatewayWebSocketClient.kt`):
  - `val connectionState: StateFlow<ConnectionState>` (`DISCONNECTED | CONNECTING | CONNECTED | ERROR(message)`)
  - `fun connect(wsUrl: String, deviceId: String, deviceToken: String)`, `fun disconnect()`
- Produces (`BridgeForegroundService.kt` & `FloatingStopOverlay.kt`):
  - Persistent notification with two distinct `PendingIntent` actions: `ACTION_TOGGLE_LOCK` (`急停锁定` / `恢复控制`) and `ACTION_DISCONNECT` (`断开连接`); overlay pill toggles active/locked UI and triggers `ACTION_TOGGLE_LOCK`.

- [ ] **Step 1: Write unit tests in `WorkflowAndDispatcherTest.kt`**

Test with fake `StepExecutor` (`Review Focus #5`):
1. `WorkflowRunner` rejects `steps.size > 20` (`INVALID_PARAMS`).
2. Triggering `lockStateStore.triggerEmergencyLock()` mid-workflow aborts before executing the next step and sets workflow status to `aborted`/`locked`.
3. `RpcDispatcher` rejects `tap`, `screenshot`, `ui_tree`, `press_key` with `LOCKED_BY_USER` while locked, yet returns `ok: true` with `lockedByUser = true` for `status` and logs each attempt to `AuditLogStore`.

- [ ] **Step 2: Implement `WorkflowRunner.kt`, `RpcDispatcher.kt`, `GatewayWebSocketClient.kt`, `BridgeForegroundService.kt`, and `FloatingStopOverlay.kt`**

- [ ] **Step 3: Commit**

```bash
git add android-app/app/src/main/java/com/musebridge/agent/network/ android-app/app/src/main/java/com/musebridge/agent/service/ android-app/app/src/test/java/com/musebridge/agent/WorkflowAndDispatcherTest.kt
git commit -m "feat(android): add async WorkflowRunner, RpcDispatcher, WSS client, foreground service, and stop overlay"
```

---

### Task 9: Jetpack Compose Control UI & Final Verification

**Files:**
- Create: `android-app/app/src/main/java/com/musebridge/agent/ui/AppStateStore.kt`
- Create: `android-app/app/src/main/java/com/musebridge/agent/ui/MuseBridgeApp.kt`
- Create: `android-app/app/src/main/java/com/musebridge/agent/MainActivity.kt`

**Interfaces:**
- Consumes: `LockStateStore`, `SafetyPolicyManager`, `AuditLogStore`, `GatewayWebSocketClient`, `BridgeForegroundService`, `MuseAccessibilityService`
- Produces: Complete 3-tab Jetpack Compose UI:
  1. **连接与控制（Connect）**：急停锁定醒目状态横幅与本地“恢复控制”解锁按钮、粘贴配对 JSON 一键导入（`wsUrl`, `deviceId`, `deviceToken`）、连接/断开开关、权限与电池优化自检引导卡片（无障碍、悬浮窗、通知、电池白名单）。
  2. **受保护应用（Safety）**：已安装应用列表过滤与保护开关（`com.musebridge.agent` 永久锁定不可关闭，默认保护应用可按需手动切换）。
  3. **操作日志（Audit）**：最近 200 条 Muse 指令审计记录列表与一键清空。

- [ ] **Step 1: Implement `AppStateStore.kt`, `MuseBridgeApp.kt`, and `MainActivity.kt`**

- [ ] **Step 2: Run full local verification suite**

Run:
1. `cd gateway && npm run build && npm test`
2. PowerShell XML validation across all `android-app/app/src/main/res/**/*.xml` and `AndroidManifest.xml`
3. Verify `git status --short` is clean and all spec items map to implemented files.

Expected: Gateway TypeScript build and all `node:test` suites pass; Android XML files validate cleanly; `android-app/` is ready for GitHub Actions `build-android-apk.yml` (push to GitHub or trigger locally once Android SDK + JDK 17 are installed).

- [ ] **Step 3: Commit**

```bash
git add android-app/app/src/main/java/com/musebridge/agent/ui/ android-app/app/src/main/java/com/musebridge/agent/MainActivity.kt
git commit -m "feat(android): add Jetpack Compose UI for pairing, permissions, protected apps, and audit logs"
```
