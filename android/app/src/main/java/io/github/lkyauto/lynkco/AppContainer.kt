package io.github.lkyauto.lynkco

import android.content.Context
import io.github.lkyauto.lynkco.a11y.LynkCoAccessibilityService
import io.github.lkyauto.lynkco.calibration.CalibrationStore
import io.github.lkyauto.lynkco.calibration.WeChatCalibrationSession
import io.github.lkyauto.lynkco.engine.DailyWorkflowEngine
import io.github.lkyauto.lynkco.engine.DeviceController
import io.github.lkyauto.lynkco.engine.ExecutionDispatcher
import io.github.lkyauto.lynkco.engine.UnlockController
import io.github.lkyauto.lynkco.engine.WeChatShareExecutor
import io.github.lkyauto.lynkco.notify.AndroidLocalNotifier
import io.github.lkyauto.lynkco.notify.NotificationDispatcher
import io.github.lkyauto.lynkco.notify.VehicleNoticeJob
import io.github.lkyauto.lynkco.notify.VehicleNoticeHistoryStore
import io.github.lkyauto.lynkco.notify.VehicleNoticeMonitor
import io.github.lkyauto.lynkco.notify.VehicleNoticeNotifier
import io.github.lkyauto.lynkco.ocr.MlKitChineseOcrEngine
import io.github.lkyauto.lynkco.ota.OtaUpdateClient
import io.github.lkyauto.lynkco.state.AppCacheCleaner
import io.github.lkyauto.lynkco.protocol.AccountSessionController
import io.github.lkyauto.lynkco.protocol.AppBackendRepository
import io.github.lkyauto.lynkco.protocol.CloudBackendClient
import io.github.lkyauto.lynkco.protocol.CloudApiResult
import io.github.lkyauto.lynkco.protocol.CloudBackendRepository
import io.github.lkyauto.lynkco.protocol.CloudLinkSwitchCoordinator
import io.github.lkyauto.lynkco.protocol.CouponController
import io.github.lkyauto.lynkco.protocol.GatewaySigner
import io.github.lkyauto.lynkco.protocol.GricApiClient
import io.github.lkyauto.lynkco.protocol.GricAuthException
import io.github.lkyauto.lynkco.protocol.GricExtractClient
import io.github.lkyauto.lynkco.protocol.GricExtractController
import io.github.lkyauto.lynkco.protocol.KeyVaultExtractor
import io.github.lkyauto.lynkco.protocol.Layer1VehicleClient
import io.github.lkyauto.lynkco.protocol.LocalBackendRepository
import io.github.lkyauto.lynkco.protocol.LynkCoApiClient
import io.github.lkyauto.lynkco.protocol.MobilePairClient
import io.github.lkyauto.lynkco.protocol.MobilePairController
import io.github.lkyauto.lynkco.protocol.ProtocolAuthExpiredException
import io.github.lkyauto.lynkco.protocol.ProtocolStateStore
import io.github.lkyauto.lynkco.protocol.ProtocolWorkflowEngine
import io.github.lkyauto.lynkco.protocol.RemoteControlController
import io.github.lkyauto.lynkco.protocol.RemoteControlEngine
import io.github.lkyauto.lynkco.protocol.ResolvedProtocolSecrets
import io.github.lkyauto.lynkco.protocol.VehicleCacheStore
import io.github.lkyauto.lynkco.protocol.VehicleController
import io.github.lkyauto.lynkco.protocol.VehicleSnapshot
import io.github.lkyauto.lynkco.rules.RulesRepository
import io.github.lkyauto.lynkco.scheduler.AutomationForegroundService
import io.github.lkyauto.lynkco.scheduler.CouponAlarmScheduler
import io.github.lkyauto.lynkco.scheduler.DailyAlarmScheduler
import io.github.lkyauto.lynkco.scheduler.DepartureAlarmScheduler
import io.github.lkyauto.lynkco.shizuku.AccessibilityGuard
import io.github.lkyauto.lynkco.shizuku.ShizukuBridge
import io.github.lkyauto.lynkco.state.AndroidKeystoreCipher
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.DailyDoneStore
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.LegalConsentCoordinator
import io.github.lkyauto.lynkco.state.RunArchiveStore
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.OffsetDateTime

