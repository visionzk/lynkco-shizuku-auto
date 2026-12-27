package io.github.lkyauto.lynkco.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.lkyauto.lynkco.state.DEFAULT_HOME_QUICK_ACTIONS
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

const val HOME_QUICK_ACTION_SLOT_COUNT: Int = 4

enum class HomeQuickActionGlyph {
    LOCK,
    UNLOCK,
    CLIMATE,
    HAZARD,
    HORN_FLASH,
    WINDOW_CLOSE,
    WINDOW_VENT,
    TRUNK_OPEN,
    SEAT_HEAT,
    SEAT_VENT,
    STEERING_HEAT,
    DEFROST,
    RAPID_COOL,
    RAPID_WARM,
    CHARGE
}

@Immutable
data class HomeQuickActionSpec(
    val id: String,
    val label: String,
    val glyph: HomeQuickActionGlyph,
    val isHighRisk: Boolean = false,
    val blockedWhileDriving: Boolean = false,
    val protocolActions: List<String>,
    val confirmTitle: String = "",
    val confirmWarning: String = ""
)

/**
 * Full 15-item catalog of real Lynk & Co remote controls assignable to the 4 Home quick-control slots.
 * Default 4 slots match user contract: 锁车, 解锁, 空调, 双闪寻车.
 */
val HOME_QUICK_ACTION_CATALOG: List<HomeQuickActionSpec> = listOf(
    HomeQuickActionSpec(
        id = "lock_doors",
        label = "锁车",
        glyph = HomeQuickActionGlyph.LOCK,
        isHighRisk = false,
        blockedWhileDriving = true,
        protocolActions = listOf("lock_doors")
    ),
    HomeQuickActionSpec(
        id = "unlock_doors",
        label = "解锁",
        glyph = HomeQuickActionGlyph.UNLOCK,
        isHighRisk = true,
        blockedWhileDriving = true,
        protocolActions = listOf("unlock_doors"),
        confirmTitle = "确认远程解锁车门",
        confirmWarning = "远程解锁属于高风险物理车控操作，将打开全车门锁。请确认车辆处于安全可控环境且周边无失窃风险。"
    ),
    HomeQuickActionSpec(
        id = "climate_toggle",
        label = "空调",
        glyph = HomeQuickActionGlyph.CLIMATE,
        isHighRisk = false,
        blockedWhileDriving = false,
        protocolActions = listOf("climate_start", "climate_stop")
    ),
    HomeQuickActionSpec(
        id = "find_car_flash",
        label = "双闪寻车",
        glyph = HomeQuickActionGlyph.HAZARD,
        isHighRisk = false,
        blockedWhileDriving = false,
        protocolActions = listOf("find_car_flash")
    ),
    HomeQuickActionSpec(
        id = "find_car_horn_flash",
        label = "鸣笛寻车",
        glyph = HomeQuickActionGlyph.HORN_FLASH,
        isHighRisk = false,
        blockedWhileDriving = false,
        protocolActions = listOf("find_car_horn_flash")
    ),
    HomeQuickActionSpec(
        id = "close_windows",
        label = "一键关窗",
        glyph = HomeQuickActionGlyph.WINDOW_CLOSE,
        isHighRisk = false,
        blockedWhileDriving = true,
        protocolActions = listOf("close_windows")
    ),
    HomeQuickActionSpec(
        id = "vent_windows",
        label = "车窗透气",
        glyph = HomeQuickActionGlyph.WINDOW_VENT,
        isHighRisk = true,
        blockedWhileDriving = true,
        protocolActions = listOf("vent_windows"),
        confirmTitle = "确认车窗透气",
        confirmWarning = "高风险操作：车窗透气将微降全部车窗。请确认当前无雨雪天气且车辆停放在安全区域。"
    ),
    HomeQuickActionSpec(
        id = "unlock_trunk",
        label = "开尾门",
        glyph = HomeQuickActionGlyph.TRUNK_OPEN,
        isHighRisk = true,
        blockedWhileDriving = true,
        protocolActions = listOf("unlock_trunk"),
        confirmTitle = "确认开启/解锁后备箱",
        confirmWarning = "高风险操作：远程开启后备箱可能导致车内物品暴露或碰撞上方障碍物，请确认车辆周边安全。"
    ),
    HomeQuickActionSpec(
        id = "seat_heat",
        label = "座椅加热",
        glyph = HomeQuickActionGlyph.SEAT_HEAT,
        isHighRisk = false,
        blockedWhileDriving = false,
        protocolActions = listOf("seat_heat")
    ),
    HomeQuickActionSpec(
        id = "seat_ventilation",
        label = "座椅通风",
        glyph = HomeQuickActionGlyph.SEAT_VENT,
        isHighRisk = false,
        blockedWhileDriving = false,
        protocolActions = listOf("seat_ventilation")
    ),
    HomeQuickActionSpec(
        id = "steering_heat",
        label = "方向盘热",
        glyph = HomeQuickActionGlyph.STEERING_HEAT,
        isHighRisk = false,
        blockedWhileDriving = false,
        protocolActions = listOf("steering_heat")
    ),
    HomeQuickActionSpec(
        id = "defrost",
        label = "前挡除霜",
        glyph = HomeQuickActionGlyph.DEFROST,
        isHighRisk = false,
        blockedWhileDriving = false,
        protocolActions = listOf("defrost")
    ),
    HomeQuickActionSpec(
        id = "rapid_cool",
        label = "极速降温",
        glyph = HomeQuickActionGlyph.RAPID_COOL,
        isHighRisk = false,
        blockedWhileDriving = false,
        protocolActions = listOf("rapid_cool")
    ),
    HomeQuickActionSpec(
        id = "rapid_warm",
        label = "极速升温",
        glyph = HomeQuickActionGlyph.RAPID_WARM,
        isHighRisk = false,
        blockedWhileDriving = false,
        protocolActions = listOf("rapid_warm")
    ),
    HomeQuickActionSpec(
        id = "charge_toggle",
        label = "充电开关",
        glyph = HomeQuickActionGlyph.CHARGE,
        isHighRisk = false,
        blockedWhileDriving = false,
        protocolActions = listOf("charge_start", "charge_stop")
    )
)

