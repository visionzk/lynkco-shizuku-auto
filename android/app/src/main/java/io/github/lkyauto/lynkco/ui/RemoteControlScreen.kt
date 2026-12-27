package io.github.lkyauto.lynkco.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import io.github.lkyauto.lynkco.protocol.BookingChargeConfig
import io.github.lkyauto.lynkco.protocol.DeparturePlanConfig
import io.github.lkyauto.lynkco.protocol.RemoteControlActionSpec
import io.github.lkyauto.lynkco.protocol.RemoteControlAuditEntry
import io.github.lkyauto.lynkco.protocol.RemoteControlEngine
import io.github.lkyauto.lynkco.protocol.RemoteControlRisk
import io.github.lkyauto.lynkco.protocol.RemoteControlUiState
import io.github.lkyauto.lynkco.protocol.ValleyChargeResult
import io.github.lkyauto.lynkco.protocol.VehicleChargingStatus
import io.github.lkyauto.lynkco.protocol.VehicleUiState
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.REMOTE_CONTROL_DISCLAIMER_WAIT_SEC
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private data class PendingHighRiskConfirm(
    val spec: RemoteControlActionSpec,
    val params: Map<String, Any?>,
    val paramSummary: String
)

/**
 * Stage 2 Minimalist Mist Studio `RemoteControlScreen`:
 * - Dual-mode disclaimer gate: `CLOUD_LINKED` enforces 50s reading countdown; `STANDALONE_LOCAL` uses 10s.
 * - Low-risk / comfort actions (flash, honk, lock, close windows, AC, seat heat/vent, steering heat, defrost, charge)
 *   dispatch immediately on 1 tap without modal friction.
 * - High-risk actions (unlock doors, trunk open/unlock, engine, window open/vent) show a Mist Studio confirm dialog
 *   with `BiometricPrompt` fast-path (when enabled & available on `FragmentActivity`) + optional T-Box PIN.
 */
