package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.LynkCoClock
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.IOException
import java.net.URLEncoder
import java.time.Clock
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class GricAuthException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

data class GricApiResponse(
    val httpStatus: Int,
    val json: JsonObject,
    val rawText: String = "",
    val serverTimeMs: Long? = null
) {
    val codeStr: String
        get() = (json["code"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    val message: String
        get() = (json["message"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: (json["msg"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: ""

    val dataElement: JsonElement?
        get() = json["data"]?.takeUnless { it is JsonNull }

    fun isOk(): Boolean = GricCrypto.isGricApiOk(json)
}

data class GricVehicleSession(
    val jwt: String,
    val jwtExpireAtSec: Long,
    val favoriteVehicles: List<GricVehicleSummary>,
    val selectedVehicle: GricVehicleSummary?,
    val resolvedBaseUrl: String
)

data class GricSnapshotData(
    val ok: Boolean,
    val status: String,
    val message: String,
    val vehicles: List<GricVehicleSummary>,
    val vehicleDetail: GricVehicleSummary?,
    val vehicleStatus: VehicleGricStatus?,
    val unreadCarMessages: Int?,
    val jwtExpiresInSec: Long?,
    val extendedGric: Map<String, JsonElement>,
    val endpointStatuses: Map<String, EndpointCallStatus>,
    val selectedVehicle: GricVehicleSummary? = null
)

data class GricPagedTripsResult(
    val ok: Boolean,
    val message: String,
    val vin: String,
    val pageNum: Int,
    val pageSize: Int,
    val total: Int?,
    val trips: List<DrivingTripItem>
)

data class GricTrackPointsResult(
    val ok: Boolean,
    val message: String,
    val vin: String,
    val tripId: String,
    val trackPoints: List<DrivingTrackPoint>
)

data class GricPagedChargeRecordsResult(
    val ok: Boolean,
    val message: String,
    val vin: String,
    val pageNum: Int,
    val pageSize: Int,
    val total: Int?,
    val records: List<ChargeRecordItem>
)

data class GricTravelPlanResult(
    val ok: Boolean,
    val message: String,
    val vin: String,
    val endpoint: String
)

enum class ChargeReadMode { DEFAULT, HEALTH, DAILY_V1, ONCE_V1 }

class GricApiClient(
    private val httpClient: OkHttpClient,
    private val sessionProvider: LynkCoSessionProvider,
    private val stateStore: ProtocolStateStore,
    private val baseUrl: String = GricCrypto.GRIC_BASE_URL,
    private val apiBaseUrl: String = GricCrypto.GRIC_API_BASE_URL,
    private val retries: Int = 2,
    private val retryDelayMs: Long = 3_000L,
    private val clock: Clock = Clock.system(LynkCoClock.CHINA_ZONE),
    private val sleepFn: suspend (Long) -> Unit = { delay(it) },
    private val useFixedBaseUrl: Boolean = false,
    internal val engineNowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val jwtMutex = Mutex()

    suspend fun bootstrapSession(
        gricSecret: String,
        lynkcoAppsecret: String = "",
        forceReauth: Boolean = false
    ): GricVehicleSession {
        val cleanedSecret = gricSecret.trim()
        require(cleanedSecret.isNotEmpty()) { "未配置 GRIC_SECRET（gricSecret）" }
        SecretMasker.register(cleanedSecret)
        if (lynkcoAppsecret.isNotBlank()) {
            SecretMasker.register(lynkcoAppsecret.trim())
        }

        val devId = sessionProvider.currentDeviceId().trim()
        var (jwt, expSec) = ensureValidJwt(
            gricSecret = cleanedSecret,
            lynkcoAppsecret = lynkcoAppsecret,
            deviceId = devId,
            forceRefresh = forceReauth
        )

        var favResp: GricApiResponse? = null
        for (attempt in 0..1) {
            try {
                favResp = sendGricRaw(
                    method = "GET",
                    path = EP_GRIC_FAVORITE_VEHICLES,
                    targetBaseUrl = apiBaseUrl,
                    jwt = jwt,
                    gricSecret = cleanedSecret,
                    deviceId = devId,
                    vehicle = null
                )
                break
            } catch (auth: GricAuthException) {
                if (attempt == 0) {
                    val refreshed = ensureValidJwt(
                        gricSecret = cleanedSecret,
                        lynkcoAppsecret = lynkcoAppsecret,
                        deviceId = devId,
                        forceRefresh = true
                    )
                    jwt = refreshed.first
                    expSec = refreshed.second
                    continue
                }
                throw auth
            }
        }

        val response = favResp ?: throw IllegalStateException("favorite-vehicles 未返回响应")
        if (!response.isOk()) {
            val err = SecretMasker.redact(response.message.ifEmpty { response.codeStr }.ifEmpty { "业务返回非成功" })
            throw IllegalStateException("favorite-vehicles 查询失败：$err")
        }

        val favArray = response.dataElement as? JsonArray
        val vehicles = favArray.orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val vin = strField(obj, "vin")
            val plateNo = strField(obj, "plateNo")
            GricVehicleSummary(
                vin = vin,
                vinMasked = GricCrypto.maskVin(vin),
                plateNo = plateNo,
                plateMasked = GricCrypto.maskPlate(plateNo),
                modelName = strField(obj, "modelName"),
                itemName = strField(obj, "itemName"),
                seriesCode = strField(obj, "seriesCode"),
                modelCode = strField(obj, "modelCode"),
                tspFramework = strField(obj, "tspFramework"),
                colorName = strField(obj, "colorName").ifEmpty { strField(obj, "appearanceName") },
                tspHost = strField(obj, "tspHost"),
                tspPlatform = strField(obj, "tspPlatform").ifEmpty { "2" },
                tboxPlatform = strField(obj, "tboxPlatform"),
                tenantId = strField(obj, "tenantId").ifEmpty { "LYNKCO" },
                brandCode = strField(obj, "brandCode").ifEmpty { "LYNKCO" },
                defaultCarFlag = (obj["defaultCarFlag"] as? JsonPrimitive)?.booleanOrNull == true
            )
        }
        val chosen = vehicles.firstOrNull { it.defaultCarFlag } ?: vehicles.firstOrNull()
        val resolvedHost = resolveVehicleBaseUrl(chosen)
        return GricVehicleSession(
            jwt = jwt,
            jwtExpireAtSec = expSec,
            favoriteVehicles = vehicles,
            selectedVehicle = chosen,
            resolvedBaseUrl = resolvedHost
        )
    }

    // Keep the inbox read-only and independent of the full vehicle and profile refresh.
    internal suspend fun fetchVehicleNotices(gricSecret: String, lynkcoAppsecret: String): VehicleNotices {
        val session = bootstrapSession(gricSecret, lynkcoAppsecret)
        if (session.selectedVehicle == null || session.selectedVehicle.vin.isBlank()) {
            return VehicleNotices(message = "暂未获取到绑定车辆，请检查领克账号。")
        }
        val reader = NoticeReader(session, gricSecret.trim(), lynkcoAppsecret, sessionProvider.currentDeviceId().trim())
        suspend fun read(request: suspend () -> GricApiResponse): GricApiResponse? = try {
            request().takeIf { it.isOk() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expired: GricAuthException) {
            throw expired
        } catch (_: Exception) {
            null
        }
        return coroutineScope {
            val events = async { read { reader.alarms(clock.millis()) } }
            val messages = read { reader.messages() }
            val alarms = events.await()
            vehicleNotices(messages?.dataElement, alarms?.dataElement, messages != null, alarms != null, session.selectedVehicle.vin)
        }
    }

    private inner class NoticeReader(
        private val session: GricVehicleSession,
        private val gricSecret: String,
        private val lynkcoAppsecret: String,
        private val deviceId: String
    ) {
        private val chosen = requireNotNull(session.selectedVehicle)

        private suspend fun read(path: String, query: String, fallbackBody: String) =
            requestReadFlexibleWithReauth(
                path = path, targetBaseUrl = session.resolvedBaseUrl,
                query = query, fallbackBody = fallbackBody,
                gricSecret = gricSecret, lynkcoAppsecret = lynkcoAppsecret,
                deviceId = deviceId, vehicle = chosen, initialJwt = session.jwt
            )

        suspend fun messages(): GricApiResponse {
            val query = "pageNum=1&pageSize=20"
            val body = """{"pageNum":1,"pageSize":20}"""
            return callWithFallback(
                primary = { read(EP_GRIC_CAR_MESSAGE_LIST_V2, query, body) },
                fallback = { read(EP_GRIC_CAR_MESSAGE_LIST_INDEX, query, body) }
            )
        }

        suspend fun alarms(nowMs: Long): GricApiResponse {
            val start30dMs = nowMs - 30L * 86_400_000L
            val encodedVin = URLEncoder.encode(chosen.vin, "UTF-8")
            val alarmQuery = buildString {
                append("alarmEndTime=").append(nowMs)
                append("&alarmStartTime=").append(start30dMs)
                if (chosen.vin.isNotEmpty()) append("&alarmVin=").append(encodedVin)
                append("&pageNo=1&pageSize=20")
            }
            val alarmFallbackBody = buildJsonObject {
                put("alarmStartTime", start30dMs)
                put("alarmEndTime", nowMs)
                put("pageNo", 1)
                put("pageSize", 20)
                if (chosen.vin.isNotEmpty()) put("alarmVin", chosen.vin)
            }.toString()
            return callWithFallback(
                primary = { read(EP_GRIC_SENTINEL_ALARM_EVENTS_V2, alarmQuery, alarmFallbackBody) },
                fallback = { read(EP_GRIC_SENTINEL_ALARM_EVENTS_V1, alarmQuery, alarmFallbackBody) }
            )
        }
    }

    private suspend fun callWithFallback(
        primary: suspend () -> GricApiResponse,
        fallback: suspend () -> GricApiResponse
    ): GricApiResponse {
        val first = runCatching { primary() }
        if (first.isSuccess && first.getOrThrow().isOk()) {
            return first.getOrThrow()
        }
        val err = first.exceptionOrNull()
        if (err is GricAuthException || err is CancellationException) throw err
        return fallback()
    }

    suspend fun fetchCoreAndExtended(
        gricSecret: String,
        lynkcoAppsecret: String = "",
        includeExtended: Boolean = true,
        previousSnapshot: VehicleSnapshot? = null
    ): GricSnapshotData {
        val cleanedSecret = gricSecret.trim()
        if (cleanedSecret.isEmpty()) {
            return GricSnapshotData(
                ok = true,
                status = "not_configured",
                message = "未配置 GRIC 车联密钥（gricSecret），已采集现有 Token 直连可获取的车辆档案与账户扩展参数；配置后可解锁实时电量/油量、续航、里程、胎压与门窗锁态。",
                vehicles = emptyList(),
                vehicleDetail = null,
                vehicleStatus = null,
                unreadCarMessages = null,
                jwtExpiresInSec = null,
                extendedGric = emptyMap(),
                endpointStatuses = emptyMap()
            )
        }

        val epStatuses = ConcurrentHashMap<String, EndpointCallStatus>()
        return try {
            val session = bootstrapSession(cleanedSecret, lynkcoAppsecret)
            epStatuses["gric_favorite_vehicles"] = EndpointCallStatus(ok = true)
            val nowSec = clock.instant().epochSecond
            val jwtExpiresInSec = if (session.jwtExpireAtSec > 0L) {
                (session.jwtExpireAtSec - nowSec).coerceAtLeast(0L)
            } else {
                null
            }
            val chosen = session.selectedVehicle
            if (chosen == null) {
                return GricSnapshotData(
                    ok = true,
                    status = "ok",
                    message = "GRIC 登录成功，但未查询到绑定车辆。",
                    vehicles = session.favoriteVehicles,
                    vehicleDetail = null,
                    vehicleStatus = null,
                    unreadCarMessages = null,
                    jwtExpiresInSec = jwtExpiresInSec,
                    extendedGric = emptyMap(),
                    endpointStatuses = epStatuses.toMap(),
                    selectedVehicle = null
                )
            }

            val devId = sessionProvider.currentDeviceId().trim()
            val vBase = session.resolvedBaseUrl

            suspend fun callFlex(
                path: String,
                preferredMethod: String = "GET",
                targetBaseUrl: String = vBase,
                query: String = "",
                body: String = "",
                fallbackQuery: String = "",
                fallbackBody: String = "{}"
            ): GricApiResponse {
                return requestReadFlexibleWithReauth(
                    path = path,
                    preferredMethod = preferredMethod,
                    targetBaseUrl = targetBaseUrl,
                    query = query,
                    body = body,
                    fallbackQuery = fallbackQuery,
                    fallbackBody = fallbackBody,
                    gricSecret = cleanedSecret,
                    lynkcoAppsecret = lynkcoAppsecret,
                    deviceId = devId,
                    vehicle = chosen,
                    initialJwt = session.jwt
                )
            }


            suspend fun safeExt(epKey: String, block: suspend () -> GricApiResponse): JsonElement? {
                val t0 = System.nanoTime()
                return try {
                    val resp = block()
                    val ms = (System.nanoTime() - t0) / 1_000_000L
                    if (!resp.isOk()) {
                        epStatuses[epKey] = EndpointCallStatus(
                            ok = false,
                            ms = ms,
                            error = formatRespError(resp)
                        )
                        null
                    } else {
                        epStatuses[epKey] = EndpointCallStatus(ok = true, ms = ms)
                        resp.dataElement ?: JsonNull
                    }
                } catch (e: Exception) {
                    val ms = (System.nanoTime() - t0) / 1_000_000L
                    epStatuses[epKey] = EndpointCallStatus(
                        ok = false,
                        authInvalid = e is GricAuthException,
                        ms = ms,
                        error = SecretMasker.redact(e.message ?: e.toString()).take(140)
                    )
                    null
                }
            }

            val extResults = ConcurrentHashMap<String, JsonElement>()

            val semaphore = Semaphore(6)
            val (detailSummary, vehicleStatus, unreadCount) = coroutineScope {
                val detailJob = async {
                    semaphore.withPermit {
                        val t0 = System.nanoTime()
                        runCatching {
                            val resp = callFlex(EP_GRIC_VEHICLE_DETAIL, "GET", query = "os=1")
                            val ms = (System.nanoTime() - t0) / 1_000_000L
                            if (resp.isOk()) {
                                epStatuses["gric_vehicle_detail"] = EndpointCallStatus(ok = true, ms = ms)
                                val vd = resp.dataElement as? JsonObject ?: buildJsonObject {}
                                val rawPlate = strField(vd, "plateNo").ifEmpty { chosen.plateNo }
                                chosen.copy(
                                    modelName = strField(vd, "modelName").ifEmpty { chosen.modelName },
                                    itemName = strField(vd, "itemName").ifEmpty { chosen.itemName },
                                    seriesCode = strField(vd, "seriesCode").ifEmpty { chosen.seriesCode },
                                    plateNo = rawPlate,
                                    plateMasked = GricCrypto.maskPlate(rawPlate),
                                    colorName = strField(vd, "colorName")
                                        .ifEmpty { strField(vd, "exteriorColorName") }
                                        .ifEmpty { chosen.colorName },
                                    iccid = strField(vd, "iccid"),
                                    imsi = strField(vd, "imsi"),
                                    msisdn = strField(vd, "msisdn"),
                                    tboxId = strField(vd, "tboxId")
                                )
                            } else {
                                epStatuses["gric_vehicle_detail"] = EndpointCallStatus(
                                    ok = false,
                                    ms = ms,
                                    error = formatRespError(resp)
                                )
                                null
                            }
                        }.getOrElse { exc ->
                            val ms = (System.nanoTime() - t0) / 1_000_000L
                            epStatuses["gric_vehicle_detail"] = EndpointCallStatus(
                                ok = false,
                                authInvalid = exc is GricAuthException,
                                ms = ms,
                                error = SecretMasker.redact(exc.message ?: exc.toString()).take(140)
                            )
                            null
                        }
                    }
                }

                val statusJob = async {
                    semaphore.withPermit {
                        val t0 = System.nanoTime()
                        runCatching {
                            val resp = callFlex(EP_GRIC_VEHICLE_STATUS_LATEST, "GET")
                            val ms = (System.nanoTime() - t0) / 1_000_000L
                            if (resp.isOk()) {
                                epStatuses["gric_vehicle_status"] = EndpointCallStatus(ok = true, ms = ms)
                                GricStatusParser.parseGricVehicleStatus(resp.json)
                            } else {
                                epStatuses["gric_vehicle_status"] = EndpointCallStatus(
                                    ok = false,
                                    ms = ms,
                                    error = formatRespError(resp)
                                )
                                null
                            }
                        }.getOrElse { exc ->
                            val ms = (System.nanoTime() - t0) / 1_000_000L
                            epStatuses["gric_vehicle_status"] = EndpointCallStatus(
                                ok = false,
                                authInvalid = exc is GricAuthException,
                                ms = ms,
                                error = SecretMasker.redact(exc.message ?: exc.toString()).take(140)
                            )
                            null
                        }
                    }
                }

                val msgCountJob = async {
                    semaphore.withPermit {
                        val t0 = System.nanoTime()
                        runCatching {
                            val resp = callWithFallback(
                                primary = { callFlex(EP_GRIC_MESSAGE_COUNT_V2, "GET") },
                                fallback = { callFlex(EP_GRIC_MESSAGE_COUNT, "GET") }
                            )
                            val ms = (System.nanoTime() - t0) / 1_000_000L
                            if (resp.isOk()) {
                                epStatuses["gric_message_count"] = EndpointCallStatus(ok = true, ms = ms)
                                val mcData = resp.dataElement
                                when (mcData) {
                                    is JsonObject -> listOf(
                                        "unreadTotal", "unreadCount", "unReadCount", "alarmsTotal", "total", "count"
                                    ).firstNotNullOfOrNull { k ->
                                        (mcData[k] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                                    }
                                    is JsonPrimitive -> mcData.contentOrNull?.toIntOrNull()
                                    else -> null
                                }
                            } else {
                                epStatuses["gric_message_count"] = EndpointCallStatus(
                                    ok = false,
                                    ms = ms,
                                    error = formatRespError(resp)
                                )
                                null
                            }
                        }.getOrElse { exc ->
                            val ms = (System.nanoTime() - t0) / 1_000_000L
                            epStatuses["gric_message_count"] = EndpointCallStatus(
                                ok = false,
                                authInvalid = exc is GricAuthException,
                                ms = ms,
                                error = SecretMasker.redact(exc.message ?: exc.toString()).take(140)
                            )
                            null
                        }
                    }
                }

                val extJobs = if (includeExtended) {
                    val nowMs = clock.instant().toEpochMilli()
                    val start30dMs = nowMs - 30L * 86_400_000L
                    val normDevId = GricCrypto.buildGricDeviceId(devId)
                    val devIdBody = """{"deviceId":"$normDevId"}"""
                    val noticeReader = NoticeReader(session, cleanedSecret, lynkcoAppsecret, devId)
                    val sentinelFilesBody = """{"current":1,"size":20,"pageNo":1,"pageNum":1,"pageSize":20,"startTime":$start30dMs,"endTime":$nowMs}"""
                    val sentinelFilesFbQuery = "current=1&endTime=$nowMs&pageNo=1&pageSize=20&startTime=$start30dMs"

                    val specs: List<Pair<String, suspend () -> GricApiResponse>> = listOf(
                        "gric_power_mode" to { callFlex(EP_GRIC_POWER_MODE) },
                        "gric_widget_status" to { callFlex(EP_GRIC_WIDGET_STATUS) },
                        "gric_capabilities" to { callFlex(EP_GRIC_CAPABILITY_AVAILABLE) },
                        "gric_permissions" to { callFlex(EP_GRIC_PERMISSIONS) },
                        "gric_journal_log_status" to {
                            callFlex(EP_GRIC_JOURNAL_LOG_ON_OFF, preferredMethod = "POST", body = "{}", fallbackQuery = "")
                        },
                        "gric_charge_latest_soc" to { callFlex(EP_GRIC_CHARGE_LATEST_SOC) },
                        "gric_charge_qrvs" to { callFlex(EP_GRIC_VEHICLE_STATUS_QRVS) },
                        "gric_charge_latest_discharge_soc" to { callFlex(EP_GRIC_CHARGE_LATEST_DISCHARGE_SOC) },
                        "gric_charge_plan_new" to {
                            callFlex(EP_GRIC_CHARGE_PLAN_NEW, query = "bizType=1", fallbackBody = """{"bizType":1}""")
                        },
                        "gric_charge_once_plan" to { callFlex(EP_GRIC_CHARGE_ONCE_PLAN) },
                        "gric_charge_booking" to { callFlex(EP_GRIC_CHARGE_BOOKING) },
                        "gric_charge_travel_plan" to {
                            callWithFallback(
                                primary = { callFlex(EP_GRIC_CHARGE_TRAVEL_PLAN_V2) },
                                fallback = { callFlex(EP_GRIC_CHARGE_TRAVEL_PLAN_NEW) }
                            )
                        },
                        "gric_charge_booking_vtm" to { callFlex(EP_GRIC_CHARGE_BOOKING_VTM) },
                        "gric_flow" to {
                            callWithFallback(
                                primary = { callFlex(EP_GRIC_FLOW_QUERY) },
                                fallback = { callFlex(EP_GRIC_FLOW_QUERY_FALLBACK) }
                            )
                        },
                        "gric_ota_version" to { callFlex(EP_GRIC_OTA_VERSION) },
                        "gric_ota_check_app" to { callFlex(EP_GRIC_OTA_CHECK_APP) },
                        "gric_ota_setting" to { callFlex(EP_GRIC_OTA_SETTING) },
                        "gric_car_message_list" to { noticeReader.messages() },
                        "gric_parking_pics" to {
                            callWithFallback(
                                primary = { callFlex(EP_GRIC_SENTINEL_PIC_LIST_V2) },
                                fallback = { callFlex(EP_GRIC_SENTINEL_PIC_LIST_V1) }
                            )
                        },
                        "gric_sentinel_events" to { noticeReader.alarms(nowMs) },
                        "gric_sentinel_photos" to {
                            callFlex(
                                EP_GRIC_SENTINEL_PHOTOS,
                                preferredMethod = "POST",
                                body = """{"current":1,"size":20,"pageNum":1,"pageSize":20,"fileType":["PARKING_PHOTO"]}""",
                                fallbackQuery = "current=1&pageSize=20"
                            )
                        },
                        "gric_sentinel_files" to {
                            callFlex(
                                EP_GRIC_SENTINEL_FILES,
                                preferredMethod = "POST",
                                body = sentinelFilesBody,
                                fallbackQuery = sentinelFilesFbQuery
                            )
                        },
                        "gric_fences" to {
                            callFlex(
                                EP_GRIC_FENCE_PAGE,
                                preferredMethod = "POST",
                                body = """{"current":1,"size":20,"pageNum":1,"pageSize":20}""",
                                fallbackQuery = "current=1&size=20"
                            )
                        },
                        "gric_climate_schedules" to { callFlex(EP_GRIC_CLIMATE_SCHEDULES) },
                        "gric_smart_temp" to { callFlex(EP_GRIC_SMART_TEMP) },
                        "gric_temperature_pattern" to { callFlex(EP_GRIC_TEMP_PATTERN) },
                        "gric_vehicle_fragrance" to { callFlex(EP_GRIC_VEHICLE_FRAGRANCE) },
                        "gric_fridge_data" to { callFlex(EP_GRIC_FRIDGE_DATA) },
                        "gric_freezer_data" to { callFlex(EP_GRIC_FREEZER_DATA) },
                        "gric_oxygen_supply" to { callFlex(EP_GRIC_OXYGEN_SUPPLY) },
                        "gric_ai_climate" to { callFlex(EP_GRIC_AI_CLIMATE) },
                        "gric_dkbs_key_list" to {
                            callFlex(EP_GRIC_DKBS_KEY_LIST, preferredMethod = "POST", body = devIdBody, fallbackQuery = "")
                        },
                        "gric_dkbs_ccc_key_list" to {
                            callFlex(EP_GRIC_DKBS_CCC_KEY_LIST, preferredMethod = "POST", body = devIdBody, fallbackQuery = "")
                        },
                        "gric_dkbs_remaining_slots" to { callFlex(EP_GRIC_DKBS_REMAINING_SLOTS) },
                        "gric_bks_key_list" to { callFlex(EP_GRIC_BKS_KEY_LIST) },
                        "gric_share_count" to {
                            callFlex(EP_GRIC_SHARE_COUNT, preferredMethod = "POST", body = "{}", fallbackQuery = "")
                        },
                        "gric_share_list" to {
                            callFlex(
                                EP_GRIC_SHARE_LIST,
                                query = "current=1&size=20",
                                fallbackBody = """{"current":1,"size":20}"""
                            )
                        },
                        "gric_share_histories" to {
                            callFlex(
                                EP_GRIC_SHARE_HISTORIES,
                                query = "current=1&size=20",
                                fallbackBody = """{"current":1,"size":20}"""
                            )
                        },
                        "gric_rank_mileage" to { callFlex(EP_GRIC_RANK_MILEAGE) },
                        "gric_rank_fuel" to { callFlex(EP_GRIC_RANK_FUEL) },
                        "gric_rank_electricity" to { callFlex(EP_GRIC_RANK_ELECTRICITY) }
                    )
                    specs.map { (key, fn) ->
                        async {
                            semaphore.withPermit {
                                safeExt(key, fn)?.let { extResults[key] = it }
                            }
                        }
                    }
                } else {
                    emptyList()
                }

                val d = detailJob.await()
                val s = statusJob.await()
                val u = msgCountJob.await()
                extJobs.forEach { it.await() }
                Triple(d, s, u)
            }

            val extendedMap = if (includeExtended) {
                buildExtendedGricMap(extResults)
            } else {
                emptyMap()
            }

            val enrichedStatus = if (includeExtended && vehicleStatus != null) {
                val timerPlan = if (ChargeBookings.needsTimerRead(
                        ChargeBookings.parse(extResults["gric_charge_booking"])
                    )
                ) safeExt("gric_charge_timer_plan") {
                    val type = ChargeBookings.TIMER_TYPE
                    callFlex(EP_GRIC_CHARGE_PLAN_NEW, query = "bizType=$type", fallbackBody = """{"bizType":$type}""")
                } else null
                GricStatusParser.enrichChargingStatusWithMeta(
                    status = vehicleStatus,
                    qrvsData = extResults["gric_charge_qrvs"],
                    bookingChargeData = extResults["gric_charge_booking"],
                    latestSocData = extResults["gric_charge_latest_soc"],
                    chargingPlanData = extResults["gric_charge_plan_new"],
                    oncePlanData = extResults["gric_charge_once_plan"],
                    timerPlanData = timerPlan,
                    widgetStatusData = extResults["gric_widget_status"],
                    previousBooking = previousSnapshot?.bookingForVehicle(chosen.vin)
                )
            } else {
                vehicleStatus
            }

            val statusOk = epStatuses["gric_vehicle_status"]?.ok == true
            val gricStatus = if (statusOk) "ok" else "error"
            val gricMessage = if (statusOk) {
                "GRIC 实时车况采集完成。"
            } else {
                val firstErr = listOf("gric_vehicle_status", "gric_vehicle_detail", "gric_message_count")
                    .firstNotNullOfOrNull { epStatuses[it]?.error?.takeIf { e -> e.isNotEmpty() } }
                    ?: "未知错误"
                "GRIC 车况接口未返回有效数据：$firstErr"
            }

            GricSnapshotData(
                ok = true,
                status = gricStatus,
                message = gricMessage,
                vehicles = session.favoriteVehicles,
                vehicleDetail = detailSummary,
                vehicleStatus = enrichedStatus,
                unreadCarMessages = unreadCount,
                jwtExpiresInSec = jwtExpiresInSec,
                extendedGric = extendedMap,
                endpointStatuses = epStatuses.toMap(),
                selectedVehicle = detailSummary ?: chosen
            )
        } catch (auth: GricAuthException) {
            val msg = SecretMasker.redact(auth.message ?: "GRIC 鉴权失败").take(180)
            epStatuses["gric_auth"] = EndpointCallStatus(ok = false, authInvalid = true, error = msg)
            GricSnapshotData(
                ok = false,
                status = "error",
                message = "GRIC 鉴权失败：$msg",
                vehicles = emptyList(),
                vehicleDetail = null,
                vehicleStatus = null,
                unreadCarMessages = null,
                jwtExpiresInSec = null,
                extendedGric = emptyMap(),
                endpointStatuses = epStatuses.toMap()
            )
        } catch (exc: Exception) {
            val msg = SecretMasker.redact(exc.message ?: exc.toString()).take(180)
            epStatuses["gric_error"] = EndpointCallStatus(ok = false, error = msg)
            GricSnapshotData(
                ok = false,
                status = "error",
                message = "GRIC 车联暂不可用：$msg",
                vehicles = emptyList(),
                vehicleDetail = null,
                vehicleStatus = null,
                unreadCarMessages = null,
                jwtExpiresInSec = null,
                extendedGric = emptyMap(),
                endpointStatuses = epStatuses.toMap()
            )
        }
    }

    suspend fun fetchTripsPage(
        current: Int = 1,
        pageSize: Int = 20,
        gricSecret: String,
        lynkcoAppsecret: String = "",
        vehicle: GricVehicleSummary? = null,
        days: Int = 90
    ): GricPagedTripsResult {
        val pn = current.coerceAtLeast(1)
        val ps = pageSize.coerceAtLeast(1)
        return try {
            val (chosen, devId, jwt) = resolveVehicleAndJwt(gricSecret, lynkcoAppsecret, vehicle)
                ?: return GricPagedTripsResult(
                    ok = false,
                    message = "未查询到绑定车辆",
                    vin = "",
                    pageNum = pn,
                    pageSize = ps,
                    total = 0,
                    trips = emptyList()
                )
            val endMs = clock.instant().toEpochMilli()
            val startMs = endMs - days.coerceAtLeast(1).toLong() * 86_400_000L
            val body = """{"current":$pn,"pageSize":$ps,"startTime":$startMs,"endTime":$endMs,"lastId":-1}"""
            val fbQuery = "current=$pn&endTime=$endMs&lastId=-1&pageSize=$ps&startTime=$startMs"
            val resp = requestReadFlexibleWithReauth(
                path = EP_GRIC_TRIP_LIST,
                preferredMethod = "POST",
                targetBaseUrl = resolveVehicleBaseUrl(chosen),
                body = body,
                fallbackQuery = fbQuery,
                gricSecret = gricSecret.trim(),
                lynkcoAppsecret = lynkcoAppsecret,
                deviceId = devId,
                vehicle = chosen,
                initialJwt = jwt
            )
            if (!resp.isOk()) {
                return GricPagedTripsResult(
                    ok = false,
                    message = formatRespError(resp).ifEmpty { "行程查询失败" },
                    vin = chosen.vin,
                    pageNum = pn,
                    pageSize = ps,
                    total = null,
                    trips = emptyList()
                )
            }
            val (trips, total) = GricStatusParser.parseDrivingTripsList(resp.dataElement)
            GricPagedTripsResult(
                ok = true,
                message = "行程列表查询成功",
                vin = chosen.vin,
                pageNum = pn,
                pageSize = ps,
                total = total,
                trips = trips
            )
        } catch (exc: Exception) {
            GricPagedTripsResult(
                ok = false,
                message = SecretMasker.redact(exc.message ?: exc.toString()).take(180),
                vin = vehicle?.vin.orEmpty(),
                pageNum = pn,
                pageSize = ps,
                total = null,
                trips = emptyList()
            )
        }
    }

    suspend fun fetchTripTrackPoints(
        tripId: String,
        tripReportTime: String = "",
        gricSecret: String,
        lynkcoAppsecret: String = "",
        vehicle: GricVehicleSummary? = null
    ): GricTrackPointsResult {
        val cleanedId = tripId.trim()
        require(cleanedId.isNotEmpty()) { "tripId 不能为空" }
        return try {
            val (chosen, devId, jwt) = resolveVehicleAndJwt(gricSecret, lynkcoAppsecret, vehicle)
                ?: return GricTrackPointsResult(
                    ok = false,
                    message = "未查询到绑定车辆",
                    vin = "",
                    tripId = cleanedId,
                    trackPoints = emptyList()
                )
            val rt = tripReportTime.trim()
            val encId = URLEncoder.encode(cleanedId, "UTF-8")
            val query = if (rt.isNotEmpty()) {
                "tripId=$encId&tripReportTime=${URLEncoder.encode(rt, "UTF-8")}"
            } else {
                "tripId=$encId"
            }
            val fbBody = buildJsonObject {
                put("tripId", cleanedId)
                if (rt.isNotEmpty()) put("tripReportTime", rt)
            }.toString()

            val resp = requestReadFlexibleWithReauth(
                path = EP_GRIC_TRACKPOINT_LIST,
                preferredMethod = "GET",
                targetBaseUrl = resolveVehicleBaseUrl(chosen),
                query = query,
                fallbackBody = fbBody,
                gricSecret = gricSecret.trim(),
                lynkcoAppsecret = lynkcoAppsecret,
                deviceId = devId,
                vehicle = chosen,
                initialJwt = jwt
            )
            if (!resp.isOk()) {
                return GricTrackPointsResult(
                    ok = false,
                    message = formatRespError(resp).ifEmpty { "轨迹点查询失败" },
                    vin = chosen.vin,
                    tripId = cleanedId,
                    trackPoints = emptyList()
                )
            }
            val points = GricStatusParser.parseDrivingTrackPoints(resp.dataElement)
            GricTrackPointsResult(
                ok = true,
                message = "行程轨迹查询成功",
                vin = chosen.vin,
                tripId = cleanedId,
                trackPoints = points
            )
        } catch (exc: Exception) {
            GricTrackPointsResult(
                ok = false,
                message = SecretMasker.redact(exc.message ?: exc.toString()).take(180),
                vin = vehicle?.vin.orEmpty(),
                tripId = cleanedId,
                trackPoints = emptyList()
            )
        }
    }

    suspend fun fetchChargeRecordsPage(
        current: Int = 1,
        pageSize: Int = 20,
        gricSecret: String,
        lynkcoAppsecret: String = "",
        vehicle: GricVehicleSummary? = null
    ): GricPagedChargeRecordsResult {
        val pn = current.coerceAtLeast(1)
        val ps = pageSize.coerceAtLeast(1)
        return try {
            val (chosen, devId, jwt) = resolveVehicleAndJwt(gricSecret, lynkcoAppsecret, vehicle)
                ?: return GricPagedChargeRecordsResult(
                    ok = false,
                    message = "未查询到绑定车辆",
                    vin = "",
                    pageNum = pn,
                    pageSize = ps,
                    total = 0,
                    records = emptyList()
                )
            val endMs = clock.instant().toEpochMilli()
            val startMs = endMs - 180L * 86_400_000L
            val body = """{"startTimeStart":$startMs,"startTimeEnd":$endMs,"current":$pn,"size":$ps,"pageNum":$pn,"pageSize":$ps}"""
            val fbQuery = "current=$pn&size=$ps&pageNum=$pn&pageSize=$ps"
            val vBase = resolveVehicleBaseUrl(chosen)

            var resp = requestReadFlexibleWithReauth(
                path = EP_GRIC_CHARGE_RECORD_QUERY,
                preferredMethod = "POST",
                targetBaseUrl = vBase,
                body = body,
                fallbackQuery = fbQuery,
                gricSecret = gricSecret.trim(),
                lynkcoAppsecret = lynkcoAppsecret,
                deviceId = devId,
                vehicle = chosen,
                initialJwt = jwt
            )

            if (!resp.isOk()) {
                val is404 = resp.codeStr.equals("00A01", ignoreCase = true) || resp.message.contains("404")
                if (is404 && vBase.trimEnd('/') != apiBaseUrl.trimEnd('/')) {
                    val hubResp = runCatching {
                        requestReadFlexibleWithReauth(
                            path = EP_GRIC_CHARGE_RECORD_QUERY,
                            preferredMethod = "POST",
                            targetBaseUrl = apiBaseUrl,
                            body = body,
                            fallbackQuery = fbQuery,
                            gricSecret = gricSecret.trim(),
                            lynkcoAppsecret = lynkcoAppsecret,
                            deviceId = devId,
                            vehicle = chosen,
                            initialJwt = jwt
                        )
                    }.getOrNull()
                    if (hubResp != null && hubResp.isOk()) {
                        resp = hubResp
                    }
                }
            }

            if (!resp.isOk()) {
                val is404 = resp.codeStr.equals("00A01", ignoreCase = true) || resp.message.contains("404")
                val cleanMsg = if (is404) {
                    "当前车型 GRIC 网关未开放历史充电记录接口（00A01: 404 Not Found）；家充桩与公共充电订单由浩瀚能源独立账户托管，暂不支持直连拉取。"
                } else {
                    formatRespError(resp).ifEmpty { "充电记录查询失败" }
                }
                return GricPagedChargeRecordsResult(
                    ok = false,
                    message = cleanMsg,
                    vin = chosen.vin,
                    pageNum = pn,
                    pageSize = ps,
                    total = null,
                    records = emptyList()
                )
            }
            val (records, total) = GricStatusParser.parseChargeRecordsList(resp.dataElement)
            GricPagedChargeRecordsResult(
                ok = true,
                message = "充电记录查询成功",
                vin = chosen.vin,
                pageNum = pn,
                pageSize = ps,
                total = total,
                records = records
            )
        } catch (exc: Exception) {
            GricPagedChargeRecordsResult(
                ok = false,
                message = SecretMasker.redact(exc.message ?: exc.toString()).take(180),
                vin = vehicle?.vin.orEmpty(),
                pageNum = pn,
                pageSize = ps,
                total = null,
                records = emptyList()
            )
        }
    }

    suspend fun fetchFastVehicleStatus(
        gricSecret: String,
        lynkcoAppsecret: String = "",
        vehicle: GricVehicleSummary? = null,
        includeChargingMeta: Boolean = true,
        chargeReadMode: ChargeReadMode = ChargeReadMode.DEFAULT,
        previousSnapshot: VehicleSnapshot? = null,
        refreshCapabilities: Boolean = false
    ): GricSnapshotData {
        val cleanedSecret = gricSecret.trim()
        val epStatuses = linkedMapOf<String, EndpointCallStatus>()
        return try {
            val (chosen, devId, jwt) = resolveVehicleAndJwt(cleanedSecret, lynkcoAppsecret, vehicle)
                ?: return GricSnapshotData(
                    ok = false,
                    status = "error",
                    message = "未查询到绑定车辆",
                    vehicles = emptyList(),
                    vehicleDetail = null,
                    vehicleStatus = null,
                    unreadCarMessages = null,
                    jwtExpiresInSec = null,
                    extendedGric = emptyMap(),
                    endpointStatuses = emptyMap()
                )
            val vBase = resolveVehicleBaseUrl(chosen)
            val t0 = System.nanoTime()
            val statusResp = requestReadFlexibleWithReauth(
                path = EP_GRIC_VEHICLE_STATUS_LATEST,
                preferredMethod = "GET",
                targetBaseUrl = vBase,
                gricSecret = cleanedSecret,
                lynkcoAppsecret = lynkcoAppsecret,
                deviceId = devId,
                vehicle = chosen,
                initialJwt = jwt
            )
            val ms = (System.nanoTime() - t0) / 1_000_000L
            if (!statusResp.isOk()) {
                val err = formatRespError(statusResp).ifEmpty { "车况接口返回异常" }
                epStatuses["gric_vehicle_status"] = EndpointCallStatus(ok = false, ms = ms, error = err)
                return GricSnapshotData(
                    ok = false,
                    status = "error",
                    message = err,
                    vehicles = listOf(chosen),
                    vehicleDetail = chosen,
                    vehicleStatus = null,
                    unreadCarMessages = null,
                    jwtExpiresInSec = null,
                    extendedGric = emptyMap(),
                    endpointStatuses = epStatuses,
                    selectedVehicle = chosen
                )
            }
            epStatuses["gric_vehicle_status"] = EndpointCallStatus(ok = true, ms = ms)
            var parsed = GricStatusParser.parseGricVehicleStatus(statusResp.json)
            val chargeMeta = linkedMapOf<String, JsonElement>()
            val extensions = linkedMapOf<String, JsonElement>()
            val once = chargeReadMode == ChargeReadMode.ONCE_V1
            val checkConnection = parsed.charging.isPluggedIn == true || parsed.charging.isCharging == true ||
                parsed.charging.isScheduledCharging == true
            val checkReservation = parsed.charging.bookingEnabled == true || parsed.charging.isScheduledCharging == true ||
                parsed.charging.chargeSts == "1"
            if (includeChargingMeta || checkConnection || refreshCapabilities) {
                suspend fun readMeta(path: String, type: Int = 1): JsonElement? = readChargeResult {
                    val daily = path == EP_GRIC_CHARGE_PLAN_NEW
                    requestReadFlexibleWithReauth(
                        path = path, preferredMethod = "GET", targetBaseUrl = vBase,
                        query = if (daily) "bizType=$type" else "",
                        fallbackBody = if (daily) """{"bizType":$type}""" else "{}",
                        gricSecret = cleanedSecret, lynkcoAppsecret = lynkcoAppsecret,
                        deviceId = devId, vehicle = chosen, initialJwt = jwt
                    )
                }?.takeIf { it.isOk() && it.httpStatus in 200..299 }?.dataElement

                // A disabled multi-window group cannot rule out a separate active
                // daily timer. Read both for the same vehicle before choosing.
                coroutineScope {
                    val capabilities = if (refreshCapabilities) async { readMeta(EP_GRIC_CAPABILITY_AVAILABLE) } else null
                    val tasks = buildMap {
                        if (chargeReadMode == ChargeReadMode.HEALTH && parsed.charging.healthChargingActive == null) {
                            put("widget_status", async { readMeta(EP_GRIC_WIDGET_STATUS) })
                        }
                        put("booking_charge", async { readMeta(EP_GRIC_CHARGE_BOOKING) })
                        put("charging_plan", async { readMeta(EP_GRIC_CHARGE_PLAN_NEW) })
                        put("latest_soc", async { readMeta(EP_GRIC_CHARGE_LATEST_SOC) })
                        if (once || chargeReadMode == ChargeReadMode.HEALTH || checkReservation) {
                            put("once_charging_plan", async { readMeta(EP_GRIC_CHARGE_ONCE_PLAN) })
                        }
                        if (chargeReadMode == ChargeReadMode.HEALTH || parsed.charging.healthChargingActive == null || checkConnection) {
                            put("qrvs", async { readMeta(EP_GRIC_VEHICLE_STATUS_QRVS) })
                        }
                    }
                    for ((key, task) in tasks) chargeMeta[key] = task.await() ?: JsonNull
                    if (capabilities != null) {
                        val result = capabilities.await()
                        extensions["capabilities"] = result ?: JsonNull
                        epStatuses["gric_capabilities"] = EndpointCallStatus(ok = result != null)
                    }
                }
                // An unplugged car with a stopped timer has no live reservation signal.
                val checkTimer = includeChargingMeta || chargeReadMode == ChargeReadMode.DAILY_V1 || chargeReadMode == ChargeReadMode.HEALTH ||
                    checkReservation || ChargeBookings.parsePlan(chargeMeta["charging_plan"])?.active == true
                val timerPlan = if (checkTimer && ChargeBookings.needsTimerRead(ChargeBookings.parse(chargeMeta["booking_charge"]))) {
                    readMeta(EP_GRIC_CHARGE_PLAN_NEW, ChargeBookings.TIMER_TYPE)
                } else null
                parsed = GricStatusParser.enrichChargingStatusWithMeta(
                    status = parsed,
                    timerPlanData = timerPlan,
                    qrvsData = chargeMeta.remove("qrvs"),
                    widgetStatusData = chargeMeta.remove("widget_status"),
                    bookingChargeData = chargeMeta["booking_charge"],
                    chargingPlanData = chargeMeta["charging_plan"],
                    oncePlanData = chargeMeta["once_charging_plan"],
                    latestSocData = chargeMeta["latest_soc"],
                    preferOnce = once,
                    previousBooking = previousSnapshot?.bookingForVehicle(chosen.vin)
                )
            }
            if (chargeMeta.isNotEmpty()) extensions["charging"] = JsonObject(chargeMeta)
            GricSnapshotData(
                ok = true,
                status = "ok",
                message = "极速实时车况已同步",
                vehicles = listOf(chosen),
                vehicleDetail = chosen,
                vehicleStatus = parsed,
                unreadCarMessages = null,
                jwtExpiresInSec = null,
                extendedGric = extensions,
                endpointStatuses = epStatuses,
                selectedVehicle = chosen
            )
        } catch (exc: Exception) {
            GricSnapshotData(
                ok = false,
                status = "error",
                message = SecretMasker.redact(exc.message ?: exc.toString()).take(180),
                vehicles = emptyList(),
                vehicleDetail = null,
                vehicleStatus = null,
                unreadCarMessages = null,
                jwtExpiresInSec = null,
                extendedGric = emptyMap(),
                endpointStatuses = epStatuses
            )
        }
    }

    suspend fun queryValleyCharge(
        gricSecret: String,
        lynkcoAppsecret: String = "",
        vehicle: GricVehicleSummary? = null,
        latitude: Double,
        longitude: Double,
        month: Int,
        coordType: Int = 1
    ): ValleyChargeResult {
        val cleanedSecret = gricSecret.trim()
        require(cleanedSecret.isNotEmpty()) { "未配置 GRIC_SECRET（gricSecret）" }
        return try {
            val (chosen, devId, jwt) = resolveVehicleAndJwt(cleanedSecret, lynkcoAppsecret, vehicle)
                ?: return ValleyChargeResult(ok = false, message = "未查询到绑定车辆")
            val bodyStr = buildJsonObject {
                put("longitude", String.format(Locale.US, "%.6f", longitude))
                put("latitude", String.format(Locale.US, "%.6f", latitude))
                put("month", month.coerceIn(1, 12).toString())
                put("coordType", if (coordType == 0) 0 else 1)
            }.toString()
            val resp = sendGricWithReauth(
                method = "POST",
                path = EP_GRIC_VALLEY_CHARGE,
                targetBaseUrl = resolveVehicleBaseUrl(chosen),
                body = bodyStr,
                gricSecret = cleanedSecret,
                lynkcoAppsecret = lynkcoAppsecret,
                deviceId = devId,
                vehicle = chosen,
                initialJwt = jwt,
                allow405NonJson = false
            )
            if (!resp.isOk()) {
                return ValleyChargeResult(ok = false, message = formatRespError(resp).ifEmpty { "峰谷电价查询失败" })
            }
            val data = resp.dataElement as? JsonObject ?: JsonObject(emptyMap())
            val optimal = strField(data, "optimalTime")
            val parts = optimal.replace(Regex("\\s+"), "").split("-")
            val sMatch = parts.getOrNull(0)?.let { Regex("([01]?\\d|2[0-3]):([0-5]\\d)").find(it) }
            val eMatch = parts.getOrNull(1)?.let { Regex("([01]?\\d|2[0-3]):([0-5]\\d)").find(it) }
            val st = sMatch?.let { "${it.groupValues[1].padStart(2, '0')}:${it.groupValues[2]}" }.orEmpty()
            val et = eMatch?.let { "${it.groupValues[1].padStart(2, '0')}:${it.groupValues[2]}" }.orEmpty()
            val prov = strField(data, "province")
            val city = strField(data, "city")
            ValleyChargeResult(
                ok = st.isNotEmpty() && et.isNotEmpty(),
                message = if (st.isNotEmpty() && et.isNotEmpty()) {
                    "已获取 ${prov}${city} 波谷时段：$optimal"
                } else {
                    "上游未返回有效波谷时段"
                },
                province = prov,
                city = city,
                adcode = strField(data, "adcode"),
                month = strField(data, "month").ifEmpty { month.toString() },
                optimalTime = optimal,
                startTime = st,
                endTime = et
            )
        } catch (exc: Exception) {
            ValleyChargeResult(ok = false, message = SecretMasker.redact(exc.message ?: exc.toString()).take(180))
        }
    }

    suspend fun setBookingCharge(
        gricSecret: String,
        lynkcoAppsecret: String = "",
        vehicle: GricVehicleSummary? = null,
        config: BookingChargeConfig,
        onWaiting: ((String) -> Unit)? = null,
        canContinue: () -> Boolean = { true },
        beforeDispatch: (() -> Unit)? = null
    ): BookingChargeResult {
        val cleanedSecret = gricSecret.trim()
        require(cleanedSecret.isNotEmpty()) { "未配置 GRIC_SECRET（gricSecret）" }
        // A genuine plug-in reservation may have an end time only. It can
        // be stopped without synthesizing a fixed start or changing its mode.
        val stopPlug = !config.enabled && config.repeat && config.startTime.isBlank()
        val start = if (stopPlug) "" else normalizeClockTime(config.startTime)
        val end = normalizeClockTime(config.endTime)
        if (start == null || end == null || (config.enabled && start == end)) {
            return BookingChargeResult(message = "预约充电需要不同的开始和结束时间，格式为 HH:mm")
        }
        val request = config.copy(startTime = start, endTime = end)
        var writeStarted = false
        return try {
            val (chosen, devId, jwt) = resolveVehicleAndJwt(cleanedSecret, lynkcoAppsecret, vehicle)
                ?: return BookingChargeResult(message = "未查询到绑定车辆")
            val vBase = resolveVehicleBaseUrl(chosen)
            suspend fun read(path: String, type: Int = 1): GricApiResponse = requestReadFlexibleWithReauth(
                path = path, targetBaseUrl = vBase,
                query = if (path == EP_GRIC_CHARGE_PLAN_NEW) "bizType=$type" else "",
                fallbackBody = if (path == EP_GRIC_CHARGE_PLAN_NEW) """{"bizType":$type}""" else "{}",
                gricSecret = cleanedSecret, lynkcoAppsecret = lynkcoAppsecret,
                deviceId = devId, vehicle = chosen, initialJwt = jwt
            )
            suspend fun send(path: String, body: String): GricApiResponse = sendGricWithReauth(
                method = "POST", path = path, targetBaseUrl = vBase, body = body,
                gricSecret = cleanedSecret, lynkcoAppsecret = lynkcoAppsecret,
                deviceId = devId, vehicle = chosen, initialJwt = jwt, allow405NonJson = true,
                beforeDispatch = {
                    beforeDispatch?.invoke()
                    writeStarted = true
                }
            )

            fun unsupported(resp: GricApiResponse) = canUseAlternatePlanApi(resp) &&
                (resp.codeStr in setOf("404", "405") || resp.message.trim().lowercase() in setOf(
                    "unsupported", "not supported", "unsupported endpoint", "不支持", "接口不支持", "不支持该接口"))
            // v2 represents recurring windows. A one-off request must not silently become daily.
            val current = if (request.repeat) read(EP_GRIC_CHARGE_BOOKING) else null
            if (current != null && !current.isOk() && (request.observedGroup ||
                    request.observedSingleDaily != null || !unsupported(current))) {
                return BookingChargeResult(message = "读取原车预约失败，未下发。请刷新核对。" + formatRespError(current))
            }
            val previous = ChargeBookings.parse(current?.takeIf { it.isOk() }?.dataElement)
            // Pick one write API from actual timers before sending anything. A v2
            // success envelope with all groups disabled doesn't mean v1 is disabled.
            suspend fun readDaily(type: Int): ChargeBookings? = readChargeResult {
                read(EP_GRIC_CHARGE_PLAN_NEW, type)
            }?.takeIf { it.isOk() }?.let { ChargeBookings.parsePlan(it.dataElement) }
            val standard = if (request.repeat && previous?.activeWindow != true) readDaily(1) else null
            val timer = if (request.repeat && ChargeBookings.needsTimerRead(previous)) {
                readDaily(ChargeBookings.TIMER_TYPE)
            } else null
            val dailySource = ChargeBookings.dailyPlan(standard, timer)
            val dailyType = if (timer != null && dailySource === timer) ChargeBookings.TIMER_TYPE else 1
            val daily = dailySource?.preferDisabled(timerId = request.observedTimerId)
            val singleDaily = request.observedSingleDaily.takeIf { request.repeat }
            if (singleDaily != null && (request.observedGroup || request.observedTimerId != null ||
                timer == null || dailySource !== timer || timer.singleDaily() != singleDaily ||
                previous?.slots.orEmpty().any { it.enabled != false } ||
                (current?.isOk() == true && previous == null && (current.dataElement as? JsonObject)?.isNotEmpty() == true))) {
                return BookingChargeResult(message = "原车每日预约已变化或无法确认唯一时段，未下发。请刷新后再编辑")
            }
            val useDaily = singleDaily != null || ChargeBookings.preferDaily(previous, daily, request.observedTimerId,
                request.groupId.takeIf { request.observedGroup })
            if (!useDaily && current?.isOk() == true && previous == null &&
                (current.dataElement as? JsonObject)?.isNotEmpty() == true
            ) {
                return BookingChargeResult(message = "无法识别原车预约分组，已保留原设置，请下拉刷新后再试")
            }
            if (useDaily && daily != null && daily.slots.count { it.enabled == true } > 1) {
                return BookingChargeResult(message = "原车存在多个每日计划，无法确认要修改哪一组，未下发")
            }
            val bookings = previous ?: ChargeBookings(emptyList(), null)
            val group = bookings.targetId(request.groupId)
            val existing = if (useDaily) daily?.primary else bookings.forGroup(group)
            if (request.repeat && request.observedTimerId != null &&
                (!useDaily || request.observedTimerId != existing?.timerId || daily?.forTimer(request.observedTimerId) == null)) {
                return BookingChargeResult(message = "原车定时器已变化或暂时无法读取，未下发。请刷新后再编辑")
            }
            if (request.repeat && request.observedGroup &&
                (useDaily || existing?.id != request.groupId || group != request.groupId)) {
                return BookingChargeResult(message = "原车预约分组已变化或暂时无法读取，未下发。请刷新后再编辑")
            }
            if (stopPlug && existing?.onPlug != true) {
                return BookingChargeResult(message = "原车开始方式已变化，未关闭预约。请刷新核对")
            }
            val requested = if (request.enabled) "开启预约 $start–$end" else "关闭预约"
            val useV2 = request.repeat && !useDaily && current?.isOk() == true
            var version = if (useV2) "v2" else "v1"
            val response = if (useV2) {
                val first = send(EP_GRIC_CHARGE_SET_BOOKING_V2, bookings.v2Payload(request))
                // Only a new plan and an explicit, unacknowledged rejection
                // of the endpoint permit switching write APIs.
                if (request.enabled && bookings.slots.isEmpty() && !request.observedGroup &&
                    daily?.primary == null && unsupported(first)) {
                    version = "v1"
                    send(EP_GRIC_CHARGE_SET_PLAN_V1, bookingV1Payload(request))
                } else first
            } else send(EP_GRIC_CHARGE_SET_PLAN_V1, bookingV1Payload(request, daily?.primary))
            val expectedTimer = daily?.primary?.timerId.takeIf { version == "v1" && request.repeat }
            val source = when {
                version == "v2" -> "多时段分组 $group"
                singleDaily != null -> "每日预约（单时段）"
                expectedTimer != null -> "每日定时器 $expectedTimer"
                request.repeat -> "每日"
                else -> "单次"
            }
            if (!response.isOk()) {
                if (RemoteControlEngine.isBusyResponse(response)) {
                    return BookingChargeResult(protocolVersion = version, commandStatus = "busy",
                        message = "$source · 领克提示已有指令在执行，本次$requested 尚未确认。请稍后刷新，暂勿重复操作")
                }
                val reason = formatRespError(response).ifEmpty { "原车未接受设置" }
                return if (canUseAlternatePlanApi(response)) {
                    BookingChargeResult(protocolVersion = version, commandStatus = "failed",
                        message = "$source · $requested 失败，$reason")
                } else BookingChargeResult(protocolVersion = version, commandStatus = "unconfirmed",
                    message = "$source · $requested 尚未确认，请稍后刷新核对。$reason")
            }
            val sid = RemoteControlEngine.dispatchReference(response)
            fun readSlot(plan: ChargeBookings?): ChargeSlot? = when {
                singleDaily != null -> plan?.slots?.singleOrNull()?.takeIf {
                    (it.missingTimerId && plan.singleDaily() != null) || it.timerId == DEFAULT_DAILY_TIMER_ID
                }
                version != "v2" -> plan?.forTimer(expectedTimer)
                existing?.id != null -> plan?.slots?.singleOrNull { it.id == group }
                else -> plan?.forGroup(group)
            }
            val accepted = BookingChargeResult(
                ok = true, protocolVersion = version, sessionId = sid,
                commandStatus = if (sid.isBlank()) "submitted" else "processing",
                enabled = request.enabled, startTime = start, endTime = end,
                message = "$source · 已请求$requested，暂未读到原车确认。请下拉刷新核对"
            )
            val checkEndpoint = when {
                version == "v2" -> EP_GRIC_CHARGE_BOOKING
                !request.repeat -> EP_GRIC_CHARGE_ONCE_PLAN
                else -> EP_GRIC_CHARGE_PLAN_NEW
            }
            var last: ChargeBookings? = null
            var result = RemoteControlEngine.normalizeCommandStatus(response)
            fun pending() = result.status == "processing" &&
                RemoteControlEngine.classifyStatusToken(result.rawStatus) == "processing"
            fun waitingMessage() = "$source · 已请求$requested，" +
                if (pending()) "指令仍在执行，正在等待原车回执" else "正在等待原车更新预约时段"
            // Never replay an acknowledged write. Only poll its status and read the same vehicle.
            val waits = listOf(0L, 900L, 1_800L, 3_000L, 4_000L, 6_000L, 11_000L, 18_000L)
            for ((attempt, wait) in waits.withIndex()) {
                if (attempt >= 3 && last == null && sid.isBlank() && !pending()) break
                if (attempt == 5) onWaiting?.invoke(waitingMessage())
                if (wait > 0) sleepFn(wait)
                if (!canContinue()) return accepted.copy(ok = false, commandStatus = "interrupted",
                    message = "账号、车辆或车控权限已变化，已停止核对。原指令可能仍在执行，请勿重复下发")
                if (sid.isNotBlank() && result.status in setOf("processing", "unknown")) {
                    val polled = readChargeResult {
                        queryRemoteControlProcessResult(chosen, sid, cleanedSecret, lynkcoAppsecret)
                    }
                    if (polled?.isOk() == true) {
                        val next = RemoteControlEngine.normalizeCommandStatus(polled)
                        // An empty poll is not evidence that processing ended.
                        if (!pending() || next.status !in setOf("unknown", "processing") ||
                            RemoteControlEngine.classifyStatusToken(next.rawStatus) == "processing") result = next
                    }
                }
                if (result.status == "timeout") return accepted.copy(ok = false, commandStatus = "timeout",
                    message = "$source · $requested 回执超时，请稍后刷新核对，暂勿重复操作")
                if (result.status == "failed" || response.dataElement == JsonPrimitive(false)) {
                    val reason = SecretMasker.redact(result.message.ifBlank { "原车未执行预约充电指令" }).take(120)
                    return accepted.copy(ok = false, commandStatus = "failed", message = "$source · $requested 失败，$reason")
                }
                // A type-6 timer can appear for the first time after the write.
                // A cached type-1 clock is insufficient if the setter's own timer is now present.
                val dailyCheck = version == "v1" && request.repeat
                val check = readChargeResult {
                    read(checkEndpoint, if (dailyCheck) ChargeBookings.TIMER_TYPE else dailyType)
                }
                val payload = check?.takeIf { it.isOk() }?.dataElement
                val actual = when {
                    version == "v2" -> ChargeBookings.parse(payload)
                    !request.repeat -> ChargeBookings.parsePlan(payload, repeat = false)
                    else -> ChargeBookings.parsePlan(payload) ?: if (dailyType == 1) readDaily(1) else null
                } ?: continue
                last = actual
                val slot = readSlot(actual)
                val off = !request.enabled && version == "v2" && previous?.active == true &&
                    actual.slots.isEmpty() && (payload as? JsonObject)?.get("settings") is JsonArray
                if (off || (slot?.matches(request) == true &&
                        (version != "v2" || actual.priority == null || actual.priority == request.priorityToSoc))) {
                    val state = if (request.enabled) "已开启 $start–$end" else "已关闭"
                    return accepted.copy(commandStatus = "verified", message = "$source · 原车已回读确认，预约充电$state")
                }
            }
            if (pending()) return accepted.copy(commandStatus = "processing",
                message = "$source · 已请求$requested，最近回执仍在执行。请稍后刷新核对，暂勿重复操作")
            val actual = readSlot(last)
            if (last == null) accepted else {
                val observed = when {
                    actual == null -> "未读到同一条预约"
                    actual.enabled == false -> "预约已关闭"
                    actual.enabled != true -> "开关待确认"
                    actual.hasWindow || actual.onPlug -> actual.describe()
                    else -> "时段待确认"
                }
                accepted.copy(
                    ok = false, commandStatus = "unconfirmed",
                    message = "$source · 已请求$requested，尚未确认更改。\n原车回读为$observed，请下拉刷新核对"
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exc: Exception) {
            if (writeStarted) BookingChargeResult(commandStatus = "unconfirmed",
                message = "预约指令可能已发出，暂未收到确认。请稍后刷新核对，暂勿重复操作")
            else BookingChargeResult(message = SecretMasker.redact(exc.message ?: exc.toString()).take(180))
        }
    }

    private suspend fun readChargeResult(block: suspend () -> GricApiResponse): GricApiResponse? =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

    private fun canUseAlternatePlanApi(resp: GricApiResponse): Boolean {
        if (resp.isOk() || RemoteControlEngine.dispatchReference(resp).isNotEmpty() ||
            RemoteControlEngine.isBusyRejection(resp)) return false
        return resp.codeStr == "405" || RemoteControlEngine.isSyncDispatchRejection(resp)
    }

    suspend fun setTravelPlan(
        vehicle: GricVehicleSummary?,
        plan: DeparturePlanConfig,
        gricSecret: String,
        lynkcoAppsecret: String = "",
        timerId: String = "1"
    ): GricTravelPlanResult {
        val cleanedSecret = gricSecret.trim()
        require(cleanedSecret.isNotEmpty()) { "未配置 GRIC_SECRET（gricSecret）" }
        val normalizedTime = validateHhmm(plan.time)
        val normalizedDays = plan.days.filter { it in 1..7 }.distinct().sorted()
        if (plan.enabled && normalizedDays.isEmpty()) {
            throw IllegalArgumentException("启用预约出行时至少须选择一个星期日期（1..7）")
        }

        val v1Body = buildTravelPlanV1Payload(
            enabled = plan.enabled,
            time = normalizedTime,
            days = normalizedDays,
            acEnabled = plan.acEnabled,
            batteryWarm = plan.batteryWarm,
            timerId = timerId
        )
        val v2Body = buildTravelPlanV2Payload(
            plan = plan.copy(time = normalizedTime, days = normalizedDays),
            timerId = timerId
        )

        return try {
            val (chosen, devId, jwt) = resolveVehicleAndJwt(cleanedSecret, lynkcoAppsecret, vehicle)
                ?: return GricTravelPlanResult(
                    ok = false,
                    message = "未查询到绑定车辆",
                    vin = "",
                    endpoint = EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V1
                )
            val vBase = resolveVehicleBaseUrl(chosen)
            val attempts = listOf(
                Triple("v1", EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V1, v1Body),
                Triple("v2", EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V2, v2Body)
            )
            val errNotes = mutableListOf<String>()
            var lastEp = EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V1
            for ((tag, ep, bodyStr) in attempts) {
                lastEp = ep
                val resp = try {
                    sendGricWithReauth(
                        method = "POST",
                        path = ep,
                        targetBaseUrl = vBase,
                        body = bodyStr,
                        allow405NonJson = true,
                        gricSecret = cleanedSecret,
                        lynkcoAppsecret = lynkcoAppsecret,
                        deviceId = devId,
                        vehicle = chosen,
                        initialJwt = jwt
                    )
                } catch (auth: GricAuthException) {
                    throw auth
                } catch (exc: Exception) {
                    errNotes.add("$tag: ${SecretMasker.redact(exc.message ?: exc.toString()).take(80)}")
                    break
                }
                val outcome = RemoteControlEngine.normalizeCommandStatus(resp)
                if (resp.isOk() && (resp.dataElement == JsonPrimitive(false) ||
                        (resp.dataElement is JsonObject && outcome.status in setOf("failed", "timeout")))) {
                    errNotes.add(SecretMasker.redact(outcome.message.ifBlank { "车辆拒绝了出行计划" }).take(90))
                    break
                }
                if (resp.isOk()) {
                    return GricTravelPlanResult(
                        ok = true,
                        message = if (plan.enabled) "原车预约出行计划已同步" else "原车预约出行计划已关闭",
                        vin = chosen.vin,
                        endpoint = ep
                    )
                }
                errNotes.add("$tag: ${formatRespError(resp).take(90)}")
                if (!canUseAlternatePlanApi(resp)) break
            }
            GricTravelPlanResult(
                ok = false,
                message = SecretMasker.redact(errNotes.joinToString(" / ").ifEmpty { "原车预约出行接口不可用" }).take(180),
                vin = chosen.vin,
                endpoint = lastEp
            )
        } catch (exc: Exception) {
            GricTravelPlanResult(
                ok = false,
                message = SecretMasker.redact(exc.message ?: exc.toString()).take(180),
                vin = vehicle?.vin.orEmpty(),
                endpoint = EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V1
            )
        }
    }

    // Do not use a cached capability, an optimistic UI overlay or a different default car.
    internal suspend fun sendEngineControl(
        expectedVin: String,
        action: String,
        payload: JsonObject,
        gricSecret: String,
        lynkcoAppsecret: String,
        policy: ControlDispatchPolicy,
        onWrite: () -> Unit
    ): GricApiResponse {
        require(isEngineControl(action) && policy.busyRetries == 0)
        val stopping = action == ENGINE_STOP
        val start = policy.engineReceipt
        if (stopping) check(start?.vin == expectedVin && start.confirmed) { "缺少本机远程启动成功回执" }
        val expected = RemoteControlEngine.buildCandidates(action, emptyMap(), pinCode = strField(payload, "pinCode")).single()
        require(payload == expected.body) { "发动机控制参数不匹配" }
        policy.checkBeforeDispatch()
        val session = bootstrapSession(gricSecret, lynkcoAppsecret)
        val vehicle = session.selectedVehicle
        check(expectedVin.isNotBlank() && vehicle?.vin == expectedVin &&
            session.favoriteVehicles.engineTarget()?.vin == expectedVin) { "当前车辆已变化或不明确，请刷新后重新确认" }
        val device = sessionProvider.currentDeviceId().trim()
        suspend fun read(path: String): GricApiResponse {
            policy.checkBeforeDispatch()
            val response = sendGricRaw(
                method = "GET", path = path, targetBaseUrl = session.resolvedBaseUrl,
                jwt = session.jwt, gricSecret = gricSecret, deviceId = device, vehicle = vehicle
            )
            check(response.httpStatus in 200..299 && response.isOk()) { "无法核实当前车辆能力或车况，已取消操作" }
            return response
        }
        check(supportsEngineStart(read(EP_GRIC_CAPABILITY_AVAILABLE).dataElement)) {
            "当前车辆未明确支持远程启动发动机"
        }
        val requestedAt = engineNowMs()
        val report = read(EP_GRIC_VEHICLE_STATUS_LATEST)
        val raw = report.dataElement as? JsonObject ?: error("未获取到原车报告，已取消操作")
        for (section in listOfNotNull(raw, raw["vehicleStatus"] as? JsonObject)) {
            check("vin" !in section || strField(section, "vin") == expectedVin) { "车况与目标车辆不匹配，已取消操作" }
        }
        val status = try {
            val parsed = GricStatusParser.parseGricVehicleStatus(raw, engineAction = action)
            val reason = if (stopping) engineStopBlockReason(parsed.security) else engineStartBlockReason(parsed.security)
            reason?.let { error(it) }
            parsed
        } catch (unsafe: IllegalStateException) {
            if (stopping) policy.onEngineInvalidated()
            throw unsafe
        }
        // A write with an uncertain outcome must never be replayed, even after reauthentication.
        return sendGricRaw(
            method = "POST", path = EP_GRIC_REMOTE_CONTROL, targetBaseUrl = session.resolvedBaseUrl,
            body = payload.toString(), jwt = session.jwt, gricSecret = gricSecret,
            deviceId = device, vehicle = vehicle, oneShotCheck = {
                policy.checkBeforeDispatch()
                val dispatchMs = engineNowMs()
                val elapsedMs = dispatchMs - requestedAt
                checkEngineStatusTime(status, report.serverTimeMs, elapsedMs, if (stopping) start?.startedAtMs else null)
                policy.onEngineDispatch(dispatchMs)
                onWrite()
            }
        ).also { if (!stopping) policy.onEngineStartResponse(it.serverTimeMs) }
    }

    suspend fun sendRemoteControlRequest(
        vehicle: GricVehicleSummary,
        endpointPath: String,
        payload: JsonObject,
        gricSecret: String,
        lynkcoAppsecret: String = "",
        beforeDispatch: (() -> Unit)? = null
    ): GricApiResponse {
        val cleanedSecret = gricSecret.trim()
        require(cleanedSecret.isNotEmpty()) { "未配置 GRIC_SECRET（gricSecret）" }
        require(payload["serviceId"] != JsonPrimitive("RES")) { "发动机控制需要独立核验" }
        val devId = sessionProvider.currentDeviceId().trim()
        val (jwt, _) = ensureValidJwt(cleanedSecret, lynkcoAppsecret, devId, forceRefresh = false)
        return sendGricWithReauth(
            method = "POST",
            path = endpointPath,
            targetBaseUrl = resolveVehicleBaseUrl(vehicle),
            body = payload.toString(),
            allow405NonJson = false,
            gricSecret = cleanedSecret,
            lynkcoAppsecret = lynkcoAppsecret,
            deviceId = devId,
            vehicle = vehicle,
            initialJwt = jwt,
            beforeDispatch = beforeDispatch
        )
    }

    suspend fun queryRemoteControlProcessResult(
        vehicle: GricVehicleSummary,
        sessionId: String,
        gricSecret: String,
        lynkcoAppsecret: String = ""
    ): GricApiResponse {
        val cleanedSid = sessionId.trim()
        require(cleanedSid.isNotEmpty()) { "sessionId 不能为空" }
        val cleanedSecret = gricSecret.trim()
        require(cleanedSecret.isNotEmpty()) { "未配置 GRIC_SECRET（gricSecret）" }
        val devId = sessionProvider.currentDeviceId().trim()
        val (jwt, _) = ensureValidJwt(cleanedSecret, lynkcoAppsecret, devId, forceRefresh = false)
        return requestReadFlexibleWithReauth(
            path = EP_GRIC_REMOTE_CONTROL_QUERY,
            preferredMethod = "GET",
            targetBaseUrl = resolveVehicleBaseUrl(vehicle),
            query = "sessionId=${URLEncoder.encode(cleanedSid, "UTF-8")}",
            fallbackBody = buildJsonObject { put("sessionId", cleanedSid) }.toString(),
            gricSecret = cleanedSecret,
            lynkcoAppsecret = lynkcoAppsecret,
            deviceId = devId,
            vehicle = vehicle,
            initialJwt = jwt
        )
    }

    // ------------------------- Internals -------------------------

    private suspend fun resolveVehicleAndJwt(
        gricSecret: String,
        lynkcoAppsecret: String,
        providedVehicle: GricVehicleSummary?
    ): Triple<GricVehicleSummary, String, String>? {
        val devId = sessionProvider.currentDeviceId().trim()
        if (providedVehicle != null && providedVehicle.vin.isNotBlank()) {
            val (jwt, _) = ensureValidJwt(gricSecret.trim(), lynkcoAppsecret, devId, forceRefresh = false)
            return Triple(providedVehicle, devId, jwt)
        }
        val session = bootstrapSession(gricSecret.trim(), lynkcoAppsecret)
        val chosen = session.selectedVehicle ?: return null
        return Triple(chosen, devId, session.jwt)
    }

    private fun resolveVehicleBaseUrl(vehicle: GricVehicleSummary?): String {
        if (useFixedBaseUrl) return baseUrl.trimEnd('/')
        val raw = vehicle?.tspHost?.trim().orEmpty()
        if (raw.isEmpty()) return baseUrl.trimEnd('/')
        return GricCrypto.resolveSafeTspHost(raw).trimEnd('/')
    }

    private suspend fun ensureValidJwt(
        gricSecret: String,
        lynkcoAppsecret: String,
        deviceId: String,
        forceRefresh: Boolean
    ): Pair<String, Long> = jwtMutex.withLock {
        val nowSec = clock.instant().epochSecond
        val state = stateStore.load()
        val cachedJwt = state.gricJwt.trim()
        val cachedExp = if (state.gricJwtExpireAtSec > 0L) {
            state.gricJwtExpireAtSec
        } else if (cachedJwt.isNotEmpty()) {
            GricCrypto.parseJwtExpireAtSec(cachedJwt)
        } else {
            0L
        }

        if (!forceRefresh && cachedJwt.isNotEmpty() && cachedExp > nowSec + JWT_SAFETY_MARGIN_SEC) {
            SecretMasker.register(cachedJwt, SecretMasker.PROTOCOL_STATE_SCOPE)
            return@withLock cachedJwt to cachedExp
        }

        val accessCode = sessionProvider.fetchGricAccessCode(lynkcoAppsecret.trim())
        SecretMasker.register(accessCode, SecretMasker.PROTOCOL_STATE_SCOPE)
        val (freshJwt, freshExp) = exchangeJwt(
            accessCode = accessCode,
            gricSecret = gricSecret,
            deviceId = deviceId
        )
        stateStore.update { cur ->
            cur.copy(
                gricJwt = freshJwt,
                gricJwtExpireAtSec = freshExp
            )
        }
        freshJwt to freshExp
    }

    private suspend fun exchangeJwt(
        accessCode: String,
        gricSecret: String,
        deviceId: String
    ): Pair<String, Long> {
        require(accessCode.isNotEmpty()) { "accessCode 不能为空" }
        val body = buildJsonObject {
            put("authCode", accessCode)
            put("identityType", "1")
        }.toString()
        val resp = sendGricRaw(
            method = "POST",
            path = EP_GRIC_GET_TOKEN,
            targetBaseUrl = apiBaseUrl,
            body = body,
            jwt = "",
            gricSecret = gricSecret,
            deviceId = deviceId,
            vehicle = null
        )
        if (!resp.isOk()) {
            val err = SecretMasker.redact(resp.message.ifEmpty { resp.codeStr }.ifEmpty { "未知错误" })
            throw IllegalStateException("GRIC get/token 换票失败（HTTP ${resp.httpStatus}）: $err")
        }
        val dataObj = resp.dataElement as? JsonObject
        val jwtToken = dataObj?.let {
            strField(it, "token")
                .ifEmpty { strField(it, "accessToken") }
                .ifEmpty { strField(it, "access_token") }
        }.orEmpty()
        if (jwtToken.isEmpty()) {
            throw IllegalStateException("GRIC get/token 响应中缺少 JWT 字段（请核对 tenantId=LYNKCO 与 gricSecret）")
        }
        SecretMasker.register(jwtToken, SecretMasker.PROTOCOL_STATE_SCOPE)
        val exp = GricCrypto.parseJwtExpireAtSec(jwtToken)
        return jwtToken to exp
    }

    private suspend fun requestReadFlexibleWithReauth(
        path: String,
        preferredMethod: String = "GET",
        targetBaseUrl: String,
        query: String = "",
        body: String = "",
        fallbackQuery: String = "",
        fallbackBody: String = "{}",
        gricSecret: String,
        lynkcoAppsecret: String,
        deviceId: String,
        vehicle: GricVehicleSummary?,
        initialJwt: String
    ): GricApiResponse {
        val method = preferredMethod.uppercase(Locale.US)
        val first = sendGricWithReauth(
            method = method,
            path = path,
            targetBaseUrl = targetBaseUrl,
            query = query,
            body = body,
            allow405NonJson = true,
            gricSecret = gricSecret,
            lynkcoAppsecret = lynkcoAppsecret,
            deviceId = deviceId,
            vehicle = vehicle,
            initialJwt = initialJwt
        )
        if (!isMethodNotSupported(first)) {
            return first
        }
        val (freshJwt, _) = ensureValidJwt(gricSecret, lynkcoAppsecret, deviceId, forceRefresh = false)
        return if (method == "GET") {
            sendGricWithReauth(
                method = "POST",
                path = path,
                targetBaseUrl = targetBaseUrl,
                query = fallbackQuery,
                body = fallbackBody,
                allow405NonJson = false,
                gricSecret = gricSecret,
                lynkcoAppsecret = lynkcoAppsecret,
                deviceId = deviceId,
                vehicle = vehicle,
                initialJwt = freshJwt
            )
        } else {
            sendGricWithReauth(
                method = "GET",
                path = path,
                targetBaseUrl = targetBaseUrl,
                query = fallbackQuery.ifEmpty { query },
                body = "",
                allow405NonJson = false,
                gricSecret = gricSecret,
                lynkcoAppsecret = lynkcoAppsecret,
                deviceId = deviceId,
                vehicle = vehicle,
                initialJwt = freshJwt
            )
        }
    }

    private suspend fun sendGricWithReauth(
        method: String,
        path: String,
        targetBaseUrl: String,
        query: String = "",
        body: String = "",
        allow405NonJson: Boolean,
        gricSecret: String,
        lynkcoAppsecret: String,
        deviceId: String,
        vehicle: GricVehicleSummary?,
        initialJwt: String,
        beforeDispatch: (() -> Unit)? = null
    ): GricApiResponse {
        var activeJwt = initialJwt
        for (attempt in 0..1) {
            // Refreshing credentials may outlive a scheduled command's window.
            beforeDispatch?.invoke()
            try {
                return sendGricRaw(
                    method = method,
                    path = path,
                    targetBaseUrl = targetBaseUrl,
                    query = query,
                    body = body,
                    jwt = activeJwt,
                    gricSecret = gricSecret,
                    deviceId = deviceId,
                    vehicle = vehicle,
                    allow405NonJson = allow405NonJson
                )
            } catch (auth: GricAuthException) {
                if (attempt == 0) {
                    activeJwt = ensureValidJwt(gricSecret, lynkcoAppsecret, deviceId, forceRefresh = true).first
                    continue
                }
                throw auth
            }
        }
        throw GricAuthException("GRIC 鉴权失效")
    }

    private suspend fun sendGricRaw(
        method: String,
        path: String,
        targetBaseUrl: String,
        query: String = "",
        body: String = "",
        jwt: String,
        gricSecret: String,
        deviceId: String,
        vehicle: GricVehicleSummary?,
        allow405NonJson: Boolean = false,
        oneShotCheck: (() -> Unit)? = null
    ): GricApiResponse = withContext(Dispatchers.IO) {
        val base = targetBaseUrl.trimEnd('/')
        val url = if (query.isNotEmpty()) "$base$path?$query" else "$base$path"
        val upperMethod = method.uppercase(Locale.US)
        val command = upperMethod == "POST" && path in setOf(
            EP_GRIC_CHARGE_SET_BOOKING_V2, EP_GRIC_CHARGE_SET_PLAN_V1,
            EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V1, EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V2,
            EP_GRIC_REMOTE_CONTROL, EP_GRIC_CHARGE_CONTROL
        )
        val maxAttempts = if (command) 0 else retries.coerceAtLeast(0)
        val client = if (command) httpClient.newBuilder()
            .retryOnConnectionFailure(false).followRedirects(false).build() else httpClient
        var lastIo: IOException? = null

        val vehEnc = if (vehicle != null && vehicle.vin.isNotEmpty()) {
            GricCrypto.encryptVehicleIdentifier(vehicle.vin).also {
                SecretMasker.register(it, SecretMasker.PROTOCOL_STATE_SCOPE)
            }
        } else {
            ""
        }
        val vehSeriesB64 = if (vehicle != null && vehicle.seriesCode.isNotEmpty()) {
            Base64.getEncoder().encodeToString(vehicle.seriesCode.toByteArray(Charsets.UTF_8))
        } else {
            ""
        }

        for (attempt in 0..maxAttempts) {
            val headers = GricCrypto.buildGricCommonHeaders(
                authorization = jwt,
                deviceId = deviceId,
                vehicleIdentifier = vehEnc,
                vehicleSeries = vehSeriesB64,
                vehicleBrand = vehicle?.brandCode?.ifEmpty { "LYNKCO" } ?: "LYNKCO",
                tspPlatform = vehicle?.tspPlatform?.ifEmpty { "2" } ?: "2",
                tenantId = vehicle?.tenantId?.ifEmpty { "LYNKCO" } ?: "LYNKCO",
                tsMs = clock.instant().toEpochMilli()
            )
            if (path == EP_GRIC_CAPABILITY_AVAILABLE && vehicle?.tspFramework == "5" && vehicle.modelCode.isNotBlank()) {
                headers["x-vehicle-model"] = vehicle.modelCode
            }
            val sig = GricCrypto.buildGricSignature(
                secret = gricSecret,
                method = upperMethod,
                path = path,
                query = query,
                body = body,
                headers = headers
            )
            val reqBuilder = Request.Builder().url(url)
            for ((k, v) in headers) {
                reqBuilder.header(k, v)
            }
            reqBuilder.header("x-signature", sig)
            reqBuilder.header("accept", "application/json")
            if (upperMethod == "GET" || upperMethod == "HEAD") {
                reqBuilder.method(upperMethod, null)
            } else {
                val bodyBytes = body.toByteArray(Charsets.UTF_8)
                val requestBody = if (oneShotCheck == null) bodyBytes.toRequestBody(JSON_MEDIA_TYPE)
                else object : RequestBody() {
                    override fun contentType() = JSON_MEDIA_TYPE
                    override fun contentLength() = bodyBytes.size.toLong()
                    override fun isOneShot() = true
                    override fun writeTo(sink: BufferedSink) { sink.write(bodyBytes) }
                }
                reqBuilder.method(upperMethod, requestBody)
            }

            oneShotCheck?.invoke()
            try {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val statusCode = resp.code
                    val text = resp.body?.string().orEmpty()
                    val parsed = runCatching {
                        json.parseToJsonElement(text).jsonObject
                    }.getOrElse {
                        if (allow405NonJson && statusCode == 405) {
                            return@withContext GricApiResponse(
                                httpStatus = 405,
                                json = buildJsonObject {
                                    put("code", "405")
                                    put("message", "Method Not Allowed")
                                },
                                rawText = text
                            )
                        }
                        if (statusCode == 401) {
                            throw GricAuthException("GRIC 鉴权失效（HTTP 401）")
                        }
                        throw IllegalStateException("[GRIC $upperMethod $path] 未返回有效 JSON（HTTP $statusCode）")
                    }
                    if (statusCode == 401 || isGricAuthError(parsed, statusCode)) {
                        throw GricAuthException("GRIC 鉴权失效（HTTP $statusCode）")
                    }
                    return@withContext GricApiResponse(statusCode, parsed, text, resp.headers.getDate("Date")?.time)
                }
            } catch (io: IOException) {
                lastIo = io
                if (attempt < maxAttempts) {
                    if (retryDelayMs > 0L) {
                        sleepFn(retryDelayMs)
                    }
                    continue
                }
                throw io
            }
        }
        throw lastIo ?: IOException("[GRIC $upperMethod $path] 网络请求失败")
    }

    private fun isMethodNotSupported(resp: GricApiResponse): Boolean {
        if (resp.httpStatus == 405) return true
        if (resp.isOk()) return false
        val combined = "${resp.codeStr} ${resp.message}".lowercase(Locale.US)
        return "method not supported" in combined || "method not allowed" in combined
    }

    private fun isGricAuthError(obj: JsonObject, httpStatus: Int): Boolean {
        if (httpStatus == 401) return true
        val code = (obj["code"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().lowercase(Locale.US)
        if (code in AUTH_CODES) return true
        val msg = ((obj["message"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["msg"] as? JsonPrimitive)?.contentOrNull
            ?: "").lowercase(Locale.US)
        val combined = "$code $msg"
        return AUTH_KEYWORDS.any { it in combined }
    }

    private fun buildExtendedGricMap(res: Map<String, JsonElement>): Map<String, JsonElement> {
        fun el(k: String): JsonElement = res[k] ?: JsonNull
        return linkedMapOf(
            "power_mode" to el("gric_power_mode"),
            "widget_status" to el("gric_widget_status"),
            "capabilities" to el("gric_capabilities"),
            "permissions" to el("gric_permissions"),
            "journal_log_status" to el("gric_journal_log_status"),
            "charging" to buildJsonObject {
                put("latest_soc", el("gric_charge_latest_soc"))
                put("latest_discharge_soc", el("gric_charge_latest_discharge_soc"))
                put("charging_plan", el("gric_charge_plan_new"))
                put("once_charging_plan", el("gric_charge_once_plan"))
                put("booking_charge", el("gric_charge_booking"))
                put("travel_plan", el("gric_charge_travel_plan"))
                put("booking_vtm", el("gric_charge_booking_vtm"))
            },
            "flow" to el("gric_flow"),
            "ota" to buildJsonObject {
                put("version", el("gric_ota_version"))
                put("check_app", el("gric_ota_check_app"))
                put("setting", el("gric_ota_setting"))
            },
            "car_messages" to el("gric_car_message_list"),
            "sentinel" to buildJsonObject {
                put("parking_pics", el("gric_parking_pics"))
                put("alarm_events", el("gric_sentinel_events"))
                put("photos", el("gric_sentinel_photos"))
                put("files", el("gric_sentinel_files"))
            },
            "fences" to el("gric_fences"),
            "cabin" to buildJsonObject {
                put("climate_schedules", el("gric_climate_schedules"))
                put("smart_temp", el("gric_smart_temp"))
                put("temperature_pattern", el("gric_temperature_pattern"))
                put("fragrance", el("gric_vehicle_fragrance"))
                put("fridge", el("gric_fridge_data"))
                put("freezer", el("gric_freezer_data"))
                put("oxygen_supply", el("gric_oxygen_supply"))
                put("ai_climate", el("gric_ai_climate"))
            },
            "digital_keys" to buildJsonObject {
                put("dkbs_keys", el("gric_dkbs_key_list"))
                put("ccc_keys", el("gric_dkbs_ccc_key_list"))
                put("remaining_slots", el("gric_dkbs_remaining_slots"))
                put("bks_keys", el("gric_bks_key_list"))
            },
            "vehicle_shares" to buildJsonObject {
                put("share_count", el("gric_share_count"))
                put("share_list", el("gric_share_list"))
                put("share_histories", el("gric_share_histories"))
            },
            "rankings" to buildJsonObject {
                put("mileage", el("gric_rank_mileage"))
                put("fuel_consumption", el("gric_rank_fuel"))
                put("electricity_consumption", el("gric_rank_electricity"))
            }
        )
    }

    private fun buildTravelPlanV1Payload(
        enabled: Boolean,
        time: String,
        days: List<Int>,
        acEnabled: Boolean,
        batteryWarm: Boolean,
        timerId: String
    ): String {
        val activeSet = if (enabled) days.toSet() else emptySet()
        return buildJsonObject {
            put("timerId", timerId.trim().ifEmpty { "1" })
            put("command", if (enabled) "start" else "stop")
            put("ac", if (acEnabled) "true" else "false")
            put("bw", if (batteryWarm) "1" else "0")
            put("ibh", "0")
            putJsonArray("scheduleList") {
                for (d in 1..7) {
                    addJsonObject {
                        put("day", d.toString())
                        put("startTime", time)
                        put("timerActivation", if (d in activeSet) "1" else "0")
                    }
                }
            }
        }.toString()
    }

    private fun buildTravelPlanV2Payload(
        plan: DeparturePlanConfig,
        timerId: String
    ): String {
        val enabled = plan.enabled
        val activeSet = if (enabled) plan.days.toSet() else emptySet()
        val btId = timerId.trim().toIntOrNull() ?: 1
        val dur = plan.durationMin.coerceIn(5, 30)
        val temp = plan.temperature.coerceIn(15.5, 30.0)
        val shD = plan.seatHeatDriverLevel.coerceIn(0, 3)
        val shP = plan.seatHeatPassengerLevel.coerceIn(0, 3)
        val svD = plan.seatVentDriverLevel.coerceIn(0, 3)
        val svP = plan.seatVentPassengerLevel.coerceIn(0, 3)

        return buildJsonObject {
            put("serviceId", "ZAO")
            put("command", if (enabled) "start" else "stop")
            putJsonObject("setting") {
                put("btId", btId)
                put("name", "预约出行")
                put("sts", if (enabled) 1 else 0)
                put("displaySts", if (enabled) 1 else 0)
                put("bookingType", 1)
                put("temporaryTime", "")
                putJsonArray("cycleTimes") {
                    for (d in 1..7) {
                        addJsonObject {
                            put("day", d)
                            put("sts", if (enabled && d in activeSet) 1 else 0)
                            put("time", "${plan.time}:00")
                        }
                    }
                }
                put("preHeatSts", if (plan.batteryWarm) 1 else 0)
                putJsonObject("csSetting") {
                    put("sts", if (plan.acEnabled) 1 else 0)
                    put("temp", String.format(Locale.US, "%.1f", temp))
                    put("duration", dur)
                }
                putJsonArray("heatSettings") {
                    if (shD > 0) {
                        addJsonObject {
                            put("sts", 1)
                            put("location", "11")
                            put("level", shD)
                            put("duration", dur)
                        }
                    }
                    if (shP > 0) {
                        addJsonObject {
                            put("sts", 1)
                            put("location", "19")
                            put("level", shP)
                            put("duration", dur)
                        }
                    }
                }
                putJsonArray("ventiSettings") {
                    if (svD > 0) {
                        addJsonObject {
                            put("sts", 1)
                            put("location", "11")
                            put("level", svD)
                            put("duration", dur)
                        }
                    }
                    if (svP > 0) {
                        addJsonObject {
                            put("sts", 1)
                            put("location", "19")
                            put("level", svP)
                            put("duration", dur)
                        }
                    }
                }
                putJsonObject("whlSetting") {
                    put("sts", if (plan.steeringHeat) 1 else 0)
                    put("duration", dur)
                    put("level", if (plan.steeringHeat) 3 else 0)
                }
            }
        }.toString()
    }

    private fun validateHhmm(raw: String): String {
        val cleaned = raw.trim()
        val parts = cleaned.split(':')
        require(parts.size == 2 && parts[0].length == 2 && parts[1].length == 2 && parts[0].all { it.isDigit() } && parts[1].all { it.isDigit() }) {
            "departureTime 格式须为 HH:MM: $raw"
        }
        val h = parts[0].toInt()
        val m = parts[1].toInt()
        require(h in 0..23 && m in 0..59) { "departureTime 时刻越界: $raw" }
        return cleaned
    }

    private fun formatRespError(resp: GricApiResponse): String {
        val ec = resp.codeStr
        val em = resp.message
        val raw = when {
            ec.isNotEmpty() && em.isNotEmpty() -> "$ec: $em"
            em.isNotEmpty() -> em
            ec.isNotEmpty() -> ec
            else -> "业务返回非成功"
        }
        return SecretMasker.redact(raw).take(140)
    }

    private fun strField(obj: JsonObject, key: String): String {
        val prim = obj[key] as? JsonPrimitive ?: return ""
        if (prim.booleanOrNull != null && !prim.isString) return ""
        return prim.contentOrNull?.trim().orEmpty()
    }

    companion object {
        private const val JWT_SAFETY_MARGIN_SEC = 120L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        const val EP_GRIC_GET_TOKEN = "/ms-midground-user/api/v1.0/user/auth/get/token"
        const val EP_GRIC_FAVORITE_VEHICLES = "/ms-vehicle-core/api/v1.0/vehicle/favorite-vehicles"
        const val EP_GRIC_VEHICLE_DETAIL = "/ms-vehicle-account/api/v1.0/vehicle-detail"
        const val EP_GRIC_VEHICLE_STATUS_LATEST = "/ms-vehicle-status/api/v2.0/vehicle/status/latest"
        const val EP_GRIC_VEHICLE_STATUS_QRVS = "/ms-vehicle-status/api/v1.0/vehicle/status/qrvs"
        const val EP_GRIC_MESSAGE_COUNT = "/ms-app-message-center/api/v1.0/car/message/messageCount"
        const val EP_GRIC_MESSAGE_COUNT_V2 = "/ms-app-message-center/api/v2.0/car/message/messageCount"

        const val EP_GRIC_POWER_MODE = "/ms-vehicle-status/api/v1.0/vehicle/status/powerMode"
        const val EP_GRIC_WIDGET_STATUS = "/ms-vehicle-status/api/v2.0/vehicle/status/widget"
        const val EP_GRIC_CAPABILITY_AVAILABLE = "/ms-vehicle-capability-set/api/app/v1/vehicle/capability/available"
        const val EP_GRIC_PERMISSIONS = "/ms-app-bff/api/1.0/permissions"

        const val EP_GRIC_JOURNAL_LOG_ON_OFF = "/ms-vehicle-trail/api/v1.0/journalLog/onOff"
        const val EP_GRIC_TRIP_LIST = "/ms-vehicle-trail/api/v1.0/journalLog/trip/listForPage"
        const val EP_GRIC_TRACKPOINT_LIST = "/ms-vehicle-trail/api/v1.0/journalLog/trackpoint/list"
        const val EP_GRIC_RANK_MILEAGE = "/ms-vehicle-trail/api/v1.0/rank/getMileage"
        const val EP_GRIC_RANK_FUEL = "/ms-vehicle-trail/api/v1.0/rank/getFuelConsumption"
        const val EP_GRIC_RANK_ELECTRICITY = "/ms-vehicle-trail/api/v1.0/rank/getElectricityConsumption"

        const val EP_GRIC_CHARGE_RECORD_QUERY = "/ms-charge-manage/api/v1.0/charge/record/query"
        const val EP_GRIC_CHARGE_LATEST_SOC = "/ms-charge-manage/api/v1.0/charge/getLatestSoc"
        const val EP_GRIC_CHARGE_LATEST_DISCHARGE_SOC = "/ms-charge-manage/api/v1.0/charge/getLatestDischargeSoc"
        const val EP_GRIC_CHARGE_PLAN_NEW = "/ms-charge-manage/api/v1.0/charge/getChargingPlanNew"
        const val EP_GRIC_CHARGE_ONCE_PLAN = "/ms-charge-manage/api/v1.0/charge/getOnceChargingPlan"
        const val EP_GRIC_CHARGE_BOOKING = "/ms-charge-manage/api/v2.0/charge/getBookingCharge"
        const val EP_GRIC_CHARGE_SET_BOOKING_V2 = "/ms-charge-manage/api/v2.0/charge/setBookingCharge"
        const val EP_GRIC_CHARGE_SET_PLAN_V1 = "/ms-charge-manage/api/v1.0/charge/setChargingPlan"
        const val EP_GRIC_VALLEY_CHARGE = "/ms-ai-cloud/api/v1.0/trough/charge"
        const val EP_GRIC_CHARGE_TRAVEL_PLAN_V2 = "/ms-charge-manage/api/v2.0/charge/getTravelPlan"
        const val EP_GRIC_CHARGE_TRAVEL_PLAN_NEW = "/ms-charge-manage/api/v1.0/charge/getLatestTravelPlanNew"
        const val EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V2 = "/ms-charge-manage/api/v2.0/charge/setTravelPlan"
        const val EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V1 = "/ms-charge-manage/api/v1.0/charge/setTravelPlan"
        const val EP_GRIC_CHARGE_BOOKING_VTM = "/ms-charge-manage/api/v1.0/charge/getBookingVtm"

        const val EP_GRIC_FLOW_QUERY = "/ms-mno-service/api/v1.0/vehicle-mno/flow/query"
        const val EP_GRIC_FLOW_QUERY_FALLBACK = "/ms-mno-service/api/v1.0/ban/ma/flow/query"

        const val EP_GRIC_OTA_VERSION = "/ms-ota-server/api/v1.0/ota/version/query"
        const val EP_GRIC_OTA_CHECK_APP = "/ms-ota-server/api/v1.0/ota/check/app"
        const val EP_GRIC_OTA_SETTING = "/ms-ota-server/api/v1.0/ota/setting/query"

        const val EP_GRIC_CAR_MESSAGE_LIST_V2 = "/ms-app-message-center/api/v2.0/car/message/list"
        const val EP_GRIC_CAR_MESSAGE_LIST_INDEX = "/ms-app-message-center/api/v1.0/car/message/list/indexMessage"

        const val EP_GRIC_SENTINEL_PHOTOS = "/ms-vehicle-guard/api/v1.0/sentinel/queryPhotoList"
        const val EP_GRIC_SENTINEL_FILES = "/ms-vehicle-guard/api/v1.0/sentinel/getFileList"
        const val EP_GRIC_SENTINEL_PIC_LIST_V2 = "/sentinel-monitoring-service/api/v2.0/pic/list"
        const val EP_GRIC_SENTINEL_PIC_LIST_V1 = "/sentinel-monitoring-service/api/v1/pic/list"
        const val EP_GRIC_SENTINEL_ALARM_EVENTS_V2 = "/sentinel-monitoring-service/api/v2.0/alarm/event/query"
        const val EP_GRIC_SENTINEL_ALARM_EVENTS_V1 = "/sentinel-monitoring-service/api/v1/alarm/event/query"

        const val EP_GRIC_FENCE_PAGE = "/ms-vehicle-defence/api/v1.0/fence/page"

        const val EP_GRIC_CLIMATE_SCHEDULES = "/ms-app-bff/api/v1.0/climate/getScheduleList"
        const val EP_GRIC_SMART_TEMP = "/ms-app-bff/api/v1.0/remoteControl/getSmartTemp"
        const val EP_GRIC_TEMP_PATTERN = "/ms-remote-control/api/v1.0/remoteControl/temperature/get/pattern"
        const val EP_GRIC_VEHICLE_FRAGRANCE = "/ms-app-bff/api/v1.0/remoteControl/queryVehicleFragrance"
        const val EP_GRIC_FRIDGE_DATA = "/ms-app-bff/api/v1.0/remoteControl/queryFridgeData"
        const val EP_GRIC_FREEZER_DATA = "/ms-app-bff/api/v1.0/remoteControl/queryFreezerData"
        const val EP_GRIC_OXYGEN_SUPPLY = "/ms-remote-control/api/v1.0/remoteControl/getOxygenSupply"
        const val EP_GRIC_AI_CLIMATE = "/ms-remote-control/api/v1.0/remoteControl/queryAiClimate"

        const val EP_GRIC_DKBS_KEY_LIST = "/ms-tsp-dkbs-geely/api/v2.0/app/digital-key-center/key-list"
        const val EP_GRIC_DKBS_CCC_KEY_LIST = "/ms-tsp-dkbs-geely/api/v2.0/app/digital-key-center/get-ccc-key-list"
        const val EP_GRIC_DKBS_REMAINING_SLOTS = "/ms-tsp-dkbs-geely/api/v1.0/app/digital-key-center/get-remaining-slot-quantity"
        const val EP_GRIC_BKS_KEY_LIST = "/ms-tsp-bks-geely/api/v1.5/digital-key-center/key-list"
        const val EP_GRIC_SHARE_COUNT = "/ms-tsp-user-vehicle/api/v1.0/vehicle-shares/owner/share-count"
        const val EP_GRIC_SHARE_LIST = "/ms-tsp-user-vehicle/api/v1.0/vehicle-shares/owner/share-list"
        const val EP_GRIC_SHARE_HISTORIES = "/ms-tsp-user-vehicle/api/v1.0/vehicle-shares/owner/share-histories"

        const val EP_GRIC_REMOTE_CONTROL = "/ms-remote-control/api/v1.0/remoteControl/control"
        const val EP_GRIC_REMOTE_CONTROL_QUERY = "/ms-remote-control/api/v1.0/remoteControl/queryProcessResult"
        const val EP_GRIC_CHARGE_CONTROL = "/ms-charge-manage/api/v1.0/charge/control"

        private val AUTH_CODES = setOf(
            "user-not-login",
            "user-login-invalid-expired",
            "401",
            "10001",
            "10002",
            "40001",
            "token_invalid",
            "token_expired",
            "unauthorized",
            "auth_invalid",
            "invalid_token",
            "not_login",
            "session_expired",
            "kick_out",
            "relogin"
        )

        private val AUTH_KEYWORDS = listOf(
            "user-not-login",
            "user-login-invalid-expired",
            "未登录",
            "登录状态失效",
            "登录失效",
            "重新登录",
            "token无效",
            "token失效",
            "token过期",
            "unauthorized",
            "token expired",
            "invalid token",
            "not login"
        )
    }
}