class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext

    val configStore = EncryptedConfigStore(
        file = File(appContext.filesDir, "config.json"),
        cipher = AndroidKeystoreCipher()
    )

    val protocolStateStore = ProtocolStateStore(
        file = File(appContext.filesDir, "protocol_state.json"),
        cipher = AndroidKeystoreCipher()
    )

    val protocolHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        LynkCoApiClient.defaultHttpClient(timeoutSec = 30)
    }

    val otaCacheDir: File = File(appContext.cacheDir, "ota")
    private var lastCacheCheck: Long? = null

    @Synchronized
    internal fun cleanCacheIfDue(cfg: AppConfig, skipOta: Boolean = false) {
        if (!cfg.autoCleanCache) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastCacheCheck?.let { now - it < AppCacheCleaner.TEMP_RETENTION_MILLIS } == true) return
        runCatching { AppCacheCleaner.clean(appContext.cacheDir, skipOta = skipOta) }
            .onSuccess { lastCacheCheck = now }
    }

    val otaUpdateClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OtaUpdateClient(httpClient = OtaUpdateClient.defaultHttpClient())
    }

    val keyVaultExtractor by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        KeyVaultExtractor.fromContext(
            context = appContext,
            client = protocolHttpClient
        )
    }

    val dailyDoneStore = DailyDoneStore(
        file = File(appContext.filesDir, "daily_done.json")
    )

    val runArchiveStore = RunArchiveStore(
        rootDir = File(appContext.filesDir, "runs"),
        maxRuns = 20,
        maxDays = 14
    )

    val calibrationStore = CalibrationStore(
        file = File(appContext.filesDir, "wechat_calibration.json")
    )

    val rulesRepository = RulesRepository(
        defaultLoader = {
            appContext.assets.open("rules_default.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        },
        overrideFile = File(appContext.filesDir, "rules_override.json")
    )

    val shizukuBridge = ShizukuBridge(appContext)

    val accessibilityComponentName: String =
        "${appContext.packageName}/${LynkCoAccessibilityService::class.java.name}"

    val accessibilityGuard = AccessibilityGuard(
        shell = shizukuBridge,
        a11y = LynkCoAccessibilityService.backend,
        configStore = configStore,
        componentName = accessibilityComponentName
    )

    val deviceController = DeviceController(
        shell = shizukuBridge,
        a11y = LynkCoAccessibilityService.backend,
        systemLockReader = DeviceController.createSystemLockReader(appContext)
    )

    val unlockController = UnlockController(
        device = deviceController,
        configStore = configStore
    )

    val ocrEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MlKitChineseOcrEngine()
    }

    val weChatShareExecutor by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        WeChatShareExecutor(
            device = deviceController,
            ocrEngine = ocrEngine,
            calibrationStore = calibrationStore
        )
    }

    val localNotifier = AndroidLocalNotifier(appContext)

    val notificationDispatcher = NotificationDispatcher(
        localSink = localNotifier
    )

    val alarmScheduler = DailyAlarmScheduler(appContext) { configStore.load() }

    val couponAlarmScheduler = CouponAlarmScheduler(appContext)

    val departureAlarmScheduler = DepartureAlarmScheduler(appContext)

    val vehicleCacheStore = VehicleCacheStore(
        file = File(appContext.filesDir, "vehicle_cache.json"),
        cipher = AndroidKeystoreCipher()
    )

    val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val sessionMutex = Mutex()

    val calibrationSession = WeChatCalibrationSession(
        context = appContext,
        shell = shizukuBridge,
        capturesDir = File(appContext.filesDir, "calibration")
    )

    val workflowMutex = kotlinx.coroutines.sync.Mutex()

    val accountSessionController = AccountSessionController(
        configStore = configStore,
        protocolStateStore = protocolStateStore,
        vehicleCacheStore = vehicleCacheStore,
        apiClientFactory = { secrets, deviceId, token, retries ->
            createProtocolApiClient(secrets, deviceId, token, retries)
        },
        executionMutex = sessionMutex
    )

    val couponController = CouponController(
        configStore = configStore,
        protocolStateStore = protocolStateStore,
        runArchiveStore = runArchiveStore,
        notificationDispatcher = notificationDispatcher,
        apiClientFactory = { secrets, deviceId, token, retries ->
            createProtocolApiClient(secrets, deviceId, token, retries)
        },
        executionMutex = sessionMutex
    )

    val gricExtractClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        GricExtractClient()
    }

    val gricExtractController = GricExtractController(
        configStore = configStore,
        extractClient = gricExtractClient,
        scope = controllerScope
    )

    val mobilePairClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MobilePairClient()
    }

    val mobilePairController = MobilePairController(
        configStore = configStore,
        pairClient = mobilePairClient,
        onConfigUpdated = {
            gricExtractController.refreshFromConfig()
        }
    )

    val gricApiClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        GricApiClient(
            httpClient = protocolHttpClient,
            sessionProvider = accountSessionController,
            stateStore = protocolStateStore
        )
    }

    internal val noticeHistory = VehicleNoticeHistoryStore(
        appContext.noBackupFilesDir, AndroidKeystoreCipher("lky_vehicle_notices")
    )
    internal val vehicleNotices = VehicleNoticeMonitor(
        store = noticeHistory,
        config = configStore::load,
        fetch = { cfg ->
            // A revoked binding or unsupported server needs user action. Stop periodic work as
            // well as the foreground loop. A transient transport error should keep both enabled.
            fun pausePeriodicChecks() {
                if (cfg.vehicleNoticePushSince > 0L && cfg.vehicleNoticePushSince == configStore.load().vehicleNoticePushSince) {
                    runCatching { VehicleNoticeJob.sync(appContext, false) }
                }
            }
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                val result = getCloudBackendRepository(cfg)?.client?.fetchVehicleNotices()
                    ?: CloudApiResult.SessionRevoked("请先绑定云端账号。")
                if (result is CloudApiResult.SessionRevoked || result is CloudApiResult.VaultLocked ||
                    (result is CloudApiResult.HttpError && (result.httpCode in setOf(401, 403, 404, 409) ||
                        result.code == "gric_not_configured"))) pausePeriodicChecks()
                result
            } else {
                try {
                    val credentials = protocolStateStore.resolveCredentials(cfg, protocolStateStore.load())
                    if (credentials.state.loggedOut || credentials.state.authInvalid || credentials.decision == "missing") {
                        throw ProtocolAuthExpiredException("请重新登录领克账号")
                    }
                    CloudApiResult.Success(gricApiClient.fetchVehicleNotices(cfg.gricSecret, cfg.lynkcoAppsecret))
                } catch (failure: Exception) {
                    if (failure is ProtocolAuthExpiredException || failure is GricAuthException) pausePeriodicChecks()
                    throw failure
                }
            }
        },
        advance = vehicleCacheStore::advanceNotices,
        post = { VehicleNoticeNotifier.post(appContext, it) }
    )

    val remoteControlEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        RemoteControlEngine(
            gricApiClient = gricApiClient
        )
    }

    val vehicleController = VehicleController(
        fetchLayer1Snapshot = ::fetchLayer1VehicleSnapshot,
        gricApiClient = gricApiClient,
        configStore = configStore,
        stateStore = protocolStateStore,
        vehicleCacheStore = vehicleCacheStore
    )

    val remoteControlController = RemoteControlController(
        gricApiClient = gricApiClient,
        remoteControlEngine = remoteControlEngine,
        configStore = configStore,
        stateStore = protocolStateStore,
        vehicleCacheStore = vehicleCacheStore,
        notificationDispatcher = notificationDispatcher,
        onDepartureScheduleChanged = { plan ->
            val cfg = configStore.load()
            if (LegalConsentCoordinator.shouldArmBackgroundScheduling(cfg)) {
                val trigger = departureAlarmScheduler.scheduleNext(plan)
                check(trigger != null || !io.github.lkyauto.lynkco.scheduler.DepartureTiming.usesPhone(plan)) {
                    "本机出行闹钟登记失败"
                }
            } else {
                departureAlarmScheduler.cancelAll()
                check(!io.github.lkyauto.lynkco.scheduler.DepartureTiming.usesPhone(plan)) { "本机定时不可用" }
            }
        }
    )

    val executionDispatcher by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ExecutionDispatcher(
            configStore = configStore,
            runShizuku = { options, onProgress ->
                createWorkflowEngine(onStageProgress = onProgress).run(options)
            },
            runProtocol = { options, onProgress ->
                createProtocolEngine(onStageProgress = onProgress).run(options)
            }
        )
    }

    val cloudHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CloudBackendClient.defaultHttpClient()
    }

    val cloudLinkCoordinator = CloudLinkSwitchCoordinator(
        configStore = configStore,
        protocolStateStore = protocolStateStore,
        cancelDailyAlarms = { alarmScheduler.cancelAll() },
        cancelCouponAlarms = { couponAlarmScheduler.cancelAll() },
        cancelDepartureAlarms = { departureAlarmScheduler.cancelAll() },
        stopAutomationService = {
            AutomationForegroundService.stopImmediately(appContext)
        },
        httpClient = cloudHttpClient
    )

    val localBackendRepository = LocalBackendRepository(
        vehicleController = vehicleController,
        vehicleCacheStore = vehicleCacheStore
    )

    @Volatile
    private var cachedCloudRepoKey: String = ""

    @Volatile
    private var cachedCloudRepo: CloudBackendRepository? = null

    fun getCloudBackendRepository(config: AppConfig = configStore.load()): CloudBackendRepository? {
        val rawUrl = config.cloudServerBaseUrl.trim()
        if (rawUrl.isEmpty()) return null
        val validUrl = runCatching { io.github.lkyauto.lynkco.protocol.MobileLinkCrypto.validateServerBaseUrl(rawUrl) }
            .getOrNull() ?: return null
        val key = "$validUrl|${config.cloudDeviceToken}|${config.cloudVaultToken}"
        val existing = cachedCloudRepo
        if (existing != null && cachedCloudRepoKey == key) {
            existing.client.updateCredentials(
                deviceToken = config.cloudDeviceToken,
                vaultToken = config.cloudVaultToken
            )
            return existing
        }
        val client = CloudBackendClient(
            baseUrl = validUrl,
            deviceToken = config.cloudDeviceToken,
            vaultToken = config.cloudVaultToken,
            httpClient = cloudHttpClient
        )
        val repo = CloudBackendRepository(
            client = client,
            vehicleCacheStore = vehicleCacheStore
        )
        cachedCloudRepoKey = key
        cachedCloudRepo = repo
        return repo
    }

    fun activeBackendRepository(config: AppConfig = configStore.load()): AppBackendRepository {
        return if (config.connectionMode == ConnectionMode.CLOUD_LINKED) {
            getCloudBackendRepository(config) ?: localBackendRepository
        } else {
            localBackendRepository
        }
    }

    fun createProtocolApiClient(
        secrets: ResolvedProtocolSecrets,
        deviceId: String = "",
        token: String = "",
        retries: Int = 2
    ): LynkCoApiClient {
        return LynkCoApiClient(
            httpClient = protocolHttpClient,
            secrets = secrets,
            deviceId = deviceId,
            token = token,
            retries = retries
        )
    }

    fun createLayer1VehicleClient(
        secrets: ResolvedProtocolSecrets,
        deviceId: String = "",
        token: String = "",
        retries: Int = 2
    ): Layer1VehicleClient {
        return Layer1VehicleClient(
            apiClient = createProtocolApiClient(secrets, deviceId, token, retries)
        )
    }

    private suspend fun fetchLayer1VehicleSnapshot(config: AppConfig): VehicleSnapshot {
        val nowIso = OffsetDateTime.now().toString()
        if (config.connectionMode == ConnectionMode.CLOUD_LINKED) {
            return VehicleSnapshot(
                ok = false,
                checkedAtIso = nowIso,
                errorKind = "cloud_linked_blocked",
                errorMessage = "当前处于云端联动模式，已禁止本机直连防顶号"
            )
        }
        val (secrets, deviceId, activeToken, hasRefresh, refreshToken) = sessionMutex.withLock {
            val rawState = protocolStateStore.load()
            val resolved = protocolStateStore.resolveCredentials(config, rawState, nowIso = nowIso)
            var activeState = resolved.state
            if (resolved.mutated) {
                protocolStateStore.save(activeState)
            }
            if (resolved.decision == "logged_out" || activeState.loggedOut) {
                return VehicleSnapshot(
                    ok = false,
                    checkedAtIso = nowIso,
                    errorKind = "auth_invalid",
                    errorMessage = "当前已手动登出领克账号，请先重新登录领克账号"
                )
            }
            if (activeState.authInvalid) {
                return VehicleSnapshot(
                    ok = false,
                    checkedAtIso = nowIso,
                    errorKind = "auth_invalid",
                    errorMessage = activeState.authInvalidReason.ifBlank { "领克登录态已失效，请重新登录" }
                )
            }
            val sec = protocolStateStore.resolveSecrets(config)
            if (!sec.hasRequiredSignSecrets()) {
                return VehicleSnapshot(
                    ok = false,
                    checkedAtIso = nowIso,
                    errorKind = "config_missing",
                    errorMessage = "未配置签名密钥（nativeAppKey / nativeAppSecret），请先提取或导入"
                )
            }
            val hasRt = resolved.refreshToken.isNotBlank() && resolved.deviceId.isNotBlank()
            val nowMs = System.currentTimeMillis()
            val cachedValid = resolved.stateToken.isNotBlank() &&
                resolved.tokenExpireAt != null &&
                (resolved.tokenExpireAt - nowMs) > LynkCoApiClient.TOKEN_CACHE_SAFETY_MARGIN_MS
            val tok = if (cachedValid) {
                GatewaySigner.normalizeBearerToken(resolved.stateToken)
            } else if (hasRt) {
                val refreshClient = createProtocolApiClient(sec, resolved.deviceId, "", config.protocolRetries)
                val refreshed = try {
                    refreshClient.refreshToken(resolved.refreshToken, resolved.deviceId)
                } catch (auth: ProtocolAuthExpiredException) {
                    val reason = SecretMasker.redact(auth.message ?: "RefreshToken 已失效")
                    protocolStateStore.markAuthInvalid(reason, nowIso = nowIso)
                    return VehicleSnapshot(
                        ok = false,
                        checkedAtIso = nowIso,
                        errorKind = "auth_invalid",
                        errorMessage = reason
                    )
                } catch (e: Throwable) {
                    return VehicleSnapshot(
                        ok = false,
                        checkedAtIso = nowIso,
                        errorKind = "failed",
                        errorMessage = SecretMasker.redact(e.message ?: e.toString())
                    )
                }
                activeState = protocolStateStore.applyRefreshedCredentials(
                    rawState = activeState,
                    token = refreshed.token,
                    refreshToken = refreshed.refreshToken,
                    expireAt = refreshed.expireAt,
                    refreshExpireAt = refreshed.refreshExpireAt,
                    deviceId = resolved.deviceId,
                    nowIso = nowIso
                )
                protocolStateStore.save(activeState)
                refreshed.token
            } else if (resolved.token.isNotBlank()) {
                GatewaySigner.normalizeBearerToken(resolved.token)
            } else {
                return VehicleSnapshot(
                    ok = false,
                    checkedAtIso = nowIso,
                    errorKind = "auth_invalid",
                    errorMessage = "未找到有效领克账号凭据，请先登录领克账号"
                )
            }
            Layer1CredBundle(sec, resolved.deviceId, tok, hasRt, resolved.refreshToken)
        }

        val refreshCallback: (suspend () -> String?)? = if (hasRefresh) {
            {
                sessionMutex.withLock {
                    val refreshClient = createProtocolApiClient(secrets, deviceId, "", config.protocolRetries)
                    val refreshed = try {
                        refreshClient.refreshToken(refreshToken, deviceId)
                    } catch (auth: ProtocolAuthExpiredException) {
                        val reason = SecretMasker.redact(auth.message ?: "RefreshToken 已失效")
                        protocolStateStore.markAuthInvalid(reason, nowIso = OffsetDateTime.now().toString())
                        return@withLock null
                    }
                    val nextState = protocolStateStore.applyRefreshedCredentials(
                        rawState = protocolStateStore.load(),
                        token = refreshed.token,
                        refreshToken = refreshed.refreshToken,
                        expireAt = refreshed.expireAt,
                        refreshExpireAt = refreshed.refreshExpireAt,
                        deviceId = deviceId,
                        nowIso = OffsetDateTime.now().toString()
                    )
                    protocolStateStore.save(nextState)
                    refreshed.token
                }
            }
        } else {
            null
        }
        val layer1Client = createLayer1VehicleClient(secrets, deviceId, activeToken, config.protocolRetries)
        val snapshot = layer1Client.fetchSnapshot(
            includeExtended = true,
            onAuthFailureRefresh = refreshCallback
        )
        if (!snapshot.ok && snapshot.errorKind == "auth_invalid") {
            protocolStateStore.markAuthInvalid(snapshot.errorMessage, nowIso = OffsetDateTime.now().toString())
        }
        return snapshot
    }

    private data class Layer1CredBundle(
        val secrets: ResolvedProtocolSecrets,
        val deviceId: String,
        val token: String,
        val hasRefresh: Boolean,
        val refreshToken: String
    )

    fun createProtocolEngine(onStageProgress: (String) -> Unit = {}): ProtocolWorkflowEngine {
        return ProtocolWorkflowEngine(
            configStore = configStore,
            protocolStateStore = protocolStateStore,
            dailyDoneStore = dailyDoneStore,
            runArchiveStore = runArchiveStore,
            notificationDispatcher = notificationDispatcher,
            apiClientFactory = { secrets, deviceId, token, retries ->
                createProtocolApiClient(secrets, deviceId, token, retries)
            },
            onStageProgress = onStageProgress,
            executionMutex = workflowMutex
        )
    }

    fun createWorkflowEngine(onStageProgress: (String) -> Unit = {}): DailyWorkflowEngine {
        return DailyWorkflowEngine(
            device = deviceController,
            a11yGuard = accessibilityGuard,
            unlockController = unlockController,
            rulesRepository = rulesRepository,
            weChatShareExecutor = weChatShareExecutor,
            configStore = configStore,
            dailyDoneStore = dailyDoneStore,
            runArchiveStore = runArchiveStore,
            notificationDispatcher = notificationDispatcher,
            onStageProgress = onStageProgress,
            executionMutex = workflowMutex,
            ocrEngine = ocrEngine
        )
    }
}
