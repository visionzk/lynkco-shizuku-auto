package io.github.lkyauto.lynkco.ui

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.lkyauto.lynkco.protocol.DrivingTrackPoint
import io.github.lkyauto.lynkco.protocol.DrivingTripItem
import io.github.lkyauto.lynkco.protocol.GricCrypto
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

enum class TripChartMetric(val label: String) {
    ENERGY("能耗"),
    SPEED("平均车速"),
    DISTANCE("行程里程"),
    COMBO("双轴(电耗+车速)")
}

enum class TripChartType(val label: String) {
    BAR("柱状图"),
    LINE("折线图")
}

private data class TripAnalyticsPoint(
    val origIdx: Int,
    val sortMs: Long,
    val startLabel: String,
    val shortDate: String,
    val dist: Double?,
    val speed: Double?,
    val elec: Double?,
    val regen: Double?,
    val fuel: Double?,
    val durationMin: Double?,
    val startAddr: String,
    val endAddr: String
)

private data class TripSeries(
    val label: String,
    val color: Color,
    val values: List<Double?>
)

private object ChartPalette {
    val Elec = Color(0xFF319AF6)
    val Regen = Color(0xFF1B7F52)
    val Fuel = Color(0xFFD97706)
    val Speed = Color(0xFF2563EB)
    val Dist = Color(0xFF0EA5E9)
    val StartDot = Color(0xFF1B7F52)
    val EndDot = Color(0xFFC23344)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TripsAnalyticsChartCard(
    trips: List<DrivingTripItem>,
    selectedOrigIdx: Int,
    onSelectTripOrigIdx: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    if (trips.isEmpty()) return

    val records = remember(trips) { buildTripAnalyticsPoints(trips) }
    var metric by remember { mutableStateOf(TripChartMetric.ENERGY) }
    var chartType by remember { mutableStateOf(TripChartType.BAR) }
    var activeOrigIdx by remember(trips, selectedOrigIdx) {
        mutableIntStateOf(
            if (selectedOrigIdx in trips.indices) selectedOrigIdx else (records.lastOrNull()?.origIdx ?: -1)
        )
    }

    val distVals = records.mapNotNull { it.dist }
    val totalDist = distVals.sum()
    val avgDist = if (distVals.isNotEmpty()) totalDist / distVals.size else null
    val elecVals = records.mapNotNull { it.elec }
    val avgElec = if (elecVals.isNotEmpty()) elecVals.average() else null
    val speedVals = records.mapNotNull { it.speed }
    val avgSpeed = if (speedVals.isNotEmpty()) speedVals.average() else null
    val maxAvgSpeed = speedVals.maxOrNull()
    val regenVals = records.mapNotNull { it.regen }
    val avgRegen = if (regenVals.isNotEmpty()) regenVals.average() else null
    val fuelVals = records.mapNotNull { it.fuel?.takeIf { f -> f > 0.0 } }
    val avgFuel = if (fuelVals.isNotEmpty()) fuelVals.average() else null
    val showFuelKpi = avgFuel != null && (avgRegen == null || avgRegen == 0.0)

    ElevatedCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "行程数据分析",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "本页 ${records.size} 条行程",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // 4 KPI summary tiles (2x2)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KpiMiniTile(
                    label = "本页总里程",
                    value = "${fmt1(totalDist)} km",
                    sub = avgDist?.let { "单程均 ${fmt1(it)} km" }.orEmpty(),
                    modifier = Modifier.weight(1f)
                )
                KpiMiniTile(
                    label = "平均电耗",
                    value = avgElec?.let { fmt1(it) } ?: "--",
                    sub = if (elecVals.isNotEmpty()) "kWh/100km 均值" else "接口未返回",
                    modifier = Modifier.weight(1f)
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KpiMiniTile(
                    label = "平均车速",
                    value = avgSpeed?.let { "${fmt1(it)} km/h" } ?: "--",
                    sub = maxAvgSpeed?.let { "最高均速 ${fmt1(it)}" }.orEmpty(),
                    modifier = Modifier.weight(1f)
                )
                if (showFuelKpi) {
                    KpiMiniTile(
                        label = "平均油耗",
                        value = fmt1(avgFuel!!),
                        sub = "L/100km 均值",
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    KpiMiniTile(
                        label = "平均能耗回收",
                        value = avgRegen?.let { fmt1(it) } ?: "--",
                        sub = if (regenVals.isNotEmpty()) "当前页行程均值" else "接口未返回",
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Metric selector chips
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TripChartMetric.entries.forEach { m ->
                    FilterChip(
                        selected = metric == m,
                        onClick = { metric = m },
                        label = { Text(m.label, style = MaterialTheme.typography.labelMedium) }
                    )
                }
            }

            // Chart type toggle
            if (metric != TripChartMetric.COMBO) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TripChartType.entries.forEach { t ->
                        FilterChip(
                            selected = chartType == t,
                            onClick = { chartType = t },
                            label = { Text(t.label, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
            }

            val hasFuel = records.any { (it.fuel ?: 0.0) > 0.0 }
            val leftSeries = remember(records, metric, hasFuel) {
                when (metric) {
                    TripChartMetric.ENERGY -> buildList {
                        add(TripSeries("电耗", ChartPalette.Elec, records.map { it.elec }))
                        add(TripSeries("能耗回收", ChartPalette.Regen, records.map { it.regen }))
                        if (hasFuel) {
                            add(TripSeries("油耗", ChartPalette.Fuel, records.map { it.fuel }))
                        }
                    }
                    TripChartMetric.SPEED -> listOf(
                        TripSeries("平均车速 (km/h)", ChartPalette.Speed, records.map { it.speed })
                    )
                    TripChartMetric.DISTANCE -> listOf(
                        TripSeries("行程里程 (km)", ChartPalette.Dist, records.map { it.dist })
                    )
                    TripChartMetric.COMBO -> listOf(
                        TripSeries("电耗 (左轴)", ChartPalette.Elec, records.map { it.elec })
                    )
                }
            }
            val rightSeries = remember(records, metric) {
                if (metric == TripChartMetric.COMBO) {
                    TripSeries("平均车速 (右轴)", ChartPalette.Fuel, records.map { it.speed })
                } else {
                    null
                }
            }
            val meanValue = remember(records, metric) {
                when (metric) {
                    TripChartMetric.SPEED -> avgSpeed
                    TripChartMetric.DISTANCE -> avgDist
                    else -> null
                }
            }

            // Legend row
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                leftSeries.forEach { s ->
                    ChartLegendItem(label = s.label, color = s.color, isDashed = false)
                }
                rightSeries?.let { s ->
                    ChartLegendItem(label = s.label, color = s.color, isDashed = false)
                }
                meanValue?.let { m ->
                    ChartLegendItem(
                        label = "均值 ${fmt1(m)}",
                        color = MaterialTheme.colorScheme.primary,
                        isDashed = true
                    )
                }
            }

            val axisTextColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
            val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
            val axisColor = MaterialTheme.colorScheme.outline
            val activeHighlightColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
            val meanLineColor = MaterialTheme.colorScheme.primary

            val density = LocalDensity.current
            val canvasWidthDp = max(320, records.size * 52 + 64).dp
            val activePlotIdx = records.indexOfFirst { it.origIdx == activeOrigIdx }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
            ) {
                Canvas(
                    modifier = Modifier
                        .width(canvasWidthDp)
                        .height(220.dp)
                        .pointerInput(records) {
                            detectTapGestures { offset ->
                                val padL = with(density) { 38.dp.toPx() }
                                val padR = with(density) {
                                    if (rightSeries != null) 38.dp.toPx() else 14.dp.toPx()
                                }
                                val plotW = (size.width - padL - padR).coerceAtLeast(1f)
                                val slotW = plotW / max(1, records.size)
                                val idx = ((offset.x - padL) / slotW).toInt().coerceIn(0, records.lastIndex)
                                val chosen = records[idx].origIdx
                                activeOrigIdx = chosen
                                onSelectTripOrigIdx(chosen)
                            }
                        }
                ) {
                    val padL = 38.dp.toPx()
                    val padR = if (rightSeries != null) 38.dp.toPx() else 14.dp.toPx()
                    val padT = 16.dp.toPx()
                    val padB = 28.dp.toPx()
                    val plotW = (size.width - padL - padR).coerceAtLeast(1f)
                    val plotH = (size.height - padT - padB).coerceAtLeast(1f)
                    val baseY = padT + plotH

                    val leftVals = leftSeries.flatMap { s -> s.values.filterNotNull() }
                    val maxLeftRaw = leftVals.maxOrNull() ?: 0.0
                    val maxLeft = if (maxLeftRaw > 0.0) maxLeftRaw * 1.18 else 1.0

                    val rightVals = rightSeries?.values?.filterNotNull().orEmpty()
                    val maxRightRaw = rightVals.maxOrNull() ?: 0.0
                    val maxRight = if (maxRightRaw > 0.0) maxRightRaw * 1.18 else 1.0

                    fun yLeft(v: Double): Float =
                        (padT + plotH - (max(0.0, v) / maxLeft) * plotH).toFloat()

                    fun yRight(v: Double): Float =
                        (padT + plotH - (max(0.0, v) / maxRight) * plotH).toFloat()

                    val n = records.size
                    val slotW = plotW / max(1, n)
                    fun xCenter(i: Int): Float = padL + slotW * i + slotW / 2f

                    val labelPaint = android.graphics.Paint().apply {
                        isAntiAlias = true
                        color = axisTextColor
                        textSize = 10.dp.toPx()
                    }

                    // Horizontal grid lines + Y-axis labels
                    for (t in 0..4) {
                        val frac = t / 4.0
                        val y = (baseY - frac * plotH).toFloat()
                        drawLine(
                            color = if (t == 0) axisColor else gridColor,
                            start = Offset(padL, y),
                            end = Offset(size.width - padR, y),
                            strokeWidth = if (t == 0) 2f else 1.2f
                        )
                        val tickVal = maxLeft * frac
                        val lbl = if (maxLeftRaw > 0.0) {
                            if (tickVal >= 10.0) String.format(Locale.US, "%.0f", tickVal) else String.format(Locale.US, "%.1f", tickVal)
                        } else if (t == 0) {
                            "0"
                        } else {
                            ""
                        }
                        if (lbl.isNotEmpty()) {
                            labelPaint.textAlign = android.graphics.Paint.Align.RIGHT
                            drawContext.canvas.nativeCanvas.drawText(
                                lbl,
                                padL - 6.dp.toPx(),
                                y + 3.5.dp.toPx(),
                                labelPaint
                            )
                        }
                        if (rightSeries != null && maxRightRaw > 0.0) {
                            val rVal = maxRight * frac
                            val rLbl = if (rVal >= 10.0) String.format(Locale.US, "%.0f", rVal) else String.format(Locale.US, "%.1f", rVal)
                            labelPaint.textAlign = android.graphics.Paint.Align.LEFT
                            drawContext.canvas.nativeCanvas.drawText(
                                rLbl,
                                size.width - padR + 6.dp.toPx(),
                                y + 3.5.dp.toPx(),
                                labelPaint
                            )
                        }
                    }

                    // Active trip highlight column
                    if (activePlotIdx in 0 until n) {
                        drawRoundRect(
                            color = activeHighlightColor,
                            topLeft = Offset(padL + activePlotIdx * slotW + 2f, padT),
                            size = Size((slotW - 4f).coerceAtLeast(4f), plotH),
                            cornerRadius = CornerRadius(8f, 8f)
                        )
                    }

                    val drawBars = chartType == TripChartType.BAR || metric == TripChartMetric.COMBO
                    if (drawBars) {
                        val sc = leftSeries.size
                        val groupW = min(slotW * 0.72f, 36.dp.toPx() * sc)
                        val gap = 2.dp.toPx()
                        val barW = max(5.dp.toPx(), (groupW - (sc - 1) * gap) / sc)
                        val totalUsed = barW * sc + (sc - 1) * gap
                        leftSeries.forEachIndexed { si, series ->
                            series.values.forEachIndexed { i, v ->
                                if (v != null) {
                                    val x = xCenter(i) - totalUsed / 2f + si * (barW + gap)
                                    val y = yLeft(v)
                                    val bh = max(2f, baseY - y)
                                    drawRoundRect(
                                        color = series.color.copy(alpha = if (metric == TripChartMetric.COMBO) 0.78f else 0.9f),
                                        topLeft = Offset(x, y),
                                        size = Size(barW, bh),
                                        cornerRadius = CornerRadius(6f, 6f)
                                    )
                                }
                            }
                        }
                    }

                    fun drawLineSeries(series: TripSeries, yFn: (Double) -> Float) {
                        val seg = mutableListOf<Offset>()
                        fun flush() {
                            if (seg.size >= 2) {
                                val path = Path().apply {
                                    moveTo(seg.first().x, seg.first().y)
                                    for (idx in 1 until seg.size) {
                                        lineTo(seg[idx].x, seg[idx].y)
                                    }
                                }
                                drawPath(
                                    path = path,
                                    color = series.color,
                                    style = Stroke(
                                        width = 2.4.dp.toPx(),
                                        cap = StrokeCap.Round,
                                        join = StrokeJoin.Round
                                    )
                                )
                            }
                            seg.clear()
                        }
                        series.values.forEachIndexed { i, v ->
                            if (v == null) flush() else seg.add(Offset(xCenter(i), yFn(v)))
                        }
                        flush()
                        series.values.forEachIndexed { i, v ->
                            if (v != null) {
                                val isSel = i == activePlotIdx
                                drawCircle(
                                    color = series.color,
                                    radius = if (isSel) 5.dp.toPx() else 3.4.dp.toPx(),
                                    center = Offset(xCenter(i), yFn(v))
                                )
                            }
                        }
                    }

                    if (chartType == TripChartType.LINE && metric != TripChartMetric.COMBO) {
                        leftSeries.forEach { drawLineSeries(it, ::yLeft) }
                    }
                    if (rightSeries != null) {
                        drawLineSeries(rightSeries, ::yRight)
                    }

                    // Dashed mean reference line
                    if (meanValue != null && maxLeftRaw > 0.0) {
                        val ay = yLeft(meanValue)
                        drawLine(
                            color = meanLineColor,
                            start = Offset(padL, ay),
                            end = Offset(size.width - padR, ay),
                            strokeWidth = 1.6.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f)
                        )
                    }

                    // X-axis date labels
                    val labelStep = if (n > 14) 2 else 1
                    labelPaint.textAlign = android.graphics.Paint.Align.CENTER
                    records.forEachIndexed { i, rec ->
                        if (i % labelStep == 0 || i == n - 1) {
                            drawContext.canvas.nativeCanvas.drawText(
                                rec.shortDate,
                                xCenter(i),
                                size.height - 6.dp.toPx(),
                                labelPaint
                            )
                        }
                    }
                }
            }

            // Active trip detail strip
            val activeRec = records.firstOrNull { it.origIdx == activeOrigIdx } ?: records.lastOrNull()
            if (activeRec != null) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val parts = buildList {
                        add(activeRec.startLabel)
                        activeRec.dist?.let { add("里程 ${fmt1(it)} km") }
                        activeRec.durationMin?.let { add("时长 ${fmt1(it)} 分") }
                        activeRec.speed?.let { add("均速 ${fmt1(it)} km/h") }
                        activeRec.elec?.let { add("电耗 ${fmt1(it)}") }
                        activeRec.regen?.let { add("回收 ${fmt1(it)}") }
                        activeRec.fuel?.takeIf { it > 0.0 }?.let { add("油耗 ${fmt1(it)}") }
                        if (activeRec.startAddr.isNotBlank() || activeRec.endAddr.isNotBlank()) {
                            add("${activeRec.startAddr.ifBlank { "?" }} → ${activeRec.endAddr.ifBlank { "?" }}")
                        }
                    }
                    Text(
                        text = parts.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun InteractiveGpsMapView(
    points: List<DrivingTrackPoint>,
    onFallbackOffline: () -> Unit,
    modifier: Modifier = Modifier
) {
    val coordsJson = remember(points) {
        points.mapNotNull { pt ->
            val lat = pt.latitude
            val lng = pt.longitude
            if (lat != null && lng != null && lat.isFinite() && lng.isFinite() &&
                lat in -90.0..90.0 && lng in -180.0..180.0
            ) {
                String.format(Locale.US, "[%.6f,%.6f]", lat, lng)
            } else {
                null
            }
        }.joinToString(prefix = "[", postfix = ",", separator = ",").removeSuffix(",") + "]"
    }
    val htmlDoc = remember(coordsJson) { buildInteractiveAmapHtml(coordsJson) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = false
                    allowFileAccess = false
                    allowContentAccess = false
                    @Suppress("DEPRECATION")
                    allowFileAccessFromFileURLs = false
                    @Suppress("DEPRECATION")
                    allowUniversalAccessFromFileURLs = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    cacheMode = WebSettings.LOAD_DEFAULT
                    useWideViewPort = false
                    loadWithOverviewMode = false
                    setSupportZoom(false)
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean = true

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: android.webkit.WebResourceError?
                    ) {
                        if (request?.isForMainFrame == true) {
                            mainHandler.post { onFallbackOffline() }
                        }
                    }
                }
                addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onTilesFailed() {
                            mainHandler.post { onFallbackOffline() }
                        }
                    },
                    "AndroidMapBridge"
                )
                setOnTouchListener { v, event ->
                    val disallow = event.actionMasked != MotionEvent.ACTION_UP &&
                        event.actionMasked != MotionEvent.ACTION_CANCEL
                    v.parent?.requestDisallowInterceptTouchEvent(disallow)
                    false
                }
                tag = htmlDoc
                loadDataWithBaseURL("https://uri.amap.com/", htmlDoc, "text/html", "UTF-8", null)
            }
        },
        update = { webView ->
            if (webView.tag != htmlDoc) {
                webView.tag = htmlDoc
                webView.loadDataWithBaseURL("https://uri.amap.com/", htmlDoc, "text/html", "UTF-8", null)
            }
        },
        onRelease = { webView ->
            webView.stopLoading()
            webView.removeJavascriptInterface("AndroidMapBridge")
            webView.destroy()
        }
    )
}

