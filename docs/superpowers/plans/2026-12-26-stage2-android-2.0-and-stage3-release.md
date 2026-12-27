# CloudCheck 2.0 阶段二（Android 2.0）与阶段三（端云联调发布） Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将 Android 客户端升级为 `versionCode=10` / `versionName="2.0.0"`，完整落地云端零顶号联动双模式引擎、Mist Studio 灰白素笺视觉与黑线白底云朵图标、2.7s 纯矢量启动动画、参考图 4 液态玻璃分体式动态 Dock（≤4 项）、领克全世代纯黑线侧视车模（`07/03/08/01` + 琥珀黄闪灯 + 行驶动画 + 四门开闭 + 下拉跟手 3D 旋转俯视胎压/胎温/ODO）、`BiometricPrompt`、纯 Kotlin 邮箱推送、双路径开箱与细化 Shizuku 引导，并完成真机无损覆盖升级与端云联调验收。

**Architecture:** 在不破坏老用户 `v1.1.15` 加密配置与签名证书的前提下，通过 `AppBackendRepository` 接口隔离 `LocalBackendRepository`（单机直连）与 `CloudBackendRepository`（Bearer `ccm_` + `X-CloudCheck-Vault` 代理与离线缓存回退）。UI 层全面切换至锁定 Mist Studio 色板、Compose Canvas 矢量动画与液态玻璃分体悬浮 Dock。

**Tech Stack:** Kotlin、Jetpack Compose（Material 3 + BOM `2024.12.01`）、OkHttp 4.12.0、kotlinx-serialization 1.7.3、CameraX 1.4.1 + ZXing 3.5.3、`androidx.biometric:biometric:1.1.0`、JDK 原生 `SSLSocket`/`Socket` SMTP、JUnit 4 + MockWebServer。

**Spec:** `docs/superpowers/specs/2026-12-26-cloudcheck-2.0-unified-design.md`  
**Visual Reference:** `C:/Users/21517/.gemini/antigravity/brain/cf620b61-2472-4a82-bb7f-cf8137f2aef2/android-2.0-ui-preview.html`  
**Depends On:** 阶段一计划 `docs/superpowers/plans/2026-12-26-stage1-server-windows-foundation.md`（Task 1–7 接口契约）。

## Global Constraints

- **老用户零重配四大不变量**：必须保持 `applicationId = io.github.lkyauto.lynkco`、Release Keystore 证书 SHA-256 `9770133efb966225605ee1e4f6f17b8c6a1ca9cfac6b2a2f0bf444d71cc17da1`、`AndroidKeystoreCipher` 别名 `"lky_config_aes_gcm"`、`CURRENT_LEGAL_CONSENT_VERSION = 1`。
- **视觉反目标**：禁用 Android 12+ Material You 壁纸动态取色；禁止堆砌 2×2 彩色圆角卡片或浮空错位彩线车灯；静止车模保持 100% 纯墨黑（夜间纯银白）。
- **轻依赖约束**：邮箱推送必须用纯 Kotlin JDK `Socket`/`SSLSocket`（严禁引入 JavaMail / Jakarta Mail）；严禁在源码中硬编码任何领克第三方官方密钥。
- **测试与真机隔离**：JVM 单元测试必须 100% 离线（MockWebServer / 本地 loopback Mock TCP server）；真机验收仅使用 `adb -s <DEVICE_SERIAL> install -r` 无损覆盖安装，严禁卸载、`pm clear` 或在实车上自动触发危险远控指令。
- **Shell 与 Git 纪律**：Windows PowerShell 5.1 禁止 `&&`/`||`；未经用户指令禁止 `git commit`/`git push`。

## Review Focus

