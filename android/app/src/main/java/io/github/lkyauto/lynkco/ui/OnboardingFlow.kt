package io.github.lkyauto.lynkco.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lkyauto.lynkco.state.BouncerTrigger
import io.github.lkyauto.lynkco.state.CURRENT_LEGAL_CONSENT_VERSION
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.ScheduleWindowMode
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.ShareMode
import io.github.lkyauto.lynkco.state.UnlockMode
import io.github.lkyauto.lynkco.state.resolveEffectiveFeatures

enum class StandaloneSetupStage(val title: String) {
    SHIZUKU_PROBE("Shizuku 5 步实时探测"),
    PROTOCOL_LOGIN("签名密钥与领克账号登录"),
    GRIC_KEY_SETUP("GRIC 车联密钥配置"),
    PERMISSIONS_AND_SCHEDULE("系统权限、定时与推送"),
    FINAL_VERIFY("一键试跑验收")
}

/**
 * Builds the on-demand setup stages for Path B ("仅用手机独立运行") based on the chosen
 * standalone engine and checked feature modules.
 */
fun buildStandaloneOnboardingStages(
    executionMode: ExecutionMode,
    wantGric: Boolean,
    wantRemoteControl: Boolean
): List<StandaloneSetupStage> {
    val needsGric = wantGric || wantRemoteControl
    return buildList {
        if (executionMode == ExecutionMode.SHIZUKU_UI) {
            add(StandaloneSetupStage.SHIZUKU_PROBE)
            if (needsGric) {
                add(StandaloneSetupStage.PROTOCOL_LOGIN)
                add(StandaloneSetupStage.GRIC_KEY_SETUP)
            }
        } else {
            add(StandaloneSetupStage.PROTOCOL_LOGIN)
            if (needsGric) {
                add(StandaloneSetupStage.GRIC_KEY_SETUP)
            }
        }
        add(StandaloneSetupStage.PERMISSIONS_AND_SCHEDULE)
        add(StandaloneSetupStage.FINAL_VERIFY)
    }
}

fun shouldCompleteExpressCloudBind(
    targetBindSeq: Int,
    currentBindSuccessSeq: Int
): Boolean = targetBindSeq > 0 && currentBindSuccessSeq >= targetBindSeq

