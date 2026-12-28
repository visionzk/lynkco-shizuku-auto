package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.SecretMasker
import io.github.lkyauto.lynkco.state.resolveEffectiveFeatures
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import java.time.Instant
import java.time.OffsetDateTime

enum class LocalCredentialPolicy {
    FREEZE,
    WIPE
}

/**
 * Coordinates switching into/out of `ConnectionMode.CLOUD_LINKED` while enforcing
 * Review Focus #3 (anti-kick-out guarantee):
 * 1. Immediately cancels all 3 local `AlarmManager` schedulers.
 * 2. Stops `AutomationForegroundService`.
 * 3. Either freezes existing local credentials untouched (`cloudCredentialsFrozen = true`)
 *    or wipes them cleanly (`LocalCredentialPolicy.WIPE`).
 */
class CloudLinkSwitchCoordinator(
    private val configStore: EncryptedConfigStore,
    private val protocolStateStore: ProtocolStateStore,
    private val cancelDailyAlarms: () -> Unit,
    private val cancelCouponAlarms: () -> Unit,
    private val cancelDepartureAlarms: () -> Unit,
    private val stopAutomationService: () -> Unit,
    private val httpClient: OkHttpClient = CloudBackendClient.defaultHttpClient()
) {
    fun hasLegacyLocalCredentials(
        config: AppConfig = configStore.load(),
        protoState: ProtocolRuntimeState = protocolStateStore.load()
    ): Boolean {
        return config.protocolManualToken.isNotBlank() ||
            config.protocolManualRefreshToken.isNotBlank() ||
            config.gricSecret.isNotBlank() ||
            config.lynkcoAppsecret.isNotBlank() ||
            (!protoState.loggedOut && (protoState.token.isNotBlank() || protoState.refreshToken.isNotBlank()))
    }

    fun cancelAllLocalAlarmsAndService() {
        runCatching { cancelDailyAlarms() }
        runCatching { cancelCouponAlarms() }
        runCatching { cancelDepartureAlarms() }
        runCatching { stopAutomationService() }
    }

    suspend fun bindAndSwitchToCloudLinked(
        parsedLink: ParsedMobileLink,
        deviceName: String = "Android 设备",
        pinOrEmpty: String = "",
        wipeOrFreezeLocal: LocalCredentialPolicy = LocalCredentialPolicy.FREEZE
    ): CloudApiResult<UnsealedMobileLinkPayload> {
        if (pinOrEmpty.isNotBlank()) {
            SecretMasker.register(pinOrEmpty.trim())
        }
        val unauthClient = CloudBackendClient(
            baseUrl = parsedLink.baseUrl,
            httpClient = httpClient
        )
        val claimRes = unauthClient.claimLink(parsedLink, deviceName = deviceName)
        if (claimRes is CloudApiResult.Success) {
            completeSwitchWithClaimedPayload(
                payload = claimRes.data,
                fallbackBaseUrl = parsedLink.baseUrl,
                wipeOrFreezeLocal = wipeOrFreezeLocal
            )
        }
        return claimRes
    }

    fun completeSwitchWithClaimedPayload(
        payload: UnsealedMobileLinkPayload,
        fallbackBaseUrl: String = "",
        wipeOrFreezeLocal: LocalCredentialPolicy = LocalCredentialPolicy.FREEZE
    ): AppConfig {
        val resolvedBaseUrl = MobileLinkCrypto.validateServerBaseUrl(
            payload.serverBaseUrl.ifBlank { fallbackBaseUrl }
        )
        SecretMasker.register(payload.deviceToken)
        if (payload.vaultToken.isNotBlank()) {
            SecretMasker.register(payload.vaultToken)
        }

        // Step 1 & 2: Immediately cancel all 3 local AlarmManager schedulers and stop FGS
        cancelAllLocalAlarmsAndService()

        // Step 3: Persist CLOUD_LINKED credentials and execute WIPE or FREEZE policy
        val hadLegacy = hasLegacyLocalCredentials()
        val updated = configStore.update { cur ->
            val withCloud = cur.copy(
                onboardingCompleted = true,
                vehicleNoticePushSince = 0L,
                connectionMode = ConnectionMode.CLOUD_LINKED,
                cloudServerBaseUrl = resolvedBaseUrl,
                cloudDeviceToken = payload.deviceToken,
                cloudNoticeProfile = ProtocolCrypto.sha256Hex(payload.accountId),
                cloudVaultToken = payload.vaultToken,
                cloudAccountLabel = payload.accountLabel.ifBlank { payload.accountId },
                // In CLOUD_LINKED mode, server owns GRIC/service capabilities; default null flags remain auto-enabled
                featureGricEnabled = cur.featureGricEnabled ?: true
            )
            when (wipeOrFreezeLocal) {
                LocalCredentialPolicy.WIPE -> clearLocalSecretsFromConfig(withCloud).copy(
                    cloudCredentialsFrozen = false
                )
                LocalCredentialPolicy.FREEZE -> withCloud.copy(
                    cloudCredentialsFrozen = hadLegacy || cur.cloudCredentialsFrozen
                )
            }
        }
        if (wipeOrFreezeLocal == LocalCredentialPolicy.WIPE) {
            protocolStateStore.clearAll()
        }
        return updated
    }

    fun applyLocalCredentialPolicy(policy: LocalCredentialPolicy): AppConfig {
        return when (policy) {
            LocalCredentialPolicy.WIPE -> {
                val updated = configStore.update { cur ->
                    clearLocalSecretsFromConfig(cur).copy(cloudCredentialsFrozen = false)
                }
                protocolStateStore.clearAll()
                updated
            }
            LocalCredentialPolicy.FREEZE -> {
                configStore.update { it.copy(cloudCredentialsFrozen = true) }
            }
        }
    }

    private fun clearLocalSecretsFromConfig(cfg: AppConfig): AppConfig = cfg.copy(
        localNoticeProfile = java.util.UUID.randomUUID().toString(),
        protocolNativeAppKey = "",
        protocolNativeAppSecret = "",
        protocolNativeAppCode = "",
        protocolLoginAppCode = "",
        protocolManualRefreshToken = "",
        protocolManualDeviceId = "",
        protocolManualToken = "",
        gricSecret = "",
        lynkcoAppsecret = "",
        gricExtractGithubPat = ""
    )
}

