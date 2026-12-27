package io.github.lkyauto.lynkco.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.lkyauto.lynkco.protocol.ChargeRecordItem
import io.github.lkyauto.lynkco.protocol.DrivingTripItem
import io.github.lkyauto.lynkco.protocol.GricStatusParser
import io.github.lkyauto.lynkco.protocol.SentinelMediaItem
import io.github.lkyauto.lynkco.protocol.VehicleSnapshot
import io.github.lkyauto.lynkco.protocol.VehicleUiState
import io.github.lkyauto.lynkco.state.ConnectionMode
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Stage 2 Minimalist Mist Studio `TripAndGuardScreen`:
 * - Underline sub-tabs: `行程与轨迹` / `充电记录` / `车机与哨兵`.
 * - Reuses `TripsAnalyticsChartCard` & `OfflineGpsTrackCard` (`VehicleChartsAndCanvas.kt`)
 *   and `SentinelVideoDialog` (`SentinelVideoDialog.kt`).
 * - Editorial hairline rows (`1.dp` `MistTheme.colors.line`) & monospace telemetry without 2x2 colored box soup.
 */
@Composable
fun TripAndGuardScreen(
    uiState: UiState,
    vehicleState: VehicleUiState,
    viewModel: MainViewModel,
    onOpenGricExtract: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    val cfg = uiState.config
    val snapshot = vehicleState.snapshot

    var subTab by rememberSaveable { mutableIntStateOf(0) }
    var activeSentinelDialog by remember { mutableStateOf<Pair<SentinelMediaItem, Boolean>?>(null) }
    var activeTrackTripTitle by remember { mutableStateOf<String?>(null) }

    val canQueryVehicle = remember(cfg) {
        cfg.connectionMode == ConnectionMode.CLOUD_LINKED || cfg.gricSecret.isNotBlank()
    }

    LaunchedEffect(subTab, canQueryVehicle) {
        if (!canQueryVehicle) return@LaunchedEffect
        if (subTab == 0 && vehicleState.trips.isEmpty() && !vehicleState.tripsLoading && vehicleState.tripsError.isEmpty()) {
            viewModel.loadTripsPage(1)
        }
    }

    activeSentinelDialog?.let { (media, openVideo) ->
        SentinelVideoDialog(
            item = media,
            initialModeVideo = openVideo,
            onDismiss = { activeSentinelDialog = null }
        )
    }

    if (activeTrackTripTitle != null) {
        Dialog(
            onDismissRequest = { activeTrackTripTitle = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                shape = RoundedCornerShape(24.dp),
                color = colors.sheetBg
            ) {
                Column(
                    modifier = Modifier
                        .padding(18.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "GPS 轨迹与位置",
                            color = colors.ink,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        TextButton(onClick = { activeTrackTripTitle = null }) {
                            Text("关闭", color = colors.muted)
                        }
                    }
                    if (vehicleState.trackPointsLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = colors.ink)
                        Text("正在读取轨迹坐标点…", color = colors.muted, fontSize = 12.sp)
                    } else if (vehicleState.trackPointsError.isNotBlank()) {
                        Text(vehicleState.trackPointsError, color = colors.tail, fontSize = 12.sp)
                    } else {
                        OfflineGpsTrackCard(
                            tripTitle = activeTrackTripTitle ?: "行程轨迹",
                            points = vehicleState.trackPoints
                        )
                    }
                }
            }
        }
    }

    // 充电记录暂时隐藏（底层 API 与解析代码保留）
    val subTabs = listOf("行程与轨迹", "车机与哨兵")
    val refreshing = vehicleState.isLoading || vehicleState.tripsLoading || vehicleState.chargeRecordsLoading
    val refresh = {
        if (!canQueryVehicle) {
            viewModel.setBanner("请先配置车联服务")
        } else if (!refreshing) {
            if (subTab == 0) viewModel.loadTripsPage(1)
            else viewModel.refreshVehicleSnapshot(forceRefresh = true, fastOnly = false)
        }
        Unit
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(horizontal = 24.dp)
            .padding(top = 12.dp)
    ) {
        // Frameless Top Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "行程与守护",
                    color = colors.ink,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                val odoTxt = snapshot?.gricVehicleStatus?.energy?.odometerKm
                    ?.let { "总里程 ${formatGroupedInt(it.roundToInt())} km" }
                val modeTxt = if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) "云端代理" else "单机直连"
                Text(
                    text = listOfNotNull(modeTxt, odoTxt).joinToString(" · "),
                    color = colors.muted,
                    fontSize = 12.sp
                )
            }

            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(
                        enabled = !refreshing,
                        role = Role.Button,
                        onClick = refresh
                    )
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = if (refreshing) "读取中…" else "刷新",
                    color = colors.muted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Editorial Underline Sub-Tab Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(22.dp)
        ) {
            subTabs.forEachIndexed { idx, label ->
                val active = subTab == idx
                Column(
                    modifier = Modifier
                        .clickable(role = Role.Tab) { subTab = idx }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = label,
                        color = if (active) colors.ink else colors.muted,
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .width(28.dp)
                            .height(2.dp)
                            .background(if (active) colors.ink else androidx.compose.ui.graphics.Color.Transparent)
                    )
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = colors.line)

        if (cfg.connectionMode == ConnectionMode.STANDALONE_LOCAL && cfg.gricSecret.isBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "单机模式尚未配置 GRIC 车联密钥，提取后即可查看行程轨迹与哨兵记录。",
                    color = colors.muted,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                WhisperPillButton(text = "去提取", onClick = onOpenGricExtract)
            }
            HorizontalDivider(thickness = 1.dp, color = colors.line)
        }

        RefreshPane(refreshing = refreshing, onRefresh = refresh) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(androidx.compose.runtime.key(subTab) { rememberScrollState() })
                    .padding(bottom = 108.dp)
            ) {
                when (subTab) {
                    0 -> TripsLogsSection(
                        vehicleState = vehicleState,
                        onLoadTripsPage = { page -> viewModel.loadTripsPage(page) },
                        onViewTrack = { trip ->
                            val title = listOf(
                                trip.startTime.take(16).replace('T', ' '),
                                trip.endTime.take(16).replace('T', ' ')
                            ).filter { it.isNotBlank() }.joinToString(" → ").ifBlank { "行程 ${trip.tripId}" }
                            activeTrackTripTitle = title
                            viewModel.loadTrackPoints(trip)
                        }
                    )
                    else -> VehicleGuardSection(
                        snapshot = snapshot,
                        onOpenMedia = { item, openVideo -> activeSentinelDialog = item to openVideo }
                    )
                }
            }
        }
    }
}

