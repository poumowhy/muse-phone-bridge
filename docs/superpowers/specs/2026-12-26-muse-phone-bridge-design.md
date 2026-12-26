# Meta Muse 手机控制插件设计方案（Muse Phone Bridge）

> 状态：**定稿待批复**（已融入评审反馈与你的最终确认；获批后将进入实施计划阶段）
> 目标架构：**方案 B-1 — 自研安卓无障碍伴侣 App（Kotlin） + 云端/隧道 MCP 网关（Node.js / TypeScript）**

---

## 1. 意图与背景（Intent & Why）

用户希望在手机端使用 **Meta Muse**（个人 AI 智能体 App）时，能够让 Muse 直接控制自己的实体安卓手机，完成跨应用操作与常规自定义自动化任务（如打开应用、读取页面信息、点击/滑动、输入文本以及执行多步操作流程），并且**不依赖电脑常驻 ADB 连线**。

由于手机端 Meta Muse 运行在云端沙箱（Secure VM）中，本身不具备直接操作安卓本地 UI 和系统硬件的能力，必须通过 Meta Muse 支持的 **Custom Connector（远程 Streamable HTTP MCP 服务）** 接入外部工具；同时手机又没有固定公网 IP，因此需要一个“**手机主动反向连接云端网关**”的中继架构：

```text
[手机端 Meta Muse]
        │  HTTPS /mcp (Streamable HTTP + Bearer Token)
        ▼
[公网 MCP 网关 (Node.js / TypeScript)]
        ▲  WSS /ws/device (手机主动建立反向长连接 + Device Token)
        │
[MuseBridge 安卓伴侣 App (Kotlin + AccessibilityService)]
        ├── 全窗口受保护包名拦截 (service.windows) + 急停锁定状态机
        ├── 读取当前界面控件树 (AccessibilityNodeInfo)
        ├── 屏幕截图 (AccessibilityService.takeScreenshot, API 30+)
        ├── 注入点击/滑动/输入/系统全局按键 (dispatchGesture / GlobalAction)
        └── 悬浮急停球 + 通知栏双按钮 + 前台保活 + 本地审计日志
```

---

## 2. 目标、非目标与反目标（Goals, Non-Goals, Anti-Goals）

### 2.1 目标（Goals）
1. **标准 Meta Muse 接入**：网关实现完整 MCP **Streamable HTTP** 规范（支持 `Mcp-Session-Id` 有状态会话及可选无状态模式）与 Bearer Token 鉴权，可直接作为 Custom Connector 配置进手机端 Meta Muse。
2. **纯手机端独立受控**：只要手机联网并运行伴侣 App，即可通过反向 WebSocket 保持在线，无需电脑开机或开启 USB/无线 ADB。
3. **完整的通用设备控制工具集**：向 Muse 暴露在线状态查询、应用列表与启动、控件树提取、压缩截图回传、坐标/元素点击、滑动、文本输入、系统按键以及“异步启动 + 进度查询”的多步工作流工具。
4. **严格的安全边界与人工接管**：
   - **急停即锁定（用户决定）**：触发急停后立即中断当前动作并进入持久化锁定状态，拒绝所有后续远程控制直到用户在手机本地手动点击“恢复控制”。
   - **整包保护拦截（用户决定）**：按整包粒度拦截银行/支付/密码管理/系统设置及敏感应用；在保护窗口可见时连同截图与控件树读取一并阻断。
   - **独立双凭据**：Muse 侧 `MCP_AUTH_TOKEN` 与手机侧 `DEVICE_AUTH_TOKEN` 完全隔离。
   - **本地审计日志**：手机端可查看 Muse 每次调用的工具名、参数摘要与结果。
5. **可落地的编译与部署**：鉴于用户当前 Windows 开发机未安装 Android SDK，提供完整 Gradle Wrapper 工程与 **GitHub Actions 自动构建 APK 工作流**，网关支持 Docker/Caddy（自有域名 VPS）和 `cloudflared`（零服务器临时/固定 HTTPS 隧道）两种部署模式。