sealed class BackendResult<out T> {
    data class Fresh<T>(val data: T) : BackendResult<T>()
    data class CachedOffline<T>(
        val data: T,
        val ageMinutes: Long,
        val reason: String = ""
    ) : BackendResult<T>()
    data class SessionRevoked(val message: String = "登录会话已吊销，请重新验证") : BackendResult<Nothing>()
    data class VaultLocked(val message: String = "隐私库已锁定，请先输入密码解锁") : BackendResult<Nothing>()
    data class Error(
        val message: String,
        val code: String = "",
        val httpCode: Int = 0
    ) : BackendResult<Nothing>()
}

interface AppBackendRepository {
    val isCloudLinked: Boolean
    suspend fun fetchSnapshot(forceRefresh: Boolean = false, mode: String = "full"): BackendResult<VehicleSnapshot>
    suspend fun fetchTrips(pageNum: Int = 1, pageSize: Int = 20): BackendResult<JsonObject>
    suspend fun fetchTrackpoints(tripId: String, tripReportTime: String = ""): BackendResult<JsonObject>
    suspend fun fetchChargingRecords(pageNum: Int = 1, pageSize: Int = 20): BackendResult<JsonObject>
    suspend fun queryValleyCharge(
        latitude: Double? = null,
        longitude: Double? = null,
        month: Int? = null,
        coordType: Int? = null
    ): BackendResult<JsonObject> =
        BackendResult.Error("当前模式不支持云端峰谷查询", code = "unsupported_local")
    suspend fun saveBookingCharge(
        config: BookingChargeConfig,
        confirmAck: Boolean = true
    ): BackendResult<JsonObject> =
        BackendResult.Error("当前模式不支持云端预约充电", code = "unsupported_local")
    suspend fun executeRemoteControl(
        action: String,
        params: Map<String, JsonElement> = emptyMap(),
        confirmAck: Boolean = false,
        pinCode: String = ""
    ): BackendResult<JsonObject>
    suspend fun pollRemoteControl(sessionId: String): BackendResult<JsonObject>
    suspend fun saveDeparturePlan(
        plan: DeparturePlanConfig,
        confirmAck: Boolean = false
    ): BackendResult<JsonObject>
    suspend fun runDailyNow(): BackendResult<JsonObject>
    suspend fun checkCoupons(): BackendResult<JsonObject>
    suspend fun claimCoupons(): BackendResult<JsonObject>
    suspend fun startRemoteDisclaimer(): BackendResult<JsonObject> =
        BackendResult.Error("当前模式不支持云端免责计时", code = "unsupported_local")
    suspend fun acceptRemoteDisclaimer(version: String, accepted: Boolean = true): BackendResult<JsonObject> =
        BackendResult.Error("当前模式不支持云端免责确认", code = "unsupported_local")
    suspend fun runDeparturePlanNow(confirmAck: Boolean = true): BackendResult<JsonObject> =
        BackendResult.Error("当前模式不支持云端预约试跑", code = "unsupported_local")
    suspend fun statusCheck(): BackendResult<JsonObject> =
        BackendResult.Error("当前模式不支持云端只读状态查验", code = "unsupported_local")
}