@Composable
private fun TripsLogsSection(
    vehicleState: VehicleUiState,
    onLoadTripsPage: (Int) -> Unit,
    onViewTrack: (DrivingTripItem) -> Unit
) {
    val colors = MistTheme.colors
    var highlightedIdx by remember(vehicleState.trips) { mutableIntStateOf(-1) }

    if (vehicleState.tripsLoading) {
        LinearProgressIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            color = colors.ink
        )
    }

    if (vehicleState.tripsError.isNotBlank()) {
        Text(
            text = vehicleState.tripsError,
            color = colors.tail,
            fontSize = 12.sp,
            modifier = Modifier.padding(vertical = 12.dp)
        )
    }

    if (vehicleState.trips.isEmpty() && !vehicleState.tripsLoading) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 20.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "暂无已缓存的驾驶行程记录",
                color = colors.muted,
                fontSize = 13.sp
            )
            WhisperPillButton(text = "拉取行程", onClick = { onLoadTripsPage(1) })
        }
        return
    }

    if (vehicleState.trips.isNotEmpty()) {
        Spacer(modifier = Modifier.height(14.dp))
        TripsAnalyticsChartCard(
            trips = vehicleState.trips,
            selectedOrigIdx = highlightedIdx,
            onSelectTripOrigIdx = { idx -> highlightedIdx = idx }
        )
        Spacer(modifier = Modifier.height(14.dp))
        HorizontalDivider(thickness = 1.dp, color = colors.line)

        vehicleState.trips.forEachIndexed { idx, trip ->
            val selected = idx == highlightedIdx
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (selected) colors.activePill.copy(alpha = 0.35f) else androidx.compose.ui.graphics.Color.Transparent)
                    .padding(vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val timeSpan = listOf(
                        trip.startTime.take(16).replace('T', ' '),
                        trip.endTime.drop(11).take(5)
                    ).filter { it.isNotBlank() }.joinToString(" — ").ifBlank { "历史行程" }
                    Text(
                        text = timeSpan,
                        color = colors.ink,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        fontFamily = FontFamily.Monospace
                    )
                    if (trip.tripId.isNotBlank() || trip.trackPoints.isNotEmpty()) {
                        WhisperPillButton(text = "GPS 轨迹", onClick = { onViewTrack(trip) })
                    }
                }

                val context = LocalContext.current
                var resolvedStart by remember(trip.tripId, trip.startAddress, trip.startLatitude, trip.startLongitude) {
                    mutableStateOf(trip.startAddress)
                }
                var resolvedEnd by remember(trip.tripId, trip.endAddress, trip.endLatitude, trip.endLongitude) {
                    mutableStateOf(trip.endAddress)
                }
                LaunchedEffect(trip.tripId, trip.startAddress, trip.startLatitude, trip.startLongitude, trip.endAddress, trip.endLatitude, trip.endLongitude) {
                    if (resolvedStart.isBlank() && trip.startLatitude != null && trip.startLongitude != null) {
                        val addr = LocationGeocodeHelper.resolveAddress(context, trip.startLatitude, trip.startLongitude)
                        if (addr.isNotBlank()) resolvedStart = addr
                    }
                    if (resolvedEnd.isBlank() && trip.endLatitude != null && trip.endLongitude != null) {
                        val addr = LocationGeocodeHelper.resolveAddress(context, trip.endLatitude, trip.endLongitude)
                        if (addr.isNotBlank()) resolvedEnd = addr
                    }
                }
                val startDisplay = resolvedStart.ifBlank {
                    if (trip.startLatitude != null && trip.startLongitude != null) {
                        LocationGeocodeHelper.formatCoords(trip.startLatitude, trip.startLongitude)
                    } else {
                        ""
                    }
                }
                val endDisplay = resolvedEnd.ifBlank {
                    if (trip.endLatitude != null && trip.endLongitude != null) {
                        LocationGeocodeHelper.formatCoords(trip.endLatitude, trip.endLongitude)
                    } else {
                        ""
                    }
                }
                val routeLine = listOf(startDisplay, endDisplay)
                    .filter { it.isNotBlank() }
                    .joinToString(" → ")
                if (routeLine.isNotBlank()) {
                    Text(text = routeLine, color = colors.muted, fontSize = 12.sp)
                }

                val metrics = buildList {
                    trip.distanceKm?.let { add("${formatWholeOrOne(it)} km") }
                    trip.durationMin?.let { add("${it.roundToInt()} min") }
                    trip.avgSpeedKmh?.let { add("均速 ${it.roundToInt()} km/h") }
                    trip.avgPowerConsumption?.let { add("电耗 ${formatWholeOrOne(it)} kWh") }
                    trip.avgFuelConsumption?.takeIf { it > 0.0 }?.let { add("油耗 ${formatWholeOrOne(it)} L") }
                }.joinToString(" · ")
                if (metrics.isNotBlank()) {
                    Text(
                        text = metrics,
                        color = colors.subtle,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            HorizontalDivider(thickness = 1.dp, color = colors.line)
        }

        MinimalPaginationRow(
            page = vehicleState.tripsPage,
            total = vehicleState.tripsTotal,
            hasNext = vehicleState.trips.size >= 20,
            busy = vehicleState.tripsLoading,
            onPage = onLoadTripsPage
        )
    }
}

