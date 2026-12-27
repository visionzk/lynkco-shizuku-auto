package io.github.lkyauto.lynkco.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.vector.PathParser as ComposeVectorPathParser
import androidx.core.graphics.PathParser as AndroidXPathParser
import io.github.lkyauto.lynkco.protocol.VehicleSecurityStatus
import io.github.lkyauto.lynkco.protocol.VehicleSnapshot
import io.github.lkyauto.lynkco.protocol.VehicleTireInfo
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Lynk & Co full-lineup vehicle model definitions (Gen-1 Urban Opposite, Gen-2 The Next Day,
 * SPA & SPA Evo flagships): 01 / 02 / 03 / 05 / 06 / 07 / 08 / 09 / 10 / 900.
 */
enum class LynkCarModel(
    val code: String,
    val displayName: String,
    val isSuv: Boolean
) {
    M01("01", "领克 01", true),
    M02("02", "领克 02", false),
    M03("03", "领克 03", false),
    M05("05", "领克 05", true),
    M06("06", "领克 06 EM-P", true),
    M07("07", "领克 07 EM-P", false),
    M08("08", "领克 08 EM-P", true),
    M09("09", "领克 09 EM-P", true),
    M10("10", "领克 10 EM-P", false),
    M900("900", "领克 900", true);

    val isPhev: Boolean
        get() = this in PHEV_MODELS

    fun next(): LynkCarModel {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }

    companion object {
        private val PHEV_MODELS = setOf(M01, M05, M06, M07, M08, M09, M10, M900)

        fun fromCodeOrNull(raw: String?): LynkCarModel? {
            val cleaned = raw?.trim().orEmpty()
            if (cleaned.isEmpty()) return null
            return when (cleaned.uppercase()) {
                "01", "1", "M01" -> M01
                "02", "2", "M02", "Z20" -> M02
                "03", "3", "M03" -> M03
                "05", "5", "M05" -> M05
                "06", "6", "M06" -> M06
                "07", "7", "M07" -> M07
                "08", "8", "M08" -> M08
                "09", "9", "M09" -> M09
                "10", "M10", "Z10" -> M10
                "900", "M900" -> M900
                else -> null
            }
        }
    }
}

@Immutable
data class BoundVehicleOption(
    val vin: String,
    val vinMasked: String,
    val displayName: String,
    val plateDisplay: String,
    val modelSearchText: String
)

/**
 * Merges and deduplicates bound vehicles from Layer-1 (`snapshot.vehicles`) and GRIC
 * (`snapshot.gricVehicles` / `snapshot.gricVehicleDetail`), preserving Layer-1 ordering first.
 */
fun extractBoundVehicleOptions(snapshot: VehicleSnapshot?): List<BoundVehicleOption> {
    if (snapshot == null) return emptyList()

    data class MutableOption(
        val vin: String,
        var vinMasked: String = "",
        var displayName: String = "",
        var plateDisplay: String = "",
        val searchParts: LinkedHashSet<String> = linkedSetOf()
    )

    val byKey = linkedMapOf<String, MutableOption>()
    var fallbackIdx = 0

    fun upsert(
        rawVin: String,
        rawVinMasked: String,
        rawName: String,
        rawPlate: String,
        parts: List<String>
    ) {
        val normVin = rawVin.trim().uppercase()
        val normMasked = rawVinMasked.trim()
        val key = when {
            normVin.isNotEmpty() -> normVin
            normMasked.isNotEmpty() -> "MASK:${normMasked.uppercase()}"
            rawName.isNotBlank() -> "NAME:${rawName.trim().lowercase()}"
            else -> "IDX:${fallbackIdx++}"
        }
        val entry = byKey.getOrPut(key) { MutableOption(vin = normVin.ifEmpty { key }) }
        if (entry.vinMasked.isBlank() && normMasked.isNotEmpty()) {
            entry.vinMasked = normMasked
        }
        if (entry.displayName.isBlank() && rawName.isNotBlank()) {
            entry.displayName = rawName.trim()
        }
        if (entry.plateDisplay.isBlank() && rawPlate.isNotBlank()) {
            entry.plateDisplay = rawPlate.trim()
        }
        for (p in parts) {
            val clean = p.trim()
            if (clean.isNotEmpty()) entry.searchParts.add(clean)
        }
    }

    snapshot.vehicles.forEach { v ->
        val name = v.vehicleTypeName.ifBlank { v.itemName }.ifBlank { v.saleVersionName }
        upsert(
            rawVin = v.vin,
            rawVinMasked = v.vinMasked,
            rawName = name,
            rawPlate = v.plateMasked.ifBlank { v.plateNo },
            parts = listOf(v.vehicleTypeName, v.saleVersionName, v.itemName, v.vehicleType, v.yearEditionName)
        )
    }
    snapshot.gricVehicles.forEach { v ->
        val name = v.modelName.ifBlank { v.itemName }.ifBlank { v.seriesCode }
        upsert(
            rawVin = v.vin,
            rawVinMasked = v.vinMasked,
            rawName = name,
            rawPlate = v.plateMasked.ifBlank { v.plateNo },
            parts = listOf(v.modelName, v.itemName, v.seriesCode)
        )
    }
    snapshot.gricVehicleDetail?.let { v ->
        val hasIdentity = v.vin.isNotBlank() || v.vinMasked.isNotBlank() ||
            v.modelName.isNotBlank() || v.itemName.isNotBlank()
        if (hasIdentity) {
            val name = v.modelName.ifBlank { v.itemName }.ifBlank { v.seriesCode }
            upsert(
                rawVin = v.vin,
                rawVinMasked = v.vinMasked,
                rawName = name,
                rawPlate = v.plateMasked.ifBlank { v.plateNo },
                parts = listOf(v.modelName, v.itemName, v.seriesCode)
            )
        }
    }

    return byKey.values.map { entry ->
        BoundVehicleOption(
            vin = entry.vin,
            vinMasked = entry.vinMasked,
            displayName = entry.displayName,
            plateDisplay = entry.plateDisplay,
            modelSearchText = entry.searchParts.joinToString(" ")
        )
    }
}

/**
 * Four independent vehicle doors with both UI short keys (`fl`/`fr`/`rl`/`rr`) and
 * GRIC protocol keys (`driver`/`passenger`/`driver_rear`/`passenger_rear`).
 */
enum class LynkDoorPosition(
    val shortKey: String,
    val protocolKey: String,
    val label: String,
    val isFront: Boolean,
    val isLeft: Boolean
) {
    FL("fl", "driver", "主驾门", isFront = true, isLeft = true),
    FR("fr", "passenger", "副驾门", isFront = true, isLeft = false),
    RL("rl", "driver_rear", "左后门", isFront = false, isLeft = true),
    RR("rr", "passenger_rear", "右后门", isFront = false, isLeft = false);

    /** Exact hinge swing angle from `android-2.0-ui-preview.html` (44° front, 40° rear). */
    val overheadOpenAngleDeg: Float
        get() = when (this) {
            FL -> 44f
            FR -> -44f
            RL -> 40f
            RR -> -40f
        }
}

private val REGEX_EXPLICIT_900 = Regex("""(?<!\d)900(?!\d)""", RegexOption.IGNORE_CASE)
private val REGEX_EXPLICIT_10 = Regex("""(?<!\d)10(?!\d|\s*(?:月|年|周年|kWh|度))|(?<![A-Za-z0-9])Z10(?!\d)""", RegexOption.IGNORE_CASE)
private val REGEX_EXPLICIT_09 = Regex("""(?<!\d)09(?!\d)""", RegexOption.IGNORE_CASE)
private val REGEX_EXPLICIT_08 = Regex("""(?<!\d)08(?!\d)""", RegexOption.IGNORE_CASE)
private val REGEX_EXPLICIT_07 = Regex("""(?<!\d)07(?!\d)""", RegexOption.IGNORE_CASE)
private val REGEX_EXPLICIT_06 = Regex("""(?<!\d)06(?!\d)""", RegexOption.IGNORE_CASE)
private val REGEX_EXPLICIT_05 = Regex("""(?<!\d)05(?!\d)""", RegexOption.IGNORE_CASE)
private val REGEX_EXPLICIT_03 = Regex("""(?<!\d)03(?!\d)""", RegexOption.IGNORE_CASE)
private val REGEX_EXPLICIT_02 = Regex("""(?<!\d)02(?!\d)|(?<![A-Za-z0-9])Z20(?!\d)""", RegexOption.IGNORE_CASE)
private val REGEX_EXPLICIT_01 = Regex("""(?<!\d)01(?!\d)""", RegexOption.IGNORE_CASE)

private val REGEX_SINGLE_MODEL = Regex(
    """(?<![.\d])([12356789])(?![.\d]|\s*(?:DHT|DCT|AT|挡|TD\b|T\b|L\b|座|门|款|月|年|kWh|km))""",
    RegexOption.IGNORE_CASE
)

private fun matchModelTextOrNull(text: String): LynkCarModel? {
    // Tier 1: Most-specific explicit model/series codes take strict priority over single digits
    when {
        REGEX_EXPLICIT_900.containsMatchIn(text) -> return LynkCarModel.M900
        REGEX_EXPLICIT_10.containsMatchIn(text) -> return LynkCarModel.M10
        REGEX_EXPLICIT_09.containsMatchIn(text) -> return LynkCarModel.M09
        REGEX_EXPLICIT_08.containsMatchIn(text) -> return LynkCarModel.M08
        REGEX_EXPLICIT_07.containsMatchIn(text) -> return LynkCarModel.M07
        REGEX_EXPLICIT_06.containsMatchIn(text) -> return LynkCarModel.M06
        REGEX_EXPLICIT_05.containsMatchIn(text) -> return LynkCarModel.M05
        REGEX_EXPLICIT_03.containsMatchIn(text) -> return LynkCarModel.M03
        REGEX_EXPLICIT_02.containsMatchIn(text) -> return LynkCarModel.M02
        REGEX_EXPLICIT_01.containsMatchIn(text) -> return LynkCarModel.M01
    }
    // Tier 2: Single-digit fallback only when no explicit code exists (excluding 1.5TD / 2.0T / 3DHT / 6座 / 8AT)
    return when (REGEX_SINGLE_MODEL.find(text)?.groupValues?.getOrNull(1)) {
        "9" -> LynkCarModel.M09
        "8" -> LynkCarModel.M08
        "7" -> LynkCarModel.M07
        "6" -> LynkCarModel.M06
        "5" -> LynkCarModel.M05
        "3" -> LynkCarModel.M03
        "2" -> LynkCarModel.M02
        "1" -> LynkCarModel.M01
        else -> null
    }
}

/**
 * Resolves the active [LynkCarModel] from user override code (`"01"`..`"10"`, `"900"`)
 * or raw vehicle model name from Layer-1 / GRIC vehicle profile, safely avoiding false matches
 * inside 4-digit model years (`"2025款 领克900"`), seating (`"6座"`), and powertrain specs (`"1.5TD 3DHT"`).
 */
fun detectCarModel(vehicleModelName: String, overrideCode: String = ""): LynkCarModel {
    LynkCarModel.fromCodeOrNull(overrideCode)?.let { return it }
    if (overrideCode.isNotBlank()) {
        matchModelTextOrNull(overrideCode.trim())?.let { return it }
    }

    val name = vehicleModelName.trim()
    if (name.isEmpty()) return LynkCarModel.M07

    matchModelTextOrNull(name)?.let { return it }
    return if (name.contains("SUV", ignoreCase = true)) {
        LynkCarModel.M08
    } else {
        LynkCarModel.M07
    }
}

/**
 * Convenience overload resolving [LynkCarModel] from a [VehicleSnapshot] and optional selected VIN.
 */
fun detectCarModel(snapshot: VehicleSnapshot?, selectedVin: String, overrideCode: String = ""): LynkCarModel {
    LynkCarModel.fromCodeOrNull(overrideCode)?.let { return it }
    val options = extractBoundVehicleOptions(snapshot)
    val chosen = if (selectedVin.isNotBlank()) {
        options.firstOrNull { it.vin.equals(selectedVin.trim(), ignoreCase = true) }
    } else {
        null
    } ?: options.firstOrNull()
    if (chosen != null) {
        return detectCarModel(chosen.modelSearchText, overrideCode)
    }
    return detectCarModel("", overrideCode)
}

