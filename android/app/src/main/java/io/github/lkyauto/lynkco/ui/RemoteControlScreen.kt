package io.github.lkyauto.lynkco.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lkyauto.lynkco.protocol.BookingChargeConfig
import io.github.lkyauto.lynkco.protocol.ChargePhase
import io.github.lkyauto.lynkco.protocol.DeparturePlanConfig
import io.github.lkyauto.lynkco.protocol.RemoteControlActionSpec
import io.github.lkyauto.lynkco.protocol.ENGINE_START
import io.github.lkyauto.lynkco.protocol.ENGINE_STOP
import io.github.lkyauto.lynkco.protocol.EngineStartReceipt
import io.github.lkyauto.lynkco.protocol.engineStopBlockReason
import io.github.lkyauto.lynkco.protocol.isEngineControl
import io.github.lkyauto.lynkco.protocol.engineStartBlockReason
import io.github.lkyauto.lynkco.protocol.engineStartVehicle
import io.github.lkyauto.lynkco.protocol.RemoteControlAuditEntry
import io.github.lkyauto.lynkco.protocol.RemoteControlEngine
import io.github.lkyauto.lynkco.protocol.RemoteControlRisk
import io.github.lkyauto.lynkco.protocol.RemoteControlUiState
import io.github.lkyauto.lynkco.protocol.ValleyChargeResult
import io.github.lkyauto.lynkco.protocol.VehicleChargingStatus
import io.github.lkyauto.lynkco.protocol.VehicleUiState
import io.github.lkyauto.lynkco.protocol.normalizeClockTime
import io.github.lkyauto.lynkco.protocol.phase
import io.github.lkyauto.lynkco.scheduler.DepartureTiming
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.REMOTE_CONTROL_DISCLAIMER_WAIT_SEC
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

private data class PendingHighRiskConfirm(
    val spec: RemoteControlActionSpec,
    val params: Map<String, Any?>,
    val paramSummary: String,
    val engineVin: String,
    val engineRun: EngineStartReceipt?,
    val onConfirmedLocalEffect: () -> Unit = {}
)

