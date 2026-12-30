package io.github.lkyauto.lynkco.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.lkyauto.lynkco.AppContainer
import io.github.lkyauto.lynkco.BuildConfig
import io.github.lkyauto.lynkco.a11y.LynkCoAccessibilityService
import io.github.lkyauto.lynkco.calibration.CalibrationPoint
import io.github.lkyauto.lynkco.calibration.CalibrationProfile
import io.github.lkyauto.lynkco.calibration.WeChatStep
import io.github.lkyauto.lynkco.engine.WorkflowRunOptions
import io.github.lkyauto.lynkco.notify.VehicleNoticeJob
import io.github.lkyauto.lynkco.notify.NoticeHistory
import io.github.lkyauto.lynkco.notify.VehicleNoticeService
import io.github.lkyauto.lynkco.notify.noticeSetupError
import io.github.lkyauto.lynkco.ota.ApkInstaller
import io.github.lkyauto.lynkco.ota.ApkVerifyStatus
import io.github.lkyauto.lynkco.ota.OtaDownloadProgress
import io.github.lkyauto.lynkco.ota.OtaManifest
import io.github.lkyauto.lynkco.ota.OtaUpdatePolicy
import io.github.lkyauto.lynkco.protocol.AccountSessionController
import io.github.lkyauto.lynkco.protocol.BackendResult
import io.github.lkyauto.lynkco.protocol.BookingChargeConfig
import io.github.lkyauto.lynkco.protocol.ChargeReadMode
import io.github.lkyauto.lynkco.protocol.VehicleChargingStatus
import io.github.lkyauto.lynkco.protocol.CloudAccountSummary
import io.github.lkyauto.lynkco.protocol.CloudApiResult
import io.github.lkyauto.lynkco.protocol.CloudRunLogItem
import io.github.lkyauto.lynkco.protocol.CloudSettingsUpdate
import io.github.lkyauto.lynkco.protocol.LinkedMobileDeviceItem
import io.github.lkyauto.lynkco.protocol.CouponClaimRecord
import io.github.lkyauto.lynkco.protocol.CouponController
import io.github.lkyauto.lynkco.protocol.CouponCountsSummary
import io.github.lkyauto.lynkco.protocol.CouponScanResult
import io.github.lkyauto.lynkco.protocol.DeparturePlanConfig
import io.github.lkyauto.lynkco.protocol.DeparturePlanSaveResult
import io.github.lkyauto.lynkco.protocol.DepartureRunResult
import io.github.lkyauto.lynkco.protocol.DrivingTrackPoint
import io.github.lkyauto.lynkco.protocol.DrivingTripItem
import io.github.lkyauto.lynkco.protocol.GeetestValidatePayload
import io.github.lkyauto.lynkco.protocol.GricExtractController
import io.github.lkyauto.lynkco.protocol.GricExtractUiState
import io.github.lkyauto.lynkco.protocol.GricPagedChargeRecordsResult
import io.github.lkyauto.lynkco.protocol.GricPagedTripsResult
import io.github.lkyauto.lynkco.protocol.GricTrackPointsResult
import io.github.lkyauto.lynkco.protocol.LocalCredentialPolicy
import io.github.lkyauto.lynkco.protocol.ManualRefreshBurstLimiter
import io.github.lkyauto.lynkco.protocol.MobileLinkCrypto
import io.github.lkyauto.lynkco.protocol.MobilePairController
import io.github.lkyauto.lynkco.protocol.MobilePairCrypto
import io.github.lkyauto.lynkco.protocol.ParsedMobileLink
import io.github.lkyauto.lynkco.protocol.ProbeSessionState
import io.github.lkyauto.lynkco.protocol.ProtocolConfigImporter
import io.github.lkyauto.lynkco.protocol.ProtocolCrypto
import io.github.lkyauto.lynkco.protocol.ProtocolRuntimeState
import io.github.lkyauto.lynkco.protocol.ProtocolStatusSnapshot
import io.github.lkyauto.lynkco.protocol.RemoteControlController
import io.github.lkyauto.lynkco.protocol.isEngineControl
import io.github.lkyauto.lynkco.protocol.RemoteControlEngine
import io.github.lkyauto.lynkco.protocol.RemoteControlResult
import io.github.lkyauto.lynkco.protocol.RemoteControlUiState
import io.github.lkyauto.lynkco.protocol.SessionProbeResult
import io.github.lkyauto.lynkco.protocol.ValleyChargeResult
import io.github.lkyauto.lynkco.protocol.VehicleController
import io.github.lkyauto.lynkco.protocol.VehicleSnapshot
import io.github.lkyauto.lynkco.protocol.VehicleUiState
import io.github.lkyauto.lynkco.protocol.applyFeatureVisibilityToConfig
import io.github.lkyauto.lynkco.protocol.applyRemoteControlSafetySwitchToConfig
import io.github.lkyauto.lynkco.protocol.parseCloudChargingPayload
import io.github.lkyauto.lynkco.protocol.parseCloudDepartureSavePayload
import io.github.lkyauto.lynkco.protocol.parseCloudRunLogs
import io.github.lkyauto.lynkco.protocol.parseCloudTrackpointsPayload
import io.github.lkyauto.lynkco.protocol.parseCloudTripsPayload
import io.github.lkyauto.lynkco.protocol.parseLinkedMobileDevices
import io.github.lkyauto.lynkco.scheduler.AutomationForegroundService
import io.github.lkyauto.lynkco.scheduler.DailyAlarmState
import io.github.lkyauto.lynkco.shizuku.ShizukuCapabilityProbe
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.AppThemeMode
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.DailyDoneCheck
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.LegalConsentCoordinator
import io.github.lkyauto.lynkco.state.LynkCoClock
import io.github.lkyauto.lynkco.state.REMOTE_CONTROL_DISCLAIMER_VERSION
import io.github.lkyauto.lynkco.state.RunRecord
import io.github.lkyauto.lynkco.state.ScheduleWindowMode
import io.github.lkyauto.lynkco.state.SecretMasker
import io.github.lkyauto.lynkco.state.ShareMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class OtaUiState(
    val checking: Boolean = false,
    val showDialog: Boolean = false,
    val availableUpdate: OtaManifest? = null,
    val sourceMirrorName: String = "",
    val downloading: Boolean = false,
    val progress: OtaDownloadProgress? = null,
    val readyApkFile: File? = null,
    val preDownloadSignatureHint: Boolean = false,
    val signatureMismatch: Boolean = false,
    val canInstallUnknownApps: Boolean = true,
    val statusMessage: String = "",
    val errorMessage: String = ""
)

data class UiState(
    val config: AppConfig = AppConfig(),
    val configLoaded: Boolean = false,
    val todayDone: DailyDoneCheck = DailyDoneCheck(false, LynkCoClock.today().toString()),
    val protocolState: ProtocolRuntimeState = ProtocolRuntimeState(),
    val protocolHasSignSecrets: Boolean = false,
    val protocolHasCredentials: Boolean = false,
    val protocolBusy: Boolean = false,
    val protocolStatusSnapshot: ProtocolStatusSnapshot? = null,
    val sessionProbe: SessionProbeResult? = null,
    val couponBusy: Boolean = false,
    val lastCouponScan: CouponScanResult? = null,
    val showLegalViewer: Boolean = false,
    val shizukuInstalled: Boolean = false,
    val shizukuRunning: Boolean = false,
    val shizukuGranted: Boolean = false,
    val manualA11yConnected: Boolean = false,
    val capabilityProbe: ShizukuCapabilityProbe? = null,
    val hasNotificationPermission: Boolean = true,
    val canScheduleExactAlarms: Boolean = true,
    val ignoringBatteryOptimizations: Boolean = false,
    val nextTriggerText: String = "未开启定时",
    val dailyAlarm: DailyAlarmState = DailyAlarmState(),
    val isKeepAliveRunning: Boolean = false,
    val isRunning: Boolean = false,
    val liveStage: String = "",
    val lastRunResult: RunRecord? = null,
    val recentRuns: List<RunRecord> = emptyList(),
    val calibrationProfile: CalibrationProfile? = null,
    val currentScreenSize: Pair<Int, Int> = 0 to 0,
    val calibrationCaptureFiles: Map<Int, Long> = emptyMap(),
    val calibrationOcrPreview: String = "",
    val activeRulesRaw: String = "",
    val hasRulesOverride: Boolean = false,
    val rulesWarnings: List<String> = emptyList(),
    val statusBanner: String = "",
    val showOnboardingOverride: Boolean = false,
    val otaState: OtaUiState = OtaUiState(),
    val cloudBusy: Boolean = false,
    val cloudOfflineCached: Boolean = false,
    val cloudCacheAgeMinutes: Long = 0L,
    val cloudOfflineReason: String = "",
    val cloudSessionRevokedMessage: String = "",
    val cloudVaultLockedMessage: String = "",
    val cloudDisclaimerVersion: String = REMOTE_CONTROL_DISCLAIMER_VERSION,
    val cloudCoPoints: String = "",
    val cloudContinueDays: String = "",
    val cloudGrowthValue: String = "",
    val cloudMemberLevel: String = "",
    val cloudAccountSummary: CloudAccountSummary? = null,
    val cloudMobileDevices: List<LinkedMobileDeviceItem> = emptyList(),
    val cloudDevicesLoading: Boolean = false,
    val cloudRunLogs: List<CloudRunLogItem> = emptyList(),
    val cloudLogsLoading: Boolean = false,
    val pendingCloudBindLink: ParsedMobileLink? = null,
    val pendingCloudBindDeviceName: String = "",
    val cloudBindSuccessSeq: Int = 0,
    val selectedVehicleVin: String = "",
    val carFlashSeq: Int = 0,
    val valleyChargeResult: ValleyChargeResult? = null,
    val valleyChargeLoading: Boolean = false,
    val controlInfoRefreshing: Boolean = false,
    val bookingChargeSaving: Boolean = false,
    val bookingChargeMessage: String = "",
    val bookingNeedsReview: Boolean = false,
    val healthChargeBusy: Boolean = false,
    val healthChargeMessage: String = ""
)

private fun AppConfig.matchesCloud(source: AppConfig) =
    connectionMode == ConnectionMode.CLOUD_LINKED && source.connectionMode == ConnectionMode.CLOUD_LINKED &&
        cloudServerBaseUrl == source.cloudServerBaseUrl && cloudDeviceToken == source.cloudDeviceToken

