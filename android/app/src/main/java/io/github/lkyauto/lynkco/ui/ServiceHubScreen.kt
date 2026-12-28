package io.github.lkyauto.lynkco.ui

import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import io.github.lkyauto.lynkco.protocol.ProtocolWorkflowEngine
import io.github.lkyauto.lynkco.protocol.VehicleUiState
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.LynkCoClock
import io.github.lkyauto.lynkco.state.ShareMode
import io.github.lkyauto.lynkco.state.UnlockMode
import io.github.lkyauto.lynkco.state.resolveEffectiveFeatures
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Stage 2 Minimalist Mist Studio `ServiceHubScreen`:
 * - Serves both as the `服务` Dock tab and as the calm, self-contained single-page view
 *   when `effectiveFeatures.gric == false` (Dock capsule hidden, leaving only the right orb).
 * - Displays Co points, consecutive check-in streak, 1-tap check-in & free after-sale coupon scan,
 *   and hairline owner profile rows without heavy bordered cards.
 */
@Composable
fun ServiceHubScreen(
    uiState: UiState,
    vehicleState: VehicleUiState,
    viewModel: MainViewModel,
    onOpenNotices: () -> Unit,
    onNavigateCalibration: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    val cfg = uiState.config
    val features = remember(cfg) { resolveEffectiveFeatures(cfg) }
    val caps = remember(cfg, features) { resolveModeUiCapabilities(cfg, features) }
    val snapshot = vehicleState.snapshot
    val profile = snapshot?.profile
    val isCloudLinked = cfg.connectionMode == ConnectionMode.CLOUD_LINKED
    val direct = !isCloudLinked && cfg.executionMode == ExecutionMode.PROTOCOL_API
    val today = LynkCoClock.today().toString()
    val day = uiState.todayDone.takeIf { it.date == today }
    val protoSnap = uiState.protocolStatusSnapshot?.takeIf {
        if (isCloudLinked) it.tokenSource == "cloud_linked" && it.checkedDate == today
        else it.tokenSource != "cloud_linked" && (it.checkedDate.isBlank() || it.checkedDate == today)
    }
    val directCheck = protoSnap?.takeIf { direct && it.checkedDate == today }
    val lastDaily = if (direct) uiState.recentRuns.firstOrNull {
        it.runId.startsWith("proto_${today}_") && it.status != "skipped"
    } else null
    val hasDaily = direct && day?.runId?.startsWith("proto_${today}_") == true
    val reviewOnly = direct && (day?.needsReview == true || day?.done == true || directCheck?.daySignStatus == 1 ||
        lastDaily?.pointsPending == true)
    val showShareCheck = direct && day?.shareVerificationPending == true && directCheck?.dailyShareCompleted != true
    val showShareApp = direct && directCheck?.dailyShareCompleted != true &&
        (day?.shareNeedsCheck == true || directCheck?.dailyShareCompleted == false)
    val confirmed = if (isCloudLinked) protoSnap?.daySignStatus == 1
    else directCheck?.let { it.daySignStatus == 1 } ?: (day?.signCompleted == true || day?.done == true)

    // A fresh direct check takes precedence over a profile snapshot or a previous cloud session.
    val coPointsDisplay = if (directCheck == null && lastDaily?.pointReview?.isNotBlank() == true &&
        lastDaily.coPoints.isBlank()
    ) "--" else firstNonBlank(
        uiState.cloudCoPoints.takeIf { isCloudLinked },
        protoSnap?.coPoints,
        uiState.protocolState.lastPointAfter.takeIf { hasDaily },
        uiState.sessionProbe?.coPoints,
        profile?.counts?.pointBalance,
        uiState.lastRunResult?.coPoints
    ).let { raw -> raw.toIntOrNull()?.let { formatGroupedInt(it) } ?: raw.ifBlank { "--" } }
    val rawDays = firstNonBlank(
        uiState.cloudContinueDays.takeIf { isCloudLinked },
        protoSnap?.continueDays?.toString(),
        uiState.protocolState.lastContinueDays?.toString().takeIf { hasDaily }
    )
    val streakDisplay = when {
        rawDays.isNotBlank() -> if (rawDays.endsWith("天")) rawDays else "$rawDays 天"
        confirmed || protoSnap?.alreadySigned == true -> "今日已签"
        directCheck?.daySignStatus == 0 -> "今日未签"
        day?.signNeedsCheck == true || directCheck != null -> "待核对"
        else -> "待签到"
    }
    val growthDisplay = firstNonBlank(
        uiState.cloudGrowthValue.takeIf { isCloudLinked },
        protoSnap?.growthValue,
        uiState.protocolState.lastGrowthAfter.takeIf { hasDaily },
        profile?.counts?.growth?.toString(),
        profile?.memberGrowth,
        uiState.lastRunResult?.energy
    ).let { raw -> raw.toIntOrNull()?.let { formatGroupedInt(it) } ?: raw.ifBlank { "--" } }

    val memberLevelDisplay = remember(
        uiState.cloudMemberLevel,
        protoSnap?.growthLevel,
        profile?.memberLevel,
        profile?.memberLevelExpireAt
    ) {
        val level = firstNonBlank(
            uiState.cloudMemberLevel,
            profile?.memberLevel,
            protoSnap?.growthLevel
        )
        val expRaw = profile?.memberLevelExpireAt?.trim().orEmpty()
        val expDate = if (expRaw.length in setOf(10, 13) && expRaw.all { it.isDigit() }) {
            expRaw.toLongOrNull()?.let { num ->
                val sec = if (num > 10_000_000_000L) num / 1000L else num
                if (sec > 0L) {
                    DateTimeFormatter.ISO_LOCAL_DATE
                        .withZone(LynkCoClock.CHINA_ZONE)
                        .format(Instant.ofEpochSecond(sec))
                } else {
                    ""
                }
            }.orEmpty()
        } else {
            expRaw.take(10)
        }
        listOfNotNull(
            level.takeIf { it.isNotBlank() },
            expDate.takeIf { it.isNotBlank() }?.let { "至 $it" }
        ).joinToString(" · ").ifBlank { "--" }
    }

    val birthdayDisplay = remember(snapshot?.extendedDirect) {
        val el = snapshot?.extendedDirect?.get("birthday_reminder")
        when (el) {
            is JsonObject -> {
                val msg = (el["message"] ?: el["tip"] ?: el["title"])?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty().trim()
                if (msg.isNotBlank()) msg else if ((el["isBirthday"] as? JsonPrimitive)?.booleanOrNull == true) "今日生日权益" else "无"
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
            else -> "无"
        }
    }

    val busy = uiState.isRunning || uiState.protocolBusy || uiState.couponBusy || uiState.cloudBusy

    val context = LocalContext.current
    var showLogin by remember(isCloudLinked) { mutableStateOf(false) }
    if (showLogin && !isCloudLinked) {
        GeetestLoginDialog(
            onDismiss = { showLogin = false },
            onRequestGeetestConfig = viewModel::prepareGeetestForLogin,
            onGeetestPassedAndSendSms = viewModel::validateGeetestAndSendSms,
            onSubmitSmsLogin = viewModel::completeSmsLogin
        )
    }
    val hasLogin = uiState.protocolHasCredentials && !uiState.protocolState.loggedOut &&
        !uiState.protocolState.authInvalid
    RefreshPane(
        refreshing = uiState.protocolBusy || uiState.cloudBusy,
        onRefresh = {
            if (!busy && caps.showServiceStatusProbe && (isCloudLinked || hasLogin)) {
                viewModel.queryProtocolStatusOnly()
            } else if (!busy) {
                viewModel.refreshAll()
            }
        },
        modifier = modifier.statusBarsPadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(top = 12.dp, bottom = 108.dp)
        ) {
            // 1. Frameless Header (doubles as single-page brand header when GRIC is off!)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (!features.gric) "轻云签" else "服务与权益",
                        color = colors.ink,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.3).sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    val sub = when {
                        isCloudLinked -> listOfNotNull(
                            "云端零顶号托管",
                            cfg.cloudAccountLabel.takeIf { it.isNotBlank() }
                        ).joinToString(" · ")
                        cfg.executionMode == ExecutionMode.PROTOCOL_API ->
                            "单机协议直连 · 下次定时 ${uiState.nextTriggerText}"
                        else ->
                            "Shizuku 控屏模式 · ${uiState.nextTriggerText}"
                    }
                    Text(
                        text = sub,
                        color = colors.muted,
                        fontSize = 12.sp
                    )
                }

                WhisperPillButton(
                    text = when {
                        isCloudLinked -> "云端登录"
                        hasLogin -> "重新登录"
                        else -> "登录领克"
                    },
                    enabled = !busy,
                    onClick = {
                        if (!isCloudLinked) {
                            showLogin = true
                        } else {
                            val server = Uri.parse(cfg.cloudServerBaseUrl)
                            if (server.scheme in setOf("https", "http") && !server.host.isNullOrBlank() &&
                                server.userInfo == null && server.query == null && server.fragment == null
                            ) {
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, server)) }
                                    .onFailure { viewModel.setBanner("请用浏览器打开已绑定的服务端，在账号页登录领克") }
                            } else {
                                viewModel.setBanner("请在已绑定的服务端登录领克账号")
                            }
                        }
                    }
                )
                if (caps.showServiceStatusProbe) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(
                                enabled = !busy,
                                role = Role.Button,
                                onClick = { viewModel.queryProtocolStatusOnly() }
                            )
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (busy) "处理中…" else "查验",
                            color = colors.muted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            if (busy) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    color = colors.ink
                )
            }

            // 2. Hero Monospace Co Points & Consecutive Streak
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 24.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Column {
                    Text(text = "Co 客积分", color = colors.muted, fontSize = 12.sp)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = coPointsDisplay,
                        color = colors.ink,
                        fontSize = 36.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 36.sp
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(text = "连续签到", color = colors.muted, fontSize = 12.sp)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = streakDisplay,
                        color = colors.ink,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            HorizontalDivider(thickness = 1.dp, color = colors.line)

            if (isCloudLinked && protoSnap != null && day != null) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("${protoSnap.signText} · ${day.cloudShareText()}", color = colors.ink,
                        fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    if (day.shareNeedsCheck || day.shareStatus == "failed") {
                        Text(ProtocolWorkflowEngine.SHARE_RULE, color = colors.text, fontSize = 12.sp, lineHeight = 18.sp)
                    }
                }
            }
            if (direct && (reviewOnly || directCheck != null || lastDaily?.pointReview?.isNotBlank() == true)) {
                val signText = directCheck?.signText ?: when {
                    confirmed -> "今日已签到"
                    day?.signStatus == "not_signed" -> "上次回读未签到"
                    day?.signStatus == "not_attempted" -> "今日未执行签到"
                    day?.signStatus == "failed" -> "签到失败"
                    else -> "签到待核对"
                }
                val shareText = when {
                    directCheck?.dailyShareCompleted == true -> "今日分享已完成"
                    showShareCheck -> "分享待验证"
                    day?.shareStatus == "response_invalid" -> "未能获取分享码，未上报"
                    day?.shareStatus == "unconfirmed" -> "分享回执不明，待核对"
                    day?.shareStatus == "reported" && directCheck?.dailyShareCompleted == false -> "已上报，任务未完成"
                    directCheck?.dailyShareCompleted == false || day?.shareStatus == "not_shared" -> "今日分享未完成"
                    day?.shareStatus == "reported" -> "分享已上报，进度待核对"
                    day?.shareStatus == "shared" -> "今日分享已完成"
                    day?.shareStatus == "failed" -> "分享未完成"
                    !cfg.protocolDoShare -> "已关闭分享"
                    else -> "分享待核对"
                }
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("$signText · $shareText", color = colors.ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    if (directCheck != null) {
                        Text(
                            "本次核对  Co 积分 ${directCheck.coPoints} · 能量体 ${directCheck.growthValue}",
                            color = colors.text, fontSize = 12.sp
                        )
                    }
                    if (!lastDaily?.pointReview.isNullOrBlank()) {
                        Text("执行时  ${lastDaily?.pointReview}", color = colors.muted, fontSize = 12.sp)
                    }
                    if (!lastDaily?.rewardSummary.isNullOrBlank()) {
                        Text(lastDaily?.rewardSummary.orEmpty(), color = colors.muted, fontSize = 12.sp)
                    }
                    if (showShareApp) {
                        Text(ProtocolWorkflowEngine.SHARE_RULE, color = colors.text, fontSize = 12.sp, lineHeight = 18.sp)
                        Text(
                            if (showShareCheck) "请在领克 App 按提示验证并完成分享，再回来核对。重新登录可能让直连账号下线。"
                            else "请在领克 App 的日常任务中查看。重新登录可能让直连账号下线。",
                            color = colors.muted, fontSize = 12.sp, lineHeight = 18.sp
                        )
                    }
                    if (reviewOnly) {
                        Text(
                            if (directCheck?.daySignStatus == 0) "仅补签到会先复查当天状态，不会重试分享。"
                            else "核对只查询领克记录，不会提交签到或分享。",
                            color = colors.muted, fontSize = 12.sp
                        )
                    }
                    val canSignOnly = reviewOnly && directCheck?.daySignStatus == 0 && hasLogin
                    if (canSignOnly || showShareApp) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (canSignOnly) {
                                WhisperPillButton(
                                    text = "仅补签到", enabled = !busy, active = true,
                                    onClick = { viewModel.signOnlyAfterCheck() }
                                )
                            }
                            if (showShareApp) {
                                WhisperPillButton(
                                    text = "打开领克 App", enabled = !busy,
                                    onClick = {
                                        val intent = context.packageManager.getLaunchIntentForPackage("com.lynkco.customer")
                                        if (intent == null) viewModel.setBanner("未找到领克 App，请在已安装的设备上核对")
                                        else runCatching { context.startActivity(intent) }
                                            .onFailure { viewModel.setBanner("请手动打开领克 App 完成验证") }
                                    }
                                )
                            }
                        }
                    }
                }
            }

            if (direct && hasLogin) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (lastDaily != null && directCheck == null &&
                        (lastDaily.isShareOnly || lastDaily.shareStatus in setOf("not_shared", "response_invalid", "failed"))) {
                        val detail = lastDaily.shareDetail.ifBlank { lastDaily.error }
                        val action = if (lastDaily.isShareOnly) "分享测试" else "分享记录"
                        Text(
                            "$action · ${lastDaily.startedAtIso.substringAfter('T').take(5)}  $detail",
                            color = colors.text, fontSize = 12.sp, lineHeight = 18.sp
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ShareTestButton(uiState, viewModel)
                        if (!reviewOnly) {
                            WhisperPillButton(
                                text = "核对今日任务", enabled = !busy, onClick = { viewModel.verifyTodayTasks() }
                            )
                        }
                    }
                }
            }

            if (!isCloudLinked && uiState.dailyAlarm.lastText().isNotBlank()) {
                Text(uiState.dailyAlarm.lastText(), color = colors.muted, fontSize = 12.sp,
                    lineHeight = 18.sp, modifier = Modifier.padding(top = 8.dp))
            }

            // 3. Primary Dual Capsule Action Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .clip(CircleShape)
                        .background(if (busy) colors.ink.copy(alpha = 0.5f) else colors.ink)
                        .clickable(
                            enabled = !busy,
                            role = Role.Button,
                            onClick = {
                                if (reviewOnly) viewModel.verifyTodayTasks()
                                else viewModel.runWorkflowNow(forceRun = true)
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (uiState.isRunning) {
                            uiState.liveStage.ifBlank { "执行中…" }
                        } else {
                            when {
                                reviewOnly -> "核对今日任务"
                                direct -> if (cfg.protocolDoShare) "执行签到和分享" else "立即签到"
                                else -> "立即签到复查"
                            }
                        },
                        color = colors.bgHi,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                if (caps.showServiceCoupons) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                            .clip(CircleShape)
                            .background(colors.glassSolid)
                            .border(1.dp, colors.line, CircleShape)
                            .clickable(
                                enabled = !busy,
                                role = Role.Button,
                                onClick = { viewModel.claimAftersaleCoupons() }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (uiState.couponBusy) "巡检中…" else "巡检免费售后券",
                            color = colors.ink,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
            HorizontalDivider(thickness = 1.dp, color = colors.line)

            VehicleNoticesRow(uiState, viewModel, onOpenNotices)
            HorizontalDivider(thickness = 1.dp, color = colors.line)

            // 4. Free After-sale Coupons Summary Row(s) — hidden in Shizuku mode
            if (caps.showServiceCoupons) {
                val scan = uiState.lastCouponScan
                val couponSummaryText = remember(scan, uiState.protocolState.aftersaleCouponState, isCloudLinked, cfg.aftersaleCouponAutoEnabled) {
                    when {
                        scan != null && scan.ok -> {
                            if (scan.claimed.isNotEmpty()) {
                                "新领 ${scan.claimed.size} 张 · 在架 ${scan.counts.total} 张"
                            } else {
                                "在架 ${scan.counts.total} 张 · 可领免费 ${scan.counts.claimableFree} 张"
                            }
                        }
                        uiState.protocolState.aftersaleCouponState.totalClaimedCount > 0 ->
                            "累计已领 ${uiState.protocolState.aftersaleCouponState.totalClaimedCount} 张免费券"
                        isCloudLinked -> "由云端自动巡检免费售后券"
                        cfg.aftersaleCouponAutoEnabled -> "每 ${cfg.aftersaleCouponIntervalHours}h 自动巡检"
                        else -> "轻触上方按钮随时扫描免费券"
                    }
                }
                HairlineSummaryRow(
                    label = "售后免费券巡检",
                    value = couponSummaryText,
                    isMonospace = true,
                    onClick = if (!busy) {
                        { viewModel.checkAftersaleCoupons() }
                    } else {
                        null
                    }
                )
                HorizontalDivider(thickness = 1.dp, color = colors.line)

                if (scan != null && scan.claimed.isNotEmpty()) {
                    scan.claimed.take(5).forEach { claimed ->
                        HairlineSummaryRow(
                            label = claimed.name.ifBlank { "售后服务免费券" },
                            value = claimed.value.ifBlank { "已免费入账" },
                            isMonospace = true
                        )
                        HorizontalDivider(thickness = 1.dp, color = colors.line)
                    }
                }
            }

            // 5. Owner & Membership Profile Hairline Rows — Protocol / Cloud modes only
            if (caps.showServiceProtocolProfileRows) {
                val ownerName = firstNonBlank(
                    profile?.displayName,
                    cfg.cloudAccountLabel
                )
                if (ownerName.isNotBlank()) {
                    val ownerTag = when (profile?.isCarOwner) {
                        true -> "$ownerName · 认证车主"
                        else -> ownerName
                    }
                    HairlineSummaryRow(label = "车主档案", value = ownerTag)
                    HorizontalDivider(thickness = 1.dp, color = colors.line)
                }

                HairlineSummaryRow(label = "会员等级", value = memberLevelDisplay)
                HorizontalDivider(thickness = 1.dp, color = colors.line)

                HairlineSummaryRow(label = "成长值 / 能量体", value = growthDisplay, isMonospace = true)
                HorizontalDivider(thickness = 1.dp, color = colors.line)

                profile?.counts?.couponCount?.let { totalCoupons ->
                    HairlineSummaryRow(label = "账户卡券总数", value = "$totalCoupons 张", isMonospace = true)
                    HorizontalDivider(thickness = 1.dp, color = colors.line)
                }

                profile?.expiringEnergy?.point?.takeIf { it > 0 }?.let { expPt ->
                    val expDt = profile.expiringEnergy.expiredDate?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                    HairlineSummaryRow(label = "即将到期积分", value = "$expPt 分$expDt", isMonospace = true)
                    HorizontalDivider(thickness = 1.dp, color = colors.line)
                }

                HairlineSummaryRow(label = "生日权益", value = birthdayDisplay)
                HorizontalDivider(thickness = 1.dp, color = colors.line)
            }

            // 6. Shizuku-native runtime summary rows — Shizuku mode only
            if (caps.showServiceShizukuStatusRow) {
                val shizukuStatusText = when {
                    uiState.shizukuInstalled && uiState.shizukuRunning && uiState.shizukuGranted -> "已就绪"
                    uiState.shizukuRunning -> "待授权"
                    uiState.shizukuInstalled -> "未启动"
                    else -> "未安装"
                }
                HairlineSummaryRow(label = "Shizuku 服务状态", value = shizukuStatusText)
                HorizontalDivider(thickness = 1.dp, color = colors.line)

                val todayStatusText = when {
                    directCheck?.daySignStatus == 0 -> "今日未签到"
                    direct && day?.signNeedsCheck == true -> "签到待核对"
                    showShareCheck -> "分享待验证"
                    direct && day?.shareNeedsCheck == true -> "分享待核对"
                    day?.done == true -> "已完成（$today）"
                    else -> "待执行 · ${uiState.nextTriggerText}"
                }
                HairlineSummaryRow(label = "今日任务状态", value = todayStatusText, isMonospace = true)
                HorizontalDivider(thickness = 1.dp, color = colors.line)

                val unlockLabel = when (cfg.unlockMode) {
                    UnlockMode.ABORT -> "锁屏跳过（安全默认）"
                    UnlockMode.SWIPE -> "无密码上滑解锁"
                    UnlockMode.PIN -> "PIN 单次硬限解锁"
                }
                HairlineSummaryRow(label = "锁屏解锁策略", value = unlockLabel)
                HorizontalDivider(thickness = 1.dp, color = colors.line)

                val shareLabel = when (cfg.shareMode) {
                    ShareMode.SMART_OCR_FIRST -> "智能 OCR + 标定兜底"
                    ShareMode.OCR_ONLY -> "纯离线 OCR"
                    ShareMode.CALIBRATED_ONLY -> "纯 4 点标定"
                    ShareMode.SIGN_ONLY -> "仅签到（不分享）"
                }
                HairlineSummaryRow(label = "微信分享策略", value = shareLabel)
                HorizontalDivider(thickness = 1.dp, color = colors.line)
            }

            // Keep Shizuku WeChat 4-point calibration reachable in standalone Shizuku mode
            if (caps.showServiceWeChatCalibration) {
                HairlineSummaryRow(
                    label = "微信分享 4 点标定",
                    value = if (uiState.calibrationProfile != null) "已标定 ›" else "去标定 ›",
                    onClick = onNavigateCalibration
                )
                HorizontalDivider(thickness = 1.dp, color = colors.line)
            }
        }
    }
}

