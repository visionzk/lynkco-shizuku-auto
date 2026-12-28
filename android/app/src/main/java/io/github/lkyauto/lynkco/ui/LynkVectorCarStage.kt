package io.github.lkyauto.lynkco.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix as AndroidMatrix
import android.graphics.Paint as AndroidPaint
import android.graphics.Typeface
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lkyauto.lynkco.protocol.VehicleGricStatus
import io.github.lkyauto.lynkco.protocol.VehicleTireInfo
import io.github.lkyauto.lynkco.protocol.phase
import java.io.File
import java.io.InputStream
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val StageSnapEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
private val CoverCardShape = RoundedCornerShape(22.dp)

@Stable
class LynkCarStageDragState(
    initialProgress: Float,
    val scope: CoroutineScope,
    val reducedMotion: Boolean
) {
    var progress by mutableFloatStateOf(initialProgress.coerceIn(0f, 1f))
        private set
    var isDragging by mutableStateOf(false)
        private set
    private var snapJob: Job? = null
    var onProgressChanged: ((Float) -> Unit)? = null

    private fun updateProgress(value: Float) {
        progress = value
        onProgressChanged?.invoke(value)
    }

    fun cancelSnap() {
        snapJob?.cancel()
        snapJob = null
    }

    fun beginDrag() {
        cancelSnap()
        isDragging = true
    }

    fun dragBy(deltaPx: Float, dragRangePx: Float) {
        if (dragRangePx <= 0f) return
        // A second pointer event or release can arrive before a launched coroutine runs.
        updateProgress((progress + deltaPx / dragRangePx).coerceIn(0f, 1f))
    }

    fun endDrag(velocityYPxPerSec: Float, flingThresholdPxPerSec: Float) {
        val target = when {
            velocityYPxPerSec > flingThresholdPxPerSec -> 1f
            velocityYPxPerSec < -flingThresholdPxPerSec -> 0f
            progress > 0.38f -> 1f
            else -> 0f
        }
        isDragging = false
        snapTo(target)
    }

    fun cancelDrag() {
        isDragging = false
        snapTo(if (progress > 0.38f) 1f else 0f)
    }

    fun snapTo(target: Float) {
        val clampedTarget = target.coerceIn(0f, 1f)
        cancelSnap()
        if (reducedMotion || progress == clampedTarget) {
            updateProgress(clampedTarget)
            return
        }
        snapJob = scope.launch {
            animate(
                initialValue = progress,
                targetValue = clampedTarget,
                animationSpec = tween(durationMillis = 480, easing = StageSnapEasing)
            ) { value, _ -> updateProgress(value) }
        }
    }
}

@Composable
fun rememberLynkCarStageDragState(initialProgress: Float = 0f): LynkCarStageDragState {
    val scope = rememberCoroutineScope()
    val reducedMotion = rememberIsReducedMotion()
    return remember(scope, reducedMotion) {
        LynkCarStageDragState(
            initialProgress = initialProgress,
            scope = scope,
            reducedMotion = reducedMotion
        )
    }
}

/**
 * Interactive Mist Studio multi-generation Lynk & Co black-line vector stage with pointer-driven
 * pull-down 3D rotation (`0f` Side Profile <-> `1f` Overhead 4-Wheel Tire Pressure / Temp / ODO).
 *
 * Visual & functional invariants aligned verbatim with `android-2.0-ui-preview.html`:
 * - Stationary vehicles render 100% pure ink black strokes (`MistTheme.colors.ink`, silver-white in dark mode)
 *   with ZERO floating colored lines.
 * - Twin-5-spoke wheels spin counter-clockwise around exact axle centers when `isDriving == true`.
 * - Authentic amber hazard / turn indicators flash on [flashSeq] increment (`1150ms` double flash)
 *   or loop continuously when [hazardActive] is `true` (`920ms` automotive relay cadence).
 * - Driving mode (`vehicleStatus?.security?.isDriving == true`) adds subtle sprung-body suspension bounce,
 *   animated dashed road lines, flowing aerodynamic wind streaks, soft low-beam cone, and running tail strip,
 *   showing real `speedKmh` & `gearLabel` ONLY when non-null (never fabricating numbers).
 * - 4-door independent hinge animations: overhead 44° front / 40° rear swing with tap-to-toggle & mirror sync,
 *   plus side-view 2.5D perspective door opening synced to the same door states.
 * - Safe downsampled custom cover decoding via `ContentResolver` + `BitmapFactory` on `Dispatchers.IO`
 *   with automatic graceful fallback to the vector stage on decode error.
 */
