# CloudCheck 2.0 阶段一：Server 与 Windows 桌面端基座 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 交付轻云签 2.0 服务端与 Windows 桌面基座，支持 `cclink://v1` 端云零顶号联动、可吊销设备令牌、改密恢复与远控补刷、30 天免登与 WebAuthn Passkeys、全模式邀请码可动态开关、QQ/Outlook/自定义 SMTP 邮箱推送、Server/Windows GitHub Device Flow 与首启 3 步引导，以及 Windows `localhost` 切换与局域网/外网地址配置。

**Architecture:** 复用现有 FastAPI + SQLite WAL + User Vault E2EE（X25519）体系；通过双鉴权层（浏览器 Cookie vs `Authorization: Bearer ccm_...` + `X-CloudCheck-Vault`）将既有 `/api/account/*` 路由无缝暴露给移动端。邮箱推送采用 Python 标准库 `smtplib`/`ssl`/`email.message.EmailMessage`（零新增依赖），WebAuthn Passkeys 引入官方 `webauthn`（`py_webauthn`），Windows 桌面版沿用 `server/desktop_win.py` 现有托盘与 `.env.server` 机制。

**Tech Stack:** Python 3.12+（`.venv` 核心单测 / `.venv-server` via `uv` 服务端运行与测试）、FastAPI、SQLite WAL、cryptography、py_webauthn、stdlib `smtplib`/`ssl`、Vanilla JS/CSS、PyInstaller/pywebview。

**Spec:** `docs/superpowers/specs/2026-12-26-cloudcheck-2.0-unified-design.md`

## Global Constraints

- **Shell 环境**：本机为 Windows PowerShell 5.1，禁止使用 `&&`、`||` 或缺失的 POSIX 命令；串联依赖步骤使用 `; if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE };`。
- **隐私与密钥红线**：严禁在源码中硬编码任何领克第三方官方密钥（`nativeAppKey`、`nativeAppSecret`、`gricSecret` 等）；严禁打印或落盘明文 SMTP 授权码、设备令牌 `ccm_`、GitHub 临时令牌或用户手机号/VIN。
- **管理员不可见红线**：服务端永不用 `SERVER_MASTER_KEY` 封装保存用户隐私库私钥（User Vault 私钥仅以用户密码派生包裹及短期会话封装存在）；管理后台始终不展示任何车辆/GPS/轨迹/控车数据。
- **测试隔离红线**：所有单元测试 100% 离线运行，使用 `tempfile.TemporaryDirectory()` 与 Mock HTTP/SMTP/Socket；严禁连接真实领克网关、真实 SMTP、真实 GitHub 或真实手机；测试前后调用 `common.clear_registered_secrets()`。
- **Git 纪律**：本计划不包含自动 `git commit` 或 `git push` 步骤；仅在用户明确指示时执行提交。

## Review Focus

1. **CSRF 混合鉴权绕过**：浏览器请求同时携带 `lky_user_session`（或 `lky_admin_session`）Cookie 与伪造 `Authorization: Bearer ccm_...` 头时，**绝不可**豁免 CSRF 校验（断言测试归属 **Task 4**）。
2. **Web 端 `vault_token` 泄露**：Web Cookie 鉴权调用 `POST /api/account/vault/unlock` 时，JSON 响应**绝不可**包含 `vault_token`；仅无浏览器 Cookie 的移动端 Bearer 请求可返回 `vault_token`（断言测试归属 **Task 4**）。
3. **公网多租户 SMTP SSRF**：`RUN_MODE=public` 下自定义 SMTP 指向字面私网/回环/CGNAT IP、**DNS 解析后落入私网/回环 IP 的域名**或 `security="none"` 时，必须拒绝保存与发送（断言测试归属 **Task 2**）。
4. **驻车远程启动误判行驶**：上游仅返回 `engine_running=True` 且 `electric_park_brake=True`（或未提供车速/挡位）时，`is_driving` 必须为 `False` 且 `speed_kmh` 为 `None`，绝不伪造车速数值（断言测试归属 **Task 1**）。
5. **改密全链路吊销与恢复**：用户执行 `PUT /api/account/password` 后，旧 `ccm_` 令牌立即返回 `401 session_revoked`；移动端调用 `POST /api/public/mobile-link/reauth` 凭新密码可通过 `CCSEAL1.` 信封换发新 `ccm_` 与 `vault_token`（断言测试归属 **Task 4**）。

---

