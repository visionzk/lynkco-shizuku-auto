package io.github.lkyauto.lynkco.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private val GlassShape = RoundedCornerShape(18.dp)
private val HairlineEase = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

/**
 * Translucent Mist Studio glass panel allowing underlying `MistSilkBackground` architectural
 * silk ribbons to remain softly visible beneath `1.dp` highlight hairlines.
 */
@Composable
fun MistGlassPanel(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = MistTheme.colors
    val surfaceColor = if (colors.isDark) Color(0x94252931) else Color(0x8CFFFFFF)
    val edgeColor = if (colors.isDark) Color(0x1EFFFFFF) else Color(0xDBFFFFFF)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(GlassShape)
            .background(surfaceColor)
            .border(1.dp, edgeColor, GlassShape),
        content = content
    )
}

/**
 * Ultra-sleek `42×24dp` architectural hairline toggle switch matching the Mist Studio prototype.
 */
@Composable
fun MistHairlineSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    activeColor: Color = MistTheme.colors.accent
) {
    val colors = MistTheme.colors
    val reducedMotion = rememberIsReducedMotion()
    val dur = if (reducedMotion) 0 else 200
    val frac by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = tween(durationMillis = dur, easing = HairlineEase),
        label = "hairSwitchFrac"
    )
    val trackFill by animateColorAsState(
        targetValue = if (checked) activeColor.copy(alpha = if (colors.isDark) 0.18f else 0.12f) else colors.barTrack,
        animationSpec = tween(durationMillis = dur),
        label = "hairSwitchFill"
    )
    val trackBorder by animateColorAsState(
        targetValue = if (checked) activeColor else colors.lineStrong,
        animationSpec = tween(durationMillis = dur),
        label = "hairSwitchBorder"
    )
    val knobColor by animateColorAsState(
        targetValue = if (checked) activeColor else Color.White,
        animationSpec = tween(durationMillis = dur),
        label = "hairSwitchKnob"
    )

    Box(
        modifier = modifier
            .width(42.dp)
            .height(24.dp)
            .alpha(if (enabled) 1f else 0.42f)
            .clip(CircleShape)
            .background(trackFill)
            .border(1.dp, trackBorder, CircleShape)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Switch,
                onClick = { onCheckedChange(!checked) }
            )
            .padding(3.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset(x = (18f * frac).dp)
                .size(16.dp)
                .clip(CircleShape)
                .background(knobColor)
        )
    }
}

@Composable
private fun rememberLoopIfActive(
    active: Boolean,
    durationMs: Int,
    initial: Float = 0f,
    target: Float = 1f,
    repeatMode: RepeatMode = RepeatMode.Restart,
    label: String = "loop"
): Float {
    val reducedMotion = rememberIsReducedMotion()
    if (!active || reducedMotion) return initial
    val transition = rememberInfiniteTransition(label = label)
    val state by transition.animateFloat(
        initialValue = initial,
        targetValue = target,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = durationMs, easing = LinearEasing),
            repeatMode = repeatMode
        ),
        label = "${label}_val"
    )
    return state
}

/**
 * Interactive top-down architectural wireframe Lynk & Co cabin & chassis Canvas synced strictly
 * to real/optimistic vehicle telemetry: mirrors fold when locked, sonar ring pulses on commands,
 * rear hatch opens, side windows dash-shift, amber headlamps double-flash, AC Bezier airflow
 * shifts cerulean <-> warm amber, and driver/passenger seats animate 1–3 heat waves or vent lines.
 */