@Composable
fun LynkVectorCarStage(
    model: LynkCarModel,
    vehicleStatus: VehicleGricStatus?,
    customCoverUri: String = "",
    flashSeq: Int = 0,
    hazardActive: Boolean = false,
    onDoorToggle: (LynkDoorPosition) -> Unit = {},
    onSwitchModel: ((LynkCarModel) -> Unit)? = null,
    modifier: Modifier = Modifier,
    initialOverheadProgress: Float = 0f,
    overheadProgressState: MutableFloatState? = null,
    stageDragState: LynkCarStageDragState? = null,
    onOverheadProgressChanged: ((Float) -> Unit)? = null
) {
    val colors = MistTheme.colors
    val reducedMotion = rememberIsReducedMotion()
    val density = LocalDensity.current
    val context = LocalContext.current

    val security = vehicleStatus?.security
    val isDriving = security?.isDriving == true
    val isCentralLocked = security?.centralLocked != false && security?.doorsOpenCount == 0
    val isTrunkOpen = security?.trunkOpen == true && !isDriving
    val isAcActive = vehicleStatus?.climate?.let {
        it.acOn == true || it.preClimateActive == true || it.rapidCoolActive == true || it.rapidWarmActive == true
    } == true
    val isCharging = vehicleStatus?.charging?.phase?.isCharging == true && !isDriving

    // Doors and mirrors STRICTLY reflect real vehicle telemetry state (no local tap-to-toggle overrides)
    fun isDoorOpen(pos: LynkDoorPosition): Boolean {
        if (isDriving) return false
        return isVehicleDoorOpen(security, pos)
    }

    val doorAnimSpec = tween<Float>(
        durationMillis = if (reducedMotion) 0 else 460,
        easing = StageSnapEasing
    )
    val flProgress by animateFloatAsState(if (isDoorOpen(LynkDoorPosition.FL)) 1f else 0f, doorAnimSpec, label = "doorFL")
    val frProgress by animateFloatAsState(if (isDoorOpen(LynkDoorPosition.FR)) 1f else 0f, doorAnimSpec, label = "doorFR")
    val rlProgress by animateFloatAsState(if (isDoorOpen(LynkDoorPosition.RL)) 1f else 0f, doorAnimSpec, label = "doorRL")
    val rrProgress by animateFloatAsState(if (isDoorOpen(LynkDoorPosition.RR)) 1f else 0f, doorAnimSpec, label = "doorRR")

    val anyDoorOpen = flProgress > 0.05f || frProgress > 0.05f || rlProgress > 0.05f || rrProgress > 0.05f
    val mirrorFoldProgress by animateFloatAsState(
        targetValue = if (isCentralLocked && !isDriving && !anyDoorOpen) 1f else 0f,
        animationSpec = tween(durationMillis = if (reducedMotion) 0 else 380, easing = StageSnapEasing),
        label = "mirrorFold"
    )
    val trunkOpenProgress by animateFloatAsState(
        targetValue = if (isTrunkOpen) 1f else 0f,
        animationSpec = tween(durationMillis = if (reducedMotion) 0 else 440, easing = StageSnapEasing),
        label = "trunkOpen"
    )
    val drivingFade by animateFloatAsState(
        targetValue = if (isDriving) 1f else 0f,
        animationSpec = tween(durationMillis = if (reducedMotion) 0 else 320),
        label = "drivingFade"
    )

    // Pointer-driven 3D pull progress: 0f = Side Profile, 1f = Overhead Chassis.
    // Threshold booleans use derivedStateOf and continuous transforms are read strictly inside
    // graphicsLayer lambdas so vertical dragging triggers 0 unnecessary recompositions.
    val dragState = stageDragState ?: rememberLynkCarStageDragState(initialOverheadProgress)
    val showSidePlane by remember(dragState) { derivedStateOf { ((1f - (dragState.progress - 0.14f) / 0.36f)).coerceIn(0f, 1f) > 0.004f } }
    val showOverheadPlane by remember(dragState) { derivedStateOf { (((dragState.progress - 0.30f) / 0.38f)).coerceIn(0f, 1f) > 0.004f } }
    val isOverheadHint by remember(dragState) { derivedStateOf { dragState.progress >= 0.55f } }
    val sideInteractive by remember(dragState) { derivedStateOf { dragState.progress < 0.45f } }
    val overheadInteractive by remember(dragState) { derivedStateOf { dragState.progress >= 0.55f } }
    val tireWarnAnimNeeded by remember(dragState) { derivedStateOf { dragState.progress > 0.004f } }

    fun publishPullProgress(value: Float) {
        if (overheadProgressState != null) {
            overheadProgressState.floatValue = value
        }
        onOverheadProgressChanged?.invoke(value)
    }

    LaunchedEffect(dragState, overheadProgressState, onOverheadProgressChanged) {
        dragState.onProgressChanged = { value -> publishPullProgress(value) }
        publishPullProgress(dragState.progress)
    }

    fun snapToView(target: Float) {
        dragState.snapTo(target)
    }

    // One-shot amber double-flash triggered by flashSeq bumps (1150ms keyframe curve)
    var lastHandledFlashSeq by remember { mutableIntStateOf(flashSeq) }
    val doubleFlashAnim = remember { Animatable(0f) }
    var isDoubleFlashing by remember { mutableStateOf(false) }

    LaunchedEffect(flashSeq) {
        if (flashSeq != lastHandledFlashSeq) {
            lastHandledFlashSeq = flashSeq
            if (flashSeq > 0) {
                isDoubleFlashing = true
                doubleFlashAnim.snapTo(0f)
                doubleFlashAnim.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = if (reducedMotion) 360 else 1150,
                        easing = LinearEasing
                    )
                )
                isDoubleFlashing = false
            }
        }
    }

    // Continuous animations gated per-feature so parked / idle / reducedMotion states attach ZERO InfiniteTransition callbacks
    val hazardLoopT = animateLoopFloat(
        active = hazardActive,
        reducedMotion = reducedMotion,
        restingValue = 0f,
        initialValue = 0f,
        targetValue = 1f,
        durationMillis = 920,
        label = "hazardLoop"
    )

    // Speed maps 20..120 km/h -> realistic wheel spin 1050ms..240ms & road dash 1300ms..340ms (CSS default 420ms / 580ms)
    val speedRatio = security?.speedKmh?.let { ((it - 20.0) / 100.0).coerceIn(0.0, 1.0).toFloat() }
    val wheelSpinDurationMs = if (speedRatio != null) (1050f - speedRatio * 810f).roundToInt() else 420
    val roadDashDurationMs = if (speedRatio != null) (1300f - speedRatio * 960f).roundToInt() else 580

    val wheelSpinDeg = animateLoopFloat(
        active = isDriving,
        reducedMotion = reducedMotion,
        restingValue = 0f,
        initialValue = 0f,
        targetValue = -360f,
        durationMillis = wheelSpinDurationMs,
        label = "wheelSpin"
    )

    val roadDashPhase = animateLoopFloat(
        active = isDriving,
        reducedMotion = reducedMotion,
        restingValue = 0f,
        initialValue = 0f,
        targetValue = -72f,
        durationMillis = roadDashDurationMs,
        label = "roadDash"
    )

    val suspensionCycle = animateLoopFloat(
        active = isDriving,
        reducedMotion = reducedMotion,
        restingValue = 0f,
        initialValue = 0f,
        targetValue = 1f,
        durationMillis = 720,
        label = "suspension"
    )

    val windCycle = animateLoopFloat(
        active = isDriving,
        reducedMotion = reducedMotion,
        restingValue = 0f,
        initialValue = 0f,
        targetValue = 1f,
        durationMillis = 950,
        label = "windStreaks"
    )

    val acAirflowCycle = animateLoopFloat(
        active = isAcActive,
        reducedMotion = reducedMotion,
        restingValue = 0.35f,
        initialValue = 0f,
        targetValue = 1f,
        durationMillis = 2400,
        label = "acAirflow"
    )

    val isChargeAnimActive = isCharging && model.isPhev
    val chargeShimmerPhase = animateLoopFloat(
        active = isChargeAnimActive,
        reducedMotion = reducedMotion,
        restingValue = 0f,
        initialValue = 180f,
        targetValue = -180f,
        durationMillis = 2600,
        label = "chargeShimmer"
    )

    val chargePulseCycle = animateLoopFloat(
        active = isChargeAnimActive,
        reducedMotion = reducedMotion,
        restingValue = 0.5f,
        initialValue = 0f,
        targetValue = 1f,
        durationMillis = 1900,
        label = "chargePulse"
    )

    val anyTireAbnormal = vehicleStatus?.tires?.let {
        isVehicleTireAbnormal(it.fl) ||
            isVehicleTireAbnormal(it.fr) ||
            isVehicleTireAbnormal(it.rl) ||
            isVehicleTireAbnormal(it.rr)
    } == true

    val tireWarnPulseAlpha = animateLoopFloat(
        active = anyTireAbnormal && tireWarnAnimNeeded,
        reducedMotion = reducedMotion,
        restingValue = 1f,
        initialValue = 0.55f,
        targetValue = 1f,
        durationMillis = 750,
        repeatMode = RepeatMode.Reverse,
        label = "tireWarnPulse"
    )

    // Compute exact amber lamp & halo intensities matching prototype CSS keyframes
    val (amberLampAlpha, amberHaloAlpha) = computeAmberIntensities(
        isDoubleFlashing = isDoubleFlashing,
        doubleFlashT = doubleFlashAnim.value,
        hazardActive = hazardActive,
        hazardLoopT = hazardLoopT,
        reducedMotion = reducedMotion
    )

    // Safe IO-downsampled custom gallery cover bitmap (null when blank or decode fails)
    val customCoverBitmap by produceState<ImageBitmap?>(
        initialValue = null,
        key1 = customCoverUri,
        key2 = context
    ) {
        value = if (customCoverUri.isBlank()) {
            null
        } else {
            withContext(Dispatchers.IO) {
                decodeDownsampledCoverBitmap(context, customCoverUri)
            }
        }
    }

    // Real driving telemetry badge (strictly non-fabricated: only show real gearLabel / speedKmh when non-null)
    val realDrivingBadgeText = remember(isDriving, security?.gearLabel, security?.speedKmh) {
        if (!isDriving) {
            null
        } else {
            val parts = buildList {
                security?.gearLabel?.takeIf { it.isNotBlank() }?.let { gear ->
                    add(if (gear.endsWith("挡")) gear else "$gear 挡")
                }
                security?.speedKmh?.takeIf { !it.isNaN() && !it.isInfinite() && it >= 0.0 }?.let { spd ->
                    add("${spd.roundToInt()} km/h")
                }
            }
            if (parts.isEmpty()) null else parts.joinToString(" · ")
        }
    }

    val dragRangePx = with(density) { 170.dp.toPx() }
    val flingThresholdPxPerSec = with(density) { 450.dp.toPx() }
    val sideMaxShiftPx = with(density) { 28.dp.toPx() }
    val overheadMaxShiftPx = with(density) { 26.dp.toPx() }
    val cameraDist = 14f * density.density

    var modelMenuExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Top Hint Pill + Optional Real Driving Telemetry Badge + Optional Model Switcher Chip
        val showSideSlots = realDrivingBadgeText != null || onSwitchModel != null
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 4.dp),
            horizontalArrangement = if (showSideSlots) Arrangement.SpaceBetween else Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left slot: real driving gear/speed badge (ONLY when driving & real telemetry is non-null)
            if (realDrivingBadgeText != null) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.activePill)
                        .border(0.75.dp, colors.line, CircleShape)
                        .padding(horizontal = 10.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = realDrivingBadgeText,
                        color = colors.activeInk,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            } else if (showSideSlots) {
                Spacer(modifier = Modifier.width(4.dp))
            }

            // Center interactive view toggle hint button (accessibility & single-tap toggle)
            val hintLabel = if (isOverheadHint) {
                "↑ 上滑旋转返回侧视车身"
            } else {
                "↓ 下拉旋转查看俯视胎压、胎温与总里程"
            }
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                        onClick = { snapToView(if (dragState.progress >= 0.5f) 0f else 1f) }
                    )
                    .semantics { contentDescription = hintLabel }
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = hintLabel,
                    color = colors.muted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Normal
                )
            }

            // Right slot: quick 4-generation model switcher menu when callback provided
            if (onSwitchModel != null) {
                Box {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(colors.glassSolid)
                            .border(0.75.dp, colors.line, CircleShape)
                            .clickable(
                                role = Role.Button,
                                onClick = { modelMenuExpanded = true }
                            )
                            .padding(horizontal = 9.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${model.code} ▾",
                            color = colors.muted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    DropdownMenu(
                        expanded = modelMenuExpanded,
                        onDismissRequest = { modelMenuExpanded = false },
                        modifier = Modifier.background(colors.sheetBg)
                    ) {
                        LynkCarModel.entries.forEach { candidate ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = candidate.displayName,
                                        color = if (candidate == model) colors.activeInk else colors.ink,
                                        fontSize = 13.sp,
                                        fontWeight = if (candidate == model) FontWeight.SemiBold else FontWeight.Normal
                                    )
                                },
                                onClick = {
                                    modelMenuExpanded = false
                                    onSwitchModel(candidate)
                                }
                            )
                        }
                    }
                }
            } else if (showSideSlots) {
                Spacer(modifier = Modifier.width(4.dp))
            }
        }

        // 3D Stage Viewport: Vertical drag rotates smoothly between Side Profile and Overhead Chassis
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(dragState, dragRangePx, flingThresholdPxPerSec, reducedMotion) {
                    val velocityTracker = VelocityTracker()
                    detectVerticalDragGestures(
                        onDragStart = {
                            dragState.beginDrag()
                            velocityTracker.resetTracking()
                        },
                        onVerticalDrag = { change, dragAmount ->
                            change.consume()
                            velocityTracker.addPointerInputChange(change)
                            dragState.dragBy(dragAmount, dragRangePx)
                        },
                        onDragEnd = {
                            val vy = velocityTracker.calculateVelocity().y
                            dragState.endDrag(vy, flingThresholdPxPerSec)
                        },
                        onDragCancel = {
                            dragState.cancelDrag()
                        }
                    )
                },
            contentAlignment = Alignment.TopCenter
        ) {
            // Layer A: Side Profile Plane (Black-line vector silhouette OR safe custom gallery cover)
            if (showSidePlane) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp, bottom = 6.dp)
                        .graphicsLayer {
                            val p = dragState.progress
                            alpha = ((1f - (p - 0.14f) / 0.36f)).coerceIn(0f, 1f)
                            translationY = p * sideMaxShiftPx
                            val s = 1f - p * 0.14f
                            scaleX = s
                            scaleY = s
                            rotationX = p * 76f
                            rotationZ = -p * 11f
                            cameraDistance = cameraDist
                        }
                ) {
                    val cover = customCoverBitmap
                    if (cover != null) {
                        CustomCarCoverCard(
                            bitmap = cover,
                            model = model,
                            isLocked = isCentralLocked,
                            drivingBadgeText = realDrivingBadgeText,
                            colors = colors
                        )
                    } else {
                        SideCarVectorCanvas(
                            model = model,
                            colors = colors,
                            isDriving = isDriving,
                            drivingFade = drivingFade,
                            reducedMotion = reducedMotion,
                            wheelRotationDeg = if (isDriving && !reducedMotion) wheelSpinDeg else 0f,
                            roadDashPhase = if (isDriving && !reducedMotion) roadDashPhase else 0f,
                            suspensionOffsetY = if (isDriving && !reducedMotion) {
                                computeSuspensionBounceY(suspensionCycle)
                            } else {
                                0f
                            },
                            windCycle = if (isDriving && !reducedMotion) windCycle else 0f,
                            amberLampAlpha = amberLampAlpha,
                            amberHaloAlpha = amberHaloAlpha,
                            mirrorFoldProgress = mirrorFoldProgress,
                            trunkOpenProgress = trunkOpenProgress,
                            flOpenProgress = flProgress,
                            frOpenProgress = frProgress,
                            rlOpenProgress = rlProgress,
                            rrOpenProgress = rrProgress,
                            isAcActive = isAcActive,
                            acAirflowCycle = if (isAcActive && !reducedMotion) acAirflowCycle else 0.35f,
                            isCharging = isCharging,
                            chargeShimmerPhase = if (isCharging && !reducedMotion) chargeShimmerPhase else 0f,
                            chargePulseCycle = if (isCharging && !reducedMotion) chargePulseCycle else 0.5f,
                            interactiveEnabled = false,
                            onDoorTap = {}
                        )
                    }
                }
            }

            // Layer B: Top-Down Overhead Chassis Plane (4-Wheel Tire Pressure/Temp + Doors + Editorial ODO)
            if (showOverheadPlane) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            val p = dragState.progress
                            alpha = (((p - 0.30f) / 0.38f)).coerceIn(0f, 1f)
                            translationY = -(1f - p) * overheadMaxShiftPx
                            val s = 0.86f + p * 0.14f
                            scaleX = s
                            scaleY = s
                            rotationX = -(1f - p) * 76f
                            rotationZ = (1f - p) * 11f
                            cameraDistance = cameraDist
                        },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    OverheadCarVectorCanvas(
                        model = model,
                        vehicleStatus = vehicleStatus,
                        colors = colors,
                        isDriving = isDriving,
                        reducedMotion = reducedMotion,
                        amberLampAlpha = amberLampAlpha,
                        amberHaloAlpha = amberHaloAlpha,
                        tireWarnPulseAlpha = if (reducedMotion) 1f else tireWarnPulseAlpha,
                        mirrorFoldProgress = mirrorFoldProgress,
                        trunkOpenProgress = trunkOpenProgress,
                        flProgress = flProgress,
                        frProgress = frProgress,
                        rlProgress = rlProgress,
                        rrProgress = rrProgress,
                        interactiveEnabled = false,
                        onDoorTap = {}
                    )

                    if (!isDriving && overheadInteractive && anyDoorOpen) {
                        OverheadDoorQuickBar(
                            flOpen = flProgress > 0.5f,
                            frOpen = frProgress > 0.5f,
                            rlOpen = rlProgress > 0.5f,
                            rrOpen = rrProgress > 0.5f,
                            colors = colors,
                            onDoorTap = {}
                        )
                    }

                    OverheadOdometerFooter(
                        vehicleStatus = vehicleStatus,
                        colors = colors
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomCarCoverCard(
    bitmap: ImageBitmap,
    model: LynkCarModel,
    isLocked: Boolean,
    drivingBadgeText: String?,
    colors: MistColors
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(460f / 188f)
            .clip(CoverCardShape)
            .border(1.dp, colors.line, CoverCardShape)
    ) {
        Image(
            bitmap = bitmap,
            contentDescription = "${model.displayName} 自定义实车封面",
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colorStops = arrayOf(
                            0.0f to Color.Black.copy(alpha = 0.28f),
                            0.45f to Color.Transparent,
                            1.0f to Color.Black.copy(alpha = 0.64f)
                        )
                    )
                )
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Text(
                text = "自定义封面",
                color = Color.White.copy(alpha = 0.82f),
                fontSize = 11.sp,
                modifier = Modifier.align(Alignment.TopEnd)
            )
            Column(modifier = Modifier.align(Alignment.BottomStart)) {
                val statusSub = drivingBadgeText ?: if (isLocked) "已落锁" else "未落锁"
                Text(
                    text = statusSub,
                    color = Color.White.copy(alpha = 0.78f),
                    fontSize = 11.sp
                )
                Text(
                    text = model.displayName,
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun SideCarVectorCanvas(
    model: LynkCarModel,
    colors: MistColors,
    isDriving: Boolean,
    drivingFade: Float,
    reducedMotion: Boolean,
    wheelRotationDeg: Float,
    roadDashPhase: Float,
    suspensionOffsetY: Float,
    windCycle: Float,
    amberLampAlpha: Float,
    amberHaloAlpha: Float,
    mirrorFoldProgress: Float,
    trunkOpenProgress: Float,
    flOpenProgress: Float,
    frOpenProgress: Float,
    rlOpenProgress: Float,
    rrOpenProgress: Float,
    isAcActive: Boolean,
    acAirflowCycle: Float,
    isCharging: Boolean,
    chargeShimmerPhase: Float,
    chargePulseCycle: Float,
    interactiveEnabled: Boolean,
    onDoorTap: (LynkDoorPosition) -> Unit
) {
    val spec = remember(model) { LynkCarVectorCache.sideVector(model) }
    val farDoorDash = remember { PathEffect.dashPathEffect(floatArrayOf(4f, 3f), 0f) }
    val doorSwingMatrix = remember { Matrix() }

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(LynkCarVectorCache.SIDE_VIEWPORT_WIDTH / LynkCarVectorCache.SIDE_VIEWPORT_HEIGHT)
            .semantics { contentDescription = "${model.displayName} 黑线矢量侧视图" }
            .then(
                if (interactiveEnabled) {
                    Modifier.pointerInput(spec) {
                        detectTapGestures { tapOffset ->
                            val sx = size.width / LynkCarVectorCache.SIDE_VIEWPORT_WIDTH
                            val sy = size.height / LynkCarVectorCache.SIDE_VIEWPORT_HEIGHT
                            val s = min(sx, sy)
                            if (s <= 0f) return@detectTapGestures
                            val tx = (size.width - LynkCarVectorCache.SIDE_VIEWPORT_WIDTH * s) * 0.5f
                            val ty = (size.height - LynkCarVectorCache.SIDE_VIEWPORT_HEIGHT * s) * 0.5f
                            val vx = (tapOffset.x - tx) / s
                            val vy = (tapOffset.y - ty) / s

                            val fd = spec.frontDoor
                            val rd = spec.rearDoor
                            when {
                                vx in fd.x1..fd.x2 && vy in fd.yGlassTop..fd.yBottom -> {
                                    onDoorTap(LynkDoorPosition.FL)
                                }
                                vx in rd.x1..rd.x2 && vy in rd.yGlassTop..rd.yBottom -> {
                                    onDoorTap(LynkDoorPosition.RL)
                                }
                            }
                        }
                    }
                } else {
                    Modifier
                }
            )
    ) {
        val sx = size.width / LynkCarVectorCache.SIDE_VIEWPORT_WIDTH
        val sy = size.height / LynkCarVectorCache.SIDE_VIEWPORT_HEIGHT
        val s = min(sx, sy)
        val tx = (size.width - LynkCarVectorCache.SIDE_VIEWPORT_WIDTH * s) * 0.5f
        val ty = (size.height - LynkCarVectorCache.SIDE_VIEWPORT_HEIGHT * s) * 0.5f

        withTransform({
            translate(left = tx, top = ty)
            scale(scaleX = s, scaleY = s, pivot = Offset.Zero)
        }) {
            // 1. Ground baseline + animated driving road dashes
            drawLine(
                color = colors.road,
                start = LynkCarVectorCache.groundLineStart,
                end = LynkCarVectorCache.groundLineEnd,
                strokeWidth = 1.6f,
                cap = StrokeCap.Round
            )
            if (drivingFade > 0.01f) {
                drawLine(
                    color = colors.road.copy(alpha = colors.road.alpha * drivingFade),
                    start = LynkCarVectorCache.roadDashStart,
                    end = LynkCarVectorCache.roadDashEnd,
                    strokeWidth = 2.0f,
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(28f, 44f), roadDashPhase)
                )
            }

            // 2. Aerodynamic wind streaks when driving (staggered 0s, 0.34s, 0.62s over 0.95s cycle)
            if (drivingFade > 0.01f && !reducedMotion) {
                val phaseOffsets = floatArrayOf(0f, 0.34f / 0.95f, 0.62f / 0.95f)
                spec.windStreakPaths.forEachIndexed { idx, streakPath ->
                    val localT = (windCycle + phaseOffsets[idx]) % 1f
                    val streakShiftX = -18f + 64f * localT
                    val streakAlpha = when {
                        localT < 0.28f -> (localT / 0.28f) * 0.55f
                        localT < 0.72f -> 0.55f - ((localT - 0.28f) / 0.44f) * 0.10f
                        else -> (1f - (localT - 0.72f) / 0.28f) * 0.45f
                    } * drivingFade
                    if (streakAlpha > 0.01f) {
                        withTransform({ translate(left = streakShiftX, top = 0f) }) {
                            drawPath(
                                path = streakPath,
                                color = colors.inkSoft.copy(alpha = streakAlpha.coerceIn(0f, 1f)),
                                style = Stroke(width = 1.2f, cap = StrokeCap.Round)
                            )
                        }
                    }
                }
            }

            // 3. Sprung Body Group (wheels stay planted on ground)
            withTransform({ translate(left = 0f, top = suspensionOffsetY) }) {
                // Soft headlight low-beam cone when driving
                if (drivingFade > 0.01f) {
                    val beamBaseColor = if (colors.isDark) {
                        Color(0xFFEBF6FF).copy(alpha = 0.42f * 0.82f * drivingFade)
                    } else {
                        Color(0xFF319AF6).copy(alpha = 0.24f * 0.82f * drivingFade)
                    }
                    drawPath(
                        path = spec.beamConePath,
                        brush = Brush.horizontalGradient(
                            colors = listOf(Color.Transparent, beamBaseColor),
                            startX = min(spec.beamXStart, spec.beamXEnd),
                            endX = max(spec.beamXStart, spec.beamXEnd)
                        )
                    )
                }

                // Pure black-line (silver-white in dark mode) silhouette layers
                for (layer in spec.bodyLayers) {
                    drawParsedVectorLayer(layer, colors)
                }

                // Articulated trunk / tailgate lid (-16° around pivot + -1.5px lift)
                withTransform({
                    translate(left = 0f, top = -1.5f * trunkOpenProgress)
                    rotate(degrees = -16f * trunkOpenProgress, pivot = spec.trunkPivot)
                }) {
                    for (trunkLayer in spec.trunkLayers) {
                        drawParsedVectorLayer(trunkLayer, colors)
                    }
                }

                // Running red tail strip ONLY when driving
                if (drivingFade > 0.01f) {
                    drawPath(
                        path = spec.tailRunningPath,
                        color = colors.tailGlow.copy(alpha = colors.tailGlow.alpha * drivingFade),
                        style = Stroke(width = 6.8f, cap = StrokeCap.Round)
                    )
                    drawPath(
                        path = spec.tailRunningPath,
                        color = colors.tail.copy(alpha = 0.92f * drivingFade),
                        style = Stroke(width = 2.6f, cap = StrokeCap.Round)
                    )
                }

                // Side mirror (folds when locked, carries embedded amber repeater)
                val mirrorScaleX = 1f - 0.58f * mirrorFoldProgress
                val mirrorShiftY = 2f * mirrorFoldProgress
                val mirrorAlpha = 1f - 0.28f * mirrorFoldProgress
                withTransform({
                    translate(left = 0f, top = mirrorShiftY)
                    scale(scaleX = mirrorScaleX, scaleY = 1f, pivot = spec.mirrorPivot)
                }) {
                    drawPath(
                        path = spec.mirrorPath,
                        color = colors.bgHi.copy(alpha = mirrorAlpha),
                        style = Fill
                    )
                    drawPath(
                        path = spec.mirrorPath,
                        color = colors.ink.copy(alpha = mirrorAlpha),
                        style = Stroke(width = 1.9f, join = androidx.compose.ui.graphics.StrokeJoin.Round)
                    )
                    if (amberLampAlpha > 0.01f) {
                        drawCircle(
                            color = colors.amberBright.copy(alpha = amberLampAlpha),
                            radius = 2.2f,
                            center = spec.mirrorAmberCenter
                        )
                    }
                }

                // Authentic Amber Hazard / Turn Signals (flush inside recessed lamp housings)
                if (amberHaloAlpha > 0.01f) {
                    drawAmberRadialHalo(spec.frontHalo, amberHaloAlpha, colors)
                    drawAmberRadialHalo(spec.rearHalo, amberHaloAlpha, colors)
                }
                if (amberLampAlpha > 0.01f) {
                    drawPath(
                        path = spec.frontAmberPath,
                        color = colors.amberGlow.copy(alpha = colors.amberGlow.alpha * amberLampAlpha),
                        style = Stroke(width = 7.4f, cap = StrokeCap.Round)
                    )
                    drawPath(
                        path = spec.frontAmberPath,
                        color = colors.amberBright.copy(alpha = amberLampAlpha),
                        style = Stroke(width = 3.2f, cap = StrokeCap.Round)
                    )
                    drawPath(
                        path = spec.rearAmberPath,
                        color = colors.amberGlow.copy(alpha = colors.amberGlow.alpha * amberLampAlpha),
                        style = Stroke(width = 7.8f, cap = StrokeCap.Round)
                    )
                    drawPath(
                        path = spec.rearAmberPath,
                        color = colors.amberBright.copy(alpha = amberLampAlpha),
                        style = Stroke(width = 3.6f, cap = StrokeCap.Round)
                    )
                }

                // AC cabin airflow ribbons when climate is active
                if (isAcActive) {
                    drawAcRibbon(spec.acAirflowPrimaryPath, acAirflowCycle, 24f, 44f, colors.accent)
                    val delayedT = (acAirflowCycle + 0.333f) % 1f
                    drawAcRibbon(spec.acAirflowSecondaryPath, delayedT, 20f, 48f, colors.accent)
                }

                // 2.5D Perspective Side Door Opening Layer (synced with 4-door states)
                drawSideDoor25D(
                    door = spec.frontDoor,
                    nearOpenProgress = flOpenProgress,
                    farOpenProgress = frOpenProgress,
                    colors = colors,
                    farDoorDash = farDoorDash,
                    matrixScratch = doorSwingMatrix
                )
                drawSideDoor25D(
                    door = spec.rearDoor,
                    nearOpenProgress = rlOpenProgress,
                    farOpenProgress = rrOpenProgress,
                    colors = colors,
                    farDoorDash = farDoorDash,
                    matrixScratch = doorSwingMatrix
                )
            }

            // 4. Grounded Twin-5-Spoke Alloy Wheels (counter-clockwise rotation around exact axle centers)
            drawTwin5SpokeWheel(
                cx = spec.wxFront,
                cy = spec.wy,
                wheel = spec.wheel,
                rotationDeg = wheelRotationDeg,
                colors = colors
            )
            drawTwin5SpokeWheel(
                cx = spec.wxRear,
                cy = spec.wy,
                wheel = spec.wheel,
                rotationDeg = wheelRotationDeg,
                colors = colors
            )

            // 5. Slow-charge port pulse & underbody energy shimmer (PHEV models when charging)
            if (isCharging && spec.chargePos != null) {
                val pulseWave = 0.5f - 0.5f * cos(chargePulseCycle * 2f * PI.toFloat())
                val ringScale = 0.86f + (1.22f - 0.86f) * pulseWave
                val ringAlpha = 0.35f + (0.90f - 0.35f) * pulseWave
                drawCircle(
                    color = colors.charge.copy(alpha = ringAlpha),
                    radius = 6.5f * ringScale,
                    center = spec.chargePos,
                    style = Stroke(width = 1.8f)
                )
                drawCircle(
                    color = colors.charge,
                    radius = 2.4f,
                    center = spec.chargePos
                )
                val shimmerAlpha = 0.25f + 0.70f * (0.5f - 0.5f * cos(((180f - chargeShimmerPhase) / 360f) * 2f * PI.toFloat()))
                drawLine(
                    color = colors.charge.copy(alpha = shimmerAlpha.coerceIn(0.25f, 0.95f)),
                    start = spec.chargeBottomLine.first,
                    end = spec.chargeBottomLine.second,
                    strokeWidth = 2.2f,
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(64f, 220f), chargeShimmerPhase)
                )
            }
        }
    }
}

