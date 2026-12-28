package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.LynkCoClock
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.serialization.Serializable
import java.time.LocalDateTime
import java.time.OffsetDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Serializable
internal enum class VehicleNoticeKind { REMINDER, ALARM }

@Serializable
internal data class VehicleNotice(
    val title: String,
    val body: String,
    val kind: VehicleNoticeKind,
    val timeMillis: Long?,
    val read: Boolean?,
    val sentinel: Boolean,
    val id: String?,
    val receivedAt: Long = 0L
) {
    // Read status can change without the vehicle generating another event.
    val key: String get() = id?.let { "id:$it" } ?: "text:$timeMillis:$title:$body"
    val notificationTag: String get() = ProtocolCrypto.sha256Hex("$sentinel:$key")
}

internal data class VehicleNotices(
    val items: List<VehicleNotice> = emptyList(),
    val message: String = "",
    val vehicle: String = "",
    val hasMessages: Boolean = false,
    val hasAlarms: Boolean = false
) {
    val available: Boolean get() = hasMessages || hasAlarms
}

// A null list means the first successful query of this source is still pending.
@Serializable
data class VehicleNoticeCursor(
    val subscription: Long = 0,
    val vehicle: String = "",
    val messages: List<String>? = null,
    val alarms: List<String>? = null
)

internal fun VehicleNoticeCursor.advance(
    subscription: Long,
    feed: VehicleNotices
): Pair<VehicleNoticeCursor, List<VehicleNotice>> {
    val previous = takeIf { it.subscription == subscription && (feed.vehicle.isBlank() || it.vehicle == feed.vehicle) }
    val fresh = mutableListOf<VehicleNotice>()
    fun update(sentinel: Boolean, available: Boolean, seen: List<String>?): List<String>? {
        if (!available) return seen
        val rows = feed.items.filter { it.sentinel == sentinel }
        if (previous != null) {
            fresh += rows.filter { row ->
                row.read != true && if (seen == null) {
                    // The other source was available earlier. Catch up only dated, post-opt-in events.
                    row.timeMillis != null && row.timeMillis > subscription
                } else {
                    row.key !in seen && (row.timeMillis == null || row.timeMillis >= subscription - 60_000L)
                }
            }
        }
        return (rows.map { it.key } + seen.orEmpty()).distinct().take(maxOf(100, rows.size))
    }
    val next = VehicleNoticeCursor(
        subscription, feed.vehicle.ifBlank { previous?.vehicle.orEmpty() },
        update(false, feed.hasMessages, previous?.messages),
        update(true, feed.hasAlarms, previous?.alarms)
    )
    return next to fresh.sortedBy { it.timeMillis }
}

private val listKeys = listOf(
    "messages", "messageList", "events", "alarmEvents", "list", "records", "rows", "items", "data", "videos"
)

// Only consume the two vehicle feeds. In particular, never treat parking photos as alarms.
private fun noticeRows(value: JsonElement?, depth: Int = 0): JsonArray? = when {
    value is JsonArray -> value
    value !is JsonObject || depth >= 3 -> null
    else -> listKeys.firstNotNullOfOrNull { noticeRows(value[it], depth + 1) }
}

private fun JsonObject.field(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeUnless { it.isBlank() || it == "null" }
}

private fun JsonObject.text(vararg keys: String): String = keys.firstNotNullOfOrNull { key ->
    val value = this[key] as? JsonPrimitive
    if (value?.isString == true) field(key)?.let(SecretMasker::redact) else null
}.orEmpty()

private fun noticeTime(value: String): Long? {
    value.toLongOrNull()?.let {
        return when (it) {
            in 1L..9_999_999_999L -> it * 1000L
            in 10_000_000_000L..9_999_999_999_999L -> it
            else -> null
        }
    }
    val iso = value.replace(' ', 'T').replace('/', '-')
        .replace(Regex("([+-][0-9]{2})([0-9]{2})$"), "$1:$2")
    return runCatching { OffsetDateTime.parse(iso).toInstant().toEpochMilli() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(iso).atZone(LynkCoClock.CHINA_ZONE).toInstant().toEpochMilli() }.getOrNull()
}

