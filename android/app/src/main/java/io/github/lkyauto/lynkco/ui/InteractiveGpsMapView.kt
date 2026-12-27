package io.github.lkyauto.lynkco.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lkyauto.lynkco.protocol.DrivingTrackPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val MAX_TILE_BYTES = 512L * 1024

// Deliberately separate from the vehicle client. Send only public XYZ tile indices, no trip payload or account headers.
private val mapClient by lazy {
    OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS)
        .followRedirects(false).retryOnConnectionFailure(false).build()
}

internal fun readMapTile(client: OkHttpClient, id: TileId): ByteArray? {
    val req = Request.Builder().url(id.url).header("Accept", "image/png,image/jpeg,image/webp").build()
    return client.newCall(req).execute().use { response ->
        if (!response.isSuccessful) return null
        val body = response.body ?: return null
        if (body.contentType()?.type != "image" || body.contentLength() > MAX_TILE_BYTES) return null
        val source = body.source()
        if (source.request(MAX_TILE_BYTES + 1)) null else source.readByteArray()
    }
}

private class TileLoader(private val client: OkHttpClient) {
    private val requests = Semaphore(4)
    private val cache = object : LruCache<TileId, ImageBitmap>(10 * 1024 * 1024) {
        override fun sizeOf(key: TileId, value: ImageBitmap) = value.width * value.height * 4
    }

    fun cached(id: TileId): ImageBitmap? = cache.get(id)

    suspend fun load(id: TileId): ImageBitmap? = requests.withPermit {
        cached(id) ?: withContext(Dispatchers.IO) {
            try {
                val data = readMapTile(client, id) ?: return@withContext null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                if (bounds.outWidth !in 1..512 || bounds.outHeight !in 1..512) return@withContext null
                BitmapFactory.decodeByteArray(data, 0, data.size)?.asImageBitmap()?.also { cache.put(id, it) }
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: SecurityException) {
                null
            }
        }
    }
}

private data class TileLoad(val image: ImageBitmap?, val loading: Boolean)

@Composable
internal fun InteractiveGpsMapView(
    points: List<DrivingTrackPoint>,
    modifier: Modifier = Modifier,
    client: OkHttpClient = mapClient
) {
    val route = remember(points) { projectTrack(points) }
    val density = LocalDensity.current.density.toDouble()
    var size by remember { mutableStateOf(IntSize.Zero) }
    val fit = remember(route, size, density) { TrackCamera.fit(route, size.width, size.height, density) }
    var camera by remember(fit, route) { mutableStateOf(fit) }
    val loader = remember(client) { TileLoader(client) }
    var retry by remember { mutableIntStateOf(0) }

    Box(modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)).background(Color(0xFFE8EEF2)).onSizeChanged { size = it }) {
        val view = camera ?: return@Box
        val rects = remember(view) { view.tiles() }
        val tiles = mutableMapOf<TileId, TileLoad>()
        for (id in rects.map { it.tile }.distinct()) {
            key(id, retry) {
                val state by produceState(initialValue = loader.cached(id).let { TileLoad(it, it == null) }) {
                    if (value.loading) {
                        delay(120) // Do not start an HTTP call for every intermediate zoom level.
                        value = TileLoad(loader.load(id), false)
                    }
                }
                tiles[id] = state
            }
        }
        val path = remember(view, route) {
            Path().apply {
                route.forEachIndexed { i, pt ->
                    val x = view.screenX(pt.x).toFloat()
                    val y = view.screenY(pt.y).toFloat()
                    if (i == 0) moveTo(x, y) else lineTo(x, y)
                }
            }
        }
        Canvas(
            Modifier.fillMaxSize().semantics { contentDescription = "GPS 行程轨迹，可拖动或双指缩放" }
                .pointerInput(fit) {
                    detectTransformGestures { focus, pan, zoom, _ ->
                        camera = camera?.move(
                            zoom.toDouble(), pan.x.toDouble(), pan.y.toDouble(), focus.x.toDouble(), focus.y.toDouble()
                        )
                    }
                }
        ) {
            for (r in rects) {
                val image = tiles[r.tile]?.image ?: continue
                drawImage(
                    image, dstOffset = IntOffset(r.left, r.top),
                    dstSize = IntSize(r.right - r.left, r.bottom - r.top)
                )
            }
            // The route always renders, including while offline or before the first tile response.
            drawPath(path, Color.White, style = Stroke(6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawPath(path, Color(0xFF146BDE), style = Stroke(3.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            fun marker(point: MapPoint, color: Color) {
                val offset = Offset(view.screenX(point.x).toFloat(), view.screenY(point.y).toFloat())
                drawCircle(Color.White, 7.dp.toPx(), offset)
                drawCircle(color, 5.dp.toPx(), offset)
            }
            marker(route.first(), Color(0xFF00855E))
            if (route.size > 1) marker(route.last(), Color(0xFFD33645))
        }

        Column(Modifier.align(Alignment.CenterEnd).padding(end = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            MapButton("+", "放大地图") { camera = view.move(2.0) }
            MapButton("−", "缩小地图") { camera = view.move(0.5) }
            MapButton("居中", "显示整段轨迹") { camera = fit }
        }
        val loading = tiles.values.any { it.loading }
        val missing = tiles.values.count { it.image == null }
        val retryable = !loading && missing > 0
        val note = when {
            loading -> "高德底图加载中…"
            missing == tiles.size -> "底图不可用 · 点击重试"
            missing > 0 -> "部分底图未加载 · 重试"
            else -> "高德地图 · GCJ-02"
        }
        Text(
            note, color = Color(0xFF23394B), fontSize = 11.sp, lineHeight = 14.sp,
            modifier = Modifier.align(Alignment.BottomStart).padding(6.dp)
                .clip(RoundedCornerShape(8.dp)).background(Color.White.copy(alpha = 0.94f))
                .clickable(enabled = retryable, role = Role.Button) { retry++ }
                .padding(horizontal = 8.dp, vertical = if (retryable) 8.dp else 3.dp)
        )
    }
}

@Composable
private fun MapButton(label: String, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(46.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.95f))
            .semantics { contentDescription = description }.clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = Color(0xFF15344D), fontSize = if (label.length == 1) 22.sp else 12.sp)
    }
}
