package io.github.lkyauto.lynkco.ui

import io.github.lkyauto.lynkco.protocol.DrivingTrackPoint
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tan

/** World coordinates of the existing GCJ-02 map. Keep doubles until projecting to screen pixels. */
internal data class MapPoint(val x: Double, val y: Double)

internal fun projectTrack(points: List<DrivingTrackPoint>): List<MapPoint> {
    val projected = mutableListOf<MapPoint>()
    for (point in points) {
        val lat = point.latitude?.takeIf { it in -90.0..90.0 } ?: continue
        val lon = point.longitude?.takeIf { it in -180.0..180.0 } ?: continue
        if (lat == 0.0 && lon == 0.0) continue
        val radians = Math.toRadians(lat.coerceIn(-85.05112878, 85.05112878))
        var x = (lon + 180) / 360
        // Unwrap the date line relative to the previous point.
        projected.lastOrNull()?.let { x += (it.x - x).roundToInt() }
        val y = ((1 - asinh(tan(radians)) / PI) / 2).coerceIn(0.0, 1.0)
        projected.add(MapPoint(x, y))
    }
    return projected
}

internal data class TileId(val z: Int, val x: Int, val y: Int) {
    val url: String get() {
        val subdomain = (x + y) % 4 + 1
        return "https://webrd0$subdomain.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x=$x&y=$y&z=$z"
    }
}

internal data class TileRect(val tile: TileId, val left: Int, val top: Int, val right: Int, val bottom: Int)

internal data class TrackCamera(
    val center: MapPoint,
    val zoom: Double,
    val width: Int,
    val height: Int,
    val density: Double
) {
    private val world = 256.0 * density * 2.0.pow(zoom)
    // Reserve space for the buttons on the right and the source label below.
    val originX = width * 0.5 - min(width * 0.10, 22 * density)
    val originY = height * 0.5 - min(height * 0.06, 10 * density)

    fun screenX(x: Double) = (x - center.x) * world + originX
    fun screenY(y: Double) = (y - center.y) * world + originY

    fun move(
        factor: Double,
        panX: Double = 0.0,
        panY: Double = 0.0,
        focusX: Double = originX,
        focusY: Double = originY
    ): TrackCamera {
        if (!factor.isFinite() || factor <= 0.0) return this
        val nextZoom = (zoom + log2(factor)).coerceIn(0.0, 18.0)
        val nextWorld = world * 2.0.pow(nextZoom - zoom)
        val x = center.x + (focusX - originX) / world - (focusX - originX + panX) / nextWorld
        val y = center.y + (focusY - originY) / world - (focusY - originY + panY) / nextWorld
        return copy(center = MapPoint(x, y.coerceIn(0.0, 1.0)), zoom = nextZoom)
    }

    fun tiles(): List<TileRect> {
        val level = zoom.roundToInt().coerceIn(1, 18)
        val count = 1 shl level
        val step = world / count
        val left = center.x * count - originX / step
        val top = center.y * count - originY / step
        val startY = floor(top).toInt().coerceAtLeast(0)
        val endY = floor(top + (height - 1) / step).toInt().coerceAtMost(count - 1)
        return buildList {
            for (x in floor(left).toInt()..floor(left + (width - 1) / step).toInt()) {
                for (y in startY..endY) {
                    if (size >= 32) return@buildList
                    add(TileRect(
                        TileId(level, Math.floorMod(x, count), y),
                        ((x - left) * step).roundToInt(), ((y - top) * step).roundToInt(),
                        ((x + 1 - left) * step).roundToInt(), ((y + 1 - top) * step).roundToInt()
                    ))
                }
            }
        }
    }

    companion object {
        fun fit(points: List<MapPoint>, width: Int, height: Int, density: Double): TrackCamera? {
            if (points.isEmpty() || width < 2 || height < 2 || !density.isFinite() || density <= 0) return null
            val minX = points.minOf { it.x }
            val maxX = points.maxOf { it.x }
            val minY = points.minOf { it.y }
            val maxY = points.maxOf { it.y }
            val scaleX = width * 0.60 / (maxX - minX).coerceAtLeast(1e-10)
            val scaleY = height * 0.66 / (maxY - minY).coerceAtLeast(1e-10)
            val zoom = log2(min(scaleX, scaleY) / (256 * density)).coerceIn(0.0, 17.0)
            return TrackCamera(MapPoint((minX + maxX) / 2, (minY + maxY) / 2), zoom, width, height, density)
        }
    }
}
