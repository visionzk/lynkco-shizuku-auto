package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.LynkCoClock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToLong

@Serializable
data class SentinelMediaItem(
    val tag: String = "",
    val title: String = "",
    val timeText: String = "",
    val imgUrl: String = "",
    val videoUrl: String = "",
    val extraType: String = ""
)

object GricStatusParser {

    private val GEAR_WORD_MAP = mapOf(
        "PARK" to "P",
        "PARKING" to "P",
        "REVERSE" to "R",
        "NEUTRAL" to "N",
        "DRIVE" to "D",
        "SPORT" to "S",
        "MANUAL" to "M",
        "LOW" to "L",
        "BRAKE" to "B"
    )
    private val GEAR_SENTINELS = setOf(
        "NONE", "NULL", "UNKNOWN", "INVALID", "NA", "N/A", "-", "--", "-1", "255"
    )
    private val VIDEO_EXT_REGEX = Regex("""\.(?:mp4|mov|m3u8|webm|ts)(?:[?#]|$)""", RegexOption.IGNORE_CASE)
    private val FRIDGE_ALLOWED_TOP_KEYS = setOf("activeStatus", "bookingActive", "fridgeModel")
    private val FRIDGE_ALLOWED_SETTING_KEYS = setOf(
        "duration", "mode", "nowTimerId", "operation", "pae",
        "scheduledTime", "stCycle", "temp", "timerDataList"
    )