### Task 1: 车况可选速度/挡位解析与行驶态安全推断

**Files:**
- Modify: `src/lynkco/vehicle.py:2135-2235`
- Test: `tests/test_workflows_and_cli.py`

**Interfaces:**
- Consumes: `src/lynkco/vehicle.py` 既有 `_first_present`、`_safe_bool`、`_safe_float`、`parse_gric_vehicle_status`。
- Produces: `parse_gric_vehicle_status(...)` 返回的 `security`（或同级 `running`）字典新增 3 个可选字段：`speed_kmh: float | None`、`gear_label: str | None`、`is_driving: bool | None`。

- [ ] **Step 1: Write failing tests in `tests/test_workflows_and_cli.py`**

新增测试方法 `test_parse_gric_vehicle_status_driving_inference`：
- 断言用例 A（驻车远程启动）：`engineEnableRunning="1"`、`electricParkBrakeStatus="1"`、无车速/挡位 → `speed_kmh is None`、`gear_label is None`、`is_driving is False`。
- 断言用例 B（安全回退行驶推断）：`engineEnableRunning="1"`、`electricParkBrakeStatus="0"`、无车速/挡位 → `speed_kmh is None`、`gear_label is None`、`is_driving is True`。
- 断言用例 C（显式速度与挡位优先）：`vehicleSpeed="42.5"`、`gearPosition="D"`、`electricParkBrakeStatus="0"` → `speed_kmh == 42.5`、`gear_label == "D"`、`is_driving is True`；`vehicleSpeed="0"`、`gearPosition="P"` → `speed_kmh == 0.0`、`gear_label == "P"`、`is_driving is False`。

- [ ] **Step 2: Run test to verify failure**

Run: `.\.venv\Scripts\python.exe -m unittest tests.test_workflows_and_cli -k driving_inference -v`  
Expected: FAIL（字段缺失或键错误）。

- [ ] **Step 3: Implement defensive speed/gear parsing & `is_driving` inference in `src/lynkco/vehicle.py`**

- 在 `parse_gric_vehicle_status` 中读取可选键（`speed_kmh`: `vehicleSpeed` / `speed` / `avgSpeedKmh`（仅当位于实时 `running` 节且非负合理区间 `0 <= v <= 350`）；`gear_label`: `gearPosition` / `gear` / `shiftPosition` 归一化为大写短标签如 `P`/`R`/`N`/`D`）。
- 计算 `is_driving`：若 `speed_kmh is not None` 则 `speed_kmh > 0.5`；否则若 `gear_label in ("P", "N")` 则 `False`；否则若 `engine_running is True and electric_park_brake is False` 则 `True`；否则若 `engine_running is False or electric_park_brake is True` 则 `False`；其余情况为 `None`。绝不填入虚构车速数字。

- [ ] **Step 4: Run tests to verify pass**

Run: `.\.venv\Scripts\python.exe -m unittest tests.test_workflows_and_cli -k driving_inference -v`  
Expected: PASS。

---

### Task 2: QQ / Outlook / 自定义 SMTP 邮箱推送与双模式 SSRF 防护

**Files:**
- Modify: `src/lynkco/notify.py`
- Modify: `server/models.py`
- Modify: `server/services/account_service.py`
- Modify: `server/services/admin_alert.py`
- Modify: `server/routers/admin.py`
- Create: `server/tests/test_email_notify.py`

**Interfaces:**
- Consumes: `src/lynkco/common.py`（`register_secret_value`、`redact_text`）、`server/config.py`（`_check_not_cloud_metadata_host`、`ServerConfig.run_mode`）。
- Produces:
  - `src/lynkco/notify.py`:
    - `EMAIL_SMTP_PRESETS: dict[str, dict[str, Any]]`（含 `"qq"`: `smtp.qq.com:465/ssl`、`"outlook"`: `smtp-mail.outlook.com:587/starttls`、`"custom"`）
    - `validate_email_smtp_config(cfg: Mapping[str, Any], *, run_mode: str = "self_hosted", dns_resolver: Callable[[str], list[str]] | None = None) -> dict[str, Any]`
    - `send_email_notification(cfg: Mapping[str, Any], title: str, body: str, *, run_mode: str = "self_hosted", smtp_factory: Callable[..., Any] | None = None) -> dict[str, Any]`
    - `send_notifications_for_account(...)` 新增邮箱渠道分发。
  - `server/models.py`: `AccountSettingsUpdateRequest` 与 `AdminAlertChannelsUpdateRequest` 新增字段：`email_preset: str | None = None`、`email_host: str | None = None`、`email_port: int | None = None`、`email_security: str | None = None`（`ssl`/`starttls`/`none`）、`email_username: str | None = None`、`email_password: str | None = None`（留空保留）、`email_recipients: str | None = None`、`clear_email: bool = False`。
  - `server/services/account_service.py`: 摘要 `notify.email` 仅回传脱敏状态 `{ "configured", "preset", "host", "port", "security", "username_masked", "recipients_masked", "has_password" }`，永不回传明文密码。