### 2.2 非目标（Non-Goals）
* **不支持 iOS 控制**（仅面向 Android 11 / API 30 及以上设备）。
* **v1 不包含电脑端 ADB / ApkStart 适配器**（用户已选定方案 B；协议层保持设备适配器抽象，后续如需要可扩展）。
* **不开发或内置任何违规用途脚本**（如自动看广告刷时长/薅 VIP、绕过付费或会员校验、验证码/人机校验绕过、自动化营销刷量等）。
* **不依赖 Root 或 Xposed/LSPosed 框架**。

### 2.3 反目标（Anti-Goals — 技术上能跑通也算失败的情况）
* 网关无鉴权裸奔，导致任何知道 URL 的人都能控制用户手机。
* 触发急停后 AI 立即自动重试并继续控制手机。
* 分屏或悬浮窗出现受保护应用时，仍允许读取底层截图或控件树。
* 将未经裁剪的整棵 XML 控件树或高分辨率原图直接回传给模型，导致超时或上下文溢出。

---

## 3. 约束与核心决策（Constraints & Decisions）

| 决策项 | 决定 | 依据 / 归属 |
| :--- | :--- | :--- |
| **系统最低版本** | `minSdk = 30`（Android 11+），`targetSdk = 35` | `AccessibilityService.takeScreenshot()` 在 API 30 原生可用，无需每次重启重授 `MediaProjection` 权限。（我的判断） |
| **Android 构建链** | GitHub Actions 使用 **JDK 17** 编译 | 本机目前仅装有 OpenJDK 25、Node.js v26.15.0、Git，无 Android SDK/Gradle；CI 固定 JDK 17 可稳定产出可安装 APK。（我的判断） |
| **MCP 网关技术栈** | **Node.js 26 + TypeScript + Express + `@modelcontextprotocol/sdk` + `ws` + `zod`** | 用户本机已安装 Node.js v26.15.0（Python 未就绪），且官方 SDK 原生提供 `StreamableHTTPServerTransport`。（我的判断） |
| **MCP 会话与传输** | 默认有状态 Streamable HTTP（`POST /mcp`、`GET /mcp` SSE、`DELETE /mcp`，生成 `Mcp-Session-Id` + 30 分钟空闲回收），支持 `.env` 切换 `MCP_STATELESS=true` | 同时兼容标准有状态客户端与无状态短连接场景，避免因网关仅支持单模式导致 Muse 握手失败。（我的判断） |
| **长任务防超时** | 多步工作流拆为 `phone_start_workflow`（短等最多 15s，超时转后台返回 `workflowId`）+ `phone_workflow_status` | 防止云端代理/Muse Custom Connector 在 30~60s HTTP 超时窗口直接断开。（我的判断） |
| **截图体积预算** | 默认 `maxWidth = 720`、`quality = 65` JPEG，硬上限 240 KB base64（超限自动降采样一次）；支持 MCP `image` 块与资源 URI 兜底 | 既保证多模态识别清晰度，又避免触发代理或客户端单响应体积限制。（我的判断） |
| **设备配对持久化** | v1 采用 `.env` 静态 `DEVICE_AUTH_TOKEN`（无需数据库或持久化卷），`npm run pair` 输出带新 `deviceId` 的导入配置 | 满足个人设备零配置运维与快速容器化部署需求。（我的判断） |
| **急停行为语义** | **急停并锁定（Latched Lock）**：触发后中止当前动作并持久化锁定状态，直到手机本地手动解锁 | 用户明确选定（选项 1：需要锁定）。 |
| **敏感应用粒度** | **整包名拦截（`Set<String>`）**：覆盖默认保护应用与用户自定义勾选应用 | 用户明确选定（选项 2：A）。 |

---

## 4. 备选方案回顾（Approaches Considered）

1. **方案 A（电脑端 ADB MCP + HTTPS 隧道）**：利用电脑本地 `adb.exe` 控制手机（或 `apkstart` 端口 `5044`），不用编 APK，但必须电脑常驻开机。
2. **方案 B-2（MacroDroid / AutoX.js 等现成工具 + 网关）**：免去 APK 编译，但控件树提取、API 30+ 截图回传、全窗口敏感拦截与急停状态机难以统一可控。
3. **方案 B-1（自研专用安卓无障碍伴侣 App + 云端/隧道 MCP 网关）— 已选定**：能力最完整、安全边界最清晰、体验统一为一个独立 App，配合 GitHub Actions 云端打包解决本地无 Android SDK 的痛点。

