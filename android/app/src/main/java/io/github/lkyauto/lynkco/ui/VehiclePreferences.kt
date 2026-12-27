package io.github.lkyauto.lynkco.ui

import io.github.lkyauto.lynkco.protocol.VehicleChargingStatus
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

internal fun healthChargeReceipt(target: Boolean, status: VehicleChargingStatus?): String = when {
    status?.healthChargingActive == target -> if (target) "原车确认健康充电已开启" else "原车确认健康充电已关闭"
    status?.healthChargingSupported == false -> "车辆返回不支持健康充电，指令未确认"
    status?.healthChargingActive == null -> "车辆未返回健康充电开关，请稍后下拉刷新或在领克 App 核对"
    target -> "指令已受理，原车回读仍为关闭，请稍后刷新核对"
    else -> "指令已受理，原车回读仍为开启，请稍后刷新核对"
}