    /**
     * Parses GRIC `/ms-vehicle-status/api/v2.0/vehicle/status/latest` response.
     * Supports BOTH nested (`basicVehicleStatus` + `additionalVehicleStatus`) and
     * flat (`tspPlatform=3` / `tspFramework=3` / `gric-g-api`) schemas.
     */
    fun parseGricVehicleStatus(dataJson: JsonObject): VehicleGricStatus {
        val data = firstObject(dataJson, "data") ?: dataJson
        val vs = firstObject(data, "vehicleStatus") ?: data
        val basic = firstObject(vs, "basicVehicleStatus", "basic")
        val add = firstObject(vs, "additionalVehicleStatus")
        val ev = firstObject(add, "electricVehicleStatus") ?: firstObject(vs, "electricVehicleStatus")
        val bigdata = firstObject(vs, "bigdataVehicleStatus") ?: firstObject(add, "bigdataVehicleStatus")
        val running = firstObject(vs, "runningStatus") ?: firstObject(add, "runningStatus")
        val safety = firstObject(add, "drivingSafetyStatus") ?: firstObject(vs, "drivingSafetyStatus")
        val climate = firstObject(add, "climateStatus") ?: firstObject(vs, "climateStatus")
        val maint = firstObject(add, "maintenanceStatus", "additionalMaintenanceStatus")
            ?: firstObject(vs, "additionalMaintenanceStatus", "maintenanceStatus")
        val pollution = firstObject(vs, "pollutionStatus") ?: firstObject(add, "pollutionStatus")
        val pos = firstObject(vs, "position") ?: firstObject(basic, "position") ?: firstObject(data, "position")

        // ---- Energy & EV ----
        val socPct = firstFloat(ev, "chargeLevel", "chargeLevelPct", "soc", "batteryLevel", "evBatteryPct")
            ?: firstFloat(bigdata, "meterDisplaySoc", "soc")
            ?: firstFloat(basic, "chargeLevel", "soc")

        val evRangeKm = firstFloat(ev, "distanceToEmptyOnBatteryOnly", "evDistanceToEmpty", "evRange")
            ?: firstFloat(bigdata, "distanceToEmptyOnBatteryOnly")
            ?: firstFloat(basic, "distanceToEmptyOnBatteryOnly")

        val evRange100Km = firstFloat(basic, "distanceToEmptyOnBattery100Soc")
            ?: firstFloat(ev, "distanceToEmptyOnBattery100Soc")
            ?: firstFloat(bigdata, "distanceToEmptyOnBattery100Soc")

        val evRange20Km = firstFloat(basic, "distanceToEmptyOnBattery20Soc")
            ?: firstFloat(ev, "distanceToEmptyOnBattery20Soc")
            ?: firstFloat(bigdata, "distanceToEmptyOnBattery20Soc")

        val fuelLevelPct = firstFloat(running, "fuelLevelPct")
            ?: firstFloat(basic, "fuelLevelPct", "fuelLevel")
            ?: firstFloat(maint, "fuelLevelPct")

        val fuelLevelL = firstFloat(running, "fuelLevel")
        val fuelRangeKm = firstFloat(basic, "distanceToEmptyOnFuelOnly", "distanceToEmpty", "fuelRange")
        val totalRangeKm = firstFloat(basic, "combinedDistanceToEmpty")
            ?: firstFloat(ev, "distanceToEmptyTotal", "totalRange")
            ?: firstFloat(basic, "distanceToEmpty", "totalRange")

        val odometerKm = firstFloat(maint, "odometer", "mileage", "totalMileage")
            ?: firstFloat(basic, "odometer", "mileage")
        val evOdometerKm = firstFloat(ev, "odometerOnBatteryOnly")
        val avgPowerConsumption = firstFloat(ev, "averPowerConsumption")
        val battery12v = firstFloat(maint, "voltage")
        val hvBatteryTempC = firstFloat(bigdata, "batteryTemperature")
        val hvBatteryVoltage = firstFloat(bigdata, "voltage")
        val sohPct = firstFloat(bigdata, "soh", "sohu") ?: firstFloat(ev, "soh", "sohu")
        val batteryTempSmartC = firstFloat(bigdata, "batteryTempOfSmart", "batteryTempRegulation")
        val chargeMode = firstStr(ev, "chargeMode", "chargeModel")
        val chargeLidStatus = firstStr(
            ev,
            "chargeLidStatus",
            "chargeLidAcStatus",
            "chargeLidDcAcStatus",
            "chargeLidFrontStatus",
            "chargeLidRearStatus"
        )
        val discharging = firstBool(ev, "discharging")

        // ---- Charging (aligned with APK ElectricUtil / IEnergyApi / QrvsStatusRsp) ----
        val chargeState = firstStr(ev, "chargerState", "chargeState", "chargeSts", "chargingStatus")
        val chargerConnStatus = firstStr(ev, "statusOfChargerConnection", "chargerConnectionStatus", "plugStatus")
        val dcConnectStatus = firstStr(ev, "dcDcConnectStatus", "dcConnectStatus")
        val dcChargeSts = firstStr(ev, "dcChargeSts")
        val chargeSts = firstStr(ev, "chargeSts")
        val bmshConnState = firstStr(ev, "bmshChgConnState")
        val stateOfCharge = firstStr(ev, "stateOfCharge")
        val dischargeConnStatus = firstStr(ev, "disChargeConnectStatus")
        val bookChargeSts = firstStr(ev, "bookChargeSts")
        val rawIsPlugged = firstBool(ev, "isPluggedIn")
        val chargeSources = chargingObjects(data)
        val healthReadings = chargeSources.flatMap { readHealthFlags(it) }.distinct()
        val healthChargingActive = healthReadings.singleOrNull()
        val healthChargingSupported = chargeSources.firstNotNullOfOrNull { healthSupported(it) }

        var isPluggedIn: Boolean? = when {
            chargerConnStatus in setOf("1", "2", "3", "9") ||
                dcConnectStatus in setOf("1", "2", "3", "5") ||
                bmshConnState in setOf("1", "2") ||
                rawIsPlugged == true -> true
            chargerConnStatus == "0" ||
                dcConnectStatus == "0" ||
                bmshConnState == "0" ||
                rawIsPlugged == false -> false
            else -> null
        }

        val cl = chargeState?.lowercase().orEmpty()
        var isCharging = firstBool(ev, "isCharging")
        if (isCharging == null) {
            isCharging = when {
                cl in setOf("1", "2", "12", "15", "24", "30", "31", "charging", "fast_charging", "slow_charging", "super_charging") ||
                    dcConnectStatus in setOf("2", "3", "12") ||
                    dcChargeSts == "2" ||
                    stateOfCharge == "1" -> true
                cl in setOf("0", "3", "4", "5", "6", "8", "9", "10", "14", "17", "27", "idle", "not_charging", "complete", "completed", "disconnected") ||
                    dcConnectStatus in setOf("0", "4", "5", "6", "7", "8", "10", "11", "13") -> false
                else -> null
            }
        }

        val isSuperCharging = chargeState == "31" || cl == "super_charging"
        val isDischarging = discharging == true || chargeState == "8" || dischargeConnStatus == "5"
        val isBatteryHeating = chargeState == "5" || dcConnectStatus == "11"
        val isChargeFault = chargeState in setOf("14", "17", "27") || dcConnectStatus in setOf("4", "5", "6", "7", "8")
        val isChargeCompleted = chargeState in setOf("3", "4") || dcConnectStatus in setOf("10", "13") || cl in setOf("complete", "completed")
        val isScheduledCharging = (isCharging != true) && (
            chargeSts == "1" ||
                chargeState == "6" ||
                stateOfCharge == "6" ||
                bookChargeSts?.lowercase() in setOf("1", "true")
            )

        val (chargePhaseCode, chargeStatusLabel) = when {
            isDischarging -> "discharging" to "对外放电中"
            isSuperCharging -> {
                isCharging = true
                "super_charging" to "超充中"
            }
            isCharging == true -> "charging" to "充电中"
            isScheduledCharging -> "scheduled" to "预约充电中"
            isBatteryHeating -> "heating" to "电池预热中"
            isChargeFault -> "fault" to "充电故障"
            isChargeCompleted -> "completed" to "充电完成"
            isPluggedIn == true -> "plugged_idle" to "已插枪未充电"
            else -> "unplugged" to "未插枪"
        }

        if (isPluggedIn == null && chargePhaseCode in setOf(
                "super_charging", "charging", "scheduled", "heating", "completed", "fault", "discharging"
            )
        ) {
            isPluggedIn = true
        }

        var powerKw = firstFloat(ev, "chargePower", "chargingPower", "acChargePower", "dcChargePower")
        if (powerKw == null && (isCharging == true || chargePhaseCode in setOf("charging", "super_charging"))) {
            val chargeU = firstFloat(ev, "chargeUAct", "dcUAct", "chargeVoltage")
            val chargeI = firstFloat(ev, "chargeIAct", "dcIAct", "chargeCurrent")
            if (chargeU != null && chargeI != null && chargeU > 0.0 && chargeI > 0.0) {
                powerKw = round2(abs(chargeU * chargeI) / 1000.0)
            }
        }
        var timeToFullMin = firstInt(ev, "timeToFullyCharged", "remainChargeTime", "chargeTime")
        if (timeToFullMin != null && (timeToFullMin < 0 || timeToFullMin >= 2000)) {
            timeToFullMin = null
        }

        // ---- Doors, Locks & Windows ----
        val doorsMap = linkedMapOf(
            "driver" to firstStr(safety, "doorOpenStatusDriver"),
            "passenger" to firstStr(safety, "doorOpenStatusPassenger"),
            "driver_rear" to firstStr(safety, "doorOpenStatusDriverRear"),
            "passenger_rear" to firstStr(safety, "doorOpenStatusPassengerRear")
        )
        val doorLocksMap = linkedMapOf(
            "driver" to firstStr(safety, "doorLockStatusDriver"),
            "passenger" to firstStr(safety, "doorLockStatusPassenger"),
            "driver_rear" to firstStr(safety, "doorLockStatusDriverRear"),
            "passenger_rear" to firstStr(safety, "doorLockStatusPassengerRear")
        )
        val doorPositionsMap = linkedMapOf(
            "driver" to firstStr(safety, "doorPosDriver"),
            "passenger" to firstStr(safety, "doorPosPassenger"),
            "driver_rear" to firstStr(safety, "doorPosDriverRear"),
            "passenger_rear" to firstStr(safety, "doorPosPassengerRear")
        )
        val windowsMap = linkedMapOf(
            "driver" to firstStr(climate, "winStatusDriver", "windowStatusDriver"),
            "passenger" to firstStr(climate, "winStatusPassenger", "windowStatusPassenger"),
            "driver_rear" to firstStr(climate, "winStatusDriverRear", "windowStatusDriverRear"),
            "passenger_rear" to firstStr(climate, "winStatusPassengerRear", "windowStatusPassengerRear")
        )
        val windowPositionsMap = linkedMapOf(
            "driver" to firstStr(climate, "winPosDriver"),
            "passenger" to firstStr(climate, "winPosPassenger"),
            "driver_rear" to firstStr(climate, "winPosDriverRear"),
            "passenger_rear" to firstStr(climate, "winPosPassengerRear")
        )

        val doorsOpenCount = doorsMap.values.count { isOpenState(it) }
        val windowsOpenCount = windowsMap.values.count { isOpenState(it) }

        val centralLocked = parseLockState(
            firstPresent(safety, "centralLockingStatus", "centralLockingDisStatus", "lockStatus")
        )
        val trunkLocked = parseLockState(firstPresent(safety, "trunkLockStatus", "trunkLockStatus15"))

        var engineRunning = firstBool(running, "engineEnableRunning")
        if (engineRunning == null) {
            val rawEngine = firstStr(basic, "engineStatus", "ignitionStatus")?.lowercase()
            if (rawEngine != null) {
                engineRunning = when (rawEngine) {
                    "1", "2", "running", "on", "true", "engine_running" -> true
                    "0", "off", "stopped", "false", "engine_off" -> false
                    else -> null
                }
            }
        }

        val electricParkBrake = firstBool(safety, "electricParkBrakeStatus")
        val speedKmh = extractSpeedKmh(running, safety, basic, vs)
        val rawGear = firstStr(running, "gearPosition", "gear", "shiftPosition")
            ?: firstStr(safety, "gearPosition", "gear", "shiftPosition")
            ?: firstStr(basic, "gearPosition", "gear", "shiftPosition")
            ?: firstStr(vs, "gearPosition", "gear", "shiftPosition")
        val gearLabel = normalizeGearLabel(rawGear)
        val isDriving: Boolean? = when {
            speedKmh != null -> speedKmh > 0.5
            gearLabel in setOf("P", "N") -> false
            engineRunning == true && electricParkBrake == false -> true
            engineRunning == false || electricParkBrake == true -> false
            else -> null
        }
        val slideDoorLeft = firstStr(safety, "slideDoorLeft")
        val slideDoorRight = firstStr(safety, "slideDoorRight")
        val trunkOpen = firstStr(safety, "trunkOpenStatus")?.let { isOpenState(it) }
        val hoodOpen = firstStr(safety, "engineHoodOpenStatus", "hoodOpenStatus")?.let { isOpenState(it) }
        val sunroofOpen = firstStr(climate, "sunroofOpenStatus")?.let { isOpenState(it) }

        // ---- Position / GPS ----
        val rawLat = firstCoord(pos, "latitude", "lat")
        val rawLng = firstCoord(pos, "longitude", "lng", "lon")
        val (lat, lng) = if (rawLat != null && rawLng != null) {
            GricCrypto.normalizeGricLatLng(rawLat, rawLng)
        } else {
            rawLat to rawLng
        }
        val altitude = firstFloat(pos, "altitude")
        val direction = firstFloat(pos, "direction")
        val marsCoordinates = firstBool(pos, "marsCoordinates")
        val posUpdated = formatTimestamp(firstPresent(pos, "timestamp", "updateTime", "gpsTime"))
        val updatedAt = formatTimestamp(
            firstPresent(vs, "updateTime", "timestamp")
                ?: firstPresent(basic, "updateTime", "timestamp")
                ?: firstPresent(data, "updateTime", "timestamp")
        )

        return VehicleGricStatus(
            energy = VehicleEnergyStatus(
                socPct = socPct,
                evRangeKm = evRangeKm,
                evRange100Km = evRange100Km,
                evRange20Km = evRange20Km,
                fuelLevelPct = fuelLevelPct,
                fuelLevelL = fuelLevelL,
                fuelRangeKm = fuelRangeKm,
                totalRangeKm = totalRangeKm,
                odometerKm = odometerKm,
                evOdometerKm = evOdometerKm,
                avgPowerConsumption = avgPowerConsumption,
                battery12v = battery12v,
                hvBatteryTempC = hvBatteryTempC,
                hvBatteryVoltage = hvBatteryVoltage,
                sohPct = sohPct,
                batteryTempSmartC = batteryTempSmartC,
                chargeMode = chargeMode,
                chargeLidStatus = chargeLidStatus,
                discharging = discharging
            ),
            charging = VehicleChargingStatus(
                status = chargeState,
                isCharging = isCharging,
                isPluggedIn = isPluggedIn,
                isScheduledCharging = isScheduledCharging,
                chargePhaseCode = chargePhaseCode,
                chargeStatusLabel = chargeStatusLabel,
                chargerConnectionStatus = chargerConnStatus,
                dcConnectStatus = dcConnectStatus,
                chargeSts = chargeSts,
                healthChargingActive = healthChargingActive,
                healthChargingSupported = healthChargingSupported,
                healthChargingSignal = if (healthReadings.size > 1) HEALTH_CONFLICT else unknownHealthSignal(chargeSources),
                bookingEnabled = bookChargeSts.chargeSwitch()?.takeIf { it },
                powerKw = powerKw,
                timeToFullMin = timeToFullMin
            ),
            security = VehicleSecurityStatus(
                centralLocked = centralLocked,
                engineRunning = engineRunning,
                electricParkBrake = electricParkBrake,
                speedKmh = speedKmh,
                gearLabel = gearLabel,
                isDriving = isDriving,
                doorsOpenCount = doorsOpenCount,
                windowsOpenCount = windowsOpenCount,
                trunkOpen = trunkOpen,
                trunkLocked = trunkLocked,
                hoodOpen = hoodOpen,
                sunroofOpen = sunroofOpen,
                doors = doorsMap,
                doorLocks = doorLocksMap,
                doorPositions = doorPositionsMap,
                slideDoorLeft = slideDoorLeft,
                slideDoorRight = slideDoorRight,
                windows = windowsMap
            ),
            tires = VehicleTiresStatus(
                fl = extractTire(maint, "Driver"),
                fr = extractTire(maint, "Passenger"),
                rl = extractTire(maint, "DriverRear"),
                rr = extractTire(maint, "PassengerRear")
            ),
            climate = VehicleClimateStatus(
                interiorTempC = firstFloat(climate, "interiorTemp", "insideTemperature", "insideTemp"),
                exteriorTempC = firstFloat(climate, "exteriorTemp", "outsideTemperature", "outsideTemp"),
                interiorHumidityPct = firstFloat(pollution, "relHumSts") ?: firstFloat(climate, "relHumSts"),
                acOn = firstBool(climate, "airBlowerActive", "acOn", "climateOn"),
                pm25 = firstFloat(pollution, "pm25") ?: firstFloat(climate, "pm25"),
                aqi = firstFloat(pollution, "airQualityIndex", "aqi") ?: firstFloat(climate, "airQualityIndex", "aqi"),
                preClimateActive = firstBool(climate, "preClimateActive"),
                defrostActive = firstBool(climate, "defrostActive"),
                rapidWarmActive = firstBool(climate, "rapidWarmingActive", "rapidWarmActive"),
                rapidCoolActive = firstBool(climate, "rapidCoolingActive", "rapidCoolActive"),
                cabinVentActive = firstBool(climate, "cabinVentilationActive", "airPurificationActive"),
                seatHeatActive = firstBool(climate, "seatHeatActive"),
                seatHeatLevel = firstStr(climate, "seatHeatLevel", "seatHeatStatus"),
                seatVentActive = firstBool(climate, "seatVentilationActive"),
                seatVentLevel = firstStr(climate, "seatVentilateLevel"),
                steeringHeatActive = firstBool(climate, "steeringWheelHeatActive", "steeringWheelHeatingIsOpen"),
                sunroofPos = firstStr(climate, "sunroofPos"),
                sunshade = firstStr(climate, "sunshade"),
                fragranceLevel = firstStr(climate, "fragranceLevel", "fragrance"),
                windowPositions = windowPositionsMap
            ),
            maintenance = VehicleMaintenanceStatus(
                distanceToServiceKm = firstFloat(maint, "distanceToService", "serviceRemainMileage"),
                daysToService = firstInt(maint, "daysToService", "serviceRemainDays"),
                oilHealthPct = firstFloat(maint, "engineOilHealthLevel"),
                oilLevelStatus = firstStr(maint, "engineOilLevelStatus"),
                oilPressureStatus = firstStr(maint, "engineOilPressureStatus", "engineOilPressureWarning"),
                oilTempC = firstFloat(maint, "engineOilTemperature"),
                brakeFluidStatus = firstStr(maint, "brakeFluidLevelStatus"),
                washerFluidStatus = firstStr(maint, "washerFluidLevelStatus"),
                coolantLevel = firstStr(maint, "coolant_level", "coolantLevel", "coolantLevelStatus"),
                coolantTempC = firstFloat(maint, "coolant_temperature", "coolantTemperature"),
                serviceWarning = firstStr(
                    maint,
                    "serviceWarningStatus",
                    "serviceWarningTrigger",
                    "engineOilServiceWarning"
                ),
                highBeam = firstBool(maint, "highBeam")
                    ?: firstBool(safety, "highBeam")
                    ?: firstBool(basic, "highBeam")
                    ?: firstBool(running, "highBeam"),
                lowBeam = firstBool(maint, "lowBeam", "lowBeamLight")
                    ?: firstBool(safety, "lowBeam", "lowBeamLight")
                    ?: firstBool(basic, "lowBeam", "lowBeamLight")
                    ?: firstBool(running, "lowBeam", "lowBeamLight")
            ),
            position = VehiclePositionStatus(
                located = lat != null && lng != null,
                latitude = lat,
                longitude = lng,
                altitude = altitude,
                direction = direction,
                marsCoordinates = marsCoordinates,
                updatedAt = posUpdated
            ),
            updatedAt = updatedAt
        )
    }

