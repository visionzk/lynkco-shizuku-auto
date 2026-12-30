package io.github.lkyauto.lynkco.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

val VALID_DEPARTURE_MODES: Set<String> = setOf("native_fallback", "cloud_only", "native_only")
val VALID_DEPARTURE_AC_MODES: Set<String> = setOf("normal", "rapid_warm", "rapid_cool")

interface LynkCoSessionProvider {
    suspend fun fetchGricAccessCode(lynkcoAppsecret: String = ""): String
    fun currentDeviceId(): String
}

@Serializable
data class DeparturePlanConfig(
    val enabled: Boolean = false,
    val mode: String = "native_fallback",
    val time: String = "07:30",
    val days: List<Int> = listOf(1, 2, 3, 4, 5),
    val acEnabled: Boolean = true,
    val acMode: String = "normal",
    val temperature: Double = 22.0,
    val durationMin: Int = 15,
    val batteryWarm: Boolean = false,
    val seatHeatDriverLevel: Int = 0,
    val seatHeatPassengerLevel: Int = 0,
    val seatVentDriverLevel: Int = 0,
    val seatVentPassengerLevel: Int = 0,
    val steeringHeat: Boolean = false,
    val defrost: Boolean = false,
    val cabinVentilation: Boolean = false,
    val notifyOnRun: Boolean = true,
    val nativeStatus: String = "idle",
    val nativeMessage: String = "",
    val nativeSyncedAtIso: String = "",
    val localFallbackActive: Boolean = false,
    val lastLocalRunDate: String = "",
    val lastLocalRunAtIso: String = "",
    val lastLocalRunStatus: String = "",
    val lastLocalRunSummary: String = ""
) {
    fun hasAnyLocalComfortAction(): Boolean =
        acEnabled ||
            seatHeatDriverLevel > 0 ||
            seatHeatPassengerLevel > 0 ||
            seatVentDriverLevel > 0 ||
            seatVentPassengerLevel > 0 ||
            steeringHeat ||
            defrost ||
            cabinVentilation
}

@Serializable
data class CouponSeenRecord(
    val status: String = "",
    val tsSec: Long = 0L,
    val name: String = "",
    val value: String = ""
)

@Serializable
data class CouponClaimRecord(
    val id: String = "",
    val couponCode: String = "",
    val name: String = "",
    val value: String = "",
    val validity: String = "",
    val claimedAtIso: String = "",
    val status: String = "claimed",
    val message: String = ""
)

@Serializable
data class AftersaleCouponState(
    val seenIds: Map<String, CouponSeenRecord> = emptyMap(),
    val totalClaimedCount: Int = 0,
    val lastClaimedItems: List<CouponClaimRecord> = emptyList(),
    val retryAfterEpochSec: Long? = null
)

@Serializable
enum class CouponDecision {
    CLAIMABLE_FREE,
    ALREADY_CLAIMED,
    INELIGIBLE_CACHED,
    SKIPPED_PAID,
    UNAVAILABLE
}

@Serializable
data class CouponCategorySummary(
    val id: String = "",
    val categoryName: String = "",
    val couponCount: Int = 0
)

@Serializable
data class CouponCountsSummary(
    val total: Int = 0,
    val claimableFree: Int = 0,
    val alreadyClaimed: Int = 0,
    val ineligibleCached: Int = 0,
    val skippedPaid: Int = 0,
    val unavailable: Int = 0
)

@Serializable
data class CouponCandidateInfo(
    val id: String = "",
    val couponCode: String = "",
    val name: String = "",
    val value: String = "",
    val validity: String = "",
    val categoryName: String = "",
    val decision: CouponDecision = CouponDecision.UNAVAILABLE,
    val reason: String = "",
    val buttonText: String = "",
    val remainCount: Int? = null
)