- [ ] **Step 1: Write failing tests in `server/tests/test_email_notify.py`**

覆盖以下断言：
1. `test_qq_and_outlook_presets_match_spec`：断言 `qq` 为 `smtp.qq.com:465/ssl`，`outlook` 为 `smtp-mail.outlook.com:587/starttls`。
2. `test_public_mode_blocks_private_dns_and_plaintext_smtp`：注入 Mock `dns_resolver` 使 `"evil.example.com"` 返回 `["10.0.0.5"]` / `["127.0.0.1"]` / `["100.64.0.9"]` → `RUN_MODE=public` 抛 `ValueError`；`security="none"` → `RUN_MODE=public` 抛 `ValueError`；`RUN_MODE=self_hosted` 允许 `192.168.1.50` + `security="none"` 但仍阻断 `169.254.169.254`。
3. `test_send_email_ssl_and_starttls_with_mock_smtp`：验证 QQ 465 调用 `SMTP_SSL`、Outlook 587 调用 `SMTP` + `starttls()` + `login()` + `send_message()`，异常日志中 SMTP 授权码被 `redact_text` 脱敏。
4. `test_email_recipients_max_five_and_incremental_secret_retention`：超过 5 个收件人拒绝；通过 `PUT /api/account/settings` 留空 `email_password` 保留原加密授权码，`clear_email=True` 才清空；`GET /api/account/me` 不含明文授权码。
5. `test_admin_alert_email_roundtrip_and_test_send`：验证管理员告警通道可加密保存并触发 Mock 测试发信。

- [ ] **Step 2: Run test to verify failure**

Run: `.\.venv-server\Scripts\python.exe -m unittest server.tests.test_email_notify -v`  
Expected: FAIL（`EMAIL_SMTP_PRESETS` / `validate_email_smtp_config` 未定义）。

- [ ] **Step 3: Implement `EMAIL_SMTP_PRESETS`, `validate_email_smtp_config`, `send_email_notification` in `src/lynkco/notify.py` and wire account/admin services**

- 使用 stdlib `smtplib`、`ssl.create_default_context()`、`email.message.EmailMessage`；连接与读取超时设为 `15s`。
- `validate_email_smtp_config` 在 `run_mode == "public"` 时拒绝 `security == "none"`，校验字面 IP 与 DNS 解析结果均非 loopback / private / link_local / reserved / CGNAT（`100.64.0.0/10`）/ multicast / unspecified；最多 5 个合法收件地址。
- 在 `server/services/account_service.py`、`server/services/admin_alert.py`、`server/routers/admin.py` 与 `server/models.py` 完成密文存取（沿用既有 `notify_config_enc` 及 `system_settings` 加密字段）、脱敏返回与「测试推送」。

- [ ] **Step 4: Run tests to verify pass**

Run: `.\.venv-server\Scripts\python.exe -m unittest server.tests.test_email_notify -v`  
Expected: PASS（5/5 OK）。

---

### Task 3: 30 天免登与全模式邀请码动态开关

**Files:**
- Modify: `server/routers/__init__.py`
- Modify: `server/models.py`
- Modify: `server/routers/auth.py`
- Modify: `server/config.py`
- Modify: `server/routers/admin.py`
- Modify: `server/tests/test_server_core.py`
- Modify: `server/tests/test_server_api.py`
- Create: `server/tests/test_invite_toggle.py`

**Interfaces:**
- Consumes: 现有 `set_admin_session_cookie`、`set_user_session_cookie`、`AuthService.is_invite_required`。
- Produces:
  - `ADMIN_COOKIE_REMEMBER_TTL_SEC = 30 * 24 * 3600`（`2_592_000`）
  - `USER_COOKIE_TTL_SEC = 7 * 24 * 3600`、`USER_COOKIE_REMEMBER_TTL_SEC = 30 * 24 * 3600`
  - `set_user_session_cookie(response, app_state, account_id, token_version, *, remember_me: bool = False) -> int`
  - `LoginRequest` 新增 `remember_me: bool = True`
  - `RUN_MODE=public` 下 `load_server_config()` 与 `PATCH /api/admin/settings` 均允许 `require_invite_code = False`（默认仍为 `True`）。