/**
 * Convenience overload resolving [LynkCarModel] directly from a [VehicleSnapshot].
 */
fun detectCarModel(snapshot: VehicleSnapshot?, overrideCode: String = ""): LynkCarModel =
    detectCarModel(snapshot = snapshot, selectedVin = "", overrideCode = overrideCode)

/**
 * Parses an SVG `d` path string via `androidx.core.graphics.PathParser.createPathFromPathData`
 * into a Compose [Path], falling back cleanly to Compose's pure-Kotlin vector parser in JVM unit
 * test environments where Android framework static stubs return null.
 */
fun parseSvgComposePath(
    pathData: String,
    fillType: PathFillType = PathFillType.NonZero
): Path {
    val path = runCatching {
        AndroidXPathParser.createPathFromPathData(pathData)?.asComposePath()
    }.getOrNull() ?: ComposeVectorPathParser().parsePathString(pathData).toPath()
    path.fillType = fillType
    return path
}

/**
 * Strict monochrome Mist Studio tone roles for parked car vector elements
 * (zero floating blue/red lines when stationary).
 */
internal enum class CarVectorTone {
    INK,
    CAR_FILL,
    GLASS_TINT,
    BG_HI
}

@Immutable
internal data class ParsedVectorLayer(
    val path: Path,
    val fillTone: CarVectorTone? = null,
    val fillAlpha: Float = 1f,
    val strokeTone: CarVectorTone? = null,
    val strokeWidth: Float = 0f,
    val strokeAlpha: Float = 1f,
    val cap: StrokeCap = StrokeCap.Butt,
    val join: StrokeJoin = StrokeJoin.Miter
)

@Immutable
internal data class HaloOvalSpec(
    val cx: Float,
    val cy: Float,
    val rx: Float,
    val ry: Float
)

@Immutable
internal data class SideDoorPanelParsed(
    val x1: Float,
    val x2: Float,
    val yBottom: Float,
    val yWaist: Float,
    val yGlassTop: Float,
    val yGlassTopRear: Float,
    val windowStrokeWidth: Float,
    val farDoorPeekPath: Path,
    val cutoutShadowPath: Path,
    val cutoutSillLine: Pair<Offset, Offset>?,
    val cutoutAmberJambLine: Pair<Offset, Offset>,
    val swungPanelPath: Path,
    val swungWindowPath: Path,
    val swungHandleLine: Pair<Offset, Offset>,
    val swungCreaseLine: Pair<Offset, Offset>?,
    val reflectorRect: Rect
)

@Immutable
internal data class WheelSpokeLine(
    val start: Offset,
    val end: Offset
)

@Immutable
internal data class ParsedWheelGeometry(
    val radius: Float,
    val tireInnerRadius: Float,
    val rimEdgeRadius: Float,
    val hubOuterRadius: Float,
    val hubInnerRadius: Float,
    val tireBandEvenOddPath: Path,
    val twinSpokes: List<WheelSpokeLine>
)

@Immutable
internal data class ParsedSideCarVector(
    val model: LynkCarModel,
    val wxFront: Float,
    val wxRear: Float,
    val wy: Float,
    val wheel: ParsedWheelGeometry,
    val chargePos: Offset?,
    val chargeBottomLine: Pair<Offset, Offset>,
    val frontHalo: HaloOvalSpec,
    val rearHalo: HaloOvalSpec,
    val beamConePath: Path,
    val beamXStart: Float,
    val beamXEnd: Float,
    val tailRunningPath: Path,
    val frontAmberPath: Path,
    val rearAmberPath: Path,
    val mirrorPath: Path,
    val mirrorPivot: Offset,
    val mirrorAmberCenter: Offset,
    val windStreakPaths: List<Path>,
    val acAirflowPrimaryPath: Path,
    val acAirflowSecondaryPath: Path,
    val bodyLayers: List<ParsedVectorLayer>,
    val trunkLayers: List<ParsedVectorLayer>,
    val trunkPivot: Offset,
    val frontDoor: SideDoorPanelParsed,
    val rearDoor: SideDoorPanelParsed
)

@Immutable
internal data class OverheadDoorParsed(
    val position: LynkDoorPosition,
    val hinge: Offset,
    val endY: Float,
    val strokeWidth: Float,
    val innerAmberX: Float,
    val jambPath: Path,
    val hitBoxLocal: Rect
)

@Immutable
internal data class OverheadTireSlot(
    val position: LynkDoorPosition,
    val label: String,
    val tireRect: Rect,
    val isLeft: Boolean,
    val calloutY: Float,
    val lineStartX: Float,
    val lineEndX: Float,
    val textX: Float
)

@Immutable
internal data class ParsedOverheadCarVector(
    val isSuv: Boolean,
    val xl: Float,
    val xr: Float,
    val roofW: Float,
    val bodyShellPath: Path,
    val hoodLeftLinePath: Path,
    val hoodRightLinePath: Path,
    val windshieldPath: Path,
    val panoramicRoofRect: Rect,
    val rearGlassPath: Path,
    val trunkOpenOverlayPath: Path,
    val tailBarStart: Offset,
    val tailBarEnd: Offset,
    val mirrorLeftPath: Path,
    val mirrorLeftFoldPivot: Offset,
    val mirrorLeftAmberCenter: Offset,
    val mirrorRightPath: Path,
    val mirrorRightFoldPivot: Offset,
    val mirrorRightAmberCenter: Offset,
    val cornerAmberHalos: List<Offset>,
    val cornerAmberLampPaths: List<Path>,
    val doors: Map<LynkDoorPosition, OverheadDoorParsed>,
    val tireSlots: List<OverheadTireSlot>
)

/**
 * Thread-safe singleton cache holding pre-parsed Compose [Path] geometry for all 4 side silhouettes
 * (`07 EM-P`, `03 冠军版 Pro`, `08 EM-P`, `01`) and both overhead chassis silhouettes (Sedan & SUV),
 * guaranteeing zero SVG string parsing or path allocations during animation frames.
 */
internal object LynkCarVectorCache {
    const val SIDE_VIEWPORT_WIDTH = 460f
    const val SIDE_VIEWPORT_HEIGHT = 166f
    const val OVERHEAD_VIEWPORT_WIDTH = 300f
    const val OVERHEAD_VIEWPORT_HEIGHT = 296f

    private val sideCache = ConcurrentHashMap<LynkCarModel, ParsedSideCarVector>()
    private val overheadCache = ConcurrentHashMap<Int, ParsedOverheadCarVector>()
    private val wheelCache = ConcurrentHashMap<Int, ParsedWheelGeometry>()

    val groundLineStart = Offset(40f, 148f)
    val groundLineEnd = Offset(422f, 148f)
    val roadDashStart = Offset(0f, 156f)
    val roadDashEnd = Offset(460f, 156f)

    private const val AC_PRIMARY_D = "M188 60 C208 51, 232 69, 256 58 C278 49, 298 63, 318 57"
    private const val AC_SECONDARY_D = "M202 68 C224 59, 246 76, 272 65 C292 58, 308 67, 326 62"

    fun sideVector(model: LynkCarModel): ParsedSideCarVector {
        return sideCache.getOrPut(model) { buildSideVector(model) }
    }

    fun overheadVector(isSuv: Boolean): ParsedOverheadCarVector {
        val tier = if (isSuv) 1 else 0
        return overheadCache.getOrPut(tier) { buildOverheadVector(isSuv = isSuv, isFlagshipSuv = false) }
    }

    fun overheadVector(model: LynkCarModel): ParsedOverheadCarVector {
        val isFlagshipSuv = model == LynkCarModel.M09 || model == LynkCarModel.M900
        val tier = when {
            isFlagshipSuv -> 2
            model.isSuv -> 1
            else -> 0
        }
        return overheadCache.getOrPut(tier) { buildOverheadVector(isSuv = model.isSuv, isFlagshipSuv = isFlagshipSuv) }
    }

    private fun wheelGeometry(r: Float): ParsedWheelGeometry {
        val key = (r * 10f).toInt()
        return wheelCache.getOrPut(key) {
            // Exact twin-5-spoke math from wheelMarkup(cx, cy, r) in android-2.0-ui-preview.html
            val tireInner = (r * 0.69f * 10f).toInt() / 10f
            val rimEdge = (r * 0.62f * 10f).toInt() / 10f
            val hubOuter = (r * 0.24f * 10f).toInt() / 10f
            val hubInner = (hubOuter * 0.42f * 10f).toInt() / 10f
            val spokeLen = rimEdge - 1.2f

            val rimRingD = "M ${-r} 0 a $r $r 0 1 0 ${r * 2f} 0 a $r $r 0 1 0 ${-r * 2f} 0 Z " +
                "M ${-tireInner} 0 a $tireInner $tireInner 0 1 1 ${tireInner * 2f} 0 " +
                "a $tireInner $tireInner 0 1 1 ${-tireInner * 2f} 0 Z"

            val spokes = buildList(10) {
                for (deg in intArrayOf(0, 72, 144, 216, 288)) {
                    val rad1 = (deg - 9) * PI / 180.0
                    val rad2 = (deg + 9) * PI / 180.0
                    add(
                        WheelSpokeLine(
                            start = Offset((cos(rad1) * hubOuter).toFloat(), (sin(rad1) * hubOuter).toFloat()),
                            end = Offset((cos(rad1) * spokeLen).toFloat(), (sin(rad1) * spokeLen).toFloat())
                        )
                    )
                    add(
                        WheelSpokeLine(
                            start = Offset((cos(rad2) * hubOuter).toFloat(), (sin(rad2) * hubOuter).toFloat()),
                            end = Offset((cos(rad2) * spokeLen).toFloat(), (sin(rad2) * spokeLen).toFloat())
                        )
                    )
                }
            }

            ParsedWheelGeometry(
                radius = r,
                tireInnerRadius = tireInner,
                rimEdgeRadius = rimEdge,
                hubOuterRadius = hubOuter,
                hubInnerRadius = hubInner,
                tireBandEvenOddPath = parseSvgComposePath(rimRingD, PathFillType.EvenOdd),
                twinSpokes = spokes
            )
        }
    }

    private fun layer(
        d: String,
        fillTone: CarVectorTone? = null,
        fillAlpha: Float = 1f,
        strokeTone: CarVectorTone? = null,
        strokeWidth: Float = 0f,
        strokeAlpha: Float = 1f,
        cap: StrokeCap = StrokeCap.Butt,
        join: StrokeJoin = StrokeJoin.Miter
    ): ParsedVectorLayer = ParsedVectorLayer(
        path = parseSvgComposePath(d),
        fillTone = fillTone,
        fillAlpha = fillAlpha,
        strokeTone = strokeTone,
        strokeWidth = strokeWidth,
        strokeAlpha = strokeAlpha,
        cap = cap,
        join = join
    )

    private fun buildFrontDoorPanel(
        x1: Float,
        x2: Float,
        yB: Float,
        yW: Float,
        yG: Float,
        frameless: Boolean
    ): SideDoorPanelParsed {
        val w = x2 - x1
        val winStroke = if (frameless) 1.5f else 2.1f
        val hX = x2 - 22f
        return SideDoorPanelParsed(
            x1 = x1,
            x2 = x2,
            yBottom = yB,
            yWaist = yW,
            yGlassTop = yG,
            yGlassTopRear = yG,
            windowStrokeWidth = winStroke,
            farDoorPeekPath = parseSvgComposePath(
                "M${x1 + 26f} ${yG + 2f} L${x1 + 68f} ${yG - 11f} L${x2 - 4f} ${yG - 8f} L${x2 - 2f} ${yG + 2f}"
            ),
            cutoutShadowPath = parseSvgComposePath(
                "M$x1 $yW C${x1 + 24f} ${yG + 14f}, ${x1 + 52f} ${yG + 2f}, $x2 $yG L$x2 $yB L${x1 + 2f} $yB Z"
            ),
            cutoutSillLine = Offset(x1 + 6f, yB - 2f) to Offset(x2 - 4f, yB - 2f),
            cutoutAmberJambLine = Offset(x2, yW + 4f) to Offset(x2, yB - 4f),
            swungPanelPath = parseSvgComposePath(
                "M$x1 $yW L$x2 $yW L${x2 - 2f} ${yB + 2f} L${x1 + 2f} ${yB + 1f} Z"
            ),
            swungWindowPath = parseSvgComposePath(
                "M${x1 + 10f} $yW C${x1 + w * 0.34f} ${yG + 15f}, ${x1 + w * 0.56f} ${yG + 1f}, $x2 $yG L$x2 $yW"
            ),
            swungHandleLine = Offset(hX, yW + 13f) to Offset(hX + 14f, yW + 13f),
            swungCreaseLine = Offset(x1 + 8f, yB - 13f) to Offset(x2 - 10f, yB - 15f),
            reflectorRect = Rect(left = x2 - 4f, top = yW + 24f, right = x2 - 1f, bottom = yW + 34f)
        )
    }

