package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

sealed class CloudApiResult<out T> {
    data class Success<T>(val data: T) : CloudApiResult<T>()
    data class SessionRevoked(val message: String = "登录会话已吊销，请重新验证") : CloudApiResult<Nothing>()
    data class VaultLocked(val message: String = "隐私库已锁定，请先输入密码解锁") : CloudApiResult<Nothing>()
    data class Cooldown(val retryAfterSec: Int, val message: String) : CloudApiResult<Nothing>()
    data class NetworkError(val message: String) : CloudApiResult<Nothing>()
    data class HttpError(val httpCode: Int, val code: String, val message: String) : CloudApiResult<Nothing>()
}

data class CloudSettingsUpdate(
    val doShare: Boolean? = null,
    val energyDelaySec: Int? = null,
    val autoClaimAftersaleCoupon: Boolean? = null,
    val aftersaleCouponIntervalHours: Int? = null,
    val autoRefreshVehicle: Boolean? = null,
    val vehicleRefreshIntervalHours: Int? = null,
    val remoteControlEnabledByUser: Boolean? = null,
    val scheduleWindow: String? = null,
    val customHhmm: String? = null,
    val paused: Boolean? = null,
    val barkKey: String? = null,
    val barkGroup: String? = null,
    val barkMethod: String? = null,
    val barkTtl: Int? = null,
    val barkIcon: String? = null,
    val feishuWebhook: String? = null,
    val dingtalkWebhook: String? = null,
    val wecomWebhook: String? = null,
    val clearBark: Boolean = false,
    val clearFeishu: Boolean = false,
    val clearDingtalk: Boolean = false,
    val clearWecom: Boolean = false,
    val emailPreset: String? = null,
    val emailHost: String? = null,
    val emailPort: Int? = null,
    val emailSecurity: String? = null,
    val emailUsername: String? = null,
    val emailPassword: String? = null,
    val emailRecipients: String? = null,
    val clearEmail: Boolean = false
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        doShare?.let { put("do_share", it) }
        energyDelaySec?.let { put("energy_delay_sec", it) }
        autoClaimAftersaleCoupon?.let { put("auto_claim_aftersale_coupon", it) }
        aftersaleCouponIntervalHours?.let { put("aftersale_coupon_interval_hours", it) }
        autoRefreshVehicle?.let { put("auto_refresh_vehicle", it) }
        vehicleRefreshIntervalHours?.let { put("vehicle_refresh_interval_hours", it) }
        remoteControlEnabledByUser?.let { put("remote_control_enabled_by_user", it) }
        scheduleWindow?.let { put("schedule_window", it) }
        customHhmm?.let { put("custom_hhmm", it) }
        paused?.let { put("paused", it) }
        barkKey?.let { put("bark_key", it) }
        barkGroup?.let { put("bark_group", it) }
        barkMethod?.let { put("bark_method", it) }
        barkTtl?.let { put("bark_ttl", it) }
        barkIcon?.let { put("bark_icon", it) }
        feishuWebhook?.let { put("feishu_webhook", it) }
        dingtalkWebhook?.let { put("dingtalk_webhook", it) }
        wecomWebhook?.let { put("wecom_webhook", it) }
        if (clearBark) put("clear_bark", true)
        if (clearFeishu) put("clear_feishu", true)
        if (clearDingtalk) put("clear_dingtalk", true)
        if (clearWecom) put("clear_wecom", true)
        emailPreset?.let { put("email_preset", it) }
        emailHost?.let { put("email_host", it) }
        emailPort?.let { put("email_port", it) }
        emailSecurity?.let { put("email_security", it) }
        emailUsername?.let { put("email_username", it) }
        emailPassword?.let { put("email_password", it) }
        emailRecipients?.let { put("email_recipients", it) }
        put("clear_email", clearEmail)
    }
}

/**
 * HTTP client for CloudCheck Server (`CLOUD_LINKED` mode).
 *
 * Security invariants:
 * - Zero cookies (`CookieJar.NO_COOKIES`).
 * - Zero automatic redirects (`followRedirects(false)` / `followSslRedirects(false)`).
 * - Mandatory OkHttp interceptor calling `MobileLinkCrypto.validateServerBaseUrl(...)`
 *   on every outbound request URL so Bearer tokens can never traverse public plain HTTP.
 * - Registers `deviceToken` and `vaultToken` with `SecretMasker`.
 */
