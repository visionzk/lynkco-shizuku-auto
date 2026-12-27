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

internal data class ChargeSlot(val raw: JsonObject, private val planEnabled: Boolean? = null) {
    val id = raw.text("id")?.toIntOrNull()?.takeIf { it >= 0 }
    val timerId = raw.text("timerId")?.takeIf { it.length in 1..6 && it.all(Char::isDigit) }
    val start = raw.planTime("startTime", "scheduledTime", "chargeStartTime", "chargingStartTime")
    val end = raw.planTime("endTime", "chargeEndTime", "chargingEndTime")
    val enabled = raw.planEnabled() ?: planEnabled
    val hasWindow get() = start != null && end != null && start != end

    fun matches(config: BookingChargeConfig): Boolean =
        enabled == config.enabled && (!config.enabled || start == config.startTime && end == config.endTime)

    fun describe(): String = when {
        enabled == false -> "已关闭"
        start != null && end != null -> "$start–$end"
        else -> "状态未知"
    }
}

/** An absent response is different from an explicit empty list of reservations. */
internal data class ChargeBookings(
    val slots: List<ChargeSlot>,
    val priority: Boolean?,
    val repeat: Boolean = true
) {
    val primary = slots.firstOrNull { it.enabled == true && it.hasWindow }
        ?: slots.firstOrNull { it.enabled == true } ?: slots.firstOrNull()
    val active get() = primary?.enabled == true
    val activeWindow get() = active && primary?.hasWindow == true

    fun summary(): String = when {
        slots.isEmpty() -> "未返回时段"
        primary?.enabled == false -> if (primary.hasWindow) "${primary.start}–${primary.end} 关闭" else "关闭"
        primary?.hasWindow == true -> primary.describe() + if (active) " 开启" else " 开关未知"
        active -> "开启，时段未知"
        else -> "状态未知"
    }

    fun forGroup(id: Int): ChargeSlot? = slots.firstOrNull { it.id == id }
        ?: slots.singleOrNull()?.takeIf { it.id == null }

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
            put("startTime", config.startTime)
            put("endTime", config.endTime)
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

        fun needsTimerRead(v2: ChargeBookings?, daily: ChargeBookings?): Boolean =
            v2?.activeWindow != true && daily?.activeWindow != true

        fun dailyPlan(standard: ChargeBookings?, timer: ChargeBookings?): ChargeBookings? {
            val plans = listOfNotNull(standard, timer)
            return plans.firstOrNull { it.activeWindow } ?: plans.firstOrNull { it.active }
                ?: plans.firstOrNull { it.primary?.hasWindow == true } ?: plans.firstOrNull()
        }

        fun parse(raw: JsonElement?, repeat: Boolean = true): ChargeBookings? {
            val root = raw as? JsonObject ?: return null
            val data = root["data"] as? JsonObject ?: root
            val detail = data["bookingDetailSetting"] as? JsonObject ?: data
            val rows = detail["settings"] as? JsonArray ?: data["settings"] as? JsonArray
            val slots = when {
                rows != null -> rows.map { ChargeSlot(it as? JsonObject ?: return null) }
                data["bookingDetailSetting"] is JsonNull || detail["settings"] is JsonNull -> emptyList()
                detail.containsKey("startTime") || detail.containsKey("scheduledTime") -> listOf(ChargeSlot(detail))
                else -> return null
            }
            return ChargeBookings(slots, (detail.text("priorityToSoc") ?: data.text("priorityToSoc")).chargeSwitch(), repeat)
        }

        /** v1 uses a timer/command, not a v2 group ID. Never reuse a get response as a write payload. */
        fun parsePlan(raw: JsonElement?, repeat: Boolean = true): ChargeBookings? {
            val root = raw as? JsonObject
            val data = root?.get("data")?.takeUnless { it is JsonNull } ?: raw
            val obj = data as? JsonObject
            val value = obj?.get("chargingPlan") ?: obj?.get("chargingPlanInfo")
                ?: (if (repeat) obj?.get("cycleChargingPlan") else obj?.get("once") ?: obj?.get("singleChargingPlan"))
                ?: data
            val plan = value as? JsonObject
            val rows = value as? JsonArray ?: plan?.get("timerDataList") as? JsonArray
                ?: plan?.get("timers") as? JsonArray ?: plan?.get("settings") as? JsonArray
            val enabled = plan?.planEnabled() ?: obj?.planEnabled()
            val slots = when {
                rows != null -> rows.mapNotNull { (it as? JsonObject)?.let { row -> ChargeSlot(row, enabled) } }
                plan != null -> listOf(ChargeSlot(plan, enabled))
                else -> return null
            }
            // A target-SOC response or generic success envelope alone is not a reservation.
            val timers = slots.filter { it.start != null || it.end != null }
            return if (timers.isEmpty()) null else ChargeBookings(timers, null, repeat)
        }
    }
}

internal fun bookingV1Payload(config: BookingChargeConfig, existing: ChargeSlot? = null): String = buildJsonObject {
    put("bizType", ChargeBookings.TIMER_TYPE.toString())
    put("command", if (config.enabled) "start" else "stop")
    put("target", existing?.raw?.text("target")?.toIntOrNull()?.takeIf { it in 1..100 }?.toString() ?: "100")
    put("model", "1")
    put(if (config.repeat) "startTime" else "scheduledTime", config.startTime)
    put("endTime", config.endTime)
    put("timerId", if (config.repeat) existing?.timerId ?: "2" else "")
}.toString()