@Serializable
data class CouponScanResult(
    val ok: Boolean = false,
    val dryRun: Boolean = false,
    val status: String = "",
    val categories: List<CouponCategorySummary> = emptyList(),
    val items: List<CouponCandidateInfo> = emptyList(),
    val claimable: List<CouponCandidateInfo> = emptyList(),
    val counts: CouponCountsSummary = CouponCountsSummary(),
    val claimed: List<CouponClaimRecord> = emptyList(),
    val alreadyClaimedOnSubmit: List<CouponClaimRecord> = emptyList(),
    val ineligible: List<CouponClaimRecord> = emptyList(),
    val unavailable: List<CouponClaimRecord> = emptyList(),
    val failed: List<CouponClaimRecord> = emptyList(),
    val writeCalls: Int = 0,
    val riskStopped: Boolean = false,
    val authError: Boolean = false,
    val errorKind: String = "",
    val errorMessage: String = "",
    val checkedAtIso: String = "",
    val updatedState: AftersaleCouponState = AftersaleCouponState()
)

@Serializable
enum class ProbeSessionState {
    VALID,
    LOGGED_OUT,
    AUTH_INVALID,
    CHECK_FAILED
}

@Serializable
data class SessionProbeResult(
    val state: ProbeSessionState,
    val message: String = "",
    val tokenRefreshed: Boolean = false,
    val checkedAtIso: String = "",
    val coPoints: String = "",
    val alreadySigned: Boolean? = null
)

@Serializable
data class ProfileMedalItem(
    val name: String = "",
    val levelName: String = "",
    val expiredDate: String = "",
    val wearing: Boolean = false
)

@Serializable
data class ProfileCountsInfo(
    val pointBalance: String = "",
    val growth: Int? = null,
    val couponCount: Int? = null,
    val medalCount: Int? = null,
    val collectionCount: Int? = null,
    val focusCount: Int? = null,
    val fansCount: Int? = null,
    val publishCount: Int? = null
)

@Serializable
data class ExpiringEnergyInfo(
    val point: Int? = null,
    val expiredDate: String? = null
)

@Serializable
data class UserProfileInfo(
    val displayName: String = "",
    val brandCode: String = "",
    val channelName: String = "",
    val createdAt: String = "",
    val updatedAt: String = "",
    val isCarOwner: Boolean? = null,
    val memberLevel: String = "",
    val memberLevelNum: Int? = null,
    val memberLevelExpireAt: String = "",
    val memberGrowth: String = "",
    val vehicleIdentify: String = "",
    val communityIdentify: List<String> = emptyList(),
    val medals: List<ProfileMedalItem> = emptyList(),
    val counts: ProfileCountsInfo = ProfileCountsInfo(),
    val expiringEnergy: ExpiringEnergyInfo = ExpiringEnergyInfo(),
    val mobile: String = "",
    val email: String = "",
    val realName: String = "",
    val idCode: String = "",
    val loginIp: String = ""
)

@Serializable
data class SimCertInfo(
    val authStatus: String = "",
    val authResult: String = "",
    val authDate: String = "",
    val ownerType: String = "",
    val categoryName: String = ""
)

@Serializable
data class DirectVehicleInfo(
    val vin: String = "",
    val vinMasked: String = "",
    val plateNo: String = "",
    val plateMasked: String = "",
    val vehicleType: String = "",
    val vehicleTypeName: String = "",
    val saleVersionName: String = "",
    val yearEditionName: String = "",
    val engineName: String = "",
    val transmissionName: String = "",
    val steeringWheelPosition: String = "",
    val marketName: String = "",
    val colorCode: String = "",
    val colorName: String = "",
    val appearanceName: String = "",
    val itemName: String = "",
    val pno18: String = "",
    val categoryPath: String = "",
    val skuImg: String = "",
    val iccid: String = "",
    val imsi: String = "",
    val msisdn: String = "",
    val tboxId: String = "",
    val simCert: SimCertInfo? = null
)

@Serializable
data class GricVehicleSummary(
    val vin: String = "",
    val vinMasked: String = "",
    val plateNo: String = "",
    val plateMasked: String = "",
    val modelName: String = "",
    val itemName: String = "",
    val seriesCode: String = "",
    val colorName: String = "",
    val tspHost: String = "",
    val tspPlatform: String = "2",
    val tboxPlatform: String = "",
    val tenantId: String = "LYNKCO",
    val brandCode: String = "LYNKCO",
    val defaultCarFlag: Boolean = false,
    val iccid: String = "",
    val imsi: String = "",
    val msisdn: String = "",
    val tboxId: String = "",
    val modelCode: String = "",
    val tspFramework: String = "",
    val engineStartSupported: Boolean = false
)