- [ ] **Step 1: Write failing tests in `server/tests/test_invite_toggle.py`**

覆盖：
1. `test_admin_remember_me_ttl_is_30_days`：`POST /api/admin/login` 带 `remember_me=True` 返回 `session_ttl_sec == 2592000`，`remember_me=False` 返回 `43200`。
2. `test_user_login_remember_me_ttl_is_30_days`：`POST /api/auth/login` 带 `remember_me=True` 返回 `session_ttl_sec == 2592000` 且 Cookie `Max-Age=2592000`。
3. `test_public_mode_allows_disabling_invite_code_and_enforces_slots`：`RUN_MODE=public` 管理员执行 `PATCH /api/admin/settings` 设 `require_invite_code=False` 返回 `200`，`/api/public/info` 随之反映 `require_invite_code: False`，且注册仍受 `MAX_ACCOUNTS` 名额上限拦截；重新设为 `True` 后无邀请码注册被拒。

- [ ] **Step 2: Run test to verify failure**

Run: `.\.venv-server\Scripts\python.exe -m unittest server.tests.test_invite_toggle -v`  
Expected: FAIL（`session_ttl_sec == 604800` 且 `public` 拒绝 `require_invite_code=False`）。

- [ ] **Step 3: Implement 30-day TTL & unrestricted invite toggle; update legacy assertions in `test_server_core.py` & `test_server_api.py`**

- `server/routers/__init__.py` 更新常量及 `set_user_session_cookie` / `set_user_vault_cookie` 支持 `ttl_sec` 参数（保持 Vault Cookie 与登录会话同生命周期）。
- `server/config.py:269` 改为 `_env_bool(source, "REQUIRE_INVITE_CODE", is_public)`（`public` 默认仍开，允许通过环境变量或后台动态关闭）。
- `server/routers/admin.py:811` 移除对 `RUN_MODE == "public"` 关闭邀请码的 `400` 硬拒绝。
- 更新 `server/tests/test_server_core.py`、`server/tests/test_server_api.py` 中原先断言“public 强制不可关闭邀请码”的旧用例，改为验证“默认开启、显式关闭可生效”。

- [ ] **Step 4: Run tests to verify pass**

Run: `.\.venv-server\Scripts\python.exe -m unittest server.tests.test_invite_toggle server.tests.test_server_core server.tests.test_server_api -v`  
Expected: PASS。

---

### Task 4: 端云零顶号联动后端基座（`cclink://v1` + `mobile_devices` + 双鉴权 + 改密恢复 + 远控补刷）

**Files:**
- Modify: `server/db.py`
- Create: `server/services/mobile_link.py`
- Modify: `server/models.py`
- Modify: `server/routers/__init__.py`
- Modify: `server/main.py`
- Modify: `server/routers/account.py`
- Modify: `server/routers/public.py`
- Modify: `server/services/task_executor.py`
- Create: `server/tests/test_mobile_link.py`