1. **老用户 `v1.1.15` 配置零丢失迁移**：反序列化不含任何 v2 新字段的旧 `config.json` 时，必须默认 `STANDALONE_LOCAL`，且当旧配置已有 `gricSecret` 或 `remoteControlEnabledByUser=true` 时自动推导对应功能开关为 `true`，确保升级后老功能零消失（断言测试归属 **Task 1**）。
2. **Tailscale 与公网明文 HTTP 严格拦截**：`CloudBackendClient` 必须拒绝 `http://example.com` 与 `http://mybox.ts.net` 等公网明文，同时放行 `http://localhost:8100`、`http://192.168.1.10:8100`、`http://100.88.1.2:8100`（Tailscale `100.64.0.0/10`）以及 `https://mybox.ts.net`（断言测试归属 **Task 3**）。
3. **切入 `CLOUD_LINKED` 防顶号停摆保护**：绑定云端联动后，必须取消全部 3 个本地 `AlarmManager`（`DailyAlarmScheduler` / `CouponAlarmScheduler` / `DepartureAlarmScheduler`）并停止 `AutomationForegroundService`；即使用户选「冻结保留旧凭据」，联动期间也绝不调用本地协议刷新（断言测试归属 **Task 8**）。
4. **动态 Dock 硬上限与隐藏规则**：`DynamicDockRules` 返回的 Tab 数在任何开关组合下均 `<= 4`；未开 GRIC 时隐藏左侧胶囊（仅留纯服务单页与右侧圆形球）；未开远程车控时绝不包含 `CONTROL`（断言测试归属 **Task 6**）。
5. **SMTP 授权码零泄露与双加密握手**：`SmtpEmailClient` 必须将授权码注册进 `SecretMasker` 并在异常处理中脱敏；本地回环 Mock TCP 测试同时验证 SSL 465 与 STARTTLS 587 握手流程（断言测试归属 **Task 2**）。

---

### Task 1: `AppConfig.kt` v2 兼容字段、依赖、网络安全配置与升级迁移单测

**Files:**
- Modify: `android/app/build.gradle.kts`
- Modify: `android/app/src/main/AndroidManifest.xml`
- Create: `android/app/src/main/res/xml/network_security_config.xml`
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/state/AppConfig.kt`
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/state/SecretMasker.kt`
- Create: `android/app/src/test/java/io/github/lkyauto/lynkco/state/V2MigrationCompatTest.kt`

**Interfaces:**
- Produces:
  - `build.gradle.kts`: `versionCode = 10`、`versionName = "2.0.0"`，新增 `androidx.biometric:biometric:1.1.0`。
  - `AppConfig.kt`: 枚举 `ConnectionMode { STANDALONE_LOCAL, CLOUD_LINKED }`、`AppThemeMode { SYSTEM, LIGHT, DARK }`；增量追加带默认值字段 `connectionMode`、`cloudServerBaseUrl`、`cloudDeviceToken`、`cloudVaultToken`、`cloudAccountLabel`、`cloudCredentialsFrozen`、`themeMode`、`featureGricEnabled: Boolean?`、`featureRemoteControlEnabled: Boolean?`、`featureServiceEnabled: Boolean?`、`selectedCarModelOverride`、`customCarCoverUri`、`biometricLockEnabled`、`emailPreset`、`emailHost`、`emailPort`、`emailSecurity`、`emailUsername`、`emailPassword`、`emailRecipients`，及纯函数 `resolveEffectiveFeatures(config: AppConfig): EffectiveFeatures`。
  - `DEFAULT_GITHUB_OAUTH_CLIENT_ID: String = ""`（保留 `gricGithubOauthClientId` 覆盖）。
  - `network_security_config.xml`: 声明 `<base-config cleartextTrafficPermitted="true">`（配合 Task 3 代码层严格白名单拦截一切非私网/非 Tailscale 的 `http://`）。

- [ ] **Step 1: Write failing test `V2MigrationCompatTest.kt`**

测试老版 `v1.1.15` JSON（无任何 v2 字段、含 `gricSecret="abc"` 与 `remoteControlEnabledByUser=true`）反序列化：
- `connectionMode == STANDALONE_LOCAL`、`legalConsentVersion == 1`。
- `resolveEffectiveFeatures(cfg)` 返回 `gric = true`、`remoteControl = true`、`service = true`（Review Focus #1）。
- 老版 JSON 无 `gricSecret` 时 `gric = false`、`remoteControl = false`、`service = true`。

