package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.notify.NotificationDispatcher
import io.github.lkyauto.lynkco.scheduler.DepartureTiming
import java.time.ZonedDateTime
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.LynkCoClock
import io.github.lkyauto.lynkco.state.REMOTE_CONTROL_DISCLAIMER_VERSION
import io.github.lkyauto.lynkco.state.REMOTE_CONTROL_DISCLAIMER_WAIT_SEC
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

data class RemoteControlUiState(
    val disclaimerAccepted: Boolean = false,
    val disclaimerCountdownRemainingSec: Int = REMOTE_CONTROL_DISCLAIMER_WAIT_SEC,
    val disclaimerCanAccept: Boolean = false,
    val enabledByUser: Boolean = false,
    val actions: List<RemoteControlActionSpec> = RemoteControlEngine.listActions(),
    val isExecuting: Boolean = false,
    val isPolling: Boolean = false,
    val isSavingPlan: Boolean = false,
    val isRunningPlan: Boolean = false,
    val lastResult: RemoteControlResult? = null,
    val engineRun: EngineStartReceipt? = null,
    val lastHealthResult: RemoteControlResult? = null,
    val pendingSessionId: String = "",
    val auditLogs: List<RemoteControlAuditEntry> = emptyList(),
    val departurePlan: DeparturePlanConfig = DeparturePlanConfig(),
    val lastDepartureRunResult: DepartureRunResult? = null,
    val cooldownRemainingSec: Int = 0,
    val dailyCountUsed: Int = 0,
    val dailyCountLimit: Int = RemoteControlController.MAX_DAILY_MANUAL_CONTROLS,
    val statusMessage: String = "",
    val errorMessage: String = ""
)

data class DeparturePlanSaveResult(
    val ok: Boolean,
    val plan: DeparturePlanConfig,
    val nativeSynced: Boolean,
    val localFallbackActive: Boolean,
    val message: String
)

data class PlannedComfortAction(
    val action: String,
    val params: Map<String, Any>,
    val label: String
)

