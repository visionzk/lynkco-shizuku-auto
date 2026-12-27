package io.github.lkyauto.lynkco.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val DockBarHeight = 58.dp
private val DockOrbSize = 58.dp
private val DockSplitGap = 10.dp
private val DockActivePillHeight = 46.dp
private val DockCapsuleShape = RoundedCornerShape(percent = 50)

/**
 * 120fps split floating Liquid-Glass Dock:
 * - Zero recomposition during horizontal drag (position & elastic edge overload are read strictly
 *   inside `graphicsLayer` and `offset` placement/draw phases).
 * - Zero per-pointer-event coroutine launches (uses synchronous `MutableFloatState` during drag
 *   and a single cancellable spring job on release/tap).
 * - Zero offscreen `RenderEffect` blur pass on gradients & zero per-frame `PathOperation.Difference`
 *   (all vector icons & refraction sheens are cached inside `drawWithCache` using EvenOdd paths).
 */
@Composable
fun LiquidGlassDock(
    tabs: List<MainDockTab>,
    activeTab: MainDockTab,
    onSelectTab: (MainDockTab) -> Unit,
    onOpenMenuSheet: () -> Unit,
    modifier: Modifier = Modifier
) {
    val showCapsule = shouldShowDockCapsule(tabs)
    val resolvedActiveTab = resolveActiveDockTab(activeTab, tabs)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 14.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showCapsule) {
            LiquidGlassDockCapsule(
                tabs = tabs,
                activeTab = resolvedActiveTab,
                onSelectTab = onSelectTab,
                modifier = Modifier
                    .weight(1f)
                    .height(DockBarHeight)
            )
            Spacer(modifier = Modifier.width(DockSplitGap))
        }

        LiquidGlassMenuOrb(
            onClick = onOpenMenuSheet
        )
    }
}

