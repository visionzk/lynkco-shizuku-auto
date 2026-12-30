package io.github.lkyauto.lynkco.protocol

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.OffsetDateTime

internal const val ENGINE_START = "engine_start"
internal const val ENGINE_STOP = "engine_stop"
internal fun isEngineControl(action: String) = action == ENGINE_START || action == ENGINE_STOP
private const val MAX_STATUS_AGE_MS = 120_000L
private const val STOP_REPORT_AGE_MS = 15_000L
private const val STOP_WINDOW_MS = 10 * 60_000L

// Lynk & Co 4.3.1, ModelTransformKt.transFormCapability. C_ZAT_1 is engine charging.
internal fun supportsEngineStart(capabilities: JsonElement?): Boolean {
    val flags = capabilities as? JsonObject ?: return false
    return flags["C_RES_1"] == JsonPrimitive("Y") &&
        ("V_FUEL_2" !in flags || flags["V_FUEL_2"] == JsonPrimitive("Y"))
}

// More than one car requires a unique default, even if the generic dashboard picks the first.
internal fun List<GricVehicleSummary>.engineTarget(): GricVehicleSummary? =
    singleOrNull() ?: filter { it.defaultCarFlag }.singleOrNull()

internal fun VehicleSnapshot.engineStartVehicle(): GricVehicleSummary? {
    val selected = gricVehicleDetail ?: return null
    if (selected.vin.isBlank() || !selected.engineStartSupported || !supportsEngineStart(extendedGric["capabilities"])) return null
    if (gricVehicles.engineTarget()?.vin != selected.vin) return null
    return selected
}

private val passengerDoors = listOf("driver", "passenger", "driver_rear", "passenger_rear")
internal fun explicitlyClosed(value: String?): Boolean =
    value?.trim()?.lowercase() in setOf("0", "false", "closed")

internal fun engineStartBlockReason(security: VehicleSecurityStatus?): String? = when {
    security == null -> "未获取到车况，请刷新后再试"
    security.engineRunning == true || security.remoteEngineStartActive == true -> "发动机已在运行"
    security.engineRunning == null -> "无法确认发动机已熄火"
    else -> parkedBlockReason(security)
}

internal fun engineStopBlockReason(security: VehicleSecurityStatus?): String? = when {
    security?.engineRunning != true -> "未确认发动机正在运行"
    security.remoteEngineStartActive != true -> "未确认车辆仍处于远程启动状态"
    security.gearLabel != "P" || security.speedKmh != 0.0 -> "熄火需要原车确认 P 挡和实时车速为零"
    else -> parkedBlockReason(security)
}

private fun parkedBlockReason(security: VehicleSecurityStatus): String? = when {
    security.isDriving != false || security.electricParkBrake != true ||
        (security.gearLabel != null && security.gearLabel != "P") ||
        (security.speedKmh != null && security.speedKmh != 0.0) -> "请确认车辆已停稳、挂 P 挡并拉起驻车制动"
    security.centralLocked != true -> "请先确认车辆已上锁"
    security.hoodOpen != false || security.trunkOpen != false -> "请确认机盖和尾门已关闭"
    security.doorsOpenCount != 0 || passengerDoors.any { !explicitlyClosed(security.doors[it]) } ->
        "无法确认四扇车门均已关闭"
    else -> null
}

// HTTP Date has whole-second precision. Do not use the phone clock or a local refresh time.
internal fun checkEngineStatusTime(
    status: VehicleGricStatus, serverTimeMs: Long?, elapsedMs: Long, startedAtMs: Long? = null
) {
    val updated = runCatching { OffsetDateTime.parse(status.updatedAt).toInstant().toEpochMilli() }.getOrNull()
    check(serverTimeMs != null && serverTimeMs > 0L && updated != null && updated > 0L &&
        (startedAtMs == null || startedAtMs > 0L) && elapsedMs in 0L..30_000L) {
        "无法核对原车报告时间，请刷新车况"
    }
    // Bound the age conservatively, including the round trip and any fractional second.
    val latestNow = serverTimeMs + 999L + elapsedMs
    val maxAge = if (startedAtMs == null) MAX_STATUS_AGE_MS else STOP_REPORT_AGE_MS
    check(updated in (latestNow - maxAge)..(serverTimeMs + 999L)) { "原车报告时间异常或过期，请刷新车况" }
    if (startedAtMs != null) {
        // startedAtMs is the Date of the start POST response, not the preceding status GET.
        check(updated > startedAtMs + 999L && latestNow - startedAtMs in 0L until STOP_WINDOW_MS) {
            "车况早于本次启动或已超过熄火确认时限"
        }
    }
}

/** In-memory only. A masked VIN or a historical audit entry cannot authorize engine stop. */
class EngineStartReceipt private constructor(
    val vin: String,
    internal val startedAtMs: Long,
    private val owner: String,
    private val pendingSession: String?,
    private val dispatchedMs: Long,
    private val elapsedNow: () -> Long
) {
    internal val current: Boolean get() = elapsedNow() - dispatchedMs in 0L until STOP_WINDOW_MS
    val confirmed: Boolean get() = current && pendingSession == null

    internal fun belongsTo(target: String, account: String): Boolean =
        current && target == vin && account == owner

    internal fun authorizesStop(target: String, account: String): Boolean =
        confirmed && belongsTo(target, account)

    internal fun afterPoll(result: RemoteControlResult): EngineStartReceipt? {
        if (!current) return null
        if (confirmed || result.sessionId != pendingSession) return this
        if (result.action != ENGINE_START || result.vin != vin || result.serviceId != "RES" || !result.ok) return null
        return when (result.commandStatus) {
            "success" -> EngineStartReceipt(vin, startedAtMs, owner, null, dispatchedMs, elapsedNow)
            "processing" -> this
            else -> null
        }
    }

    internal companion object {
        fun fromStart(
            result: RemoteControlResult, target: String, owner: String, responseTimeMs: Long?,
            dispatchedMs: Long, elapsedNow: () -> Long
        ): EngineStartReceipt? {
            if (!result.ok || result.action != ENGINE_START || result.serviceId != "RES" ||
                target.isBlank() || target != result.vin || owner.isBlank() || responseTimeMs == null ||
                responseTimeMs <= 0L || dispatchedMs < 0L) return null
            val pending = when (result.commandStatus) {
                "success" -> null
                "processing" -> result.sessionId.takeIf { it.isNotBlank() } ?: return null
                else -> return null
            }
            return EngineStartReceipt(target, responseTimeMs, owner, pending, dispatchedMs, elapsedNow)
                .takeIf { it.current }
        }
    }
}
