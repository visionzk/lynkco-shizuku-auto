package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.LynkCoClock
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Clock
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

data class RemoteControlCandidate(
    val endpoint: String,
    val serviceId: String,
    val body: JsonObject
)

data class NormalizedCommandStatus(
    val status: String,
    val rawStatus: String,
    val message: String
)

/** Per-action limits. Only an explicit refusal without a command ID may be retried. */
class ControlDispatchPolicy internal constructor(
    val busyRetries: Int,
    val retryDelayMs: Long,
    val stopReason: (waitMs: Long) -> String?,
    val preferredServiceId: String = "",
    internal val engineReceipt: EngineStartReceipt? = null,
    internal val onEngineDispatch: (Long) -> Unit = {},
    internal val onEngineStartResponse: (Long?) -> Unit = {},
    internal val onEngineInvalidated: () -> Unit = {},
    val onWait: (attempt: Int) -> Unit = {}
) {
    fun checkBeforeDispatch() {
        stopReason(0L)?.let { error(it) }
    }
}

class RemoteControlEngine(
    private val gricApiClient: GricApiClient,
    private val clock: Clock = Clock.system(LynkCoClock.CHINA_ZONE),
    private val sleepFn: suspend (Long) -> Unit = { delay(it) }
) {

    suspend fun execute(
        gricSecret: String,
        action: String,
        params: Map<String, Any?> = emptyMap(),
        pinCode: String = "",
        lynkcoAppsecret: String = "",
        vehicle: GricVehicleSummary? = null,
        pollResult: Boolean = true,
        pollAttempts: Int = 5,
        pollIntervalMs: Long = 800L,
        dispatchPolicy: ControlDispatchPolicy? = null
    ): RemoteControlResult {
        val normalizedParams = validateParams(action, params)
        val meta = REMOTE_CONTROL_ACTIONS.getValue(action)
        val cleanedPin = pinCode.trim()
        if (cleanedPin.isNotEmpty()) {
            SecretMasker.register(cleanedPin)
        }

        val executedAtIso = DateTimeFormatter.ISO_OFFSET_DATE_TIME
            .withZone(LynkCoClock.CHINA_ZONE)
            .format(clock.instant())
        val pollHistory = mutableListOf<RemoteControlPollAttempt>()
        var carVin = vehicle?.vin.orEmpty()
        var serviceId = ""
        var sessionId = ""
        var engineWriteStarted = false

        return try {
            if (isEngineControl(action)) {
                check(vehicle != null && vehicle.vin.isNotBlank() && dispatchPolicy?.busyRetries == 0) {
                    "发动机控制需要对当前车辆单独确认"
                }
            }
            val chosen = if (vehicle != null && vehicle.vin.isNotBlank()) {
                vehicle
            } else {
                val session = gricApiClient.bootstrapSession(gricSecret.trim(), lynkcoAppsecret)
                session.selectedVehicle
            }
            if (chosen == null || chosen.vin.isBlank()) {
                return RemoteControlResult(
                    ok = false,
                    action = action,
                    actionLabel = meta.label,
                    serviceId = "",
                    sessionId = "",
                    commandStatus = "failed",
                    message = "未查询到绑定车辆，无法执行远程车控。",
                    vin = "",
                    executedAtIso = executedAtIso,
                    pollHistory = emptyList()
                )
            }
            carVin = chosen.vin

            val preferred = dispatchPolicy?.preferredServiceId.orEmpty()
            val candidates = buildCandidates(
                action = action,
                normalizedParams = normalizedParams,
                tspPlatform = chosen.tspPlatform,
                tboxPlatform = chosen.tboxPlatform,
                pinCode = cleanedPin
            ).let { all ->
                // Keep the original candidate order for ties, and only prefer a service
                // that was accepted by this vehicle in this specific departure sequence.
                if (preferred.isBlank()) all else all.sortedBy { it.serviceId != preferred }
            }

            var busyRetries = 0
            val triedSids = mutableListOf<String>()
            val triedPairs = mutableListOf<String>()
            var sendResp: GricApiResponse? = null

            for ((idx, cand) in candidates.withIndex()) {
                serviceId = cand.serviceId
                if (cand.serviceId !in triedSids) {
                    triedSids.add(cand.serviceId)
                }
                suspend fun send() = if (isEngineControl(action)) {
                    val policy = checkNotNull(dispatchPolicy)
                    gricApiClient.sendEngineControl(
                        chosen.vin, action, cand.body, gricSecret.trim(), lynkcoAppsecret, policy
                    ) { engineWriteStarted = true }
                } else gricApiClient.sendRemoteControlRequest(
                    vehicle = chosen,
                    endpointPath = cand.endpoint,
                    payload = cand.body,
                    gricSecret = gricSecret.trim(),
                    lynkcoAppsecret = lynkcoAppsecret,
                    beforeDispatch = dispatchPolicy?.let { it::checkBeforeDispatch }
                )
                var resp = send()
                // The budget belongs to the action, not to each protocol variant.
                // Never resubmit a timeout, a transport error or a command with a receipt.
                while (dispatchPolicy != null && busyRetries < dispatchPolicy.busyRetries &&
                    isBusyRejection(resp)
                ) {
                    dispatchPolicy.stopReason(dispatchPolicy.retryDelayMs)?.let { error(it) }
                    busyRetries++
                    dispatchPolicy.onWait(busyRetries)
                    sleepFn(dispatchPolicy.retryDelayMs)
                    resp = send()
                }
                sendResp = resp
                if (isEngineControl(action) && resp.httpStatus !in 200..299) {
                    error("发动机控制未收到有效响应")
                }
                if (resp.isOk()) {
                    break
                }
                val pair = "${cand.serviceId}:${resp.codeStr.ifEmpty { "ERR" }}"
                if (pair !in triedPairs) {
                    triedPairs.add(pair)
                }
                if (idx + 1 < candidates.size && isSyncDispatchRejection(resp)) {
                    continue
                }
                break
            }

            if (sendResp == null || !sendResp.isOk()) {
                val ec = sendResp?.codeStr.orEmpty()
                val em = sendResp?.message.orEmpty()
                var baseErr = when {
                    ec.isNotEmpty() && em.isNotEmpty() -> "$ec: $em"
                    em.isNotEmpty() -> em
                    ec.isNotEmpty() -> ec
                    else -> "远程车控指令下发失败"
                }
                if (sendResp != null && busyRetries > 0 && isBusyRejection(sendResp)) {
                    baseErr = "车辆仍忙（${ec.ifBlank { "指令执行中" }}），已重试 $busyRetries 次，未受理。请稍后核对车况"
                } else if (triedSids.size > 1) {
                    baseErr = "$baseErr（已依次尝试 ${triedPairs.joinToString(" / ")}）"
                }
                return RemoteControlResult(
                    ok = false,
                    action = action,
                    actionLabel = meta.label,
                    serviceId = serviceId,
                    sessionId = "",
                    commandStatus = "failed",
                    message = redactPin(baseErr, cleanedPin).take(240),
                    vin = carVin,
                    executedAtIso = executedAtIso,
                    pollHistory = emptyList()
                )
            }

            sessionId = dispatchReference(sendResp)
            val immediate = normalizeCommandStatus(sendResp).forAction(action, sendResp, carVin)
            if (sendResp.dataElement == JsonPrimitive(false) ||
                (sendResp.dataElement is JsonObject && immediate.status in setOf("failed", "timeout"))
            ) {
                return RemoteControlResult(
                    ok = false, action = action, actionLabel = meta.label, serviceId = serviceId,
                    sessionId = sessionId, commandStatus = if (immediate.status == "timeout") "timeout" else "failed",
                    message = redactPin(immediate.message.ifBlank { sendResp.message }.ifBlank { "${meta.label}未执行" }, cleanedPin).take(180),
                    vin = carVin, executedAtIso = executedAtIso
                )
            }
            val completed = sendResp.dataElement is JsonObject && immediate.status == "success"
            if (isEngineControl(action) && !completed && sessionId.isBlank()) {
                error("没有可核实的发动机控制回执")
            }
            var commandStatus = if (completed) "success" else "submitted"
            var message = if (completed) immediate.message.ifBlank { "${meta.label}执行成功" } else "${meta.label}指令已下发"
            var cmdOk = true

            val attempts = pollAttempts.coerceAtLeast(0)
            val interval = pollIntervalMs.coerceAtLeast(0L)
            if (!completed && pollResult && sessionId.isNotEmpty() && attempts > 0) {
                commandStatus = "processing"
                for (attempt in 1..attempts) {
                    if (attempt > 1 && interval > 0L) {
                        sleepFn(interval)
                    }
                    val polled = try {
                        val pollResp = gricApiClient.queryRemoteControlProcessResult(
                            vehicle = chosen,
                            sessionId = sessionId,
                            gricSecret = gricSecret.trim(),
                            lynkcoAppsecret = lynkcoAppsecret
                        )
                        normalizePoll(pollResp).forAction(action, pollResp, carVin, sessionId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (exc: Exception) {
                        NormalizedCommandStatus(
                            status = "processing",
                            rawStatus = "poll_error",
                            message = redactPin(exc.message ?: exc.toString(), cleanedPin).take(140)
                        )
                    }
                    pollHistory.add(
                        RemoteControlPollAttempt(
                            attempt = attempt,
                            status = polled.status,
                            rawStatus = polled.rawStatus,
                            message = redactPin(polled.message, cleanedPin).take(140)
                        )
                    )
                    commandStatus = polled.status
                    when (polled.status) {
                        "success" -> {
                            cmdOk = true
                            message = redactPin(polled.message, cleanedPin).ifEmpty { "${meta.label}执行成功" }
                            break
                        }
                        "failed" -> {
                            cmdOk = false
                            message = redactPin(polled.message, cleanedPin).ifEmpty { "${meta.label}执行失败" }
                            break
                        }
                        "timeout" -> {
                            cmdOk = false
                            message = redactPin(polled.message, cleanedPin).ifEmpty { "${meta.label}执行超时" }
                            break
                        }
                        else -> {
                            message = redactPin(polled.message, cleanedPin).ifEmpty { "${meta.label}指令处理中" }
                        }
                    }
                }
            }

            RemoteControlResult(
                ok = cmdOk,
                action = action,
                actionLabel = meta.label,
                serviceId = serviceId,
                sessionId = sessionId,
                commandStatus = commandStatus,
                message = redactPin(message, cleanedPin).take(180),
                vin = carVin,
                executedAtIso = executedAtIso,
                pollHistory = pollHistory
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exc: Exception) {
            RemoteControlResult(
                ok = false,
                action = action,
                actionLabel = meta.label,
                serviceId = serviceId,
                sessionId = sessionId,
                commandStatus = if (engineWriteStarted) "unconfirmed" else "failed",
                message = if (engineWriteStarted) "${meta.label}结果未知，请核对原车状态，勿重复操作"
                    else redactPin(exc.message ?: exc.toString(), cleanedPin).take(180),
                vin = carVin,
                executedAtIso = executedAtIso,
                pollHistory = pollHistory
            )
        }
    }

    suspend fun pollStatus(
        gricSecret: String,
        sessionId: String,
        lynkcoAppsecret: String = "",
        vehicle: GricVehicleSummary? = null,
        action: String = ""
    ): RemoteControlResult {
        val cleanedSid = sessionId.trim()
        require(cleanedSid.isNotEmpty()) { "sessionId 不能为空" }
        val checkedAtIso = DateTimeFormatter.ISO_OFFSET_DATE_TIME
            .withZone(LynkCoClock.CHINA_ZONE)
            .format(clock.instant())
        var carVin = vehicle?.vin.orEmpty()

        return try {
            val chosen = if (vehicle != null && vehicle.vin.isNotBlank()) {
                vehicle
            } else {
                gricApiClient.bootstrapSession(gricSecret.trim(), lynkcoAppsecret).selectedVehicle
            }
            if (chosen == null || chosen.vin.isBlank()) {
                return RemoteControlResult(
                    ok = false,
                    sessionId = cleanedSid,
                    commandStatus = "failed",
                    message = "未查询到绑定车辆",
                    executedAtIso = checkedAtIso
                )
            }
            carVin = chosen.vin
            val pollResp = gricApiClient.queryRemoteControlProcessResult(
                vehicle = chosen,
                sessionId = cleanedSid,
                gricSecret = gricSecret.trim(),
                lynkcoAppsecret = lynkcoAppsecret
            )
            val polled = normalizePoll(pollResp).forAction(action, pollResp, carVin, cleanedSid)
            val cmdOk = polled.status == "success" || polled.status == "processing"
            val msg = when (polled.status) {
                "success" -> polled.message.ifEmpty { "指令执行成功" }
                "processing" -> polled.message.ifEmpty { "指令处理中" }
                "timeout" -> polled.message.ifEmpty { "指令执行超时" }
                else -> polled.message.ifEmpty { "指令执行失败" }
            }
            RemoteControlResult(
                ok = cmdOk,
                sessionId = cleanedSid,
                commandStatus = polled.status,
                message = SecretMasker.redact(msg).take(180),
                vin = carVin,
                executedAtIso = checkedAtIso,
                pollHistory = listOf(
                    RemoteControlPollAttempt(
                        attempt = 1,
                        status = polled.status,
                        rawStatus = polled.rawStatus,
                        message = SecretMasker.redact(polled.message).take(140)
                    )
                )
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exc: java.io.IOException) {
            RemoteControlResult(
                ok = true,
                sessionId = cleanedSid,
                commandStatus = "processing",
                message = "回执查询暂时不可用，可稍后刷新",
                vin = carVin,
                executedAtIso = checkedAtIso
            )
        } catch (exc: Exception) {
            RemoteControlResult(
                ok = false,
                sessionId = cleanedSid,
                commandStatus = "failed",
                message = SecretMasker.redact(exc.message ?: exc.toString()).take(180),
                vin = carVin,
                executedAtIso = checkedAtIso
            )
        }
    }

    companion object {
        val REMOTE_CONTROL_ACTIONS: Map<String, RemoteControlActionSpec> = linkedMapOf(
            ENGINE_START to RemoteControlActionSpec(
                action = ENGINE_START,
                label = "远程启动发动机（测试）",
                category = "engine",
                risk = RemoteControlRisk.HIGH,
                confirmWarning = "测试功能（尚未完成全车型实车验证）：严禁在车库或密闭空间启动，尾气可致一氧化碳中毒。请确认驻车制动已拉起、周围安全。运行时长由原车决定。"
            ),
            ENGINE_STOP to RemoteControlActionSpec(
                action = ENGINE_STOP,
                label = "远程熄火（测试）",
                category = "engine",
                risk = RemoteControlRisk.HIGH,
                confirmWarning = "测试功能（尚未完成全车型实车验证）：将结束本机发起的远程启动，空调等设备可能随之停止。请确认车辆停稳、无人接管，车内无人且无宠物。"
            ),
            "lock_doors" to RemoteControlActionSpec(
                action = "lock_doors",
                label = "远程锁车",
                category = "lock",
                risk = RemoteControlRisk.LOW,
                confirmWarning = "确认向车辆发送远程锁车指令？请确认车内无遗留人员或宠物。"
            ),
            "unlock_doors" to RemoteControlActionSpec(
                action = "unlock_doors",
                label = "远程解锁",
                category = "lock",
                risk = RemoteControlRisk.HIGH,
                confirmWarning = "高风险操作：远程解锁将打开全车门锁！请确认车辆位于安全可控环境且无财物失窃风险。"
            ),
            "find_car_horn_flash" to RemoteControlActionSpec(
                action = "find_car_horn_flash",
                label = "闪灯鸣笛寻车",
                category = "find",
                risk = RemoteControlRisk.LOW,
                confirmWarning = "确认触发车辆闪灯并鸣笛寻车？请注意夜间及禁鸣区域的扰民风险。"
            ),
            "find_car_flash" to RemoteControlActionSpec(
                action = "find_car_flash",
                label = "仅闪灯寻车",
                category = "find",
                risk = RemoteControlRisk.LOW,
                confirmWarning = "确认触发车辆双闪灯光寻车？"
            ),
            "close_windows" to RemoteControlActionSpec(
                action = "close_windows",
                label = "一键关窗",
                category = "window",
                risk = RemoteControlRisk.LOW,
                confirmWarning = "确认向车辆发送远程关窗指令？请确保车窗附近无人员伸手，防止夹伤。"
            ),
            "vent_windows" to RemoteControlActionSpec(
                action = "vent_windows",
                label = "车窗透气",
                category = "window",
                risk = RemoteControlRisk.HIGH,
                confirmWarning = "高风险操作：车窗透气将微降车窗！请确认当前无雨雪天气且车辆停放在安全区域。"
            ),
            "open_windows" to RemoteControlActionSpec(
                action = "open_windows",
                label = "车窗全开",
                category = "window",
                risk = RemoteControlRisk.HIGH,
                confirmWarning = "高风险操作：车窗全开将降下全部车窗！请确认当前无雨雪天气且车辆停放在安全可控区域。"
            ),
            "unlock_trunk" to RemoteControlActionSpec(
                action = "unlock_trunk",
                label = "解锁/开启后备箱",
                category = "lock",
                risk = RemoteControlRisk.HIGH,
                confirmWarning = "高风险操作：远程解锁/开启后备箱可能导致车内物品暴露或碰撞上方障碍物！请确认周边安全。"
            ),
            "lock_trunk" to RemoteControlActionSpec(
                action = "lock_trunk",
                label = "锁闭后备箱",
                category = "lock",
                risk = RemoteControlRisk.MEDIUM,
                confirmWarning = "确认向车辆发送远程锁闭后备箱指令？请确认后备箱盖周围无人员或障碍物。"
            ),
            "climate_start" to RemoteControlActionSpec(
                action = "climate_start",
                label = "启动远程空调",
                category = "climate",
                risk = RemoteControlRisk.MEDIUM,
                confirmWarning = "确认启动远程空调？将消耗动力电池电量，请确保车辆未停放在密闭无通风环境。",
                paramsSchema = listOf(
                    RemoteControlParamSpec("temperature", "number", min = 15.5, max = 30.0, defaultValue = "22.0", unit = "°C"),
                    RemoteControlParamSpec("durationMin", "integer", min = 5.0, max = 30.0, defaultValue = "15", unit = "min")
                )
            ),
            "climate_stop" to RemoteControlActionSpec(
                action = "climate_stop",
                label = "关闭远程空调",
                category = "climate",
                risk = RemoteControlRisk.LOW,
                confirmWarning = "确认关闭远程空调？"
            ),
            "seat_heat" to RemoteControlActionSpec(
                action = "seat_heat",
                label = "座椅加热",
                category = "climate",
                risk = RemoteControlRisk.MEDIUM,
                confirmWarning = "确认调节远程座椅加热？开启加热将消耗车辆电能，请确认座椅上无易燃或热敏物品。",
                paramsSchema = listOf(
                    RemoteControlParamSpec("seat", "string", enumValues = listOf("driver", "passenger"), defaultValue = "driver"),
                    RemoteControlParamSpec("level", "integer", min = 0.0, max = 3.0, defaultValue = "2"),
                    RemoteControlParamSpec("durationMin", "integer", min = 5.0, max = 30.0, defaultValue = "15", unit = "min")
                )
            ),
            "steering_heat" to RemoteControlActionSpec(
                action = "steering_heat",
                label = "方向盘加热",
                category = "climate",
                risk = RemoteControlRisk.MEDIUM,
                confirmWarning = "确认开启/关闭远程方向盘加热？开启加热将消耗车辆电能。",
                paramsSchema = listOf(
                    RemoteControlParamSpec("enable", "boolean", defaultValue = "true"),
                    RemoteControlParamSpec("durationMin", "integer", min = 5.0, max = 30.0, defaultValue = "15", unit = "min")
                )
            ),
            "seat_ventilation" to RemoteControlActionSpec(
                action = "seat_ventilation",
                label = "座椅通风",
                category = "climate",
                risk = RemoteControlRisk.MEDIUM,
                confirmWarning = "确认调节远程座椅通风？开启通风将消耗车辆电能（档位选 0 可关闭）。",
                paramsSchema = listOf(
                    RemoteControlParamSpec("seat", "string", enumValues = listOf("driver", "passenger"), defaultValue = "driver"),
                    RemoteControlParamSpec("level", "integer", min = 0.0, max = 3.0, defaultValue = "2"),
                    RemoteControlParamSpec("durationMin", "integer", min = 5.0, max = 30.0, defaultValue = "15", unit = "min")
                )
            ),
            "cabin_ventilation" to RemoteControlActionSpec(
                action = "cabin_ventilation",
                label = "座舱通风",
                category = "climate",
                risk = RemoteControlRisk.MEDIUM,
                confirmWarning = "确认开启/关闭远程座舱通风换气？开启将消耗车辆电能。",
                paramsSchema = listOf(
                    RemoteControlParamSpec("enable", "boolean", defaultValue = "true"),
                    RemoteControlParamSpec("durationMin", "integer", min = 5.0, max = 30.0, defaultValue = "15", unit = "min")
                )
            ),
            "defrost" to RemoteControlActionSpec(
                action = "defrost",
                label = "前风挡除霜",
                category = "climate",
                risk = RemoteControlRisk.MEDIUM,
                confirmWarning = "确认开启/关闭远程前风挡除霜除雾？开启将消耗动力电池电量。",
                paramsSchema = listOf(
                    RemoteControlParamSpec("enable", "boolean", defaultValue = "true"),
                    RemoteControlParamSpec("durationMin", "integer", min = 5.0, max = 30.0, defaultValue = "15", unit = "min")
                )
            ),
            "rapid_warm" to RemoteControlActionSpec(
                action = "rapid_warm",
                label = "极速升温",
                category = "climate",
                risk = RemoteControlRisk.MEDIUM,
                confirmWarning = "确认开启/关闭极速升温？高功率制热将较快消耗动力电池电量，请确保车辆未停放在密闭无通风环境。",
                paramsSchema = listOf(
                    RemoteControlParamSpec("enable", "boolean", defaultValue = "true"),
                    RemoteControlParamSpec("durationMin", "integer", min = 5.0, max = 30.0, defaultValue = "15", unit = "min")
                )
            ),
            "rapid_cool" to RemoteControlActionSpec(
                action = "rapid_cool",
                label = "极速降温",
                category = "climate",
                risk = RemoteControlRisk.MEDIUM,
                confirmWarning = "确认开启/关闭极速降温？高功率制冷将较快消耗动力电池电量，请确保车辆未停放在密闭无通风环境。",
                paramsSchema = listOf(
                    RemoteControlParamSpec("enable", "boolean", defaultValue = "true"),
                    RemoteControlParamSpec("durationMin", "integer", min = 5.0, max = 30.0, defaultValue = "15", unit = "min")
                )
            ),
            "charge_start" to RemoteControlActionSpec(
                action = "charge_start",
                label = "立即开始充电",
                category = "charge",
                risk = RemoteControlRisk.MEDIUM,
                confirmWarning = "确认发送立即开始充电指令？请确认充电枪已可靠插接且周边充电环境安全。"
            ),
            "charge_stop" to RemoteControlActionSpec(
                action = "charge_stop",
                label = "立即停止充电",
                category = "charge",
                risk = RemoteControlRisk.MEDIUM,
                confirmWarning = "确认发送立即停止充电指令？"
            ),
            "health_charge_start" to RemoteControlActionSpec(
                action = "health_charge_start",
                label = "开启健康充电",
                category = "charge",
                risk = RemoteControlRisk.LOW,
                confirmWarning = "确认开启健康充电模式以延长动力电池寿命？"
            ),
            "health_charge_stop" to RemoteControlActionSpec(
                action = "health_charge_stop",
                label = "关闭健康充电",
                category = "charge",
                risk = RemoteControlRisk.LOW,
                confirmWarning = "确认关闭健康充电模式？"
            ),
            "charge_target_soc" to RemoteControlActionSpec(
                action = "charge_target_soc",
                label = "设置充电目标上限",
                category = "charge",
                risk = RemoteControlRisk.LOW,
                confirmWarning = "确认修改车辆充电目标电量上限（SOC）？",
                paramsSchema = listOf(
                    RemoteControlParamSpec("soc", "integer", min = 50.0, max = 100.0, defaultValue = "90", unit = "%")
                )
            )
        )

        fun listActions(): List<RemoteControlActionSpec> = REMOTE_CONTROL_ACTIONS.values.toList()

        fun validateParams(action: String, params: Map<String, Any?> = emptyMap()): Map<String, Any> {
            require(action in REMOTE_CONTROL_ACTIONS) { "不支持的远程车控动作: $action" }
            val out = linkedMapOf<String, Any>()
            when (action) {
                ENGINE_START, ENGINE_STOP -> require(params.isEmpty()) { "发动机控制不接受自定义参数" }
                "climate_start" -> {
                    val tempRaw = params["temperature"] ?: 22.0
                    val durRaw = params["durationMin"] ?: params["duration_min"] ?: 15
                    out["temperature"] = parseStrictDouble(tempRaw, "temperature", 15.5, 30.0)
                    out["durationMin"] = parseStrictInt(durRaw, "durationMin", 5, 30)
                }
                "seat_heat", "seat_ventilation" -> {
                    val seatRaw = params["seat"] ?: "driver"
                    require(seatRaw is String && seatRaw.trim() in setOf("driver", "passenger")) {
                        "参数 seat 仅支持 'driver' 或 'passenger': $seatRaw"
                    }
                    val levelRaw = params["level"] ?: 2
                    val durRaw = params["durationMin"] ?: params["duration_min"] ?: 15
                    out["seat"] = seatRaw.trim()
                    out["level"] = parseStrictInt(levelRaw, "level", 0, 3)
                    out["durationMin"] = parseStrictInt(durRaw, "durationMin", 5, 30)
                }
                "steering_heat", "cabin_ventilation", "defrost", "rapid_warm", "rapid_cool" -> {
                    val enableRaw = params["enable"] ?: true
                    require(enableRaw is Boolean) { "参数 enable 必须为布尔值: $enableRaw" }
                    val durRaw = params["durationMin"] ?: params["duration_min"] ?: 15
                    out["enable"] = enableRaw
                    out["durationMin"] = parseStrictInt(durRaw, "durationMin", 5, 30)
                }
                "charge_target_soc" -> {
                    val socRaw = params["soc"] ?: 90
                    val parsed = parseStrictInt(socRaw, "soc", 50, 100)
                    val snapped = ((parsed + 2) / 5) * 5
                    out["soc"] = snapped.coerceIn(50, 100)
                }
            }
            return out
        }

        fun buildCandidates(
            action: String,
            normalizedParams: Map<String, Any>,
            tspPlatform: String = "2",
            tboxPlatform: String = "",
            pinCode: String = ""
        ): List<RemoteControlCandidate> {
            val isV3 = tspPlatform.trim().ifEmpty { "2" } !in setOf("1", "2")
            val cleanedPin = pinCode.trim()
            if (cleanedPin.isNotEmpty()) {
                SecretMasker.register(cleanedPin)
            }

            fun pack(
                endpoint: String,
                command: String,
                serviceId: String,
                serviceParams: List<Pair<String, Any>>,
                settingDuration: Int? = null
            ): RemoteControlCandidate {
                val body = buildJsonObject {
                    put("command", command)
                    put("serviceId", serviceId)
                    putJsonObject("setting") {
                        if (settingDuration != null) {
                            putJsonObject("operationScheduling") {
                                put("duration", settingDuration)
                            }
                        }
                        putJsonArray("serviceParameters") {
                            for ((k, v) in serviceParams) {
                                addJsonObject {
                                    put("key", k)
                                    when (v) {
                                        is Boolean -> put("value", v)
                                        is Int -> put("value", v)
                                        is Long -> put("value", v)
                                        is Double -> put("value", v)
                                        else -> put("value", v.toString())
                                    }
                                }
                            }
                        }
                    }
                    if (cleanedPin.isNotEmpty()) {
                        put("pinCode", cleanedPin)
                    }
                }
                return RemoteControlCandidate(endpoint, serviceId, body)
            }

            val (rceFirst, rceSecond) = if (tboxPlatform.trim() == "0") {
                "RCE_2" to "RCE"
            } else {
                "RCE" to "RCE_2"
            }

            return when (action) {
                // QuickControlParams.getRemoteStartEngineReq(OPEN_ENGINE / CLOSE_ENGINE).
                ENGINE_START, ENGINE_STOP -> listOf(
                    pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, if (action == ENGINE_START) "start" else "stop",
                        "RES", listOf("engStrtType" to "1"))
                )
                "lock_doors" -> listOf(
                    pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "start", "RDL", listOf("door" to "all"))
                )
                "unlock_doors" -> listOf(
                    pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "stop", "RDU", listOf("door" to "all"))
                )
                "find_car_horn_flash" -> listOf(
                    pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "start", "RHL", listOf("rhl" to "horn-light-flash"))
                )
                "find_car_flash" -> listOf(
                    pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "start", "RHL", listOf("rhl" to "light-flash"))
                )
                "close_windows" -> listOf(
                    pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "stop", "RWS", listOf("target" to "window"))
                )
                "vent_windows" -> listOf(
                    pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "start", "RWS", listOf("target" to "ventilate"))
                )
                "open_windows" -> listOf(
                    pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "start", "RWS", listOf("target" to "window"))
                )
                "unlock_trunk" -> {
                    val sid = if (isV3) "RDU" else "RTU"
                    listOf(pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "start", sid, listOf("target" to "trunk")))
                }
                "lock_trunk" -> {
                    if (isV3) {
                        listOf(pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "start", "RDL", listOf("door" to "all")))
                    } else {
                        listOf(pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "start", "RTL", listOf("target" to "trunk")))
                    }
                }
                "climate_start" -> {
                    val duration = normalizedParams["durationMin"] as Int
                    val temp = normalizedParams["temperature"] as Double
                    val tempStr = String.format(Locale.US, "%.1f", temp)
                    val zafStd = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "S0",
                        "ZAF",
                        listOf("AC" to true, "AC.temp" to tempStr, "AC.duration" to duration)
                    )
                    val rce1 = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "start",
                        rceFirst,
                        listOf("rce.conditioner" to "1", "rce.temp" to tempStr),
                        duration
                    )
                    val rce2 = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "start",
                        rceSecond,
                        listOf("rce.conditioner" to "1", "rce.temp" to tempStr),
                        duration
                    )
                    val rcc = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "start",
                        "RCC",
                        listOf("rcc.conditioner" to "1", "rcc.temp" to tempStr),
                        duration
                    )
                    if (isV3) listOf(zafStd, rce1, rce2, rcc) else listOf(rce1, rce2, rcc, zafStd)
                }
                "climate_stop" -> {
                    val zafStop = pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "S0", "ZAF", listOf("AC" to false))
                    val rce1Stop = pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "stop", rceFirst, listOf("rce.conditioner" to "1"))
                    val rce1StopFull = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "stop",
                        rceFirst,
                        listOf("rce.conditioner" to "1", "rce.temp" to "22.0"),
                        0
                    )
                    val rce2Stop = pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "stop", rceSecond, listOf("rce.conditioner" to "1"))
                    val rce2StopFull = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "stop",
                        rceSecond,
                        listOf("rce.conditioner" to "1", "rce.temp" to "22.0"),
                        0
                    )
                    val rccStop = pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "stop", "RCC", listOf("rcc.conditioner" to "1"))
                    if (isV3) {
                        listOf(zafStop, rce1Stop, rce1StopFull, rce2Stop, rce2StopFull, rccStop)
                    } else {
                        listOf(rce1Stop, rce1StopFull, rce2Stop, rce2StopFull, rccStop, zafStop)
                    }
                }
                "seat_heat" -> {
                    val level = normalizedParams["level"] as Int
                    val duration = normalizedParams["durationMin"] as Int
                    val seat = normalizedParams["seat"] as String
                    val seatCode = if (seat == "driver") "11" else "19"
                    val seatPos = if (seat == "driver") "front-left" else "front-right"
                    val levelWord = when (level) {
                        0 -> "off"
                        1 -> "low"
                        2 -> "middle"
                        3 -> "high"
                        else -> "middle"
                    }
                    val zafSp = if (level > 0) {
                        listOf("SH.$seatCode" to true, "SH.$seatCode.level" to level.toString(), "SH.$seatCode.duration" to duration)
                    } else {
                        listOf("SH.$seatCode" to false)
                    }
                    val zafSeat = pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "S0", "ZAF", zafSp)
                    val cmd = if (level > 0) "start" else "stop"
                    val sched = if (level > 0) duration else null

                    val rce1Code = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceFirst,
                        listOf("rce.conditioner" to "3", "rce.heat.$seatCode" to level.toString()),
                        sched
                    )
                    val rce1CodeStop0 = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "stop",
                        rceFirst,
                        listOf("rce.conditioner" to "3", "rce.heat.$seatCode" to "0"),
                        0
                    )
                    val rce1Pos = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceFirst,
                        listOf("rce.conditioner" to "3", "rce.level" to level.toString(), "rce.heat" to seatPos),
                        sched
                    )
                    val rce1PosStop0 = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "stop",
                        rceFirst,
                        listOf("rce.conditioner" to "3", "rce.level" to "0", "rce.heat" to seatPos),
                        0
                    )
                    val rce2Code = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceSecond,
                        listOf("rce.conditioner" to "3", "rce.heat.$seatCode" to level.toString()),
                        sched
                    )
                    val rce2Pos = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceSecond,
                        listOf("rce.conditioner" to "3", "rce.level" to level.toString(), "rce.heat" to seatPos),
                        sched
                    )
                    val rshGeea10 = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RSH",
                        listOf("rce.conditioner" to "3", "rce.level" to level.toString(), "rce.heat" to seatPos),
                        sched
                    )
                    val rshPos = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RSH",
                        listOf("rsh.seat" to seatPos, "rsh.level" to level.toString()),
                        sched
                    )
                    val rshPosWord = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RSH",
                        listOf("rsh.seat" to seatPos, "rsh.level" to levelWord),
                        sched
                    )
                    val rccPos = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RCC",
                        listOf("rcc.target" to seatPos, "rcc.level" to level.toString()),
                        sched
                    )
                    val rshLegacy = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RSH",
                        listOf("rsh.seat" to seat, "rsh.level" to level.toString()),
                        sched
                    )

                    val rceFallbacks = buildList {
                        add(rce1Code)
                        if (level == 0) add(rce1CodeStop0)
                        add(rce1Pos)
                        if (level == 0) add(rce1PosStop0)
                        add(rce2Code)
                        add(rce2Pos)
                        add(rshGeea10)
                        add(rshPos)
                        add(rshPosWord)
                        add(rccPos)
                    }
                    if (isV3) {
                        listOf(zafSeat) + rceFallbacks + listOf(rshLegacy)
                    } else {
                        listOf(rshLegacy) + rceFallbacks + listOf(zafSeat)
                    }
                }
                "steering_heat" -> {
                    val enable = normalizedParams["enable"] as Boolean
                    val duration = normalizedParams["durationMin"] as Int
                    val zafSwList = if (enable) {
                        listOf(
                            pack(
                                GricApiClient.EP_GRIC_REMOTE_CONTROL,
                                "S0",
                                "ZAF",
                                listOf("SW" to true, "SW.duration" to duration)
                            ),
                            pack(
                                GricApiClient.EP_GRIC_REMOTE_CONTROL,
                                "S0",
                                "ZAF",
                                listOf("SW" to true, "SW.level" to "3", "SW.duration" to duration)
                            )
                        )
                    } else {
                        listOf(pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "S0", "ZAF", listOf("SW" to false)))
                    }
                    val cmd = if (enable) "start" else "stop"
                    val sched = if (enable) duration else null
                    val levelVal = if (enable) "3" else "0"
                    val heatFlag = if (enable) "1" else "0"

                    val rce1Official = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceFirst,
                        listOf("rce.conditioner" to "5", "rce.heat" to "steering_wheel"),
                        sched
                    )
                    val rce1OfficialStop0 = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "stop",
                        rceFirst,
                        listOf("rce.conditioner" to "5", "rce.heat" to "steering_wheel"),
                        0
                    )
                    val rce2Official = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceSecond,
                        listOf("rce.conditioner" to "5", "rce.heat" to "steering_wheel"),
                        sched
                    )
                    val rccTargetLvl = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RCC",
                        listOf("rcc.target" to "steering_wheel", "rcc.level" to levelVal),
                        sched
                    )
                    val rccAliasLvl = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RCC",
                        listOf("rcc.target" to "steer_wheel", "rcc.level" to levelVal),
                        sched
                    )
                    val rccSwTarget = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RCC",
                        listOf("rcc.target" to "steering_wheel", "rcc.heat" to heatFlag),
                        sched
                    )
                    val rccSwHeat = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RCC",
                        listOf("rcc.heat" to "steering_wheel", "rcc.level" to levelVal),
                        sched
                    )
                    val rwrEmpty = pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, cmd, "RWR", emptyList(), sched)
                    val rwrHeat = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RWR",
                        listOf("rce.heat" to "steering_wheel"),
                        sched
                    )
                    val rccLegacy = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RCC",
                        listOf("rcc.target" to "steering", "rcc.heat" to heatFlag),
                        sched
                    )
                    val swFallbacks = buildList {
                        add(rce1Official)
                        if (!enable) add(rce1OfficialStop0)
                        add(rce2Official)
                        add(rccTargetLvl)
                        add(rccAliasLvl)
                        add(rccSwTarget)
                        add(rccSwHeat)
                        add(rwrEmpty)
                        add(rwrHeat)
                    }
                    if (isV3) zafSwList + swFallbacks else listOf(rccLegacy) + swFallbacks + zafSwList
                }
                "seat_ventilation" -> {
                    val level = normalizedParams["level"] as Int
                    val duration = normalizedParams["durationMin"] as Int
                    val seat = normalizedParams["seat"] as String
                    val seatCode = if (seat == "driver") "11" else "19"
                    val seatPos = if (seat == "driver") "front-left" else "front-right"
                    val zafSp = if (level > 0) {
                        listOf("SV.$seatCode" to true, "SV.$seatCode.level" to level.toString(), "SV.$seatCode.duration" to duration)
                    } else {
                        listOf("SV.$seatCode" to false)
                    }
                    val zafSv = pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "S0", "ZAF", zafSp)
                    val cmd = if (level > 0) "start" else "stop"
                    val sched = if (level > 0) duration else null

                    val rce1Code = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceFirst,
                        listOf("rce.conditioner" to "4", "rce.ventilation.$seatCode" to level.toString()),
                        sched
                    )
                    val rce1CodeStop0 = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "stop",
                        rceFirst,
                        listOf("rce.conditioner" to "4", "rce.ventilation.$seatCode" to "0"),
                        0
                    )
                    val rce1Pos = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceFirst,
                        listOf("rce.conditioner" to "4", "rce.level" to level.toString(), "rce.ventilation" to seatPos),
                        sched
                    )
                    val rce1PosStop0 = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "stop",
                        rceFirst,
                        listOf("rce.conditioner" to "4", "rce.level" to "0", "rce.ventilation" to seatPos),
                        0
                    )
                    val rce2Code = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceSecond,
                        listOf("rce.conditioner" to "4", "rce.ventilation.$seatCode" to level.toString()),
                        sched
                    )
                    val rce2Pos = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceSecond,
                        listOf("rce.conditioner" to "4", "rce.level" to level.toString(), "rce.ventilation" to seatPos),
                        sched
                    )
                    val rsvGeea10 = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RSV",
                        listOf("rce.conditioner" to "4", "rce.level" to level.toString(), "rce.ventilation" to seatPos),
                        sched
                    )
                    val rsvPos = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RSV",
                        listOf("rsv.seat" to seatPos, "rsv.level" to level.toString()),
                        sched
                    )
                    if (isV3) {
                        buildList {
                            add(zafSv)
                            add(rce1Code)
                            if (level == 0) add(rce1CodeStop0)
                            add(rce1Pos)
                            if (level == 0) add(rce1PosStop0)
                            add(rce2Code)
                            add(rce2Pos)
                            add(rsvGeea10)
                            add(rsvPos)
                        }
                    } else {
                        buildList {
                            add(rce1Pos)
                            if (level == 0) add(rce1PosStop0)
                            add(rce1Code)
                            if (level == 0) add(rce1CodeStop0)
                            add(rce2Pos)
                            add(rce2Code)
                            add(rsvGeea10)
                            add(rsvPos)
                            add(zafSv)
                        }
                    }
                }
                "cabin_ventilation" -> {
                    val enable = normalizedParams["enable"] as Boolean
                    val duration = normalizedParams["durationMin"] as Int
                    val zafCvList = if (enable) {
                        listOf(
                            pack(
                                GricApiClient.EP_GRIC_REMOTE_CONTROL,
                                "S0",
                                "ZAF",
                                listOf("CV" to true, "CV.duration" to duration)
                            ),
                            pack(
                                GricApiClient.EP_GRIC_REMOTE_CONTROL,
                                "S0",
                                "ZAF",
                                listOf("CV" to true, "CV.level" to "1", "CV.duration" to duration)
                            )
                        )
                    } else {
                        listOf(pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "S0", "ZAF", listOf("CV" to false)))
                    }
                    val cmd = if (enable) "start" else "stop"
                    val sched = if (enable) duration else null
                    val rce1Cv = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceFirst,
                        listOf("rce.conditioner" to "50", "rce.ventilation" to "cabin"),
                        sched
                    )
                    val rce1CvStop0 = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "stop",
                        rceFirst,
                        listOf("rce.conditioner" to "50", "rce.ventilation" to "cabin"),
                        0
                    )
                    val rccCv = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        "RCC",
                        listOf("rcc.conditioner" to "50", "rcc.ventilation" to "0"),
                        sched
                    )
                    val cvLegacy = buildList {
                        add(rce1Cv)
                        if (!enable) add(rce1CvStop0)
                        add(rccCv)
                    }
                    if (isV3) zafCvList + cvLegacy else cvLegacy + zafCvList
                }
                "defrost" -> {
                    val enable = normalizedParams["enable"] as Boolean
                    val duration = normalizedParams["durationMin"] as Int
                    val zafDf = if (enable) {
                        pack(
                            GricApiClient.EP_GRIC_REMOTE_CONTROL,
                            "S0",
                            "ZAF",
                            listOf("DF" to true, "DF.level" to "2", "DF.duration" to duration)
                        )
                    } else {
                        pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "S0", "ZAF", listOf("DF" to false))
                    }
                    val cmd = if (enable) "start" else "stop"
                    val sched = if (enable) duration else null
                    val rce1Df = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceFirst,
                        listOf("rce.conditioner" to "2"),
                        sched
                    )
                    val rce1DfStop0 = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        "stop",
                        rceFirst,
                        listOf("rce.conditioner" to "2"),
                        0
                    )
                    val rce2Df = pack(
                        GricApiClient.EP_GRIC_REMOTE_CONTROL,
                        cmd,
                        rceSecond,
                        listOf("rce.conditioner" to "2"),
                        sched
                    )
                    val dfLegacy = buildList {
                        add(rce1Df)
                        if (!enable) add(rce1DfStop0)
                        add(rce2Df)
                    }
                    if (isV3) listOf(zafDf) + dfLegacy else dfLegacy + listOf(zafDf)
                }
                "rapid_warm" -> {
                    val enable = normalizedParams["enable"] as Boolean
                    val duration = normalizedParams["durationMin"] as Int
                    val sp = if (enable) {
                        listOf("RW" to true, "RW.duration" to duration)
                    } else {
                        listOf("RW" to false)
                    }
                    listOf(pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "S0", "ZAF", sp))
                }
                "rapid_cool" -> {
                    val enable = normalizedParams["enable"] as Boolean
                    val duration = normalizedParams["durationMin"] as Int
                    val sp = if (enable) {
                        listOf("RC" to true, "RC.duration" to duration)
                    } else {
                        listOf("RC" to false)
                    }
                    listOf(pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "S0", "ZAF", sp))
                }
                "charge_start" -> listOf(
                    pack(GricApiClient.EP_GRIC_CHARGE_CONTROL, "start", "RCS", listOf("rcs.restart" to "1"))
                )
                "charge_stop" -> listOf(
                    pack(GricApiClient.EP_GRIC_CHARGE_CONTROL, "stop", "RCS", listOf("rcs.terminate" to "1"))
                )
                "health_charge_start" -> listOf(
                    pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "start", "RSM", listOf("rsm" to "44"))
                )
                "health_charge_stop" -> listOf(
                    pack(GricApiClient.EP_GRIC_REMOTE_CONTROL, "stop", "RSM", listOf("rsm" to "44"))
                )
                "charge_target_soc" -> {
                    val socVal = normalizedParams["soc"] as Int
                    val socX10 = (socVal * 10).toString()
                    listOf(
                        pack(
                            GricApiClient.EP_GRIC_CHARGE_CONTROL,
                            "start",
                            "RCS",
                            listOf("soc" to socX10, "rcs.setting" to "1", "altCurrent" to "1")
                        ),
                        RemoteControlCandidate(
                            endpoint = GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1,
                            serviceId = "CHARGE_PLAN_V1",
                            body = buildJsonObject {
                                put("bizType", "1")
                                put("command", "start")
                                put("soc", socX10)
                            }
                        )
                    )
                }
                else -> throw IllegalArgumentException("不支持的远程车控动作: $action")
            }
        }

        internal fun dispatchReference(resp: GricApiResponse): String =
            extractSessionId(resp.dataElement as? JsonObject)
                .ifBlank { extractSessionId(resp.json) }
                .ifBlank { extractSessionId(resp.dataElement) }

        internal fun isBusyRejection(resp: GricApiResponse): Boolean =
            isBusyResponse(resp) && dispatchReference(resp).isEmpty()

        internal fun isBusyResponse(resp: GricApiResponse): Boolean {
            if (resp.isOk()) return false
            return resp.codeStr.equals("1000B081", ignoreCase = true) ||
                resp.message.contains("已有指令在执行") ||
                resp.message.contains("已经有指令在执行") ||
                resp.message.contains("指令正在执行") ||
                resp.message.contains("command in progress", ignoreCase = true)
        }

        fun isSyncDispatchRejection(resp: GricApiResponse?): Boolean {
            if (resp == null || resp.isOk() || dispatchReference(resp).isNotEmpty() || isBusyRejection(resp)) return false
            val codeUp = resp.codeStr.uppercase(Locale.US)
            if (codeUp == "500") return resp.message.contains("unsupported", ignoreCase = true) ||
                resp.message.contains("not supported", ignoreCase = true) || resp.message.contains("不支持")
            return codeUp in setOf("1000N001", "00A01", "400", "404") ||
                codeUp.startsWith("1051P") ||
                codeUp.startsWith("1000P")
        }

        // Query errors cannot establish whether a previously accepted command failed.
        // Keep its ID so the next refresh can query the same command.
        private fun normalizePoll(resp: GricApiResponse): NormalizedCommandStatus {
            val result = normalizeCommandStatus(resp)
            fun transient(code: Int?) = code == 408 || code == 429 || code != null && code in 500..599
            if (result.status == "unknown" ||
                !resp.isOk() && (transient(resp.httpStatus) || transient(resp.codeStr.toIntOrNull()))
            ) {
                return NormalizedCommandStatus("processing", result.rawStatus, "本次未查到回执，可稍后刷新")
            }
            return result
        }

        // A finished workflow, or a substring such as "unsuccessful", is not a confirmed start.
        private fun NormalizedCommandStatus.forAction(
            action: String, resp: GricApiResponse, vin: String, sessionId: String? = null
        ): NormalizedCommandStatus {
            if (!isEngineControl(action)) return this
            val data = resp.dataElement as? JsonObject
            val command = if (action == ENGINE_START) "start" else "stop"
            for (part in listOfNotNull(resp.json, data)) {
                fun mismatched(key: String, expected: String) =
                    key in part && firstStr(part, key) != expected
                if (mismatched("vin", vin) || mismatched("serviceId", "RES") ||
                    mismatched("command", command) || (sessionId != null && mismatched("sessionId", sessionId))) {
                    if (sessionId == null) error("回执与本次发动机指令不匹配")
                    return copy(status = "failed", message = "回执与本次发动机指令不匹配，请核对原车状态")
                }
            }
            if (status != "success") return this
            val success = setOf("cmd_success", "success", "succeeded")
            val results = listOf("serviceResult", "result", "cmdResult")
            val states = listOf("commandStatus", "serviceStatus", "processStatus", "status", "state", "cmdStatus")
            val completed = success + setOf("finished", "completed", "serviceprocessingfinished")
            val consistent = data == null || results.all { key ->
                key !in data || firstStr(data, key).lowercase(Locale.US) in success
            } && states.all { key ->
                key !in data || firstStr(data, key).lowercase(Locale.US) in completed
            }
            if (resp.httpStatus in 200..299 && rawStatus.trim().lowercase(Locale.US) in success && consistent) return this
            return copy(status = "processing", message = "尚未确认发动机控制结果，请核实原车状态")
        }

        fun normalizeCommandStatus(resp: GricApiResponse?): NormalizedCommandStatus {
            if (resp == null) {
                return NormalizedCommandStatus("failed", "", "无效的轮询响应")
            }
            if (!resp.isOk()) {
                val msg = SecretMasker.redact(resp.message.ifEmpty { resp.codeStr }.ifEmpty { "指令状态查询失败" }).take(160)
                return NormalizedCommandStatus("failed", resp.codeStr, msg)
            }
            val data = resp.dataElement
            if (data !is JsonObject) {
                val rawVal = (data as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                return NormalizedCommandStatus(classifyStatusToken(rawVal), rawVal, "")
            }

            val serviceStatus = firstStr(
                data,
                "commandStatus", "serviceStatus", "processStatus", "status", "state", "cmdStatus"
            )
            val serviceResult = firstStr(data, "serviceResult", "result", "cmdResult")
            val desc = firstStr(
                data,
                "message", "msg", "desc", "cmdDesc", "CMD_SUCCESS_DESC", "errorMsg"
            )

            // Strict precedence: check terminal serviceResult/result/cmdResult BEFORE commandStatus/serviceStatus
            if (serviceResult.isNotEmpty()) {
                val resNorm = classifyStatusToken(serviceResult)
                if (resNorm == "failed" || resNorm == "timeout" || resNorm == "success") {
                    return NormalizedCommandStatus(resNorm, serviceResult, desc)
                }
            }

            if (serviceStatus.isNotEmpty()) {
                val stNorm = classifyStatusToken(serviceStatus)
                if (stNorm != "unknown") {
                    return NormalizedCommandStatus(stNorm, serviceStatus, desc)
                }
            }

            return NormalizedCommandStatus("processing", serviceStatus.ifEmpty { serviceResult }, desc)
        }

        fun classifyStatusToken(raw: String): String {
            val token = raw.trim().lowercase(Locale.US)
            if (token.isEmpty()) return "unknown"
            if (token in setOf("cmd_timeout", "timeout", "timed_out", "expired", "4") || "timeout" in token) {
                return "timeout"
            }
            if (token in setOf("cmd_fail", "cmd_failed", "fail", "failed", "error", "rejected", "cancelled", "canceled", "3", "-1") ||
                "fail" in token ||
                "error" in token
            ) {
                return "failed"
            }
            if (token in setOf("cmd_success", "success", "succeeded", "serviceprocessingfinished", "finished", "completed", "ok", "2") ||
                "success" in token ||
                "finished" in token
            ) {
                return "success"
            }
            if (token in setOf("serviceprocessingstarted", "processing", "pending", "running", "in_progress", "submitted", "queued", "waiting", "1", "0") ||
                "processing" in token ||
                "pending" in token
            ) {
                return "processing"
            }
            return "unknown"
        }

        internal fun extractSessionId(data: JsonElement?): String {
            if (data is JsonObject) {
                for (k in listOf("sessionId", "eventId", "commandId", "taskId")) {
                    val v = (data[k] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (v.isNotEmpty()) return v
                }
            } else if (data is JsonPrimitive && data.isString) {
                return data.content.trim()
            }
            return ""
        }

        private fun firstStr(obj: JsonObject, vararg keys: String): String {
            for (k in keys) {
                val prim = obj[k] as? JsonPrimitive ?: continue
                if (prim is JsonNull) continue
                if (prim.booleanOrNull != null && !prim.isString) continue
                val s = prim.contentOrNull?.trim().orEmpty()
                if (s.isNotEmpty()) return s
            }
            return ""
        }

        private fun parseStrictDouble(raw: Any, name: String, lo: Double, hi: Double): Double {
            require(raw !is Boolean) { "参数 $name 必须为数值，不能为布尔值" }
            val num = when (raw) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull()
                    ?: throw IllegalArgumentException("参数 $name 必须为有效数值")
                else -> throw IllegalArgumentException("参数 $name 必须为有效数值")
            }
            require(!num.isNaN() && !num.isInfinite() && num in lo..hi) {
                "参数 $name 超出允许范围 [$lo, $hi]: $raw"
            }
            return (num * 10.0).roundToLong() / 10.0
        }

        private fun parseStrictInt(raw: Any, name: String, lo: Int, hi: Int): Int {
            require(raw !is Boolean) { "参数 $name 必须为整数，不能为布尔值" }
            val num = when (raw) {
                is Int -> raw
                is Long -> raw.toInt()
                is Double -> {
                    require(!raw.isNaN() && !raw.isInfinite() && raw % 1.0 == 0.0) {
                        "参数 $name 必须为整数: $raw"
                    }
                    raw.toInt()
                }
                is Float -> {
                    require(!raw.isNaN() && !raw.isInfinite() && raw % 1.0f == 0.0f) {
                        "参数 $name 必须为整数: $raw"
                    }
                    raw.toInt()
                }
                is String -> raw.trim().toIntOrNull()
                    ?: throw IllegalArgumentException("参数 $name 必须为整数: $raw")
                else -> throw IllegalArgumentException("参数 $name 必须为整数: $raw")
            }
            require(num in lo..hi) { "参数 $name 超出允许范围 [$lo, $hi]: $raw" }
            return num
        }

        private fun redactPin(text: String, pinCode: String): String {
            var out = SecretMasker.redact(text)
            if (pinCode.isNotEmpty() && pinCode in out) {
                out = out.replace(pinCode, "***")
            }
            return out
        }
    }
}