@Composable
private fun OverheadCarVectorCanvas(
    model: LynkCarModel,
    vehicleStatus: VehicleGricStatus?,
    colors: MistColors,
    isDriving: Boolean,
    reducedMotion: Boolean,
    amberLampAlpha: Float,
    amberHaloAlpha: Float,
    tireWarnPulseAlpha: Float,
    mirrorFoldProgress: Float,
    trunkOpenProgress: Float,
    flProgress: Float,
    frProgress: Float,
    rlProgress: Float,
    rrProgress: Float,
    interactiveEnabled: Boolean,
    onDoorTap: (LynkDoorPosition) -> Unit
) {
    val spec = remember(model) { LynkCarVectorCache.overheadVector(model) }
    val centerAxisDash = remember { PathEffect.dashPathEffect(floatArrayOf(3f, 5f), 0f) }

    val primaryPaint = remember {
        AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            isSubpixelText = true
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
    }
    val secondaryPaint = remember {
        AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            isSubpixelText = true
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        }
    }

    val tires = vehicleStatus?.tires
    val doorProgressMap = mapOf(
        LynkDoorPosition.FL to flProgress,
        LynkDoorPosition.FR to frProgress,
        LynkDoorPosition.RL to rlProgress,
        LynkDoorPosition.RR to rrProgress
    )

    Canvas(
        modifier = Modifier
            .widthIn(max = 312.dp)
            .fillMaxWidth()
            .aspectRatio(LynkCarVectorCache.OVERHEAD_VIEWPORT_WIDTH / LynkCarVectorCache.OVERHEAD_VIEWPORT_HEIGHT)
            .semantics { contentDescription = "俯视底盘、四门状态与四轮胎压胎温" }
            .then(
                if (interactiveEnabled) {
                    Modifier.pointerInput(spec, flProgress, frProgress, rlProgress, rrProgress) {
                        detectTapGestures { tapOffset ->
                            val sx = size.width / LynkCarVectorCache.OVERHEAD_VIEWPORT_WIDTH
                            val sy = size.height / LynkCarVectorCache.OVERHEAD_VIEWPORT_HEIGHT
                            val s = min(sx, sy)
                            if (s <= 0f) return@detectTapGestures
                            val tx = (size.width - LynkCarVectorCache.OVERHEAD_VIEWPORT_WIDTH * s) * 0.5f
                            val ty = (size.height - LynkCarVectorCache.OVERHEAD_VIEWPORT_HEIGHT * s) * 0.5f
                            val vx = (tapOffset.x - tx) / s
                            val vy = (tapOffset.y - ty) / s

                            for ((pos, doorSpec) in spec.doors) {
                                val prog = doorProgressMap[pos] ?: 0f
                                val angleRad = -(pos.overheadOpenAngleDeg * prog) * (PI / 180.0)
                                val dx = vx - doorSpec.hinge.x
                                val dy = vy - doorSpec.hinge.y
                                val localX = (dx * cos(angleRad) - dy * sin(angleRad)).toFloat() + doorSpec.hinge.x
                                val localY = (dx * sin(angleRad) + dy * cos(angleRad)).toFloat() + doorSpec.hinge.y
                                if (doorSpec.hitBoxLocal.contains(Offset(localX, localY))) {
                                    onDoorTap(pos)
                                    break
                                }
                            }
                        }
                    }
                } else {
                    Modifier
                }
            )
    ) {
        val sx = size.width / LynkCarVectorCache.OVERHEAD_VIEWPORT_WIDTH
        val sy = size.height / LynkCarVectorCache.OVERHEAD_VIEWPORT_HEIGHT
        val s = min(sx, sy)
        val tx = (size.width - LynkCarVectorCache.OVERHEAD_VIEWPORT_WIDTH * s) * 0.5f
        val ty = (size.height - LynkCarVectorCache.OVERHEAD_VIEWPORT_HEIGHT * s) * 0.5f

        withTransform({
            translate(left = tx, top = ty)
            scale(scaleX = s, scaleY = s, pivot = Offset.Zero)
        }) {
            // Subtle center longitudinal axis
            drawLine(
                color = colors.line,
                start = Offset(150f, 6f),
                end = Offset(150f, 290f),
                strokeWidth = 1f,
                pathEffect = centerAxisDash
            )

            // 4 Tires (ink black normally, pulsing amber when abnormal)
            for (slot in spec.tireSlots) {
                val tireInfo = tireForSlot(tires, slot.position)
                val abnormal = isVehicleTireAbnormal(tireInfo)
                val tireColor = if (abnormal) {
                    colors.amber.copy(alpha = tireWarnPulseAlpha)
                } else {
                    colors.ink
                }
                drawRoundRect(
                    color = tireColor,
                    topLeft = slot.tireRect.topLeft,
                    size = slot.tireRect.size,
                    cornerRadius = CornerRadius(4f, 4f)
                )
            }

            // Overhead Chassis Body Contour
            drawPath(path = spec.bodyShellPath, color = colors.carFill, style = Fill)
            drawPath(
                path = spec.bodyShellPath,
                color = colors.ink,
                style = Stroke(width = 2.6f, join = androidx.compose.ui.graphics.StrokeJoin.Round)
            )

            // Open Cabin Doorway Jambs (soft amber fill + amber edge cue when open)
            for ((pos, doorSpec) in spec.doors) {
                val prog = doorProgressMap[pos] ?: 0f
                if (prog > 0.01f) {
                    drawPath(
                        path = doorSpec.jambPath,
                        color = colors.amber.copy(alpha = 0.14f * prog),
                        style = Fill
                    )
                    drawPath(
                        path = doorSpec.jambPath,
                        color = colors.amber.copy(alpha = prog),
                        style = Stroke(width = 1.4f, join = androidx.compose.ui.graphics.StrokeJoin.Round)
                    )
                }
            }

            // Hinged 4 Doors (44° front, 40° rear) + Left/Right Side Mirrors attached to front doors
            for ((pos, doorSpec) in spec.doors) {
                val prog = doorProgressMap[pos] ?: 0f
                val swingDeg = pos.overheadOpenAngleDeg * prog
                withTransform({
                    rotate(degrees = swingDeg, pivot = doorSpec.hinge)
                }) {
                    if (prog > 0.01f) {
                        drawLine(
                            color = colors.ink.copy(alpha = prog),
                            start = Offset(doorSpec.hinge.x, doorSpec.hinge.y),
                            end = Offset(doorSpec.hinge.x, doorSpec.endY),
                            strokeWidth = doorSpec.strokeWidth,
                            cap = StrokeCap.Round
                        )
                        drawLine(
                            color = colors.amberBright.copy(alpha = prog),
                            start = Offset(doorSpec.innerAmberX, doorSpec.hinge.y + 2f),
                            end = Offset(doorSpec.innerAmberX, doorSpec.endY - 2f),
                            strokeWidth = 1.3f,
                            cap = StrokeCap.Round
                        )
                    }

                    // Front doors carry left/right mirrors (fold inward ±42° when locked & closed)
                    if (pos == LynkDoorPosition.FL) {
                        val foldFactor = mirrorFoldProgress * (1f - prog)
                        withTransform({
                            rotate(degrees = 42f * foldFactor, pivot = spec.mirrorLeftFoldPivot)
                            scale(scaleX = 1f - 0.25f * foldFactor, scaleY = 1f, pivot = spec.mirrorLeftFoldPivot)
                        }) {
                            drawPath(path = spec.mirrorLeftPath, color = colors.bgHi, style = Fill)
                            drawPath(
                                path = spec.mirrorLeftPath,
                                color = colors.ink,
                                style = Stroke(width = 1.8f, join = androidx.compose.ui.graphics.StrokeJoin.Round)
                            )
                            if (amberLampAlpha > 0.01f) {
                                drawCircle(
                                    color = colors.amberBright.copy(alpha = amberLampAlpha),
                                    radius = 2.2f,
                                    center = spec.mirrorLeftAmberCenter
                                )
                            }
                        }
                    } else if (pos == LynkDoorPosition.FR) {
                        val foldFactor = mirrorFoldProgress * (1f - prog)
                        withTransform({
                            rotate(degrees = -42f * foldFactor, pivot = spec.mirrorRightFoldPivot)
                            scale(scaleX = 1f - 0.25f * foldFactor, scaleY = 1f, pivot = spec.mirrorRightFoldPivot)
                        }) {
                            drawPath(path = spec.mirrorRightPath, color = colors.bgHi, style = Fill)
                            drawPath(
                                path = spec.mirrorRightPath,
                                color = colors.ink,
                                style = Stroke(width = 1.8f, join = androidx.compose.ui.graphics.StrokeJoin.Round)
                            )
                            if (amberLampAlpha > 0.01f) {
                                drawCircle(
                                    color = colors.amberBright.copy(alpha = amberLampAlpha),
                                    radius = 2.2f,
                                    center = spec.mirrorRightAmberCenter
                                )
                            }
                        }
                    }
                }
            }

            // Rear Trunk Open Overlay
            if (trunkOpenProgress > 0.01f) {
                val trunkScaleY = 0.85f + 0.21f * trunkOpenProgress
                withTransform({
                    translate(left = 0f, top = 3f * trunkOpenProgress)
                    scale(scaleX = 1f, scaleY = trunkScaleY, pivot = Offset(150f, 266f))
                }) {
                    drawPath(
                        path = spec.trunkOpenOverlayPath,
                        color = colors.bgHi.copy(alpha = trunkOpenProgress),
                        style = Fill
                    )
                    drawPath(
                        path = spec.trunkOpenOverlayPath,
                        color = colors.amber.copy(alpha = trunkOpenProgress),
                        style = Stroke(width = 1.6f)
                    )
                }
            }

            // Sculpted Hood Lines
            drawPath(
                path = spec.hoodLeftLinePath,
                color = colors.ink.copy(alpha = 0.32f),
                style = Stroke(width = 1.1f, cap = StrokeCap.Round)
            )
            drawPath(
                path = spec.hoodRightLinePath,
                color = colors.ink.copy(alpha = 0.32f),
                style = Stroke(width = 1.1f, cap = StrokeCap.Round)
            )

            // Panoramic Glass Windshield + Roof + Rear Glass
            drawPath(path = spec.windshieldPath, color = colors.glassTint, style = Fill)
            drawPath(path = spec.windshieldPath, color = colors.ink, style = Stroke(width = 1.6f))

            drawRoundRect(
                color = colors.glassTint,
                topLeft = spec.panoramicRoofRect.topLeft,
                size = spec.panoramicRoofRect.size,
                cornerRadius = CornerRadius(10f, 10f)
            )
            drawRoundRect(
                color = colors.ink,
                topLeft = spec.panoramicRoofRect.topLeft,
                size = spec.panoramicRoofRect.size,
                cornerRadius = CornerRadius(10f, 10f),
                style = Stroke(width = 1.4f)
            )

            drawPath(path = spec.rearGlassPath, color = colors.glassTint, style = Fill)
            drawPath(path = spec.rearGlassPath, color = colors.ink, style = Stroke(width = 1.4f))

            // Through-tail subtle ink bar (glows tail-red ONLY when driving)
            drawLine(
                color = if (isDriving) colors.tail.copy(alpha = 0.92f) else colors.ink.copy(alpha = 0.45f),
                start = spec.tailBarStart,
                end = spec.tailBarEnd,
                strokeWidth = if (isDriving) 2.6f else 1.8f,
                cap = StrokeCap.Round
            )

            // 4-Corner Amber Hazard Halos & Lamps
            if (amberHaloAlpha > 0.01f) {
                for (center in spec.cornerAmberHalos) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                colors.amberBright.copy(alpha = 0.85f * amberHaloAlpha),
                                colors.amber.copy(alpha = 0f)
                            ),
                            center = center,
                            radius = 14f
                        ),
                        radius = 14f,
                        center = center
                    )
                }
            }
            if (amberLampAlpha > 0.01f) {
                for (lampPath in spec.cornerAmberLampPaths) {
                    drawPath(
                        path = lampPath,
                        color = colors.amberBright.copy(alpha = amberLampAlpha),
                        style = Stroke(width = 3.2f, cap = StrokeCap.Round)
                    )
                }
            }

            // 4-Wheel Leader Lines & Anchor Dots
            for (slot in spec.tireSlots) {
                val tireInfo = tireForSlot(tires, slot.position)
                val abnormal = isVehicleTireAbnormal(tireInfo)
                drawLine(
                    color = if (abnormal) colors.amber else colors.lineStrong,
                    start = Offset(slot.lineStartX, slot.calloutY),
                    end = Offset(slot.lineEndX, slot.calloutY),
                    strokeWidth = if (abnormal) 1.6f else 1.1f
                )
                drawCircle(
                    color = if (abnormal) colors.amber else colors.ink,
                    radius = 2.8f,
                    center = Offset(slot.lineEndX, slot.calloutY)
                )
            }
        }

        // Crisp unscaled pixel-space 4-wheel pressure (`bar`) & temperature (`°C`) callouts
        drawIntoCanvas { canvas ->
            primaryPaint.textSize = 13.8f * s
            secondaryPaint.textSize = 11.6f * s
            val nc = canvas.nativeCanvas

            for (slot in spec.tireSlots) {
                val tireInfo = tireForSlot(tires, slot.position)
                val abnormal = isVehicleTireAbnormal(tireInfo)
                val barVal = resolveTirePressureBar(tireInfo)
                val tempVal = tireInfo?.temperatureC?.takeIf { !it.isNaN() && !it.isInfinite() }

                val barText = if (barVal != null) {
                    String.format(Locale.US, "%.1f bar", barVal)
                } else {
                    "-- bar"
                }
                val tempText = if (tempVal != null) {
                    "${slot.label} · ${tempVal.roundToInt()}°C"
                } else {
                    "${slot.label} · --°C"
                }

                val align = if (slot.isLeft) AndroidPaint.Align.RIGHT else AndroidPaint.Align.LEFT
                primaryPaint.textAlign = align
                secondaryPaint.textAlign = align
                primaryPaint.color = (if (abnormal) colors.alertText else colors.ink).toArgb()
                secondaryPaint.color = (if (abnormal) colors.alertText else colors.muted).toArgb()

                val px = tx + slot.textX * s
                val pyTop = ty + (slot.calloutY - 3f) * s
                val pyBot = ty + (slot.calloutY + 13f) * s
                nc.drawText(barText, px, pyTop, primaryPaint)
                nc.drawText(tempText, px, pyBot, secondaryPaint)
            }
        }
    }
}

