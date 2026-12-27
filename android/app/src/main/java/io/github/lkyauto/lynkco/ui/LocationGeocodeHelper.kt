package io.github.lkyauto.lynkco.ui

import android.content.Context
import android.content.Intent
import android.location.Address
import android.location.Geocoder
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.math.roundToLong

/**
 * 原生 Android 逆地理编码与地图跳转工具：
 * - 零第三方付费 SDK 依赖，复用系统 `Geocoder` + 4 位小数坐标内存缓存；
 * - 失败时优雅回退为 `lat, lng` 精确坐标文案；
 * - 优先拉起高德地图（`androidamap://viewMap`），兜底 `geo:` 与网页版高德 Marker。
 */
object LocationGeocodeHelper {

    private val cache = ConcurrentHashMap<String, String>()

    private fun cacheKey(lat: Double, lng: Double): String {
        val rLat = (lat * 10_000.0).roundToLong() / 10_000.0
        val rLng = (lng * 10_000.0).roundToLong() / 10_000.0
        return String.format(Locale.US, "%.4f,%.4f", rLat, rLng)
    }

    fun formatCoords(lat: Double, lng: Double): String =
        String.format(Locale.US, "%.5f, %.5f", lat, lng)

    suspend fun resolveAddress(
        context: Context,
        lat: Double,
        lng: Double
    ): String {
        val key = cacheKey(lat, lng)
        cache[key]?.let { return it }
        if (!Geocoder.isPresent()) {
            return ""
        }
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val geocoder = Geocoder(context.applicationContext, Locale.CHINA)
                val addresses: List<Address> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    suspendCancellableCoroutine { cont ->
                        geocoder.getFromLocation(lat, lng, 1) { list ->
                            if (cont.isActive) cont.resume(list)
                        }
                    }
                } else {
                    @Suppress("DEPRECATION")
                    geocoder.getFromLocation(lat, lng, 1).orEmpty()
                }
                val addr = addresses.firstOrNull() ?: return@runCatching ""
                formatChineseAddress(addr)
            }.getOrDefault("")
        }
        if (result.isNotBlank()) {
            cache[key] = result
        }
        return result
    }

    private fun formatChineseAddress(addr: Address): String {
        val fullLine = (0..addr.maxAddressLineIndex)
            .mapNotNull { addr.getAddressLine(it)?.trim()?.takeIf(String::isNotEmpty) }
            .firstOrNull()
        if (!fullLine.isNullOrBlank()) {
            return fullLine.removePrefix("中国").trim()
        }
        return listOfNotNull(
            addr.adminArea?.takeIf { it.isNotBlank() },
            addr.locality?.takeIf { it.isNotBlank() && it != addr.adminArea },
            addr.subLocality?.takeIf { it.isNotBlank() },
            addr.thoroughfare?.takeIf { it.isNotBlank() },
            addr.featureName?.takeIf { it.isNotBlank() && it != addr.thoroughfare }
        ).distinct().joinToString("")
    }

    fun openInMapApp(
        context: Context,
        lat: Double,
        lng: Double,
        label: String = "车辆位置",
        marsCoordinates: Boolean? = true
    ) {
        val encLabel = Uri.encode(label)
        val latStr = String.format(Locale.US, "%.6f", lat)
        val lngStr = String.format(Locale.US, "%.6f", lng)
        val devFlag = if (marsCoordinates == false) 1 else 0

        val amapIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("androidamap://viewMap?sourceApplication=CloudCheck&poiname=$encLabel&lat=$latStr&lon=$lngStr&dev=$devFlag")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (amapIntent.resolveActivity(context.packageManager) != null) {
            runCatching {
                context.startActivity(amapIntent)
                return
            }
        }

        val geoIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("geo:$latStr,$lngStr?q=$latStr,$lngStr($encLabel)")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (geoIntent.resolveActivity(context.packageManager) != null) {
            runCatching {
                context.startActivity(geoIntent)
                return
            }
        }

        val wgsSuffix = if (marsCoordinates == false) "&coordinate=wgs84" else ""
        val webIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://uri.amap.com/marker?position=$lngStr,$latStr&name=$encLabel$wgsSuffix")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(webIntent) }
    }
}
