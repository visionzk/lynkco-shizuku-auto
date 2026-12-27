package io.github.lkyauto.lynkco.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private const val SPLASH_TOTAL_MS = 2750

// Exact SVG paths from android-2.0-ui-preview.html (viewBox 0 0 460 180)
private const val SPLASH_AMBER_PATH = "M40 88 C58 81, 80 76, 102 74"
private const val SPLASH_SILHOUETTE_07_PATH =
    "M32 122 C24 114, 24 102, 30 92 C39 81, 66 74, 144 70 " +
        "C168 46, 194 31, 232 28 C280 26, 330 35, 374 56 " +
        "C394 63, 412 65, 428 65 C436 77, 437 96, 428 114 " +
        "L380 123 C376 88, 318 88, 314 123 L137 123 C133 88, 75 88, 71 123 L32 122"
private const val SPLASH_TAIL_PATH = "M396 74 L433 74"

// Exact SVG paths from server/static/favicon.svg (viewBox 0 0 64 64), explicitly space-separated
internal const val CLOUD_HALO_PATH =
    "M 19.5 47.5 h 26.2 c 5.4 0 9.8 -4.2 9.8 -9.5 0 -4.7 -3.4 -8.6 -7.9 -9.4 " +
        "-0.6 -7.1 -6.6 -12.7 -13.9 -12.7 -5.9 0 -11 3.7 -13 8.9 " +
        "-1.1 -0.4 -2.2 -0.6 -3.4 -0.6 -5.2 0 -9.5 4.2 -9.5 9.4 0 0.6 0.1 1.2 0.2 1.8"
internal const val CLOUD_PRIMARY_PATH =
    "M 28.8 49 H 18.5 C 12.7 49 8 44.4 8 38.7 c 0 -5 3.6 -9.1 8.4 -10 " +
        "0.8 -3.8 4.2 -6.6 8.2 -6.6 1 0 1.9 0.2 2.8 0.5 " +
        "2.4 -4.7 7.3 -7.9 12.9 -7.9 7.8 0 14.2 6.2 14.5 13.9 " +
        "3.6 1.5 6.2 5 6.2 9.2 0 5.5 -4.5 10 -10.1 10 H 36.6"
internal const val CLOUD_CHECK_PATH = "M 24.5 34.8 l 6.2 6.4 L 44.2 27.6"

private val EaseDraw = CubicBezierEasing(0.32f, 0f, 0.2f, 1f)
private val EaseOutQuart = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

private fun segmentProgress(
    elapsedMs: Float,
    startMs: Float,
    durationMs: Float
): Float = ((elapsedMs - startMs) / durationMs).coerceIn(0f, 1f)

private fun parseSvgPath(d: String): Path = PathParser().parsePathString(d).toPath()

/**
 * 2.75s pure-vector splash overlay:
 * 破晓之光微闪 -> 单笔领克07轮廓 -> 尾灯微红 -> 黑线云朵对勾 Logo & CLOUDCHECK -> 淡出.
 * Includes a top-right "跳过" button and respects system ANIMATOR_DURATION_SCALE == 0f.
 */