@Composable
private fun OverheadDoorQuickBar(
    flOpen: Boolean,
    frOpen: Boolean,
    rlOpen: Boolean,
    rrOpen: Boolean,
    colors: MistColors,
    onDoorTap: (LynkDoorPosition) -> Unit
) {
    val states = listOf(
        LynkDoorPosition.FL to flOpen,
        LynkDoorPosition.FR to frOpen,
        LynkDoorPosition.RL to rlOpen,
        LynkDoorPosition.RR to rrOpen
    )
    Row(
        modifier = Modifier
            .padding(top = 4.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for ((pos, isOpen) in states) {
            val bg = if (isOpen) colors.amber.copy(alpha = 0.20f) else colors.glassSolid
            val fg = if (isOpen) colors.alertText else colors.muted
            val border = if (isOpen) colors.amber else colors.line
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(bg)
                    .border(0.75.dp, border, CircleShape)
                    .padding(horizontal = 9.dp, vertical = 3.dp)
            ) {
                Text(
                    text = pos.label,
                    color = fg,
                    fontSize = 11.sp,
                    fontWeight = if (isOpen) FontWeight.SemiBold else FontWeight.Normal
                )
            }
        }
    }
}

@Composable
private fun OverheadOdometerFooter(
    vehicleStatus: VehicleGricStatus?,
    colors: MistColors
) {
    val odoKm = vehicleStatus?.energy?.odometerKm?.takeIf { !it.isNaN() && !it.isInfinite() && it >= 0.0 }
    val evOdoKm = vehicleStatus?.energy?.evOdometerKm?.takeIf { !it.isNaN() && !it.isInfinite() && it > 0.0 }
    val maintKm = vehicleStatus?.maintenance?.distanceToServiceKm?.takeIf { !it.isNaN() && !it.isInfinite() && it >= 0.0 }

    val intFmt = remember { NumberFormat.getIntegerInstance(Locale.CHINA) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
    ) {
        HorizontalDivider(thickness = 0.75.dp, color = colors.line)
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom
        ) {
            Column {
                Text(
                    text = "总里程 ODO",
                    color = colors.muted,
                    fontSize = 12.sp
                )
                Row(
                    verticalAlignment = Alignment.Bottom,
                    modifier = Modifier.padding(top = 2.dp)
                ) {
                    Text(
                        text = if (odoKm != null) intFmt.format(odoKm.roundToLongCompat()) else "--",
                        color = colors.ink,
                        fontSize = 32.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 34.sp
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "km",
                        color = colors.muted,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(bottom = 3.dp)
                    )
                }
            }

            Column(horizontalAlignment = Alignment.End) {
                if (evOdoKm != null) {
                    Text(
                        text = "纯电里程 ${intFmt.format(evOdoKm.roundToLongCompat())} km",
                        color = colors.muted,
                        fontSize = 12.sp
                    )
                }
                if (maintKm != null) {
                    Text(
                        text = "距保养 ${intFmt.format(maintKm.roundToLongCompat())} km",
                        color = colors.muted,
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}

private fun Double.roundToLongCompat(): Long = (this + 0.5).toLong()

private fun tireForSlot(tires: io.github.lkyauto.lynkco.protocol.VehicleTiresStatus?, pos: LynkDoorPosition): VehicleTireInfo? {
    if (tires == null) return null
    return when (pos) {
        LynkDoorPosition.FL -> tires.fl
        LynkDoorPosition.FR -> tires.fr
        LynkDoorPosition.RL -> tires.rl
        LynkDoorPosition.RR -> tires.rr
    }
}

private fun DrawScope.drawParsedVectorLayer(
    layer: ParsedVectorLayer,
    colors: MistColors
) {
    layer.fillTone?.let { tone ->
        val base = resolveToneColor(tone, colors)
        drawPath(
            path = layer.path,
            color = base.copy(alpha = (base.alpha * layer.fillAlpha).coerceIn(0f, 1f)),
            style = Fill
        )
    }
    layer.strokeTone?.let { tone ->
        if (layer.strokeWidth > 0f) {
            val base = resolveToneColor(tone, colors)
            drawPath(
                path = layer.path,
                color = base.copy(alpha = (base.alpha * layer.strokeAlpha).coerceIn(0f, 1f)),
                style = Stroke(width = layer.strokeWidth, cap = layer.cap, join = layer.join)
            )
        }
    }
}

private fun resolveToneColor(tone: CarVectorTone, colors: MistColors): Color {
    return when (tone) {
        CarVectorTone.INK -> colors.ink
        CarVectorTone.CAR_FILL -> colors.carFill
        CarVectorTone.GLASS_TINT -> colors.glassTint
        CarVectorTone.BG_HI -> colors.bgHi
    }
}

private fun DrawScope.drawTwin5SpokeWheel(
    cx: Float,
    cy: Float,
    wheel: ParsedWheelGeometry,
    rotationDeg: Float,
    colors: MistColors
) {
    withTransform({ translate(left = cx, top = cy) }) {
        // Outer slim gap ring matching Mist canvas background
        drawCircle(
            color = colors.bg,
            radius = wheel.radius + 0.5f,
            center = Offset.Zero
        )
        withTransform({ rotate(degrees = rotationDeg, pivot = Offset.Zero) }) {
            drawPath(path = wheel.tireBandEvenOddPath, color = colors.ink, style = Fill)
            drawCircle(
                color = colors.ink,
                radius = wheel.rimEdgeRadius,
                center = Offset.Zero,
                style = Stroke(width = 1.6f)
            )
            for (spoke in wheel.twinSpokes) {
                drawLine(
                    color = colors.ink,
                    start = spoke.start,
                    end = spoke.end,
                    strokeWidth = 2.2f,
                    cap = StrokeCap.Round
                )
            }
            drawCircle(color = colors.ink, radius = wheel.hubOuterRadius, center = Offset.Zero)
            drawCircle(color = colors.bg, radius = wheel.hubInnerRadius, center = Offset.Zero)
        }
    }
}

private fun DrawScope.drawAmberRadialHalo(
    halo: HaloOvalSpec,
    haloAlpha: Float,
    colors: MistColors
) {
    if (halo.rx <= 0f || halo.ry <= 0f) return
    val ratioY = halo.ry / halo.rx
    withTransform({
        translate(left = halo.cx, top = halo.cy)
        scale(scaleX = 1f, scaleY = ratioY, pivot = Offset.Zero)
    }) {
        drawCircle(
            brush = Brush.radialGradient(
                colorStops = arrayOf(
                    0.0f to colors.amberBright.copy(alpha = 0.72f * haloAlpha),
                    0.55f to colors.amber.copy(alpha = 0.22f * haloAlpha),
                    1.0f to colors.amber.copy(alpha = 0f)
                ),
                center = Offset.Zero,
                radius = halo.rx
            ),
            radius = halo.rx,
            center = Offset.Zero
        )
    }
}

private fun DrawScope.drawAcRibbon(
    path: androidx.compose.ui.graphics.Path,
    cycleT: Float,
    dashOn: Float,
    dashOff: Float,
    accent: Color
) {
    val phase = 68f - 136f * cycleT
    val alpha = when {
        cycleT < 0.25f -> (cycleT / 0.25f) * 0.72f
        cycleT < 0.75f -> 0.72f - ((cycleT - 0.25f) / 0.50f) * 0.16f
        else -> (1f - (cycleT - 0.75f) / 0.25f) * 0.56f
    }
    if (alpha > 0.01f) {
        drawPath(
            path = path,
            color = accent.copy(alpha = alpha.coerceIn(0f, 1f)),
            style = Stroke(
                width = 1.6f,
                cap = StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(dashOn, dashOff), phase)
            )
        )
    }
}

private fun DrawScope.drawSideDoor25D(
    door: SideDoorPanelParsed,
    nearOpenProgress: Float,
    farOpenProgress: Float,
    colors: MistColors,
    farDoorDash: PathEffect,
    matrixScratch: Matrix
) {
    // 1. Far-side door subtle peek above roofline (FR / RR)
    if (farOpenProgress > 0.01f) {
        val peekAlpha = 0.58f * farOpenProgress
        val peekShiftY = 4f - 6f * farOpenProgress
        val peekScaleY = 0.70f + 0.30f * farOpenProgress
        val pivot = Offset(door.x1, door.yGlassTop + 2f)
        withTransform({
            translate(left = 0f, top = peekShiftY)
            scale(scaleX = 1f, scaleY = peekScaleY, pivot = pivot)
        }) {
            drawPath(
                path = door.farDoorPeekPath,
                color = colors.glassTint.copy(alpha = (colors.glassTint.alpha + 0.06f) * farOpenProgress),
                style = Fill
            )
            drawPath(
                path = door.farDoorPeekPath,
                color = colors.ink.copy(alpha = peekAlpha),
                style = Stroke(width = 1.5f, pathEffect = farDoorDash)
            )
        }
    }

    // 2. Near-side recessed cabin opening + 2.5D perspective swung door panel (FL / RL)
    if (nearOpenProgress > 0.01f) {
        drawPath(
            path = door.cutoutShadowPath,
            color = colors.ink.copy(alpha = 0.11f * nearOpenProgress),
            style = Fill
        )
        door.cutoutSillLine?.let { (a, b) ->
            drawLine(
                color = colors.ink.copy(alpha = 0.45f * nearOpenProgress),
                start = a,
                end = b,
                strokeWidth = 1.2f
            )
        }
        drawLine(
            color = colors.amber.copy(alpha = 0.85f * nearOpenProgress),
            start = door.cutoutAmberJambLine.first,
            end = door.cutoutAmberJambLine.second,
            strokeWidth = 1.8f,
            cap = StrokeCap.Round
        )

        // CSS: transform-origin: left center; scaleX(0.96 -> 0.78) skewY(0 -> 7deg) translate(-2px, 5px)
        val scaleX = 0.96f - 0.18f * nearOpenProgress
        val skewYRad = (7.0 * nearOpenProgress) * PI / 180.0
        val shearY = tan(skewYRad).toFloat()
        val transX = -2f * nearOpenProgress
        val transY = 5f * nearOpenProgress
        val pivotX = door.x1
        val pivotY = (door.yGlassTop + door.yBottom) * 0.5f

        matrixScratch.reset()
        matrixScratch.values[Matrix.ScaleX] = scaleX
        matrixScratch.values[Matrix.SkewY] = shearY
        matrixScratch.values[Matrix.TranslateX] = pivotX + transX - scaleX * pivotX
        matrixScratch.values[Matrix.TranslateY] = transY - shearY * pivotX

        withTransform({ transform(matrixScratch) }) {
            drawPath(
                path = door.swungPanelPath,
                color = colors.bgHi.copy(alpha = nearOpenProgress),
                style = Fill
            )
            drawPath(
                path = door.swungPanelPath,
                color = colors.ink.copy(alpha = nearOpenProgress),
                style = Stroke(width = 2.4f, join = androidx.compose.ui.graphics.StrokeJoin.Round)
            )
            drawPath(
                path = door.swungWindowPath,
                color = colors.glassTint.copy(alpha = colors.glassTint.alpha * nearOpenProgress),
                style = Fill
            )
            drawPath(
                path = door.swungWindowPath,
                color = colors.ink.copy(alpha = nearOpenProgress),
                style = Stroke(
                    width = door.windowStrokeWidth,
                    join = androidx.compose.ui.graphics.StrokeJoin.Round
                )
            )
            drawLine(
                color = colors.ink.copy(alpha = 0.78f * nearOpenProgress),
                start = door.swungHandleLine.first,
                end = door.swungHandleLine.second,
                strokeWidth = 1.9f,
                cap = StrokeCap.Round
            )
            door.swungCreaseLine?.let { (c1, c2) ->
                drawLine(
                    color = colors.ink.copy(alpha = 0.42f * nearOpenProgress),
                    start = c1,
                    end = c2,
                    strokeWidth = 1.5f,
                    cap = StrokeCap.Round
                )
            }
            drawRoundRect(
                color = colors.amberBright.copy(alpha = nearOpenProgress),
                topLeft = door.reflectorRect.topLeft,
                size = door.reflectorRect.size,
                cornerRadius = CornerRadius(1.5f, 1.5f)
            )
        }
    }
}

/**
 * Matches `@keyframes bodySuspension` in `android-2.0-ui-preview.html`:
 * `0%, 100%: 0px; 28%: -1.2px; 58%: +0.5px; 82%: -0.7px`.
 */
private fun computeSuspensionBounceY(t: Float): Float {
    return when {
        t < 0.28f -> lerp(0f, -1.2f, t / 0.28f)
        t < 0.58f -> lerp(-1.2f, 0.5f, (t - 0.28f) / 0.30f)
        t < 0.82f -> lerp(0.5f, -0.7f, (t - 0.58f) / 0.24f)
        else -> lerp(-0.7f, 0f, (t - 0.82f) / 0.18f)
    }
}

/**
 * Computes `(amberLampAlpha, amberHaloAlpha)` matching `@keyframes amberDoubleFlash` (1.15s)
 * and `@keyframes amberHazardLoop` (0.92s steps) verbatim.
 */
private fun computeAmberIntensities(
    isDoubleFlashing: Boolean,
    doubleFlashT: Float,
    hazardActive: Boolean,
    hazardLoopT: Float,
    reducedMotion: Boolean
): Pair<Float, Float> {
    var lamp = 0f
    var halo = 0f

    if (isDoubleFlashing) {
        if (reducedMotion) {
            lamp = 1f - doubleFlashT
            halo = 0.82f * (1f - doubleFlashT)
        } else {
            lamp = when {
                doubleFlashT < 0.14f -> lerp(0f, 1f, doubleFlashT / 0.14f)
                doubleFlashT < 0.32f -> lerp(1f, 0.08f, (doubleFlashT - 0.14f) / 0.18f)
                doubleFlashT < 0.50f -> lerp(0.08f, 1f, (doubleFlashT - 0.32f) / 0.18f)
                doubleFlashT < 0.74f -> lerp(1f, 0.14f, (doubleFlashT - 0.50f) / 0.24f)
                else -> lerp(0.14f, 0f, (doubleFlashT - 0.74f) / 0.26f)
            }
            halo = when {
                doubleFlashT < 0.14f -> lerp(0f, 0.88f, doubleFlashT / 0.14f)
                doubleFlashT < 0.32f -> lerp(0.88f, 0f, (doubleFlashT - 0.14f) / 0.18f)
                doubleFlashT < 0.50f -> lerp(0f, 0.88f, (doubleFlashT - 0.32f) / 0.18f)
                doubleFlashT < 0.74f -> lerp(0.88f, 0f, (doubleFlashT - 0.50f) / 0.24f)
                else -> 0f
            }
        }
    }

    if (hazardActive) {
        val (hzLamp, hzHalo) = if (reducedMotion) {
            1f to 0.85f
        } else if (hazardLoopT <= 0.48f) {
            1f to 0.82f
        } else {
            0.08f to 0f
        }
        lamp = max(lamp, hzLamp)
        halo = max(halo, hzHalo)
    }

    return lamp.coerceIn(0f, 1f) to halo.coerceIn(0f, 1f)
}

@Composable
private fun animateLoopFloat(
    active: Boolean,
    reducedMotion: Boolean,
    restingValue: Float,
    initialValue: Float,
    targetValue: Float,
    durationMillis: Int,
    repeatMode: RepeatMode = RepeatMode.Restart,
    label: String
): Float {
    if (!active || reducedMotion) return restingValue
    val transition = rememberInfiniteTransition(label = "${label}Transition")
    val animated by transition.animateFloat(
        initialValue = initialValue,
        targetValue = targetValue,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = durationMillis, easing = LinearEasing),
            repeatMode = repeatMode
        ),
        label = label
    )
    return animated
}

private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)