class LocalBackendRepository(
    private val vehicleController: VehicleController? = null,
    private val vehicleCacheStore: VehicleCacheStore? = null,
    private val onRunDailyNow: (suspend () -> JsonObject)? = null,
    private val onCheckCoupons: (suspend () -> JsonObject)? = null,
    private val onClaimCoupons: (suspend () -> JsonObject)? = null,
    private val clockMs: () -> Long = System::currentTimeMillis
) : AppBackendRepository {
    override val isCloudLinked: Boolean = false

    override suspend fun fetchSnapshot(forceRefresh: Boolean, mode: String): BackendResult<VehicleSnapshot> {
        val controller = vehicleController
            ?: return BackendResult.Error("本地车辆控制器未初始化")
        val snap = if (mode == "fast") {
            controller.refreshFastStatus()
        } else {
            controller.refreshSnapshot(forceRefresh = forceRefresh)
        }
        if (snap.ok) return BackendResult.Fresh(snap)
        val cached = vehicleCacheStore?.load()?.lastVehicleSnapshot
        return if (cached != null) {
            BackendResult.CachedOffline(
                data = cached,
                ageMinutes = computeAgeMinutes(cached.checkedAtIso, clockMs()),
                reason = snap.errorMessage
            )
        } else {
            BackendResult.Error(snap.errorMessage.ifBlank { "车辆快照刷新失败" }, code = snap.errorKind)
        }
    }

    override suspend fun fetchTrips(pageNum: Int, pageSize: Int): BackendResult<JsonObject> =
        BackendResult.Error("请通过本地 VehicleController 查询行程", code = "unsupported_local")

    override suspend fun fetchTrackpoints(tripId: String, tripReportTime: String): BackendResult<JsonObject> =
        BackendResult.Error("请通过本地 VehicleController 查询轨迹", code = "unsupported_local")

    override suspend fun fetchChargingRecords(pageNum: Int, pageSize: Int): BackendResult<JsonObject> =
        BackendResult.Error("请通过本地 VehicleController 查询充电记录", code = "unsupported_local")

    override suspend fun executeRemoteControl(
        action: String,
        params: Map<String, JsonElement>,
        confirmAck: Boolean,
        pinCode: String
    ): BackendResult<JsonObject> =
        BackendResult.Error("请通过本地 RemoteControlController 执行控车", code = "unsupported_local")

    override suspend fun pollRemoteControl(sessionId: String): BackendResult<JsonObject> =
        BackendResult.Error("请通过本地 RemoteControlController 轮询控车", code = "unsupported_local")

    override suspend fun saveDeparturePlan(
        plan: DeparturePlanConfig,
        confirmAck: Boolean
    ): BackendResult<JsonObject> =
        BackendResult.Error("请通过本地 RemoteControlController 保存预约出行", code = "unsupported_local")

    override suspend fun runDailyNow(): BackendResult<JsonObject> =
        onRunDailyNow?.let { BackendResult.Fresh(it()) }
            ?: BackendResult.Error("本地每日任务入口未配置", code = "unsupported_local")

    override suspend fun checkCoupons(): BackendResult<JsonObject> =
        onCheckCoupons?.let { BackendResult.Fresh(it()) }
            ?: BackendResult.Error("本地优惠券检查入口未配置", code = "unsupported_local")

    override suspend fun claimCoupons(): BackendResult<JsonObject> =
        onClaimCoupons?.let { BackendResult.Fresh(it()) }
            ?: BackendResult.Error("本地优惠券领取入口未配置", code = "unsupported_local")
}

