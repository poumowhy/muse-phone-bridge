# Muse Phone Bridge

[中文文档](#中文文档) | [English Documentation](#english-documentation)

**Muse Phone Bridge** connects **Meta Muse** (via MCP **Streamable HTTP**) to a physical Android device (Android 11 / API 30+) through an authenticated reverse WebSocket relay and an Android Accessibility companion app (**MuseBridge**)—no USB cable, persistent PC ADB connection, Root, or Xposed required.

**Muse Phone Bridge** 通过反向 WebSocket 中继网关与安卓无障碍伴侣 App（**MuseBridge**），让手机端 **Meta Muse**（通过 MCP **Streamable HTTP** 自定义连接器）无需电脑常驻 ADB 连线、无需 Root 即可安全控制实体安卓手机（Android 11 / API 30+）。

```text
[Meta Muse App (Cloud Sandbox / 手机端 Muse)]
        │  HTTPS POST/GET/DELETE /mcp (Streamable HTTP + Bearer / Header Token)
        ▼
[Muse Phone Bridge Gateway (Node.js 26 + TypeScript)]
        ▲  WSS /ws/device (Reverse WebSocket + Device Token + X-Device-Id)
        │
[MuseBridge Android Companion App (Kotlin + AccessibilityService)]
        ├── Multi-window Protected Package Guard (service.windows)
        ├── Latched Emergency Stop + Floating Stop Pill + Split Notification Actions
        ├── Pruned UI Hierarchy (AccessibilityNodeInfo) + Throttled JPEG Screenshot (API 30+)
        └── Gesture Dispatch + Bounded Declarative Workflows + Local Audit Log (200 entries)
```

---

## 中文文档

### 1. 项目结构

```text
muse-phone-bridge/
├── gateway/                          # Node.js 26 + TypeScript Streamable HTTP MCP 网关
│   ├── src/
│   │   ├── index.ts                  # Express 服务入口、鉴权中间件、/healthz
│   │   ├── mcpServer.ts              # 14 个 MCP 工具、截图资源与会话生命周期管理
│   │   ├── deviceHub.ts              # /ws/device 设备注册、25s/60s 心跳、单设备互斥锁
│   │   ├── protocol.ts               # Zod 线协议 Schema 与工具输入校验
│   │   ├── auth.ts                   # 基于 crypto.timingSafeEqual 的常量时间鉴权
│   │   └── cli/pair.ts               # 配对配置生成器（npm run pair）
│   └── tests/                        # node:test 单元测试与端到端模拟设备测试
├── android-app/                      # Kotlin + Jetpack Compose 安卓伴侣 App (minSdk 30 / targetSdk 35)
│   └── app/src/main/java/com/musebridge/agent/
│       ├── protocol/                 # kotlinx.serialization 线协议模型
│       ├── safety/                   # LockStateStore（同步落盘锁）、SafetyPolicyManager、AuditLogStore
│       ├── accessibility/            # UiTreeExtractor、ScreenCapturer、GestureExecutor、MuseAccessibilityService
│       ├── network/                  # WorkflowRunner、RpcDispatcher、GatewayWebSocketClient
│       ├── service/                  # MuseBridgeAppContainer、BridgeForegroundService、FloatingStopOverlay
│       └── ui/                       # AppStateStore、MuseBridgeApp（3 标签页 Compose UI）
├── deploy/                           # Docker / Caddy / Cloudflared 部署配置
│   ├── Dockerfile
│   ├── docker-compose.yml
│   ├── Caddyfile.example
│   └── cloudflared-quickstart.md
├── docs/superpowers/                 # 设计文档与实施计划
└── .github/workflows/
    └── build-android-apk.yml         # GitHub Actions (JDK 17 + Gradle 8.11.1) 自动编译 Debug APK
```

### 2. 安全模型与防误操作设计

1. **双密钥严格隔离**：
   - `MCP_AUTH_TOKEN` 用于验证 Meta Muse 请求 `/mcp`（支持 `Authorization: Bearer` 或可配置的自定义请求头 `MCP_API_KEY_HEADER`）。
   - `DEVICE_AUTH_TOKEN` 用于验证安卓伴侣 App 连接 `/ws/device`。
   - 网关启动时会校验两者**不能相同**，所有比较均使用 `crypto.timingSafeEqual`；`GET /healthz` 仅返回 `{ "ok": true, "onlineDevices": number }`，绝不泄露令牌或设备 ID。
   - 切勿把密钥粘贴到 AI 聊天消息中，仅将 `MCP_AUTH_TOKEN` 填入 Meta Muse 的 **Secure Credentials（安全凭据）** 输入框。
2. **急停即锁定（`LOCKED_BY_USER`）**：
   - 可通过悬浮急停球、通知栏 **“急停锁定”** 按钮或远程 `phone_abort` 触发。
   - 触发后立即中止正在执行的手势或工作流，并将锁定状态**同步持久化**到手机本地 `SharedPreferences`（重启 App 也不会意外解锁）。
   - 锁定期间，所有屏幕读取与控屏工具一律返回 `[LOCKED_BY_USER]`，仅 `phone_status`、`phone_list_devices`、`phone_workflow_status` 和 `phone_abort` 仍可调用。
   - **只能由用户在手机本地**点击 App 首页、悬浮球或通知栏中的 **“恢复控制”** 手动解锁，任何远程 MCP 请求均无法解锁。
   - 通知栏的 **“断开连接”** 按钮为独立操作：点击后会同时中止在途工作流、断开 WebSocket 并关闭前台服务。
3. **全窗口整包保护拦截（`PROTECTED_PACKAGE`）**：
   - 启用 `flagRetrieveInteractiveWindows`，在执行读取控件树、截屏、点击、滑动、输入或启动应用前，扫描屏幕上**所有可见交互窗口**（防御分屏或小窗绕过）；若窗口列表不可用或为空同样按 Fail-Closed（拒绝操作）处理。
   - 默认保护银行/支付/钱包/密码管理器、微信/支付宝、系统设置（`com.android.settings`）、安装器与权限管理包；用户可在 App **“受保护应用”** 标签页按需取消勾选。
   - 伴侣 App 自身（`com.musebridge.agent`）**永久受保护且不可取消**，防止远程指令篡改安全设置或清空日志；悬浮急停球窗口通过专属窗口标识精确豁免，不会误伤自身。
   - 误入受保护应用时，仅 `phone_press_key` 的 `home` / `back` 在未锁定时放行以便退出。
4. **本地审计与受限工作流**：
   - `phone_start_workflow` 最多支持 20 步声明式动作、总执行上限 90 秒；短等待（默认 10 秒，上限 15 秒）未完成即转为后台执行并返回 `workflowId`，配合 `phone_workflow_status` 查询进度，避免云端 HTTP 超时。
   - 本地循环保留最近 200 条指令审计记录（自动脱敏 `input_text` 输入内容与工作流详细参数）。
   - 本项目仅面向个人合法辅助控制与日常通用自动化，不包含任何看广告/刷 VIP、绕过付费/人机验证或 Root/Hook 功能。

### 3. MCP 工具列表（共 14 个工具 + 1 个截图资源）

| 工具 / 资源 | 说明 | 关键参数与默认约束 | 急停锁定时 |
| :--- | :--- | :--- | :--- |
| `phone_list_devices` | 列出在线安卓设备与状态摘要 | 无参数 | **放行** |
| `phone_status` | 查询设备状态、分辨率、锁定态与前台包名（命中保护包会脱敏隐藏） | `deviceId?` | **放行** |
| `phone_list_apps` | 查询手机已安装可启动应用列表 | `query?`, `includeSystem?` (`false`), `deviceId?` | 拒绝 |
| `phone_launch_app` | 按包名或应用名称启动应用（命中受保护列表拒绝） | `packageName?`, `appName?`, `deviceId?`（至少填一项） | 拒绝 |
| `phone_get_ui_tree` | 提取并裁剪当前屏幕无障碍控件树 JSON | `maxDepth` (`1..30`, 默认 `18`), `maxNodes` (`10..400`, 默认 `220`), `onlyInteractiveOrText` (`true`) | 拒绝 |
| `phone_screenshot` | 无障碍截屏并压缩为 JPEG（>=700ms 节流，<=240 KB base64） | `maxWidth` (`240..1440`, 默认 `720`), `quality` (`20..95`, 默认 `65`) | 拒绝 |
| `phone_tap` | 点击屏幕物理坐标 | `x`, `y`, `durationMs` (`1..2000`, 默认 `60`) | 拒绝 |
| `phone_tap_element` | 按文本/描述/资源 ID 查找控件并优先触发无障碍点击 | `text?`, `desc?`, `resourceId?`, `index` (`0`) | 拒绝 |
| `phone_swipe` | 滑动手势 | `startX`, `startY`, `endX`, `endY`, `durationMs` (`100..2000`, 默认 `320`) | 拒绝 |
| `phone_input_text` | 向焦点或指定输入框写入文本 | `text`, `resourceId?`, `clearFirst` (`false`) | 拒绝 |
| `phone_press_key` | 系统导航按键 | `key`: `back \| home \| recents \| notifications \| quick_settings` | 拒绝 |
| `phone_start_workflow` | 异步启动多步声明式操作流（每步前实时重检锁定与保护窗口） | `steps` (`1..20`, `action` 支持 `launch_app \| wait_for_text \| tap_text \| tap \| swipe \| input_text \| press_key \| sleep`), `stopOnError` (`true`), `waitMs` (`0..15000`, 默认 `10000`) | 拒绝 |
| `phone_workflow_status` | 查询指定 `workflowId` 执行状态与分步结果 | `workflowId`, `deviceId?` | **放行** |
| `phone_abort` | 立即中止在途工作流并激活 `LOCKED_BY_USER` 持久化锁定 | `deviceId?` | **放行** |
| `musebridge://screenshots/latest` | MCP Resource：获取最近一次成功缓存的截图 | — | — |

### 4. 网关部署（`gateway/`）

#### 环境变量（`gateway/.env`）

| 变量名 | 默认值 / 示例 | 说明 |
| :--- | :--- | :--- |
| `PORT` | `3000` | HTTP / WebSocket 监听端口 |
| `HOST` | `0.0.0.0` | 监听地址 |
| `MCP_AUTH_TOKEN` | 必填（强随机密钥） | Meta Muse 连接 `/mcp` 的 Bearer / Header 令牌 |
| `MCP_API_KEY_HEADER` | `x-api-key` | 可选替代鉴权请求头名称 |
| `DEVICE_AUTH_TOKEN` | 必填（与上项不同） | 手机端连接 `/ws/device` 的鉴权令牌 |
| `MCP_STATELESS` | `false` | `false` 为有状态 Streamable HTTP（`Mcp-Session-Id` + SSE）；`true` 为无状态模式 |
| `PUBLIC_BASE_URL` | `https://...` | `npm run pair` 默认使用的公网网关地址 |

#### 方式 A：本机 Node.js 26 + Cloudflare Tunnel（快速体验，无需云服务器）

> 需要 **Node.js 26+**（原生使用 `--env-file-if-exists=.env` 读取配置，无需额外安装 `dotenv`）。详细步骤见 [deploy/cloudflared-quickstart.md](deploy/cloudflared-quickstart.md)。

```bash
cd gateway
npm ci
cp .env.example .env
# 编辑 .env，设置互不相同的强随机 MCP_AUTH_TOKEN 与 DEVICE_AUTH_TOKEN，确认 PORT=3000
npm run build
npm start
```

另开终端启动临时公网隧道并生成配对配置：

```bash
cloudflared tunnel --url http://localhost:3000
cd gateway
npm run pair -- --url https://<your-tunnel-domain>.trycloudflare.com
```

#### 方式 B：自有域名 VPS（Docker Compose + Caddy 自动 HTTPS）

```bash
cd deploy
cp Caddyfile.example Caddyfile
# 确保 ../gateway/.env 已配置强密钥且 PORT=3000
GATEWAY_DOMAIN=bridge.yourdomain.com docker compose up -d --build
```

[deploy/Caddyfile.example](deploy/Caddyfile.example) 已针对 MCP Streamable HTTP SSE 配置 `flush_interval -1` 与原生 WebSocket 转发。

### 5. 安卓伴侣 App 编译与手机端配置（`android-app/`）

1. **构建 APK**：
   - 若本地无 Android SDK / Gradle，仓库内置 [.github/workflows/build-android-apk.yml](.github/workflows/build-android-apk.yml)（使用 JDK 17 与 Gradle 8.11.1），推送到 GitHub 或手动触发 **Build Android APK** 工作流后，可在 Actions Artifact 下载 `musebridge-debug-apk`（`app-debug.apk`）。
   - 若本机已安装 JDK 17 与 Android SDK（API 35）：
     ```bash
     cd android-app
     gradle testDebugUnitTest assembleDebug
     ```
2. **手机端初次启用**：
   - 安装 `app-debug.apk`（支持 **Android 11 / API 30+**）。
   - 在 **连接与控制** 页完成四项权限检查：**无障碍服务（必需）**、**悬浮窗（用于悬浮急停球）**、**通知权限**、**忽略电池优化（防止后台断连）**。
   - 点击 **粘贴配对 JSON**，导入 `npm run pair` 输出的 `androidAppConfig`（`{ "wsUrl": "wss://...", "deviceId": "...", "deviceToken": "..." }`），然后点击 **连接网关**。
   - 手机端 Manifest 默认禁用明文传输（`usesCleartextTraffic="false"`），生产环境请使用 `wss://`。

### 6. 在 Meta Muse 中添加 Custom Connector

1. 打开手机端 **Meta Muse** → **Connectors** → **Add Custom Connector**。
2. 传输协议选择 **Streamable HTTP**，URL 填写 `npm run pair` 输出的 `https://<your-gateway-domain>/mcp`。
3. 认证选择 **Bearer Token**，将 `MCP_AUTH_TOKEN` **仅填入 Meta Muse 的安全凭据（Secure Credentials）弹窗**中。
4. 切回桌面或非受保护应用后，可以向 Muse 下达日常指令测试，例如：
   - *“查看我手机最新的通知栏消息并汇总。”*
   - *“打开手机上的时钟应用，看看现在设了哪些闹钟。”*
   - *“打开计算器并查看当前屏幕内容。”*
   > 提示：`com.android.settings`（系统设置）默认处于受保护列表中，会返回 `[PROTECTED_PACKAGE]`；如需让 Muse 协助调整系统设置，请先在 **受保护应用** 标签页中手动取消勾选。

### 7. 测试与开发验证

```bash
# Gateway 编译与全套单元测试 + E2E 模拟设备测试
cd gateway
npm run build
npm test

# Android 单元测试（需 JDK 17 + Android SDK 或在 GitHub Actions 中运行）
cd ../android-app
gradle testDebugUnitTest
```

---

## English Documentation

### 1. Repository Layout

```text
muse-phone-bridge/
├── gateway/                          # Node.js 26 + TypeScript Streamable HTTP MCP gateway
│   ├── src/
│   │   ├── index.ts                  # Express entrypoint, auth middleware, /healthz
│   │   ├── mcpServer.ts              # 14 MCP tools, screenshot resource, session lifecycle
│   │   ├── deviceHub.ts              # /ws/device registry, 25s/60s heartbeat, per-device mutex
│   │   ├── protocol.ts               # Zod wire schemas and tool input validation
│   │   ├── auth.ts                   # Constant-time auth helpers (crypto.timingSafeEqual)
│   │   └── cli/pair.ts               # Pairing JSON & connector snippet generator (npm run pair)
│   └── tests/                        # node:test unit and E2E mock-phone integration suites
├── android-app/                      # Kotlin + Jetpack Compose companion app (minSdk 30 / targetSdk 35)
│   └── app/src/main/java/com/musebridge/agent/
│       ├── protocol/                 # kotlinx.serialization wire DTOs
│       ├── safety/                   # LockStateStore (sync commit), SafetyPolicyManager, AuditLogStore
│       ├── accessibility/            # UiTreeExtractor, ScreenCapturer, GestureExecutor, MuseAccessibilityService
│       ├── network/                  # WorkflowRunner, RpcDispatcher, GatewayWebSocketClient
│       ├── service/                  # MuseBridgeAppContainer, BridgeForegroundService, FloatingStopOverlay
│       └── ui/                       # AppStateStore, MuseBridgeApp (3-tab Compose UI)
├── deploy/                           # Docker, Caddy, and Cloudflared deployment guides
└── .github/workflows/
    └── build-android-apk.yml         # GitHub Actions CI (JDK 17 + Gradle 8.11.1) Debug APK builder
```

### 2. Security & Safety Model

1. **Dual Isolated Credentials**:
   - `MCP_AUTH_TOKEN` authenticates Meta Muse against `/mcp` (`Authorization: Bearer` or optional `MCP_API_KEY_HEADER`).
   - `DEVICE_AUTH_TOKEN` authenticates the Android phone against `/ws/device`.
   - Startup refuses identical `MCP_AUTH_TOKEN` and `DEVICE_AUTH_TOKEN` values; all checks use `crypto.timingSafeEqual`. `GET /healthz` returns only `{ "ok": true, "onlineDevices": number }` with no secrets or device IDs.
   - Never paste tokens into AI chat prompts—enter `MCP_AUTH_TOKEN` solely in Meta Muse's **Secure Credentials** prompt.
2. **Latched Emergency Stop (`LOCKED_BY_USER`)**:
   - Triggered by tapping the floating emergency-stop pill, the notification **"急停锁定"** button, or calling `phone_abort`.
   - Immediately halts active gestures/workflows and synchronously commits the lock state (`SharedPreferences.commit()`) so process restarts cannot silently unlock the device.
   - While locked, all screen-reading and UI-mutating tools reject with `[LOCKED_BY_USER]`; only `phone_status`, `phone_list_devices`, `phone_workflow_status`, and `phone_abort` remain accessible.
   - Unlocking is **strictly local** on the phone (in-app button, floating pill, or notification **"恢复控制"** action).
   - Disconnecting (**"断开连接"**) is a separate notification action that aborts any active workflow, closes the WebSocket, hides the pill, and stops the foreground service.
3. **Whole-Package Multi-Window Guard (`PROTECTED_PACKAGE`)**:
   - Uses `flagRetrieveInteractiveWindows` to inspect all visible interactive windows (preventing split-screen or PiP bypasses) and fails closed if visible windows cannot be determined.
   - Ships with editable defaults covering banking, payment/wallet apps, password managers, WeChat, Alipay, `com.android.settings`, package installers, and permission controllers.
   - `com.musebridge.agent` itself is **permanently protected and non-editable** in UI, while the floating stop pill window is narrowly excluded via `TYPE_SYSTEM` + package + `WINDOW_TITLE` match.
   - Only `phone_press_key` with `home` or `back` stays permitted (while unlocked) so Muse can back out of an accidentally opened protected app.
4. **Local Audit & Bounded Workflows**:
   - `phone_start_workflow` accepts up to 20 declarative steps (90s max execution ceiling) and returns immediately after a short wait (`waitMs`, default `10000` ms, max `15000` ms) with a `workflowId` for `phone_workflow_status` polling—avoiding cloud HTTP timeouts.
   - Local audit storage keeps the latest 200 calls with `input_text` values and workflow step payloads redacted.
   - Intended strictly for legitimate personal automation and accessibility assistance; contains no ad-watching, VIP-farming, paywall/CAPTCHA bypass, root, or Xposed tooling.

### 3. MCP Tool Reference (14 Tools + 1 Resource)

| Tool / Resource | Purpose | Key Parameters & Bounds | While Locked |
| :--- | :--- | :--- | :--- |
| `phone_list_devices` | List connected Android devices and metadata | None | **Allowed** |
| `phone_status` | Read device status, lock state, screen size, and foreground package (masked if protected) | `deviceId?` | **Allowed** |
| `phone_list_apps` | List launchable installed apps | `query?`, `includeSystem?` (`false`), `deviceId?` | Blocked |
| `phone_launch_app` | Launch an app by `packageName` or `appName` | `packageName?`, `appName?`, `deviceId?` (at least one required) | Blocked |
| `phone_get_ui_tree` | Extract pruned `AccessibilityNodeInfo` JSON | `maxDepth` (`1..30`, default `18`), `maxNodes` (`10..400`, default `220`), `onlyInteractiveOrText` (`true`) | Blocked |
| `phone_screenshot` | Capture JPEG screenshot (>=700ms throttle, <=240 KB base64) | `maxWidth` (`240..1440`, default `720`), `quality` (`20..95`, default `65`) | Blocked |
| `phone_tap` | Tap physical coordinates | `x`, `y`, `durationMs` (`1..2000`, default `60`) | Blocked |
| `phone_tap_element` | Match node by text/desc/resourceId and click | `text?`, `desc?`, `resourceId?`, `index` (`0`) | Blocked |
| `phone_swipe` | Perform swipe gesture | `startX`, `startY`, `endX`, `endY`, `durationMs` (`100..2000`, default `320`) | Blocked |
| `phone_input_text` | Input text into focused or target editable node | `text`, `resourceId?`, `clearFirst` (`false`) | Blocked |
| `phone_press_key` | Global Android navigation action | `key`: `back \| home \| recents \| notifications \| quick_settings` | Blocked |
| `phone_start_workflow` | Start bounded async sequence (re-checks lock & windows before every step) | `steps` (`1..20`, `action`: `launch_app \| wait_for_text \| tap_text \| tap \| swipe \| input_text \| press_key \| sleep`), `stopOnError` (`true`), `waitMs` (`0..15000`, default `10000`) | Blocked |
| `phone_workflow_status` | Poll workflow progress & step results | `workflowId`, `deviceId?` | **Allowed** |
| `phone_abort` | Abort active workflow and engage `LOCKED_BY_USER` emergency lock | `deviceId?` | **Allowed** |
| `musebridge://screenshots/latest` | MCP Resource: fetch most recent cached screenshot | — | — |

### 4. Gateway Deployment (`gateway/`)

#### Environment Variables (`gateway/.env`)

| Variable | Default / Example | Description |
| :--- | :--- | :--- |
| `PORT` | `3000` | HTTP / WebSocket listen port |
| `HOST` | `0.0.0.0` | Listen bind address |
| `MCP_AUTH_TOKEN` | Required | Strong secret for Meta Muse `/mcp` requests |
| `MCP_API_KEY_HEADER` | `x-api-key` | Optional alternate header name alongside `Authorization: Bearer` |
| `DEVICE_AUTH_TOKEN` | Required (must differ from `MCP_AUTH_TOKEN`) | Strong secret for Android `/ws/device` handshake |
| `MCP_STATELESS` | `false` | `false` enables stateful `Mcp-Session-Id` + SSE; `true` runs statelessly |
| `PUBLIC_BASE_URL` | `https://...` | Default gateway URL used by `npm run pair` |

#### Option A: Local Node.js 26 + Cloudflare Tunnel

> Requires **Node.js 26+** (uses built-in `--env-file-if-exists=.env`). See [deploy/cloudflared-quickstart.md](deploy/cloudflared-quickstart.md).

```bash
cd gateway
npm ci
cp .env.example .env
# Edit .env with distinct MCP_AUTH_TOKEN and DEVICE_AUTH_TOKEN, and PORT=3000
npm run build
npm start
```

Expose port `3000` and generate pairing JSON:

```bash
cloudflared tunnel --url http://localhost:3000
cd gateway
npm run pair -- --url https://<your-tunnel-domain>.trycloudflare.com
```

#### Option B: Own-Domain VPS (Docker Compose + Caddy HTTPS)

```bash
cd deploy
cp Caddyfile.example Caddyfile
GATEWAY_DOMAIN=bridge.yourdomain.com docker compose up -d --build
```

[deploy/Caddyfile.example](deploy/Caddyfile.example) configures `flush_interval -1` for Streamable HTTP SSE and WebSocket proxying for `/ws/device`.

### 5. Android Companion App Build & Setup (`android-app/`)

1. **Build the APK**:
   - Push to GitHub or trigger **Build Android APK** ([.github/workflows/build-android-apk.yml](.github/workflows/build-android-apk.yml), JDK 17 + Gradle 8.11.1) and download the `musebridge-debug-apk` (`app-debug.apk`) workflow artifact.
   - Or build locally with JDK 17 + Android API 35 SDK installed:
     ```bash
     cd android-app
     gradle testDebugUnitTest assembleDebug
     ```
2. **Phone Setup**:
   - Install `app-debug.apk` on **Android 11+ (API 30+)**.
   - Complete the permission checklist in the **Connect** tab (Accessibility Service, Overlay for Floating Stop Pill, Notifications, Battery Optimization exemption).
   - Tap **粘贴配对 JSON** to import `androidAppConfig` (`{ "wsUrl": "wss://...", "deviceId": "...", "deviceToken": "..." }`) from `npm run pair`, then tap **连接网关**.
   - Note that `AndroidManifest.xml` enforces `android:usesCleartextTraffic="false"`, so production deployments should use `wss://`.

### 6. Meta Muse Custom Connector Setup

1. Open **Meta Muse** → **Connectors** → **Add Custom Connector**.
2. Choose **Streamable HTTP** and enter `https://<your-gateway-domain>/mcp` (from `npm run pair`).
3. Choose **Bearer Token** auth and enter `MCP_AUTH_TOKEN` **only in Meta Muse's Secure Credentials prompt**.
4. Switch away from MuseBridge (e.g., to your home screen or another app) and test everyday prompts:
   - *"Check my latest notification shade and summarize unread messages."*
   - *"Open the Clock app and inspect the alarm list."*
   - *"Open the Calculator app and check the current display."*

   > Note: `com.android.settings` is protected by default (`PROTECTED_PACKAGE`) unless unchecked in the **Safety / 受保护应用** tab.

### 7. Development & Verification

```bash
# Gateway TypeScript build & unit + E2E tests
cd gateway
npm run build
npm test

# Android JVM unit tests (requires JDK 17 + Android SDK, or runs in GitHub Actions)
cd ../android-app
gradle testDebugUnitTest
```