private fun buildInteractiveAmapHtml(coordsJson: String): String = """
<!doctype html>
<html>
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no"/>
<style>
  html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:#eef2f4;touch-action:none;font-family:sans-serif;}
  canvas{display:block;width:100%;height:100%;}
  .ctrl{position:fixed;right:8px;bottom:8px;display:flex;flex-direction:column;gap:6px;z-index:2;}
  .btn{width:32px;height:32px;border:1px solid rgba(15,23,42,.18);border-radius:16px;background:rgba(255,255,255,.92);color:#111827;font-size:15px;font-weight:600;display:flex;align-items:center;justify-content:center;padding:0;}
  .btn-fit{font-size:11px;width:40px;border-radius:14px;}
  .attr{position:fixed;left:8px;bottom:6px;font-size:10px;color:rgba(15,23,42,.55);background:rgba(255,255,255,.72);padding:2px 6px;border-radius:6px;}
</style>
</head>
<body>
<canvas id="c"></canvas>
<div class="ctrl">
  <button class="btn" id="zi" type="button">+</button>
  <button class="btn" id="zo" type="button">−</button>
  <button class="btn btn-fit" id="fit" type="button">居中</button>
</div>
<div class="attr">高德底图 (GCJ-02)</div>
<script>
(function(){
  var pts = $coordsJson;
  var c = document.getElementById('c');
  var ctx = c.getContext('2d');
  var W=1, H=1, dpr=Math.min(window.devicePixelRatio||1,2);
  var cx=120.15, cy=30.28, zoom=13;
  var tiles = {};
  var loadedCount=0, failedCount=0, fallbackSent=false;
  function notifyFail(){
    if(fallbackSent) return;
    fallbackSent = true;
    try{ if(window.AndroidMapBridge && window.AndroidMapBridge.onTilesFailed){ window.AndroidMapBridge.onTilesFailed(); } }catch(e){}
  }
  function lngToX(lng,z){ return (lng+180)/360 * Math.pow(2,z) * 256; }
  function latToY(lat,z){
    var rad = Math.max(-85,Math.min(85,lat))*Math.PI/180;
    return (1 - Math.log(Math.tan(rad)+1/Math.cos(rad))/Math.PI)/2 * Math.pow(2,z) * 256;
  }
  function xToLng(x,z){ return x/(Math.pow(2,z)*256)*360 - 180; }
  function yToLat(y,z){
    var n = Math.PI - 2*Math.PI*y/(Math.pow(2,z)*256);
    return 180/Math.PI*Math.atan(0.5*(Math.exp(n)-Math.exp(-n)));
  }
  function resize(){
    var r = c.getBoundingClientRect();
    W = Math.max(1, r.width); H = Math.max(1, r.height);
    c.width = Math.round(W*dpr); c.height = Math.round(H*dpr);
    ctx.setTransform(dpr,0,0,dpr,0,0);
    render();
  }
  function fit(){
    if(!pts || !pts.length) return;
    var minLat=90,maxLat=-90,minLng=180,maxLng=-180;
    for(var i=0;i<pts.length;i++){
      var p=pts[i];
      if(p[0]<minLat) minLat=p[0]; if(p[0]>maxLat) maxLat=p[0];
      if(p[1]<minLng) minLng=p[1]; if(p[1]>maxLng) maxLng=p[1];
    }
    cx=(minLng+maxLng)/2; cy=(minLat+maxLat)/2;
    zoom=16;
    for(var z=17;z>=4;z--){
      var dx=Math.abs(lngToX(maxLng,z)-lngToX(minLng,z));
      var dy=Math.abs(latToY(minLat,z)-latToY(maxLat,z));
      if(dx<W*0.72 && dy<H*0.72){ zoom=z; break; }
    }
    render();
  }
  function getTile(z,x,y){
    var maxT = Math.pow(2,z);
    if(y<0 || y>=maxT) return null;
    var wx = ((x%maxT)+maxT)%maxT;
    var k = z+'/'+wx+'/'+y;
    if(tiles[k]) return tiles[k];
    var img = new Image();
    img.crossOrigin = 'anonymous';
    var entry = {img:img, ok:false, err:false};
    tiles[k] = entry;
    img.onload = function(){ entry.ok=true; loadedCount++; render(); };
    img.onerror = function(){
      entry.err=true; failedCount++;
      if(loadedCount===0 && failedCount>=3) notifyFail();
    };
    var sub = ((wx+y)%4)+1;
    img.src = 'https://webrd0'+sub+'.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x='+wx+'&y='+y+'&z='+z;
    return entry;
  }
  function render(){
    ctx.fillStyle='#eef2f4'; ctx.fillRect(0,0,W,H);
    var ccx=lngToX(cx,zoom), ccy=latToY(cy,zoom);
    var left=ccx-W/2, top=ccy-H/2;
    var tx0=Math.floor(left/256), tx1=Math.floor((left+W)/256);
    var ty0=Math.floor(top/256), ty1=Math.floor((top+H)/256);
    for(var tx=tx0;tx<=tx1;tx++){
      for(var ty=ty0;ty<=ty1;ty++){
        var t=getTile(zoom,tx,ty);
        if(t && t.ok){
          ctx.drawImage(t.img, Math.round(tx*256-left), Math.round(ty*256-top), 256, 256);
        }
      }
    }
    if(pts && pts.length){
      ctx.beginPath();
      for(var i=0;i<pts.length;i++){
        var px=lngToX(pts[i][1],zoom)-left;
        var py=latToY(pts[i][0],zoom)-top;
        if(i===0) ctx.moveTo(px,py); else ctx.lineTo(px,py);
      }
      ctx.lineWidth=4; ctx.lineCap='round'; ctx.lineJoin='round'; ctx.strokeStyle='#0B6E7D'; ctx.stroke();
      var s=pts[0], e=pts[pts.length-1];
      var sx=lngToX(s[1],zoom)-left, sy=latToY(s[0],zoom)-top;
      var ex=lngToX(e[1],zoom)-left, ey=latToY(e[0],zoom)-top;
      ctx.fillStyle='#fff'; ctx.beginPath(); ctx.arc(sx,sy,7,0,Math.PI*2); ctx.fill();
      ctx.fillStyle='#15803D'; ctx.beginPath(); ctx.arc(sx,sy,5,0,Math.PI*2); ctx.fill();
      ctx.fillStyle='#fff'; ctx.beginPath(); ctx.arc(ex,ey,7,0,Math.PI*2); ctx.fill();
      ctx.fillStyle='#DC2626'; ctx.beginPath(); ctx.arc(ex,ey,5,0,Math.PI*2); ctx.fill();
    }
  }
  var drag=null, pinch=null;
  c.addEventListener('touchstart',function(ev){
    if(ev.touches.length===1){
      drag={x:ev.touches[0].clientX,y:ev.touches[0].clientY,ccx:lngToX(cx,zoom),ccy:latToY(cy,zoom)};
      pinch=null;
    } else if(ev.touches.length===2){
      var dx=ev.touches[0].clientX-ev.touches[1].clientX;
      var dy=ev.touches[0].clientY-ev.touches[1].clientY;
      pinch={d:Math.hypot(dx,dy),z:zoom}; drag=null;
    }
  },{passive:true});
  c.addEventListener('touchmove',function(ev){
    if(drag && ev.touches.length===1){
      var nx=drag.ccx-(ev.touches[0].clientX-drag.x);
      var ny=drag.ccy-(ev.touches[0].clientY-drag.y);
      cx=xToLng(nx,zoom); cy=Math.max(-85,Math.min(85,yToLat(ny,zoom)));
      render();
    } else if(pinch && ev.touches.length===2){
      var dx=ev.touches[0].clientX-ev.touches[1].clientX;
      var dy=ev.touches[0].clientY-ev.touches[1].clientY;
      var nd=Math.hypot(dx,dy);
      var dz=Math.round(Math.log2(Math.max(0.25,nd/Math.max(1,pinch.d))));
      var nz=Math.max(4,Math.min(18,pinch.z+dz));
      if(nz!==zoom){ zoom=nz; render(); }
    }
  },{passive:true});
  c.addEventListener('touchend',function(){ drag=null; pinch=null; },{passive:true});
  document.getElementById('zi').onclick=function(){ zoom=Math.min(18,zoom+1); render(); };
  document.getElementById('zo').onclick=function(){ zoom=Math.max(4,zoom-1); render(); };
  document.getElementById('fit').onclick=fit;
  window.addEventListener('resize', resize);
  resize();
  fit();
  setTimeout(function(){ if(loadedCount===0 && failedCount>0) notifyFail(); }, 4500);
})();
</script>
</body>
</html>
""".trimIndent()