@Composable
fun VectorSplashOverlay(
    onFinished: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    val reducedMotion = rememberIsReducedMotion()
    val density = LocalDensity.current
    val currentOnFinished by rememberUpdatedState(onFinished)
    var finished by remember { mutableStateOf(false) }

    fun finishOnce() {
        if (!finished) {
            finished = true
            currentOnFinished()
        }
    }

    val progressMs = remember { Animatable(0f) }

    LaunchedEffect(reducedMotion) {
        if (reducedMotion) {
            finishOnce()
            return@LaunchedEffect
        }
        progressMs.animateTo(
            targetValue = SPLASH_TOTAL_MS.toFloat(),
            animationSpec = tween(durationMillis = SPLASH_TOTAL_MS, easing = LinearEasing)
        )
        finishOnce()
    }

    if (finished) return

    val tMs = progressMs.value

    // Parsed vector paths & reusable PathMeasure segments
    val amberPath = remember { parseSvgPath(SPLASH_AMBER_PATH) }
    val silhouettePath = remember { parseSvgPath(SPLASH_SILHOUETTE_07_PATH) }
    val tailPath = remember { parseSvgPath(SPLASH_TAIL_PATH) }
    val haloPath = remember { parseSvgPath(CLOUD_HALO_PATH) }
    val cloudPath = remember { parseSvgPath(CLOUD_PRIMARY_PATH) }
    val checkPath = remember { parseSvgPath(CLOUD_CHECK_PATH) }

    val silhouetteMeasure = remember { PathMeasure().apply { setPath(silhouettePath, false) } }
    val cloudMeasure = remember { PathMeasure().apply { setPath(cloudPath, false) } }
    val checkMeasure = remember { PathMeasure().apply { setPath(checkPath, false) } }
    val segmentPath = remember { Path() }

    // Choreography curves matching android-2.0-ui-preview.html keyframes
    val amberT = segmentProgress(tMs, 140f, 750f)
    val amberAlpha = when {
        amberT <= 0f -> 0f
        amberT < 0.35f -> amberT / 0.35f
        amberT < 0.65f -> 1f - 0.75f * ((amberT - 0.35f) / 0.30f)
        else -> 0.25f + 0.65f * ((amberT - 0.65f) / 0.35f)
    }

    val silhouetteDraw = EaseDraw.transform(segmentProgress(tMs, 420f, 1050f))

    val tailT = segmentProgress(tMs, 1250f, 650f)
    val tailAlpha = when {
        tailT <= 0f -> 0f
        tailT < 0.45f -> tailT / 0.45f
        else -> 1f - 0.35f * ((tailT - 0.45f) / 0.55f)
    }

    val carFadeT = EaseOutQuart.transform(segmentProgress(tMs, 1595f, 385f))
    val carAlpha = 1f - carFadeT
    val carShiftY = with(density) { (-6f * carFadeT).dp.toPx() }
    val carScale = 1f - 0.015f * carFadeT

    val logoAlpha = FastOutSlowInEasing.transform(segmentProgress(tMs, 1600f, 420f))
    val cloudDraw = EaseOutQuart.transform(segmentProgress(tMs, 1680f, 680f))
    val checkDraw = FastOutSlowInEasing.transform(segmentProgress(tMs, 2080f, 380f))

    val wordT = EaseOutQuart.transform(segmentProgress(tMs, 2060f, 420f))
    val wordAlpha = wordT
    val wordShiftYPx = with(density) { (6f * (1f - wordT)).dp.toPx() }

    val overlayAlpha = 1f - FastOutSlowInEasing.transform(segmentProgress(tMs, 2350f, 400f))

    Box(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer { alpha = overlayAlpha }
            .drawBehind {
                drawRect(
                    brush = Brush.linearGradient(
                        colorStops = arrayOf(
                            0.0f to colors.bgHi,
                            0.52f to colors.bg,
                            1.0f to colors.bgLo
                        ),
                        start = Offset(size.width * 0.15f, 0f),
                        end = Offset(size.width * 0.85f, size.height)
                    )
                )
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {}
            )
    ) {
        TextButton(
            onClick = { finishOnce() },
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(top = 8.dp, end = 12.dp)
        ) {
            Text(
                text = "跳过",
                color = colors.muted,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
        }

        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(width = 320.dp, height = 156.dp),
            contentAlignment = Alignment.Center
        ) {
            // Stage 1: Dawn amber ping + Single-stroke Lynk & Co 07 fastback + tail light
            if (carAlpha > 0.001f) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            alpha = carAlpha
                            translationY = carShiftY
                            scaleX = carScale
                            scaleY = carScale
                        }
                ) {
                    val sx = size.width / 460f
                    val sy = size.height / 180f
                    val s = minOf(sx, sy)
                    val tx = (size.width - 460f * s) * 0.5f
                    val ty = (size.height - 180f * s) * 0.5f

                    withTransform({
                        translate(left = tx, top = ty)
                        scale(scaleX = s, scaleY = s, pivot = Offset.Zero)
                    }) {
                        // Amber hazard glow + core stroke
                        if (amberAlpha > 0.01f) {
                            drawPath(
                                path = amberPath,
                                color = colors.amberGlow.copy(alpha = colors.amberGlow.alpha * amberAlpha),
                                style = Stroke(width = 8.4f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                            )
                            drawPath(
                                path = amberPath,
                                color = colors.amber.copy(alpha = amberAlpha),
                                style = Stroke(width = 3.2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                            )
                        }

                        // Single-stroke 07 fastback silhouette
                        if (silhouetteDraw > 0.001f) {
                            segmentPath.reset()
                            silhouetteMeasure.getSegment(
                                startDistance = 0f,
                                stopDistance = silhouetteMeasure.length * silhouetteDraw,
                                destination = segmentPath,
                                startWithMoveTo = true
                            )
                            drawPath(
                                path = segmentPath,
                                color = colors.ink,
                                style = Stroke(width = 2.6f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                            )
                        }

                        // Rear micro-red tail light ping
                        if (tailAlpha > 0.01f) {
                            drawPath(
                                path = tailPath,
                                color = colors.tailGlow.copy(alpha = colors.tailGlow.alpha * tailAlpha),
                                style = Stroke(width = 8.2f, cap = StrokeCap.Round)
                            )
                            drawPath(
                                path = tailPath,
                                color = colors.tail.copy(alpha = tailAlpha),
                                style = Stroke(width = 3.2f, cap = StrokeCap.Round)
                            )
                        }
                    }
                }
            }

            // Stage 2: Black-line cloud checkmark logo + wordmark
            if (logoAlpha > 0.001f) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.graphicsLayer { alpha = logoAlpha }
                ) {
                    Canvas(modifier = Modifier.size(64.dp)) {
                        val s = minOf(size.width, size.height) / 64f
                        withTransform({
                            scale(scaleX = s, scaleY = s, pivot = Offset.Zero)
                        }) {
                            // Subtle 22% double-line echo halo fading in with primary contour
                            if (cloudDraw > 0.001f) {
                                withTransform({
                                    translate(left = 1.4f, top = -1.4f)
                                }) {
                                    drawPath(
                                        path = haloPath,
                                        color = colors.ink.copy(alpha = 0.22f * cloudDraw),
                                        style = Stroke(width = 1.4f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                                    )
                                }
                            }

                            if (cloudDraw > 0.001f) {
                                segmentPath.reset()
                                cloudMeasure.getSegment(
                                    startDistance = 0f,
                                    stopDistance = cloudMeasure.length * cloudDraw,
                                    destination = segmentPath,
                                    startWithMoveTo = true
                                )
                                drawPath(
                                    path = segmentPath,
                                    color = colors.ink,
                                    style = Stroke(width = 2.9f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                                )
                            }

                            if (checkDraw > 0.001f) {
                                segmentPath.reset()
                                checkMeasure.getSegment(
                                    startDistance = 0f,
                                    stopDistance = checkMeasure.length * checkDraw,
                                    destination = segmentPath,
                                    startWithMoveTo = true
                                )
                                drawPath(
                                    path = segmentPath,
                                    color = colors.ink,
                                    style = Stroke(width = 3.1f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.graphicsLayer {
                            alpha = wordAlpha
                            translationY = wordShiftYPx
                        }
                    ) {
                        Text(
                            text = "轻云签",
                            color = colors.ink,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 1.2.sp
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "CLOUDCHECK",
                            color = colors.subtle,
                            fontSize = 12.sp,
                            letterSpacing = 2.2.sp
                        )
                    }
                }
            }
        }
    }
}