    /**
     * Matches `server/static/app.js` `isEmptyFridgeSkeleton`:
     * returns `true` when the payload is an empty fridge skeleton placeholder (`activeStatus`/`bookingActive`
     * blank and `fridgeModel` only containing blank setting fields and empty `timerDataList`).
     */
    fun isEmptyFridgeSkeleton(obj: JsonElement): Boolean {
        val map = obj as? JsonObject ?: return false
        if (!map.containsKey("fridgeModel")) return false
        if (map.keys.any { it !in FRIDGE_ALLOWED_TOP_KEYS }) return false
        if (!isBlankElement(map["activeStatus"]) || !isBlankElement(map["bookingActive"])) return false

        val fmEl = map["fridgeModel"]
        val fm = fmEl as? JsonObject ?: return isBlankElement(fmEl)
        val settings = fm["setting"] as? JsonArray ?: return true
        for (stEl in settings) {
            val st = stEl as? JsonObject ?: return false
            if (st.keys.any { it !in FRIDGE_ALLOWED_SETTING_KEYS }) return false
            for (k in listOf("duration", "mode", "temp", "operation", "nowTimerId", "scheduledTime", "stCycle")) {
                if (!isBlankElement(st[k])) return false
            }
            val timers = st["timerDataList"] as? JsonArray
            if (timers != null && timers.isNotEmpty()) return false
        }
        return true
    }

