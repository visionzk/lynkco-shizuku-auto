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

private fun String?.switchValue() = when (this?.lowercase()) {
    "true", "1", "start", "on", "open" -> true
    "false", "0", "stop", "off", "closed" -> false
    else -> null
}

internal data class ChargeSlot(val raw: JsonObject) {
    val id = raw.text("id")?.toIntOrNull()?.takeIf { it >= 0 }
    val start = normalizeClockTime(raw.text("startTime") ?: raw.text("scheduledTime"))
    val end = normalizeClockTime(raw.text("endTime"))
    val enabled = (raw.text("sts") ?: raw.text("enabled") ?: raw.text("command")).switchValue()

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
    val primary = slots.firstOrNull { it.enabled == true } ?: slots.firstOrNull()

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
            return ChargeBookings(slots, detail.text("priorityToSoc").switchValue(), repeat)
        }
    }
}

internal fun bookingV1Payload(config: BookingChargeConfig): String = buildJsonObject {
    put("bizType", "6")
    put("command", if (config.enabled) "start" else "stop")
    put("target", "100")
    put("model", "1")
    put(if (config.repeat) "startTime" else "scheduledTime", config.startTime)
    put("endTime", config.endTime)
    put("timerId", if (config.repeat) "2" else "")
}.toString()