**Interfaces:**
- Consumes: `server/qr_svg.py`（`render_qr_data_uri`）、`src/lynkco/gric_seal.py`（`seal_gric_payload`）、`server/crypto.py`（`CryptoBox`、`unwrap_user_vault_private_key`）、`server/services/account_service.py`、`server/services/task_executor.py`。
- Produces:
  - SQLite 表 `mobile_devices`（`id`, `account_id`, `device_name`, `token_hash`, `token_version`, `last_seen_at`, `last_ip`, `created_at`, `revoked_at`）。
  - `MobileLinkService`:
    - `create_link_session(account_id: str, token_version: int, vault_priv_raw: bytes, *, base_url: str, device_name: str) -> dict[str, Any]`（内存会话 TTL=300s、max_attempts=3、max_per_account=10，返回 `session_id`、`link_uri`（`cclink://v1?...`）、`qr_svg_data_uri`、`expires_at`；**绝不写 Vault 私钥入 SQLite**）
    - `claim_link_session(session_id: str, proof: str, client_pub_x25519: str, device_name: str, *, client_ip: str) -> dict[str, Any]`（返回 `CCSEAL1.` 信封，含 `device_token` `ccm_<43B>`、`vault_token`、`account_id`、`account_label`、`server_base_url`、`api_version: 2`）
    - `reauth_mobile_device(identifier: str, password: str, device_name: str, client_pub_x25519: str, *, client_ip: str) -> dict[str, Any]`（验密后用内存 Vault 私钥重新签发新 `ccm_` 与 `vault_token` 并封装 `CCSEAL1.`）
    - `authenticate_bearer_token(raw_token: str, *, client_ip: str) -> dict[str, Any] | None`（恒定时间匹配 `token_hash`，检验 `revoked_at IS NULL` 与 `token_version` 一致，60s 节流更新 `last_seen_at` / `last_ip`）
    - `list_devices(account_id: str) -> list[dict[str, Any]]`、`revoke_device(account_id: str, device_id: str) -> bool`
  - 路由：
    - `POST /api/account/mobile-link/create`（需登录 + Vault 已解锁 + CSRF）
    - `POST /api/public/mobile-link/claim`（公开，IP 限流 `15/60s`，豁免 CSRF）
    - `POST /api/public/mobile-link/reauth`（公开，IP+标识限流防暴力，豁免 CSRF）
    - `GET /api/account/mobile-devices`、`DELETE /api/account/mobile-devices/{device_id}`
    - `POST /api/account/vault/unlock`：仅当 `request.state.auth_via_bearer is True`（无浏览器 Cookie 且 Bearer 验签通过）时 JSON 回传 `vault_token`。
  - `task_executor.py`：`poll_vehicle_remote_control` 终端 `success == True` 时按 5s 去重保护自动内部补刷一次 `vehicle_snapshot_enc`（豁免 `manual_cooldown_sec`，失败不影响控车结果）。

- [ ] **Step 1: Write failing tests in `server/tests/test_mobile_link.py`**

覆盖 6 个关键测试：
1. `test_create_and_claim_mobile_link_e2ee_and_single_use`：创建 `cclink://v1` → 检查 SQLite 无私钥/无明文令牌 → 错误 `proof` 满 3 次会话自动销毁 → 正常用临时 X25519 认领解密出 `ccm_` + `vault_token` → 二次认领返回 `404`。
2. `test_bearer_accesses_account_me_and_revoke_blocks`：移动端持 `Authorization: Bearer ccm_...` + `X-CloudCheck-Vault` 访问 `GET /api/account/me` 成功解封 Vault 数据；Web `DELETE /api/account/mobile-devices/{id}` 踢下线后立即返回 `401`。
3. `test_mixed_cookie_and_fake_bearer_never_bypasses_csrf`（Review Focus #1）：携带有效 `lky_user_session` Cookie + 伪造 `Authorization: Bearer ccm_fake` 发送 `PUT /api/account/settings` 无 CSRF 头 → 必须返回 `403 csrf_invalid`。
4. `test_vault_unlock_returns_token_only_for_pure_bearer`（Review Focus #2）：Web Cookie 调用 `POST /api/account/vault/unlock` → 响应 JSON 不含 `vault_token`；纯 Bearer 调用 → 响应 JSON 包含可用 `vault_token`。
5. `test_password_change_revokes_ccm_and_reauth_recovers`（Review Focus #5）：`PUT /api/account/password` 改密后旧 `ccm_` 立即 `401 session_revoked`；`POST /api/public/mobile-link/reauth` 凭新密码经 X25519 `CCSEAL1.` 成功换发新 `ccm_` + `vault_token` 且旧密码失败。
6. `test_remote_control_poll_success_refreshes_snapshot_bypassing_cooldown`：模拟 `manual_cooldown_sec=180` 冷却中，`poll_vehicle_remote_control` 返回成功时内部触发一次车况快照更新回写 `vehicle_snapshot_enc`；5s 内重复成功调用只刷新 1 次。

- [ ] **Step 2: Run test to verify failure**

Run: `.\.venv-server\Scripts\python.exe -m unittest server.tests.test_mobile_link -v`  
Expected: FAIL（`server.services.mobile_link` 不存在）。

- [ ] **Step 3: Implement `mobile_devices` table, `MobileLinkService`, dual auth layer, CSRF guard, routes & post-control refresh**

