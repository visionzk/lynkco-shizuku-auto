package io.github.lkyauto.lynkco.ui

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Primary tabs available in the CloudCheck 2.0 split floating Liquid-Glass Dock.
 *
 * Canonical display order: [CAR] -> [CONTROL] -> [TRIP] -> [SERVICE] (hard cap <= 4).
 */
enum class MainDockTab(val label: String) {
    CAR("爱车"),
    CONTROL("车控"),
    TRIP("行程"),
    SERVICE("服务")
}

/**
 * Physics snapshot for the draggable Liquid-Glass Dock pill.
 *
 * @property visualIndex Magnetically attracted continuous tab coordinate inside `0..(tabCount - 1)`.
 * @property hoveredIndex Discrete nearest tab index `0..(tabCount - 1)` that will be selected on release.
 * @property edgeOverload Signed rubber-band edge stretch in `[-maxEdgeOverload, +maxEdgeOverload]`
 *   (`< 0` when pulling past left edge, `> 0` when pulling past right edge, `0f` within bounds).
 */
data class DockDragState(
    val visualIndex: Float,
    val hoveredIndex: Int,
    val edgeOverload: Float
)

/**
 * Computes smooth magnetic detent attraction around each tab center plus rubber-band edge overload
 * when the pointer is dragged past the first or last tab.
 *
 * Inside `[0, maxIndex]`, `f(delta) = delta - k * sin(2*pi*delta) / (2*pi)` has derivative
 * `1 - k * cos(2*pi*delta)`, slowing smoothly to `(1 - k)` at every tab center (gentle magnetic
 * pull) and accelerating to `(1 + k)` at midpoints while remaining strictly monotonic and smooth
 * for `0 <= k < 1`.
 */
fun computeMagneticDockPosition(
    rawIndex: Float,
    tabCount: Int,
    magnetStrength: Float = 0.44f,
    maxEdgeOverload: Float = 0.30f
): DockDragState {
    if (tabCount <= 1 || !rawIndex.isFinite()) {
        return DockDragState(visualIndex = 0f, hoveredIndex = 0, edgeOverload = 0f)
    }
    val maxIdx = (tabCount - 1).toFloat()
    val k = magnetStrength.coerceIn(0f, 0.85f)
    val maxPull = maxEdgeOverload.coerceIn(0f, 0.6f)

    if (rawIndex < 0f) {
        val overshoot = -rawIndex
        val damped = -maxPull * (overshoot / (overshoot + 0.55f))
        return DockDragState(
            visualIndex = 0f,
            hoveredIndex = 0,
            edgeOverload = damped
        )
    }
    if (rawIndex > maxIdx) {
        val overshoot = rawIndex - maxIdx
        val damped = maxPull * (overshoot / (overshoot + 0.55f))
        return DockDragState(
            visualIndex = maxIdx,
            hoveredIndex = tabCount - 1,
            edgeOverload = damped
        )
    }

    val nearest = rawIndex.roundToInt().coerceIn(0, tabCount - 1)
    val delta = rawIndex - nearest.toFloat()
    val attractedDelta = delta - k * (sin(2.0 * PI * delta.toDouble()) / (2.0 * PI)).toFloat()
    val visual = (nearest.toFloat() + attractedDelta).coerceIn(0f, maxIdx)
    return DockDragState(
        visualIndex = visual,
        hoveredIndex = nearest,
        edgeOverload = 0f
    )
}

/**
 * Resolves visible Dock tabs from active feature flags (Review Focus #4):
 * - When [gricEnabled] is `false`: ALWAYS returns `[SERVICE]` (never empty, never includes
 *   vehicle/control/trip tabs, regardless of [remoteControlEnabled] or [serviceEnabled]).
 * - When [gricEnabled] is `true`: returns `[CAR]` + (`[CONTROL]` if [remoteControlEnabled])
 *   + `[TRIP]` + (`[SERVICE]` if [serviceEnabled]).
 * - Returned list size is guaranteed to be in `1..4`.
 */
fun resolveDockTabs(
    gricEnabled: Boolean,
    remoteControlEnabled: Boolean,
    serviceEnabled: Boolean
): List<MainDockTab> {
    if (!gricEnabled) {
        return listOf(MainDockTab.SERVICE)
    }
    return buildList(4) {
        add(MainDockTab.CAR)
        if (remoteControlEnabled) {
            add(MainDockTab.CONTROL)
        }
        add(MainDockTab.TRIP)
        if (serviceEnabled) {
            add(MainDockTab.SERVICE)
        }
    }
}

/**
 * Returns `true` only when the left tab capsule should be rendered (`tabs.size > 1`).
 * When only `[SERVICE]` is active, the left capsule collapses and only the detached
 * right menu orb remains floating at bottom-end.
 */
fun shouldShowDockCapsule(tabs: List<MainDockTab>): Boolean = tabs.size > 1

/**
 * Guarantees the active tab always belongs to [tabs] when feature toggles change at runtime.
 * Falls back to `tabs.first()` (or [MainDockTab.SERVICE] if [tabs] is unexpectedly empty).
 */
fun resolveActiveDockTab(current: MainDockTab, tabs: List<MainDockTab>): MainDockTab {
    return if (current in tabs) {
        current
    } else {
        tabs.firstOrNull() ?: MainDockTab.SERVICE
    }
}