@Composable
private fun ChargingRecordsSection(
    snapshot: VehicleSnapshot?,
    vehicleState: VehicleUiState,
    onLoadChargePage: (Int) -> Unit
) {
    val colors = MistTheme.colors
    val chargingObj = snapshot?.extendedGric?.get("charging") as? JsonObject

    if (chargingObj != null) {
        val targetSoc = extractTargetSocText(chargingObj["latest_soc"])
        val dischargeSoc = extractTargetSocText(chargingObj["latest_discharge_soc"])
        if (targetSoc.isNotBlank()) {
            HairlineSummaryRow(label = "目标充电 SOC", value = targetSoc, isMonospace = true)
            HorizontalDivider(thickness = 1.dp, color = colors.line)
        }
        if (dischargeSoc.isNotBlank()) {
            HairlineSummaryRow(label = "对外放电截止阈值", value = dischargeSoc, isMonospace = true)
            HorizontalDivider(thickness = 1.dp, color = colors.line)
        }
    }

    if (vehicleState.chargeRecordsLoading) {
        LinearProgressIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            color = colors.ink
        )
    }

    if (vehicleState.chargeRecordsError.isNotBlank()) {
        Text(
            text = vehicleState.chargeRecordsError,
            color = colors.tail,
            fontSize = 12.sp,
            modifier = Modifier.padding(vertical = 12.dp)
        )
    }

    if (vehicleState.chargeRecords.isEmpty() && !vehicleState.chargeRecordsLoading) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 20.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = "暂无已拉取的充电记录", color = colors.muted, fontSize = 13.sp)
            WhisperPillButton(text = "拉取记录", onClick = { onLoadChargePage(1) })
        }
        return
    }

    vehicleState.chargeRecords.forEach { rec ->
        ChargeHairlineRow(rec = rec)
        HorizontalDivider(thickness = 1.dp, color = colors.line)
    }

    if (vehicleState.chargeRecords.isNotEmpty()) {
        MinimalPaginationRow(
            page = vehicleState.chargeRecordsPage,
            total = vehicleState.chargeRecordsTotal,
            hasNext = vehicleState.chargeRecords.size >= 20,
            busy = vehicleState.chargeRecordsLoading,
            onPage = onLoadChargePage
        )
    }
}