- `server/main.py` 在 `create_app` 挂载 `app.state.mobile_link_svc`，并在 `csrf_middleware` 中严格判断：`bearer_only = auth_hdr.startswith("Bearer ccm_") and USER_COOKIE_NAME not in request.cookies and ADMIN_COOKIE_NAME not in request.cookies`（绝不能只看 `Authorization` 头存在）；公开免 CSRF 路径白名单追加 `/api/public/mobile-link/claim` 与 `/api/public/mobile-link/reauth`。
- `server/services/mobile_link.py` 的 `reauth_mobile_device` 复用 `AuthService.login_with_password` 的限流/验密语义（防暴力猜测）。

- [ ] **Step 4: Run tests to verify pass**

Run: `.\.venv-server\Scripts\python.exe -m unittest server.tests.test_mobile_link -v`  
Expected: PASS（6/6 OK）。

---

### Task 5: 系统级 WebAuthn Passkeys（Windows Hello / Apple / Google）

**Files:**
- Modify: `requirements-server.txt`
- Modify: `requirements-windows-desktop.txt`
- Modify: `server/db.py`
- Create: `server/services/webauthn_service.py`
- Modify: `server/models.py`
- Modify: `server/routers/admin.py`
- Modify: `server/routers/auth.py`
- Modify: `server/routers/account.py`
- Modify: `server/main.py`
- Create: `server/tests/test_webauthn.py`

**Interfaces:**
- Consumes: `py_webauthn`（`webauthn`）、`server/routers/__init__.py`（`_allowed_origins` 解析 `rp_id`/`origin`、Cookie 签发函数）。
- Produces:
  - SQLite 表 `webauthn_credentials`（`id`, `role`, `account_id`, `credential_id_b64`, `public_key_b64`, `sign_count`, `transports_json`, `label`, `created_at`, `last_used_at`）。
  - `WebAuthnService`：内存一次性 Challenge 存储（TTL=120s），暴露 `begin_registration` / `verify_registration` / `begin_authentication` / `verify_authentication` / `list_credentials` / `delete_credential`（支持 `role="admin"|"user"` 及注入 Mock verify 函数以便离线单测）。
  - 端点：
    - 管理员：`/api/admin/webauthn/{register/options, register/verify, login/options, login/verify, credentials, credentials/{id}}`
    - 用户端：`/api/auth/webauthn/login/{options, verify}`、`/api/account/webauthn/{register/options, register/verify, credentials, credentials/{id}}`
  - **关键安全语义**：用户端 Passkey 登录仅签发 `lky_user_session`（默认 30 天记忆可选），**不绕过 Vault E2EE**（`vault_unlocked` 仍为 `False`，提示输入站内密码解锁个人数据）。

- [ ] **Step 1: Install `webauthn` in `.venv-server` and pin exact version**

Run: `uv pip install --python .\.venv-server\Scripts\python.exe webauthn; if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }; .\.venv-server\Scripts\python.exe -c "import webauthn, importlib.metadata as m; print(m.version('webauthn'))"`  
Expected: 输出安装的精确版本号；将其写入 `requirements-server.txt` 与 `requirements-windows-desktop.txt`（注释同步保持 UTF-8 无乱码）。

- [ ] **Step 2: Write failing tests in `server/tests/test_webauthn.py`**

覆盖：
1. `test_admin_passkey_register_list_login_and_delete`（含 Challenge 单次使用防重放、错误 Origin 被拒、登录后签发 30 天 `lky_admin_session`）。
2. `test_user_passkey_login_does_not_unlock_vault`（断言 `/api/auth/webauthn/login/verify` 仅设 `lky_user_session`，未设 `lky_user_vault`，后续 `/api/account/me` 显示 `vault_locked: True`）。
3. `test_insecure_ip_origin_rejected_for_passkey`（断言 `http://192.168.1.50:8100` 与 `http://127.0.0.1:8100` 返回 `400 webauthn_insecure_origin`，`http://localhost:8100` 与 `https://cc.example.com` 允许）。

- [ ] **Step 3: Run test to verify failure**

Run: `.\.venv-server\Scripts\python.exe -m unittest server.tests.test_webauthn -v`  
Expected: FAIL。

- [ ] **Step 4: Implement `webauthn_credentials` table, `WebAuthnService`, and routes**

按 Interfaces 实现，确保 `login/options` 与 `login/verify` 做 IP 限流防刷（`20/60s`）。

- [ ] **Step 5: Run tests to verify pass**

Run: `.\.venv-server\Scripts\python.exe -m unittest server.tests.test_webauthn -v`  
Expected: PASS。

