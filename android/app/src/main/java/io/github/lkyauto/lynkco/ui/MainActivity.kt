package io.github.lkyauto.lynkco.ui

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.github.lkyauto.lynkco.LynkCoApp
import io.github.lkyauto.lynkco.calibration.WeChatStep
import io.github.lkyauto.lynkco.notify.VehicleNoticeNotifier
import io.github.lkyauto.lynkco.ota.ApkInstaller
import io.github.lkyauto.lynkco.ota.OtaMirrorRegistry
import io.github.lkyauto.lynkco.protocol.LocalCredentialPolicy
import io.github.lkyauto.lynkco.shizuku.ShizukuBridge
import io.github.lkyauto.lynkco.state.AppThemeMode
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.resolveEffectiveFeatures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class SecondaryPage {
    RUN_HISTORY,
    VEHICLE_NOTICES,
    SETTINGS
}

class MainActivity : FragmentActivity() {

    private val viewModel: MainViewModel by viewModels {
        MainViewModel.Factory((application as LynkCoApp).container)
    }

    private var pendingCalibrationStep: WeChatStep = WeChatStep.SELECT_CHAT
    private var openVehicleNotices by mutableStateOf(false)

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshAll()
    }

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            viewModel.importCalibrationImage(pendingCalibrationStep, uri)
        }
    }

    private val pickCarCoverPhotoLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            persistCustomCarCoverSelection(uri)
        }
    }

    private val pickCarCoverGalleryLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.data
            if (uri != null) {
                persistCustomCarCoverSelection(uri)
            }
        }
    }

    private val pickCarCoverDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            persistCustomCarCoverSelection(uri)
        }
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == ShizukuBridge.SHIZUKU_PERMISSION_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                viewModel.setBanner("Shizuku 授权成功")
            } else {
                viewModel.setBanner("Shizuku 授权被拒绝，请重新授权")
            }
            viewModel.refreshAll()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        openVehicleNotices = savedInstanceState == null && intent?.action == VehicleNoticeNotifier.OPEN_INBOX
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermListener) }

        setContent {
            val uiState by viewModel.state.collectAsStateWithLifecycle()
            LynkCoTheme(themeMode = uiState.config.themeMode) {
                MainRoot(
                    uiState = uiState,
                    viewModel = viewModel,
                    openVehicleNotices = openVehicleNotices,
                    onVehicleNoticesOpened = { openVehicleNotices = false },
                    onRequestNotificationPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onPickImageForStep = { step ->
                        pendingCalibrationStep = step
                        pickImageLauncher.launch("image/*")
                    },
                    onPickCustomCarCover = {
                        launchGalleryFirstCarCoverPicker()
                    },
                    onShareZipFile = { runId ->
                        shareDiagnosticZip(runId)
                    },
                    onReadClipboard = { readClipboardText() },
                    onOpenUnknownSourcesSettings = {
                        runCatching {
                            startActivity(ApkInstaller.buildUnknownSourcesSettingsIntent(this@MainActivity))
                        }.onFailure { e ->
                            viewModel.setBanner("打开授权设置失败：${e.message}")
                        }
                    },
                    onInstallApk = { apkFile ->
                        runCatching {
                            startActivity(ApkInstaller.buildInstallApkIntent(this@MainActivity, apkFile))
                        }.onFailure { e ->
                            viewModel.setBanner("唤起系统安装器失败：${e.message}")
                        }
                    },
                    onOpenReleasesPage = {
                        runCatching {
                            startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(OtaMirrorRegistry.RELEASES_PAGE_URL))
                            )
                        }.onFailure { e ->
                            viewModel.setBanner("打开浏览器失败：${e.message}")
                        }
                    },
                    onExitApp = { finishAffinity() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == VehicleNoticeNotifier.OPEN_INBOX) openVehicleNotices = true
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshOnResume()
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermListener) }
        super.onDestroy()
    }

    private fun launchGalleryFirstCarCoverPicker() {
        val photoPickerAvailable = runCatching {
            ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this)
        }.getOrDefault(false)
        val galleryIntent = buildGalleryPickImageIntent()
        val galleryResolvable = runCatching {
            galleryIntent.resolveActivity(packageManager) != null
        }.getOrDefault(false)
        val candidates = resolveCoverPickerOrder(
            photoPickerAvailable = photoPickerAvailable,
            galleryIntentResolvable = galleryResolvable
        )
        var lastError: Throwable? = null
        for (source in candidates) {
            val launched = try {
                when (source) {
                    CoverPickerSource.PHOTO_PICKER ->
                        pickCarCoverPhotoLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    CoverPickerSource.GALLERY_ACTION_PICK ->
                        pickCarCoverGalleryLauncher.launch(galleryIntent)
                    CoverPickerSource.DOCUMENT_FALLBACK ->
                        pickCarCoverDocumentLauncher.launch(arrayOf("image/*"))
                }
                true
            } catch (err: Throwable) {
                lastError = err
                false
            }
            if (launched) return
        }
        viewModel.setBanner("无法唤起系统相册：${lastError?.message ?: "未找到可用图片选择器"}")
    }

    private fun readClipboardText(): String {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        val clip = cm.primaryClip ?: return ""
        if (clip.itemCount <= 0) return ""
        return clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
    }

    private fun persistCustomCarCoverSelection(uri: Uri) {
        lifecycleScope.launch {
            val savedResult = withContext(Dispatchers.IO) {
                val dest = File(filesDir, "custom_car_cover_${System.currentTimeMillis()}.jpg")
                var tempCopy: File? = null
                try {
                    val decoded = decodeNormalizedCoverBitmap(
                        uri = uri,
                        maxWidth = 1600,
                        maxHeight = 900,
                        onCreateTempCopy = { tmp -> tempCopy = tmp }
                    ) ?: error("无法解码所选图片，请更换 JPG/PNG/WebP 图片重试")

                    try {
                        dest.outputStream().use { out ->
                            val compressed = decoded.compress(Bitmap.CompressFormat.JPEG, 90, out)
                            if (!compressed) {
                                error("封面图片编码保存失败")
                            }
                        }
                    } finally {
                        if (!decoded.isRecycled) decoded.recycle()
                    }
                    if (!dest.isFile || dest.length() <= 0L) {
                        error("保存后的封面文件为空")
                    }
                    filesDir.listFiles()
                        ?.filter { it.name.startsWith("custom_car_cover_") && it != dest }
                        ?.forEach { runCatching { it.delete() } }
                    Result.success(Uri.fromFile(dest).toString())
                } catch (ce: CancellationException) {
                    runCatching { if (dest.exists()) dest.delete() }
                    throw ce
                } catch (err: Throwable) {
                    runCatching { if (dest.exists()) dest.delete() }
                    Result.failure(err)
                } finally {
                    tempCopy?.let { runCatching { if (it.exists()) it.delete() } }
                }
            }
            savedResult
                .onSuccess { localUri ->
                    viewModel.setCustomCarCoverUri(localUri)
                    viewModel.setBanner("已应用爱车自定义封面")
                }
                .onFailure { err ->
                    viewModel.setBanner("封面图片读取失败：${err.message ?: "未知错误"}")
                }
        }
    }

    private fun decodeNormalizedCoverBitmap(
        uri: Uri,
        maxWidth: Int,
        maxHeight: Int,
        onCreateTempCopy: (File) -> Unit
    ): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val fromDecoder = runCatching {
                val source = ImageDecoder.createSource(contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val srcW = info.size.width
                    val srcH = info.size.height
                    if (srcW > 0 && srcH > 0) {
                        val scale = min(
                            1f,
                            min(maxWidth.toFloat() / srcW.toFloat(), maxHeight.toFloat() / srcH.toFloat())
                        )
                        val targetW = max(1, (srcW * scale).roundToInt())
                        val targetH = max(1, (srcH * scale).roundToInt())
                        if (targetW < srcW || targetH < srcH) {
                            decoder.setTargetSize(targetW, targetH)
                        }
                    }
                }
            }.getOrNull()
            if (fromDecoder != null) {
                return fromDecoder
            }
        }
        // Fallback: copy content URI once to a temp file, then decode + EXIF-rotate via BitmapFactory
        val tmp = File(cacheDir, "cover_import_${System.currentTimeMillis()}.tmp")
        onCreateTempCopy(tmp)
        val input = contentResolver.openInputStream(uri) ?: error("无法读取所选图片")
        input.use { stream ->
            tmp.outputStream().use { out ->
                val buffer = ByteArray(16 * 1024)
                var totalBytes = 0L
                val maxBytes = 20 * 1024 * 1024L
                while (true) {
                    val read = stream.read(buffer)
                    if (read == -1) break
                    totalBytes += read
                    if (totalBytes > maxBytes) {
                        error("图片文件超过 20 MB 上限")
                    }
                    out.write(buffer, 0, read)
                }
            }
        }
        return decodeNormalizedCoverFromFile(tmp, maxWidth, maxHeight)
    }

    private fun decodeNormalizedCoverFromFile(
        file: File,
        maxWidth: Int,
        maxHeight: Int
    ): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
        val srcW = boundsOpts.outWidth
        val srcH = boundsOpts.outHeight
        if (srcW <= 0 || srcH <= 0) return null
        var sampleSize = 1
        while ((srcW / (sampleSize * 2)) >= maxWidth || (srcH / (sampleSize * 2)) >= maxHeight) {
            sampleSize *= 2
        }
        val exifOrientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
        val rotateDeg = when (exifOrientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        val oriented = if (rotateDeg != 0f) {
            val matrix = Matrix().apply { postRotate(rotateDeg) }
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (rotated !== decoded) decoded.recycle()
            rotated
        } else {
            decoded
        }
        val scale = min(
            1f,
            min(maxWidth.toFloat() / oriented.width.toFloat(), maxHeight.toFloat() / oriented.height.toFloat())
        )
        return if (scale < 1f) {
            val tw = max(1, (oriented.width * scale).roundToInt())
            val th = max(1, (oriented.height * scale).roundToInt())
            val scaled = Bitmap.createScaledBitmap(oriented, tw, th, true)
            if (scaled !== oriented) oriented.recycle()
            scaled
        } else {
            oriented
        }
    }

    private fun shareDiagnosticZip(runId: String) {
        lifecycleScope.launch {
            runCatching {
                val zipFile = viewModel.exportDiagnosticZip(runId)
                val uri = FileProvider.getUriForFile(
                    this@MainActivity,
                    "${packageName}.fileprovider",
                    zipFile
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "领克自动签到脱敏诊断包 ($runId)")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "导出脱敏诊断包"))
            }.onFailure { e ->
                viewModel.setBanner("导出诊断包失败：${e.message}")
            }
        }
    }
}