@Composable
fun RemoteCabinVectorStage(
    locked: Boolean,
    trunkOpen: Boolean,
    windowState: String, // "closed" | "vent" | "open"
    acOn: Boolean,
    targetTemp: Double,
    rapidMode: Boolean,
    driverHeatLevel: Int,
    driverVentLevel: Int,
    passHeatLevel: Int,
    passVentLevel: Int,
    steeringHeat: Boolean,
    defrost: Boolean,
    cabinVent: Boolean,
    statusSummary: String,
    sonarSeq: Int,
    flashSeq: Int,
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    val reducedMotion = rememberIsReducedMotion()

    val mirrorFold by animateFloatAsState(
        targetValue = if (locked) 48f else 0f,
        animationSpec = tween(if (reducedMotion) 0 else 420, easing = HairlineEase),
        label = "cabinMirrorFold"
    )
    val trunkShift by animateFloatAsState(
        targetValue = if (trunkOpen) -8f else 0f,
        animationSpec = tween(if (reducedMotion) 0 else 420, easing = HairlineEase),
        label = "cabinTrunkShift"
    )

    // One-shot sonar ripple triggered by lock/unlock/refresh sequence bumps
    var lastSonar by remember { mutableIntStateOf(sonarSeq) }
    val sonarAnim = remember { Animatable(1f) }
    LaunchedEffect(sonarSeq) {
        if (sonarSeq != lastSonar) {
            lastSonar = sonarSeq
            if (!reducedMotion) {
                sonarAnim.snapTo(0f)
                sonarAnim.animateTo(1f, tween(1_150, easing = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)))
            }
        }
    }

    // One-shot amber twin-blade double-flash triggered by find-car sequence bumps
    var lastFlash by remember { mutableIntStateOf(flashSeq) }
    val flashAnim = remember { Animatable(0f) }
    LaunchedEffect(flashSeq) {
        if (flashSeq != lastFlash) {
            lastFlash = flashSeq
            if (flashSeq > 0) {
                flashAnim.snapTo(0f)
                flashAnim.animateTo(1f, tween(if (reducedMotion) 320 else 1_150, easing = LinearEasing))
            }
        }
    }

    val anySeatAnim = driverHeatLevel > 0 || driverVentLevel > 0 || passHeatLevel > 0 || passVentLevel > 0
    val flowPhase = rememberLoopIfActive(
        active = acOn || cabinVent || anySeatAnim,
        durationMs = if (rapidMode) 750 else 1_600,
        initial = 36f,
        target = 0f,
        label = "cabinFlow"
    )
    val heatCycle = rememberLoopIfActive(
        active = defrost || driverHeatLevel > 0 || passHeatLevel > 0,
        durationMs = 1_600,
        initial = 0f,
        target = 1f,
        label = "cabinHeat"
    )
    val spinDeg = rememberLoopIfActive(
        active = steeringHeat,
        durationMs = 3_200,
        initial = 0f,
        target = 360f,
        label = "steerOrbit"
    )

    val warmColor = if (colors.isDark) Color(0xFFE6B450) else Color(0xFFC97A16)
    val acColor = if (targetTemp >= 24.0) warmColor else colors.accent
    val carFill = if (colors.isDark) Color(0x0AFFFFFF) else Color(0x5CFFFFFF)
    val carGlass = if (colors.isDark) Color(0x0CE2E8F0) else Color(0x0C0F172A)

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(152.dp)
        ) {
            val sx = size.width / 360f
            val sy = size.height / 168f
            val s = minOf(sx, sy)
            val ox = (size.width - 360f * s) / 2f
            val oy = (size.height - 168f * s) / 2f
            fun p(x: Float, y: Float) = Offset(ox + x * s, oy + y * s)

            // 1. Expanding sonar ripple ellipse
            val sp = sonarAnim.value
            if (sp < 0.99f) {
                val scale = 0.84f + sp * 0.34f
                val alpha = (1f - sp) * 0.52f
                val rx = 146f * s * scale
                val ry = 58f * s * scale
                drawOval(
                    color = (if (locked) colors.ink else colors.accent).copy(alpha = alpha),
                    topLeft = Offset(ox + 180f * s - rx, oy + 84f * s - ry),
                    size = Size(rx * 2f, ry * 2f),
                    style = Stroke(
                        width = 1.1.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f * s, 5f * s))
                    )
                )
            }

            // 2. Amber headlamp & taillight double-flash glow
            val ft = flashAnim.value
            val flashAlpha = when {
                ft <= 0f || ft >= 1f -> 0f
                ft in 0.08f..0.28f -> 0.55f
                ft in 0.48f..0.68f -> 0.55f
                else -> 0.04f
            }
            if (flashAlpha > 0.05f) {
                val glow = colors.amber.copy(alpha = flashAlpha)
                drawOval(glow, p(296f, 46f), Size(32f * s, 16f * s))
                drawOval(glow, p(296f, 106f), Size(32f * s, 16f * s))
                drawOval(glow, p(33f, 49f), Size(26f * s, 14f * s))
                drawOval(glow, p(33f, 105f), Size(26f * s, 14f * s))
            }

            // 3. Outer Lynk & Co top-down silhouette (facing right)
            val bodyPath = Path().apply {
                moveTo(ox + 52f * s, oy + 50f * s)
                cubicTo(ox + 52f * s, oy + 38f * s, ox + 66f * s, oy + 34f * s, ox + 96f * s, oy + 34f * s)
                lineTo(ox + 258f * s, oy + 34f * s)
                cubicTo(ox + 290f * s, oy + 34f * s, ox + 314f * s, oy + 44f * s, ox + 316f * s, oy + 64f * s)
                lineTo(ox + 316f * s, oy + 104f * s)
                cubicTo(ox + 314f * s, oy + 124f * s, ox + 290f * s, oy + 134f * s, ox + 258f * s, oy + 134f * s)
                lineTo(ox + 96f * s, oy + 134f * s)
                cubicTo(ox + 66f * s, oy + 134f * s, ox + 52f * s, oy + 130f * s, ox + 52f * s, oy + 118f * s)
                close()
            }
            drawPath(bodyPath, color = carFill, style = Fill)
            drawPath(
                bodyPath,
                color = colors.ink,
                style = Stroke(width = 1.4.dp.toPx(), join = StrokeJoin.Round)
            )

            // 4. Rear trunk hatch swing line
            val hatchPath = Path().apply {
                val tx = trunkShift * s
                moveTo(ox + 58f * s + tx, oy + 56f * s)
                cubicTo(ox + 48f * s + tx, oy + 70f * s, ox + 48f * s + tx, oy + 98f * s, ox + 58f * s + tx, oy + 112f * s)
            }
            drawPath(
                hatchPath,
                color = if (trunkOpen) warmColor else colors.ink.copy(alpha = 0.72f),
                style = Stroke(
                    width = (if (trunkOpen) 1.7f else 1.05f).dp.toPx(),
                    cap = StrokeCap.Round,
                    pathEffect = if (trunkOpen) PathEffect.dashPathEffect(floatArrayOf(5f * s, 3f * s)) else null
                )
            )
            if (trunkOpen) {
                val dashEff = PathEffect.dashPathEffect(floatArrayOf(2.5f * s, 2.5f * s))
                drawLine(warmColor, p(40f, 70f), p(52f, 70f), strokeWidth = 1.dp.toPx(), pathEffect = dashEff)
                drawLine(warmColor, p(40f, 98f), p(52f, 98f), strokeWidth = 1.dp.toPx(), pathEffect = dashEff)
            }

            // 5. Windshield & rear glass
            val frontGlass = Path().apply {
                moveTo(ox + 222f * s, oy + 44f * s)
                cubicTo(ox + 244f * s, oy + 50f * s, ox + 254f * s, oy + 66f * s, ox + 254f * s, oy + 84f * s)
                cubicTo(ox + 254f * s, oy + 102f * s, ox + 244f * s, oy + 118f * s, ox + 222f * s, oy + 124f * s)
                lineTo(ox + 208f * s, oy + 116f * s)
                cubicTo(ox + 220f * s, oy + 104f * s, ox + 220f * s, oy + 64f * s, ox + 208f * s, oy + 52f * s)
                close()
            }
            drawPath(frontGlass, color = carGlass, style = Fill)
            drawPath(frontGlass, color = colors.ink, style = Stroke(width = 1.1.dp.toPx()))

            val rearGlass = Path().apply {
                moveTo(ox + 84f * s, oy + 48f * s)
                cubicTo(ox + 74f * s, oy + 62f * s, ox + 74f * s, oy + 106f * s, ox + 84f * s, oy + 120f * s)
                lineTo(ox + 108f * s, oy + 114f * s)
                cubicTo(ox + 102f * s, oy + 98f * s, ox + 102f * s, oy + 70f * s, ox + 108f * s, oy + 54f * s)
                close()
            }
            drawPath(rearGlass, color = carGlass, style = Fill)
            drawPath(rearGlass, color = colors.ink.copy(alpha = 0.85f), style = Stroke(width = 1.dp.toPx()))

            // 6. Side window hairline states
            val winEff = when (windowState) {
                "vent" -> PathEffect.dashPathEffect(floatArrayOf(8f * s, 4f * s))
                "open" -> PathEffect.dashPathEffect(floatArrayOf(3f * s, 6f * s))
                else -> null
            }
            val winClr = if (windowState == "closed") colors.ink.copy(alpha = 0.8f) else colors.accent
            val winStroke = (if (windowState == "closed") 1.05f else 1.85f).dp.toPx()
            drawLine(winClr, p(114f, 40f), p(216f, 40f), strokeWidth = winStroke, cap = StrokeCap.Round, pathEffect = winEff)
            drawLine(winClr, p(114f, 128f), p(216f, 128f), strokeWidth = winStroke, cap = StrokeCap.Round, pathEffect = winEff)

            // 7. Folding side mirrors synced with lock state
            rotate(degrees = mirrorFold, pivot = p(224f, 36f)) {
                val mp = Path().apply {
                    moveTo(ox + 224f * s, oy + 34f * s)
                    lineTo(ox + 216f * s, oy + 18f * s)
                    cubicTo(ox + 215f * s, oy + 15f * s, ox + 222f * s, oy + 14f * s, ox + 226f * s, oy + 19f * s)
                    lineTo(ox + 229f * s, oy + 34f * s)
                }
                drawPath(mp, color = carFill, style = Fill)
                drawPath(mp, color = colors.ink, style = Stroke(width = 1.15.dp.toPx()))
            }
            rotate(degrees = -mirrorFold, pivot = p(224f, 132f)) {
                val mp = Path().apply {
                    moveTo(ox + 224f * s, oy + 134f * s)
                    lineTo(ox + 216f * s, oy + 150f * s)
                    cubicTo(ox + 215f * s, oy + 153f * s, ox + 222f * s, oy + 154f * s, ox + 226f * s, oy + 149f * s)
                    lineTo(ox + 229f * s, oy + 134f * s)
                }
                drawPath(mp, color = carFill, style = Fill)
                drawPath(mp, color = colors.ink, style = Stroke(width = 1.15.dp.toPx()))
            }

            // 8. Twin-blade DRL & rear lamp hairlines
            drawLine(colors.ink, p(294f, 45f), p(306f, 50f), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
            drawLine(colors.ink, p(294f, 123f), p(306f, 118f), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
            drawLine(colors.tail.copy(alpha = 0.72f), p(56f, 54f), p(66f, 54f), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
            drawLine(colors.tail.copy(alpha = 0.72f), p(56f, 114f), p(66f, 114f), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)

            // 9. Windshield defrost waves
            if (defrost) {
                for (idx in 0..2) {
                    val shift = sin((heatCycle + idx * 0.33f) * 2f * PI.toFloat()) * 3f * s
                    val yBase = (62f + idx * 16f) * s
                    val x = (if (idx == 1) 240f else 236f) * s
                    val wave = Path().apply {
                        moveTo(ox + x, oy + yBase + shift)
                        cubicTo(ox + x + 4f * s, oy + yBase + 4f * s + shift, ox + x - 4f * s, oy + yBase + 8f * s + shift, ox + x, oy + yBase + 12f * s + shift)
                    }
                    drawPath(wave, color = colors.accent.copy(alpha = 0.85f), style = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round))
                }
            }

            // 10. Seats (driver lower / passenger upper for LHD top-down view)
            drawCabinSeat(ox, oy, s, 178f, 102f, driverHeatLevel, driverVentLevel, heatCycle, flowPhase, warmColor, colors.accent, colors.lineStrong)
            drawCabinSeat(ox, oy, s, 178f, 66f, passHeatLevel, passVentLevel, heatCycle, flowPhase, warmColor, colors.accent, colors.lineStrong)

            // Rear bench silhouette
            drawRoundRect(
                color = colors.lineStrong,
                topLeft = p(116f, 54f),
                size = Size(24f * s, 60f * s),
                cornerRadius = CornerRadius(8f * s, 8f * s),
                style = Stroke(width = 1.dp.toPx())
            )

            // 11. Steering wheel ring + warm halo
            drawCircle(
                color = if (steeringHeat) warmColor else colors.muted,
                radius = 7f * s,
                center = p(204f, 102f),
                style = Stroke(width = (if (steeringHeat) 2.0f else 1.1f).dp.toPx())
            )
            if (steeringHeat) {
                rotate(degrees = spinDeg, pivot = p(204f, 102f)) {
                    drawCircle(
                        color = warmColor.copy(alpha = 0.82f),
                        radius = 10.5f * s,
                        center = p(204f, 102f),
                        style = Stroke(
                            width = 1.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.5f * s, 3.5f * s))
                        )
                    )
                }
            }

            // 12. Animated AC Bezier airflow ribbons
            if (acOn) {
                val eff = PathEffect.dashPathEffect(floatArrayOf(8f * s, 6f * s), phase = flowPhase * s)
                val rib1 = Path().apply {
                    moveTo(ox + 214f * s, oy + 72f * s)
                    cubicTo(ox + 192f * s, oy + 68f * s, ox + 166f * s, oy + 58f * s, ox + 128f * s, oy + 64f * s)
                }
                val rib2 = Path().apply {
                    moveTo(ox + 216f * s, oy + 84f * s)
                    cubicTo(ox + 188f * s, oy + 84f * s, ox + 158f * s, oy + 84f * s, ox + 122f * s, oy + 84f * s)
                }
                val rib3 = Path().apply {
                    moveTo(ox + 214f * s, oy + 96f * s)
                    cubicTo(ox + 192f * s, oy + 100f * s, ox + 166f * s, oy + 110f * s, ox + 128f * s, oy + 104f * s)
                }
                val strokeAir = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, pathEffect = eff)
                drawPath(rib1, color = acColor.copy(alpha = 0.9f), style = strokeAir)
                drawPath(rib2, color = acColor.copy(alpha = 0.95f), style = strokeAir)
                drawPath(rib3, color = acColor.copy(alpha = 0.9f), style = strokeAir)
            }

            // 13. Side window cabin ventilation breeze
            if (cabinVent) {
                val eff = PathEffect.dashPathEffect(floatArrayOf(6f * s, 6f * s), phase = flowPhase * s)
                val bTop = Path().apply {
                    moveTo(ox + 132f * s, oy + 32f * s)
                    cubicTo(ox + 164f * s, oy + 26f * s, ox + 186f * s, oy + 26f * s, ox + 212f * s, oy + 32f * s)
                }
                val bBot = Path().apply {
                    moveTo(ox + 132f * s, oy + 136f * s)
                    cubicTo(ox + 164f * s, oy + 142f * s, ox + 186f * s, oy + 142f * s, ox + 212f * s, oy + 136f * s)
                }
                val bStroke = Stroke(width = 1.2.dp.toPx(), cap = StrokeCap.Round, pathEffect = eff)
                drawPath(bTop, color = colors.accent.copy(alpha = 0.8f), style = bStroke)
                drawPath(bBot, color = colors.accent.copy(alpha = 0.8f), style = bStroke)
            }
        }

        if (statusSummary.isNotBlank()) {
            Text(
                text = statusSummary,
                color = colors.muted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(top = 2.dp, bottom = 4.dp)
            )
        }
    }
}