---

### Task 6: Server / Windows 补齐 GitHub Device Flow

**Files:**
- Modify: `src/lynkco/gric_seal.py`
- Modify: `server/services/gric_extract.py`
- Modify: `server/models.py`
- Modify: `server/routers/admin.py`
- Create: `server/tests/test_gric_device_flow.py`

**Interfaces:**
- Consumes: `server/services/gric_extract.py` 现有 L2 `auto` 派发/轮询/下载/解密入库逻辑。
- Produces:
  - `src/lynkco/gric_seal.py`: `DEFAULT_GITHUB_OAUTH_CLIENT_ID = ""`、`resolve_github_oauth_client_id(override: str = "") -> str`（优先级：`override` > 环境变量 `GRIC_GITHUB_OAUTH_CLIENT_ID` > `DEFAULT_GITHUB_OAUTH_CLIENT_ID`）。
  - `server/services/gric_extract.py`: `start_device_flow(client_id: str = "", sysimg_api: str = DEFAULT_SYSIMG_API) -> dict[str, Any]`、`poll_device_flow() -> dict[str, Any]`、`cancel_device_flow() -> dict[str, Any]`（自动 Fork 上游仓库 → 派发 `extract-gric-secret.yml` → 下载解密 `CCSEAL1.` → `finally` 清零内存 `ephemeral_gh_token`，**绝不写 DB 或日志**）。
  - `server/routers/admin.py`: `POST /api/admin/gric-extract/device/start`、`GET /api/admin/gric-extract/device/status`、`POST /api/admin/gric-extract/device/cancel`。

- [ ] **Step 1: Write failing tests in `server/tests/test_gric_device_flow.py`**

使用 Mock `requests.Session` 覆盖：
1. `test_missing_client_id_returns_graceful_fallback_hint`（未填 `Client ID` 且无环境变量 → 返回明确提示引导使用 L1 免授权或填入 OAuth Client ID）。
2. `test_device_flow_auto_fork_dispatch_unseal_and_wipes_token`：模拟 GitHub `authorization_pending` → 返回 `access_token` → 检测无 Fork 并自动 `POST /forks` → 派发 workflow → 下载解密 `CCSEAL1.` 写入 `system_secrets` → 断言结束后内存 `ephemeral_gh_token` 为空且 SQLite 任意表不含该 Token。

- [ ] **Step 2: Run test to verify failure**

Run: `.\.venv-server\Scripts\python.exe -m unittest server.tests.test_gric_device_flow -v`  
Expected: FAIL。

- [ ] **Step 3: Implement Device Flow methods in `src/lynkco/gric_seal.py`, `server/services/gric_extract.py`, `server/models.py`, and `server/routers/admin.py`**

复用既有 `_poll_auto_session` 的 Artifact 下载与 `unseal_gric_payload` 解密逻辑，仅在临时内存会话上附加 `ephemeral_gh_token` 并在终态/取消/异常 `finally` 中擦除。

- [ ] **Step 4: Run tests to verify pass**

Run: `.\.venv-server\Scripts\python.exe -m unittest server.tests.test_gric_device_flow -v`  
Expected: PASS。

---

### Task 7: Windows 桌面版 `localhost` 切换 + 局域网/外网接入配置

**Files:**
- Modify: `server/config.py`
- Modify: `server/desktop_win.py`
- Modify: `server/routers/admin.py`
- Modify: `server/models.py`
- Modify: `server/tests/test_desktop_win.py`

**Interfaces:**
- Consumes: `server/config.py`（`_validate_http_url`）、`server/desktop_win.py`（`ensure_env_file`、`update_env_keys`）。
- Produces:
  - `server/config.py`: `ServerConfig.desktop_external_url: str`（从 `DESKTOP_EXTERNAL_URL` 解析，阻断云元数据主机）、`ServerConfig.desktop_lan_access: bool`。
  - `server/desktop_win.py`: `ensure_env_file` 首次生成默认 `PUBLIC_BASE_URL=http://localhost:<port>`；新增 `detect_active_lan_ipv4() -> str`（仅返回 RFC1918 私有地址）；托盘菜单新增「局域网访问（家内 Wi-Fi 扫码）」显示与切换。
  - `server/routers/admin.py`: `GET /api/admin/desktop/network` 与 `PATCH /api/admin/desktop/network` 返回/更新 `lan_access`、`lan_url`、`external_url`、`suggested_link_base_url`（优先级：`external_url` > `lan_url`（当开启局域网）> `public_base_url`）。

