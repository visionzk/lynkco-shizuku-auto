package io.github.lkyauto.lynkco.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import io.github.lkyauto.lynkco.protocol.RemoteControlUiState
import io.github.lkyauto.lynkco.protocol.VehicleUiState
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.resolveEffectiveFeatures
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Stage 2 Minimalist Mist Studio `CarHomeScreen`:
 * - Open frameless transparent header (model switcher + live mode/sync subtitle + frameless refresh).
 * - Interactive `LynkVectorCarStage` (side profile <-> pointer-driven 3D overhead tire pressure/temp/ODO).
 * - Large monospace combined range + `3.dp` hairline EV/fuel progress bars.
 * - 4 frameless circular quick-control buttons (strictly hidden when remote control feature is disabled).
 * - Hairline editorial summary rows fading smoothly via `onOverheadProgressChanged`.
 */
@Composable
fun CarHomeScreen(
    uiState: UiState,
    vehicleState: VehicleUiState,
    rcState: RemoteControlUiState,
    viewModel: MainViewModel,
    onNavigateTab: (MainDockTab) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current
    val activity = context as? FragmentActivity

    var lowerPullPx by remember { mutableFloatStateOf(0f) }
    val pullRefreshThresholdPx = with(density) { 64.dp.toPx() }
    val pullRefreshMaxPx = with(density) { 96.dp.toPx() }
    val scrollState = rememberScrollState()

    val cfg = uiState.config
    val features = remember(cfg) { resolveEffectiveFeatures(cfg) }
    val snapshot = vehicleState.snapshot
    val vs = snapshot?.gricVehicleStatus
    val energy = vs?.energy
    val security = vs?.security
    val climate = vs?.climate
    val charging = vs?.charging

    var resolvedVehicleAddress by remember { mutableStateOf("") }
    val posLat = vs?.position?.latitude
    val posLng = vs?.position?.longitude
    val posMars = vs?.position?.marsCoordinates
    LaunchedEffect(posLat, posLng) {
        if (posLat != null && posLng != null) {
            resolvedVehicleAddress = LocationGeocodeHelper.resolveAddress(context, posLat, posLng)
        } else {
            resolvedVehicleAddress = ""
        }
    }

    val boundVehicles = remember(snapshot) { extractBoundVehicleOptions(snapshot) }
    val activeBoundVehicle = remember(boundVehicles, uiState.selectedVehicleVin) {
        if (uiState.selectedVehicleVin.isNotBlank()) {
            boundVehicles.firstOrNull { it.vin.equals(uiState.selectedVehicleVin, ignoreCase = true) }
        } else {
            null
        } ?: boundVehicles.firstOrNull()
    }
    val canSwitchBoundVehicles = boundVehicles.size > 1
    val carModel = remember(snapshot, activeBoundVehicle, cfg.selectedCarModelOverride) {
        if (activeBoundVehicle != null) {
            detectCarModel(activeBoundVehicle.modelSearchText, cfg.selectedCarModelOverride)
        } else {
            detectCarModel(snapshot, cfg.selectedCarModelOverride)
        }
    }

    val overheadProgressState = remember { mutableFloatStateOf(0f) }
    val belowControlsInteractive by remember { derivedStateOf { overheadProgressState.floatValue < 0.35f } }
    var headerMenuExpanded by remember { mutableStateOf(false) }
    var pendingHighRiskAction by remember { mutableStateOf<HomeQuickActionSpec?>(null) }
    var highRiskPin by remember { mutableStateOf("") }
    var highRiskAck by remember { mutableStateOf(false) }
    var showQuickCustomizer by remember { mutableStateOf(false) }
    var customizerInitialSlot by remember { mutableIntStateOf(0) }

    val activeQuickActions = remember(cfg.homeQuickActions) {
        normalizeHomeQuickActions(cfg.homeQuickActions)
    }

    val isDriving = security?.isDriving == true
    val isAcOn = climate?.acOn == true ||
        climate?.preClimateActive == true ||
        climate?.rapidCoolActive == true ||
        climate?.rapidWarmActive == true

    val canUseBiometric = remember(cfg.biometricLockEnabled, activity) {
        cfg.biometricLockEnabled && activity != null && BiometricGateHelper.canAuthenticate(activity)
    }

    if (showQuickCustomizer) {
        HomeQuickActionCustomizerDialog(
            initialActions = activeQuickActions,
            initialSelectedSlot = customizerInitialSlot,
            onSave = { updated ->
                showQuickCustomizer = false
                viewModel.setHomeQuickActions(updated)
            },
            onDismiss = { showQuickCustomizer = false }
        )
    }

    pendingHighRiskAction?.let { highRiskSpec ->
        val actionKey = highRiskSpec.protocolActions.firstOrNull() ?: highRiskSpec.id
        val titleText = highRiskSpec.confirmTitle.ifBlank { "高风险车控确认 · ${highRiskSpec.label}" }
        val warningText = highRiskSpec.confirmWarning.ifBlank {
            "该物理车控操作将解锁车门、开启尾门或降下车窗，请确认车辆处于安全可控环境且周边无风险。"
        }
        AlertDialog(
            onDismissRequest = {
                pendingHighRiskAction = null
                highRiskPin = ""
                highRiskAck = false
            },
            containerColor = colors.sheetBg,
            titleContentColor = colors.ink,
            textContentColor = colors.text,
            title = {
                Text(
                    text = titleText,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = warningText,
                        fontSize = 13.sp,
                        color = colors.muted,
                        lineHeight = 19.sp
                    )
                    OutlinedTextField(
                        value = highRiskPin,
                        onValueChange = { highRiskPin = it.filter(Char::isDigit).take(12) },
                        label = { Text("可选：车控 PIN（仅本次透传，绝不留存）", fontSize = 12.sp) },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (!canUseBiometric) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clickable { highRiskAck = !highRiskAck }
                        ) {
                            Checkbox(
                                checked = highRiskAck,
                                onCheckedChange = { highRiskAck = it }
                            )
                            Text(
                                text = "我已确认车辆周边环境安全",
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
                            val pinSnap = highRiskPin
                            BiometricGateHelper.authenticate(
                                activity = activity,
                                title = titleText,
                                subtitle = "通过指纹、面容或锁屏凭据发送高风险远程车控指令",
                                onSuccess = {
                                    pendingHighRiskAction = null
                                    highRiskPin = ""
                                    highRiskAck = false
                                    viewModel.executeRemoteControl(
                                        action = actionKey,
                                        pinCode = pinSnap
                                    )
                                },
                                onFailure = { msg -> viewModel.setBanner(msg) }
                            )
                        }
                    ) {
                        Text("生物验证并执行", fontSize = 13.sp)
                    }
                } else {
                    Button(
                        enabled = highRiskAck,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.tail,
                            contentColor = Color.White
                        ),
                        onClick = {
                            val pinSnap = highRiskPin
                            pendingHighRiskAction = null
                            highRiskPin = ""
                            highRiskAck = false
                            viewModel.executeRemoteControl(
                                action = actionKey,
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
                        pendingHighRiskAction = null
                        highRiskPin = ""
                        highRiskAck = false
                    }
                ) {
                    Text("取消", color = colors.muted)
                }
            }
        )
    }

    val headerTitle = remember(activeBoundVehicle, carModel, cfg.selectedCarModelOverride) {
        if (cfg.selectedCarModelOverride.isNotBlank()) {
            carModel.displayName
        } else {
            activeBoundVehicle?.displayName?.takeIf { it.isNotBlank() } ?: carModel.displayName
        }
    }

    val headerSubtitle = remember(
        cfg.connectionMode,
        uiState.cloudOfflineCached,
        uiState.cloudCacheAgeMinutes,
        vehicleState.lastRefreshedAtIso,
        isDriving,
        security?.speedKmh,
        security?.gearLabel,
        security?.doorsOpenCount
    ) {
        when {
            isDriving -> {
                val parts = mutableListOf("行驶中")
                security?.speedKmh?.takeIf { it >= 0.0 }?.let { parts += "${it.roundToInt()} km/h" }
                security?.gearLabel?.takeIf { it.isNotBlank() }?.let { g ->
                    parts += if (g.endsWith("挡")) g else "$g 挡"
                }
                parts.joinToString(" · ")
            }
            cfg.connectionMode == ConnectionMode.CLOUD_LINKED && uiState.cloudOfflineCached ->
                "离线缓存 · ${uiState.cloudCacheAgeMinutes} 分钟前"
            else -> {
                val modePrefix = if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                    "云端在线"
                } else {
                    "单机直连"
                }
                val doorNote = if ((security?.doorsOpenCount ?: 0) > 0) {
                    "${security?.doorsOpenCount} 门未关"
                } else {
                    null
                }
                val timePart = vehicleState.lastRefreshedAtIso
                    .takeIf { it.length >= 16 }
                    ?.substring(11, 16)
                    ?.let { "$it 同步" }
                    ?: "轻触刷新车况"
                listOfNotNull(doorNote, modePrefix, timePart).joinToString(" · ")
            }
        }
    }

    val belowShiftMaxPx = with(density) { 24f.dp.toPx() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(scrollState)
            .padding(horizontal = 24.dp)
            .padding(top = 12.dp, bottom = 108.dp)
    ) {
        // 1. Open Frameless Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top
        ) {
            Box(modifier = Modifier.weight(1f)) {
                val titleModifier = if (canSwitchBoundVehicles) {
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button) { headerMenuExpanded = true }
                        .padding(vertical = 2.dp)
                } else {
                    Modifier.padding(vertical = 2.dp)
                }
                Column(modifier = titleModifier) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = headerTitle,
                            color = colors.ink,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.3).sp
                        )
                        if (canSwitchBoundVehicles) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "▾",
                                color = colors.subtle,
                                fontSize = 13.sp
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = headerSubtitle,
                        color = if (uiState.cloudOfflineCached) colors.alertText else colors.muted,
                        fontSize = 12.sp
                    )
                }

                if (canSwitchBoundVehicles) {
                    DropdownMenu(
                        expanded = headerMenuExpanded,
                        onDismissRequest = { headerMenuExpanded = false },
                        modifier = Modifier.background(colors.sheetBg)
                    ) {
                        boundVehicles.forEach { vehicle ->
                            val selected = activeBoundVehicle?.vin?.equals(vehicle.vin, ignoreCase = true) == true
                            val sub = listOfNotNull(
                                vehicle.plateDisplay.takeIf { it.isNotBlank() },
                                vehicle.vinMasked.takeIf { it.isNotBlank() }
                            ).joinToString(" · ")
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(
                                            text = vehicle.displayName.ifBlank { vehicle.vinMasked.ifBlank { "已绑定车辆" } },
                                            color = if (selected) colors.activeInk else colors.ink,
                                            fontSize = 13.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                        )
                                        if (sub.isNotBlank()) {
                                            Text(
                                                text = sub,
                                                color = colors.muted,
                                                fontSize = 11.sp,
                                                fontFamily = FontFamily.Monospace
                                            )
                                        }
                                    }
                                },
                                onClick = {
                                    headerMenuExpanded = false
                                    viewModel.selectBoundVehicle(vehicle.vin)
                                }
                            )
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(
                        enabled = !vehicleState.isLoading,
                        role = Role.Button,
                        onClick = { viewModel.refreshVehicleSnapshot(forceRefresh = true) }
                    )
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = if (vehicleState.isLoading) "同步中…" else "刷新",
                    color = colors.muted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        // 2. Interactive 3D Pull-to-Overhead Vector Car Stage (no casual switcher pill on Home)
        LynkVectorCarStage(
            model = carModel,
            vehicleStatus = vs,
            customCoverUri = cfg.customCarCoverUri,
            flashSeq = uiState.carFlashSeq,
            onSwitchModel = null,
            overheadProgressState = overheadProgressState,
            modifier = Modifier.padding(top = 6.dp)
        )

        // 3. Below-stage editorial telemetry & frameless quick controls (fade cleanly in graphicsLayer — 0 recompositions)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    val p = overheadProgressState.floatValue
                    alpha = (1f - p * 1.45f).coerceIn(0f, 1f)
                    translationY = p * belowShiftMaxPx
                }
        ) {
            val combinedRange = remember(energy) {
                energy?.totalRangeKm
                    ?: if (energy?.evRangeKm != null || energy?.fuelRangeKm != null) {
                        (energy.evRangeKm ?: 0.0) + (energy.fuelRangeKm ?: 0.0)
                    } else {
                        null
                    }
            }

            val statusParts = remember(isDriving, security, climate, charging) {
                buildList {
                    if (isDriving) {
                        val g = security?.gearLabel?.takeIf { it.isNotBlank() }?.let { "$it 挡" }
                        val s = security?.speedKmh?.takeIf { it >= 0.0 }?.let { "${it.roundToInt()} km/h" }
                        add(listOfNotNull(g, s).joinToString(" · ").ifBlank { "行驶中" })
                    } else if (security?.centralLocked != null) {
                        add(if (security.centralLocked) "已落锁" else "未落锁")
                    }
                    if (!isDriving && security?.trunkOpen == true) {
                        add("尾门开启")
                    }
                    if (isAcOn) {
                        val tempTxt = climate?.interiorTempC?.let { " ${formatWholeOrOne(it)}°C" }.orEmpty()
                        add("空调运行$tempTxt")
                    } else {
                        climate?.interiorTempC?.let { add("车内 ${formatWholeOrOne(it)}°C") }
                    }
                    if (!isDriving && charging != null) {
                        val chgShort = when {
                            charging.chargePhaseCode == "super_charging" -> {
                                val kw = charging.powerKw?.let { " ${formatWholeOrOne(it)}kW" }.orEmpty()
                                "超充中$kw"
                            }
                            charging.isCharging == true -> {
                                val kw = charging.powerKw?.let { " ${formatWholeOrOne(it)}kW" }.orEmpty()
                                "充电中$kw"
                            }
                            charging.isScheduledCharging == true || charging.chargePhaseCode == "scheduled" -> "预约充电中"
                            charging.chargePhaseCode == "heating" -> "电池预热中"
                            charging.chargePhaseCode == "completed" -> "充电完成"
                            charging.chargePhaseCode == "fault" -> "充电故障"
                            charging.chargePhaseCode == "discharging" -> "对外放电中"
                            charging.isPluggedIn == true -> "已插枪未充"
                            else -> ""
                        }
                        if (chgShort.isNotBlank()) add(chgShort)
                    }
                }.joinToString(" · ")
            }

            val plateOrLocText = remember(snapshot, vs?.position) {
                val plate = snapshot?.vehicles?.firstOrNull()?.let { it.plateMasked.ifBlank { it.plateNo } }
                    ?.takeIf { it.isNotBlank() }
                    ?: snapshot?.gricVehicleDetail?.let { it.plateMasked.ifBlank { it.plateNo } }
                        ?.takeIf { it.isNotBlank() }
                val gpsTxt = when {
                    vs?.position?.located == true -> "GPS 已定位"
                    vs?.position?.latitude != null -> "最近驻车定位"
                    else -> null
                }
                listOfNotNull(plate, gpsTxt).joinToString(" · ")
            }

            // Combined Range Hero Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Column {
                    Text(
                        text = "综合续航",
                        color = colors.muted,
                        fontSize = 12.sp
                    )
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        modifier = Modifier.padding(top = 4.dp)
                    ) {
                        Text(
                            text = combinedRange?.let { formatGroupedInt(it.roundToInt()) } ?: "--",
                            color = colors.ink,
                            fontSize = 36.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 36.sp
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "km",
                            color = colors.muted,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(bottom = 4.dp)
                        )
                    }
                }

                Column(horizontalAlignment = Alignment.End) {
                    if (statusParts.isNotBlank()) {
                        Text(
                            text = statusParts,
                            color = colors.muted,
                            fontSize = 12.sp
                        )
                    }
                    if (plateOrLocText.isNotBlank()) {
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = plateOrLocText,
                            color = colors.subtle,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }

            // 3.dp Hairline Energy Bars
            val showEvBar = energy?.socPct != null || energy?.evRangeKm != null || carModel.isPhev
            val showFuelBar = energy?.fuelLevelPct != null || energy?.fuelRangeKm != null || !carModel.isPhev

            Spacer(modifier = Modifier.height(14.dp))
            if (showEvBar) {
                HairlineEnergyProgressRow(
                    label = "纯电",
                    valueText = formatPctAndKm(energy?.socPct, energy?.evRangeKm),
                    fraction = ((energy?.socPct ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f),
                    barColor = colors.accent
                )
            }
            if (showEvBar && showFuelBar) {
                Spacer(modifier = Modifier.height(10.dp))
            }
            if (showFuelBar) {
                HairlineEnergyProgressRow(
                    label = "燃油",
                    valueText = formatPctAndKm(energy?.fuelLevelPct, energy?.fuelRangeKm),
                    fraction = ((energy?.fuelLevelPct ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f),
                    barColor = colors.ink.copy(alpha = 0.80f)
                )
            }

            // 4 Frameless Circular Quick-Control Buttons (divider zone: consumes vertical drag so neither tire-pressure nor pull-to-refresh triggers)
            if (features.remoteControl) {
                Spacer(modifier = Modifier.height(18.dp))
                HorizontalDivider(thickness = 1.dp, color = colors.line)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(Unit) {
                            detectVerticalDragGestures { change, _ ->
                                change.consume()
                            }
                        }
                        .padding(top = 14.dp, bottom = 14.dp)
                ) {

                fun ensureDisclaimerOrDispatch(block: () -> Unit) {
                    when {
                        !rcState.disclaimerAccepted -> {
                            viewModel.setBanner("首次控车请先在「车控」页完成安全免责声明阅读")
                            onNavigateTab(MainDockTab.CONTROL)
                        }
                        !rcState.enabledByUser -> {
                            viewModel.setBanner("远程车控安全开关已暂停，请先在「车控」页开启")
                            onNavigateTab(MainDockTab.CONTROL)
                        }
                        else -> block()
                    }
                }

                fun dispatchQuickAction(spec: HomeQuickActionSpec) {
                    if (isDriving && spec.blockedWhileDriving) {
                        viewModel.setBanner("车辆行驶中，已拦截门锁、车窗与尾门操作")
                        return
                    }
                    ensureDisclaimerOrDispatch {
                        if (spec.isHighRisk) {
                            pendingHighRiskAction = spec
                        } else {
                            when (spec.id) {
                                "climate_toggle" -> {
                                    if (isAcOn) {
                                        viewModel.executeRemoteControl("climate_stop")
                                    } else {
                                        viewModel.executeRemoteControl(
                                            action = "climate_start",
                                            params = mapOf("temperature" to 22.0, "durationMin" to 15)
                                        )
                                    }
                                }
                                "charge_toggle" -> {
                                    if (charging?.isCharging == true) {
                                        viewModel.executeRemoteControl("charge_stop")
                                    } else {
                                        viewModel.executeRemoteControl("charge_start")
                                    }
                                }
                                "seat_heat", "seat_ventilation" -> {
                                    viewModel.executeRemoteControl(
                                        action = spec.id,
                                        params = mapOf("seat" to "driver", "level" to 2, "durationMin" to 15)
                                    )
                                }
                                "steering_heat", "defrost", "rapid_cool", "rapid_warm" -> {
                                    viewModel.executeRemoteControl(
                                        action = spec.id,
                                        params = mapOf("enable" to true, "durationMin" to 15)
                                    )
                                }
                                else -> {
                                    val actionKey = spec.protocolActions.firstOrNull() ?: spec.id
                                    viewModel.executeRemoteControl(actionKey)
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    activeQuickActions.forEachIndexed { idx, actionId ->
                        val spec = findHomeQuickActionSpec(actionId) ?: HOME_QUICK_ACTION_CATALOG[idx]
                        val dynamicLabel = when (spec.id) {
                            "lock_doors" -> if (security?.centralLocked == true) "已锁车" else "锁车"
                            "climate_toggle" -> if (isAcOn) "空调已开" else "空调"
                            "unlock_trunk" -> if (security?.trunkOpen == true) "尾门已开" else "开尾门"
                            "charge_toggle" -> when {
                                charging?.chargePhaseCode == "super_charging" -> "超充中"
                                charging?.isCharging == true -> "充电中"
                                charging?.isScheduledCharging == true || charging?.chargePhaseCode == "scheduled" -> "预约中"
                                charging?.isPluggedIn == true -> "开始充电"
                                else -> "充电开关"
                            }
                            else -> spec.label
                        }
                        val isActive = when (spec.id) {
                            "lock_doors" -> security?.centralLocked == true
                            "unlock_doors" -> security?.centralLocked == false
                            "climate_toggle" -> isAcOn
                            "unlock_trunk" -> security?.trunkOpen == true
                            "charge_toggle" -> charging?.isCharging == true
                            else -> false
                        }
                        val dimmedForDrive = isDriving && spec.blockedWhileDriving

                        FramelessQuickControlButton(
                            label = dynamicLabel,
                            glyph = spec.glyph,
                            active = isActive,
                            amberHighlight = false,
                            enabled = !rcState.isExecuting && belowControlsInteractive,
                            onClick = { dispatchQuickAction(spec) },
                            onLongClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                customizerInitialSlot = idx
                                showQuickCustomizer = true
                            },
                            modifier = Modifier
                                .weight(1f)
                                .alpha(if (dimmedForDrive) 0.45f else 1f)
                        )
                    }
                }
                }
            }

            // Lower Zone: Independent Pull-to-Refresh for Vehicle Status (only when in Side view)
            val canPullLower = belowControlsInteractive && !vehicleState.isLoading
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(canPullLower) {
                        if (!canPullLower) return@pointerInput
                        detectVerticalDragGestures(
                            onDragEnd = {
                                if (lowerPullPx >= pullRefreshThresholdPx) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.refreshVehicleSnapshot(forceRefresh = true, fastOnly = true)
                                }
                                lowerPullPx = 0f
                            },
                            onDragCancel = { lowerPullPx = 0f },
                            onVerticalDrag = { change, dragAmount ->
                                if (scrollState.value == 0 && (dragAmount > 0f || lowerPullPx > 0f)) {
                                    change.consume()
                                    lowerPullPx = (lowerPullPx + dragAmount * 0.55f).coerceIn(0f, pullRefreshMaxPx)
                                }
                            }
                        )
                    }
                    .graphicsLayer {
                        translationY = lowerPullPx * 0.45f
                    }
            ) {
            if (lowerPullPx > 8f || vehicleState.isLoading) {
                val hintTxt = when {
                    vehicleState.isLoading -> "正在极速同步实时车况…"
                    lowerPullPx >= pullRefreshThresholdPx -> "松开立即刷新实时车况"
                    else -> "继续下拉刷新车况"
                }
                Text(
                    text = hintTxt,
                    color = colors.muted,
                    fontSize = 11.sp,
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(top = 6.dp, bottom = 4.dp)
                )
            }

            // Hairline Editorial Summary Rows
            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(thickness = 1.dp, color = colors.line)

            // Current Vehicle Location Row (with Geocoder Chinese address + tap to open Map App)
            val locDisplayValue = remember(posLat, posLng, resolvedVehicleAddress) {
                when {
                    posLat == null || posLng == null -> "暂无定位"
                    resolvedVehicleAddress.isNotBlank() -> "${resolvedVehicleAddress.take(20)} ›"
                    else -> "${LocationGeocodeHelper.formatCoords(posLat, posLng)} ›"
                }
            }
            HairlineSummaryRow(
                label = "车辆位置",
                value = locDisplayValue,
                isMonospace = resolvedVehicleAddress.isBlank(),
                onClick = if (posLat != null && posLng != null && belowControlsInteractive) {
                    {
                        LocationGeocodeHelper.openInMapApp(
                            context = context,
                            lat = posLat,
                            lng = posLng,
                            label = resolvedVehicleAddress.ifBlank { "爱车位置" },
                            marsCoordinates = posMars
                        )
                    }
                } else {
                    null
                }
            )
            HorizontalDivider(thickness = 1.dp, color = colors.line)

            // Charging State Detail Row
            if (charging != null) {
                val chgDetailText = remember(charging) {
                    val base = charging.chargeStatusLabel.ifBlank {
                        when {
                            charging.isCharging == true -> "充电中"
                            charging.isPluggedIn == true -> "已插枪未充电"
                            else -> "未插枪"
                        }
                    }
                    val extras = buildList {
                        charging.powerKw?.takeIf { it > 0.0 }?.let { add("${formatWholeOrOne(it)} kW") }
                        charging.timeToFullMin?.takeIf { it > 0 }?.let { add("约 ${it} 分钟") }
                        if (charging.scheduledStart.isNotBlank() && charging.scheduledEnd.isNotBlank()) {
                            add("${charging.scheduledStart}–${charging.scheduledEnd}")
                        }
                        charging.targetSoc?.let { add("上限 ${it}%") }
                    }
                    if (extras.isNotEmpty()) "$base · ${extras.joinToString(" · ")}" else base
                }
                HairlineSummaryRow(
                    label = "充电状态",
                    value = chgDetailText,
                    isMonospace = true
                )
                HorizontalDivider(thickness = 1.dp, color = colors.line)
            }

            HairlineSummaryRow(
                label = "总里程 ODO",
                value = energy?.odometerKm?.let { "${formatGroupedInt(it.roundToInt())} km" } ?: "-- km",
                isMonospace = true
            )
            HorizontalDivider(thickness = 1.dp, color = colors.line)

            val latestTrip = vehicleState.trips.firstOrNull()
            val latestTripText = remember(latestTrip) {
                if (latestTrip == null) {
                    "查看行程与轨迹 ›"
                } else {
                    val dist = latestTrip.distanceKm?.let { "${formatWholeOrOne(it)} km" }
                    val elec = latestTrip.avgPowerConsumption?.let { "${formatWholeOrOne(it)} kWh/百km" }
                    val fuel = latestTrip.avgFuelConsumption?.takeIf { it > 0.0 }?.let { "${formatWholeOrOne(it)} L/百km" }
                    val summary = listOfNotNull(dist, elec ?: fuel).joinToString(" · ")
                    if (summary.isNotBlank()) "$summary ›" else "查看行程与轨迹 ›"
                }
            }
            HairlineSummaryRow(
                label = "最近行程",
                value = latestTripText,
                isMonospace = true,
                onClick = if (belowControlsInteractive) {
                    { onNavigateTab(MainDockTab.TRIP) }
                } else {
                    null
                }
            )
            HorizontalDivider(thickness = 1.dp, color = colors.line)

            val maintKm = vs?.maintenance?.distanceToServiceKm
            val bat12v = energy?.battery12v
            if (maintKm != null || bat12v != null) {
                val label = if (bat12v != null && maintKm != null) "12V 电瓶 / 距保养" else if (bat12v != null) "12V 蓄电池" else "距下次保养"
                val value = listOfNotNull(
                    bat12v?.let { "${formatWholeOrOne(it)} V" },
                    maintKm?.let { "${formatGroupedInt(it.roundToInt())} km" }
                ).joinToString(" · ")
                HairlineSummaryRow(
                    label = label,
                    value = value,
                    isMonospace = true
                )
                HorizontalDivider(thickness = 1.dp, color = colors.line)
            }
            }
        }
    }
}