    /**
     * Extracts sentinel & parking photo/video media items, strictly permitting only `https://` URLs.
     */
    fun extractSentinelMediaItems(
        parkingPics: JsonElement? = null,
        alarmEvents: JsonElement? = null,
        photos: JsonElement? = null,
        files: JsonElement? = null,
        maxItems: Int = 24
    ): List<SentinelMediaItem> {
        val out = mutableListOf<SentinelMediaItem>()

        fun pushGroup(root: JsonElement?, defaultTag: String, vararg arrayKeys: String) {
            val items = extractArrayElements(root, *arrayKeys)
            for (el in items) {
                if (out.size >= maxItems) return
                if (el is JsonPrimitive && el.isString) {
                    val safeU = safeHttpsUrl(el.contentOrNull)
                    if (safeU.isEmpty()) continue
                    val isVid = isVideoUrl(safeU) || defaultTag == "录像文件"
                    val tag = if (defaultTag == "哨兵照片" && safeU.contains("PARKING", ignoreCase = true)) {
                        "驻车拍照"
                    } else {
                        defaultTag
                    }
                    out.add(
                        SentinelMediaItem(
                            tag = tag,
                            title = tag,
                            imgUrl = if (isVid) "" else safeU,
                            videoUrl = if (isVid) safeU else ""
                        )
                    )
                    continue
                }
                val obj = el as? JsonObject ?: continue
                val rawName = firstStr(obj, "picName", "fileName", "name", "eventType", "alarmType").orEmpty()
                val imgUrl = listOf(
                    "coverUrl", "thumbUrl", "thumbnailUrl", "picUrl", "alarmImageUrl",
                    "imageUrl", "imgUrl", "fileUrl", "url", "picPath", "ossUrl"
                ).asSequence()
                    .mapNotNull { firstStr(obj, it) }
                    .map { safeHttpsUrl(it) }
                    .firstOrNull { it.isNotEmpty() && !isVideoUrl(it) }
                    .orEmpty()

                val videoCandidates = mutableListOf<String>()
                firstStr(obj, "alarmVideoUrl")?.let { videoCandidates.add(it) }
                firstStr(obj, "videoUrl")?.let { videoCandidates.add(it) }
                firstStr(obj, "fileUrl")?.let {
                    if (isVideoUrl(it) || defaultTag == "录像文件") videoCandidates.add(it)
                }
                firstStr(obj, "url")?.let {
                    if (isVideoUrl(it) || defaultTag == "录像文件") videoCandidates.add(it)
                }
                val videoUrl = videoCandidates.asSequence()
                    .map { safeHttpsUrl(it) }
                    .firstOrNull { it.isNotEmpty() }
                    .orEmpty()

                val tag = if (defaultTag == "哨兵照片" &&
                    (imgUrl.contains("PARKING", ignoreCase = true) || rawName.contains("PARKING", ignoreCase = true))
                ) {
                    "驻车拍照"
                } else {
                    defaultTag
                }
                val timeText = formatTimestamp(
                    firstPresent(obj, "createTime", "alarmTime", "shootTime", "eventTime", "timestamp")
                ).orEmpty()
                out.add(
                    SentinelMediaItem(
                        tag = tag,
                        title = rawName.ifEmpty { tag },
                        timeText = timeText,
                        imgUrl = imgUrl,
                        videoUrl = videoUrl,
                        extraType = firstStr(obj, "type").orEmpty()
                    )
                )
            }
        }

        pushGroup(parkingPics, "驻车拍照", "pics", "photos", "picList")
        pushGroup(alarmEvents, "哨兵告警", "events", "videos")
        pushGroup(photos, "哨兵照片", "pics", "photos", "picList")
        pushGroup(files, "录像文件", "files", "videos")
        return out
    }