@Composable
fun RemoteControlScreen(
    uiState: UiState,
    rcState: RemoteControlUiState,
    vehicleState: VehicleUiState,
    viewModel: MainViewModel,
    onOpenGricExtract: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    val activity = LocalContext.current as? FragmentActivity
    val cfg = uiState.config
    val isCloudLinked = cfg.connectionMode == ConnectionMode.CLOUD_LINKED

    if (!rcState.disclaimerAccepted) {
        LaunchedEffect(rcState.disclaimerAccepted, cfg.connectionMode) {
            viewModel.startRemoteDisclaimerCountdown()
        }
        RemoteControlDisclaimerGate(
            isCloudLinked = isCloudLinked,
            rcState = rcState,
            onAccept = { viewModel.acceptRemoteDisclaimer() },
            modifier = modifier
        )
        return
    }

    var selectedSubTab by rememberSaveable { mutableIntStateOf(0) }
    var pendingHighRisk by remember { mutableStateOf<PendingHighRiskConfirm?>(null) }
    var pinInput by remember { mutableStateOf("") }
    var manualHighRiskAck by remember { mutableStateOf(false) }

    // Climate deck state
    var climateTemp by rememberSaveable { mutableDoubleStateOf(22.0) }
    var climateDuration by rememberSaveable { mutableIntStateOf(15) }
    var selectedSeat by rememberSaveable { mutableStateOf("driver") }
    var seatLevel by rememberSaveable { mutableIntStateOf(2) }
    var comfortEnable by rememberSaveable { mutableStateOf(true) }

    val vs = vehicleState.snapshot?.gricVehicleStatus
    val isDriving = vs?.security?.isDriving == true
    val isAcOn = vs?.climate?.let {
        it.acOn == true || it.preClimateActive == true || it.rapidCoolActive == true || it.rapidWarmActive == true
    } == true

    val canUseBiometric = remember(cfg.biometricLockEnabled, activity) {
        cfg.biometricLockEnabled && activity != null && BiometricGateHelper.canAuthenticate(activity)
    }

    fun dispatchOrGate(
        spec: RemoteControlActionSpec,
        params: Map<String, Any?> = emptyMap(),
        paramSummary: String = ""
    ) {
        if (isDriving && spec.category in setOf("lock", "window")) {
            viewModel.setBanner("车辆行驶中，已拦截门锁、车窗与尾门指令")
            return
        }
        if (isHighRiskControlAction(spec)) {
            pendingHighRisk = PendingHighRiskConfirm(spec, params, paramSummary)
        } else {
            // 1-tap direct dispatch for low-risk & comfort actions!
            viewModel.executeRemoteControl(
                action = spec.action,
                params = params
            )
        }
    }

    pendingHighRisk?.let { pending ->
        AlertDialog(
            onDismissRequest = {
                pendingHighRisk = null
                pinInput = ""
                manualHighRiskAck = false
            },
            containerColor = colors.sheetBg,
            titleContentColor = colors.ink,
            textContentColor = colors.text,
            title = {
                Text(
                    text = "高风险车控确认 · ${pending.spec.label}",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = pending.spec.confirmWarning.ifBlank {
                            "该物理车控操作将解锁车门、开启尾门或降下车窗，请务必确认车辆周边环境安全且车内无遗留人员/宠物。"
                        },
                        fontSize = 13.sp,
                        color = colors.muted,
                        lineHeight = 19.sp
                    )
                    if (pending.paramSummary.isNotBlank()) {
                        Text(
                            text = pending.paramSummary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            fontFamily = FontFamily.Monospace,
                            color = colors.ink
                        )
                    }
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { pinInput = it.filter(Char::isDigit).take(12) },
                        label = { Text("可选：车控 PIN（仅本次透传，绝不留存）", fontSize = 12.sp) },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (!canUseBiometric) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clickable { manualHighRiskAck = !manualHighRiskAck }
                        ) {
                            Checkbox(
                                checked = manualHighRiskAck,
                                onCheckedChange = { manualHighRiskAck = it }
                            )
                            Text(
                                text = "我已核实车辆安全状态，确认发送此指令",
                                fontSize = 12.sp,
                                color = colors.ink
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (canUseBiometric && activity != null) {
                    Button(
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.ink,
                            contentColor = colors.bgHi
                        ),
                        onClick = {
                            val pinSnap = pinInput
                            BiometricGateHelper.authenticate(
                                activity = activity,
                                title = "确认执行：${pending.spec.label}",
                                subtitle = "验证指纹、面容或锁屏凭据以发送高风险车控指令",
                                onSuccess = {
                                    val target = pending
                                    pendingHighRisk = null
                                    pinInput = ""
                                    manualHighRiskAck = false
                                    viewModel.executeRemoteControl(
                                        action = target.spec.action,
                                        params = target.params,
                                        pinCode = pinSnap
                                    )
                                },
                                onFailure = { err -> viewModel.setBanner(err) }
                            )
                        }
                    ) {
                        Text("生物验证并执行", fontSize = 13.sp)
                    }
                } else {
                    Button(
                        enabled = manualHighRiskAck,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.tail,
                            contentColor = Color.White
                        ),
                        onClick = {
                            val pinSnap = pinInput
                            val target = pending
                            pendingHighRisk = null
                            pinInput = ""
                            manualHighRiskAck = false
                            viewModel.executeRemoteControl(
                                action = target.spec.action,
                                params = target.params,
                                pinCode = pinSnap
                            )
                        }
                    ) {
                        Text("确认执行", fontSize = 13.sp)
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingHighRisk = null
                        pinInput = ""
                        manualHighRiskAck = false
                    }
                ) {
                    Text("取消", color = colors.muted)
                }
            }
        )
    }

    val subTabs = listOf("座舱与安防", "充电管理", "预约出行", "审计记录")

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(horizontal = 24.dp)
            .padding(top = 12.dp)
    ) {
        // 1. Frameless Top Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "远程车控",
                    color = colors.ink,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                val modeDesc = if (isCloudLinked) "云端代理 · 零顶号" else "单机直连"
                Text(
                    text = "$modeDesc · 今日 ${rcState.dailyCountUsed}/${rcState.dailyCountLimit} 次",
                    color = colors.muted,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            Switch(
                checked = rcState.enabledByUser,
                onCheckedChange = { viewModel.setRemoteControlEnabled(it) }
            )
        }

        // Live Cabin / Lock / SOC Whisper Summary Line
        val statusSummary = remember(vs) {
            if (vs == null) {
                ""
            } else {
                buildList {
                    vs.security.centralLocked?.let { add(if (it) "已落锁" else "未落锁") }
                    vs.climate.interiorTempC?.let { add("车内 ${fmtOne(it)}°C") }
                    vs.climate.acOn?.let { if (it) add("空调运行中") }
                    vs.energy.socPct?.let { add("电量 ${it.roundToInt()}%") }
                }.joinToString(" · ")
            }
        }
        if (statusSummary.isNotBlank()) {
            Text(
                text = statusSummary,
                color = colors.subtle,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        if (!isCloudLinked && cfg.gricSecret.isBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "单机模式尚未配置 GRIC 密钥，暂不可下发指令。",
                    color = colors.alertText,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f)
                )
                WhisperPillButton(text = "去提取", onClick = onOpenGricExtract)
            }
        }

        if (rcState.isExecuting || rcState.isPolling || rcState.isSavingPlan || rcState.isRunningPlan) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                color = colors.ink
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        // 2. Editorial Underline Sub-Tab Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(22.dp)
        ) {
            subTabs.forEachIndexed { idx, title ->
                val active = selectedSubTab == idx
                Column(
                    modifier = Modifier
                        .clickable(role = Role.Tab) { selectedSubTab = idx }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = title,
                        color = if (active) colors.ink else colors.muted,
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .width(26.dp)
                            .height(2.dp)
                            .background(if (active) colors.ink else Color.Transparent)
                    )
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = colors.line)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 116.dp)
        ) {
            // Last execution feedback strip
            rcState.lastResult?.let { res ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${res.actionLabel.ifBlank { res.action }} · ${res.commandStatus}",
                            color = if (res.ok) colors.ink else colors.tail,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (res.message.isNotBlank()) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = res.message,
                                color = colors.muted,
                                fontSize = 12.sp
                            )
                        }
                    }
                    if (rcState.pendingSessionId.isNotBlank()) {
                        WhisperPillButton(
                            text = if (rcState.isPolling) "轮询中…" else "刷新回执",
                            enabled = !rcState.isPolling,
                            onClick = { viewModel.pollRemoteControlStatus(rcState.pendingSessionId) }
                        )
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = colors.line)
            }

            if (!rcState.enabledByUser) {
                Text(
                    text = "远程车控开关当前已关闭。打开右上角开关后即可使用空调座舱预调、车身安防控车与预约出行计划。",
                    color = colors.muted,
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                    modifier = Modifier.padding(vertical = 24.dp)
                )
            } else {
                when (selectedSubTab) {
                    0 -> MistClimateAndBodyDeck(
                        actions = rcState.actions,
                        busy = rcState.isExecuting,
                        isAcOn = isAcOn,
                        temperature = climateTemp,
                        onTempChange = { climateTemp = it },
                        durationMin = climateDuration,
                        onDurationChange = { climateDuration = it },
                        selectedSeat = selectedSeat,
                        onSeatChange = { selectedSeat = it },
                        seatLevel = seatLevel,
                        onSeatLevelChange = { seatLevel = it },
                        comfortEnable = comfortEnable,
                        onComfortEnableChange = { comfortEnable = it },
                        onDispatch = { spec, params, summary ->
                            dispatchOrGate(spec, params, summary)
                        }
                    )
                    1 -> MistChargeManagementSection(
                        charging = vs?.charging,
                        socPct = vs?.energy?.socPct,
                        actions = rcState.actions,
                        busy = rcState.isExecuting,
                        valleyResult = uiState.valleyChargeResult,
                        valleyLoading = uiState.valleyChargeLoading,
                        bookingSaving = uiState.bookingChargeSaving,
                        onDispatchAction = { actionKey, params ->
                            val spec = rcState.actions.firstOrNull { it.action == actionKey }
                                ?: RemoteControlEngine.REMOTE_CONTROL_ACTIONS[actionKey]
                            if (spec != null) {
                                dispatchOrGate(spec, params, "")
                            } else {
                                viewModel.executeRemoteControl(actionKey, params)
                            }
                        },
                        onQueryValley = { viewModel.queryValleyCharge() },
                        onSaveBooking = { cfgBooking -> viewModel.saveBookingCharge(cfgBooking) }
                    )
                    2 -> MistDeparturePlanSection(
                        savedPlan = rcState.departurePlan,
                        rcState = rcState,
                        isCloudLinked = isCloudLinked,
                        onSavePlan = { plan -> viewModel.saveDeparturePlan(plan) },
                        onRunPlanNow = { viewModel.runDeparturePlanNow() }
                    )
                    else -> MistAuditLogsSection(logs = rcState.auditLogs)
                }
            }
        }
    }
}

