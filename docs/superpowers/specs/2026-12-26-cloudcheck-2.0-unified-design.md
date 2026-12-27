# 轻云签 CloudCheck 2.0 端云一体架构与极简控车 UI 设计文档

> 日期：2026-12-26  
> 状态：已通过独立 Builder Check 复核 · 待用户最终批准  
> 交互视觉基准：[android-2.0-ui-preview.html](file:///C:/Users/21517/.gemini/antigravity/brain/cf620b61-2472-4a82-bb7f-cf8137f2aef2/android-2.0-ui-preview.html)

---

## 1. 背景、意图与为什么现在做

轻云签目前已有相对成熟的 Server / Windows 桌面端（`v1.1.16`）与刚刚对齐协议功能的 Android 端（`versionCode=9` / `1.1.15`），但在实际落地中存在三个核心断层：

1. **多端互斥顶号与重复配置**：用户在服务器或 Windows 桌面端部署登录后，仍要在手机端重新配一遍 Token / 密钥；一旦两边同时持 `refreshToken` 刷接口就会互相踢下线。
2. **Android 端工具箱感过重**：现有 5-Tab 固定底栏把「记录」「设置」摆在一级入口，未开启的功能仍占位置，Material You 动态取色冲淡了品牌美学，也缺少真实控车 App 应有的视觉中心、车身灯语和手势反馈。
3. **自部署与密钥门槛偏高**：Server / Windows 端仍缺少 GitHub Device Flow（免建 PAT 自动 Fork），管理员会话仅 7 天且不支持系统级生物识别登录，邀请码在 `public` 模式下无法关闭，通知缺少邮箱（QQ / Outlook），单机版 Shizuku 激活引导不够细化。

本次 2.0 升级将三者统一打通为 **「端云一体的极简控车 + 自动化套件」**：既能做到「服务器登一次、手机扫码即用、三端并发零顶号」，又完整保留可独立运行的单机手机版和老用户零重配无损 OTA 升级。

---

## 2. 目标、非目标与底线约束

### 2.1 目标（Goals）
- **端云二合一零顶号（方案 A + 方案 B 并行）**：
  - 主推 **云端代理联动模式**：领克账号与全部密钥仅留存 Server / Windows 端保活；手机扫码获取可随时单独吊销的设备令牌 + 端到端传递的 User Vault 会话私钥，经服务器代理查看车况、发车控、签到和领券——**Server / Web / Android 三端并发 100% 不顶号**。
  - 保留 **仅同步密钥码**：管理后台继续支持 `CCPAIR1.` / `ccpair://v1` 供「单机独立版」把电脑仅当首次密钥提取器。
- **Android 2.0 极简控车 UI 重构**：
  - 全面对齐 Web 博客 *Mist Studio 灰白素笺* 设计语言与 `bg-lines.js` 流动丝带背景，桌面图标替换为 **黑线白底云朵对勾**（来自 `server/static/favicon.svg` 路径）。
  - 悬浮液态玻璃分体式动态 Dock（最多 4 项，仅选中项显示图标 + 文字，未开功能即隐藏，纯签到模式自动收起左侧胶囊）；右侧独立圆形玻璃球收纳二级「执行日志 / 设置中心 / 主题切换」。
  - 纯墨黑（夜间银白）领克全世代黑线矢量车模（`07 EM-P` / `03 冠军版 Pro` / `08 EM-P` / `01`）、真实琥珀黄双闪/寻车、行驶中动态驾驶动画、四门独立开闭动画（俯视铰链旋开 + 侧视 2.5D 透视）、下拉跟手 3D 旋转俯视底盘 UI（胎压 `bar` / 胎温 `°C` / 异常警示 / 总里程 ODO）、2.7s 纯矢量首次启动开屏动画。
- **极简引导、登录与邮箱通知**：
  - 三端统一支持 **GitHub Device Flow（方案 A：内置公开 `Client ID`，无 Secret，允许自定义覆盖）**，Server / Win 补齐自动 Fork 与纯内存临时令牌。
  - 管理员与用户保持登录时长扩至 **30 天**，支持 **WebAuthn Passkeys（Windows Hello / Apple Touch ID & Face ID / Google 通行密钥）** 及 Android 原生 **`BiometricPrompt`**。
  - **邀请码在所有运行模式（含 `public`）均可动态开关**。
  - 新增 **邮箱推送（QQ 邮箱 SSL 465、Outlook SMTP STARTTLS 587 预设 + 自定义 SMTP）**。
  - 细化 **单机版 Shizuku 实时分步探测引导向导**。

### 2.2 非目标（Non-Goals）
- **不尝试绕过官方领克 App 的单端互斥**：去官方领克 App 重新登录仍会踢掉轻云签服务端会话，这是上游固有机制，UI 仅如实提示。
- **本次不做 Outlook OAuth2 / Microsoft Graph 免密发信**：本次仅内置 QQ 邮箱 + Outlook SMTP 预设（附应用密码与微软停用 Basic Auth 提示）及自定义 SMTP。
- **本次不做 iOS 端功能剪枝与 UI 同步**（另立后续任务）。
- **不自建中心化公网中转服务器**：Windows 桌面用户若需出门 4G/5G 实时控车，通过自带的「外网访问地址」字段配合 Tailscale / Cloudflare Tunnel / 反向代理接入，离线时自动回显本地缓存快照。

### 2.3 不可违背的底线约束（Anti-Goals & Invariants）
- **老用户零重配升级红线**：Android 必须保持 `applicationId = io.github.lkyauto.lynkco`、Release 签名证书 SHA-256 `9770133efb966225605ee1e4f6f17b8c6a1ca9cfac6b2a2f0bf444d71cc17da1`、`AndroidKeystoreCipher` 别名 `"lky_config_aes_gcm"`、`CURRENT_LEGAL_CONSENT_VERSION = 1`。所有 `AppConfig` 新字段必须带向后兼容默认值。
- **零明文与管理员不可见红线**：服务端永不存储明文领克密码/Token/SMTP 授权码，永不用 `SERVER_MASTER_KEY` 封装保存用户隐私库私钥（User Vault 私钥仅以用户密码派生包裹及短期会话封装存在）；管理后台始终看不到任何车辆/GPS/轨迹/控车数据。
- **安全与密钥红线**：严禁在源码中硬编码任何领克第三方官方密钥（`nativeAppKey`、`nativeAppSecret`、`gricSecret` 等）；严禁在测试中连接真实手机、真实领克网关、真实 SMTP 或真实 GitHub。
- **设计反目标**：禁止在 Android UI 中堆砌 2×2 彩色圆角小卡片、高饱和渐变按钮或浮空错位彩线车灯。

---

## 3. 实施路径对比（Approaches）

| 路径 | 做法 | 取舍 | 结论 |
| :--- | :--- | :--- | :--- |
| **路径 1：三阶段渐进交付** | 阶段一 Server/Win 基座 → 阶段二 Android 2.0 双模式与 UI 重构 → 阶段三 端云真机联调与发布 | 先冻结端云协议契约再开发新 UI，零返工、每阶段可独立跑通离线单测与验收 | **已选用** |
| **路径 2：先做 Android UI，后接端云代理** | 优先交付视觉与动画，后端联动与 Passkeys 延后 | 见效快，但后期接 `CloudBackendRepository` 需二次改造 `MainViewModel` 与状态层 | 未选 |
| **路径 3：全端一次性大改** | 前后端数十个文件同步开发、最终一次性联调 | 排错与回归半径过大，难以分段验证与回退 | 未选 |

---

## 4. 阶段一设计：服务端与 Windows 桌面端基座

### 4.1 端云二合一联动协议（流 A 新增 + 流 B 保留）

#### 流 A：用户端账号联动码（`cclink://v1` · 零顶号主推）
- **生成前提**：用户已登录 Web 仪表盘且个人隐私库（Vault）已解锁（`get_user_vault_private_key(request, account) is not None`）。
- **端点 1（需登录 + CSRF + Vault 已解锁）**：`POST /api/account/mobile-link/create`
  - 请求体：`{ "device_name": "Pixel 9 Pro XL", "base_url_override": "" }`（默认使用当前配置的公网地址 / 桌面局域网 IPv4 / `DESKTOP_EXTERNAL_URL`）。
  - 行为：在内存生成单次会话（TTL = 300s，最大错误次数 = 3，并发上限 = 10/账号），返回 `session_id`、`secret_proof`、`cclink://v1?url=<encoded_base>&sid=<id>&p=<proof>` 及纯 stdlib SVG 二维码 Data URI（复用 `server/qr_svg.py`）。
  - **关键隐私约束**：待转移的 32B 用户 Vault 私钥仅以 `session_key` 关联存在于**当前进程内存**（会话到期、领取成功或连续 3 次错验立即清零），**绝不写入 SQLite**。
- **端点 2（原生端公开兑换，无浏览器 Cookie）**：`POST /api/public/mobile-link/claim`
  - IP 限流：`15 / 60s`；豁免 CSRF Cookie 检查（与现有 `/api/public/mobile-pair/claim` 一致，靠单次随机 `secret_proof` HMAC 校验）。
  - 请求体：`{ "session_id": "...", "proof": "...", "client_pub_x25519": "<base64>", "device_name": "..." }`。
  - 行为：
    1. 恒定时间校验 `proof` 与会话有效期；失败递增错误计数，满 3 次立即销毁会话。
    2. 生成高熵专属设备令牌 `ccm_<43B urlsafe base64>`，仅将 `HMAC-SHA256(SERVER_MASTER_KEY, token)` 存入新建表 `mobile_devices`。
    3. 调用既有 `crypto.wrap_session_vault_key(priv_raw, account_id, token_version)` 生成移动端可携带的 `vault_token`（若服务器改密递增 `token_version`，`vault_token` 与 `ccm_` 同步失效）。
    4. 用 `client_pub_x25519` + 临时 X25519 密钥对将 `{ "device_token", "vault_token", "account_label", "account_id", "server_base_url", "api_version": 2 }` 封装为 `CCSEAL1.` 信封返回，并立即销毁内存会话。
- **设备管理接口**：
  - `GET /api/account/mobile-devices`：列出当前账号已绑定手机（`id`, `device_name`, `last_seen_at`, `last_ip`, `created_at`, `revoked_at`；**绝不返回令牌**）。
  - `DELETE /api/account/mobile-devices/{device_id}`：一键踢下线（设置 `revoked_at` 或物理删除行，立即失效）。

#### 新增 SQLite 表 `mobile_devices`（`server/db.py`）
```sql
CREATE TABLE IF NOT EXISTS mobile_devices (
    id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    device_name TEXT NOT NULL DEFAULT '',
    token_hash TEXT NOT NULL UNIQUE,
    token_version INTEGER NOT NULL,
    last_seen_at TEXT,
    last_ip TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL,
    revoked_at TEXT
);
CREATE INDEX IF NOT EXISTS idx_mobile_devices_account
    ON mobile_devices(account_id, revoked_at);
```

#### 双鉴权兼容层（`server/routers/__init__.py` & `server/main.py`）
- `Authorization: Bearer ccm_...` 请求：
  - 计算 `token_hash` 查 `mobile_devices`（要求 `revoked_at IS NULL` 且关联 `accounts.token_version == mobile_devices.token_version`）；
  - 节流更新 `last_seen_at` / `last_ip`（如每 60 秒最多写一次 DB，避免高频轮询写放大）；
  - `get_user_vault_private_key()` 优先读 Cookie `lky_user_vault`，缺失时读请求头 `X-CloudCheck-Vault`，共用同一个 `unwrap_session_vault_key()` 逻辑；
  - `server/main.py` 的 `csrf_middleware` 仅在请求**存在 `Authorization: Bearer ccm_...` 头且不存在 `lky_user_session` / `lky_admin_session` Cookie** 时豁免 CSRF Cookie 校验（浏览器端 CSRF 护栏零削弱）。
  - 复用全部既有 `/api/account/*` 业务端点（仪表盘、车辆快照、行车日志/轨迹、充电记录、20 项远程车控、出行计划、售后券、签到），零重复业务代码。

#### 改密恢复与 Vault 解锁双契约
- 保持「改密递增 `token_version` 同时吊销 `ccm_` 与 `vault_token`」的强安全语义。
- **重认证端点**：新增限流端点 `POST /api/public/mobile-link/reauth`（豁免浏览器 Cookie CSRF，靠 IP + 登录标识滑动限流防暴力破解）：
  - 请求体：`{ "identifier", "password", "device_name", "client_pub_x25519" }`；
  - 行为：核验站内密码后在内存解包 Vault 私钥，重新签发新的 `ccm_` 设备令牌（写入 `mobile_devices`）与 `vault_token`，经 `CCSEAL1.` 端到端加密返回手机，实现 App 内重输站内密码无感恢复。
- **Vault 解锁端点双模式**：扩展 `POST /api/account/vault/unlock`，仅当请求通过 `Authorization: Bearer ccm_...` 鉴权且**未携带浏览器会话 Cookie** 时，在 JSON 响应中额外返回 `vault_token`；浏览器 Cookie 路径维持仅下发 `HttpOnly` Cookie，XSS 零削弱。

#### 远控后快照自动补刷与冷却兼容
- 在 `server/services/task_executor.py` 中，当 `POST /api/account/vehicle/control/poll` 确认指令终端成功（`success == True`）时，服务端按 5 秒去重保护自动执行一次**轻量级内部车况刷新**并回写 `vehicle_snapshot_enc`（豁免 `manual_cooldown_sec`；刷新失败不影响控车成功结论）。
- Android `CloudBackendRepository` 配合施加 15 秒乐观状态覆盖（锁/解锁/空调/尾门/闪灯），并在手动刷新遭遇 `429 manual_cooldown` 时静默回显缓存快照，确保车模状态不回弹闪烁。

#### 流 B：管理后台仅同步密钥码（保留）
- 保留现有 `POST /api/admin/mobile-pair/create` + `POST /api/public/mobile-pair/claim`（`CCPAIR1.` 离线 6 位码 + `ccpair://v1` 在线 X25519）供单机独立版手机使用，在 UI 中明确标注「仅同步密钥（手机需独立登录领克，切勿与电脑同挂一账号）」。

### 4.2 Windows 桌面版改造（`server/desktop_win.py`）
- **默认地址迁移至 `localhost`**：首次生成的 `PUBLIC_BASE_URL` 默认由 `http://127.0.0.1:<port>` 改为 **`http://localhost:<port>`**（对已有 `.env.server` 若仍为 `http://127.0.0.1:<port>`，提供平滑切换或提示按钮，绝不强行破坏用户自定义域名），确保 W3C WebAuthn（Windows Hello）开箱即用。
- **局域网访问与外网地址配置**：
  - 托盘菜单与后台系统设置卡片同步增加：
    1. **局域网访问开关**（`DESKTOP_LAN_ACCESS=true/false`）：开启后监听 `0.0.0.0` 并自动探测活跃私有 IPv4（优先 `192.168.x.x` / `10.x.x.x` / `172.16-31.x.x`），生成 `cclink://v1` 二维码时默认填入 `http://<lan_ip>:<port>`；
    2. **可选外网访问地址**（`DESKTOP_EXTERNAL_URL`）：校验 `http(s)://`（阻断云元数据主机），非空时优先写入联动二维码；
    3. 折叠式 3 步外网接入指引（Tailscale 组网 / Cloudflare Tunnel / Nginx 反代 HTTPS）。

### 4.3 30 天免登与系统级 WebAuthn Passkeys
- **会话有效期扩展**：
  - `server/routers/__init__.py`：`ADMIN_COOKIE_REMEMBER_TTL_SEC` 与 `USER_COOKIE_TTL_SEC`（支持登录勾选「在此设备保持登录 30 天」）调整为 `30 * 24 * 3600`（`2,592,000s`）；`admin.html` 勾选文案改为「在此设备保持登录 30 天」。
- **新增 SQLite 表 `webauthn_credentials`（`server/db.py`）**：
```sql
CREATE TABLE IF NOT EXISTS webauthn_credentials (
    id TEXT PRIMARY KEY,
    role TEXT NOT NULL CHECK (role IN ('admin', 'user')),
    account_id TEXT REFERENCES accounts(id) ON DELETE CASCADE,
    credential_id_b64 TEXT NOT NULL UNIQUE,
    public_key_b64 TEXT NOT NULL,
    sign_count INTEGER NOT NULL DEFAULT 0,
    transports_json TEXT NOT NULL DEFAULT '[]',
    label TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL,
    last_used_at TEXT
);
CREATE INDEX IF NOT EXISTS idx_webauthn_role_account
    ON webauthn_credentials(role, account_id);
```
- **依赖与端点**：
  - 引入轻量官方标准库 `webauthn`（py_webauthn）写入 `requirements-server.txt` 与 `requirements-windows-desktop.txt`。
  - 内存一次性 Challenge 存储（TTL = 120s，使用后立即弹出销毁）。
  - 管理员 Passkey 端点（`/api/admin/webauthn/*`）：`register/options`、`register/verify`（需已登录管理员）、`login/options`、`login/verify`（公开，通过 IP 限流防刷）、`credentials` 列表与 `DELETE /{id}`。
  - 用户 Passkey 端点（`/api/auth/webauthn/login/*` 与 `/api/account/webauthn/*`）：**设计决策**：Passkey 登录仅授予站内登录态 `lky_user_session`，若用户启用了个人隐私库（Vault），登录后照常按既有「输入站内密码解锁个人数据」卡片解锁 Vault（保持「密码派生保护 Vault、管理员不可见」安全底线不变，不绕过 E2EE）。
- **安全上下文降级**：
  - 前端检测 `window.isSecureContext && typeof PublicKeyCredential !== 'undefined'`：在 `https://<domain>` 与 `http://localhost[:port]` 正常展示 Windows Hello / Touch ID / Face ID / Google 通行密钥按钮；在裸局域网 IP / `127.0.0.1` 下自动隐藏注册/登录按钮并显示一行温和说明（提示改用 `http://localhost` 或 HTTPS，期间使用 30 天记忆会话）。
  - `rp_id` 与 `expected_origin` 按请求合法白名单（`_allowed_origins`）动态解析并严格校验（`localhost` / 自定义公网域名）。

### 4.4 邀请码全模式可开关
- 解除 `server/config.py` 与 `server/routers/admin.py` 中 `RUN_MODE == "public"` 对 `require_invite_code = False` 的硬拦截。
- 在 `server/static/admin.html` 的 **KPI 总览舱**（紧邻「全站远程车控总开关」）新增 **「新用户注册邀请码」开关条**：
  - 开启 → 注册页强制校验 20 位 Ed25519 邀请码；
  - 关闭 → 注册页隐藏邀请码输入，直接开放注册（仍受 `MAX_ACCOUNTS` 名额上限与 IP 限流保护）；
  - 在 `RUN_MODE=public` 下从开启切换为关闭时，前端弹出一次确认框提示公网防滥用风险。

### 4.5 邮箱推送（QQ 邮箱 + Outlook SMTP + 自定义 SMTP）
- **后端核心模块（`src/lynkco/notify.py`，纯 Python 标准库 `smtplib` / `ssl` / `email.message.EmailMessage`，零新依赖）**：
  - 新增 `EMAIL_SMTP_PRESETS`：
    - `qq`：`smtp.qq.com` / `465` / `ssl`（附 3 步引导：网页版 QQ 邮箱 → 设置 → 账号与安全 → 开启 IMAP/SMTP 获取 16 位授权码）。
    - `outlook`：`smtp-mail.outlook.com` / `587` / `starttls`（附诚实提示：微软个人版 Outlook.com/Hotmail 已逐步停用普通密码直连 SMTP，请优先使用两步验证「应用密码」或企业 Microsoft 365 账号；如需免密个人邮箱可后续接入 OAuth2）。
    - `custom`：用户自定义 `host`、`port`、`security`（`ssl` / `starttls` / `none` 仅限局域网自建邮局）。
  - **SSRF 与加密边界（区分运行模式）**：
    - `RUN_MODE=public` 多租户模式下，自定义 SMTP 严格拒绝回环/私网/链路本地/CGNAT/Docker 内部 IP（含 DNS 解析后私网 IP 校验），且强制禁止 `security="none"`（仅允许 `ssl` / `starttls`）；
    - `RUN_MODE=self_hosted` 下允许局域网自建邮局与 `security="none"`，但始终复用 `_check_not_cloud_metadata_host()` 拦截云元数据地址。
  - SMTP 密码/授权码通过 `register_secret_value()` 全局脱敏；配置以密文存入现有 `notify_config_enc`（用户端）与管理员告警设置（`system_settings` 加密项），支持留空保留、显式清空与「发送测试邮件」。
  - `EMAIL_TO` 支持逗号分隔最多 5 个合法收件地址。

### 4.6 Server / Windows 端补齐 GitHub Device Flow + 首启 3 步引导
- 在 `server/services/gric_extract.py` 新增与 Android `GricExtractClient` 同契约的 Device Flow 方法：
  - `start_device_flow(client_id)` → 调用 `https://github.com/login/device/code`（`scope=public_repo workflow`）返回 `user_code`、`verification_uri`、`expires_in`、`interval`；
  - `poll_device_flow()` → 后台轮询授权令牌 → 自动确保用户账号下存在 Fork（若无则调用 `POST /repos/{upstream}/forks` 并等待就绪）→ 派发 `extract-gric-secret.yml` → 轮询下载解密 `CCSEAL1.` → 写入 `system_secrets` → **在 `finally` 块中清零内存中的临时 GitHub Token，绝不落盘**。
- **默认公开 Client ID（方案 A）**：在 `src/lynkco/gric_seal.py`（或 `src/lynkco/common.py`）与 Android `AppConfig.kt` 定义统一的 `DEFAULT_GITHUB_OAUTH_CLIENT_ID` 常量（仓库发布前由维护者在 GitHub 创建开启 Device Flow 的公开 OAuth App 填入，不含任何 Client Secret），同时保留环境变量 `GRIC_GITHUB_OAUTH_CLIENT_ID` 与设置页高级覆盖入口。若尚未填入真实 `Client ID`，UI 优雅回退为高亮引导 L1 免授权 3 步粘贴（支持自动识别 `SEALED_ENVELOPE=CCSEAL1.…`）。
- **管理后台首次部署 3 步卡片（`admin.html`）**：可折叠进度条——`① 应用签名密钥（自动静默拉取）` → `② 车联 GRIC 密钥（一键授权 / 可跳过仅用签到）` → `③ 手机扫码联动（支持切至用户端生成零顶号联动码）`。

---

## 5. 阶段二设计：Android 2.0 极简控车 UI 重构与双模式引擎

### 5.1 零重配迁移与双后端抽象
- **`AppConfig.kt` 增量字段**（全部带默认值，不改动现有字段语义及 `CURRENT_LEGAL_CONSENT_VERSION = 1`）：
  - `connectionMode: ConnectionMode = ConnectionMode.STANDALONE_LOCAL`（枚举：`STANDALONE_LOCAL` / `CLOUD_LINKED`）
  - `cloudServerBaseUrl: String = ""`
  - `cloudDeviceToken: String = ""`（经 `EncryptedConfigStore` AES-GCM 加密存储）
  - `cloudVaultToken: String = ""`（同上，服务器改密即失效，可在 App 内重输站内密码调用 `/api/public/mobile-link/reauth` 或 `/api/account/vault/unlock` 重新签发解锁）
  - `cloudAccountLabel: String = ""`
  - `themeMode: AppThemeMode = AppThemeMode.SYSTEM`（`SYSTEM` / `LIGHT` / `DARK`）
  - `featureGricEnabled: Boolean? = null`、`featureRemoteControlEnabled: Boolean? = null`、`featureServiceEnabled: Boolean? = null`（**设计决策**：`null` 表示老用户升级首次推导——若已配置 `gricSecret` 则为 `true`，若已开启 `remoteControlEnabledByUser` 则为 `true`，`service` 默认 `true`，保证升级后现有功能零消失）
  - `selectedCarModelOverride: String = ""`（为空时根据车型名称关键字自动匹配 `07` / `03` / `08` / `01` 矢量轮廓）
  - `customCarCoverUri: String = ""`（自选相册实车照片 URI）
  - `biometricLockEnabled: Boolean = false`
  - 邮箱推送字段：`emailPreset: String = ""`（`""` / `"qq"` / `"outlook"` / `"custom"`）、`emailHost`、`emailPort`、`emailSecurity`、`emailUsername`、`emailPassword`（加密存储）、`emailRecipients`。
- **双数据源抽象（`AppBackendRepository`）**：
  - `LocalBackendRepository`：封装现有 `ProtocolApiClient`、`Layer1VehicleClient`、`GricApiClient`、`RemoteControlEngine`、`CouponClient` 与 `ShizukuUiRunner`。
  - `CloudBackendRepository`：通过 `Authorization: Bearer ccm_...` + `X-CloudCheck-Vault` 调轻云签服务端全部 `/api/account/*` 接口；请求超时/不可达时**自动回显本地 `VehicleCacheStore` 最新快照**，顶栏标示 `离线缓存 · X 分钟前` 并拦截在线控车动作。
- **切入 `CLOUD_LINKED` 时的本地任务与凭据处理（已确认 · 选项 A）**：
  - 扫码绑定成功切入瞬间，自动取消手机全部本地 `AlarmManager` 定时（`DailyAlarmScheduler`、`CouponAlarmScheduler`、`DepartureAlarmScheduler`）并停止 `AutomationForegroundService`，杜绝后台偷偷刷新顶掉服务器会话。
  - 若 `ProtocolStateStore` 存在旧单机领克凭据，立即弹窗让用户二选一：**「清空本地领克凭据（推荐）」** 或 **「冻结保留以便退回单机（联动期间严禁任何模块唤醒）」**。
- **双向设置同步（已确认 · 选项 A）**：
  - 在 `CLOUD_LINKED` 模式下，`SettingsScreen` 清晰分为两区：「**云端账号设置**」（双向调用 `PUT /api/account/settings` 同步邮箱 SMTP / Bark / 飞书 / 钉钉 / 企微与调度窗口并遵循 `RUN_MODE=public` 限制，`POST /api/account/vehicle/departure-plan`、`POST /api/account/run-now`）与「**本机偏好**」（主题、生物识别、车型外观、Dock 显隐）。
- **明文网络安全策略（`network_security_config.xml` + 代码层白名单）**：
  - 生产默认全局禁止明文 HTTP；
  - `CloudBackendRepository` 内部使用 OkHttp 在发起请求前做严格 URL 校验：仅对 `localhost`、`127.0.0.1`、RFC1918 私网 IP（`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`）以及 **Tailscale WireGuard 隧道段 `100.64.0.0/10`** 放行 `http://`；其余所有公网 IP 与域名（含 `.ts.net` 域名）强制要求 `https://`（XML 中声明 `cleartextTrafficPermitted="true"` 仅用于绕开系统无法表达 CIDR 的限制，实际放行严格由代码层白名单把关）。

### 5.2 视觉、图标与动效规范（严格对齐已定稿原型）
- **桌面图标**：基于 `server/static/favicon.svg` 精确路径重写 `ic_launcher_background.xml`（纯白 `#FFFFFF`）、`ic_launcher_foreground.xml`（墨黑 `#111317` 云朵对勾主线 + 22% 透明双线余韵）与 Android 13+ `ic_launcher_monochrome.xml`，更新 `mipmap-anydpi-v26/ic_launcher.xml`。
- **Mist Studio 主题（`AppTheme.kt`）**：
  - 禁用 Android 12+ 系统壁纸动态取色（防止冲花品牌素笺色系）；
  - 日间：`bg=#E8EAEE` / `bgHi=#F5F6F8` / `ink=#111317` / `muted=#5C6370` / `activePill=#CEE9FF`（`#0A4576` 字）/ `accent=#319AF6` / `amber=#F59E0B`；
  - 夜间：`bg=#1C1F24` / `bgHi=#23272E` / `ink=#ECEFF4` / `muted=#9AA4B4` / `activePill=#4AA7F8@28%`（`#CCE8FF` 字）/ `accent=#52ACF8` / `amber=#FFB020`。
  - 全屏背景层：轻量 Compose `Canvas` 移植 `bg-lines.js` 的 6 条低对比流动丝带曲线（尊重系统「减少动画」无障碍设置）。
- **2.7s 纯矢量首次启动开屏动画（`VectorSplashOverlay.kt`）**：
  - 仅在进程冷启动且未跳过时播放 1 次（带右上角「跳过」按钮）：`破晓之光琥珀/光刃微闪 → 单笔墨黑领克 07 轮廓 PathMeasure 描边 → 尾灯红光余韵 → 黑线云朵对勾 Logo 与 CLOUDCHECK 字标 → 淡入主界面`。
- **液态玻璃分体式悬浮 Dock（`LiquidGlassDock.kt`）**：
  - **左侧主胶囊**（最多 4 项，动态计算）：
    - 未开 GRIC：自动收起隐藏左侧胶囊，主界面退化为纯净「轻云签服务台」单页；
    - 已开 GRIC：常驻 `爱车`；按开关依次纳入 `车控`（需开启远程车控）、`行程`（随 GRIC 开启）、`服务`（开启签到或售后领券时显示）。
    - **样式还原参考图 4**：选中项填充柔和冰蓝椭圆内胶囊，**仅选中项同时展示「紧凑线性图标 + 文字」**；未选中项**纯文字无图标**，留白充足。
  - **右侧独立圆形液态玻璃球**（`58dp` 等高正圆，与主胶囊间距 `10dp`）：
    - 点击弹出液态玻璃底部抽屉（执行日志与诊断、设置中心、扫码绑定/切换模式、深浅色切换）；兼容 Android 12+ `RenderEffect` 真高斯模糊与 API 29–30 半透明霜白高光降级。
- **领克全世代黑线矢量车模与交互舞台（`LynkVectorCarStage.kt`）**：
  - **4 款侧视车模**（全部纯墨黑静止轮廓、零浮空彩线、粗实双五辐旋转轮毂）：`07 EM-P`、`03 冠军版 Pro`、`08 EM-P`（运动溜背 SUV）、`01`（经典紧凑 SUV），依据车辆真实车系字段自动映射并支持车主手动覆盖或切换自选相册实车封面。
  - **真实车控联动动画**：
    - **琥珀黄闪灯**（`#F59E0B` / `#FFB72B` + 径向暖光晕）：锁车/解锁/寻车触发双闪确认；
    - **行驶中动态驾驶动画与安全推断契约**：双端解析器（`src/lynkco/vehicle.py`、`GricStatusParser.kt`）优先防御性解析可选实时字段 `speed_kmh: float | None`、`gear_label: str | None`（若上游报文返回）；若上游未返回，则以 `engine_running == true && electric_park_brake == false` 安全推断行驶态（避免驻车远程启动开空调时误判行驶并锁死控车），此时播放平滑标准行驶动画（双五辐轮毂逆时针旋转、车身悬架微弹、路面虚线与车顶流线左→右掠过、近光灯锥与细红尾灯常亮）并仅展示 `行驶中`，**绝不伪造虚构车速数字**，同时自动置灰门锁/尾门防误触；
    - **四门独立开闭动画**：俯视图围绕真实铰链旋开（前门 `44°` 联动外后视镜，后门 `40°`，直接点击车门切换或显示真实车况态）；侧视图呈现 2.5D 透视外推门板与门边琥珀警示灯（关门时 100% 纯净）；
    - **跟手下拉 3D 旋转俯视底盘 UI**：Compose `pointerInput(verticalDrag)` 驱动 `graphicsLayer { cameraDistance; rotationX; rotationZ; scaleX/Y; alpha }` 在侧视车模与俯视底盘（轿车/SUV 双轮廓）间 1:1 跟手过渡，展示四轮 **胎压（`bar`）+ 胎温（`°C`）+ 异常琥珀警示 + 总里程 ODO / 小计 / 距保养**。
  - **分级车控确认与免责倒计时兼容（已确认 · 选项 A）**：
    - `CLOUD_LINKED` 模式对齐服务端 `REMOTE_CONTROL_DISCLAIMER_WAIT_SEC = 50` 倒计时与状态查询；`STANDALONE_LOCAL` 保留既有 `10` 秒免责；
    - 启用远程车控后，**低风险动作**（双闪寻车、空调/座椅舒适控制）一键直发；**高危动作**（远程解锁、开关尾门、远程启动/熄火、开窗/天窗）弹二次确认（若启用指纹/面容解锁可直接走 `BiometricPrompt` 快捷放行，并按车辆要求附带车控安全码 PIN）。
  - **去 AI 味排版**：顶栏无边框透明设计，以大号等宽数字、`3px` 细水平发丝进度条与水平分割线列表组织信息；严禁堆砌 2×2 彩色标签盒子。

### 5.3 Android 生物识别、邮箱推送与细化向导
- **生物识别（`androidx.biometric:biometric:1.1.0`）**：
  - 设置中心新增「指纹 / 面容快捷解锁」开关（支持 `BIOMETRIC_STRONG | DEVICE_CREDENTIAL`）；启用后冷启动回前台及触发高危车控（远程解锁/尾门/启动等）可唤起系统指纹/面容验证（仅作本地 UI 解锁锁屏保护，不替代服务端 E2EE）。
- **纯 Kotlin 邮箱推送（`notify/SmtpEmailClient.kt`）**：
  - 基于 JDK 原生 `SSLSocket`（465 SSL）/ `Socket` + `STARTTLS`（587）实现最小 RFC 5321/AUTH LOGIN/PLAIN SMTP 客户端（零重型 JavaMail 依赖，避免 APK 暴涨和 R8 报错），纳入 `NotificationDispatcher.kt` 统一调度与脱敏注册，支持 QQ / Outlook / 自定义 SMTP 预设与一键测试发信。
- **双路径开箱向导（`OnboardingFlow.kt`）**：
  - 步骤 1：合规条款（保持版本 `1`）；
  - 步骤 2：模式分流——「**我有服务器 / Windows 版（推荐 · 扫码零顶号）**」vs「**仅用手机独立运行**」；
  - 选云端联动 → 直接唤起相机/相册扫 `cclink://v1`，3 步变 1 步直进主页；
  - 选单机独立 → 勾选启用功能（未勾不引导且主页隐藏）→ 协议登录（应用签名密钥静默拉取绿灯）→ 按需引导 GRIC Device Flow（一键授权自动 Fork）。
- **单机版 Shizuku 实时分步探测清单（`ShizukuGuideSheet.kt`）**：
  - 仅在用户主动选择 `SHIZUKU_UI` 模拟点击模式时展示，5 步状态自动探测打钩：
    1. 检测 Shizuku 是否已安装（未装给官方发布页直达按钮）；
    2. 按手机品牌（Pixel / 小米 / OPPO / vivo / 三星 / 通用）展开「开发者选项 → 无线调试 → 配对码」分步卡片，附一键跳转系统开发者设置按钮；
    3. 每 2 秒自动探测 `Shizuku.pingBinder()` 服务上线状态；
    4. 一键发起 Shizuku 权限授权；
    5. 自动执行 `echo ok` 探活验证，并在底部折叠「手机重启后 10 秒恢复贴士」。

---

## 6. 阶段三设计：端云联调、离线测试与无损发布

- **离线单测矩阵（全 Mock，零真实网络/实体机/SMTP）**：
  - Core/Server：`.venv\Scripts\python.exe -m compileall -q src tests server` + `.venv-server\Scripts\python.exe -m unittest discover -s server/tests`（新增 `test_mobile_link.py`、`test_webauthn.py`、`test_email_notify.py`、`test_gric_device_flow.py`、`test_invite_toggle.py`）。
  - Android：`gradlew.bat testDebugUnitTest assembleDebug assembleRelease`（新增 `CloudBackendRepositoryTest.kt`、`SmtpEmailClientTest.kt`、`DynamicDockRulesTest.kt`、`V2MigrationCompatTest.kt`），校验 `apksigner verify` 仍为永久证书 `9770133e...`。
- **真机验收清单（Pixel 9 Pro XL `<DEVICE_SERIAL>` + 本机 Windows `localhost:8100`）**：
  1. `adb -s <DEVICE_SERIAL> install -r` 从 `versionCode=9` 无损升级至 `versionCode=10`（`firstInstallTime` 与 `ceDataInode/deDataInode` 不变，单机老配置 100% 保留）；
  2. Windows 桌面版 `http://localhost:8100` 验证 Windows Hello Passkey 注册与免密登录 + 30 天记忆；
  3. 桌面端开启局域网访问并生成 `cclink://v1` → Pixel 扫码进入云端联动 → 手机与 Web 同时刷新车况确认零顶号，关闭桌面端确认手机自动回显缓存并提示离线只读；
  4. Pixel 真机验证新桌面黑线白底云 Logo、2.7s 启动矢量动画、4 款车型黑线切换、下拉跟手 3D 旋转俯视胎压/胎温/ODO、四门开闭动画、琥珀黄闪灯与液态玻璃分体 Dock。

---

## 7. 留给实现者的决定（Left to the Builder）

以下细粒度工程决策由实现计划与编码阶段自行敲定，不改变产品行为：
- Kotlin SVG/Path 数据文件拆分方式（单文件或按 `07/03/08/01` 分模块）与动画弹簧阻尼系数微调。
- `mobile_devices.last_seen_at` 写放大节流窗口（建议 60s）与 Passkey Challenge 内存过期清理时机。
- `SmtpEmailClient.kt` 的 socket 超时值（建议连接 8s、读取 15s）与行尾规范（CRLF）。
- `server/routers/account.py` 与前端 `admin.js` / `app.js` 的具体 DOM ID 命名与模块化拆分。
- Android 新 UI 对应的 Compose 预览与单元测试夹具数据（所有车牌、VIN、手机号、位置坐标必须使用虚构值）。

---

## 8. 已确认决策清单（含架构师代决项）

### 8.1 用户明确拍板项
1. **端云联动模式**：同时支持方案 A（云端代理零顶号）与方案 B（保留后台仅同步密钥码），Windows 端默认 `localhost` 并附局域网开关与外网接入引导。
2. **UI 骨架与视觉基准**：采用方案 1 动态 Dock（最多 4 栏：`爱车 / 车控 / 行程 / 服务`，纯签到自动收起胶囊）+ 液态玻璃分体悬浮圆球（二级收纳日志与设置）+ 博客 *Mist Studio* 雾白素笺 + 黑线白底云朵对勾图标 + 2.7s 纯矢量启动动画 + 领克全世代纯黑线侧视车模（`07 / 03 / 08 / 01`）+ 琥珀黄闪灯 + 行驶动画 + 四门开闭动画 + 下拉跟手 3D 旋转俯视 UI（胎压/胎温/ODO）。
3. **三端引导与认证**：GitHub Device Flow 方案 A（内置公开 `Client ID`，无 Secret，允许覆盖）；管理员/用户保持登录 30 天 + WebAuthn Passkeys + Android `BiometricPrompt`；邀请码全模式可动态开关；QQ 邮箱 + Outlook SMTP 预设 + 自定义 SMTP；单机版 Shizuku 实时分步探测清单。
4. **实施路线**：路径 1 三阶段渐进交付。
5. **联动切换与车控确认（选项 A + A）**：切入云端联动自动停用本地闹钟并弹窗选择「清空 / 冻结保留」旧单机凭据，手机设置支持双向同步云端设置；首次车控联动遵循服务端 50 秒免责，启用后低风险一键直发、高危二次确认（可指纹/面容快捷放行 + 按需 PIN）。

### 8.2 架构师代决项（请审阅时一并核对）
1. **改密恢复机制**：保持改密递增 `token_version` 同时吊销 `ccm_` 与 `vault_token`；新增限流 `POST /api/public/mobile-link/reauth` 经 `CCSEAL1.` 重签发，且 `POST /api/account/vault/unlock` 仅对无 Cookie 的 Bearer 移动端请求回传 JSON `vault_token`。
2. **远控后状态一致性**：`control/poll` 确认指令终端成功后，服务端按 5 秒去重免冷却补刷一次 `vehicle_snapshot_enc`；客户端配合 15 秒乐观状态覆盖并静默处理 `429 manual_cooldown`。
3. **SSRF 与 Tailscale HTTP 边界**：`RUN_MODE=public` 的自定义 SMTP 严禁内网/回环/CGNAT/无加密 `none`；Android 明文 `http://` 白名单放行 `localhost`、`127.0.0.1`、RFC1918 私网 IP 及 Tailscale `100.64.0.0/10`，其余公网 IP/域名（含 `.ts.net`）强锁 `https://`。
4. **行驶态推断规则**：双端防御性预留 `speed_kmh` / `gear_label` 解析，上游未提供时安全回退 `engine_running == true && electric_park_brake == false`（不伪造假车速数字）。
5. **Passkey 与 Vault 隔离**：Web 端 Passkey 登录仅授予站内登录态，若启用 Vault 仍需站内密码解锁个人隐私库，守住「密码派生 E2EE、管理员不可见」底线。
