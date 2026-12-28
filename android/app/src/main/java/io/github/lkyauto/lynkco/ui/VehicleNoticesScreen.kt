package io.github.lkyauto.lynkco.ui

import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.delay
import io.github.lkyauto.lynkco.notify.MAX_HISTORY
import io.github.lkyauto.lynkco.notify.NOTICE_INTERVAL_SEC
import io.github.lkyauto.lynkco.notify.VehicleNoticeNotifier
import io.github.lkyauto.lynkco.notify.noticeSetupError
import io.github.lkyauto.lynkco.protocol.VehicleNotice
import io.github.lkyauto.lynkco.protocol.VehicleNoticeKind
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.LynkCoClock
import java.time.Instant
import java.time.format.DateTimeFormatter

private val eventTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(LynkCoClock.CHINA_ZONE)

internal fun UiState.noticeRequirement(): String = config.noticeSetupError().ifBlank {
    if (config.connectionMode == ConnectionMode.CLOUD_LINKED) {
        return@ifBlank when {
            cloudSessionRevokedMessage.isNotBlank() -> "请重新验证云端账号。"
            cloudVaultLockedMessage.isNotBlank() -> "请先解锁云端隐私库。"
            else -> ""
        }
    }
    if (!protocolHasCredentials || protocolState.loggedOut || protocolState.authInvalid)
        "请先在设置中登录领克账号。" else ""
}

@Composable
internal fun VehicleNoticesRow(ui: UiState, viewModel: MainViewModel, onOpen: () -> Unit) {
    val state by viewModel.noticeState.collectAsStateWithLifecycle()
    val unread = state.history.unread
    val summary = when {
        ui.noticeRequirement().isNotBlank() -> "原车提醒和报警 · 待配置"
        unread > 0 -> "原车提醒和报警 · $unread 条未读"
        state.error.isNotBlank() -> "同步异常"
        state.running -> "原车推送已开启"
        ui.config.vehicleNoticePushSince > 0 -> "快速检查已暂停"
        else -> "原车提醒和报警"
    }
    HairlineSummaryRow(label = "通知", value = "$summary  ›", onClick = onOpen)
}