class RemoteControlController(
    private val gricApiClient: GricApiClient,
    private val remoteControlEngine: RemoteControlEngine,
    private val configStore: EncryptedConfigStore,
    private val stateStore: ProtocolStateStore,
    private val vehicleCacheStore: VehicleCacheStore,
    private val notificationDispatcher: NotificationDispatcher? = null,
    private val onDepartureScheduleChanged: (DeparturePlanConfig) -> Unit = {},
    private val clock: Clock = Clock.system(LynkCoClock.CHINA_ZONE),
    private val sleepFn: suspend (Long) -> Unit = { delay(it) },
    private val localDateZone: ZoneId = ZoneId.systemDefault(),
    private val bookingNowMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private val _uiState = MutableStateFlow(RemoteControlUiState())
    val uiState: StateFlow<RemoteControlUiState> = _uiState.asStateFlow()

    private val execMutex = Mutex()
    // Guarded by execMutex. Switching vehicles must not erase a pending receipt.
    private val unresolvedBookings = mutableMapOf<String, Long>()
    private val planMutex = Mutex()
    private val pollMutex = Mutex()
    private var countdownJob: Job? = null

    @Volatile
    private var activeCountdownTargetWaitSec: Int = 0

    @Volatile
    private var cloudDisclaimerSynced: Boolean = false

    @Volatile
    private var cloudDisclaimerAccepted: Boolean = false

    @Volatile
    private var cloudEnabledByUser: Boolean? = null

    @Volatile
    private var lastManualControlAtMs: Long = 0L
    @Volatile
    private var lastRiskyControlAtMs: Long = 0L
    @Volatile
    private var lastNormalControlAtMs: Long = 0L
    private val dailyManualCounts = linkedMapOf<String, Int>()

    fun resetCloudDisclaimerState() {
        countdownJob?.cancel()
        activeCountdownTargetWaitSec = 0
        cloudDisclaimerSynced = false
        cloudDisclaimerAccepted = false
        cloudEnabledByUser = null
    }

    fun loadState() {
        val config = configStore.load()
        val cache = vehicleCacheStore.load()
        val todayStr = LynkCoClock.today(clock).toString()
        val seededToday = cache.remoteControlLogs.count { it.executedAtIso.startsWith(todayStr) }
        val usedToday = maxOf(dailyManualCounts[todayStr] ?: 0, seededToday)
        dailyManualCounts[todayStr] = usedToday

        if (config.connectionMode == ConnectionMode.CLOUD_LINKED) {
            // Never derive CLOUD_LINKED disclaimer acceptance from local STANDALONE_LOCAL config!
            if (activeCountdownTargetWaitSec == REMOTE_CONTROL_DISCLAIMER_WAIT_SEC) {
                countdownJob?.cancel()
                activeCountdownTargetWaitSec = 0
            }
            val accepted = cloudDisclaimerSynced && cloudDisclaimerAccepted
            _uiState.update { cur ->
                val activeCloudTimer = countdownJob?.isActive == true &&
                    activeCountdownTargetWaitSec > 0 &&
                    activeCountdownTargetWaitSec != REMOTE_CONTROL_DISCLAIMER_WAIT_SEC
                val rem = when {
                    accepted -> 0
                    activeCloudTimer -> cur.disclaimerCountdownRemainingSec
                    cloudDisclaimerSynced && cur.disclaimerCountdownRemainingSec == 0 -> 0
                    else -> CLOUD_DISCLAIMER_WAIT_SEC
                }
                cur.copy(
                    disclaimerAccepted = accepted,
                    engineRun = null,
                    disclaimerCountdownRemainingSec = rem,
                    disclaimerCanAccept = accepted || (cloudDisclaimerSynced && rem <= 0),
                    enabledByUser = cloudEnabledByUser ?: config.remoteControlEnabledByUser,
                    auditLogs = cache.remoteControlLogs,
                    departurePlan = if (cloudDisclaimerSynced) cur.departurePlan else config.departurePlan,
                    dailyCountUsed = if (cloudDisclaimerSynced) cur.dailyCountUsed else usedToday,
                    cooldownRemainingSec = computeCooldownRemainingSec()
                )
            }
            return
        }

        // STANDALONE_LOCAL mode: clear any stale cloud disclaimer cache
        cloudDisclaimerSynced = false
        cloudDisclaimerAccepted = false
        cloudEnabledByUser = null
        if (activeCountdownTargetWaitSec > 0 && activeCountdownTargetWaitSec != REMOTE_CONTROL_DISCLAIMER_WAIT_SEC) {
            countdownJob?.cancel()
            activeCountdownTargetWaitSec = 0
        }
        val accepted = config.remoteControlDisclaimerVersion == REMOTE_CONTROL_DISCLAIMER_VERSION
        val run = _uiState.value.engineRun
        if (run != null && (!accepted || !config.remoteControlEnabledByUser ||
                !run.belongsTo(currentCachedVehicle(cache)?.vin.orEmpty(), engineOwner(stateStore.load(), config)))) {
            invalidateEngineRun(run)
        }

        _uiState.update { cur ->
            val rem = when {
                accepted -> 0
                activeCountdownTargetWaitSec == REMOTE_CONTROL_DISCLAIMER_WAIT_SEC -> cur.disclaimerCountdownRemainingSec
                else -> REMOTE_CONTROL_DISCLAIMER_WAIT_SEC
            }
            cur.copy(
                disclaimerAccepted = accepted,
                disclaimerCountdownRemainingSec = rem,
                disclaimerCanAccept = accepted || (activeCountdownTargetWaitSec == REMOTE_CONTROL_DISCLAIMER_WAIT_SEC && rem <= 0),
                enabledByUser = config.remoteControlEnabledByUser,
                auditLogs = cache.remoteControlLogs,
                departurePlan = config.departurePlan,
                dailyCountUsed = usedToday,
                cooldownRemainingSec = computeCooldownRemainingSec()
            )
        }
    }

    fun startDisclaimerCountdown(scope: CoroutineScope) {
        val config = configStore.load()
        if (config.connectionMode != ConnectionMode.CLOUD_LINKED &&
            config.remoteControlDisclaimerVersion == REMOTE_CONTROL_DISCLAIMER_VERSION
        ) {
            countdownJob?.cancel()
            activeCountdownTargetWaitSec = 0
            _uiState.update {
                it.copy(
                    disclaimerAccepted = true,
                    disclaimerCountdownRemainingSec = 0,
                    disclaimerCanAccept = true
                )
            }
            return
        }
        if (countdownJob?.isActive == true &&
            activeCountdownTargetWaitSec == REMOTE_CONTROL_DISCLAIMER_WAIT_SEC &&
            _uiState.value.disclaimerCountdownRemainingSec in 1..REMOTE_CONTROL_DISCLAIMER_WAIT_SEC
        ) {
            return
        }
        countdownJob?.cancel()
        activeCountdownTargetWaitSec = REMOTE_CONTROL_DISCLAIMER_WAIT_SEC
        _uiState.update {
            it.copy(
                disclaimerAccepted = false,
                disclaimerCountdownRemainingSec = REMOTE_CONTROL_DISCLAIMER_WAIT_SEC,
                disclaimerCanAccept = false
            )
        }
        countdownJob = scope.launch {
            var remaining = REMOTE_CONTROL_DISCLAIMER_WAIT_SEC
            while (remaining > 0) {
                sleepFn(1_000L)
                remaining -= 1
                _uiState.update { cur ->
                    cur.copy(
                        disclaimerCountdownRemainingSec = remaining,
                        disclaimerCanAccept = remaining <= 0
                    )
                }
            }
        }
    }

    fun acceptDisclaimer(): Boolean {
        val current = _uiState.value
        if (!current.disclaimerCanAccept && current.disclaimerCountdownRemainingSec > 0) {
            _uiState.update {
                it.copy(errorMessage = "请完整阅读全部风险条款（剩余 ${current.disclaimerCountdownRemainingSec} 秒）")
            }
            return false
        }
        countdownJob?.cancel()
        activeCountdownTargetWaitSec = 0
        val nowIso = nowIso()
        configStore.update { cfg ->
            cfg.copy(
                remoteControlDisclaimerVersion = REMOTE_CONTROL_DISCLAIMER_VERSION,
                remoteControlDisclaimerAcceptedAtIso = nowIso,
                remoteControlEnabledByUser = true,
                featureRemoteControlEnabled = true
            )
        }
        _uiState.update {
            it.copy(
                disclaimerAccepted = true,
                disclaimerCountdownRemainingSec = 0,
                disclaimerCanAccept = true,
                enabledByUser = true,
                errorMessage = "",
                statusMessage = "已确认远程车控免责条款并启用车控功能"
            )
        }
        return true
    }

    fun setEnabledByUser(enabled: Boolean): Boolean {
        val config = configStore.load()
        if (enabled && config.remoteControlDisclaimerVersion != REMOTE_CONTROL_DISCLAIMER_VERSION) {
            _uiState.update {
                it.copy(errorMessage = "请先阅读并确认远程车控免责条款")
            }
            return false
        }
        configStore.update { applyRemoteControlSafetySwitchToConfig(it, enabled) }
        _uiState.update {
            it.copy(
                enabledByUser = enabled,
                engineRun = if (enabled) it.engineRun else null,
                errorMessage = "",
                statusMessage = if (enabled) "已开启远程车控开关" else "已关闭远程车控开关"
            )
        }
        return true
    }

    private fun stillAllowed(config: AppConfig, selected: GricVehicleSummary?): Boolean {
        val live = configStore.load()
        val session = stateStore.load()
        return live.connectionMode != ConnectionMode.CLOUD_LINKED &&
            live.remoteControlEnabledByUser && live.remoteControlDisclaimerVersion == REMOTE_CONTROL_DISCLAIMER_VERSION &&
            live.gricSecret.isNotBlank() && live.gricSecret == config.gricSecret &&
            !session.loggedOut && !session.authInvalid &&
            currentCachedVehicle(vehicleCacheStore.load())?.vin == selected?.vin
    }

    private fun engineOwner(state: ProtocolRuntimeState, config: AppConfig): String {
        val login = state.token.ifBlank { config.protocolManualToken }.ifBlank { state.gricJwt }
        if (login.isBlank() || state.loggedOut || state.authInvalid) return ""
        return ProtocolCrypto.sha256Hex(state.deviceId + "\n" + login)
    }

    private fun invalidateEngineRun(run: EngineStartReceipt?) {
        _uiState.update { if (it.engineRun === run) it.copy(engineRun = null) else it }
    }

    internal fun observeEngineSnapshot(snapshot: VehicleSnapshot?) {
        val run = _uiState.value.engineRun ?: return
        val status = snapshot?.gricVehicleStatus
        val sec = status?.security
        val newer = runCatching { java.time.Instant.parse(status?.updatedAt).toEpochMilli() }
            .getOrNull()?.let { it > run.startedAtMs } == true
        if (!run.current || snapshot?.engineStartVehicle()?.vin != run.vin || sec?.isDriving == true ||
            (sec?.gearLabel != null && sec.gearLabel != "P") || (sec?.speedKmh != null && sec.speedKmh != 0.0) ||
            sec?.centralLocked == false || sec?.doorsOpenCount?.let { it > 0 } == true ||
            sec?.electricParkBrake == false || sec?.trunkOpen == true || sec?.hoodOpen == true ||
            (newer && (sec?.remoteEngineStartActive == false || sec?.engineRunning == false))) {
            invalidateEngineRun(run)
        }
    }

    suspend fun executeAction(
        action: String,
        params: Map<String, Any?> = emptyMap(),
        pinCode: String = "",
        confirmedEngineVin: String = ""
    ): RemoteControlResult {
        if (isEngineControl(action)) {
            if (!execMutex.tryLock()) return RemoteControlResult(
                action = action, commandStatus = "busy", message = "另一条车控指令尚未完成，本次操作已取消"
            )
        } else {
            execMutex.lock()
        }
        try {
            return executeActionLocked(action, params, pinCode, confirmedEngineVin)
        } finally {
            if (_uiState.value.isExecuting) _uiState.update { it.copy(isExecuting = false, statusMessage = "") }
            execMutex.unlock()
        }
    }

    private suspend fun executeActionLocked(
        action: String,
        params: Map<String, Any?>,
        pinCode: String,
        confirmedEngineVin: String
    ): RemoteControlResult {
        val cleanedPin = pinCode.trim()
        if (cleanedPin.isNotEmpty()) {
            SecretMasker.register(cleanedPin)
        }

        val confirmedAt = if (isEngineControl(action)) gricApiClient.engineNowMs() else 0L
        val nowMs = clock.instant().toEpochMilli()
        val nowIsoStr = nowIso()
        val todayStr = LocalDate.now(clock.withZone(localDateZone)).toString()

        fun failLocal(msg: String): RemoteControlResult {
            val safeMsg = redactPin(msg, cleanedPin)
            val res = RemoteControlResult(
                ok = false,
                action = action,
                actionLabel = RemoteControlEngine.REMOTE_CONTROL_ACTIONS[action]?.label ?: action,
                commandStatus = "failed",
                message = safeMsg,
                executedAtIso = nowIsoStr
            )
            _uiState.update {
                it.copy(
                    isExecuting = false,
                    lastResult = if (it.pendingSessionId.isNotBlank()) it.lastResult else res,
                    errorMessage = safeMsg,
                    cooldownRemainingSec = computeCooldownRemainingSec()
                )
            }
            return res
        }

        val config = configStore.load()
        if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            return failLocal("当前处于云端联动模式，已禁止本机直连控车防顶号")
        }
        if (config.remoteControlDisclaimerVersion != REMOTE_CONTROL_DISCLAIMER_VERSION) {
            return failLocal("请先完成远程车控免责条款确认")
        }
        if (!config.remoteControlEnabledByUser) {
            return failLocal("远程车控开关已关闭，请先开启")
        }
        if (config.gricSecret.isBlank()) {
            return failLocal("未配置 GRIC 车联密钥（gricSecret）")
        }
        val state = stateStore.load()
        if (state.loggedOut || state.authInvalid) {
            return failLocal("领克登录态已失效或已登出，请先重新登录")
        }

        // Validate action & params before consuming cooldown or quota
        try {
            RemoteControlEngine.validateParams(action, params)
        } catch (e: IllegalArgumentException) {
            return failLocal(e.message ?: "参数校验失败")
        }

        val cooldownRem = computeCooldownRemainingSec(nowMs, action)
        if (cooldownRem > 0) {
            return failLocal("操作过于频繁，请在 ${cooldownRem} 秒后再试")
        }

        val cache = vehicleCacheStore.load()
        val seededToday = cache.remoteControlLogs.count { it.executedAtIso.startsWith(todayStr) }
        val currentUsed = maxOf(dailyManualCounts[todayStr] ?: 0, seededToday)
        if (currentUsed >= MAX_DAILY_MANUAL_CONTROLS) {
            return failLocal("今日手动远程车控次数已达上限（$MAX_DAILY_MANUAL_CONTROLS 次/日）")
        }

        val selectedVehicle = currentCachedVehicle(cache)
        val previousRun = _uiState.value.engineRun
        if (isEngineControl(action)) {
            if (confirmedEngineVin.isBlank() || confirmedEngineVin != cache.lastVehicleSnapshot?.engineStartVehicle()?.vin) {
                return failLocal("请刷新车辆能力并对当前车辆重新确认")
            }
            if (_uiState.value.pendingSessionId.isNotBlank()) return failLocal("请先查询上一条车控指令的结果")
            if (action == ENGINE_STOP && previousRun?.authorizesStop(confirmedEngineVin, engineOwner(state, config)) != true) {
                return failLocal("没有当前账号和车辆的有效远程启动回执，无法熄火")
            }
        }
        if (action == ENGINE_START) {
            if (currentUsed + 1 >= MAX_DAILY_MANUAL_CONTROLS) return failLocal("剩余车控次数不足以完成启动和熄火")
            val recentStart = cache.remoteControlLogs.any { log ->
                log.action == ENGINE_START && log.commandStatus != "failed" &&
                    log.vinMasked == GricCrypto.maskVin(confirmedEngineVin) &&
                    runCatching { java.time.Instant.parse(log.executedAtIso).toEpochMilli() }.getOrNull()
                        ?.let { it > nowMs - 120_000L } == true
            }
            if (recentStart) return failLocal("两分钟内已尝试启动，请先核对原车状态")
        }
        val progress = if (isEngineControl(action)) "正在核对车辆能力和驻车状态…" else "正在下发车控指令…"
        _uiState.update {
            it.copy(isExecuting = true, errorMessage = "", statusMessage = progress,
                engineRun = if (action == "unlock_doors" || action == "unlock_trunk") null else it.engineRun)
        }

        var responseTime: Long? = null
        var startDispatchMs = -1L
        var startOwner = ""
        val result = remoteControlEngine.execute(
            gricSecret = config.gricSecret,
            action = action,
            params = params,
            pinCode = cleanedPin,
            lynkcoAppsecret = config.lynkcoAppsecret,
            vehicle = selectedVehicle,
            pollResult = true,
            pollAttempts = 5,
            pollIntervalMs = 800L,
            dispatchPolicy = if (isEngineControl(action)) {
                ControlDispatchPolicy(busyRetries = 0, retryDelayMs = 0, stopReason = {
                    val live = stateStore.load()
                    when {
                        !stillAllowed(config, selectedVehicle) || live.deviceId != state.deviceId ||
                            live.token != state.token || vehicleCacheStore.load().lastVehicleSnapshot
                                ?.engineStartVehicle()?.vin != confirmedEngineVin -> "车控权限、账号或车辆已变化，已取消操作"
                        action == ENGINE_STOP && (_uiState.value.engineRun !== previousRun ||
                            previousRun?.authorizesStop(confirmedEngineVin, engineOwner(live, configStore.load())) != true) ->
                            "远程启动回执已失效，已取消熄火"
                        gricApiClient.engineNowMs() - confirmedAt !in 0L..30_000L -> "确认已超时，请重新核对车辆"
                        else -> null
                    }
                }, engineReceipt = previousRun.takeIf { action == ENGINE_STOP },
                    onEngineInvalidated = { invalidateEngineRun(previousRun) },
                    onEngineStartResponse = { responseTime = it }, onEngineDispatch = { dispatchMs ->
                    if (action == ENGINE_START) {
                        startDispatchMs = dispatchMs
                        startOwner = engineOwner(stateStore.load(), configStore.load())
                        _uiState.update { it.copy(engineRun = null) }
                    } else {
                        // Consume exactly once, even if the connection drops after the write.
                        val old = _uiState.getAndUpdate { if (it.engineRun === previousRun) it.copy(engineRun = null) else it }
                        check(old.engineRun === previousRun) { "远程启动已失效，已取消熄火" }
                    }
                })
            } else if (action == "health_charge_start" || action == "health_charge_stop") {
                ControlDispatchPolicy(busyRetries = 1, retryDelayMs = 1_500L, stopReason = {
                    if (stillAllowed(config, selectedVehicle) && stateStore.load().deviceId == state.deviceId) null
                    else "车控权限、账号或车辆已变化，停止下发"
                })
            } else null
        )

        val doneMs = clock.instant().toEpochMilli()
        lastManualControlAtMs = doneMs
        if (isRiskyAction(action)) {
            lastRiskyControlAtMs = doneMs
        } else {
            lastNormalControlAtMs = doneMs
        }
        val nextUsed = currentUsed + 1
        dailyManualCounts[todayStr] = nextUsed

        val safeMsg = redactPin(result.message, cleanedPin)
        val safeResult = result.copy(message = safeMsg)

        val auditEntry = RemoteControlAuditEntry(
            action = safeResult.action,
            actionLabel = safeResult.actionLabel,
            serviceId = safeResult.serviceId,
            sessionId = safeResult.sessionId,
            commandStatus = safeResult.commandStatus,
            ok = safeResult.ok,
            message = safeMsg.take(200),
            vinMasked = GricCrypto.maskVin(safeResult.vin),
            executedAtIso = safeResult.executedAtIso.ifEmpty { nowIsoStr }
        )
        vehicleCacheStore.appendRemoteControlLog(auditEntry)
        val updatedLogs = vehicleCacheStore.load().remoteControlLogs

        val pendingSid = if (safeResult.commandStatus == "processing" && safeResult.sessionId.isNotEmpty()) {
            safeResult.sessionId
        } else {
            ""
        }
        val started = if (action == ENGINE_START && startOwner == engineOwner(stateStore.load(), configStore.load()) &&
            stillAllowed(config, selectedVehicle)) {
            EngineStartReceipt.fromStart(safeResult, confirmedEngineVin, startOwner, responseTime,
                startDispatchMs, gricApiClient.engineNowMs)
        } else null
        _uiState.update { cur ->
            cur.copy(
                isExecuting = false,
                lastResult = safeResult,
                engineRun = started ?: cur.engineRun,
                lastHealthResult = safeResult.takeIf { it.action in HEALTH_ACTIONS } ?: cur.lastHealthResult,
                pendingSessionId = pendingSid,
                auditLogs = updatedLogs,
                dailyCountUsed = nextUsed,
                cooldownRemainingSec = computeCooldownRemainingSec(),
                statusMessage = if (safeResult.ok) safeMsg else "",
                errorMessage = if (!safeResult.ok) safeMsg else ""
            )
        }
        return safeResult
    }

    /**
     * A slow RSM receipt must not leave the charging screen locked. Follow only
     * the accepted job, outside the write lock. A late reply remains queryable.
     */
    internal suspend fun followHealthReceipt(initial: RemoteControlResult): RemoteControlResult? {
        val sid = initial.sessionId
        if (initial.action !in HEALTH_ACTIONS || sid.isBlank() || initial.commandStatus != "processing") return null
        val config = configStore.load()
        val device = stateStore.load().deviceId
        val car = currentCachedVehicle(vehicleCacheStore.load())
        if (car == null || initial.vin.isBlank() || !initial.vin.equals(car.vin, true)) {
            finishHealthWait(sid)
            return null
        }
        fun current(): Boolean {
            val ui = _uiState.value
            return ui.pendingSessionId == sid && ui.lastResult?.sessionId == sid &&
                ui.lastResult.action == initial.action && ui.lastResult.commandStatus == "processing" &&
                !ui.isExecuting && stillAllowed(config, car) && stateStore.load().deviceId == device
        }
        try {
            for (wait in listOf(4_000L, 8_000L, 12_000L)) {
                sleepFn(wait)
                val result = pollMutex.withLock {
                    if (!current()) return null
                    try {
                        pollStatusLocked(sid)
                    } finally {
                        _uiState.update { it.copy(isPolling = false) }
                    }
                }
                if (_uiState.value.lastResult != result || !stillAllowed(config, car) ||
                    stateStore.load().deviceId != device) return null
                if (result.commandStatus != "processing") return result
            }
        } finally {
            finishHealthWait(sid)
        }
        return _uiState.value.lastResult?.takeIf { it.sessionId == sid && it.commandStatus == "unconfirmed" }
    }

    internal fun finishHealthWait(sid: String) {
        _uiState.update { ui ->
            val result = ui.lastResult
            if (sid.isBlank() || ui.pendingSessionId != sid || result?.sessionId != sid ||
                result.action !in HEALTH_ACTIONS || result.commandStatus != "processing") return@update ui
            val late = result.copy(commandStatus = "unconfirmed", message = LATE_HEALTH_MESSAGE)
            ui.copy(lastResult = late, lastHealthResult = late, statusMessage = late.message)
        }
    }

    suspend fun pollPendingStatus(sessionId: String): RemoteControlResult = pollMutex.withLock {
        try {
            pollStatusLocked(sessionId)
        } finally {
            if (_uiState.value.isPolling) _uiState.update { it.copy(isPolling = false) }
        }
    }

    private suspend fun pollStatusLocked(sessionId: String): RemoteControlResult {
        val cleanedSid = sessionId.trim()
        require(cleanedSid.isNotEmpty()) { "sessionId 不能为空" }
        val config = configStore.load()
        if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            val res = RemoteControlResult(
                ok = false,
                sessionId = cleanedSid,
                commandStatus = "failed",
                message = "当前处于云端联动模式，已禁止本机直连轮询防顶号",
                executedAtIso = nowIso()
            )
            _uiState.update { it.copy(errorMessage = res.message, lastResult = res) }
            return res
        }
        if (config.gricSecret.isBlank()) {
            val res = RemoteControlResult(
                ok = false,
                sessionId = cleanedSid,
                commandStatus = "failed",
                message = "未配置 GRIC 密钥",
                executedAtIso = nowIso()
            )
            _uiState.update { it.copy(errorMessage = res.message, lastResult = res) }
            return res
        }

        val before = _uiState.value
        val original = before.lastResult?.takeIf { it.sessionId == cleanedSid }
        if (before.pendingSessionId != cleanedSid || original == null) {
            return RemoteControlResult(message = "当前指令已变化，停止查询上次指令", commandStatus = "failed")
        }
        val session = stateStore.load()
        if (session.loggedOut || session.authInvalid) {
            return RemoteControlResult(message = "领克登录态已失效，请先重新登录", commandStatus = "failed")
        }
        val selectedVehicle = currentCachedVehicle(vehicleCacheStore.load())
        if (original.vin.isNotBlank() && !original.vin.equals(selectedVehicle?.vin, true)) {
            return RemoteControlResult(message = "当前车辆已变化，停止查询上次指令", commandStatus = "failed")
        }

        _uiState.update { it.copy(isPolling = true, errorMessage = "") }
        val reply = remoteControlEngine.pollStatus(
            gricSecret = config.gricSecret,
            sessionId = cleanedSid,
            lynkcoAppsecret = config.lynkcoAppsecret,
            vehicle = selectedVehicle,
            action = original.action
        )
        val stillPending = reply.commandStatus == "processing"
        val late = stillPending && original.commandStatus == "unconfirmed" && original.action in HEALTH_ACTIONS
        val polled = reply.copy(
            commandStatus = if (late) "unconfirmed" else reply.commandStatus,
            message = if (late) LATE_HEALTH_MESSAGE else reply.message,
            action = original.action,
            actionLabel = original.actionLabel,
            serviceId = original.serviceId,
            executedAtIso = original.executedAtIso,
            pollHistory = (original.pollHistory + reply.pollHistory).takeLast(12)
        )
        _uiState.update { cur ->
            if (cur.lastResult != before.lastResult || cur.pendingSessionId != before.pendingSessionId) {
                return@update cur.copy(isPolling = false)
            }
            cur.copy(
                isPolling = false,
                lastResult = polled,
                engineRun = cur.engineRun?.afterPoll(polled),
                lastHealthResult = polled.takeIf { it.action in HEALTH_ACTIONS } ?: cur.lastHealthResult,
                pendingSessionId = if (stillPending) cleanedSid else "",
                statusMessage = if (polled.ok) polled.message else "",
                errorMessage = if (!polled.ok) polled.message else ""
            )
        }
        return polled
    }

    suspend fun saveDeparturePlan(rawPlan: DeparturePlanConfig): DeparturePlanSaveResult = planMutex.withLock {
        try {
            // Serialize the native write and its immediate comfort sequence with manual commands.
            execMutex.withLock { savePlanLocked(rawPlan) }
        } finally {
            _uiState.update { it.copy(isSavingPlan = false, isRunningPlan = false) }
        }
    }

    private suspend fun savePlanLocked(rawPlan: DeparturePlanConfig): DeparturePlanSaveResult {
        val normalized = validateAndNormalizePlan(rawPlan)
        val config = configStore.load()
        if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            return DeparturePlanSaveResult(
                ok = false,
                plan = config.departurePlan,
                nativeSynced = false,
                localFallbackActive = false,
                message = "当前处于云端联动模式，已禁止本机直连保存预约出行防顶号"
            )
        }
        val prevPlan = config.departurePlan
        val nowIsoStr = nowIso()
        if (normalized.enabled) {
            val session = stateStore.load()
            val error = when {
                config.remoteControlDisclaimerVersion != REMOTE_CONTROL_DISCLAIMER_VERSION -> "请先完成车控风险确认"
                !config.remoteControlEnabledByUser -> "远程车控已暂停，请先开启"
                config.gricSecret.isBlank() -> "请先配置车联服务"
                session.loggedOut || session.authInvalid -> "领克登录已失效，请先在服务页登录"
                else -> null
            }
            if (error != null) {
                _uiState.update { it.copy(errorMessage = error) }
                return DeparturePlanSaveResult(false, prevPlan, false, prevPlan.localFallbackActive, error)
            }
        }

        var plan = prevPlan.copy(
            enabled = normalized.enabled,
            mode = normalized.mode,
            time = normalized.time,
            days = normalized.days,
            acEnabled = normalized.acEnabled,
            acMode = normalized.acMode,
            temperature = normalized.temperature,
            durationMin = normalized.durationMin,
            batteryWarm = normalized.batteryWarm,
            seatHeatDriverLevel = normalized.seatHeatDriverLevel,
            seatHeatPassengerLevel = normalized.seatHeatPassengerLevel,
            seatVentDriverLevel = normalized.seatVentDriverLevel,
            seatVentPassengerLevel = normalized.seatVentPassengerLevel,
            steeringHeat = normalized.steeringHeat,
            defrost = normalized.defrost,
            cabinVentilation = normalized.cabinVentilation,
            notifyOnRun = normalized.notifyOnRun
        )
        if (prevPlan.time != plan.time) {
            plan = plan.copy(lastLocalRunDate = "")
        }

        _uiState.update { it.copy(isSavingPlan = true, errorMessage = "") }

        var nativeSynced = false
        var summaryMsg: String
        val tryNativeWrite = (plan.enabled && plan.mode in setOf("native_fallback", "native_only")) ||
            (!plan.enabled && (prevPlan.nativeStatus == "synced" || plan.mode in setOf("native_fallback", "native_only")))

        val vehicle = currentCachedVehicle(vehicleCacheStore.load())

        if (!plan.enabled) {
            plan = plan.copy(localFallbackActive = false)
            if (tryNativeWrite && config.gricSecret.isNotBlank()) {
                val res = runCatching {
                    gricApiClient.setTravelPlan(
                        vehicle = vehicle,
                        plan = plan.copy(
                            enabled = false,
                            days = plan.days.ifEmpty { listOf(1) },
                            acEnabled = false,
                            batteryWarm = false
                        ),
                        gricSecret = config.gricSecret,
                        lynkcoAppsecret = config.lynkcoAppsecret
                    )
                }.getOrElse { exc ->
                    GricTravelPlanResult(false, SecretMasker.redact(exc.message ?: exc.toString()).take(180), "", "")
                }
                plan = plan.copy(
                    nativeSyncedAtIso = nowIsoStr,
                    nativeStatus = if (res.ok) "disabled" else "failed",
                    nativeMessage = SecretMasker.redact(res.message).take(180)
                )
            } else {
                plan = plan.copy(
                    nativeStatus = "idle",
                    nativeMessage = "已关闭预约出行"
                )
            }
            summaryMsg = if (plan.nativeStatus == "failed") "本机定时已关闭，原车计划关闭失败，请在领克 App 确认" else "预约出行已关闭"
        } else if (plan.mode == "cloud_only") {
            val hasComfort = plan.hasAnyLocalComfortAction()
            plan = plan.copy(
                nativeStatus = "skipped",
                nativeMessage = "已选择本地定时模式，由本机按时启动空调/加热/通风",
                nativeSyncedAtIso = "",
                localFallbackActive = hasComfort
            )
            summaryMsg = "已保存本机定时出行计划"
        } else {
            val res = if (config.gricSecret.isNotBlank()) {
                runCatching {
                    gricApiClient.setTravelPlan(
                        vehicle = vehicle,
                        plan = plan,
                        gricSecret = config.gricSecret,
                        lynkcoAppsecret = config.lynkcoAppsecret
                    )
                }.getOrElse { exc ->
                    GricTravelPlanResult(false, SecretMasker.redact(exc.message ?: exc.toString()).take(180), "", "")
                }
            } else {
                GricTravelPlanResult(false, "未配置 GRIC 密钥", "", "")
            }

            if (res.ok) {
                nativeSynced = true
                plan = plan.copy(
                    nativeSyncedAtIso = nowIsoStr,
                    nativeStatus = "synced",
                    nativeMessage = SecretMasker.redact(res.message.ifEmpty { "原车预约出行已同步" }).take(180),
                    localFallbackActive = plan.mode == "native_fallback" && plan.hasAnyLocalComfortAction()
                )
                summaryMsg = "原车预约出行已同步（${plan.time}）"
            } else {
                val errTxt = SecretMasker.redact(res.message.ifEmpty { "原车预约出行接口不可用" }).take(180)
                if (plan.mode == "native_fallback") {
                    if (plan.hasAnyLocalComfortAction()) {
                        plan = plan.copy(
                            nativeSyncedAtIso = nowIsoStr,
                            nativeStatus = "failed",
                            nativeMessage = errTxt,
                            localFallbackActive = true
                        )
                        summaryMsg = "原车接口不可用（$errTxt），已自动切换为本地定时启动空调/加热/通风兜底"
                    } else {
                        plan = plan.copy(
                            nativeSyncedAtIso = nowIsoStr,
                            nativeStatus = "failed",
                            nativeMessage = errTxt,
                            localFallbackActive = false
                        )
                        summaryMsg = "原车接口不可用（$errTxt），且当前仅勾选了原车电池预热，无本地可执行的空调/加热/通风项，无法启用本地兜底"
                    }
                } else {
                    plan = plan.copy(
                        nativeSyncedAtIso = nowIsoStr,
                        nativeStatus = "failed",
                        nativeMessage = errTxt,
                        localFallbackActive = false
                    )
                    summaryMsg = "原车预约出行同步失败：$errTxt"
                }
            }
        }

        configStore.update { it.copy(departurePlan = plan) }
        var saveOk = if (!plan.enabled) plan.nativeStatus != "failed" else nativeSynced || plan.localFallbackActive
        if (DepartureTiming.usesPhone(plan)) {
            val start = DepartureTiming.triggerTime(plan)
            summaryMsg = when (plan.nativeStatus) {
                "failed" -> "原车同步失败，改由本机定时"
                "synced" -> "已同步原车并启用本机预调"
                else -> "已启用本机预调"
            } + " · $start 启动，${plan.time} 出发"
            val now = ZonedDateTime.ofInstant(clock.instant(), localDateZone)
            if (DepartureTiming.due(plan, now) != null) {
                // Use the same serialized execution and persisted occurrence claim as the receiver.
                val result = executePlanActions(scheduled = true, nativeJustSynced = nativeSynced)
                plan = configStore.load().departurePlan
                summaryMsg = "已保存，当前在预调时段内 · ${result.summary}"
                saveOk = saveOk && result.ok
            }
        }
        try {
            onDepartureScheduleChanged(plan)
        } catch (e: Exception) {
            summaryMsg += " · 本机闹钟登记失败，请检查权限并重新保存"
            saveOk = false
        }
        _uiState.update { cur ->
            cur.copy(
                isSavingPlan = false,
                departurePlan = plan,
                statusMessage = if (saveOk) summaryMsg else "",
                errorMessage = if (!saveOk) summaryMsg else ""
            )
        }
        return DeparturePlanSaveResult(
            ok = saveOk,
            plan = plan,
            nativeSynced = nativeSynced,
            localFallbackActive = plan.localFallbackActive,
            message = summaryMsg
        )
    }

    suspend fun runScheduledDepartureIfDue(): DepartureRunResult = runDeparturePlanActions(scheduled = true)

    internal suspend fun runDeparturePlanActions(
        scheduled: Boolean,
        ignoreManualCooldownForSequence: Boolean = true,
        interActionDelayMs: Long = 2_000L
    ): DepartureRunResult = planMutex.withLock {
        try {
            execMutex.withLock {
                executePlanActions(scheduled, ignoreManualCooldownForSequence, interActionDelayMs)
            }
        } finally {
            _uiState.update { it.copy(isRunningPlan = false) }
        }
    }

    // The caller holds both planMutex and execMutex, always in that order.
    private suspend fun executePlanActions(
        scheduled: Boolean,
        ignoreManualCooldownForSequence: Boolean = true,
        interActionDelayMs: Long = 2_000L,
        nativeJustSynced: Boolean = false
    ): DepartureRunResult {
        val nowIsoStr = nowIso()
        val nowLocal = ZonedDateTime.ofInstant(clock.instant(), localDateZone)

        fun skip(msg: String): DepartureRunResult {
            val res = DepartureRunResult(
                ok = false,
                status = "skipped",
                summary = msg,
                executedAtIso = nowIsoStr,
                actionResults = emptyList()
            )
            _uiState.update { it.copy(isRunningPlan = false, lastDepartureRunResult = res, statusMessage = msg) }
            return res
        }

        val initialConfig = configStore.load()
        if (initialConfig.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            return skip("当前处于云端联动模式，已禁止本机执行预约出行防顶号")
        }
        if (initialConfig.remoteControlDisclaimerVersion != REMOTE_CONTROL_DISCLAIMER_VERSION) {
            return skip("未完成远程车控免责确认，跳过预约出行执行")
        }
        if (!initialConfig.remoteControlEnabledByUser) {
            return skip("用户已关闭远程车控开关，跳过预约出行执行")
        }
        if (initialConfig.gricSecret.isBlank()) {
            return skip("未配置 gricSecret，跳过预约出行执行")
        }
        val initialState = stateStore.load()
        if (initialState.loggedOut || initialState.authInvalid) {
            return skip("领克账号已登出或鉴权失效，跳过预约出行执行")
        }

        var plan = initialConfig.departurePlan
        val window = if (scheduled) DepartureTiming.due(plan, nowLocal) else null
        val todayStr = window?.occurrenceDate ?: nowLocal.toLocalDate().toString()
        if (scheduled) {
            if (!DepartureTiming.usesPhone(plan)) return skip("未启用本机预约出行，跳过执行")
            if (plan.lastLocalRunDate == todayStr) return skip("今日预约出行已执行，幂等跳过")
            if (window == null) return skip("不在预调时段内或本次已执行")
        } else if (!ignoreManualCooldownForSequence) {
            val rem = computeCooldownRemainingSec()
            if (rem > 0) {
                return skip("操作过于频繁，请在 ${rem} 秒后再试")
            }
        }

        val actions = buildDepartureComfortActions(plan)
        if (actions.isEmpty()) {
            val msg = "当前预约出行未勾选任何本地可执行舒适控制动作"
            if (scheduled) {
                val updated = plan.copy(
                    lastLocalRunAtIso = nowIsoStr,
                    lastLocalRunStatus = "skipped",
                    lastLocalRunSummary = msg
                )
                configStore.update { it.copy(departurePlan = updated) }
            }
            return skip(msg)
        }

        // Atomically claim today's run date BEFORE dispatching any vehicle command
        if (scheduled) {
            plan = plan.copy(
                lastLocalRunDate = todayStr,
                lastLocalRunAtIso = nowIsoStr,
                lastLocalRunStatus = "running"
            )
            configStore.update { it.copy(departurePlan = plan) }
        }

        _uiState.update { it.copy(isRunningPlan = true, errorMessage = "", statusMessage = "正在执行预约出行控制…") }

        val cache = vehicleCacheStore.load()
        val selectedVehicle = currentCachedVehicle(cache)
        val results = mutableListOf<RemoteControlResult>()
        var okCount = 0
        var failCount = 0
        var preferredService = ""

        fun stopReason(waitMs: Long): String? {
            val now = ZonedDateTime.ofInstant(clock.instant(), localDateZone)
            if (scheduled && window?.contains(now) != true) return "已离开准备时段，停止下发"
            if (scheduled && waitMs > 0L && window?.contains(now.plusNanos(waitMs * 1_000_000L)) != true) {
                return "车辆仍忙，重试将超过出发时间，已停止"
            }
            val live = stateStore.load()
            if (!stillAllowed(initialConfig, selectedVehicle) || live.deviceId != initialState.deviceId ||
                configStore.load().departurePlan != plan
            ) return "车控权限、账号、车辆或计划已变化，停止下发"
            return null
        }

        // A successful native plan submission may still occupy the vehicle's command queue.
        // A phone-only alarm does not need this wait. Do not delay beyond the departure.
        if (nativeJustSynced && interActionDelayMs > 0L && stopReason(interActionDelayMs) == null) {
            _uiState.update { it.copy(statusMessage = "原车计划已同步，等待车辆处理后启动本机准备…") }
            sleepFn(interActionDelayMs)
        }
        for ((idx, item) in actions.withIndex()) {
            if (idx > 0 && interActionDelayMs > 0L) sleepFn(interActionDelayMs)
            val stopped = stopReason(0L)
            if (stopped != null) {
                failCount++
                results.add(RemoteControlResult(
                    ok = false, action = item.action, actionLabel = item.label, commandStatus = "failed",
                    message = stopped, executedAtIso = nowIso()
                ))
                break
            }

            _uiState.update { it.copy(statusMessage = "正在准备 · ${item.label}") }
            val res = remoteControlEngine.execute(
                gricSecret = initialConfig.gricSecret,
                action = item.action,
                params = item.params,
                lynkcoAppsecret = initialConfig.lynkcoAppsecret,
                vehicle = selectedVehicle,
                pollResult = true,
                pollAttempts = 4,
                pollIntervalMs = 1_500L,
                dispatchPolicy = ControlDispatchPolicy(
                    busyRetries = DEPARTURE_BUSY_RETRIES,
                    retryDelayMs = DEPARTURE_BUSY_DELAY_MS,
                    stopReason = ::stopReason,
                    preferredServiceId = preferredService,
                    onWait = { attempt ->
                        _uiState.update { it.copy(
                            statusMessage = "车辆正忙，${DEPARTURE_BUSY_DELAY_MS / 1000} 秒后重试${item.label}（$attempt/$DEPARTURE_BUSY_RETRIES）"
                        ) }
                    }
                )
            )
            if (res.ok && res.serviceId.isNotBlank()) preferredService = res.serviceId
            val tagged = res.copy(actionLabel = item.label)
            results.add(tagged)
            if (tagged.ok) okCount += 1 else failCount += 1

            vehicleCacheStore.appendRemoteControlLog(
                RemoteControlAuditEntry(
                    action = tagged.action,
                    actionLabel = tagged.actionLabel,
                    serviceId = tagged.serviceId,
                    sessionId = tagged.sessionId,
                    commandStatus = tagged.commandStatus,
                    ok = tagged.ok,
                    message = SecretMasker.redact(tagged.message).take(200),
                    vinMasked = GricCrypto.maskVin(tagged.vin),
                    executedAtIso = tagged.executedAtIso.ifEmpty { nowIsoStr }
                )
            )
        }

        val runStatus = when {
            okCount == actions.size && failCount == 0 -> "ok"
            okCount > 0 -> "partial"
            else -> "failed"
        }
        val detailStr = results.joinToString("；") { r ->
            when {
                !r.ok -> "${r.actionLabel}失败（${r.message}）"
                r.commandStatus == "success" -> "${r.actionLabel}已完成"
                else -> "${r.actionLabel}已下发"
            }
        }
        val summaryText = SecretMasker.redact("预约出行准备（已受理 $okCount/${actions.size}） $detailStr").take(280)

        val latestCfg = configStore.update { cur ->
            val p = cur.departurePlan
            if (p != plan) return@update cur
            cur.copy(
                departurePlan = p.copy(
                    lastLocalRunDate = if (scheduled) todayStr else p.lastLocalRunDate,
                    lastLocalRunAtIso = nowIsoStr,
                    lastLocalRunStatus = runStatus,
                    lastLocalRunSummary = summaryText
                )
            )
        }

        val dispatcher = notificationDispatcher
        if (latestCfg.departurePlan.notifyOnRun && dispatcher != null) {
            val tag = when (runStatus) {
                "ok" -> "完成"
                "partial" -> "部分完成"
                else -> "未成功"
            }
            runCatching {
                dispatcher.dispatch(
                    config = latestCfg,
                    title = "领克预约出行准备$tag",
                    body = "触发方式：${if (scheduled) "定时兜底" else "手动试跑"}\n计划时刻：${latestCfg.departurePlan.time}\n执行汇总：$summaryText"
                )
            }
        }

        val runResult = DepartureRunResult(
            ok = okCount > 0,
            status = runStatus,
            summary = summaryText,
            executedAtIso = nowIsoStr,
            actionResults = results
        )
        val updatedLogs = vehicleCacheStore.load().remoteControlLogs
        _uiState.update { cur ->
            cur.copy(
                isRunningPlan = false,
                departurePlan = latestCfg.departurePlan,
                lastDepartureRunResult = runResult,
                auditLogs = updatedLogs,
                statusMessage = if (runResult.ok) summaryText else "",
                errorMessage = if (!runResult.ok) summaryText else ""
            )
        }
        return runResult
    }

    suspend fun queryValleyCharge(
        latitude: Double,
        longitude: Double,
        month: Int,
        coordType: Int = 1
    ): ValleyChargeResult {
        val config = configStore.load()
        if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            return ValleyChargeResult(ok = false, message = "当前处于云端联动模式，请经云端代理查询峰谷时段")
        }
        if (config.gricSecret.isBlank()) {
            return ValleyChargeResult(ok = false, message = "未配置 GRIC 车联密钥（gricSecret）")
        }
        val selectedVehicle = currentCachedVehicle(vehicleCacheStore.load())
        return gricApiClient.queryValleyCharge(
            gricSecret = config.gricSecret,
            lynkcoAppsecret = config.lynkcoAppsecret,
            vehicle = selectedVehicle,
            latitude = latitude,
            longitude = longitude,
            month = month,
            coordType = coordType
        )
    }

    suspend fun setBookingCharge(
        bookingConfig: BookingChargeConfig,
        onWaiting: (String) -> Unit = {}
    ): BookingChargeResult {
        // A second press must not become a queued command once the first finishes.
        if (!execMutex.tryLock()) return BookingChargeResult(commandStatus = "busy",
            message = "正在执行或核对上一条车控指令，本次预约未下发")
        try {
            return submitBooking(bookingConfig, onWaiting)
        } finally {
            execMutex.unlock()
        }
    }

    private suspend fun submitBooking(
        bookingConfig: BookingChargeConfig,
        onWaiting: (String) -> Unit
    ): BookingChargeResult {
        val config = configStore.load()
        if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            return BookingChargeResult(ok = false, message = "当前处于云端联动模式，请经云端代理设置预约充电")
        }
        if (config.remoteControlDisclaimerVersion != REMOTE_CONTROL_DISCLAIMER_VERSION) {
            return BookingChargeResult(ok = false, message = "请先完成远程车控免责条款确认")
        }
        if (!config.remoteControlEnabledByUser) {
            return BookingChargeResult(ok = false, message = "远程车控开关已关闭，请先开启")
        }
        if (config.gricSecret.isBlank()) {
            return BookingChargeResult(ok = false, message = "未配置 GRIC 车联密钥（gricSecret）")
        }
        val state = stateStore.load()
        if (state.loggedOut || state.authInvalid) {
            return BookingChargeResult(message = "领克登录态已失效，请先重新登录")
        }
        val selectedVehicle = currentCachedVehicle(vehicleCacheStore.load())
        val vehicleKey = selectedVehicle?.vin?.takeIf { it.isNotBlank() }
            ?: return BookingChargeResult(message = "未读到当前车辆，本次预约未下发。请先刷新车况")
        val now = bookingNowMs()
        unresolvedBookings.entries.removeAll { now - it.value >= BOOKING_COOLDOWN_MS }
        unresolvedBookings[vehicleKey]?.let { at ->
            val seconds = (BOOKING_COOLDOWN_MS - (now - at) + 999) / 1000
            return BookingChargeResult(commandStatus = "busy",
                message = "上一条指令尚未确认，本次未下发。请先刷新核对，$seconds 秒内请勿重复操作")
        }
        fun current() = stillAllowed(config, selectedVehicle) && stateStore.load().deviceId == state.deviceId
        val res = gricApiClient.setBookingCharge(
            gricSecret = config.gricSecret,
            lynkcoAppsecret = config.lynkcoAppsecret,
            vehicle = selectedVehicle,
            config = bookingConfig,
            canContinue = ::current,
            onWaiting = onWaiting,
            beforeDispatch = {
                check(current()) {
                    "车控权限、账号或车辆已变化，预约未下发"
                }
                unresolvedBookings[vehicleKey] = bookingNowMs()
            }
        )
        if (vehicleKey in unresolvedBookings) lastNormalControlAtMs = clock.millis()
        when (res.commandStatus) {
            "verified", "failed" -> unresolvedBookings.remove(vehicleKey)
            "busy", "processing", "submitted", "unconfirmed", "interrupted", "timeout" ->
                unresolvedBookings[vehicleKey] = bookingNowMs()
        }
        return res
    }

    companion object {
        private const val BOOKING_COOLDOWN_MS = 30_000L
        private val HEALTH_ACTIONS = setOf("health_charge_start", "health_charge_stop")
        private const val LATE_HEALTH_MESSAGE = "尚未收到最终回执，可稍后查询。请先核对原车开关"
        private const val DEPARTURE_BUSY_RETRIES = 4
        private const val DEPARTURE_BUSY_DELAY_MS = 3_000L
        const val RISKY_COOLDOWN_MS = 3_000L
        const val NORMAL_COOLDOWN_MS = 1_000L
        const val MANUAL_COOLDOWN_MS = RISKY_COOLDOWN_MS
        const val MAX_DAILY_MANUAL_CONTROLS = 30
        const val CLOUD_DISCLAIMER_WAIT_SEC = 50

        val RISKY_ACTIONS: Set<String> = setOf(
            ENGINE_START,
            ENGINE_STOP,
            "unlock_doors",
            "unlock_trunk",
            "open_windows",
            "vent_windows"
        )

        fun isRiskyAction(action: String): Boolean = action.trim().lowercase() in RISKY_ACTIONS

        fun buildDepartureComfortActions(plan: DeparturePlanConfig): List<PlannedComfortAction> {
            val dur = plan.durationMin.coerceIn(5, 30)
            val temp = ((plan.temperature.coerceIn(15.5, 30.0) * 10.0).roundToLong() / 10.0)
            val actions = mutableListOf<PlannedComfortAction>()
            if (plan.acEnabled) {
                when (plan.acMode) {
                    "rapid_warm" -> actions.add(
                        PlannedComfortAction("rapid_warm", mapOf("enable" to true, "durationMin" to dur), "极速升温")
                    )
                    "rapid_cool" -> actions.add(
                        PlannedComfortAction("rapid_cool", mapOf("enable" to true, "durationMin" to dur), "极速降温")
                    )
                    else -> actions.add(
                        PlannedComfortAction(
                            "climate_start",
                            mapOf("temperature" to temp, "durationMin" to dur),
                            "远程空调 ${String.format(Locale.US, "%.1f", temp)}°C"
                        )
                    )
                }
            }
            if (plan.seatHeatDriverLevel > 0) {
                actions.add(
                    PlannedComfortAction(
                        "seat_heat",
                        mapOf("seat" to "driver", "level" to plan.seatHeatDriverLevel, "durationMin" to dur),
                        "主驾座椅加热 ${plan.seatHeatDriverLevel}档"
                    )
                )
            }
            if (plan.seatHeatPassengerLevel > 0) {
                actions.add(
                    PlannedComfortAction(
                        "seat_heat",
                        mapOf("seat" to "passenger", "level" to plan.seatHeatPassengerLevel, "durationMin" to dur),
                        "副驾座椅加热 ${plan.seatHeatPassengerLevel}档"
                    )
                )
            }
            if (plan.seatVentDriverLevel > 0) {
                actions.add(
                    PlannedComfortAction(
                        "seat_ventilation",
                        mapOf("seat" to "driver", "level" to plan.seatVentDriverLevel, "durationMin" to dur),
                        "主驾座椅通风 ${plan.seatVentDriverLevel}档"
                    )
                )
            }
            if (plan.seatVentPassengerLevel > 0) {
                actions.add(
                    PlannedComfortAction(
                        "seat_ventilation",
                        mapOf("seat" to "passenger", "level" to plan.seatVentPassengerLevel, "durationMin" to dur),
                        "副驾座椅通风 ${plan.seatVentPassengerLevel}档"
                    )
                )
            }
            if (plan.steeringHeat) {
                actions.add(
                    PlannedComfortAction("steering_heat", mapOf("enable" to true, "durationMin" to dur), "方向盘加热")
                )
            }
            if (plan.defrost) {
                actions.add(
                    PlannedComfortAction("defrost", mapOf("enable" to true, "durationMin" to dur), "前风挡除霜")
                )
            }
            if (plan.cabinVentilation) {
                actions.add(
                    PlannedComfortAction("cabin_ventilation", mapOf("enable" to true, "durationMin" to dur), "座舱通风")
                )
            }
            return actions
        }

        fun validateAndNormalizePlan(plan: DeparturePlanConfig): DeparturePlanConfig {
            val mode = plan.mode.trim().lowercase(Locale.US)
            require(mode in VALID_DEPARTURE_MODES) { "不支持的预约策略模式：$mode" }
            val acMode = plan.acMode.trim().lowercase(Locale.US)
            require(acMode in VALID_DEPARTURE_AC_MODES) { "不支持的空调模式：$acMode" }

            val timeParts = plan.time.trim().split(':')
            require(
                timeParts.size == 2 &&
                    timeParts[0].length == 2 &&
                    timeParts[1].length == 2 &&
                    timeParts[0].all { it.isDigit() } &&
                    timeParts[1].all { it.isDigit() }
            ) { "time 格式须为 HH:MM：${plan.time}" }
            val hour = timeParts[0].toInt()
            val minute = timeParts[1].toInt()
            require(hour in 0..23 && minute in 0..59) { "time 时刻越界：${plan.time}" }
            val formattedTime = String.format(Locale.US, "%02d:%02d", hour, minute)

            require(plan.days.all { it in 1..7 }) { "星期选项须为 1..7 的整数" }
            val days = plan.days.distinct().sorted()

            require(!plan.temperature.isNaN() && !plan.temperature.isInfinite() && plan.temperature in 15.5..30.0) {
                "temperature 须在 15.5 ~ 30.0°C 之间"
            }
            val temp = (plan.temperature * 10.0).roundToLong() / 10.0
            require(plan.durationMin in 5..30) { "durationMin 须为 5 ~ 30 的整数" }
            require(plan.seatHeatDriverLevel in 0..3) { "主驾座椅加热档位须为 0..3" }
            require(plan.seatHeatPassengerLevel in 0..3) { "副驾座椅加热档位须为 0..3" }
            require(plan.seatVentDriverLevel in 0..3) { "主驾座椅通风档位须为 0..3" }
            require(plan.seatVentPassengerLevel in 0..3) { "副驾座椅通风档位须为 0..3" }
            require(!(plan.seatHeatDriverLevel > 0 && plan.seatVentDriverLevel > 0)) {
                "主驾座椅不能同时开启加热和通风"
            }
            require(!(plan.seatHeatPassengerLevel > 0 && plan.seatVentPassengerLevel > 0)) {
                "副驾座椅不能同时开启加热和通风"
            }

            val normalized = plan.copy(
                mode = mode,
                acMode = acMode,
                time = formattedTime,
                days = days,
                temperature = temp
            )
            if (normalized.enabled) {
                require(normalized.days.isNotEmpty()) { "启用预约出行时至少须选择一个重复星期（1..7）" }
                val hasLocal = normalized.hasAnyLocalComfortAction()
                val hasNative = normalized.acEnabled || normalized.batteryWarm
                if (mode == "cloud_only") {
                    require(hasLocal) {
                        "仅本地定时模式不支持单独原车电池预热，请至少开启一项空调、座椅加热/通风、方向盘加热、除霜或座舱通风"
                    }
                } else {
                    require(hasLocal || hasNative) {
                        "启用预约出行时请至少开启一项空调、电池预热、加热、通风或除霜功能"
                    }
                }
            }
            return normalized
        }
    }

    fun startExternalDisclaimerCountdown(
        scope: CoroutineScope,
        waitSec: Int,
        alreadyAccepted: Boolean = false
    ) {
        cloudDisclaimerSynced = true
        if (alreadyAccepted || waitSec <= 0) {
            countdownJob?.cancel()
            activeCountdownTargetWaitSec = 0
            cloudDisclaimerAccepted = alreadyAccepted
            _uiState.update {
                it.copy(
                    disclaimerAccepted = alreadyAccepted,
                    disclaimerCountdownRemainingSec = 0,
                    disclaimerCanAccept = true
                )
            }
            return
        }
        if (countdownJob?.isActive == true &&
            activeCountdownTargetWaitSec == waitSec &&
            _uiState.value.disclaimerCountdownRemainingSec in 1..waitSec
        ) {
            return
        }
        countdownJob?.cancel()
        activeCountdownTargetWaitSec = waitSec
        cloudDisclaimerAccepted = false
        _uiState.update {
            it.copy(
                disclaimerAccepted = false,
                disclaimerCountdownRemainingSec = waitSec,
                disclaimerCanAccept = false
            )
        }
        countdownJob = scope.launch {
            var remaining = waitSec
            while (remaining > 0) {
                sleepFn(1_000L)
                remaining -= 1
                _uiState.update { cur ->
                    cur.copy(
                        disclaimerCountdownRemainingSec = remaining,
                        disclaimerCanAccept = remaining <= 0
                    )
                }
            }
        }
    }

    fun applyExternalDisclaimerState(
        accepted: Boolean,
        enabledByUser: Boolean,
        dailyUsed: Int? = null,
        dailyLimit: Int? = null,
        departurePlan: DeparturePlanConfig? = null
    ) {
        cloudDisclaimerSynced = true
        cloudDisclaimerAccepted = accepted
        cloudEnabledByUser = enabledByUser
        if (accepted) {
            countdownJob?.cancel()
            activeCountdownTargetWaitSec = 0
        }
        _uiState.update { cur ->
            cur.copy(
                disclaimerAccepted = accepted,
                disclaimerCountdownRemainingSec = if (accepted) 0 else cur.disclaimerCountdownRemainingSec,
                disclaimerCanAccept = accepted || cur.disclaimerCountdownRemainingSec <= 0,
                enabledByUser = enabledByUser,
                dailyCountUsed = dailyUsed ?: cur.dailyCountUsed,
                dailyCountLimit = dailyLimit ?: cur.dailyCountLimit,
                departurePlan = departurePlan ?: cur.departurePlan
            )
        }
    }

    fun setExternalFlags(
        isExecuting: Boolean? = null,
        isPolling: Boolean? = null,
        isSavingPlan: Boolean? = null,
        isRunningPlan: Boolean? = null
    ) {
        _uiState.update { cur ->
            cur.copy(
                isExecuting = isExecuting ?: cur.isExecuting,
                isPolling = isPolling ?: cur.isPolling,
                isSavingPlan = isSavingPlan ?: cur.isSavingPlan,
                isRunningPlan = isRunningPlan ?: cur.isRunningPlan
            )
        }
    }

    fun applyExternalControlResult(
        result: RemoteControlResult,
        recordAudit: Boolean = true,
        dailyUsed: Int? = null,
        dailyLimit: Int? = null
    ) {
        if (recordAudit) {
            runCatching {
                vehicleCacheStore.appendRemoteControlLog(
                    RemoteControlAuditEntry(
                        action = result.action,
                        actionLabel = result.actionLabel,
                        serviceId = result.serviceId,
                        sessionId = result.sessionId,
                        commandStatus = result.commandStatus,
                        ok = result.ok,
                        message = SecretMasker.redact(result.message).take(200),
                        vinMasked = GricCrypto.maskVin(result.vin),
                        executedAtIso = result.executedAtIso.ifEmpty { nowIso() }
                    )
                )
            }
        }
        val logs = runCatching { vehicleCacheStore.load().remoteControlLogs }.getOrDefault(_uiState.value.auditLogs)
        val pendingSid = if (result.commandStatus == "processing" && result.sessionId.isNotBlank()) {
            result.sessionId
        } else {
            ""
        }
        _uiState.update { cur ->
            cur.copy(
                isExecuting = false,
                isPolling = false,
                lastResult = result,
                engineRun = null,
                pendingSessionId = pendingSid,
                auditLogs = logs,
                dailyCountUsed = dailyUsed ?: cur.dailyCountUsed,
                dailyCountLimit = dailyLimit ?: cur.dailyCountLimit,
                statusMessage = if (result.ok) result.message else "",
                errorMessage = if (!result.ok) result.message else ""
            )
        }
    }

    private fun computeCooldownRemainingSec(
        nowMs: Long = clock.instant().toEpochMilli(),
        action: String? = null
    ): Int {
        if (action != null) {
            val risky = isRiskyAction(action)
            val cdMs = if (risky) RISKY_COOLDOWN_MS else NORMAL_COOLDOWN_MS
            val last = if (risky) lastRiskyControlAtMs else lastNormalControlAtMs
            if (last <= 0L) return 0
            val elapsed = nowMs - last
            if (elapsed >= cdMs || elapsed < 0L) return 0
            return ((cdMs - elapsed + 999L) / 1_000L).toInt()
        }
        val riskyRem = computeCooldownRemainingSec(nowMs, "unlock_doors")
        val normalRem = computeCooldownRemainingSec(nowMs, "lock_doors")
        return maxOf(riskyRem, normalRem)
    }

    private fun currentCachedVehicle(cache: VehicleCacheData): GricVehicleSummary? {
        val snap = cache.lastVehicleSnapshot ?: return null
        return snap.gricVehicleDetail
            ?: snap.gricVehicles.firstOrNull { it.defaultCarFlag }
            ?: snap.gricVehicles.firstOrNull()
    }

    private fun nowIso(): String =
        DateTimeFormatter.ISO_OFFSET_DATE_TIME
            .withZone(LynkCoClock.CHINA_ZONE)
            .format(clock.instant())

    private fun redactPin(text: String, pinCode: String): String {
        var out = SecretMasker.redact(text)
        if (pinCode.isNotEmpty() && pinCode in out) {
            out = out.replace(pinCode, "***")
        }
        return out
    }
}