---

## 5. 系统详细设计（Detailed Design）

### 5.1 仓库与目录规划（获批后初始化于 `C:\Users\Administrator\.gemini\antigravity\scratch\muse-phone-bridge`）

```text
muse-phone-bridge/
├── docs/superpowers/specs/2026-12-26-muse-phone-bridge-design.md
├── gateway/                          # Node.js TypeScript Streamable HTTP MCP 网关
│   ├── package.json
│   ├── tsconfig.json
│   ├── .env.example
│   ├── Dockerfile
│   ├── src/
│   │   ├── index.ts                  # HTTP 服务入口、Bearer/Header 鉴权、/healthz
│   │   ├── mcpServer.ts              # MCP 工具注册、Session 生命周期、Zod 校验
│   │   ├── deviceHub.ts              # WebSocket 设备注册、单设备并发互斥锁、RPC 超时管理
│   │   ├── protocol.ts               # 网关 <-> 手机 JSON-RPC 协议与错误码定义
│   │   └── cli/pair.ts               # 生成手机配对 JSON / 二维码文本与 Muse 配置提示
│   └── tests/
├── android-app/                      # Kotlin + Jetpack Compose 安卓伴侣工程
│   ├── build.gradle.kts
│   ├── settings.gradle.kts
│   ├── gradle/wrapper/
│   ├── app/
│   │   ├── build.gradle.kts
│   │   └── src/main/
│   │       ├── AndroidManifest.xml
│   │       ├── res/xml/accessibility_service_config.xml
│   │       └── java/com/musebridge/agent/
│   │           ├── accessibility/    # MuseAccessibilityService, UiTreeExtractor, GestureExecutor, ScreenCapturer
│   │           ├── network/          # GatewayWebSocketClient, RpcDispatcher, WorkflowRunner
│   │           ├── service/          # BridgeForegroundService, FloatingStopOverlay
│   │           ├── safety/           # SafetyPolicyManager, LockStateStore, AuditLogStore
│   │           └── ui/               # MainActivity (Compose 配对/权限检查/受保护应用/审计日志)
├── deploy/
│   ├── docker-compose.yml            # Gateway + Caddy 自动 HTTPS 示例
│   ├── Caddyfile.example
│   └── cloudflared-quickstart.md     # 零服务器快速公网 HTTPS 隧道说明
└── .github/workflows/
    └── build-android-apk.yml         # JDK 17 自动打包 Debug APK 并上传 Artifact
```

---

### 5.2 通信协议与鉴权设计

#### A. Meta Muse -> 网关（MCP Streamable HTTP）
* **端点**：
  * `POST /mcp`：处理 `initialize`（分配 `Mcp-Session-Id`）及后续 JSON-RPC 请求。
  * `GET /mcp`：当客户端带有效 `Mcp-Session-Id` 建立 SSE 通道时维持流式通道（`MCP_STATELESS=true` 时返回 `405`）。
  * `DELETE /mcp`：显式销毁对应会话；同时网关后台每分钟清理空闲超过 30 分钟的会话。
  * `GET /healthz`：公开健康检查（仅返回 `{ "ok": true, "onlineDevices": number }`，不暴露设备 ID 或令牌）。
* **鉴权**：HTTP 请求头 `Authorization: Bearer <MCP_AUTH_TOKEN>`（同时支持 `.env` 配置可选 `MCP_API_KEY_HEADER`，使用 `crypto.timingSafeEqual` 校验）。未授权返回 `401 Unauthorized`。
* **并发控制**：`DeviceHub` 为每个 `deviceId` 维护串行动作互斥锁，确保同一时刻只有一个 UI 变更指令在手机端执行。