private fun DrawScope.drawCabinSeat(
    ox: Float,
    oy: Float,
    s: Float,
    cx: Float,
    cy: Float,
    heatLvl: Int,
    ventLvl: Int,
    heatCycle: Float,
    flowPhase: Float,
    warmColor: Color,
    coolColor: Color,
    idleBorder: Color
) {
    val activeStroke = when {
        heatLvl > 0 -> warmColor
        ventLvl > 0 -> coolColor
        else -> idleBorder
    }
    val tint = when {
        heatLvl > 0 -> warmColor.copy(alpha = 0.14f)
        ventLvl > 0 -> coolColor.copy(alpha = 0.14f)
        else -> Color.Transparent
    }
    if (tint != Color.Transparent) {
        drawRoundRect(
            color = tint,
            topLeft = Offset(ox + (cx - 12f) * s, oy + (cy - 13f) * s),
            size = Size(24f * s, 26f * s),
            cornerRadius = CornerRadius(6f * s, 6f * s)
        )
    }
    drawRoundRect(
        color = activeStroke,
        topLeft = Offset(ox + (cx - 12f) * s, oy + (cy - 13f) * s),
        size = Size(24f * s, 26f * s),
        cornerRadius = CornerRadius(6f * s, 6f * s),
        style = Stroke(width = 1.15.dp.toPx())
    )
    drawRoundRect(
        color = activeStroke,
        topLeft = Offset(ox + (cx - 8f) * s, oy + (cy - 16f) * s),
        size = Size(16f * s, 4f * s),
        cornerRadius = CornerRadius(2f * s, 2f * s),
        style = Stroke(width = 1.dp.toPx())
    )
    if (heatLvl > 0) {
        val offsets = listOf(-6f, 0f, 6f).take(heatLvl.coerceIn(1, 3))
        offsets.forEachIndexed { idx, dx ->
            val yOff = sin((heatCycle + idx * 0.25f) * 2f * PI.toFloat()) * 2.5f * s
            val path = Path().apply {
                moveTo(ox + (cx + dx - 1.4f) * s, oy + (cy + 6f) * s + yOff)
                cubicTo(
                    ox + (cx + dx + 2f) * s, oy + (cy + 2f) * s + yOff,
                    ox + (cx + dx - 2f) * s, oy + (cy - 2f) * s + yOff,
                    ox + (cx + dx + 1.4f) * s, oy + (cy - 6f) * s + yOff
                )
            }
            drawPath(path, color = warmColor, style = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round))
        }
    } else if (ventLvl > 0) {
        val offsets = listOf(-6f, 0f, 6f).take(ventLvl.coerceIn(1, 3))
        val eff = PathEffect.dashPathEffect(floatArrayOf(4f * s, 4f * s), phase = flowPhase * s)
        offsets.forEach { dx ->
            drawLine(
                color = coolColor,
                start = Offset(ox + (cx + dx) * s, oy + (cy - 7f) * s),
                end = Offset(ox + (cx + dx) * s, oy + (cy + 7f) * s),
                strokeWidth = 1.25.dp.toPx(),
                cap = StrokeCap.Round,
                pathEffect = eff
            )
        }
    }
}

