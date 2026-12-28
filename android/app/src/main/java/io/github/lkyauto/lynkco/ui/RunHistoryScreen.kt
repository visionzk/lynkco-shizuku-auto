package io.github.lkyauto.lynkco.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lkyauto.lynkco.protocol.CloudRunLogItem
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.RunRecord
import java.io.File

@Composable
fun RunHistoryScreen(
    uiState: UiState,
    viewModel: MainViewModel,
    onExportDiagnosticZip: (String) -> Unit
) {
    val colors = MistTheme.colors
    val cfg = uiState.config
    val isCloudLinked = cfg.connectionMode == ConnectionMode.CLOUD_LINKED

    var expandedCloudLogId by remember { mutableStateOf<Long?>(null) }
    var expandedLocalRunId by remember { mutableStateOf<String?>(null) }
    var showLegacyLocalUnderCloud by remember { mutableStateOf(false) }

    LaunchedEffect(isCloudLinked) {
        if (isCloudLinked) {
            viewModel.loadCloudRunLogs(limit = 30)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Editorial Mist Studio Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isCloudLinked) "云端脱敏运行日志" else "本机执行记录与失败现场",
                    color = colors.ink,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.2).sp
                )
                Text(
                    text = if (isCloudLinked) {
                        val hostLabel = cfg.cloudAccountLabel.ifBlank { cfg.cloudServerBaseUrl }.ifBlank { "轻云签服务器" }
                        "来源：$hostLabel · 服务端实时脱敏拉取"
                    } else {
                        "最多自动保留本机最近 14 天 / 20 次运行归档"
                    },
                    color = colors.muted,
                    fontSize = 12.sp
                )
            }

            if (isCloudLinked) {
                HistoryActionPill(
                    text = if (uiState.cloudLogsLoading) "刷新中…" else "刷新日志",
                    primary = false,
                    enabled = !uiState.cloudLogsLoading,
                    onClick = { viewModel.loadCloudRunLogs(limit = 30) }
                )
            } else if (uiState.recentRuns.isNotEmpty()) {
                HistoryActionPill(
                    text = "清空记录",
                    primary = false,
                    onClick = { viewModel.clearRunHistory() }
                )
            }
        }

        if (isCloudLinked && uiState.cloudLogsLoading) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .clip(CircleShape),
                color = colors.ink,
                trackColor = colors.barTrack
            )
        }

        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            if (isCloudLinked) {
                if (uiState.cloudRunLogs.isEmpty() && !uiState.cloudLogsLoading) {
                    item(key = "cloud_empty") {
                        EmptyHistoryNotice(
                            title = "暂无云端运行日志",
                            subtitle = "服务端完成每日自动签到或手动触发「立即执行」后，脱敏步骤日志会实时同步至此。"
                        )
                    }
                } else {
                    items(uiState.cloudRunLogs, key = { "cloud_${it.id}_${it.createdAt}" }) { item ->
                        val expanded = expandedCloudLogId == item.id
                        CloudRunLogCard(
                            item = item,
                            expanded = expanded,
                            onToggleExpand = {
                                expandedCloudLogId = if (expanded) null else item.id
                            }
                        )
                    }
                }

                if (uiState.recentRuns.isNotEmpty()) {
                    item(key = "legacy_local_toggle") {
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.glassSolid)
                                .border(1.dp, colors.line, RoundedCornerShape(14.dp))
                                .clickable(role = Role.Button) {
                                    showLegacyLocalUnderCloud = !showLegacyLocalUnderCloud
                                }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "本机历史单机归档（${uiState.recentRuns.size} 条）",
                                color = colors.muted,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = if (showLegacyLocalUnderCloud) "收起 ▴" else "展开 ▾",
                                color = colors.subtle,
                                fontSize = 11.sp
                            )
                        }
                    }
                    if (showLegacyLocalUnderCloud) {
                        items(uiState.recentRuns, key = { "local_${it.runId}" }) { rec ->
                            val expanded = expandedLocalRunId == rec.runId
                            LocalRunHistoryCard(
                                record = rec,
                                runDir = viewModel.getRunDir(rec.runId),
                                expanded = expanded,
                                onToggleExpand = {
                                    expandedLocalRunId = if (expanded) null else rec.runId
                                },
                                onExportZip = { onExportDiagnosticZip(rec.runId) }
                            )
                        }
                    }
                }
            } else {
                item(key = "local_alarm") {
                    val alarm = uiState.dailyAlarm
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("下次定时 · ${uiState.nextTriggerText}", color = colors.text, fontSize = 12.sp)
                        if (alarm.lastText().isNotBlank()) Text(alarm.lastText(), color = colors.text, fontSize = 12.sp)
                        if (alarm.probeText().isNotBlank()) Text(alarm.probeText(), color = colors.muted, fontSize = 12.sp)
                    }
                }
                if (uiState.recentRuns.isEmpty()) {
                    item(key = "local_empty") {
                        EmptyHistoryNotice(
                            title = "暂无本机执行记录",
                            subtitle = "执行过一次每日签到、文章分享或控屏试跑后，状态机轨迹与脱敏诊断包将归档于此。"
                        )
                    }
                } else {
                    items(uiState.recentRuns, key = { it.runId }) { rec ->
                        val expanded = expandedLocalRunId == rec.runId
                        LocalRunHistoryCard(
                            record = rec,
                            runDir = viewModel.getRunDir(rec.runId),
                            expanded = expanded,
                            onToggleExpand = {
                                expandedLocalRunId = if (expanded) null else rec.runId
                            },
                            onExportZip = { onExportDiagnosticZip(rec.runId) }
                        )
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun CloudRunLogCard(
    item: CloudRunLogItem,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val colors = MistTheme.colors
    val statusUpper = item.status.trim().uppercase().ifEmpty { "DONE" }
    val statusColor = resolveStatusTone(item.status)
    val triggerLabel = when (item.triggerSource.trim().lowercase()) {
        "schedule", "scheduled", "cron" -> "定时调度"
        "manual", "run_now", "user" -> "手动触发"
        "status_check", "probe" -> "状态查验"
        "retry" -> "异常重试"
        else -> item.triggerSource.ifBlank { "云端任务" }
    }
    val displayTime = item.createdAt.take(19).replace('T', ' ').ifBlank { item.bizDate }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(colors.glassSolid)
            .border(1.dp, colors.line, RoundedCornerShape(18.dp))
            .padding(15.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.bgLo)
                        .border(1.dp, colors.line, CircleShape)
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = triggerLabel,
                        color = colors.muted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                Text(
                    text = displayTime,
                    color = colors.ink,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold
                )
            }

            StatusBadgePill(label = statusUpper, tone = statusColor)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "签到 ${if (item.signOk) "✓" else "—"}",
                color = if (item.signOk) colors.charge else colors.muted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "分享 ${if (item.shareOk) "✓" else "—"}",
                color = if (item.shareOk) colors.charge else colors.muted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            if (item.pointAfter.isNotBlank() || item.pointBefore.isNotBlank()) {
                val ptText = when {
                    item.pointBefore.isNotBlank() && item.pointAfter.isNotBlank() && item.pointBefore != item.pointAfter ->
                        "积分 ${item.pointBefore} → ${item.pointAfter}"
                    item.pointAfter.isNotBlank() -> "积分 ${item.pointAfter}"
                    else -> "积分 ${item.pointBefore}"
                }
                Text(
                    text = ptText,
                    color = colors.text,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (item.continueDays.isNotBlank()) {
                Text(
                    text = "连签 ${item.continueDays}d",
                    color = colors.muted,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        if (item.summary.isNotBlank()) {
            Text(
                text = item.summary,
                color = colors.text,
                fontSize = 12.sp,
                lineHeight = 18.sp
            )
        }

        if (item.detailLines.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                HistoryActionPill(
                    text = if (expanded) "收起步骤 ▴" else "查看步骤 (${item.detailLines.size}) ▾",
                    primary = false,
                    onClick = onToggleExpand
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.bgLo)
                        .border(1.dp, colors.line, RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    item.detailLines.forEach { line ->
                        Text(
                            text = line,
                            color = colors.muted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 16.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalRunHistoryCard(
    record: RunRecord,
    runDir: File,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onExportZip: () -> Unit
) {
    val colors = MistTheme.colors
    val modeLabel = if (record.engineMode == ExecutionMode.PROTOCOL_API.name) {
        "协议直连"
    } else {
        "Shizuku 控屏"
    }
    val statusColor = resolveStatusTone(when {
        record.signStatus == "not_signed" -> "failed"
        record.signNeedsCheck || record.partialDaily || record.pointsPending -> "partial"
        else -> record.status
    })

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(colors.glassSolid)
            .border(1.dp, colors.line, RoundedCornerShape(18.dp))
            .padding(15.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.bgLo)
                        .border(1.dp, colors.line, CircleShape)
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = modeLabel,
                        color = colors.muted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                Text(
                    text = record.startedAtIso.take(19).replace('T', ' '),
                    color = colors.ink,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold
                )
            }
            StatusBadgePill(label = record.displayStatus, tone = statusColor)
        }

        if (record.sourceLabel.isNotBlank()) {
            Text(record.sourceLabel, color = colors.muted, fontSize = 12.sp)
        }
        Text(
                text = if (record.engineMode == ExecutionMode.PROTOCOL_API.name) record.stepSummary
                    else "${record.stepSummary}  ·  清障：${record.popupsDismissed}",
            color = colors.text,
            fontSize = 12.sp
        )

            if (record.pointReview.isNotBlank() || record.coPoints.isNotBlank() || record.energy.isNotBlank()) {
                val points = record.pointReview.ifBlank { "Co 积分 ${record.coPoints.ifBlank { "-" }}" }
                Text(
                    text = "$points  ·  能量体 ${record.energy.ifBlank { "-" }}",
                    color = colors.muted,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (record.rewardSummary.isNotBlank()) {
                Text(record.rewardSummary, color = colors.text, fontSize = 12.sp)
            }

            if (record.displayReason.isNotBlank()) {
                Text(
                    text = record.displayReason,
                    color = if (record.status == "success") colors.muted else if (record.partialDaily || record.signNeedsCheck || record.isShareOnly) colors.amber else colors.tail,
                fontSize = 12.sp,
                lineHeight = 17.sp
            )
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HistoryActionPill(
                text = if (expanded) "收起详情" else "查看轨迹与日志",
                primary = false,
                onClick = onToggleExpand
            )
            HistoryActionPill(
                text = "导出脱敏诊断包 (ZIP)",
                primary = true,
                onClick = onExportZip
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (record.stateHistory.isNotEmpty()) {
                    Text(
                        text = "状态轨迹：${record.stateHistory.joinToString(" → ")}",
                        color = colors.muted,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 16.sp
                    )
                }
                if (record.logLines.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.bgLo)
                            .border(1.dp, colors.line, RoundedCornerShape(12.dp))
                            .padding(10.dp)
                    ) {
                        Text(
                            text = record.logLines.takeLast(15).joinToString("\n"),
                            color = colors.muted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 16.sp
                        )
                    }
                }
                record.screenshotFiles.take(2).forEach { fileName ->
                    val imgFile = File(runDir, fileName)
                    val thumb = remember(imgFile.absolutePath) {
                        if (imgFile.exists()) {
                            val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                            runCatching { BitmapFactory.decodeFile(imgFile.absolutePath, opts) }.getOrNull()
                        } else {
                            null
                        }
                    }
                    if (thumb != null) {
                        Text(
                            text = "现场截屏：$fileName",
                            color = colors.muted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Image(
                            bitmap = thumb.asImageBitmap(),
                            contentDescription = fileName,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .border(1.dp, colors.line, RoundedCornerShape(12.dp))
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyHistoryNotice(
    title: String,
    subtitle: String
) {
    val colors = MistTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(colors.glassSolid)
            .border(1.dp, colors.line, RoundedCornerShape(20.dp))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = title,
            color = colors.ink,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = subtitle,
            color = colors.muted,
            fontSize = 12.sp,
            lineHeight = 18.sp
        )
    }
}

@Composable
private fun resolveStatusTone(rawStatus: String): Color {
    val colors = MistTheme.colors
    return when (rawStatus.trim().lowercase()) {
        "success", "ok", "done", "claimed" -> colors.charge
        "skipped", "no_new", "paused", "paused_by_user" -> colors.muted
        "partial", "cooldown", "retrying" -> colors.amber
        else -> colors.tail
    }
}

@Composable
private fun StatusBadgePill(
    label: String,
    tone: Color
) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(tone.copy(alpha = 0.14f))
            .border(1.dp, tone.copy(alpha = 0.36f), CircleShape)
            .padding(horizontal = 9.dp, vertical = 3.dp)
    ) {
        Text(
            text = label,
            color = tone,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun HistoryActionPill(
    text: String,
    primary: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val colors = MistTheme.colors
    val bg = when {
        !enabled -> colors.line
        primary -> colors.ink
        else -> colors.bgHi
    }
    val fg = when {
        !enabled -> colors.subtle
        primary -> colors.bgHi
        else -> colors.ink
    }
    Box(
        modifier = Modifier
            .height(34.dp)
            .clip(CircleShape)
            .background(bg)
            .then(
                if (!primary && enabled) {
                    Modifier.border(1.dp, colors.lineStrong, CircleShape)
                } else {
                    Modifier
                }
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
    }
}