class CloudBackendRepository(
    val client: CloudBackendClient,
    private val vehicleCacheStore: VehicleCacheStore? = null,
    private val cachedSnapshotProvider: () -> VehicleSnapshot? = { vehicleCacheStore?.load()?.lastVehicleSnapshot },
    private val saveSnapshot: (VehicleSnapshot) -> Unit = { vehicleCacheStore?.saveSnapshot(it) },
    private val clockMs: () -> Long = System::currentTimeMillis
) : AppBackendRepository {
    override val isCloudLinked: Boolean = true

    @Volatile
    private var lastInMemorySnapshot: VehicleSnapshot? = null

    override suspend fun fetchSnapshot(forceRefresh: Boolean, mode: String): BackendResult<VehicleSnapshot> {
        return when (val res = client.refreshVehicleSnapshotRaw(mode = mode)) {
            is CloudApiResult.Success -> {
                lastInMemorySnapshot = res.data
                runCatching { saveSnapshot(res.data) }
                val overlaid = client.applyOptimisticOverlay(res.data)
                BackendResult.Fresh(overlaid)
            }
            is CloudApiResult.Cooldown -> {
                val cached = loadBestCachedSnapshot()
                if (cached != null) {
                    val overlaid = client.applyOptimisticOverlay(cached)
                    val note = if (res.retryAfterSec > 0) {
                        "冷却中，显示缓存（${res.retryAfterSec}s 后可刷新）"
                    } else {
                        "冷却中，暂显示缓存"
                    }
                    BackendResult.CachedOffline(
                        data = overlaid,
                        ageMinutes = computeAgeMinutes(cached.checkedAtIso, clockMs()),
                        reason = note
                    )
                } else {
                    BackendResult.Error(res.message, code = "manual_cooldown", httpCode = 429)
                }
            }
            is CloudApiResult.NetworkError -> {
                val cached = loadBestCachedSnapshot()
                if (cached != null) {
                    val overlaid = client.applyOptimisticOverlay(cached)
                    BackendResult.CachedOffline(
                        data = overlaid,
                        ageMinutes = computeAgeMinutes(cached.checkedAtIso, clockMs()),
                        reason = res.message
                    )
                } else {
                    BackendResult.Error(res.message, code = "network_error")
                }
            }
            is CloudApiResult.SessionRevoked -> BackendResult.SessionRevoked(res.message)
            is CloudApiResult.VaultLocked -> BackendResult.VaultLocked(res.message)
            is CloudApiResult.HttpError -> BackendResult.Error(res.message, code = res.code, httpCode = res.httpCode)
        }
    }

    override suspend fun fetchTrips(pageNum: Int, pageSize: Int): BackendResult<JsonObject> =
        client.fetchTrips(pageNum, pageSize).toBackendResult()

    override suspend fun fetchTrackpoints(tripId: String, tripReportTime: String): BackendResult<JsonObject> =
        client.fetchTrackpoints(tripId, tripReportTime).toBackendResult()

    override suspend fun fetchChargingRecords(pageNum: Int, pageSize: Int): BackendResult<JsonObject> =
        client.fetchChargingRecords(pageNum, pageSize).toBackendResult()

    override suspend fun queryValleyCharge(
        latitude: Double?,
        longitude: Double?,
        month: Int?,
        coordType: Int?
    ): BackendResult<JsonObject> =
        client.queryValleyCharge(latitude, longitude, month, coordType).toBackendResult()

    override suspend fun saveBookingCharge(
        config: BookingChargeConfig,
        confirmAck: Boolean
    ): BackendResult<JsonObject> =
        client.saveBookingCharge(config, confirmAck).toBackendResult()

    override suspend fun executeRemoteControl(
        action: String,
        params: Map<String, JsonElement>,
        confirmAck: Boolean,
        pinCode: String
    ): BackendResult<JsonObject> =
        client.executeRemoteControl(action, params, confirmAck, pinCode).toBackendResult()

    override suspend fun pollRemoteControl(sessionId: String): BackendResult<JsonObject> =
        client.pollRemoteControl(sessionId).toBackendResult()

    override suspend fun saveDeparturePlan(
        plan: DeparturePlanConfig,
        confirmAck: Boolean
    ): BackendResult<JsonObject> =
        client.saveDeparturePlan(plan, confirmAck).toBackendResult()

    override suspend fun runDailyNow(): BackendResult<JsonObject> =
        client.runNow().toBackendResult()

    override suspend fun checkCoupons(): BackendResult<JsonObject> =
        client.checkCoupons().toBackendResult()

    override suspend fun claimCoupons(): BackendResult<JsonObject> =
        client.claimCoupons().toBackendResult()

    override suspend fun startRemoteDisclaimer(): BackendResult<JsonObject> =
        client.startRemoteControlDisclaimer().toBackendResult()

    override suspend fun acceptRemoteDisclaimer(version: String, accepted: Boolean): BackendResult<JsonObject> =
        client.acceptRemoteControlDisclaimer(version, accepted).toBackendResult()

    override suspend fun runDeparturePlanNow(confirmAck: Boolean): BackendResult<JsonObject> =
        client.runDeparturePlanNow(confirmAck).toBackendResult()

    override suspend fun statusCheck(): BackendResult<JsonObject> =
        client.statusCheck().toBackendResult()

    private fun loadBestCachedSnapshot(): VehicleSnapshot? =
        lastInMemorySnapshot ?: runCatching { cachedSnapshotProvider() }.getOrNull()

    private fun <T> CloudApiResult<T>.toBackendResult(): BackendResult<T> = when (this) {
        is CloudApiResult.Success -> BackendResult.Fresh(data)
        is CloudApiResult.SessionRevoked -> BackendResult.SessionRevoked(message)
        is CloudApiResult.VaultLocked -> BackendResult.VaultLocked(message)
        is CloudApiResult.Cooldown -> BackendResult.Error(message, code = "manual_cooldown", httpCode = 429)
        is CloudApiResult.NetworkError -> BackendResult.Error(message, code = "network_error")
        is CloudApiResult.HttpError -> BackendResult.Error(message, code = code, httpCode = httpCode)
    }
}

internal fun computeAgeMinutes(checkedAtIso: String, nowMs: Long): Long {
    if (checkedAtIso.isBlank()) return 0L
    val checkedMs = runCatching { OffsetDateTime.parse(checkedAtIso).toInstant().toEpochMilli() }
        .recoverCatching { Instant.parse(checkedAtIso).toEpochMilli() }
        .getOrNull() ?: return 0L
    val diffMs = (nowMs - checkedMs).coerceAtLeast(0L)
    return diffMs / 60_000L
}