    private fun buildRearDoorPanel(
        x1: Float,
        x2: Float,
        yB: Float,
        yW: Float,
        yG: Float,
        yG2: Float,
        frameless: Boolean
    ): SideDoorPanelParsed {
        val winStroke = if (frameless) 1.5f else 2.1f
        val hX = x2 - 19f
        return SideDoorPanelParsed(
            x1 = x1,
            x2 = x2,
            yBottom = yB,
            yWaist = yW,
            yGlassTop = yG,
            yGlassTopRear = yG2,
            windowStrokeWidth = winStroke,
            farDoorPeekPath = parseSvgComposePath(
                "M${x1 + 4f} ${yG + 2f} L${x1 + 10f} ${yG - 9f} L${x2 - 8f} ${yG2 - 8f} L${x2 - 2f} ${yG2 + 2f}"
            ),
            cutoutShadowPath = parseSvgComposePath(
                "M$x1 $yG L$x2 $yG2 L$x2 ${yW + 16f} L${x2 - 6f} $yB L${x1 + 2f} $yB Z"
            ),
            cutoutSillLine = null,
            cutoutAmberJambLine = Offset(x2 - 4f, yW + 6f) to Offset(x2 - 8f, yB - 4f),
            swungPanelPath = parseSvgComposePath(
                "M$x1 ${yW + 1f} L$x2 $yW L${x2 - 6f} ${yB + 1f} L${x1 + 2f} ${yB + 1f} Z"
            ),
            swungWindowPath = parseSvgComposePath(
                "M$x1 $yG L$x2 $yG2 L${x2 - 2f} $yW L$x1 ${yW + 1f} Z"
            ),
            swungHandleLine = Offset(hX, yW + 13f) to Offset(hX + 13f, yW + 13f),
            swungCreaseLine = null,
            reflectorRect = Rect(left = x2 - 8f, top = yW + 24f, right = x2 - 5f, bottom = yW + 33f)
        )
    }

    private fun buildMirror(mx: Float, my: Float): Triple<Path, Offset, Offset> {
        val d = "M$mx $my L${mx + 12f} ${my - 6f} L${mx + 19f} ${my - 2f} L${mx + 16f} ${my + 3f} Z"
        // CSS transform-origin: 25% 75% of fill-box [mx..mx+19, my-6..my+3]
        val pivot = Offset(mx + 19f * 0.25f, (my - 6f) + 9f * 0.75f)
        val amberDot = Offset(mx + 9f, my - 2f)
        return Triple(parseSvgComposePath(d), pivot, amberDot)
    }

