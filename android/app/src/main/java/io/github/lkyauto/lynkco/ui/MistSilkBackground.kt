package io.github.lkyauto.lynkco.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private enum class RibbonTone {
    SLATE,
    WHITE,
    AZURE
}

private data class SilkRibbonSpec(
    val yBase: Float,
    val ampDp: Float,
    val freq: Float,
    val speed: Float,
    val phase: Float,
    val widthDp: Float,
    val tone: RibbonTone,
    val alpha: Float
)

/**
 * 6 curated architectural silk-ribbon curves ported from server/static/bg-lines.js
 * and android-2.0-ui-preview.html.
 */
private val SILK_RIBBONS = listOf(
    SilkRibbonSpec(yBase = 0.16f, ampDp = 20f, freq = 0.90f, speed = 0.16f, phase = 0.4f, widthDp = 1.00f, tone = RibbonTone.SLATE, alpha = 0.10f),
    SilkRibbonSpec(yBase = 0.25f, ampDp = 24f, freq = 0.78f, speed = 0.13f, phase = 1.4f, widthDp = 1.30f, tone = RibbonTone.WHITE, alpha = 0.65f),
    SilkRibbonSpec(yBase = 0.42f, ampDp = 22f, freq = 0.96f, speed = 0.15f, phase = 2.5f, widthDp = 0.95f, tone = RibbonTone.AZURE, alpha = 0.10f),
    SilkRibbonSpec(yBase = 0.58f, ampDp = 24f, freq = 0.74f, speed = 0.11f, phase = 3.4f, widthDp = 1.25f, tone = RibbonTone.WHITE, alpha = 0.60f),
    SilkRibbonSpec(yBase = 0.74f, ampDp = 20f, freq = 1.04f, speed = 0.17f, phase = 4.1f, widthDp = 0.90f, tone = RibbonTone.SLATE, alpha = 0.08f),
    SilkRibbonSpec(yBase = 0.87f, ampDp = 16f, freq = 0.84f, speed = 0.14f, phase = 0.9f, widthDp = 1.10f, tone = RibbonTone.WHITE, alpha = 0.55f)
)

private const val RIBBON_SEGMENTS = 28
private const val TWO_PI = (PI * 2.0).toFloat()
private const val STATIC_RIBBON_TIME = 1.4f

private fun ribbonColor(spec: SilkRibbonSpec, isDark: Boolean): Color {
    return if (isDark) {
        when (spec.tone) {
            RibbonTone.WHITE -> Color.White.copy(alpha = (spec.alpha * 0.12f).coerceIn(0f, 1f))
            RibbonTone.AZURE -> Color(0xFF52ACF8).copy(alpha = (spec.alpha * 1.10f).coerceIn(0f, 1f))
            RibbonTone.SLATE -> Color(0xFF94A3B8).copy(alpha = spec.alpha.coerceIn(0f, 1f))
        }
    } else {
        when (spec.tone) {
            RibbonTone.WHITE -> Color.White.copy(alpha = spec.alpha.coerceIn(0f, 1f))
            RibbonTone.AZURE -> Color(0xFF319AF6).copy(alpha = spec.alpha.coerceIn(0f, 1f))
            RibbonTone.SLATE -> Color(0xFF475569).copy(alpha = spec.alpha.coerceIn(0f, 1f))
        }
    }
}

/**
 * Zero-idle-cost Mist Studio gradient backdrop with 6 cached architectural silk-ribbon curves.
 * All brushes, paths, and strokes are computed once per viewport size & theme inside `drawWithCache`
 * (zero per-frame allocations and 0 idle redraws per second).
 */
@Composable
fun MistSilkBackground(
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors

    Box(
        modifier = modifier
            .fillMaxSize()
            .drawWithCache {
                val width = size.width
                val height = size.height
                if (width <= 0f || height <= 0f) {
                    return@drawWithCache onDrawBehind {}
                }

                val baseBrush = Brush.linearGradient(
                    colorStops = arrayOf(
                        0.0f to colors.bgHi,
                        0.52f to colors.bg,
                        1.0f to colors.bgLo
                    ),
                    start = Offset(width * 0.15f, 0f),
                    end = Offset(width * 0.85f, height)
                )
                val glowColor = if (colors.isDark) {
                    Color(0xFF4AA7F8).copy(alpha = 0.08f)
                } else {
                    Color.White.copy(alpha = 0.60f)
                }
                val glowBrush = Brush.radialGradient(
                    colors = listOf(glowColor, Color.Transparent),
                    center = Offset(width * 0.18f, height * 0.04f),
                    radius = maxOf(width, height) * 0.68f
                )

                val overshootPx = 16.dp.toPx()
                val cachedRibbons = SILK_RIBBONS.map { spec ->
                    val baseY = height * spec.yBase
                    val ampPx = spec.ampDp.dp.toPx()
                    val strokeStyle = Stroke(width = spec.widthDp.dp.toPx(), cap = StrokeCap.Round)
                    val path = Path()
                    for (s in 0..RIBBON_SEGMENTS) {
                        val u = s.toFloat() / RIBBON_SEGMENTS
                        val x = -overshootPx + (width + overshootPx * 2f) * u
                        val wave1 = sin(u * TWO_PI * spec.freq + STATIC_RIBBON_TIME * spec.speed + spec.phase) * ampPx
                        val wave2 = cos(u * TWO_PI * 1.55f * spec.freq - STATIC_RIBBON_TIME * spec.speed * 0.6f + spec.phase * 1.3f) * (ampPx * 0.16f)
                        val y = baseY + wave1 + wave2
                        if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    Triple(path, ribbonColor(spec, colors.isDark), strokeStyle)
                }

                onDrawBehind {
                    drawRect(brush = baseBrush)
                    drawRect(brush = glowBrush)
                    for (i in cachedRibbons.indices) {
                        val (path, color, strokeStyle) = cachedRibbons[i]
                        drawPath(path = path, color = color, style = strokeStyle)
                    }
                }
            }
    )
}