@Composable
fun OnboardingFlow(
    uiState: UiState,
    viewModel: MainViewModel,
    onRequestNotificationPermission: () -> Unit,
    onOpenCalibration: () -> Unit,
    onOpenGricExtract: () -> Unit = {},
    onReadClipboard: () -> String,
    onExitApp: () -> Unit,
    onCompleted: () -> Unit
) {
    val colors = MistTheme.colors
    val cfg = uiState.config
    val initialFeatures = remember { resolveEffectiveFeatures(cfg) }

    // Step 1 is ALWAYS Legal Consent v1 (CURRENT_LEGAL_CONSENT_VERSION = 1) when not yet accepted.
    val initialStep = if (cfg.legalConsentVersion < CURRENT_LEGAL_CONSENT_VERSION) 1 else 2
    var step by rememberSaveable { mutableIntStateOf(initialStep) }

    var standaloneExpanded by rememberSaveable {
        mutableStateOf(cfg.onboardingCompleted && cfg.connectionMode == ConnectionMode.STANDALONE_LOCAL)
    }
    var chosenEngine by rememberSaveable { mutableStateOf(cfg.executionMode) }
    var wantGric by rememberSaveable { mutableStateOf(initialFeatures.gric) }
    var wantRemoteControl by rememberSaveable { mutableStateOf(initialFeatures.remoteControl) }
    var wantService by rememberSaveable { mutableStateOf(initialFeatures.service) }
    var showReadOnlyLegal by rememberSaveable { mutableStateOf(false) }

    var showCloudQrScanner by rememberSaveable { mutableStateOf(false) }
    var showPasteLinkBox by rememberSaveable { mutableStateOf(false) }
    var pastedLinkInput by rememberSaveable { mutableStateOf("") }
    var targetBindSeq by rememberSaveable { mutableIntStateOf(-1) }

    var showGeetestDialog by remember { mutableStateOf(false) }
    var showManualJsonBox by remember { mutableStateOf(false) }
    var manualJsonInput by remember { mutableStateOf("") }
    val oemGuide = remember { OemGuideHelper.guideForManufacturer(Build.MANUFACTURER) }

    val standaloneStages = remember(chosenEngine, wantGric, wantRemoteControl) {
        buildStandaloneOnboardingStages(
            executionMode = chosenEngine,
            wantGric = wantGric,
            wantRemoteControl = wantRemoteControl
        )
    }

    // 1-step direct entry strictly on a fresh CloudApiResult.Success bind sequence!
    LaunchedEffect(targetBindSeq, uiState.cloudBindSuccessSeq) {
        if (shouldCompleteExpressCloudBind(targetBindSeq, uiState.cloudBindSuccessSeq)) {
            targetBindSeq = -1
            onCompleted()
        }
    }

    if (showCloudQrScanner) {
        QrScannerDialog(
            onQrDecoded = { rawQr ->
                showCloudQrScanner = false
                if (classifyScannedQrPayload(rawQr) == ScannedQrKind.CLOUD_LINK) {
                    targetBindSeq = uiState.cloudBindSuccessSeq + 1
                }
                viewModel.handleScannedQrPayload(
                    rawQr = rawQr,
                    onNeedOfflinePairDialog = onOpenGricExtract
                )
            },
            onDismiss = { showCloudQrScanner = false }
        )
    }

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

    // Step 1: Mandatory full-screen 30s Legal Consent Gate v1 (no skip button!)
    if (step == 1) {
        LegalConsentScreen(
            isUpgradeGate = false,
            readOnly = false,
            onAccept = {
                viewModel.acceptLegalConsent()
                step = 2
            },
            onDeclineExit = onExitApp
        )
        return
    }

    // Inline read-only legal viewer (when re-opened from Step 3 without forcing another 30s wait)
    if (showReadOnlyLegal) {
        LegalConsentScreen(
            isUpgradeGate = false,
            readOnly = true,
            acceptedAtIso = cfg.legalConsentAcceptedAtIso,
            onCloseReadOnly = { showReadOnlyLegal = false }
        )
        return
    }

    // Step 2: Brand-new Welcome & Feature-Selection Guide (presets + live mini Dock preview)
    // Step 3: Dual-Path Mode Fork ("我有服务器 / Windows 版 · 扫码零顶号" vs "仅用手机独立运行")
    // Step 4..(3 + standaloneStages.size): On-demand Standalone Setup Stages
    val totalStandaloneSteps = 3 + standaloneStages.size
    val activeStageIndex = (step - 4).coerceIn(0, (standaloneStages.size - 1).coerceAtLeast(0))

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Top Editorial Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = when (step) {
                        2 -> "欢迎使用轻云签 2.0"
                        3 -> "选择连接路径"
                        else -> standaloneStages[activeStageIndex].title
                    },
                    color = colors.ink,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp
                )
                Text(
                    text = when (step) {
                        2 -> "步骤 1 / 2 · 按需勾选功能，底栏自动精简"
                        3 -> "步骤 2 / 2 · 端云零顶号联动 1 步直进，或按需启用单机能力"
                        else -> "单机向导 · 步骤 ${activeStageIndex + 1} / ${standaloneStages.size}"
                    },
                    color = colors.muted,
                    fontSize = 12.sp
                )
            }
            if (LegalConsentContent.canSkipOnboardingAtStep(step)) {
                OnboardPillButton(
                    text = "跳过向导",
                    primary = false,
                    onClick = onCompleted
                )
            }
        }

        if (step >= 4) {
            LinearProgressIndicator(
                progress = { (activeStageIndex + 1).toFloat() / standaloneStages.size.toFloat() },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(CircleShape),
                color = colors.ink,
                trackColor = colors.barTrack
            )
        }

        if (uiState.cloudBusy) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .clip(CircleShape),
                color = colors.ink,
                trackColor = colors.barTrack
            )
        }

        if (step == 2) {
            FeatureSelectionGuideStep(
                wantGric = wantGric,
                wantRemoteControl = wantRemoteControl,
                wantService = wantService,
                onApplyPreset = { gric, rc, service ->
                    wantGric = gric
                    wantRemoteControl = rc
                    wantService = service
                },
                onToggleGric = { enabled ->
                    wantGric = enabled
                    if (!enabled) {
                        wantRemoteControl = false
                        wantService = true
                    }
                },
                onToggleRemoteControl = { enabled ->
                    wantRemoteControl = enabled
                    if (enabled) wantGric = true
                },
                onToggleService = { enabled ->
                    if (!wantGric && !enabled) {
                        wantService = true
                    } else {
                        wantService = enabled
                    }
                },
                onNextToConnect = {
                    viewModel.setFeatureVisibility(
                        gric = wantGric,
                        remoteControl = wantRemoteControl,
                        service = wantService
                    )
                    step = 3
                },
                onSaveAndEnterNow = {
                    viewModel.setFeatureVisibility(
                        gric = wantGric,
                        remoteControl = wantRemoteControl,
                        service = wantService
                    )
                    onCompleted()
                },
                onViewLegalAgain = { showReadOnlyLegal = true }
            )
        } else if (step == 3) {
            DualPathForkStep(
                uiState = uiState,
                standaloneExpanded = standaloneExpanded,
                chosenEngine = chosenEngine,
                wantGric = wantGric,
                wantRemoteControl = wantRemoteControl,
                showPasteLinkBox = showPasteLinkBox,
                pastedLinkInput = pastedLinkInput,
                onLaunchCloudScanner = { showCloudQrScanner = true },
                onTogglePasteBox = { showPasteLinkBox = !showPasteLinkBox },
                onPasteInputChange = { pastedLinkInput = it },
                onSubmitPastedLink = { raw ->
                    val trimmed = raw.trim()
                    if (classifyScannedQrPayload(trimmed) == ScannedQrKind.CLOUD_LINK) {
                        targetBindSeq = uiState.cloudBindSuccessSeq + 1
                    }
                    viewModel.handleScannedQrPayload(
                        rawQr = trimmed,
                        onNeedOfflinePairDialog = onOpenGricExtract
                    )
                },
                onReadClipboardLink = {
                    val clip = onReadClipboard().trim()
                    if (clip.isEmpty()) {
                        viewModel.setBanner("剪贴板为空，请先复制 cclink://v1 联动链接")
                    } else {
                        if (classifyScannedQrPayload(clip) == ScannedQrKind.CLOUD_LINK) {
                            targetBindSeq = uiState.cloudBindSuccessSeq + 1
                        }
                        viewModel.handleScannedQrPayload(
                            rawQr = clip,
                            onNeedOfflinePairDialog = onOpenGricExtract
                        )
                    }
                },
                onExpandStandalone = { standaloneExpanded = true },
                onSelectEngine = { chosenEngine = it },
                onToggleWantGric = { enabled ->
                    wantGric = enabled
                    if (!enabled) {
                        wantRemoteControl = false
                        wantService = true
                    }
                },
                onToggleWantRemoteControl = { enabled ->
                    wantRemoteControl = enabled
                    if (enabled) wantGric = true
                },
                onStartStandalonePath = {
                    targetBindSeq = -1
                    if (cfg.connectionMode == ConnectionMode.CLOUD_LINKED) {
                        viewModel.switchToStandaloneLocal(unfreezeCredentials = true)
                    }
                    viewModel.switchExecutionMode(chosenEngine, showToast = false)
                    viewModel.setFeatureVisibility(
                        gric = wantGric,
                        remoteControl = wantRemoteControl,
                        service = wantService
                    )
                    step = 4
                },
                onBackToFeatures = { step = 2 },
                onViewLegalAgain = { showReadOnlyLegal = true }
            )
        } else {
            when (standaloneStages[activeStageIndex]) {
                StandaloneSetupStage.SHIZUKU_PROBE -> {
                    OnboardCardContainer {
                        Text(
                            text = "免电脑 · 无线调试激活 Shizuku",
                            color = colors.ink,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "复用本机官方领克 App 登录态，绝不顶掉控车与蓝牙数字钥匙。完成前 4 步后将自动触发 echo ok 探活：",
                            color = colors.muted,
                            fontSize = 12.sp,
                            lineHeight = 18.sp
                        )
                        HorizontalDivider(thickness = 1.dp, color = colors.line)
                        ShizukuGuideChecklistContent(viewModel = viewModel)
                    }
                }

                StandaloneSetupStage.PROTOCOL_LOGIN -> {
                    StandaloneProtocolLoginStage(
                        uiState = uiState,
                        viewModel = viewModel,
                        showManualJsonBox = showManualJsonBox,
                        onToggleManualJsonBox = { showManualJsonBox = !showManualJsonBox },
                        manualJsonInput = manualJsonInput,
                        onManualJsonChange = { manualJsonInput = it },
                        onOpenGeetestLogin = { showGeetestDialog = true },
                        onImportClipboard = {
                            val clip = onReadClipboard()
                            if (clip.isBlank()) {
                                viewModel.setBanner("剪贴板为空，请先复制签名密钥或迁移 JSON")
                            } else {
                                viewModel.importProtocolJson(clip)
                            }
                        }
                    )
                }

                StandaloneSetupStage.GRIC_KEY_SETUP -> {
                    StandaloneGricKeyStage(
                        uiState = uiState,
                        wantRemoteControl = wantRemoteControl,
                        onOpenGricExtract = onOpenGricExtract,
                        onScanPairQr = { showCloudQrScanner = true }
                    )
                }

                StandaloneSetupStage.PERMISSIONS_AND_SCHEDULE -> {
                    StandalonePermissionsAndScheduleStage(
                        engine = chosenEngine,
                        uiState = uiState,
                        viewModel = viewModel,
                        oemGuide = oemGuide,
                        onRequestNotificationPermission = onRequestNotificationPermission,
                        onOpenCalibration = onOpenCalibration
                    )
                }

                StandaloneSetupStage.FINAL_VERIFY -> {
                    StandaloneFinalVerifyStage(
                        engine = chosenEngine,
                        uiState = uiState,
                        viewModel = viewModel
                    )
                }
            }

            // Bottom Navigation Bar for Standalone Stages
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                OnboardPillButton(
                    text = if (step == 4) "‹ 返回连接方式" else "‹ 上一步",
                    primary = false,
                    onClick = { step = (step - 1).coerceAtLeast(3) }
                )

                if (step < totalStandaloneSteps) {
                    OnboardPillButton(
                        text = "下一步 ›",
                        primary = true,
                        onClick = { step++ }
                    )
                } else {
                    OnboardPillButton(
                        text = "完成并进入主页",
                        primary = true,
                        onClick = onCompleted
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(18.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeatureSelectionGuideStep(
    wantGric: Boolean,
    wantRemoteControl: Boolean,
    wantService: Boolean,
    onApplyPreset: (gric: Boolean, rc: Boolean, service: Boolean) -> Unit,
    onToggleGric: (Boolean) -> Unit,
    onToggleRemoteControl: (Boolean) -> Unit,
    onToggleService: (Boolean) -> Unit,
    onNextToConnect: () -> Unit,
    onSaveAndEnterNow: () -> Unit,
    onViewLegalAgain: () -> Unit
) {
    val colors = MistTheme.colors
    val haloPath = remember { PathParser().parsePathString(CLOUD_HALO_PATH).toPath() }
    val primaryPath = remember { PathParser().parsePathString(CLOUD_PRIMARY_PATH).toPath() }
    val checkPath = remember { PathParser().parsePathString(CLOUD_CHECK_PATH).toPath() }
    val previewTabs = remember(wantGric, wantRemoteControl, wantService) {
        resolveDockTabs(
            gricEnabled = wantGric,
            remoteControlEnabled = wantRemoteControl,
            serviceEnabled = wantService
        )
    }
    val showCapsulePreview = shouldShowDockCapsule(previewTabs)

    // Hero Brand Card with authentic pure-vector CloudCheck logo
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(colors.glassSolid)
            .border(1.dp, colors.line, RoundedCornerShape(22.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.bgHi)
                    .border(1.dp, colors.line, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.size(38.dp)) {
                    val scale = minOf(size.width, size.height) / 64f
                    withTransform({ scale(scale, scale) }) {
                        drawPath(
                            path = haloPath,
                            color = colors.ink.copy(alpha = 0.20f),
                            style = Stroke(width = 3.2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                        )
                        drawPath(
                            path = primaryPath,
                            color = colors.ink,
                            style = Stroke(width = 3.4f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                        )
                        drawPath(
                            path = checkPath,
                            color = colors.ink,
                            style = Stroke(width = 3.6f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                        )
                    }
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = "定制您的专属控车工作台",
                    color = colors.ink,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "只启用您真正需要的功能，未勾选模块将自动隐藏，底部悬浮胶囊实时精简（后续随时可在设置修改）。",
                    color = colors.muted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
            }
        }

        // Quick Scenario Presets
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val isFull = wantGric && wantRemoteControl && wantService
            val isStatusAndSign = wantGric && !wantRemoteControl && wantService
            val isSignOnly = !wantGric && !wantRemoteControl && wantService
            OnboardPresetChip(
                label = "全功能控车（推荐）",
                selected = isFull,
                onClick = { onApplyPreset(true, true, true) }
            )
            OnboardPresetChip(
                label = "只看车况 + 签到",
                selected = isStatusAndSign,
                onClick = { onApplyPreset(true, false, true) }
            )
            OnboardPresetChip(
                label = "极简纯签到",
                selected = isSignOnly,
                onClick = { onApplyPreset(false, false, true) }
            )
        }
    }

    // 3 Feature Switch Cards
    OnboardCardContainer {
        Text(
            text = "选择要开启的功能模块",
            color = colors.ink,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )

        OnboardFeatureSwitchCard(
            title = "GRIC 实时车况与行程",
            subtitle = "解锁「爱车」全系黑线矢量车模（下拉俯视胎压/胎温/总里程）与「行程」能耗轨迹；关闭后自动收起为极简纯服务单页。",
            badge = "爱车 / 行程",
            checked = wantGric,
            enabled = true,
            onCheckedChange = onToggleGric
        )

        OnboardFeatureSwitchCard(
            title = "远程车控与预约出行",
            subtitle = "解锁「车控」页与首页 4 项可长按自定义快捷控车（默认锁车/解锁/空调/寻车）；开启将自动联动启用 GRIC 车联。",
            badge = "车控",
            checked = wantRemoteControl,
            enabled = true,
            onCheckedChange = onToggleRemoteControl
        )

        OnboardFeatureSwitchCard(
            title = "每日签到与免费售后券",
            subtitle = if (!wantGric) {
                "当前未开启车联模块，系统将保留「服务」作为唯一入口。"
            } else {
                "解锁「服务」页，管理每日签到、文章分享与售后免费券巡检。"
            },
            badge = "服务",
            checked = wantService,
            enabled = wantGric,
            onCheckedChange = onToggleService
        )
    }

    // Live Mini Floating Dock Preview
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(colors.bgLo)
            .border(1.dp, colors.line, RoundedCornerShape(20.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "底部悬浮 Dock 实时预览（支持按住磁吸拖拽）",
                color = colors.muted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = if (showCapsulePreview) "${previewTabs.size} 项" else "纯单页",
                color = colors.activeInk,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = if (showCapsulePreview) Arrangement.spacedBy(8.dp) else Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showCapsulePreview) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .clip(CircleShape)
                        .background(colors.glass)
                        .border(1.dp, colors.glassEdge, CircleShape)
                        .padding(horizontal = 5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    previewTabs.forEachIndexed { idx, tab ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(34.dp)
                                .clip(CircleShape)
                                .background(if (idx == 0) colors.activePill else colors.bgHi.copy(alpha = 0f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = tab.label,
                                color = if (idx == 0) colors.activeInk else colors.ink,
                                fontSize = 12.sp,
                                fontWeight = if (idx == 0) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = "极简纯服务单页 · 仅保留右下角菜单球",
                    color = colors.subtle,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(end = 10.dp)
                )
            }
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(colors.glass)
                    .border(1.dp, colors.glassEdge, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(text = "≡", color = colors.ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }
    }

    // Primary & Secondary CTAs
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp)
            .clip(CircleShape)
            .background(colors.ink)
            .clickable(role = Role.Button, onClick = onNextToConnect),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "下一步：选择连接方式 ›",
            color = colors.bgHi,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        OnboardPillButton(
            text = "查看合规与风险声明",
            primary = false,
            onClick = onViewLegalAgain
        )
        OnboardPillButton(
            text = "保存功能并先进入体验",
            primary = false,
            onClick = onSaveAndEnterNow
        )
    }
}

@Composable
private fun OnboardPresetChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colors = MistTheme.colors
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (selected) colors.activePill else colors.bgLo)
            .border(
                width = if (selected) 1.3.dp else 1.dp,
                color = if (selected) colors.activeInk else colors.line,
                shape = CircleShape
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            color = if (selected) colors.activeInk else colors.ink,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
        )
    }
}

@Composable
private fun OnboardFeatureSwitchCard(
    title: String,
    subtitle: String,
    badge: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val colors = MistTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.bgLo)
            .border(
                width = 1.dp,
                color = if (checked) colors.lineStrong else colors.line,
                shape = RoundedCornerShape(16.dp)
            )
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = title,
                    color = colors.ink,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (checked) colors.activePill else colors.bgHi)
                        .padding(horizontal = 7.dp, vertical = 1.dp)
                ) {
                    Text(
                        text = badge,
                        color = if (checked) colors.activeInk else colors.subtle,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
            Text(
                text = subtitle,
                color = colors.muted,
                fontSize = 11.sp,
                lineHeight = 16.sp
            )
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = if (enabled) onCheckedChange else null
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DualPathForkStep(
    uiState: UiState,
    standaloneExpanded: Boolean,
    chosenEngine: ExecutionMode,
    wantGric: Boolean,
    wantRemoteControl: Boolean,
    showPasteLinkBox: Boolean,
    pastedLinkInput: String,
    onLaunchCloudScanner: () -> Unit,
    onTogglePasteBox: () -> Unit,
    onPasteInputChange: (String) -> Unit,
    onSubmitPastedLink: (String) -> Unit,
    onReadClipboardLink: () -> Unit,
    onExpandStandalone: () -> Unit,
    onSelectEngine: (ExecutionMode) -> Unit,
    onToggleWantGric: (Boolean) -> Unit,
    onToggleWantRemoteControl: (Boolean) -> Unit,
    onStartStandalonePath: () -> Unit,
    onBackToFeatures: () -> Unit,
    onViewLegalAgain: () -> Unit
) {
    val colors = MistTheme.colors

    // Path A: Cloud / Windows Zero-Kickout QR Link (1-Step Direct Entry)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(colors.glassSolid)
            .border(1.5.dp, colors.ink, RoundedCornerShape(22.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "我有服务器 / Windows 版 · 扫码零顶号",
                color = colors.ink,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(colors.activePill)
                    .padding(horizontal = 9.dp, vertical = 3.dp)
            ) {
                Text(
                    text = "1 步直进",
                    color = colors.activeInk,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        Text(
            text = "由自部署服务端或 Windows 桌面端统一维护单会话与定时任务：手机端查看实时车况、远程车控与积分签到全程零顶号，无需 Shizuku、无需后台保活。",
            color = colors.muted,
            fontSize = 12.sp,
            lineHeight = 18.sp
        )

        Text(
            text = "操作方法：在轻云签网页后台或 Windows 端打开「手机联动 → 生成 cclink 二维码」，点击下方按钮扫码即可直接进入主页。",
            color = colors.text,
            fontSize = 12.sp,
            lineHeight = 18.sp
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp)
                    .clip(CircleShape)
                    .background(colors.ink)
                    .clickable(enabled = !uiState.cloudBusy, role = Role.Button, onClick = onLaunchCloudScanner),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (uiState.cloudBusy) "正在建立加密联动…" else "扫码一键绑定 (cclink://v1)",
                    color = colors.bgHi,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OnboardPillButton(
                text = "从剪贴板识别链接",
                primary = false,
                enabled = !uiState.cloudBusy,
                onClick = onReadClipboardLink
            )
            OnboardPillButton(
                text = if (showPasteLinkBox) "收起手动输入" else "手动粘贴 cclink 链接",
                primary = false,
                onClick = onTogglePasteBox
            )
        }

        AnimatedVisibility(visible = showPasteLinkBox) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = pastedLinkInput,
                    onValueChange = onPasteInputChange,
                    label = { Text("粘贴 cclink://v1?... 联动链接", fontSize = 12.sp) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 3
                )
                OnboardPillButton(
                    text = "验证并立即进入",
                    primary = true,
                    enabled = pastedLinkInput.isNotBlank() && !uiState.cloudBusy,
                    onClick = { onSubmitPastedLink(pastedLinkInput) }
                )
            }
        }
    }

    // Path B: Standalone Phone-Only Mode (On-Demand Feature Selection)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(colors.glassSolid)
            .border(1.dp, if (standaloneExpanded) colors.lineStrong else colors.line, RoundedCornerShape(22.dp))
            .clickable(enabled = !standaloneExpanded) { onExpandStandalone() }
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "仅用手机独立运行",
                    color = colors.ink,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "无服务器单机模式 · 按勾选功能按需引导，未选模块零打扰",
                    color = colors.muted,
                    fontSize = 12.sp
                )
            }
            if (!standaloneExpanded) {
                OnboardPillButton(
                    text = "选择此路径 ›",
                    primary = false,
                    onClick = onExpandStandalone
                )
            }
        }

        AnimatedVisibility(visible = standaloneExpanded) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                HorizontalDivider(thickness = 1.dp, color = colors.line)

                Text(
                    text = "① 勾选您需要启用的功能（决定底栏 Tab 与引导步骤）",
                    color = colors.ink,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )

                FeatureCheckRow(
                    title = "每日签到、文章分享与免费售后券",
                    subtitle = "核心服务页（必选基础能力）",
                    checked = true,
                    enabled = false,
                    onCheckedChange = {}
                )
                FeatureCheckRow(
                    title = "GRIC 实时车况、胎压与行程轨迹",
                    subtitle = "解锁「爱车」黑线矢量车模与「行程」页（若不勾选将展示极简纯服务单页）",
                    checked = wantGric,
                    enabled = true,
                    onCheckedChange = onToggleWantGric
                )
                FeatureCheckRow(
                    title = "远程车控与预约出行舒适准备",
                    subtitle = "解锁「车控」页与首页快捷控车（勾选将自动启用 GRIC 车联）",
                    checked = wantRemoteControl,
                    enabled = true,
                    onCheckedChange = onToggleWantRemoteControl
                )

                HorizontalDivider(thickness = 1.dp, color = colors.line)

                Text(
                    text = "② 选择单机每日签到执行引擎",
                    color = colors.ink,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )

                EngineOptionRow(
                    title = "Shizuku 控屏引擎（主力控车手机推荐）",
                    subtitle = "复用本机官方领克 App 不顶号；内置 5 步无线调试实时探测与离线中文 OCR",
                    selected = chosenEngine == ExecutionMode.SHIZUKU_UI,
                    onClick = { onSelectEngine(ExecutionMode.SHIZUKU_UI) }
                )

                EngineOptionRow(
                    title = "直连协议引擎（备用机 / 免 Shizuku 免亮屏）",
                    subtitle = "后台数秒静默完成签到与分享；注意：会与官方领克 App 单设备互踢登录态",
                    selected = chosenEngine == ExecutionMode.PROTOCOL_API,
                    warningNote = true,
                    onClick = { onSelectEngine(ExecutionMode.PROTOCOL_API) }
                )

                val previewStages = buildStandaloneOnboardingStages(chosenEngine, wantGric, wantRemoteControl)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    previewStages.forEachIndexed { idx, st ->
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(colors.bgLo)
                                .border(1.dp, colors.line, CircleShape)
                                .padding(horizontal = 9.dp, vertical = 3.dp)
                        ) {
                            Text(
                                text = "${idx + 1}. ${st.title}",
                                color = colors.muted,
                                fontSize = 10.sp
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .clip(CircleShape)
                        .background(colors.ink)
                        .clickable(role = Role.Button, onClick = onStartStandalonePath),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "按所选功能开始单机配置（共 ${previewStages.size} 步） ›",
                        color = colors.bgHi,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OnboardPillButton(
            text = "‹ 调整功能选择",
            primary = false,
            onClick = onBackToFeatures
        )
        OnboardPillButton(
            text = "查看合规与风险声明",
            primary = false,
            onClick = onViewLegalAgain
        )
    }
}