private fun firstNonBlank(vararg values: String?): String {
    for (v in values) {
        val t = v?.trim()
        if (!t.isNullOrEmpty()) return t
    }
    return ""
}

/** A single foreground confirmation shared by the service page and the onboarding test panel. */
@Composable
internal fun ShareTestButton(uiState: UiState, viewModel: MainViewModel, modifier: Modifier = Modifier) {
    if (uiState.config.connectionMode != ConnectionMode.STANDALONE_LOCAL ||
        uiState.config.executionMode != ExecutionMode.PROTOCOL_API) return
    val today = LynkCoClock.today().toString()
    val day = uiState.todayDone.takeIf { it.date == today }
    val checked = uiState.protocolStatusSnapshot?.takeIf { it.checkedDate == today && it.tokenSource != "cloud_linked" }
    val complete = checked?.dailyShareCompleted ?: (day?.shareStatus == "shared")
    val showShareCheck = day?.shareVerificationPending == true && !complete
    val busy = uiState.isRunning || uiState.protocolBusy || uiState.couponBusy || uiState.cloudBusy
    val hasLogin = uiState.protocolHasCredentials && !uiState.protocolState.loggedOut && !uiState.protocolState.authInvalid
    if (!complete && day?.shareReportPending == true) {
        WhisperPillButton(
            text = "仅核对分享", enabled = !busy && hasLogin, modifier = modifier,
            onClick = { viewModel.verifyTodayTasks() }
        )
        return
    }
    var shareDay by remember(today, uiState.protocolState.updatedAtIso) { mutableStateOf<String?>(null) }
    shareDay?.let { confirmedDate ->
        AlertDialog(
            onDismissRequest = { shareDay = null },
            title = { Text("仅测试分享") },
            text = {
                Text(buildString {
                    append("先核对「分享热爱」。未完成时会尝试一次真实的分享请求，不提交签到，不改变自动定时设置。")
                    if (showShareCheck) append("\n\n上次领克要求验证。请先在领克 App 处理验证。再次要求验证时立即停止。")
                    append("\n\n已完成或已有待核对的上报时只查进度。积分还需要当天实际浏览。")
                })
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        shareDay = null
                        viewModel.tryShareOnly(confirmedDate)
                    }
                ) { Text(if (showShareCheck) "已处理验证，试一次" else "确认试一次") }
            },
            dismissButton = { TextButton(onClick = { shareDay = null }) { Text("取消") } }
        )
    }
    WhisperPillButton(
        text = if (complete) "今日分享已完成" else "仅测试分享",
        enabled = !busy && hasLogin && !complete,
        modifier = modifier,
        onClick = { shareDay = today }
    )
}