@Composable
private fun RemoteControlDisclaimerGate(
    isCloudLinked: Boolean,
    rcState: RemoteControlUiState,
    onAccept: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    var checked by remember { mutableStateOf(false) }
    val requiredSec = if (isCloudLinked) MainViewModel.CLOUD_REMOTE_DISCLAIMER_WAIT_SEC else REMOTE_CONTROL_DISCLAIMER_WAIT_SEC

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp)
            .padding(top = 14.dp, bottom = 108.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "远程车控安全风险与免责声明",
            color = colors.ink,
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = "首次开启车控需完整阅读以下 5 项安全条款（${if (isCloudLinked) "云端联动强制 ${requiredSec} 秒" else "单机模式 ${requiredSec} 秒"}倒计时，不影响日常签到）：",
            color = colors.muted,
            fontSize = 12.sp,
            lineHeight = 18.sp
        )
        HorizontalDivider(thickness = 1.dp, color = colors.line)

        val clauses = listOf(
            "1. 物理动作安全：远程解锁车门、开关车窗、解锁后备箱与启动空调均会触发实车动作，请在确认周边环境安全且车内无人员/宠物时操作。",
            "2. 12V 蓄电池与能耗：高频唤醒车辆或长时间开启空调、座椅/方向盘加热及除霜会消耗动力电池与 12V 电瓶电量。",
            "3. 无线延迟与异步回执：蜂窝信号波动可能导致指令延迟或回执滞后，请以实车物理状态为准，切勿仅凭提示离开未锁车辆。",
            "4. 账号会话边界：云端联动模式经服务端托管代理实现零顶号；单机直连模式与官方 App 存在单设备会话互斥。",
            "5. 合规自用责任：车控 PIN 仅单次内存透传、绝不落盘或入日志，一切操作后果由车主本人自行承担。"
        )
        clauses.forEach { line ->
            Text(
                text = line,
                color = colors.text,
                fontSize = 13.sp,
                lineHeight = 20.sp
            )
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        Text(
            text = if (rcState.disclaimerCountdownRemainingSec > 0) {
                "请仔细阅读上述安全条款 · 剩余 ${rcState.disclaimerCountdownRemainingSec}s"
            } else {
                "阅读倒计时已完成，勾选下方确认项即可启用远程车控"
            },
            color = if (rcState.disclaimerCountdownRemainingSec > 0) colors.alertText else colors.ink,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = FontFamily.Monospace
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.clickable { checked = !checked }
        ) {
            Checkbox(checked = checked, onCheckedChange = { checked = it })
            Text(
                text = "我已完整阅读并充分理解以上 5 项车控风险，自愿承担全部责任",
                color = colors.ink,
                fontSize = 12.sp
            )
        }

        val canSubmit = rcState.disclaimerCanAccept && checked
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(CircleShape)
                .background(if (canSubmit) colors.ink else colors.barTrack)
                .clickable(enabled = canSubmit, role = Role.Button, onClick = onAccept),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (rcState.disclaimerCountdownRemainingSec > 0) {
                    "请等待阅读倒计时 (${rcState.disclaimerCountdownRemainingSec}s)"
                } else {
                    "我已理解风险，启用远程车控"
                },
                color = if (canSubmit) colors.bgHi else colors.muted,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistClimateAndBodyDeck(
    actions: List<RemoteControlActionSpec>,
    busy: Boolean,
    isAcOn: Boolean,
    temperature: Double,
    onTempChange: (Double) -> Unit,
    durationMin: Int,
    onDurationChange: (Int) -> Unit,
    selectedSeat: String,
    onSeatChange: (String) -> Unit,
    seatLevel: Int,
    onSeatLevelChange: (Int) -> Unit,
    comfortEnable: Boolean,
    onComfortEnableChange: (Boolean) -> Unit,
    onDispatch: (RemoteControlActionSpec, Map<String, Any?>, String) -> Unit
) {
    val colors = MistTheme.colors
    val actionMap = remember(actions) {
        actions.associateBy { it.action }.ifEmpty { RemoteControlEngine.REMOTE_CONTROL_ACTIONS }
    }

    // Section 1: Climate & Cabin Comfort (1-tap direct dispatch!)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "空调与座舱温度",
                    color = colors.ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "低风险舒适指令 · 一键直发",
                    color = colors.muted,
                    fontSize = 12.sp
                )
            }

            val acToggleSpec = if (isAcOn) actionMap["climate_stop"] else actionMap["climate_start"]
            if (acToggleSpec != null) {
                WhisperPillButton(
                    text = if (isAcOn) "关闭空调" else "开启空调",
                    active = isAcOn,
                    enabled = !busy,
                    onClick = {
                        val (params, summary) = buildClimateParams(
                            spec = acToggleSpec,
                            temperature = temperature,
                            durationMin = durationMin,
                            seat = selectedSeat,
                            seatLevel = seatLevel,
                            enable = comfortEnable
                        )
                        onDispatch(acToggleSpec, params, summary)
                    }
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "${String.format(Locale.US, "%.1f", temperature)}°C",
                color = colors.ink,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.widthIn(min = 96.dp)
            )
            Slider(
                value = temperature.toFloat(),
                onValueChange = { raw ->
                    val snapped = ((raw * 2.0f).roundToInt() / 2.0).coerceIn(15.5, 30.0)
                    onTempChange(snapped)
                },
                valueRange = 15.5f..30.0f,
                colors = SliderDefaults.colors(
                    thumbColor = colors.ink,
                    activeTrackColor = colors.ink,
                    inactiveTrackColor = colors.barTrack
                ),
                modifier = Modifier.weight(1f)
            )
        }

        // Inline duration + seat + level whisper pills
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(10, 15, 30).forEach { mins ->
                WhisperPillButton(
                    text = "${mins}分钟",
                    active = durationMin == mins,
                    onClick = { onDurationChange(mins) }
                )
            }
            WhisperPillButton(
                text = if (selectedSeat == "driver") "座椅: 主驾" else "座椅: 副驾",
                onClick = { onSeatChange(if (selectedSeat == "driver") "passenger" else "driver") }
            )
            WhisperPillButton(
                text = if (seatLevel == 0) "档位: 关" else "档位: ${seatLevel}档",
                onClick = { onSeatLevelChange((seatLevel + 1) % 4) }
            )
            WhisperPillButton(
                text = if (comfortEnable) "开关项: 开启" else "开关项: 关闭",
                active = comfortEnable,
                onClick = { onComfortEnableChange(!comfortEnable) }
            )
        }

        // 3-column whisper capsules for cabin comfort actions
        val climateActions = remember(actions) {
            actions.filter {
                it.category == "climate" && it.action !in setOf("climate_start", "climate_stop")
            }
        }
        CapsuleActionGrid(
            specs = climateActions,
            busy = busy,
            onClickSpec = { spec ->
                val (params, summary) = buildClimateParams(
                    spec = spec,
                    temperature = temperature,
                    durationMin = durationMin,
                    seat = selectedSeat,
                    seatLevel = seatLevel,
                    enable = comfortEnable
                )
                onDispatch(spec, params, summary)
            }
        )
    }

    HorizontalDivider(thickness = 1.dp, color = colors.line)

    // Section 2: Body, Locks, Trunk, Windows & Find Car
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom
        ) {
            Text(
                text = "车身与安防",
                color = colors.ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "带 · 标记项需生物识别或二次确认",
                color = colors.subtle,
                fontSize = 11.sp
            )
        }

        val bodySpecs = remember(actions) {
            actions.filter { it.category in setOf("lock", "window", "find") }
        }
        CapsuleActionGrid(
            specs = bodySpecs,
            busy = busy,
            onClickSpec = { spec -> onDispatch(spec, emptyMap(), "") }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistChargeManagementSection(
    charging: VehicleChargingStatus?,
    socPct: Double?,
    actions: List<RemoteControlActionSpec>,
    busy: Boolean,
    valleyResult: ValleyChargeResult?,
    valleyLoading: Boolean,
    bookingSaving: Boolean,
    onDispatchAction: (String, Map<String, Any?>) -> Unit,
    onQueryValley: () -> Unit,
    onSaveBooking: (BookingChargeConfig) -> Unit
) {
    val colors = MistTheme.colors
    var targetSoc by remember(charging?.targetSoc) {
        mutableIntStateOf((charging?.targetSoc ?: 90).coerceIn(50, 100))
    }
    var bookingEnabled by remember(charging?.isScheduledCharging) {
        mutableStateOf(charging?.isScheduledCharging == true || charging?.scheduledStart?.isNotBlank() == true)
    }
    var bookingStart by remember(charging?.scheduledStart) {
        mutableStateOf(charging?.scheduledStart?.takeIf { it.isNotBlank() } ?: "22:00")
    }
    var bookingEnd by remember(charging?.scheduledEnd) {
        mutableStateOf(charging?.scheduledEnd?.takeIf { it.isNotBlank() } ?: "08:00")
    }
    var bookingRepeat by rememberSaveable { mutableStateOf(true) }
    var bookingPrioritySoc by rememberSaveable { mutableStateOf(false) }

    val timeRegex = remember { Regex("^([01]\\d|2[0-3]):[0-5]\\d$") }
    val startValid = timeRegex.matches(bookingStart.trim())
    val endValid = timeRegex.matches(bookingEnd.trim())
    val hasHealthActions = remember(actions) {
        actions.any { it.action == "health_charge_start" } ||
            RemoteControlEngine.REMOTE_CONTROL_ACTIONS.containsKey("health_charge_start")
    }

    // 1. Live charging status summary
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        val statusLabel = charging?.chargeStatusLabel?.takeIf { it.isNotBlank() } ?: when {
            charging?.chargePhaseCode == "super_charging" -> "超充中"
            charging?.isCharging == true -> "充电中"
            charging?.isScheduledCharging == true -> "预约充电中"
            charging?.isPluggedIn == true -> "已插枪未充"
            else -> "未插枪 / 待机"
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "实时充电状态",
                color = colors.ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = statusLabel,
                color = if (charging?.isCharging == true || charging?.isScheduledCharging == true) colors.activeInk else colors.muted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        val metaItems = buildList {
            socPct?.let { add("当前电量 ${it.roundToInt()}%") }
            charging?.powerKw?.takeIf { it > 0.0 }?.let { add("功率 ${fmtOne(it)} kW") }
            charging?.timeToFullMin?.takeIf { it > 0 }?.let { add("剩余约 $it 分钟") }
            if (charging?.isPluggedIn == true) add("已插枪")
            if (charging?.healthChargingActive == true) add("健康充电已开")
            charging?.targetSoc?.let { add("目标上限 ${it}%") }
            if (charging?.scheduledStart?.isNotBlank() == true || charging?.scheduledEnd?.isNotBlank() == true) {
                add("预约 ${charging.scheduledStart.ifBlank { "--:--" }}–${charging.scheduledEnd.ifBlank { "--:--" }}")
            }
        }
        if (metaItems.isNotEmpty()) {
            Text(
                text = metaItems.joinToString(" · "),
                color = colors.muted,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            WhisperPillButton(
                text = "开始充电",
                active = charging?.isCharging == true,
                enabled = !busy,
                onClick = { onDispatchAction("charge_start", emptyMap()) }
            )
            WhisperPillButton(
                text = "停止充电",
                enabled = !busy,
                onClick = { onDispatchAction("charge_stop", emptyMap()) }
            )
        }
    }

    HorizontalDivider(thickness = 1.dp, color = colors.line)

    // 2. Health charging switch
    if (hasHealthActions) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "健康充电",
                    color = colors.ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "启用原车电池健康保护策略（RSM 44）",
                    color = colors.muted,
                    fontSize = 12.sp
                )
            }
            Switch(
                checked = charging?.healthChargingActive == true,
                enabled = !busy,
                onCheckedChange = { enable ->
                    onDispatchAction(if (enable) "health_charge_start" else "health_charge_stop", emptyMap())
                }
            )
        }
        HorizontalDivider(thickness = 1.dp, color = colors.line)
    }

    // 3. Target SOC slider + presets
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "目标充电电量上限",
                color = colors.ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "$targetSoc%",
                color = colors.ink,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace
            )
        }
        Slider(
            value = targetSoc.toFloat(),
            onValueChange = { raw ->
                targetSoc = ((raw / 5f).roundToInt() * 5).coerceIn(50, 100)
            },
            valueRange = 50f..100f,
            steps = 9,
            colors = SliderDefaults.colors(
                thumbColor = colors.ink,
                activeTrackColor = colors.ink,
                inactiveTrackColor = colors.barTrack
            )
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(80, 90, 100).forEach { preset ->
                    WhisperPillButton(
                        text = "$preset%",
                        active = targetSoc == preset,
                        onClick = { targetSoc = preset }
                    )
                }
            }
            WhisperPillButton(
                text = "应用上限",
                active = true,
                enabled = !busy,
                onClick = { onDispatchAction("charge_target_soc", mapOf("soc" to targetSoc)) }
            )
        }
    }

    HorizontalDivider(thickness = 1.dp, color = colors.line)

    // 4. One-click peak-valley query
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "一键峰谷",
            color = colors.ink,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = "依据车辆所在城市自动查询当月最优低谷电价充电窗口",
            color = colors.muted,
            fontSize = 12.sp
        )
        WhisperPillButton(
            text = if (valleyLoading) "查询中…" else "查询当地波谷时段",
            enabled = !valleyLoading && !bookingSaving,
            onClick = onQueryValley
        )
        valleyResult?.let { vr ->
            if (vr.ok) {
                val locTxt = listOf(vr.province, vr.city).filter { it.isNotBlank() }.joinToString(" ")
                val monthTxt = vr.month.takeIf { it.isNotBlank() }?.let { "${it}月" }.orEmpty()
                val winTxt = vr.optimalTime.ifBlank {
                    listOf(vr.startTime, vr.endTime).filter { it.isNotBlank() }.joinToString("-")
                }
                Text(
                    text = listOf(locTxt, monthTxt, winTxt).filter { it.isNotBlank() }.joinToString(" · "),
                    color = colors.ink,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
                if (vr.startTime.isNotBlank() && vr.endTime.isNotBlank()) {
                    WhisperPillButton(
                        text = "一键填入并启用",
                        active = true,
                        enabled = !bookingSaving,
                        onClick = {
                            bookingStart = vr.startTime
                            bookingEnd = vr.endTime
                            bookingEnabled = true
                            onSaveBooking(
                                BookingChargeConfig(
                                    enabled = true,
                                    startTime = vr.startTime,
                                    endTime = vr.endTime,
                                    priorityToSoc = bookingPrioritySoc,
                                    repeat = bookingRepeat,
                                    groupId = 1
                                )
                            )
                        }
                    )
                }
            } else if (vr.message.isNotBlank()) {
                Text(text = vr.message, color = colors.tail, fontSize = 12.sp)
            }
        }
    }

    HorizontalDivider(thickness = 1.dp, color = colors.line)

    // 5. Booking charge form
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "预约充电",
                color = colors.ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
            Switch(
                checked = bookingEnabled,
                onCheckedChange = { bookingEnabled = it }
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedTextField(
                value = bookingStart,
                onValueChange = { bookingStart = it.take(5) },
                label = { Text("开始时间 (HH:MM)", fontSize = 12.sp) },
                isError = !startValid,
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = bookingEnd,
                onValueChange = { bookingEnd = it.take(5) },
                label = { Text("结束时间 (HH:MM)", fontSize = 12.sp) },
                isError = !endValid,
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            WhisperPillButton(
                text = if (bookingRepeat) "每日重复: 开" else "每日重复: 关",
                active = bookingRepeat,
                onClick = { bookingRepeat = !bookingRepeat }
            )
            WhisperPillButton(
                text = if (bookingPrioritySoc) "优先充至目标电量: 开" else "优先充至目标电量: 关",
                active = bookingPrioritySoc,
                onClick = { bookingPrioritySoc = !bookingPrioritySoc }
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .clip(CircleShape)
                .background(if (startValid && endValid && !bookingSaving) colors.ink else colors.barTrack)
                .clickable(
                    enabled = startValid && endValid && !bookingSaving,
                    role = Role.Button,
                    onClick = {
                        onSaveBooking(
                            BookingChargeConfig(
                                enabled = bookingEnabled,
                                startTime = bookingStart.trim(),
                                endTime = bookingEnd.trim(),
                                priorityToSoc = bookingPrioritySoc,
                                repeat = bookingRepeat,
                                groupId = 1
                            )
                        )
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (bookingSaving) "保存中…" else "保存预约充电",
                color = if (startValid && endValid) colors.bgHi else colors.muted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun CapsuleActionGrid(
    specs: List<RemoteControlActionSpec>,
    busy: Boolean,
    onClickSpec: (RemoteControlActionSpec) -> Unit
) {
    val colors = MistTheme.colors
    specs.chunked(3).forEach { row ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            row.forEach { spec ->
                val highRisk = isHighRiskControlAction(spec)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .clip(CircleShape)
                        .background(colors.glassSolid)
                        .border(
                            width = 1.dp,
                            color = if (highRisk) colors.lineStrong else colors.line,
                            shape = CircleShape
                        )
                        .clickable(
                            enabled = !busy,
                            role = Role.Button,
                            onClick = { onClickSpec(spec) }
                        )
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val shortLabel = shortenActionLabel(spec)
                    Text(
                        text = if (highRisk) "$shortLabel ·" else shortLabel,
                        color = if (busy) colors.subtle else colors.ink,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
            repeat(3 - row.size) {
                Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistDeparturePlanSection(
    savedPlan: DeparturePlanConfig,
    rcState: RemoteControlUiState,
    isCloudLinked: Boolean,
    onSavePlan: (DeparturePlanConfig) -> Unit,
    onRunPlanNow: () -> Unit
) {
    val colors = MistTheme.colors
    var draft by remember(savedPlan) { mutableStateOf(savedPlan) }
    var timeText by remember(savedPlan.time) { mutableStateOf(savedPlan.time) }
    val timeValid = remember(timeText) {
        val parts = timeText.trim().split(':')
        parts.size == 2 && parts[0].length == 2 && parts[1].length == 2 &&
            parts[0].toIntOrNull() in 0..23 && parts[1].toIntOrNull() in 0..59
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "预约出行准备",
                    color = colors.ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (isCloudLinked) "原车同步 + 云端服务器定时兜底" else "原车同步 + 本机闹钟定时兜底",
                    color = colors.muted,
                    fontSize = 12.sp
                )
            }
            Switch(
                checked = draft.enabled,
                onCheckedChange = { draft = draft.copy(enabled = it) }
            )
        }

        if (savedPlan.nativeMessage.isNotBlank()) {
            Text(
                text = "状态：${savedPlan.nativeMessage}",
                color = colors.muted,
                fontSize = 12.sp
            )
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        listOf(
            "native_fallback" to "原车优先 + 自动兜底（推荐）",
            "cloud_only" to if (isCloudLinked) "仅由云端服务器定时执行" else "仅由本机定时执行",
            "native_only" to "仅同步至领克原车出行计划"
        ).forEach { (modeKey, label) ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { draft = draft.copy(mode = modeKey) }
            ) {
                RadioButton(
                    selected = draft.mode == modeKey,
                    onClick = { draft = draft.copy(mode = modeKey) }
                )
                Text(text = label, color = colors.text, fontSize = 12.sp)
            }
        }

        OutlinedTextField(
            value = timeText,
            onValueChange = { raw ->
                timeText = raw.take(5)
                if (timeText.length == 5) {
                    draft = draft.copy(time = timeText)
                }
            },
            label = { Text("出发时刻 (HH:MM，如 07:30)", fontSize = 12.sp) },
            isError = !timeValid,
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(1 to "一", 2 to "二", 3 to "三", 4 to "四", 5 to "五", 6 to "六", 7 to "日").forEach { (d, name) ->
                val selected = d in draft.days
                WhisperPillButton(
                    text = "周$name",
                    active = selected,
                    onClick = {
                        val nextDays = if (selected) {
                            (draft.days - d).ifEmpty { listOf(d) }
                        } else {
                            (draft.days + d).distinct().sorted()
                        }
                        draft = draft.copy(days = nextDays)
                    }
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            WhisperPillButton(
                text = if (draft.acEnabled) "预调空调 ${String.format(Locale.US, "%.1f", draft.temperature)}°C" else "预调空调: 关",
                active = draft.acEnabled,
                onClick = { draft = draft.copy(acEnabled = !draft.acEnabled) }
            )
            WhisperPillButton(
                text = "主驾热: ${if (draft.seatHeatDriverLevel == 0) "关" else "${draft.seatHeatDriverLevel}档"}",
                active = draft.seatHeatDriverLevel > 0,
                onClick = {
                    val next = (draft.seatHeatDriverLevel + 1) % 4
                    draft = draft.copy(
                        seatHeatDriverLevel = next,
                        seatVentDriverLevel = if (next > 0) 0 else draft.seatVentDriverLevel
                    )
                }
            )
            WhisperPillButton(
                text = "主驾风: ${if (draft.seatVentDriverLevel == 0) "关" else "${draft.seatVentDriverLevel}档"}",
                active = draft.seatVentDriverLevel > 0,
                onClick = {
                    val next = (draft.seatVentDriverLevel + 1) % 4
                    draft = draft.copy(
                        seatVentDriverLevel = next,
                        seatHeatDriverLevel = if (next > 0) 0 else draft.seatHeatDriverLevel
                    )
                }
            )
            WhisperPillButton(
                text = "方向盘热",
                active = draft.steeringHeat,
                onClick = { draft = draft.copy(steeringHeat = !draft.steeringHeat) }
            )
            WhisperPillButton(
                text = "前挡除霜",
                active = draft.defrost,
                onClick = { draft = draft.copy(defrost = !draft.defrost) }
            )
            WhisperPillButton(
                text = "座舱通风",
                active = draft.cabinVentilation,
                onClick = { draft = draft.copy(cabinVentilation = !draft.cabinVentilation) }
            )
            WhisperPillButton(
                text = "电池预热",
                active = draft.batteryWarm,
                onClick = { draft = draft.copy(batteryWarm = !draft.batteryWarm) }
            )
        }

        if (draft.acEnabled) {
            Slider(
                value = draft.temperature.toFloat(),
                onValueChange = { raw ->
                    val snapped = ((raw * 2.0f).roundToInt() / 2.0).coerceIn(15.5, 30.0)
                    draft = draft.copy(temperature = snapped)
                },
                valueRange = 15.5f..30.0f,
                colors = SliderDefaults.colors(
                    thumbColor = colors.ink,
                    activeTrackColor = colors.ink,
                    inactiveTrackColor = colors.barTrack
                )
            )
        }

        Spacer(modifier = Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp)
                    .clip(CircleShape)
                    .background(if (timeValid && !rcState.isSavingPlan) colors.ink else colors.barTrack)
                    .clickable(
                        enabled = timeValid && !rcState.isSavingPlan && !rcState.isRunningPlan,
                        role = Role.Button,
                        onClick = { onSavePlan(draft.copy(time = timeText.trim())) }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (rcState.isSavingPlan) "保存中…" else "保存出行计划",
                    color = if (timeValid) colors.bgHi else colors.muted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp)
                    .clip(CircleShape)
                    .background(colors.glassSolid)
                    .border(1.dp, colors.line, CircleShape)
                    .clickable(
                        enabled = !rcState.isSavingPlan && !rcState.isRunningPlan,
                        role = Role.Button,
                        onClick = onRunPlanNow
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (rcState.isRunningPlan) "试跑中…" else "立即试跑一次",
                    color = colors.ink,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun MistAuditLogsSection(logs: List<RemoteControlAuditEntry>) {
    val colors = MistTheme.colors
    var filter by rememberSaveable { mutableStateOf("all") }
    var page by rememberSaveable { mutableIntStateOf(1) }
    val pageSize = 8

    val filtered = remember(logs, filter) {
        when (filter) {
            "ok" -> logs.filter { it.ok }
            "fail" -> logs.filter { !it.ok }
            else -> logs
        }
    }
    val totalPages = maxOf(1, (filtered.size + pageSize - 1) / pageSize)
    val safePage = page.coerceIn(1, totalPages)
    val visible = filtered.drop((safePage - 1) * pageSize).take(pageSize)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("all" to "全部", "ok" to "成功", "fail" to "失败").forEach { (k, lbl) ->
                WhisperPillButton(
                    text = lbl,
                    active = filter == k,
                    onClick = {
                        filter = k
                        page = 1
                    }
                )
            }
        }
        Text(
            text = "${filtered.size} 条 · 零 PIN 留存",
            color = colors.muted,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
    }
    HorizontalDivider(thickness = 1.dp, color = colors.line)

    if (visible.isEmpty()) {
        Text(
            text = "暂无控车审计记录",
            color = colors.muted,
            fontSize = 13.sp,
            modifier = Modifier.padding(vertical = 20.dp)
        )
        return
    }

    visible.forEach { entry ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = entry.actionLabel.ifBlank { entry.action },
                    color = colors.ink,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = entry.commandStatus.ifBlank { if (entry.ok) "success" else "failed" },
                    color = if (entry.ok) colors.muted else colors.tail,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            Text(
                text = "${entry.executedAtIso.take(19).replace('T', ' ')} · ${entry.message}",
                color = colors.muted,
                fontSize = 12.sp
            )
        }
        HorizontalDivider(thickness = 1.dp, color = colors.line)
    }

    if (totalPages > 1) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            WhisperPillButton(
                text = "上一页",
                enabled = safePage > 1,
                onClick = { page = safePage - 1 }
            )
            Text(
                text = "$safePage / $totalPages",
                color = colors.muted,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
            WhisperPillButton(
                text = "下一页",
                enabled = safePage < totalPages,
                onClick = { page = safePage + 1 }
            )
        }
    }
}

private fun isHighRiskControlAction(spec: RemoteControlActionSpec): Boolean {
    if (spec.risk == RemoteControlRisk.HIGH) return true
    return spec.action in setOf(
        "unlock_doors",
        "unlock_trunk",
        "vent_windows",
        "open_windows",
        "engine_start"
    )
}

private fun shortenActionLabel(spec: RemoteControlActionSpec): String = when (spec.action) {
    "lock_doors" -> "锁车"
    "unlock_doors" -> "解锁"
    "unlock_trunk" -> "开启尾门"
    "lock_trunk" -> "锁闭尾门"
    "close_windows" -> "一键闭窗"
    "vent_windows" -> "车窗透气"
    "open_windows" -> "车窗全开"
    "find_car_flash" -> "黄色双闪"
    "find_car_horn_flash" -> "闪灯鸣笛"
    "steering_heat" -> "方向盘热"
    "seat_heat" -> "座椅加热"
    "seat_ventilation" -> "座椅通风"
    "cabin_ventilation" -> "座舱通风"
    "defrost" -> "前挡除霜"
    "rapid_warm" -> "极速升温"
    "rapid_cool" -> "极速降温"
    "charge_start" -> "开始充电"
    "charge_stop" -> "停止充电"
    "health_charge_start" -> "开启健康充"
    "health_charge_stop" -> "关闭健康充"
    "charge_target_soc" -> "目标电量"
    else -> spec.label
}

private fun buildClimateParams(
    spec: RemoteControlActionSpec,
    temperature: Double,
    durationMin: Int,
    seat: String,
    seatLevel: Int,
    enable: Boolean
): Pair<Map<String, Any?>, String> {
    val safeTemp = ((temperature.coerceIn(15.5, 30.0) * 10.0).roundToLong() / 10.0)
    val safeDur = durationMin.coerceIn(5, 30)
    return when (spec.action) {
        "climate_start" -> mapOf("temperature" to safeTemp, "durationMin" to safeDur) to
            "目标温度 ${String.format(Locale.US, "%.1f", safeTemp)}°C · 持续 $safeDur 分钟"
        "seat_heat", "seat_ventilation" -> {
            val fn = if (spec.action == "seat_ventilation") "通风" else "加热"
            val seatLabel = if (seat == "passenger") "副驾座椅" else "主驾座椅"
            val sum = if (seatLevel == 0) "$seatLabel$fn · 关闭" else "$seatLabel$fn · ${seatLevel}档 · $safeDur 分钟"
            mapOf("seat" to seat, "level" to seatLevel, "durationMin" to safeDur) to sum
        }
        "steering_heat", "cabin_ventilation", "defrost", "rapid_warm", "rapid_cool" -> {
            val sum = if (enable) "开启${spec.label} · $safeDur 分钟" else "关闭${spec.label}"
            mapOf("enable" to enable, "durationMin" to safeDur) to sum
        }
        else -> emptyMap<String, Any?>() to ""
    }
}

private fun fmtOne(v: Double): String =
    if (v % 1.0 == 0.0) v.toLong().toString() else String.format(Locale.US, "%.1f", v)