@Serializable
data class VehicleEnergyStatus(
    val socPct: Double? = null,
    val evRangeKm: Double? = null,
    val evRange100Km: Double? = null,
    val evRange20Km: Double? = null,
    val fuelLevelPct: Double? = null,
    val fuelLevelL: Double? = null,
    val fuelRangeKm: Double? = null,
    val totalRangeKm: Double? = null,
    val odometerKm: Double? = null,
    val evOdometerKm: Double? = null,
    val avgPowerConsumption: Double? = null,
    val battery12v: Double? = null,
    val hvBatteryTempC: Double? = null,
    val hvBatteryVoltage: Double? = null,
    val sohPct: Double? = null,
    val batteryTempSmartC: Double? = null,
    val chargeMode: String? = null,
    val chargeLidStatus: String? = null,
    val discharging: Boolean? = null
)

@Serializable
data class VehicleChargingStatus(
    val status: String? = null,
    val isCharging: Boolean? = null,
    val isPluggedIn: Boolean? = null,
    val isScheduledCharging: Boolean? = null,
    val chargePhaseCode: String = "",
    val chargeStatusLabel: String = "",
    val chargerConnectionStatus: String? = null,
    val dcConnectStatus: String? = null,
    val chargeSts: String? = null,
    val healthChargingActive: Boolean? = null,
    val healthChargingSupported: Boolean? = null,
    val targetSoc: Int? = null,
    val scheduledStart: String = "",
    val scheduledEnd: String = "",
    val powerKw: Double? = null,
    val timeToFullMin: Int? = null,
    // A saved reservation remains enabled even when the car is unplugged.
    val bookingEnabled: Boolean? = null,
    val bookingGroupId: Int? = null,
    val bookingTimerId: String? = null,
    val singleDailyBooking: SingleDailyBooking? = null,
    val bookingPriorityToSoc: Boolean? = null,
    val bookingRepeat: Boolean? = null,
    val bookingSource: String = "",
    // An old clock can be retained even if the active rule is now "when plugged in".
    val bookingStartOnPlug: Boolean = false,
    val healthChargingSignal: String = "",
    // Only normalized times and flags. Never store a raw vehicle response in UI diagnostics.
    val chargeReadbackSummary: String = "",
    // Choices for overlapping disabled plans. Omit any with ambiguous IDs.
    val inactiveBookingOptions: List<BookingChargeConfig> = emptyList()
)

@Serializable
data class ValleyChargeResult(
    val ok: Boolean = false,
    val message: String = "",
    val province: String = "",
    val city: String = "",
    val adcode: String = "",
    val month: String = "",
    val optimalTime: String = "",
    val startTime: String = "",
    val endTime: String = ""
)

@Serializable
data class SingleDailyBooking(
    val start: String,
    val end: String,
    val enabled: Boolean,
    val model: String?
)

@Serializable
data class BookingChargeConfig(
    val enabled: Boolean = true,
    val startTime: String = "22:00",
    val endTime: String = "08:00",
    val priorityToSoc: Boolean = false,
    val repeat: Boolean = true,
    val groupId: Int = 1,
    // Read-only identity of the plan presented in the editor. Never sent to the cloud API.
    val observedTimerId: String? = null,
    val observedGroup: Boolean = false,
    val observedSingleDaily: SingleDailyBooking? = null
)

@Serializable
data class BookingChargeResult(
    val ok: Boolean = false,
    val message: String = "",
    val protocolVersion: String = "",
    val commandStatus: String = "",
    val sessionId: String = "",
    val enabled: Boolean = false,
    val startTime: String = "",
    val endTime: String = ""
)

@Serializable
data class VehicleTireInfo(
    val pressureBar: Double? = null,
    val pressureKpa: Double? = null,
    val temperatureC: Double? = null,
    val warningStatus: String? = null
)

@Serializable
data class VehicleTiresStatus(
    val fl: VehicleTireInfo = VehicleTireInfo(),
    val fr: VehicleTireInfo = VehicleTireInfo(),
    val rl: VehicleTireInfo = VehicleTireInfo(),
    val rr: VehicleTireInfo = VehicleTireInfo()
)