/** Only a task-centre result confirms a viewed share. Legacy share_ok is an acknowledgement. */
internal fun UiState.withCloudDailyResult(
    data: JsonObject, source: AppConfig, today: String, statusOnly: Boolean
): UiState {
    if (!config.matchesCloud(source)) return this
    fun text(key: String) = (data[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    fun flag(key: String) = (data[key] as? JsonPrimitive)?.booleanOrNull
    if (text("biz_date").ifBlank { today } != today) return this
    val dayInfo = data["day_info"] as? JsonObject
    val rawStatus = (dayInfo?.get("sign_status") as? JsonPrimitive)?.intOrNull
    val sign = when {
        rawStatus == 0 || rawStatus == 1 -> rawStatus
        flag("already_signed") == true || flag("sign_ok") == true -> 1
        else -> null
    }
    val share = data["share_detail"] as? JsonObject
    val state = (share?.get("state") as? JsonPrimitive)?.contentOrNull
    val task = flag("share_task_completed")
    val previous = todayDone.takeIf {
        it.date == today && protocolStatusSnapshot?.tokenSource == "cloud_linked"
    }
    val shareStatus = when {
        task == true -> "shared"
        state == "verification_required" -> "verification_required"
        task == false || state == "incomplete" -> "not_shared"
        state == "completed" -> "shared"
        state == "disabled" || (share?.get("enabled") as? JsonPrimitive)?.booleanOrNull == false -> "disabled"
        state == "reported" || (state == null && flag("share_ok") == true) -> "reported"
        state == "failed" -> "failed"
        statusOnly -> previous?.shareStatus?.ifBlank { null } ?: "unconfirmed"
        else -> "unconfirmed"
    }
    val check = DailyDoneCheck(
        done = sign == 1 && shareStatus in setOf("shared", "disabled"), date = today,
        signStatus = when (sign) { 1 -> "already_signed"; 0 -> "not_signed"; else -> "unconfirmed" },
        shareStatus = shareStatus
    )
    val points = text("point_after").ifBlank { text("co_points") }.ifBlank { text("point") }
    val streak = text("continue_days")
    val growth = text("growth_value")
    val level = text("growth_level")
    val snap = ProtocolStatusSnapshot(
        tokenSource = "cloud_linked", alreadySigned = sign == 1, daySignStatus = sign, checkedDate = today,
        dailyShareCompleted = when (shareStatus) { "shared" -> true; "not_shared" -> false; else -> null },
        coPoints = points, growthLevel = level, growthValue = growth,
        continueDays = streak.toIntOrNull(), tasksSummary = emptyList()
    )
    return copy(
        todayDone = check, protocolStatusSnapshot = snap,
        cloudCoPoints = points.ifBlank { cloudCoPoints }, cloudContinueDays = streak.ifBlank { cloudContinueDays },
        cloudGrowthValue = growth.ifBlank { cloudGrowthValue }, cloudMemberLevel = level.ifBlank { cloudMemberLevel },
        statusBanner = text("summary").ifBlank { "${snap.signText} · ${check.cloudShareText()}" }
    )
}

internal fun DailyDoneCheck.cloudShareText(): String = when (shareStatus) {
    "shared" -> "今日分享已完成"
    "not_shared" -> "今日分享未完成"
    "reported" -> "分享已上报，进度待核对"
    "verification_required" -> "分享待验证"
    "disabled" -> "已关闭分享"
    "failed" -> "分享失败"
    else -> "分享待核对"
}

class MainViewModel(
    private val container: AppContainer
) : ViewModel() {

    private val configMutex = Mutex()
    private val healthChargeMutex = Mutex()
    private val manualRefreshBurstLimiter = ManualRefreshBurstLimiter()
    private val autoOtaCheckTriggered = AtomicBoolean(false)
    private val autoVehicleRefreshTriggered = AtomicBoolean(false)
    private val otaCheckInFlight = AtomicBoolean(false)
    private val otaDownloadToken = AtomicLong(0L)
    private val lastRefreshCompletedAtMs = AtomicLong(0L)
    private var otaDownloadJob: Job? = null
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    val accountSessionController: AccountSessionController
        get() = container.accountSessionController

    val couponController: CouponController
        get() = container.couponController

    val gricExtractController: GricExtractController
        get() = container.gricExtractController

    val mobilePairController: MobilePairController
        get() = container.mobilePairController

    val vehicleController: VehicleController
        get() = container.vehicleController

    val remoteControlController: RemoteControlController
        get() = container.remoteControlController

    val gricExtractState: StateFlow<GricExtractUiState> = container.gricExtractController.uiState
    val vehicleState: StateFlow<VehicleUiState> = container.vehicleController.uiState
    val remoteControlState: StateFlow<RemoteControlUiState> = container.remoteControlController.uiState

    init {
        viewModelScope.launch {
            vehicleState.collect { container.remoteControlController.observeEngineSnapshot(it.snapshot) }
        }
        viewModelScope.launch(Dispatchers.IO) {
            container.alarmScheduler.state.collect { receipt ->
                val old = _state.value.dailyAlarm
                _state.update { it.copy(dailyAlarm = receipt, nextTriggerText = receipt.nextText(it.config)) }
                if (old.outcome != receipt.outcome && receipt.receivedAt > 0L && _state.value.configLoaded) {
                    refreshAll()
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            container.vehicleController.loadCached()
            container.remoteControlController.loadState()
            container.gricExtractController.refreshFromConfig()
        }
        refreshAll()
    }

    fun refreshOnResume() {
        viewModelScope.launch(Dispatchers.IO) {
            val ota = _state.value.otaState
            container.cleanCacheIfDue(container.configStore.load(), ota.downloading || ota.readyApkFile != null)
        }
        val lastMs = lastRefreshCompletedAtMs.get()
        if (lastMs > 0L && (System.currentTimeMillis() - lastMs) < 1_500L) {
            return
        }
        refreshAll()
    }

    fun refreshAll() {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = container.appContext
            val cfg = configMutex.withLock { container.configStore.load() }
            val protoState = container.protocolStateStore.load()
            val protoSecrets = container.protocolStateStore.resolveSecrets(cfg)
            val protoCreds = container.protocolStateStore.resolveCredentials(cfg, protoState)
            val requireShare = if (cfg.executionMode == ExecutionMode.PROTOCOL_API) {
                cfg.protocolDoShare
            } else {
                cfg.shareMode != ShareMode.SIGN_ONLY
            }
            val recent = container.runArchiveStore.listRecent()
            val todayCheck = container.dailyDoneStore.isDoneToday(LynkCoClock.today(), requireShare).let {
                if (cfg.connectionMode == ConnectionMode.STANDALONE_LOCAL && cfg.executionMode == ExecutionMode.PROTOCOL_API)
                    it.withLegacyShareHint(recent) else it
            }
            val cal = container.calibrationStore.load()
            val rulesRaw = container.rulesRepository.readActiveRawJson()
            val rulesParsed = runCatching { container.rulesRepository.load() }.getOrNull()
            val shizukuInstalled = container.shizukuBridge.isShizukuInstalled()
            val shizukuRunning = container.shizukuBridge.isBinderAlive()
            val shizukuGranted = container.shizukuBridge.hasShizukuPermission()
            val a11yConnected = LynkCoAccessibilityService.backend.isConnected

            val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
            val exactAlarmOk = container.alarmScheduler.canScheduleExactAlarms()
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val batteryIgnored = pm?.isIgnoringBatteryOptimizations(ctx.packageName) ?: false

            val screenSize = readPhysicalDisplaySize(ctx)
            val isCloudLinked = cfg.connectionMode == ConnectionMode.CLOUD_LINKED
            if (isCloudLinked) {
                container.cloudLinkCoordinator.cancelAllLocalAlarmsAndService()
            }

            val captureMap = WeChatStep.entries.associate { step ->
                val f = container.calibrationSession.getCaptureFile(step)
                step.index to (if (f.exists()) f.lastModified() else 0L)
            }

            val hasProtoCreds = !protoState.loggedOut && (
                (protoCreds.refreshToken.isNotBlank() && protoCreds.deviceId.isNotBlank()) ||
                    protoCreds.token.isNotBlank()
                )
            val canInstallUnknownApps = ApkInstaller.canRequestPackageInstalls(ctx)

            container.gricExtractController.refreshFromConfig()
            container.vehicleController.loadCached()
            container.remoteControlController.loadState()

            val latestCfg = configMutex.withLock { container.configStore.load() }
            container.vehicleNotices.checkAccount(latestCfg)

            _state.update {
                it.copy(
                    config = latestCfg,
                    configLoaded = true,
                    todayDone = if (latestCfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                        it.todayDone.takeIf { day ->
                            latestCfg.matchesCloud(it.config) && day.date == todayCheck.date &&
                                it.protocolStatusSnapshot?.tokenSource == "cloud_linked"
                        } ?: DailyDoneCheck(false, todayCheck.date)
                    } else todayCheck,
                    protocolStatusSnapshot = it.protocolStatusSnapshot?.takeUnless { snap ->
                        it.config.connectionMode != latestCfg.connectionMode || snap.checkedDate != todayCheck.date ||
                            if (snap.tokenSource == "cloud_linked") !latestCfg.matchesCloud(it.config)
                            else it.todayDone.runId != todayCheck.runId || it.config.executionMode != latestCfg.executionMode
                    },
                    protocolState = protoState,
                    protocolHasSignSecrets = protoSecrets.hasRequiredSignSecrets(),
                    protocolHasCredentials = hasProtoCreds,
                    shizukuInstalled = shizukuInstalled,
                    shizukuRunning = shizukuRunning,
                    shizukuGranted = shizukuGranted,
                    manualA11yConnected = a11yConnected,
                    hasNotificationPermission = notifGranted,
                    canScheduleExactAlarms = exactAlarmOk,
                    ignoringBatteryOptimizations = batteryIgnored,
                    dailyAlarm = container.alarmScheduler.state.value,
                    nextTriggerText = computeNextTriggerText(latestCfg),
                    isKeepAliveRunning = AutomationForegroundService.isKeepAliveActive,
                    recentRuns = recent,
                    calibrationProfile = cal,
                    currentScreenSize = screenSize,
                    calibrationCaptureFiles = captureMap,
                    activeRulesRaw = rulesRaw,
                    hasRulesOverride = container.rulesRepository.hasOverride(),
                    rulesWarnings = rulesParsed?.warnings.orEmpty(),
                    otaState = it.otaState.copy(canInstallUnknownApps = canInstallUnknownApps)
                )
            }
            lastRefreshCompletedAtMs.set(System.currentTimeMillis())

            if (OtaUpdatePolicy.shouldAutoCheck(cfg, System.currentTimeMillis()) &&
                autoOtaCheckTriggered.compareAndSet(false, true)
            ) {
                checkForUpdate(manual = false)
            }

            if (isCloudLinked) {
                syncCloudAccountSummaryQuietly(cfg)
                if (cfg.cloudDeviceToken.isNotBlank() && autoVehicleRefreshTriggered.compareAndSet(false, true)) {
                    refreshCloudVehicleSnapshotInternal(forceRefresh = false, showToast = false)
                }
            } else if (LegalConsentCoordinator.shouldAutoArmOnAppLaunch(cfg) &&
                cfg.vehicleAutoRefreshEnabled &&
                hasProtoCreds &&
                protoSecrets.hasRequiredSignSecrets() &&
                !protoState.loggedOut &&
                !protoState.authInvalid &&
                isVehicleSnapshotStale(cfg, protoState) &&
                autoVehicleRefreshTriggered.compareAndSet(false, true)
            ) {
                container.vehicleController.refreshSnapshot(forceRefresh = false)
            }
        }
    }

    fun checkForUpdate(manual: Boolean) {
        if (_state.value.otaState.downloading || !otaCheckInFlight.compareAndSet(false, true)) {
            if (manual) setBanner("正在检查或下载更新，请稍候")
            return
        }
        _state.update {
            it.copy(
                otaState = it.otaState.copy(
                    checking = true,
                    errorMessage = "",
                    statusMessage = if (manual) "正在从多镜像检查新版本..." else it.otaState.statusMessage
                )
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val nowMs = System.currentTimeMillis()
                val result = runCatching { container.otaUpdateClient.fetchManifest() }
                result.onSuccess { fetched ->
                    configMutex.withLock {
                        container.configStore.update { it.copy(lastOtaCheckAtMillis = nowMs) }
                    }
                    val manifest = fetched.manifest
                    val available = OtaUpdatePolicy.isUpdateAvailable(
                        manifest = manifest,
                        currentVersionCode = BuildConfig.VERSION_CODE,
                        deviceSdkInt = Build.VERSION.SDK_INT
                    )
                    val installedCerts = ApkInstaller.getInstalledSigningCerts(container.appContext)
                    val sigHint = ApkInstaller.isCertFingerprintMismatchHint(installedCerts, manifest.certSha256)
                    val canInstall = ApkInstaller.canRequestPackageInstalls(container.appContext)
                    if (available) {
                        _state.update { cur ->
                            val sameManifest = cur.otaState.availableUpdate?.versionCode == manifest.versionCode &&
                                cur.otaState.availableUpdate?.sha256 == manifest.sha256
                            cur.copy(
                                config = cur.config.copy(lastOtaCheckAtMillis = nowMs),
                                otaState = cur.otaState.copy(
                                    checking = false,
                                    availableUpdate = manifest,
                                    sourceMirrorName = fetched.sourceMirror.name.ifBlank { fetched.sourceMirror.id },
                                    preDownloadSignatureHint = sigHint,
                                    signatureMismatch = if (sameManifest) cur.otaState.signatureMismatch else false,
                                    readyApkFile = if (sameManifest) cur.otaState.readyApkFile else null,
                                    canInstallUnknownApps = canInstall,
                                    showDialog = if (manual) true else cur.otaState.showDialog,
                                    statusMessage = "",
                                    errorMessage = ""
                                )
                            )
                        }
                    } else {
                        _state.update { cur ->
                            cur.copy(
                                config = cur.config.copy(lastOtaCheckAtMillis = nowMs),
                                otaState = cur.otaState.copy(
                                    checking = false,
                                    availableUpdate = null,
                                    readyApkFile = null,
                                    showDialog = false,
                                    statusMessage = "",
                                    errorMessage = ""
                                )
                            )
                        }
                        if (manual) {
                            setBanner("当前已是最新版本（v${BuildConfig.VERSION_NAME}）")
                        }
                    }
                }.onFailure { err ->
                    _state.update { cur ->
                        cur.copy(
                            otaState = cur.otaState.copy(
                                checking = false,
                                statusMessage = ""
                            )
                        )
                    }
                    if (manual) {
                        setBanner("检查更新失败：${SecretMasker.redact(err.message ?: err.toString())}")
                    }
                }
            } finally {
                otaCheckInFlight.set(false)
            }
        }
    }

    fun openOtaDialog() {
        val canInstall = ApkInstaller.canRequestPackageInstalls(container.appContext)
        _state.update {
            it.copy(
                otaState = it.otaState.copy(
                    showDialog = true,
                    canInstallUnknownApps = canInstall,
                    errorMessage = ""
                )
            )
        }
    }

    fun closeOtaDialog() {
        _state.update {
            it.copy(otaState = it.otaState.copy(showDialog = false))
        }
    }

    fun dismissOtaBanner(versionCode: Int) {
        updateConfig { it.copy(dismissedOtaVersionCode = versionCode) }
    }

    fun startOtaDownload(manifest: OtaManifest) {
        if (_state.value.otaState.downloading) return
        val myToken = otaDownloadToken.incrementAndGet()
        val previousJob = otaDownloadJob
        _state.update {
            it.copy(
                otaState = it.otaState.copy(
                    showDialog = true,
                    downloading = true,
                    progress = null,
                    readyApkFile = null,
                    signatureMismatch = false,
                    statusMessage = "正在连接更新镜像...",
                    errorMessage = ""
                )
            )
        }
        otaDownloadJob = viewModelScope.launch(Dispatchers.IO) {
            // Wait for any previously cancelled download to release/clean .part before starting
            previousJob?.cancel()
            runCatching { previousJob?.join() }
            if (otaDownloadToken.get() != myToken) return@launch
            try {
                val dl = container.otaUpdateClient.downloadVerifiedApk(
                    manifest = manifest,
                    cacheDir = container.otaCacheDir,
                    onProgress = { prog ->
                        if (otaDownloadToken.get() == myToken) {
                            _state.update { cur ->
                                cur.copy(otaState = cur.otaState.copy(progress = prog))
                            }
                        }
                    }
                )
                if (otaDownloadToken.get() != myToken) return@launch
                ApkInstaller.cleanupStaleCache(container.otaCacheDir, keepFileName = dl.apkFile.name)
                val verify = ApkInstaller.verifyDownloadedApk(container.appContext, dl.apkFile)
                val canInstall = ApkInstaller.canRequestPackageInstalls(container.appContext)
                if (otaDownloadToken.get() != myToken) return@launch
                when (verify) {
                    is ApkVerifyStatus.Matched -> {
                        val sourceDesc = if (dl.reusedCache) "本地已校验缓存" else dl.sourceMirror.name.ifBlank { dl.sourceMirror.id }
                        _state.update { cur ->
                            cur.copy(
                                otaState = cur.otaState.copy(
                                    downloading = false,
                                    readyApkFile = dl.apkFile,
                                    signatureMismatch = false,
                                    canInstallUnknownApps = canInstall,
                                    statusMessage = "下载并校验完成（来源：$sourceDesc，SHA-256 与签名一致）",
                                    errorMessage = ""
                                )
                            )
                        }
                    }
                    is ApkVerifyStatus.SignatureMismatch -> {
                        runCatching { dl.apkFile.delete() }
                        _state.update { cur ->
                            cur.copy(
                                otaState = cur.otaState.copy(
                                    downloading = false,
                                    readyApkFile = null,
                                    signatureMismatch = true,
                                    statusMessage = "",
                                    errorMessage = "当前已装版本与新版 Release 签名证书不一致，Android 不允许直接覆盖安装。请先备份配置并卸载旧版，再前往 Releases 页面安装新版。"
                                )
                            )
                        }
                    }
                    is ApkVerifyStatus.InvalidApk -> {
                        runCatching { dl.apkFile.delete() }
                        _state.update { cur ->
                            cur.copy(
                                otaState = cur.otaState.copy(
                                    downloading = false,
                                    readyApkFile = null,
                                    statusMessage = "",
                                    errorMessage = "安装包安全校验未通过：${verify.reason}"
                                )
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                if (otaDownloadToken.get() == myToken) {
                    _state.update { cur ->
                        cur.copy(
                            otaState = cur.otaState.copy(
                                downloading = false,
                                progress = null,
                                statusMessage = "已取消下载"
                            )
                        )
                    }
                }
            } catch (e: Throwable) {
                if (otaDownloadToken.get() == myToken) {
                    _state.update { cur ->
                        cur.copy(
                            otaState = cur.otaState.copy(
                                downloading = false,
                                progress = null,
                                statusMessage = "",
                                errorMessage = "下载更新失败：${SecretMasker.redact(e.message ?: e.toString())}"
                            )
                        )
                    }
                }
            }
        }
    }

    fun cancelOtaDownload() {
        otaDownloadToken.incrementAndGet()
        otaDownloadJob?.cancel()
        _state.update { cur ->
            cur.copy(
                otaState = cur.otaState.copy(
                    downloading = false,
                    progress = null,
                    statusMessage = "已取消下载"
                )
            )
        }
    }

    fun clearBanner() {
        _state.update { it.copy(statusBanner = "") }
    }

    fun setBanner(msg: String) {
        _state.update { it.copy(statusBanner = SecretMasker.redact(msg)) }
    }

    fun openOnboarding() {
        _state.update { it.copy(showOnboardingOverride = true) }
    }

    fun finishOnboarding() {
        // Persist completion and arm from the same update. Two independent jobs could read the old flag.
        updateConfig { it.copy(onboardingCompleted = true) }
        _state.update { it.copy(showOnboardingOverride = false) }
    }

    fun openLegalViewer() {
        _state.update { it.copy(showLegalViewer = true) }
    }

    fun closeLegalViewer() {
        _state.update { it.copy(showLegalViewer = false) }
    }

    fun acceptLegalConsent() {
        viewModelScope.launch(Dispatchers.IO) {
            configMutex.withLock {
                val updated = LegalConsentCoordinator.acceptConsent(
                    configStore = container.configStore,
                    nowIso = OffsetDateTime.now().toString(),
                    scheduleAlarms = { cfg -> container.alarmScheduler.scheduleNextDaily(cfg) },
                    syncKeepAlive = { enabled -> AutomationForegroundService.syncKeepAlive(container.appContext, enabled) }
                )
                syncAllAlarms(updated, container.protocolStateStore.load())
            }
            refreshAll()
        }
    }

    fun declineUpgradeLegalConsent() {
        LegalConsentCoordinator.declineUpgrade(
            configStore = container.configStore,
            cancelAlarms = {
                container.alarmScheduler.cancelAll()
                container.couponAlarmScheduler.cancelAll()
                container.departureAlarmScheduler.cancelAll()
            },
            stopKeepAlive = { AutomationForegroundService.syncKeepAlive(container.appContext, false) }
        )
    }

    fun switchExecutionMode(mode: ExecutionMode, showToast: Boolean = true) {
        viewModelScope.launch(Dispatchers.IO) {
            configMutex.withLock {
                val updated = container.configStore.update { it.copy(executionMode = mode) }
                container.alarmScheduler.scheduleNextDaily(updated)
            }
            if (showToast) {
                val label = if (mode == ExecutionMode.PROTOCOL_API) {
                    "已切换至「直连协议模式」（免 Shizuku / 免微信；原 Shizuku 配置已保留）"
                } else {
                    "已切换至「Shizuku 控屏模式」（不踢官方 App；原协议凭据已保留）"
                }
                setBanner(label)
            }
            refreshAll()
        }
    }

    fun fetchProtocolAppSecrets() {
        if (_state.value.protocolBusy) return
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(protocolBusy = true, statusBanner = "正在提取领克签名密钥...") }
            try {
                val res = container.keyVaultExtractor.fetchAppSecrets()
                configMutex.withLock {
                    container.configStore.update {
                        it.copy(
                            protocolNativeAppKey = res.nativeAppKey,
                            protocolNativeAppSecret = res.nativeAppSecret
                        )
                    }
                }
                val srcLabel = if (res.source == "local_apk") {
                    "本机已装领克 APK（零流量）"
                } else {
                    val kb = maxOf(1L, (res.downloadedBytes + 512L) / 1024L)
                    "官方 CDN v${res.apkVersion} 切片（约 ${kb} KB）"
                }
                setBanner("签名密钥提取成功（来源：$srcLabel，已加密保存）")
            } catch (e: Throwable) {
                setBanner("提取签名密钥失败：${SecretMasker.redact(e.message ?: e.toString())}")
            } finally {
                _state.update { it.copy(protocolBusy = false) }
                refreshAll()
            }
        }
    }

    suspend fun prepareGeetestForLogin(mobile: String): Result<GeetestLoginStepResult> = withContext(Dispatchers.IO) {
        runCatching {
            var cfg = container.configStore.load()
            var secrets = container.protocolStateStore.resolveSecrets(cfg)
            if (!secrets.hasRequiredSignSecrets()) {
                val extracted = container.keyVaultExtractor.fetchAppSecrets()
                cfg = configMutex.withLock {
                    container.configStore.update {
                        it.copy(
                            protocolNativeAppKey = extracted.nativeAppKey,
                            protocolNativeAppSecret = extracted.nativeAppSecret
                        )
                    }
                }
                secrets = container.protocolStateStore.resolveSecrets(cfg)
            }
            val currentState = container.protocolStateStore.load()
            val devId = currentState.deviceId
                .ifBlank { cfg.protocolManualDeviceId }
                .ifBlank { ProtocolCrypto.randomDeviceId16() }
            val client = container.createProtocolApiClient(secrets, deviceId = devId)
            val geetestCfg = client.getSecurityConfig(devId)
            refreshAll()
            GeetestLoginStepResult(deviceId = devId, config = geetestCfg)
        }.onFailure { err ->
            setBanner("初始化滑块失败：${SecretMasker.redact(err.message ?: err.toString())}")
        }
    }

    suspend fun validateGeetestAndSendSms(
        deviceId: String,
        mobile: String,
        payload: GeetestValidatePayload
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = container.configStore.load()
            val secrets = container.protocolStateStore.resolveSecrets(cfg)
            val client = container.createProtocolApiClient(secrets, deviceId = deviceId)
            val certifyId = client.validateGeetest(deviceId, payload)
            client.sendLoginSms(deviceId, mobile, certifyId)
        }
    }

    suspend fun completeSmsLogin(
        deviceId: String,
        mobile: String,
        smsCode: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = container.configStore.load()
            val secrets = container.protocolStateStore.resolveSecrets(cfg)
            val client = container.createProtocolApiClient(secrets, deviceId = deviceId)
            val res = client.loginByMobileCode(deviceId, mobile, smsCode)
            val nextState = container.protocolStateStore.applyLoginCredentials(
                rawState = container.protocolStateStore.load(),
                token = res.token,
                refreshToken = res.refreshToken,
                expireAt = res.expireAt,
                refreshExpireAt = res.refreshExpireAt,
                deviceId = deviceId,
                configManualRefreshToken = cfg.protocolManualRefreshToken,
                source = "android_login",
                nowIso = OffsetDateTime.now().toString()
            )
            container.protocolStateStore.save(nextState)
            _state.update { it.copy(protocolStatusSnapshot = null, sessionProbe = null) }
            configMutex.withLock {
                container.configStore.update {
                    it.copy(
                        vehicleNoticePushSince = 0L,
                        localNoticeProfile = java.util.UUID.randomUUID().toString(),
                        protocolManualDeviceId = it.protocolManualDeviceId.ifBlank { deviceId },
                        protocolManualToken = ""
                    )
                }
            }
            val msg = "协议登录成功（${SecretMasker.maskMobile(mobile)}，30 天 RefreshToken 已加密保存；同账号官方 App 将退出登录）"
            setBanner(msg)
            refreshAll()
            msg
        }
    }

    fun importProtocolJson(rawJson: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                configMutex.withLock {
                    val outcome = container.accountSessionController.importProtocolJson(rawJson)
                    syncAllAlarms(outcome.updatedConfig, outcome.updatedState)
                    setBanner("导入成功（已加密保存）：${outcome.updatedLabels.joinToString("、")}")
                }
            }.onFailure { err ->
                setBanner("导入失败：${SecretMasker.redact(err.message ?: err.toString())}")
            }
            refreshAll()
        }
    }

    fun exportMigrationJson(): Result<String> {
        return runCatching { container.accountSessionController.exportMigrationJson() }
    }

    fun clearProtocolSecrets() {
        viewModelScope.launch(Dispatchers.IO) {
            configMutex.withLock {
                val updated = container.configStore.update {
                    it.copy(
                        protocolNativeAppKey = "",
                        protocolNativeAppSecret = "",
                        protocolNativeAppCode = "",
                        protocolLoginAppCode = "",
                        vehicleNoticePushSince = 0L,
                        protocolManualRefreshToken = "",
                        protocolManualDeviceId = "",
                        protocolManualToken = "",
                        gricSecret = "",
                        lynkcoAppsecret = "",
                        gricExtractGithubPat = ""
                    )
                }
                container.protocolStateStore.clearAll()
                container.vehicleCacheStore.clearAll()
                container.noticeHistory.clear(ConnectionMode.STANDALONE_LOCAL)
                syncAllAlarms(updated, ProtocolRuntimeState())
            }
            _state.update {
                it.copy(
                    protocolStatusSnapshot = null,
                    sessionProbe = null,
                    lastCouponScan = null
                )
            }
            setBanner("已彻底清除全部协议签名密钥、GRIC 密钥与账号凭据（Shizuku 配置与通知配置不受影响）")
            refreshAll()
        }
    }

    fun probeLynkcoSession() {
        if (_state.value.protocolBusy || _state.value.isRunning) return
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(protocolBusy = true, statusBanner = "正在检测领克账号登录态...") }
            try {
                val res = container.accountSessionController.probeLynkcoSession()
                _state.update { it.copy(sessionProbe = res) }
                val prefix = when (res.state) {
                    ProbeSessionState.VALID -> "✓ "
                    ProbeSessionState.LOGGED_OUT -> "○ "
                    ProbeSessionState.AUTH_INVALID -> "✗ "
                    ProbeSessionState.CHECK_FAILED -> "⚠ "
                }
                setBanner("$prefix${res.message}")
            } catch (e: Throwable) {
                setBanner("登录态检测异常：${SecretMasker.redact(e.message ?: e.toString())}")
            } finally {
                _state.update { it.copy(protocolBusy = false) }
                refreshAll()
            }
        }
    }

    fun logoutLynkco() {
        if (_state.value.protocolBusy || _state.value.isRunning) return
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(protocolBusy = true) }
            try {
                container.accountSessionController.logoutLynkco()
                container.noticeHistory.clear(ConnectionMode.STANDALONE_LOCAL)
                val cfg = container.configStore.load()
                val st = container.protocolStateStore.load()
                syncAllAlarms(cfg, st)
                _state.update {
                    it.copy(
                        protocolStatusSnapshot = null,
                        sessionProbe = SessionProbeResult(
                            state = ProbeSessionState.LOGGED_OUT,
                            message = "已手动登出领克账号",
                            checkedAtIso = OffsetDateTime.now().toString()
                        ),
                        lastCouponScan = null
                    )
                }
                setBanner("已手动登出领克账号并清空本地车辆与车控缓存（运行历史与推送设置保留）")
            } catch (e: Throwable) {
                setBanner("登出异常：${SecretMasker.redact(e.message ?: e.toString())}")
            } finally {
                _state.update { it.copy(protocolBusy = false) }
                refreshAll()
            }
        }
    }

    fun checkAftersaleCoupons(retryIneligible: Boolean = false) {
        if (_state.value.couponBusy || _state.value.isRunning) return
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                runCloudCoupons(claim = false)
                return@launch
            }
            _state.update { it.copy(couponBusy = true, statusBanner = "正在只读体检售后服务免费券...") }
            try {
                val res = container.couponController.checkAftersaleCoupons(retryIneligible = retryIneligible)
                _state.update { it.copy(lastCouponScan = res) }
                val banner = when {
                    res.authError -> "体检中止（登录态失效）：${res.errorMessage}"
                    res.errorKind == "logged_out" -> res.errorMessage
                    !res.ok && res.errorMessage.isNotBlank() -> "体检异常：${res.errorMessage}"
                    res.counts.claimableFree > 0 -> "体检完成：在架 ${res.counts.total} 张，发现 ${res.counts.claimableFree} 张免费可领券"
                    else -> "体检完成：在架 ${res.counts.total} 张，暂无新的免费可领券"
                }
                setBanner(banner)
            } catch (e: Throwable) {
                setBanner("售后券体检失败：${SecretMasker.redact(e.message ?: e.toString())}")
            } finally {
                _state.update { it.copy(couponBusy = false) }
                refreshAll()
            }
        }
    }

    fun claimAftersaleCoupons(retryIneligible: Boolean = false) {
        if (_state.value.couponBusy || _state.value.isRunning) return
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                runCloudCoupons(claim = true)
                return@launch
            }
            _state.update { it.copy(couponBusy = true, statusBanner = "正在扫描并领取免费售后服务券...") }
            try {
                val res = container.couponController.claimAftersaleCoupons(
                    scheduled = false,
                    retryIneligible = retryIneligible
                )
                _state.update { it.copy(lastCouponScan = res) }
                val freshCfg = container.configStore.load()
                val st = container.protocolStateStore.load()
                syncAllAlarms(freshCfg, st)
                val banner = when (res.status) {
                    "claimed" -> "成功领取 ${res.claimed.size} 张免费售后服务券"
                    "no_new" -> "扫描完成：在架 ${res.counts.total} 张，暂无新的免费可领券"
                    "risk_stopped" -> "已触发风控/验证码立即中止：${res.errorMessage}"
                    "auth_invalid" -> "登录态失效：${res.errorMessage}"
                    "logged_out" -> res.errorMessage
                    else -> res.errorMessage.ifBlank { "扫描完成：${res.status}" }
                }
                setBanner(banner)
            } catch (e: Throwable) {
                setBanner("售后券领取失败：${SecretMasker.redact(e.message ?: e.toString())}")
            } finally {
                _state.update { it.copy(couponBusy = false) }
                refreshAll()
            }
        }
    }

    internal val noticeState = container.vehicleNotices.state
    private val lastHomeNoticeCheck = AtomicLong(0L)

    internal fun refreshHomeNotices() {
        val ui = _state.value
        if (!ui.configLoaded || ui.noticeRequirement().isNotBlank() || noticeState.value.running) return
        val last = lastHomeNoticeCheck.get()
        val now = System.currentTimeMillis()
        if (now - maxOf(last, noticeState.value.lastSuccess) in 0L until 30_000L) return
        if (lastHomeNoticeCheck.compareAndSet(last, now)) refreshNotices()
    }

    internal fun markNoticesRead(cfg: AppConfig, displayed: NoticeHistory) {
        viewModelScope.launch(Dispatchers.IO) { container.vehicleNotices.markRead(cfg, displayed) }
    }

    internal fun refreshNotices() {
        if (noticeState.value.loading) return
        viewModelScope.launch(Dispatchers.IO) {
            container.vehicleNotices.refresh(background = false)
            when (val access = noticeState.value.accessError) {
                is CloudApiResult.SessionRevoked -> onCloudSessionRevoked(access.message)
                is CloudApiResult.VaultLocked -> onCloudVaultLocked(access.message)
                else -> Unit
            }
        }
    }

    internal fun setVehicleNoticePush(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                configMutex.withLock {
                    val since = if (enabled) System.currentTimeMillis() else 0L
                    if (enabled) container.vehicleNotices.prepareSubscription(container.configStore.load(), since)
                    val updated = container.configStore.update { it.copy(vehicleNoticePushSince = since) }
                    _state.update { it.copy(config = updated) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                setBanner("原车消息推送设置保存失败，请重试。")
            }
        }
    }

    internal fun syncVehicleNoticeService(cfg: AppConfig) {
        val context = container.appContext
        val intent = Intent(context, VehicleNoticeService::class.java)
        val enabled = cfg.vehicleNoticePushSince > 0L && cfg.noticeSetupError().isBlank()
        runCatching { VehicleNoticeJob.sync(context, enabled) }
            .onFailure { if (enabled) setBanner("系统未允许定时补查，请保留后台同步通知。") }
        if (!enabled) {
            context.stopService(intent)
        } else if (!noticeState.value.running) {
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { container.vehicleNotices.setRunning(false, "系统未允许启动后台同步，请重试。") }
        }
    }

    fun refreshControlSection(page: Int) {
        if (_state.value.controlInfoRefreshing) return
        if (page <= 1) {
            if (page == 1 && !_state.value.bookingChargeSaving && !_state.value.healthChargeBusy) {
                _state.update { it.copy(bookingChargeMessage = "", bookingNeedsReview = false, healthChargeMessage = "") }
            }
            refreshVehicleSnapshot(forceRefresh = true, fastOnly = page == 0, refreshCapabilities = page == 0)
            return
        }
        _state.update { it.copy(controlInfoRefreshing = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val cfg = container.configStore.load()
                if (page == 2 && cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                    syncCloudAccountSummaryQuietly(cfg)
                }
                container.remoteControlController.loadState()
                _state.update { it.copy(canScheduleExactAlarms = container.departureAlarmScheduler.canScheduleExactAlarms()) }
                setBanner(if (page == 2) "已重新读取出行计划" else "已重新读取车控记录")
            } finally {
                _state.update { it.copy(controlInfoRefreshing = false) }
            }
        }
    }

    fun refreshVehicleSnapshot(
        forceRefresh: Boolean = true,
        fastOnly: Boolean = true,
        bypassBurstLimit: Boolean = false,
        refreshCapabilities: Boolean = false
    ) {
        if (container.vehicleController.uiState.value.isLoading) return
        if (!bypassBurstLimit) {
            val decision = manualRefreshBurstLimiter.checkAndHit()
            if (!decision.allowed) {
                setBanner("连续刷新次数已达 3 次，请在 ${decision.retryAfterSec} 秒后再试")
                return
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                refreshCloudVehicleSnapshotInternal(
                    forceRefresh = forceRefresh,
                    mode = if (fastOnly) "fast" else "full",
                    showToast = true
                )
                return@launch
            }
            if (fastOnly) {
                setBanner("正在极速同步实时车况...")
                val snap = container.vehicleController.refreshFastStatus(refreshCapabilities = refreshCapabilities)
                val msg = if (snap.ok) {
                    "实时车况已极速同步"
                } else {
                    "刷新车况失败：${snap.errorMessage}"
                }
                setBanner(msg)
                refreshAll()
                return@launch
            }
            setBanner("正在刷新车辆档案与实时车况...")
            val snap = container.vehicleController.refreshSnapshot(forceRefresh = forceRefresh)
            val msg = when {
                !snap.ok -> "刷新车况失败：${snap.errorMessage}"
                snap.gricStatus == "ok" -> "实时车况与 40+ 扩展参数已刷新"
                snap.gricStatus == "not_configured" -> "Layer 1 车辆档案已刷新（配置 GRIC 密钥后可解锁实时车况）"
                else -> "Layer 1 车辆档案已刷新，GRIC 部分受限：${snap.gricMessage}"
            }
            setBanner(msg)
            refreshAll()
        }
    }

    fun loadTripsPage(page: Int = 1, pageSize: Int = 20) {
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                val repo = container.getCloudBackendRepository(cfg) ?: run {
                    setBanner("未配置云端联动地址，请先扫码绑定")
                    return@launch
                }
                container.vehicleController.setExternalLoading(tripsLoading = true)
                when (val res = repo.fetchTrips(page, pageSize)) {
                    is BackendResult.Fresh -> {
                        parseCloudTripsPayload(res.data)
                            .onSuccess { (trips, total) ->
                                container.vehicleController.applyExternalTrips(page, total, trips)
                            }
                            .onFailure { err ->
                                val msg = err.message ?: "云端行程查询失败"
                                container.vehicleController.applyExternalTrips(page, null, emptyList(), msg)
                                setBanner(msg)
                            }
                    }
                    is BackendResult.CachedOffline -> {
                        parseCloudTripsPayload(res.data)
                            .onSuccess { (trips, total) ->
                                container.vehicleController.applyExternalTrips(page, total, trips)
                            }
                            .onFailure { err ->
                                val msg = err.message ?: "云端行程查询失败"
                                container.vehicleController.applyExternalTrips(page, null, emptyList(), msg)
                                setBanner(msg)
                            }
                    }
                    is BackendResult.SessionRevoked -> {
                        container.vehicleController.applyExternalTrips(page, null, emptyList(), res.message)
                        onCloudSessionRevoked(res.message)
                    }
                    is BackendResult.VaultLocked -> {
                        container.vehicleController.applyExternalTrips(page, null, emptyList(), res.message)
                        onCloudVaultLocked(res.message)
                    }
                    is BackendResult.Error -> {
                        container.vehicleController.applyExternalTrips(page, null, emptyList(), res.message)
                        setBanner(res.message)
                    }
                }
                return@launch
            }
            val res = container.vehicleController.loadTripsPage(page, pageSize)
            if (!res.ok && res.message.isNotBlank()) {
                setBanner(res.message)
            }
        }
    }

    fun loadTrackPoints(trip: DrivingTripItem) {
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                if (trip.tripId.isBlank() && trip.trackPoints.isNotEmpty()) {
                    container.vehicleController.applyExternalTrackPoints("", trip.trackPoints)
                    return@launch
                }
                val repo = container.getCloudBackendRepository(cfg) ?: run {
                    setBanner("未配置云端联动地址")
                    return@launch
                }
                container.vehicleController.setExternalLoading(trackPointsLoading = true, selectedTripId = trip.tripId)
                when (val res = repo.fetchTrackpoints(trip.tripId, trip.tripReportTime)) {
                    is BackendResult.Fresh -> {
                        parseCloudTrackpointsPayload(res.data, fallbackPoints = trip.trackPoints)
                            .onSuccess { pts ->
                                container.vehicleController.applyExternalTrackPoints(trip.tripId, pts)
                            }
                            .onFailure { err ->
                                val msg = err.message ?: "云端行程轨迹查询失败"
                                container.vehicleController.applyExternalTrackPoints(trip.tripId, emptyList(), msg)
                                setBanner(msg)
                            }
                    }
                    is BackendResult.CachedOffline -> {
                        parseCloudTrackpointsPayload(res.data, fallbackPoints = trip.trackPoints)
                            .onSuccess { pts ->
                                container.vehicleController.applyExternalTrackPoints(trip.tripId, pts)
                            }
                            .onFailure { err ->
                                val msg = err.message ?: "云端行程轨迹查询失败"
                                container.vehicleController.applyExternalTrackPoints(trip.tripId, emptyList(), msg)
                                setBanner(msg)
                            }
                    }
                    is BackendResult.SessionRevoked -> {
                        container.vehicleController.applyExternalTrackPoints(trip.tripId, emptyList(), res.message)
                        onCloudSessionRevoked(res.message)
                    }
                    is BackendResult.VaultLocked -> {
                        container.vehicleController.applyExternalTrackPoints(trip.tripId, emptyList(), res.message)
                        onCloudVaultLocked(res.message)
                    }
                    is BackendResult.Error -> {
                        container.vehicleController.applyExternalTrackPoints(trip.tripId, emptyList(), res.message)
                        setBanner(res.message)
                    }
                }
                return@launch
            }
            val res = container.vehicleController.loadTrackPoints(trip)
            if (!res.ok && res.message.isNotBlank()) {
                setBanner(res.message)
            }
        }
    }

    fun loadChargeRecordsPage(page: Int = 1, pageSize: Int = 20) {
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                val repo = container.getCloudBackendRepository(cfg) ?: run {
                    setBanner("未配置云端联动地址")
                    return@launch
                }
                container.vehicleController.setExternalLoading(chargeRecordsLoading = true)
                when (val res = repo.fetchChargingRecords(page, pageSize)) {
                    is BackendResult.Fresh -> {
                        parseCloudChargingPayload(res.data)
                            .onSuccess { (records, total) ->
                                container.vehicleController.applyExternalChargeRecords(page, total, records)
                            }
                            .onFailure { err ->
                                val msg = err.message ?: "云端充电记录查询失败"
                                container.vehicleController.applyExternalChargeRecords(page, null, emptyList(), msg)
                                setBanner(msg)
                            }
                    }
                    is BackendResult.CachedOffline -> {
                        parseCloudChargingPayload(res.data)
                            .onSuccess { (records, total) ->
                                container.vehicleController.applyExternalChargeRecords(page, total, records)
                            }
                            .onFailure { err ->
                                val msg = err.message ?: "云端充电记录查询失败"
                                container.vehicleController.applyExternalChargeRecords(page, null, emptyList(), msg)
                                setBanner(msg)
                            }
                    }
                    is BackendResult.SessionRevoked -> {
                        container.vehicleController.applyExternalChargeRecords(page, null, emptyList(), res.message)
                        onCloudSessionRevoked(res.message)
                    }
                    is BackendResult.VaultLocked -> {
                        container.vehicleController.applyExternalChargeRecords(page, null, emptyList(), res.message)
                        onCloudVaultLocked(res.message)
                    }
                    is BackendResult.Error -> {
                        container.vehicleController.applyExternalChargeRecords(page, null, emptyList(), res.message)
                        setBanner(res.message)
                    }
                }
                return@launch
            }
            val res = container.vehicleController.loadChargeRecordsPage(page, pageSize)
            if (!res.ok && res.message.isNotBlank()) {
                setBanner(res.message)
            }
        }
    }

    fun startRemoteDisclaimerCountdown() {
        val cfg = container.configStore.load()
        if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
            if (container.remoteControlController.uiState.value.disclaimerAccepted) {
                return
            }
            container.remoteControlController.startExternalDisclaimerCountdown(
                scope = viewModelScope,
                waitSec = CLOUD_REMOTE_DISCLAIMER_WAIT_SEC,
                alreadyAccepted = false
            )
            viewModelScope.launch(Dispatchers.IO) {
                val repo = container.getCloudBackendRepository(cfg) ?: return@launch
                when (val res = repo.startRemoteDisclaimer()) {
                    is BackendResult.Fresh -> {
                        val already = (res.data["already_accepted"] as? JsonPrimitive)?.booleanOrNull == true
                        val rem = (res.data["remaining_sec"] as? JsonPrimitive)?.intOrNull
                            ?: CLOUD_REMOTE_DISCLAIMER_WAIT_SEC
                        val ver = (res.data["version"] as? JsonPrimitive)?.contentOrNull
                            ?.takeIf { it.isNotBlank() }
                            ?: REMOTE_CONTROL_DISCLAIMER_VERSION
                        _state.update { it.copy(cloudDisclaimerVersion = ver) }
                        container.remoteControlController.startExternalDisclaimerCountdown(
                            scope = viewModelScope,
                            waitSec = rem,
                            alreadyAccepted = already
                        )
                    }
                    is BackendResult.SessionRevoked -> onCloudSessionRevoked(res.message)
                    is BackendResult.VaultLocked -> onCloudVaultLocked(res.message)
                    is BackendResult.Error -> setBanner(res.message)
                    is BackendResult.CachedOffline -> Unit
                }
            }
            return
        }
        container.remoteControlController.startDisclaimerCountdown(viewModelScope)
    }

    fun acceptRemoteDisclaimer(): Boolean {
        val cfg = container.configStore.load()
        if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
            val rcCur = container.remoteControlController.uiState.value
            if (!rcCur.disclaimerCanAccept && rcCur.disclaimerCountdownRemainingSec > 0) {
                setBanner("请完整阅读全部风险条款（剩余 ${rcCur.disclaimerCountdownRemainingSec} 秒）")
                return false
            }
            viewModelScope.launch(Dispatchers.IO) {
                val repo = container.getCloudBackendRepository(cfg) ?: run {
                    setBanner("未配置云端联动地址")
                    return@launch
                }
                val ver = _state.value.cloudDisclaimerVersion.ifBlank { REMOTE_CONTROL_DISCLAIMER_VERSION }
                when (val res = repo.acceptRemoteDisclaimer(version = ver, accepted = true)) {
                    is BackendResult.Fresh -> {
                        if ((res.data["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
                            val errMsg = (res.data["message"] as? JsonPrimitive)?.contentOrNull
                                ?: "云端免责声明确认未通过"
                            setBanner(errMsg)
                            return@launch
                        }
                        configMutex.withLock {
                            container.configStore.update {
                                it.copy(
                                    remoteControlEnabledByUser = true,
                                    featureRemoteControlEnabled = true
                                )
                            }
                        }
                        container.remoteControlController.applyExternalDisclaimerState(
                            accepted = true,
                            enabledByUser = true
                        )
                        setBanner("已完成 50 秒云端车控免责确认并开启远程车控")
                        refreshAll()
                    }
                    is BackendResult.SessionRevoked -> onCloudSessionRevoked(res.message)
                    is BackendResult.VaultLocked -> onCloudVaultLocked(res.message)
                    is BackendResult.Error -> setBanner(res.message)
                    is BackendResult.CachedOffline -> Unit
                }
            }
            return true
        }
        val ok = container.remoteControlController.acceptDisclaimer()
        if (ok) {
            viewModelScope.launch(Dispatchers.IO) {
                configMutex.withLock {
                    container.configStore.update { it.copy(featureRemoteControlEnabled = true) }
                }
                setBanner("已确认远程车控免责条款并启用车控功能")
                refreshAll()
            }
        }
        return ok
    }

    fun setRemoteControlEnabled(enabled: Boolean) {
        val cfg = container.configStore.load()
        if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
            viewModelScope.launch(Dispatchers.IO) {
                configMutex.withLock {
                    container.configStore.update {
                        applyRemoteControlSafetySwitchToConfig(it, enabled)
                    }
                }
                container.remoteControlController.applyExternalDisclaimerState(
                    accepted = container.remoteControlController.uiState.value.disclaimerAccepted,
                    enabledByUser = enabled
                )
                container.getCloudBackendRepository(container.configStore.load())?.client?.updateCloudSettings(
                    CloudSettingsUpdate(remoteControlEnabledByUser = enabled)
                )
                setBanner(if (enabled) "已开启云端远程车控开关" else "已暂停云端远程车控（底栏入口保留）")
                refreshAll()
            }
            return
        }
        container.remoteControlController.setEnabledByUser(enabled)
        refreshAll()
    }

    fun executeRemoteControl(
        action: String,
        params: Map<String, Any?> = emptyMap(),
        pinCode: String = "",
        confirmedEngineVin: String = "",
        onAccepted: (() -> Unit)? = null
    ) {
        if (pinCode.isNotBlank()) {
            SecretMasker.register(pinCode.trim())
        }
        if (action in setOf("lock_doors", "unlock_doors", "find_car_flash", "find_car_horn_flash")) {
            _state.update { it.copy(carFlashSeq = it.carFlashSeq + 1) }
        }
        val healthTarget = healthChargeTarget(action)
        if (healthTarget != null && _state.value.healthChargeBusy) return
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (isEngineControl(action) && (confirmedEngineVin.isBlank() || cfg.connectionMode == ConnectionMode.CLOUD_LINKED)) {
                setBanner("请在本机直连模式下对当前车辆重新确认")
                return@launch
            }
            if (healthTarget != null && cfg.connectionMode != ConnectionMode.CLOUD_LINKED) {
                if (!healthChargeMutex.tryLock()) return@launch
                try {
                    executeHealthCharge(action, params, healthTarget)
                } finally {
                    healthChargeMutex.unlock()
                }
                return@launch
            }
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                val repo = container.getCloudBackendRepository(cfg) ?: run {
                    setBanner("未配置云端联动地址，请先扫码绑定")
                    return@launch
                }
                container.remoteControlController.setExternalFlags(isExecuting = true)
                val jsonParams = params.mapNotNull { (k, v) ->
                    val el = anyToJsonElement(v) ?: return@mapNotNull null
                    k to el
                }.toMap()
                val prevUpdatedAt = container.vehicleController.uiState.value.snapshot?.gricVehicleStatus?.updatedAt
                when (val res = repo.executeRemoteControl(action, jsonParams, confirmAck = true, pinCode = pinCode.trim())) {
                    is BackendResult.Fresh -> {
                        val mapped = parseCloudRemoteControlResult(action, res.data)
                        val cdObj = res.data["cooldown"] as? JsonObject
                        val dailyUsed = (cdObj?.get("daily_used") as? JsonPrimitive)?.intOrNull
                        val dailyLimit = (cdObj?.get("daily_limit") as? JsonPrimitive)?.intOrNull
                        container.remoteControlController.applyExternalControlResult(
                            result = mapped,
                            recordAudit = true,
                            dailyUsed = dailyUsed,
                            dailyLimit = dailyLimit
                        )
                        if (mapped.ok) {
                            onAccepted?.let { withContext(Dispatchers.Main.immediate) { it() } }
                            // Apply the cached overlay while waiting for the refreshed snapshot.
                            container.vehicleController.uiState.value.snapshot?.let { curSnap ->
                                container.vehicleController.applyExternalSnapshot(repo.client.applyOptimisticOverlay(curSnap))
                            }
                            val snapObj = (res.data["refreshed_snapshot"] as? JsonObject)
                                ?: (res.data["snapshot"] as? JsonObject)
                            if (snapObj != null) {
                                val parsedSnap = repo.client.parseVehicleSnapshot(snapObj)
                                val nextUpdatedAt = parsedSnap.gricVehicleStatus?.updatedAt
                                if (!nextUpdatedAt.isNullOrBlank() && nextUpdatedAt != prevUpdatedAt) {
                                    container.vehicleController.applyExternalSnapshot(parsedSnap)
                                } else {
                                    container.vehicleController.applyExternalSnapshot(repo.client.applyOptimisticOverlay(parsedSnap))
                                    viewModelScope.launch(Dispatchers.IO) {
                                        delay(1_500L)
                                        refreshCloudVehicleSnapshotInternal(forceRefresh = true, mode = "fast", showToast = false)
                                    }
                                }
                            } else {
                                viewModelScope.launch(Dispatchers.IO) {
                                    refreshCloudVehicleSnapshotInternal(forceRefresh = true, mode = "fast", showToast = false)
                                    val afterFirst = container.vehicleController.uiState.value.snapshot?.gricVehicleStatus?.updatedAt
                                    if (afterFirst == prevUpdatedAt) {
                                        container.vehicleController.uiState.value.snapshot?.let { cur ->
                                            container.vehicleController.applyExternalSnapshot(repo.client.applyOptimisticOverlay(cur))
                                        }
                                        delay(1_500L)
                                        refreshCloudVehicleSnapshotInternal(forceRefresh = true, mode = "fast", showToast = false)
                                    }
                                }
                            }
                        }
                        setBanner(mapped.message.ifBlank { if (mapped.ok) "云端车控指令已发送" else "云端车控执行失败" })
                    }
                    is BackendResult.SessionRevoked -> {
                        container.remoteControlController.setExternalFlags(isExecuting = false)
                        onCloudSessionRevoked(res.message)
                    }
                    is BackendResult.VaultLocked -> {
                        container.remoteControlController.setExternalFlags(isExecuting = false)
                        onCloudVaultLocked(res.message)
                    }
                    is BackendResult.Error -> {
                        val failed = RemoteControlResult(
                            ok = false,
                            action = action,
                            actionLabel = RemoteControlEngine.REMOTE_CONTROL_ACTIONS[action]?.label ?: action,
                            commandStatus = "failed",
                            message = SecretMasker.redact(res.message),
                            executedAtIso = OffsetDateTime.now().toString()
                        )
                        container.remoteControlController.applyExternalControlResult(failed, recordAudit = false)
                        setBanner(failed.message)
                    }
                    is BackendResult.CachedOffline -> {
                        container.remoteControlController.setExternalFlags(isExecuting = false)
                    }
                }
                return@launch
            }
            val prevUpdatedAt = container.vehicleController.uiState.value.snapshot?.gricVehicleStatus?.updatedAt
            val res = container.remoteControlController.executeAction(action, params, pinCode, confirmedEngineVin)
            setBanner(res.message.ifBlank { if (res.ok) "指令已发送" else "指令失败" })
            if (res.ok) {
                onAccepted?.let { withContext(Dispatchers.Main.immediate) { it() } }
                container.vehicleController.applyOptimisticActionOverlay(action, params)
                viewModelScope.launch(Dispatchers.IO) {
                    val fastSnap = container.vehicleController.refreshFastStatus()
                    if (fastSnap.gricVehicleStatus?.updatedAt == prevUpdatedAt) {
                        container.vehicleController.applyOptimisticActionOverlay(action, params)
                        delay(1_500L)
                        container.vehicleController.refreshFastStatus()
                    }
                }
            }
        }
    }

    private suspend fun executeHealthCharge(action: String, params: Map<String, Any?>, target: Boolean) {
        _state.update { it.copy(healthChargeBusy = true, healthChargeMessage = "正在下发健康充电指令…") }
        fun receipt(text: String) {
            _state.update { it.copy(healthChargeMessage = text) }
            setBanner(text)
        }
        try {
            val control = container.remoteControlController
            var result = control.executeAction(action, params)
            if (!result.ok) {
                receipt(result.message.ifBlank { "原车拒绝了健康充电指令" })
                return
            }
            // Do not apply the generic optimistic overlay. We need a fresh, independent observation.
            _state.update { it.copy(healthChargeMessage = "指令已受理，正在核对原车开关…") }
            var latest: VehicleChargingStatus? = null
            for (attempt in 0..2) {
                if (attempt > 0) {
                    delay(attempt * 1_500L)
                    // Query the same receipt, never reissue an accepted command.
                    if (result.commandStatus == "processing" && result.sessionId.isNotBlank()) {
                        if (control.uiState.value.pendingSessionId != result.sessionId) {
                        _state.update { it.copy(healthChargeMessage = "") }
                        return
                    }
                        result = control.pollPendingStatus(result.sessionId)
                        if (!result.ok) {
                            receipt(result.message.ifBlank { "健康充电指令未完成" })
                            return
                        }
                    }
                }
                if (latest?.healthChargingActive != target) {
                    val snap = container.vehicleController.refreshFastStatus(ChargeReadMode.HEALTH)
                    if (snap.ok) {
                        val vin = snap.gricVehicleDetail?.vin.orEmpty()
                        if (result.vin.isNotBlank() && !vin.equals(result.vin, true)) {
                            _state.update { it.copy(healthChargeMessage = "") }
                            return
                        }
                        latest = snap.gricVehicleStatus?.charging
                    }
                }
                if (latest?.healthChargingActive == target && result.commandStatus != "processing") break
            }
            receipt(healthChargeReceipt(target, latest, result.commandStatus))
            if (result.commandStatus == "processing" && result.sessionId.isNotBlank()) {
                val accepted = result
                viewModelScope.launch(Dispatchers.IO) {
                    try {
                        val final = control.followHealthReceipt(accepted) ?: return@launch
                        val snap = if (final.ok) container.vehicleController.refreshFastStatus(ChargeReadMode.HEALTH) else null
                        if (control.uiState.value.lastResult != final) return@launch
                        val car = container.vehicleController.uiState.value.snapshot?.gricVehicleDetail
                        if (!final.vin.equals(car?.vin, true)) return@launch
                        val charging = snap?.takeIf { it.ok && final.vin.equals(it.gricVehicleDetail?.vin, true) }
                            ?.gricVehicleStatus?.charging
                        val text = if (final.ok) healthChargeReceipt(target, charging, final.commandStatus)
                            else final.message.ifBlank { "健康充电指令未确认" }
                        _state.update { it.copy(healthChargeMessage = text) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        control.finishHealthWait(accepted.sessionId)
                        if (control.uiState.value.lastResult?.sessionId == accepted.sessionId) {
                            _state.update { it.copy(healthChargeMessage = "未读到最新车况，请稍后刷新核对") }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            receipt("健康充电未确认，" + SecretMasker.redact(e.message.orEmpty()).take(120))
        } finally {
            _state.update { it.copy(healthChargeBusy = false) }
        }
    }

    fun queryValleyCharge() {
        if (_state.value.valleyChargeLoading) return
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(valleyChargeLoading = true) }
            try {
                val cfg = container.configStore.load()
                val pos = container.vehicleController.uiState.value.snapshot?.gricVehicleStatus?.position
                val month = LynkCoClock.today().monthValue
                if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                    val repo = container.getCloudBackendRepository(cfg) ?: run {
                        setBanner("未配置云端联动地址，请先扫码绑定")
                        return@launch
                    }
                    val coordType = if (pos?.marsCoordinates == false) 0 else 1
                    when (val res = repo.queryValleyCharge(pos?.latitude, pos?.longitude, month, coordType)) {
                        is BackendResult.Fresh -> {
                            val d = res.data
                            val result = ValleyChargeResult(
                                ok = (d["ok"] as? JsonPrimitive)?.booleanOrNull == true,
                                message = (d["message"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                                province = (d["province"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                                city = (d["city"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                                adcode = (d["adcode"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                                month = (d["month"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                                optimalTime = (d["optimal_time"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                                startTime = (d["start_time"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                                endTime = (d["end_time"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            )
                            _state.update { it.copy(valleyChargeResult = result) }
                            setBanner(result.message.ifBlank { if (result.ok) "已获取波谷充电时段" else "未获取到波谷时段" })
                        }
                        is BackendResult.SessionRevoked -> onCloudSessionRevoked(res.message)
                        is BackendResult.VaultLocked -> onCloudVaultLocked(res.message)
                        is BackendResult.Error -> {
                            _state.update { it.copy(valleyChargeResult = ValleyChargeResult(ok = false, message = res.message)) }
                            setBanner(res.message)
                        }
                        is BackendResult.CachedOffline -> Unit
                    }
                } else {
                    val lat = pos?.latitude
                    val lng = pos?.longitude
                    if (lat == null || lng == null) {
                        val err = ValleyChargeResult(ok = false, message = "暂无车辆 GPS 定位，无法查询当地波谷时段，请先刷新车况")
                        _state.update { it.copy(valleyChargeResult = err) }
                        setBanner(err.message)
                        return@launch
                    }
                    val coordType = if (pos.marsCoordinates == false) 0 else 1
                    val result = container.remoteControlController.queryValleyCharge(
                        latitude = lat,
                        longitude = lng,
                        month = month,
                        coordType = coordType
                    )
                    _state.update { it.copy(valleyChargeResult = result) }
                    setBanner(result.message.ifBlank { if (result.ok) "已获取波谷充电时段" else "未获取到波谷时段" })
                }
            } finally {
                _state.update { it.copy(valleyChargeLoading = false) }
            }
        }
    }

    fun saveBookingCharge(bookingConfig: BookingChargeConfig) {
        if (_state.value.bookingChargeSaving) return
        _state.update { it.copy(bookingChargeSaving = true, bookingNeedsReview = false, bookingChargeMessage = "正在核对原车预约…") }
        fun receipt(message: String, needsReview: Boolean = false) {
            _state.update { it.copy(bookingChargeMessage = message, bookingNeedsReview = needsReview) }
            setBanner(message)
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val cfg = container.configStore.load()
                if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                    val repo = container.getCloudBackendRepository(cfg) ?: run {
                        receipt("未配置云端联动地址，请先扫码绑定")
                        return@launch
                    }
                    when (val res = repo.saveBookingCharge(bookingConfig, confirmAck = true)) {
                        is BackendResult.Fresh -> {
                            val ok = (res.data["ok"] as? JsonPrimitive)?.booleanOrNull == true
                            val msg = (res.data["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            val snapObj = (res.data["refreshed_snapshot"] as? JsonObject)
                                ?: (res.data["snapshot"] as? JsonObject)
                            if (snapObj != null) {
                                container.vehicleController.applyExternalSnapshot(repo.client.parseVehicleSnapshot(snapObj))
                            } else if (ok) {
                                refreshCloudVehicleSnapshotInternal(forceRefresh = true, mode = "fast", showToast = false)
                            }
                            receipt(if (ok) "云端已受理，请核对下方原车时段" else msg.ifBlank { "预约充电保存失败" })
                        }
                        is BackendResult.SessionRevoked -> {
                            receipt("登录已失效，未修改预约充电")
                            onCloudSessionRevoked(res.message)
                        }
                        is BackendResult.VaultLocked -> {
                            receipt("请先解锁云端保险库")
                            onCloudVaultLocked(res.message)
                        }
                        is BackendResult.Error -> receipt(SecretMasker.redact(res.message))
                        is BackendResult.CachedOffline -> receipt("当前离线，未修改预约充电")
                    }
                } else {
                    val result = container.remoteControlController.setBookingCharge(bookingConfig) { pending ->
                        _state.update { it.copy(bookingChargeMessage = pending, bookingNeedsReview = true) }
                    }
                    receipt(result.message.ifBlank { "预约充电未确认，请刷新核对" },
                        needsReview = result.commandStatus in setOf("submitted", "processing", "unconfirmed",
                            "busy", "timeout", "interrupted"))
                    if (result.ok || result.commandStatus == "unconfirmed") {
                        val mode = when {
                            result.protocolVersion != "v1" -> ChargeReadMode.DEFAULT
                            bookingConfig.repeat -> ChargeReadMode.DAILY_V1
                            else -> ChargeReadMode.ONCE_V1
                        }
                        container.vehicleController.refreshFastStatus(mode)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                receipt("预约充电保存失败，" + SecretMasker.redact(e.message.orEmpty()).take(120))
            } finally {
                _state.update { it.copy(bookingChargeSaving = false) }
            }
        }
    }

    fun pollRemoteControlStatus(sessionId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                val repo = container.getCloudBackendRepository(cfg) ?: return@launch
                container.remoteControlController.setExternalFlags(isPolling = true)
                when (val res = repo.pollRemoteControl(sessionId)) {
                    is BackendResult.Fresh -> {
                        val prevAction = container.remoteControlController.uiState.value.lastResult?.action.orEmpty()
                        val mapped = parseCloudRemoteControlResult(prevAction, res.data, fallbackSessionId = sessionId)
                        container.remoteControlController.applyExternalControlResult(mapped, recordAudit = false)
                        setBanner(mapped.message.ifBlank { "状态更新：${mapped.commandStatus}" })
                    }
                    is BackendResult.SessionRevoked -> {
                        container.remoteControlController.setExternalFlags(isPolling = false)
                        onCloudSessionRevoked(res.message)
                    }
                    is BackendResult.VaultLocked -> {
                        container.remoteControlController.setExternalFlags(isPolling = false)
                        onCloudVaultLocked(res.message)
                    }
                    is BackendResult.Error -> {
                        container.remoteControlController.setExternalFlags(isPolling = false)
                        setBanner(res.message)
                    }
                    is BackendResult.CachedOffline -> {
                        container.remoteControlController.setExternalFlags(isPolling = false)
                    }
                }
                return@launch
            }
            val res = container.remoteControlController.pollPendingStatus(sessionId)
            val target = healthChargeTarget(res.action)
            if (target != null) {
                val snap = if (res.ok) container.vehicleController.refreshFastStatus(ChargeReadMode.HEALTH) else null
                if (container.remoteControlController.uiState.value.lastResult?.sessionId != res.sessionId) return@launch
                val charging = snap?.takeIf { it.ok && res.vin.equals(it.gricVehicleDetail?.vin, true) }
                    ?.gricVehicleStatus?.charging
                val message = if (res.ok) healthChargeReceipt(target, charging, res.commandStatus)
                    else res.message.ifBlank { "健康充电指令未确认" }
                _state.update { it.copy(healthChargeMessage = message) }
                setBanner(message)
            } else {
                setBanner(res.message.ifBlank { "状态更新：${res.commandStatus}" })
            }
        }
    }

    fun saveDeparturePlan(plan: DeparturePlanConfig) {
        if (container.remoteControlController.uiState.value.let { it.isSavingPlan || it.isRunningPlan }) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                RemoteControlController.validateAndNormalizePlan(plan)
            } catch (e: IllegalArgumentException) {
                setBanner(e.message ?: "出行计划设置无效")
                return@launch
            }
            val cfg = container.configStore.load()
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                val repo = container.getCloudBackendRepository(cfg) ?: run {
                    setBanner("未配置云端联动地址")
                    return@launch
                }
                container.remoteControlController.setExternalFlags(isSavingPlan = true)
                when (val res = repo.saveDeparturePlan(plan, confirmAck = true)) {
                    is BackendResult.Fresh -> {
                        val parsed = parseCloudDepartureSavePayload(plan, res.data)
                        configMutex.withLock {
                            container.configStore.update { it.copy(departurePlan = parsed.updatedPlan) }
                        }
                        container.remoteControlController.setExternalFlags(isSavingPlan = false)
                        container.remoteControlController.applyExternalDisclaimerState(
                            accepted = container.remoteControlController.uiState.value.disclaimerAccepted,
                            enabledByUser = container.remoteControlController.uiState.value.enabledByUser,
                            departurePlan = parsed.updatedPlan
                        )
                        setBanner(parsed.message)
                    }
                    is BackendResult.SessionRevoked -> {
                        container.remoteControlController.setExternalFlags(isSavingPlan = false)
                        onCloudSessionRevoked(res.message)
                    }
                    is BackendResult.VaultLocked -> {
                        container.remoteControlController.setExternalFlags(isSavingPlan = false)
                        onCloudVaultLocked(res.message)
                    }
                    is BackendResult.Error -> {
                        container.remoteControlController.setExternalFlags(isSavingPlan = false)
                        setBanner(res.message)
                    }
                    is BackendResult.CachedOffline -> {
                        container.remoteControlController.setExternalFlags(isSavingPlan = false)
                    }
                }
                return@launch
            }
            try {
                val res = container.remoteControlController.saveDeparturePlan(plan)
                setBanner(res.message)
            } catch (e: Exception) {
                setBanner("出行计划保存失败 · " + SecretMasker.redact(e.message ?: "请稍后重试").take(140))
            } finally {
                refreshAll()
            }
        }
    }

    fun runDeparturePlanNow() {
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                val repo = container.getCloudBackendRepository(cfg) ?: run {
                    setBanner("未配置云端联动地址")
                    return@launch
                }
                container.remoteControlController.setExternalFlags(isRunningPlan = true)
                when (val res = repo.runDeparturePlanNow(confirmAck = true)) {
                    is BackendResult.Fresh -> {
                        container.remoteControlController.setExternalFlags(isRunningPlan = false)
                        val msg = (res.data["summary"] as? JsonPrimitive)?.contentOrNull
                            ?: (res.data["message"] as? JsonPrimitive)?.contentOrNull
                            ?: "云端预约出行舒适准备已触发"
                        setBanner(msg)
                    }
                    is BackendResult.SessionRevoked -> {
                        container.remoteControlController.setExternalFlags(isRunningPlan = false)
                        onCloudSessionRevoked(res.message)
                    }
                    is BackendResult.VaultLocked -> {
                        container.remoteControlController.setExternalFlags(isRunningPlan = false)
                        onCloudVaultLocked(res.message)
                    }
                    is BackendResult.Error -> {
                        container.remoteControlController.setExternalFlags(isRunningPlan = false)
                        setBanner(res.message)
                    }
                    is BackendResult.CachedOffline -> {
                        container.remoteControlController.setExternalFlags(isRunningPlan = false)
                    }
                }
                return@launch
            }
            val res = container.remoteControlController.runDeparturePlanActions(scheduled = false)
            setBanner(res.summary)
            refreshAll()
        }
    }

    fun queryProtocolStatusOnly() = readProtocolStatus(reconcile = false)

    fun verifyTodayTasks() = readProtocolStatus(reconcile = true)

    private fun readProtocolStatus(reconcile: Boolean) {
        if (_state.value.protocolBusy || _state.value.isRunning || _state.value.cloudBusy) return
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                val repo = container.getCloudBackendRepository(cfg) ?: run {
                    setBanner("未配置云端联动地址，请先扫码绑定")
                    return@launch
                }
                _state.update { it.copy(cloudBusy = true, statusBanner = "正在经云端零顶号查验签到与积分...") }
                try {
                    when (val res = repo.statusCheck()) {
                        is BackendResult.Fresh -> {
                            applyCloudCheckinPayload(res.data, cfg, isStatusOnly = true)
                        }
                        is BackendResult.SessionRevoked -> onCloudSessionRevoked(res.message)
                        is BackendResult.VaultLocked -> onCloudVaultLocked(res.message)
                        is BackendResult.Error -> setBanner(res.message)
                        is BackendResult.CachedOffline -> Unit
                    }
                } finally {
                    _state.update { it.copy(cloudBusy = false) }
                }
                return@launch
            }
            _state.update { it.copy(protocolBusy = true, protocolStatusSnapshot = null, statusBanner = "正在核对签到和积分…") }
            try {
                val engine = container.createProtocolEngine()
                val snap = if (reconcile && cfg.executionMode == ExecutionMode.PROTOCOL_API) engine.verifyTodayTasks()
                    else engine.queryStatusOnly()
                _state.update {
                    it.copy(
                        protocolStatusSnapshot = snap,
                        statusBanner = "${snap.signText} · Co 积分 ${snap.coPoints} · 能量体 ${snap.growthValue}"
                    )
                }
            } catch (e: Throwable) {
                setBanner("查验失败：${SecretMasker.redact(e.message ?: e.toString())}")
            } finally {
                _state.update { it.copy(protocolBusy = false) }
                refreshAll()
            }
        }
    }

    fun requestShizukuPermission() {
        runCatching { container.shizukuBridge.requestPermission() }
            .onFailure { setBanner("请求 Shizuku 授权失败: ${it.message}") }
    }

    fun probeShizukuCapabilities() {
        viewModelScope.launch(Dispatchers.IO) {
            setBanner("正在通过 Shizuku 探测安全设置与模拟点击能力...")
            val probe = container.shizukuBridge.probeCapabilities(LynkCoAccessibilityService.backend.isConnected)
            _state.update {
                it.copy(
                    capabilityProbe = probe,
                    shizukuRunning = probe.shizukuRunning,
                    shizukuGranted = probe.permissionGranted,
                    statusBanner = probe.detail
                )
            }
        }
    }

    private fun computeNextTriggerText(cfg: AppConfig): String = container.alarmScheduler.state.value.nextText(cfg)

    private fun updateLocalPrefFast(transform: (AppConfig) -> AppConfig) {
        _state.update { cur -> cur.copy(config = transform(cur.config)) }
        viewModelScope.launch(Dispatchers.IO) {
            configMutex.withLock {
                container.configStore.update(transform)
            }
        }
    }

    fun updateConfig(transform: (AppConfig) -> AppConfig) {
        _state.update { cur ->
            val next = transform(cur.config)
            cur.copy(config = next, nextTriggerText = computeNextTriggerText(next))
        }
        viewModelScope.launch(Dispatchers.IO) {
            configMutex.withLock {
                val updated = container.configStore.update(transform)
                val protoState = container.protocolStateStore.load()
                syncAllAlarms(updated, protoState)
                if (LegalConsentCoordinator.shouldArmBackgroundScheduling(updated)) {
                    AutomationForegroundService.syncKeepAlive(container.appContext, updated.keepAliveEnabled)
                } else {
                    AutomationForegroundService.syncKeepAlive(container.appContext, false)
                }
                val nextText = computeNextTriggerText(updated)
                _state.update { it.copy(config = updated, nextTriggerText = nextText) }
            }
        }
    }

    fun toggleKeepAlive(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            var startedOk = true
            var blockedByGuard = false
            configMutex.withLock {
                val updated = container.configStore.update { it.copy(keepAliveEnabled = enabled) }
                if (LegalConsentCoordinator.shouldArmBackgroundScheduling(updated)) {
                    startedOk = AutomationForegroundService.syncKeepAlive(container.appContext, updated.keepAliveEnabled)
                } else {
                    blockedByGuard = enabled
                    AutomationForegroundService.syncKeepAlive(container.appContext, false)
                }
            }
            delay(250L)
            val msg = when {
                !enabled -> "已关闭常驻通知栏保活（恢复平时零驻留、闹钟冷启动模式）"
                blockedByGuard -> "配置已保存，但当前模式或合规状态未满足后台保活条件，未启动常驻通知"
                startedOk -> "已开启常驻通知栏保活（静音低优先级通知，防止国产 ROM 清理后台）"
                else -> "配置已保存，但系统暂未允许启动常驻通知；请检查通知权限与忽略电池优化"
            }
            setBanner(msg)
            refreshAll()
        }
    }

    fun resetPinCircuitBreaker() {
        viewModelScope.launch(Dispatchers.IO) {
            container.unlockController.resetPinCircuitBreaker()
            setBanner("已解除 PIN 自动解锁熔断，下次锁屏时可正常单次尝试")
            refreshAll()
        }
    }

    fun testUnlockIn5Seconds() {
        viewModelScope.launch(Dispatchers.IO) {
            if (!container.shizukuBridge.isShizukuAliveAndAuthorized()) {
                setBanner("请先启动并授权 Shizuku 后再进行解锁实测")
                return@launch
            }
            setBanner("5 秒后将自动息屏并实测解锁，请勿触碰屏幕...")
            delay(5_000L)
            container.unlockController.resetPinCircuitBreaker()
            runCatching {
                container.deviceController.sleepScreen()
                delay(1_800L)
                val lockedState = container.deviceController.checkLockStatus()
                if (!lockedState.isLocked) {
                    error("设备息屏后未进入锁屏状态（可能锁屏延迟未生效或 ROM 限制按键），无法验证解锁")
                }
                val outcome = container.unlockController.unlockIfNeeded(container.configStore.load())
                if (!outcome.attempted) {
                    error("未触发实际解锁动作：${outcome.detail}")
                }
                setBanner("解锁实测成功：${outcome.detail}")
            }.onFailure { err ->
                setBanner("解锁实测未通过：${err.message}")
            }
            refreshAll()
        }
    }

    fun runWorkflowNow(forceRun: Boolean = false, signOnlyOverride: Boolean = false) =
        launchDailyTask(forceRun, signOnlyOverride, checkedDay = null)

    fun tryShareOnly(confirmedDate: String) {
        val state = _state.value
        val today = LynkCoClock.today()
        if (state.isRunning || state.protocolBusy || state.cloudBusy || state.couponBusy) {
            setBanner("已有任务正在运行，请稍后再试")
            return
        }
        if (confirmedDate != today.toString() || state.config.connectionMode != ConnectionMode.STANDALONE_LOCAL ||
            state.config.executionMode != ExecutionMode.PROTOCOL_API ||
            !state.protocolHasCredentials || state.protocolState.loggedOut || state.protocolState.authInvalid
        ) {
            setBanner("请确认今天的日期和单机直连登录状态")
            return
        }
        _state.update {
            it.copy(isRunning = true, liveStage = "测试分享", protocolStatusSnapshot = null, statusBanner = "正在核对今日分享…")
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val engine = container.createProtocolEngine()
                val record = engine.tryShareOnly(today)
                val summary = when {
                    record.isShareOnly && record.shareStatus.isNotBlank() -> record.shareLabel
                    else -> record.error.ifBlank { "本次未提交分享，请重新核对" }
                }
                _state.update { it.copy(lastRunResult = record, statusBanner = SecretMasker.redact(summary)) }
            } catch (err: Exception) {
                setBanner("分享测试未完成，${SecretMasker.redact(err.message ?: err.javaClass.simpleName)}")
            } finally {
                _state.update { it.copy(isRunning = false, liveStage = "") }
                refreshAll()
            }
        }
    }

    fun signOnlyAfterCheck() {
        val snap = _state.value.protocolStatusSnapshot
        if (snap?.daySignStatus != 0 || snap.checkedDate != LynkCoClock.today().toString()) {
            setBanner("请先核对今天的签到状态")
            return
        }
        launchDailyTask(forceRun = true, signOnlyOverride = true, checkedDay = snap.checkedDate)
    }

    private fun launchDailyTask(forceRun: Boolean, signOnlyOverride: Boolean, checkedDay: String?) {
        if (_state.value.isRunning || _state.value.protocolBusy || _state.value.cloudBusy) {
            setBanner("已有任务或协议操作正在运行，请等待完成")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (checkedDay != null && (checkedDay != LynkCoClock.today().toString() ||
                    cfg.connectionMode != ConnectionMode.STANDALONE_LOCAL ||
                    cfg.executionMode != ExecutionMode.PROTOCOL_API ||
                    _state.value.protocolStatusSnapshot?.daySignStatus != 0)
            ) {
                setBanner("日期或执行模式已变更，请重新核对签到状态")
                return@launch
            }
            if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                val repo = container.getCloudBackendRepository(cfg) ?: run {
                    setBanner("未配置云端联动地址，请先扫码绑定")
                    return@launch
                }
                _state.update { it.copy(isRunning = true, liveStage = "云端代理执行中", statusBanner = "正在请求云端执行每日签到与分享...") }
                try {
                    when (val res = repo.runDailyNow()) {
                        is BackendResult.Fresh -> {
                            applyCloudCheckinPayload(res.data, cfg, isStatusOnly = false)
                        }
                        is BackendResult.SessionRevoked -> onCloudSessionRevoked(res.message)
                        is BackendResult.VaultLocked -> onCloudVaultLocked(res.message)
                        is BackendResult.Error -> setBanner(res.message)
                        is BackendResult.CachedOffline -> Unit
                    }
                } finally {
                    _state.update { it.copy(isRunning = false, liveStage = "") }
                }
                return@launch
            }
            _state.update { it.copy(isRunning = true, liveStage = "INIT", protocolStatusSnapshot = null, statusBanner = "任务已启动…") }
            try {
                val record = container.executionDispatcher.run(
                    options = WorkflowRunOptions(
                        forceRun = forceRun,
                        signOnlyOverride = signOnlyOverride,
                        sendNotifications = true,
                        triggeredByAlarm = false
                    ),
                    onStageProgress = { stage ->
                        _state.update { it.copy(liveStage = stage) }
                    }
                )
                val summary = when {
                    record.signNeedsCheck || record.shareVerificationRequired || record.partialDaily -> record.stepSummary
                    record.pointsPending -> "${record.signLabel} · 积分待核对"
                    record.status == "success" -> record.stepSummary
                    record.status == "skipped" && record.shareStatus in setOf("reported", "unconfirmed", "not_shared") ->
                        record.stepSummary
                    record.status == "skipped" -> "今日任务已完成，已跳过"
                    else -> record.error.ifBlank { record.stepSummary }
                }
                _state.update { it.copy(lastRunResult = record, statusBanner = SecretMasker.redact(summary)) }
            } catch (e: Throwable) {
                _state.update { it.copy(statusBanner = "运行异常：${SecretMasker.redact(e.message ?: e.toString())}") }
            } finally {
                _state.update { it.copy(isRunning = false, liveStage = "") }
                refreshAll()
            }
        }
    }

    fun testNotificationChannel(channel: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = configMutex.withLock { container.configStore.load() }
            val res = container.notificationDispatcher.testChannel(cfg, channel)
            val msg = when {
                res.sent -> "[$channel] 测试推送发送成功"
                res.skipped -> "[$channel] 未填写完整配置（Key / Webhook / 邮箱），已跳过"
                else -> "[$channel] 测试推送失败：${SecretMasker.redact(res.error)}"
            }
            setBanner(msg)
        }
    }

    fun saveConfigAndTestChannel(transform: (AppConfig) -> AppConfig, channel: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = configMutex.withLock {
                val cfg = container.configStore.update(transform)
                val protoState = container.protocolStateStore.load()
                syncAllAlarms(cfg, protoState)
                if (LegalConsentCoordinator.shouldArmBackgroundScheduling(cfg)) {
                    AutomationForegroundService.syncKeepAlive(container.appContext, cfg.keepAliveEnabled)
                } else {
                    AutomationForegroundService.syncKeepAlive(container.appContext, false)
                }
                cfg
            }
            refreshAll()
            val res = container.notificationDispatcher.testChannel(updated, channel)
            val msg = when {
                res.sent -> "[$channel] 已保存并发送测试推送成功"
                res.skipped -> "[$channel] 配置已保存，但尚未填写完整推送参数"
                else -> "[$channel] 测试推送失败：${SecretMasker.redact(res.error)}"
            }
            setBanner(msg)
        }
    }

    fun startCalibrationNotificationGuide(openLynkCo: Boolean = true) {
        viewModelScope.launch(Dispatchers.IO) {
            container.calibrationSession.startNotificationGuide(1)
            if (openLynkCo && container.shizukuBridge.isShizukuAliveAndAuthorized()) {
                runCatching { container.deviceController.startApp("com.lynkco.customer") }
            }
            setBanner("已开启通知栏 4 步截屏引导：在微信对应界面下拉通知栏点击「截取步骤 X/4」即可")
            refreshAll()
        }
    }

    fun cancelCalibrationNotificationGuide() {
        container.calibrationSession.cancelNotificationGuide()
        setBanner("已结束微信标定截屏引导")
    }

    fun importCalibrationImage(step: WeChatStep, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val target = container.calibrationSession.getCaptureFile(step)
                container.appContext.contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                } ?: error("无法读取所选图片")
                setBanner("已导入步骤 ${step.index} 截图")
            }.onFailure { e ->
                setBanner("导入截图失败: ${e.message}")
            }
            refreshAll()
        }
    }

    fun getCalibrationCaptureFile(step: WeChatStep): File =
        container.calibrationSession.getCaptureFile(step)

    fun testOcrOnCalibrationStep(step: WeChatStep) {
        viewModelScope.launch(Dispatchers.IO) {
            val file = container.calibrationSession.getCaptureFile(step)
            if (!file.exists() || file.length() == 0L) {
                _state.update { it.copy(calibrationOcrPreview = "请先截取或导入步骤 ${step.index}/4 截图后再试测 OCR") }
                return@launch
            }
            _state.update { it.copy(calibrationOcrPreview = "正在运行离线中文 OCR 识别...") }
            runCatching {
                val bytes = file.readBytes()
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                val w = opts.outWidth.coerceAtLeast(1080)
                val h = opts.outHeight.coerceAtLeast(2400)
                val lines = container.ocrEngine.recognizePng(bytes)
                val cfg = container.configStore.load()
                val targetChat = cfg.wechatTargetChat.trim().ifEmpty { "文件传输助手" }
                val hit = when (step) {
                    WeChatStep.SELECT_CHAT -> io.github.lkyauto.lynkco.ocr.WeChatOcrLocator.findTargetChat(lines, targetChat, h)
                    WeChatStep.CONFIRM_SEND -> io.github.lkyauto.lynkco.ocr.WeChatOcrLocator.findConfirmSendButton(lines, w, h)
                    WeChatStep.STAY_IN_WECHAT -> io.github.lkyauto.lynkco.ocr.WeChatOcrLocator.findStayInWeChatButton(lines, h)
                    WeChatStep.OPEN_SHARED_CARD -> io.github.lkyauto.lynkco.ocr.WeChatOcrLocator.findSharedCard(lines, "", h)
                }
                val sample = lines.take(10).joinToString(" | ") { it.text }.ifBlank { "(未识出任何文字)" }
                val verdict = if (hit != null) {
                    "✓ 离线 OCR 已精准命中：「${hit.text}」(${hit.bounds.centerX}, ${hit.bounds.centerY})"
                } else if (step == WeChatStep.SELECT_CHAT && WeChatStep.isSymbolicOrShortChatName(targetChat)) {
                    "✗ 离线 OCR 未命中「$targetChat」（符号/短昵称容易漏识）→ 请点选下方标定点并开启「允许步骤 1 回退标定点 1」"
                } else {
                    "✗ 离线 OCR 未命中本步目标，建议完成标定点兜底"
                }
                _state.update { it.copy(calibrationOcrPreview = "$verdict\n识别样例：$sample") }
            }.onFailure { e ->
                _state.update { it.copy(calibrationOcrPreview = "OCR 试测异常：${e.message}") }
            }
        }
    }

    fun clearCalibrationOcrPreview() {
        _state.update { it.copy(calibrationOcrPreview = "") }
    }

    fun saveCalibrationPoints(points: Map<Int, CalibrationPoint>, imageWidth: Int, imageHeight: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val screen = _state.value.currentScreenSize
            val calW = if (imageWidth > 0) imageWidth else screen.first.coerceAtLeast(1080)
            val calH = if (imageHeight > 0) imageHeight else screen.second.coerceAtLeast(2400)
            val profile = CalibrationProfile(
                points = points,
                calibratedWidth = calW,
                calibratedHeight = calH,
                updatedAtIso = OffsetDateTime.now().toString()
            )
            container.calibrationStore.save(profile)
            setBanner("已保存微信 4 点标定（基准分辨率 ${calW}x${calH}）")
            refreshAll()
        }
    }

    fun clearCalibration() {
        viewModelScope.launch(Dispatchers.IO) {
            container.calibrationStore.clear()
            container.calibrationSession.clearCaptures()
            setBanner("已清除本机微信标定数据")
            refreshAll()
        }
    }

    fun saveRulesOverride(rawJson: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val parsed = container.rulesRepository.saveOverride(rawJson)
                val warn = if (parsed.warnings.isNotEmpty()) {
                    "（注意：${parsed.warnings.size} 条微信硬编码坐标已自动剥离）"
                } else {
                    ""
                }
                setBanner("规则热更新保存成功$warn")
            }.onFailure { e ->
                setBanner("规则校验失败，未保存：${e.message}")
            }
            refreshAll()
        }
    }

    fun resetRulesToDefault() {
        viewModelScope.launch(Dispatchers.IO) {
            container.rulesRepository.resetToDefault()
            setBanner("已恢复内置默认规则")
            refreshAll()
        }
    }

    fun clearTodayDoneOnly() {
        viewModelScope.launch(Dispatchers.IO) {
            container.dailyDoneStore.clearToday()
            setBanner("已清除今日完成锁，历史与定时设置保留。遇到分享验证仍需先核对")
            refreshAll()
        }
    }

    fun applyScheduleWindowMode(mode: ScheduleWindowMode) {
        if (mode != ScheduleWindowMode.FIXED && _state.value.config.executionMode != ExecutionMode.PROTOCOL_API) {
            setBanner("动态错峰仅支持单机协议直连")
            return
        }
        saveDailySchedule { it.copy(scheduleWindowMode = mode, nextDynamicTriggerMinuteOfDay = null) }
    }

    fun applyScheduleTime(hour: Int, minute: Int) {
        if (hour !in 0..23 || minute !in 0..59) return
        saveDailySchedule {
            // A stale tap from a recomposing form cannot switch a dynamic schedule back to fixed.
            if (it.executionMode == ExecutionMode.PROTOCOL_API && it.scheduleWindowMode != ScheduleWindowMode.FIXED) it
            else it.copy(scheduleEnabled = true, scheduleHour = hour, scheduleMinute = minute,
                scheduleWindowMode = ScheduleWindowMode.FIXED, nextDynamicTriggerMinuteOfDay = null)
        }
    }

    private fun saveDailySchedule(transform: (AppConfig) -> AppConfig) {
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = configMutex.withLock {
                val updated = container.configStore.update(transform)
                container.alarmScheduler.scheduleNextDaily(updated)
                if (updated.keepAliveEnabled && LegalConsentCoordinator.shouldArmBackgroundScheduling(updated)) {
                    AutomationForegroundService.syncKeepAlive(container.appContext, true)
                }
                updated
            }
            val receipt = container.alarmScheduler.state.value
            setBanner(when {
                !cfg.scheduleEnabled -> "设置已保存，请开启每日定时"
                receipt.failed || receipt.nextAt == 0L -> receipt.nextText(cfg)
                else -> "下次定时 · ${receipt.nextText(cfg)}"
            })
            refreshAll()
        }
    }

    fun testDailyAlarm() {
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (!cfg.scheduleEnabled || !LegalConsentCoordinator.shouldArmBackgroundScheduling(cfg)) {
                setBanner("请先开启本机每日定时")
                return@launch
            }
            val armed = container.alarmScheduler.scheduleProbe(cfg)
            setBanner(if (armed) "已安排 1 分钟定时自检，不会执行签到或分享" else "未能安排自检，请检查闹钟权限")
        }
    }

    fun clearRunHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            container.runArchiveStore.clearAll()
            container.dailyDoneStore.clearToday()
            setBanner("已清理全部历史运行归档与今日完成锁")
            refreshAll()
        }
    }

    suspend fun exportDiagnosticZip(runId: String): File = withContext(Dispatchers.IO) {
        val outDir = File(container.appContext.cacheDir, "exports").apply { mkdirs() }
        val outZip = File(outDir, "lynkco_diag_${runId}.zip")
        container.runArchiveStore.exportDiagnosticZip(runId, outZip)
    }

    fun getRunDir(runId: String): File = container.runArchiveStore.getRunDir(runId)

    // ---- Stage 2 Dual-Mode & Mist Studio Chrome Methods ----

    fun shouldShowColdSplash(): Boolean = !processColdSplashCompleted

    fun markColdSplashFinished() {
        processColdSplashCompleted = true
    }

    fun setThemeMode(mode: AppThemeMode) {
        updateLocalPrefFast { it.copy(themeMode = mode) }
    }

    fun setAutoCleanCache(enabled: Boolean) {
        updateLocalPrefFast { it.copy(autoCleanCache = enabled) }
    }

    fun cycleThemeMode(): AppThemeMode {
        val next = when (_state.value.config.themeMode) {
            AppThemeMode.SYSTEM -> AppThemeMode.LIGHT
            AppThemeMode.LIGHT -> AppThemeMode.DARK
            AppThemeMode.DARK -> AppThemeMode.SYSTEM
        }
        setThemeMode(next)
        return next
    }

    fun setCarModelOverride(code: String) {
        val cleaned = code.trim()
        updateLocalPrefFast { it.copy(selectedCarModelOverride = cleaned) }
    }

    fun selectBoundVehicle(vin: String) {
        val cleaned = vin.trim()
        _state.update { it.copy(selectedVehicleVin = cleaned, healthChargeMessage = "", bookingChargeMessage = "", bookingNeedsReview = false) }
        if (_state.value.config.selectedCarModelOverride.isNotBlank()) {
            updateLocalPrefFast { it.copy(selectedCarModelOverride = "") }
        }
    }

    fun setCustomCarCoverUri(uri: String) {
        val cleaned = uri.trim()
        updateLocalPrefFast { it.copy(customCarCoverUri = cleaned) }
        if (cleaned.isBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                container.appContext.filesDir.listFiles()
                    ?.filter { it.name.startsWith("custom_car_cover_") }
                    ?.forEach { runCatching { it.delete() } }
            }
        }
    }

    fun setCarDisplayName(key: String, input: String) {
        updateLocalPrefFast { it.copy(carDisplayNames = updatedCarNames(it.carDisplayNames, key, input)) }
        setBanner(if (input.isBlank()) "已恢复默认车型名称" else "已更新爱车名称")
    }

    fun setHomeQuickActions(actions: List<String>) {
        val normalized = normalizeHomeQuickActions(actions)
        updateLocalPrefFast { it.copy(homeQuickActions = normalized) }
        setBanner("已更新首页快捷控车布局")
    }

    fun setBiometricLockEnabled(enabled: Boolean) {
        updateLocalPrefFast { it.copy(biometricLockEnabled = enabled) }
    }

    fun setFeatureVisibility(
        gric: Boolean? = null,
        remoteControl: Boolean? = null,
        service: Boolean? = null
    ) {
        updateLocalPrefFast { applyFeatureVisibilityToConfig(it, gric = gric, remoteControl = remoteControl, service = service) }
    }

    suspend fun runShizukuEchoProbe(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!container.shizukuBridge.isBinderAlive()) {
            return@withContext false to "Shizuku 服务尚未运行，请先开启无线调试并启动 Shizuku"
        }
        if (!container.shizukuBridge.hasShizukuPermission()) {
            return@withContext false to "尚未授予 Shizuku 权限，请先完成第 4 步一键授权"
        }
        runCatching {
            val res = container.shizukuBridge.exec("echo ok", 5_000L)
            val out = res.stdout.trim()
            val ok = res.isSuccess && out.contains("ok", ignoreCase = true)
            if (ok) {
                true to "Shell (UID 2000) 探活通过：echo ok -> $out"
            } else {
                false to "Shell 返回异常 (exit=${res.exitCode}): ${res.combinedOutput.take(120)}"
            }
        }.getOrElse { err ->
            false to "探活调用失败：${SecretMasker.redact(err.message ?: err.toString())}"
        }
    }

    fun refreshCloudSettingsAndDevices() {
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (cfg.connectionMode != ConnectionMode.CLOUD_LINKED) return@launch
            syncCloudAccountSummaryQuietly(cfg)
            loadCloudMobileDevicesInternal(cfg)
        }
    }

    fun updateCloudSettings(
        update: CloudSettingsUpdate,
        successMessage: String = "云端设置已双向同步保存",
        onAfterSuccess: (() -> Unit)? = null
    ) {
        listOfNotNull(
            update.barkKey,
            update.feishuWebhook,
            update.dingtalkWebhook,
            update.wecomWebhook,
            update.emailPassword
        ).forEach { secret ->
            if (secret.isNotBlank()) SecretMasker.register(secret.trim())
        }
        if (_state.value.cloudBusy) return
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            val repo = container.getCloudBackendRepository(cfg) ?: run {
                setBanner("未配置云端联动服务器，请先扫码绑定")
                return@launch
            }
            _state.update { it.copy(cloudBusy = true) }
            try {
                when (val res = repo.client.updateCloudSettings(update)) {
                    is CloudApiResult.Success -> {
                        val parsed = parseCloudAccountSummary(res.data)
                        _state.update { cur ->
                            cur.copy(
                                cloudAccountSummary = if (parsed.displayLabel.isNotBlank() || res.data.containsKey("schedule_window")) {
                                    parsed
                                } else {
                                    cur.cloudAccountSummary
                                }
                            )
                        }
                        syncCloudAccountSummaryQuietly(cfg)
                        setBanner(successMessage)
                        onAfterSuccess?.invoke()
                    }
                    is CloudApiResult.SessionRevoked -> onCloudSessionRevoked(res.message)
                    is CloudApiResult.VaultLocked -> onCloudVaultLocked(res.message)
                    is CloudApiResult.Cooldown -> setBanner(res.message)
                    is CloudApiResult.HttpError -> setBanner("同步云端设置失败：${res.message}")
                    is CloudApiResult.NetworkError -> setBanner("网络错误：${res.message}")
                }
            } finally {
                _state.update { it.copy(cloudBusy = false) }
            }
        }
    }

    fun testCloudNotifications() {
        if (_state.value.cloudBusy) return
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            val repo = container.getCloudBackendRepository(cfg) ?: run {
                setBanner("未配置云端联动服务器，请先扫码绑定")
                return@launch
            }
            _state.update { it.copy(cloudBusy = true, statusBanner = "正在请求云端发送脱敏测试推送...") }
            try {
                when (val res = repo.client.testCloudNotify()) {
                    is CloudApiResult.Success -> {
                        val anySent = (res.data["any_sent"] as? JsonPrimitive)?.booleanOrNull == true
                        val chObj = res.data["channels"] as? JsonObject
                        val details = buildList {
                            listOf("email" to "邮箱", "bark" to "Bark", "feishu" to "飞书", "dingtalk" to "钉钉", "wecom" to "企微")
                                .forEach { (key, label) ->
                                    val entry = chObj?.get(key) as? JsonObject ?: return@forEach
                                    val skipped = (entry["skipped"] as? JsonPrimitive)?.booleanOrNull == true
                                    val err = (entry["error"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                                    val ok = (entry["ok"] as? JsonPrimitive)?.booleanOrNull == true && err.isBlank()
                                    if (!skipped) {
                                        add(if (ok) "$label✓" else "$label✗(${SecretMasker.redact(err.ifBlank { "失败" })})")
                                    }
                                }
                        }
                        val msg = when {
                            details.isNotEmpty() -> "云端测试推送结果：${details.joinToString(" · ")}"
                            anySent -> "云端测试推送已发送"
                            else -> "云端暂无已配置推送渠道，请先同步保存邮箱或 Webhook"
                        }
                        setBanner(msg)
                    }
                    is CloudApiResult.SessionRevoked -> onCloudSessionRevoked(res.message)
                    is CloudApiResult.VaultLocked -> onCloudVaultLocked(res.message)
                    is CloudApiResult.Cooldown -> setBanner(res.message)
                    is CloudApiResult.HttpError -> setBanner("云端测试推送失败：${res.message}")
                    is CloudApiResult.NetworkError -> setBanner("云端测试推送网络异常：${res.message}")
                }
            } finally {
                _state.update { it.copy(cloudBusy = false) }
            }
        }
    }

    fun loadCloudMobileDevices() {
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (cfg.connectionMode != ConnectionMode.CLOUD_LINKED) return@launch
            loadCloudMobileDevicesInternal(cfg)
        }
    }

    private suspend fun loadCloudMobileDevicesInternal(cfg: AppConfig) {
        val repo = container.getCloudBackendRepository(cfg) ?: return
        _state.update { it.copy(cloudDevicesLoading = true) }
        try {
            when (val res = repo.client.listMobileDevices()) {
                is CloudApiResult.Success -> {
                    val items = parseLinkedMobileDevices(res.data)
                    _state.update { it.copy(cloudMobileDevices = items) }
                }
                is CloudApiResult.SessionRevoked -> onCloudSessionRevoked(res.message)
                is CloudApiResult.VaultLocked -> onCloudVaultLocked(res.message)
                else -> Unit
            }
        } finally {
            _state.update { it.copy(cloudDevicesLoading = false) }
        }
    }

    fun revokeCloudMobileDevice(deviceId: String, isCurrentDevice: Boolean = false) {
        if (_state.value.cloudBusy) return
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            val repo = container.getCloudBackendRepository(cfg) ?: return@launch
            _state.update { it.copy(cloudBusy = true) }
            try {
                when (val res = repo.client.revokeMobileDevice(deviceId)) {
                    is CloudApiResult.Success -> {
                        if (isCurrentDevice) {
                            onCloudSessionRevoked("已吊销当前手机的云端联动令牌，可扫码换绑或切回单机模式")
                        } else {
                            setBanner("已吊销所选移动设备联动令牌")
                            loadCloudMobileDevicesInternal(cfg)
                        }
                    }
                    is CloudApiResult.SessionRevoked -> onCloudSessionRevoked(res.message)
                    is CloudApiResult.VaultLocked -> onCloudVaultLocked(res.message)
                    is CloudApiResult.Cooldown -> setBanner(res.message)
                    is CloudApiResult.HttpError -> setBanner("吊销设备失败：${res.message}")
                    is CloudApiResult.NetworkError -> setBanner("吊销设备网络异常：${res.message}")
                }
            } finally {
                _state.update { it.copy(cloudBusy = false) }
            }
        }
    }

    fun loadCloudRunLogs(limit: Int = 30) {
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            if (cfg.connectionMode != ConnectionMode.CLOUD_LINKED) return@launch
            val repo = container.getCloudBackendRepository(cfg) ?: return@launch
            _state.update { it.copy(cloudLogsLoading = true) }
            try {
                when (val res = repo.client.fetchCloudLogs(limit)) {
                    is CloudApiResult.Success -> {
                        val logs = parseCloudRunLogs(res.data)
                        _state.update { it.copy(cloudRunLogs = logs) }
                    }
                    is CloudApiResult.SessionRevoked -> onCloudSessionRevoked(res.message)
                    is CloudApiResult.VaultLocked -> onCloudVaultLocked(res.message)
                    else -> Unit
                }
            } finally {
                _state.update { it.copy(cloudLogsLoading = false) }
            }
        }
    }

    fun hasLegacyLocalCredentials(): Boolean =
        container.cloudLinkCoordinator.hasLegacyLocalCredentials()

    fun handleScannedQrPayload(
        rawQr: String,
        deviceName: String = defaultDeviceModelName(),
        onNeedOfflinePairDialog: () -> Unit = {}
    ) {
        val cleaned = rawQr.trim()
        if (cleaned.isEmpty()) {
            setBanner("未识别到二维码内容")
            return
        }
        when {
            MobileLinkCrypto.looksLikeLinkUri(cleaned) -> {
                val parsed = runCatching { MobileLinkCrypto.parseLinkUri(cleaned) }.getOrElse { err ->
                    setBanner("联动码解析失败：${SecretMasker.redact(err.message ?: "格式无效")}")
                    return
                }
                if (container.cloudLinkCoordinator.hasLegacyLocalCredentials()) {
                    _state.update {
                        it.copy(
                            pendingCloudBindLink = parsed,
                            pendingCloudBindDeviceName = deviceName
                        )
                    }
                } else {
                    switchToCloudLinked(
                        parsedLink = parsed,
                        deviceName = deviceName,
                        pinOrEmpty = "",
                        wipeOrFreezeLocal = LocalCredentialPolicy.FREEZE
                    )
                }
            }
            MobilePairCrypto.looksLikeOnlinePairingUri(cleaned) -> {
                viewModelScope.launch(Dispatchers.IO) {
                    runCatching {
                        val saved = container.mobilePairController.executeOnlinePairing(cleaned)
                        setBanner("在线扫码配对成功：已加密写入 ${saved.joinToString("、")}")
                    }.onFailure { err ->
                        setBanner("在线配对失败：${SecretMasker.redact(err.message ?: err.toString())}")
                    }
                    refreshAll()
                }
            }
            MobilePairCrypto.looksLikeOfflinePairingToken(cleaned) -> {
                container.mobilePairController.inspectRawInput(cleaned)
                onNeedOfflinePairDialog()
            }
            else -> {
                setBanner("未识别的二维码（支持轻云签 cclink://v1 零顶号联动码或 ccpair://v1 配对码）")
            }
        }
    }

    fun confirmPendingCloudBind(policy: LocalCredentialPolicy) {
        val link = _state.value.pendingCloudBindLink ?: return
        val devName = _state.value.pendingCloudBindDeviceName.ifBlank { defaultDeviceModelName() }
        _state.update { it.copy(pendingCloudBindLink = null, pendingCloudBindDeviceName = "") }
        switchToCloudLinked(
            parsedLink = link,
            deviceName = devName,
            pinOrEmpty = "",
            wipeOrFreezeLocal = policy
        )
    }

    fun cancelPendingCloudBind() {
        _state.update { it.copy(pendingCloudBindLink = null, pendingCloudBindDeviceName = "") }
    }

    fun switchToCloudLinked(
        rawLinkUri: String,
        deviceName: String = defaultDeviceModelName(),
        pinOrEmpty: String = "",
        wipeLocal: Boolean = false
    ) {
        val parsed = runCatching { MobileLinkCrypto.parseLinkUri(rawLinkUri.trim()) }.getOrElse { err ->
            setBanner("联动链接无效：${SecretMasker.redact(err.message ?: err.toString())}")
            return
        }
        switchToCloudLinked(
            parsedLink = parsed,
            deviceName = deviceName,
            pinOrEmpty = pinOrEmpty,
            wipeOrFreezeLocal = if (wipeLocal) LocalCredentialPolicy.WIPE else LocalCredentialPolicy.FREEZE
        )
    }

    fun switchToCloudLinked(
        parsedLink: ParsedMobileLink,
        deviceName: String = defaultDeviceModelName(),
        pinOrEmpty: String = "",
        wipeOrFreezeLocal: LocalCredentialPolicy = LocalCredentialPolicy.FREEZE
    ) {
        if (_state.value.cloudBusy) return
        if (pinOrEmpty.isNotBlank()) {
            SecretMasker.register(pinOrEmpty.trim())
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update {
                it.copy(
                    cloudBusy = true,
                    pendingCloudBindLink = null,
                    pendingCloudBindDeviceName = "",
                    statusBanner = "正在与轻云签服务器建立零顶号加密联动..."
                )
            }
            try {
                val res = configMutex.withLock {
                    container.cloudLinkCoordinator.bindAndSwitchToCloudLinked(
                        parsedLink = parsedLink,
                        deviceName = deviceName,
                        pinOrEmpty = pinOrEmpty,
                        wipeOrFreezeLocal = wipeOrFreezeLocal
                    )
                }
                when (res) {
                    is CloudApiResult.Success -> {
                        val policyNote = if (wipeOrFreezeLocal == LocalCredentialPolicy.WIPE) {
                            "本机旧凭据已清空"
                        } else if (_state.value.config.cloudCredentialsFrozen || container.configStore.load().cloudCredentialsFrozen) {
                            "本机旧凭据已冻结保留"
                        } else {
                            "本机闹钟已停用"
                        }
                        _state.update {
                            it.copy(
                                cloudBindSuccessSeq = it.cloudBindSuccessSeq + 1,
                                cloudSessionRevokedMessage = "",
                                cloudVaultLockedMessage = "",
                                cloudOfflineCached = false,
                                statusBanner = "已开启云端零顶号联动（${res.data.accountLabel.ifBlank { res.data.accountId }} · $policyNote）"
                            )
                        }
                        container.remoteControlController.resetCloudDisclaimerState()
                        autoVehicleRefreshTriggered.set(false)
                        refreshAll()
                    }
                    is CloudApiResult.HttpError -> setBanner("绑定失败：${res.message}")
                    is CloudApiResult.NetworkError -> setBanner("绑定网络异常：${res.message}")
                    is CloudApiResult.Cooldown -> setBanner(res.message)
                    is CloudApiResult.SessionRevoked -> setBanner(res.message)
                    is CloudApiResult.VaultLocked -> setBanner(res.message)
                }
            } finally {
                _state.update { it.copy(cloudBusy = false) }
            }
        }
    }

    fun switchToStandaloneLocal(unfreezeCredentials: Boolean = true) {
        viewModelScope.launch(Dispatchers.IO) {
            configMutex.withLock {
                val updated = container.configStore.update {
                    it.copy(
                        vehicleNoticePushSince = 0L,
                        connectionMode = ConnectionMode.STANDALONE_LOCAL,
                        cloudCredentialsFrozen = if (unfreezeCredentials) false else it.cloudCredentialsFrozen
                    )
                }
                syncAllAlarms(updated, container.protocolStateStore.load())
            }
            _state.update {
                it.copy(
                    cloudSessionRevokedMessage = "",
                    cloudVaultLockedMessage = "",
                    cloudOfflineCached = false
                )
            }
            setBanner("已切回单机直连模式（原冻结凭据与本地定时配置已恢复）")
            refreshAll()
        }
    }

    fun dismissCloudSessionRevoked() {
        _state.update { it.copy(cloudSessionRevokedMessage = "") }
    }

    fun dismissCloudVaultLocked() {
        _state.update { it.copy(cloudVaultLockedMessage = "") }
    }

    fun submitCloudReauth(
        identifier: String,
        password: String,
        deviceName: String = defaultDeviceModelName()
    ) {
        if (password.isNotEmpty()) SecretMasker.register(password)
        if (_state.value.cloudBusy) return
        val cleanId = identifier.trim()
        if (cleanId.isEmpty() || password.isEmpty()) {
            setBanner("请输入站内账号与管理密码")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            val repo = container.getCloudBackendRepository(cfg) ?: run {
                setBanner("未找到云端服务器地址，请使用扫码重新绑定")
                return@launch
            }
            _state.update { it.copy(cloudBusy = true) }
            try {
                when (val res = repo.client.reauthDevice(cleanId, password, deviceName)) {
                    is CloudApiResult.Success -> {
                        val payload = res.data
                        configMutex.withLock {
                            container.configStore.update {
                                it.copy(
                                    cloudServerBaseUrl = payload.serverBaseUrl.ifBlank { it.cloudServerBaseUrl },
                                    vehicleNoticePushSince = 0L,
                                    cloudDeviceToken = payload.deviceToken,
                                    cloudNoticeProfile = io.github.lkyauto.lynkco.protocol.ProtocolCrypto.sha256Hex(payload.accountId),
                                    cloudVaultToken = payload.vaultToken,
                                    cloudAccountLabel = payload.accountLabel.ifBlank { it.cloudAccountLabel }
                                )
                            }
                        }
                        _state.update {
                            it.copy(
                                cloudSessionRevokedMessage = "",
                                cloudVaultLockedMessage = "",
                                statusBanner = "云端设备重认证成功，已恢复零顶号联动"
                            )
                        }
                        refreshCloudVehicleSnapshotInternal(forceRefresh = true, showToast = false)
                        refreshAll()
                    }
                    is CloudApiResult.HttpError -> setBanner("重认证失败：${res.message}")
                    is CloudApiResult.NetworkError -> setBanner("重认证网络错误：${res.message}")
                    is CloudApiResult.Cooldown -> setBanner(res.message)
                    is CloudApiResult.SessionRevoked -> setBanner(res.message)
                    is CloudApiResult.VaultLocked -> onCloudVaultLocked(res.message)
                }
            } finally {
                _state.update { it.copy(cloudBusy = false) }
            }
        }
    }

    fun submitCloudVaultUnlock(password: String) {
        if (password.isNotEmpty()) SecretMasker.register(password)
        if (_state.value.cloudBusy) return
        if (password.isEmpty()) {
            setBanner("请输入站内密码以解锁隐私库")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = container.configStore.load()
            val repo = container.getCloudBackendRepository(cfg) ?: return@launch
            _state.update { it.copy(cloudBusy = true) }
            try {
                when (val res = repo.client.unlockVault(password)) {
                    is CloudApiResult.Success -> {
                        val freshVaultToken = res.data
                        configMutex.withLock {
                            container.configStore.update { it.copy(cloudVaultToken = freshVaultToken) }
                        }
                        _state.update {
                            it.copy(
                                cloudVaultLockedMessage = "",
                                statusBanner = "云端端到端隐私库已解锁"
                            )
                        }
                        refreshCloudVehicleSnapshotInternal(forceRefresh = true, showToast = false)
                        refreshAll()
                    }
                    is CloudApiResult.SessionRevoked -> onCloudSessionRevoked(res.message)
                    is CloudApiResult.HttpError -> setBanner("解锁失败：${res.message}")
                    is CloudApiResult.NetworkError -> setBanner("网络异常：${res.message}")
                    is CloudApiResult.Cooldown -> setBanner(res.message)
                    is CloudApiResult.VaultLocked -> setBanner(res.message)
                }
            } finally {
                _state.update { it.copy(cloudBusy = false) }
            }
        }
    }

    private fun onCloudSessionRevoked(message: String) {
        val safe = SecretMasker.redact(message.ifBlank { "当前设备联动令牌已失效或被吊销，请重新验证密码" })
        _state.update { it.copy(cloudSessionRevokedMessage = safe) }
    }

    private fun onCloudVaultLocked(message: String) {
        val safe = SecretMasker.redact(message.ifBlank { "云端个人隐私库已锁定，请输入站内密码解锁" })
        _state.update { it.copy(cloudVaultLockedMessage = safe) }
    }

    private suspend fun syncCloudAccountSummaryQuietly(cfg: AppConfig) {
        val repo = container.getCloudBackendRepository(cfg) ?: return
        when (val res = repo.client.fetchMe()) {
            is CloudApiResult.Success -> {
                val parsed = parseCloudAccountSummary(res.data)
                val rcEnabled = parsed.userEnabled ?: cfg.remoteControlEnabledByUser
                container.remoteControlController.applyExternalDisclaimerState(
                    accepted = parsed.disclaimerAccepted,
                    enabledByUser = rcEnabled,
                    dailyUsed = parsed.remoteControlDailyUsed,
                    dailyLimit = parsed.remoteControlDailyLimit,
                    departurePlan = parsed.departurePlan
                )
                if (parsed.displayLabel.isNotBlank() && parsed.displayLabel != cfg.cloudAccountLabel) {
                    configMutex.withLock {
                        container.configStore.update { it.copy(cloudAccountLabel = parsed.displayLabel) }
                    }
                }
                _state.update { cur ->
                    cur.copy(
                        cloudAccountSummary = parsed,
                        cloudDisclaimerVersion = parsed.disclaimerVersion.ifBlank { cur.cloudDisclaimerVersion },
                        cloudCoPoints = parsed.lastPoint.ifBlank { cur.cloudCoPoints },
                        cloudContinueDays = parsed.lastContinueDays.ifBlank { cur.cloudContinueDays },
                        cloudGrowthValue = parsed.lastGrowthValue.ifBlank { cur.cloudGrowthValue },
                        cloudMemberLevel = parsed.lastGrowthLevel.ifBlank { cur.cloudMemberLevel }
                    )
                }
            }
            is CloudApiResult.SessionRevoked -> onCloudSessionRevoked(res.message)
            is CloudApiResult.VaultLocked -> onCloudVaultLocked(res.message)
            else -> Unit
        }
    }

    private suspend fun refreshCloudVehicleSnapshotInternal(
        forceRefresh: Boolean,
        mode: String = "fast",
        showToast: Boolean
    ) {
        val cfg = container.configStore.load()
        val repo = container.getCloudBackendRepository(cfg) ?: run {
            if (showToast) setBanner("尚未配置云端联动服务器，请先扫码绑定")
            return
        }
        container.vehicleController.setExternalLoading(snapshotLoading = true)
        when (val res = repo.fetchSnapshot(forceRefresh = forceRefresh, mode = mode)) {
            is BackendResult.Fresh -> {
                container.vehicleController.applyExternalSnapshot(res.data)
                _state.update {
                    it.copy(
                        cloudOfflineCached = false,
                        cloudCacheAgeMinutes = 0L,
                        cloudOfflineReason = ""
                    )
                }
                if (showToast) setBanner("云端零顶号车况已同步")
            }
            is BackendResult.CachedOffline -> {
                container.vehicleController.applyExternalSnapshot(res.data)
                _state.update {
                    it.copy(
                        cloudOfflineCached = true,
                        cloudCacheAgeMinutes = res.ageMinutes,
                        cloudOfflineReason = res.reason
                    )
                }
                if (showToast && res.reason.isNotBlank()) {
                    setBanner(res.reason)
                }
            }
            is BackendResult.SessionRevoked -> {
                container.vehicleController.setExternalLoading(snapshotLoading = false)
                onCloudSessionRevoked(res.message)
            }
            is BackendResult.VaultLocked -> {
                container.vehicleController.setExternalLoading(snapshotLoading = false)
                onCloudVaultLocked(res.message)
            }
            is BackendResult.Error -> {
                container.vehicleController.setExternalLoading(snapshotLoading = false)
                if (showToast) setBanner(res.message)
            }
        }
    }

    private suspend fun runCloudCoupons(claim: Boolean) {
        val cfg = container.configStore.load()
        val repo = container.getCloudBackendRepository(cfg) ?: run {
            setBanner("未配置云端联动地址，请先扫码绑定")
            return
        }
        _state.update {
            it.copy(
                couponBusy = true,
                statusBanner = if (claim) "正在经云端扫描并领取免费售后服务券..." else "正在经云端只读体检售后服务券..."
            )
        }
        try {
            val res = if (claim) repo.claimCoupons() else repo.checkCoupons()
            when (res) {
                is BackendResult.Fresh -> {
                    val scan = parseCloudCouponResult(res.data, dryRun = !claim)
                    _state.update { it.copy(lastCouponScan = scan) }
                    val msg = when {
                        claim && scan.claimed.isNotEmpty() -> "云端成功领取 ${scan.claimed.size} 张免费售后服务券"
                        scan.counts.claimableFree > 0 -> "云端发现在架 ${scan.counts.total} 张，可领免费 ${scan.counts.claimableFree} 张"
                        else -> "云端巡检完成：在架 ${scan.counts.total} 张，暂无新免费券"
                    }
                    setBanner(msg)
                }
                is BackendResult.SessionRevoked -> onCloudSessionRevoked(res.message)
                is BackendResult.VaultLocked -> onCloudVaultLocked(res.message)
                is BackendResult.Error -> setBanner(res.message)
                is BackendResult.CachedOffline -> Unit
            }
        } finally {
            _state.update { it.copy(couponBusy = false) }
        }
    }

    private fun applyCloudCheckinPayload(data: JsonObject, source: AppConfig, isStatusOnly: Boolean) {
        _state.update { it.withCloudDailyResult(data, source, LynkCoClock.today().toString(), isStatusOnly) }
    }

    private fun parseCloudRemoteControlResult(
        action: String,
        data: JsonObject,
        fallbackSessionId: String = ""
    ): RemoteControlResult {
        val effAction = (data["action"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: action
        val ok = (data["ok"] as? JsonPrimitive)?.booleanOrNull != false
        val status = (data["command_status"] ?: data["commandStatus"] ?: data["status"])
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() }
            ?: if (ok) "submitted" else "failed"
        val sid = (data["session_id"] ?: data["sessionId"])
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() }
            ?: fallbackSessionId
        val svcId = (data["service_id"] ?: data["serviceId"])
            ?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        val msg = (data["message"] ?: data["summary"])
            ?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        val vin = (data["vin"] ?: data["vin_masked"])
            ?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        val execAt = (data["executed_at"] ?: data["checked_at"])
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() }
            ?: OffsetDateTime.now().toString()
        return RemoteControlResult(
            ok = ok,
            action = effAction,
            actionLabel = (data["action_label"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: RemoteControlEngine.REMOTE_CONTROL_ACTIONS[effAction]?.label
                ?: effAction,
            serviceId = svcId,
            sessionId = sid,
            commandStatus = status,
            message = SecretMasker.redact(msg),
            vin = vin,
            executedAtIso = execAt
        )
    }

    private fun parseCloudCouponResult(data: JsonObject, dryRun: Boolean): CouponScanResult {
        val countsObj = data["counts"] as? JsonObject
        val total = (countsObj?.get("total") as? JsonPrimitive)?.intOrNull
            ?: (data["items"] as? JsonArray)?.size
            ?: 0
        val claimableFree = (countsObj?.get("claimable_free") ?: countsObj?.get("claimableFree"))
            ?.let { (it as? JsonPrimitive)?.intOrNull }
            ?: (data["claimable"] as? JsonArray)?.size
            ?: 0
        val claimedArr = (data["claimed"] as? JsonArray).orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            CouponClaimRecord(
                id = (o["id"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                name = (o["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                value = (o["value"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                validity = (o["validity"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                status = (o["status"] as? JsonPrimitive)?.contentOrNull ?: "claimed"
            )
        }
        return CouponScanResult(
            ok = (data["ok"] as? JsonPrimitive)?.booleanOrNull != false,
            dryRun = dryRun,
            status = (data["status"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            counts = CouponCountsSummary(total = total, claimableFree = claimableFree),
            claimed = claimedArr,
            checkedAtIso = (data["checked_at"] as? JsonPrimitive)?.contentOrNull
                ?: OffsetDateTime.now().toString()
        )
    }

    private fun anyToJsonElement(value: Any?): JsonElement? = when (value) {
        null -> null
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        else -> JsonPrimitive(value.toString())
    }

    private fun syncAllAlarms(cfg: AppConfig, state: ProtocolRuntimeState) {
        if (LegalConsentCoordinator.shouldArmBackgroundScheduling(cfg)) {
            if (cfg.scheduleEnabled) {
                container.alarmScheduler.scheduleNextDaily(cfg)
            } else {
                container.alarmScheduler.cancelAll()
            }
            container.couponAlarmScheduler.scheduleNext(cfg, state)
            container.departureAlarmScheduler.scheduleNext(cfg.departurePlan)
        } else {
            container.alarmScheduler.cancelAll()
            container.couponAlarmScheduler.cancelAll()
            container.departureAlarmScheduler.cancelAll()
        }
    }

    private fun isVehicleSnapshotStale(cfg: AppConfig, state: ProtocolRuntimeState): Boolean {
        val lastIso = state.lastVehicleCheckAtIso.trim()
        if (lastIso.isEmpty()) return true
        val lastMs = runCatching { OffsetDateTime.parse(lastIso).toInstant().toEpochMilli() }.getOrNull()
            ?: return true
        val intervalMs = cfg.vehicleRefreshIntervalHours.coerceIn(2, 24) * 3_600_000L
        return (System.currentTimeMillis() - lastMs) >= intervalMs
    }

    private fun readPhysicalDisplaySize(ctx: Context): Pair<Int, Int> {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                if (bounds.width() > 0 && bounds.height() > 0) {
                    return bounds.width() to bounds.height()
                }
            } else {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.getRealMetrics(dm)
                if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                    return dm.widthPixels to dm.heightPixels
                }
            }
        }
        val fallback = ctx.resources.displayMetrics
        return fallback.widthPixels to fallback.heightPixels
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MainViewModel(container) as T
        }
    }

    companion object {
        const val CLOUD_REMOTE_DISCLAIMER_WAIT_SEC: Int = 50

        @Volatile
        private var processColdSplashCompleted: Boolean = false

        fun parseCloudAccountSummary(root: JsonObject): CloudAccountSummary =
            io.github.lkyauto.lynkco.protocol.parseCloudAccountSummary(root)

        fun defaultDeviceModelName(): String {
            val man = Build.MANUFACTURER?.trim().orEmpty()
            val mod = Build.MODEL?.trim().orEmpty()
            val combined = when {
                mod.isEmpty() -> "Android 设备"
                man.isNotEmpty() && !mod.startsWith(man, ignoreCase = true) -> "$man $mod"
                else -> mod
            }
            return combined.take(64)
        }
    }
}