@Composable
private fun StandaloneProtocolLoginStage(
    uiState: UiState,
    viewModel: MainViewModel,
    showManualJsonBox: Boolean,
    onToggleManualJsonBox: () -> Unit,
    manualJsonInput: String,
    onManualJsonChange: (String) -> Unit,
    onOpenGeetestLogin: () -> Unit,
    onImportClipboard: () -> Unit
) {
    val colors = MistTheme.colors
    OnboardCardContainer {
        Text(
            text = "提取协议签名密钥与账号登录",
            color = colors.ink,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = "全程免抓包、免电脑，密钥与 30 天 RefreshToken 均经 Android Keystore AES-256-GCM 本地加密保存。",
            color = colors.muted,
            fontSize = 12.sp,
            lineHeight = 18.sp
        )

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
                text = "① 签名密钥：${if (uiState.protocolHasSignSecrets) "已就绪（Key ${uiState.config.protocolNativeAppKey}）" else "待提取"}",
                color = if (uiState.protocolHasSignSecrets) colors.charge else colors.ink,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "② 账号凭据：${
                    when {
                        uiState.protocolHasCredentials && !uiState.protocolState.authInvalid -> "已登录（30 天自动续期）"
                        uiState.protocolState.authInvalid -> "凭据已过期，请重新登录"
                        else -> "待登录"
                    }
                }",
                color = if (uiState.protocolHasCredentials && !uiState.protocolState.authInvalid) colors.charge else colors.muted,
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

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OnboardPillButton(
                text = "① 一键提取签名密钥",
                primary = !uiState.protocolHasSignSecrets,
                enabled = !uiState.protocolBusy,
                onClick = { viewModel.fetchProtocolAppSecrets() },
                modifier = Modifier.weight(1f)
            )
            OnboardPillButton(
                text = "② 滑块短信登录",
                primary = uiState.protocolHasSignSecrets && !uiState.protocolHasCredentials,
                enabled = !uiState.protocolBusy,
                onClick = onOpenGeetestLogin,
                modifier = Modifier.weight(1f)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OnboardPillButton(
                text = "剪贴板一键导入",
                primary = false,
                enabled = !uiState.protocolBusy,
                onClick = onImportClipboard,
                modifier = Modifier.weight(1f)
            )
            OnboardPillButton(
                text = if (showManualJsonBox) "收起粘贴框" else "手动粘贴 JSON",
                primary = false,
                onClick = onToggleManualJsonBox,
                modifier = Modifier.weight(1f)
            )
        }

        AnimatedVisibility(visible = showManualJsonBox) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = manualJsonInput,
                    onValueChange = onManualJsonChange,
                    label = { Text("粘贴迁移 JSON 或密钥 JSON", fontSize = 12.sp) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 5
                )
                OnboardPillButton(
                    text = "解析并加密落盘",
                    primary = true,
                    enabled = manualJsonInput.isNotBlank() && !uiState.protocolBusy,
                    onClick = {
                        viewModel.importProtocolJson(manualJsonInput)
                        onManualJsonChange("")
                    }
                )
            }
        }
    }
}