@Composable
private fun ChargeHairlineRow(rec: ChargeRecordItem) {
    val colors = MistTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            val title = listOf(rec.chargeType, rec.stationName)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
                .ifBlank { "充电补能记录" }
            Text(
                text = title,
                color = colors.ink,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            val timeRange = listOf(
                rec.startTime.take(16).replace('T', ' '),
                rec.endTime.drop(11).take(5)
            ).filter { it.isNotBlank() }.joinToString(" — ")
            if (timeRange.isNotBlank()) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = timeRange,
                    color = colors.muted,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = rec.chargeEnergyKwh?.let { "+${formatWholeOrOne(it)} kWh" }
                    ?: rec.durationMin?.let { "${it.roundToInt()} min" }
                    ?: rec.status.ifBlank { "已完成" },
                color = colors.ink,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace
            )
            if (rec.startSoc != null && rec.endSoc != null) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "${rec.startSoc.roundToInt()}% → ${rec.endSoc.roundToInt()}%",
                    color = colors.muted,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

@Composable
private fun VehicleGuardSection(
    snapshot: VehicleSnapshot?,
    onOpenMedia: (SentinelMediaItem, Boolean) -> Unit
) {
    val colors = MistTheme.colors
    val vs = snapshot?.gricVehicleStatus
    val gricExt = snapshot?.extendedGric.orEmpty()
    var showArchiveDetails by rememberSaveable { mutableStateOf(false) }

    // Core Telemetry Hairline Rows
    HairlineSummaryRow(
        label = "总里程 ODO",
        value = vs?.energy?.odometerKm?.let { "${formatGroupedInt(it.roundToInt())} km" } ?: "-- km",
        isMonospace = true
    )
    HorizontalDivider(thickness = 1.dp, color = colors.line)

    vs?.energy?.battery12v?.let { v ->
        HairlineSummaryRow(label = "12V 蓄电池", value = "${formatWholeOrOne(v)} V", isMonospace = true)
        HorizontalDivider(thickness = 1.dp, color = colors.line)
    }

    vs?.maintenance?.distanceToServiceKm?.let { km ->
        val days = vs.maintenance.daysToService?.let { " / $it 天" }.orEmpty()
        HairlineSummaryRow(
            label = "距下次保养",
            value = "${formatGroupedInt(km.roundToInt())} km$days",
            isMonospace = true
        )
        HorizontalDivider(thickness = 1.dp, color = colors.line)
    }

    // Digital Keys
    val dkObj = gricExt["digital_keys"] as? JsonObject
    val keyCount = remember(dkObj) {
        val dkbs = extractJsonList(dkObj?.get("dkbs_keys")).size
        val ccc = extractJsonList(dkObj?.get("ccc_keys"), "shareDigitalKeyList").size
        val bks = extractJsonList(dkObj?.get("bks_keys")).size
        dkbs + ccc + bks
    }
    HairlineSummaryRow(
        label = "蓝牙与数字钥匙",
        value = if (keyCount > 0) "已激活 · $keyCount 把" else "未检测到激活钥匙",
        isMonospace = keyCount > 0
    )
    HorizontalDivider(thickness = 1.dp, color = colors.line)

    // Car OTA & Flow
    val otaObj = (gricExt["ota"] as? JsonObject)?.get("version") as? JsonObject
    val curVer = jsonStr((otaObj?.get("currentVehicleVersion") as? JsonObject)?.get("displayVersion"))
        .ifBlank { jsonStr(otaObj?.get("currentVersion")) }
    if (curVer.isNotBlank()) {
        val hasNew = (otaObj?.get("hasNewAssignment") as? JsonPrimitive)?.booleanOrNull == true
        HairlineSummaryRow(
            label = "车机系统版本",
            value = if (hasNew) "$curVer · 有可用更新" else curVer,
            isMonospace = true
        )
        HorizontalDivider(thickness = 1.dp, color = colors.line)
    }

    val flowObj = gricExt["flow"] as? JsonObject
    val remainFlow = jsonStr(flowObj?.get("remainFlow"))
        .ifBlank { jsonStr(flowObj?.get("remainMb")).takeIf { it.isNotBlank() }?.let { "$it MB" }.orEmpty() }
    if (remainFlow.isNotBlank()) {
        HairlineSummaryRow(label = "车机剩余流量", value = remainFlow, isMonospace = true)
        HorizontalDivider(thickness = 1.dp, color = colors.line)
    }

    // Sentinel & Parking Media
    val sentinelObj = gricExt["sentinel"] as? JsonObject
    val sentinelItems = remember(sentinelObj) {
        if (sentinelObj == null) {
            emptyList()
        } else {
            GricStatusParser.extractSentinelMediaItems(
                parkingPics = sentinelObj["parking_pics"],
                alarmEvents = sentinelObj["alarm_events"],
                photos = sentinelObj["photos"],
                files = sentinelObj["files"]
            )
        }
    }

    HairlineSummaryRow(
        label = "哨兵与驻车影像",
        value = if (sentinelItems.isEmpty()) "近 7 日无异常记录" else "共 ${sentinelItems.size} 条影像",
        isMonospace = sentinelItems.isNotEmpty()
    )
    HorizontalDivider(thickness = 1.dp, color = colors.line)

    sentinelItems.forEach { item ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title.ifBlank { item.tag.ifBlank { "哨兵记录" } },
                    color = colors.ink,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
                val meta = listOf(item.tag, item.timeText).filter { it.isNotBlank() }.joinToString(" · ")
                if (meta.isNotBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = meta,
                        color = colors.muted,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (item.imgUrl.isNotBlank()) {
                    WhisperPillButton(text = "图片", onClick = { onOpenMedia(item, false) })
                }
                if (item.videoUrl.isNotBlank()) {
                    WhisperPillButton(text = "播放录像", onClick = { onOpenMedia(item, true) })
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = colors.line)
    }

    // Expandable Vehicle Hardware Archive (zero clutter by default, zero telemetry lost)
    val firstVeh = snapshot?.vehicles?.firstOrNull()
    val gricDetail = snapshot?.gricVehicleDetail
    if (firstVeh != null || gricDetail != null) {
        HairlineSummaryRow(
            label = "车辆硬件与档案摘要",
            value = if (showArchiveDetails) "收起 ▴" else "展开 ▾",
            onClick = { showArchiveDetails = !showArchiveDetails }
        )
        HorizontalDivider(thickness = 1.dp, color = colors.line)

        if (showArchiveDetails) {
            val rows = buildList {
                val vin = firstVeh?.vinMasked?.ifBlank { firstVeh.vin }.orEmpty()
                    .ifBlank { gricDetail?.vinMasked?.ifBlank { gricDetail.vin }.orEmpty() }
                val plate = firstVeh?.plateMasked?.ifBlank { firstVeh.plateNo }.orEmpty()
                    .ifBlank { gricDetail?.plateMasked?.ifBlank { gricDetail.plateNo }.orEmpty() }
                val model = listOfNotNull(
                    firstVeh?.yearEditionName,
                    firstVeh?.saleVersionName
                ).filter { it.isNotBlank() }.joinToString(" · ")
                    .ifBlank { gricDetail?.modelName.orEmpty() }
                val color = firstVeh?.colorName.orEmpty().ifBlank { gricDetail?.colorName.orEmpty() }

                if (model.isNotBlank()) add("年款与版本" to model)
                if (color.isNotBlank()) add("车身颜色" to color)
                if (plate.isNotBlank()) add("车牌号" to plate)
                if (vin.isNotBlank()) add("车架号 VIN" to vin)
                vs?.energy?.sohPct?.let { add("电池健康度 SOH" to "${formatWholeOrOne(it)}%") }
                vs?.climate?.pm25?.let { add("座舱 PM2.5" to formatWholeOrOne(it)) }
            }
            rows.forEach { (k, v) ->
                HairlineSummaryRow(label = k, value = v, isMonospace = true)
                HorizontalDivider(thickness = 1.dp, color = colors.line)
            }
        }
    }
}

@Composable
internal fun WhisperPillButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    active: Boolean = false,
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(if (active) colors.activePill else colors.glassSolid)
            .border(1.dp, colors.line, CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (!enabled) colors.subtle else if (active) colors.activeInk else colors.ink,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
    }
}

@Composable
private fun MinimalPaginationRow(
    page: Int,
    total: Int?,
    hasNext: Boolean,
    busy: Boolean,
    onPage: (Int) -> Unit
) {
    val colors = MistTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        WhisperPillButton(
            text = "上一页",
            enabled = page > 1 && !busy,
            onClick = { onPage(page - 1) }
        )
        Text(
            text = "第 $page 页" + (total?.let { " · 共 $it 条" }.orEmpty()),
            color = colors.muted,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace
        )
        WhisperPillButton(
            text = "下一页",
            enabled = hasNext && !busy,
            onClick = { onPage(page + 1) }
        )
    }
}

private fun extractTargetSocText(el: JsonElement?): String {
    if (el == null || el is JsonNull) return ""
    val prim = when (el) {
        is JsonObject -> el["soc"] ?: el["targetSoc"] ?: el["dischargeSoc"]
        else -> el
    } as? JsonPrimitive ?: return ""
    val raw = prim.contentOrNull?.trim().orEmpty()
    val num = raw.toDoubleOrNull() ?: return raw
    val pct = if (num > 100.0 && num <= 1000.0) num / 10.0 else num
    return if (pct % 1.0 == 0.0) "${pct.toInt()}%" else String.format(Locale.US, "%.1f%%", pct)
}

private fun jsonStr(el: JsonElement?): String =
    (el as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

private fun extractJsonList(el: JsonElement?, vararg extraKeys: String): List<JsonElement> {
    if (el == null || el is JsonNull) return emptyList()
    if (el is JsonArray) return el.toList()
    val obj = el as? JsonObject ?: return emptyList()
    for (k in listOf(*extraKeys, "list", "records", "rows", "items", "data")) {
        val arr = obj[k] as? JsonArray
        if (arr != null) return arr.toList()
    }
    return emptyList()
}