data class CloudAccountSummary(
    val displayLabel: String = "",
    val status: String = "",
    val lynkcoConnected: Boolean = true,
    val scheduleWindow: String = "morning",
    val estimatedRunTime: String = "",
    val doShare: Boolean = true,
    val energyDelaySec: Int = 5,
    val autoClaimAftersaleCoupon: Boolean = false,
    val aftersaleCouponIntervalHours: Int = 24,
    val autoRefreshVehicle: Boolean = false,
    val vehicleRefreshIntervalHours: Int = 6,
    val notifyBarkConfigured: Boolean = false,
    val notifyFeishuConfigured: Boolean = false,
    val notifyDingtalkConfigured: Boolean = false,
    val notifyWecomConfigured: Boolean = false,
    val notifyEmailConfigured: Boolean = false,
    val barkGroup: String = "lynkco",
    val barkMethod: String = "get",
    val emailPreset: String = "",
    val emailHost: String = "",
    val emailPort: Int = 465,
    val emailSecurity: String = "ssl",
    val emailUsernameMasked: String = "",
    val emailRecipientsMasked: List<String> = emptyList(),
    val emailHasPassword: Boolean = false,
    val disclaimerAccepted: Boolean = false,
    val disclaimerVersion: String = "",
    val disclaimerRemainingSec: Int? = null,
    val userEnabled: Boolean? = null,
    val remoteControlDailyUsed: Int? = null,
    val remoteControlDailyLimit: Int? = null,
    val departurePlan: DeparturePlanConfig? = null,
    val lastPoint: String = "",
    val lastContinueDays: String = "",
    val lastGrowthValue: String = "",
    val lastGrowthLevel: String = ""
)

data class LinkedMobileDeviceItem(
    val id: String,
    val deviceName: String,
    val lastSeenAt: String = "",
    val lastIp: String = "",
    val createdAt: String = "",
    val active: Boolean = true,
    val isCurrentDevice: Boolean = false
)

data class CloudRunLogItem(
    val id: Long,
    val bizDate: String = "",
    val triggerSource: String = "",
    val status: String = "",
    val signOk: Boolean = false,
    val shareOk: Boolean = false,
    val pointBefore: String = "",
    val pointAfter: String = "",
    val continueDays: String = "",
    val summary: String = "",
    val createdAt: String = "",
    val detailLines: List<String> = emptyList()
)

data class CloudDepartureSaveParsed(
    val ok: Boolean,
    val message: String,
    val updatedPlan: DeparturePlanConfig
)

fun applyRemoteControlSafetySwitchToConfig(config: AppConfig, enabled: Boolean): AppConfig =
    config.copy(
        remoteControlEnabledByUser = enabled,
        featureRemoteControlEnabled = config.featureRemoteControlEnabled ?: true
    )

/**
 * Updates dynamic Dock feature visibility toggles while enforcing the Task 9 & Review Focus #4 invariant:
 * - Turning `remoteControl` ON automatically turns `gric` ON.
 * - Turning `gric` OFF disables `remoteControl` tab visibility AND forces `featureServiceEnabled = true`
 *   so `ServiceHubScreen` is ALWAYS active and usable as the single-page view.
 */
fun applyFeatureVisibilityToConfig(
    config: AppConfig,
    gric: Boolean? = null,
    remoteControl: Boolean? = null,
    service: Boolean? = null
): AppConfig {
    val cur = resolveEffectiveFeatures(config)
    var nextGric = gric ?: cur.gric
    var nextRc = remoteControl ?: cur.remoteControl
    var nextService = service ?: cur.service

    if (remoteControl == true) {
        nextGric = true
    }
    if (!nextGric) {
        nextRc = false
        nextService = true
    }
    return config.copy(
        featureGricEnabled = nextGric,
        featureRemoteControlEnabled = nextRc,
        featureServiceEnabled = nextService
    )
}