@Composable
private fun MainRoot(
    uiState: UiState,
    viewModel: MainViewModel,
    openVehicleNotices: Boolean,
    onVehicleNoticesOpened: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onPickImageForStep: (WeChatStep) -> Unit,
    onPickCustomCarCover: () -> Unit,
    onShareZipFile: (String) -> Unit,
    onReadClipboard: () -> String,
    onOpenUnknownSourcesSettings: () -> Unit,
    onInstallApk: (File) -> Unit,
    onOpenReleasesPage: () -> Unit,
    onExitApp: () -> Unit
) {
    val colors = MistTheme.colors
    val vehicleState by viewModel.vehicleState.collectAsStateWithLifecycle()
    val remoteControlState by viewModel.remoteControlState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var selectedTab by rememberSaveable { mutableStateOf(MainDockTab.CAR) }
    var showOrbMenuSheet by rememberSaveable { mutableStateOf(false) }
    var secondaryPage by rememberSaveable { mutableStateOf<SecondaryPage?>(null) }
    var showQrScanner by rememberSaveable { mutableStateOf(false) }
    var showShizukuGuide by rememberSaveable { mutableStateOf(false) }
    var showRulesEditor by rememberSaveable { mutableStateOf(false) }
    var showCalibrationScreen by rememberSaveable { mutableStateOf(false) }
    var showGricExtractDialog by rememberSaveable { mutableStateOf(false) }
    var showColdSplash by remember { mutableStateOf(viewModel.shouldShowColdSplash()) }

    LaunchedEffect(openVehicleNotices) {
        if (openVehicleNotices) {
            showOrbMenuSheet = false
            selectedTab = MainDockTab.SERVICE
            secondaryPage = SecondaryPage.VEHICLE_NOTICES
            onVehicleNoticesOpened()
        }
    }

    val features = remember(uiState.config) { resolveEffectiveFeatures(uiState.config) }
    LaunchedEffect(uiState.configLoaded, uiState.config.vehicleNoticePushSince, features.gric,
        uiState.config.cloudVaultToken, uiState.config.upgradeConsentDeclined, uiState.config.legalConsentVersion) {
        if (uiState.configLoaded) viewModel.syncVehicleNoticeService(uiState.config)
    }
    val dockTabs = remember(features) {
        resolveDockTabs(
            gricEnabled = features.gric,
            remoteControlEnabled = features.remoteControl,
            serviceEnabled = features.service
        )
    }
    val activeDockTab = remember(selectedTab, dockTabs) {
        resolveActiveDockTab(selectedTab, dockTabs)
    }

    LaunchedEffect(uiState.configLoaded, activeDockTab) {
        if (uiState.configLoaded && selectedTab != activeDockTab) {
            selectedTab = activeDockTab
        }
    }

    LaunchedEffect(uiState.statusBanner) {
        if (uiState.statusBanner.isNotBlank()) {
            scope.launch {
                snackbarHostState.showSnackbar(uiState.statusBanner)
                viewModel.clearBanner()
            }
        }
    }

    val showUpgradeLegalGate = LegalConsentContent.needsUpgradeLegalGate(uiState.config)
    val showOnboarding = LegalConsentContent.needsOnboarding(uiState.config, uiState.showOnboardingOverride)
    val showFullScreenOverlay = uiState.showLegalViewer ||
        showUpgradeLegalGate ||
        showOnboarding ||
        showRulesEditor ||
        showCalibrationScreen ||
        secondaryPage != null

    BackHandler(enabled = showOrbMenuSheet) {
        showOrbMenuSheet = false
    }
    BackHandler(enabled = secondaryPage != null && !showRulesEditor && !uiState.showLegalViewer && !showOrbMenuSheet) {
        secondaryPage = null
    }
    BackHandler(enabled = showCalibrationScreen && !showRulesEditor && !uiState.showLegalViewer) {
        showCalibrationScreen = false
    }
    BackHandler(enabled = showRulesEditor && !uiState.showLegalViewer) {
        showRulesEditor = false
    }

    // OTA Update Dialog
    val dialogManifest = uiState.otaState.availableUpdate
    if (uiState.otaState.showDialog && dialogManifest != null && !showUpgradeLegalGate && !showOnboarding) {
        OtaUpdateDialog(
            otaState = uiState.otaState,
            manifest = dialogManifest,
            onDismiss = { viewModel.closeOtaDialog() },
            onStartDownload = { viewModel.startOtaDownload(it) },
            onCancelDownload = { viewModel.cancelOtaDownload() },
            onOpenUnknownSourcesSettings = onOpenUnknownSourcesSettings,
            onInstallApk = onInstallApk,
            onOpenReleasesPage = onOpenReleasesPage
        )
    }

    // Existing GRIC Extract / Offline Pair Dialog
    if (showGricExtractDialog) {
        GricExtractDialog(
            controller = viewModel.gricExtractController,
            mobilePairController = viewModel.mobilePairController,
            onDismiss = {
                showGricExtractDialog = false
                viewModel.refreshAll()
            }
        )
    }

    // Shizuku 5-Step Real-Time Probe Sheet
    if (showShizukuGuide) {
        ShizukuGuideSheet(
            viewModel = viewModel,
            onDismiss = {
                showShizukuGuide = false
                viewModel.refreshAll()
            }
        )
    }

    // QR Scanner Dialog (`cclink://v1` zero-kickout link + legacy `ccpair://v1` / `CCPAIR1.`)
    if (showQrScanner) {
        QrScannerDialog(
            onQrDecoded = { rawQr ->
                showQrScanner = false
                viewModel.handleScannedQrPayload(
                    rawQr = rawQr,
                    onNeedOfflinePairDialog = { showGricExtractDialog = true }
                )
            },
            onDismiss = { showQrScanner = false }
        )
    }

    // Legacy Local Credentials Wipe-or-Freeze Prompt on `cclink://v1` Bind
    if (uiState.pendingCloudBindLink != null) {
        CloudBindCredentialPolicyDialog(
            serverUrl = uiState.pendingCloudBindLink.baseUrl,
            onChoosePolicy = { policy -> viewModel.confirmPendingCloudBind(policy) },
            onCancel = { viewModel.cancelPendingCloudBind() }
        )
    }

    // `SessionRevoked` In-App Password Reauth Dialog
    if (uiState.cloudSessionRevokedMessage.isNotBlank() &&
        uiState.config.connectionMode == ConnectionMode.CLOUD_LINKED &&
        !showUpgradeLegalGate &&
        !showOnboarding
    ) {
        CloudSessionRevokedReauthDialog(
            message = uiState.cloudSessionRevokedMessage,
            initialIdentifier = uiState.config.cloudAccountLabel,
            busy = uiState.cloudBusy,
            onSubmitReauth = { id, pwd -> viewModel.submitCloudReauth(id, pwd) },
            onScanNewQr = {
                viewModel.dismissCloudSessionRevoked()
                showQrScanner = true
            },
            onSwitchStandalone = { viewModel.switchToStandaloneLocal() },
            onDismiss = { viewModel.dismissCloudSessionRevoked() }
        )
    }

    // `VaultLocked` In-App Password Unlock Dialog
    if (uiState.cloudVaultLockedMessage.isNotBlank() &&
        uiState.cloudSessionRevokedMessage.isBlank() &&
        uiState.config.connectionMode == ConnectionMode.CLOUD_LINKED &&
        !showUpgradeLegalGate &&
        !showOnboarding
    ) {
        CloudVaultUnlockDialog(
            message = uiState.cloudVaultLockedMessage,
            busy = uiState.cloudBusy,
            onSubmitUnlock = { pwd -> viewModel.submitCloudVaultUnlock(pwd) },
            onDismiss = { viewModel.dismissCloudVaultLocked() }
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // 1. Flowing Mist Studio Silk Ribbon Backdrop
        MistSilkBackground(modifier = Modifier.fillMaxSize())

        // 2. Primary Viewport / Fullscreen Secondary Overlays
        when {
            uiState.showLegalViewer -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                LegalConsentScreen(
                    isUpgradeGate = false,
                    readOnly = true,
                    acceptedAtIso = uiState.config.legalConsentAcceptedAtIso,
                    onCloseReadOnly = { viewModel.closeLegalViewer() }
                )
            }

            showUpgradeLegalGate -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                LegalConsentScreen(
                    isUpgradeGate = true,
                    readOnly = false,
                    onAccept = { viewModel.acceptLegalConsent() },
                    onDeclineExit = {
                        viewModel.declineUpgradeLegalConsent()
                        onExitApp()
                    }
                )
            }

            showOnboarding -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                OnboardingFlow(
                    uiState = uiState,
                    viewModel = viewModel,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                    onOpenCalibration = {
                        viewModel.finishOnboarding()
                        showCalibrationScreen = true
                    },
                    onOpenGricExtract = { showGricExtractDialog = true },
                    onReadClipboard = onReadClipboard,
                    onExitApp = onExitApp,
                    onCompleted = { viewModel.finishOnboarding() }
                )
            }

            showRulesEditor -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                RulesEditorScreen(
                    uiState = uiState,
                    viewModel = viewModel,
                    onBack = { showRulesEditor = false }
                )
            }

            showCalibrationScreen -> SecondaryFullscreenWrapper(
                title = "微信分享 4 点标定",
                onBack = { showCalibrationScreen = false }
            ) {
                CalibrationScreen(
                    uiState = uiState,
                    viewModel = viewModel,
                    onPickImageForStep = onPickImageForStep
                )
            }

            secondaryPage == SecondaryPage.VEHICLE_NOTICES -> SecondaryFullscreenWrapper(
                title = "通知",
                onBack = { secondaryPage = null }
            ) {
                VehicleNoticesScreen(uiState, viewModel, onRequestNotificationPermission)
            }

            secondaryPage == SecondaryPage.RUN_HISTORY -> SecondaryFullscreenWrapper(
                title = "执行日志与诊断",
                onBack = { secondaryPage = null }
            ) {
                RunHistoryScreen(
                    uiState = uiState,
                    viewModel = viewModel,
                    onExportDiagnosticZip = onShareZipFile
                )
            }

            secondaryPage == SecondaryPage.SETTINGS -> SecondaryFullscreenWrapper(
                title = "设置中心",
                onBack = { secondaryPage = null }
            ) {
                SettingsScreen(
                    uiState = uiState,
                    viewModel = viewModel,
                    onOpenRulesEditor = { showRulesEditor = true },
                    onOpenGricExtract = { showGricExtractDialog = true },
                    onReadClipboard = onReadClipboard,
                    onOpenQrScanner = { showQrScanner = true },
                    onOpenShizukuGuide = { showShizukuGuide = true },
                    onPickCustomCarCover = onPickCustomCarCover
                )
            }

            else -> {
                when (activeDockTab) {
                    MainDockTab.CAR -> CarHomeScreen(
                        uiState = uiState,
                        vehicleState = vehicleState,
                        rcState = remoteControlState,
                        viewModel = viewModel,
                        onNavigateTab = { tab -> selectedTab = tab },
                        onOpenNotices = { secondaryPage = SecondaryPage.VEHICLE_NOTICES }
                    )
                    MainDockTab.CONTROL -> RemoteControlScreen(
                        uiState = uiState,
                        rcState = remoteControlState,
                        vehicleState = vehicleState,
                        viewModel = viewModel,
                        onOpenGricExtract = { showGricExtractDialog = true }
                    )
                    MainDockTab.TRIP -> TripAndGuardScreen(
                        uiState = uiState,
                        vehicleState = vehicleState,
                        viewModel = viewModel,
                        onOpenGricExtract = { showGricExtractDialog = true }
                    )
                    MainDockTab.SERVICE -> ServiceHubScreen(
                        uiState = uiState,
                        vehicleState = vehicleState,
                        viewModel = viewModel,
                        onOpenNotices = { secondaryPage = SecondaryPage.VEHICLE_NOTICES },
                        onNavigateCalibration = { showCalibrationScreen = true }
                    )
                }
            }
        }

        // 3. Split Liquid-Glass Floating Dock (Reference Image 4)
        if (!showFullScreenOverlay && !showOrbMenuSheet) {
            LiquidGlassDock(
                tabs = dockTabs,
                activeTab = activeDockTab,
                onSelectTab = { tab -> selectedTab = tab },
                onOpenMenuSheet = { showOrbMenuSheet = true },
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }

        // 4. Detached Right Glass Orb Bottom Sheet
        AnimatedVisibility(
            visible = showOrbMenuSheet && !showFullScreenOverlay,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            LiquidGlassOrbMenuSheet(
                themeMode = uiState.config.themeMode,
                connectionMode = uiState.config.connectionMode,
                onOpenLogs = {
                    showOrbMenuSheet = false
                    secondaryPage = SecondaryPage.RUN_HISTORY
                },
                onOpenSettings = {
                    showOrbMenuSheet = false
                    secondaryPage = SecondaryPage.SETTINGS
                },
                onOpenQrScanner = {
                    showOrbMenuSheet = false
                    showQrScanner = true
                },
                onSelectThemeMode = { mode -> viewModel.setThemeMode(mode) },
                onDismiss = { showOrbMenuSheet = false }
            )
        }

        // 5. Floating Mist Studio Snackbar Host (anchored cleanly above floating Dock)
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 104.dp, start = 20.dp, end = 20.dp)
        ) { data ->
            Snackbar(
                snackbarData = data,
                shape = RoundedCornerShape(18.dp),
                containerColor = colors.ink,
                contentColor = colors.bgHi
            )
        }

        // 6. Cold-Launch-Only 2.75s Pure Vector Splash Overlay
        if (showColdSplash && !showUpgradeLegalGate && !showOnboarding) {
            VectorSplashOverlay(
                onFinished = {
                    viewModel.markColdSplashFinished()
                    showColdSplash = false
                },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
private fun SecondaryFullscreenWrapper(
    title: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit
) {
    val colors = MistTheme.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onBack)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = "‹ 返回",
                    color = colors.ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Text(
                text = title,
                color = colors.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.width(48.dp))
        }
        HorizontalDivider(thickness = 1.dp, color = colors.line)
        Box(modifier = Modifier.weight(1f)) {
            content()
        }
    }
}