@Serializable
data class VehicleSecurityStatus(
    val centralLocked: Boolean? = null,
    val engineRunning: Boolean? = null,
    val remoteEngineStartActive: Boolean? = null,
    val electricParkBrake: Boolean? = null,
    val speedKmh: Double? = null,
    val gearLabel: String? = null,
    val isDriving: Boolean? = null,
    val doorsOpenCount: Int = 0,
    val windowsOpenCount: Int = 0,
    val trunkOpen: Boolean? = null,
    val trunkLocked: Boolean? = null,
    val hoodOpen: Boolean? = null,
    val sunroofOpen: Boolean? = null,
    val doors: Map<String, String?> = emptyMap(),
    val doorLocks: Map<String, String?> = emptyMap(),
    val doorPositions: Map<String, String?> = emptyMap(),
    val slideDoorLeft: String? = null,
    val slideDoorRight: String? = null,
    val windows: Map<String, String?> = emptyMap()
)

@Serializable
data class VehicleClimateStatus(
    val interiorTempC: Double? = null,
    val exteriorTempC: Double? = null,
    val interiorHumidityPct: Double? = null,
    val acOn: Boolean? = null,
    val pm25: Double? = null,
    val aqi: Double? = null,
    val preClimateActive: Boolean? = null,
    val defrostActive: Boolean? = null,
    val rapidWarmActive: Boolean? = null,
    val rapidCoolActive: Boolean? = null,
    val cabinVentActive: Boolean? = null,
    val seatHeatActive: Boolean? = null,
    val seatHeatLevel: String? = null,
    val seatVentActive: Boolean? = null,
    val seatVentLevel: String? = null,
    val steeringHeatActive: Boolean? = null,
    val sunroofPos: String? = null,
    val sunshade: String? = null,
    val fragranceLevel: String? = null,
    val windowPositions: Map<String, String?> = emptyMap()
)

@Serializable
data class VehicleMaintenanceStatus(
    val distanceToServiceKm: Double? = null,
    val daysToService: Int? = null,
    val oilHealthPct: Double? = null,
    val oilLevelStatus: String? = null,
    val oilPressureStatus: String? = null,
    val oilTempC: Double? = null,
    val brakeFluidStatus: String? = null,
    val washerFluidStatus: String? = null,
    val coolantLevel: String? = null,
    val coolantTempC: Double? = null,
    val serviceWarning: String? = null,
    val highBeam: Boolean? = null,
    val lowBeam: Boolean? = null
)

@Serializable
data class VehiclePositionStatus(
    val located: Boolean = false,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val altitude: Double? = null,
    val direction: Double? = null,
    val marsCoordinates: Boolean? = null,
    val updatedAt: String? = null
)

@Serializable
data class VehicleGricStatus(
    val energy: VehicleEnergyStatus = VehicleEnergyStatus(),
    val charging: VehicleChargingStatus = VehicleChargingStatus(),
    val security: VehicleSecurityStatus = VehicleSecurityStatus(),
    val tires: VehicleTiresStatus = VehicleTiresStatus(),
    val climate: VehicleClimateStatus = VehicleClimateStatus(),
    val maintenance: VehicleMaintenanceStatus = VehicleMaintenanceStatus(),
    val position: VehiclePositionStatus = VehiclePositionStatus(),
    val updatedAt: String? = null
)

@Serializable
data class EndpointCallStatus(
    val ok: Boolean = false,
    val authInvalid: Boolean = false,
    val ms: Long = 0L,
    val error: String = ""
)

@Serializable
data class VehicleSnapshot(
    val ok: Boolean = false,
    val checkedAtIso: String = "",
    val errorKind: String = "",
    val errorMessage: String = "",
    val profile: UserProfileInfo = UserProfileInfo(),
    val vehicles: List<DirectVehicleInfo> = emptyList(),
    val extendedDirect: Map<String, JsonElement> = emptyMap(),
    val gricStatus: String = "",
    val gricMessage: String = "",
    val gricVehicles: List<GricVehicleSummary> = emptyList(),
    val gricVehicleDetail: GricVehicleSummary? = null,
    val gricVehicleStatus: VehicleGricStatus? = null,
    val unreadCarMessages: Int? = null,
    val jwtExpiresInSec: Long? = null,
    val extendedGric: Map<String, JsonElement> = emptyMap(),
    val endpointStatuses: Map<String, EndpointCallStatus> = emptyMap()
)