/**
 * Safely decodes a downsampled [ImageBitmap] from a `content://`, `file://`, or local path URI
 * using `ContentResolver.openInputStream` + `BitmapFactory.decodeStream` (`inJustDecodeBounds` +
 * power-of-2 `inSampleSize` + EXIF orientation normalization), returning `null` on any error.
 */
internal fun decodeDownsampledCoverBitmap(
    context: Context,
    rawUri: String,
    reqMaxWidth: Int = 1280,
    reqMaxHeight: Int = 720
): ImageBitmap? {
    val trimmed = rawUri.trim()
    if (trimmed.isEmpty()) return null

    val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null

    // Prefer ImageDecoder on API 28+ (handles HEIC/HEIF/WebP/10-bit HDR & EXIF orientation natively)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val scheme = uri.scheme?.lowercase()
        val source = runCatching {
            when (scheme) {
                null, "" -> {
                    val file = File(trimmed)
                    if (file.isFile && file.canRead()) ImageDecoder.createSource(file) else null
                }
                "file" -> {
                    val path = uri.path
                    val file = if (!path.isNullOrBlank()) File(path) else null
                    if (file != null && file.isFile && file.canRead()) {
                        ImageDecoder.createSource(file)
                    } else {
                        ImageDecoder.createSource(context.contentResolver, uri)
                    }
                }
                else -> ImageDecoder.createSource(context.contentResolver, uri)
            }
        }.getOrNull()
        if (source != null) {
            val decoded = runCatching {
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val srcW = info.size.width
                    val srcH = info.size.height
                    if (srcW > 0 && srcH > 0) {
                        val scale = min(
                            1f,
                            min(reqMaxWidth.toFloat() / srcW.toFloat(), reqMaxHeight.toFloat() / srcH.toFloat())
                        )
                        val targetW = max(1, (srcW * scale).roundToInt())
                        val targetH = max(1, (srcH * scale).roundToInt())
                        if (targetW < srcW || targetH < srcH) {
                            decoder.setTargetSize(targetW, targetH)
                        }
                    }
                }
            }.getOrNull()
            if (decoded != null) {
                return decoded.asImageBitmap()
            }
        }
    }

    fun openStream(targetUri: Uri): InputStream? {
        return when (targetUri.scheme?.lowercase()) {
            null, "" -> {
                val file = File(trimmed)
                if (file.isFile && file.canRead()) file.inputStream() else null
            }
            "file" -> {
                val path = targetUri.path
                val file = if (!path.isNullOrBlank()) File(path) else null
                if (file != null && file.isFile && file.canRead()) {
                    file.inputStream()
                } else {
                    context.contentResolver.openInputStream(targetUri)
                }
            }
            else -> context.contentResolver.openInputStream(targetUri)
        }
    }

    return try {

        // Pass 1: Bounds only (zero pixel allocation)
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        } ?: return null

        val srcW = boundsOpts.outWidth
        val srcH = boundsOpts.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        var sampleSize = 1
        while ((srcW / (sampleSize * 2)) >= reqMaxWidth || (srcH / (sampleSize * 2)) >= reqMaxHeight) {
            sampleSize *= 2
        }

        // Optional EXIF rotation check
        val exifOrientation = runCatching {
            openStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        // Pass 2: Downsampled pixel decode
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = openStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        val rotateDeg = when (exifOrientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        val finalBitmap = if (rotateDeg != 0f) {
            val m = AndroidMatrix().apply { postRotate(rotateDeg) }
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
            if (rotated !== decoded) decoded.recycle()
            rotated
        } else {
            decoded
        }
        finalBitmap.asImageBitmap()
    } catch (_: Throwable) {
        null
    }
}