@Composable
internal fun VehicleNoticesScreen(
    ui: UiState,
    viewModel: MainViewModel,
    onRequestNotificationPermission: () -> Unit
) {
    val colors = MistTheme.colors
    val context = LocalContext.current
    val state by viewModel.noticeState.collectAsStateWithLifecycle()
    val manager = remember(context) { context.getSystemService(NotificationManager::class.java) }
    val setup = ui.noticeRequirement()
    val enabled = ui.config.vehicleNoticePushSince > 0
    var selected by rememberSaveable { mutableStateOf<VehicleNoticeKind?>(null) }
    var blocked by remember { mutableStateOf("") }
    val refresh = { if (setup.isEmpty()) viewModel.refreshNotices() }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        VehicleNoticeNotifier.ensureChannels(manager)
        blocked = when {
            !manager.areNotificationsEnabled() -> "请允许轻云签发送系统通知。"
            manager.getNotificationChannel(VehicleNoticeNotifier.ALARMS)?.importance == NotificationManager.IMPORTANCE_NONE ->
                "系统已关闭原车报警通知。"
            manager.getNotificationChannel(VehicleNoticeNotifier.REMINDERS)?.importance == NotificationManager.IMPORTANCE_NONE ->
                "系统已关闭原车提醒通知。"
            else -> ""
        }
    }
    LaunchedEffect(setup, ui.config.connectionMode, ui.config.cloudVaultToken, ui.config.cloudDeviceToken) {
        if (setup.isBlank() && (!state.running || state.lastSuccess == 0L)) refresh()
    }

    val history = state.history
    val rows = remember(history, selected) { history.items.filter { selected == null || it.kind == selected } }
    val listState = rememberLazyListState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(selected) { listState.scrollToItem(0) }
    // Read only the rows actually shown in the foreground. A newly arrived row
    // must not be acknowledged by an older, still pending scroll event.
    LaunchedEffect(history, selected, setup, lifecycle) {
        if (setup.isNotBlank() || history.unread == 0) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String } }
                .distinctUntilChanged().collectLatest { keys ->
                    delay(350)
                    val seen = rows.filter { it.read != true && it.notificationTag in keys }
                    if (seen.isNotEmpty()) viewModel.markNoticesRead(ui.config, history.copy(items = seen))
                }
        }
    }
    RefreshPane(refreshing = state.loading, onRefresh = refresh) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 16.dp)) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("原车消息推送", color = colors.ink, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                        val status = when {
                            !enabled -> "开启后约每 $NOTICE_INTERVAL_SEC 秒检查一次"
                            state.running -> "后台检查中 · 约每 $NOTICE_INTERVAL_SEC 秒一次"
                            else -> "快速检查已暂停"
                        }
                        Text(status, color = colors.muted, fontSize = 12.sp)
                    }
                    Switch(
                        checked = enabled,
                        enabled = enabled || (setup.isEmpty() && manager.areNotificationsEnabled()),
                        onCheckedChange = viewModel::setVehicleNoticePush
                    )
                }
                Text(
                    "使用当前账号查询默认车辆。首次同步仅加载历史，之后发现新消息就推送。后台检查会显示常驻通知。系统暂停快速检查后，每 15 分钟尝试补查，休眠或限流时可能延迟。",
                    color = colors.muted, fontSize = 12.sp, lineHeight = 19.sp,
                    modifier = Modifier.padding(top = 8.dp, bottom = 12.dp)
                )
                if (blocked.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(blocked, color = colors.tail, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        if (!ui.hasNotificationPermission && Build.VERSION.SDK_INT >= 33) {
                            TextButton(onClick = onRequestNotificationPermission) { Text("允许通知") }
                        }
                        TextButton(onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                            }.onFailure { viewModel.setBanner("请在系统设置中打开通知权限") }
                        }) { Text("系统设置") }
                    }
                }
                HorizontalDivider(color = colors.line)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val last = state.lastSuccess.takeIf { it > 0 }?.let { eventTime.format(Instant.ofEpochMilli(it)) }
                    Text(
                        when {
                            setup.isNotBlank() -> setup
                            last != null -> "上次同步  $last"
                            state.loading -> "正在读取原车通知…"
                            else -> "尚未同步"
                        },
                        color = colors.muted, fontSize = 12.sp, modifier = Modifier.weight(1f)
                    )
                    if (setup.isEmpty()) {
                        if (enabled && !state.running && manager.areNotificationsEnabled()) {
                            TextButton(onClick = { viewModel.syncVehicleNoticeService(ui.config) }) { Text("恢复快查") }
                        }
                        TextButton(onClick = refresh, enabled = !state.loading) { Text("刷新") }
                    }
                }
                if (setup.isEmpty()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("历史通知", color = colors.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f).padding(vertical = 10.dp))
                        if (history.unread > 0) {
                            TextButton(onClick = { viewModel.markNoticesRead(ui.config, history) }) {
                                Text("全部已读（${history.unread}）")
                            }
                        }
                    }
                    if (state.historyError.isNotBlank()) {
                        Text(state.historyError, color = colors.tail, fontSize = 12.sp)
                    }
                    val warning = state.error.ifBlank { state.feed.message }
                    if (warning.isNotBlank()) {
                        Text(warning, color = colors.tail, fontSize = 12.sp, modifier = Modifier.padding(bottom = 12.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        listOf(null, VehicleNoticeKind.REMINDER, VehicleNoticeKind.ALARM).forEach { kind ->
                            val active = selected == kind
                            val count = history.items.count { kind == null || it.kind == kind }
                            val label = when (kind) {
                                null -> "全部"
                                VehicleNoticeKind.REMINDER -> "提醒"
                                VehicleNoticeKind.ALARM -> "报警"
                            }
                            Column(Modifier.selectable(active, role = Role.Tab, onClick = { selected = kind })) {
                                Text(
                                    "$label  $count", fontSize = 14.sp, fontWeight = FontWeight.Medium,
                                    color = if (active) colors.ink else colors.muted,
                                    modifier = Modifier.padding(vertical = 12.dp)
                                )
                                if (active) Box(Modifier.width(28.dp).height(2.dp).background(colors.ink))
                            }
                        }
                    }
                    HorizontalDivider(color = colors.line)
                    if (rows.isEmpty() && !state.loading && state.error.isEmpty() && state.feed.available) {
                        Text(
                            if (state.feed.message.isBlank()) "当前列表暂无相关通知" else "可用来源中暂无相关通知",
                            color = colors.muted, fontSize = 14.sp, modifier = Modifier.padding(vertical = 32.dp)
                        )
                    }
                }
            }
            if (setup.isEmpty()) {
                items(rows, key = { it.notificationTag }) { notice -> NoticeRow(notice) }
                if (rows.isNotEmpty()) item {
                    Text("本机加密保存每辆车最近 $MAX_HISTORY 条通知。已读状态仅在本机生效。",
                        fontSize = 12.sp, color = colors.muted, modifier = Modifier.padding(vertical = 20.dp))
                }
            }
        }
    }
}

@Composable
private fun NoticeRow(notice: VehicleNotice) {
    val colors = MistTheme.colors
    val alarm = notice.kind == VehicleNoticeKind.ALARM
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    notice.sentinel -> "哨兵报警"
                    alarm -> "车辆报警"
                    else -> "车辆提醒"
                } + if (notice.read == false) " · 未读" else "",
                color = if (alarm) colors.tail else colors.accent,
                fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f)
            )
            notice.timeMillis?.let { Text(eventTime.format(Instant.ofEpochMilli(it)), color = colors.muted, fontSize = 11.sp) }
        }
        Text(notice.title, color = colors.ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        if (notice.body.isNotBlank() && notice.title != notice.body) {
            Text(notice.body, color = colors.text, fontSize = 14.sp, lineHeight = 22.sp)
        }
    }
    HorizontalDivider(color = colors.line)
}
