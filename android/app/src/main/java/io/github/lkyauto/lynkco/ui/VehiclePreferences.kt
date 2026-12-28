package io.github.lkyauto.lynkco.ui

import io.github.lkyauto.lynkco.protocol.ChargePhase
import io.github.lkyauto.lynkco.protocol.RemoteControlResult
import io.github.lkyauto.lynkco.protocol.VehicleChargingStatus
import io.github.lkyauto.lynkco.protocol.normalizeClockTime
import io.github.lkyauto.lynkco.protocol.phase
import java.security.MessageDigest
import java.util.Locale

// Preference keys are local and must not store the VIN in plain text.
internal fun carNameKey(vin: String?): String {
    val id = vin?.trim()?.uppercase(Locale.ROOT).orEmpty()
    if (id.isEmpty()) return "unbound"
    return MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
        .take(16).joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
}

internal fun limitCarName(input: String): String {
    val value = input.filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
    return if (value.codePointCount(0, value.length) <= 20) value
    else value.substring(0, value.offsetByCodePoints(0, 20))
}

internal fun updatedCarNames(names: Map<String, String>, key: String, input: String): Map<String, String> {
    val name = limitCarName(input).trim()
    return if (name.isEmpty()) names - key else names + (key to name)
}

internal fun nextSeatLevel(current: Int, longPress: Boolean): Int =
    if (longPress) {
        if (current > 0) 0 else 1
    } else {
        (current.coerceIn(0, 3) + 1) % 4
    }

internal fun liveChargeLabel(charging: VehicleChargingStatus?, compact: Boolean = false): String {
    if (charging == null) return ChargePhase.UNKNOWN.label
    val phase = charging.phase
    if (!phase.isCharging) return phase.label
    return buildString {
        append(phase.label)
        charging.powerKw?.takeIf { it.isFinite() && it > 0.0 }?.let {
            append(if (compact) " " else " · ")
            append("${formatWholeOrOne(it)} kW")
        }
        if (!compact) charging.timeToFullMin?.takeIf { it > 0 }?.let { append(" · 约 $it 分钟") }
    }
}

internal fun chargeReservationLabel(charging: VehicleChargingStatus?, compact: Boolean = false): String {
    val activePhase = charging?.phase == ChargePhase.SCHEDULED
    val enabled = charging?.bookingEnabled
    val start = normalizeClockTime(charging?.scheduledStart)
    val end = normalizeClockTime(charging?.scheduledEnd)
    val window = when {
        charging?.bookingStartOnPlug == true -> "插枪后开始" + (end?.let { "，$it 结束" } ?: "")
        start != null && end != null && start != end -> "$start–" + (if (start > end) "次日 " else "") + end
        !compact && start == null && end != null -> "开始方式待确认，$end 结束"
        else -> null
    }
    val activeWindow = if (window != null && (enabled ?: activePhase)) {
        (if (charging?.bookingRepeat == false) "单次 " else "每日 ") + window
    } else null
    if (compact) return activeWindow.orEmpty()
    return when {
        enabled == false && activePhase -> "车况显示预约中，预约开关与时段待核对"
        enabled == false -> "原车预约已关闭"
        activeWindow != null -> "原车预约已开启 · $activeWindow"
        enabled == true -> "原车预约已开启，时段暂未返回"
        activePhase -> "车况显示预约中，时段暂未返回"
        window != null -> "原车时段 · $window，开关待确认"
        else -> "尚未读到原车预约时段"
    }
}

internal fun healthChargeTarget(action: String?): Boolean? = when (action) {
    "health_charge_start" -> true
    "health_charge_stop" -> false
    else -> null
}

internal fun healthCommandLabel(result: RemoteControlResult?, pending: Boolean): String {
    val target = healthChargeTarget(result?.action) ?: return ""
    val time = normalizeClockTime(result?.executedAtIso?.substringAfter('T', "")?.take(5))
    val operation = if (target) "开启" else "关闭"
    val outcome = when (result?.commandStatus) {
        "processing" -> if (pending) "处理中" else "回执待确认"
        "submitted" -> "已下发"
        "success" -> "执行成功"
        "failed" -> "执行失败"
        "timeout" -> "回执超时"
        else -> "回执待确认"
    }
    return listOfNotNull(time, "请求$operation", outcome).joinToString(" · ")
}

internal fun healthChargeReceipt(
    target: Boolean,
    status: VehicleChargingStatus?,
    commandStatus: String = ""
): String = when {
    status?.healthChargingActive == target -> if (target) "原车确认健康充电已开启" else "原车确认健康充电已关闭"
    status?.healthChargingSupported == false -> "车辆返回不支持健康充电，指令未确认"
    commandStatus == "processing" -> "健康充电指令仍在处理，可刷新回执，无需重复下发"
    commandStatus == "unconfirmed" -> "尚未收到最终回执，请先在领克 App 核对开关，避免重复操作"
    status?.healthChargingActive == null && commandStatus == "success" ->
        (if (target) "开启" else "关闭") + "指令已执行，车辆未返回开关状态"
    status?.healthChargingActive == null -> "车辆未返回健康充电开关，请稍后下拉刷新或在领克 App 核对"
    target -> "指令已受理，原车回读仍为关闭，请稍后刷新核对"
    else -> "指令已受理，原车回读仍为开启，请稍后刷新核对"
}