#### B. 手机 -> 网关（WebSocket RPC）
* **端点**：`WSS /ws/device`
* **握手鉴权**：HTTP Upgrade 请求头携带 `Authorization: Bearer <DEVICE_AUTH_TOKEN>`、`X-Device-Id: <uuid>`、`X-Device-Name: <model>`。
* **消息帧格式（JSON）**：
  * 请求（Gateway -> Phone）：`{ "id": "req-uuid", "method": "...", "params": { ... }, "timeoutMs": 15000 }`
  * 响应（Phone -> Gateway）：`{ "id": "req-uuid", "ok": true, "result": { ... } }` 或 `{ "id": "req-uuid", "ok": false, "error": { "code": "LOCKED_BY_USER" | "ABORTED_BY_USER" | "PROTECTED_PACKAGE" | "SERVICE_DISABLED" | "TIMEOUT" | "INVALID_PARAMS" | "INTERNAL", "message": "..." } }`
  * 心跳：网关每 25s 发送 WebSocket `ping`，手机端超时 60s 未 `pong` 判定离线并失败清理挂起 RPC。

---

### 5.3 MCP 工具接口规范（Exposed to Meta Muse）

所有单设备工具均提供可选 `deviceId`（仅 1 台设备在线时自动路由，多台设备在线未传 `deviceId` 时提示调用 `phone_list_devices`）。

| 工具名 | 参数 | 返回值与核心行为 |
| :--- | :--- | :--- |
| `phone_list_devices` | 无 | 返回在线设备列表（`deviceId`, `model`, `androidVersion`, `screenWidth`, `screenHeight`, `accessibilityEnabled`, `lockedByUser`, `lastSeen`）。 |
| `phone_status` | `deviceId?` | **只读免锁工具**：即使处于急停锁定状态仍可读取，返回当前前台包名（若命中受保护包则仅标注 `protected: true` 而不泄露细节）、屏幕物理分辨率、无障碍启用状态与 `lockedByUser`。 |
| `phone_list_apps` | `query?`, `includeSystem?`, `deviceId?` | 查询可启动应用列表（`packageName`, `label`）；受锁定时拒绝。 |
| `phone_launch_app` | `packageName` 或 `appName`, `deviceId?` | 启动指定应用；命中受保护应用黑名单或处于急停锁定时拒绝。 |
| `phone_get_ui_tree` | `maxDepth?` (默认 18), `maxNodes?` (默认 220), `onlyInteractiveOrText?` (默认 true), `deviceId?` | 扫描可见交互窗口提取 `AccessibilityNodeInfo` 树并裁剪不可见/空容器节点，输出紧凑 JSON（`nodeId`, `text`, `desc`, `resourceId`, `className`, `bounds`, `center`, `clickable`, `editable`, `scrollable`）。命中保护窗口或急停锁定时拒绝。 |
| `phone_screenshot` | `maxWidth?` (默认 720), `quality?` (默认 65), `deviceId?` | 调用 `AccessibilityService.takeScreenshot`（内置 >=700ms 节流 + `HardwareBuffer.close()`），压缩为 JPEG（硬上限 240 KB base64），返回 MCP `image` 块 + 物理屏幕与图像尺寸说明。命中保护窗口或急停锁定时拒绝。 |
| `phone_tap` | `x`, `y`, `durationMs?` (默认 60), `deviceId?` | 校验坐标合法性与非保护/非锁定状态后派发 `dispatchGesture` 点击。 |
| `phone_tap_element` | `text?`, `desc?`, `resourceId?`, `index?` (默认 0), `deviceId?` | 在当前控件树匹配节点；优先触发 `ACTION_CLICK`（或向上找可点击父节点），不可节点点击时降级为节点中心坐标点击。 |
| `phone_swipe` | `startX`, `startY`, `endX`, `endY`, `durationMs?` (默认 320), `deviceId?` | 派发滑动手势（`durationMs` 限制 100~2000ms）。 |
| `phone_input_text` | `text`, `resourceId?`, `clearFirst?` (默认 false), `deviceId?` | 定位指定或当前焦点的 `editable` 节点，通过 `ACTION_SET_TEXT` 写入文本。 |
| `phone_press_key` | `key`: `back \| home \| recents \| notifications \| quick_settings`, `deviceId?` | 调用 `performGlobalAction` 执行系统导航按键；其中 `home` 和 `back` 在误入受保护应用时仍允许放行以便退出，但急停锁定时一律拒绝（我的判断）。 |
| `phone_start_workflow` | `steps` (最多 20 步), `stopOnError?` (默认 true), `waitMs?` (默认 10000, 上限 15000), `deviceId?` | 在手机端异步启动多步声明式工作流（支持 `launch_app`, `wait_for_text`, `tap_text`, `tap`, `swipe`, `input_text`, `press_key`, `sleep`，总超时上限 90s）。若在 `waitMs` 内结束则直接返回完整执行日志；超时未完则返回 `{ workflowId, status: "running", completedSteps, totalSteps }`。 |
| `phone_workflow_status` | `workflowId`, `deviceId?` | 查询指定 `workflowId` 的当前状态（`running \| completed \| failed \| aborted \| locked`）及已完成步骤日志。 |
| `phone_abort` | `deviceId?` | 触发手机端立即中止当前工作流并进入急停锁定状态（`LOCKED_BY_USER`）。 |

