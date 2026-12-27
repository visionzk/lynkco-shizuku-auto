package io.github.lkyauto.lynkco.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.lkyauto.lynkco.protocol.ChargeRecordItem
import io.github.lkyauto.lynkco.protocol.DrivingTripItem
import io.github.lkyauto.lynkco.protocol.EndpointCallStatus
import io.github.lkyauto.lynkco.protocol.GricCrypto
import io.github.lkyauto.lynkco.protocol.GricStatusParser
import io.github.lkyauto.lynkco.protocol.SentinelMediaItem
import io.github.lkyauto.lynkco.protocol.VehicleSnapshot
import io.github.lkyauto.lynkco.protocol.VehicleTireInfo
import io.github.lkyauto.lynkco.protocol.VehicleUiState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.util.Locale

@Composable
fun VehicleScreen(
    uiState: UiState,
    vehicleState: VehicleUiState,
    viewModel: MainViewModel,
    onOpenGricExtract: () -> Unit
) {
    var selectedSubTab by rememberSaveable { mutableIntStateOf(0) }
    var activeSentinelDialog by remember { mutableStateOf<Pair<SentinelMediaItem, Boolean>?>(null) }
    var activeTrackTripTitle by remember { mutableStateOf<String?>(null) }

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
            androidx.compose.material3.Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                shape = MaterialTheme.shapes.large,
                tonalElevation = 6.dp
            ) {
                Column(
                    modifier = Modifier
                        .padding(14.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("GPS 轨迹回放", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        TextButton(onClick = { activeTrackTripTitle = null }) { Text("关闭") }
                    }
                    if (vehicleState.trackPointsLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("正在加载轨迹坐标...", style = MaterialTheme.typography.bodySmall)
                    } else if (vehicleState.trackPointsError.isNotBlank()) {
                        Text(vehicleState.trackPointsError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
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

    val snapshot = vehicleState.snapshot
    val subTabs = listOf("实时车况", "充电与能耗", "车机与安防", "座舱与行程")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header + refresh bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("车辆档案与实时车况", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                val metaParts = buildList {
                    if (vehicleState.lastRefreshedAtIso.isNotBlank()) {
                        add("更新于 ${vehicleState.lastRefreshedAtIso.take(19).replace('T', ' ')}")
                    } else {
                        add("尚未刷新")
                    }
                    add(if (uiState.config.gricSecret.isNotBlank()) "GRIC 已配置" else "GRIC 未配置")
                    if (uiState.config.vehicleAutoRefreshEnabled) {
                        add("每 ${uiState.config.vehicleRefreshIntervalHours}h 自动刷新")
                    }
                }
                Text(
                    text = metaParts.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Button(
                enabled = !vehicleState.isLoading,
                onClick = { viewModel.refreshVehicleSnapshot(forceRefresh = true, fastOnly = false) }
            ) {
                Text(if (vehicleState.isLoading) "刷新中" else "刷新车况")
            }
        }

        if (vehicleState.isLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        if (uiState.config.gricSecret.isBlank()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "配置 GRIC 密钥后可解锁实时电量/续航、四轮胎压、哨兵影像与行程轨迹。",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onOpenGricExtract) {
                        Text("去配置")
                    }
                }
            }
        }

        if (vehicleState.errorMessage.isNotBlank()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = vehicleState.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        ScrollableTabRow(
            selectedTabIndex = selectedSubTab,
            edgePadding = 0.dp
        ) {
            subTabs.forEachIndexed { idx, label ->
                Tab(
                    selected = selectedSubTab == idx,
                    onClick = { selectedSubTab = idx },
                    text = { Text(label, maxLines = 1) }
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            when (selectedSubTab) {
                0 -> VehicleLiveTab(snapshot = snapshot)
                1 -> VehicleChargingTab(
                    snapshot = snapshot,
                    vehicleState = vehicleState,
                    onLoadChargePage = { page -> viewModel.loadChargeRecordsPage(page) }
                )
                2 -> VehicleGuardAndSecurityTab(
                    snapshot = snapshot,
                    onOpenMedia = { item, openVideo -> activeSentinelDialog = item to openVideo }
                )
                else -> VehicleCabinAndTripsTab(
                    snapshot = snapshot,
                    vehicleState = vehicleState,
                    onLoadTripsPage = { page -> viewModel.loadTripsPage(page) },
                    onLoadTrackPoints = { trip ->
                        val title = listOf(
                            trip.startTime.take(16).replace('T', ' '),
                            trip.endTime.take(16).replace('T', ' ')
                        ).filter { it.isNotBlank() }.joinToString(" → ").ifBlank { "行程 ${trip.tripId}" }
                        activeTrackTripTitle = title
                        viewModel.loadTrackPoints(trip)
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VehicleLiveTab(snapshot: VehicleSnapshot?) {
    if (snapshot == null || !snapshot.ok) {
        PlaceholderHintCard(
            text = snapshot?.errorMessage?.takeIf { it.isNotBlank() }
                ?: "暂无车辆快照，请先登录领克协议账号并点击右上角「刷新车况」。"
        )
        return
    }

    // 1. Layer 1 Vehicles
    if (snapshot.vehicles.isNotEmpty()) {
        snapshot.vehicles.forEach { v ->
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = v.vehicleTypeName.ifBlank { v.itemName.ifBlank { v.vehicleType.ifBlank { "领克车辆" } } },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    KvGrid(
                        listOf(
                            "VIN" to (v.vin.ifBlank { v.vinMasked }),
                            "车牌号" to (v.plateNo.ifBlank { v.plateMasked }),
                            "颜色" to (v.colorName.ifBlank { v.colorCode }),
                            "年款 / 版本" to listOf(v.yearEditionName, v.saleVersionName, v.appearanceName).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { v.itemName },
                            "动力 / 变速箱" to listOf(v.engineName, v.transmissionName).filter { it.isNotBlank() }.joinToString(" · "),
                            "类目" to v.categoryPath,
                            "SIM 实名" to v.simCert?.let { "${it.authResult.ifBlank { it.authStatus }} ${it.authDate.take(10)}".trim() }.orEmpty(),
                            "ICCID" to v.iccid,
                            "IMSI" to v.imsi,
                            "MSISDN" to v.msisdn,
                            "T-BOX ID" to v.tboxId
                        )
                    )
                }
            }
        }
    } else if (snapshot.gricVehicleDetail != null) {
        val vd = snapshot.gricVehicleDetail
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("车辆硬件与 SIM 档案", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                KvGrid(
                    listOf(
                        "车型" to vd.modelName.ifBlank { vd.itemName },
                        "VIN" to vd.vin.ifBlank { vd.vinMasked },
                        "车牌" to vd.plateNo.ifBlank { vd.plateMasked },
                        "ICCID" to vd.iccid,
                        "IMSI" to vd.imsi,
                        "MSISDN" to vd.msisdn,
                        "T-BOX ID" to vd.tboxId
                    )
                )
            }
        }
    }

    // 2. Owner Profile Card
    val prof = snapshot.profile
    val counts = prof.counts
    val exp = prof.expiringEnergy
    val directExt = snapshot.extendedDirect
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("车主与会员档案", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            val unreadMall = directExt["mall_unread_count"]?.let { el ->
                when (el) {
                    is JsonObject -> strVal(el["count"] ?: el["unreadCount"])
                    is JsonPrimitive -> el.contentOrNull.orEmpty()
                    else -> ""
                }
            }.orEmpty()
            val birthday = directExt["birthday_reminder"]?.let { el ->
                when (el) {
                    is JsonObject -> strVal(el["message"] ?: el["tip"] ?: el["title"]).ifBlank {
                        when ((el["isBirthday"] as? JsonPrimitive)?.booleanOrNull) {
                            true -> "今日生日"
                            false -> "无"
                            null -> ""
                        }
                    }
                    is JsonPrimitive -> when (el.booleanOrNull) {
                        true -> "有生日权益提醒"
                        false -> "无"
                        null -> when (el.contentOrNull?.trim()?.lowercase(Locale.US)) {
                            "true" -> "有生日权益提醒"
                            "false", "" -> "无"
                            else -> el.contentOrNull?.trim().orEmpty()
                        }
                    }
                    else -> ""
                }
            }.orEmpty()
            val memberExpireDate = remember(prof.memberLevelExpireAt) {
                val raw = prof.memberLevelExpireAt.trim()
                if (raw.length in setOf(10, 13) && raw.all { it.isDigit() }) {
                    raw.toLongOrNull()?.let { num ->
                        val sec = if (num > 10_000_000_000L) num / 1000L else num
                        if (sec > 0L) {
                            java.time.format.DateTimeFormatter.ISO_LOCAL_DATE
                                .withZone(io.github.lkyauto.lynkco.state.LynkCoClock.CHINA_ZONE)
                                .format(java.time.Instant.ofEpochSecond(sec))
                        } else {
                            ""
                        }
                    }.orEmpty()
                } else {
                    raw.take(10)
                }
            }
            KvGrid(
                listOf(
                    "昵称" to prof.displayName,
                    "姓名" to prof.realName,
                    "手机号" to prof.mobile,
                    "认证车主" to when (prof.isCarOwner) { true -> "是"; false -> "否"; null -> "" },
                    "会员等级" to listOf(prof.memberLevel, memberExpireDate.takeIf { it.isNotBlank() }?.let { "至 $it" }.orEmpty()).filter { it.isNotBlank() }.joinToString(" "),
                    "卡券总数" to (counts.couponCount?.let { "$it 张" } ?: ""),
                    "Co 积分 / 成长值" to "${counts.pointBalance.ifBlank { "--" }} / ${counts.growth?.toString() ?: "--"}",
                    "勋章 / 粉丝 / 关注" to "${counts.medalCount ?: "--"} / ${counts.fansCount ?: "--"} / ${counts.focusCount ?: "--"}",
                    "即将过期积分" to (exp.point?.let { "$it 分${exp.expiredDate?.let { d -> "（$d）" }.orEmpty()}" } ?: ""),
                    "商城未读" to (if (unreadMall.isNotBlank()) "$unreadMall 条" else ""),
                    "生日权益" to birthday
                )
            )
            if (prof.medals.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    prof.medals.take(12).forEach { m ->
                        SuggestionChip(
                            onClick = {},
                            label = { Text(m.name.ifBlank { m.levelName.ifBlank { "勋章" } }, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
            }
        }
    }

    // 3. GRIC Real-Time Vehicle Status
    val vs = snapshot.gricVehicleStatus
    if (vs == null) {
        PlaceholderHintCard(
            text = snapshot.gricMessage.ifBlank { "未获取到 GRIC 实时车况，请先配置 GRIC 密钥并刷新。" }
        )
        return
    }

    // 3a. GPS & Position
    val pos = vs.position
    val (normLat, normLng) = GricCrypto.normalizeGricLatLng(pos.latitude, pos.longitude)
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("精确 GPS 定位", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            KvGrid(
                listOf(
                    "定位状态" to if (pos.located) "已定位" else if (normLat != null && normLng != null) "有坐标记录" else "无定位",
                    "纬度 / 经度" to if (normLat != null && normLng != null) String.format(Locale.US, "%.6f, %.6f", normLat, normLng) else "--",
                    "海拔" to (pos.altitude?.let { "${fmtVal(it)} m" } ?: ""),
                    "航向角" to (pos.direction?.let { "${fmtVal(it)}°" } ?: ""),
                    "上报时间" to (pos.updatedAt ?: vs.updatedAt).orEmpty().take(19).replace('T', ' ')
                )
            )
        }
    }

    // 3b. Energy, Battery & Charging
    val e = vs.energy
    val chg = vs.charging
    val chgText = when (chg.isCharging) {
        true -> {
            val extra = listOfNotNull(
                chg.powerKw?.let { "${fmtVal(it)} kW" },
                chg.timeToFullMin?.let { "约 $it 分钟充满" }
            ).joinToString(" · ")
            if (extra.isNotBlank()) "充电中（$extra）" else "充电中"
        }
        false -> "未充电"
        null -> chg.status.orEmpty()
    }
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("能源、电池与充电", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            KvGrid(
                listOf(
                    "动力电池 SOC" to (e.socPct?.let { "${fmtVal(it)}%" } ?: ""),
                    "纯电续航" to (e.evRangeKm?.let { "${fmtVal(it)} km" } ?: ""),
                    "满电预计续航" to (e.evRange100Km?.let { "${fmtVal(it)} km" } ?: ""),
                    "20% SOC 续航" to (e.evRange20Km?.let { "${fmtVal(it)} km" } ?: ""),
                    "油量" to (e.fuelLevelPct?.let { pct ->
                        if (e.fuelLevelL != null) "${fmtVal(pct)}%（${fmtVal(e.fuelLevelL)} L）" else "${fmtVal(pct)}%"
                    } ?: ""),
                    "燃油续航" to (e.fuelRangeKm?.let { "${fmtVal(it)} km" } ?: ""),
                    "综合续航" to (e.totalRangeKm?.let { "${fmtVal(it)} km" } ?: ""),
                    "总里程" to (e.odometerKm?.let { odo ->
                        if (e.evOdometerKm != null) "${fmtVal(odo)} km（纯电 ${fmtVal(e.evOdometerKm)} km）" else "${fmtVal(odo)} km"
                    } ?: ""),
                    "平均电耗" to (e.avgPowerConsumption?.let { "${fmtVal(it)} kWh/100km" } ?: ""),
                    "12V 蓄电池" to (e.battery12v?.let { "${fmtVal(it)} V" } ?: ""),
                    "高压电压" to (e.hvBatteryVoltage?.let { "${fmtVal(it)} V" } ?: ""),
                    "动力电池温度" to ((e.hvBatteryTempC ?: e.batteryTempSmartC)?.let { "${fmtVal(it)}°C" } ?: ""),
                    "电池健康度 SOH" to (e.sohPct?.let { "${fmtVal(it)}%" } ?: ""),
                    "充电状态" to chgText,
                    "充电模式" to e.chargeMode.orEmpty(),
                    "充电口盖" to e.chargeLidStatus.orEmpty(),
                    "对外放电" to if (e.discharging == true) "放电中" else ""
                )
            )
        }
    }

    // 3c. Security, Doors & Windows
    val sec = vs.security
    val cli = vs.climate
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("安防、四门与四窗", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            KvGrid(
                listOf(
                    "中控锁" to fmtBoolText(sec.centralLocked, "已锁车", "未锁车"),
                    "发动机 / 点火" to fmtBoolText(sec.engineRunning, "运行中", "已熄火"),
                    "电子手刹" to fmtBoolText(sec.electricParkBrake, "已拉起", "已释放"),
                    "后备箱" to listOfNotNull(
                        sec.trunkOpen?.let { if (it) "开启" else "关闭" },
                        sec.trunkLocked?.let { if (it) "已锁" else "未锁" }
                    ).joinToString(" / "),
                    "前机舱盖" to fmtBoolText(sec.hoodOpen, "开启", "关闭"),
                    "天窗 / 遮阳帘" to listOfNotNull(
                        sec.sunroofOpen?.let { if (it) "天窗开" else "天窗关" },
                        cli.sunroofPos?.let { "位置 $it%" },
                        cli.sunshade?.let { "遮阳帘 $it" }
                    ).joinToString(" · "),
                    "侧滑门 (左/右)" to if (sec.slideDoorLeft != null || sec.slideDoorRight != null) {
                        "${sec.slideDoorLeft ?: "--"} / ${sec.slideDoorRight ?: "--"}"
                    } else ""
                )
            )

            val cornerSpecs = listOf(
                "driver" to "主驾",
                "passenger" to "副驾",
                "driver_rear" to "左后",
                "passenger_rear" to "右后"
            )
            val cornerRows = cornerSpecs.mapNotNull { (key, label) ->
                val dOpen = parseDoorOpen(sec.doors[key])
                val dLock = parseDoorLock(sec.doorLocks[key])
                val wOpen = parseDoorOpen(sec.windows[key])
                val wPos = cli.windowPositions[key]
                val dPos = sec.doorPositions[key]
                if (sec.doors[key] == null && sec.doorLocks[key] == null && sec.windows[key] == null && wPos == null && dPos == null) {
                    null
                } else {
                    val alert = dOpen == true || dLock == false || wOpen == true
                    val text = listOfNotNull(
                        dOpen?.let { if (it) "门开" else "门关" } ?: dPos?.let { "门 $it" },
                        dLock?.let { if (it) "已锁" else "未锁" },
                        wOpen?.let { if (it) "窗开" else "窗关" } ?: wPos?.let { "窗 $it%" }
                    ).joinToString(" · ").ifBlank { "--" }
                    Triple(label, text, alert)
                }
            }
            if (cornerRows.isNotEmpty()) {
                cornerRows.chunked(2).forEach { pair ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { (label, text, alert) ->
                            OutlinedCard(
                                modifier = Modifier.weight(1f),
                                border = BorderStroke(
                                    1.dp,
                                    if (alert) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant
                                ),
                                colors = CardDefaults.outlinedCardColors(
                                    containerColor = if (alert) {
                                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                                    }
                                )
                            ) {
                                Column(Modifier.padding(10.dp)) {
                                    Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                    Text(text, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 3d. Tires (4-wheel)
    val tires = vs.tires
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("四轮胎压、胎温与告警", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            val tirePairs = listOf(
                listOf("前左" to tires.fl, "前右" to tires.fr),
                listOf("后左" to tires.rl, "后右" to tires.rr)
            )
            tirePairs.forEach { row ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { (label, tire) ->
                        TireTile(label = label, tire = tire, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }

    // 3e. Climate & Air Quality
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("空调、空气质量与座舱舒适", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            KvGrid(
                listOf(
                    "车内 / 车外温度" to "${cli.interiorTempC?.let { fmtVal(it) } ?: "--"}°C / ${cli.exteriorTempC?.let { fmtVal(it) } ?: "--"}°C",
                    "车内湿度" to (cli.interiorHumidityPct?.let { "${fmtVal(it)}%" } ?: ""),
                    "PM2.5 / AQI" to if (cli.pm25 != null || cli.aqi != null) {
                        "${cli.pm25?.let { fmtVal(it) } ?: "--"} / ${cli.aqi?.let { fmtVal(it) } ?: "--"}"
                    } else "",
                    "空调 / 鼓风机" to fmtBoolText(cli.acOn, "开启", "关闭"),
                    "预调节空调" to fmtBoolText(cli.preClimateActive, "运行中", "关闭"),
                    "除霜除雾" to fmtBoolText(cli.defrostActive, "开启", "关闭"),
                    "座舱通风" to fmtBoolText(cli.cabinVentActive, "开启", "关闭"),
                    "极速升温 / 降温" to listOfNotNull(
                        cli.rapidWarmActive?.let { "升温:${if (it) "开" else "关"}" },
                        cli.rapidCoolActive?.let { "降温:${if (it) "开" else "关"}" }
                    ).joinToString(" / "),
                    "座椅加热" to if (cli.seatHeatActive != null || cli.seatHeatLevel != null) {
                        "${fmtBoolText(cli.seatHeatActive, "开", "关")} ${cli.seatHeatLevel?.let { "${it}档" }.orEmpty()}".trim()
                    } else "",
                    "座椅通风" to if (cli.seatVentActive != null || cli.seatVentLevel != null) {
                        "${fmtBoolText(cli.seatVentActive, "开", "关")} ${cli.seatVentLevel?.let { "${it}档" }.orEmpty()}".trim()
                    } else "",
                    "方向盘加热" to fmtBoolText(cli.steeringHeatActive, "开启", "关闭"),
                    "香氛档位" to cli.fragranceLevel.orEmpty()
                )
            )
        }
    }

    // 3f. Maintenance & Lights
    val maint = vs.maintenance
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("保养、油液与灯光", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            KvGrid(
                listOf(
                    "距下次保养" to "${maint.distanceToServiceKm?.let { fmtVal(it) } ?: "--"} km / ${maint.daysToService?.toString() ?: "--"} 天",
                    "保养告警" to maint.serviceWarning.orEmpty(),
                    "机油寿命" to (maint.oilHealthPct?.let { "${fmtVal(it)}%" } ?: ""),
                    "机油液位 / 压力" to listOfNotNull(maint.oilLevelStatus, maint.oilPressureStatus).joinToString(" / "),
                    "机油温度" to (maint.oilTempC?.let { "${fmtVal(it)}°C" } ?: ""),
                    "制动液 / 玻璃水" to listOfNotNull(maint.brakeFluidStatus, maint.washerFluidStatus).joinToString(" / "),
                    "冷却液" to listOfNotNull(maint.coolantLevel, maint.coolantTempC?.let { "${fmtVal(it)}°C" }).joinToString(" · "),
                    "远光 / 近光灯" to if (maint.highBeam != null || maint.lowBeam != null) {
                        "${fmtBoolText(maint.highBeam, "开", "关").ifBlank { "--" }} / ${fmtBoolText(maint.lowBeam, "开", "关").ifBlank { "--" }}"
                    } else "",
                    "未读车联消息" to (snapshot.unreadCarMessages?.let { "$it 条" } ?: "")
                )
            )
        }
    }
}

@Composable
private fun VehicleChargingTab(
    snapshot: VehicleSnapshot?,
    vehicleState: VehicleUiState,
    onLoadChargePage: (Int) -> Unit
) {
    val epStatuses = snapshot?.endpointStatuses.orEmpty()
    val chargingObj = snapshot?.extendedGric?.get("charging") as? JsonObject

    if (chargingObj == null) {
        PlaceholderHintCard("暂未获取到充电计划与目标 SOC 数据，请先配置 GRIC 密钥并点击「刷新车况」。")
    } else {
        val socObj = chargingObj["latest_soc"]
        val disObj = chargingObj["latest_discharge_soc"]
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("目标 SOC 与放电阈值", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                val pairs = listOf(
                    "目标充电 SOC" to formatSocVal(socObj).ifBlank { "未设置" },
                    "目标 SOC 更新" to ((socObj as? JsonObject)?.let { strVal(it["socTime"]) }.orEmpty()),
                    "放电截止 SOC" to formatSocVal(disObj).ifBlank { "未设置" },
                    "放电阈值更新" to ((disObj as? JsonObject)?.let { strVal(it["socTime"]) }.orEmpty())
                )
                KvGrid(
                    pairs,
                    emptyFallback = summarizeEndpointErrors(epStatuses, listOf("gric_charge_latest_soc", "gric_charge_latest_discharge_soc"))
                )
            }
        }

        val cp = chargingObj["charging_plan"] as? JsonObject
        val oncePlan = chargingObj["once_charging_plan"]
        val bc = chargingObj["booking_charge"] as? JsonObject
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("充电计划与预约", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                val cpCmd = cp?.let { strVal(it["command"]) }.orEmpty()
                val cpStatus = when (cpCmd) {
                    "start" -> "已启用"
                    "stop" -> "已关闭"
                    else -> cpCmd
                }
                val slots = (bc?.get("settings") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
                val pairs = buildList {
                    if (cpStatus.isNotBlank()) add("定时充电状态" to cpStatus)
                    val startT = cp?.let { strVal(it["startTime"]) }.orEmpty()
                    val endT = cp?.let { strVal(it["endTime"]) }.orEmpty()
                    if (startT.isNotBlank() && endT.isNotBlank()) add("充电时段" to "$startT ~ $endT")
                    cp?.let { strVal(it["scheduledTime"]) }?.takeIf { it.isNotBlank() }?.let { add("预约时间" to it) }
                    (bc?.get("priorityToSoc") as? JsonPrimitive)?.booleanOrNull?.let {
                        add("优先充至目标 SOC" to if (it) "是" else "否")
                    }
                    if (oncePlan != null && oncePlan !is JsonNull) {
                        add("单次充电计划" to summarizeJsonBrief(oncePlan))
                    }
                }
                KvGrid(
                    pairs,
                    emptyFallback = summarizeEndpointErrors(epStatuses, listOf("gric_charge_plan_new", "gric_charge_once_plan", "gric_charge_booking"))
                        .ifBlank { "当前无定时充电计划。" }
                )
                slots.forEach { slot ->
                    val enabled = strVal(slot["sts"]) in setOf("1", "true")
                    Text(
                        text = "• 预约槽 #${strVal(slot["id"]).ifBlank { "--" }}：${strVal(slot["startTime"]).ifBlank { "--" }} ~ ${strVal(slot["endTime"]).ifBlank { "--" }}（${if (enabled) "启用" else "停用"}）",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        val tp = chargingObj["travel_plan"] as? JsonObject
        val vtm = chargingObj["booking_vtm"]
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("原车出行计划与 VTM 预约", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                val tpCmd = tp?.let { strVal(it["command"]) }.orEmpty()
                val pairs = buildList {
                    if (tpCmd.isNotBlank()) {
                        add("出行计划状态" to when (tpCmd) { "start" -> "已启用"; "stop" -> "已关闭"; else -> tpCmd })
                    }
                    tp?.let { strVal(it["ac"]) }?.takeIf { it.isNotBlank() }?.let {
                        add("预调空调" to if (it == "true" || it == "1") "开启" else "关闭")
                    }
                    tp?.let { strVal(it["btActive"]) }?.takeIf { it.isNotBlank() }?.let {
                        add("电池预热" to if (it == "true" || it == "1") "开启" else "关闭")
                    }
                    tp?.let { strVal(it["scheduledTime"]) }?.takeIf { it.isNotBlank() }?.let { add("单次预约" to it) }
                    if (vtm != null && vtm !is JsonNull) add("VTM 预约" to summarizeJsonBrief(vtm))
                }
                KvGrid(
                    pairs,
                    emptyFallback = summarizeEndpointErrors(epStatuses, listOf("gric_charge_travel_plan", "gric_charge_booking_vtm"))
                        .ifBlank { "暂未配置原车出行计划。" }
                )
                val schedules = (tp?.get("scheduleList") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
                if (schedules.isNotEmpty()) {
                    val text = schedules.joinToString(" · ") { sc ->
                        val dayLabel = weekdayName(strVal(sc["day"]))
                        val active = strVal(sc["timerActivation"]) in setOf("1", "true")
                        "$dayLabel ${strVal(sc["startTime"]).ifBlank { "--" }}(${if (active) "开" else "停"})"
                    }
                    Text(text, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    // 历史充电记录 UI 暂时隐藏（底层 API 与解析代码保留）
    if (false) {
    // Paginated Charge Records
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("历史充电记录", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Button(
                    enabled = !vehicleState.chargeRecordsLoading,
                    onClick = { onLoadChargePage(1) }
                ) {
                    Text(if (vehicleState.chargeRecordsLoading) "查询中" else "拉取记录")
                }
            }
            if (vehicleState.chargeRecordsLoading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (vehicleState.chargeRecordsError.isNotBlank()) {
                Text(vehicleState.chargeRecordsError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (vehicleState.chargeRecords.isEmpty() && !vehicleState.chargeRecordsLoading) {
                Text("点击右上角「拉取记录」分页查询充电历史。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                vehicleState.chargeRecords.forEach { rec ->
                    ChargeRecordCard(rec)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        enabled = vehicleState.chargeRecordsPage > 1 && !vehicleState.chargeRecordsLoading,
                        onClick = { onLoadChargePage(vehicleState.chargeRecordsPage - 1) }
                    ) { Text("上一页") }
                    Text(
                        text = "第 ${vehicleState.chargeRecordsPage} 页" + (vehicleState.chargeRecordsTotal?.let { " · 共 $it 条" } ?: ""),
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedButton(
                        enabled = vehicleState.chargeRecords.size >= 20 && !vehicleState.chargeRecordsLoading,
                        onClick = { onLoadChargePage(vehicleState.chargeRecordsPage + 1) }
                    ) { Text("下一页") }
                }
            }
        }
    }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VehicleGuardAndSecurityTab(
    snapshot: VehicleSnapshot?,
    onOpenMedia: (SentinelMediaItem, Boolean) -> Unit
) {
    val gricExt = snapshot?.extendedGric.orEmpty()
    val epStatuses = snapshot?.endpointStatuses.orEmpty()
    if (gricExt.isEmpty()) {
        PlaceholderHintCard("暂未获取到车机与安防数据，请先配置 GRIC 密钥并点击「刷新车况」。")
        return
    }

    // 1. Power Mode & Widget
    val pm = gricExt["power_mode"]
    val ws = gricExt["widget_status"]
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("电源模式与桌面组件", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            val pairs = buildList {
                if (pm != null && pm !is JsonNull) {
                    val v = if (pm is JsonObject) strVal(pm["powerMode"]).ifBlank { summarizeJsonBrief(pm) } else summarizeJsonBrief(pm)
                    if (v.isNotBlank()) add("电源模式" to v)
                }
                if (ws is JsonObject) {
                    ws.entries.take(4).forEach { (k, v) ->
                        if (v !is JsonObject && v !is JsonArray && v !is JsonNull) {
                            add(k to strVal(v))
                        }
                    }
                }
            }
            KvGrid(
                pairs,
                emptyFallback = summarizeEndpointErrors(epStatuses, listOf("gric_power_mode", "gric_widget_status")).ifBlank { "暂无数据。" }
            )
        }
    }

    // 2. Network Flow
    val flow = gricExt["flow"] as? JsonObject
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("车机流量信息", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            val pairs = buildList {
                if (flow != null) {
                    strVal(flow["remainFlow"]).takeIf { it.isNotBlank() }?.let { add("剩余流量" to it) }
                    strVal(flow["totalFlow"]).takeIf { it.isNotBlank() }?.let { add("总流量" to it) }
                    strVal(flow["usedFlow"]).takeIf { it.isNotBlank() }?.let { add("已用流量" to it) }
                    strVal(flow["remainMb"]).takeIf { it.isNotBlank() }?.let { add("剩余(MB)" to "$it MB") }
                    (flow["listFlow"] as? JsonArray)?.let { add("流量包数" to "${it.size} 个") }
                }
            }
            KvGrid(
                pairs,
                emptyFallback = summarizeEndpointErrors(epStatuses, listOf("gric_flow")).ifBlank { "当前车型未返回车机流量包。" }
            )
        }
    }

    // 3. Car OTA
    val ota = gricExt["ota"] as? JsonObject
    val otaVer = ota?.get("version") as? JsonObject
    val otaSet = ota?.get("setting") as? JsonObject
    val otaApp = ota?.get("check_app") as? JsonObject
    var showReleaseNote by remember { mutableStateOf(false) }
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("车机 OTA 版本与设置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            val curVerObj = otaVer?.get("currentVehicleVersion") as? JsonObject
            val tgtVerObj = otaVer?.get("targetVehicleVersion") as? JsonObject
            val pairs = buildList {
                val curVer = strVal(curVerObj?.get("displayVersion")).ifBlank { strVal(otaVer?.get("currentVersion")) }
                if (curVer.isNotBlank()) add("当前车机版本" to curVer)
                strVal(tgtVerObj?.get("displayVersion")).takeIf { it.isNotBlank() }?.let { add("目标版本" to it) }
                (otaVer?.get("hasNewAssignment") as? JsonPrimitive)?.booleanOrNull?.let {
                    add("新版本检测" to if (it) "发现新版本" else "已是最新")
                }
                otaVer?.let { strVal(it["synchronizeStatus"]) }?.takeIf { it.isNotBlank() }?.let { add("云端同步" to it) }
                (otaSet?.get("autoDownload") as? JsonPrimitive)?.booleanOrNull?.let { add("自动下载" to if (it) "是" else "否") }
                (otaSet?.get("autoInstallation") as? JsonPrimitive)?.booleanOrNull?.let { add("自动安装" to if (it) "开启" else "关闭") }
                (otaSet?.get("nightInstallation") as? JsonPrimitive)?.booleanOrNull?.let { add("夜间安装" to if (it) "是" else "否") }
                ((otaApp?.get("isSupportApp") ?: otaSet?.get("isSupportApp")) as? JsonPrimitive)?.booleanOrNull?.let {
                    add("App 远程 OTA" to if (it) "支持" else "不支持")
                }
            }
            KvGrid(
                pairs,
                emptyFallback = summarizeEndpointErrors(epStatuses, listOf("gric_ota_version", "gric_ota_check_app", "gric_ota_setting"))
                    .ifBlank { "暂无 OTA 数据。" }
            )
            val notesArr = curVerObj?.get("bssPackageReleaseNotes") as? JsonArray
            val noteText = notesArr?.mapNotNull { it as? JsonObject }?.firstOrNull()?.let {
                strVal(it["releaseNote"] ?: it["note"] ?: it["content"] ?: it["text"])
            }.orEmpty()
            if (noteText.isNotBlank()) {
                TextButton(onClick = { showReleaseNote = !showReleaseNote }) {
                    Text(if (showReleaseNote) "收起当前版本更新说明" else "查看当前版本更新说明")
                }
                if (showReleaseNote) {
                    Text(noteText.take(2000), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    // 4. Car Messages
    val cm = gricExt["car_messages"]
    val cmList = extractArray(cm)
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("车联消息列表", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (cmList.isEmpty()) {
                Text(
                    text = summarizeEndpointErrors(epStatuses, listOf("gric_car_message_list")).ifBlank { "暂无车联消息。" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                cmList.take(15).forEach { el ->
                    val m = el as? JsonObject ?: return@forEach
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(strVal(m["title"]).ifBlank { "车联消息" }, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                            val readFlag = (m["read"] as? JsonPrimitive)?.booleanOrNull
                            if (readFlag != null) {
                                Text(
                                    if (readFlag) "已读" else "未读",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (readFlag) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        strVal(m["content"]).takeIf { it.isNotBlank() }?.let {
                            Text(it.take(200), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        HorizontalDivider(modifier = Modifier.padding(top = 4.dp))
                    }
                }
            }
        }
    }

    // 5. Sentinel & Parking Photos / Videos (with in-app SentinelVideoDialog!)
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
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("驻车拍照与哨兵影像（应用内直放）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (sentinelItems.isEmpty()) {
                Text(
                    text = summarizeEndpointErrors(
                        epStatuses,
                        listOf("gric_parking_pics", "gric_sentinel_events", "gric_sentinel_photos", "gric_sentinel_files")
                    ).ifBlank { "暂无驻车拍照或哨兵影像记录。" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                val countsText = sentinelItems.groupingBy { it.tag }.eachCount()
                    .entries.joinToString(" · ") { "${it.key} ${it.value}" }
                Text(countsText, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                sentinelItems.forEach { item ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(item.title.ifBlank { item.tag }, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                                Text(item.tag, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                            if (item.timeText.isNotBlank()) {
                                Text(item.timeText, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (item.imgUrl.isNotBlank()) {
                                    OutlinedButton(onClick = { onOpenMedia(item, false) }) {
                                        Text("查看图片")
                                    }
                                }
                                if (item.videoUrl.isNotBlank()) {
                                    Button(onClick = { onOpenMedia(item, true) }) {
                                        Text("播放录像")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 6. Geofences
    val fences = extractArray(gricExt["fences"])
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("电子围栏列表", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (fences.isEmpty()) {
                Text(
                    text = summarizeEndpointErrors(epStatuses, listOf("gric_fences")).ifBlank { "暂无电子围栏。" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                fences.take(20).forEach { el ->
                    val fc = el as? JsonObject ?: return@forEach
                    val name = strVal(fc["name"]).ifBlank { strVal(fc["centerName"]).ifBlank { "电子围栏" } }
                    val radius = strVal(fc["radius"])
                    val enabled = strVal(fc["enable"]) in setOf("1", "true") || strVal(fc["status"]) == "1"
                    Text(
                        text = "• $name${if (radius.isNotBlank()) " · 半径 ${radius}m" else ""} · ${if (enabled) "已启用" else "未启用"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }

    // 7. Capabilities & Permissions
    val caps = gricExt["capabilities"]
    val perms = gricExt["permissions"] as? JsonArray
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("车辆能力集与权限", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            val pairs = buildList {
                if (caps is JsonObject) {
                    add("已启用能力数" to "${caps.size} 项")
                    strVal(caps["C_ZAF_9"]).takeIf { it.isNotBlank() }?.let { add("空调温度区间" to "${it.replace(",", " ~ ")} °C") }
                    strVal(caps["T_DK_1"]).takeIf { it.isNotBlank() }?.let { add("数字钥匙额度" to "$it 把") }
                    strVal(caps["S_SHARE_1"]).takeIf { it.isNotBlank() }?.let { add("车辆分享额度" to "$it 次") }
                    strVal(caps["V_OTA_1"]).takeIf { it.isNotBlank() }?.let { add("支持 OTA" to if (it.equals("Y", true)) "支持" else it) }
                } else if (caps is JsonArray) {
                    add("已启用能力数" to "${caps.size} 项")
                }
            }
            KvGrid(
                pairs,
                emptyFallback = summarizeEndpointErrors(epStatuses, listOf("gric_capabilities", "gric_permissions")).ifBlank { "暂无能力集数据。" }
            )
            if (perms != null && perms.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    perms.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.forEach { p ->
                        val label = when (p) {
                            "digital-key" -> "数字钥匙"
                            "remote-control" -> "远程车控"
                            "view-vehicle-location" -> "查看车辆位置"
                            else -> p
                        }
                        SuggestionChip(onClick = {}, label = { Text(label, style = MaterialTheme.typography.labelSmall) })
                    }
                }
            }
        }
    }
}

@Composable
private fun VehicleCabinAndTripsTab(
    snapshot: VehicleSnapshot?,
    vehicleState: VehicleUiState,
    onLoadTripsPage: (Int) -> Unit,
    onLoadTrackPoints: (DrivingTripItem) -> Unit
) {
    val gricExt = snapshot?.extendedGric.orEmpty()
    val directExt = snapshot?.extendedDirect.orEmpty()
    val epStatuses = snapshot?.endpointStatuses.orEmpty()
    var highlightedOrigIdx by remember(vehicleState.trips) { mutableIntStateOf(-1) }

    // 1. Cabin comfort (filtering empty fridge skeleton)
    val cabin = gricExt["cabin"] as? JsonObject
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("座舱舒适（香氛 / 冷暖箱 / 供氧 / AI 空调）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            val pairs = buildList {
                if (cabin != null) {
                    cabin["climate_schedules"]?.takeIf { hasMeaningfulJson(it) }?.let {
                        add("空调预约" to "${extractArray(it).size} 条")
                    }
                    cabin["smart_temp"]?.takeIf { hasMeaningfulJson(it) }?.let { add("智能温控" to summarizeJsonBrief(it)) }
                    cabin["temperature_pattern"]?.takeIf { hasMeaningfulJson(it) }?.let { add("温控模式" to summarizeJsonBrief(it)) }
                    cabin["fragrance"]?.takeIf { hasMeaningfulJson(it) }?.let { add("香氛状态" to summarizeJsonBrief(it)) }
                    cabin["fridge"]?.takeIf { !GricStatusParser.isEmptyFridgeSkeleton(it) && hasMeaningfulJson(it) }?.let {
                        add("车载冷暖箱" to summarizeJsonBrief(it))
                    }
                    cabin["freezer"]?.takeIf { hasMeaningfulJson(it) }?.let { add("冷冻箱" to summarizeJsonBrief(it)) }
                    cabin["oxygen_supply"]?.takeIf { hasMeaningfulJson(it) }?.let { add("供氧状态" to summarizeJsonBrief(it)) }
                    cabin["ai_climate"]?.takeIf { hasMeaningfulJson(it) }?.let { add("AI 空调" to summarizeJsonBrief(it)) }
                }
            }
            KvGrid(pairs, emptyFallback = "当前车型未配备或暂无座舱舒适扩展数据。")
        }
    }

    // 2. Digital Keys
    val dk = gricExt["digital_keys"] as? JsonObject
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("数字钥匙（DKBS / CCC / BKS）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            val dkbs = extractArray(dk?.get("dkbs_keys"))
            val ccc = extractArray(dk?.get("ccc_keys"), "shareDigitalKeyList")
            val bks = extractArray(dk?.get("bks_keys"))
            val slotsEl = dk?.get("remaining_slots")
            val slotsVal = if (slotsEl is JsonObject) {
                strVal(slotsEl["remainingSlotQuantity"] ?: slotsEl["remaining"])
            } else {
                strVal(slotsEl)
            }
            val pairs = buildList {
                if (dkbs.isNotEmpty()) add("DKBS 钥匙数" to "${dkbs.size} 把")
                if (ccc.isNotEmpty()) add("CCC 钥匙数" to "${ccc.size} 把")
                if (bks.isNotEmpty()) add("BKS 钥匙数" to "${bks.size} 把")
                if (slotsVal.isNotBlank()) add("剩余钥匙槽位" to "$slotsVal 个")
            }
            KvGrid(
                pairs,
                emptyFallback = summarizeEndpointErrors(
                    epStatuses,
                    listOf("gric_dkbs_key_list", "gric_dkbs_ccc_key_list", "gric_dkbs_remaining_slots", "gric_bks_key_list")
                ).ifBlank { "暂无数字钥匙数据。" }
            )
            (dkbs + ccc + bks).take(12).forEach { el ->
                val obj = el as? JsonObject ?: return@forEach
                val kName = strVal(obj["name"] ?: obj["keyName"] ?: obj["nickName"] ?: obj["deviceName"] ?: obj["keyId"]).ifBlank { "数字钥匙" }
                val kStat = strVal(obj["dkStatus"] ?: obj["status"])
                Text("• $kName${if (kStat.isNotBlank()) "（$kStat）" else ""}", style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    // 3. Vehicle Shares
    val shares = gricExt["vehicle_shares"] as? JsonObject
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("车辆授权分享与历史", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            val shareList = extractArray(shares?.get("share_list"))
            val shareHist = extractArray(shares?.get("share_histories"))
            val cntEl = shares?.get("share_count")
            val cntStr = if (cntEl is JsonObject) strVal(cntEl["count"] ?: cntEl["total"]) else strVal(cntEl)
            val pairs = buildList {
                if (cntStr.isNotBlank()) add("当前有效分享" to "$cntStr 人")
                if (shareList.isNotEmpty()) add("分享列表" to "${shareList.size} 条")
                if (shareHist.isNotEmpty()) add("历史分享" to "${shareHist.size} 条")
            }
            KvGrid(
                pairs,
                emptyFallback = summarizeEndpointErrors(epStatuses, listOf("gric_share_count", "gric_share_list", "gric_share_histories"))
                    .ifBlank { "暂无车辆分享记录。" }
            )
        }
    }

    // 4. Driving Ranks + Mall/Dealers
    val rankings = gricExt["rankings"] as? JsonObject
    if (rankings != null && hasMeaningfulJson(rankings)) {
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("驾驶与能耗排行", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                KvGrid(
                    listOf(
                        "里程排行" to summarizeJsonBrief(rankings["mileage"]),
                        "油耗排行" to summarizeJsonBrief(rankings["fuel_consumption"]),
                        "电耗排行" to summarizeJsonBrief(rankings["electricity_consumption"])
                    )
                )
            }
        }
    }

    if (directExt.isNotEmpty()) {
        val mallMsgs = extractArray(directExt["mall_messages"])
        val dealers = extractArray(directExt["order_dealers"])
        if (mallMsgs.isNotEmpty() || dealers.isNotEmpty()) {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("站内消息与关联经销商", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    KvGrid(
                        listOf(
                            "站内消息数" to (if (mallMsgs.isNotEmpty()) "${mallMsgs.size} 条" else ""),
                            "关联经销商" to dealers.take(6).mapNotNull { (it as? JsonObject)?.let { d -> strVal(d["dealerName"] ?: d["name"]) }.takeIf { s -> !s.isNullOrBlank() } }.joinToString("、")
                        )
                    )
                }
            }
        }
    }

    // 5. Trips Analytics Chart + Paginated Trip Cards
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("驾驶行程与 GPS 轨迹", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Button(
                    enabled = !vehicleState.tripsLoading,
                    onClick = { onLoadTripsPage(1) }
                ) {
                    Text(if (vehicleState.tripsLoading) "拉取中" else "拉取行程")
                }
            }
            if (vehicleState.tripsLoading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (vehicleState.tripsError.isNotBlank()) {
                Text(vehicleState.tripsError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (vehicleState.trips.isEmpty() && !vehicleState.tripsLoading) {
                Text("点击右上角「拉取行程」查看近 90 天行程分析图表与离线 GPS 轨迹。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    if (vehicleState.trips.isNotEmpty()) {
        TripsAnalyticsChartCard(
            trips = vehicleState.trips,
            selectedOrigIdx = highlightedOrigIdx,
            onSelectTripOrigIdx = { idx -> highlightedOrigIdx = idx }
        )

        vehicleState.trips.forEachIndexed { idx, trip ->
            TripItemCard(
                trip = trip,
                highlighted = idx == highlightedOrigIdx,
                onViewTrack = { onLoadTrackPoints(trip) }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                enabled = vehicleState.tripsPage > 1 && !vehicleState.tripsLoading,
                onClick = { onLoadTripsPage(vehicleState.tripsPage - 1) }
            ) { Text("上一页") }
            Text(
                text = "第 ${vehicleState.tripsPage} 页" + (vehicleState.tripsTotal?.let { " · 共 $it 条" } ?: ""),
                style = MaterialTheme.typography.bodySmall
            )
            OutlinedButton(
                enabled = vehicleState.trips.size >= 20 && !vehicleState.tripsLoading,
                onClick = { onLoadTripsPage(vehicleState.tripsPage + 1) }
            ) { Text("下一页") }
        }
    }
}

@Composable
private fun TripItemCard(
    trip: DrivingTripItem,
    highlighted: Boolean,
    onViewTrack: () -> Unit
) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(
            width = if (highlighted) 2.dp else 1.dp,
            color = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        colors = CardDefaults.outlinedCardColors(
            containerColor = if (highlighted) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        )
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val timeTitle = "${trip.startTime.take(16).replace('T', ' ').ifBlank { "--" }} → ${trip.endTime.take(16).replace('T', ' ').ifBlank { "--" }}"
                Text(timeTitle, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (trip.tripId.isNotBlank() || trip.trackPoints.isNotEmpty()) {
                    OutlinedButton(onClick = onViewTrack) {
                        Text("GPS 轨迹")
                    }
                }
            }
            KvGrid(
                listOf(
                    "里程" to (trip.distanceKm?.let { "${fmtVal(it)} km" } ?: "--"),
                    "时长" to (trip.durationMin?.let { "${fmtVal(it)} 分" } ?: "--"),
                    "均速" to (trip.avgSpeedKmh?.let { "${fmtVal(it)} km/h" } ?: "--"),
                    "电耗" to (trip.avgPowerConsumption?.let { fmtVal(it) } ?: ""),
                    "能耗回收" to (trip.energyRecovery?.let { fmtVal(it) } ?: ""),
                    "油耗" to (trip.avgFuelConsumption?.takeIf { it > 0.0 }?.let { fmtVal(it) } ?: ""),
                    "起点" to trip.startAddress,
                    "终点" to trip.endAddress
                )
            )
        }
    }
}

@Composable
private fun ChargeRecordCard(rec: ChargeRecordItem) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = rec.stationName.ifBlank { rec.startTime.take(16).replace('T', ' ').ifBlank { "充电记录" } },
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = rec.chargeEnergyKwh?.let { "${fmtVal(it)} kWh" } ?: rec.chargeType.ifBlank { "充电" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
            }
            val details = buildList {
                if (rec.startTime.isNotBlank()) add("开始 ${rec.startTime.take(16).replace('T', ' ')}")
                if (rec.endTime.isNotBlank()) add("结束 ${rec.endTime.take(16).replace('T', ' ')}")
                if (rec.startSoc != null && rec.endSoc != null) add("SOC ${fmtVal(rec.startSoc)}% → ${fmtVal(rec.endSoc)}%")
                if (rec.durationMin != null) add("时长 ${fmtVal(rec.durationMin)} 分")
                if (rec.status.isNotBlank()) add(rec.status)
            }
            if (details.isNotEmpty()) {
                Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun TireTile(label: String, tire: VehicleTireInfo, modifier: Modifier = Modifier) {
    val warn = !tire.warningStatus.isNullOrBlank() &&
        tire.warningStatus != "0" &&
        !tire.warningStatus.equals("NORMAL", ignoreCase = true)
    OutlinedCard(
        modifier = modifier,
        border = BorderStroke(1.dp, if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant),
        colors = CardDefaults.outlinedCardColors(
            containerColor = if (warn) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
        )
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                if (warn) {
                    Text("告警", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
            val pText = when {
                tire.pressureBar != null && tire.pressureKpa != null -> "${fmtVal(tire.pressureBar)} bar (${fmtVal(tire.pressureKpa)} kPa)"
                tire.pressureBar != null -> "${fmtVal(tire.pressureBar)} bar"
                tire.pressureKpa != null -> "${fmtVal(tire.pressureKpa)} kPa"
                else -> "--"
            }
            Text(pText, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
            Text(
                text = tire.temperatureC?.let { "胎温 ${fmtVal(it)}°C" } ?: "胎温 --",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun KvGrid(pairs: List<Pair<String, String>>, emptyFallback: String = "") {
    val nonEmpty = pairs.filter { it.second.isNotBlank() }
    if (nonEmpty.isEmpty()) {
        if (emptyFallback.isNotBlank()) {
            Text(emptyFallback, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    nonEmpty.chunked(2).forEach { row ->
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            row.forEach { (k, v) ->
                Column(modifier = Modifier.weight(1f)) {
                    Text(k, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = v,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = if (v.any { it in '0'..'9' }) FontFamily.Default else FontFamily.Default,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
            if (row.size == 1) {
                Column(modifier = Modifier.weight(1f)) {}
            }
        }
    }
}

@Composable
private fun PlaceholderHintCard(text: String) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(14.dp)
        )
    }
}

private fun formatSocVal(el: JsonElement?): String {
    if (el == null || el is JsonNull) return ""
    val prim = when (el) {
        is JsonObject -> el["soc"] ?: el["targetSoc"] ?: el["dischargeSoc"]
        else -> el
    } as? JsonPrimitive ?: return ""
    val raw = prim.contentOrNull?.trim().orEmpty()
    if (raw.isEmpty()) return ""
    val num = raw.toDoubleOrNull() ?: return raw
    val pct = if (num > 100.0 && num <= 1000.0) num / 10.0 else num
    return if (pct % 1.0 == 0.0) "${pct.toInt()}%" else String.format(Locale.US, "%.1f%%", pct)
}

private fun weekdayName(raw: String): String = when (raw.trim()) {
    "1" -> "周一"
    "2" -> "周二"
    "3" -> "周三"
    "4" -> "周四"
    "5" -> "周五"
    "6" -> "周六"
    "7" -> "周日"
    else -> "周$raw"
}

private fun strVal(el: JsonElement?): String {
    if (el == null || el is JsonNull) return ""
    val p = el as? JsonPrimitive ?: return ""
    return p.contentOrNull?.trim().orEmpty()
}

private fun extractArray(el: JsonElement?, vararg extraKeys: String): List<JsonElement> {
    if (el == null || el is JsonNull) return emptyList()
    if (el is JsonArray) return el.toList()
    val obj = el as? JsonObject ?: return emptyList()
    for (k in listOf(*extraKeys, "list", "records", "rows", "items", "data")) {
        val arr = obj[k] as? JsonArray
        if (arr != null) return arr.toList()
    }
    return emptyList()
}

private fun hasMeaningfulJson(el: JsonElement?): Boolean {
    if (el == null || el is JsonNull) return false
    return when (el) {
        is JsonPrimitive -> el.contentOrNull?.trim()?.isNotEmpty() == true
        is JsonArray -> el.any { hasMeaningfulJson(it) }
        is JsonObject -> {
            if (GricStatusParser.isEmptyFridgeSkeleton(el)) false
            else el.values.any { hasMeaningfulJson(it) }
        }
    }
}

private fun summarizeJsonBrief(el: JsonElement?): String {
    if (el == null || el is JsonNull) return ""
    return when (el) {
        is JsonPrimitive -> el.contentOrNull?.trim().orEmpty()
        is JsonArray -> if (el.isEmpty()) "" else "共 ${el.size} 项"
        is JsonObject -> {
            el.entries
                .filter { it.value !is JsonNull }
                .take(3)
                .joinToString(" · ") { (k, v) -> "$k=${strVal(v).ifBlank { if (v is JsonArray) "${v.size}项" else "..." }}" }
        }
    }
}

private fun summarizeEndpointErrors(epStatuses: Map<String, EndpointCallStatus>, keys: List<String>): String {
    val entries = keys.mapNotNull { epStatuses[it] }
    if (entries.isEmpty() || entries.any { it.ok }) return ""
    val reasons = entries.map { e ->
        val raw = e.error.trim()
        when {
            raw.contains("404", ignoreCase = true) -> "当前车型网关未开放该接口(404)"
            raw.isNotBlank() -> raw.take(60)
            else -> "接口未返回有效数据"
        }
    }.distinct()
    return "暂无数据：${reasons.joinToString("；")}"
}

private fun parseDoorOpen(raw: String?): Boolean? {
    val s = raw?.trim()?.lowercase() ?: return null
    return when (s) {
        "1", "open", "true", "ajar", "vent" -> true
        "0", "2", "closed", "close", "false" -> false
        else -> null
    }
}

private fun parseDoorLock(raw: String?): Boolean? {
    val s = raw?.trim()?.lowercase() ?: return null
    return when (s) {
        "1", "2", "locked", "true" -> true
        "0", "unlocked", "false" -> false
        else -> null
    }
}

private fun fmtBoolText(v: Boolean?, t: String, f: String): String = when (v) {
    true -> t
    false -> f
    null -> ""
}

private fun fmtVal(v: Double): String =
    if (v % 1.0 == 0.0) v.toLong().toString() else String.format(Locale.US, "%.1f", v)