- [ ] **Step 1: Write failing tests in `server/tests/test_desktop_win.py`**

新增 3 个断言：
1. 首次 `ensure_env_file` 生成的 `.env.server` 默认包含 `PUBLIC_BASE_URL=http://localhost:8100`。
2. `detect_active_lan_ipv4` 正确过滤回环 `127.x` 与链路本地 `169.254.x`，返回 RFC1918 私有 IPv4。
3. `PATCH /api/admin/desktop/network` 拒绝 `http://169.254.169.254/` 并接受 `https://home.example.ts.net` 或 `http://100.88.1.2:8100`；`suggested_link_base_url` 按优先级计算正确。

- [ ] **Step 2: Run test to verify failure**

Run: `.\.venv-server\Scripts\python.exe -m unittest server.tests.test_desktop_win -v`  
Expected: FAIL。

- [ ] **Step 3: Implement `localhost` default, LAN IP detection, and external URL settings**

注意对既有 `.env.server` 若仍为 `http://127.0.0.1:<port>`，绝不静默强覆写，而是在桌面网络接口返回 `suggest_localhost_switch: True` 供 UI 提示用户一键切换以启用 Windows Hello。

- [ ] **Step 4: Run tests to verify pass**

Run: `.\.venv-server\Scripts\python.exe -m unittest server.tests.test_desktop_win -v`  
Expected: PASS。

---

### Task 8: Web 前端集成与阶段一全量离线验收

**Files:**
- Modify: `server/static/index.html`
- Modify: `server/static/app.js`
- Modify: `server/static/admin.html`
- Modify: `server/static/admin.js`
- Modify: `server/static/styles.css`

**Interfaces:**
- Consumes: Task 2–7 全部新增服务端 REST API。
- Produces:
  - **用户端（`index.html` / `app.js`）**：
    1. 登录页勾选「在此设备保持登录 30 天」与「系统通行密钥登录（Passkey）」按钮（仅在 `isSecureContext` 可用，否则温和提示使用 `localhost`/HTTPS）；
    2. 个人隐私库解锁后新增 **「扫码绑定手机（零顶号）」** 卡片（调用 `/api/account/mobile-link/create` 展示 `cclink://v1` 二维码 SVG）与 **「已绑定手机设备」** 列表（一键踢下线）；
    3. 通知设置区新增 **邮箱推送（QQ 邮箱 / Outlook SMTP / 自定义 SMTP）** 表单与内置 3 步授权码引导及微软 Basic Auth 实情提示 + 测试发信按钮；
    4. 账号安全区新增 **Passkey 通行密钥绑定/管理**。
  - **管理后台（`admin.html` / `admin.js`）**：
    1. 登录页改为「在此设备保持登录 30 天」+「Windows Hello / Passkey 登录」；
    2. 总览舱紧邻「全站远程车控总开关」新增 **「新用户注册邀请码」开关条**（`public` 模式关闭时弹确认提醒）；
    3. 顶部新增可折叠 **「首次部署 3 步向导」**（① 应用签名密钥自动静默状态 → ② GRIC 密钥一键授权/可跳过 → ③ 手机扫码联动引导）；
    4. GRIC 提取面板新增 **「GitHub 一键授权（Device Flow，免 PAT）」** Tab；
    5. 系统设置新增 **管理员邮箱告警配置**、**Admin Passkey 管理** 以及 **局域网访问开关 + 可选外网访问地址（含 Tailscale / Cloudflare Tunnel / 反代 3 步折叠指引）**，并将现有 `CCPAIR1.` 卡片明确标注为「仅同步密钥（单机版使用）」。

- [ ] **Step 1: Update `index.html`, `app.js`, `admin.html`, `admin.js`, and `styles.css`**

保持现有 Mist Studio 灰白素笺设计风格与 `CSP`（禁止内联 `<script>`，所有事件绑定写在 `app.js` / `admin.js`）。

- [ ] **Step 2: Run full Stage 1 verification suite**

Run:
```powershell
.\.venv\Scripts\python.exe -m compileall -q src tests server; if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }; .\.venv\Scripts\python.exe -m unittest discover -s tests -p "test_*.py" -v; if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }; .\.venv-server\Scripts\python.exe -m unittest discover -s server/tests -p "test_*.py" -v
```
Expected: 全部退出码 `0`，零失败、零错误。