@Composable
private fun HairlineEnergyProgressRow(
    label: String,
    valueText: String,
    fraction: Float,
    barColor: Color
) {
    val colors = MistTheme.colors
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom
        ) {
            Text(text = label, color = colors.muted, fontSize = 12.sp)
            Text(
                text = valueText,
                color = colors.ink,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.Monospace
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(CircleShape)
                .background(colors.barTrack)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(barColor)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FramelessQuickControlButton(
    label: String,
    glyph: HomeQuickActionGlyph,
    active: Boolean,
    amberHighlight: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    val circleBg = when {
        amberHighlight -> colors.amber.copy(alpha = 0.22f)
        active -> colors.activePill
        else -> colors.glassSolid
    }
    val iconTint = when {
        amberHighlight -> colors.alertText
        active -> colors.activeInk
        else -> colors.ink
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = "自定义快捷控车与顺序"
            )
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(circleBg)
                .border(1.dp, colors.line, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            HomeQuickControlGlyphCanvas(
                glyph = glyph,
                tint = iconTint,
                modifier = Modifier.size(20.dp)
            )
        }
        Text(
            text = label,
            color = colors.text,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
    }
}

@Composable
internal fun HairlineSummaryRow(
    label: String,
    value: String,
    isMonospace: Boolean = false,
    onClick: (() -> Unit)? = null
) {
    val colors = MistTheme.colors
    val rowMod = if (onClick != null) {
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 13.dp)
    } else {
        Modifier
            .fillMaxWidth()
            .padding(vertical = 13.dp)
    }
    Row(
        modifier = rowMod,
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, color = colors.muted, fontSize = 12.sp)
        Text(
            text = value,
            color = colors.text,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = if (isMonospace) FontFamily.Monospace else FontFamily.Default
        )
    }
}

internal fun formatGroupedInt(value: Int): String =
    NumberFormat.getIntegerInstance(Locale.US).format(value)

internal fun formatWholeOrOne(value: Double): String =
    if (value % 1.0 == 0.0) value.toLong().toString() else String.format(Locale.US, "%.1f", value)

private fun formatPctAndKm(pct: Double?, km: Double?): String {
    val pStr = pct?.let { "${it.roundToInt()}%" } ?: "--%"
    val kStr = km?.let { "${it.roundToInt()} km" } ?: "-- km"
    return "$pStr · $kStr"
}
