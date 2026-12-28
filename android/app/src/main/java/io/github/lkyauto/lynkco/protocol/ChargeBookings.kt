package io.github.lkyauto.lynkco.protocol

import kotlinx.serialization.json.*

private val hm = Regex("""^(\d{1,2}):([0-5]\d)(?::[0-5]\d)?$""")

internal fun normalizeClockTime(value: String?): String? {
    val raw = value?.trim()?.replace('：', ':') ?: return null
    val parts = hm.matchEntire(raw)?.groupValues ?: return null
    val hour = parts[1].toInt().takeIf { it in 0..23 } ?: return null
    return hour.toString().padStart(2, '0') + ":" + parts[2]
}

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull?.trim()

internal fun String?.chargeSwitch(): Boolean? = when (this?.trim()?.lowercase()) {
    "true", "1", "start", "on", "open", "active", "enable", "enabled", "yes" -> true
    "false", "0", "stop", "off", "close", "closed", "inactive", "disable", "disabled", "no" -> false
    else -> null
}

private fun JsonObject.planEnabled() =
    listOf("sts", "command", "enabled", "enable", "active", "timerActivation", "bookingActive")
        .firstNotNullOfOrNull { text(it).chargeSwitch() }

private fun JsonObject.planTime(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
    val value = text(key) ?: return@firstNotNullOfOrNull null
    normalizeClockTime(if (value.length == 4 && value.all(Char::isDigit)) {
        value.take(2) + ":" + value.takeLast(2)
    } else value)
}

private val plugFields = listOf("isPlugInGunCharging", "plugInGunCharging")
private const val PLUG_START = "PLUG_IN_GUN_CHARGING"

internal data class ChargeSlot(
    val raw: JsonObject,
    private val planEnabled: Boolean? = null,
    private val parent: JsonObject? = null
) {
    private fun field(key: String) = raw.text(key) ?: parent?.text(key)
    val id = raw.text("id")?.toIntOrNull()?.takeIf { it >= 0 }
    val timerId = field("timerId")?.takeIf { it.length in 1..6 && it.all(Char::isDigit) }
    val missingTimerId = field("timerId").isNullOrBlank() &&
        listOfNotNull(raw["timerId"], parent?.get("timerId")).all { it is JsonPrimitive && it.contentOrNull.isNullOrBlank() }
    val onPlug = plugFields.any { field(it).chargeSwitch() == true } ||
        listOf("startTime", "scheduledTime", "chargeMode", "model").any {
            field(it).equals(PLUG_START, ignoreCase = true)
        }
    val target = field("target")?.toIntOrNull()?.takeIf { it in 1..100 }
    val model = field("model")?.takeIf { it.length == 1 && it[0] in '0'..'9' }
    val start = if (onPlug) null else raw.planTime(
        "startTime", "scheduledTime", "chargeStartTime", "chargingStartTime", "startTimeofDay", "startTimeOfDay"
    )
    val end = raw.planTime("endTime", "chargeEndTime", "chargingEndTime", "endTimeofDay", "endTimeOfDay")
    val enabled = raw.planEnabled() ?: planEnabled
    val hasWindow get() = (onPlug || start != null) && end != null && start != end
    // An active timer with an ID and an end time is still the user's timer.
    // Without an explicit plug-in flag its missing start remains unknown.
    val partialTimer get() = enabled == true && timerId != null && start == null && end != null && !onPlug

    /**
     * Preserve a timer's clock format. An explicit plug-in flag takes precedence
     * over its cached clock. Only a user edit to a fixed start clears that flag.
     */
    fun writeTimes(body: JsonObjectBuilder, config: BookingChargeConfig, startKey: String, v2: Boolean = false) {
        fun wireClock(key: String, value: String): String {
            // The v2 setter requires HH:mm even when its getter includes seconds.
            if (v2 && config.enabled) return value
            val old = raw.text(key) ?: return value
            if (!config.enabled && (raw.planTime(key) != null || old.equals(PLUG_START, true))) return old
            if (raw.planTime(key) == null) return value
            return when {
                old.length == 4 && old.all(Char::isDigit) -> value.replace(":", "")
                old.count { it == ':' } == 2 -> "$value:00"
                else -> value
            }
        }
        val startValue = wireClock(startKey, config.startTime)
        if (startValue.isNotBlank()) body.put(startKey, startValue)
        body.put("endTime", wireClock("endTime", config.endTime))
        for (key in plugFields) {
            val original = (raw[key] ?: parent?.get(key)) as? JsonPrimitive ?: continue
            val flag = original.contentOrNull?.trim()?.lowercase() ?: continue
            // Do not invent a numeric mode or pass unrelated response fields to a setter.
            val value = when (flag) {
                "0", "1" -> if (original.isString) JsonPrimitive("0") else JsonPrimitive(0)
                "true", "false" -> if (original.isString) JsonPrimitive("false") else JsonPrimitive(false)
                "on", "off" -> JsonPrimitive("off")
                else -> continue
            }
            body.put(key, if (config.enabled) value else original)
        }
    }

    fun matches(config: BookingChargeConfig): Boolean =
        enabled == config.enabled && (!config.enabled || !onPlug && start == config.startTime && end == config.endTime)

    fun describe(): String = when {
        enabled == false -> "已关闭"
        onPlug -> "插枪后开始" + (end?.let { "，$it 结束" } ?: "")
        start != null && end != null -> "$start–$end"
        partialTimer -> "开始方式待确认，$end 结束"
        else -> "状态未知"
    }
}

