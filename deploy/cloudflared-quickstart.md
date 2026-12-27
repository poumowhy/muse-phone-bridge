# Cloudflared 快速公网隧道部署指南（Quickstart）

无需购买公网 VPS 或配置域名证书，使用本机 **Node.js 26 + Cloudflare Tunnel (`cloudflared`)** 即可在 5 分钟内将本地网关暴露为公网 HTTPS / WSS 端点，供手机端 Meta Muse 与安卓伴侣 App 连接。

---

## 前置准备 / Prerequisites

1. **Node.js 26+**（内置 `--env-file-if-exists=.env` 支持）
2. **cloudflared CLI**：
   - Windows: `winget install Cloudflare.cloudflared`
   - macOS: `brew install cloudflared`
   - Linux: 参考 Cloudflare 官方安装包安装 `cloudflared`

---

## Step 1: 配置并启动本地网关 / Configure & Start the Gateway

```bash
cd gateway
npm ci
cp .env.example .env
```

编辑 `gateway/.env`，填入随机生成的强密钥（**不要复用同一密钥**），并将 `PORT` 设为 `3000`（与下方隧道端口保持一致）：

```env
PORT=3000
HOST=0.0.0.0
MCP_AUTH_TOKEN=<随机32位以上高强度密钥_供Meta_Muse使用>
DEVICE_AUTH_TOKEN=<随机32位以上高强度密钥_供手机伴侣App使用>
MCP_STATELESS=false
```

编译并启动网关：

```bash
npm run build
npm start
```

终端应输出：
`Muse Phone Bridge gateway listening on 0.0.0.0:3000 (stateful)`

---

## Step 2: 启动 Cloudflare 临时公网隧道 / Start Cloudflared Tunnel

新开一个终端窗口运行：

```bash
cloudflared tunnel --url http://localhost:3000
```

终端会打印一个临时公网 HTTPS 地址，例如：
`https://random-words-here.trycloudflare.com`

> **提示**：临时隧道每次重启 URL 会变化。如需固定域名，可在 Cloudflare Zero Trust 控制台创建 Named Tunnel 并绑定自有域名。

---

## Step 3: 生成手机配对 JSON 与 Muse 配置 / Generate Pairing Config

新开一个终端窗口，在 `gateway/` 目录执行：

```bash
npm run pair -- --url https://random-words-here.trycloudflare.com
```

如同时需要查看完整未脱敏的 JSON（仅在本机安全终端使用），可附加 `--json`：

```bash
npm run pair -- --url https://random-words-here.trycloudflare.com --json
```

命令行会输出两段信息：
1. **Android App Config (`androidAppConfig`)**：包含 `wsUrl` (`wss://.../ws/device`)、`deviceId` 与 `deviceToken`。复制整段 JSON，在手机端 **MuseBridge 伴侣 App** 中点击 **粘贴导入配置**。
2. **Meta Muse Custom Connector**：包含 `transport: streamable_http` 与 `url: https://.../mcp`。

---

## Step 4: 在 Meta Muse 中配置 Custom Connector

1. 打开手机端 **Meta Muse**，进入 **Connectors / Custom Connector** 设置。
2. 选择 **Streamable HTTP** 传输方式，填入命令行输出的 **URL**（例如 `https://random-words-here.trycloudflare.com/mcp`）。
3. 认证方式选择 **Bearer Token**，将 `gateway/.env` 中的 `MCP_AUTH_TOKEN` **仅填入 Meta Muse 的 Secure Credentials（安全凭据）输入框**。
   > **安全提醒**：切勿将 `MCP_AUTH_TOKEN` 或 `DEVICE_AUTH_TOKEN` 直接粘贴进与 AI 的聊天对话文本中。
4. 确认手机端 MuseBridge App 已开启无障碍服务并显示 **Connected**，随后即可在 Muse 中执行诸如“查看当前通知”、“打开时钟应用”等安全自动化操作。（注意：系统设置 `com.android.settings` 默认处于受保护列表中并会返回 `PROTECTED_PACKAGE`，如需操作需先在 App 的“受保护应用”标签页中取消勾选。）