@Composable
private fun LiquidGlassOrbMenuSheet(
    themeMode: AppThemeMode,
    connectionMode: ConnectionMode,
    onOpenLogs: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenQrScanner: () -> Unit,
    onSelectThemeMode: (AppThemeMode) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MistTheme.colors
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(androidx.compose.ui.graphics.Color(0x380F172A))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            ),
        contentAlignment = Alignment.BottomCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(colors.bgHi)
                .border(1.dp, colors.glassEdge, RoundedCornerShape(28.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            // Top drag indicator pill
            Box(
                modifier = Modifier
                    .width(36.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(colors.lineStrong)
                    .align(Alignment.CenterHorizontally)
            )
            Spacer(modifier = Modifier.height(8.dp))

            OrbMenuRow(
                title = "执行日志与诊断",
                subtitle = "二级页 ›",
                onClick = onOpenLogs
            )
            OrbMenuRow(
                title = "设置中心",
                subtitle = if (connectionMode == ConnectionMode.CLOUD_LINKED) "云端零顶号 / 推送 / 安全 ›" else "单机模式 / 推送 / 安全 ›",
                onClick = onOpenSettings
            )
            OrbMenuRow(
                title = "扫码绑定 / 同步",
                subtitle = "cclink 零顶号联动 / 密钥配对 ›",
                onClick = onOpenQrScanner
            )

            HorizontalDivider(
                thickness = 1.dp,
                color = colors.line,
                modifier = Modifier.padding(vertical = 6.dp)
            )

            // Theme selector row (SYSTEM / LIGHT / DARK)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "深浅色外观",
                    color = colors.ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        AppThemeMode.SYSTEM to "跟随系统",
                        AppThemeMode.LIGHT to "素笺浅色",
                        AppThemeMode.DARK to "暗岩深色"
                    ).forEach { (mode, label) ->
                        val active = themeMode == mode
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (active) colors.activePill else colors.glassSolid)
                                .border(1.dp, colors.line, CircleShape)
                                .clickable(role = Role.RadioButton) { onSelectThemeMode(mode) }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = label,
                                color = if (active) colors.activeInk else colors.muted,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .clip(CircleShape)
                    .background(colors.line)
                    .clickable(role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "收起",
                    color = colors.muted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun OrbMenuRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    val colors = MistTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            color = colors.ink,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = subtitle,
            color = colors.muted,
            fontSize = 12.sp
        )
    }
}