fun parseCloudAccountSummary(root: JsonObject): CloudAccountSummary {
    val rcObj = root["remote_control"] as? JsonObject
    val cdObj = root["cooldowns"] as? JsonObject
    val notifyChObj = root["notify_channels"] as? JsonObject
    val notifyObj = root["notify"] as? JsonObject
    val emailObj = notifyObj?.get("email") as? JsonObject

    val disclaimerAccepted = (rcObj?.get("disclaimer_accepted") as? JsonPrimitive)?.booleanOrNull == true
    val disclaimerVersion = jsonCleanStr(rcObj?.get("disclaimer_version"))
    val disclaimerRemainingSec = (rcObj?.get("disclaimer_remaining_sec") as? JsonPrimitive)?.intOrNull
    val userEnabled = (rcObj?.get("user_enabled") as? JsonPrimitive)?.let { prim ->
        prim.booleanOrNull ?: prim.intOrNull?.let { it == 1 }
    }
    val dailyUsed = (cdObj?.get("remote_control_daily_used") as? JsonPrimitive)?.intOrNull
    val dailyLimit = (cdObj?.get("remote_control_daily_limit") as? JsonPrimitive)?.intOrNull
    val depPlan = (rcObj?.get("departure_plan") as? JsonObject)?.let { parseCloudDeparturePlanObject(it) }

    val recipientsMasked = (emailObj?.get("recipients_masked") as? JsonArray)
        ?.mapNotNull { el -> jsonCleanStr(el).takeIf { it.isNotEmpty() } }
        .orEmpty()

    return CloudAccountSummary(
        displayLabel = jsonCleanStr(root["display_label"]),
        status = jsonCleanStr(root["status"]),
        lynkcoConnected = (root["lynkco_connected"] as? JsonPrimitive)?.booleanOrNull ?: true,
        scheduleWindow = jsonCleanStr(root["schedule_window"]).ifBlank { "morning" },
        estimatedRunTime = jsonCleanStr(root["estimated_run_time"]),
        doShare = (root["do_share"] as? JsonPrimitive)?.booleanOrNull ?: true,
        energyDelaySec = (root["energy_delay_sec"] as? JsonPrimitive)?.intOrNull ?: 5,
        autoClaimAftersaleCoupon = (root["auto_claim_aftersale_coupon"] as? JsonPrimitive)?.booleanOrNull ?: false,
        aftersaleCouponIntervalHours = (root["aftersale_coupon_interval_hours"] as? JsonPrimitive)?.intOrNull ?: 24,
        autoRefreshVehicle = (root["auto_refresh_vehicle"] as? JsonPrimitive)?.booleanOrNull ?: false,
        vehicleRefreshIntervalHours = (root["vehicle_refresh_interval_hours"] as? JsonPrimitive)?.intOrNull ?: 6,
        notifyBarkConfigured = (notifyChObj?.get("bark") as? JsonPrimitive)?.booleanOrNull == true,
        notifyFeishuConfigured = (notifyChObj?.get("feishu") as? JsonPrimitive)?.booleanOrNull == true,
        notifyDingtalkConfigured = (notifyChObj?.get("dingtalk") as? JsonPrimitive)?.booleanOrNull == true,
        notifyWecomConfigured = (notifyChObj?.get("wecom") as? JsonPrimitive)?.booleanOrNull == true,
        notifyEmailConfigured = (notifyChObj?.get("email") as? JsonPrimitive)?.booleanOrNull == true ||
            (emailObj?.get("configured") as? JsonPrimitive)?.booleanOrNull == true,
        barkGroup = jsonCleanStr(root["bark_group"]).ifBlank { "lynkco" },
        barkMethod = jsonCleanStr(root["bark_method"]).ifBlank { "get" },
        emailPreset = jsonCleanStr(emailObj?.get("preset")),
        emailHost = jsonCleanStr(emailObj?.get("host")),
        emailPort = (emailObj?.get("port") as? JsonPrimitive)?.intOrNull ?: 465,
        emailSecurity = jsonCleanStr(emailObj?.get("security")).ifBlank { "ssl" },
        emailUsernameMasked = jsonCleanStr(emailObj?.get("username_masked")),
        emailRecipientsMasked = recipientsMasked,
        emailHasPassword = (emailObj?.get("has_password") as? JsonPrimitive)?.booleanOrNull == true,
        disclaimerAccepted = disclaimerAccepted,
        disclaimerVersion = disclaimerVersion,
        disclaimerRemainingSec = disclaimerRemainingSec,
        userEnabled = userEnabled,
        remoteControlDailyUsed = dailyUsed,
        remoteControlDailyLimit = dailyLimit,
        departurePlan = depPlan,
        lastPoint = jsonCleanStr(root["last_point"]),
        lastContinueDays = jsonCleanStr(root["last_continue_days"]),
        lastGrowthValue = jsonCleanStr(root["last_growth_value"]),
        lastGrowthLevel = jsonCleanStr(root["last_growth_level"])
    )
}

fun parseLinkedMobileDevices(root: JsonObject): List<LinkedMobileDeviceItem> {
    val currentId = jsonCleanStr(root["current_device_id"])
    val arr = root["devices"] as? JsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val id = jsonCleanStr(obj["id"])
        if (id.isEmpty()) return@mapNotNull null
        val active = (obj["active"] as? JsonPrimitive)?.booleanOrNull
            ?: (obj["revoked_at"] == null || obj["revoked_at"] is JsonNull)
        LinkedMobileDeviceItem(
            id = id,
            deviceName = jsonCleanStr(obj["device_name"]).ifBlank { "Android 设备" },
            lastSeenAt = jsonCleanStr(obj["last_seen_at"]),
            lastIp = jsonCleanStr(obj["last_ip"]),
            createdAt = jsonCleanStr(obj["created_at"]),
            active = active,
            isCurrentDevice = currentId.isNotEmpty() && id == currentId
        )
    }
}