    private fun buildSideVector(model: LynkCarModel): ParsedSideCarVector {
        val ac1 = parseSvgComposePath(AC_PRIMARY_D)
        val ac2 = parseSvgComposePath(AC_SECONDARY_D)

        return when (model) {
            LynkCarModel.M07 -> {
                // Lynk & Co 07 EM-P (Second-Gen The Next Day Fastback Sedan) - Verbatim from preview HTML
                val (mirrorPath, mirrorPivot, mirrorAmber) = buildMirror(164f, 71f)
                ParsedSideCarVector(
                    model = model,
                    wxFront = 108f,
                    wxRear = 348f,
                    wy = 119f,
                    wheel = wheelGeometry(29f),
                    chargePos = Offset(376f, 86f),
                    chargeBottomLine = Offset(108f, 152f) to Offset(348f, 152f),
                    frontHalo = HaloOvalSpec(44f, 88f, 38f, 18f),
                    rearHalo = HaloOvalSpec(426f, 75f, 28f, 16f),
                    beamConePath = parseSvgComposePath("M26 95 L-28 74 L-28 136 L26 105 Z"),
                    beamXStart = 26f,
                    beamXEnd = -28f,
                    tailRunningPath = parseSvgComposePath("M392 73.5 L433 73.5"),
                    frontAmberPath = parseSvgComposePath("M35 88 C52 81, 74 75, 96 73"),
                    rearAmberPath = parseSvgComposePath("M412 73.5 L432 73.5"),
                    mirrorPath = mirrorPath,
                    mirrorPivot = mirrorPivot,
                    mirrorAmberCenter = mirrorAmber,
                    windStreakPaths = listOf(
                        parseSvgComposePath("M62 48 L124 48"),
                        parseSvgComposePath("M180 28 L260 28"),
                        parseSvgComposePath("M292 80 L356 80")
                    ),
                    acAirflowPrimaryPath = ac1,
                    acAirflowSecondaryPath = ac2,
                    bodyLayers = listOf(
                        layer(
                            d = "M34 122 C24 114, 24 100, 30 90 C38 80, 62 74, 144 70 C168 46, 195 31, 232 28 C280 26, 330 35, 376 56 C394 62, 412 65, 428 65 C436 77, 437 96, 428 114 L384 123 L137 123 L34 122 Z",
                            fillTone = CarVectorTone.CAR_FILL
                        ),
                        layer(
                            d = "M34 122 C24 114, 24 100, 30 90 C38 80, 62 74, 144 70 C168 46, 195 31, 232 28 C280 26, 330 35, 376 56 C394 62, 412 65, 426 65",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 3.0f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M428 66 C436 77, 437 96, 428 114 C424 119, 412 121, 384 123",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 2.8f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M142 123 L313 123", strokeTone = CarVectorTone.INK, strokeWidth = 2.9f, cap = StrokeCap.Round),
                        layer("M34 122 L73 122", strokeTone = CarVectorTone.INK, strokeWidth = 2.8f, cap = StrokeCap.Round),
                        layer(
                            d = "M153 70 C175 49, 202 35, 235 33 C276 31, 322 39, 360 57 C344 65, 314 70, 272 71 L153 70 Z",
                            fillTone = CarVectorTone.GLASS_TINT,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.9f,
                            join = StrokeJoin.Round
                        ),
                        layer("M254 33 L248 70", strokeTone = CarVectorTone.INK, strokeWidth = 3.2f, cap = StrokeCap.Round),
                        layer("M322 43 L318 66", strokeTone = CarVectorTone.INK, strokeWidth = 1.4f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer("M146 79 C212 79, 286 78, 380 71", strokeTone = CarVectorTone.INK, strokeWidth = 1.25f, strokeAlpha = 0.45f, cap = StrokeCap.Round),
                        layer("M148 109 C206 115, 266 113, 308 104", strokeTone = CarVectorTone.INK, strokeWidth = 2.3f, cap = StrokeCap.Round),
                        layer("M220 84 L236 84 M302 82 L318 82", strokeTone = CarVectorTone.INK, strokeWidth = 1.9f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer("M248 71 C246 89, 247 107, 251 121", strokeTone = CarVectorTone.INK, strokeWidth = 0.95f, strokeAlpha = 0.24f),
                        layer("M149 72 C144 88, 145 104, 148 120", strokeTone = CarVectorTone.INK, strokeWidth = 0.95f, strokeAlpha = 0.22f),
                        layer("M34 89 C52 81, 74 75, 100 72", strokeTone = CarVectorTone.INK, strokeWidth = 1.7f, strokeAlpha = 0.82f, cap = StrokeCap.Round),
                        layer("M40 90 L78 78", strokeTone = CarVectorTone.INK, strokeWidth = 1.1f, strokeAlpha = 0.42f, cap = StrokeCap.Round),
                        layer("M28 97 L66 98", strokeTone = CarVectorTone.INK, strokeWidth = 2.2f, cap = StrokeCap.Round),
                        layer("M28 112 L62 114", strokeTone = CarVectorTone.INK, strokeWidth = 1.2f, strokeAlpha = 0.46f, cap = StrokeCap.Round),
                        layer(
                            d = "M389 72 L432 72 L431 77 L389 76 Z",
                            fillTone = CarVectorTone.INK,
                            fillAlpha = 0.16f,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.3f,
                            strokeAlpha = 0.16f,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M398 73 L398 76 M407 73 L407 76 M416 73 L416 76 M424 73 L424 76",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.2f,
                            strokeAlpha = 0.58f
                        ),
                        layer("M72 121 A36 36 0 0 1 144 121", strokeTone = CarVectorTone.INK, strokeWidth = 2.4f, cap = StrokeCap.Round),
                        layer("M312 121 A36 36 0 0 1 384 121", strokeTone = CarVectorTone.INK, strokeWidth = 2.4f, cap = StrokeCap.Round)
                    ),
                    trunkLayers = listOf(
                        layer("M374 56 C394 62, 412 65, 429 65", strokeTone = CarVectorTone.INK, strokeWidth = 3.0f, cap = StrokeCap.Round)
                    ),
                    trunkPivot = Offset(374f, 65f),
                    frontDoor = buildFrontDoorPanel(x1 = 150f, x2 = 249f, yB = 121f, yW = 70f, yG = 34f, frameless = true),
                    rearDoor = buildRearDoorPanel(x1 = 249f, x2 = 320f, yB = 121f, yW = 68f, yG = 34f, yG2 = 43f, frameless = true)
                )
            }

            LynkCarModel.M03 -> {
                // Lynk & Co 03 Champion Pro (First-Gen Sporty Notchback Sedan) - Verbatim from preview HTML
                val (mirrorPath, mirrorPivot, mirrorAmber) = buildMirror(168f, 72f)
                ParsedSideCarVector(
                    model = model,
                    wxFront = 112f,
                    wxRear = 344f,
                    wy = 120f,
                    wheel = wheelGeometry(28f),
                    chargePos = null,
                    chargeBottomLine = Offset(112f, 152f) to Offset(344f, 152f),
                    frontHalo = HaloOvalSpec(70f, 74f, 34f, 17f),
                    rearHalo = HaloOvalSpec(414f, 78f, 28f, 16f),
                    beamConePath = parseSvgComposePath("M32 96 L-24 76 L-24 136 L32 107 Z"),
                    beamXStart = 32f,
                    beamXEnd = -24f,
                    tailRunningPath = parseSvgComposePath("M384 78 L421 78"),
                    frontAmberPath = parseSvgComposePath("M58 79 C70 71, 86 67, 102 68"),
                    rearAmberPath = parseSvgComposePath("M404 78 L421 78"),
                    mirrorPath = mirrorPath,
                    mirrorPivot = mirrorPivot,
                    mirrorAmberCenter = mirrorAmber,
                    windStreakPaths = listOf(
                        parseSvgComposePath("M62 50 L124 50"),
                        parseSvgComposePath("M180 30 L260 30"),
                        parseSvgComposePath("M292 82 L356 82")
                    ),
                    acAirflowPrimaryPath = ac1,
                    acAirflowSecondaryPath = ac2,
                    bodyLayers = listOf(
                        layer(
                            d = "M33 122 L31 114 L36 96 C41 85, 52 80, 62 76 C73 67, 88 65, 106 67 C124 68, 138 71, 148 72 C170 48, 194 32, 226 29 C264 27, 298 31, 326 42 L354 66 L414 66 C423 78, 426 96, 419 114 L378 122 L144 122 L33 122 Z",
                            fillTone = CarVectorTone.CAR_FILL
                        ),
                        layer(
                            d = "M33 122 L31 115 L36 96 C41 86, 50 81, 60 76 C71 67, 85 64, 102 67 C118 69, 134 72, 148 72 C170 48, 194 32, 226 29 C264 27, 298 31, 326 42 L354 66 L412 66",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 3.0f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M27 122 L78 122", strokeTone = CarVectorTone.INK, strokeWidth = 3.4f, cap = StrokeCap.Round),
                        layer("M145 122 L310 122", strokeTone = CarVectorTone.INK, strokeWidth = 2.9f, cap = StrokeCap.Round),
                        layer(
                            d = "M414 67 C423 79, 426 96, 419 114 L378 122",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 2.9f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M158 71 C178 51, 200 37, 229 35 C262 33, 291 37, 316 46 L340 69 L158 71 Z",
                            fillTone = CarVectorTone.GLASS_TINT,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.9f,
                            join = StrokeJoin.Round
                        ),
                        layer("M248 35 L245 70", strokeTone = CarVectorTone.INK, strokeWidth = 3.2f, cap = StrokeCap.Round),
                        layer("M306 43 L311 68", strokeTone = CarVectorTone.INK, strokeWidth = 1.5f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer("M62 79 C72 72, 86 69, 102 70", strokeTone = CarVectorTone.INK, strokeWidth = 1.5f, strokeAlpha = 0.70f, cap = StrokeCap.Round),
                        layer("M36 96 L70 97", strokeTone = CarVectorTone.INK, strokeWidth = 2.6f, cap = StrokeCap.Round),
                        layer("M148 80 L368 75", strokeTone = CarVectorTone.INK, strokeWidth = 1.35f, strokeAlpha = 0.48f, cap = StrokeCap.Round),
                        layer("M156 108 C206 113, 260 111, 305 103", strokeTone = CarVectorTone.INK, strokeWidth = 2.3f, cap = StrokeCap.Round),
                        layer("M222 85 L238 85 M298 83 L314 83", strokeTone = CarVectorTone.INK, strokeWidth = 1.9f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer(
                            d = "M382 75 L421 75 L419 83 L382 82 Z",
                            fillTone = CarVectorTone.INK,
                            fillAlpha = 0.18f,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.3f,
                            strokeAlpha = 0.18f,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M391 76 L390 82 M401 76 L400 82 M411 76 L410 82",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.6f,
                            strokeAlpha = 0.62f
                        ),
                        layer("M77 121 A35 35 0 0 1 147 121", strokeTone = CarVectorTone.INK, strokeWidth = 2.4f, cap = StrokeCap.Round),
                        layer("M309 121 A35 35 0 0 1 379 121", strokeTone = CarVectorTone.INK, strokeWidth = 2.4f, cap = StrokeCap.Round)
                    ),
                    trunkLayers = listOf(
                        layer("M354 66 L412 66", strokeTone = CarVectorTone.INK, strokeWidth = 3.0f, cap = StrokeCap.Round),
                        layer("M406 66 L422 59 L426 60 L414 67 Z", fillTone = CarVectorTone.INK)
                    ),
                    trunkPivot = Offset(354f, 67f),
                    frontDoor = buildFrontDoorPanel(x1 = 154f, x2 = 246f, yB = 120f, yW = 72f, yG = 36f, frameless = false),
                    rearDoor = buildRearDoorPanel(x1 = 246f, x2 = 311f, yB = 120f, yW = 69f, yG = 36f, yG2 = 46f, frameless = false)
                )
            }

            LynkCarModel.M08 -> {
                // Lynk & Co 08 EM-P (Second-Gen Sleek Coupe-SUV) - Verbatim from preview HTML
                val (mirrorPath, mirrorPivot, mirrorAmber) = buildMirror(168f, 60f)
                ParsedSideCarVector(
                    model = model,
                    wxFront = 112f,
                    wxRear = 350f,
                    wy = 117f,
                    wheel = wheelGeometry(31f),
                    chargePos = Offset(374f, 80f),
                    chargeBottomLine = Offset(112f, 152f) to Offset(350f, 152f),
                    frontHalo = HaloOvalSpec(56f, 68f, 42f, 18f),
                    rearHalo = HaloOvalSpec(414f, 70f, 28f, 16f),
                    beamConePath = parseSvgComposePath("M32 84 L-26 64 L-26 128 L32 96 Z"),
                    beamXStart = 32f,
                    beamXEnd = -26f,
                    tailRunningPath = parseSvgComposePath("M379 68 L422 68"),
                    frontAmberPath = parseSvgComposePath("M46 70 C66 62, 92 56, 118 55"),
                    rearAmberPath = parseSvgComposePath("M402 68 L422 68"),
                    mirrorPath = mirrorPath,
                    mirrorPivot = mirrorPivot,
                    mirrorAmberCenter = mirrorAmber,
                    windStreakPaths = listOf(
                        parseSvgComposePath("M62 42 L124 42"),
                        parseSvgComposePath("M180 20 L260 20"),
                        parseSvgComposePath("M292 74 L356 74")
                    ),
                    acAirflowPrimaryPath = ac1,
                    acAirflowSecondaryPath = ac2,
                    bodyLayers = listOf(
                        layer(
                            d = "M40 112 C31 102, 31 85, 38 73 C46 63, 74 56, 152 54 C178 32, 206 18, 244 17 C292 16, 336 22, 376 32 C392 46, 408 57, 420 65 C429 77, 430 94, 421 108 L388 117 L149 117 L40 112 Z",
                            fillTone = CarVectorTone.CAR_FILL
                        ),
                        layer(
                            d = "M40 112 C31 102, 31 85, 38 73 C46 63, 74 56, 152 54 C178 32, 206 18, 244 17 C292 16, 336 22, 376 32",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 3.0f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M372 31 L397 34 L388 37 L377 35 Z", fillTone = CarVectorTone.INK),
                        layer(
                            d = "M380 35 C392 47, 406 57, 420 65 C429 77, 430 94, 421 108 C417 113, 404 115, 388 117",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 2.9f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M150 117 L312 117", strokeTone = CarVectorTone.INK, strokeWidth = 4.0f, cap = StrokeCap.Round),
                        layer("M40 112 L74 115", strokeTone = CarVectorTone.INK, strokeWidth = 3.4f, cap = StrokeCap.Round),
                        layer(
                            d = "M161 54 C184 37, 210 25, 246 24 C290 23, 332 28, 366 36 C377 45, 388 53, 396 60 L161 54 Z",
                            fillTone = CarVectorTone.GLASS_TINT,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.9f,
                            join = StrokeJoin.Round
                        ),
                        layer("M254 25 L251 56", strokeTone = CarVectorTone.INK, strokeWidth = 3.2f, cap = StrokeCap.Round),
                        layer("M326 29 L330 57", strokeTone = CarVectorTone.INK, strokeWidth = 2.0f, strokeAlpha = 0.82f, cap = StrokeCap.Round),
                        layer("M165 56 L165 84", strokeTone = CarVectorTone.INK, strokeWidth = 2.6f, cap = StrokeCap.Round),
                        layer("M168 97 C222 103, 270 100, 308 92", strokeTone = CarVectorTone.INK, strokeWidth = 2.3f, cap = StrokeCap.Round),
                        layer("M220 69 L236 69 M302 68 L318 68", strokeTone = CarVectorTone.INK, strokeWidth = 1.9f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer("M44 70 C64 62, 92 56, 122 54", strokeTone = CarVectorTone.INK, strokeWidth = 1.6f, strokeAlpha = 0.82f, cap = StrokeCap.Round),
                        layer("M35 84 L74 84", strokeTone = CarVectorTone.INK, strokeWidth = 2.4f, cap = StrokeCap.Round),
                        layer(
                            d = "M378 66 L421 66 L420 71 L378 70 Z",
                            fillTone = CarVectorTone.INK,
                            fillAlpha = 0.16f,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.3f,
                            strokeAlpha = 0.16f,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M388 67 L388 70 M398 67 L398 70 M408 67 L408 70",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.3f,
                            strokeAlpha = 0.58f
                        ),
                        layer("M74 117 A38 38 0 0 1 150 117", strokeTone = CarVectorTone.INK, strokeWidth = 2.8f, cap = StrokeCap.Round),
                        layer("M312 117 A38 38 0 0 1 388 117", strokeTone = CarVectorTone.INK, strokeWidth = 2.8f, cap = StrokeCap.Round)
                    ),
                    trunkLayers = listOf(
                        layer(
                            d = "M380 35 C392 47, 406 57, 420 65",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 2.8f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )
                    ),
                    trunkPivot = Offset(380f, 65f),
                    frontDoor = buildFrontDoorPanel(x1 = 158f, x2 = 252f, yB = 115f, yW = 57f, yG = 26f, frameless = true),
                    rearDoor = buildRearDoorPanel(x1 = 252f, x2 = 329f, yB = 115f, yW = 58f, yG = 26f, yG2 = 31f, frameless = true)
                )
            }

            LynkCarModel.M01 -> {
                // Lynk & Co 01 (First-Gen Classic European Compact SUV) - Verbatim from preview HTML
                val (mirrorPath, mirrorPivot, mirrorAmber) = buildMirror(174f, 62f)
                ParsedSideCarVector(
                    model = model,
                    wxFront = 118f,
                    wxRear = 342f,
                    wy = 118f,
                    wheel = wheelGeometry(30f),
                    chargePos = Offset(372f, 84f),
                    chargeBottomLine = Offset(118f, 152f) to Offset(342f, 152f),
                    frontHalo = HaloOvalSpec(82f, 65f, 34f, 17f),
                    rearHalo = HaloOvalSpec(400f, 72f, 28f, 16f),
                    beamConePath = parseSvgComposePath("M48 86 L-14 66 L-14 130 L48 98 Z"),
                    beamXStart = 48f,
                    beamXEnd = -14f,
                    tailRunningPath = parseSvgComposePath("M372 72 L408 72"),
                    frontAmberPath = parseSvgComposePath("M72 71 C86 63, 102 59, 118 60"),
                    rearAmberPath = parseSvgComposePath("M392 72 L408 72"),
                    mirrorPath = mirrorPath,
                    mirrorPivot = mirrorPivot,
                    mirrorAmberCenter = mirrorAmber,
                    windStreakPaths = listOf(
                        parseSvgComposePath("M62 44 L124 44"),
                        parseSvgComposePath("M180 22 L260 22"),
                        parseSvgComposePath("M292 76 L356 76")
                    ),
                    acAirflowPrimaryPath = ac1,
                    acAirflowSecondaryPath = ac2,
                    bodyLayers = listOf(
                        layer(
                            d = "M54 113 C46 104, 46 88, 52 77 C58 70, 66 67, 74 65 C84 57, 100 54, 118 57 C134 59, 148 61, 158 61 C180 40, 202 26, 234 24 C282 22, 330 25, 366 32 L384 35 C392 47, 400 58, 408 66 C415 78, 416 96, 408 110 L380 118 L156 118 L54 113 Z",
                            fillTone = CarVectorTone.CAR_FILL
                        ),
                        layer(
                            d = "M54 113 C46 104, 46 88, 52 77 C58 70, 66 67, 74 65 C84 57, 100 54, 118 57 C134 59, 148 61, 158 61 C180 40, 202 26, 234 24 C282 22, 330 25, 366 32 L388 35",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 3.0f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M372 34 C384 48, 397 59, 408 67 C415 79, 416 96, 408 110 C404 114, 392 116, 380 118",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 2.9f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M156 118 L304 118", strokeTone = CarVectorTone.INK, strokeWidth = 3.8f, cap = StrokeCap.Round),
                        layer("M54 113 L80 116", strokeTone = CarVectorTone.INK, strokeWidth = 3.2f, cap = StrokeCap.Round),
                        layer(
                            d = "M167 60 C187 43, 208 31, 238 29 C280 28, 322 30, 356 37 C366 46, 376 54, 385 62 L167 60 Z",
                            fillTone = CarVectorTone.GLASS_TINT,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.9f,
                            join = StrokeJoin.Round
                        ),
                        layer("M254 29 L252 60", strokeTone = CarVectorTone.INK, strokeWidth = 3.2f, cap = StrokeCap.Round),
                        layer("M326 32 L318 61", strokeTone = CarVectorTone.INK, strokeWidth = 2.2f, strokeAlpha = 0.82f, cap = StrokeCap.Round),
                        layer("M74 71 C86 64, 102 61, 118 62", strokeTone = CarVectorTone.INK, strokeWidth = 1.4f, strokeAlpha = 0.68f, cap = StrokeCap.Round),
                        layer("M50 86 L86 86", strokeTone = CarVectorTone.INK, strokeWidth = 2.5f, cap = StrokeCap.Round),
                        layer("M170 98 C218 103, 266 101, 298 94", strokeTone = CarVectorTone.INK, strokeWidth = 2.2f, cap = StrokeCap.Round),
                        layer("M222 73 L238 73 M294 72 L310 72", strokeTone = CarVectorTone.INK, strokeWidth = 1.9f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer(
                            d = "M370 69 L408 69 L407 76 L370 75 Z",
                            fillTone = CarVectorTone.INK,
                            fillAlpha = 0.18f,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.3f,
                            strokeAlpha = 0.18f,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M379 70 L379 75 M389 70 L389 75 M399 70 L399 75",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.5f,
                            strokeAlpha = 0.60f
                        ),
                        layer("M81 118 A37 37 0 0 1 155 118", strokeTone = CarVectorTone.INK, strokeWidth = 2.7f, cap = StrokeCap.Round),
                        layer("M305 118 A37 37 0 0 1 379 118", strokeTone = CarVectorTone.INK, strokeWidth = 2.7f, cap = StrokeCap.Round)
                    ),
                    trunkLayers = listOf(
                        layer("M366 32 L388 35 C395 47, 402 57, 408 66", strokeTone = CarVectorTone.INK, strokeWidth = 2.8f, cap = StrokeCap.Round)
                    ),
                    trunkPivot = Offset(366f, 66f),
                    frontDoor = buildFrontDoorPanel(x1 = 164f, x2 = 252f, yB = 116f, yW = 61f, yG = 30f, frameless = false),
                    rearDoor = buildRearDoorPanel(x1 = 252f, x2 = 321f, yB = 116f, yW = 61f, yG = 30f, yG2 = 35f, frameless = false)
                )
            }

            LynkCarModel.M02 -> {
                // Lynk & Co 02 (Gen-1 Compact Crossover Hatchback)
                val (mirrorPath, mirrorPivot, mirrorAmber) = buildMirror(168f, 70f)
                ParsedSideCarVector(
                    model = model,
                    wxFront = 114f,
                    wxRear = 342f,
                    wy = 120f,
                    wheel = wheelGeometry(28f),
                    chargePos = null,
                    chargeBottomLine = Offset(114f, 152f) to Offset(342f, 152f),
                    frontHalo = HaloOvalSpec(72f, 72f, 34f, 16f),
                    rearHalo = HaloOvalSpec(402f, 74f, 26f, 15f),
                    beamConePath = parseSvgComposePath("M36 94 L-20 74 L-20 134 L36 105 Z"),
                    beamXStart = 36f,
                    beamXEnd = -20f,
                    tailRunningPath = parseSvgComposePath("M376 74 L412 74"),
                    frontAmberPath = parseSvgComposePath("M60 77 C72 70, 88 67, 106 68"),
                    rearAmberPath = parseSvgComposePath("M394 74 L412 74"),
                    mirrorPath = mirrorPath,
                    mirrorPivot = mirrorPivot,
                    mirrorAmberCenter = mirrorAmber,
                    windStreakPaths = listOf(
                        parseSvgComposePath("M64 48 L122 48"),
                        parseSvgComposePath("M180 28 L254 28"),
                        parseSvgComposePath("M290 80 L348 80")
                    ),
                    acAirflowPrimaryPath = ac1,
                    acAirflowSecondaryPath = ac2,
                    bodyLayers = listOf(
                        layer(
                            d = "M42 120 C35 112, 35 96, 42 84 C48 75, 58 71, 68 68 C80 65, 100 64, 122 65 C136 65, 146 66, 154 67 C176 45, 200 31, 232 28 C272 26, 314 29, 348 37 L370 40 C382 52, 396 63, 410 72 C416 84, 416 101, 408 113 L377 120 L149 120 L42 120 Z",
                            fillTone = CarVectorTone.CAR_FILL
                        ),
                        layer(
                            d = "M42 120 C35 112, 35 96, 42 84 C48 75, 58 71, 68 68 C80 65, 100 64, 122 65 C136 65, 146 66, 154 67 C176 45, 200 31, 232 28 C272 26, 314 29, 348 37 L374 40",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 3.0f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M344 36 L379 34 L374 40 Z", fillTone = CarVectorTone.INK),
                        layer(
                            d = "M370 40 C383 52, 397 63, 410 72 C416 84, 416 101, 408 113 C403 117, 392 119, 377 120",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 2.9f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M149 120 L307 120", strokeTone = CarVectorTone.INK, strokeWidth = 3.6f, cap = StrokeCap.Round),
                        layer("M42 120 L79 120", strokeTone = CarVectorTone.INK, strokeWidth = 3.2f, cap = StrokeCap.Round),
                        layer(
                            d = "M162 67 C182 48, 204 36, 234 34 C272 32, 310 35, 342 42 C354 51, 366 59, 376 66 L162 67 Z",
                            fillTone = CarVectorTone.GLASS_TINT,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.9f,
                            join = StrokeJoin.Round
                        ),
                        layer("M248 34 L246 66", strokeTone = CarVectorTone.INK, strokeWidth = 3.1f, cap = StrokeCap.Round),
                        layer("M312 38 L314 65", strokeTone = CarVectorTone.INK, strokeWidth = 1.9f, strokeAlpha = 0.78f, cap = StrokeCap.Round),
                        layer("M62 77 C74 71, 90 69, 106 70", strokeTone = CarVectorTone.INK, strokeWidth = 1.5f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer("M42 93 L78 93", strokeTone = CarVectorTone.INK, strokeWidth = 2.4f, cap = StrokeCap.Round),
                        layer("M158 80 C216 79, 286 76, 366 71", strokeTone = CarVectorTone.INK, strokeWidth = 1.3f, strokeAlpha = 0.44f, cap = StrokeCap.Round),
                        layer("M162 106 C210 111, 260 109, 300 101", strokeTone = CarVectorTone.INK, strokeWidth = 2.2f, cap = StrokeCap.Round),
                        layer("M220 82 L236 82 M292 80 L308 80", strokeTone = CarVectorTone.INK, strokeWidth = 1.9f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer(
                            d = "M375 72 L410 72 L409 79 L375 78 Z",
                            fillTone = CarVectorTone.INK,
                            fillAlpha = 0.18f,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.3f,
                            strokeAlpha = 0.18f,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M384 73 L384 78 M394 73 L394 78 M403 73 L403 78",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.5f,
                            strokeAlpha = 0.62f
                        ),
                        layer("M79 120 A35 35 0 0 1 149 120", strokeTone = CarVectorTone.INK, strokeWidth = 2.6f, cap = StrokeCap.Round),
                        layer("M307 120 A35 35 0 0 1 377 120", strokeTone = CarVectorTone.INK, strokeWidth = 2.6f, cap = StrokeCap.Round)
                    ),
                    trunkLayers = listOf(
                        layer("M348 37 L374 40 C385 52, 398 63, 410 72", strokeTone = CarVectorTone.INK, strokeWidth = 2.8f, cap = StrokeCap.Round)
                    ),
                    trunkPivot = Offset(348f, 68f),
                    frontDoor = buildFrontDoorPanel(x1 = 158f, x2 = 247f, yB = 118f, yW = 67f, yG = 35f, frameless = false),
                    rearDoor = buildRearDoorPanel(x1 = 247f, x2 = 316f, yB = 118f, yW = 66f, yG = 35f, yG2 = 41f, frameless = false)
                )
            }

            LynkCarModel.M05 -> {
                // Lynk & Co 05 (Gen-1 Fastback Coupe-SUV with signature C-pillar louvers)
                val (mirrorPath, mirrorPivot, mirrorAmber) = buildMirror(168f, 61f)
                ParsedSideCarVector(
                    model = model,
                    wxFront = 110f,
                    wxRear = 348f,
                    wy = 118f,
                    wheel = wheelGeometry(30f),
                    chargePos = Offset(374f, 80f),
                    chargeBottomLine = Offset(110f, 152f) to Offset(348f, 152f),
                    frontHalo = HaloOvalSpec(72f, 66f, 36f, 17f),
                    rearHalo = HaloOvalSpec(412f, 71f, 28f, 16f),
                    beamConePath = parseSvgComposePath("M36 88 L-22 68 L-22 130 L36 100 Z"),
                    beamXStart = 36f,
                    beamXEnd = -22f,
                    tailRunningPath = parseSvgComposePath("M382 70 L422 70"),
                    frontAmberPath = parseSvgComposePath("M60 72 C74 64, 92 60, 110 61"),
                    rearAmberPath = parseSvgComposePath("M402 70 L422 70"),
                    mirrorPath = mirrorPath,
                    mirrorPivot = mirrorPivot,
                    mirrorAmberCenter = mirrorAmber,
                    windStreakPaths = listOf(
                        parseSvgComposePath("M62 42 L124 42"),
                        parseSvgComposePath("M180 20 L256 20"),
                        parseSvgComposePath("M292 75 L356 75")
                    ),
                    acAirflowPrimaryPath = ac1,
                    acAirflowSecondaryPath = ac2,
                    bodyLayers = listOf(
                        layer(
                            d = "M42 114 C34 105, 34 87, 42 75 C49 66, 60 62, 72 60 C86 56, 106 54, 126 55 C138 55, 148 56, 156 57 C178 36, 204 21, 240 18 C286 16, 326 27, 362 44 L402 59 C414 62, 422 70, 426 80 C429 91, 426 104, 418 112 L385 118 L147 118 L42 114 Z",
                            fillTone = CarVectorTone.CAR_FILL
                        ),
                        layer(
                            d = "M42 114 C34 105, 34 87, 42 75 C49 66, 60 62, 72 60 C86 56, 106 54, 126 55 C138 55, 148 56, 156 57 C178 36, 204 21, 240 18 C286 16, 326 27, 362 44 L404 59",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 3.0f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        // Sleek integrated coupe ducktail lip
                        layer("M398 56 L417 59 L415 62 L402 60 Z", fillTone = CarVectorTone.INK),
                        layer(
                            d = "M415 62 C425 71, 429 90, 421 108 C416 113, 402 116, 385 118",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 2.9f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M147 118 L311 118", strokeTone = CarVectorTone.INK, strokeWidth = 3.9f, cap = StrokeCap.Round),
                        layer("M42 114 L73 116", strokeTone = CarVectorTone.INK, strokeWidth = 3.3f, cap = StrokeCap.Round),
                        layer(
                            d = "M164 57 C185 39, 209 27, 243 25 C282 23, 317 31, 348 45 C360 51, 372 56, 384 60 L164 57 Z",
                            fillTone = CarVectorTone.GLASS_TINT,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.9f,
                            join = StrokeJoin.Round
                        ),
                        layer("M252 25 L249 58", strokeTone = CarVectorTone.INK, strokeWidth = 3.2f, cap = StrokeCap.Round),
                        layer("M324 36 L328 59", strokeTone = CarVectorTone.INK, strokeWidth = 2.0f, strokeAlpha = 0.80f, cap = StrokeCap.Round),
                        // Iconic 05 C-pillar horizontal louver slashes
                        layer("M346 49 L364 51 M352 53 L370 55 M358 57 L375 58", strokeTone = CarVectorTone.INK, strokeWidth = 1.5f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer("M62 72 C76 65, 92 62, 110 63", strokeTone = CarVectorTone.INK, strokeWidth = 1.5f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer("M38 87 L74 87", strokeTone = CarVectorTone.INK, strokeWidth = 2.5f, cap = StrokeCap.Round),
                        layer("M164 98 C218 103, 268 100, 306 93", strokeTone = CarVectorTone.INK, strokeWidth = 2.3f, cap = StrokeCap.Round),
                        layer("M220 71 L236 71 M298 69 L314 69", strokeTone = CarVectorTone.INK, strokeWidth = 1.9f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer(
                            d = "M382 67 L422 67 L421 74 L382 73 Z",
                            fillTone = CarVectorTone.INK,
                            fillAlpha = 0.18f,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.3f,
                            strokeAlpha = 0.18f,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M392 68 L392 73 M402 68 L402 73 M412 68 L412 73",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.5f,
                            strokeAlpha = 0.62f
                        ),
                        layer("M73 118 A37 37 0 0 1 147 118", strokeTone = CarVectorTone.INK, strokeWidth = 2.8f, cap = StrokeCap.Round),
                        layer("M311 118 A37 37 0 0 1 385 118", strokeTone = CarVectorTone.INK, strokeWidth = 2.8f, cap = StrokeCap.Round)
                    ),
                    trunkLayers = listOf(
                        layer("M362 44 L404 59 C411 63, 416 66, 420 69", strokeTone = CarVectorTone.INK, strokeWidth = 2.8f, cap = StrokeCap.Round)
                    ),
                    trunkPivot = Offset(362f, 62f),
                    frontDoor = buildFrontDoorPanel(x1 = 160f, x2 = 250f, yB = 116f, yW = 59f, yG = 26f, frameless = false),
                    rearDoor = buildRearDoorPanel(x1 = 250f, x2 = 327f, yB = 116f, yW = 59f, yG = 26f, yG2 = 37f, frameless = false)
                )
            }

            LynkCarModel.M06 -> {
                // Lynk & Co 06 EM-P (Gen-2 Compact Urban SUV with sharp geometric creases)
                val (mirrorPath, mirrorPivot, mirrorAmber) = buildMirror(176f, 63f)
                ParsedSideCarVector(
                    model = model,
                    wxFront = 122f,
                    wxRear = 338f,
                    wy = 119f,
                    wheel = wheelGeometry(29f),
                    chargePos = Offset(364f, 82f),
                    chargeBottomLine = Offset(122f, 152f) to Offset(338f, 152f),
                    frontHalo = HaloOvalSpec(66f, 68f, 38f, 17f),
                    rearHalo = HaloOvalSpec(398f, 70f, 26f, 15f),
                    beamConePath = parseSvgComposePath("M44 84 L-14 64 L-14 128 L44 96 Z"),
                    beamXStart = 44f,
                    beamXEnd = -14f,
                    tailRunningPath = parseSvgComposePath("M366 68 L406 68"),
                    frontAmberPath = parseSvgComposePath("M56 70 C74 63, 98 58, 120 57"),
                    rearAmberPath = parseSvgComposePath("M388 68 L406 68"),
                    mirrorPath = mirrorPath,
                    mirrorPivot = mirrorPivot,
                    mirrorAmberCenter = mirrorAmber,
                    windStreakPaths = listOf(
                        parseSvgComposePath("M66 44 L124 44"),
                        parseSvgComposePath("M184 22 L256 22"),
                        parseSvgComposePath("M288 76 L348 76")
                    ),
                    acAirflowPrimaryPath = ac1,
                    acAirflowSecondaryPath = ac2,
                    bodyLayers = listOf(
                        layer(
                            d = "M52 114 C44 105, 44 87, 50 74 C57 63, 82 57, 162 56 C184 36, 206 23, 238 22 C282 20, 326 22, 366 29 L386 32 C394 45, 401 57, 407 66 C413 78, 413 96, 405 110 L374 119 L158 119 L52 114 Z",
                            fillTone = CarVectorTone.CAR_FILL
                        ),
                        layer(
                            d = "M52 114 C44 105, 44 87, 50 74 C57 63, 82 57, 162 56 C184 36, 206 23, 238 22 C282 20, 326 22, 366 29 L388 32",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 3.0f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M362 28 L392 27 L388 32 Z", fillTone = CarVectorTone.INK),
                        layer(
                            d = "M372 31 C384 44, 397 56, 407 66 C413 78, 413 96, 405 110 C401 114, 390 117, 374 119",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 2.9f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M158 119 L302 119", strokeTone = CarVectorTone.INK, strokeWidth = 3.8f, cap = StrokeCap.Round),
                        layer("M52 114 L86 116", strokeTone = CarVectorTone.INK, strokeWidth = 3.2f, cap = StrokeCap.Round),
                        layer(
                            d = "M170 56 C190 39, 211 28, 240 27 C278 26, 318 28, 353 34 C364 43, 374 52, 384 60 L170 56 Z",
                            fillTone = CarVectorTone.GLASS_TINT,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.9f,
                            join = StrokeJoin.Round
                        ),
                        layer("M254 27 L251 58", strokeTone = CarVectorTone.INK, strokeWidth = 3.1f, cap = StrokeCap.Round),
                        layer("M322 30 L322 59", strokeTone = CarVectorTone.INK, strokeWidth = 2.1f, strokeAlpha = 0.80f, cap = StrokeCap.Round),
                        // Gen-2 angled h-DRL slash
                        layer("M54 70 C74 62, 98 58, 122 56", strokeTone = CarVectorTone.INK, strokeWidth = 1.7f, strokeAlpha = 0.85f, cap = StrokeCap.Round),
                        layer("M48 84 L82 84", strokeTone = CarVectorTone.INK, strokeWidth = 2.4f, cap = StrokeCap.Round),
                        // Sharp mechanical side shoulder + lower crease
                        layer("M164 68 L354 62 L374 58", strokeTone = CarVectorTone.INK, strokeWidth = 1.25f, strokeAlpha = 0.44f, cap = StrokeCap.Round),
                        layer("M174 100 L294 95", strokeTone = CarVectorTone.INK, strokeWidth = 2.3f, cap = StrokeCap.Round),
                        layer("M224 72 L240 72 M296 71 L312 71", strokeTone = CarVectorTone.INK, strokeWidth = 1.9f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer(
                            d = "M365 66 L406 66 L405 71 L365 70 Z",
                            fillTone = CarVectorTone.INK,
                            fillAlpha = 0.16f,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.3f,
                            strokeAlpha = 0.16f,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M375 67 L375 70 M385 67 L385 70 M395 67 L395 70",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.3f,
                            strokeAlpha = 0.58f
                        ),
                        layer("M86 119 A36 36 0 0 1 158 119", strokeTone = CarVectorTone.INK, strokeWidth = 2.7f, cap = StrokeCap.Round),
                        layer("M302 119 A36 36 0 0 1 374 119", strokeTone = CarVectorTone.INK, strokeWidth = 2.7f, cap = StrokeCap.Round)
                    ),
                    trunkLayers = listOf(
                        layer("M366 29 L388 32 C395 45, 401 56, 407 66", strokeTone = CarVectorTone.INK, strokeWidth = 2.8f, cap = StrokeCap.Round)
                    ),
                    trunkPivot = Offset(366f, 64f),
                    frontDoor = buildFrontDoorPanel(x1 = 166f, x2 = 252f, yB = 117f, yW = 59f, yG = 28f, frameless = false),
                    rearDoor = buildRearDoorPanel(x1 = 252f, x2 = 321f, yB = 117f, yW = 59f, yG = 28f, yG2 = 32f, frameless = false)
                )
            }

            LynkCarModel.M09 -> {
                // Lynk & Co 09 EM-P (SPA Flagship Mid-Large 3-Row SUV, longitudinal hood proportions)
                val (mirrorPath, mirrorPivot, mirrorAmber) = buildMirror(166f, 56f)
                ParsedSideCarVector(
                    model = model,
                    wxFront = 104f,
                    wxRear = 358f,
                    wy = 117f,
                    wheel = wheelGeometry(31f),
                    chargePos = Offset(388f, 78f),
                    chargeBottomLine = Offset(104f, 152f) to Offset(358f, 152f),
                    frontHalo = HaloOvalSpec(64f, 61f, 38f, 17f),
                    rearHalo = HaloOvalSpec(418f, 68f, 28f, 16f),
                    beamConePath = parseSvgComposePath("M28 80 L-28 60 L-28 126 L28 92 Z"),
                    beamXStart = 28f,
                    beamXEnd = -28f,
                    tailRunningPath = parseSvgComposePath("M386 67 L426 67"),
                    frontAmberPath = parseSvgComposePath("M50 66 C66 58, 86 54, 108 55"),
                    rearAmberPath = parseSvgComposePath("M406 67 L426 67"),
                    mirrorPath = mirrorPath,
                    mirrorPivot = mirrorPivot,
                    mirrorAmberCenter = mirrorAmber,
                    windStreakPaths = listOf(
                        parseSvgComposePath("M56 38 L118 38"),
                        parseSvgComposePath("M180 16 L266 16"),
                        parseSvgComposePath("M296 72 L366 72")
                    ),
                    acAirflowPrimaryPath = ac1,
                    acAirflowSecondaryPath = ac2,
                    bodyLayers = listOf(
                        layer(
                            d = "M36 112 C28 103, 28 83, 33 67 C37 56, 48 53, 62 52 C80 50, 104 49, 128 50 C140 51, 150 52, 158 53 C178 33, 198 19, 228 17 C286 15, 344 16, 392 22 L408 24 C415 39, 421 53, 427 65 C433 78, 433 96, 425 109 L396 116 L142 116 L36 112 Z",
                            fillTone = CarVectorTone.CAR_FILL
                        ),
                        layer(
                            d = "M36 112 C28 103, 28 83, 33 67 C37 56, 48 53, 62 52 C80 50, 104 49, 128 50 C140 51, 150 52, 158 53 C178 33, 198 19, 228 17 C286 15, 344 16, 392 22 L410 24",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 3.0f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M390 21 L416 22 L410 25 Z", fillTone = CarVectorTone.INK),
                        layer(
                            d = "M404 24 C413 38, 420 52, 427 65 C433 78, 433 96, 425 109 C420 113, 409 115, 396 116",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 2.9f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M142 116 L320 116", strokeTone = CarVectorTone.INK, strokeWidth = 4.0f, cap = StrokeCap.Round),
                        layer("M36 112 L66 114", strokeTone = CarVectorTone.INK, strokeWidth = 3.4f, cap = StrokeCap.Round),
                        // Spacious SPA 3-row greenhouse
                        layer(
                            d = "M166 53 C184 36, 204 24, 232 23 C286 21, 340 22, 386 27 C393 38, 399 48, 404 56 L166 53 Z",
                            fillTone = CarVectorTone.GLASS_TINT,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.9f,
                            join = StrokeJoin.Round
                        ),
                        layer("M248 23 L245 55", strokeTone = CarVectorTone.INK, strokeWidth = 3.3f, cap = StrokeCap.Round),
                        layer("M328 24 L326 55", strokeTone = CarVectorTone.INK, strokeWidth = 2.5f, cap = StrokeCap.Round),
                        layer("M384 28 L392 55", strokeTone = CarVectorTone.INK, strokeWidth = 1.8f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        // High twin-blade DRLs + majestic upright grille line
                        layer("M50 66 C66 58, 86 54, 108 55", strokeTone = CarVectorTone.INK, strokeWidth = 1.7f, strokeAlpha = 0.78f, cap = StrokeCap.Round),
                        layer("M32 76 L72 76", strokeTone = CarVectorTone.INK, strokeWidth = 2.6f, cap = StrokeCap.Round),
                        layer("M162 66 L392 62", strokeTone = CarVectorTone.INK, strokeWidth = 1.25f, strokeAlpha = 0.42f, cap = StrokeCap.Round),
                        layer("M164 96 C222 100, 276 99, 314 93", strokeTone = CarVectorTone.INK, strokeWidth = 2.3f, cap = StrokeCap.Round),
                        layer("M218 68 L234 68 M298 67 L314 67", strokeTone = CarVectorTone.INK, strokeWidth = 1.9f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        // Wide floating 3D energy-crystal taillight
                        layer(
                            d = "M384 63 L426 63 L425 71 L384 70 Z",
                            fillTone = CarVectorTone.INK,
                            fillAlpha = 0.18f,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.3f,
                            strokeAlpha = 0.18f,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M394 64 L394 70 M404 64 L404 70 M414 64 L414 70",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.5f,
                            strokeAlpha = 0.62f
                        ),
                        layer("M66 116 A38 38 0 0 1 142 116", strokeTone = CarVectorTone.INK, strokeWidth = 2.8f, cap = StrokeCap.Round),
                        layer("M320 116 A38 38 0 0 1 396 116", strokeTone = CarVectorTone.INK, strokeWidth = 2.8f, cap = StrokeCap.Round)
                    ),
                    trunkLayers = listOf(
                        layer("M392 22 L410 24 C417 39, 422 52, 427 65", strokeTone = CarVectorTone.INK, strokeWidth = 2.9f, cap = StrokeCap.Round)
                    ),
                    trunkPivot = Offset(392f, 64f),
                    frontDoor = buildFrontDoorPanel(x1 = 160f, x2 = 247f, yB = 114f, yW = 55f, yG = 24f, frameless = false),
                    rearDoor = buildRearDoorPanel(x1 = 247f, x2 = 327f, yB = 114f, yW = 55f, yG = 24f, yG2 = 25f, frameless = false)
                )
            }

            LynkCarModel.M10 -> {
                // Lynk & Co 10 EM-P (Gen-2 5m Flagship Sleek Fastback Sedan)
                val (mirrorPath, mirrorPivot, mirrorAmber) = buildMirror(158f, 70f)
                ParsedSideCarVector(
                    model = model,
                    wxFront = 100f,
                    wxRear = 360f,
                    wy = 119f,
                    wheel = wheelGeometry(29f),
                    chargePos = Offset(390f, 85f),
                    chargeBottomLine = Offset(100f, 152f) to Offset(360f, 152f),
                    frontHalo = HaloOvalSpec(38f, 88f, 40f, 17f),
                    rearHalo = HaloOvalSpec(432f, 74f, 28f, 15f),
                    beamConePath = parseSvgComposePath("M18 96 L-30 76 L-30 136 L18 106 Z"),
                    beamXStart = 18f,
                    beamXEnd = -30f,
                    tailRunningPath = parseSvgComposePath("M396 73 L440 73"),
                    frontAmberPath = parseSvgComposePath("M28 88 C50 80, 76 74, 104 71"),
                    rearAmberPath = parseSvgComposePath("M416 73 L440 73"),
                    mirrorPath = mirrorPath,
                    mirrorPivot = mirrorPivot,
                    mirrorAmberCenter = mirrorAmber,
                    windStreakPaths = listOf(
                        parseSvgComposePath("M56 46 L124 46"),
                        parseSvgComposePath("M180 25 L268 25"),
                        parseSvgComposePath("M300 79 L368 79")
                    ),
                    acAirflowPrimaryPath = ac1,
                    acAirflowSecondaryPath = ac2,
                    bodyLayers = listOf(
                        layer(
                            d = "M26 122 C18 114, 18 100, 23 90 C32 79, 60 72, 140 68 C166 43, 198 28, 240 25 C292 23, 344 33, 392 55 C409 62, 424 64, 437 64 C444 76, 444 96, 436 114 L396 122 L136 122 L26 122 Z",
                            fillTone = CarVectorTone.CAR_FILL
                        ),
                        layer(
                            d = "M26 122 C18 114, 18 100, 23 90 C32 79, 60 72, 140 68 C166 43, 198 28, 240 25 C292 23, 344 33, 392 55 C409 62, 424 64, 436 64",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 3.0f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M437 65 C444 77, 444 96, 436 114 C432 119, 418 121, 396 122",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 2.8f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M136 122 L324 122", strokeTone = CarVectorTone.INK, strokeWidth = 2.9f, cap = StrokeCap.Round),
                        layer("M26 122 L64 122", strokeTone = CarVectorTone.INK, strokeWidth = 2.8f, cap = StrokeCap.Round),
                        // Ultra-low sleek frameless 3-part glasshouse
                        layer(
                            d = "M150 68 C174 47, 204 32, 242 30 C286 28, 336 37, 376 56 C358 65, 326 69, 282 70 L150 68 Z",
                            fillTone = CarVectorTone.GLASS_TINT,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.9f,
                            join = StrokeJoin.Round
                        ),
                        layer("M256 30 L250 69", strokeTone = CarVectorTone.INK, strokeWidth = 3.2f, cap = StrokeCap.Round),
                        layer("M332 41 L326 66", strokeTone = CarVectorTone.INK, strokeWidth = 1.4f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer("M142 78 C216 78, 298 76, 392 70", strokeTone = CarVectorTone.INK, strokeWidth = 1.2f, strokeAlpha = 0.44f, cap = StrokeCap.Round),
                        layer("M144 109 C208 115, 276 113, 318 104", strokeTone = CarVectorTone.INK, strokeWidth = 2.3f, cap = StrokeCap.Round),
                        layer("M222 83 L238 83 M310 81 L326 81", strokeTone = CarVectorTone.INK, strokeWidth = 1.9f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        // Elongated razor-sharp Gen-2 破晓之光 DRL slash
                        layer("M28 88 C50 80, 76 74, 108 70", strokeTone = CarVectorTone.INK, strokeWidth = 1.75f, strokeAlpha = 0.85f, cap = StrokeCap.Round),
                        layer("M34 90 L86 76", strokeTone = CarVectorTone.INK, strokeWidth = 1.1f, strokeAlpha = 0.42f, cap = StrokeCap.Round),
                        layer("M21 97 L60 98", strokeTone = CarVectorTone.INK, strokeWidth = 2.2f, cap = StrokeCap.Round),
                        layer("M22 112 L58 114", strokeTone = CarVectorTone.INK, strokeWidth = 1.2f, strokeAlpha = 0.45f, cap = StrokeCap.Round),
                        // Full-width starlight rear tail bar
                        layer(
                            d = "M394 71 L439 71 L438 75 L394 75 Z",
                            fillTone = CarVectorTone.INK,
                            fillAlpha = 0.16f,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.2f,
                            strokeAlpha = 0.16f,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M402 72 L402 74 M412 72 L412 74 M422 72 L422 74 M431 72 L431 74",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.1f,
                            strokeAlpha = 0.58f
                        ),
                        layer("M64 121 A36 36 0 0 1 136 121", strokeTone = CarVectorTone.INK, strokeWidth = 2.4f, cap = StrokeCap.Round),
                        layer("M324 121 A36 36 0 0 1 396 121", strokeTone = CarVectorTone.INK, strokeWidth = 2.4f, cap = StrokeCap.Round)
                    ),
                    trunkLayers = listOf(
                        layer("M390 55 C408 62, 424 64, 437 64", strokeTone = CarVectorTone.INK, strokeWidth = 3.0f, cap = StrokeCap.Round)
                    ),
                    trunkPivot = Offset(390f, 64f),
                    frontDoor = buildFrontDoorPanel(x1 = 146f, x2 = 251f, yB = 120f, yW = 69f, yG = 31f, frameless = true),
                    rearDoor = buildRearDoorPanel(x1 = 251f, x2 = 330f, yB = 120f, yW = 67f, yG = 31f, yG2 = 41f, frameless = true)
                )
            }

            LynkCarModel.M900 -> {
                // Lynk & Co 900 (SPA Evo Full-Size Flagship 6-Seat SUV, straight floating roof & split tailgate)
                val (mirrorPath, mirrorPivot, mirrorAmber) = buildMirror(158f, 54f)
                ParsedSideCarVector(
                    model = model,
                    wxFront = 98f,
                    wxRear = 362f,
                    wy = 116f,
                    wheel = wheelGeometry(32f),
                    chargePos = Offset(398f, 76f),
                    chargeBottomLine = Offset(98f, 152f) to Offset(362f, 152f),
                    frontHalo = HaloOvalSpec(50f, 57f, 40f, 16f),
                    rearHalo = HaloOvalSpec(426f, 64f, 28f, 16f),
                    beamConePath = parseSvgComposePath("M22 74 L-32 54 L-32 122 L22 86 Z"),
                    beamXStart = 22f,
                    beamXEnd = -32f,
                    tailRunningPath = parseSvgComposePath("M394 64 L434 64"),
                    frontAmberPath = parseSvgComposePath("M36 59 C58 52, 86 48, 114 48"),
                    rearAmberPath = parseSvgComposePath("M414 64 L434 64"),
                    mirrorPath = mirrorPath,
                    mirrorPivot = mirrorPivot,
                    mirrorAmberCenter = mirrorAmber,
                    windStreakPaths = listOf(
                        parseSvgComposePath("M54 34 L118 34"),
                        parseSvgComposePath("M180 12 L272 12"),
                        parseSvgComposePath("M300 68 L374 68")
                    ),
                    acAirflowPrimaryPath = ac1,
                    acAirflowSecondaryPath = ac2,
                    bodyLayers = listOf(
                        layer(
                            d = "M30 112 C23 102, 23 80, 27 60 C31 50, 44 48, 150 47 C174 28, 198 15, 224 14 C290 13, 356 14, 412 16 C420 30, 427 46, 433 61 C438 76, 437 95, 429 109 L401 115 L137 115 L30 112 Z",
                            fillTone = CarVectorTone.CAR_FILL
                        ),
                        layer(
                            d = "M30 112 C23 102, 23 80, 27 60 C31 50, 44 48, 150 47 C174 28, 198 15, 224 14 C290 13, 356 14, 414 16",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 3.1f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M402 15 L424 16 L418 19 Z", fillTone = CarVectorTone.INK),
                        layer(
                            d = "M414 17 C421 31, 428 47, 433 61 C438 76, 437 95, 429 109 C425 113, 414 114, 401 115",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 3.0f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        layer("M137 115 L323 115", strokeTone = CarVectorTone.INK, strokeWidth = 4.1f, cap = StrokeCap.Round),
                        layer("M30 112 L59 114", strokeTone = CarVectorTone.INK, strokeWidth = 3.4f, cap = StrokeCap.Round),
                        // Monumental floating full-size 3-row glasshouse
                        layer(
                            d = "M160 47 C180 31, 202 20, 226 19 C288 18, 350 19, 404 22 C410 33, 415 43, 420 53 L160 47 Z",
                            fillTone = CarVectorTone.GLASS_TINT,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.9f,
                            join = StrokeJoin.Round
                        ),
                        layer("M244 19 L242 50", strokeTone = CarVectorTone.INK, strokeWidth = 3.3f, cap = StrokeCap.Round),
                        layer("M332 20 L332 51", strokeTone = CarVectorTone.INK, strokeWidth = 2.6f, cap = StrokeCap.Round),
                        layer("M401 23 L408 51", strokeTone = CarVectorTone.INK, strokeWidth = 1.9f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        // Gen-2 破晓之光 high horizontal + angled DRL signature
                        layer("M36 59 C58 52, 86 48, 118 47", strokeTone = CarVectorTone.INK, strokeWidth = 1.8f, strokeAlpha = 0.85f, cap = StrokeCap.Round),
                        layer("M26 71 L68 71", strokeTone = CarVectorTone.INK, strokeWidth = 2.7f, cap = StrokeCap.Round),
                        layer("M158 60 L402 58", strokeTone = CarVectorTone.INK, strokeWidth = 1.25f, strokeAlpha = 0.40f, cap = StrokeCap.Round),
                        layer("M162 94 L318 93", strokeTone = CarVectorTone.INK, strokeWidth = 2.3f, cap = StrokeCap.Round),
                        // Split tailgate ("天地门") seam hint
                        layer("M421 86 L435 86", strokeTone = CarVectorTone.INK, strokeWidth = 1.2f, strokeAlpha = 0.46f, cap = StrokeCap.Round),
                        layer("M214 63 L230 63 M300 62 L316 62", strokeTone = CarVectorTone.INK, strokeWidth = 1.9f, strokeAlpha = 0.72f, cap = StrokeCap.Round),
                        layer(
                            d = "M393 61 L434 61 L433 67 L393 67 Z",
                            fillTone = CarVectorTone.INK,
                            fillAlpha = 0.16f,
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.3f,
                            strokeAlpha = 0.16f,
                            join = StrokeJoin.Round
                        ),
                        layer(
                            d = "M402 62 L402 66 M412 62 L412 66 M422 62 L422 66",
                            strokeTone = CarVectorTone.INK,
                            strokeWidth = 1.3f,
                            strokeAlpha = 0.58f
                        ),
                        layer("M59 115 A39 39 0 0 1 137 115", strokeTone = CarVectorTone.INK, strokeWidth = 2.9f, cap = StrokeCap.Round),
                        layer("M323 115 A39 39 0 0 1 401 115", strokeTone = CarVectorTone.INK, strokeWidth = 2.9f, cap = StrokeCap.Round)
                    ),
                    trunkLayers = listOf(
                        layer("M412 16 L422 17 C427 32, 431 46, 433 61", strokeTone = CarVectorTone.INK, strokeWidth = 3.0f, cap = StrokeCap.Round)
                    ),
                    trunkPivot = Offset(412f, 60f),
                    frontDoor = buildFrontDoorPanel(x1 = 154f, x2 = 244f, yB = 113f, yW = 50f, yG = 20f, frameless = false),
                    rearDoor = buildRearDoorPanel(x1 = 244f, x2 = 332f, yB = 113f, yW = 50f, yG = 20f, yG2 = 21f, frameless = false)
                )
            }
        }
    }

    private fun buildOverheadVector(isSuv: Boolean, isFlagshipSuv: Boolean = false): ParsedOverheadCarVector {
        // Verbatim geometry from renderOverheadSvg(car) in android-2.0-ui-preview.html (viewBox 0 0 300 296),
        // with wider/longer squared proportions for SPA / SPA Evo flagship SUVs (09 / 900).
        val bodyW = when {
            isFlagshipSuv -> 55f
            isSuv -> 52f
            else -> 46f
        }
        val xl = 150f - bodyW
        val xr = 150f + bodyW
        val roofW = when {
            isFlagshipSuv -> 42f
            isSuv -> 39f
            else -> 34f
        }
        val fY1 = 102f
        val fY2 = 152f
        val rY1 = 154f
        val rY2 = if (isFlagshipSuv) 202f else 197f

        val carShellD = if (isFlagshipSuv) {
            "M150 20 C178 20, ${xr - 4f} 27, $xr 46 L${xr + 2f} 96 L${xr + 2f} 236 " +
                "C${xr + 2f} 258, ${xr - 6f} 270, ${xr - 18f} 274 L${xl + 18f} 274 " +
                "C${xl + 6f} 270, ${xl - 2f} 258, ${xl - 2f} 236 L${xl - 2f} 96 L$xl 46 " +
                "C${xl + 4f} 27, 122 20, 150 20 Z"
        } else if (isSuv) {
            "M150 24 C174 24, ${xr - 6f} 32, $xr 52 L${xr + 2f} 102 L${xr + 2f} 228 " +
                "C${xr + 2f} 254, ${xr - 8f} 268, ${xr - 22f} 272 L${xl + 22f} 272 " +
                "C${xl + 8f} 268, ${xl - 2f} 254, ${xl - 2f} 228 L${xl - 2f} 102 L$xl 52 " +
                "C${xl + 6f} 32, 126 24, 150 24 Z"
        } else {
            "M150 22 C172 22, ${xr - 6f} 32, $xr 58 L${xr + 1f} 108 L${xr + 1f} 224 " +
                "C${xr + 1f} 252, ${xr - 7f} 268, ${xr - 18f} 274 L${xl + 18f} 274 " +
                "C${xl + 7f} 268, ${xl - 1f} 252, ${xl - 1f} 224 L${xl - 1f} 108 L$xl 58 " +
                "C${xl + 6f} 32, 128 22, 150 22 Z"
        }

        val hoodLeftD = "M${150f - roofW + 8f} 42 C${150f - roofW + 10f} 66, ${150f - roofW + 4f} 84, ${150f - roofW} 94"
        val hoodRightD = "M${150f + roofW - 8f} 42 C${150f + roofW - 10f} 66, ${150f + roofW - 4f} 84, ${150f + roofW} 94"

        val windshieldD = "M${150f - roofW - 3f} 96 C${150f - 16f} 87, ${150f + 16f} 87, ${150f + roofW + 3f} 96 " +
            "L${150f + roofW - 2f} 128 C${150f + 14f} 123, ${150f - 14f} 123, ${150f - roofW + 2f} 128 Z"

        val rearTop = when {
            isFlagshipSuv -> 236f
            isSuv -> 226f
            else -> 212f
        }
        val rearBot = when {
            isFlagshipSuv -> 260f
            isSuv -> 256f
            else -> 248f
        }
        val rearCtrl = when {
            isFlagshipSuv -> 264f
            isSuv -> 261f
            else -> 254f
        }
        val rearGlassD = "M${150f - roofW + 5f} $rearTop L${150f + roofW - 5f} $rearTop " +
            "L${150f + roofW - 9f} $rearBot C${150f + 12f} $rearCtrl, ${150f - 12f} $rearCtrl, ${150f - roofW + 9f} $rearBot Z"

        val trunkOpenD = "M${xl + 16f} 266 Q150 278 ${xr - 16f} 266 L${xr - 20f} 274 Q150 284 ${xl + 20f} 274 Z"

        val doors = linkedMapOf(
            LynkDoorPosition.FL to OverheadDoorParsed(
                position = LynkDoorPosition.FL,
                hinge = Offset(xl, fY1),
                endY = fY2,
                strokeWidth = 4.2f,
                innerAmberX = xl + 2.5f,
                jambPath = parseSvgComposePath("M$xl $fY1 L${xl + 7f} ${fY1 + 5f} L${xl + 7f} ${fY2 - 5f} L$xl $fY2"),
                hitBoxLocal = Rect(left = xl - 18f, top = fY1 - 4f, right = xl + 14f, bottom = fY2 + 4f)
            ),
            LynkDoorPosition.FR to OverheadDoorParsed(
                position = LynkDoorPosition.FR,
                hinge = Offset(xr, fY1),
                endY = fY2,
                strokeWidth = 4.2f,
                innerAmberX = xr - 2.5f,
                jambPath = parseSvgComposePath("M$xr $fY1 L${xr - 7f} ${fY1 + 5f} L${xr - 7f} ${fY2 - 5f} L$xr $fY2"),
                hitBoxLocal = Rect(left = xr - 14f, top = fY1 - 4f, right = xr + 18f, bottom = fY2 + 4f)
            ),
            LynkDoorPosition.RL to OverheadDoorParsed(
                position = LynkDoorPosition.RL,
                hinge = Offset(xl, rY1),
                endY = rY2,
                strokeWidth = 4.0f,
                innerAmberX = xl + 2.5f,
                jambPath = parseSvgComposePath("M$xl $rY1 L${xl + 7f} ${rY1 + 4f} L${xl + 7f} ${rY2 - 4f} L$xl $rY2"),
                hitBoxLocal = Rect(left = xl - 16f, top = rY1 - 4f, right = xl + 14f, bottom = rY2 + 4f)
            ),
            LynkDoorPosition.RR to OverheadDoorParsed(
                position = LynkDoorPosition.RR,
                hinge = Offset(xr, rY1),
                endY = rY2,
                strokeWidth = 4.0f,
                innerAmberX = xr - 2.5f,
                jambPath = parseSvgComposePath("M$xr $rY1 L${xr - 7f} ${rY1 + 4f} L${xr - 7f} ${rY2 - 4f} L$xr $rY2"),
                hitBoxLocal = Rect(left = xr - 14f, top = rY1 - 4f, right = xr + 16f, bottom = rY2 + 4f)
            )
        )

        val tireSlots = listOf(
            OverheadTireSlot(
                position = LynkDoorPosition.FL,
                label = "左前",
                tireRect = Rect(xl - 6f, 62f, xl + 5f, 94f),
                isLeft = true,
                calloutY = 78f,
                lineStartX = 76f,
                lineEndX = xl - 3f,
                textX = 70f
            ),
            OverheadTireSlot(
                position = LynkDoorPosition.FR,
                label = "右前",
                tireRect = Rect(xr - 5f, 62f, xr + 6f, 94f),
                isLeft = false,
                calloutY = 78f,
                lineStartX = 224f,
                lineEndX = xr + 3f,
                textX = 230f
            ),
            OverheadTireSlot(
                position = LynkDoorPosition.RL,
                label = "左后",
                tireRect = Rect(xl - 6f, 204f, xl + 5f, 236f),
                isLeft = true,
                calloutY = 220f,
                lineStartX = 76f,
                lineEndX = xl - 3f,
                textX = 70f
            ),
            OverheadTireSlot(
                position = LynkDoorPosition.RR,
                label = "右后",
                tireRect = Rect(xr - 5f, 204f, xr + 6f, 236f),
                isLeft = false,
                calloutY = 220f,
                lineStartX = 224f,
                lineEndX = xr + 3f,
                textX = 230f
            )
        )

        return ParsedOverheadCarVector(
            isSuv = isSuv,
            xl = xl,
            xr = xr,
            roofW = roofW,
            bodyShellPath = parseSvgComposePath(carShellD),
            hoodLeftLinePath = parseSvgComposePath(hoodLeftD),
            hoodRightLinePath = parseSvgComposePath(hoodRightD),
            windshieldPath = parseSvgComposePath(windshieldD),
            panoramicRoofRect = Rect(
                left = 150f - roofW + 2f,
                top = 132f,
                right = 150f + roofW - 2f,
                bottom = 132f + when {
                    isFlagshipSuv -> 98f
                    isSuv -> 88f
                    else -> 74f
                }
            ),
            rearGlassPath = parseSvgComposePath(rearGlassD),
            trunkOpenOverlayPath = parseSvgComposePath(trunkOpenD),
            tailBarStart = Offset(xl + 16f, 266f),
            tailBarEnd = Offset(xr - 16f, 266f),
            mirrorLeftPath = parseSvgComposePath("M$xl 102 L${xl - 13f} 106 L${xl - 11f} 114 L$xl 112 Z"),
            mirrorLeftFoldPivot = Offset(xl, 108f),
            mirrorLeftAmberCenter = Offset(xl - 10f, 109f),
            mirrorRightPath = parseSvgComposePath("M$xr 102 L${xr + 13f} 106 L${xr + 11f} 114 L$xr 112 Z"),
            mirrorRightFoldPivot = Offset(xr, 108f),
            mirrorRightAmberCenter = Offset(xr + 10f, 109f),
            cornerAmberHalos = listOf(
                Offset(xl + 9f, 40f),
                Offset(xr - 9f, 40f),
                Offset(xl + 10f, 264f),
                Offset(xr - 10f, 264f)
            ),
            cornerAmberLampPaths = listOf(
                parseSvgComposePath("M${xl + 4f} 46 L${xl + 17f} 32"),
                parseSvgComposePath("M${xr - 4f} 46 L${xr - 17f} 32"),
                parseSvgComposePath("M${xl + 6f} 264 L${xl + 22f} 266"),
                parseSvgComposePath("M${xr - 6f} 264 L${xr - 22f} 266")
            ),
            doors = doors,
            tireSlots = tireSlots
        )
    }
}

/**
 * Resolves whether a specific [LynkDoorPosition] is open according to real GRIC [VehicleSecurityStatus]
 * (`doors` and `doorPositions` maps), returning `false` when telemetry indicates closed or is absent.
 */
fun isVehicleDoorOpen(security: VehicleSecurityStatus?, door: LynkDoorPosition): Boolean {
    if (security == null || security.isDriving == true) return false
    val rawOpen = security.doors[door.protocolKey]
        ?: security.doors[door.shortKey]
    if (isRawDoorValueOpen(rawOpen)) return true

    val rawPos = security.doorPositions[door.protocolKey]
        ?: security.doorPositions[door.shortKey]
    return isRawDoorValueOpen(rawPos)
}

internal fun isRawDoorValueOpen(raw: String?): Boolean {
    val norm = raw?.trim()?.lowercase() ?: return false
    if (norm.isEmpty()) return false
    if (norm in setOf("1", "open", "true", "ajar", "vent", "opened")) return true
    if (norm in setOf("0", "0.0", "closed", "close", "false", "locked", "none", "null", "-1", "255")) {
        return false
    }
    val numeric = norm.toDoubleOrNull()
    return numeric != null && numeric > 0.5 && numeric <= 100.0
}

/**
 * Evaluates whether a [VehicleTireInfo] requires an amber abnormal alert highlight:
 * pressure `< 2.1 bar` or `> 2.9 bar`, temperature `> 55°C`, or active TSP warning status.
 */
fun isVehicleTireAbnormal(tire: VehicleTireInfo?): Boolean {
    if (tire == null) return false
    val bar = resolveTirePressureBar(tire)
    if (bar != null && (bar < 2.1 || bar > 2.9)) return true
    val temp = tire.temperatureC
    if (temp != null && temp > 55.0) return true
    val warn = tire.warningStatus?.trim()?.lowercase().orEmpty()
    return warn.isNotEmpty() && warn !in setOf(
        "0", "normal", "ok", "none", "no_warning", "false", "nowarning", "no_alarm"
    )
}

internal fun resolveTirePressureBar(tire: VehicleTireInfo?): Double? {
    if (tire == null) return null
    tire.pressureBar?.let { if (!it.isNaN() && !it.isInfinite() && it > 0.0) return it }
    tire.pressureKpa?.let {
        if (!it.isNaN() && !it.isInfinite() && it > 0.0) return it / 100.0
    }
    return null
}