- [ ] **Step 2: Run test to verify failure**

Run: `Push-Location android; .\gradlew.bat testDebugUnitTest --tests "io.github.lkyauto.lynkco.state.V2MigrationCompatTest" --console=plain; Pop-Location`  
Expected: FAIL（新字段/枚举未定义）。

- [ ] **Step 3: Implement Gradle bump, `network_security_config.xml`, `AppConfig.kt` v2 fields, and `SecretMasker` registration**

保持 `applicationId`、`compileSdk`、`minSdk = 29`、`signingConfigs` 与 `CURRENT_LEGAL_CONSENT_VERSION = 1` 原封不动。

- [ ] **Step 4: Run test to verify pass**

Run: `Push-Location android; .\gradlew.bat testDebugUnitTest --tests "io.github.lkyauto.lynkco.state.V2MigrationCompatTest" --tests "io.github.lkyauto.lynkco.state.V111BackwardCompatTest" --console=plain; Pop-Location`  
Expected: PASS。

---

### Task 2: 纯 Kotlin `SmtpEmailClient` 与通知渠道集成

**Files:**
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/notify/SmtpEmailClient.kt`
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/notify/NotificationDispatcher.kt`
- Create: `android/app/src/test/java/io/github/lkyauto/lynkco/notify/SmtpEmailClientTest.kt`

**Interfaces:**
- Produces:
  - `SmtpEmailClient`: `object EmailPresets`（`QQ`：`smtp.qq.com:465/ssl`；`OUTLOOK`：`smtp-mail.outlook.com:587/starttls`；`CUSTOM`），`send(config: SmtpConfig, title: String, body: String): ChannelDispatchResult`（连接超时 `8000ms`、读超时 `15000ms`、CRLF 行尾、UTF-8 Base64 主题与正文、AUTH LOGIN/PLAIN）。
  - `NotificationDispatcher` 新增 `"email"` 渠道并在 `registerSecrets` 注册 `config.emailPassword`。

- [ ] **Step 1: Write failing test `SmtpEmailClientTest.kt`**

使用 `ServerSocket(0, 1, InetAddress.getLoopbackAddress())` 起轻量本地 Mock SMTP 服务端，验证：
1. `test_plain_or_starttls_smtp_commands_and_utf8_subject`（含 `EHLO`、`STARTTLS`、`AUTH LOGIN`、`MAIL FROM`、`RCPT TO`、`DATA`、`QUIT`）。
2. `test_qq_and_outlook_presets_and_password_masking`（模拟 535 认证失败，断言返回错误文本绝不包含明文授权码，Review Focus #5）。

- [ ] **Step 2: Run test to verify failure**

Run: `Push-Location android; .\gradlew.bat testDebugUnitTest --tests "io.github.lkyauto.lynkco.notify.SmtpEmailClientTest" --console=plain; Pop-Location`  
Expected: FAIL。

- [ ] **Step 3: Implement `SmtpEmailClient.kt` and integrate into `NotificationDispatcher.kt`**

注入可选 `socketFactory` / `sslSocketFactory` 便于离线单测。

- [ ] **Step 4: Run test to verify pass**

Run: `Push-Location android; .\gradlew.bat testDebugUnitTest --tests "io.github.lkyauto.lynkco.notify.SmtpEmailClientTest" --console=plain; Pop-Location`  
Expected: PASS。

---

### Task 3: `cclink://v1` 端云联动加密、`CloudBackendClient` 与双数据源抽象