fun parseCloudRunLogs(root: JsonObject): List<CloudRunLogItem> {
    val arr = root["logs"] as? JsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val id = (obj["id"] as? JsonPrimitive)?.longOrNull ?: 0L
        val detailObj = obj["detail"] as? JsonObject
        val detailLines = buildList {
            (detailObj?.get("steps") as? JsonArray)?.forEach { stepEl ->
                when (stepEl) {
                    is JsonPrimitive -> jsonCleanStr(stepEl).takeIf { it.isNotEmpty() }?.let { add(SecretMasker.redact(it)) }
                    is JsonObject -> {
                        val stepName = jsonCleanStr(stepEl["step"]).ifBlank { jsonCleanStr(stepEl["stage"]) }
                        val stepMsg = jsonCleanStr(stepEl["message"]).ifBlank { jsonCleanStr(stepEl["detail"]) }
                        val line = listOf(stepName, stepMsg).filter { it.isNotEmpty() }.joinToString(": ")
                        if (line.isNotEmpty()) add(SecretMasker.redact(line))
                    }
                    else -> Unit
                }
            }
            (detailObj?.get("logs") as? JsonArray)?.forEach { logEl ->
                jsonCleanStr(logEl).takeIf { it.isNotEmpty() }?.let { add(SecretMasker.redact(it)) }
            }
            jsonCleanStr(detailObj?.get("error")).takeIf { it.isNotEmpty() }?.let { add("错误: ${SecretMasker.redact(it)}") }
        }
        CloudRunLogItem(
            id = id,
            bizDate = jsonCleanStr(obj["biz_date"]),
            triggerSource = jsonCleanStr(obj["trigger_source"]),
            status = jsonCleanStr(obj["status"]),
            signOk = (obj["sign_ok"] as? JsonPrimitive)?.booleanOrNull == true,
            shareOk = (obj["share_ok"] as? JsonPrimitive)?.booleanOrNull == true,
            pointBefore = jsonCleanStr(obj["point_before"]),
            pointAfter = jsonCleanStr(obj["point_after"]),
            continueDays = jsonCleanStr(obj["continue_days"]),
            summary = SecretMasker.redact(jsonCleanStr(obj["summary"])),
            createdAt = jsonCleanStr(obj["created_at"]),
            detailLines = detailLines
        )
    }
}