@Composable
private fun CloudBindCredentialPolicyDialog(
    serverUrl: String,
    onChoosePolicy: (LocalCredentialPolicy) -> Unit,
    onCancel: () -> Unit
) {
    val colors = MistTheme.colors
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = colors.sheetBg,
        titleContentColor = colors.ink,
        textContentColor = colors.text,
        title = {
            Text(
                text = "切换至云端零顶号联动",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "目标服务器：$serverUrl\n\n绑定后本机全部 3 项定时闹钟与后台常驻服务将立即停止，避免与云端争抢会话导致顶号。检测到本机存有原单机领克凭据，请选择处理方式：",
                    fontSize = 13.sp,
                    color = colors.muted,
                    lineHeight = 19.sp
                )
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.ink,
                        contentColor = colors.bgHi
                    ),
                    onClick = { onChoosePolicy(LocalCredentialPolicy.FREEZE) }
                ) {
                    Text("冻结保留旧凭据（切回单机免重登）", fontSize = 12.sp)
                }
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onChoosePolicy(LocalCredentialPolicy.WIPE) }
                ) {
                    Text("彻底清空本机旧凭据并绑定", fontSize = 12.sp, color = colors.tail)
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("取消", color = colors.muted)
            }
        }
    )
}

@Composable
private fun CloudSessionRevokedReauthDialog(
    message: String,
    initialIdentifier: String,
    busy: Boolean,
    onSubmitReauth: (String, String) -> Unit,
    onScanNewQr: () -> Unit,
    onSwitchStandalone: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MistTheme.colors
    var identifier by remember(initialIdentifier) { mutableStateOf(initialIdentifier) }
    var password by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.sheetBg,
        titleContentColor = colors.ink,
        textContentColor = colors.text,
        title = {
            Text(
                text = "云端联动会话需重新验证",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = message,
                    fontSize = 13.sp,
                    color = colors.muted,
                    lineHeight = 19.sp
                )
                OutlinedTextField(
                    value = identifier,
                    onValueChange = { identifier = it },
                    label = { Text("站内账号 / 标识", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("轻云签站内管理密码", fontSize = 12.sp) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(onClick = onScanNewQr, enabled = !busy) {
                        Text("扫码重绑", fontSize = 12.sp, color = colors.ink)
                    }
                    TextButton(onClick = onSwitchStandalone, enabled = !busy) {
                        Text("切回单机模式", fontSize = 12.sp, color = colors.muted)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && identifier.isNotBlank() && password.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.ink,
                    contentColor = colors.bgHi
                ),
                onClick = { onSubmitReauth(identifier, password) }
            ) {
                Text(if (busy) "验证中…" else "重新认证", fontSize = 13.sp)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text("稍后", color = colors.muted)
            }
        }
    )
}

@Composable
private fun CloudVaultUnlockDialog(
    message: String,
    busy: Boolean,
    onSubmitUnlock: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MistTheme.colors
    var password by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.sheetBg,
        titleContentColor = colors.ink,
        textContentColor = colors.text,
        title = {
            Text(
                text = "解锁端到端个人隐私库",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = message,
                    fontSize = 13.sp,
                    color = colors.muted,
                    lineHeight = 19.sp
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("轻云签站内管理密码", fontSize = 12.sp) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && password.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.ink,
                    contentColor = colors.bgHi
                ),
                onClick = { onSubmitUnlock(password) }
            ) {
                Text(if (busy) "解锁中…" else "解锁隐私库", fontSize = 13.sp)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text("取消", color = colors.muted)
            }
        }
    )
}