---

### 5.4 手机端安全状态机与用户体验（Safety & UX）

1. **急停与持久化锁定（Latched Emergency Stop）**：
   - 触发源：悬浮急停球点击、通知栏“急停锁定”按钮、或远程 `phone_abort`。
   - 触发效果：立即置位 `isAborted = true` 中止在途手势/协程，并将 `isLocked = true` **持久化写入本地 `SharedPreferences`**（防止进程重启意外解锁）。
   - 锁定期间行为：除 `phone_status`、`phone_list_devices` 外，其余所有读取与操作类工具全部直接返回 `LOCKED_BY_USER`。
   - 解锁方式：**仅支持用户在手机本地**点击 App 首页、悬浮球或通知栏的 **“恢复控制”** 按钮手动解锁，任何远程 RPC 均无法解锁。
2. **通知栏双独立按钮（我的判断）**：
   - 按钮 1：**急停锁定 / 恢复控制**（仅切换锁定状态，不断开 WebSocket，确保 Muse 仍能通过 `phone_status` 看到手机在线但已锁定）。
   - 按钮 2：**断开连接**（主动关闭网关 WebSocket 连接）。
3. **全窗口受保护包名拦截（Protected Package Guard）**：
   - 无障碍配置启用 `flagRetrieveInteractiveWindows`。每次执行读屏（`ui_tree`、`screenshot`）或操作（`tap`、`tap_element`、`swipe`、`input_text`、`launch_app`）前，遍历 `AccessibilityService.windows` 中所有可见应用窗口的 `root?.packageName`（排除系统状态栏/导航栏/输入法窗口），任意窗口命中受保护包名即拒绝执行并返回 `PROTECTED_PACKAGE`（`我的判断`：避免分屏或小窗绕过）。
   - **不可解除的自身保护（我的判断）**：伴侣 App 自身包名（`com.musebridge.agent`）永久列入保护集合且不可在 UI 中取消，防止 AI 远程操作修改保护列表、清除日志或点开锁定设置。
   - **可编辑默认保护列表**：内置银行/支付/钱包/密码管理器/系统设置（`com.android.settings`）/软件包安装与权限控制器及微信、支付宝等常见金融/隐私高频包名；用户在 App 的“受保护应用”页可按需手动取消勾选（例如希望允许 AI 帮你调整系统设置或操作特定 App 时）。
4. **快速配对与本地审计日志**：
   - Gateway CLI `npm run pair` 输出配对 JSON；手机 App 支持剪贴板一键粘贴导入配置。
   - 本地持久化记录最近 200 条调用审计记录（时间、工具、摘要参数、结果状态/耗时），支持 App 内查看与清空。

---

## 6. 留给实现者决定的细节（Left to the Builder）

* Express 中间件细节、日志库选型（如 `pino` 或结构化 JSON 输出）。
* Gradle / AGP / Kotlin / Jetpack Compose BOM 具体补丁版本号与 Material 3 界面细节。
* `UiTreeExtractor` 内部节点临时 ID 规则与 `onlyInteractiveOrText` 过滤实现细节。
* Gateway（`node:test` / `vitest`）与 Android（JUnit + MockK）单元测试组织方式。
