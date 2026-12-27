package io.github.lkyauto.lynkco.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.lkyauto.lynkco.protocol.GricStatusParser
import io.github.lkyauto.lynkco.protocol.SentinelMediaItem
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

@Composable
fun SentinelVideoDialog(
    item: SentinelMediaItem,
    initialModeVideo: Boolean = item.videoUrl.isNotBlank(),
    onDismiss: () -> Unit
) {
    val safeImgUrl = remember(item.imgUrl) { GricStatusParser.safeHttpsUrl(item.imgUrl) }
    val safeVideoUrl = remember(item.videoUrl) { GricStatusParser.safeHttpsUrl(item.videoUrl) }

    var showVideo by remember(item, initialModeVideo) {
        mutableStateOf(
            when {
                initialModeVideo && safeVideoUrl.isNotEmpty() -> true
                safeImgUrl.isNotEmpty() -> false
                safeVideoUrl.isNotEmpty() -> true
                else -> false
            }
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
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
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.title.ifBlank { item.tag.ifBlank { "哨兵影像" } },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        val meta = listOf(item.tag, item.timeText).filter { it.isNotBlank() }.joinToString(" · ")
                        if (meta.isNotEmpty()) {
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    TextButton(onClick = onDismiss) {
                        Text("关闭")
                    }
                }

                if (safeImgUrl.isNotEmpty() && safeVideoUrl.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !showVideo,
                            onClick = { showVideo = false },
                            label = { Text("查看图片") }
                        )
                        FilterChip(
                            selected = showVideo,
                            onClick = { showVideo = true },
                            label = { Text("应用内播放录像") }
                        )
                    }
                }

                if (showVideo) {
                    if (safeVideoUrl.isEmpty()) {
                        Text(
                            text = "视频地址未通过 HTTPS 安全校验或为空，已阻止播放。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else {
                        InAppSentinelVideoPlayer(videoUrl = safeVideoUrl)
                    }
                } else {
                    if (safeImgUrl.isEmpty()) {
                        Text(
                            text = "暂无可通过 HTTPS 加载的图片地址。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        InAppSentinelImageViewer(imageUrl = safeImgUrl)
                    }
                }
            }
        }
    }
}

@Composable
private fun InAppSentinelImageViewer(imageUrl: String) {
    var retryKey by remember(imageUrl) { mutableIntStateOf(0) }
    var loading by remember(imageUrl, retryKey) { mutableStateOf(true) }
    var errorMsg by remember(imageUrl, retryKey) { mutableStateOf("") }
    var bitmap by remember(imageUrl, retryKey) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(imageUrl, retryKey) {
        loading = true
        errorMsg = ""
        bitmap = null
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val conn = (URL(imageUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 15_000
                    instanceFollowRedirects = false
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        error("HTTP $code")
                    }
                    val bytes = conn.inputStream.use { input ->
                        val buffer = ByteArray(16 * 1024)
                        val out = java.io.ByteArrayOutputStream()
                        var total = 0
                        while (true) {
                            val n = input.read(buffer)
                            if (n <= 0) break
                            total += n
                            if (total > 12 * 1024 * 1024) error("图片体积超过 12 MB 安全上限")
                            out.write(buffer, 0, n)
                        }
                        out.toByteArray()
                    }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: error("无法解码图片数据")
                } finally {
                    conn.disconnect()
                }
            }
        }
        loading = false
        loaded.onSuccess { bmp ->
            bitmap = bmp
        }.onFailure { err ->
            errorMsg = SecretMasker.redact(err.message ?: err.toString())
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(280.dp)
            .background(Color.Black.copy(alpha = 0.85f)),
        contentAlignment = Alignment.Center
    ) {
        when {
            loading -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator()
                Text("正在安全加载影像...", color = Color.White, style = MaterialTheme.typography.bodySmall)
            }
            errorMsg.isNotEmpty() -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(16.dp)
            ) {
                Text(
                    "加载失败：$errorMsg",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(onClick = { retryKey += 1 }) {
                    Text("重试加载")
                }
            }
            bitmap != null -> {
                Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = "哨兵或驻车图片",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@Composable
private fun InAppSentinelVideoPlayer(videoUrl: String) {
    var retryKey by remember(videoUrl) { mutableIntStateOf(0) }
    var loading by remember(videoUrl, retryKey) { mutableStateOf(true) }
    var errorMsg by remember(videoUrl, retryKey) { mutableStateOf("") }
    var activeVideoView by remember { mutableStateOf<VideoView?>(null) }

    DisposableEffect(videoUrl, retryKey) {
        onDispose {
            runCatching { activeVideoView?.stopPlayback() }
            activeVideoView = null
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(280.dp)
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    val container = FrameLayout(ctx)
                    val videoView = VideoView(ctx).apply {
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            Gravity.CENTER
                        )
                    }
                    val controller = MediaController(ctx)
                    controller.setAnchorView(videoView)
                    videoView.setMediaController(controller)
                    container.addView(videoView)
                    activeVideoView = videoView
                    container
                },
                update = { container ->
                    val vv = container.getChildAt(0) as? VideoView ?: return@AndroidView
                    val tagKey = "$videoUrl#$retryKey"
                    if (vv.tag != tagKey) {
                        vv.tag = tagKey
                        loading = true
                        errorMsg = ""
                        vv.setOnPreparedListener { mp ->
                            loading = false
                            errorMsg = ""
                            mp.isLooping = false
                            vv.start()
                        }
                        vv.setOnErrorListener { _, what, extra ->
                            loading = false
                            errorMsg = "录像加载或解码失败（code $what/$extra）"
                            true
                        }
                        vv.setOnCompletionListener {
                            loading = false
                        }
                        runCatching {
                            vv.stopPlayback()
                            vv.setVideoURI(Uri.parse(videoUrl))
                        }.onFailure { err ->
                            loading = false
                            errorMsg = SecretMasker.redact(err.message ?: err.toString())
                        }
                    }
                },
                onRelease = { container ->
                    val vv = container.getChildAt(0) as? VideoView
                    runCatching { vv?.stopPlayback() }
                }
            )

            if (loading) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator()
                    Text("正在缓冲录像...", color = Color.White, style = MaterialTheme.typography.bodySmall)
                }
            }

            if (errorMsg.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.padding(16.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(errorMsg, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        Button(onClick = { retryKey += 1 }) {
                            Text("重试播放")
                        }
                    }
                }
            }
        }
        Text(
            text = "已通过 HTTPS 在应用内原生播放器直接播放（轻触视频画面可呼出进度控制条）。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
