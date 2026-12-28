package io.github.lkyauto.lynkco.ui

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lkyauto.lynkco.BuildConfig
import io.github.lkyauto.lynkco.notify.EmailPresets
import io.github.lkyauto.lynkco.protocol.CloudAccountSummary
import io.github.lkyauto.lynkco.protocol.CloudSettingsUpdate
import io.github.lkyauto.lynkco.protocol.DeparturePlanConfig
import io.github.lkyauto.lynkco.protocol.LinkedMobileDeviceItem
import io.github.lkyauto.lynkco.state.ALLOWED_COUPON_INTERVAL_HOURS
import io.github.lkyauto.lynkco.state.ALLOWED_VEHICLE_INTERVAL_HOURS
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.AppThemeMode
import io.github.lkyauto.lynkco.state.BarkMethod
import io.github.lkyauto.lynkco.state.BouncerTrigger
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.ScheduleWindowMode
import io.github.lkyauto.lynkco.state.ShareMode
import io.github.lkyauto.lynkco.state.UnlockMode
import io.github.lkyauto.lynkco.state.resolveEffectiveFeatures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    uiState: UiState,
    viewModel: MainViewModel,
    onOpenRulesEditor: () -> Unit,
    onOpenGricExtract: () -> Unit,
    onReadClipboard: () -> String,
    onOpenQrScanner: () -> Unit = {},
    onOpenShizukuGuide: () -> Unit = {},
    onPickCustomCarCover: () -> Unit = {}
) {
    val colors = MistTheme.colors
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val clipboard = LocalClipboardManager.current
    val rcState by viewModel.remoteControlState.collectAsStateWithLifecycle()

    val cfg = uiState.config
    val isCloudLinked = cfg.connectionMode == ConnectionMode.CLOUD_LINKED
    val isProtocol = cfg.executionMode == ExecutionMode.PROTOCOL_API
    val features = remember(cfg) { resolveEffectiveFeatures(cfg) }
    val caps = remember(cfg, features) { resolveModeUiCapabilities(cfg, features) }
    val oemGuide = remember { OemGuideHelper.guideForManufacturer(Build.MANUFACTURER) }
    val biometricSupported = remember(context) { BiometricGateHelper.canAuthenticate(context) }

    val syncedCfgRef = remember { object { var value = cfg } }
    var draft by remember { mutableStateOf(SettingsFormDraft.fromConfig(cfg)) }
    if (syncedCfgRef.value != cfg) {
        draft = draft.syncFrom(syncedCfgRef.value, cfg)
        syncedCfgRef.value = cfg
    }

    LaunchedEffect(isCloudLinked, cfg.cloudServerBaseUrl) {
        if (isCloudLinked) {
            viewModel.refreshCloudSettingsAndDevices()
        }
    }

    var pendingSwitchToProtocol by remember { mutableStateOf(false) }
    var pendingSwitchToStandalone by remember { mutableStateOf(false) }
    var pendingRevokeDevice by remember { mutableStateOf<LinkedMobileDeviceItem?>(null) }
    var showGeetestDialog by remember { mutableStateOf(false) }
    var showManualJsonBox by remember { mutableStateOf(false) }
    var manualJsonInput by remember { mutableStateOf("") }
    var showClearSecretsConfirm by remember { mutableStateOf(false) }
    var showLogoutConfirm by remember { mutableStateOf(false) }
    var exportedMigrationJson by remember { mutableStateOf<String?>(null) }

    if (showGeetestDialog) {
        GeetestLoginDialog(
            onDismiss = { showGeetestDialog = false },
            onRequestGeetestConfig = { mobile -> viewModel.prepareGeetestForLogin(mobile) },
            onGeetestPassedAndSendSms = { devId, mobile, payload ->
                viewModel.validateGeetestAndSendSms(devId, mobile, payload)
            },
            onSubmitSmsLogin = { devId, mobile, smsCode ->
                viewModel.completeSmsLogin(devId, mobile, smsCode)
            }
        )
    }

    if (pendingSwitchToProtocol) {
        MistConfirmDialog(
            title = "切换至直连协议引擎？",
            body = "直连协议引擎免 Shizuku、免微信、免亮屏解锁。\n\n单设备互斥提醒：在单机协议模式下登录后会顶掉本机或其他设备上的领克官方 App 登录态；切换不会清空您原有的 Shizuku 与微信标定配置。",
            confirmLabel = "确认切换",
            onConfirm = {
                pendingSwitchToProtocol = false
                viewModel.switchExecutionMode(ExecutionMode.PROTOCOL_API)
            },
            onDismiss = { pendingSwitchToProtocol = false }
        )
    }

    if (pendingSwitchToStandalone) {
        MistConfirmDialog(
            title = "退出云端联动并切回单机模式？",
            body = if (cfg.cloudCredentialsFrozen) {
                "切回单机模式后将恢复本机此前冻结保留的领克凭据与定时配置。请注意：若云端服务器仍在运行同账号，请先在云端暂停，以免双端争抢会话导致顶号。"
            } else {
                "切回单机本地运行后，本机将使用本地协议引擎或 Shizuku 引擎独立运行。"
            },
            confirmLabel = "切回单机运行",
            onConfirm = {
                pendingSwitchToStandalone = false
                viewModel.switchToStandaloneLocal(unfreezeCredentials = true)
            },
            onDismiss = { pendingSwitchToStandalone = false }
        )
    }

    pendingRevokeDevice?.let { dev ->
        MistConfirmDialog(
            title = if (dev.isCurrentDevice) "吊销当前手机的联动令牌？" else "吊销设备「${dev.deviceName}」？",
            body = if (dev.isCurrentDevice) {
                "吊销后当前手机将立即断开与云端服务器的联动授权，需重新扫码或输入站内管理密码方可恢复。"
            } else {
                "吊销后该设备所持有的 Bearer 联动令牌将立即返回 401 失效。"
            },
            confirmLabel = "确认吊销",
            destructive = true,
            onConfirm = {
                pendingRevokeDevice = null
                viewModel.revokeCloudMobileDevice(dev.id, isCurrentDevice = dev.isCurrentDevice)
            },
            onDismiss = { pendingRevokeDevice = null }
        )
    }

    if (showClearSecretsConfirm) {
        MistConfirmDialog(
            title = "清除全部协议密钥与凭据？",
            body = "将从本机加密存储彻底擦除协议签名密钥、GRIC 车联密钥、RefreshToken、Token 与 DeviceId（不影响 Shizuku、解锁 PIN、微信标定和推送配置）。确定继续？",
            confirmLabel = "彻底清除",
            destructive = true,
            onConfirm = {
                showClearSecretsConfirm = false
                viewModel.clearProtocolSecrets()
            },
            onDismiss = { showClearSecretsConfirm = false }
        )
    }

    if (showLogoutConfirm) {
        MistConfirmDialog(
            title = "登出本机领克账号？",
            body = "将清空本机领克 Token、RefreshToken、DeviceId、GRIC JWT 及本地车辆缓存（保留签名密钥、推送配置与历史记录）。",
            confirmLabel = "确认登出",
            destructive = true,
            onConfirm = {
                showLogoutConfirm = false
                viewModel.logoutLynkco()
            },
            onDismiss = { showLogoutConfirm = false }
        )
    }

    exportedMigrationJson?.let { jsonText ->
        AlertDialog(
            onDismissRequest = { exportedMigrationJson = null },
            containerColor = colors.sheetBg,
            titleContentColor = colors.ink,
            textContentColor = colors.text,
            title = {
                Text("导出迁移 JSON（含个人凭据）", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "包含您的 RefreshToken、DeviceId、任务开关与非空推送配置；不含官方应用密钥与锁屏 PIN，请勿泄露给他人。",
                        color = colors.muted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                    OutlinedTextField(
                        value = jsonText,
                        onValueChange = {},
                        readOnly = true,
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 4,
                        maxLines = 8
                    )
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = colors.ink, contentColor = colors.bgHi),
                    onClick = {
                        clipboard.setText(AnnotatedString(jsonText))
                        viewModel.setBanner("迁移 JSON 已复制至剪贴板，请妥善保管")
                        exportedMigrationJson = null
                    }
                ) {
                    Text("复制并关闭", fontSize = 12.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { exportedMigrationJson = null }) {
                    Text("关闭", color = colors.muted)
                }
            }
        )
    }

    fun saveStandaloneDraft(showToast: Boolean = true) {
        val snapshot = draft
        viewModel.updateConfig { snapshot.applyTo(it) }
        if (showToast) {
            viewModel.setBanner("本机配置已加密保存")
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (isCloudLinked) {
            // =========================================================================
            // CLOUD_LINKED MODE: PART I — 「云端账号设置」 (Bidirectional Server Sync)
            // =========================================================================
            item(key = "cloud_header") {
                MistGroupHeader(
                    eyebrow = "CLOUD ACCOUNT · 双向同步",
                    title = "云端账号设置",
                    subtitle = buildString {
                        append(cfg.cloudAccountLabel.ifBlank { "已绑定云端账号" })
                        if (cfg.cloudServerBaseUrl.isNotBlank()) {
                            append(" · ")
                            append(cfg.cloudServerBaseUrl)
                        }
                    },
                    trailingAction = {
                        SettingsPillButton(
                            text = if (uiState.cloudBusy) "同步中…" else "刷新云端",
                            primary = false,
                            enabled = !uiState.cloudBusy,
                            onClick = { viewModel.refreshCloudSettingsAndDevices() }
                        )
                    }
                )
            }

            if (uiState.cloudBusy) {
                item(key = "cloud_progress") {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                            .clip(CircleShape),
                        color = colors.ink,
                        trackColor = colors.barTrack
                    )
                }
            }

            item(key = "cloud_schedule") {
                CloudScheduleAndTasksSection(
                    summary = uiState.cloudAccountSummary,
                    showVehicleRefresh = caps.showSettingsCloudVehicleRefresh,
                    busy = uiState.cloudBusy || uiState.isRunning,
                    onSaveUpdate = { upd, msg -> viewModel.updateCloudSettings(upd, successMessage = msg) },
                    onRunNow = { viewModel.runWorkflowNow() },
                    onStatusCheck = { viewModel.queryProtocolStatusOnly() }
                )
            }

            if (caps.showSettingsCloudDeparturePlan) {
                item(key = "cloud_departure") {
                    CloudDeparturePlanSection(
                        plan = uiState.cloudAccountSummary?.departurePlan ?: rcState.departurePlan,
                        busy = rcState.isSavingPlan || rcState.isRunningPlan || uiState.cloudBusy,
                        onSavePlan = { plan -> viewModel.saveDeparturePlan(plan) },
                        onRunPlanNow = { viewModel.runDeparturePlanNow() }
                    )
                }
            }

            item(key = "cloud_push") {
                CloudEmailAndPushSyncSection(
                    summary = uiState.cloudAccountSummary,
                    busy = uiState.cloudBusy,
                    onSaveUpdate = { upd, msg, onDone ->
                        viewModel.updateCloudSettings(upd, successMessage = msg, onAfterSuccess = onDone)
                    },
                    onTestCloudNotify = { viewModel.testCloudNotifications() }
                )
            }

            item(key = "cloud_devices") {
                CloudMobileDevicesSection(
                    devices = uiState.cloudMobileDevices,
                    loading = uiState.cloudDevicesLoading,
                    busy = uiState.cloudBusy,
                    onRefresh = { viewModel.loadCloudMobileDevices() },
                    onRevoke = { dev -> pendingRevokeDevice = dev }
                )
            }

            // =========================================================================
            // CLOUD_LINKED MODE: PART II — 「本机偏好」 (Device-Local Only)
            // =========================================================================
            item(key = "cloud_local_header") {
                Column {
                    Spacer(modifier = Modifier.height(6.dp))
                    MistGroupHeader(
                        eyebrow = "THIS DEVICE · 仅本机生效",
                        title = "本机偏好",
                        subtitle = "外观、动态底栏与联动切换（不影响服务端与其他手机）"
                    )
                }
            }

            item(key = "cloud_local_prefs") {
                LocalPreferencesSection(
                    cfg = cfg,
                    caps = caps,
                    biometricSupported = biometricSupported,
                    activity = activity,
                    isCloudLinked = true,
                    viewModel = viewModel,
                    onPickCustomCarCover = onPickCustomCarCover,
                    onOpenQrScanner = onOpenQrScanner,
                    onRequestSwitchToStandalone = { pendingSwitchToStandalone = true }
                )
            }

            item(key = "cloud_maintenance") {
                MaintenanceAndComplianceSection(
                    uiState = uiState,
                    showShizukuMaintenance = caps.showSettingsShizukuSection,
                    isCloudLinked = true,
                    oemGuide = oemGuide,
                    viewModel = viewModel,
                    onOpenRulesEditor = onOpenRulesEditor
                )
            }
        } else {
            // =========================================================================
            // STANDALONE_LOCAL MODE (Lazy-composed & mode-pruned)
            // =========================================================================
            item(key = "standalone_header") {
                MistGroupHeader(
                    eyebrow = "STANDALONE · 单机独立运行",
                    title = "单机配置与本机偏好",
                    subtitle = "当前未连接云端服务器，所有凭据经 Android Keystore AES-256-GCM 加密保存在本机",
                    trailingAction = {
                        SettingsPillButton(
                            text = "扫码零顶号联动",
                            primary = true,
                            onClick = onOpenQrScanner
                        )
                    }
                )
            }

            item(key = "standalone_local_prefs") {
                LocalPreferencesSection(
                    cfg = cfg,
                    caps = caps,
                    biometricSupported = biometricSupported,
                    activity = activity,
                    isCloudLinked = false,
                    viewModel = viewModel,
                    onPickCustomCarCover = onPickCustomCarCover,
                    onOpenQrScanner = onOpenQrScanner,
                    onRequestSwitchToStandalone = {}
                )
            }

            item(key = "standalone_engine_switcher") {
                MistSectionCard(
                    title = "单机每日任务引擎（两套配置互不清空）"
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.bgLo)
                            .border(1.dp, if (!isProtocol) colors.ink else colors.line, RoundedCornerShape(14.dp))
                            .clickable { if (isProtocol) viewModel.switchExecutionMode(ExecutionMode.SHIZUKU_UI) }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = !isProtocol,
                            onClick = { if (isProtocol) viewModel.switchExecutionMode(ExecutionMode.SHIZUKU_UI) }
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Shizuku 控屏模式（主力控车机 · 不顶官方 App）", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text("通过无线调试激活 Shizuku + 离线中文 OCR / 微信 4 点标定完成签到分享", color = colors.muted, fontSize = 11.sp)
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.bgLo)
                            .border(1.dp, if (isProtocol) colors.ink else colors.line, RoundedCornerShape(14.dp))
                            .clickable { if (!isProtocol) pendingSwitchToProtocol = true }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = isProtocol,
                            onClick = { if (!isProtocol) pendingSwitchToProtocol = true }
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("直连协议模式（免 Shizuku / 免微信 / 免亮屏）", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text("后台直连 API 秒级完成；注意：会与官方领克 App 单设备互踢", color = colors.alertText, fontSize = 11.sp)
                        }
                    }
                }
            }

            if (caps.showSettingsProtocolSection) {
                item(key = "standalone_protocol") {
                    StandaloneProtocolEngineSection(
                        uiState = uiState,
                        cfg = cfg,
                        draft = draft,
                        onDraftChange = { draft = it },
                        showManualJsonBox = showManualJsonBox,
                        onToggleManualJsonBox = { showManualJsonBox = !showManualJsonBox },
                        manualJsonInput = manualJsonInput,
                        onManualJsonChange = { manualJsonInput = it },
                        viewModel = viewModel,
                        onOpenGeetest = { showGeetestDialog = true },
                        onReadClipboard = onReadClipboard,
                        onRequestClearSecrets = { showClearSecretsConfirm = true }
                    )
                }
            }

            if (caps.showSettingsShizukuSection) {
                item(key = "standalone_shizuku") {
                    StandaloneShizukuEngineSection(
                        uiState = uiState,
                        cfg = cfg,
                        draft = draft,
                        onDraftChange = { draft = it },
                        viewModel = viewModel,
                        onOpenShizukuGuide = onOpenShizukuGuide,
                        onSaveDraft = { saveStandaloneDraft(showToast = false) }
                    )
                }
            }

            item(key = "standalone_schedule") {
                StandaloneScheduleSection(
                    uiState = uiState,
                    cfg = cfg,
                    draft = draft,
                    onDraftChange = { draft = it },
                    viewModel = viewModel
                )
            }

            if (caps.showSettingsGricKeySection || caps.showSettingsCouponInspection || caps.showSettingsProtocolSessionAndMigration) {
                item(key = "standalone_gric_inspection") {
                    StandaloneGricAndInspectionSection(
                        uiState = uiState,
                        cfg = cfg,
                        caps = caps,
                        viewModel = viewModel,
                        onOpenGricExtract = onOpenGricExtract,
                        onOpenQrScanner = onOpenQrScanner,
                        onReadClipboard = onReadClipboard,
                        onRequestLogout = { showLogoutConfirm = true },
                        onExportMigration = {
                            viewModel.exportMigrationJson()
                                .onSuccess { exportedMigrationJson = it }
                                .onFailure { viewModel.setBanner(it.message ?: "导出失败") }
                        }
                    )
                }
            }

            item(key = "standalone_email") {
                StandaloneEmailSmtpSection(
                    cfg = cfg,
                    draft = draft,
                    onDraftChange = { draft = it },
                    onSaveAndTestEmail = {
                        val snap = draft
                        viewModel.saveConfigAndTestChannel({ snap.applyTo(it) }, "email")
                    },
                    onClearEmail = {
                        val cleared = draft.clearEmail()
                        draft = cleared
                        viewModel.updateConfig { cleared.applyTo(it) }
                        viewModel.setBanner("已清空本机邮箱 SMTP 配置")
                    }
                )
            }

            item(key = "standalone_webhook") {
                StandaloneWebhookAndBarkSection(
                    cfg = cfg,
                    draft = draft,
                    onDraftChange = { draft = it },
                    viewModel = viewModel,
                    onSaveAndTestChannel = { ch ->
                        val snap = draft
                        viewModel.saveConfigAndTestChannel({ snap.applyTo(it) }, ch)
                    },
                    onSaveAll = { saveStandaloneDraft(showToast = true) }
                )
            }

            item(key = "standalone_maintenance") {
                MaintenanceAndComplianceSection(
                    uiState = uiState,
                    showShizukuMaintenance = caps.showSettingsShizukuSection,
                    isCloudLinked = false,
                    oemGuide = oemGuide,
                    viewModel = viewModel,
                    onOpenRulesEditor = onOpenRulesEditor
                )
            }
        }

        item(key = "bottom_spacer") {
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

// ============================================================================
// CLOUD_LINKED SECTIONS (Bidirectional Sync)
// ============================================================================

data class CloudScheduleToggleState(
    val isPaused: Boolean,
    val isStatusLocked: Boolean,
    val checked: Boolean,
    val enabled: Boolean,
    val subtitle: String
)

fun resolveCloudScheduleToggleState(rawStatusInput: String?, busy: Boolean): CloudScheduleToggleState {
    val rawStatus = rawStatusInput?.trim()?.lowercase().orEmpty()
    val isPaused = rawStatus == "paused_by_user" || rawStatus == "paused"
    val isStatusLocked = rawStatus in setOf("auth_invalid", "lynkco_logged_out", "disabled_by_admin")
    val subtitle = when {
        isStatusLocked -> "当前云端账号状态为 $rawStatus，请先在云端恢复登录态"
        isPaused -> "当前已暂停自动签到"
        else -> "服务端单会话托管执行，本机闹钟已自动停用防顶号"
    }
    return CloudScheduleToggleState(
        isPaused = isPaused,
        isStatusLocked = isStatusLocked,
        checked = !isPaused && !isStatusLocked,
        enabled = !busy && !isStatusLocked,
        subtitle = subtitle
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CloudScheduleAndTasksSection(
    summary: CloudAccountSummary?,
    showVehicleRefresh: Boolean,
    busy: Boolean,
    onSaveUpdate: (CloudSettingsUpdate, String) -> Unit,
    onRunNow: () -> Unit,
    onStatusCheck: () -> Unit
) {
    val colors = MistTheme.colors
    var selectedWindow by remember(summary?.scheduleWindow) {
        mutableStateOf(summary?.scheduleWindow?.ifBlank { "early_morning" } ?: "early_morning")
    }
    var customHhmm by remember(summary?.estimatedRunTime) {
        mutableStateOf(summary?.estimatedRunTime?.takeIf { it.contains(':') } ?: "07:30")
    }
    var doShare by remember(summary?.doShare) { mutableStateOf(summary?.doShare ?: true) }
    var delaySecStr by remember(summary?.energyDelaySec) {
        mutableStateOf((summary?.energyDelaySec ?: 5).toString())
    }
    var autoCoupon by remember(summary?.autoClaimAftersaleCoupon) {
        mutableStateOf(summary?.autoClaimAftersaleCoupon ?: false)
    }
    var couponHours by remember(summary?.aftersaleCouponIntervalHours) {
        mutableStateOf(summary?.aftersaleCouponIntervalHours ?: 24)
    }
    var autoVehicle by remember(summary?.autoRefreshVehicle) {
        mutableStateOf(summary?.autoRefreshVehicle ?: false)
    }
    var vehicleHours by remember(summary?.vehicleRefreshIntervalHours) {
        mutableStateOf(summary?.vehicleRefreshIntervalHours ?: 6)
    }

    val toggleState = resolveCloudScheduleToggleState(summary?.status, busy)

    MistSectionCard(
        title = "每日调度窗口、巡检与立即执行",
        badge = summary?.estimatedRunTime?.takeIf { it.isNotBlank() }?.let { "预计 $it" }.orEmpty()
    ) {
        MistSwitchRow(
            title = "启用云端每日自动调度",
            subtitle = toggleState.subtitle,
            checked = toggleState.checked,
            enabled = toggleState.enabled,
            onCheckedChange = { active ->
                onSaveUpdate(
                    CloudSettingsUpdate(paused = !active),
                    if (active) "已恢复云端自动调度" else "已暂停云端自动调度"
                )
            }
        )

        Text("云端调度时间窗口", color = colors.ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                "early_morning" to "清晨 06:30–08:00",
                "morning" to "上午 08:00–09:30",
                "noon" to "午间 11:30–13:00",
                "custom" to "自定义时刻"
            ).forEach { (winKey, label) ->
                MistChoiceChip(
                    label = label,
                    selected = selectedWindow == winKey,
                    onClick = { selectedWindow = winKey }
                )
            }
        }

        AnimatedVisibility(visible = selectedWindow == "custom") {
            OutlinedTextField(
                value = customHhmm,
                onValueChange = { customHhmm = it.take(5) },
                label = { Text("自定义每日时刻 HH:MM（仅自部署单租户模式支持，如 07:30）", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        MistSwitchRow(
            title = "开启每日文章分享上报",
            subtitle = "关闭后云端仅执行每日签到",
            checked = doShare,
            onCheckedChange = { doShare = it }
        )

        OutlinedTextField(
            value = delaySecStr,
            onValueChange = { delaySecStr = it.filter(Char::isDigit).take(3) },
            label = { Text("积分入账复查延迟秒数 (0-300)", fontSize = 12.sp) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        MistSwitchRow(
            title = "售后服务免费券定时巡检领取",
            subtitle = "仅领取免费售后服务券，遇风控自动中止",
            checked = autoCoupon,
            onCheckedChange = { autoCoupon = it }
        )
        if (autoCoupon) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ALLOWED_COUPON_INTERVAL_HOURS.sorted().forEach { hrs ->
                    val lbl = if (hrs >= 24 && hrs % 24 == 0) "${hrs / 24} 天" else "${hrs} 小时"
                    MistChoiceChip(
                        label = lbl,
                        selected = couponHours == hrs,
                        onClick = { couponHours = hrs }
                    )
                }
            }
        }

        if (showVehicleRefresh) {
            MistSwitchRow(
                title = "车辆档案与实时车况定时刷新",
                subtitle = "云端后台定期更新快照，打开手机秒看车况",
                checked = autoVehicle,
                onCheckedChange = { autoVehicle = it }
            )
            if (autoVehicle) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ALLOWED_VEHICLE_INTERVAL_HOURS.sorted().forEach { hrs ->
                        MistChoiceChip(
                            label = "${hrs} 小时",
                            selected = vehicleHours == hrs,
                            onClick = { vehicleHours = hrs }
                        )
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SettingsPillButton(
                text = "同步保存调度与巡检",
                primary = true,
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = {
                    onSaveUpdate(
                        CloudSettingsUpdate(
                            scheduleWindow = selectedWindow,
                            customHhmm = if (selectedWindow == "custom") customHhmm.trim() else null,
                            doShare = doShare,
                            energyDelaySec = delaySecStr.toIntOrNull()?.coerceIn(0, 300) ?: 5,
                            autoClaimAftersaleCoupon = autoCoupon,
                            aftersaleCouponIntervalHours = couponHours,
                            autoRefreshVehicle = autoVehicle,
                            vehicleRefreshIntervalHours = vehicleHours
                        ),
                        "云端调度与巡检设置已同步"
                    )
                }
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SettingsPillButton(
                text = "立即云端签到",
                primary = false,
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = onRunNow
            )
            SettingsPillButton(
                text = "只读查验状态",
                primary = false,
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = onStatusCheck
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CloudDeparturePlanSection(
    plan: DeparturePlanConfig,
    busy: Boolean,
    onSavePlan: (DeparturePlanConfig) -> Unit,
    onRunPlanNow: () -> Unit
) {
    val colors = MistTheme.colors
    var enabled by remember(plan) { mutableStateOf(plan.enabled) }
    var timeStr by remember(plan) { mutableStateOf(plan.time.ifBlank { "08:00" }) }
    var mode by remember(plan) { mutableStateOf(plan.mode.ifBlank { "hybrid_auto" }) }
    var days by remember(plan) { mutableStateOf(plan.days.ifEmpty { listOf(1, 2, 3, 4, 5) }) }
    var acEnabled by remember(plan) { mutableStateOf(plan.acEnabled) }
    var tempInt by remember(plan) { mutableIntStateOf(plan.temperature.toInt().coerceIn(16, 32)) }
    var driverSeatHeat by remember(plan) { mutableIntStateOf(plan.seatHeatDriverLevel.coerceIn(0, 3)) }
    var steeringHeat by remember(plan) { mutableStateOf(plan.steeringHeat) }
    var defrost by remember(plan) { mutableStateOf(plan.defrost) }
    var notifyOnRun by remember(plan) { mutableStateOf(plan.notifyOnRun) }

    MistSectionCard(
        title = "云端预约出行舒适计划",
        badge = plan.nativeStatus.takeIf { it.isNotBlank() }.orEmpty()
    ) {
        MistSwitchRow(
            title = "启用预约出行自动备车",
            subtitle = plan.nativeMessage.ifBlank { "支持车机原生排程下发与云端准点兜底唤醒空调/座椅加热" },
            checked = enabled,
            onCheckedChange = { enabled = it }
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = timeStr,
                onValueChange = { timeStr = it.take(5) },
                label = { Text("出发时刻 (HH:MM)", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = tempInt.toString(),
                onValueChange = { s -> s.filter(Char::isDigit).toIntOrNull()?.let { tempInt = it.coerceIn(16, 32) } },
                label = { Text("目标温度 ℃ (16-32)", fontSize = 12.sp) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
        }

        Text("执行周期", color = colors.ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        val dayLabels = listOf(1 to "一", 2 to "二", 3 to "三", 4 to "四", 5 to "五", 6 to "六", 7 to "日")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            dayLabels.forEach { (d, lbl) ->
                val active = d in days
                MistChoiceChip(
                    label = "周$lbl",
                    selected = active,
                    onClick = {
                        val next = if (active) days - d else (days + d).sorted()
                        if (next.isNotEmpty()) days = next
                    }
                )
            }
        }

        Text("同步策略", color = colors.ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                "hybrid_auto" to "车机原生 + 云端兜底",
                "cloud_only" to "纯云端准点触发",
                "native_only" to "仅下发车机原生"
            ).forEach { (mKey, lbl) ->
                MistChoiceChip(
                    label = lbl,
                    selected = mode == mKey,
                    onClick = { mode = mKey }
                )
            }
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MistChoiceChip(label = "预开空调", selected = acEnabled, onClick = { acEnabled = !acEnabled })
            MistChoiceChip(
                label = if (driverSeatHeat == 0) "主驾加热: 关" else "主驾加热: ${driverSeatHeat}挡",
                selected = driverSeatHeat > 0,
                onClick = { driverSeatHeat = (driverSeatHeat + 1) % 4 }
            )
            MistChoiceChip(label = "方向盘加热", selected = steeringHeat, onClick = { steeringHeat = !steeringHeat })
            MistChoiceChip(label = "前风挡除霜", selected = defrost, onClick = { defrost = !defrost })
            MistChoiceChip(label = "执行后推送", selected = notifyOnRun, onClick = { notifyOnRun = !notifyOnRun })
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SettingsPillButton(
                text = "同步保存出行计划",
                primary = true,
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = {
                    onSavePlan(
                        plan.copy(
                            enabled = enabled,
                            time = timeStr.trim().ifBlank { "08:00" },
                            mode = mode,
                            days = days,
                            acEnabled = acEnabled,
                            temperature = tempInt.toDouble(),
                            seatHeatDriverLevel = driverSeatHeat,
                            steeringHeat = steeringHeat,
                            defrost = defrost,
                            notifyOnRun = notifyOnRun
                        )
                    )
                }
            )
            SettingsPillButton(
                text = "立即试跑备车",
                primary = false,
                enabled = !busy,
                onClick = onRunPlanNow
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CloudEmailAndPushSyncSection(
    summary: CloudAccountSummary?,
    busy: Boolean,
    onSaveUpdate: (CloudSettingsUpdate, String, (() -> Unit)?) -> Unit,
    onTestCloudNotify: () -> Unit
) {
    val colors = MistTheme.colors

    val initPreset = summary?.emailPreset?.ifBlank { "qq" } ?: "qq"
    var emailPreset by remember(summary?.emailPreset) {
        mutableStateOf(initPreset)
    }
    var emailHost by remember(summary?.emailHost, summary?.emailPreset) {
        val initHost = summary?.emailHost?.takeIf { it.isNotBlank() }
            ?: EmailPresets.resolve(initPreset).host
        mutableStateOf(initHost)
    }
    var emailPortStr by remember(summary?.emailPort, summary?.emailPreset) {
        val initPort = summary?.emailPort?.takeIf {
            summary.emailPreset.isNotBlank() || summary.emailHost.isNotBlank()
        } ?: EmailPresets.resolve(initPreset).port
        mutableStateOf(initPort.toString())
    }
    var emailSecurity by remember(summary?.emailSecurity, summary?.emailPreset) {
        val initSec = summary?.emailSecurity?.takeIf { it.isNotBlank() }
            ?: EmailPresets.resolve(initPreset).security
        mutableStateOf(initSec)
    }
    var emailUsername by remember { mutableStateOf("") }
    var emailPassword by remember { mutableStateOf("") }
    var emailRecipients by remember { mutableStateOf("") }

    var barkKey by remember { mutableStateOf("") }
    var barkGroup by remember(summary?.barkGroup) { mutableStateOf(summary?.barkGroup ?: "lynkco") }
    var barkMethod by remember(summary?.barkMethod) { mutableStateOf(summary?.barkMethod ?: "get") }
    var feishuUrl by remember { mutableStateOf("") }
    var dingUrl by remember { mutableStateOf("") }
    var wecomUrl by remember { mutableStateOf("") }

    MistSectionCard(
        title = "云端邮箱 SMTP 与多渠道推送（双向同步）"
    ) {
        // Active Cloud Channel Status Pills
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                "邮箱" to (summary?.notifyEmailConfigured == true),
                "Bark" to (summary?.notifyBarkConfigured == true),
                "飞书" to (summary?.notifyFeishuConfigured == true),
                "钉钉" to (summary?.notifyDingtalkConfigured == true),
                "企微" to (summary?.notifyWecomConfigured == true)
            ).forEach { (name, ok) ->
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (ok) colors.charge.copy(alpha = 0.14f) else colors.bgLo)
                        .border(1.dp, if (ok) colors.charge.copy(alpha = 0.38f) else colors.line, CircleShape)
                        .padding(horizontal = 9.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = "$name ${if (ok) "✓ 已配" else "未配"}",
                        color = if (ok) colors.charge else colors.muted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }

        if (summary?.notifyEmailConfigured == true) {
            Text(
                text = "当前云端邮箱：${summary.emailUsernameMasked.ifBlank { "已配置" }} → ${summary.emailRecipientsMasked.joinToString(", ").ifBlank { "默认收件人" }}",
                color = colors.muted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        Text("邮箱 SMTP 预设（QQ / Outlook / 自定义）", color = colors.ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                "qq" to "QQ 邮箱 (465 SSL)",
                "outlook" to "Outlook (587 STARTTLS)",
                "custom" to "自定义 SMTP"
            ).forEach { (pKey, lbl) ->
                MistChoiceChip(
                    label = lbl,
                    selected = emailPreset == pKey,
                    onClick = {
                        emailPreset = pKey
                        if (pKey == "qq") {
                            emailHost = EmailPresets.QQ.host
                            emailPortStr = EmailPresets.QQ.port.toString()
                            emailSecurity = EmailPresets.QQ.security
                        } else if (pKey == "outlook") {
                            emailHost = EmailPresets.OUTLOOK.host
                            emailPortStr = EmailPresets.OUTLOOK.port.toString()
                            emailSecurity = EmailPresets.OUTLOOK.security
                        }
                    }
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = emailHost,
                onValueChange = { emailHost = it },
                label = { Text("SMTP 主机", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.weight(1.6f)
            )
            OutlinedTextField(
                value = emailPortStr,
                onValueChange = { emailPortStr = it.filter(Char::isDigit).take(5) },
                label = { Text("端口", fontSize = 12.sp) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.weight(0.9f)
            )
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("ssl" to "SSL/TLS (465)", "starttls" to "STARTTLS (587)", "none" to "无加密").forEach { (sec, lbl) ->
                MistChoiceChip(
                    label = lbl,
                    selected = emailSecurity == sec,
                    onClick = { emailSecurity = sec }
                )
            }
        }

        OutlinedTextField(
            value = emailUsername,
            onValueChange = { emailUsername = it },
            label = {
                Text(
                    if (!summary?.emailUsernameMasked.isNullOrBlank()) {
                        "发件账号（当前 ${summary?.emailUsernameMasked}，留空沿用）"
                    } else {
                        "发件邮箱账号（如 12345@qq.com）"
                    },
                    fontSize = 12.sp
                )
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = emailPassword,
            onValueChange = { emailPassword = it },
            label = {
                Text(
                    if (summary?.emailHasPassword == true) "SMTP 授权码（云端已保存，留空不修改）" else "SMTP 授权码 / 应用专用密码",
                    fontSize = 12.sp
                )
            },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = emailRecipients,
            onValueChange = { emailRecipients = it },
            label = {
                Text(
                    if (!summary?.emailRecipientsMasked.isNullOrEmpty()) {
                        "收件人（逗号分隔 ≤5 个；留空沿用当前收件人）"
                    } else {
                        "收件人邮箱（多个用逗号分隔，最多 5 个）"
                    },
                    fontSize = 12.sp
                )
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SettingsPillButton(
                text = "同步保存云端邮箱",
                primary = true,
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = {
                    onSaveUpdate(
                        CloudSettingsUpdate(
                            emailPreset = emailPreset,
                            emailHost = emailHost.trim(),
                            emailPort = emailPortStr.toIntOrNull()?.coerceIn(1, 65535) ?: 465,
                            emailSecurity = emailSecurity,
                            emailUsername = emailUsername.trim().takeIf { it.isNotEmpty() },
                            emailPassword = emailPassword.trim().takeIf { it.isNotEmpty() },
                            emailRecipients = emailRecipients.trim().takeIf { it.isNotEmpty() },
                            clearEmail = false
                        ),
                        "云端邮箱 SMTP 配置已同步"
                    ) {
                        emailPassword = ""
                    }
                }
            )
            if (summary?.notifyEmailConfigured == true) {
                SettingsPillButton(
                    text = "清除邮箱",
                    primary = false,
                    enabled = !busy,
                    onClick = {
                        onSaveUpdate(
                            CloudSettingsUpdate(clearEmail = true),
                            "已清除云端邮箱配置"
                        ) {
                            emailUsername = ""
                            emailPassword = ""
                            emailRecipients = ""
                        }
                    }
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        Text("Bark 与群机器人 Webhook（留空不覆盖云端既有密钥）", color = colors.ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)

        OutlinedTextField(
            value = barkKey,
            onValueChange = { barkKey = it },
            label = { Text(if (summary?.notifyBarkConfigured == true) "Bark Key（云端已配，留空沿用）" else "Bark Key", fontSize = 12.sp) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = barkGroup,
                onValueChange = { barkGroup = it },
                label = { Text("Bark 分组", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            SettingsPillButton(
                text = "方式: ${barkMethod.uppercase()}",
                primary = false,
                onClick = { barkMethod = if (barkMethod == "get") "post" else "get" }
            )
            if (summary?.notifyBarkConfigured == true) {
                SettingsPillButton(
                    text = "清除",
                    primary = false,
                    enabled = !busy,
                    onClick = { onSaveUpdate(CloudSettingsUpdate(clearBark = true), "已清除云端 Bark", null) }
                )
            }
        }

        CloudWebhookInputRow(
            label = "飞书 Webhook",
            configured = summary?.notifyFeishuConfigured == true,
            value = feishuUrl,
            onValueChange = { feishuUrl = it },
            enabled = !busy,
            onClear = { onSaveUpdate(CloudSettingsUpdate(clearFeishu = true), "已清除云端飞书 Webhook", null) }
        )
        CloudWebhookInputRow(
            label = "钉钉 Webhook",
            configured = summary?.notifyDingtalkConfigured == true,
            value = dingUrl,
            onValueChange = { dingUrl = it },
            enabled = !busy,
            onClear = { onSaveUpdate(CloudSettingsUpdate(clearDingtalk = true), "已清除云端钉钉 Webhook", null) }
        )
        CloudWebhookInputRow(
            label = "企业微信 Webhook",
            configured = summary?.notifyWecomConfigured == true,
            value = wecomUrl,
            onValueChange = { wecomUrl = it },
            enabled = !busy,
            onClear = { onSaveUpdate(CloudSettingsUpdate(clearWecom = true), "已清除云端企微 Webhook", null) }
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SettingsPillButton(
                text = "同步保存 Bark / Webhook",
                primary = false,
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = {
                    onSaveUpdate(
                        CloudSettingsUpdate(
                            barkKey = barkKey.trim().takeIf { it.isNotEmpty() },
                            barkGroup = barkGroup.trim().ifBlank { "lynkco" },
                            barkMethod = barkMethod,
                            feishuWebhook = feishuUrl.trim().takeIf { it.isNotEmpty() },
                            dingtalkWebhook = dingUrl.trim().takeIf { it.isNotEmpty() },
                            wecomWebhook = wecomUrl.trim().takeIf { it.isNotEmpty() }
                        ),
                        "云端 Bark 与 Webhook 已同步"
                    ) {
                        barkKey = ""
                        feishuUrl = ""
                        dingUrl = ""
                        wecomUrl = ""
                    }
                }
            )
            SettingsPillButton(
                text = "发送云端测试推送",
                primary = true,
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = onTestCloudNotify
            )
        }
    }
}

@Composable
private fun CloudMobileDevicesSection(
    devices: List<LinkedMobileDeviceItem>,
    loading: Boolean,
    busy: Boolean,
    onRefresh: () -> Unit,
    onRevoke: (LinkedMobileDeviceItem) -> Unit
) {
    val colors = MistTheme.colors
    val activeDevices = remember(devices) { devices.filter { it.active } }

    MistSectionCard(
        title = "已绑定移动设备管理",
        badge = "${activeDevices.size} 台在线"
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "随时远程吊销旧手机或遗失设备的联动令牌，立即阻断访问",
                color = colors.muted,
                fontSize = 12.sp,
                modifier = Modifier.weight(1f)
            )
            SettingsPillButton(
                text = if (loading) "加载中…" else "刷新设备",
                primary = false,
                enabled = !loading && !busy,
                onClick = onRefresh
            )
        }

        if (activeDevices.isEmpty() && !loading) {
            Text(
                text = "点击「刷新设备」获取当前账号关联的移动端列表。",
                color = colors.subtle,
                fontSize = 12.sp
            )
        }

        activeDevices.forEach { dev ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.bgLo)
                    .border(1.dp, colors.line, RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = dev.deviceName,
                            color = colors.ink,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (dev.isCurrentDevice) {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(colors.activePill)
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            ) {
                                Text("本机", color = colors.activeInk, fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    val meta = listOfNotNull(
                        dev.lastSeenAt.takeIf { it.isNotBlank() }?.take(16)?.replace('T', ' ')?.let { "活跃 $it" },
                        dev.lastIp.takeIf { it.isNotBlank() }
                    ).joinToString(" · ")
                    if (meta.isNotBlank()) {
                        Text(text = meta, color = colors.muted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                }
                SettingsPillButton(
                    text = if (dev.isCurrentDevice) "解绑本机" else "吊销",
                    primary = false,
                    enabled = !busy,
                    onClick = { onRevoke(dev) }
                )
            }
        }
    }
}

// ============================================================================
// LOCAL PREFERENCES SECTION (Shared across CLOUD_LINKED & STANDALONE_LOCAL)
// ============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalPreferencesSection(
    cfg: AppConfig,
    caps: ModeUiCapabilities,
    biometricSupported: Boolean,
    activity: FragmentActivity?,
    isCloudLinked: Boolean,
    viewModel: MainViewModel,
    onPickCustomCarCover: () -> Unit,
    onOpenQrScanner: () -> Unit,
    onRequestSwitchToStandalone: () -> Unit
) {
    val colors = MistTheme.colors
    val features = remember(cfg) { resolveEffectiveFeatures(cfg) }
    val dockPreview = remember(features) {
        resolveDockTabs(
            gricEnabled = features.gric,
            remoteControlEnabled = features.remoteControl,
            serviceEnabled = features.service
        )
    }

    // 1. Appearance, (Biometric & Car Visuals only when enabled)
    val prefsTitle = if (!caps.showSettingsBiometricLock && !caps.showSettingsCarVisuals) {
        "外观与本机偏好"
    } else {
        "外观、生物安全锁与车模封面"
    }
    MistSectionCard(title = prefsTitle) {
        Text("深浅色外观（Mist Studio 锁定素笺色板）", color = colors.ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                AppThemeMode.SYSTEM to "跟随系统",
                AppThemeMode.LIGHT to "素笺浅色",
                AppThemeMode.DARK to "暗岩深色"
            ).forEach { (tMode, lbl) ->
                MistChoiceChip(
                    label = lbl,
                    selected = cfg.themeMode == tMode,
                    onClick = { viewModel.setThemeMode(tMode) }
                )
            }
        }

        if (caps.showSettingsBiometricLock) {
            HorizontalDivider(thickness = 1.dp, color = colors.line)

            MistSwitchRow(
                title = "高危远程车控生物识别锁（BiometricPrompt）",
                subtitle = if (biometricSupported) {
                    "开启后执行远程解锁车门、开尾门、开窗等高危指令时可通过指纹/面容快速确认"
                } else {
                    "当前设备未录入生物特征或系统锁屏凭据，暂不可启用（车控将使用二次勾选确认）"
                },
                checked = cfg.biometricLockEnabled && biometricSupported,
                enabled = biometricSupported,
                onCheckedChange = { wantEnable ->
                    if (!wantEnable) {
                        viewModel.setBiometricLockEnabled(false)
                    } else if (activity != null) {
                        BiometricGateHelper.authenticate(
                            activity = activity,
                            title = "启用车控生物安全锁",
                            subtitle = "验证指纹、面容或锁屏密码以开启高危控车保护",
                            onSuccess = {
                                viewModel.setBiometricLockEnabled(true)
                                viewModel.setBanner("已开启高危远程车控生物识别锁")
                            },
                            onFailure = { err -> viewModel.setBanner(err) }
                        )
                    } else {
                        viewModel.setBiometricLockEnabled(true)
                    }
                }
            )
        }

        if (caps.showSettingsCarVisuals) {
            HorizontalDivider(thickness = 1.dp, color = colors.line)

            var modelOverrideExpanded by remember { mutableStateOf(false) }
            val activeOverrideLabel = remember(cfg.selectedCarModelOverride) {
                LynkCarModel.fromCodeOrNull(cfg.selectedCarModelOverride)?.displayName
                    ?: "自动识别绑定车辆"
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button) { modelOverrideExpanded = !modelOverrideExpanded }
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("手动覆盖矢量车型", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text(
                        text = "当前：$activeOverrideLabel（首页默认仅多车可切换）",
                        color = colors.muted,
                        fontSize = 11.sp
                    )
                }
                Text(
                    text = if (modelOverrideExpanded) "收起 ▴" else "展开 ▾",
                    color = colors.subtle,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            AnimatedVisibility(visible = modelOverrideExpanded) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(top = 2.dp)
                ) {
                    MistChoiceChip(
                        label = "自动识别（默认）",
                        selected = cfg.selectedCarModelOverride.isBlank(),
                        onClick = { viewModel.setCarModelOverride("") }
                    )
                    LynkCarModel.entries.forEach { m ->
                        MistChoiceChip(
                            label = m.displayName,
                            selected = cfg.selectedCarModelOverride == m.code,
                            onClick = { viewModel.setCarModelOverride(m.code) }
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("爱车页自定义相册封面", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(
                            text = if (cfg.customCarCoverUri.isNotBlank()) "当前已使用自定义相册图片（下拉仍可看 3D 俯视胎压）" else "当前使用默认纯黑线矢量车模",
                            color = colors.muted,
                            fontSize = 11.sp
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SettingsPillButton(
                            text = "相册选择",
                            primary = false,
                            onClick = onPickCustomCarCover
                        )
                        if (cfg.customCarCoverUri.isNotBlank()) {
                            SettingsPillButton(
                                text = "恢复矢量",
                                primary = false,
                                onClick = {
                                    viewModel.setCustomCarCoverUri("")
                                    viewModel.setBanner("已恢复默认纯黑线矢量车模")
                                }
                            )
                        }
                    }
                }
                if (cfg.customCarCoverUri.isNotBlank()) {
                    val context = LocalContext.current
                    val coverThumb by produceState<Pair<Boolean, ImageBitmap?>>(
                        initialValue = false to null,
                        key1 = cfg.customCarCoverUri,
                        key2 = context
                    ) {
                        val bmp = withContext(Dispatchers.IO) {
                            decodeDownsampledCoverBitmap(context, cfg.customCarCoverUri, 360, 180)
                        }
                        value = true to bmp
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val (loaded, bmp) = coverThumb
                        if (bmp != null) {
                            Image(
                                bitmap = bmp,
                                contentDescription = "自定义封面缩略预览",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .width(72.dp)
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .border(0.75.dp, colors.line, RoundedCornerShape(8.dp))
                            )
                            Text(
                                text = "封面已就绪，切回「爱车」页即可生效",
                                color = colors.muted,
                                fontSize = 11.sp
                            )
                        } else if (loaded) {
                            Text(
                                text = "⚠ 当前封面图片无法解码，请重新选择或恢复矢量",
                                color = colors.tail,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }
        }
    }

    // 2. Dynamic Feature Visibility (<= 4 Dock Tabs)
    MistSectionCard(
        title = "动态功能显隐与悬浮底栏（上限 4 项）",
        badge = if (shouldShowDockCapsule(dockPreview)) "${dockPreview.size} 项" else "纯服务单页"
    ) {
        MistSwitchRow(
            title = "GRIC 实时车况与行程（爱车 / 行程）",
            subtitle = "关闭后隐藏爱车、车控与行程页，底栏左侧胶囊自动收起为极简纯服务单页",
            checked = features.gric,
            onCheckedChange = { enabled -> viewModel.setFeatureVisibility(gric = enabled) }
        )
        MistSwitchRow(
            title = "远程车控与预约出行（车控）",
            subtitle = "关闭后从底栏与首页隐藏全部车控按钮（开启时将自动启用 GRIC）",
            checked = features.remoteControl,
            onCheckedChange = { enabled -> viewModel.setFeatureVisibility(remoteControl = enabled) }
        )
        MistSwitchRow(
            title = if (caps.showServiceCoupons) "积分签到与免费售后券（服务）" else "每日签到与微信分享（服务）",
            subtitle = if (!features.gric) "已关闭 GRIC 车况，服务页作为唯一主视图保持常驻" else "在底栏显示「服务」入口",
            checked = features.service,
            enabled = features.gric,
            onCheckedChange = { enabled -> viewModel.setFeatureVisibility(service = enabled) }
        )
        Text(
            text = "当前可见视图：${dockPreview.joinToString(" · ") { it.label }}",
            color = colors.muted,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
    }

    // 3. Connection Mode Switch / Rebind Actions
    if (isCloudLinked) {
        MistSectionCard(title = "云端联动换绑与单机回退") {
            Text(
                text = if (cfg.cloudCredentialsFrozen) {
                    "本机旧单机凭据处于安全冻结状态（联动期间零本地协议调用，切回单机时自动解冻免重登）。"
                } else {
                    "您可随时扫描新二维码切换轻云签服务器，或解绑切回本机独立运行。"
                },
                color = colors.muted,
                fontSize = 12.sp,
                lineHeight = 18.sp
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                SettingsPillButton(
                    text = "扫码换绑服务器",
                    primary = true,
                    modifier = Modifier.weight(1f),
                    onClick = onOpenQrScanner
                )
                SettingsPillButton(
                    text = "切回单机独立运行",
                    primary = false,
                    modifier = Modifier.weight(1f),
                    onClick = onRequestSwitchToStandalone
                )
            }
        }
    }
}

// ============================================================================
// STANDALONE_LOCAL SECTIONS
// ============================================================================

@Composable
private fun StandaloneProtocolEngineSection(
    uiState: UiState,
    cfg: AppConfig,
    draft: SettingsFormDraft,
    onDraftChange: (SettingsFormDraft) -> Unit,
    showManualJsonBox: Boolean,
    onToggleManualJsonBox: () -> Unit,
    manualJsonInput: String,
    onManualJsonChange: (String) -> Unit,
    viewModel: MainViewModel,
    onOpenGeetest: () -> Unit,
    onReadClipboard: () -> String,
    onRequestClearSecrets: () -> Unit
) {
    val colors = MistTheme.colors
    val pState = uiState.protocolState
    val maskedDev = pState.deviceId.ifBlank { cfg.protocolManualDeviceId }.let { id ->
        if (id.length >= 8) "${id.take(4)}****${id.takeLast(4)}" else if (id.isNotBlank()) "****" else "未设置"
    }

    MistSectionCard(title = "协议签名密钥与领克登录（Keystore 加密）") {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(colors.bgLo)
                .border(1.dp, colors.line, RoundedCornerShape(14.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "签名密钥：${if (uiState.protocolHasSignSecrets) "已配置 (Key ${cfg.protocolNativeAppKey})" else "未配置"}",
                color = if (uiState.protocolHasSignSecrets) colors.charge else colors.muted,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
            Text(
                text = "账号凭据：${
                    when {
                        pState.authInvalid -> "已失效（需重新登录）"
                        uiState.protocolHasCredentials -> "已就绪（来源 ${pState.source.ifBlank { "config" }}）"
                        else -> "未登录"
                    }
                } · 设备 $maskedDev",
                color = if (uiState.protocolHasCredentials && !pState.authInvalid) colors.charge else colors.muted,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        if (uiState.protocolBusy) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .clip(CircleShape),
                color = colors.ink,
                trackColor = colors.barTrack
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SettingsPillButton(
                text = "一键提取签名密钥",
                primary = !uiState.protocolHasSignSecrets,
                enabled = !uiState.protocolBusy,
                modifier = Modifier.weight(1f),
                onClick = { viewModel.fetchProtocolAppSecrets() }
            )
            SettingsPillButton(
                text = "滑块短信登录",
                primary = uiState.protocolHasSignSecrets && !uiState.protocolHasCredentials,
                enabled = !uiState.protocolBusy,
                modifier = Modifier.weight(1f),
                onClick = onOpenGeetest
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SettingsPillButton(
                text = "剪贴板导入",
                primary = false,
                enabled = !uiState.protocolBusy,
                modifier = Modifier.weight(1f),
                onClick = {
                    val clip = onReadClipboard()
                    if (clip.isBlank()) {
                        viewModel.setBanner("剪贴板为空，请先复制密钥或迁移 JSON")
                    } else {
                        viewModel.importProtocolJson(clip)
                    }
                }
            )
            SettingsPillButton(
                text = if (showManualJsonBox) "收起粘贴框" else "手动粘贴 JSON",
                primary = false,
                modifier = Modifier.weight(1f),
                onClick = onToggleManualJsonBox
            )
        }

        SettingsPillButton(
            text = "清除全部协议密钥与凭据",
            primary = false,
            modifier = Modifier.fillMaxWidth(),
            onClick = onRequestClearSecrets
        )

        AnimatedVisibility(visible = showManualJsonBox) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = manualJsonInput,
                    onValueChange = onManualJsonChange,
                    label = { Text("粘贴 LYNKCO_APP_SECRETS 或迁移 JSON", fontSize = 12.sp) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 5
                )
                SettingsPillButton(
                    text = "解析并加密保存",
                    primary = true,
                    enabled = manualJsonInput.isNotBlank() && !uiState.protocolBusy,
                    onClick = {
                        viewModel.importProtocolJson(manualJsonInput)
                        onManualJsonChange("")
                        onToggleManualJsonBox()
                    }
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        MistSwitchRow(
            title = "开启每日文章分享（免微信直接上报）",
            subtitle = "关闭后仅执行每日签到",
            checked = cfg.protocolDoShare,
            onCheckedChange = { v -> viewModel.updateConfig { it.copy(protocolDoShare = v) } }
        )
        OutlinedTextField(
            value = draft.delaySecStr,
            onValueChange = { s -> onDraftChange(draft.copy(delaySecStr = s.filter(Char::isDigit).take(3))) },
            label = { Text("积分入账复查延迟秒数 (0-300，默认 5)", fontSize = 12.sp) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
    }
}

@Composable
private fun StandaloneShizukuEngineSection(
    uiState: UiState,
    cfg: AppConfig,
    draft: SettingsFormDraft,
    onDraftChange: (SettingsFormDraft) -> Unit,
    viewModel: MainViewModel,
    onOpenShizukuGuide: () -> Unit,
    onSaveDraft: () -> Unit
) {
    val colors = MistTheme.colors
    val shizukuReady = uiState.shizukuInstalled && uiState.shizukuRunning && uiState.shizukuGranted

    MistSectionCard(
        title = "Shizuku 无线调试与 5 步实时探测",
        badge = when {
            shizukuReady -> "已就绪"
            uiState.shizukuRunning -> "待授权"
            uiState.shizukuInstalled -> "未启动"
            else -> "未安装"
        }
    ) {
        Text(
            text = "内置 5 步实时状态探测（安装检测 → 机型无线调试指引与开发者选项直达 → 每 2 秒 pingBinder → 一键授权 → echo ok 探活与重启 10 秒恢复指南）。",
            color = colors.muted,
            fontSize = 12.sp,
            lineHeight = 18.sp
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SettingsPillButton(
                text = "打开 Shizuku 5 步实时探测清单",
                primary = !shizukuReady,
                modifier = Modifier.weight(1f),
                onClick = onOpenShizukuGuide
            )
            if (shizukuReady) {
                SettingsPillButton(
                    text = "深度能力探针",
                    primary = false,
                    onClick = { viewModel.probeShizukuCapabilities() }
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        Text("解锁与自动息屏（单次尝试硬限 + 跨天熔断）", color = colors.ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        listOf(
            UnlockMode.ABORT to "锁屏跳过（安全默认）",
            UnlockMode.SWIPE to "无密码上滑解锁",
            UnlockMode.PIN to "PIN 自动解锁（单次硬限防锁机）"
        ).forEach { (mode, label) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(
                    selected = cfg.unlockMode == mode,
                    onClick = { viewModel.updateConfig { it.copy(unlockMode = mode) } }
                )
                Text(label, color = colors.text, fontSize = 12.sp)
            }
        }
        if (cfg.unlockMode == UnlockMode.PIN) {
            OutlinedTextField(
                value = draft.pinStr,
                onValueChange = { s -> onDraftChange(draft.copy(pinStr = s.filter(Char::isDigit).take(12))) },
                label = { Text("锁屏数字 PIN（Keystore 加密保存）", fontSize = 12.sp) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = cfg.bouncerTrigger == BouncerTrigger.SWIPE_UP,
                    onCheckedChange = { swipe ->
                        viewModel.updateConfig {
                            it.copy(bouncerTrigger = if (swipe) BouncerTrigger.SWIPE_UP else BouncerTrigger.KEYCODE_ENTER)
                        }
                    }
                )
                Text("上滑呼出密码框（取消则用确认键）", color = colors.text, fontSize = 12.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = cfg.pressEnterAfterPin,
                    onCheckedChange = { v -> viewModel.updateConfig { it.copy(pressEnterAfterPin = v) } }
                )
                Text("输完 PIN 后按回车确认", color = colors.text, fontSize = 12.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsPillButton(
                    text = "保存并 5 秒实测解锁",
                    primary = false,
                    onClick = {
                        onSaveDraft()
                        viewModel.testUnlockIn5Seconds()
                    }
                )
                if (cfg.pinCircuitBreakerTripped) {
                    SettingsPillButton(
                        text = "解除 PIN 熔断",
                        primary = true,
                        onClick = { viewModel.resetPinCircuitBreaker() }
                    )
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = cfg.lockAfterRun,
                onCheckedChange = { v -> viewModel.updateConfig { it.copy(lockAfterRun = v) } }
            )
            Text("自动解锁的任务完成后自动息屏", color = colors.text, fontSize = 12.sp)
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        Text("微信双引擎分享策略", color = colors.ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        listOf(
            ShareMode.SMART_OCR_FIRST to "智能模式（离线中文 OCR 优先 + 标定兜底）",
            ShareMode.OCR_ONLY to "纯离线 OCR 模式",
            ShareMode.CALIBRATED_ONLY to "纯 4 点标定坐标模式",
            ShareMode.SIGN_ONLY to "仅签到模式（不分享）"
        ).forEach { (mode, label) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(
                    selected = cfg.shareMode == mode,
                    onClick = { viewModel.updateConfig { it.copy(shareMode = mode) } }
                )
                Text(label, color = colors.text, fontSize = 12.sp)
            }
        }
        OutlinedTextField(
            value = draft.chatStr,
            onValueChange = { v -> onDraftChange(draft.copy(chatStr = v)) },
            label = { Text("目标聊天名称", fontSize = 12.sp) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = cfg.allowStep1CalibratedFallback,
                onCheckedChange = { v -> viewModel.updateConfig { it.copy(allowStep1CalibratedFallback = v) } }
            )
            Text("我已置顶目标聊天，允许步骤 1 在 OCR 漏字时回退标定点 1", color = colors.muted, fontSize = 11.sp)
        }
    }
}

@Composable
private fun DailyAlarmDiagnostics(uiState: UiState, viewModel: MainViewModel) {
    val alarm = uiState.dailyAlarm
    val colors = MistTheme.colors
    val context = LocalContext.current
    var now by remember(alarm.probeAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(alarm.probeAt) {
        if (alarm.probeAt > now) {
            kotlinx.coroutines.delay((alarm.probeAt - System.currentTimeMillis()).coerceAtLeast(0L) + 1_000L)
            now = System.currentTimeMillis()
        }
    }
    val probe = alarm.probeText(now)
    if (probe.isNotBlank()) Text(probe, color = colors.ink, fontSize = 12.sp)
    if (alarm.lastText().isNotBlank()) Text(alarm.lastText(), color = colors.text, fontSize = 12.sp)
    if (alarm.retryAt > 0L) {
        Text("补试时间 · ${io.github.lkyauto.lynkco.scheduler.DailyAlarmState.formatTime(alarm.retryAt)}",
            color = colors.text, fontSize = 12.sp)
    }
    if (!uiState.config.scheduleEnabled) return
    if (!uiState.canScheduleExactAlarms && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Text("未获精确闹钟权限，系统可能延迟唤醒或限制后台启动。", color = colors.amber, fontSize = 12.sp)
        SettingsPillButton(text = "允许精确闹钟", primary = false, onClick = {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    android.net.Uri.parse("package:${context.packageName}")))
            }.onFailure { viewModel.setBanner("请在系统设置中允许本应用使用闹钟和提醒") }
        })
    }
}

@Composable
private fun StandaloneScheduleSection(
    uiState: UiState,
    cfg: AppConfig,
    draft: SettingsFormDraft,
    onDraftChange: (SettingsFormDraft) -> Unit,
    viewModel: MainViewModel
) {
    val colors = MistTheme.colors
    val dynamic = cfg.executionMode == ExecutionMode.PROTOCOL_API && cfg.scheduleWindowMode != ScheduleWindowMode.FIXED
    val parsedH = draft.hourStr.toIntOrNull()
    val parsedM = draft.minStr.toIntOrNull()
    val scheduleDirty = (parsedH != null && parsedH != cfg.scheduleHour) ||
        (parsedM != null && parsedM != cfg.scheduleMinute)

    MistSectionCard(
        title = "本机定时闹钟与后台保活",
        badge = when {
            !cfg.scheduleEnabled -> "已关闭"
            uiState.dailyAlarm.failed -> "登记失败"
            uiState.dailyAlarm.nextAt <= 0L -> "待登记"
            !uiState.dailyAlarm.exact || !uiState.canScheduleExactAlarms -> "可能延迟"
            else -> "精确闹钟"
        }
    ) {
        MistSwitchRow(
            title = if (cfg.executionMode == ExecutionMode.PROTOCOL_API && cfg.protocolDoShare) "每日定时签到和分享" else "开启每日定时",
            subtitle = "下次定时 · ${uiState.nextTriggerText}",
            checked = cfg.scheduleEnabled,
            onCheckedChange = { v -> viewModel.updateConfig { it.copy(scheduleEnabled = v) } }
        )
        if (cfg.executionMode == ExecutionMode.PROTOCOL_API) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "签到时间模式（仅 Token 协议模式支持动态错峰）",
                    color = colors.ink,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                ScheduleWindowMode.entries.forEach { mode ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.applyScheduleWindowMode(mode) }
                    ) {
                        RadioButton(
                            selected = cfg.scheduleWindowMode == mode,
                            onClick = { viewModel.applyScheduleWindowMode(mode) }
                        )
                        Text(
                            text = if (mode == ScheduleWindowMode.FIXED) {
                                "${mode.label}（${mode.rangeText}）"
                            } else {
                                "${mode.label}（${mode.rangeText} 每日随机）"
                            },
                            color = colors.text,
                            fontSize = 12.sp
                        )
                    }
                }
                if (dynamic) {
                    Text(
                        text = if (cfg.scheduleEnabled) "选择即生效，每天安排一次。重新打开应用会保留已选时间。" else "已选错峰时段，请在上方开启每日定时。",
                        color = colors.muted, fontSize = 12.sp
                    )
                }
            }
            HorizontalDivider(thickness = 1.dp, color = colors.line)
        } else {
            Text(
                text = "动态随机时间仅支持 Token 协议模式",
                color = colors.subtle,
                fontSize = 11.sp
            )
        }
        if (!dynamic) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft.hourStr,
                    onValueChange = { s -> onDraftChange(draft.copy(hourStr = s.filter(Char::isDigit).take(2))) },
                    label = { Text("小时 (0-23)", fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                OutlinedTextField(
                    value = draft.minStr,
                    onValueChange = { s -> onDraftChange(draft.copy(minStr = s.filter(Char::isDigit).take(2))) },
                    label = { Text("分钟 (0-59)", fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
            }
            if (scheduleDirty) {
                Text(
                    text = "时间已更改，请点击「应用定时时间」写入系统闹钟",
                    color = colors.amber,
                    fontSize = 11.sp
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                SettingsPillButton(
                    text = if (cfg.scheduleEnabled) "应用定时时间" else "保存并开启定时",
                    primary = true,
                    enabled = parsedH in 0..23 && parsedM in 0..59,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (parsedH != null && parsedM != null) {
                            onDraftChange(
                                draft.copy(
                                    hourStr = parsedH.toString().padStart(2, '0'),
                                    minStr = parsedM.toString().padStart(2, '0')
                                )
                            )
                            viewModel.applyScheduleTime(parsedH, parsedM)
                        }
                    }
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SettingsPillButton(
                text = "1 分钟定时自检", primary = false, enabled = cfg.scheduleEnabled,
                modifier = Modifier.weight(1f), onClick = viewModel::testDailyAlarm
            )
            SettingsPillButton(
                text = "清今日完成锁",
                primary = false,
                onClick = { viewModel.clearTodayDoneOnly() }
            )
        }

        Text("自检只测试闹钟和后台启动，不会签到、分享或改动原定时间。", color = colors.muted, fontSize = 12.sp)
        DailyAlarmDiagnostics(uiState, viewModel)
        HorizontalDivider(thickness = 1.dp, color = colors.line)

        MistSwitchRow(
            title = "常驻静音通知栏保活（国产 ROM 推荐）",
            subtitle = if (cfg.keepAliveEnabled && uiState.isKeepAliveRunning) {
                "常驻前台服务运行中"
            } else {
                "防划卡被杀；Pixel / 原生系统一般无需开启"
            },
            checked = cfg.keepAliveEnabled,
            onCheckedChange = { v -> viewModel.toggleKeepAlive(v) }
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = cfg.retryOnceOnTransientError,
                onCheckedChange = { v -> viewModel.updateConfig { it.copy(retryOnceOnTransientError = v) } }
            )
            Text("临时异常或任务忙时，${cfg.retryDelayMinutes.coerceIn(5, 180)} 分钟后重试 1 次", color = colors.text, fontSize = 12.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = cfg.notifyOnSkip,
                onCheckedChange = { v -> viewModel.updateConfig { it.copy(notifyOnSkip = v) } }
            )
            Text("当日已完成跳过时也发送轻量提示", color = colors.text, fontSize = 12.sp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StandaloneGricAndInspectionSection(
    uiState: UiState,
    cfg: AppConfig,
    caps: ModeUiCapabilities,
    viewModel: MainViewModel,
    onOpenGricExtract: () -> Unit,
    onOpenQrScanner: () -> Unit,
    onReadClipboard: () -> String,
    onRequestLogout: () -> Unit,
    onExportMigration: () -> Unit
) {
    val colors = MistTheme.colors
    val hasGric = cfg.gricSecret.isNotBlank()
    val cardTitle = when {
        caps.showSettingsGricKeySection && caps.showSettingsCouponInspection -> "GRIC 车联、巡检与迁移"
        caps.showSettingsGricKeySection -> "GRIC 车联密钥与车况刷新"
        else -> "售后券巡检、会话检测与迁移"
    }
    val cardBadge = if (caps.showSettingsGricKeySection) {
        if (hasGric) "GRIC 已配" else "GRIC 未配"
    } else {
        ""
    }

    MistSectionCard(
        title = cardTitle,
        badge = cardBadge
    ) {
        if (caps.showSettingsGricKeySection) {
            Text(
                text = "支持 GitHub OAuth Device Flow 免手建 PAT 自动 Fork 提取、桌面端 ccpair://v1 / CCPAIR1. 扫码同步及 L1–L3 端到端加密解封。",
                color = colors.muted,
                fontSize = 12.sp,
                lineHeight = 18.sp
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                SettingsPillButton(
                    text = if (hasGric) "管理 / Device Flow 提取 GRIC" else "提取 / 配置 GRIC 密钥",
                    primary = !hasGric,
                    modifier = Modifier.weight(1f),
                    onClick = onOpenGricExtract
                )
                SettingsPillButton(
                    text = "扫码同步",
                    primary = false,
                    onClick = onOpenQrScanner
                )
            }
        }

        if (caps.showSettingsProtocolSessionAndMigration) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                SettingsPillButton(
                    text = "检测领克登录态",
                    primary = false,
                    enabled = !uiState.protocolBusy && !uiState.isRunning,
                    modifier = Modifier.weight(1f),
                    onClick = { viewModel.probeLynkcoSession() }
                )
                SettingsPillButton(
                    text = "登出领克",
                    primary = false,
                    enabled = uiState.protocolHasCredentials && !uiState.protocolState.loggedOut && !uiState.protocolBusy,
                    onClick = onRequestLogout
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                SettingsPillButton(
                    text = "导出迁移 JSON",
                    primary = false,
                    modifier = Modifier.weight(1f),
                    onClick = onExportMigration
                )
                SettingsPillButton(
                    text = "剪贴板导入",
                    primary = false,
                    enabled = !uiState.protocolBusy,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val clip = onReadClipboard()
                        if (clip.isBlank()) {
                            viewModel.setBanner("剪贴板为空，请先复制迁移 JSON")
                        } else {
                            viewModel.importProtocolJson(clip)
                        }
                    }
                )
            }
        }

        if (caps.showSettingsCouponInspection) {
            if (caps.showSettingsGricKeySection || caps.showSettingsProtocolSessionAndMigration) {
                HorizontalDivider(thickness = 1.dp, color = colors.line)
            }
            MistSwitchRow(
                title = "售后服务免费券定时巡检领取",
                subtitle = "仅扫描并领取免费售后服务券，遇风控立即停止",
                checked = cfg.aftersaleCouponAutoEnabled,
                onCheckedChange = { v -> viewModel.updateConfig { it.copy(aftersaleCouponAutoEnabled = v) } }
            )
            if (cfg.aftersaleCouponAutoEnabled) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ALLOWED_COUPON_INTERVAL_HOURS.sorted().forEach { hrs ->
                        val lbl = if (hrs >= 24 && hrs % 24 == 0) "${hrs / 24} 天" else "${hrs} 小时"
                        MistChoiceChip(
                            label = lbl,
                            selected = cfg.aftersaleCouponIntervalHours == hrs,
                            onClick = { viewModel.updateConfig { it.copy(aftersaleCouponIntervalHours = hrs) } }
                        )
                    }
                }
            }
        }

        if (caps.showSettingsGricKeySection) {
            MistSwitchRow(
                title = "车辆档案与实时车况定时刷新",
                subtitle = "打开应用或按周期自动拉取最新快照并加密缓存",
                checked = cfg.vehicleAutoRefreshEnabled,
                onCheckedChange = { v -> viewModel.updateConfig { it.copy(vehicleAutoRefreshEnabled = v) } }
            )
            if (cfg.vehicleAutoRefreshEnabled) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ALLOWED_VEHICLE_INTERVAL_HOURS.sorted().forEach { hrs ->
                        MistChoiceChip(
                            label = "${hrs} 小时",
                            selected = cfg.vehicleRefreshIntervalHours == hrs,
                            onClick = { viewModel.updateConfig { it.copy(vehicleRefreshIntervalHours = hrs) } }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StandaloneEmailSmtpSection(
    cfg: AppConfig,
    draft: SettingsFormDraft,
    onDraftChange: (SettingsFormDraft) -> Unit,
    onSaveAndTestEmail: () -> Unit,
    onClearEmail: () -> Unit
) {
    val colors = MistTheme.colors
    val hasSavedPassword = cfg.emailPassword.isNotBlank() && !draft.clearEmailRequested
    val emailConfigured = cfg.emailHost.isNotBlank() || cfg.emailPreset.isNotBlank()

    MistSectionCard(
        title = "纯 Kotlin 邮箱 SMTP 推送（Keystore 本地加密）",
        badge = if (emailConfigured) "已配置" else "未启用"
    ) {
        Text(
            text = "原生 SSL 465 / STARTTLS 587 直连发信，无第三方邮件中转服务器；授权码加密存储于本机 Keystore 并自动全链路脱敏。",
            color = colors.muted,
            fontSize = 12.sp,
            lineHeight = 18.sp
        )

        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                "" to "不启用",
                "qq" to "QQ 邮箱 (465 SSL)",
                "outlook" to "Outlook (587 STARTTLS)",
                "custom" to "自定义 SMTP"
            ).forEach { (presetKey, label) ->
                MistChoiceChip(
                    label = label,
                    selected = draft.emailPreset == presetKey && (!draft.clearEmailRequested || presetKey.isEmpty()),
                    onClick = { onDraftChange(draft.selectEmailPreset(presetKey)) }
                )
            }
        }

        AnimatedVisibility(visible = draft.emailPreset.isNotBlank() || draft.emailHost.isNotBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = draft.emailHost,
                        onValueChange = { onDraftChange(draft.copy(emailHost = it, clearEmailRequested = false)) },
                        label = { Text("SMTP 服务器", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1.6f)
                    )
                    OutlinedTextField(
                        value = draft.emailPortStr,
                        onValueChange = { s ->
                            onDraftChange(draft.copy(emailPortStr = s.filter(Char::isDigit).take(5), clearEmailRequested = false))
                        },
                        label = { Text("端口", fontSize = 12.sp) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(0.9f)
                    )
                }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("ssl" to "SSL/TLS (465)", "starttls" to "STARTTLS (587)", "none" to "无加密").forEach { (sec, lbl) ->
                        MistChoiceChip(
                            label = lbl,
                            selected = draft.emailSecurity == sec,
                            onClick = { onDraftChange(draft.copy(emailSecurity = sec, clearEmailRequested = false)) }
                        )
                    }
                }

                OutlinedTextField(
                    value = draft.emailUsername,
                    onValueChange = { onDraftChange(draft.copy(emailUsername = it, clearEmailRequested = false)) },
                    label = { Text("发件邮箱账号（如 yourname@qq.com）", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = draft.emailPassword,
                    onValueChange = { onDraftChange(draft.copy(emailPassword = it, clearEmailRequested = false)) },
                    label = {
                        Text(
                            if (hasSavedPassword) "SMTP 授权码（本机已加密保存，留空保留原授权码）" else "SMTP 授权码 / 应用专用密码",
                            fontSize = 12.sp
                        )
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = draft.emailRecipients,
                    onValueChange = { onDraftChange(draft.copy(emailRecipients = it, clearEmailRequested = false)) },
                    label = { Text("收件人邮箱（逗号分隔，最多 5 个）", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    SettingsPillButton(
                        text = "保存并本地测试邮箱推送",
                        primary = true,
                        modifier = Modifier.weight(1f),
                        onClick = onSaveAndTestEmail
                    )
                    SettingsPillButton(
                        text = "清空邮箱",
                        primary = false,
                        onClick = onClearEmail
                    )
                }
            }
        }
    }
}

@Composable
private fun StandaloneWebhookAndBarkSection(
    cfg: AppConfig,
    draft: SettingsFormDraft,
    onDraftChange: (SettingsFormDraft) -> Unit,
    viewModel: MainViewModel,
    onSaveAndTestChannel: (String) -> Unit,
    onSaveAll: () -> Unit
) {
    MistSectionCard(title = "Bark 与群机器人推送（本地加密）") {
        OutlinedTextField(
            value = draft.barkKey,
            onValueChange = { v -> onDraftChange(draft.copy(barkKey = v)) },
            label = { Text("Bark Key", fontSize = 12.sp) },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = draft.barkGroup,
                onValueChange = { v -> onDraftChange(draft.copy(barkGroup = v)) },
                label = { Text("Bark 分组", fontSize = 12.sp) },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            SettingsPillButton(
                text = "方式: ${cfg.barkMethod.name}",
                primary = false,
                onClick = {
                    val next = if (cfg.barkMethod == BarkMethod.GET) BarkMethod.POST else BarkMethod.GET
                    viewModel.updateConfig { it.copy(barkMethod = next) }
                }
            )
            SettingsPillButton(
                text = "测试",
                primary = false,
                onClick = { onSaveAndTestChannel("bark") }
            )
        }

        LocalWebhookRow("飞书 Webhook", draft.feishuUrl, { onDraftChange(draft.copy(feishuUrl = it)) }) {
            onSaveAndTestChannel("feishu")
        }
        LocalWebhookRow("钉钉 Webhook", draft.dingUrl, { onDraftChange(draft.copy(dingUrl = it)) }) {
            onSaveAndTestChannel("dingtalk")
        }
        LocalWebhookRow("企业微信 Webhook", draft.wecomUrl, { onDraftChange(draft.copy(wecomUrl = it)) }) {
            onSaveAndTestChannel("wecom")
        }

        SettingsPillButton(
            text = "保存全部输入配置",
            primary = true,
            modifier = Modifier.fillMaxWidth(),
            onClick = onSaveAll
        )
    }
}

@Composable
private fun MaintenanceAndComplianceSection(
    uiState: UiState,
    showShizukuMaintenance: Boolean,
    isCloudLinked: Boolean,
    oemGuide: OemGuide,
    viewModel: MainViewModel,
    onOpenRulesEditor: () -> Unit
) {
    val colors = MistTheme.colors
    val context = LocalContext.current

    MistSectionCard(
        title = "在线更新、合规声明与维护",
        badge = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
    ) {
        MistSwitchRow(
            title = "自动清理缓存",
            subtitle = "清理超过 24 小时的导入和下载临时文件，以及超过 7 天的诊断导出包和安装包。保留通知历史、车况和登录信息。",
            checked = uiState.config.autoCleanCache,
            onCheckedChange = viewModel::setAutoCleanCache
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SettingsPillButton(
                text = if (uiState.otaState.checking) "检查更新中…" else "检查在线更新",
                primary = uiState.otaState.availableUpdate == null,
                enabled = !uiState.otaState.checking && !uiState.otaState.downloading,
                modifier = Modifier.weight(1f),
                onClick = { viewModel.checkForUpdate(manual = true) }
            )
            if (uiState.otaState.availableUpdate != null) {
                SettingsPillButton(
                    text = "更新 v${uiState.otaState.availableUpdate.versionName}",
                    primary = true,
                    modifier = Modifier.weight(1f),
                    onClick = { viewModel.openOtaDialog() }
                )
            }
        }

        if (!isCloudLinked) {
            Text(
                text = "机型保活指引：${oemGuide.brandTitle}",
                color = colors.muted,
                fontSize = 11.sp
            )
            if (showShizukuMaintenance) {
                Text(text = oemGuide.shizukuTips, color = colors.muted, fontSize = 11.sp, lineHeight = 16.sp)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SettingsPillButton(
                text = "合规与开源声明",
                primary = false,
                modifier = Modifier.weight(1f),
                onClick = { viewModel.openLegalViewer() }
            )
            SettingsPillButton(
                text = "重新打开开箱向导",
                primary = false,
                modifier = Modifier.weight(1f),
                onClick = { viewModel.openOnboarding() }
            )
        }

        if (showShizukuMaintenance) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                SettingsPillButton(
                    text = "规则 JSON 热更新",
                    primary = false,
                    modifier = Modifier.weight(1f),
                    onClick = onOpenRulesEditor
                )
                SettingsPillButton(
                    text = "系统无障碍兜底",
                    primary = false,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    }
                )
            }
        }
    }
}

// ============================================================================
// SHARED MIST STUDIO UI BUILDING BLOCKS
// ============================================================================

@Composable
private fun MistGroupHeader(
    eyebrow: String,
    title: String,
    subtitle: String,
    trailingAction: (@Composable () -> Unit)? = null
) {
    val colors = MistTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = eyebrow,
                    color = colors.subtle,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.8.sp
                )
                Text(
                    text = title,
                    color = colors.ink,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp
                )
            }
            trailingAction?.invoke()
        }
        Text(
            text = subtitle,
            color = colors.muted,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
    }
}

@Composable
private fun MistSectionCard(
    title: String,
    badge: String = "",
    content: @Composable () -> Unit
) {
    val colors = MistTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(colors.glassSolid)
            .border(1.dp, colors.line, RoundedCornerShape(20.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = colors.ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            if (badge.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.bgLo)
                        .border(1.dp, colors.line, CircleShape)
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = badge,
                        color = colors.muted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
        content()
    }
}

@Composable
private fun MistSwitchRow(
    title: String,
    subtitle: String = "",
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    val colors = MistTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                color = if (enabled) colors.ink else colors.muted,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    color = colors.muted,
                    fontSize = 11.sp,
                    lineHeight = 16.sp
                )
            }
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange
        )
    }
}

@Composable
private fun MistChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colors = MistTheme.colors
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (selected) colors.activePill else colors.bgLo)
            .border(1.dp, if (selected) colors.ink else colors.line, CircleShape)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 5.dp)
    ) {
        Text(
            text = label,
            color = if (selected) colors.activeInk else colors.muted,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
        )
    }
}

@Composable
private fun SettingsPillButton(
    text: String,
    primary: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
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
        modifier = modifier
            .height(36.dp)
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

@Composable
private fun LocalWebhookRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    onTest: () -> Unit
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label, fontSize = 12.sp) },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.weight(1f),
            singleLine = true
        )
        SettingsPillButton(text = "测试", primary = false, onClick = onTest)
    }
}

@Composable
private fun CloudWebhookInputRow(
    label: String,
    configured: Boolean,
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    onClear: () -> Unit
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(if (configured) "$label（云端已配，留空沿用）" else label, fontSize = 12.sp) },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.weight(1f),
            singleLine = true
        )
        if (configured) {
            SettingsPillButton(text = "清除", primary = false, enabled = enabled, onClick = onClear)
        }
    }
}

@Composable
private fun MistConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    destructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MistTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.sheetBg,
        titleContentColor = colors.ink,
        textContentColor = colors.text,
        title = {
            Text(text = title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        },
        text = {
            Text(text = body, color = colors.muted, fontSize = 13.sp, lineHeight = 19.sp)
        },
        confirmButton = {
            Button(
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (destructive) colors.tail else colors.ink,
                    contentColor = if (destructive) Color.White else colors.bgHi
                ),
                onClick = onConfirm
            ) {
                Text(confirmLabel, fontSize = 12.sp)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = colors.muted)
            }
        }
    )
}