/** An absent response is different from an explicit empty list of reservations. */
internal data class ChargeBookings(
    val slots: List<ChargeSlot>,
    val priority: Boolean?,
    val repeat: Boolean = true,
    private val preferred: ChargeSlot? = null,
    private val sourceCount: Int = slots.size
) {
    val primary = slots.firstOrNull { it.enabled == true && it.hasWindow }
        ?: slots.firstOrNull { it.enabled == true } ?: preferred
        ?: slots.firstOrNull { it.hasWindow } ?: slots.firstOrNull()
    val active get() = primary?.enabled == true
    val activeWindow get() = active && primary?.hasWindow == true

    // A type-6 single-window plan may have no timerId. Its own clock and
    // mode identify the original selection, not either of the v2 group IDs.
    fun singleDaily(): SingleDailyBooking? {
        if (sourceCount != 1) return null
        val slot = slots.singleOrNull() ?: return null
        if (!slot.missingTimerId || !slot.hasWindow || slot.onPlug) return null
        return SingleDailyBooking(slot.start ?: return null, slot.end ?: return null,
            slot.enabled ?: return null, slot.model)
    }

    // A previous ID can break a tie between disabled slots. Never reuse cached
    // times, override a live reservation or change the order of the write payload.
    fun preferDisabled(groupId: Int? = null, timerId: String? = null): ChargeBookings {
        if (active || (groupId == null && timerId == null)) return this
        val match = slots.singleOrNull {
            if (timerId != null) it.timerId == timerId else it.id == groupId
        } ?: return this
        return if (match.enabled == false) copy(preferred = match) else this
    }

    fun summary(): String = when {
        slots.isEmpty() -> "未返回时段"
        primary?.enabled == false -> if (primary.hasWindow && !primary.onPlug) "${primary.start}–${primary.end} 关闭" else "关闭"
        primary?.partialTimer == true -> primary.describe() + " 开启"
        primary?.onPlug == true -> primary.describe() + if (active) " 开启" else " 开关未知"
        primary?.hasWindow == true -> primary.describe() + if (active) " 开启" else " 开关未知"
        active -> "开启，时段未知"
        else -> "状态未知"
    }

    fun forGroup(id: Int): ChargeSlot? = slots.singleOrNull { it.id == id }
        ?: slots.singleOrNull()?.takeIf { it.id == null }

    fun forTimer(timerId: String?): ChargeSlot? = if (timerId == null) primary
        else slots.singleOrNull { it.timerId == timerId }

    fun targetId(requested: Int): Int {
        val active = slots.filter { it.enabled == true }
        // Older builds always sent 1, even when the only active group was e.g. 2.
        return active.firstOrNull { it.id == requested }?.id ?: active.firstOrNull()?.id
            ?: forGroup(requested)?.id ?: primary?.id ?: requested.coerceAtLeast(1)
    }

    fun v2Payload(config: BookingChargeConfig): String {
        val id = targetId(config.groupId)
        val target = forGroup(id)
        require(slots.size <= 1 || slots.mapNotNull { it.id }.distinct().size == slots.size) {
            "车辆返回的预约分组不完整，请先在领克 App 核实"
        }
        val changed = buildJsonObject {
            put("id", id)
            (target ?: ChargeSlot(JsonObject(emptyMap()))).writeTimes(this, config, "startTime", v2 = true)
            put("sts", if (config.enabled) 1 else 0)
        }
        return buildJsonObject {
            put("serviceId", "ZAZ")
            putJsonObject("bookingDetailSetting") {
                put("priorityToSoc", config.priorityToSoc)
                putJsonArray("settings") {
                    for (slot in slots) add(if (slot === target) changed else slot.raw)
                    if (target == null) add(changed)
                }
            }
        }.toString()
    }

    companion object {
        // The existing v1 setter uses bizType 6. Some read responses for type 1 only contain SOC.
        const val TIMER_TYPE = 6

        // The standard plan can contain a valid but stale daily clock. When v2
        // is inactive, read the same business type that setChargingPlan uses.
        fun needsTimerRead(v2: ChargeBookings?): Boolean = v2?.activeWindow != true

        // Use the same rule in the editor and just before dispatch. On cars
        // exposing both APIs, stopping the daily timer must not redirect the
        // next start to a dormant v2 group.
        fun preferDaily(v2: ChargeBookings?, daily: ChargeBookings?, timerId: String?, groupId: Int?): Boolean {
            val slot = daily?.primary ?: return false
            if (v2?.activeWindow == true) return false
            if (daily.active) return slot.hasWindow || slot.partialTimer
            if (v2?.active == true || slot.enabled != false || groupId != null) return false
            if (timerId != null) return slot.timerId == timerId
            return v2?.primary == null || (!v2.primary.hasWindow && slot.hasWindow && slot.timerId != null)
        }

        fun inactiveOptions(v2: ChargeBookings?, daily: ChargeBookings?, singleDaily: SingleDailyBooking?): List<BookingChargeConfig> {
            val groups = v2?.slots.orEmpty()
            val timers = daily?.slots.orEmpty()
            if (groups.any { it.enabled != false } || timers.any { it.enabled != false }) return emptyList()
            // A v2 write resubmits every group. Reject incomplete or duplicate
            // group identities here, just as v2Payload does before dispatch.
            val validGroups = groups.mapNotNull { it.id }.distinct().size == groups.size
            val uniqueTimers = timers.groupBy { it.timerId }.values.mapNotNull { it.singleOrNull() }
            val options = buildList {
                if (singleDaily != null) {
                    add(BookingChargeConfig(enabled = false, startTime = singleDaily.start,
                        endTime = singleDaily.end, observedSingleDaily = singleDaily))
                }
                if (validGroups) for (slot in groups) {
                    val id = slot.id ?: continue
                    add(BookingChargeConfig(enabled = false, groupId = id, observedGroup = true,
                        startTime = slot.start.orEmpty(), endTime = slot.end.orEmpty(), priorityToSoc = v2?.priority == true))
                }
                for (slot in uniqueTimers) {
                    val timer = slot.timerId ?: continue
                    add(BookingChargeConfig(enabled = false, observedTimerId = timer,
                        startTime = slot.start.orEmpty(), endTime = slot.end.orEmpty()))
                }
            }
            // When one API supplies unusable IDs, keep the other API's single
            // identifiable option selectable instead of defaulting to group 1.
            return if (options.size > 1 || options.size < groups.size + timers.size) options else emptyList()
        }

        fun dailyPlan(standard: ChargeBookings?, timer: ChargeBookings?): ChargeBookings? {
            if (timer?.primary?.partialTimer == true) return timer
            // Type 1 can still mirror the old start after type 6 confirms a stop.
            // Only supersede that mirror for the very same identified timer.
            val id = standard?.primary?.timerId
            if (id != null && timer?.forTimer(id)?.enabled == false &&
                standard.slots.count { it.enabled == true } <= 1) return timer
            val plans = listOfNotNull(timer, standard)
            return plans.firstOrNull { it.activeWindow } ?: plans.firstOrNull { it.active }
                ?: plans.firstOrNull { it.primary?.hasWindow == true } ?: plans.firstOrNull()
        }

        fun parse(raw: JsonElement?, repeat: Boolean = true): ChargeBookings? {
            val root = raw as? JsonObject ?: return null
            val data = root["data"] as? JsonObject ?: root
            val detail = data["bookingDetailSetting"] as? JsonObject ?: data
            val rows = detail["settings"] as? JsonArray ?: data["settings"] as? JsonArray
            val slots = when {
                rows != null -> rows.map { ChargeSlot(it as? JsonObject ?: return null, detail.planEnabled(), detail) }
                data["bookingDetailSetting"] is JsonNull || detail["settings"] is JsonNull -> emptyList()
                detail.containsKey("startTime") || detail.containsKey("scheduledTime") ||
                    detail.containsKey("endTime") -> listOf(ChargeSlot(detail))
                else -> return null
            }
            return ChargeBookings(slots, (detail.text("priorityToSoc") ?: data.text("priorityToSoc")).chargeSwitch(), repeat)
        }

        /** v1 uses a timer/command, not a v2 group ID. Never reuse a get response as a write payload. */
        fun parsePlan(raw: JsonElement?, repeat: Boolean = true): ChargeBookings? {
            val root = raw as? JsonObject
            val data = root?.get("data")?.takeUnless { it is JsonNull } ?: raw
            val obj = data as? JsonObject
            val keys = if (repeat) listOf("chargingPlan", "chargingPlanInfo", "cycleChargingPlan")
                else listOf("chargingPlan", "chargingPlanInfo", "once", "singleChargingPlan")
            val value = keys.firstNotNullOfOrNull { key ->
                obj?.get(key)?.takeIf { it is JsonArray || it is JsonObject }
            } ?: data
            val plan = value as? JsonObject
            val rows = value as? JsonArray ?: plan?.get("timerDataList") as? JsonArray
                ?: plan?.get("timers") as? JsonArray ?: plan?.get("settings") as? JsonArray
                ?: plan?.get("reservationChargeTaskList") as? JsonArray
            val enabled = plan?.planEnabled() ?: obj?.planEnabled()
            val slots = when {
                rows != null -> rows.mapNotNull { (it as? JsonObject)?.let { row -> ChargeSlot(row, enabled, plan ?: obj) } }
                plan != null -> listOf(ChargeSlot(plan, enabled, obj))
                else -> return null
            }
            // A target-SOC response or generic success envelope alone is not a reservation.
            val timers = slots.filter { it.start != null || it.end != null || it.onPlug ||
                (repeat && it.timerId != null && it.enabled == false) }
            return if (timers.isEmpty()) null else ChargeBookings(timers, null, repeat,
                sourceCount = rows?.size ?: slots.size)
        }
    }
}

internal fun VehicleSnapshot.bookingForVehicle(vin: String): VehicleChargingStatus? {
    val previous = gricVehicleDetail ?: gricVehicles.firstOrNull { it.defaultCarFlag } ?: gricVehicles.firstOrNull()
    return gricVehicleStatus?.charging?.takeIf { vin.isNotBlank() && previous?.vin == vin }
}

internal const val DEFAULT_DAILY_TIMER_ID = "2"

internal fun bookingV1Payload(config: BookingChargeConfig, existing: ChargeSlot? = null): String = buildJsonObject {
    put("bizType", ChargeBookings.TIMER_TYPE.toString())
    put("command", if (config.enabled) "start" else "stop")
    put("target", existing?.target?.toString() ?: "100")
    // Preserve the vehicle's existing fixed mode. Numeric model values do not
    // establish a plug-in mode by themselves.
    put("model", existing?.takeUnless { it.onPlug && config.enabled }?.model ?: "1")
    (existing ?: ChargeSlot(JsonObject(emptyMap()))).writeTimes(this, config,
        if (config.repeat) "startTime" else "scheduledTime")
    put("timerId", if (config.repeat) existing?.timerId ?: DEFAULT_DAILY_TIMER_ID else "")
}.toString()