    fun extractSentinelMediaItems(sentinelMap: Map<String, JsonElement>): List<SentinelMediaItem> {
        return extractSentinelMediaItems(
            parkingPics = sentinelMap["parking_pics"],
            alarmEvents = sentinelMap["alarm_events"],
            photos = sentinelMap["photos"],
            files = sentinelMap["files"]
        )
    }

    fun safeHttpsUrl(raw: String?): String {
        val cleaned = raw?.trim().orEmpty()
        if (cleaned.isEmpty() || cleaned.any { it.isWhitespace() || it.code < 32 || it.code == 127 }) {
            return ""
        }
        val uri = runCatching { URI(cleaned) }.getOrNull() ?: return ""
        return if (uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()) {
            cleaned
        } else {
            ""
        }
    }

    fun parseDrivingTripsList(rawData: JsonElement?): Pair<List<DrivingTripItem>, Int?> {
        val (arr, total) = extractPagedArray(rawData, "trips", "tripList")
        val trips = arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val tripId = firstStr(obj, "tripId", "trip_id", "id").orEmpty()
            val reportTime = firstStr(obj, "reportTime", "report_time", "tripReportTime", "endTime").orEmpty()
            val startRaw = firstPresent(obj, "startTime", "start_time")
            val endRaw = firstPresent(obj, "endTime", "end_time")
            val startMs = toEpochMs(startRaw)
            val endMs = toEpochMs(endRaw)
            val startStr = formatTimestamp(startRaw).orEmpty()
            val endStr = formatTimestamp(endRaw).orEmpty()

            val rawDurSec = firstFloat(obj, "duration", "drivingTime", "costTime")
            val durationMin = when {
                rawDurSec != null -> round2(rawDurSec / 60.0)
                startMs != null && endMs != null && endMs > startMs -> round2((endMs - startMs) / 60_000.0)
                else -> firstFloat(obj, "durationMin")
            }

            val inlineTrack = extractArrayElements(
                obj["trackPoints"] ?: obj["trackpoints"],
                "trackPoints", "trackpoints", "points"
            ).mapNotNull { parseTrackPointObj(it as? JsonObject) }

            val rawStartLat = firstCoord(obj, "startLatitude", "startLat", "start_lat")
            val rawStartLng = firstCoord(obj, "startLongitude", "startLng", "start_lng")
            val (sLat, sLng) = if (rawStartLat != null && rawStartLng != null) {
                GricCrypto.normalizeGricLatLng(rawStartLat, rawStartLng)
            } else {
                inlineTrack.firstOrNull()?.let { it.latitude to it.longitude } ?: (null to null)
            }

            val rawEndLat = firstCoord(obj, "endLatitude", "endLat", "end_lat")
            val rawEndLng = firstCoord(obj, "endLongitude", "endLng", "end_lng")
            val (eLat, eLng) = if (rawEndLat != null && rawEndLng != null) {
                GricCrypto.normalizeGricLatLng(rawEndLat, rawEndLng)
            } else {
                inlineTrack.lastOrNull()?.let { it.latitude to it.longitude } ?: (null to null)
            }

            DrivingTripItem(
                tripId = tripId,
                tripReportTime = reportTime,
                startTime = startStr,
                endTime = endStr,
                startTimestampMs = startMs,
                endTimestampMs = endMs,
                distanceKm = firstFloat(obj, "traveledDistance", "distance", "mileage", "totalDistance", "distanceKm"),
                durationMin = durationMin,
                avgSpeedKmh = firstFloat(obj, "avgSpeed", "averageSpeed", "avg_speed", "avgSpeedKmh"),
                maxSpeedKmh = firstFloat(obj, "maxSpeed", "max_speed", "maxSpeedKmh"),
                avgPowerConsumption = firstFloat(
                    obj,
                    "electricConsumption", "electricityConsumption", "powerConsumption", "energy", "avgPowerConsumption"
                ),
                avgFuelConsumption = firstFloat(obj, "fuelConsumption", "avgFuelConsumption"),
                energyRecovery = firstFloat(obj, "electricRegeneration", "energyRecovery"),
                startAddress = firstStr(obj, "startAddress", "start_address", "startLocation").orEmpty(),
                endAddress = firstStr(obj, "endAddress", "end_address", "endLocation").orEmpty(),
                startLatitude = sLat,
                startLongitude = sLng,
                endLatitude = eLat,
                endLongitude = eLng,
                trackPoints = inlineTrack,
                rawExtra = obj.toMap()
            )
        }
        return trips to total
    }

    fun parseDrivingTrackPoints(rawData: JsonElement?): List<DrivingTrackPoint> {
        val (arr, _) = extractPagedArray(rawData, "trackpoints", "trackPoints", "points")
        return arr.mapNotNull { parseTrackPointObj(it as? JsonObject) }
    }

    private fun parseTrackPointObj(obj: JsonObject?): DrivingTrackPoint? {
        if (obj == null) return null
        val rawLat = firstCoord(obj, "latitude", "lat")
        val rawLng = firstCoord(obj, "longitude", "lng", "lon")
        val (lat, lng) = GricCrypto.normalizeGricLatLng(rawLat, rawLng)
        val tsRaw = firstPresent(obj, "timestamp", "gpsTime", "time", "reportTime", "createTime")
        return DrivingTrackPoint(
            latitude = lat,
            longitude = lng,
            speedKmh = firstFloat(obj, "speed", "vehicleSpeed", "speedKmh"),
            altitudeM = firstFloat(obj, "altitude", "alt", "altitudeM"),
            direction = firstFloat(obj, "direction", "heading", "bearing"),
            timestampMs = toEpochMs(tsRaw),
            timestampIso = formatTimestamp(tsRaw).orEmpty()
        )
    }

    fun parseChargeRecordsList(rawData: JsonElement?): Pair<List<ChargeRecordItem>, Int?> {
        val (arr, total) = extractPagedArray(rawData, "chargeRecords", "chargingRecords")
        val records = arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val startRaw = firstPresent(obj, "startTime", "start_time")
            val endRaw = firstPresent(obj, "endTime", "end_time")
            val startMs = toEpochMs(startRaw)
            val endMs = toEpochMs(endRaw)
            val durationMin = firstFloat(obj, "durationMin", "chargeDuration", "duration")
                ?: if (startMs != null && endMs != null && endMs > startMs) round2((endMs - startMs) / 60_000.0) else null
            ChargeRecordItem(
                recordId = firstStr(obj, "recordId", "id", "orderId").orEmpty(),
                startTime = formatTimestamp(startRaw).orEmpty(),
                endTime = formatTimestamp(endRaw).orEmpty(),
                chargeEnergyKwh = firstFloat(obj, "chargePower", "energy", "chargeEnergy", "chargeQuantity", "electricity"),
                durationMin = durationMin,
                startSoc = firstFloat(obj, "startSoc", "beginSoc"),
                endSoc = firstFloat(obj, "endSoc", "finishSoc"),
                chargeType = firstStr(obj, "chargeType", "type", "chargerType").orEmpty(),
                stationName = firstStr(obj, "stationName", "address", "location").orEmpty(),
                status = firstStr(obj, "status", "chargeStatus", "state").orEmpty(),
                rawExtra = obj.toMap()
            )
        }
        return records to total
    }

    private fun extractPagedArray(data: JsonElement?, vararg listKeys: String): Pair<List<JsonElement>, Int?> {
        if (data == null || data is JsonNull) return emptyList<JsonElement>() to null
        if (data is JsonArray) return data.toList() to data.size
        val obj = data as? JsonObject ?: return emptyList<JsonElement>() to null
        val total = firstInt(obj, "total", "totalCount", "count")
        for (k in listOf(*listKeys, "list", "records", "rows", "items", "data")) {
            val arr = obj[k] as? JsonArray
            if (arr != null) {
                return arr.toList() to (total ?: arr.size)
            }
        }
        for (v in obj.values) {
            if (v is JsonArray) {
                return v.toList() to (total ?: v.size)
            }
        }
        return emptyList<JsonElement>() to total
    }

    private fun extractArrayElements(data: JsonElement?, vararg listKeys: String): List<JsonElement> {
        if (data == null || data is JsonNull) return emptyList()
        if (data is JsonArray) return data.toList()
        val obj = data as? JsonObject ?: return emptyList()
        for (k in listOf(*listKeys, "list", "records", "rows", "items", "data")) {
            val arr = obj[k] as? JsonArray
            if (arr != null) return arr.toList()
        }
        return emptyList()
    }

    private fun isVideoUrl(url: String): Boolean = VIDEO_EXT_REGEX.containsMatchIn(url)

    private fun isBlankElement(el: JsonElement?): Boolean {
        if (el == null || el is JsonNull) return true
        val prim = el as? JsonPrimitive ?: return false
        return prim.isString && prim.contentOrNull.isNullOrEmpty()
    }

    private fun extractTire(maint: JsonObject?, prefix: String): VehicleTireInfo {
        if (maint == null) return VehicleTireInfo()
        val rawPressure = firstFloat(
            maint,
            "tyreStatus$prefix",
            "tireStatus$prefix",
            "tyrePre$prefix",
            "tirePressure$prefix"
        )
        var pressureBar: Double? = rawPressure
        var pressureKpa: Double? = null
        if (rawPressure != null && rawPressure > 20.0) {
            pressureKpa = round1(rawPressure)
            pressureBar = round2(rawPressure / 100.0)
        }
        val tempC = firstFloat(
            maint,
            "tyreTemp$prefix",
            "tireTemp$prefix",
            "tyreTemperature$prefix"
        )
        val warning = firstStr(
            maint,
            "tyrePreWarning$prefix",
            "tireWarning$prefix",
            "tyreStatusWarning$prefix",
            "tyreTempWarning$prefix",
            "tireTempWarning$prefix"
        )
        return VehicleTireInfo(
            pressureBar = pressureBar,
            pressureKpa = pressureKpa,
            temperatureC = tempC,
            warningStatus = warning
        )
    }

    private fun firstObject(obj: JsonObject?, vararg keys: String): JsonObject? {
        if (obj == null) return null
        for (k in keys) {
            val child = obj[k]
            if (child is JsonObject) return child
        }
        return null
    }

    private fun firstPresent(obj: JsonObject?, vararg keys: String): JsonPrimitive? {
        if (obj == null) return null
        for (k in keys) {
            val v = obj[k]
            if (v is JsonPrimitive && v !is JsonNull) {
                val c = v.contentOrNull
                if (c != null && c.isNotEmpty()) return v
            }
        }
        return null
    }

    private fun firstStr(obj: JsonObject?, vararg keys: String): String? {
        val prim = firstPresent(obj, *keys) ?: return null
        if (prim.booleanOrNull != null && !prim.isString) return null
        val s = prim.contentOrNull?.trim() ?: return null
        return s.ifEmpty { null }
    }

    private fun firstFloat(obj: JsonObject?, vararg keys: String): Double? {
        val prim = firstPresent(obj, *keys) ?: return null
        if (prim.booleanOrNull != null && !prim.isString) return null
        val num = prim.contentOrNull?.toDoubleOrNull() ?: return null
        if (num.isNaN() || num.isInfinite()) return null
        return round2(num)
    }

    private fun firstCoord(obj: JsonObject?, vararg keys: String): Double? {
        val prim = firstPresent(obj, *keys) ?: return null
        if (prim.booleanOrNull != null && !prim.isString) return null
        val num = prim.contentOrNull?.toDoubleOrNull() ?: return null
        if (num.isNaN() || num.isInfinite()) return null
        return num
    }

    private fun firstInt(obj: JsonObject?, vararg keys: String): Int? {
        val prim = firstPresent(obj, *keys) ?: return null
        if (prim.booleanOrNull != null && !prim.isString) return null
        val num = prim.contentOrNull?.toDoubleOrNull() ?: return null
        if (num.isNaN() || num.isInfinite()) return null
        return num.toInt()
    }

    private fun firstBool(obj: JsonObject?, vararg keys: String): Boolean? {
        val prim = firstPresent(obj, *keys) ?: return null
        prim.booleanOrNull?.let { return it }
        return when (prim.contentOrNull?.trim()?.lowercase()) {
            "1", "true", "yes", "on", "open", "locked" -> true
            "0", "false", "no", "off", "closed", "unlocked" -> false
            else -> null
        }
    }

    private fun parseLockState(prim: JsonPrimitive?): Boolean? {
        if (prim == null) return null
        prim.booleanOrNull?.let { return it }
        return when (prim.contentOrNull?.trim()?.lowercase()) {
            "1", "2", "locked", "true" -> true
            "0", "unlocked", "false" -> false
            else -> null
        }
    }

    private fun isOpenState(valStr: String?): Boolean {
        val norm = valStr?.trim()?.lowercase() ?: return false
        return norm in setOf("1", "open", "true", "ajar", "vent")
    }

    private fun toEpochMs(prim: JsonPrimitive?): Long? {
        if (prim == null) return null
        if (prim.booleanOrNull != null && !prim.isString) return null
        val num = prim.contentOrNull?.trim()?.toDoubleOrNull() ?: return null
        if (num.isNaN() || num.isInfinite() || num <= 0.0) return null
        return if (num > 10_000_000_000.0) num.toLong() else (num * 1000.0).toLong()
    }

    private fun formatTimestamp(prim: JsonPrimitive?): String? {
        if (prim == null) return null
        if (prim.booleanOrNull != null && !prim.isString) return null
        val s = prim.contentOrNull?.trim() ?: return null
        if (s.isEmpty()) return null
        val asLong = s.toLongOrNull()
        val num = asLong?.toDouble() ?: s.toDoubleOrNull()
        if (num != null && (asLong != null && (s.length == 10 || s.length == 13) || !prim.isString)) {
            val sec = if (num > 10_000_000_000.0) num / 1000.0 else num
            if (sec > 0.0) {
                return DateTimeFormatter.ISO_OFFSET_DATE_TIME
                    .withZone(LynkCoClock.CHINA_ZONE)
                    .format(Instant.ofEpochMilli((sec * 1000.0).toLong()))
            }
            return null
        }
        return s
    }

    private fun extractSpeedKmh(
        running: JsonObject?,
        safety: JsonObject?,
        basic: JsonObject?,
        vs: JsonObject?
    ): Double? {
        for (section in listOf(running, safety, basic, vs)) {
            if (section == null) continue
            for (key in listOf("vehicleSpeed", "speed")) {
                val num = firstFloat(section, key)
                if (num != null && num in 0.0..350.0) {
                    return num
                }
            }
        }
        val avg = firstFloat(running, "avgSpeedKmh")
        if (avg != null && avg in 0.0..350.0) {
            return avg
        }
        return null
    }

    private fun normalizeGearLabel(valStr: String?): String? {
        var raw = valStr?.trim()?.uppercase() ?: return null
        if (raw.isEmpty()) return null
        if (raw.startsWith("GEAR_")) {
            raw = raw.removePrefix("GEAR_").trim()
        }
        if (raw in GEAR_SENTINELS) return null
        GEAR_WORD_MAP[raw]?.let { return it }
        if (raw.length <= 4 && raw.all { it.isLetterOrDigit() } && raw.any { it.isLetter() }) {
            return raw
        }
        return null
    }

    fun normalizeTargetSoc(raw: JsonElement?): Int? {
        val prim = raw as? JsonPrimitive ?: return null
        val num = prim.contentOrNull?.trim()?.toDoubleOrNull() ?: return null
        val pct = if (num > 100.0) num / 10.0 else num
        val iv = pct.roundToLong().toInt()
        return if (iv in 1..100) iv else null
    }

    private fun chargingObjects(vararg inputs: JsonElement?): List<JsonObject> = buildList {
        fun visit(value: JsonElement?, depth: Int) {
            if (depth > 8 || size >= 320) return
            when (value) {
                is JsonObject -> {
                    add(value)
                    for (key in CHARGE_CONTAINERS) visit(value[key], depth + 1)
                    // Firmware may move the same switch to another status block. Only
                    // accept exact signal names, never echoed commands or history.
                    for ((key, child) in value) {
                        if (child !is JsonObject && child !is JsonArray) continue
                        if (key in CHARGE_CONTAINERS || key.lowercase() in NON_TELEMETRY) continue
                        visit(child, depth + 1)
                    }
                }
                is JsonArray -> value.take(12).forEach { visit(it, depth + 1) }
                else -> Unit
            }
        }
        inputs.forEach { visit(it, 0) }
    }

    private val CHARGE_CONTAINERS = listOf(
        "data", "vehicleStatus", "additionalVehicleStatus", "electricVehicleStatus", "basicVehicleStatus",
        "bigdataVehicleStatus", "batteryStatus", "charging", "chargeStatus", "chargingStatus",
        "qrvsStatus", "chargingPlan", "chargingPlanInfo", "bookingDetailSetting", "settings",
        "cycleChargingPlan", "timerDataList", "once", "singleChargingPlan", "healthCharging"
    )

    private val NON_TELEMETRY = setOf(
        "command", "commands", "commandarguments", "request", "requestbody", "params",
        "history", "records", "previous", "old", "example", "capabilities", "supportedfeatures"
    )
    private val HEALTH_KEYS = arrayOf(
        "healthChargingActive", "isHealthChargeOpen", "healthChargeActive",
        "isHealthChargingOpen", "health_charging_active", "healthChargeOpen"
    )
    private const val HEALTH_CONFLICT = "不同接口回读不一致"
    private val SMALL_SIGNAL = Regex("""[0-9]{1,3}""")

    private fun healthValue(source: JsonObject, key: String): String? {
        val raw = source[key]
        val value = (if (raw is JsonObject) raw["value"] else raw) as? JsonPrimitive
        return value?.contentOrNull?.trim()?.lowercase()?.removePrefix("health_charging_")?.removeSuffix(".0")
    }

    private fun healthFlag(source: JsonObject, vararg keys: String): Boolean? =
        keys.firstNotNullOfOrNull { healthValue(source, it).chargeSwitch() }

    // Keep only small enumerated codes for diagnosis. Never include untrusted text or identifiers.
    private fun unknownHealthSignal(sources: List<JsonObject>): String =
        sources.firstNotNullOfOrNull { source ->
            HEALTH_KEYS.firstNotNullOfOrNull { key ->
                healthValue(source, key)?.takeIf { it.matches(SMALL_SIGNAL) && it.chargeSwitch() == null }
            }
        }?.let { "未识别开关值 $it" }.orEmpty()

    private fun readHealthFlags(source: JsonObject): List<Boolean> = buildList {
        for (key in HEALTH_KEYS) healthValue(source, key).chargeSwitch()?.let(::add)
        (source["healthCharging"] as? JsonObject)?.let { obj ->
            for (key in listOf("active", "open")) healthValue(obj, key).chargeSwitch()?.let(::add)
        }
    }

    private fun healthSupported(source: JsonObject) =
        healthFlag(source, "healthChargingSupported", "healthChargeSupported",
            "isHealthChargingEnabled", "health_charging_supported")

    fun extractBookingWindow(rawData: JsonElement?): Pair<String, String>? {
        val slot = ChargeBookings.parse(rawData)?.primary ?: return null
        if (slot.enabled != true || (slot.start == null && slot.end == null)) return null
        return slot.start.orEmpty() to slot.end.orEmpty()
    }

    fun enrichChargingStatusWithMeta(
        status: VehicleGricStatus,
        qrvsData: JsonElement? = null,
        bookingChargeData: JsonElement? = null,
        latestSocData: JsonElement? = null,
        chargingPlanData: JsonElement? = null,
        oncePlanData: JsonElement? = null,
        preferOnce: Boolean = false,
        timerPlanData: JsonElement? = null,
        widgetStatusData: JsonElement? = null
    ): VehicleGricStatus {
        var chg = status.charging
        val qrObj = (qrvsData as? JsonObject)?.let { (it["data"] as? JsonObject) ?: it }
        if (qrObj != null) {
            val qState = firstStr(qrObj, "chargerState")
            if (!qState.isNullOrEmpty() && chg.status.isNullOrEmpty()) {
                chg = chg.copy(status = qState)
            }
            var qPower = firstFloat(qrObj, "chargePower")
            if (qPower == null) {
                val qu = firstFloat(qrObj, "chargeVoltage")
                val qi = firstFloat(qrObj, "chargeCurrent")
                if (qu != null && qi != null && qu > 0.0 && qi > 0.0) {
                    qPower = round2(abs(qu * qi) / 1000.0)
                }
            }
            if (qPower != null && qPower > 0.0 && chg.powerKw == null) {
                chg = chg.copy(powerKw = qPower)
            }
            if (qState == "31") {
                chg = chg.copy(
                    isCharging = true,
                    isPluggedIn = true,
                    chargePhaseCode = "super_charging",
                    chargeStatusLabel = "超充中"
                )
            } else if (qState in setOf("2", "12", "15", "24", "30") &&
                chg.chargePhaseCode in setOf("", "unplugged", "plugged_idle")
            ) {
                chg = chg.copy(
                    isCharging = true,
                    isPluggedIn = true,
                    chargePhaseCode = "charging",
                    chargeStatusLabel = "充电中"
                )
            }
        }
        if (latestSocData != null && latestSocData !is JsonNull) {
            val socObj = (latestSocData as? JsonObject)?.let { (it["data"] as? JsonObject) ?: it }
            val rawSoc = if (socObj != null) {
                firstPresent(socObj, "soc", "targetSoc", "chargeLimit")
            } else {
                latestSocData
            }
            normalizeTargetSoc(rawSoc)?.let { target ->
                chg = chg.copy(targetSoc = target)
            }
        }
        val sources = chargingObjects(qrObj, timerPlanData, chargingPlanData, bookingChargeData, oncePlanData, latestSocData, widgetStatusData)
        val reportedHealth = (listOfNotNull(chg.healthChargingActive) + sources.flatMap { readHealthFlags(it) }).distinct()
        val signal = if (reportedHealth.size > 1 || chg.healthChargingSignal == HEALTH_CONFLICT) HEALTH_CONFLICT
            else chg.healthChargingSignal.ifBlank { unknownHealthSignal(sources) }
        val health = reportedHealth.singleOrNull()?.takeUnless { signal == HEALTH_CONFLICT }
        val v2 = ChargeBookings.parse(bookingChargeData)
        val standard = ChargeBookings.parsePlan(chargingPlanData)
        val timer = ChargeBookings.parsePlan(timerPlanData)
        val daily = ChargeBookings.dailyPlan(standard, timer)
        val once = ChargeBookings.parsePlan(oncePlanData, repeat = false)
        val choices = if (preferOnce) listOf("单次" to once, "多时段" to v2, "每日" to daily)
            else listOf("多时段" to v2, "每日" to daily, "单次" to once)
        // A disabled placeholder in getBookingCharge must not mask an enabled daily timer.
        val selected = choices.firstOrNull {
            it.second?.activeWindow == true || it.second?.primary?.partialTimer == true
        }
            ?: choices.firstOrNull { it.second?.active == true }
            ?: choices.firstOrNull { it.second?.primary != null }
        val booking = selected?.second
        val slot = booking?.primary
        val scheduled = chg.isScheduledCharging == true || chg.chargePhaseCode == "scheduled" ||
            chg.bookingEnabled == true
        val conflict = scheduled && slot?.enabled == false
        val showWindow = slot != null && !conflict
        val summary = buildList {
            if (scheduled) add("车况显示预约中")
            add("多时段 · " + (v2?.summary() ?: "未读到时段"))
            v2?.primary?.id?.takeIf { it in 0..999 }?.let { add("分组 $it") }
            add("每日 · " + (daily?.summary() ?: "未读到时段"))
            if (standard != null && timer != null && standard.summary() != timer.summary()) {
                add("普通计划 · " + standard.summary())
                add("定时计划 · " + timer.summary())
            }
            daily?.primary?.let { entry ->
                val fields = listOfNotNull(
                    if (daily === timer) "类型 6" else "类型 1",
                    entry.timerId?.let { "定时器 $it" },
                    entry.model?.let { "模式 $it" }
                )
                add(fields.joinToString(" · "))
            }
            if (once != null) add("单次 · " + once.summary())
            add("健康充电 · " + when {
                signal == HEALTH_CONFLICT -> HEALTH_CONFLICT
                health == true -> "开启"
                health == false -> "关闭"
                else -> signal.ifBlank { "未上报" }
            })
        }.joinToString("\n")
        chg = chg.copy(
            healthChargingActive = health,
            healthChargingSignal = signal.takeIf { health == null }.orEmpty(),
            healthChargingSupported = chg.healthChargingSupported ?: sources.firstNotNullOfOrNull { healthSupported(it) },
            bookingEnabled = when {
                slot?.enabled == true -> true
                conflict -> chg.bookingEnabled
                else -> slot?.enabled ?: chg.bookingEnabled
            },
            bookingGroupId = slot?.id.takeIf { booking === v2 },
            bookingTimerId = slot?.timerId.takeIf { booking === daily && showWindow },
            bookingPriorityToSoc = booking?.priority,
            bookingRepeat = booking?.repeat,
            bookingSource = selected?.first.orEmpty().takeIf { showWindow }.orEmpty(),
            bookingStartOnPlug = showWindow && slot?.onPlug == true,
            scheduledStart = if (showWindow) slot?.start.orEmpty() else chg.scheduledStart,
            scheduledEnd = if (showWindow) slot?.end.orEmpty() else chg.scheduledEnd,
            chargeReadbackSummary = summary
        )
        if (slot?.enabled == true && chg.isCharging != true && chg.chargePhaseCode in setOf("plugged_idle", "scheduled")) {
            chg = chg.copy(
                isScheduledCharging = true,
                chargePhaseCode = "scheduled",
                chargeStatusLabel = "预约充电中"
            )
        }
        return status.copy(charging = chg)
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToLong() / 10.0
    private fun round2(v: Double): Double = (v * 100.0).roundToLong() / 100.0
}