fun parseCloudTripsPayload(data: JsonObject): Result<Pair<List<DrivingTripItem>, Int?>> {
    if ((data["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
        val msg = SecretMasker.redact(jsonCleanStr(data["message"]).ifBlank { "云端行程查询失败" })
        return Result.failure(IllegalStateException(msg))
    }
    val raw = data["raw_data"]?.takeUnless { it is JsonNull } ?: data
    var (trips, total) = GricStatusParser.parseDrivingTripsList(raw)
    if (trips.isEmpty() && raw !== data) {
        val fallback = GricStatusParser.parseDrivingTripsList(data)
        trips = fallback.first
        if (total == null) total = fallback.second
    }
    val resolvedTotal = total ?: (data["total"] as? JsonPrimitive)?.intOrNull
    return Result.success(trips to resolvedTotal)
}

fun parseCloudTrackpointsPayload(
    data: JsonObject,
    fallbackPoints: List<DrivingTrackPoint> = emptyList()
): Result<List<DrivingTrackPoint>> {
    if ((data["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
        val msg = SecretMasker.redact(jsonCleanStr(data["message"]).ifBlank { "云端行程轨迹查询失败" })
        return Result.failure(IllegalStateException(msg))
    }
    val raw = data["raw_data"]?.takeUnless { it is JsonNull } ?: data
    val pts = GricStatusParser.parseDrivingTrackPoints(raw)
        .ifEmpty { if (raw !== data) GricStatusParser.parseDrivingTrackPoints(data) else emptyList() }
        .ifEmpty { fallbackPoints }
    return Result.success(pts)
}

fun parseCloudChargingPayload(data: JsonObject): Result<Pair<List<ChargeRecordItem>, Int?>> {
    if ((data["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
        val msg = SecretMasker.redact(jsonCleanStr(data["message"]).ifBlank { "云端充电记录查询失败" })
        return Result.failure(IllegalStateException(msg))
    }
    val raw = data["raw_data"]?.takeUnless { it is JsonNull } ?: data
    var (records, total) = GricStatusParser.parseChargeRecordsList(raw)
    if (records.isEmpty() && raw !== data) {
        val fallback = GricStatusParser.parseChargeRecordsList(data)
        records = fallback.first
        if (total == null) total = fallback.second
    }
    val resolvedTotal = total ?: (data["total"] as? JsonPrimitive)?.intOrNull
    return Result.success(records to resolvedTotal)
}

fun parseCloudDepartureSavePayload(
    inputPlan: DeparturePlanConfig,
    data: JsonObject
): CloudDepartureSaveParsed {
    val isOk = (data["ok"] as? JsonPrimitive)?.booleanOrNull != false
    val planObj = data["departure_plan"] as? JsonObject
    val parsedBase = if (planObj != null) parseCloudDeparturePlanObject(planObj, inputPlan) else inputPlan
    val rawNativeStatus = jsonCleanStr(planObj?.get("native_status"))
        .ifBlank { jsonCleanStr(data["native_status"]) }
    val effectiveNativeStatus = when {
        !isOk && (rawNativeStatus.isBlank() || rawNativeStatus == "synced") -> "failed"
        rawNativeStatus.isNotBlank() -> rawNativeStatus
        !inputPlan.enabled -> "disabled"
        inputPlan.mode == "cloud_only" -> "skipped"
        else -> "synced"
    }
    val msg = SecretMasker.redact(
        jsonCleanStr(data["message"])
            .ifBlank { jsonCleanStr(planObj?.get("native_message")) }
            .ifBlank { if (isOk) "云端预约出行计划已保存" else "云端预约出行计划同步失败" }
    )
    val nativeMsg = SecretMasker.redact(
        jsonCleanStr(planObj?.get("native_message")).ifBlank { msg }
    )
    val cloudFallback = (planObj?.get("cloud_fallback_active") as? JsonPrimitive)?.booleanOrNull
        ?: (data["cloud_fallback_active"] as? JsonPrimitive)?.booleanOrNull
        ?: parsedBase.localFallbackActive
    val updatedPlan = parsedBase.copy(
        nativeStatus = effectiveNativeStatus,
        nativeMessage = nativeMsg,
        localFallbackActive = cloudFallback
    )
    return CloudDepartureSaveParsed(
        ok = isOk,
        message = msg,
        updatedPlan = updatedPlan
    )
}

internal fun parseCloudDeparturePlanObject(
    obj: JsonObject,
    base: DeparturePlanConfig = DeparturePlanConfig()
): DeparturePlanConfig {
    val daysArr = (obj["days"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
        ?.filter { it in 1..7 }
        ?.distinct()
        ?.sorted()
    return base.copy(
        enabled = (obj["enabled"] as? JsonPrimitive)?.booleanOrNull ?: base.enabled,
        mode = jsonCleanStr(obj["mode"]).ifBlank { base.mode },
        time = jsonCleanStr(obj["time"]).ifBlank { base.time },
        days = if (!daysArr.isNullOrEmpty()) daysArr else base.days,
        acEnabled = (obj["ac_enabled"] as? JsonPrimitive)?.booleanOrNull ?: base.acEnabled,
        acMode = jsonCleanStr(obj["ac_mode"]).ifBlank { base.acMode },
        temperature = (obj["temperature"] as? JsonPrimitive)?.doubleOrNull ?: base.temperature,
        durationMin = (obj["duration_min"] as? JsonPrimitive)?.intOrNull ?: base.durationMin,
        batteryWarm = (obj["battery_warm"] as? JsonPrimitive)?.booleanOrNull ?: base.batteryWarm,
        seatHeatDriverLevel = (obj["seat_heat_driver_level"] as? JsonPrimitive)?.intOrNull ?: base.seatHeatDriverLevel,
        seatHeatPassengerLevel = (obj["seat_heat_passenger_level"] as? JsonPrimitive)?.intOrNull ?: base.seatHeatPassengerLevel,
        seatVentDriverLevel = (obj["seat_vent_driver_level"] as? JsonPrimitive)?.intOrNull ?: base.seatVentDriverLevel,
        seatVentPassengerLevel = (obj["seat_vent_passenger_level"] as? JsonPrimitive)?.intOrNull ?: base.seatVentPassengerLevel,
        steeringHeat = (obj["steering_heat"] as? JsonPrimitive)?.booleanOrNull ?: base.steeringHeat,
        defrost = (obj["defrost"] as? JsonPrimitive)?.booleanOrNull ?: base.defrost,
        cabinVentilation = (obj["cabin_ventilation"] as? JsonPrimitive)?.booleanOrNull ?: base.cabinVentilation,
        notifyOnRun = (obj["notify_on_run"] as? JsonPrimitive)?.booleanOrNull ?: base.notifyOnRun,
        nativeStatus = jsonCleanStr(obj["native_status"]).ifBlank { base.nativeStatus },
        nativeMessage = SecretMasker.redact(jsonCleanStr(obj["native_message"])).ifBlank { base.nativeMessage },
        nativeSyncedAtIso = jsonCleanStr(obj["native_synced_at"]).ifBlank { base.nativeSyncedAtIso },
        localFallbackActive = (obj["cloud_fallback_active"] as? JsonPrimitive)?.booleanOrNull ?: base.localFallbackActive,
        lastLocalRunDate = jsonCleanStr(obj["last_cloud_run_date"]).ifBlank { base.lastLocalRunDate },
        lastLocalRunAtIso = jsonCleanStr(obj["last_cloud_run_at"]).ifBlank { base.lastLocalRunAtIso },
        lastLocalRunStatus = jsonCleanStr(obj["last_cloud_run_status"]).ifBlank { base.lastLocalRunStatus },
        lastLocalRunSummary = SecretMasker.redact(jsonCleanStr(obj["last_cloud_run_summary"])).ifBlank { base.lastLocalRunSummary }
    )
}

private fun jsonCleanStr(el: JsonElement?): String {
    if (el == null || el is JsonNull) return ""
    return (el as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
}
