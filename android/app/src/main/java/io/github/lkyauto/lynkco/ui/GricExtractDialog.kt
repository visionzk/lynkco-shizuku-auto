package io.github.lkyauto.lynkco.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.lkyauto.lynkco.protocol.GricExtractClient
import io.github.lkyauto.lynkco.protocol.GricExtractController
import io.github.lkyauto.lynkco.protocol.GricExtractSessionState
import io.github.lkyauto.lynkco.protocol.GricExtractUiState
import io.github.lkyauto.lynkco.protocol.GricSealCrypto
import io.github.lkyauto.lynkco.protocol.MobilePairController
import io.github.lkyauto.lynkco.protocol.MobilePairUiState
import io.github.lkyauto.lynkco.protocol.PairInputKind
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun GricExtractDialog(
    controller: GricExtractController,
    mobilePairController: MobilePairController? = null,
    onDismiss: () -> Unit
) {
    val uiState by controller.uiState.collectAsState()
    val pairState = mobilePairController?.uiState?.collectAsState()?.value ?: MobilePairUiState()
    val scope = rememberCoroutineScope()
    var localError by remember { mutableStateOf("") }

    val mergedUiState = if (localError.isNotBlank() && uiState.errorMessage.isBlank()) {
        uiState.copy(errorMessage = localError)
    } else {
        uiState
    }

    GricExtractDialog(
        uiState = mergedUiState,
        pairUiState = pairState,
        onDismiss = onDismiss,
        onInspectPairInput = { raw ->
            localError = ""
            mobilePairController?.inspectRawInput(raw)
        },
        onExecuteOnlinePair = { uri ->
            localError = ""
            scope.launch {
                runCatching { mobilePairController?.executeOnlinePairing(uri) }
                    .onSuccess { controller.refreshFromConfig() }
                    .onFailure { localError = SecretMasker.redact(it.message ?: "在线配对失败") }
            }
        },
        onExecuteOfflinePair = { token, pin ->
            localError = ""
            scope.launch {
                runCatching {
                    withContext(Dispatchers.Default) {
                        mobilePairController?.executeOfflinePairing(token, pin)
                    }
                }
                    .onSuccess { controller.refreshFromConfig() }
                    .onFailure { localError = SecretMasker.redact(it.message ?: "离线配对解密失败") }
            }
        },
        onSaveOauthClientId = { clientId ->
            localError = ""
            runCatching { controller.saveGithubOauthClientId(clientId) }
                .onFailure { localError = SecretMasker.redact(it.message ?: "保存 Client ID 失败") }
        },
        onStartDeviceFlow = { clientId, repo, ref, sysimgApi, apkVersion ->
            localError = ""
            scope.launch {
                runCatching {
                    controller.startDeviceFlowExtract(
                        clientId = clientId,
                        upstreamRepo = repo,
                        ref = ref,
                        sysimgApi = sysimgApi,
                        apkVersion = apkVersion
                    )
                }.onFailure { localError = SecretMasker.redact(it.message ?: "发起 GitHub 授权失败") }
            }
        },
        onStartManualSession = { repo, ref ->
            localError = ""
            runCatching { controller.startManualSession(repo = repo, ref = ref) }
                .onFailure { localError = SecretMasker.redact(it.message ?: "生成会话失败") }
        },
        onUnsealEnvelope = { sealedText ->
            localError = ""
            scope.launch {
                runCatching { controller.unsealAndSave(sealedText) }
                    .onFailure { localError = SecretMasker.redact(it.message ?: "解密失败") }
            }
        },
        onStartAutoExtract = { repo, ref, pat, sysimgApi, apkVersion ->
            localError = ""
            scope.launch {
                runCatching {
                    controller.startAutoExtract(
                        repo = repo,
                        ref = ref,
                        pat = pat,
                        sysimgApi = sysimgApi,
                        apkVersion = apkVersion
                    )
                }.onFailure { localError = SecretMasker.redact(it.message ?: "派发失败") }
            }
        },
        onSaveManualSecrets = { secret, appsecret ->
            localError = ""
            runCatching { controller.saveManualGricSecret(secret, appsecret) }
                .onFailure { localError = SecretMasker.redact(it.message ?: "保存密钥失败") }
        },
        onSaveGithubConfig = { repo, ref, pat, clearPat ->
            localError = ""
            runCatching { controller.saveGithubConfig(repo, ref, pat, clearPat) }
                .onFailure { localError = SecretMasker.redact(it.message ?: "保存配置失败") }
        },
        onCancelSession = {
            localError = ""
            controller.cancelSession()
        },
        onClearError = {
            localError = ""
            controller.clearError()
            mobilePairController?.clearMessages()
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GricExtractDialog(
    uiState: GricExtractUiState,
    pairUiState: MobilePairUiState = MobilePairUiState(),
    onDismiss: () -> Unit,
    onInspectPairInput: (raw: String) -> Unit = {},
    onExecuteOnlinePair: (uri: String) -> Unit = {},
    onExecuteOfflinePair: (token: String, pin: String) -> Unit = { _, _ -> },
    onSaveOauthClientId: (clientId: String) -> Unit = {},
    onStartDeviceFlow: (clientId: String, repo: String, ref: String, sysimgApi: String, apkVersion: String) -> Unit = { _, _, _, _, _ -> },
    onStartManualSession: (repo: String, ref: String) -> Unit,
    onUnsealEnvelope: (sealedText: String) -> Unit,
    onStartAutoExtract: (repo: String, ref: String, pat: String, sysimgApi: String, apkVersion: String) -> Unit,
    onSaveManualSecrets: (gricSecret: String, lynkcoAppsecret: String) -> Unit,
    onSaveGithubConfig: (repo: String, ref: String, pat: String, clearPat: Boolean) -> Unit,
    onCancelSession: () -> Unit,
    onClearError: () -> Unit = {}
) {
    val clipboard = LocalClipboardManager.current
    val uriHandler = LocalUriHandler.current

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showQrScanner by remember { mutableStateOf(false) }

    var pairInput by rememberSaveable { mutableStateOf("") }
    var pairPinInput by rememberSaveable { mutableStateOf("") }

    var oauthClientIdInput by rememberSaveable(uiState.githubOauthClientId) {
        mutableStateOf(uiState.githubOauthClientId)
    }
    var repoInput by rememberSaveable(uiState.githubRepo) { mutableStateOf(uiState.githubRepo) }
    var refInput by rememberSaveable(uiState.githubRef) { mutableStateOf(uiState.githubRef) }
    var patInput by rememberSaveable { mutableStateOf("") }
    var sysimgApi by rememberSaveable { mutableStateOf(GricExtractClient.DEFAULT_SYSIMG_API) }
    var apkVersion by rememberSaveable { mutableStateOf("") }
    var sealedPasteInput by rememberSaveable { mutableStateOf("") }
    var manualSecretInput by rememberSaveable { mutableStateOf("") }
    var manualAppsecretInput by rememberSaveable { mutableStateOf("") }
    var copyFeedback by remember { mutableStateOf("") }

    val extractedL1Token = remember(sealedPasteInput) {
        runCatching { GricSealCrypto.extractSealedToken(sealedPasteInput) }.getOrNull()
    }

    if (showQrScanner) {
        QrScannerDialog(
            onQrDecoded = { decoded ->
                showQrScanner = false
                pairInput = decoded
                pairPinInput = ""
                onInspectPairInput(decoded)
            },
            onDismiss = { showQrScanner = false }
        )
    }

    val isBusyOrPolling = uiState.busy || uiState.polling || pairUiState.busy

    Dialog(
        onDismissRequest = { if (!uiState.busy && !pairUiState.busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "GRIC 车联密钥提取与配对",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "端到端 X25519 / PBKDF2 + AES-256-GCM · 零明文落盘",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(enabled = !uiState.busy && !pairUiState.busy, onClick = onDismiss) {
                        Text("关闭")
                    }
                }

                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "当前密钥状态（仅展示状态，绝不回显明文）",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "gricSecret：${if (uiState.hasGricSecret) "已加密保存" else "未配置"}  |  lynkcoAppsecret：${if (uiState.hasLynkcoAppsecret) "已加密保存" else "未配置（可选）"}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = "GitHub PAT：${if (uiState.hasGithubPat) "已加密保存" else "未配置"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (isBusyOrPolling) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (copyFeedback.isNotBlank()) {
                    Text(copyFeedback, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                val combinedStatus = if (selectedTab == 0 && pairUiState.statusMessage.isNotBlank()) {
                    pairUiState.statusMessage
                } else {
                    uiState.statusMessage
                }
                if (combinedStatus.isNotBlank()) {
                    Text(combinedStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                val combinedError = if (selectedTab == 0 && pairUiState.errorMessage.isNotBlank()) {
                    pairUiState.errorMessage
                } else {
                    uiState.errorMessage
                }
                if (combinedError.isNotBlank()) {
                    Text(combinedError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }

                val tabs = listOf("扫码配对", "GitHub 授权", "L1 免 Token", "L2 PAT", "L3 手填")
                ScrollableTabRow(selectedTabIndex = selectedTab, edgePadding = 0.dp) {
                    tabs.forEachIndexed { idx, title ->
                        Tab(
                            selected = selectedTab == idx,
                            onClick = {
                                onClearError()
                                copyFeedback = ""
                                selectedTab = idx
                            },
                            text = { Text(title, maxLines = 1) }
                        )
                    }
                }

                when (selectedTab) {
                    // Tab 0: Scheme 2 — CloudCheck Server / Windows QR Pairing
                    0 -> {
                        Text(
                            text = "免 GitHub 最简方式：在电脑端轻云签桌面版或自部署 Server「管理后台 → 手机端安全配对同步」生成二维码，用手机扫码（或选截图/粘贴令牌）即可安全同步。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                modifier = Modifier.weight(1f),
                                enabled = !pairUiState.busy,
                                onClick = {
                                    onClearError()
                                    showQrScanner = true
                                }
                            ) {
                                Text("扫码 / 选二维码图")
                            }
                            OutlinedButton(
                                enabled = !pairUiState.busy,
                                onClick = {
                                    val clip = clipboard.getText()?.text.orEmpty()
                                    if (clip.isNotBlank()) {
                                        pairInput = clip
                                        pairPinInput = ""
                                        onInspectPairInput(clip)
                                    }
                                }
                            ) {
                                Text("从剪贴板读取")
                            }
                        }
                        OutlinedTextField(
                            value = pairInput,
                            onValueChange = {
                                pairInput = it
                                onInspectPairInput(it)
                            },
                            label = { Text("配对链接或离线密文（ccpair://v1 或 CCPAIR1.）") },
                            minLines = 2,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !pairUiState.busy
                        )

                        when (pairUiState.inputKind) {
                            PairInputKind.ONLINE_URI -> {
                                Button(
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = !pairUiState.busy,
                                    onClick = {
                                        onExecuteOnlinePair(pairUiState.rawToken.ifBlank { pairInput })
                                    }
                                ) {
                                    Text("安全认领并同步密钥（HTTPS 单次有效）")
                                }
                            }
                            PairInputKind.OFFLINE_TOKEN -> {
                                OutlinedTextField(
                                    value = pairPinInput,
                                    onValueChange = { v ->
                                        if (v.length <= 6 && v.all { it.isDigit() }) {
                                            pairPinInput = v
                                        }
                                    },
                                    label = { Text("输入电脑端显示的 6 位数字配对码") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                    visualTransformation = PasswordVisualTransformation(),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = !pairUiState.busy
                                )
                                Button(
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = !pairUiState.busy && pairPinInput.length == 6,
                                    onClick = {
                                        onExecuteOfflinePair(pairUiState.rawToken.ifBlank { pairInput }, pairPinInput)
                                        pairPinInput = ""
                                    }
                                ) {
                                    Text("解密并加密保存")
                                }
                            }
                            else -> Unit
                        }

                        if (pairUiState.syncedKeys.isNotEmpty()) {
                            HorizontalDivider()
                            Text(
                                text = "本次已同步：${pairUiState.syncedKeys.joinToString("、")}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    // Tab 1: Scheme 1 — GitHub App / OAuth Device Flow (Zero-PAT, Auto-Fork, Memory-Only Token)
                    1 -> {
                        Text(
                            text = "免手建 PAT 一键授权：使用 GitHub 官方设备码授权，临时令牌仅驻留内存并在完成后立即销毁（绝不落盘）；若非仓库拥有者将自动 Fork 到您的账号后运行提取。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = oauthClientIdInput,
                            onValueChange = { oauthClientIdInput = it },
                            label = { Text("GitHub App / OAuth Client ID（如 Iv23li...）") },
                            supportingText = { Text("免费注册一个开启 Device Flow 的 GitHub App 即可（无需后端服务器）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !uiState.busy && !uiState.polling
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = repoInput,
                                onValueChange = { repoInput = it },
                                label = { Text("上游仓库 (owner/repo)") },
                                singleLine = true,
                                modifier = Modifier.weight(1.4f),
                                enabled = !uiState.busy && !uiState.polling
                            )
                            OutlinedTextField(
                                value = refInput,
                                onValueChange = { refInput = it },
                                label = { Text("分支") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                enabled = !uiState.busy && !uiState.polling
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                enabled = !uiState.busy && !uiState.polling,
                                onClick = { onSaveOauthClientId(oauthClientIdInput) }
                            ) {
                                Text("保存 Client ID")
                            }
                            if (uiState.polling) {
                                OutlinedButton(
                                    modifier = Modifier.weight(1f),
                                    onClick = onCancelSession
                                ) {
                                    Text("取消并销毁令牌")
                                }
                            } else {
                                Button(
                                    modifier = Modifier.weight(1f),
                                    enabled = !uiState.busy && oauthClientIdInput.trim().length >= 8,
                                    onClick = {
                                        onStartDeviceFlow(
                                            oauthClientIdInput,
                                            repoInput,
                                            refInput,
                                            sysimgApi,
                                            apkVersion
                                        )
                                    }
                                ) {
                                    Text("一键 GitHub 授权并提取")
                                }
                            }
                        }

                        if (uiState.deviceUserCode.isNotBlank()) {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "请在 GitHub 页面输入以下一次性授权码：",
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                    Text(
                                        text = uiState.deviceUserCode,
                                        style = MaterialTheme.typography.headlineSmall,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Button(
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = {
                                            clipboard.setText(AnnotatedString(uiState.deviceUserCode))
                                            copyFeedback = "已复制授权码 ${uiState.deviceUserCode}，正在打开 GitHub..."
                                            val uri = uiState.deviceVerificationUri.ifBlank { "https://github.com/login/device" }
                                            runCatching { uriHandler.openUri(uri) }
                                        }
                                    ) {
                                        Text("复制授权码并打开 GitHub")
                                    }
                                }
                            }
                        }
                        if (uiState.targetRepoResolved.isNotBlank()) {
                            Text(
                                text = "目标运行仓库：${uiState.targetRepoResolved}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (uiState.runUrl.isNotBlank()) {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { runCatching { uriHandler.openUri(uiState.runUrl) } }
                            ) {
                                Text("在浏览器查看工作流运行日志")
                            }
                        }
                    }

                    // Tab 2: L1 Manual Paste (Smart CCSEAL1. Extraction)
                    2 -> {
                        Text(
                            text = "L1 免 Token 模式：在本机生成一次性 X25519 公钥与 Nonce，前往 GitHub Actions 手动运行工作流，支持直接粘贴整行日志或 JSON（自动提取 CCSEAL1. 密文）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = repoInput,
                                onValueChange = { repoInput = it },
                                label = { Text("GitHub 仓库") },
                                singleLine = true,
                                modifier = Modifier.weight(1.4f),
                                enabled = !uiState.busy && !uiState.polling
                            )
                            OutlinedTextField(
                                value = refInput,
                                onValueChange = { refInput = it },
                                label = { Text("分支") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                enabled = !uiState.busy && !uiState.polling
                            )
                        }
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !uiState.busy && !uiState.polling,
                            onClick = {
                                copyFeedback = ""
                                sealedPasteInput = ""
                                onStartManualSession(repoInput, refInput)
                            }
                        ) {
                            Text(
                                if (uiState.sessionState == GricExtractSessionState.AWAITING_PASTE) {
                                    "重新生成一次性公钥与 Nonce"
                                } else {
                                    "生成一次性公钥与 Nonce"
                                }
                            )
                        }

                        if (uiState.sealedPubKey.isNotBlank() && uiState.jobNonce.isNotBlank()) {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "公钥指纹：${uiState.pubKeyFingerprint}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontFamily = FontFamily.Monospace
                                    )
                                    Text(
                                        text = "sealed_pub_key：${uiState.sealedPubKey}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace
                                    )
                                    Text(
                                        text = "job_nonce：${uiState.jobNonce}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                clipboard.setText(AnnotatedString(uiState.sealedPubKey))
                                                copyFeedback = "已复制 sealed_pub_key"
                                            }
                                        ) {
                                            Text("复制公钥")
                                        }
                                        OutlinedButton(
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                clipboard.setText(AnnotatedString(uiState.jobNonce))
                                                copyFeedback = "已复制 job_nonce"
                                            }
                                        ) {
                                            Text("复制 Nonce")
                                        }
                                    }
                                    OutlinedButton(
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = {
                                            runCatching { uriHandler.openUri(uiState.workflowUrl) }
                                        }
                                    ) {
                                        Text("打开 GitHub Actions 工作流页面")
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = sealedPasteInput,
                                onValueChange = { sealedPasteInput = it },
                                label = { Text("粘贴密文 / 日志行 / Artifact JSON（自动识别 CCSEAL1.）") },
                                placeholder = { Text("SEALED_ENVELOPE=CCSEAL1.eyJ2Ijox...") },
                                supportingText = if (extractedL1Token != null) {
                                    { Text("已自动识别有效 CCSEAL1. 信封（${extractedL1Token.length} 字符）", color = MaterialTheme.colorScheme.primary) }
                                } else {
                                    null
                                },
                                minLines = 3,
                                maxLines = 5,
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !uiState.busy
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    modifier = Modifier.weight(1f),
                                    enabled = !uiState.busy && extractedL1Token != null,
                                    onClick = { onUnsealEnvelope(extractedL1Token ?: sealedPasteInput.trim()) }
                                ) {
                                    Text("解密并加密保存")
                                }
                                OutlinedButton(
                                    onClick = {
                                        sealedPasteInput = ""
                                        onCancelSession()
                                    }
                                ) {
                                    Text("销毁会话")
                                }
                            }
                        }
                    }

                    // Tab 3: L2 Fine-Grained PAT Polling
                    3 -> {
                        Text(
                            text = "L2 GitHub PAT 一键提取：输入细粒度 PAT（仅需本仓库 actions:write 权限），自动派发工作流、每 15 秒轮询并下载密文 Artifact 解密入库。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = repoInput,
                                onValueChange = { repoInput = it },
                                label = { Text("GitHub 仓库 (owner/repo)") },
                                singleLine = true,
                                modifier = Modifier.weight(1.4f),
                                enabled = !uiState.busy && !uiState.polling
                            )
                            OutlinedTextField(
                                value = refInput,
                                onValueChange = { refInput = it },
                                label = { Text("分支") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                enabled = !uiState.busy && !uiState.polling
                            )
                        }
                        OutlinedTextField(
                            value = patInput,
                            onValueChange = { patInput = it },
                            label = {
                                Text(
                                    if (uiState.hasGithubPat) {
                                        "GitHub PAT（已加密保存，留空沿用或输入覆盖）"
                                    } else {
                                        "GitHub PAT（仅需 actions:write）"
                                    }
                                )
                            },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !uiState.busy && !uiState.polling
                        )
                        Text("模拟器系统镜像 API", style = MaterialTheme.typography.labelMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("31", "30", "34", "33").forEach { api ->
                                FilterChip(
                                    selected = sysimgApi == api,
                                    enabled = !uiState.busy && !uiState.polling,
                                    onClick = { sysimgApi = api },
                                    label = { Text("API $api") }
                                )
                            }
                        }
                        OutlinedTextField(
                            value = apkVersion,
                            onValueChange = { apkVersion = it },
                            label = { Text("指定 APK 版本（可选，如 4.3.3，留空自动最新）") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !uiState.busy && !uiState.polling
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                enabled = !uiState.busy && !uiState.polling,
                                onClick = {
                                    onSaveGithubConfig(repoInput, refInput, patInput, false)
                                    patInput = ""
                                }
                            ) {
                                Text("保存 GitHub 配置")
                            }
                            if (uiState.hasGithubPat) {
                                OutlinedButton(
                                    enabled = !uiState.busy && !uiState.polling,
                                    onClick = {
                                        patInput = ""
                                        onSaveGithubConfig(repoInput, refInput, "", true)
                                    }
                                ) {
                                    Text("清除 PAT")
                                }
                            }
                        }

                        if (uiState.polling) {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = onCancelSession
                            ) {
                                Text("取消提取并销毁内存私钥")
                            }
                        } else {
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !uiState.busy && (patInput.isNotBlank() || uiState.hasGithubPat),
                                onClick = {
                                    onStartAutoExtract(
                                        repoInput,
                                        refInput,
                                        patInput,
                                        sysimgApi,
                                        apkVersion
                                    )
                                }
                            ) {
                                Text("派发并自动轮询提取")
                            }
                        }

                        if (uiState.runUrl.isNotBlank()) {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { runCatching { uriHandler.openUri(uiState.runUrl) } }
                            ) {
                                Text("在浏览器查看工作流运行日志")
                            }
                        }
                    }

                    // Tab 4: L3 Direct Manual Secret Paste
                    else -> {
                        Text(
                            text = "L3 手动直接粘贴：若您已通过本地工具或其他可信方式获取 gricSecret（及可选 lynkcoAppsecret），可直接粘贴并经 Keystore 加密落盘。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = manualSecretInput,
                            onValueChange = { manualSecretInput = it },
                            label = { Text("gricSecret（8-128 位可见 ASCII）") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = manualAppsecretInput,
                            onValueChange = { manualAppsecretInput = it },
                            label = { Text("lynkcoAppsecret（可选，留空保持原值）") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = manualSecretInput.trim().length >= 8,
                            onClick = {
                                onSaveManualSecrets(manualSecretInput, manualAppsecretInput)
                                manualSecretInput = ""
                                manualAppsecretInput = ""
                            }
                        ) {
                            Text("校验并加密保存密钥")
                        }
                    }
                }

                if (uiState.sessionState == GricExtractSessionState.COMPLETED) {
                    HorizontalDivider()
                    Text(
                        text = buildString {
                            append("提取完成")
                            if (uiState.apkVersion.isNotBlank()) append(" · APK v${uiState.apkVersion}")
                            if (uiState.verifiedBy.isNotBlank()) append(" · 校验：${uiState.verifiedBy}")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}