@Composable
fun OfflineGpsTrackCard(
    tripTitle: String,
    points: List<DrivingTrackPoint>,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val normalized = remember(points) {
        points.mapNotNull { pt ->
            val (lat, lng) = GricCrypto.normalizeGricLatLng(pt.latitude, pt.longitude)
            if (lat != null && lng != null) {
                pt.copy(latitude = lat, longitude = lng)
            } else {
                null
            }
        }
    }
    var useMapView by remember(normalized) { mutableStateOf(true) }
    var mapFallbackNote by remember(normalized) { mutableStateOf("") }
    var startAddress by remember(normalized) { mutableStateOf("") }
    var endAddress by remember(normalized) { mutableStateOf("") }

    val firstPt = normalized.firstOrNull()
    val lastPt = normalized.lastOrNull()
    LaunchedEffect(firstPt?.latitude, firstPt?.longitude, lastPt?.latitude, lastPt?.longitude) {
        if (firstPt?.latitude != null && firstPt.longitude != null) {
            startAddress = LocationGeocodeHelper.resolveAddress(context, firstPt.latitude, firstPt.longitude)
        }
        if (lastPt?.latitude != null && lastPt.longitude != null) {
            endAddress = LocationGeocodeHelper.resolveAddress(context, lastPt.latitude, lastPt.longitude)
        }
    }

    ElevatedCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "GPS 轨迹与位置 · $tripTitle",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
            }

            if (normalized.isEmpty()) {
                Text(
                    text = "该行程暂无可用 GPS 轨迹坐标点。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                return@ElevatedCard
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = useMapView,
                    onClick = {
                        useMapView = true
                        mapFallbackNote = ""
                    },
                    label = { Text("地图视图") }
                )
                FilterChip(
                    selected = !useMapView,
                    onClick = { useMapView = false },
                    label = { Text("离线轨迹") }
                )
            }

            if (mapFallbackNote.isNotBlank()) {
                Text(
                    text = mapFallbackNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            val speeds = normalized.mapNotNull { it.speedKmh?.takeIf { s -> s >= 0.0 } }
            val alts = normalized.mapNotNull { it.altitudeM }
            val summaryParts = buildList {
                add("有效轨迹点 ${normalized.size} 个")
                speeds.maxOrNull()?.let { add("最高车速 ${fmt0(it)} km/h") }
                if (alts.isNotEmpty()) {
                    add("海拔 ${fmt0(alts.min())} ~ ${fmt0(alts.max())} m")
                }
            }
            Text(
                text = summaryParts.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium
            )

            val trackBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
            val borderColor = MaterialTheme.colorScheme.outlineVariant
            if (useMapView) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(230.dp)
                        .background(trackBg, RoundedCornerShape(12.dp))
                ) {
                    InteractiveGpsMapView(
                        points = normalized,
                        onFallbackOffline = {
                            if (useMapView) {
                                useMapView = false
                                mapFallbackNote = "底图加载失败或处于离线状态，已自动切换为离线轨迹视图"
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            } else {
                // Aspect-ratio-preserving pure Compose Canvas GPS track
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(210.dp)
                        .background(trackBg, RoundedCornerShape(12.dp))
                        .padding(4.dp)
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val pad = 18.dp.toPx()
                        val minLat = normalized.minOf { it.latitude!! }
                        val maxLat = normalized.maxOf { it.latitude!! }
                        val minLng = normalized.minOf { it.longitude!! }
                        val maxLng = normalized.maxOf { it.longitude!! }

                        val spanLng = max(0.0001, maxLng - minLng)
                        val spanLat = max(0.0001, maxLat - minLat)
                        val innerW = (size.width - pad * 2f).coerceAtLeast(1f)
                        val innerH = (size.height - pad * 2f).coerceAtLeast(1f)
                        val scale = min(innerW / spanLng, innerH / spanLat)
                        val offsetX = pad + (innerW - (spanLng * scale).toFloat()) / 2f
                        val offsetY = pad + (innerH - (spanLat * scale).toFloat()) / 2f

                        fun mapPoint(pt: DrivingTrackPoint): Offset {
                            val x = offsetX + ((pt.longitude!! - minLng) * scale).toFloat()
                            val y = offsetY + ((maxLat - pt.latitude!!) * scale).toFloat()
                            return Offset(x, y)
                        }

                        drawRoundRect(
                            color = borderColor,
                            cornerRadius = CornerRadius(12f, 12f),
                            style = Stroke(width = 1.dp.toPx())
                        )

                        val mapped = normalized.map(::mapPoint)
                        if (mapped.size >= 2) {
                            val path = Path().apply {
                                moveTo(mapped.first().x, mapped.first().y)
                                for (i in 1 until mapped.size) {
                                    lineTo(mapped[i].x, mapped[i].y)
                                }
                            }
                            drawPath(
                                path = path,
                                color = ChartPalette.Elec,
                                style = Stroke(
                                    width = 3.dp.toPx(),
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round
                                )
                            )
                        }

                        val startPt = mapped.first()
                        val endPt = mapped.last()
                        drawCircle(color = Color.White, radius = 7.dp.toPx(), center = startPt)
                        drawCircle(color = ChartPalette.StartDot, radius = 5.dp.toPx(), center = startPt)
                        drawCircle(color = Color.White, radius = 7.dp.toPx(), center = endPt)
                        drawCircle(color = ChartPalette.EndDot, radius = 5.dp.toPx(), center = endPt)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                EndpointCoordPill(
                    dotColor = ChartPalette.StartDot,
                    title = "起点",
                    address = startAddress,
                    lat = firstPt!!.latitude!!,
                    lng = firstPt.longitude!!,
                    onClick = {
                        LocationGeocodeHelper.openInMapApp(
                            context = context,
                            lat = firstPt.latitude!!,
                            lng = firstPt.longitude!!,
                            label = startAddress.ifBlank { "行程起点" }
                        )
                    },
                    modifier = Modifier.weight(1f)
                )
                EndpointCoordPill(
                    dotColor = ChartPalette.EndDot,
                    title = "终点",
                    address = endAddress,
                    lat = lastPt!!.latitude!!,
                    lng = lastPt.longitude!!,
                    onClick = {
                        LocationGeocodeHelper.openInMapApp(
                            context = context,
                            lat = lastPt.latitude!!,
                            lng = lastPt.longitude!!,
                            label = endAddress.ifBlank { "行程终点" }
                        )
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            // Speed-over-time area line chart
            val speedSeries = remember(normalized) {
                normalized.map { it.speedKmh?.takeIf { s -> s >= 0.0 } }
            }
            if (speeds.size >= 2) {
                val maxSpeed = max(10.0, speeds.max() * 1.15)
                val axisTextColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
                val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                val axisColor = MaterialTheme.colorScheme.outline

                Text(
                    text = "行程车速曲线（km/h · 最高 ${fmt0(speeds.max())}）",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )

                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(130.dp)
                ) {
                    val padL = 34.dp.toPx()
                    val padR = 12.dp.toPx()
                    val padT = 12.dp.toPx()
                    val padB = 20.dp.toPx()
                    val plotW = (size.width - padL - padR).coerceAtLeast(1f)
                    val plotH = (size.height - padT - padB).coerceAtLeast(1f)
                    val baseY = padT + plotH

                    val paint = android.graphics.Paint().apply {
                        isAntiAlias = true
                        color = axisTextColor
                        textSize = 9.5.dp.toPx()
                        textAlign = android.graphics.Paint.Align.RIGHT
                    }

                    for (t in 0..2) {
                        val frac = t / 2.0
                        val y = (baseY - frac * plotH).toFloat()
                        drawLine(
                            color = if (t == 0) axisColor else gridColor,
                            start = Offset(padL, y),
                            end = Offset(size.width - padR, y),
                            strokeWidth = if (t == 0) 2f else 1f
                        )
                        drawContext.canvas.nativeCanvas.drawText(
                            fmt0(maxSpeed * frac),
                            padL - 5.dp.toPx(),
                            y + 3.dp.toPx(),
                            paint
                        )
                    }

                    val linePts = mutableListOf<Offset>()
                    val totalPts = speedSeries.size
                    speedSeries.forEachIndexed { idx, s ->
                        if (s != null) {
                            val x = padL + if (totalPts <= 1) plotW / 2f else (idx.toFloat() / (totalPts - 1)) * plotW
                            val y = (padT + plotH - (s / maxSpeed) * plotH).toFloat()
                            linePts.add(Offset(x, y))
                        }
                    }

                    if (linePts.size >= 2) {
                        val areaPath = Path().apply {
                            moveTo(linePts.first().x, baseY)
                            for (p in linePts) lineTo(p.x, p.y)
                            lineTo(linePts.last().x, baseY)
                            close()
                        }
                        drawPath(path = areaPath, color = ChartPalette.Elec.copy(alpha = 0.16f))

                        val linePath = Path().apply {
                            moveTo(linePts.first().x, linePts.first().y)
                            for (i in 1 until linePts.size) lineTo(linePts[i].x, linePts[i].y)
                        }
                        drawPath(
                            path = linePath,
                            color = ChartPalette.Elec,
                            style = Stroke(
                                width = 2.2.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round
                            )
                        )
                    }

                    paint.textAlign = android.graphics.Paint.Align.LEFT
                    drawContext.canvas.nativeCanvas.drawText("起点", padL, size.height - 4.dp.toPx(), paint)
                    paint.textAlign = android.graphics.Paint.Align.RIGHT
                    drawContext.canvas.nativeCanvas.drawText("终点 (km/h)", size.width - padR, size.height - 4.dp.toPx(), paint)
                }
            }
        }
    }
}

@Composable
private fun KpiMiniTile(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
        ),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            if (sub.isNotBlank()) {
                Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ChartLegendItem(
    label: String,
    color: Color,
    isDashed: Boolean
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(width = if (isDashed) 14.dp else 10.dp, height = if (isDashed) 2.dp else 10.dp)
                .background(color, if (isDashed) RoundedCornerShape(1.dp) else CircleShape)
        )
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EndpointCoordPill(
    dotColor: Color,
    title: String,
    address: String = "",
    lat: Double,
    lng: Double,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = if (onClick != null) modifier.clickable(onClick = onClick) else modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(dotColor, CircleShape)
            )
            Column {
                Text(
                    text = if (onClick != null) "$title · 导航 ›" else title,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold
                )
                if (address.isNotBlank()) {
                    Text(
                        text = address.take(18),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1
                    )
                }
                Text(
                    text = String.format(Locale.US, "%.5f, %.5f", lat, lng),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

private fun buildTripAnalyticsPoints(trips: List<DrivingTripItem>): List<TripAnalyticsPoint> {
    val mapped = trips.mapIndexed { origIdx, trip ->
        val sortMs = trip.startTimestampMs ?: trip.endTimestampMs ?: 0L
        val rawTime = trip.startTime.ifBlank { trip.endTime }
        val (shortLabel, shortDate) = formatTripLabels(rawTime, origIdx)
        TripAnalyticsPoint(
            origIdx = origIdx,
            sortMs = sortMs,
            startLabel = shortLabel,
            shortDate = shortDate,
            dist = trip.distanceKm?.takeIf { it >= 0.0 },
            speed = trip.avgSpeedKmh?.takeIf { it >= 0.0 },
            elec = trip.avgPowerConsumption?.takeIf { it >= 0.0 },
            regen = trip.energyRecovery?.takeIf { it >= 0.0 },
            fuel = trip.avgFuelConsumption?.takeIf { it >= 0.0 },
            durationMin = trip.durationMin?.takeIf { it >= 0.0 },
            startAddr = trip.startAddress,
            endAddr = trip.endAddress
        )
    }
    return if (mapped.size > 1 && mapped.all { it.sortMs > 0L }) {
        mapped.sortedBy { it.sortMs }
    } else if (mapped.size > 1) {
        mapped.reversed()
    } else {
        mapped
    }
}

private fun formatTripLabels(rawTime: String, fallbackIdx: Int): Pair<String, String> {
    val clean = rawTime.replace('T', ' ').trim()
    val fullMatch = Regex("""(?:\d{4}-)?(\d{2}-\d{2})\s+(\d{2}:\d{2})""").find(clean)
    if (fullMatch != null) {
        val d = fullMatch.groupValues[1]
        val t = fullMatch.groupValues[2]
        return "$d $t" to d
    }
    val dateMatch = Regex("""(?:\d{4}-)?(\d{2}-\d{2})""").find(clean)
    if (dateMatch != null) {
        val d = dateMatch.groupValues[1]
        return d to d
    }
    val tag = "#${fallbackIdx + 1}"
    return tag to tag
}

private fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)
private fun fmt0(v: Double): String = String.format(Locale.US, "%.0f", v)
