package io.github.lkyauto.lynkco.protocol

/** The live phase is independent of the saved charging plan. */
internal enum class ChargePhase(val code: String, val label: String) {
    UNKNOWN("unknown", "状态未知"),
    IDLE("idle", "未充电"),
    UNPLUGGED("unplugged", "未插枪"),
    PLUGGED_IDLE("plugged_idle", "已插枪未充电"),
    SCHEDULED("scheduled", "预约待充"),
    CHARGING("charging", "充电中"),
    SUPER_CHARGING("super_charging", "超充中"),
    HEATING("heating", "电池预热中"),
    FAULT("fault", "充电故障"),
    COMPLETED("completed", "充电完成"),
    DISCHARGING("discharging", "对外放电中");

    val isCharging: Boolean get() = this == CHARGING || this == SUPER_CHARGING
}

// Old snapshots and cloud responses may have only the flags, or a stale booking flag.
internal val VehicleChargingStatus.phase: ChargePhase
    get() {
        val reported = ChargePhase.entries.firstOrNull { it.code == chargePhaseCode }
        return when {
            reported == ChargePhase.DISCHARGING || reported == ChargePhase.FAULT -> reported
            isPluggedIn == false -> ChargePhase.UNPLUGGED
            reported != null -> reported
            isCharging == true -> ChargePhase.CHARGING
            isScheduledCharging == true -> ChargePhase.SCHEDULED
            isPluggedIn == true -> ChargePhase.PLUGGED_IDLE
            isCharging == false -> ChargePhase.IDLE
            else -> ChargePhase.UNKNOWN
        }
    }

internal fun VehicleChargingStatus.withPhase(phase: ChargePhase): VehicleChargingStatus = copy(
    chargePhaseCode = phase.code,
    chargeStatusLabel = phase.label,
    isCharging = phase.isCharging.takeUnless { phase == ChargePhase.UNKNOWN },
    isScheduledCharging = phase == ChargePhase.SCHEDULED,
    isPluggedIn = when (phase) {
        ChargePhase.UNPLUGGED -> false
        ChargePhase.UNKNOWN, ChargePhase.IDLE, ChargePhase.SCHEDULED -> isPluggedIn
        ChargePhase.FAULT, ChargePhase.DISCHARGING -> isPluggedIn ?: true
        else -> true
    }
)

internal fun VehicleChargingStatus.withChargingCommand(start: Boolean): VehicleChargingStatus {
    val next = when {
        isPluggedIn == false -> ChargePhase.UNPLUGGED
        start -> ChargePhase.CHARGING
        isPluggedIn == true -> ChargePhase.PLUGGED_IDLE
        else -> ChargePhase.IDLE
    }
    return withPhase(next).copy(powerKw = null, timeToFullMin = null)
}