private val HOME_QUICK_ACTION_BY_ID: Map<String, HomeQuickActionSpec> =
    HOME_QUICK_ACTION_CATALOG.associateBy { it.id }

fun findHomeQuickActionSpec(id: String): HomeQuickActionSpec? = HOME_QUICK_ACTION_BY_ID[id.trim()]

/**
 * Guarantees exactly [HOME_QUICK_ACTION_SLOT_COUNT] (4) valid, unique action IDs,
 * backfilling any missing/corrupt/duplicate slots from [DEFAULT_HOME_QUICK_ACTIONS].
 */
fun normalizeHomeQuickActions(raw: List<String>?): List<String> {
    val result = ArrayList<String>(HOME_QUICK_ACTION_SLOT_COUNT)
    val seen = HashSet<String>(HOME_QUICK_ACTION_SLOT_COUNT)
    raw.orEmpty().forEach { item ->
        val cleaned = item.trim()
        if (cleaned in HOME_QUICK_ACTION_BY_ID && seen.add(cleaned) && result.size < HOME_QUICK_ACTION_SLOT_COUNT) {
            result.add(cleaned)
        }
    }
    for (fallback in DEFAULT_HOME_QUICK_ACTIONS) {
        if (result.size >= HOME_QUICK_ACTION_SLOT_COUNT) break
        if (seen.add(fallback)) {
            result.add(fallback)
        }
    }
    for (spec in HOME_QUICK_ACTION_CATALOG) {
        if (result.size >= HOME_QUICK_ACTION_SLOT_COUNT) break
        if (seen.add(spec.id)) {
            result.add(spec.id)
        }
    }
    return result
}

/**
 * Assigns [newActionId] to [slotIndex]. If [newActionId] is already present at another slot,
 * cleanly swaps the two slots so there are never duplicate quick controls.
 */
fun replaceHomeQuickAction(
    current: List<String>,
    slotIndex: Int,
    newActionId: String
): List<String> {
    val norm = normalizeHomeQuickActions(current).toMutableList()
    if (slotIndex !in norm.indices || newActionId !in HOME_QUICK_ACTION_BY_ID) {
        return norm
    }
    val existingIdx = norm.indexOf(newActionId)
    if (existingIdx == slotIndex) {
        return norm
    }
    if (existingIdx >= 0) {
        val old = norm[slotIndex]
        norm[slotIndex] = newActionId
        norm[existingIdx] = old
    } else {
        norm[slotIndex] = newActionId
    }
    return norm
}