class CloudBackendClient(
    baseUrl: String,
    deviceToken: String = "",
    vaultToken: String = "",
    httpClient: OkHttpClient = defaultHttpClient(),
    private val random: SecureRandom = SecureRandom(),
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val validatedBaseUrl: String = MobileLinkCrypto.validateServerBaseUrl(baseUrl)

    @Volatile
    private var currentDeviceToken: String = deviceToken.trim().also {
        if (it.isNotEmpty()) SecretMasker.register(it)
    }

    @Volatile
    private var currentVaultToken: String = vaultToken.trim().also {
        if (it.isNotEmpty()) SecretMasker.register(it)
    }

    @Volatile
    private var optimisticLockState: Boolean? = null

    @Volatile
    private var optimisticTrunkOpen: Boolean? = null

    @Volatile
    private var optimisticAcOn: Boolean? = null

    @Volatile
    private var optimisticChargingState: Boolean? = null

    @Volatile
    private var optimisticHealthCharging: Boolean? = null

    @Volatile
    private var optimisticTargetSoc: Int? = null

    @Volatile
    private var optimisticWindowsOpenCount: Int? = null

    @Volatile
    private var optimisticSteeringHeat: Boolean? = null

    @Volatile
    private var optimisticDefrost: Boolean? = null

    @Volatile
    private var optimisticCabinVent: Boolean? = null

    @Volatile
    private var optimisticRapidWarm: Boolean? = null

    @Volatile
    private var optimisticRapidCool: Boolean? = null

    @Volatile
    private var optimisticSeatHeatLevel: Int? = null

    @Volatile
    private var optimisticSeatVentLevel: Int? = null

    @Volatile
    private var optimisticExpiresAtMs: Long = 0L

    private val client: OkHttpClient = httpClient.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(buildOutboundUrlGuardInterceptor())
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    val serverBaseUrl: String
        get() = validatedBaseUrl

    fun updateCredentials(deviceToken: String? = null, vaultToken: String? = null) {
        deviceToken?.trim()?.let {
            currentDeviceToken = it
            if (it.isNotEmpty()) SecretMasker.register(it)
        }
        vaultToken?.trim()?.let {
            currentVaultToken = it
            if (it.isNotEmpty()) SecretMasker.register(it)
        }
    }

    suspend fun claimLink(
        parsedLink: ParsedMobileLink,
        deviceName: String = "Android 设备"
    ): CloudApiResult<UnsealedMobileLinkPayload> = withContext(Dispatchers.IO) {
        val targetBase = try {
            MobileLinkCrypto.validateServerBaseUrl(parsedLink.baseUrl)
        } catch (exc: IllegalArgumentException) {
            return@withContext CloudApiResult.NetworkError(SecretMasker.redact(exc.message.orEmpty()))
        }
        val (privRaw, pubRaw) = X25519Pure.generateKeyPair(random)
        try {
            val clientPubB64 = GricSealCrypto.encodeBase64UrlNoPad(pubRaw)
            val proof = MobileLinkCrypto.computeLinkProof(
                secretB64Url = parsedLink.secretB64Url,
                sessionId = parsedLink.sessionId,
                clientPubX25519 = clientPubB64
            )
            val reqBody = buildJsonObject {
                put("session_id", parsedLink.sessionId)
                put("proof", proof)
                put("client_pub_x25519", clientPubB64)
                put("device_name", deviceName.trim().take(64))
            }
            val respRes = executeJsonRequest(
                method = "POST",
                fullUrl = "$targetBase$PATH_LINK_CLAIM",
                body = reqBody,
                authenticated = false
            )
            val root = when (respRes) {
                is CloudApiResult.Success -> respRes.data
                is CloudApiResult.SessionRevoked -> return@withContext respRes
                is CloudApiResult.VaultLocked -> return@withContext respRes
                is CloudApiResult.Cooldown -> return@withContext respRes
                is CloudApiResult.NetworkError -> return@withContext respRes
                is CloudApiResult.HttpError -> return@withContext respRes
            }
            val sealed = root["sealed_envelope"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (sealed.isEmpty()) {
                return@withContext CloudApiResult.HttpError(200, "invalid_response", "服务端未返回 sealed_envelope")
            }
            val unsealedObj = GricSealCrypto.unsealJsonPayload(
                privRaw = privRaw,
                sealedEnvelope = sealed,
                expectedNonce = parsedLink.sessionId
            )
            val payload = MobileLinkCrypto.parseUnsealedPayload(unsealedObj)
            // Stateless on unauthenticated bootstrap clients; callers build an authenticated client from payload
            // (reauthDevice rotates credentials in-place on an existing authenticated client).
            CloudApiResult.Success(payload)
        } catch (exc: Exception) {
            CloudApiResult.HttpError(0, "unseal_failed", SecretMasker.redact(exc.message ?: "联动信封解封失败"))
        } finally {
            privRaw.fill(0)
        }
    }

    suspend fun reauthDevice(
        identifier: String,
        password: String,
        deviceName: String = "Android 设备"
    ): CloudApiResult<UnsealedMobileLinkPayload> = withContext(Dispatchers.IO) {
        if (password.isNotEmpty()) SecretMasker.register(password)
        val (privRaw, pubRaw) = X25519Pure.generateKeyPair(random)
        try {
            val clientPubB64 = GricSealCrypto.encodeBase64UrlNoPad(pubRaw)
            val reqBody = buildJsonObject {
                put("identifier", identifier.trim())
                put("password", password)
                put("device_name", deviceName.trim().take(64))
                put("client_pub_x25519", clientPubB64)
            }
            val respRes = executeJsonRequest(
                method = "POST",
                fullUrl = "$validatedBaseUrl$PATH_LINK_REAUTH",
                body = reqBody,
                authenticated = false
            )
            val root = when (respRes) {
                is CloudApiResult.Success -> respRes.data
                is CloudApiResult.SessionRevoked -> return@withContext respRes
                is CloudApiResult.VaultLocked -> return@withContext respRes
                is CloudApiResult.Cooldown -> return@withContext respRes
                is CloudApiResult.NetworkError -> return@withContext respRes
                is CloudApiResult.HttpError -> return@withContext respRes
            }
            val nonce = root["nonce"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val sealed = root["sealed_envelope"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (nonce.isEmpty() || sealed.isEmpty()) {
                return@withContext CloudApiResult.HttpError(200, "invalid_response", "服务端未返回完整的重认证信封")
            }
            val unsealedObj = GricSealCrypto.unsealJsonPayload(
                privRaw = privRaw,
                sealedEnvelope = sealed,
                expectedNonce = nonce
            )
            val payload = MobileLinkCrypto.parseUnsealedPayload(unsealedObj)
            updateCredentials(deviceToken = payload.deviceToken, vaultToken = payload.vaultToken)
            CloudApiResult.Success(payload)
        } catch (exc: Exception) {
            CloudApiResult.HttpError(0, "unseal_failed", SecretMasker.redact(exc.message ?: "重认证信封解封失败"))
        } finally {
            privRaw.fill(0)
        }
    }

    suspend fun unlockVault(password: String): CloudApiResult<String> = withContext(Dispatchers.IO) {
        if (password.isNotEmpty()) SecretMasker.register(password)
        val res = executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_VAULT_UNLOCK",
            body = buildJsonObject { put("password", password) },
            authenticated = true,
            includeVaultHeader = false
        )
        when (res) {
            is CloudApiResult.Success -> {
                val token = res.data["vault_token"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (token.isEmpty()) {
                    CloudApiResult.HttpError(200, "missing_vault_token", "服务端未返回 vault_token")
                } else {
                    updateCredentials(vaultToken = token)
                    CloudApiResult.Success(token)
                }
            }
            is CloudApiResult.SessionRevoked -> res
            is CloudApiResult.VaultLocked -> res
            is CloudApiResult.Cooldown -> res
            is CloudApiResult.NetworkError -> res
            is CloudApiResult.HttpError -> res
        }
    }

    suspend fun fetchMe(): CloudApiResult<JsonObject> =
        executeJsonRequest(method = "GET", fullUrl = "$validatedBaseUrl$PATH_ME", authenticated = true)

    suspend fun refreshVehicleSnapshot(mode: String = "full"): CloudApiResult<VehicleSnapshot> =
        when (val res = refreshVehicleSnapshotRaw(mode = mode)) {
            is CloudApiResult.Success -> CloudApiResult.Success(applyOptimisticOverlay(res.data))
            else -> res
        }

    internal suspend fun refreshVehicleSnapshotRaw(mode: String = "full"): CloudApiResult<VehicleSnapshot> {
        val bodyObj = if (mode == "fast") {
            buildJsonObject { put("mode", "fast") }
        } else {
            EMPTY_JSON_OBJECT
        }
        val res = executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_VEHICLE_SNAPSHOT",
            body = bodyObj,
            authenticated = true
        )
        return when (res) {
            is CloudApiResult.Success -> CloudApiResult.Success(parseVehicleSnapshot(res.data))
            is CloudApiResult.SessionRevoked -> res
            is CloudApiResult.VaultLocked -> res
            is CloudApiResult.Cooldown -> res
            is CloudApiResult.NetworkError -> res
            is CloudApiResult.HttpError -> res
        }
    }

    suspend fun queryValleyCharge(
        latitude: Double? = null,
        longitude: Double? = null,
        month: Int? = null,
        coordType: Int? = null
    ): CloudApiResult<JsonObject> = executeJsonRequest(
        method = "POST",
        fullUrl = "$validatedBaseUrl$PATH_CHARGE_VALLEY",
        body = buildJsonObject {
            latitude?.let { put("latitude", it) }
            longitude?.let { put("longitude", it) }
            month?.let { put("month", it) }
            coordType?.let { put("coord_type", it) }
        },
        authenticated = true
    )

    suspend fun saveBookingCharge(
        config: BookingChargeConfig,
        confirmAck: Boolean = true
    ): CloudApiResult<JsonObject> = executeJsonRequest(
        method = "POST",
        fullUrl = "$validatedBaseUrl$PATH_CHARGE_BOOKING",
        body = buildJsonObject {
            put("enabled", config.enabled)
            put("start_time", config.startTime)
            put("end_time", config.endTime)
            put("priority_to_soc", config.priorityToSoc)
            put("repeat", config.repeat)
            put("group_id", config.groupId)
            put("confirm_ack", confirmAck)
        },
        authenticated = true
    )

    internal suspend fun fetchVehicleNotices(): CloudApiResult<VehicleNotices> {
        val result = executeJsonRequest(
            method = "POST", fullUrl = "$validatedBaseUrl/api/account/vehicle/notices", authenticated = true
        )
        return when (result) {
            is CloudApiResult.Success -> CloudApiResult.Success(parseVehicleSnapshot(result.data).vehicleNotices())
            is CloudApiResult.HttpError -> result
            is CloudApiResult.SessionRevoked -> result
            is CloudApiResult.VaultLocked -> result
            is CloudApiResult.NetworkError -> result
            is CloudApiResult.Cooldown -> result
        }
    }

    suspend fun fetchTrips(pageNum: Int = 1, pageSize: Int = 20): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_VEHICLE_TRIPS",
            body = buildJsonObject {
                put("page_num", pageNum)
                put("page_size", pageSize)
            },
            authenticated = true
        )

    suspend fun fetchTrackpoints(tripId: String, tripReportTime: String = ""): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_VEHICLE_TRACKPOINTS",
            body = buildJsonObject {
                put("trip_id", tripId)
                put("trip_report_time", tripReportTime)
            },
            authenticated = true
        )

    suspend fun fetchChargingRecords(pageNum: Int = 1, pageSize: Int = 20): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_VEHICLE_CHARGING",
            body = buildJsonObject {
                put("page_num", pageNum)
                put("page_size", pageSize)
            },
            authenticated = true
        )

    suspend fun executeRemoteControl(
        action: String,
        params: Map<String, JsonElement> = emptyMap(),
        confirmAck: Boolean = false,
        pinCode: String = ""
    ): CloudApiResult<JsonObject> {
        if (pinCode.isNotEmpty()) SecretMasker.register(pinCode)
        val res = executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_CONTROL_EXECUTE",
            body = buildJsonObject {
                put("action", action)
                put("params", JsonObject(params))
                put("confirm_ack", confirmAck)
                if (pinCode.isNotEmpty()) put("pin_code", pinCode)
            },
            authenticated = true
        )
        if (res is CloudApiResult.Success && res.data["ok"]?.jsonPrimitive?.booleanOrNull != false) {
            recordOptimisticStateForAction(action, params)
        }
        return res
    }

    suspend fun pollRemoteControl(sessionId: String): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_CONTROL_POLL",
            body = buildJsonObject { put("session_id", sessionId) },
            authenticated = true
        )

    suspend fun saveDeparturePlan(
        plan: DeparturePlanConfig,
        confirmAck: Boolean = false
    ): CloudApiResult<JsonObject> = executeJsonRequest(
        method = "POST",
        fullUrl = "$validatedBaseUrl$PATH_DEPARTURE_PLAN",
        body = buildJsonObject {
            put("enabled", plan.enabled)
            put("mode", plan.mode)
            put("time", plan.time)
            put("days", buildJsonArray { plan.days.forEach { add(JsonPrimitive(it)) } })
            put("ac_enabled", plan.acEnabled)
            put("ac_mode", plan.acMode)
            put("temperature", plan.temperature)
            put("duration_min", plan.durationMin)
            put("battery_warm", plan.batteryWarm)
            put("seat_heat_driver_level", plan.seatHeatDriverLevel)
            put("seat_heat_passenger_level", plan.seatHeatPassengerLevel)
            put("seat_vent_driver_level", plan.seatVentDriverLevel)
            put("seat_vent_passenger_level", plan.seatVentPassengerLevel)
            put("steering_heat", plan.steeringHeat)
            put("defrost", plan.defrost)
            put("cabin_ventilation", plan.cabinVentilation)
            put("notify_on_run", plan.notifyOnRun)
            put("confirm_ack", confirmAck)
        },
        authenticated = true
    )

    suspend fun updateCloudSettings(update: CloudSettingsUpdate): CloudApiResult<JsonObject> {
        update.emailPassword?.takeIf { it.isNotEmpty() }?.let { SecretMasker.register(it) }
        update.barkKey?.takeIf { it.isNotEmpty() }?.let { SecretMasker.register(it) }
        update.feishuWebhook?.takeIf { it.isNotEmpty() }?.let { SecretMasker.register(it) }
        update.dingtalkWebhook?.takeIf { it.isNotEmpty() }?.let { SecretMasker.register(it) }
        update.wecomWebhook?.takeIf { it.isNotEmpty() }?.let { SecretMasker.register(it) }
        return executeJsonRequest(
            method = "PUT",
            fullUrl = "$validatedBaseUrl$PATH_SETTINGS",
            body = update.toJsonObject(),
            authenticated = true
        )
    }

    suspend fun runNow(): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_RUN_NOW",
            body = EMPTY_JSON_OBJECT,
            authenticated = true
        )

    suspend fun statusCheck(): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_STATUS_CHECK",
            body = EMPTY_JSON_OBJECT,
            authenticated = true
        )

    suspend fun startRemoteControlDisclaimer(): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_CONTROL_DISCLAIMER_START",
            body = EMPTY_JSON_OBJECT,
            authenticated = true
        )

    suspend fun acceptRemoteControlDisclaimer(
        version: String,
        accepted: Boolean = true
    ): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_CONTROL_DISCLAIMER_ACCEPT",
            body = buildJsonObject {
                put("version", version)
                put("accepted", accepted)
            },
            authenticated = true
        )

    suspend fun runDeparturePlanNow(confirmAck: Boolean = true): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_DEPARTURE_PLAN_RUN_NOW",
            body = buildJsonObject { put("confirm_ack", confirmAck) },
            authenticated = true
        )

    suspend fun checkCoupons(): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_COUPONS_CHECK",
            body = EMPTY_JSON_OBJECT,
            authenticated = true
        )

    suspend fun claimCoupons(): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_COUPONS_CLAIM",
            body = EMPTY_JSON_OBJECT,
            authenticated = true
        )

    suspend fun listMobileDevices(): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "GET",
            fullUrl = "$validatedBaseUrl$PATH_MOBILE_DEVICES",
            authenticated = true,
            includeVaultHeader = false
        )

    suspend fun revokeMobileDevice(deviceId: String): CloudApiResult<JsonObject> {
        val cleanId = deviceId.trim()
        require(DEVICE_ID_REGEX.matches(cleanId)) {
            "deviceId 格式非法"
        }
        return executeJsonRequest(
            method = "DELETE",
            fullUrl = "$validatedBaseUrl$PATH_MOBILE_DEVICES/$cleanId",
            authenticated = true,
            includeVaultHeader = false
        )
    }

    suspend fun testCloudNotify(): CloudApiResult<JsonObject> =
        executeJsonRequest(
            method = "POST",
            fullUrl = "$validatedBaseUrl$PATH_TEST_NOTIFY",
            body = EMPTY_JSON_OBJECT,
            authenticated = true
        )

    suspend fun fetchCloudLogs(limit: Int = 30): CloudApiResult<JsonObject> {
        val safeLimit = limit.coerceIn(1, 100)
        return executeJsonRequest(
            method = "GET",
            fullUrl = "$validatedBaseUrl$PATH_ACCOUNT_LOGS?limit=$safeLimit",
            authenticated = true,
            includeVaultHeader = false
        )
    }

    /**
     * Applies any active 15-second optimistic state overlay (lock/unlock, trunk, climate, charging, health charge)
     * so stale server snapshots do not cause UI flicker right after a command succeeds.
     */
    fun applyOptimisticOverlay(snapshot: VehicleSnapshot): VehicleSnapshot {
        val now = clockMs()
        if (now >= optimisticExpiresAtMs) {
            optimisticLockState = null
            optimisticTrunkOpen = null
            optimisticAcOn = null
            optimisticChargingState = null
            optimisticHealthCharging = null
            optimisticTargetSoc = null
            optimisticWindowsOpenCount = null
            optimisticSteeringHeat = null
            optimisticDefrost = null
            optimisticCabinVent = null
            optimisticRapidWarm = null
            optimisticRapidCool = null
            optimisticSeatHeatLevel = null
            optimisticSeatVentLevel = null
            return snapshot
        }
        if (
            optimisticLockState == null &&
            optimisticTrunkOpen == null &&
            optimisticAcOn == null &&
            optimisticChargingState == null &&
            optimisticHealthCharging == null &&
            optimisticTargetSoc == null &&
            optimisticWindowsOpenCount == null &&
            optimisticSteeringHeat == null &&
            optimisticDefrost == null &&
            optimisticCabinVent == null &&
            optimisticRapidWarm == null &&
            optimisticRapidCool == null &&
            optimisticSeatHeatLevel == null &&
            optimisticSeatVentLevel == null
        ) {
            return snapshot
        }
        val curStatus = snapshot.gricVehicleStatus ?: VehicleGricStatus()
        var nextSec = curStatus.security
        optimisticLockState?.let { nextSec = nextSec.copy(centralLocked = it) }
        optimisticTrunkOpen?.let { nextSec = nextSec.copy(trunkOpen = it, trunkLocked = !it) }
        optimisticWindowsOpenCount?.let { nextSec = nextSec.copy(windowsOpenCount = it) }
        var nextClimate = curStatus.climate
        optimisticAcOn?.let { nextClimate = nextClimate.copy(acOn = it, preClimateActive = it) }
        optimisticSteeringHeat?.let { nextClimate = nextClimate.copy(steeringHeatActive = it) }
        optimisticDefrost?.let { nextClimate = nextClimate.copy(defrostActive = it) }
        optimisticCabinVent?.let { nextClimate = nextClimate.copy(cabinVentActive = it) }
        optimisticRapidWarm?.let { nextClimate = nextClimate.copy(rapidWarmActive = it) }
        optimisticRapidCool?.let { nextClimate = nextClimate.copy(rapidCoolActive = it) }
        optimisticSeatHeatLevel?.let { lvl ->
            nextClimate = nextClimate.copy(
                seatHeatActive = lvl > 0,
                seatHeatLevel = lvl.toString(),
                seatVentActive = if (lvl > 0) false else nextClimate.seatVentActive
            )
        }
        optimisticSeatVentLevel?.let { lvl ->
            nextClimate = nextClimate.copy(
                seatVentActive = lvl > 0,
                seatVentLevel = lvl.toString(),
                seatHeatActive = if (lvl > 0) false else nextClimate.seatHeatActive
            )
        }
        var nextCharging = curStatus.charging
        optimisticChargingState?.let { nextCharging = nextCharging.withChargingCommand(it) }
        optimisticHealthCharging?.let { nextCharging = nextCharging.copy(healthChargingActive = it) }
        optimisticTargetSoc?.let { nextCharging = nextCharging.copy(targetSoc = it) }
        return snapshot.copy(
            gricVehicleStatus = curStatus.copy(
                security = nextSec,
                climate = nextClimate,
                charging = nextCharging
            )
        )
    }

    internal suspend fun executeOutboundGetForTest(fullUrl: String): CloudApiResult<JsonObject> =
        executeJsonRequest(method = "GET", fullUrl = fullUrl, authenticated = true)

    private fun recordOptimisticStateForAction(action: String, params: Map<String, JsonElement> = emptyMap()) {
        val norm = action.trim().lowercase()
        var touched = true
        when (norm) {
            "lock_doors", "door_lock", "lock" -> optimisticLockState = true
            "unlock_doors", "door_unlock", "unlock" -> optimisticLockState = false
            "unlock_trunk" -> optimisticTrunkOpen = true
            "lock_trunk" -> optimisticTrunkOpen = false
            "close_windows" -> optimisticWindowsOpenCount = 0
            "vent_windows", "open_windows" -> optimisticWindowsOpenCount = 4
            "climate_start" -> optimisticAcOn = true
            "climate_stop" -> {
                optimisticAcOn = false
                optimisticRapidWarm = false
                optimisticRapidCool = false
            }
            "steering_heat" -> optimisticSteeringHeat = (params["enable"] as? JsonPrimitive)?.booleanOrNull ?: true
            "defrost" -> optimisticDefrost = (params["enable"] as? JsonPrimitive)?.booleanOrNull ?: true
            "cabin_ventilation" -> optimisticCabinVent = (params["enable"] as? JsonPrimitive)?.booleanOrNull ?: true
            "rapid_warm" -> {
                val on = (params["enable"] as? JsonPrimitive)?.booleanOrNull ?: true
                optimisticRapidWarm = on
                if (on) {
                    optimisticRapidCool = false
                    optimisticAcOn = true
                }
            }
            "rapid_cool" -> {
                val on = (params["enable"] as? JsonPrimitive)?.booleanOrNull ?: true
                optimisticRapidCool = on
                if (on) {
                    optimisticRapidWarm = false
                    optimisticAcOn = true
                }
            }
            "seat_heat" -> if ((params["seat"] as? JsonPrimitive)?.contentOrNull == "passenger") {
                touched = false
            } else {
                val lvl = (params["level"] as? JsonPrimitive)?.intOrNull?.coerceIn(0, 3) ?: 0
                optimisticSeatHeatLevel = lvl
                if (lvl > 0) optimisticSeatVentLevel = 0
            }
            "seat_ventilation" -> if ((params["seat"] as? JsonPrimitive)?.contentOrNull == "passenger") {
                touched = false
            } else {
                val lvl = (params["level"] as? JsonPrimitive)?.intOrNull?.coerceIn(0, 3) ?: 0
                optimisticSeatVentLevel = lvl
                if (lvl > 0) optimisticSeatHeatLevel = 0
            }
            "charge_start" -> optimisticChargingState = true
            "charge_stop" -> optimisticChargingState = false
            "health_charge_start" -> optimisticHealthCharging = true
            "health_charge_stop" -> optimisticHealthCharging = false
            "charge_target_soc" -> {
                val s = (params["soc"] as? JsonPrimitive)?.intOrNull
                if (s != null && s in 50..100) optimisticTargetSoc = s else touched = false
            }
            else -> touched = false
        }
        if (touched) {
            optimisticExpiresAtMs = clockMs() + OPTIMISTIC_OVERLAY_TTL_MS
        }
    }

    private fun buildOutboundUrlGuardInterceptor(): Interceptor = Interceptor { chain ->
        val url = chain.request().url
        val origin = buildString {
            append(url.scheme).append("://")
            val host = url.host
            if (host.contains(':') && !host.startsWith('[')) {
                append('[').append(host).append(']')
            } else {
                append(host)
            }
            if (url.port != okhttp3.HttpUrl.defaultPort(url.scheme)) {
                append(':').append(url.port)
            }
        }
        try {
            MobileLinkCrypto.validateServerBaseUrl(origin)
        } catch (exc: IllegalArgumentException) {
            throw IOException(SecretMasker.redact(exc.message ?: "拦截非法外发地址"), exc)
        }
        chain.proceed(chain.request())
    }

    private suspend fun executeJsonRequest(
        method: String,
        fullUrl: String,
        body: JsonObject? = null,
        authenticated: Boolean,
        includeVaultHeader: Boolean = true
    ): CloudApiResult<JsonObject> = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder()
            .url(fullUrl)
            .header("Accept", "application/json")

        if (authenticated) {
            val token = currentDeviceToken
            if (!token.startsWith(MobileLinkCrypto.DEVICE_TOKEN_PREFIX)) {
                return@withContext CloudApiResult.SessionRevoked("缺少有效的设备联动令牌，请重新绑定或验证")
            }
            reqBuilder.header("Authorization", "Bearer $token")
            if (includeVaultHeader && currentVaultToken.isNotEmpty()) {
                reqBuilder.header(HEADER_VAULT, currentVaultToken)
            }
        }

        when (method.uppercase()) {
            "GET" -> reqBuilder.get()
            "DELETE" -> if (body != null) {
                reqBuilder.delete(json.encodeToString(body).toRequestBody(JSON_MEDIA_TYPE))
            } else {
                reqBuilder.delete()
            }
            "PUT" -> reqBuilder.put(json.encodeToString(body ?: EMPTY_JSON_OBJECT).toRequestBody(JSON_MEDIA_TYPE))
            else -> reqBuilder.post(json.encodeToString(body ?: EMPTY_JSON_OBJECT).toRequestBody(JSON_MEDIA_TYPE))
        }

        try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val rawText = resp.body?.string().orEmpty()
                val parsedObj = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull()
                if (resp.isSuccessful) {
                    if (rawText.isNotBlank() && parsedObj == null) {
                        return@withContext CloudApiResult.HttpError(
                            resp.code,
                            "invalid_json",
                            "服务端返回非 JSON 对象响应"
                        )
                    }
                    return@withContext CloudApiResult.Success(parsedObj ?: EMPTY_JSON_OBJECT)
                }
                val errCode = parsedObj?.get("code")?.jsonPrimitive?.contentOrNull.orEmpty()
                val rawMsg = parsedObj?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: parsedObj?.get("detail")?.let { d -> (d as? JsonPrimitive)?.contentOrNull }
                    ?: "HTTP ${resp.code}"
                val safeMsg = SecretMasker.redact(rawMsg)

                when {
                    resp.code == 401 && errCode == "session_revoked" ->
                        CloudApiResult.SessionRevoked(safeMsg)
                    resp.code == 403 && errCode == "vault_locked" ->
                        CloudApiResult.VaultLocked(safeMsg)
                    resp.code == 429 && (errCode == "manual_cooldown" || errCode == "remote_control_rate_limited") -> {
                        val retryAfter = (parsedObj?.get("detail") as? JsonObject)
                            ?.get("retry_after")?.jsonPrimitive?.intOrNull ?: 0
                        CloudApiResult.Cooldown(retryAfterSec = retryAfter, message = safeMsg)
                    }
                    else -> CloudApiResult.HttpError(resp.code, errCode, safeMsg)
                }
            }
        } catch (exc: IOException) {
            CloudApiResult.NetworkError(SecretMasker.redact(exc.message ?: "网络连接失败"))
        } catch (exc: Exception) {
            CloudApiResult.NetworkError(SecretMasker.redact(exc.message ?: "请求异常"))
        }
    }

    internal fun parseVehicleSnapshot(root: JsonObject): VehicleSnapshot {
        val snap = (root["snapshot"] as? JsonObject) ?: root
        val checkedAt = snap.str("checked_at", "checkedAtIso")
            .ifEmpty { root.str("checked_at", "checkedAtIso") }
        val ok = snap["ok"]?.jsonPrimitive?.booleanOrNull
            ?: (root["outcome_kind"]?.jsonPrimitive?.contentOrNull == "success")
        val gricObj = snap["gric"] as? JsonObject
        val statusObj = (gricObj?.get("vehicle_status") as? JsonObject)
            ?: (snap["gricVehicleStatus"] as? JsonObject)
            ?: (snap["vehicle_status"] as? JsonObject)

        val vehiclesArr = snap["vehicles"] as? JsonArray
        val directVehicles = vehiclesArr?.mapNotNull { elem ->
            val o = elem as? JsonObject ?: return@mapNotNull null
            DirectVehicleInfo(
                vin = o.str("vin"),
                vinMasked = o.str("vin_masked", "vinMasked"),
                plateNo = o.str("plate_no", "plateNo"),
                plateMasked = o.str("plate_masked", "plateMasked"),
                vehicleTypeName = o.str("vehicle_type_name", "vehicleTypeName"),
                saleVersionName = o.str("sale_version_name", "saleVersionName"),
                colorName = o.str("color_name", "colorName"),
                itemName = o.str("item_name", "itemName")
            )
        }.orEmpty()

        val parsedGricStatus = statusObj?.let { s ->
            val energyObj = s["energy"] as? JsonObject
            val chargingObj = s["charging"] as? JsonObject
            val securityObj = s["security"] as? JsonObject
            val tiresObj = s["tires"] as? JsonObject
            val climateObj = s["climate"] as? JsonObject
            val maintObj = s["maintenance"] as? JsonObject
            val posObj = s["position"] as? JsonObject

            VehicleGricStatus(
                energy = VehicleEnergyStatus(
                    socPct = energyObj?.dbl("soc_pct", "socPct"),
                    evRangeKm = energyObj?.dbl("ev_range_km", "evRangeKm"),
                    evRange100Km = energyObj?.dbl("ev_range_100_km", "evRange100Km"),
                    evRange20Km = energyObj?.dbl("ev_range_20_km", "evRange20Km"),
                    fuelLevelPct = energyObj?.dbl("fuel_level_pct", "fuelLevelPct"),
                    fuelLevelL = energyObj?.dbl("fuel_level_l", "fuelLevelL"),
                    fuelRangeKm = energyObj?.dbl("fuel_range_km", "fuelRangeKm"),
                    totalRangeKm = energyObj?.dbl("total_range_km", "totalRangeKm"),
                    odometerKm = energyObj?.dbl("odometer_km", "odometerKm"),
                    evOdometerKm = energyObj?.dbl("ev_odometer_km", "evOdometerKm"),
                    avgPowerConsumption = energyObj?.dbl("avg_power_consumption", "avgPowerConsumption"),
                    battery12v = energyObj?.dbl("battery_12v", "battery12v"),
                    hvBatteryTempC = energyObj?.dbl("hv_battery_temp_c", "hvBatteryTempC"),
                    hvBatteryVoltage = energyObj?.dbl("hv_battery_voltage", "hvBatteryVoltage"),
                    sohPct = energyObj?.dbl("soh_pct", "sohPct"),
                    batteryTempSmartC = energyObj?.dbl("battery_temp_smart_c", "batteryTempSmartC"),
                    chargeMode = energyObj?.strOrNull("charge_mode", "chargeMode"),
                    chargeLidStatus = energyObj?.strOrNull("charge_lid_status", "chargeLidStatus"),
                    discharging = energyObj?.bool("discharging")
                ),
                charging = VehicleChargingStatus(
                    status = chargingObj?.strOrNull("status"),
                    isCharging = chargingObj?.bool("is_charging", "isCharging"),
                    isPluggedIn = chargingObj?.bool("is_plugged_in", "isPluggedIn"),
                    isScheduledCharging = chargingObj?.bool("is_scheduled_charging", "isScheduledCharging"),
                    chargePhaseCode = chargingObj?.str("charge_phase_code", "chargePhaseCode").orEmpty(),
                    chargeStatusLabel = chargingObj?.str("charge_status_label", "chargeStatusLabel").orEmpty(),
                    chargerConnectionStatus = chargingObj?.strOrNull("charger_connection_status", "chargerConnectionStatus"),
                    dcConnectStatus = chargingObj?.strOrNull("dc_connect_status", "dcConnectStatus"),
                    chargeSts = chargingObj?.strOrNull("charge_sts", "chargeSts"),
                    healthChargingActive = chargingObj?.bool("health_charging_active", "healthChargingActive"),
                    healthChargingSupported = chargingObj?.bool("health_charging_supported", "healthChargingSupported"),
                    targetSoc = chargingObj?.int("target_soc", "targetSoc"),
                    bookingEnabled = chargingObj?.bool("booking_enabled", "bookingEnabled"),
                    bookingGroupId = chargingObj?.int("booking_group_id", "bookingGroupId"),
                    bookingPriorityToSoc = chargingObj?.bool("priority_to_soc", "priorityToSoc"),
                    bookingRepeat = chargingObj?.bool("booking_repeat", "bookingRepeat"),
                    scheduledStart = chargingObj?.str("scheduled_start", "scheduledStart").orEmpty(),
                    scheduledEnd = chargingObj?.str("scheduled_end", "scheduledEnd").orEmpty(),
                    powerKw = chargingObj?.dbl("power_kw", "powerKw"),
                    timeToFullMin = chargingObj?.int("time_to_full_min", "timeToFullMin")
                ),
                security = VehicleSecurityStatus(
                    centralLocked = securityObj?.bool("central_locked", "centralLocked"),
                    engineRunning = securityObj?.bool("engine_running", "engineRunning"),
                    electricParkBrake = securityObj?.bool("electric_park_brake", "electricParkBrake"),
                    speedKmh = securityObj?.dbl("speed_kmh", "speedKmh"),
                    gearLabel = securityObj?.strOrNull("gear_label", "gearLabel"),
                    isDriving = securityObj?.bool("is_driving", "isDriving"),
                    doorsOpenCount = securityObj?.int("doors_open_count", "doorsOpenCount") ?: 0,
                    windowsOpenCount = securityObj?.int("windows_open_count", "windowsOpenCount") ?: 0,
                    trunkOpen = securityObj?.bool("trunk_open", "trunkOpen"),
                    trunkLocked = securityObj?.bool("trunk_locked", "trunkLocked"),
                    hoodOpen = securityObj?.bool("hood_open", "hoodOpen"),
                    sunroofOpen = securityObj?.bool("sunroof_open", "sunroofOpen"),
                    doors = securityObj?.strMap("doors").orEmpty(),
                    doorLocks = securityObj?.strMap("door_locks", "doorLocks").orEmpty(),
                    doorPositions = securityObj?.strMap("door_positions", "doorPositions").orEmpty(),
                    slideDoorLeft = securityObj?.strOrNull("slide_door_left", "slideDoorLeft"),
                    slideDoorRight = securityObj?.strOrNull("slide_door_right", "slideDoorRight"),
                    windows = securityObj?.strMap("windows").orEmpty()
                ),
                tires = VehicleTiresStatus(
                    fl = parseTire(tiresObj?.get("fl") as? JsonObject),
                    fr = parseTire(tiresObj?.get("fr") as? JsonObject),
                    rl = parseTire(tiresObj?.get("rl") as? JsonObject),
                    rr = parseTire(tiresObj?.get("rr") as? JsonObject)
                ),
                climate = VehicleClimateStatus(
                    interiorTempC = climateObj?.dbl("interior_temp_c", "interiorTempC"),
                    exteriorTempC = climateObj?.dbl("exterior_temp_c", "exteriorTempC"),
                    interiorHumidityPct = climateObj?.dbl("interior_humidity_pct", "interiorHumidityPct"),
                    acOn = climateObj?.bool("ac_on", "acOn"),
                    pm25 = climateObj?.dbl("pm25"),
                    aqi = climateObj?.dbl("aqi"),
                    preClimateActive = climateObj?.bool("pre_climate_active", "preClimateActive"),
                    defrostActive = climateObj?.bool("defrost_active", "defrostActive"),
                    rapidWarmActive = climateObj?.bool("rapid_warm_active", "rapidWarmActive"),
                    rapidCoolActive = climateObj?.bool("rapid_cool_active", "rapidCoolActive"),
                    cabinVentActive = climateObj?.bool("cabin_vent_active", "cabinVentActive"),
                    seatHeatActive = climateObj?.bool("seat_heat_active", "seatHeatActive"),
                    seatHeatLevel = climateObj?.strOrNull("seat_heat_level", "seatHeatLevel"),
                    seatVentActive = climateObj?.bool("seat_vent_active", "seatVentActive"),
                    seatVentLevel = climateObj?.strOrNull("seat_vent_level", "seatVentLevel"),
                    steeringHeatActive = climateObj?.bool("steering_heat_active", "steeringHeatActive"),
                    sunroofPos = climateObj?.strOrNull("sunroof_pos", "sunroofPos"),
                    sunshade = climateObj?.strOrNull("sunshade"),
                    fragranceLevel = climateObj?.strOrNull("fragrance_level", "fragranceLevel"),
                    windowPositions = climateObj?.strMap("window_positions", "windowPositions").orEmpty()
                ),
                maintenance = VehicleMaintenanceStatus(
                    distanceToServiceKm = maintObj?.dbl("distance_to_service_km", "distanceToServiceKm"),
                    daysToService = maintObj?.int("days_to_service", "daysToService"),
                    oilHealthPct = maintObj?.dbl("oil_health_pct", "oilHealthPct"),
                    oilLevelStatus = maintObj?.strOrNull("oil_level_status", "oilLevelStatus"),
                    oilPressureStatus = maintObj?.strOrNull("oil_pressure_status", "oilPressureStatus"),
                    oilTempC = maintObj?.dbl("oil_temp_c", "oilTempC"),
                    brakeFluidStatus = maintObj?.strOrNull("brake_fluid_status", "brakeFluidStatus"),
                    washerFluidStatus = maintObj?.strOrNull("washer_fluid_status", "washerFluidStatus"),
                    coolantLevel = maintObj?.strOrNull("coolant_level", "coolantLevel"),
                    coolantTempC = maintObj?.dbl("coolant_temp_c", "coolantTempC"),
                    serviceWarning = maintObj?.strOrNull("service_warning", "serviceWarning"),
                    highBeam = maintObj?.bool("high_beam", "highBeam"),
                    lowBeam = maintObj?.bool("low_beam", "lowBeam")
                ),
                position = VehiclePositionStatus(
                    located = posObj?.bool("located") ?: false,
                    latitude = posObj?.dbl("latitude"),
                    longitude = posObj?.dbl("longitude"),
                    altitude = posObj?.dbl("altitude"),
                    direction = posObj?.dbl("direction"),
                    marsCoordinates = posObj?.bool("mars_coordinates", "marsCoordinates"),
                    updatedAt = posObj?.strOrNull("updated_at", "updatedAt")
                ),
                updatedAt = s.strOrNull("updated_at", "updatedAt")
            )
        }

        val gricStatus = gricObj?.str("status").orEmpty().ifEmpty { snap.str("gricStatus") }
        val gricMessage = gricObj?.str("message").orEmpty().ifEmpty { snap.str("gricMessage") }

        val profileObj = snap["profile"] as? JsonObject
        val countsObj = profileObj?.get("counts") as? JsonObject
        val expObj = (profileObj?.get("expiring_energy") as? JsonObject)
            ?: (profileObj?.get("expiringEnergy") as? JsonObject)
        val parsedProfile = if (profileObj != null) {
            UserProfileInfo(
                displayName = profileObj.str("display_name", "displayName", "nickName", "nickname"),
                brandCode = profileObj.str("brand_code", "brandCode"),
                channelName = profileObj.str("channel_name", "channelName"),
                isCarOwner = profileObj.bool("is_car_owner", "isCarOwner"),
                memberLevel = profileObj.str("member_level", "memberLevel"),
                memberLevelNum = profileObj.int("member_level_num", "memberLevelNum"),
                memberLevelExpireAt = profileObj.str("member_level_expire_at", "memberLevelExpireAt"),
                memberGrowth = profileObj.str("member_growth", "memberGrowth"),
                vehicleIdentify = profileObj.str("vehicle_identify", "vehicleIdentify"),
                counts = ProfileCountsInfo(
                    pointBalance = countsObj?.str("point_balance", "pointBalance").orEmpty(),
                    growth = countsObj?.int("growth"),
                    couponCount = countsObj?.int("coupon_count", "couponCount"),
                    medalCount = countsObj?.int("medal_count", "medalCount"),
                    collectionCount = countsObj?.int("collection_count", "collectionCount"),
                    focusCount = countsObj?.int("focus_count", "focusCount"),
                    fansCount = countsObj?.int("fans_count", "fansCount"),
                    publishCount = countsObj?.int("publish_count", "publishCount")
                ),
                expiringEnergy = ExpiringEnergyInfo(
                    point = expObj?.int("point"),
                    expiredDate = expObj?.strOrNull("expired_date", "expiredDate")
                ),
                mobile = profileObj.str("mobile"),
                email = profileObj.str("email"),
                realName = profileObj.str("real_name", "realName")
            )
        } else {
            UserProfileInfo()
        }

        val extDirect = ((snap["extended_direct"] as? JsonObject)
            ?: (snap["extendedDirect"] as? JsonObject))?.toMap().orEmpty()
        val extGric = ((gricObj?.get("extended") as? JsonObject)
            ?: (snap["extended_gric"] as? JsonObject)
            ?: (snap["extendedGric"] as? JsonObject))?.toMap().orEmpty()
        val endpoints = (snap["endpoint_statuses"] ?: snap["endpointStatuses"]) as? JsonObject
        val noticeStatuses = listOf("gric_car_message_list", "gric_sentinel_events").mapNotNull { key ->
            val result = endpoints?.get(key) as? JsonObject ?: return@mapNotNull null
            val success = (result["ok"] as? JsonPrimitive)?.booleanOrNull ?: return@mapNotNull null
            key to EndpointCallStatus(ok = success)
        }.toMap()

        val gricVehiclesArr = (gricObj?.get("vehicles") as? JsonArray) ?: (snap["gricVehicles"] as? JsonArray)
        val parsedGricVehicles = gricVehiclesArr?.mapNotNull { el ->
            parseGricVehicleSummary(el as? JsonObject)
        }.orEmpty()
        val parsedGricDetail = parseGricVehicleSummary(
            (gricObj?.get("vehicle_detail") as? JsonObject) ?: (snap["gricVehicleDetail"] as? JsonObject)
        )

        return VehicleSnapshot(
            ok = ok,
            checkedAtIso = checkedAt,
            errorKind = snap.str("error_kind", "errorKind"),
            errorMessage = SecretMasker.redact(snap.str("error_message", "errorMessage")),
            profile = parsedProfile,
            vehicles = directVehicles,
            extendedDirect = extDirect,
            gricStatus = gricStatus,
            gricMessage = gricMessage,
            gricVehicles = parsedGricVehicles,
            gricVehicleDetail = parsedGricDetail,
            gricVehicleStatus = parsedGricStatus,
            unreadCarMessages = gricObj?.int("unread_car_messages", "unreadCarMessages"),
            jwtExpiresInSec = gricObj?.long("jwt_expires_in_sec", "jwtExpiresInSec"),
            extendedGric = extGric,
            endpointStatuses = noticeStatuses
        )
    }

    private fun parseGricVehicleSummary(o: JsonObject?): GricVehicleSummary? {
        if (o == null) return null
        return GricVehicleSummary(
            vin = o.str("vin"),
            vinMasked = o.str("vin_masked", "vinMasked"),
            plateNo = o.str("plate_no", "plateNo"),
            plateMasked = o.str("plate_masked", "plateMasked"),
            modelName = o.str("model_name", "modelName"),
            itemName = o.str("item_name", "itemName"),
            seriesCode = o.str("series_code", "seriesCode"),
            colorName = o.str("color_name", "colorName"),
            defaultCarFlag = o.bool("default_car_flag", "defaultCarFlag") ?: false
        )
    }

    private fun parseTire(obj: JsonObject?): VehicleTireInfo = VehicleTireInfo(
        pressureBar = obj?.dbl("pressure_bar", "pressureBar"),
        pressureKpa = obj?.dbl("pressure_kpa", "pressureKpa"),
        temperatureC = obj?.dbl("temperature_c", "temperatureC"),
        warningStatus = obj?.strOrNull("warning_status", "warningStatus")
    )

    private fun JsonObject.str(vararg keys: String): String = strOrNull(*keys).orEmpty()
    private fun JsonObject.strOrNull(vararg keys: String): String? {
        for (k in keys) {
            val v = this[k]?.jsonPrimitive?.contentOrNull
            if (v != null) return v
        }
        return null
    }
    private fun JsonObject.dbl(vararg keys: String): Double? {
        for (k in keys) {
            val v = this[k]?.jsonPrimitive?.doubleOrNull
            if (v != null) return v
        }
        return null
    }
    private fun JsonObject.int(vararg keys: String): Int? {
        for (k in keys) {
            val v = this[k]?.jsonPrimitive?.intOrNull
            if (v != null) return v
        }
        return null
    }
    private fun JsonObject.long(vararg keys: String): Long? {
        for (k in keys) {
            val v = this[k]?.jsonPrimitive?.longOrNull
            if (v != null) return v
        }
        return null
    }
    private fun JsonObject.bool(vararg keys: String): Boolean? {
        for (k in keys) {
            val v = this[k]?.jsonPrimitive?.booleanOrNull
            if (v != null) return v
        }
        return null
    }
    private fun JsonObject.strMap(vararg keys: String): Map<String, String?> {
        for (k in keys) {
            val obj = this[k] as? JsonObject
            if (obj != null) {
                return obj.mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull }
            }
        }
        return emptyMap()
    }

    companion object {
        const val HEADER_VAULT: String = "X-CloudCheck-Vault"
        const val OPTIMISTIC_OVERLAY_TTL_MS: Long = 15_000L

        const val PATH_LINK_CLAIM: String = "/api/public/mobile-link/claim"
        const val PATH_LINK_REAUTH: String = "/api/public/mobile-link/reauth"
        const val PATH_VAULT_UNLOCK: String = "/api/account/vault/unlock"
        const val PATH_ME: String = "/api/account/me"
        const val PATH_SETTINGS: String = "/api/account/settings"
        const val PATH_RUN_NOW: String = "/api/account/run-now"
        const val PATH_STATUS_CHECK: String = "/api/account/status-check"
        const val PATH_VEHICLE_SNAPSHOT: String = "/api/account/vehicle/snapshot"
        const val PATH_VEHICLE_TRIPS: String = "/api/account/vehicle/trips"
        const val PATH_VEHICLE_TRACKPOINTS: String = "/api/account/vehicle/trips/trackpoints"
        const val PATH_VEHICLE_CHARGING: String = "/api/account/vehicle/charging-records"
        const val PATH_CHARGE_VALLEY: String = "/api/account/vehicle/charge/valley"
        const val PATH_CHARGE_BOOKING: String = "/api/account/vehicle/charge/booking"
        const val PATH_CONTROL_DISCLAIMER_START: String = "/api/account/vehicle/control/disclaimer/start"
        const val PATH_CONTROL_DISCLAIMER_ACCEPT: String = "/api/account/vehicle/control/disclaimer/accept"
        const val PATH_CONTROL_EXECUTE: String = "/api/account/vehicle/control/execute"
        const val PATH_CONTROL_POLL: String = "/api/account/vehicle/control/poll"
        const val PATH_DEPARTURE_PLAN: String = "/api/account/vehicle/departure-plan"
        const val PATH_DEPARTURE_PLAN_RUN_NOW: String = "/api/account/vehicle/departure-plan/run-now"
        const val PATH_COUPONS_CHECK: String = "/api/account/coupons/aftersale/check"
        const val PATH_COUPONS_CLAIM: String = "/api/account/coupons/aftersale/claim"
        const val PATH_MOBILE_DEVICES: String = "/api/account/mobile-devices"
        const val PATH_TEST_NOTIFY: String = "/api/account/test-notify"
        const val PATH_ACCOUNT_LOGS: String = "/api/account/logs"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val EMPTY_JSON_OBJECT = JsonObject(emptyMap())
        private val DEVICE_ID_REGEX = Regex("^[A-Za-z0-9_-]{8,64}$")

        fun fromClaimedPayload(
            payload: UnsealedMobileLinkPayload,
            fallbackBaseUrl: String = "",
            httpClient: OkHttpClient = defaultHttpClient(),
            clockMs: () -> Long = System::currentTimeMillis
        ): CloudBackendClient {
            val base = payload.serverBaseUrl.ifBlank { fallbackBaseUrl }
            return CloudBackendClient(
                baseUrl = base,
                deviceToken = payload.deviceToken,
                vaultToken = payload.vaultToken,
                httpClient = httpClient,
                clockMs = clockMs
            )
        }

        fun defaultHttpClient(timeoutSec: Long = 25): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .writeTimeout(timeoutSec, TimeUnit.SECONDS)
                .cookieJar(CookieJar.NO_COOKIES)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
    }
}