@Serializable
data class DrivingTrackPoint(
    val latitude: Double? = null,
    val longitude: Double? = null,
    val speedKmh: Double? = null,
    val altitudeM: Double? = null,
    val direction: Double? = null,
    val timestampMs: Long? = null,
    val timestampIso: String = ""
)

@Serializable
data class DrivingTripItem(
    val tripId: String = "",
    val tripReportTime: String = "",
    val startTime: String = "",
    val endTime: String = "",
    val startTimestampMs: Long? = null,
    val endTimestampMs: Long? = null,
    val distanceKm: Double? = null,
    val durationMin: Double? = null,
    val avgSpeedKmh: Double? = null,
    val maxSpeedKmh: Double? = null,
    val avgPowerConsumption: Double? = null,
    val avgFuelConsumption: Double? = null,
    val energyRecovery: Double? = null,
    val startAddress: String = "",
    val endAddress: String = "",
    val startLatitude: Double? = null,
    val startLongitude: Double? = null,
    val endLatitude: Double? = null,
    val endLongitude: Double? = null,
    val trackPoints: List<DrivingTrackPoint> = emptyList(),
    val rawExtra: Map<String, JsonElement> = emptyMap()
)

@Serializable
data class ChargeRecordItem(
    val recordId: String = "",
    val startTime: String = "",
    val endTime: String = "",
    val chargeEnergyKwh: Double? = null,
    val durationMin: Double? = null,
    val startSoc: Double? = null,
    val endSoc: Double? = null,
    val chargeType: String = "",
    val stationName: String = "",
    val status: String = "",
    val rawExtra: Map<String, JsonElement> = emptyMap()
)

@Serializable
data class RemoteControlAuditEntry(
    val action: String = "",
    val actionLabel: String = "",
    val serviceId: String = "",
    val sessionId: String = "",
    val commandStatus: String = "",
    val ok: Boolean = false,
    val message: String = "",
    val vinMasked: String = "",
    val executedAtIso: String = ""
)

@Serializable
data class VehicleCacheData(
    val schemaVersion: Int = 1,
    val lastVehicleSnapshot: VehicleSnapshot? = null,
    val cachedTrips: List<DrivingTripItem> = emptyList(),
    val remoteControlLogs: List<RemoteControlAuditEntry> = emptyList(),
    val noticeCursor: VehicleNoticeCursor = VehicleNoticeCursor()
)

@Serializable
enum class RemoteControlRisk {
    LOW,
    MEDIUM,
    HIGH
}

@Serializable
data class RemoteControlParamSpec(
    val name: String,
    val type: String, // "number" | "integer" | "string" | "boolean"
    val min: Double? = null,
    val max: Double? = null,
    val enumValues: List<String> = emptyList(),
    val defaultValue: String = "",
    val unit: String = ""
)

@Serializable
data class RemoteControlActionSpec(
    val action: String,
    val label: String,
    val category: String,
    val risk: RemoteControlRisk,
    val confirmWarning: String,
    val paramsSchema: List<RemoteControlParamSpec> = emptyList()
)

@Serializable
data class RemoteControlPollAttempt(
    val attempt: Int,
    val status: String,
    val rawStatus: String,
    val message: String
)

@Serializable
data class RemoteControlResult(
    val ok: Boolean = false,
    val action: String = "",
    val actionLabel: String = "",
    val serviceId: String = "",
    val sessionId: String = "",
    val commandStatus: String = "",
    val message: String = "",
    val vin: String = "",
    val executedAtIso: String = "",
    val pollHistory: List<RemoteControlPollAttempt> = emptyList()
)

@Serializable
data class DepartureRunResult(
    val ok: Boolean = false,
    val status: String = "", // "ok" | "partial" | "failed" | "skipped"
    val summary: String = "",
    val executedAtIso: String = "",
    val actionResults: List<RemoteControlResult> = emptyList()
)