/**
 * Animated wireframe high-voltage battery & energy-flow vector stage for the Charging Management tab.
 */
@Composable
fun RemoteBatteryVectorStage(
    socPct: Double?,
    targetSoc: Int,
    isPluggedIn: Boolean,
    isCharging: Boolean,
    isSuperCharging: Boolean,
    isScheduledCharging: Boolean,
    statusLabel: String,
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    val safeSoc = (socPct ?: 0.0).coerceIn(0.0, 100.0).toFloat()
    val animSoc by animateFloatAsState(
        targetValue = safeSoc,
        animationSpec = tween(if (rememberIsReducedMotion()) 0 else 420, easing = HairlineEase),
        label = "batSocAnim"
    )
    val flowPhase = rememberLoopIfActive(
        active = isPluggedIn || isCharging,
        durationMs = if (isSuperCharging) 650 else 1_550,
        initial = 32f,
        target = 0f,
        label = "batEnergyFlow"
    )
    val orbitDeg = rememberLoopIfActive(
        active = isScheduledCharging,
        durationMs = 8_000,
        initial = 0f,
        target = 360f,
        label = "batSchedOrbit"
    )

    val lineColor = when {
        isSuperCharging || isCharging -> colors.charge
        isScheduledCharging -> colors.accent
        else -> colors.ink
    }
    val fillTint = if (isCharging || isSuperCharging) colors.charge.copy(alpha = 0.14f) else colors.accent.copy(alpha = 0.11f)
    val carFill = if (colors.isDark) Color(0x0AFFFFFF) else Color(0x5CFFFFFF)

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(114.dp)
        ) {
            val s = minOf(size.width / 360f, size.height / 120f)
            val ox = (size.width - 360f * s) / 2f
            val oy = (size.height - 120f * s) / 2f
            fun p(x: Float, y: Float) = Offset(ox + x * s, oy + y * s)

            // Incoming charging cable
            drawLine(colors.lineStrong, p(12f, 60f), p(66f, 60f), strokeWidth = 1.4.dp.toPx(), cap = StrokeCap.Round)
            if (isPluggedIn || isCharging) {
                drawLine(
                    color = lineColor,
                    start = p(12f, 60f),
                    end = p(78f, 60f),
                    strokeWidth = (if (isSuperCharging) 2.4f else 1.7f).dp.toPx(),
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(
                        floatArrayOf((if (isSuperCharging) 10f else 6f) * s, 6f * s),
                        phase = flowPhase * s
                    )
                )
            }

            // Connector head
            drawRoundRect(carFill, p(64f, 51f), Size(16f * s, 18f * s), CornerRadius(4f * s, 4f * s))
            drawRoundRect(
                color = if (isPluggedIn || isCharging) lineColor else colors.ink,
                topLeft = p(64f, 51f),
                size = Size(16f * s, 18f * s),
                cornerRadius = CornerRadius(4f * s, 4f * s),
                style = Stroke(width = 1.25.dp.toPx())
            )

            // Scheduled orbital ring
            if (isScheduledCharging) {
                rotate(degrees = orbitDeg, pivot = p(72f, 60f)) {
                    drawCircle(
                        color = colors.accent,
                        radius = 16f * s,
                        center = p(72f, 60f),
                        style = Stroke(
                            width = 1.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f * s, 5f * s))
                        )
                    )
                }
            }

            // Outer battery pack wireframe
            drawRoundRect(carFill, p(86f, 28f), Size(198f * s, 64f * s), CornerRadius(12f * s, 12f * s))
            drawRoundRect(
                colors.ink,
                p(86f, 28f),
                Size(198f * s, 64f * s),
                CornerRadius(12f * s, 12f * s),
                style = Stroke(width = 1.35.dp.toPx())
            )
            drawRoundRect(
                colors.ink,
                p(286f, 48f),
                Size(7f * s, 24f * s),
                CornerRadius(3f * s, 3f * s),
                style = Stroke(width = 1.2.dp.toPx())
            )

            // SOC soft fill
            val fillW = 1.94f * animSoc * s
            if (fillW > 1f) {
                drawRoundRect(
                    color = fillTint,
                    topLeft = p(88f, 30f),
                    size = Size(fillW, 60f * s),
                    cornerRadius = CornerRadius(10f * s, 10f * s)
                )
            }

            // 7 internal cell dividers
            for (i in 1..7) {
                val x = 86f + i * 24.75f
                drawLine(colors.line, p(x, 36f), p(x, 84f), strokeWidth = 1.dp.toPx())
            }

            // Target SOC movable dashed marker
            val safeTarget = targetSoc.coerceIn(50, 100)
            val tx = 88f + 1.94f * safeTarget
            drawLine(
                color = colors.ink,
                start = p(tx, 20f),
                end = p(tx, 100f),
                strokeWidth = 1.25.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f * s, 3f * s))
            )

            val labelPaint = android.graphics.Paint().apply {
                isAntiAlias = true
                color = colors.muted.toArgb()
                textSize = 11f * s
                textAlign = android.graphics.Paint.Align.CENTER
                typeface = android.graphics.Typeface.MONOSPACE
            }
            drawContext.canvas.nativeCanvas.drawText("${safeTarget}%", ox + tx * s, oy + 14f * s, labelPaint)

            val socPaint = android.graphics.Paint().apply {
                isAntiAlias = true
                color = colors.ink.toArgb()
                textSize = 27f * s
                textAlign = android.graphics.Paint.Align.CENTER
                typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.NORMAL)
            }
            val socText = if (socPct != null) "${socPct.roundToInt()}%" else "--%"
            drawContext.canvas.nativeCanvas.drawText(socText, ox + 185f * s, oy + 68f * s, socPaint)
        }

        Text(
            text = statusLabel,
            color = if (isCharging || isSuperCharging) colors.charge else colors.muted,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(top = 2.dp, bottom = 6.dp)
        )
    }
}