@Composable
private fun StandaloneGricKeyStage(
    uiState: UiState,
    wantRemoteControl: Boolean,
    onOpenGricExtract: () -> Unit,
    onScanPairQr: () -> Unit
) {
    val colors = MistTheme.colors
    val hasGric = uiState.config.gricSecret.isNotBlank()

    OnboardCardContainer {
        Text(
            text = "配置 GRIC 车联密钥",
            color = colors.ink,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = if (wantRemoteControl) {
                "您已勾选实时车况与远程车控。GRIC 密钥用于与领克车联网关建立签名通信，支持 GitHub Device Flow 免手建 PAT 一键提取或扫码同步："
            } else {
                "您已勾选实时车况与行程记录。配置 GRIC 密钥后即可渲染真实电量、续航、四轮胎压与行程轨迹："
            },
            color = colors.muted,
            fontSize = 12.sp,
            lineHeight = 18.sp
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(colors.bgLo)
                .border(1.dp, colors.line, RoundedCornerShape(14.dp))
                .padding(12.dp)
        ) {
            Text(
                text = if (hasGric) "✓ GRIC 车联密钥已加密保存" else "○ 当前尚未配置 GRIC 密钥（可立即提取或稍后在设置补充）",
                color = if (hasGric) colors.charge else colors.muted,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OnboardPillButton(
                text = if (hasGric) "管理 / 重新提取 GRIC 密钥" else "打开 GRIC 提取向导 (Device Flow)",
                primary = !hasGric,
                onClick = onOpenGricExtract,
                modifier = Modifier.weight(1f)
            )
            OnboardPillButton(
                text = "扫码同步密钥",
                primary = false,
                onClick = onScanPairQr
            )
        }
    }
}

@Composable
private fun StandalonePermissionsAndScheduleStage(
    engine: ExecutionMode,
    uiState: UiState,
    viewModel: MainViewModel,
    oemGuide: OemGuide,
    onRequestNotificationPermission: () -> Unit,
    onOpenCalibration: () -> Unit
) {
    val colors = MistTheme.colors
    val context = LocalContext.current
    val cfg = uiState.config
    val syncedCfgRef = remember { object { var value = cfg } }
    var draft by remember { mutableStateOf(SettingsFormDraft.fromConfig(cfg)) }
    if (syncedCfgRef.value != cfg) {
        draft = draft.syncFrom(syncedCfgRef.value, cfg)
        syncedCfgRef.value = cfg
    }

    OnboardCardContainer {
        Text(
            text = "后台定时权限与机型保活",
            color = colors.ink,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold
        )

        OnboardPermissionRow(
            title = "通知权限（执行结果与异常提醒）",
            granted = uiState.hasNotificationPermission,
            onAction = onRequestNotificationPermission
        )
        OnboardPermissionRow(
            title = "精确闹钟权限（每日准时唤醒）",
            granted = uiState.canScheduleExactAlarms,
            onAction = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                Uri.parse("package:${context.packageName}")
                            )
                        )
                    }
                }
            }
        )
        OnboardPermissionRow(
            title = "忽略电池优化（防夜间后台清理）",
            granted = uiState.ignoringBatteryOptimizations,
            onAction = {
                runCatching {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                }.onFailure {
                    runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                }
            }
        )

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
                text = "机型保活建议 · ${oemGuide.brandTitle}",
                color = colors.ink,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
            oemGuide.keepAliveSteps.forEach { tip ->
                Text(text = "• $tip", color = colors.muted, fontSize = 11.sp, lineHeight = 16.sp)
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "开启每日定时自动执行",
                color = colors.ink,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            Switch(
                checked = cfg.scheduleEnabled,
                onCheckedChange = { v -> viewModel.updateConfig { it.copy(scheduleEnabled = v) } }
            )
        }

        if (engine == ExecutionMode.PROTOCOL_API && cfg.scheduleWindowMode != ScheduleWindowMode.FIXED) {
            Text("当前为${cfg.scheduleWindowMode.label} · ${cfg.scheduleWindowMode.rangeText}，每天安排一次", color = colors.text, fontSize = 12.sp)
            OnboardPillButton(
                text = "切换到固定时间",
                primary = false,
                onClick = { viewModel.applyScheduleWindowMode(ScheduleWindowMode.FIXED) }
            )
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft.hourStr,
                    onValueChange = { s -> draft = draft.copy(hourStr = s.filter(Char::isDigit).take(2)) },
                    label = { Text("小时 (0-23)", fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                OutlinedTextField(
                    value = draft.minStr,
                    onValueChange = { s -> draft = draft.copy(minStr = s.filter(Char::isDigit).take(2)) },
                    label = { Text("分钟 (0-59)", fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
            }
        }

        if (engine == ExecutionMode.PROTOCOL_API) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("开启每日文章分享（免微信上报）", color = colors.ink, fontSize = 13.sp)
                    Text("关闭后仅执行每日签到", color = colors.muted, fontSize = 11.sp)
                }
                Switch(
                    checked = cfg.protocolDoShare,
                    onCheckedChange = { v -> viewModel.updateConfig { it.copy(protocolDoShare = v) } }
                )
            }
        } else {
            Text("锁屏处理模式", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            listOf(
                UnlockMode.ABORT to "锁屏跳过（安全默认）",
                UnlockMode.SWIPE to "无密码上滑解锁",
                UnlockMode.PIN to "PIN 自动解锁（单次尝试 + 跨天熔断）"
            ).forEach { (uMode, label) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(
                        selected = cfg.unlockMode == uMode,
                        onClick = { viewModel.updateConfig { it.copy(unlockMode = uMode) } }
                    )
                    Text(label, color = colors.text, fontSize = 12.sp)
                }
            }
            if (cfg.unlockMode == UnlockMode.PIN) {
                OutlinedTextField(
                    value = draft.pinStr,
                    onValueChange = { s -> draft = draft.copy(pinStr = s.filter(Char::isDigit).take(12)) },
                    label = { Text("数字锁屏 PIN（Keystore 本地加密）", fontSize = 12.sp) },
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
                    Text("上滑呼出密码框", color = colors.text, fontSize = 12.sp)
                }
            }

            Text("微信分享策略", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            listOf(
                ShareMode.SMART_OCR_FIRST to "智能模式（离线中文 OCR 优先 + 标定兜底）",
                ShareMode.SIGN_ONLY to "仅签到模式（跳过微信转发）"
            ).forEach { (sMode, label) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(
                        selected = cfg.shareMode == sMode,
                        onClick = { viewModel.updateConfig { it.copy(shareMode = sMode) } }
                    )
                    Text(label, color = colors.text, fontSize = 12.sp)
                }
            }
            if (cfg.shareMode != ShareMode.SIGN_ONLY) {
                OutlinedTextField(
                    value = draft.chatStr,
                    onValueChange = { v -> draft = draft.copy(chatStr = v) },
                    label = { Text("目标聊天（推荐置顶「文件传输助手」）", fontSize = 12.sp) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                OnboardPillButton(
                    text = "可选：前往完成微信 4 点标定兜底",
                    primary = false,
                    onClick = {
                        val snap = draft
                        viewModel.updateConfig { snap.applyShizukuOnboardingTo(it) }
                        onOpenCalibration()
                    }
                )
            }
        }

        OutlinedTextField(
            value = draft.barkKey,
            onValueChange = { v -> draft = draft.copy(barkKey = v) },
            label = { Text("可选：Bark Key（邮箱与更多 Webhook 可在设置中心配置）", fontSize = 12.sp) },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        OnboardPillButton(
            text = "保存本页定时与通知参数",
            primary = true,
            onClick = {
                val snap = draft
                viewModel.updateConfig {
                    if (engine == ExecutionMode.PROTOCOL_API) {
                        snap.applyProtocolOnboardingTo(it)
                    } else {
                        snap.applyShizukuOnboardingTo(it)
                    }
                }
                viewModel.setBanner("定时与参数已加密落盘")
            }
        )
    }
}

@Composable
internal fun StandaloneFinalVerifyStage(
    engine: ExecutionMode,
    uiState: UiState,
    viewModel: MainViewModel
) {
    val colors = MistTheme.colors
    val busy = uiState.isRunning || uiState.protocolBusy

    OnboardCardContainer {
        Text(
            text = "一键试跑与线上查验",
            color = colors.ink,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = if (engine == ExecutionMode.PROTOCOL_API) {
                "直连模式支持只读核对、仅测试签到或仅测试分享。完整试跑遵循每日分享开关。"
            } else {
                "当前为「Shizuku 控屏模式」：点击下方按钮实测领克签到与分享闭环。"
            },
            color = colors.muted,
            fontSize = 12.sp,
            lineHeight = 18.sp
        )

        if (busy) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .clip(CircleShape),
                color = colors.ink,
                trackColor = colors.barTrack
            )
            if (uiState.liveStage.isNotBlank()) {
                Text(
                    text = "正在执行：${uiState.liveStage}",
                    color = colors.ink,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        if (engine == ExecutionMode.PROTOCOL_API) {
            OnboardPillButton(
                text = "只读查验线上状态（不签到、不写今日锁）",
                primary = false,
                enabled = !busy,
                onClick = { viewModel.queryProtocolStatusOnly() }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OnboardPillButton(
                text = "执行完整试跑",
                primary = true,
                enabled = !busy,
                onClick = { viewModel.runWorkflowNow(forceRun = true, signOnlyOverride = false) },
                modifier = Modifier.weight(1f)
            )
            OnboardPillButton(
                text = "仅测试签到",
                primary = false,
                enabled = !busy,
                onClick = { viewModel.runWorkflowNow(forceRun = true, signOnlyOverride = true) },
                modifier = Modifier.weight(1f)
            )
        }

        if (engine == ExecutionMode.PROTOCOL_API) {
            ShareTestButton(uiState, viewModel, Modifier.fillMaxWidth())
        }

        uiState.protocolStatusSnapshot?.takeIf { engine == ExecutionMode.PROTOCOL_API }?.let { snap ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.bgLo)
                    .border(1.dp, colors.line, RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("只读查验结果", color = colors.ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "${snap.signText} · 连签 ${snap.continueDays ?: "-"} 天 · Co 积分 ${snap.coPoints} " +
                        when (snap.dailyShareCompleted) {
                            true -> "· 分享已完成"
                            false -> "· 分享未完成"
                            null -> "· 未读到分享进度"
                        },
                    color = colors.text,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        uiState.lastRunResult?.let { rec ->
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
                    text = "试跑结果：${rec.displayStatus}",
                    color = if (rec.status == "success" && !rec.signNeedsCheck && !rec.pointsPending) colors.charge else colors.ink,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = rec.stepSummary,
                    color = colors.text,
                    fontSize = 12.sp
                )
                if (rec.pointReview.isNotBlank()) Text(rec.pointReview, color = colors.text, fontSize = 11.sp)
                if (rec.displayReason.isNotBlank()) {
                    Text(text = rec.displayReason, color = colors.tail, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
private fun OnboardCardContainer(
    content: @Composable () -> Unit
) {
    val colors = MistTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(colors.glassSolid)
            .border(1.dp, colors.line, RoundedCornerShape(22.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        content()
    }
}

@Composable
private fun FeatureCheckRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val colors = MistTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.bgLo)
            .border(1.dp, if (checked) colors.lineStrong else colors.line, RoundedCornerShape(14.dp))
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Checkbox(
            checked = checked,
            enabled = enabled,
            onCheckedChange = if (enabled) onCheckedChange else null
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(text = subtitle, color = colors.muted, fontSize = 11.sp, lineHeight = 16.sp)
        }
    }
}

@Composable
private fun EngineOptionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    warningNote: Boolean = false,
    onClick: () -> Unit
) {
    val colors = MistTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.bgLo)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) colors.ink else colors.line,
                shape = RoundedCornerShape(14.dp)
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(
                text = subtitle,
                color = if (warningNote && selected) colors.alertText else colors.muted,
                fontSize = 11.sp,
                lineHeight = 16.sp
            )
        }
    }
}

@Composable
private fun OnboardPermissionRow(
    title: String,
    granted: Boolean,
    onAction: () -> Unit
) {
    val colors = MistTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, color = colors.ink, fontSize = 13.sp)
            Text(
                text = if (granted) "已授权" else "待开启",
                color = if (granted) colors.charge else colors.amber,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
        }
        if (!granted) {
            OnboardPillButton(
                text = "去开启",
                primary = false,
                onClick = onAction
            )
        }
    }
}

@Composable
private fun OnboardPillButton(
    text: String,
    primary: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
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
            .padding(horizontal = 15.dp),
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
