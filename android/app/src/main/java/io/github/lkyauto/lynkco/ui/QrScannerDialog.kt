package io.github.lkyauto.lynkco.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.lkyauto.lynkco.protocol.MobileLinkCrypto
import io.github.lkyauto.lynkco.protocol.MobilePairCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class ScannedQrKind(val badgeLabel: String) {
    CLOUD_LINK("cclink://v1 云端零顶号联动"),
    ONLINE_PAIR("ccpair://v1 在线密钥同步"),
    OFFLINE_PAIR("CCPAIR1. 离线 6 位配对码"),
    UNKNOWN("未识别二维码")
}

fun classifyScannedQrPayload(raw: String): ScannedQrKind {
    val cleaned = raw.trim()
    if (cleaned.isEmpty()) return ScannedQrKind.UNKNOWN
    return when {
        MobileLinkCrypto.looksLikeLinkUri(cleaned) -> ScannedQrKind.CLOUD_LINK
        MobilePairCrypto.looksLikeOnlinePairingUri(cleaned) -> ScannedQrKind.ONLINE_PAIR
        MobilePairCrypto.looksLikeOfflinePairingToken(cleaned) -> ScannedQrKind.OFFLINE_PAIR
        else -> ScannedQrKind.UNKNOWN
    }
}

@Composable
fun QrScannerDialog(
    onQrDecoded: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MistTheme.colors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val delivered = remember { AtomicBoolean(false) }

    var hasCameraPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var statusText by remember {
        mutableStateOf(
            if (hasCameraPerm) {
                "将二维码置于取景框内，自动识别端云零顶号联动或密钥配对"
            } else {
                "需要相机权限实时扫码，也可直接从相册选截图或从剪贴板识别"
            }
        )
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPerm = granted
        statusText = if (granted) {
            "将二维码置于取景框内，自动识别端云零顶号联动或密钥配对"
        } else {
            "未授予相机权限，您仍可点击「从相册选二维码图片」或「剪贴板识别」"
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        statusText = "正在解析图片中的二维码…"
        scope.launch {
            val decoded = withContext(Dispatchers.IO) {
                runCatching {
                    val maxDim = 2048
                    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream, null, boundsOpts)
                    } ?: return@runCatching null
                    val srcW = boundsOpts.outWidth
                    val srcH = boundsOpts.outHeight
                    if (srcW <= 0 || srcH <= 0) return@runCatching null
                    var sampleSize = 1
                    while ((srcW / sampleSize) > maxDim || (srcH / sampleSize) > maxDim) {
                        sampleSize *= 2
                    }
                    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val bmp = BitmapFactory.decodeStream(stream, null, decodeOpts) ?: return@use null
                        try {
                            MobilePairCrypto.decodeQrFromBitmap(bmp)
                        } finally {
                            bmp.recycle()
                        }
                    }
                }.getOrNull()
            }
            if (!decoded.isNullOrBlank()) {
                val kind = classifyScannedQrPayload(decoded)
                if (kind != ScannedQrKind.UNKNOWN) {
                    if (delivered.compareAndSet(false, true)) {
                        onQrDecoded(decoded.trim())
                    }
                } else {
                    statusText = "该图片二维码非轻云签协议（支持 cclink://v1、ccpair://v1 或 CCPAIR1.）"
                }
            } else {
                statusText = "未在该图片中识别到二维码，请换一张清晰截图后重试"
            }
        }
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPerm) {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) {
        onDispose {
            analysisExecutor.shutdownNow()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .border(1.dp, colors.glassEdge, RoundedCornerShape(24.dp)),
            shape = RoundedCornerShape(24.dp),
            color = colors.sheetBg
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "扫码绑定与密钥同步",
                            color = colors.ink,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "同时兼容 cclink://v1（零顶号联动）· ccpair://v1（在线密钥）· CCPAIR1.（离线 6 位码）",
                            color = colors.muted,
                            fontSize = 11.sp,
                            lineHeight = 16.sp
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onDismiss)
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(text = "取消", color = colors.muted, fontSize = 12.sp)
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(colors.bgLo)
                        .border(1.dp, colors.line, RoundedCornerShape(18.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    if (hasCameraPerm) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                val previewView = PreviewView(ctx)
                                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                                cameraProviderFuture.addListener({
                                    val cameraProvider = runCatching { cameraProviderFuture.get() }.getOrNull()
                                        ?: run {
                                            statusText = "无法初始化相机，请改用「从相册选二维码图片」"
                                            return@addListener
                                        }
                                    val preview = Preview.Builder().build().also {
                                        it.setSurfaceProvider(previewView.surfaceProvider)
                                    }
                                    val analysis = ImageAnalysis.Builder()
                                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                        .build()
                                    analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                                        try {
                                            if (delivered.get()) return@setAnalyzer
                                            val plane = imageProxy.planes.firstOrNull() ?: return@setAnalyzer
                                            val buf = plane.buffer
                                            val bytes = ByteArray(buf.remaining())
                                            buf.get(bytes)
                                            val decoded = MobilePairCrypto.decodeQrFromYuvPlane(
                                                yData = bytes,
                                                width = imageProxy.width,
                                                height = imageProxy.height,
                                                rowStride = plane.rowStride
                                            )
                                            if (!decoded.isNullOrBlank()) {
                                                val kind = classifyScannedQrPayload(decoded)
                                                if (kind != ScannedQrKind.UNKNOWN) {
                                                    if (delivered.compareAndSet(false, true)) {
                                                        ContextCompat.getMainExecutor(ctx).execute {
                                                            onQrDecoded(decoded.trim())
                                                        }
                                                    }
                                                } else {
                                                    ContextCompat.getMainExecutor(ctx).execute {
                                                        statusText = "扫到非轻云签二维码，请对准 cclink://v1、ccpair://v1 或 CCPAIR1. 二维码"
                                                    }
                                                }
                                            }
                                        } finally {
                                            imageProxy.close()
                                        }
                                    }
                                    runCatching {
                                        cameraProvider.unbindAll()
                                        cameraProvider.bindToLifecycle(
                                            lifecycleOwner,
                                            CameraSelector.DEFAULT_BACK_CAMERA,
                                            preview,
                                            analysis
                                        )
                                    }.onFailure {
                                        statusText = "相机启动失败，请改用「从相册选二维码图片」"
                                    }
                                }, ContextCompat.getMainExecutor(ctx))
                                previewView
                            }
                        )
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(16.dp)
                        ) {
                            Text(
                                text = "未启用相机预览",
                                color = colors.ink,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(colors.ink)
                                    .clickable(role = Role.Button) {
                                        permLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                    .padding(horizontal = 18.dp, vertical = 9.dp)
                            ) {
                                Text(
                                    text = "授权相机扫码",
                                    color = colors.bgHi,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                // Supported formats monospace legend strip
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("cclink://v1", "ccpair://v1", "CCPAIR1.").forEach { tag ->
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(colors.glassSolid)
                                .border(1.dp, colors.line, CircleShape)
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text(
                                text = tag,
                                color = colors.muted,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }

                Text(
                    text = statusText,
                    color = colors.muted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(CircleShape)
                            .background(colors.ink)
                            .clickable(role = Role.Button) { galleryLauncher.launch("image/*") },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "从相册选二维码",
                            color = colors.bgHi,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(CircleShape)
                            .background(colors.glassSolid)
                            .border(1.dp, colors.line, CircleShape)
                            .clickable(role = Role.Button) {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val rawClip = cm?.primaryClip
                                    ?.takeIf { it.itemCount > 0 }
                                    ?.getItemAt(0)
                                    ?.coerceToText(context)
                                    ?.toString()
                                    ?.trim()
                                    .orEmpty()
                                val kind = classifyScannedQrPayload(rawClip)
                                if (kind != ScannedQrKind.UNKNOWN) {
                                    if (delivered.compareAndSet(false, true)) {
                                        onQrDecoded(rawClip)
                                    }
                                } else {
                                    statusText = if (rawClip.isEmpty()) {
                                        "剪贴板为空，请先复制 cclink://v1、ccpair://v1 或 CCPAIR1. 内容"
                                    } else {
                                        "剪贴板未识别到支持的联动链接或配对码"
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "从剪贴板识别",
                            color = colors.ink,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }
    }
}