/**
 * Reorders a quick control from [fromIndex] to [toIndex] while preserving all 4 unique slots.
 */
fun moveHomeQuickAction(
    current: List<String>,
    fromIndex: Int,
    toIndex: Int
): List<String> {
    val norm = normalizeHomeQuickActions(current).toMutableList()
    if (fromIndex !in norm.indices || toIndex !in norm.indices || fromIndex == toIndex) {
        return norm
    }
    val item = norm.removeAt(fromIndex)
    norm.add(toIndex, item)
    return norm
}

@Composable
fun HomeQuickControlGlyphCanvas(
    glyph: HomeQuickActionGlyph,
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val thinStroke = Stroke(width = 1.45.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val w = size.width
        val h = size.height

        when (glyph) {
            HomeQuickActionGlyph.LOCK -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.21f, h * 0.46f),
                    size = Size(w * 0.58f, h * 0.40f),
                    cornerRadius = CornerRadius(2.4.dp.toPx(), 2.4.dp.toPx()),
                    style = stroke
                )
                val shackle = Path().apply {
                    moveTo(w * 0.35f, h * 0.46f)
                    lineTo(w * 0.35f, h * 0.31f)
                    cubicTo(w * 0.35f, h * 0.16f, w * 0.65f, h * 0.16f, w * 0.65f, h * 0.31f)
                    lineTo(w * 0.65f, h * 0.46f)
                }
                drawPath(shackle, color = tint, style = stroke)
            }

            HomeQuickActionGlyph.UNLOCK -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.21f, h * 0.46f),
                    size = Size(w * 0.58f, h * 0.40f),
                    cornerRadius = CornerRadius(2.4.dp.toPx(), 2.4.dp.toPx()),
                    style = stroke
                )
                val shackle = Path().apply {
                    moveTo(w * 0.35f, h * 0.46f)
                    lineTo(w * 0.35f, h * 0.30f)
                    cubicTo(w * 0.35f, h * 0.16f, w * 0.64f, h * 0.16f, w * 0.66f, h * 0.26f)
                }
                drawPath(shackle, color = tint, style = stroke)
            }

            HomeQuickActionGlyph.CLIMATE -> {
                for (rowFrac in listOf(0.38f, 0.64f)) {
                    val wave = Path().apply {
                        moveTo(w * 0.16f, h * rowFrac)
                        cubicTo(w * 0.32f, h * (rowFrac - 0.12f), w * 0.46f, h * (rowFrac + 0.12f), w * 0.60f, h * rowFrac)
                        cubicTo(w * 0.70f, h * (rowFrac - 0.08f), w * 0.78f, h * (rowFrac + 0.04f), w * 0.85f, h * (rowFrac - 0.04f))
                    }
                    drawPath(wave, color = tint, style = stroke)
                }
            }

            HomeQuickActionGlyph.HAZARD -> {
                val outer = Path().apply {
                    moveTo(w * 0.50f, h * 0.17f)
                    lineTo(w * 0.15f, h * 0.80f)
                    lineTo(w * 0.85f, h * 0.80f)
                    close()
                }
                val inner = Path().apply {
                    moveTo(w * 0.50f, h * 0.40f)
                    lineTo(w * 0.32f, h * 0.71f)
                    lineTo(w * 0.68f, h * 0.71f)
                    close()
                }
                drawPath(outer, color = tint, style = stroke)
                drawPath(inner, color = tint.copy(alpha = 0.65f), style = stroke)
            }

            HomeQuickActionGlyph.HORN_FLASH -> {
                val horn = Path().apply {
                    moveTo(w * 0.16f, h * 0.42f)
                    lineTo(w * 0.36f, h * 0.42f)
                    lineTo(w * 0.58f, h * 0.24f)
                    lineTo(w * 0.58f, h * 0.76f)
                    lineTo(w * 0.36f, h * 0.58f)
                    lineTo(w * 0.16f, h * 0.58f)
                    close()
                }
                drawPath(horn, color = tint, style = stroke)
                val wave1 = Path().apply {
                    moveTo(w * 0.70f, h * 0.36f)
                    quadraticTo(w * 0.78f, h * 0.50f, w * 0.70f, h * 0.64f)
                }
                val wave2 = Path().apply {
                    moveTo(w * 0.80f, h * 0.26f)
                    quadraticTo(w * 0.91f, h * 0.50f, w * 0.80f, h * 0.74f)
                }
                drawPath(wave1, color = tint, style = thinStroke)
                drawPath(wave2, color = tint.copy(alpha = 0.7f), style = thinStroke)
            }

            HomeQuickActionGlyph.WINDOW_CLOSE -> {
                val door = Path().apply {
                    moveTo(w * 0.18f, h * 0.82f)
                    lineTo(w * 0.18f, h * 0.46f)
                    lineTo(w * 0.42f, h * 0.20f)
                    lineTo(w * 0.82f, h * 0.20f)
                    lineTo(w * 0.82f, h * 0.82f)
                    close()
                }
                drawPath(door, color = tint, style = stroke)
                drawLine(tint, Offset(w * 0.18f, h * 0.52f), Offset(w * 0.82f, h * 0.52f), strokeWidth = 1.4.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.54f, h * 0.74f), Offset(w * 0.54f, h * 0.34f), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
                val arrow = Path().apply {
                    moveTo(w * 0.43f, h * 0.44f)
                    lineTo(w * 0.54f, h * 0.33f)
                    lineTo(w * 0.65f, h * 0.44f)
                }
                drawPath(arrow, color = tint, style = thinStroke)
            }

            HomeQuickActionGlyph.WINDOW_VENT -> {
                val door = Path().apply {
                    moveTo(w * 0.18f, h * 0.82f)
                    lineTo(w * 0.18f, h * 0.46f)
                    lineTo(w * 0.42f, h * 0.20f)
                    lineTo(w * 0.82f, h * 0.20f)
                    lineTo(w * 0.82f, h * 0.82f)
                    close()
                }
                drawPath(door, color = tint, style = stroke)
                drawLine(tint, Offset(w * 0.18f, h * 0.52f), Offset(w * 0.82f, h * 0.52f), strokeWidth = 1.4.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.54f, h * 0.34f), Offset(w * 0.54f, h * 0.72f), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
                val arrow = Path().apply {
                    moveTo(w * 0.43f, h * 0.62f)
                    lineTo(w * 0.54f, h * 0.73f)
                    lineTo(w * 0.65f, h * 0.62f)
                }
                drawPath(arrow, color = tint, style = thinStroke)
            }

            HomeQuickActionGlyph.TRUNK_OPEN -> {
                val rear = Path().apply {
                    moveTo(w * 0.14f, h * 0.74f)
                    lineTo(w * 0.14f, h * 0.50f)
                    lineTo(w * 0.48f, h * 0.46f)
                    lineTo(w * 0.62f, h * 0.56f)
                    lineTo(w * 0.84f, h * 0.58f)
                    lineTo(w * 0.84f, h * 0.74f)
                    close()
                }
                drawPath(rear, color = tint, style = stroke)
                drawLine(
                    color = tint,
                    start = Offset(w * 0.52f, h * 0.45f),
                    end = Offset(w * 0.82f, h * 0.22f),
                    strokeWidth = 2.0.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawCircle(tint, radius = 2.4.dp.toPx(), center = Offset(w * 0.32f, h * 0.77f), style = thinStroke)
                drawCircle(tint, radius = 2.4.dp.toPx(), center = Offset(w * 0.70f, h * 0.77f), style = thinStroke)
            }

            HomeQuickActionGlyph.SEAT_HEAT -> {
                val seat = Path().apply {
                    moveTo(w * 0.28f, h * 0.26f)
                    lineTo(w * 0.40f, h * 0.66f)
                    lineTo(w * 0.78f, h * 0.66f)
                }
                drawPath(seat, color = tint, style = stroke)
                drawLine(tint, Offset(w * 0.36f, h * 0.78f), Offset(w * 0.76f, h * 0.78f), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
                for (xFrac in listOf(0.56f, 0.72f)) {
                    val heat = Path().apply {
                        moveTo(w * xFrac, h * 0.54f)
                        quadraticTo(w * (xFrac - 0.06f), h * 0.44f, w * xFrac, h * 0.36f)
                        quadraticTo(w * (xFrac + 0.06f), h * 0.28f, w * xFrac, h * 0.20f)
                    }
                    drawPath(heat, color = tint, style = thinStroke)
                }
            }

            HomeQuickActionGlyph.SEAT_VENT -> {
                val seat = Path().apply {
                    moveTo(w * 0.28f, h * 0.26f)
                    lineTo(w * 0.40f, h * 0.66f)
                    lineTo(w * 0.78f, h * 0.66f)
                }
                drawPath(seat, color = tint, style = stroke)
                drawLine(tint, Offset(w * 0.36f, h * 0.78f), Offset(w * 0.76f, h * 0.78f), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(tint, radius = 2.6.dp.toPx(), center = Offset(w * 0.66f, h * 0.34f), style = thinStroke)
                drawLine(tint, Offset(w * 0.56f, h * 0.48f), Offset(w * 0.76f, h * 0.48f), strokeWidth = 1.4.dp.toPx(), cap = StrokeCap.Round)
            }

            HomeQuickActionGlyph.STEERING_HEAT -> {
                val cx = w * 0.5f
                val cy = h * 0.52f
                val r = w * 0.33f
                drawCircle(tint, radius = r, center = Offset(cx, cy), style = stroke)
                drawCircle(tint, radius = r * 0.22f, center = Offset(cx, cy), style = thinStroke)
                drawLine(tint, Offset(cx - r * 0.92f, cy), Offset(cx - r * 0.22f, cy), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(cx + r * 0.22f, cy), Offset(cx + r * 0.92f, cy), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(cx, cy + r * 0.22f), Offset(cx, cy + r * 0.92f), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
            }

            HomeQuickActionGlyph.DEFROST -> {
                val glass = Path().apply {
                    moveTo(w * 0.16f, h * 0.66f)
                    lineTo(w * 0.28f, h * 0.28f)
                    quadraticTo(w * 0.50f, h * 0.20f, w * 0.72f, h * 0.28f)
                    lineTo(w * 0.84f, h * 0.66f)
                    quadraticTo(w * 0.50f, h * 0.58f, w * 0.16f, h * 0.66f)
                    close()
                }
                drawPath(glass, color = tint, style = stroke)
                for (xFrac in listOf(0.36f, 0.50f, 0.64f)) {
                    val wave = Path().apply {
                        moveTo(w * xFrac, h * 0.84f)
                        quadraticTo(w * (xFrac - 0.05f), h * 0.72f, w * xFrac, h * 0.62f)
                        quadraticTo(w * (xFrac + 0.05f), h * 0.52f, w * xFrac, h * 0.44f)
                    }
                    drawPath(wave, color = tint, style = thinStroke)
                }
            }

            HomeQuickActionGlyph.RAPID_COOL -> {
                val cx = w * 0.5f
                val cy = h * 0.5f
                val r = w * 0.34f
                for (i in 0 until 3) {
                    val angle = (i * 60.0) * PI / 180.0
                    val dx = (cos(angle) * r).toFloat()
                    val dy = (sin(angle) * r).toFloat()
                    drawLine(tint, Offset(cx - dx, cy - dy), Offset(cx + dx, cy + dy), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
                }
                drawCircle(tint, radius = 2.0.dp.toPx(), center = Offset(cx, cy))
            }

            HomeQuickActionGlyph.RAPID_WARM -> {
                val cx = w * 0.5f
                val cy = h * 0.5f
                drawCircle(tint, radius = w * 0.17f, center = Offset(cx, cy), style = stroke)
                for (i in 0 until 8) {
                    val angle = (i * 45.0) * PI / 180.0
                    val r1 = w * 0.27f
                    val r2 = w * 0.37f
                    drawLine(
                        tint,
                        Offset(cx + (cos(angle) * r1).toFloat(), cy + (sin(angle) * r1).toFloat()),
                        Offset(cx + (cos(angle) * r2).toFloat(), cy + (sin(angle) * r2).toFloat()),
                        strokeWidth = 1.6.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }

            HomeQuickActionGlyph.CHARGE -> {
                val bolt = Path().apply {
                    moveTo(w * 0.56f, h * 0.14f)
                    lineTo(w * 0.24f, h * 0.54f)
                    lineTo(w * 0.48f, h * 0.54f)
                    lineTo(w * 0.42f, h * 0.86f)
                    lineTo(w * 0.76f, h * 0.46f)
                    lineTo(w * 0.52f, h * 0.46f)
                    close()
                }
                drawPath(bolt, color = tint, style = stroke)
            }
        }
    }
}

/**
 * Mist Studio interactive dialog opened when long-pressing any of the 4 Home quick-control buttons.
 * Allows both:
 * 1. Reordering positions via horizontal drag directly on the 4-slot bar OR left/right step buttons.
 * 2. Replacing any slot with any of the 15 real remote controls (smartly swapping if already assigned).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeQuickActionCustomizerDialog(
    initialActions: List<String>,
    initialSelectedSlot: Int,
    onSave: (List<String>) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MistTheme.colors
    val haptic = LocalHapticFeedback.current
    var draft by remember(initialActions) { mutableStateOf(normalizeHomeQuickActions(initialActions)) }
    var selectedSlot by remember(initialSelectedSlot) {
        mutableIntStateOf(initialSelectedSlot.coerceIn(0, HOME_QUICK_ACTION_SLOT_COUNT - 1))
    }
    var draggingSlot by remember { mutableIntStateOf(-1) }
    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    var slotRowWidthPx by remember { mutableIntStateOf(1) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .fillMaxHeight(0.84f)
                .clip(RoundedCornerShape(26.dp))
                .background(colors.bgHi)
                .border(1.dp, colors.glassEdge, RoundedCornerShape(26.dp))
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "自定义首页快捷控车",
                        color = colors.ink,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "横向拖拽调整位置，点击下方功能替换当前选中槽位",
                        color = colors.muted,
                        fontSize = 11.sp
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button) {
                            draft = DEFAULT_HOME_QUICK_ACTIONS
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = "恢复默认",
                        color = colors.activeInk,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // Section 1: 4 live draggable slots
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(colors.glassSolid)
                    .border(1.dp, colors.line, RoundedCornerShape(18.dp))
                    .padding(horizontal = 10.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onSizeChanged { slotRowWidthPx = it.width.coerceAtLeast(1) },
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    draft.forEachIndexed { idx, actionId ->
                        val spec = findHomeQuickActionSpec(actionId) ?: HOME_QUICK_ACTION_CATALOG.first()
                        val isSelected = idx == selectedSlot
                        val isDragging = idx == draggingSlot
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .graphicsLayer {
                                    translationX = if (isDragging) dragOffsetX else 0f
                                    scaleX = if (isDragging) 1.08f else 1f
                                    scaleY = if (isDragging) 1.08f else 1f
                                }
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(role = Role.Button) { selectedSlot = idx }
                                .pointerInput(idx, draft) {
                                    detectHorizontalDragGestures(
                                        onDragStart = {
                                            selectedSlot = idx
                                            draggingSlot = idx
                                            dragOffsetX = 0f
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        },
                                        onDragEnd = {
                                            draggingSlot = -1
                                            dragOffsetX = 0f
                                        },
                                        onDragCancel = {
                                            draggingSlot = -1
                                            dragOffsetX = 0f
                                        },
                                        onHorizontalDrag = { change, dragAmount ->
                                            change.consume()
                                            val slotW = (slotRowWidthPx / HOME_QUICK_ACTION_SLOT_COUNT.toFloat())
                                                .coerceAtLeast(1f)
                                            dragOffsetX += dragAmount
                                            val curIdx = draggingSlot
                                            if (curIdx in draft.indices) {
                                                val steps = (dragOffsetX / (slotW * 0.65f)).roundToInt()
                                                if (steps != 0) {
                                                    val targetIdx = (curIdx + steps)
                                                        .coerceIn(0, HOME_QUICK_ACTION_SLOT_COUNT - 1)
                                                    if (targetIdx != curIdx) {
                                                        draft = moveHomeQuickAction(draft, curIdx, targetIdx)
                                                        draggingSlot = targetIdx
                                                        selectedSlot = targetIdx
                                                        dragOffsetX = 0f
                                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    }
                                                }
                                            }
                                        }
                                    )
                                }
                                .padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(CircleShape)
                                    .background(if (isSelected) colors.activePill else colors.bgHi)
                                    .border(
                                        width = if (isSelected) 1.6.dp else 1.dp,
                                        color = if (isSelected) colors.activeInk else colors.line,
                                        shape = CircleShape
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                HomeQuickControlGlyphCanvas(
                                    glyph = spec.glyph,
                                    tint = if (isSelected) colors.activeInk else colors.ink,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                            Text(
                                text = spec.label,
                                color = if (isSelected) colors.activeInk else colors.ink,
                                fontSize = 11.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "位置 ${idx + 1}",
                                color = colors.subtle,
                                fontSize = 9.sp
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val curSpec = findHomeQuickActionSpec(draft[selectedSlot])
                    Text(
                        text = "当前编辑：位置 ${selectedSlot + 1} · ${curSpec?.label.orEmpty()}",
                        color = colors.muted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        QuickSlotStepChip(
                            text = "‹ 左移",
                            enabled = selectedSlot > 0,
                            onClick = {
                                val next = selectedSlot - 1
                                draft = moveHomeQuickAction(draft, selectedSlot, next)
                                selectedSlot = next
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        )
                        QuickSlotStepChip(
                            text = "右移 ›",
                            enabled = selectedSlot < HOME_QUICK_ACTION_SLOT_COUNT - 1,
                            onClick = {
                                val next = selectedSlot + 1
                                draft = moveHomeQuickAction(draft, selectedSlot, next)
                                selectedSlot = next
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        )
                    }
                }
            }

            Text(
                text = "选择功能替换位置 ${selectedSlot + 1}（点击已选功能将自动互换位置）",
                color = colors.muted,
                fontSize = 11.sp
            )

            // Section 2: 15-item scrollable catalog
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    maxItemsInEachRow = 3
                ) {
                    HOME_QUICK_ACTION_CATALOG.forEach { spec ->
                        val assignedIdx = draft.indexOf(spec.id)
                        val isCurrentSlot = assignedIdx == selectedSlot
                        val isAssignedElsewhere = assignedIdx >= 0 && !isCurrentSlot
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 78.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    when {
                                        isCurrentSlot -> colors.activePill
                                        isAssignedElsewhere -> colors.bgLo
                                        else -> colors.glassSolid
                                    }
                                )
                                .border(
                                    width = if (isCurrentSlot) 1.3.dp else 1.dp,
                                    color = if (isCurrentSlot) colors.activeInk else colors.line,
                                    shape = RoundedCornerShape(14.dp)
                                )
                                .clickable(role = Role.Button) {
                                    draft = replaceHomeQuickAction(draft, selectedSlot, spec.id)
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            HomeQuickControlGlyphCanvas(
                                glyph = spec.glyph,
                                tint = if (isCurrentSlot) colors.activeInk else colors.ink,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = spec.label,
                                color = if (isCurrentSlot) colors.activeInk else colors.ink,
                                fontSize = 11.sp,
                                fontWeight = if (isCurrentSlot) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val badgeText = when {
                                isCurrentSlot -> "当前位置"
                                isAssignedElsewhere -> "位置 ${assignedIdx + 1} · 互换"
                                spec.isHighRisk -> "高危需确认"
                                else -> "一键直达"
                            }
                            Text(
                                text = badgeText,
                                color = when {
                                    isCurrentSlot -> colors.activeInk
                                    spec.isHighRisk && !isAssignedElsewhere -> colors.alertText
                                    else -> colors.subtle
                                },
                                fontSize = 9.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            HorizontalDivider(thickness = 1.dp, color = colors.line)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .clip(CircleShape)
                        .background(colors.bgLo)
                        .border(1.dp, colors.line, CircleShape)
                        .clickable(role = Role.Button, onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "取消",
                        color = colors.ink,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1.3f)
                        .height(42.dp)
                        .clip(CircleShape)
                        .background(colors.ink)
                        .clickable(role = Role.Button) { onSave(normalizeHomeQuickActions(draft)) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "保存快捷布局",
                        color = colors.bgHi,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickSlotStepChip(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = MistTheme.colors
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (enabled) colors.bgHi else colors.bgLo)
            .border(1.dp, if (enabled) colors.lineStrong else colors.line, CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            text = text,
            color = if (enabled) colors.ink else colors.subtle,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium
        )
    }
}