**Files:**
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/protocol/MobileLinkCrypto.kt`
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/protocol/CloudBackendClient.kt`
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/protocol/AppBackendRepository.kt`
- Create: `android/app/src/test/java/io/github/lkyauto/lynkco/protocol/CloudBackendRepositoryTest.kt`

**Interfaces:**
- Consumes: `X25519Pure.kt`、`GricSealCrypto.kt`（解封 `CCSEAL1.`）、阶段一 `/api/public/mobile-link/{claim,reauth}` 与 `/api/account/*` 接口。
- Produces:
  - `MobileLinkCrypto`: `parseLinkUri(raw: String): ParsedMobileLink`、`validateServerBaseUrl(rawUrl: String): String`（仅放行 `https://`，以及 `http://` 下的 `localhost`、`127.0.0.1`、RFC1918 私网 IP、`100.64.0.0/10` Tailscale 网段；拒绝公网域名如 `http://mybox.ts.net`）。
  - `CloudBackendClient`: 封装 `claimLink`、`reauthDevice`、`unlockVault`、`fetchMe`、`refreshVehicleSnapshot`、`fetchTrips`、`fetchTrackpoints`、`fetchChargingRecords`、`executeRemoteControl`、`pollRemoteControl`、`saveDeparturePlan`、`updateCloudSettings`、`runNow`、`checkCoupons`、`claimCoupons`、`listMobileDevices`、`revokeMobileDevice`（统一携带 `Authorization: Bearer ccm_...` 与 `X-CloudCheck-Vault`，支持 15s 乐观状态覆盖与 `429 manual_cooldown` 静默回显缓存）。
  - `AppBackendRepository` 接口及 `LocalBackendRepository`、`CloudBackendRepository` 两个实现（`CloudBackendRepository` 网络不可达时返回 `BackendResult.CachedOffline(snapshot, ageMinutes)`）。

- [ ] **Step 1: Write failing test `CloudBackendRepositoryTest.kt`**

使用 `MockWebServer` 覆盖：
1. `test_url_whitelist_allows_lan_and_tailscale_blocks_public_http`（Review Focus #2：`http://example.com` 与 `http://mybox.ts.net` 抛异常；`http://localhost:8100`、`http://192.168.1.10:8100`、`http://100.88.1.2:8100`、`https://mybox.ts.net` 放行）。
2. `test_claim_link_unseals_ccseal1_and_sends_bearer_plus_vault_header`。
3. `test_offline_network_returns_cached_snapshot_and_429_falls_back_silently`。
4. `test_optimistic_lock_overlay_persists_15s_without_flicker`。

- [ ] **Step 2: Run test to verify failure**

Run: `Push-Location android; .\gradlew.bat testDebugUnitTest --tests "io.github.lkyauto.lynkco.protocol.CloudBackendRepositoryTest" --console=plain; Pop-Location`  
Expected: FAIL。

- [ ] **Step 3: Implement `MobileLinkCrypto.kt`, `CloudBackendClient.kt`, and `AppBackendRepository.kt`**

- [ ] **Step 4: Run test to verify pass**

Run: `Push-Location android; .\gradlew.bat testDebugUnitTest --tests "io.github.lkyauto.lynkco.protocol.CloudBackendRepositoryTest" --console=plain; Pop-Location`  
Expected: PASS。

---

### Task 4: 行驶态解析契约对齐与 `BiometricPrompt` 生物认证封装

**Files:**
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/protocol/ProtocolModels.kt`
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/protocol/GricStatusParser.kt`
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/BiometricGateHelper.kt`
- Modify: `android/app/src/test/java/io/github/lkyauto/lynkco/protocol/GricVehicleAndControlTest.kt`

**Interfaces:**
- Produces:
  - `VehicleSecurityInfo` 新增 `val speedKmh: Double? = null`、`val gearLabel: String? = null`、`val isDriving: Boolean? = null`（与阶段一 Task 1 严格同名同语义）。
  - `BiometricGateHelper`: `canAuthenticate(context): Boolean`、`authenticate(activity: FragmentActivity, title: String, subtitle: String, onSuccess: () -> Unit, onFailure: (String) -> Unit)`（使用 `BIOMETRIC_STRONG or DEVICE_CREDENTIAL`）。

- [ ] **Step 1: Add failing unit tests in `GricVehicleAndControlTest.kt`**

验证驻车远程启动 `engineEnableRunning=1, electricParkBrakeStatus=1` → `isDriving == false, speedKmh == null`；`engineEnableRunning=1, electricParkBrakeStatus=0` → `isDriving == true, speedKmh == null`；显式 `vehicleSpeed="58.0", gearPosition="D"` → `speedKmh == 58.0, gearLabel == "D", isDriving == true`。

- [ ] **Step 2: Run test to verify failure**

Run: `Push-Location android; .\gradlew.bat testDebugUnitTest --tests "io.github.lkyauto.lynkco.protocol.GricVehicleAndControlTest" --console=plain; Pop-Location`  
Expected: FAIL。

- [ ] **Step 3: Implement parser extension and `BiometricGateHelper.kt`**

注意 `MainActivity` 需改继承 `FragmentActivity`（或 `AppCompatActivity`）以支持 `BiometricPrompt`。

- [ ] **Step 4: Run test to verify pass**

Run: `Push-Location android; .\gradlew.bat testDebugUnitTest --tests "io.github.lkyauto.lynkco.protocol.GricVehicleAndControlTest" --console=plain; Pop-Location`  
Expected: PASS。

---

### Task 5: 黑线白底云朵图标、Mist Studio 主题、流动丝带背景与 2.7s 矢量开屏动画

**Files:**
- Modify: `android/app/src/main/res/drawable/ic_launcher_background.xml`
- Modify: `android/app/src/main/res/drawable/ic_launcher_foreground.xml`
- Create: `android/app/src/main/res/drawable/ic_launcher_monochrome.xml`
- Modify: `android/app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml`
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/AppTheme.kt`
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/MistSilkBackground.kt`
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/VectorSplashOverlay.kt`

**Interfaces:**
- Produces:
  - `MistColors` CompositionLocal（`bg`, `bgHi`, `bgLo`, `ink`, `text`, `muted`, `subtle`, `line`, `lineStrong`, `glass`, `glassEdge`, `activePill`, `activeInk`, `accent`, `amber`, `amberBright`, `tail`, `charge`）。
  - `LynkCoTheme(themeMode: AppThemeMode, content: @Composable () -> Unit)`（彻底禁用动态取色）。
  - `MistSilkBackground(modifier: Modifier = Modifier)`（移植 `bg-lines.js` 6 条柔和曲线，尊重系统减少动画）。
  - `VectorSplashOverlay(onFinished: () -> Unit)`（2.7s `PathMeasure`：`破晓之光微闪 → 单笔领克07轮廓 → 尾灯微红 → 黑线云朵对勾 Logo & CLOUDCHECK → 淡出`，带右上「跳过」）。

- [ ] **Step 1: Replace adaptive launcher icons with exact `favicon.svg` black-on-white cloud checkmark vector paths**

纯白 `#FFFFFF` 底 + 墨黑 `#111317` 主线条（+ 22% 透明双线余韵）+ Android 13+ `<monochrome>` 单色层，确保桌面安全边距 108dp 内居中。

- [ ] **Step 2: Rewrite `AppTheme.kt`, create `MistSilkBackground.kt` and `VectorSplashOverlay.kt`**

严格对齐 `android-2.0-ui-preview.html` 中的日间雾白素笺（`#E8EAEE` / `#111317`）与夜间沉稳暗岩（`#1C1F24` / `#ECEFF4`）色值。

- [ ] **Step 3: Compile check**

Run: `Push-Location android; .\gradlew.bat compileDebugKotlin --console=plain; Pop-Location`  
Expected: `BUILD SUCCESSFUL`。

---

### Task 6: 动态 Dock 规则与液态玻璃分体式悬浮 Dock

**Files:**
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/DynamicDockRules.kt`
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/LiquidGlassDock.kt`
- Create: `android/app/src/test/java/io/github/lkyauto/lynkco/ui/DynamicDockRulesTest.kt`

**Interfaces:**
- Produces:
  - `enum class MainDockTab(val label: String) { CAR("爱车"), CONTROL("车控"), TRIP("行程"), SERVICE("服务") }`
  - `fun resolveDockTabs(gricEnabled: Boolean, remoteControlEnabled: Boolean, serviceEnabled: Boolean): List<MainDockTab>`
  - `fun shouldShowDockCapsule(tabs: List<MainDockTab>): Boolean`（`tabs.size > 1`）
  - `LiquidGlassDock(tabs, activeTab, onSelectTab, onOpenMenuSheet)`（参考图 4：左侧主胶囊仅选中项带紧凑图标+文字、未选中纯文字、柔冰蓝内胶囊；右侧 `58dp` 正圆玻璃球间距 `10dp`，API 31+ `RenderEffect` 模糊 + API 29–30 高光半透降级）。

- [ ] **Step 1: Write failing test `DynamicDockRulesTest.kt`**

断言全部 8 种开关组合（Review Focus #4）：
- `gric=false` → `[SERVICE]`，`shouldShowDockCapsule == false`。
- `gric=true, rc=true, service=true` → `[CAR, CONTROL, TRIP, SERVICE]`（4 项）。
- `gric=true, rc=true, service=false` → `[CAR, CONTROL, TRIP]`（3 项）。
- `gric=true, rc=false, service=true` → `[CAR, TRIP, SERVICE]`（3 项）。
- `gric=true, rc=false, service=false` → `[CAR, TRIP]`（2 项）。
- 任意组合 `size <= 4`。

- [ ] **Step 2: Run test to verify failure**

Run: `Push-Location android; .\gradlew.bat testDebugUnitTest --tests "io.github.lkyauto.lynkco.ui.DynamicDockRulesTest" --console=plain; Pop-Location`  
Expected: FAIL。

- [ ] **Step 3: Implement `DynamicDockRules.kt` and `LiquidGlassDock.kt`**

- [ ] **Step 4: Run test to verify pass**

Run: `Push-Location android; .\gradlew.bat testDebugUnitTest --tests "io.github.lkyauto.lynkco.ui.DynamicDockRulesTest" --console=plain; Pop-Location`  
Expected: PASS。

---

### Task 7: 领克全世代黑线矢量车模与跟手 3D 旋转俯视舞台

**Files:**
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/LynkCarVectorPaths.kt`
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/LynkVectorCarStage.kt`

**Interfaces:**
- Produces:
  - `enum class LynkCarModel(val code: String, val displayName: String, val isSuv: Boolean) { M07("07", "领克 07 EM-P", false), M03("03", "领克 03 冠军版 Pro", false), M08("08", "领克 08 EM-P", true), M01("01", "领克 01", true) }`
  - `fun detectCarModel(vehicleModelName: String, overrideCode: String): LynkCarModel`
  - `LynkVectorCarStage(model, vehicleStatus, customCoverUri, flashSeq, hazardActive, onDoorToggle, onSwitchModel)`：精确复刻预览原型中的 4 款纯黑线侧视轮廓（零浮空彩线、双五辐逆时针旋转轮毂）、轿车/SUV 俯视轮廓、琥珀黄闪灯、行驶动态（悬架微弹/路面虚线/气流丝带/近光灯锥）、四门铰链旋开与 2.5D 透视开门、Pointer 跟手下拉 `graphicsLayer` 3D 旋转俯视（胎压 `bar` / 胎温 `°C` / 异常琥珀警示 / ODO 总里程）。

- [ ] **Step 1: Port validated SVG paths from `android-2.0-ui-preview.html` into `LynkCarVectorPaths.kt`**

使用 Android `PathParser.createPathFromPathData(...)` 精确复刻通过 Chrome 无头截图验收的 4 款侧视与 2 款俯视矢量路径（绝不重新手写粗糙几何图形）。

- [ ] **Step 2: Implement `LynkVectorCarStage.kt` with full gestures and animations**

- [ ] **Step 3: Compile check**

Run: `Push-Location android; .\gradlew.bat compileDebugKotlin --console=plain; Pop-Location`  
Expected: `BUILD SUCCESSFUL`。

---

### Task 8: 极简去 AI 味 4 主屏、分级车控确认与双模式 `MainViewModel` 接线

**Files:**
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/CarHomeScreen.kt`
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/TripAndGuardScreen.kt`
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/ServiceHubScreen.kt`
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/RemoteControlScreen.kt`
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/MainViewModel.kt`
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/MainActivity.kt`
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/AppContainer.kt`

**Interfaces:**
- Consumes: Task 1–7 全部组件。
- Produces:
  - `MainViewModel.switchToCloudLinked(parsedLink, deviceName, pinOrEmpty, wipeOrFreezeLocal)`：绑定成功后**立即取消 `alarmScheduler`、`couponAlarmScheduler`、`departureAlarmScheduler` 并停止 `AutomationForegroundService`**（Review Focus #3），若存在旧单机领克凭据弹出二选一（清空 / 冻结保留）。
  - `CarHomeScreen`（透明去框顶栏 + `LynkVectorCarStage` + 大号等宽综合续航 + `3px` 细水平进度条 + 4 枚无框快捷控车圆键 [未开控车则隐藏] + 发丝分割线摘要行）。
  - `RemoteControlScreen`（`CLOUD_LINKED` 走 50s 免责，`STANDALONE_LOCAL` 走 10s；低风险双闪/空调一键直发，高危解锁/尾门/启动/开窗弹确认或走 `BiometricPrompt` + 按需 PIN）。
  - `TripAndGuardScreen`（下划线子切换：行程与轨迹 / 充电记录 / 车机与哨兵，复用现有图表与哨兵视频播放器）。
  - `ServiceHubScreen`（纯签到模式自动充当无底栏极简单页：Co 客积分、连续签到、售后免费券、车主档案）。

- [ ] **Step 1: Implement `CarHomeScreen.kt`, `TripAndGuardScreen.kt`, `ServiceHubScreen.kt` and restyle `RemoteControlScreen.kt`**

严格遵循去 AI 味风格：零 2×2 彩色小盒子、零重描边白卡堆叠。

- [ ] **Step 2: Wire `AppContainer.kt`, `MainViewModel.kt`, and `MainActivity.kt` (extend `FragmentActivity`)**

接线 `VectorSplashOverlay`、`MistSilkBackground`、`LiquidGlassDock`、右侧圆形球底部液态玻璃抽屉（二级执行日志 / 设置中心 / 扫码绑定 / 深浅色切换）、以及 `CLOUD_LINKED` 停本地闹钟与冻结/清空对话框。

- [ ] **Step 3: Add unit test verifying local alarms are cancelled & frozen creds untouched on `switchToCloudLinked`**

在 `CloudBackendRepositoryTest.kt` 中补测（Review Focus #3），并执行 compile + unit tests。

Run: `Push-Location android; .\gradlew.bat testDebugUnitTest --console=plain; Pop-Location`  
Expected: PASS。

---

### Task 9: 二级设置与日志页、双路径开箱向导与单机 Shizuku 5 步探测清单

**Files:**
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/SettingsScreen.kt`
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/RunHistoryScreen.kt`
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/OnboardingFlow.kt`
- Create: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/ShizukuGuideSheet.kt`
- Modify: `android/app/src/main/java/io/github/lkyauto/lynkco/ui/QrScannerDialog.kt`

**Interfaces:**
- Produces:
  - `SettingsScreen.kt`: `CLOUD_LINKED` 模式下清晰分「云端账号设置（双向同步邮箱 SMTP / 推送 / 调度窗口 / 出行计划 / 立即执行）」与「本机偏好（主题 / 生物识别 / 车型覆盖 / 相册封面 / 动态功能显隐 / 扫码解绑）」；支持单机模式直接管理 QQ/Outlook/自定义 SMTP、Device Flow 与 Shizuku。
  - `OnboardingFlow.kt`: 合规条款（v1）→ 模式分流（「我有服务器/Windows 版 · 扫码零顶号」直接调起 `QrScannerDialog` 识别 `cclink://v1` 1 步直进 vs 「仅用手机独立运行」按勾选功能按需引导）。
  - `ShizukuGuideSheet.kt`: 5 步实时探测（安装检测 → 按品牌无线调试步骤 + 系统设置直达 → 每 2s `pingBinder()` 探测 → 一键授权 → `echo ok` 探活 + 折叠重启 10s 恢复指南）。

- [ ] **Step 1: Update `SettingsScreen.kt`, `RunHistoryScreen.kt`, `OnboardingFlow.kt`, `QrScannerDialog.kt` and create `ShizukuGuideSheet.kt`**

`QrScannerDialog.kt` 同时兼容识别 `cclink://v1`（云端联动）、`ccpair://v1`（在线仅同步密钥）与 `CCPAIR1.`（离线 6 位码）。

- [ ] **Step 2: Run full Android JVM test suite & Release R8 build check**

Run: `Push-Location android; .\gradlew.bat testDebugUnitTest assembleDebug assembleRelease --console=plain; Pop-Location`  
Expected: `BUILD SUCCESSFUL`，0 失败、0 错误。

---

### Task 10（阶段三）: 签名验证、清单更新与 Pixel + Windows 桌面实机联调验收

**Files:**
- Modify: `android/update-manifest.json`

- [ ] **Step 1: Verify Release APK signature & compute SHA-256**

Run:
```powershell
$apk = 'd:\Antigravity work\lky\android\app\build\outputs\apk\release\app-release.apk'
$hash = (Get-FileHash -Path $apk -Algorithm SHA256).Hash.ToLower()
$bytes = (Get-Item $apk).Length
Write-Output "bytes=$bytes sha256=$hash"
& 'C:\Users\21517\AppData\Local\Android\Sdk\build-tools\35.0.0\apksigner.bat' verify --print-certs $apk
```
Expected: 证书 SHA-256 精确匹配 `9770133efb966225605ee1e4f6f17b8c6a1ca9cfac6b2a2f0bf444d71cc17da1`。

- [ ] **Step 2: Update `android/update-manifest.json`**

将 `versionCode` 升至 `10`、`versionName` 升至 `"2.0.0"`，写入新 `bytes`、`sha256`、`publishedAtIso` 与更新说明。

- [ ] **Step 3: Non-destructive overwrite install on Pixel 9 Pro XL (`<DEVICE_SERIAL>`) & verify data preservation**

Run:
```powershell
$adb = 'C:\Users\21517\AppData\Local\Android\Sdk\platform-tools\adb.exe'
& $adb -s <DEVICE_SERIAL> install -r 'd:\Antigravity work\lky\android\app\build\outputs\apk\release\app-release.apk'
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $adb -s <DEVICE_SERIAL> shell dumpsys package io.github.lkyauto.lynkco | Select-String -Pattern 'versionCode=|versionName=|firstInstallTime=|lastUpdateTime=|ceDataInode=|deDataInode='
```
Expected: `Success`，`versionCode=10`，`versionName=2.0.0`，`firstInstallTime` 与 `ceDataInode` / `deDataInode` 与升级前完全一致。

- [ ] **Step 4: End-to-end real-device checklist**

1. 核验桌面黑线白底云朵新图标与 2.7s 首次启动纯矢量开屏动画；
2. 本机启动 Windows 桌面版 `http://localhost:8100`：验证 30 天记忆、Windows Hello Passkey 注册/登录、邀请码动态开关、QQ/Outlook 邮箱预设UI；
3. 开启局域网访问生成 `cclink://v1` → Pixel 扫码进入云端联动 → Web 与手机并发刷新车况确认零顶号 → 关闭桌面端确认手机回显缓存并提示离线只读；
4. Pixel 实机核验 4 款领克车模切换、下拉跟手 3D 旋转俯视胎压/胎温/ODO、四门开闭动画、琥珀黄闪灯、液态玻璃分体式 Dock 及纯签到自动收起胶囊。
