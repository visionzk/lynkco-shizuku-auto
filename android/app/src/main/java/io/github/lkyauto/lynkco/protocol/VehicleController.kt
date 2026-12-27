package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.LynkCoClock
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.format.DateTimeFormatter

data class VehicleUiState(
    val isLoading: Boolean = false,
    val snapshot: VehicleSnapshot? = null,
    val errorMessage: String = "",
    val lastCheckStatus: String = "",
    val lastRefreshedAtIso: String = "",
    val tripsLoading: Boolean = false,
    val tripsPage: Int = 1,
    val tripsTotal: Int? = null,
    val trips: List<DrivingTripItem> = emptyList(),
    val tripsError: String = "",
    val selectedTripId: String = "",
    val trackPointsLoading: Boolean = false,
    val trackPoints: List<DrivingTrackPoint> = emptyList(),
    val trackPointsError: String = "",
    val chargeRecordsLoading: Boolean = false,
    val chargeRecordsPage: Int = 1,
    val chargeRecordsTotal: Int? = null,
    val chargeRecords: List<ChargeRecordItem> = emptyList(),
    val chargeRecordsError: String = ""
)

class VehicleController(
    private val fetchLayer1Snapshot: suspend (AppConfig) -> VehicleSnapshot,
    private val gricApiClient: GricApiClient,
    private val configStore: EncryptedConfigStore,
    private val stateStore: ProtocolStateStore,
    private val vehicleCacheStore: VehicleCacheStore,
    private val clock: Clock = Clock.system(LynkCoClock.CHINA_ZONE)
) {
    private val _uiState = MutableStateFlow(VehicleUiState())
    val uiState: StateFlow<VehicleUiState> = _uiState.asStateFlow()

    private val refreshMutex = Mutex()

    fun loadCached() {
        val cache = vehicleCacheStore.load()
        val runtime = stateStore.load()
        _uiState.update { cur ->
            cur.copy(
                snapshot = cache.lastVehicleSnapshot ?: cur.snapshot,
                trips = if (cache.cachedTrips.isNotEmpty()) cache.cachedTrips else cur.trips,
                lastCheckStatus = runtime.lastVehicleCheckStatus.ifEmpty { cur.lastCheckStatus },
                lastRefreshedAtIso = cache.lastVehicleSnapshot?.checkedAtIso
                    ?.ifEmpty { runtime.lastVehicleCheckAtIso }
                    ?: cur.lastRefreshedAtIso
            )
        }
    }

    suspend fun refreshSnapshot(forceRefresh: Boolean = false): VehicleSnapshot = refreshMutex.withLock {
        if (!forceRefresh && _uiState.value.snapshot == null) {
            loadCached()
        }
        _uiState.update { it.copy(isLoading = true, errorMessage = "") }

        val nowIso = DateTimeFormatter.ISO_OFFSET_DATE_TIME
            .withZone(LynkCoClock.CHINA_ZONE)
            .format(clock.instant())
        val config = configStore.load()
        if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            val msg = "当前处于云端联动模式，已禁止本机协议刷新车况防顶号"
            _uiState.update { it.copy(isLoading = false, errorMessage = msg) }
            return VehicleSnapshot(
                ok = false,
                checkedAtIso = nowIso,
                errorKind = "cloud_linked_blocked",
                errorMessage = msg
            )
        }

        return try {
            val layer1 = fetchLayer1Snapshot(config)
            val checkedAt = layer1.checkedAtIso.ifEmpty { nowIso }

            if (!layer1.ok) {
                val status = if (layer1.errorKind == "auth_invalid") "auth_invalid" else "failed"
                val safeErr = SecretMasker.redact(layer1.errorMessage.ifEmpty { "车辆档案采集失败" })
                stateStore.update { st ->
                    st.copy(
                        lastVehicleCheckAtIso = checkedAt,
                        lastVehicleCheckStatus = status
                    )
                }
                _uiState.update { cur ->
                    cur.copy(
                        isLoading = false,
                        errorMessage = safeErr,
                        lastCheckStatus = status,
                        lastRefreshedAtIso = checkedAt
                    )
                }
                return layer1.copy(checkedAtIso = checkedAt, errorMessage = safeErr)
            }

            val gricData = if (config.gricSecret.isNotBlank()) {
                gricApiClient.fetchCoreAndExtended(
                    gricSecret = config.gricSecret,
                    lynkcoAppsecret = config.lynkcoAppsecret,
                    includeExtended = true
                )
            } else {
                GricSnapshotData(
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

            val mergedEndpoints = linkedMapOf<String, EndpointCallStatus>().apply {
                putAll(layer1.endpointStatuses)
                putAll(gricData.endpointStatuses)
            }
            val merged = layer1.copy(
                ok = true,
                checkedAtIso = checkedAt,
                gricStatus = gricData.status,
                gricMessage = SecretMasker.redact(gricData.message),
                gricVehicles = gricData.vehicles,
                gricVehicleDetail = gricData.vehicleDetail,
                gricVehicleStatus = gricData.vehicleStatus,
                unreadCarMessages = gricData.unreadCarMessages,
                jwtExpiresInSec = gricData.jwtExpiresInSec,
                extendedGric = gricData.extendedGric,
                endpointStatuses = mergedEndpoints
            )

            val checkStatus = when {
                config.gricSecret.isNotBlank() && gricData.status != "ok" -> "partial"
                else -> "ok"
            }

            vehicleCacheStore.saveSnapshot(merged)
            stateStore.update { st ->
                st.copy(
                    lastVehicleCheckAtIso = checkedAt,
                    lastVehicleCheckStatus = checkStatus
                )
            }

            _uiState.update { cur ->
                cur.copy(
                    isLoading = false,
                    snapshot = merged,
                    errorMessage = if (checkStatus == "partial") merged.gricMessage else "",
                    lastCheckStatus = checkStatus,
                    lastRefreshedAtIso = checkedAt
                )
            }
            merged
        } catch (exc: Exception) {
            val safeErr = SecretMasker.redact(exc.message ?: exc.toString()).take(180)
            stateStore.update { st ->
                st.copy(
                    lastVehicleCheckAtIso = nowIso,
                    lastVehicleCheckStatus = "failed"
                )
            }
            _uiState.update { cur ->
                cur.copy(
                    isLoading = false,
                    errorMessage = safeErr,
                    lastCheckStatus = "failed",
                    lastRefreshedAtIso = nowIso
                )
            }
            VehicleSnapshot(
                ok = false,
                checkedAtIso = nowIso,
                errorKind = "failed",
                errorMessage = safeErr
            )
        }
    }

    suspend fun loadTripsPage(page: Int = 1, pageSize: Int = 20): GricPagedTripsResult {
        val pn = page.coerceAtLeast(1)
        val ps = pageSize.coerceAtLeast(1)
        _uiState.update { it.copy(tripsLoading = true, tripsError = "") }

        val config = configStore.load()
        if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            val msg = "当前处于云端联动模式，已禁止本机协议查询行程防顶号"
            _uiState.update { it.copy(tripsLoading = false, tripsError = msg) }
            return GricPagedTripsResult(false, msg, "", pn, ps, null, emptyList())
        }
        if (config.gricSecret.isBlank()) {
            val msg = "请先配置 GRIC 密钥后再查询行程记录"
            _uiState.update { it.copy(tripsLoading = false, tripsError = msg) }
            return GricPagedTripsResult(false, msg, "", pn, ps, null, emptyList())
        }

        val vehicle = currentSelectedVehicle()
        val res = gricApiClient.fetchTripsPage(
            current = pn,
            pageSize = ps,
            gricSecret = config.gricSecret,
            lynkcoAppsecret = config.lynkcoAppsecret,
            vehicle = vehicle
        )
        if (res.ok) {
            if (pn == 1) {
                vehicleCacheStore.saveTrips(res.trips)
            }
            _uiState.update { cur ->
                cur.copy(
                    tripsLoading = false,
                    tripsPage = pn,
                    tripsTotal = res.total,
                    trips = res.trips,
                    tripsError = ""
                )
            }
        } else {
            _uiState.update { cur ->
                cur.copy(
                    tripsLoading = false,
                    tripsError = SecretMasker.redact(res.message)
                )
            }
        }
        return res
    }

    suspend fun loadTrackPoints(trip: DrivingTripItem): GricTrackPointsResult {
        _uiState.update {
            it.copy(
                selectedTripId = trip.tripId,
                trackPointsLoading = true,
                trackPointsError = ""
            )
        }
        if (trip.tripId.isBlank()) {
            if (trip.trackPoints.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        trackPointsLoading = false,
                        trackPoints = trip.trackPoints,
                        trackPointsError = ""
                    )
                }
                return GricTrackPointsResult(true, "使用行程内联轨迹点", "", "", trip.trackPoints)
            }
            val msg = "行程 ID 为空，无法查询轨迹"
            _uiState.update { it.copy(trackPointsLoading = false, trackPointsError = msg) }
            return GricTrackPointsResult(false, msg, "", "", emptyList())
        }

        val config = configStore.load()
        if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            val msg = "当前处于云端联动模式，已禁止本机协议查询轨迹防顶号"
            _uiState.update { it.copy(trackPointsLoading = false, trackPointsError = msg) }
            return GricTrackPointsResult(false, msg, "", trip.tripId, emptyList())
        }
        if (config.gricSecret.isBlank()) {
            val msg = "请先配置 GRIC 密钥后再查询 GPS 轨迹"
            _uiState.update { it.copy(trackPointsLoading = false, trackPointsError = msg) }
            return GricTrackPointsResult(false, msg, "", trip.tripId, emptyList())
        }

        val vehicle = currentSelectedVehicle()
        val res = gricApiClient.fetchTripTrackPoints(
            tripId = trip.tripId,
            tripReportTime = trip.tripReportTime,
            gricSecret = config.gricSecret,
            lynkcoAppsecret = config.lynkcoAppsecret,
            vehicle = vehicle
        )
        val effectivePoints = if (res.ok && res.trackPoints.isNotEmpty()) {
            res.trackPoints
        } else if (trip.trackPoints.isNotEmpty()) {
            trip.trackPoints
        } else {
            res.trackPoints
        }
        val effectiveOk = res.ok || effectivePoints.isNotEmpty()
        _uiState.update { cur ->
            cur.copy(
                trackPointsLoading = false,
                trackPoints = effectivePoints,
                trackPointsError = if (effectiveOk) "" else SecretMasker.redact(res.message)
            )
        }
        return res.copy(ok = effectiveOk, trackPoints = effectivePoints)
    }

    suspend fun loadChargeRecordsPage(page: Int = 1, pageSize: Int = 20): GricPagedChargeRecordsResult {
        val pn = page.coerceAtLeast(1)
        val ps = pageSize.coerceAtLeast(1)
        _uiState.update { it.copy(chargeRecordsLoading = true, chargeRecordsError = "") }

        val config = configStore.load()
        if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            val msg = "当前处于云端联动模式，已禁止本机协议查询充电记录防顶号"
            _uiState.update { it.copy(chargeRecordsLoading = false, chargeRecordsError = msg) }
            return GricPagedChargeRecordsResult(false, msg, "", pn, ps, null, emptyList())
        }
        if (config.gricSecret.isBlank()) {
            val msg = "请先配置 GRIC 密钥后再查询充电记录"
            _uiState.update { it.copy(chargeRecordsLoading = false, chargeRecordsError = msg) }
            return GricPagedChargeRecordsResult(false, msg, "", pn, ps, null, emptyList())
        }

        val vehicle = currentSelectedVehicle()
        val res = gricApiClient.fetchChargeRecordsPage(
            current = pn,
            pageSize = ps,
            gricSecret = config.gricSecret,
            lynkcoAppsecret = config.lynkcoAppsecret,
            vehicle = vehicle
        )
        if (res.ok) {
            _uiState.update { cur ->
                cur.copy(
                    chargeRecordsLoading = false,
                    chargeRecordsPage = pn,
                    chargeRecordsTotal = res.total,
                    chargeRecords = res.records,
                    chargeRecordsError = ""
                )
            }
        } else {
            _uiState.update { cur ->
                cur.copy(
                    chargeRecordsLoading = false,
                    chargeRecordsError = SecretMasker.redact(res.message)
                )
            }
        }
        return res
    }

    fun setExternalLoading(
        snapshotLoading: Boolean? = null,
        tripsLoading: Boolean? = null,
        trackPointsLoading: Boolean? = null,
        chargeRecordsLoading: Boolean? = null,
        selectedTripId: String? = null
    ) {
        _uiState.update { cur ->
            cur.copy(
                isLoading = snapshotLoading ?: cur.isLoading,
                tripsLoading = tripsLoading ?: cur.tripsLoading,
                trackPointsLoading = trackPointsLoading ?: cur.trackPointsLoading,
                chargeRecordsLoading = chargeRecordsLoading ?: cur.chargeRecordsLoading,
                selectedTripId = selectedTripId ?: cur.selectedTripId
            )
        }
    }

    fun applyExternalSnapshot(snapshot: VehicleSnapshot, errorMessage: String = "", status: String = "ok") {
        if (snapshot.ok) {
            runCatching { vehicleCacheStore.saveSnapshot(snapshot) }
        }
        _uiState.update { cur ->
            cur.copy(
                isLoading = false,
                snapshot = if (snapshot.ok || cur.snapshot == null) snapshot else cur.snapshot,
                errorMessage = errorMessage,
                lastCheckStatus = status,
                lastRefreshedAtIso = snapshot.checkedAtIso.ifEmpty { cur.lastRefreshedAtIso }
            )
        }
    }

    fun applyExternalTrips(page: Int, total: Int?, trips: List<DrivingTripItem>, error: String = "") {
        if (error.isEmpty() && page == 1 && trips.isNotEmpty()) {
            runCatching { vehicleCacheStore.saveTrips(trips) }
        }
        _uiState.update { cur ->
            cur.copy(
                tripsLoading = false,
                tripsPage = page,
                tripsTotal = total ?: cur.tripsTotal,
                trips = if (error.isEmpty()) trips else cur.trips,
                tripsError = error
            )
        }
    }

    fun applyExternalTrackPoints(tripId: String, points: List<DrivingTrackPoint>, error: String = "") {
        _uiState.update { cur ->
            cur.copy(
                selectedTripId = tripId,
                trackPointsLoading = false,
                trackPoints = if (error.isEmpty()) points else emptyList(),
                trackPointsError = error
            )
        }
    }

    fun applyExternalChargeRecords(page: Int, total: Int?, records: List<ChargeRecordItem>, error: String = "") {
        _uiState.update { cur ->
            cur.copy(
                chargeRecordsLoading = false,
                chargeRecordsPage = page,
                chargeRecordsTotal = total ?: cur.chargeRecordsTotal,
                chargeRecords = if (error.isEmpty()) records else cur.chargeRecords,
                chargeRecordsError = error
            )
        }
    }

    private fun currentSelectedVehicle(): GricVehicleSummary? {
        val snap = _uiState.value.snapshot ?: vehicleCacheStore.load().lastVehicleSnapshot ?: return null
        return snap.gricVehicleDetail
            ?: snap.gricVehicles.firstOrNull { it.defaultCarFlag }
            ?: snap.gricVehicles.firstOrNull()
    }
}