/**
 * Minimalist 24-hour architectural hairline ruler showing the scheduled/peak-valley charge window.
 */
@Composable
fun ValleyTimelineRuler(
    startHm: String,
    endHm: String,
    enabled: Boolean,
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    fun toFrac(hm: String): Float? {
        val parts = hm.trim().split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return (h * 60 + m) / 1440f
    }
    val sp = toFrac(startHm)
    val ep = toFrac(endHm)

    Column(modifier = modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(18.dp)
        ) {
            val baseY = size.height
            if (enabled && sp != null && ep != null) {
                val band = colors.accent.copy(alpha = 0.14f)
                val capStroke = 1.5.dp.toPx()
                if (ep <= sp) {
                    val x1 = sp * size.width
                    val x2 = ep * size.width
                    drawRect(band, Offset(x1, 4.dp.toPx()), Size(size.width - x1, baseY - 4.dp.toPx()))
                    drawLine(colors.accent, Offset(x1, 4.dp.toPx()), Offset(size.width, 4.dp.toPx()), strokeWidth = capStroke)
                    drawRect(band, Offset(0f, 4.dp.toPx()), Size(x2, baseY - 4.dp.toPx()))
                    drawLine(colors.accent, Offset(0f, 4.dp.toPx()), Offset(x2, 4.dp.toPx()), strokeWidth = capStroke)
                } else {
                    val x1 = sp * size.width
                    val x2 = ep * size.width
                    drawRect(band, Offset(x1, 4.dp.toPx()), Size(x2 - x1, baseY - 4.dp.toPx()))
                    drawLine(colors.accent, Offset(x1, 4.dp.toPx()), Offset(x2, 4.dp.toPx()), strokeWidth = capStroke)
                }
            }
            drawLine(colors.lineStrong, Offset(0f, baseY), Offset(size.width, baseY), strokeWidth = 1.dp.toPx())
            listOf(0f, 0.25f, 0.5f, 0.75f, 1f).forEach { f ->
                val tx = (f * size.width).coerceIn(0.5f, size.width - 0.5f)
                drawLine(colors.lineStrong, Offset(tx, baseY - 5.dp.toPx()), Offset(tx, baseY), strokeWidth = 1.dp.toPx())
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 3.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            listOf("00", "06", "12", "18", "24").forEach { lbl ->
                Text(lbl, color = colors.subtle, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

/**
 * Animated concentric hairline biometric ring icon used in the high-risk confirmation bottom sheet.
 */
@Composable
fun BiometricRingVectorIcon(
    color: Color,
    modifier: Modifier = Modifier
) {
    val orbitDeg = rememberLoopIfActive(active = true, durationMs = 7_500, initial = 0f, target = 360f, label = "bioOrbit")
    val pulse = rememberLoopIfActive(active = true, durationMs = 1_800, initial = 0.3f, target = 0.9f, repeatMode = RepeatMode.Reverse, label = "bioPulse")
    Canvas(modifier = modifier.size(52.dp)) {
        val s = size.minDimension / 64f
        val c = Offset(size.width / 2f, size.height / 2f)
        drawCircle(color.copy(alpha = 0.22f * pulse), radius = 27f * s, center = c, style = Stroke(width = 1.1.dp.toPx()))
        rotate(degrees = orbitDeg, pivot = c) {
            drawCircle(
                color.copy(alpha = 0.5f),
                radius = 21f * s,
                center = c,
                style = Stroke(width = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f * s, 4f * s)))
            )
        }
        val fp1 = Path().apply {
            moveTo(24f * s, 34f * s)
            cubicTo(24f * s, 29f * s, 27.6f * s, 25.5f * s, 32f * s, 25.5f * s)
            cubicTo(36.4f * s, 25.5f * s, 40f * s, 29f * s, 40f * s, 34f * s)
            cubicTo(40f * s, 38f * s, 39.2f * s, 41.5f * s, 37.5f * s, 44f * s)
        }
        val fp2 = Path().apply {
            moveTo(28f * s, 34f * s)
            cubicTo(28f * s, 31.5f * s, 29.8f * s, 29.5f * s, 32f * s, 29.5f * s)
            cubicTo(34.2f * s, 29.5f * s, 36f * s, 31.5f * s, 36f * s, 34f * s)
            cubicTo(36f * s, 37.2f * s, 35.4f * s, 40f * s, 34.2f * s, 42.5f * s)
        }
        val st = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round)
        drawPath(fp1, color = color, style = st)
        drawPath(fp2, color = color, style = st)
        drawLine(color, Offset(32f * s, 33f * s), Offset(32f * s, 39f * s), strokeWidth = 1.3.dp.toPx(), cap = StrokeCap.Round)
    }
}

/* ---- Minimalist 1.35dp Hairline Vector Icons ---- */

@Composable
fun LockVectorIcon(unlocked: Boolean, color: Color, size: Dp = 18.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val s = this.size.minDimension / 24f
        val st = Stroke(width = 1.35.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawRoundRect(color, Offset(6f * s, 11f * s), Size(12f * s, 9f * s), CornerRadius(2f * s, 2f * s), style = st)
        val shackle = Path().apply {
            moveTo(8.5f * s, 11f * s)
            lineTo(8.5f * s, 8f * s)
            if (unlocked) {
                cubicTo(8.5f * s, 5.2f * s, 13.5f * s, 4.4f * s, 15.2f * s, 6.6f * s)
            } else {
                cubicTo(8.5f * s, 5.2f * s, 15.5f * s, 5.2f * s, 15.5f * s, 8f * s)
                lineTo(15.5f * s, 11f * s)
            }
        }
        drawPath(shackle, color, style = st)
    }
}

@Composable
fun TrunkVectorIcon(color: Color, size: Dp = 18.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val s = this.size.minDimension / 24f
        val st = Stroke(width = 1.35.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawLine(color, Offset(4f * s, 17f * s), Offset(20f * s, 17f * s), strokeWidth = st.width, cap = StrokeCap.Round)
        val body = Path().apply {
            moveTo(6f * s, 17f * s)
            lineTo(8f * s, 10f * s)
            lineTo(16f * s, 10f * s)
            lineTo(18f * s, 17f * s)
        }
        drawPath(body, color, style = st)
        drawLine(color, Offset(10f * s, 10f * s), Offset(8f * s, 5f * s), strokeWidth = st.width, cap = StrokeCap.Round)
    }
}

@Composable
fun FlashVectorIcon(color: Color, size: Dp = 18.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val s = this.size.minDimension / 24f
        val c = Offset(12f * s, 12f * s)
        val st = Stroke(width = 1.35.dp.toPx(), cap = StrokeCap.Round)
        drawCircle(color, radius = 4f * s, center = c, style = st)
        for (deg in 0 until 360 step 45) {
            val rad = deg * PI.toFloat() / 180f
            val r0 = 7f * s
            val r1 = 9.5f * s
            drawLine(
                color,
                Offset(c.x + cos(rad) * r0, c.y + sin(rad) * r0),
                Offset(c.x + cos(rad) * r1, c.y + sin(rad) * r1),
                strokeWidth = st.width,
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
fun RefreshVectorIcon(color: Color, size: Dp = 16.dp, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension / 24f
        val st = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawArc(
            color = color,
            startAngle = -45f,
            sweepAngle = 315f,
            useCenter = false,
            topLeft = Offset(4f * s, 4f * s),
            size = Size(16f * s, 16f * s),
            style = st
        )
        drawLine(color, Offset(20f * s, 4f * s), Offset(20f * s, 9f * s), strokeWidth = st.width, cap = StrokeCap.Round)
        drawLine(color, Offset(20f * s, 9f * s), Offset(15f * s, 9f * s), strokeWidth = st.width, cap = StrokeCap.Round)
    }
}

@Composable
fun AcFanVectorIcon(spinning: Boolean, fast: Boolean, color: Color, size: Dp = 16.dp) {
    val angle = rememberLoopIfActive(
        active = spinning,
        durationMs = if (fast) 1_400 else 2_800,
        initial = 0f,
        target = 360f,
        label = "acFanSpin"
    )
    Canvas(
        modifier = Modifier
            .size(size)
            .graphicsLayer { rotationZ = angle }
    ) {
        val s = this.size.minDimension / 24f
        val st = Stroke(width = 1.35.dp.toPx(), cap = StrokeCap.Round)
        drawCircle(color, radius = 2f * s, center = Offset(12f * s, 12f * s), style = st)
        for (deg in listOf(0f, 90f, 180f, 270f)) {
            rotate(degrees = deg, pivot = Offset(12f * s, 12f * s)) {
                val blade = Path().apply {
                    moveTo(12f * s, 10f * s)
                    cubicTo(12f * s, 6f * s, 16f * s, 4f * s, 18f * s, 7f * s)
                    cubicTo(19f * s, 9.5f * s, 16f * s, 11f * s, 14f * s, 11f * s)
                }
                drawPath(blade, color, style = st)
            }
        }
    }
}

@Composable
fun SeatVectorIcon(color: Color, size: Dp = 16.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val s = this.size.minDimension / 24f
        val st = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val p = Path().apply {
            moveTo(7f * s, 5f * s)
            lineTo(7f * s, 14f * s)
            cubicTo(7f * s, 15.2f * s, 7.8f * s, 16f * s, 9f * s, 16f * s)
            lineTo(16f * s, 16f * s)
        }
        drawPath(p, color, style = st)
        drawLine(color, Offset(9f * s, 16f * s), Offset(9f * s, 19f * s), strokeWidth = st.width, cap = StrokeCap.Round)
        drawLine(color, Offset(16f * s, 16f * s), Offset(18f * s, 19f * s), strokeWidth = st.width, cap = StrokeCap.Round)
    }
}

@Composable
fun SteeringVectorIcon(color: Color, size: Dp = 16.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val s = this.size.minDimension / 24f
        val c = Offset(12f * s, 12f * s)
        val st = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round)
        drawCircle(color, radius = 8f * s, center = c, style = st)
        drawCircle(color, radius = 2f * s, center = c, style = st)
        drawLine(color, Offset(4.5f * s, 11f * s), Offset(10f * s, 11f * s), strokeWidth = st.width, cap = StrokeCap.Round)
        drawLine(color, Offset(14f * s, 11f * s), Offset(19.5f * s, 11f * s), strokeWidth = st.width, cap = StrokeCap.Round)
        drawLine(color, Offset(12f * s, 14f * s), Offset(12f * s, 20f * s), strokeWidth = st.width, cap = StrokeCap.Round)
    }
}

@Composable
fun DefrostVectorIcon(color: Color, size: Dp = 16.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val s = this.size.minDimension / 24f
        val st = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val glass = Path().apply {
            moveTo(4f * s, 15f * s)
            lineTo(7f * s, 7f * s)
            lineTo(17f * s, 7f * s)
            lineTo(20f * s, 15f * s)
            quadraticTo(12f * s, 18.5f * s, 4f * s, 15f * s)
        }
        drawPath(glass, color, style = st)
        for (x in listOf(9f, 12f, 15f)) {
            drawLine(color, Offset(x * s, 10f * s), Offset(x * s, 13.5f * s), strokeWidth = st.width, cap = StrokeCap.Round)
        }
    }
}

@Composable
fun CabinVentVectorIcon(color: Color, size: Dp = 16.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val s = this.size.minDimension / 24f
        val st = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round)
        drawLine(color, Offset(3f * s, 9f * s), Offset(16f * s, 9f * s), strokeWidth = st.width, cap = StrokeCap.Round)
        drawLine(color, Offset(3f * s, 13f * s), Offset(19f * s, 13f * s), strokeWidth = st.width, cap = StrokeCap.Round)
        drawLine(color, Offset(3f * s, 17f * s), Offset(12f * s, 17f * s), strokeWidth = st.width, cap = StrokeCap.Round)
    }
}