@Composable
private fun LiquidGlassDockCapsule(
    tabs: List<MainDockTab>,
    activeTab: MainDockTab,
    onSelectTab: (MainDockTab) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val reducedMotion = rememberIsReducedMotion()
    val scope = rememberCoroutineScope()

    val activeIndex = tabs.indexOf(activeTab).coerceAtLeast(0)

    // Read strictly inside layout/draw lambdas so dragging triggers 0 recompositions
    val visualIndexState = remember(tabs.size) { mutableFloatStateOf(activeIndex.toFloat()) }
    val edgeOverloadState = remember { mutableFloatStateOf(0f) }
    val animJobHolder = remember { object { var job: Job? = null } }

    var isDragging by remember { mutableStateOf(false) }
    var dragHoveredIndex by remember(tabs.size) { mutableIntStateOf(activeIndex) }

    val currentActiveIndex by rememberUpdatedState(activeIndex)
    val currentOnSelectTab by rememberUpdatedState(onSelectTab)
    val currentTabs by rememberUpdatedState(tabs)

    fun animateToIndex(targetIdx: Int, bouncy: Boolean) {
        animJobHolder.job?.cancel()
        if (reducedMotion) {
            visualIndexState.floatValue = targetIdx.toFloat()
            edgeOverloadState.floatValue = 0f
            return
        }
        val startIdx = visualIndexState.floatValue
        val startOverload = edgeOverloadState.floatValue
        animJobHolder.job = scope.launch {
            val idxAnim = Animatable(startIdx)
            val overloadAnim = Animatable(startOverload)
            val damping = if (bouncy) Spring.DampingRatioMediumBouncy else 0.72f
            launch {
                idxAnim.animateTo(
                    targetValue = targetIdx.toFloat(),
                    animationSpec = spring(dampingRatio = damping, stiffness = Spring.StiffnessMedium)
                ) {
                    visualIndexState.floatValue = value
                }
            }
            if (abs(startOverload) > 0.0005f) {
                launch {
                    overloadAnim.animateTo(
                        targetValue = 0f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessMedium
                        )
                    ) {
                        edgeOverloadState.floatValue = value
                    }
                }
            } else {
                edgeOverloadState.floatValue = 0f
            }
        }
    }

    LaunchedEffect(activeIndex, isDragging, reducedMotion) {
        if (!isDragging) {
            dragHoveredIndex = activeIndex
            animateToIndex(activeIndex, bouncy = false)
        }
    }

    val displayedActiveIndex = if (isDragging) dragHoveredIndex else activeIndex
    val overloadShiftMaxPx = with(density) { 10.dp.toPx() }
    val pillOverloadNudgePx = with(density) { 5.dp.toPx() }
    val pillScaleState = animateFloatAsState(
        targetValue = if (isDragging && !reducedMotion) 1.045f else 1f,
        animationSpec = spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow),
        label = "dockPillDragScale"
    )

    // Transform read strictly in draw phase (zero recomposition per frame)
    val capsuleOuterModifier = modifier.graphicsLayer {
        val ov = if (reducedMotion) 0f else edgeOverloadState.floatValue
        val absOv = abs(ov)
        if (absOv > 0.0005f) {
            translationX = ov * (overloadShiftMaxPx / 0.30f)
            scaleX = 1f + absOv * 0.14f
            scaleY = 1f - absOv * 0.09f
            transformOrigin = TransformOrigin(
                pivotFractionX = if (ov < 0f) 1f else 0f,
                pivotFractionY = 0.5f
            )
        } else {
            translationX = 0f
            scaleX = 1f
            scaleY = 1f
        }
    }

    LiquidGlassSurface(
        shape = DockCapsuleShape,
        cornerRadius = 29.dp,
        modifier = capsuleOuterModifier
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight()
                .padding(horizontal = 6.dp, vertical = 6.dp)
                .pointerInput(tabs.size, reducedMotion) {
                    val slopPx = 6.dp.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val trackWidthPx = size.width.toFloat().coerceAtLeast(1f)
                        val count = currentTabs.size
                        if (count <= 0) return@awaitEachGesture

                        val slotWidthPx = trackWidthPx / count.toFloat()
                        val minPillPx = 74.dp.toPx()
                        val pillWidthPx = maxOf(slotWidthPx, minPillPx).coerceAtMost(trackWidthPx)
                        val travelSpanPx = (trackWidthPx - pillWidthPx).coerceAtLeast(1f)

                        val initialFraction = if (count > 1) {
                            (visualIndexState.floatValue / (count - 1).toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        val activePillLeftPx = initialFraction * travelSpanPx
                        val startedInActivePill =
                            down.position.x in activePillLeftPx..(activePillLeftPx + pillWidthPx)
                        val grabOffsetPx = if (startedInActivePill) {
                            down.position.x - activePillLeftPx
                        } else {
                            pillWidthPx * 0.5f
                        }

                        var dragging = false
                        var lastHovered = currentActiveIndex
                        var inEdgeOverload = false
                        var pointerUp = false

                        while (!pointerUp) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                            if (change == null || !change.pressed) {
                                pointerUp = true
                                break
                            }
                            val dx = change.position.x - down.position.x
                            if (!dragging && abs(dx) > slopPx) {
                                animJobHolder.job?.cancel()
                                dragging = true
                                isDragging = true
                                dragHoveredIndex = lastHovered
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            if (dragging) {
                                change.consume()
                                val targetLeft = change.position.x - grabOffsetPx
                                val rawIndex = if (count > 1) {
                                    (targetLeft / travelSpanPx) * (count - 1).toFloat()
                                } else {
                                    0f
                                }
                                val dragState = computeMagneticDockPosition(
                                    rawIndex = rawIndex,
                                    tabCount = count
                                )
                                if (dragState.hoveredIndex != lastHovered) {
                                    lastHovered = dragState.hoveredIndex
                                    dragHoveredIndex = lastHovered
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                val nowOverloaded = abs(dragState.edgeOverload) > 0.12f
                                if (nowOverloaded && !inEdgeOverload) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                                inEdgeOverload = nowOverloaded

                                // Synchronous state write -> 0 coroutine allocations per touch event!
                                visualIndexState.floatValue = dragState.visualIndex
                                edgeOverloadState.floatValue =
                                    if (reducedMotion) 0f else dragState.edgeOverload
                            }
                        }

                        if (!dragging) {
                            val tappedIdx = (down.position.x / slotWidthPx)
                                .toInt()
                                .coerceIn(0, count - 1)
                            dragHoveredIndex = tappedIdx
                            currentOnSelectTab(currentTabs[tappedIdx])
                            animateToIndex(tappedIdx, bouncy = false)
                        } else {
                            val commitIdx = lastHovered.coerceIn(0, count - 1)
                            isDragging = false
                            dragHoveredIndex = commitIdx
                            currentOnSelectTab(currentTabs[commitIdx])
                            animateToIndex(commitIdx, bouncy = true)
                        }
                    }
                }
        ) {
            val trackWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
            val count = tabs.size.coerceAtLeast(1)
            val slotWidthPx = trackWidthPx / count.toFloat()
            val minPillPx = with(density) { 74.dp.toPx() }
            val pillWidthPx = maxOf(slotWidthPx, minPillPx).coerceAtMost(trackWidthPx)
            val pillWidthDp = with(density) { pillWidthPx.toDp() }
            val travelSpanPx = (trackWidthPx - pillWidthPx).coerceAtLeast(0f)

            val innerRimColor = if (colors.isDark) {
                colors.glassEdge.copy(alpha = if (isDragging) 0.48f else 0.24f)
            } else {
                Color.White.copy(alpha = if (isDragging) 0.96f else 0.72f)
            }

            // Sliding magnetic ice-blue pill — offset & scale read strictly in placement/draw phase!
            Box(
                modifier = Modifier
                    .offset {
                        val vIdx = visualIndexState.floatValue
                        val ov = if (reducedMotion) 0f else edgeOverloadState.floatValue
                        val progressFraction = if (count > 1) {
                            (vIdx / (count - 1).toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        val xPx = progressFraction * travelSpanPx +
                            ov * (pillOverloadNudgePx / 0.30f)
                        IntOffset(xPx.roundToInt(), 0)
                    }
                    .width(pillWidthDp)
                    .height(DockActivePillHeight)
                    .graphicsLayer {
                        val absOv = if (reducedMotion) 0f else abs(edgeOverloadState.floatValue)
                        val baseScale = pillScaleState.value
                        scaleX = baseScale + absOv * 0.10f
                        scaleY = baseScale - absOv * 0.06f
                    }
                    .clip(DockCapsuleShape)
                    .background(colors.activePill, DockCapsuleShape)
                    .border(
                        width = if (isDragging) 1.dp else 0.75.dp,
                        color = innerRimColor,
                        shape = DockCapsuleShape
                    )
            )

            // Razor-sharp foreground tab items (active: icon + bold label; inactive: text ONLY)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                tabs.forEachIndexed { idx, tab ->
                    val isSelected = idx == displayedActiveIndex
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .semantics(mergeDescendants = true) {
                                role = Role.Tab
                                selected = isSelected
                                contentDescription = tab.label
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        if (isSelected) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                                modifier = Modifier.padding(horizontal = 4.dp)
                            ) {
                                ActiveDockTabGlyph(
                                    tab = tab,
                                    tint = colors.activeInk,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = tab.label,
                                    color = colors.activeInk,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Clip
                                )
                            }
                        } else {
                            Text(
                                text = tab.label,
                                color = colors.ink,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Clip
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiquidGlassMenuOrb(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    val reducedMotion = rememberIsReducedMotion()
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scaleState = animateFloatAsState(
        targetValue = if (isPressed) 0.95f else 1f,
        animationSpec = tween(durationMillis = if (reducedMotion) 0 else 110),
        label = "dockOrbPressScale"
    )

    LiquidGlassSurface(
        shape = CircleShape,
        cornerRadius = 29.dp,
        modifier = modifier
            .size(DockOrbSize)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .semantics {
                contentDescription = "打开日志与设置菜单"
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick
            )
    ) {
        OrbSparkleMenuGlyph(
            tint = colors.ink,
            modifier = Modifier
                .align(Alignment.Center)
                .size(22.dp)
        )
    }
}

/**
 * Layered Mist Studio Liquid-Glass container using pure cached GPU gradients (no offscreen
 * Gaussian blur pass over smooth gradients) so foreground icons and typography stay 100% crisp.
 */
@Composable
private fun LiquidGlassSurface(
    shape: Shape,
    cornerRadius: Dp,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val colors = MistTheme.colors
    val ambientShadow = if (colors.isDark) {
        Color.Black.copy(alpha = 0.52f)
    } else {
        Color(0xFF0F172A).copy(alpha = 0.16f)
    }
    val spotShadow = if (colors.isDark) {
        Color.Black.copy(alpha = 0.68f)
    } else {
        Color(0xFF0F172A).copy(alpha = 0.22f)
    }

    Box(
        modifier = modifier
            .shadow(
                elevation = if (colors.isDark) 14.dp else 10.dp,
                shape = shape,
                ambientColor = ambientShadow,
                spotColor = spotShadow
            )
            .clip(shape)
            .drawWithCache {
                val baseBrush = Brush.verticalGradient(
                    colors = listOf(colors.glass, colors.glassBottom)
                )
                val topGlow = if (colors.isDark) {
                    Color(0xFF52ACF8).copy(alpha = 0.08f)
                } else {
                    Color.White.copy(alpha = 0.42f)
                }
                val bottomTint = if (colors.isDark) {
                    Color.White.copy(alpha = 0.03f)
                } else {
                    Color(0xFFCEE9FF).copy(alpha = 0.15f)
                }
                val sheenBrush = Brush.linearGradient(
                    colors = listOf(topGlow, Color.Transparent, bottomTint),
                    start = Offset.Zero,
                    end = Offset(size.width * 0.85f, size.height)
                )
                val radiusPx = cornerRadius.toPx()
                val strokePx = 1.dp.toPx()
                val halfStroke = strokePx * 0.5f
                val insetSize = Size(
                    width = (size.width - strokePx).coerceAtLeast(0f),
                    height = (size.height - strokePx).coerceAtLeast(0f)
                )
                val innerInset = strokePx * 1.35f
                val innerSize = Size(
                    width = (size.width - innerInset * 2f).coerceAtLeast(0f),
                    height = (size.height - innerInset * 2f).coerceAtLeast(0f)
                )
                val innerRadius = (radiusPx - strokePx).coerceAtLeast(0f)
                val topSpecular = if (colors.isDark) {
                    Color.White.copy(alpha = 0.22f)
                } else {
                    Color.White.copy(alpha = 0.95f)
                }
                val bottomRim = if (colors.isDark) {
                    Color.Black.copy(alpha = 0.35f)
                } else {
                    Color(0xFF0F172A).copy(alpha = 0.06f)
                }
                val innerHighlightBrush = Brush.verticalGradient(
                    colorStops = arrayOf(
                        0.0f to topSpecular,
                        0.32f to Color.Transparent,
                        0.78f to Color.Transparent,
                        1.0f to bottomRim
                    )
                )
                val strokeStyle = Stroke(width = strokePx)
                val outerCorner = CornerRadius(radiusPx, radiusPx)
                val innerCorner = CornerRadius(innerRadius, innerRadius)
                onDrawBehind {
                    drawRect(brush = baseBrush)
                    drawRect(brush = sheenBrush)
                    drawRoundRect(
                        color = colors.glassEdge,
                        topLeft = Offset(halfStroke, halfStroke),
                        size = insetSize,
                        cornerRadius = outerCorner,
                        style = strokeStyle
                    )
                    drawRoundRect(
                        brush = innerHighlightBrush,
                        topLeft = Offset(innerInset, innerInset),
                        size = innerSize,
                        cornerRadius = innerCorner,
                        style = strokeStyle
                    )
                }
            }
    ) {
        content()
    }
}

/**
 * Draws the 4 active-tab vector icons using cached geometry (`drawWithCache` + EvenOdd cutouts,
 * zero `PathOperation.Difference` and zero per-frame allocations).
 */
@Composable
private fun ActiveDockTabGlyph(
    tab: MainDockTab,
    tint: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.drawWithCache {
            val sx = size.width / 24f
            val sy = size.height / 24f
            val scale = minOf(sx, sy)
            val strokeStyle = Stroke(width = 2.1f * scale, cap = StrokeCap.Round, join = StrokeJoin.Round)

            when (tab) {
                MainDockTab.CAR -> {
                    val carPath = Path().apply {
                        fillType = PathFillType.EvenOdd
                        // Outer silhouette
                        moveTo(5.4f * sx, 10.5f * sy)
                        lineTo(7.3f * sx, 6.4f * sy)
                        quadraticTo(7.8f * sx, 5.2f * sy, 9.1f * sx, 5.2f * sy)
                        lineTo(14.9f * sx, 5.2f * sy)
                        quadraticTo(16.2f * sx, 5.2f * sy, 16.7f * sx, 6.4f * sy)
                        lineTo(18.6f * sx, 10.5f * sy)
                        quadraticTo(20.5f * sx, 10.9f * sy, 20.5f * sx, 12.9f * sy)
                        lineTo(20.5f * sx, 16.7f * sy)
                        quadraticTo(20.5f * sx, 17.9f * sy, 19.3f * sx, 17.9f * sy)
                        lineTo(18.2f * sx, 17.9f * sy)
                        quadraticTo(17.0f * sx, 17.9f * sy, 17.0f * sx, 16.7f * sy)
                        lineTo(17.0f * sx, 15.9f * sy)
                        lineTo(7.0f * sx, 15.9f * sy)
                        lineTo(7.0f * sx, 16.7f * sy)
                        quadraticTo(7.0f * sx, 17.9f * sy, 5.8f * sx, 17.9f * sy)
                        lineTo(4.7f * sx, 17.9f * sy)
                        quadraticTo(3.5f * sx, 17.9f * sy, 3.5f * sx, 16.7f * sy)
                        lineTo(3.5f * sx, 12.9f * sy)
                        quadraticTo(3.5f * sx, 10.9f * sy, 5.4f * sx, 10.5f * sy)
                        close()
                        // Windshield cutout
                        moveTo(7.5f * sx, 10.5f * sy)
                        lineTo(16.5f * sx, 10.5f * sy)
                        lineTo(15.1f * sx, 7.4f * sy)
                        quadraticTo(14.9f * sx, 7.05f * sy, 14.55f * sx, 7.05f * sy)
                        lineTo(9.45f * sx, 7.05f * sy)
                        quadraticTo(9.1f * sx, 7.05f * sy, 8.9f * sx, 7.4f * sy)
                        close()
                        // Twin headlamp cutouts
                        addOval(Rect(center = Offset(7.4f * sx, 13.2f * sy), radius = 1.15f * scale))
                        addOval(Rect(center = Offset(16.6f * sx, 13.2f * sy), radius = 1.15f * scale))
                    }
                    onDrawBehind {
                        drawPath(path = carPath, color = tint)
                    }
                }

                MainDockTab.CONTROL -> {
                    val strokeWidth = 2.1f * scale
                    val knobR = 2.2f * scale
                    onDrawBehind {
                        drawLine(tint, Offset(4f * sx, 8f * sy), Offset(12.6f * sx, 8f * sy), strokeWidth, StrokeCap.Round)
                        drawLine(tint, Offset(17.4f * sx, 8f * sy), Offset(20f * sx, 8f * sy), strokeWidth, StrokeCap.Round)
                        drawLine(tint, Offset(4f * sx, 16f * sy), Offset(6.6f * sx, 16f * sy), strokeWidth, StrokeCap.Round)
                        drawLine(tint, Offset(11.4f * sx, 16f * sy), Offset(20f * sx, 16f * sy), strokeWidth, StrokeCap.Round)
                        drawCircle(tint, knobR, Offset(15f * sx, 8f * sy))
                        drawCircle(tint, knobR, Offset(9f * sx, 16f * sy))
                    }
                }

                MainDockTab.TRIP -> {
                    val nodeR = 2.2f * scale
                    val curve = Path().apply {
                        moveTo(8f * sx, 16f * sy)
                        cubicTo(11f * sx, 13f * sy, 9f * sx, 10f * sy, 12f * sx, 8f * sy)
                        cubicTo(14f * sx, 6.6f * sy, 15.5f * sx, 6.5f * sy, 16.2f * sx, 6.5f * sy)
                    }
                    onDrawBehind {
                        drawCircle(tint, nodeR, Offset(6f * sx, 18f * sy))
                        drawCircle(tint, nodeR, Offset(18f * sx, 6f * sy))
                        drawPath(path = curve, color = tint, style = strokeStyle)
                    }
                }

                MainDockTab.SERVICE -> {
                    val star = Path().apply {
                        moveTo(12f * sx, 3f * sy)
                        lineTo(14.4f * sx, 8.2f * sy)
                        lineTo(20f * sx, 8.9f * sy)
                        lineTo(15.9f * sx, 12.8f * sy)
                        lineTo(17f * sx, 18.4f * sy)
                        lineTo(12f * sx, 15.7f * sy)
                        lineTo(7f * sx, 18.4f * sy)
                        lineTo(8.1f * sx, 12.8f * sy)
                        lineTo(4f * sx, 8.9f * sy)
                        lineTo(9.6f * sx, 8.2f * sy)
                        close()
                    }
                    onDrawBehind {
                        drawPath(path = star, color = tint)
                    }
                }
            }
        }
    )
}

/**
 * Draws the detached right orb menu + 4-point sparkle glyph with cached geometry.
 */
@Composable
private fun OrbSparkleMenuGlyph(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.drawWithCache {
            val sx = size.width / 28f
            val sy = size.height / 28f
            val strokeWidth = 2.1f * minOf(sx, sy)
            val sparklePath = Path().apply {
                moveTo(21f * sx, 5.5f * sy)
                lineTo(21.65f * sx, 7.35f * sy)
                lineTo(23.5f * sx, 8f * sy)
                lineTo(21.65f * sx, 8.65f * sy)
                lineTo(21f * sx, 10.5f * sy)
                lineTo(20.35f * sx, 8.65f * sy)
                lineTo(18.5f * sx, 8f * sy)
                lineTo(20.35f * sx, 7.35f * sy)
                close()
            }
            onDrawBehind {
                drawLine(tint, Offset(5f * sx, 10f * sy), Offset(17f * sx, 10f * sy), strokeWidth, StrokeCap.Round)
                drawLine(tint, Offset(5f * sx, 18f * sy), Offset(23f * sx, 18f * sy), strokeWidth, StrokeCap.Round)
                drawPath(path = sparklePath, color = tint)
            }
        }
    )
}