/**
 * Mist Studio 2.1 `RemoteControlScreen`:
 * - Architectural silk-ribbon transparency, `1.dp` hairlines, frosted glass panels, and live
 *   telemetry-synced wireframe SVG/Canvas stages (`RemoteCabinVectorStage` & `RemoteBatteryVectorStage`).
 * - Eliminates multi-step seat/level/toggle indirection: direct ON/OFF hairline switches bound to
 *   real/optimistic state + independent driver/passenger seat heat/vent level cyclers.
 * - High-risk commands share an inset-aware confirmation dialog with the home page.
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
    val cfg = uiState.config
    val isCloudLinked = cfg.connectionMode == ConnectionMode.CLOUD_LINKED
    val scope = rememberCoroutineScope()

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

    val subTabs = listOf("座舱安防", "充电管理", "预约出行", "审计记录")
    val pager = rememberPagerState(pageCount = { subTabs.size })
    val selectedSubTab = pager.currentPage
    val refreshing = vehicleState.isLoading || uiState.controlInfoRefreshing
    fun refreshTab(page: Int) {
        if (refreshing || rcState.isExecuting || rcState.isSavingPlan || rcState.isRunningPlan ||
            uiState.bookingChargeSaving || uiState.healthChargeBusy) return
        viewModel.refreshControlSection(page)
    }
    var safetyMenuExpanded by remember { mutableStateOf(false) }
    var pendingHighRisk by remember { mutableStateOf<PendingHighRiskConfirm?>(null) }
    var sonarSeq by remember { mutableIntStateOf(0) }
    var flashSeq by remember { mutableIntStateOf(0) }
    val refreshSpinAnim = remember { Animatable(0f) }

    // Climate controls
    var climateTemp by rememberSaveable { mutableDoubleStateOf(22.0) }
    var climateDuration by rememberSaveable { mutableIntStateOf(15) }

    val vs = vehicleState.snapshot?.gricVehicleStatus
    val engineVehicle = if (isCloudLinked) null else vehicleState.snapshot?.engineStartVehicle()
    val stopping = vs?.security?.engineRunning == true || vs?.security?.remoteEngineStartActive == true
    val engineAction = if (stopping) ENGINE_STOP else ENGINE_START
    val engineRun = rcState.engineRun?.takeIf { it.confirmed && it.vin == engineVehicle?.vin }
    val engineBlock = when {
        engineVehicle == null -> null
        rcState.pendingSessionId.isNotBlank() -> "请先刷新上一条车控指令的回执"
        stopping && engineRun == null -> "仅可结束本机已确认的远程启动"
        stopping -> engineStopBlockReason(vs.security)
        engineRun != null -> "启动已受理，请刷新车况核实发动机状态"
        else -> engineStartBlockReason(vs?.security)
    }
    val isDriving = vs?.security?.isDriving == true
    val isLocked = vs?.security?.centralLocked != false
    val isTrunkOpen = vs?.security?.trunkOpen == true
    val windowState = when {
        (vs?.security?.windowsOpenCount ?: 0) > 0 -> "open"
        else -> "closed"
    }
    var windowUiOverride by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(vs?.security?.windowsOpenCount) {
        if (vs?.security?.windowsOpenCount == 0 && windowUiOverride != null) {
            windowUiOverride = null
        }
    }
    val effectiveWindowState = windowUiOverride ?: windowState

    val climate = vs?.climate
    val isAcOn = climate?.acOn == true ||
        climate?.preClimateActive == true ||
        climate?.rapidCoolActive == true ||
        climate?.rapidWarmActive == true
    val isRapidWarm = climate?.rapidWarmActive == true
    val isRapidCool = climate?.rapidCoolActive == true
    val isSteeringHeat = climate?.steeringHeatActive == true
    val isDefrost = climate?.defrostActive == true
    val isCabinVent = climate?.cabinVentActive == true

    // Passenger levels are independent: generic seat telemetry describes the driver's seat only.
    val seatKey = carNameKey(vehicleState.snapshot?.gricVehicleDetail?.vin)
    val healthResult = (rcState.lastResult?.takeIf { healthChargeTarget(it.action) != null }
        ?: rcState.lastHealthResult.takeUnless { isCloudLinked })?.takeIf {
        it.vin.isBlank() || carNameKey(it.vin) == seatKey
    }
    val hasHealthReceipt = rcState.pendingSessionId.isNotBlank() &&
        healthResult?.sessionId == rcState.pendingSessionId && rcState.lastResult == healthResult
    val pendingHealthTarget = if (hasHealthReceipt && healthResult?.commandStatus == "processing")
        healthChargeTarget(healthResult.action) else null
    var driverHeatLvl by rememberSaveable(seatKey) { mutableIntStateOf(0) }
    var driverVentLvl by rememberSaveable(seatKey) { mutableIntStateOf(0) }
    var passHeatLvl by rememberSaveable(seatKey) { mutableIntStateOf(0) }
    var passVentLvl by rememberSaveable(seatKey) { mutableIntStateOf(0) }
    LaunchedEffect(seatKey, climate?.seatHeatActive, climate?.seatHeatLevel, climate?.seatVentActive, climate?.seatVentLevel) {
        if (climate != null) {
            val hParsed = climate.seatHeatLevel?.toIntOrNull()?.coerceIn(0, 3)
            val vParsed = climate.seatVentLevel?.toIntOrNull()?.coerceIn(0, 3)
            if (climate.seatHeatActive == true) {
                driverHeatLvl = hParsed?.takeIf { it > 0 } ?: 1
                driverVentLvl = 0
            } else if (climate.seatHeatActive == false) {
                driverHeatLvl = 0
            }
            if (climate.seatVentActive == true) {
                driverVentLvl = vParsed?.takeIf { it > 0 } ?: 1
                driverHeatLvl = 0
            } else if (climate.seatVentActive == false) {
                driverVentLvl = 0
            }
        }
    }

    fun resolveSpec(actionKey: String): RemoteControlActionSpec =
        rcState.actions.firstOrNull { it.action == actionKey }
            ?: RemoteControlEngine.REMOTE_CONTROL_ACTIONS[actionKey]
            ?: RemoteControlActionSpec(
                action = actionKey,
                label = actionKey,
                category = "lock",
                risk = RemoteControlRisk.LOW,
                confirmWarning = ""
            )

    fun dispatchAction(
        actionKey: String,
        params: Map<String, Any?> = emptyMap(),
        paramSummary: String = "",
        onLocalEffect: () -> Unit = {}
    ) {
        if (!rcState.enabledByUser) {
            viewModel.setBanner("远程车控已暂停，请点击顶部「已暂停 ▾」恢复")
            return
        }
        val spec = resolveSpec(actionKey)
        if (isDriving && spec.category in setOf("lock", "window")) {
            viewModel.setBanner("车辆行驶中，已拦截门锁、车窗与尾门指令")
            return
        }
        if (isHighRiskControlAction(spec)) {
            val engineVin = if (isEngineControl(actionKey)) engineVehicle?.vin ?: return else ""
            pendingHighRisk = PendingHighRiskConfirm(spec, params, paramSummary, engineVin, engineRun, onLocalEffect)
        } else {
            if (actionKey in setOf("lock_doors", "unlock_doors")) sonarSeq++
            if (actionKey in setOf("find_car_flash", "find_car_horn_flash")) flashSeq++
            viewModel.executeRemoteControl(action = spec.action, params = params, onAccepted = onLocalEffect)
        }
    }

    pendingHighRisk?.let { pending ->
        ControlConfirmationDialog(
            title = "确认 · ${pending.spec.label}",
            warning = pending.spec.confirmWarning.ifBlank { "请确认车辆周边安全，车内无遗留人员或宠物。" },
            details = pending.paramSummary,
            biometricEnabled = cfg.biometricLockEnabled,
            safetyAcknowledgement = when (pending.spec.action) {
                ENGINE_START -> "我已确认车辆在室外通风处，已挂 P 挡，车内无人且无宠物"
                ENGINE_STOP -> "我已确认车辆停稳在 P 挡，无人接管，可以结束远程启动"
                else -> null
            },
            canSend = rcState.enabledByUser && rcState.disclaimerAccepted && !rcState.isExecuting &&
                (!isEngineControl(pending.spec.action) || (pending.engineVin == engineVehicle?.vin &&
                    pending.spec.action == engineAction && pending.engineRun === engineRun &&
                    engineBlock == null && !refreshing && rcState.pendingSessionId.isBlank())) &&
                !(isDriving && pending.spec.category in setOf("lock", "window")),
            onDismiss = { pendingHighRisk = null },
            onConfirm = { pin ->
                pendingHighRisk = null
                if (pending.spec.action in setOf("lock_doors", "unlock_doors")) sonarSeq++
                viewModel.executeRemoteControl(
                    action = pending.spec.action,
                    params = pending.params,
                    pinCode = pin,
                    confirmedEngineVin = pending.engineVin,
                    onAccepted = pending.onConfirmedLocalEffect
                )
            }
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(top = 12.dp)
    ) {
        // 1. Open Frameless Header with Safety Popover & Minimal Hairline Refresh Orb
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "远程车控",
                        color = colors.ink,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = (-0.2).sp
                    )
                    Box {
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable(role = Role.Button) { safetyMenuExpanded = true }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(if (rcState.enabledByUser) colors.charge else colors.amber)
                            )
                            Text(
                                text = if (rcState.enabledByUser) "已启用 ▾" else "已暂停 ▾",
                                color = colors.muted,
                                fontSize = 12.sp
                            )
                        }
                        DropdownMenu(
                            expanded = safetyMenuExpanded,
                            onDismissRequest = { safetyMenuExpanded = false },
                            modifier = Modifier
                                .width(248.dp)
                                .background(colors.sheetBg)
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("车控安全总开关", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                        Text("暂停后仅可查看与审计", color = colors.muted, fontSize = 11.sp)
                                    }
                                    MistHairlineSwitch(
                                        checked = rcState.enabledByUser,
                                        activeColor = colors.charge,
                                        onCheckedChange = {
                                            safetyMenuExpanded = false
                                            viewModel.setRemoteControlEnabled(it)
                                        }
                                    )
                                }
                                HorizontalDivider(thickness = 1.dp, color = colors.line)
                                Text(
                                    text = "常规 1s · 高风险 3s · 连刷 3次/5s",
                                    color = colors.subtle,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                val modeDesc = if (isCloudLinked) "云端零顶号" else "单机直连"
                Text(
                    text = "$modeDesc · 今日 ${rcState.dailyCountUsed}/${rcState.dailyCountLimit}",
                    color = colors.subtle,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            // Minimal frosted hairline refresh circle button
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(if (colors.isDark) Color(0x94252931) else Color(0x8CFFFFFF))
                    .border(1.dp, colors.glassEdge, CircleShape)
                    .clickable(
                    enabled = !refreshing,
                        role = Role.Button,
                        onClick = {
                            sonarSeq++
                            scope.launch {
                                refreshSpinAnim.animateTo(
                                    targetValue = refreshSpinAnim.value + 360f,
                                    animationSpec = tween(480, easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f))
                                )
                            }
                        refreshTab(pager.settledPage)
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                RefreshVectorIcon(
                    color = colors.ink,
                    size = 16.dp,
                    modifier = Modifier.graphicsLayer { rotationZ = refreshSpinAnim.value }
                )
            }
        }

        if (!isCloudLinked && cfg.gricSecret.isBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 10.dp),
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

        if (rcState.isExecuting || rcState.isPolling || rcState.isSavingPlan || rcState.isRunningPlan || vehicleState.isLoading) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 8.dp)
                    .height(2.dp),
                color = colors.accent,
                trackColor = colors.line
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        // 2. Web-Style Hairline Underline Sub-Tabs (.rc-subtabs)
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            subTabs.forEachIndexed { idx, title ->
                val active = selectedSubTab == idx
                Column(
                    modifier = Modifier
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Tab
                    ) { scope.launch { pager.animateScrollToPage(idx) } }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = title,
                        color = if (active) colors.activeInk else colors.muted,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .width(34.dp)
                            .height(2.dp)
                            .background(if (active) colors.accent else Color.Transparent)
                    )
                }
            }
        }
        HorizontalDivider(modifier = Modifier.padding(horizontal = 24.dp), thickness = 1.dp, color = colors.line)

        HorizontalPager(
            state = pager,
            modifier = Modifier.fillMaxWidth().weight(1f),
            verticalAlignment = Alignment.Top
        ) { page ->
            RefreshPane(
                refreshing = refreshing && page == pager.settledPage,
                onRefresh = { if (!pager.isScrollInProgress) refreshTab(page) }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(start = 24.dp, end = 24.dp, top = 10.dp, bottom = if (page == 1) 152.dp else 112.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Subtle last-receipt strip when active or processing
                    rcState.lastResult?.let { res ->
                        MistGlassPanel {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${res.actionLabel.ifBlank { res.action }} · " + when (res.commandStatus) {
                                                "processing" -> "处理中"
                                                "submitted" -> "已下发"
                                                "unconfirmed" -> "回执待确认"
                                                "success" -> "已完成"
                                                "failed" -> "失败"
                                                "timeout" -> "超时"
                                                else -> res.commandStatus
                                            },
                                        color = if (res.ok) colors.ink else colors.tail,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    if (res.message.isNotBlank()) {
                                        Text(
                                            text = res.message,
                                            color = colors.muted,
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                                if (rcState.pendingSessionId.isNotBlank()) {
                                    WhisperPillButton(
                                        text = if (rcState.isPolling) "轮询中…" else "刷新回执",
                                        enabled = !rcState.isPolling && !uiState.healthChargeBusy && !rcState.isExecuting,
                                        onClick = { viewModel.pollRemoteControlStatus(rcState.pendingSessionId) }
                                    )
                                }
                            }
                        }
                    }

                    if (!rcState.enabledByUser) {
                        MistGlassPanel {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = "远程车控已暂停",
                                    color = colors.ink,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "已开启防误触保护，点击顶部「已暂停 ▾」或下方按钮即可恢复。",
                                    color = colors.muted,
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp
                                )
                                WhisperPillButton(
                                    text = "恢复远程车控",
                                    active = true,
                                    onClick = { viewModel.setRemoteControlEnabled(true) }
                                )
                            }
                        }
                    } else {
                        when (page) {
                            0 -> {
                                val summaryParts = buildList {
                                    add(if (isLocked) "已落锁" else "未落锁")
                                    if (isTrunkOpen) add("尾门开启")
                                    climate?.interiorTempC?.let { add("车内 ${fmtOne(it)}°") }
                                    if (isAcOn) add("空调 ${fmtOne(climateTemp)}°")
                                }.joinToString(" · ")

                                // Live top-down wireframe cabin SVG
                                RemoteCabinVectorStage(
                                    locked = isLocked,
                                    trunkOpen = isTrunkOpen,
                                    windowState = effectiveWindowState,
                                    acOn = isAcOn,
                                    targetTemp = climateTemp,
                                    rapidMode = isRapidWarm || isRapidCool,
                                    driverHeatLevel = driverHeatLvl,
                                    driverVentLevel = driverVentLvl,
                                    passHeatLevel = passHeatLvl,
                                    passVentLevel = passVentLvl,
                                    steeringHeat = isSteeringHeat,
                                    defrost = isDefrost,
                                    cabinVent = isCabinVent,
                                    statusSummary = summaryParts,
                                    sonarSeq = sonarSeq,
                                    flashSeq = flashSeq
                                )

                                // 1. 4-Column Frosted Hairline Quick-Action Strip
                            val busy = rcState.isExecuting || rcState.isRunningPlan || rcState.isSavingPlan || uiState.bookingChargeSaving
                                MistGlassPanel {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(IntrinsicSize.Min)
                                    ) {
                                        HairlineVectorStripButton(
                                            label = "锁车",
                                            active = isLocked,
                                            enabled = !busy,
                                            onClick = { dispatchAction("lock_doors") },
                                            modifier = Modifier.weight(1f)
                                        ) { clr -> LockVectorIcon(unlocked = false, color = clr) }

                                        Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(colors.line))

                                        HairlineVectorStripButton(
                                            label = "解锁 ·",
                                            active = !isLocked,
                                            enabled = !busy,
                                            onClick = { dispatchAction("unlock_doors") },
                                            modifier = Modifier.weight(1f)
                                        ) { clr -> LockVectorIcon(unlocked = true, color = clr) }

                                        Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(colors.line))

                                        HairlineVectorStripButton(
                                            label = if (isTrunkOpen) "锁尾门" else "开尾门 ·",
                                            active = isTrunkOpen,
                                            enabled = !busy,
                                            onClick = {
                                                dispatchAction(if (isTrunkOpen) "lock_trunk" else "unlock_trunk")
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) { clr -> TrunkVectorIcon(color = clr) }

                                        Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(colors.line))

                                        HairlineVectorStripButton(
                                            label = "寻车",
                                            active = false,
                                            enabled = !busy,
                                            onClick = { dispatchAction("find_car_flash") },
                                            modifier = Modifier.weight(1f)
                                        ) { clr -> FlashVectorIcon(color = clr) }
                                    }
                                }

                                // 2. Hairline Window 3-State Rail + Horn-Flash shortcut
                                MistGlassPanel {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 11.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("车窗", color = colors.muted, fontSize = 12.sp)
                                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                            listOf(
                                                Triple("closed", "闭窗", "close_windows"),
                                                Triple("vent", "透气 ·", "vent_windows"),
                                                Triple("open", "全开 ·", "open_windows")
                                            ).forEach { (key, lbl, act) ->
                                                val active = effectiveWindowState == key
                                                Column(
                                                    horizontalAlignment = Alignment.CenterHorizontally,
                                                    modifier = Modifier.clickable(enabled = !busy, role = Role.Button) {
                                                        dispatchAction(act) { windowUiOverride = key }
                                                    }
                                                ) {
                                                    Text(
                                                        text = lbl,
                                                        color = if (active) colors.activeInk else colors.muted,
                                                        fontSize = 12.sp,
                                                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
                                                    )
                                                    Spacer(modifier = Modifier.height(3.dp))
                                                    Box(
                                                        modifier = Modifier
                                                            .width(24.dp)
                                                            .height(1.5.dp)
                                                            .background(if (active) colors.accent else Color.Transparent)
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = "鸣笛",
                                            color = colors.muted,
                                            fontSize = 12.sp,
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .border(1.dp, colors.lineStrong, CircleShape)
                                                .clickable(enabled = !busy, role = Role.Button) {
                                                    dispatchAction("find_car_horn_flash")
                                                }
                                                .padding(horizontal = 10.dp, vertical = 3.dp)
                                        )
                                    }
                                }

                                if (engineVehicle != null) {
                                    MistGlassPanel {
                                        Row(
                                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Text(if (stopping) "远程熄火" else "远程启动发动机", color = colors.ink, fontSize = 15.sp)
                                                    Text(
                                                        "测试中",
                                                        color = colors.accent,
                                                        fontSize = 11.sp,
                                                        modifier = Modifier
                                                            .clip(CircleShape)
                                                            .border(1.dp, colors.accent.copy(alpha = 0.5f), CircleShape)
                                                            .padding(horizontal = 7.dp, vertical = 1.dp)
                                                    )
                                                }
                                                Text(
                                                    engineBlock ?: if (stopping) "测试功能 · 发动机远程运行中，熄火前会再次核对车况"
                                                        else "测试功能（未实车验证）· 仅限室外通风处，启动前会再次检查车况",
                                                    color = colors.muted, fontSize = 12.sp
                                                )
                                            }
                                            TextButton(
                                                enabled = !busy && !refreshing && engineBlock == null &&
                                                    rcState.pendingSessionId.isBlank(),
                                                onClick = {
                                                    val car = engineVehicle.plateMasked.ifBlank { engineVehicle.vinMasked }
                                                    dispatchAction(engineAction, paramSummary = "目标车辆  $car")
                                                }
                                            ) { Text(if (stopping) "熄火" else "启动") }
                                        }
                                    }
                                }

                                // 3. Frosted Glass Climate Atelier Panel
                                val warmColor = if (colors.isDark) Color(0xFFE6B450) else Color(0xFFC97A16)
                                val acAccent = if (climateTemp >= 24.0) warmColor else colors.accent
                                MistGlassPanel {
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                AcFanVectorIcon(
                                                    spinning = isAcOn,
                                                    fast = isRapidWarm || isRapidCool,
                                                    color = if (isAcOn) acAccent else colors.muted
                                                )
                                                Text("座舱空调", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                                Text(
                                                    text = if (isAcOn) "${climateDuration}m 运行" else "待机",
                                                    color = colors.subtle,
                                                    fontSize = 11.sp,
                                                    fontFamily = FontFamily.Monospace
                                                )
                                            }
                                            MistHairlineSwitch(
                                                checked = isAcOn,
                                                enabled = !busy,
                                                activeColor = acAccent,
                                                onCheckedChange = { enable ->
                                                    if (enable) {
                                                        val safeTemp = ((climateTemp.coerceIn(15.5, 30.0) * 10.0).roundToLong() / 10.0)
                                                        dispatchAction(
                                                            "climate_start",
                                                            mapOf("temperature" to safeTemp, "durationMin" to climateDuration)
                                                        )
                                                    } else {
                                                        dispatchAction("climate_stop")
                                                    }
                                                }
                                            )
                                        }

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(32.dp)
                                                    .clip(CircleShape)
                                                    .border(1.dp, colors.lineStrong, CircleShape)
                                                    .clickable(role = Role.Button) {
                                                        climateTemp = (climateTemp - 0.5).coerceAtLeast(15.5)
                                                    },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text("−", color = colors.ink, fontSize = 16.sp)
                                            }
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                horizontalAlignment = Alignment.CenterHorizontally
                                            ) {
                                                Text(
                                                    text = "${String.format(Locale.US, "%.1f", climateTemp)}°",
                                                    color = colors.ink,
                                                    fontSize = 26.sp,
                                                    fontWeight = FontWeight.Light,
                                                    fontFamily = FontFamily.Monospace
                                                )
                                                Slider(
                                                    value = climateTemp.toFloat(),
                                                    onValueChange = { raw ->
                                                        climateTemp = ((raw * 2f).roundToInt() / 2.0).coerceIn(15.5, 30.0)
                                                    },
                                                    valueRange = 15.5f..30.0f,
                                                    colors = SliderDefaults.colors(
                                                        thumbColor = acAccent,
                                                        activeTrackColor = acAccent,
                                                        inactiveTrackColor = colors.lineStrong
                                                    )
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .size(32.dp)
                                                    .clip(CircleShape)
                                                    .border(1.dp, colors.lineStrong, CircleShape)
                                                    .clickable(role = Role.Button) {
                                                        climateTemp = (climateTemp + 0.5).coerceAtMost(30.0)
                                                    },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text("+", color = colors.ink, fontSize = 16.sp)
                                            }
                                        }

                                        HorizontalDivider(thickness = 1.dp, color = colors.line)

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                                listOf(10, 15, 30).forEach { mins ->
                                                    val sel = climateDuration == mins
                                                    Text(
                                                        text = "${mins}m",
                                                        color = if (sel) colors.ink else colors.subtle,
                                                        fontSize = 12.sp,
                                                        fontFamily = FontFamily.Monospace,
                                                        fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                                        modifier = Modifier
                                                            .clickable { climateDuration = mins }
                                                            .padding(vertical = 2.dp)
                                                    )
                                                }
                                            }
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                HairlineTogglePill(
                                                    text = "极速升温",
                                                    active = isRapidWarm,
                                                    activeColor = warmColor,
                                                    enabled = !busy,
                                                    onClick = {
                                                        dispatchAction(
                                                            "rapid_warm",
                                                            mapOf("enable" to !isRapidWarm, "durationMin" to climateDuration)
                                                        )
                                                    }
                                                )
                                                HairlineTogglePill(
                                                    text = "极速降温",
                                                    active = isRapidCool,
                                                    activeColor = colors.accent,
                                                    enabled = !busy,
                                                    onClick = {
                                                        dispatchAction(
                                                            "rapid_cool",
                                                            mapOf("enable" to !isRapidCool, "durationMin" to climateDuration)
                                                        )
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }

                                // 4. Direct Dual-Seat Hairline Sheet (Zero 3-step indirection!)
                                MistGlassPanel {
                                    SeatHairlineControlRow(
                                        seatTitle = "主驾座椅",
                                        heatLevel = driverHeatLvl,
                                        ventLevel = driverVentLvl,
                                        warmColor = warmColor,
                                        enabled = !busy,
                                        onCycleHeat = { next ->
                                            dispatchAction(
                                                "seat_heat",
                                                mapOf("seat" to "driver", "level" to next, "durationMin" to climateDuration)
                                            ) {
                                                driverHeatLvl = next
                                                if (next > 0) driverVentLvl = 0
                                            }
                                        },
                                        onCycleVent = { next ->
                                            dispatchAction(
                                                "seat_ventilation",
                                                mapOf("seat" to "driver", "level" to next, "durationMin" to climateDuration)
                                            ) {
                                                driverVentLvl = next
                                                if (next > 0) driverHeatLvl = 0
                                            }
                                        }
                                    )
                                    HorizontalDivider(thickness = 1.dp, color = colors.line)
                                    SeatHairlineControlRow(
                                        seatTitle = "副驾座椅",
                                        heatLevel = passHeatLvl,
                                        ventLevel = passVentLvl,
                                        warmColor = warmColor,
                                        enabled = !busy,
                                        onCycleHeat = { next ->
                                            dispatchAction(
                                                "seat_heat",
                                                mapOf("seat" to "passenger", "level" to next, "durationMin" to climateDuration)
                                            ) {
                                                passHeatLvl = next
                                                if (next > 0) passVentLvl = 0
                                            }
                                        },
                                        onCycleVent = { next ->
                                            dispatchAction(
                                                "seat_ventilation",
                                                mapOf("seat" to "passenger", "level" to next, "durationMin" to climateDuration)
                                            ) {
                                                passVentLvl = next
                                                if (next > 0) passHeatLvl = 0
                                            }
                                        }
                                    )
                                    Text(
                                        text = "轻点切换 1–3 档，长按开启 1 档或直接关闭",
                                        color = colors.muted,
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                                    )
                                }

                                // 5. Direct Comfort Hairline Switch List
                                MistGlassPanel {
                                    ComfortHairlineSwitchRow(
                                        label = "方向盘加热",
                                        checked = isSteeringHeat,
                                        activeColor = warmColor,
                                        enabled = !busy,
                                        onToggle = { next ->
                                            dispatchAction(
                                                "steering_heat",
                                                mapOf("enable" to next, "durationMin" to climateDuration)
                                            )
                                        }
                                    ) { clr -> SteeringVectorIcon(color = clr) }
                                    HorizontalDivider(thickness = 1.dp, color = colors.line)
                                    ComfortHairlineSwitchRow(
                                        label = "前风挡除霜",
                                        checked = isDefrost,
                                        activeColor = colors.accent,
                                        enabled = !busy,
                                        onToggle = { next ->
                                            dispatchAction(
                                                "defrost",
                                                mapOf("enable" to next, "durationMin" to climateDuration)
                                            )
                                        }
                                    ) { clr -> DefrostVectorIcon(color = clr) }
                                    HorizontalDivider(thickness = 1.dp, color = colors.line)
                                    ComfortHairlineSwitchRow(
                                        label = "座舱通风",
                                        checked = isCabinVent,
                                        activeColor = colors.accent,
                                        enabled = !busy,
                                        onToggle = { next ->
                                            dispatchAction(
                                                "cabin_ventilation",
                                                mapOf("enable" to next, "durationMin" to climateDuration)
                                            )
                                        }
                                    ) { clr -> CabinVentVectorIcon(color = clr) }
                                }
                            }

                            1 -> MistChargeManagementSection(
                                charging = vs?.charging,
                        vehicleKey = seatKey,
                        healthPending = pendingHealthTarget != null && vs?.charging?.healthChargingActive != pendingHealthTarget,
                                healthCommand = healthCommandLabel(healthResult, hasHealthReceipt),
                                onCheckHealth = if (hasHealthReceipt) {
                                    { viewModel.pollRemoteControlStatus(rcState.pendingSessionId) }
                                } else null,
                                socPct = vs?.energy?.socPct,
                                busy = rcState.isExecuting || rcState.isSavingPlan || rcState.isRunningPlan ||
                                    uiState.bookingChargeSaving || uiState.healthChargeBusy || rcState.isPolling,
                                bookingMessage = uiState.bookingChargeMessage,
                                bookingNeedsReview = uiState.bookingNeedsReview,
                                healthMessage = uiState.healthChargeMessage,
                                valleyResult = uiState.valleyChargeResult,
                                valleyLoading = uiState.valleyChargeLoading,
                                bookingSaving = uiState.bookingChargeSaving,
                                onDispatchAction = { actionKey, params -> dispatchAction(actionKey, params) },
                                onQueryValley = { viewModel.queryValleyCharge() },
                                onSaveBooking = { cfgBooking -> viewModel.saveBookingCharge(cfgBooking) }
                            )

                            2 -> MistDeparturePlanSection(
                                savedPlan = rcState.departurePlan,
                                rcState = rcState,
                                isCloudLinked = isCloudLinked,
                                exactAlarmAllowed = uiState.canScheduleExactAlarms,
                                onSavePlan = { plan -> viewModel.saveDeparturePlan(plan) },
                                onRunPlanNow = { viewModel.runDeparturePlanNow() }
                            )

                            else -> MistAuditLogsSection(logs = rcState.auditLogs)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HairlineVectorStripButton(
    label: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: @Composable (Color) -> Unit
) {
    val colors = MistTheme.colors
    val tint = if (active) colors.activeInk else colors.ink
    Column(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.45f)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 13.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        icon(tint)
        Text(
            text = label,
            color = tint,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1
        )
    }
}

@Composable
private fun HairlineTogglePill(
    text: String,
    active: Boolean,
    activeColor: Color,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = MistTheme.colors
    Box(
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.45f)
            .clip(CircleShape)
            .background(if (active) activeColor.copy(alpha = 0.12f) else Color.Transparent)
            .border(1.dp, if (active) activeColor else colors.lineStrong, CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            text = text,
            color = if (active) activeColor else colors.muted,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
        )
    }
}

@Composable
private fun SeatHairlineControlRow(
    seatTitle: String,
    heatLevel: Int,
    ventLevel: Int,
    warmColor: Color,
    enabled: Boolean,
    onCycleHeat: (Int) -> Unit,
    onCycleVent: (Int) -> Unit
) {
    val colors = MistTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SeatVectorIcon(color = colors.muted)
            Text(seatTitle, color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SeatLevelCyclePill(
                label = "热",
                level = heatLevel,
                activeColor = warmColor,
                enabled = enabled,
                onClick = onCycleHeat
            )
            SeatLevelCyclePill(
                label = "风",
                level = ventLevel,
                activeColor = colors.accent,
                enabled = enabled,
                onClick = onCycleVent
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SeatLevelCyclePill(
    label: String,
    level: Int,
    activeColor: Color,
    enabled: Boolean,
    onClick: (Int) -> Unit
) {
    val colors = MistTheme.colors
    val active = level > 0
    Row(
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.45f)
            .clip(CircleShape)
            .background(if (active) activeColor.copy(alpha = 0.12f) else Color.Transparent)
            .border(1.dp, if (active) activeColor else colors.line, CircleShape)
            .combinedClickable(
                enabled = enabled,
                role = Role.Button,
                onClickLabel = "切换档位",
                onLongClickLabel = if (active) "关闭" else "开启一档",
                onLongClick = { onClick(nextSeatLevel(level, longPress = true)) },
                onClick = { onClick(nextSeatLevel(level, longPress = false)) }
            )
            .heightIn(min = 48.dp)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = label,
            color = if (active) activeColor else colors.muted,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
        )
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            for (i in 1..3) {
                Box(
                    modifier = Modifier
                        .width(9.dp)
                        .height(2.dp)
                        .clip(CircleShape)
                        .background(if (i <= level) activeColor else colors.lineStrong)
                )
            }
        }
    }
}

@Composable
private fun ComfortHairlineSwitchRow(
    label: String,
    checked: Boolean,
    activeColor: Color,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    icon: @Composable (Color) -> Unit
) {
    val colors = MistTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            icon(if (checked) activeColor else colors.muted)
            Text(label, color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
        MistHairlineSwitch(
            checked = checked,
            enabled = enabled,
            activeColor = activeColor,
            onCheckedChange = onToggle
        )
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
            fontWeight = FontWeight.Medium
        )
        Text(
            text = "首次开启车控需完整阅读以下 5 项安全条款（${if (isCloudLinked) "云端联动强制 ${requiredSec} 秒" else "单机模式 ${requiredSec} 秒"}倒计时，不影响日常签到）：",
            color = colors.muted,
            fontSize = 12.sp,
            lineHeight = 18.sp
        )
        MistGlassPanel {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                listOf(
                    "1. 物理动作安全：远程解锁车门、开关车窗、解锁后备箱与启动空调均会触发实车动作，请在确认周边环境安全且车内无人员/宠物时操作。",
                    "2. 12V 蓄电池与能耗：高频唤醒车辆或长时间开启空调、座椅/方向盘加热及除霜会消耗动力电池与 12V 电瓶电量。",
                    "3. 无线延迟与异步回执：蜂窝信号波动可能导致指令延迟或回执滞后，请以实车物理状态为准，切勿仅凭提示离开未锁车辆。",
                    "4. 账号会话边界：云端联动模式经服务端托管代理实现零顶号；单机直连模式与官方 App 存在单设备会话互斥。",
                    "5. 合规自用责任：车控 PIN 仅单次内存透传、绝不落盘或入日志，一切操作后果由车主本人自行承担。"
                ).forEach { line ->
                    Text(
                        text = line,
                        color = colors.text,
                        fontSize = 13.sp,
                        lineHeight = 20.sp
                    )
                }
            }
        }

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
                .background(if (canSubmit) colors.accent.copy(alpha = 0.14f) else colors.barTrack)
                .border(1.dp, if (canSubmit) colors.accent else colors.line, CircleShape)
                .clickable(enabled = canSubmit, role = Role.Button, onClick = onAccept),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (rcState.disclaimerCountdownRemainingSec > 0) {
                    "请等待阅读倒计时 (${rcState.disclaimerCountdownRemainingSec}s)"
                } else {
                    "我已理解风险，启用远程车控"
                },
                color = if (canSubmit) colors.activeInk else colors.muted,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistChargeManagementSection(
    charging: VehicleChargingStatus?,
    vehicleKey: String,
    healthPending: Boolean,
    healthCommand: String,
    onCheckHealth: (() -> Unit)?,
    socPct: Double?,
    busy: Boolean,
    valleyResult: ValleyChargeResult?,
    valleyLoading: Boolean,
    bookingSaving: Boolean,
    bookingMessage: String,
    bookingNeedsReview: Boolean,
    healthMessage: String,
    onDispatchAction: (String, Map<String, Any?>) -> Unit,
    onQueryValley: () -> Unit,
    onSaveBooking: (BookingChargeConfig) -> Unit
) {
    val colors = MistTheme.colors
    val appliedSoc = (charging?.targetSoc ?: 90).coerceIn(50, 100)
    var targetSoc by remember(vehicleKey, charging?.targetSoc) { mutableIntStateOf(appliedSoc) }
    val savedEnabled = charging?.bookingEnabled == true || charging?.isScheduledCharging == true ||
        charging?.chargePhaseCode == "scheduled" ||
        (charging?.bookingEnabled == null && !charging?.scheduledStart.isNullOrBlank())
    fun BookingChargeConfig.targetKey() = when {
        observedSingleDaily != null -> "daily/${observedSingleDaily.start}/${observedSingleDaily.end}/${observedSingleDaily.model}"
        observedTimerId != null -> "timer/$observedTimerId"
        observedGroup -> "group/$groupId"
        else -> "new"
    }
    fun BookingChargeConfig.targetLabel() = when {
        observedSingleDaily != null -> "每日预约（单时段）"
        observedTimerId != null -> "每日定时器 $observedTimerId"
        else -> "多时段分组 $groupId"
    }
    val options = charging?.inactiveBookingOptions.orEmpty()
    val original = BookingChargeConfig(
        enabled = savedEnabled,
        startTime = normalizeClockTime(charging?.scheduledStart).orEmpty(),
        endTime = normalizeClockTime(charging?.scheduledEnd).orEmpty(),
        groupId = charging?.bookingGroupId ?: 1,
        observedGroup = charging?.bookingGroupId != null,
        observedTimerId = charging?.bookingTimerId,
        observedSingleDaily = charging?.singleDailyBooking,
        priorityToSoc = charging?.bookingPriorityToSoc == true
    )
    val originalKey = "$vehicleKey/${charging?.bookingSource}/${original.targetKey()}"
    val optionKeys = options.map { it.targetKey() }.toSet()
    var selectedTarget by rememberSaveable(originalKey, optionKeys) {
        mutableStateOf<String?>(null)
    }
    val selection = options.firstOrNull { it.targetKey() == selectedTarget }
    val plan = selection ?: original
    val savedStart = plan.startTime
    val savedEnd = plan.endTime
    val savedRepeat = charging?.bookingRepeat != false
    val savedPriority = plan.priorityToSoc
    val key = "$originalKey/${plan.targetKey()}"
    // An older or partial refresh must never replace a time the user is editing.
    var editedEnabled by rememberSaveable(originalKey, optionKeys) { mutableStateOf<Boolean?>(null) }
    var editedStart by rememberSaveable(key) { mutableStateOf<String?>(null) }
    var editedEnd by rememberSaveable(key) { mutableStateOf<String?>(null) }
    var editedRepeat by rememberSaveable(key) { mutableStateOf<Boolean?>(null) }
    var editedPriority by rememberSaveable(key) { mutableStateOf<Boolean?>(null) }
    val bookingEnabled = editedEnabled ?: savedEnabled
    val bookingStart = editedStart ?: savedStart
    val bookingEnd = editedEnd ?: savedEnd
    val bookingRepeat = editedRepeat ?: savedRepeat
    val bookingPrioritySoc = editedPriority ?: savedPriority
    val submitRepeat = if (bookingEnabled) bookingRepeat else savedRepeat
    val needsTarget = bookingRepeat && options.isNotEmpty() && selection == null
    fun resetDraft() {
        editedEnabled = null
        editedStart = null
        editedEnd = null
        editedRepeat = null
        editedPriority = null
    }
    var showChargeDetails by rememberSaveable(vehicleKey) { mutableStateOf(false) }
    LaunchedEffect(bookingNeedsReview, vehicleKey) {
        if (bookingNeedsReview) showChargeDetails = true
    }
    val start = normalizeClockTime(bookingStart)
    val end = normalizeClockTime(bookingEnd)
    val startValid = start != null
    val endValid = end != null && end != start
    val canSave = !busy && !needsTarget && if (bookingEnabled) startValid && endValid else
        savedEnabled && (savedStart.isNotBlank() || charging?.bookingStartOnPlug == true) && savedEnd.isNotBlank()
    val draftChanged = bookingEnabled != savedEnabled || bookingStart != savedStart || bookingEnd != savedEnd ||
        bookingRepeat != savedRepeat || bookingPrioritySoc != savedPriority
    LaunchedEffect(draftChanged, bookingSaving) {
        if (!bookingSaving && !draftChanged) resetDraft()
    }
    val readback = if (bookingSaving || bookingNeedsReview) "上次回读 · " + chargeReservationLabel(charging)
        else chargeReservationLabel(charging)
    val socDirty = targetSoc != appliedSoc
    val phase = charging?.phase ?: ChargePhase.UNKNOWN
    val isCharging = phase.isCharging

    RemoteBatteryVectorStage(
        socPct = socPct,
        targetSoc = targetSoc,
        isPluggedIn = charging?.isPluggedIn == true,
        isCharging = isCharging,
        isSuperCharging = phase == ChargePhase.SUPER_CHARGING,
        isScheduledCharging = phase == ChargePhase.SCHEDULED,
        statusLabel = liveChargeLabel(charging)
    )

    // Centered frosted hairline Start/Stop pill
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(if (colors.isDark) Color(0x94252931) else Color(0x8CFFFFFF))
                .border(1.dp, if (isCharging) colors.lineStrong else colors.charge, CircleShape)
                .clickable(enabled = !busy, role = Role.Button) {
                    onDispatchAction(if (isCharging) "charge_stop" else "charge_start", emptyMap())
                }
                .padding(horizontal = 26.dp, vertical = 9.dp)
        ) {
            Text(
                text = if (isCharging) "停止充电" else "开始充电",
                color = if (isCharging) colors.ink else colors.charge,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }

    MistGlassPanel {
        // Do not render a missing status as an OFF switch. In that case, let the
        // user choose the direction explicitly, without guessing the previous state.
        val health = charging?.healthChargingActive
        val unsupported = charging?.healthChargingSupported == false && health != true
        val healthInteractive = !busy && !healthPending && !unsupported
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (health != null) Modifier.clickable(enabled = healthInteractive, role = Role.Switch) {
                    onDispatchAction(if (health) "health_charge_stop" else "health_charge_start", emptyMap())
                } else Modifier)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("健康充电", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                val healthStatus = when {
                    health == true -> "原车已开启"
                    unsupported -> "车辆反馈暂不支持"
                    health == false -> "原车已关闭"
                    else -> charging?.healthChargingSignal.orEmpty().ifBlank { "车辆暂未上报开关状态" }
                }
                Text(healthStatus, color = if (health == true) colors.charge else colors.muted, fontSize = 11.sp)
                if (healthPending) Text("等待车辆回执", color = colors.muted, fontSize = 11.sp)
            }
            if (health != null) {
                MistHairlineSwitch(
                    checked = health,
                    enabled = healthInteractive,
                    activeColor = colors.charge,
                    onCheckedChange = { enable ->
                        onDispatchAction(if (enable) "health_charge_start" else "health_charge_stop", emptyMap())
                    }
                )
            } else if (!unsupported && !healthPending) {
                TextButton(enabled = !busy, onClick = { onDispatchAction("health_charge_start", emptyMap()) }) {
                    Text("开启", color = colors.charge, fontSize = 12.sp)
                }
                TextButton(enabled = !busy, onClick = { onDispatchAction("health_charge_stop", emptyMap()) }) {
                    Text("关闭", color = colors.muted, fontSize = 12.sp)
                }
            }
        }

        if (healthCommand.isNotBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(healthCommand, color = colors.ink, fontSize = 12.sp, modifier = Modifier.weight(1f))
                if (onCheckHealth != null) {
                    WhisperPillButton(text = "查询回执", enabled = !busy, onClick = onCheckHealth)
                }
            }
        }
        if (healthMessage.isNotBlank()) {
            Text(
                healthMessage, color = colors.muted, fontSize = 12.sp, lineHeight = 17.sp,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
            )
        }
        HorizontalDivider(thickness = 1.dp, color = colors.line)

        // 2. Target SOC slider + presets + smart apply
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("目标充电上限", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text("$targetSoc%", color = colors.ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace)
            }
            Slider(
                value = targetSoc.toFloat(),
                onValueChange = { raw -> targetSoc = ((raw / 5f).roundToInt() * 5).coerceIn(50, 100) },
                valueRange = 50f..100f,
                steps = 9,
                colors = SliderDefaults.colors(
                    thumbColor = colors.ink,
                    activeTrackColor = colors.ink,
                    inactiveTrackColor = colors.lineStrong
                )
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    listOf(80, 90, 100).forEach { preset ->
                        val sel = targetSoc == preset
                        Text(
                            text = "$preset%",
                            color = if (sel) colors.ink else colors.subtle,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.clickable { targetSoc = preset }
                        )
                    }
                }
                HairlineTogglePill(
                    text = if (socDirty) "应用 $targetSoc%" else "已同步",
                    active = socDirty,
                    activeColor = colors.accent,
                    enabled = !busy,
                    onClick = { onDispatchAction("charge_target_soc", mapOf("soc" to targetSoc)) }
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        // 3. Peak-Valley & Booking Charge with 24h hairline ruler
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("一键峰谷 · 预约充电", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    val sub = valleyResult?.takeIf { it.ok }?.let { vr ->
                        val loc = listOf(vr.province, vr.city).filter { it.isNotBlank() }.joinToString(" ")
                        val win = vr.optimalTime.ifBlank { "${vr.startTime}–${vr.endTime}" }
                        "推荐波谷 · $loc $win"
                    } ?: "基于车辆定位自动匹配波谷"
                    Text(sub, color = colors.muted, fontSize = 11.sp)
                }
                HairlineTogglePill(
                    text = if (valleyLoading) "查询中…" else "查波谷",
                    active = false,
                    activeColor = colors.accent,
                    enabled = !valleyLoading && !busy,
                    onClick = onQueryValley
                )
            }

            valleyResult?.let { vr ->
                if (vr.ok && vr.startTime.isNotBlank() && vr.endTime.isNotBlank()) {
                    HairlineTogglePill(
                        text = "填入并启用 ${vr.startTime}–${vr.endTime}",
                        active = true,
                        activeColor = colors.accent,
                        enabled = !busy && !needsTarget,
                        onClick = {
                            editedStart = vr.startTime
                            editedEnd = vr.endTime
                            editedEnabled = true
                            onSaveBooking(
                                plan.copy(
                                    enabled = true,
                                    startTime = vr.startTime,
                                    endTime = vr.endTime,
                                    priorityToSoc = bookingPrioritySoc,
                                    repeat = bookingRepeat
                                )
                            )
                        }
                    )
                } else if (!vr.ok && vr.message.isNotBlank()) {
                    Text(vr.message, color = colors.tail, fontSize = 11.sp)
                }
            }

            Text(readback, color = colors.ink, fontSize = 12.sp, lineHeight = 18.sp)
            if (options.isNotEmpty() && bookingRepeat) {
                Text(if (options.any { it.observedSingleDaily != null })
                    "领克 App 只有一组时段时，请选「每日预约（单时段）」，核对时间后保存。"
                    else "点选要开启的预约，核对时段后保存", fontSize = 11.sp, color = colors.muted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (option in options) {
                        val clock = if (option.startTime.isNotEmpty() && option.endTime.isNotEmpty())
                            " · ${option.startTime}–${option.endTime}" else ""
                        HairlineTogglePill(
                            text = option.targetLabel() + clock,
                            active = option.targetKey() == selection?.targetKey(),
                            activeColor = colors.accent,
                            enabled = !busy,
                            onClick = {
                                selectedTarget = option.targetKey()
                                editedEnabled = true
                            }
                        )
                    }
                }
            }
            val target = when {
                !submitRepeat -> "单次预约"
                plan.observedSingleDaily != null || plan.observedTimerId != null || plan.observedGroup -> plan.targetLabel()
                else -> null
            }
            if (!needsTarget && target != null && (bookingEnabled || savedEnabled)) {
                Text("保存将${if (bookingEnabled) "开启" else "关闭"} · $target", fontSize = 12.sp, color = colors.muted)
            }
            if (!charging?.chargeReadbackSummary.isNullOrBlank()) {
                Text(
                    if (showChargeDetails) "收起充电回读" else "查看充电回读",
                    fontSize = 12.sp, color = colors.accent,
                    modifier = Modifier.clickable(role = Role.Button) { showChargeDetails = !showChargeDetails }
                        .padding(vertical = 5.dp)
                )
                if (showChargeDetails) {
                    val details = charging?.chargeReadbackSummary.orEmpty()
                    val clipboard = LocalClipboardManager.current
                    var copied by remember(details) { mutableStateOf(false) }
                    Text(details, fontSize = 12.sp, lineHeight = 18.sp, color = colors.muted)
                    Text(
                        if (copied) "已复制回读" else "复制充电回读",
                        color = colors.accent, fontSize = 12.sp,
                        modifier = Modifier.clickable(role = Role.Button) {
                            clipboard.setText(AnnotatedString(details))
                            copied = true
                        }.padding(vertical = 6.dp)
                    )
                }
            }
            if (draftChanged) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("下方是编辑中的设置，以原车回读为准", fontSize = 11.sp, color = colors.muted,
                        modifier = Modifier.weight(1f))
                    TextButton(enabled = !busy, onClick = {
                        resetDraft()
                    }) { Text("还原", color = colors.accent, fontSize = 12.sp) }
                }
            }
            ValleyTimelineRuler(
                startHm = bookingStart,
                endHm = bookingEnd,
                enabled = bookingEnabled
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("启用预约窗口", color = colors.ink, fontSize = 12.sp)
                MistHairlineSwitch(
                    checked = bookingEnabled,
                    activeColor = colors.accent,
                    enabled = !busy,
                    onCheckedChange = { editedEnabled = it }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = bookingStart,
                    enabled = bookingEnabled && !busy && !needsTarget,
                    onValueChange = { editedStart = it.replace('：', ':').take(5) },
                    label = { Text("开始", fontSize = 11.sp) },
                    isError = bookingEnabled && !startValid && bookingStart.isNotBlank(),
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = bookingEnd,
                    enabled = bookingEnabled && !busy && !needsTarget,
                    onValueChange = { editedEnd = it.replace('：', ':').take(5) },
                    label = { Text("结束", fontSize = 11.sp) },
                    isError = bookingEnabled && !endValid && bookingEnd.isNotBlank(),
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                )
            }

            if (needsTarget) {
                Text(if (options.size == 1) "其他预约编号不完整，请核对上方可选的预约。"
                    else "有多条已关闭的预约，请先在上方选择一条。", fontSize = 11.sp, color = colors.muted)
            } else if (!bookingEnabled && !savedEnabled) {
                Text("请先开启预约窗口，再设定时段并保存。", fontSize = 11.sp, color = colors.muted)
            } else if (bookingEnabled && plan.targetKey() == original.targetKey() && charging?.bookingStartOnPlug == true && bookingStart.isBlank()) {
                Text("当前为插枪后开始。填写开始时间并保存，可改为定时开始。", fontSize = 11.sp, color = colors.muted)
            } else if (bookingEnabled && (!startValid || !endValid)) {
                Text("请输入不同的起止时间，例如 22:00 到 08:00。", fontSize = 11.sp, color = colors.alertText)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HairlineTogglePill(
                    text = if (bookingRepeat) "每日重复: 开" else "每日重复: 关",
                    active = bookingRepeat,
                    activeColor = colors.accent,
                    enabled = bookingEnabled && !busy,
                    onClick = { editedRepeat = !bookingRepeat }
                )
                if (!needsTarget && plan.observedSingleDaily == null && plan.observedTimerId == null &&
                    (plan.observedGroup || charging?.bookingSource != "每日") && bookingRepeat) {
                    HairlineTogglePill(
                        text = if (bookingPrioritySoc) "优先目标电量: 开" else "优先目标电量: 关",
                        active = bookingPrioritySoc,
                        activeColor = colors.accent,
                        enabled = bookingEnabled && !busy,
                        onClick = { editedPriority = !bookingPrioritySoc }
                    )
                }
            }

            if (bookingMessage.isNotBlank()) {
                Text(bookingMessage, color = colors.ink, fontSize = 12.sp, lineHeight = 18.sp)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .border(1.dp, if (canSave) colors.ink else colors.line, CircleShape)
                    .clickable(
                        enabled = canSave,
                        role = Role.Button
                    ) {
                        onSaveBooking(
                            plan.copy(
                                enabled = bookingEnabled,
                                startTime = if (bookingEnabled) start ?: savedStart else savedStart,
                                endTime = if (bookingEnabled) end ?: savedEnd else savedEnd,
                                priorityToSoc = bookingPrioritySoc,
                                observedGroup = submitRepeat && plan.observedGroup,
                                observedTimerId = plan.observedTimerId.takeIf { submitRepeat },
                                observedSingleDaily = plan.observedSingleDaily.takeIf { submitRepeat },
                                repeat = submitRepeat
                            )
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = when {
                        bookingSaving -> "正在下发并核对…"
                        needsTarget -> "请先选择预约"
                        bookingEnabled -> "保存并启用预约"
                        savedEnabled -> "关闭原车预约"
                        else -> "预约窗口未开启"
                    },
                    color = if (canSave) colors.ink else colors.subtle,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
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
    exactAlarmAllowed: Boolean,
    onSavePlan: (DeparturePlanConfig) -> Unit,
    onRunPlanNow: () -> Unit
) {
    val colors = MistTheme.colors
    val context = LocalContext.current
    val planSaver = remember {
        Saver<DeparturePlanConfig, String>(
            save = { Json.encodeToString(DeparturePlanConfig.serializer(), it) },
            restore = { runCatching { Json.decodeFromString(DeparturePlanConfig.serializer(), it) }.getOrNull() }
        )
    }
    var draft by rememberSaveable(savedPlan, stateSaver = planSaver) { mutableStateOf(savedPlan) }
    var timeText by rememberSaveable(savedPlan.time) { mutableStateOf(savedPlan.time) }
    val normalizedTime = normalizeClockTime(timeText)
    val timeValid = normalizedTime != null

    MistGlassPanel {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("预约出行准备", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text(
                    text = if (isCloudLinked) "原车同步 · 云端定时兜底" else "原车同步 · 本机定时兜底",
                    color = colors.muted,
                    fontSize = 11.sp
                )
            }
            MistHairlineSwitch(
                checked = draft.enabled,
                activeColor = colors.accent,
                enabled = !rcState.isSavingPlan && !rcState.isRunningPlan,
                onCheckedChange = { draft = draft.copy(enabled = it) }
            )
        }

        val timed = draft.mode != "native_only" && draft.hasAnyLocalComfortAction()
        val trigger = normalizedTime?.let { DepartureTiming.triggerTime(draft.copy(time = it)) }
        val scheduleNote = buildList {
            if (!draft.enabled) add("计划已关闭。开启并保存后才会自动执行。")
            if (draft.enabled && timed && trigger != null) {
                val source = if (isCloudLinked) "云端" else "本机"
                val prefix = if (trigger > normalizedTime.orEmpty()) "前一天 " else ""
                add("${source}将于 $prefix$trigger 开始准备 · 提前 ${draft.durationMin} 分钟")
                add("只在勾选的出发日生效。已进入准备时段时，保存后将立即执行一次。")
                if (!isCloudLinked && !exactAlarmAllowed) add("精确闹钟权限未开启，系统可能延迟执行。请在系统设置中允许闹钟和提醒。")
            }
            if (savedPlan.enabled && savedPlan.localFallbackActive) {
                add(if (isCloudLinked) "云端定时已启用" else "本机定时已启用")
            }
            if (savedPlan.nativeMessage.isNotBlank()) add(savedPlan.nativeMessage)
            if (!isCloudLinked && rcState.isRunningPlan) {
                add(rcState.statusMessage.ifBlank { "正在执行预约出行准备…" })
            } else if (savedPlan.lastLocalRunSummary.isNotBlank()) {
                val time = savedPlan.lastLocalRunAtIso.take(16).replace('T', ' ')
                add("上次执行 $time · ${savedPlan.lastLocalRunSummary}")
            }
        }
        if (scheduleNote.isNotEmpty()) {
            Text(
                text = scheduleNote.joinToString("\n"),
                color = if (savedPlan.nativeStatus == "failed" && !savedPlan.localFallbackActive) colors.alertText else colors.muted,
                fontSize = 12.sp, lineHeight = 18.sp,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
            )
        }
        if (draft.enabled && timed && !isCloudLinked && !exactAlarmAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            TextButton(
                onClick = {
                    runCatching {
                        context.startActivity(Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")
                        ))
                    }.onFailure {
                        android.widget.Toast.makeText(context, "请在系统设置中允许闹钟和提醒", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            ) { Text("允许准时提醒", color = colors.accent) }
        }
        HorizontalDivider(thickness = 1.dp, color = colors.line)

        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(
                "native_fallback" to if (isCloudLinked) "原车同步 + 云端定时" else "原车同步 + 本机定时（推荐）",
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
                    timeText = raw.replace('：', ':').replace('.', ':').take(5)
                },
                label = { Text("出发时刻 (HH:MM，如 07:30)", fontSize = 12.sp) },
                isError = !timeValid,
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            listOf(1 to "一", 2 to "二", 3 to "三", 4 to "四", 5 to "五", 6 to "六", 7 to "日").forEach { (d, name) ->
                val selected = d in draft.days
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(if (selected) colors.accent.copy(alpha = 0.12f) else Color.Transparent)
                        .border(1.dp, if (selected) colors.accent else colors.line, CircleShape)
                        .clickable {
                            val nextDays = if (selected) (draft.days - d).ifEmpty { listOf(d) } else (draft.days + d).distinct().sorted()
                            draft = draft.copy(days = nextDays)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(name, color = if (selected) colors.activeInk else colors.muted, fontSize = 11.sp)
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (draft.mode != "native_only") {
                Text("提前准备时长", color = colors.muted, fontSize = 12.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(5, 10, 15, 20, 30).forEach { minutes ->
                        HairlineTogglePill(
                            "${minutes} 分钟", draft.durationMin == minutes, colors.accent, !rcState.isSavingPlan
                        ) { draft = draft.copy(durationMin = minutes) }
                    }
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HairlineTogglePill(
                    text = if (draft.acEnabled) "空调 ${String.format(Locale.US, "%.1f", draft.temperature)}°" else "空调: 关",
                    active = draft.acEnabled,
                    activeColor = colors.accent,
                    enabled = true,
                    onClick = { draft = draft.copy(acEnabled = !draft.acEnabled) }
                )
                HairlineTogglePill(
                    text = "主驾热: ${if (draft.seatHeatDriverLevel == 0) "关" else "${draft.seatHeatDriverLevel}档"}",
                    active = draft.seatHeatDriverLevel > 0,
                    activeColor = colors.amber,
                    enabled = true,
                    onClick = {
                        val next = (draft.seatHeatDriverLevel + 1) % 4
                        draft = draft.copy(
                            seatHeatDriverLevel = next,
                            seatVentDriverLevel = if (next > 0) 0 else draft.seatVentDriverLevel
                        )
                    }
                )
                HairlineTogglePill(
                    text = "主驾风: ${if (draft.seatVentDriverLevel == 0) "关" else "${draft.seatVentDriverLevel}档"}",
                    active = draft.seatVentDriverLevel > 0,
                    activeColor = colors.accent,
                    enabled = true,
                    onClick = {
                        val next = (draft.seatVentDriverLevel + 1) % 4
                        draft = draft.copy(
                            seatVentDriverLevel = next,
                            seatHeatDriverLevel = if (next > 0) 0 else draft.seatHeatDriverLevel
                        )
                    }
                )
                HairlineTogglePill("方向盘热", draft.steeringHeat, colors.amber, true) { draft = draft.copy(steeringHeat = !draft.steeringHeat) }
                HairlineTogglePill("前挡除霜", draft.defrost, colors.accent, true) { draft = draft.copy(defrost = !draft.defrost) }
                HairlineTogglePill("座舱通风", draft.cabinVentilation, colors.accent, true) { draft = draft.copy(cabinVentilation = !draft.cabinVentilation) }
                HairlineTogglePill("电池预热", draft.batteryWarm, colors.charge, true) { draft = draft.copy(batteryWarm = !draft.batteryWarm) }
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
                        thumbColor = colors.accent,
                        activeTrackColor = colors.accent,
                        inactiveTrackColor = colors.lineStrong
                    )
                )
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(42.dp)
                .clip(CircleShape)
                .background(if (colors.isDark) Color(0x94252931) else Color(0x8CFFFFFF))
                .border(1.dp, if (timeValid && !rcState.isSavingPlan) colors.ink else colors.line, CircleShape)
                .clickable(
                    enabled = timeValid && !rcState.isSavingPlan && !rcState.isRunningPlan,
                    role = Role.Button,
                    onClick = { normalizedTime?.let { onSavePlan(draft.copy(time = it)) } }
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = when {
                    rcState.isSavingPlan -> "保存中…"
                    draft.enabled -> "保存并启用"
                    savedPlan.enabled -> "关闭出行计划"
                    else -> "保存（未启用）"
                },
                color = if (timeValid) colors.ink else colors.subtle,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .height(42.dp)
                .clip(CircleShape)
                .background(if (colors.isDark) Color(0x94252931) else Color(0x8CFFFFFF))
                .border(1.dp, colors.lineStrong, CircleShape)
                .clickable(
                    enabled = !rcState.isSavingPlan && !rcState.isRunningPlan,
                    role = Role.Button,
                    onClick = onRunPlanNow
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (rcState.isRunningPlan) "执行中…" else "立即试跑一次",
                color = colors.muted,
                fontSize = 12.sp
            )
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
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            listOf("all" to "全部", "ok" to "成功", "fail" to "失败").forEach { (k, lbl) ->
                val active = filter == k
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.clickable {
                        filter = k
                        page = 1
                    }
                ) {
                    Text(
                        text = lbl,
                        color = if (active) colors.ink else colors.subtle,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Box(
                        modifier = Modifier
                            .width(24.dp)
                            .height(1.5.dp)
                            .background(if (active) colors.accent else Color.Transparent)
                    )
                }
            }
        }
        Text(
            text = "${filtered.size} 条 · 零 PIN",
            color = colors.subtle,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
    }

    if (visible.isEmpty()) {
        MistGlassPanel {
            Text(
                text = "暂无控车审计记录",
                color = colors.muted,
                fontSize = 12.sp,
                modifier = Modifier.padding(20.dp)
            )
        }
        return
    }

    MistGlassPanel {
        visible.forEachIndexed { idx, entry ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = entry.actionLabel.ifBlank { entry.action },
                        color = colors.ink,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "${entry.executedAtIso.take(19).replace('T', ' ')} · ${entry.message}",
                        color = colors.subtle,
                        fontSize = 11.sp
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = entry.commandStatus.ifBlank { if (entry.ok) "success" else "failed" },
                    color = if (entry.ok) colors.charge else colors.tail,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (idx < visible.lastIndex) {
                HorizontalDivider(thickness = 1.dp, color = colors.line)
            }
        }
    }

    if (totalPages > 1) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            WhisperPillButton(text = "上一页", enabled = safePage > 1, onClick = { page = safePage - 1 })
            Text(text = "$safePage / $totalPages", color = colors.muted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            WhisperPillButton(text = "下一页", enabled = safePage < totalPages, onClick = { page = safePage + 1 })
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
        ENGINE_START,
        ENGINE_STOP
    )
}

private fun fmtOne(v: Double): String =
    if (v % 1.0 == 0.0) v.toLong().toString() else String.format(Locale.US, "%.1f", v)