private val alarmType = Regex("alarm|alert|warning|报警|告警|警报|预警", RegexOption.IGNORE_CASE)

private fun JsonObject.toNotice(sentinel: Boolean): VehicleNotice? {
    val title = text("title", "messageTitle", "msgTitle", "alarmTitle", "eventName", "alarmName")
    val body = text("content", "messageContent", "msgContent", "alarmContent", "description", "alarmDesc", "message")
    val type = field("alarmType", "eventType")
    val time = listOf("alarmTime", "eventTime", "messageTimeStamp", "messageTimestamp", "sendTime", "createTime", "timestamp")
        .firstNotNullOfOrNull { field(it)?.let(::noticeTime) }
    val hasEvent = sentinel && (type != null || field("alarmVideoUrl", "alarmImageUrl", "videoUrl", "picUrl") != null)
    if (title.isBlank() && body.isBlank() && !hasEvent) return null

    val isAlarm = sentinel || alarmType.containsMatchIn(field("messageType", "msgType", "type", "category").orEmpty()) ||
        alarmType.containsMatchIn(title) || alarmType.containsMatchIn(body)
    return VehicleNotice(
        title = title.ifBlank {
            when {
                sentinel -> text("alarmType", "eventType").takeUnless { it.toIntOrNull() != null || it.isBlank() } ?: "哨兵报警"
                isAlarm -> "车辆报警"
                else -> "车辆提醒"
            }
        },
        body = body,
        kind = if (isAlarm) VehicleNoticeKind.ALARM else VehicleNoticeKind.REMINDER,
        timeMillis = time,
        read = when (field("read", "isRead", "readFlag")?.lowercase()) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        },
        sentinel = sentinel,
        id = field("messageId", "msgId", "alarmId", "eventId", "id")
    )
}

internal fun parseVehicleNotices(messages: JsonElement?, alarms: JsonElement?): List<VehicleNotice> {
    fun parse(source: JsonElement?, sentinel: Boolean): List<VehicleNotice> {
        val seenIds = mutableSetOf<String>()
        return noticeRows(source).orEmpty().mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val notice = obj.toNotice(sentinel) ?: return@mapNotNull null
            if (!seenIds.add(notice.key)) null else notice
        }
    }
    return (parse(messages, false) + parse(alarms, true)).sortedByDescending { it.timeMillis }
}

internal fun vehicleNotices(
    messages: JsonElement?,
    alarms: JsonElement?,
    messagesOk: Boolean?,
    alarmsOk: Boolean?,
    vehicle: String = ""
): VehicleNotices {
    fun available(value: JsonElement?, ok: Boolean?): Boolean = when {
        ok == false -> false
        value == null || value is JsonNull -> ok == true
        value is JsonObject && value.isEmpty() -> ok == true
        else -> noticeRows(value) != null
    }

    val hasMessages = available(messages, messagesOk)
    val hasAlarms = available(alarms, alarmsOk)
    return VehicleNotices(
        vehicle = vehicle,
        hasMessages = hasMessages,
        hasAlarms = hasAlarms,
        items = parseVehicleNotices(messages.takeIf { hasMessages }, alarms.takeIf { hasAlarms }),
        message = when {
            !hasMessages && !hasAlarms -> "暂时无法读取原车通知，请检查车联服务后重试。"
            !hasMessages -> "车联消息暂不可用，本次仅更新哨兵报警。"
            !hasAlarms -> "哨兵报警暂不可用，本次仅更新车联消息。"
            else -> ""
        }
    )
}

internal fun VehicleSnapshot.vehicleNotices(): VehicleNotices {
    if (gricStatus == "not_configured") return VehicleNotices(message = "请先在云端配置 GRIC 车联服务。")
    if (gricStatus == "no_vehicle") return VehicleNotices(message = "当前领克账号未绑定车辆。")
    return vehicleNotices(
        extendedGric["car_messages"],
        (extendedGric["sentinel"] as? JsonObject)?.get("alarm_events"),
        endpointStatuses["gric_car_message_list"]?.ok,
        endpointStatuses["gric_sentinel_events"]?.ok,
        gricVehicleDetail?.vin.orEmpty()
    )
}
