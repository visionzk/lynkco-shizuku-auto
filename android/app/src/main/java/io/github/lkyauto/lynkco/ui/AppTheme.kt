package io.github.lkyauto.lynkco.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import io.github.lkyauto.lynkco.state.AppThemeMode

/**
 * Locked Mist Studio palette tokens aligned verbatim with android-2.0-ui-preview.html.
 * Android 12+ Material You dynamic wallpaper color is intentionally disabled.
 */
@Immutable
data class MistColors(
    val bg: Color,
    val bgHi: Color,
    val bgLo: Color,
    val ink: Color,
    val text: Color,
    val muted: Color,
    val subtle: Color,
    val line: Color,
    val lineStrong: Color,
    val glass: Color,
    val glassEdge: Color,
    val activePill: Color,
    val activeInk: Color,
    val accent: Color,
    val amber: Color,
    val amberBright: Color,
    val tail: Color,
    val charge: Color,
    val inkSoft: Color = text,
    val glassBottom: Color = glass,
    val glassSolid: Color = glass,
    val amberGlow: Color = amber.copy(alpha = 0.52f),
    val tailGlow: Color = tail.copy(alpha = 0.42f),
    val sheetBg: Color = bgHi,
    val barTrack: Color = lineStrong,
    val carFill: Color = bgHi,
    val glassTint: Color = line,
    val road: Color = muted,
    val gap: Color = bg,
    val alertText: Color = amber,
    val isDark: Boolean = false
)

val LightMistColors = MistColors(
    bg = Color(0xFFE8EAEE),
    bgHi = Color(0xFFF5F6F8),
    bgLo = Color(0xFFDFE2E7),
    ink = Color(0xFF111317),
    inkSoft = Color(0xFF2E333C),
    text = Color(0xFF1D2129),
    muted = Color(0xFF5C6370),
    subtle = Color(0xFF78808D),
    line = Color(0x14111317),       // rgba(17, 19, 23, 0.08)
    lineStrong = Color(0x24111317), // rgba(17, 19, 23, 0.14)
    glass = Color(0xCCFFFFFF),      // rgba(255, 255, 255, 0.80)
    glassBottom = Color(0xA3F6F8FC),// rgba(246, 248, 252, 0.64)
    glassSolid = Color(0xDBFFFFFF), // rgba(255, 255, 255, 0.86)
    glassEdge = Color(0xF0FFFFFF),  // rgba(255, 255, 255, 0.94)
    activePill = Color(0xEBCEE9FF), // rgba(206, 233, 255, 0.92)
    activeInk = Color(0xFF0A4576),
    accent = Color(0xFF319AF6),
    amber = Color(0xFFF59E0B),
    amberBright = Color(0xFFFFB72B),
    amberGlow = Color(0x85F59E0B),  // rgba(245, 158, 11, 0.52)
    tail = Color(0xFFDC2626),
    tailGlow = Color(0x6BDC2626),   // rgba(220, 38, 38, 0.42)
    charge = Color(0xFF16A34A),
    sheetBg = Color(0xF0F7F8FB),    // rgba(247, 248, 251, 0.94)
    barTrack = Color(0x1A111317),   // rgba(17, 19, 23, 0.10)
    carFill = Color(0xE0FFFFFF),    // rgba(255, 255, 255, 0.88)
    glassTint = Color(0x0F111317),  // rgba(17, 19, 23, 0.06)
    road = Color(0x3D111317),       // rgba(17, 19, 23, 0.24)
    gap = Color(0xFFEAECF0),
    alertText = Color(0xFFB45309),
    isDark = false
)

val DarkMistColors = MistColors(
    bg = Color(0xFF1C1F24),
    bgHi = Color(0xFF23272E),
    bgLo = Color(0xFF171A1F),
    ink = Color(0xFFECEFF4),
    inkSoft = Color(0xFFCBD5E1),
    text = Color(0xFFECEFF4),
    muted = Color(0xFF9AA4B4),
    subtle = Color(0xFF7C8696),
    line = Color(0x1AE2E8F0),       // rgba(226, 232, 240, 0.10)
    lineStrong = Color(0x2EE2E8F0), // rgba(226, 232, 240, 0.18)
    glass = Color(0xD12E343E),      // rgba(46, 52, 62, 0.82)
    glassBottom = Color(0xAD1C2027),// rgba(28, 32, 39, 0.68)
    glassSolid = Color(0xE0242830), // rgba(36, 40, 48, 0.88)
    glassEdge = Color(0x2EFFFFFF),  // rgba(255, 255, 255, 0.18)
    activePill = Color(0x474AA7F8), // rgba(74, 167, 248, 0.28)
    activeInk = Color(0xFFCCE8FF),
    accent = Color(0xFF52ACF8),
    amber = Color(0xFFFFB020),
    amberBright = Color(0xFFFFD166),
    amberGlow = Color(0xADFFB020),  // rgba(255, 176, 32, 0.68)
    tail = Color(0xFFFF4D58),
    tailGlow = Color(0x94FF4D58),   // rgba(255, 77, 88, 0.58)
    charge = Color(0xFF4ADE80),
    sheetBg = Color(0xF01D2128),    // rgba(29, 33, 40, 0.94)
    barTrack = Color(0x24ECEFF4),   // rgba(236, 239, 244, 0.14)
    carFill = Color(0xE61F232A),    // rgba(31, 35, 42, 0.90)
    glassTint = Color(0x14ECEFF4),  // rgba(236, 239, 244, 0.08)
    road = Color(0x42ECEFF4),       // rgba(236, 239, 244, 0.26)
    gap = Color(0xFF1E2228),
    alertText = Color(0xFFFBBF24),
    isDark = true
)

val LocalMistColors = staticCompositionLocalOf<MistColors> { LightMistColors }

object MistTheme {
    val colors: MistColors
        @Composable
        @ReadOnlyComposable
        get() = LocalMistColors.current
}

private val LightColorScheme = lightColorScheme(
    primary = LightMistColors.accent,
    onPrimary = Color.White,
    primaryContainer = LightMistColors.activePill,
    onPrimaryContainer = LightMistColors.activeInk,
    secondary = LightMistColors.ink,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDFE5EE),
    onSecondaryContainer = LightMistColors.ink,
    tertiary = LightMistColors.amber,
    onTertiary = LightMistColors.ink,
    background = LightMistColors.bg,
    onBackground = LightMistColors.text,
    surface = LightMistColors.bgHi,
    onSurface = LightMistColors.text,
    surfaceVariant = LightMistColors.bgLo,
    onSurfaceVariant = LightMistColors.muted,
    outline = LightMistColors.lineStrong,
    outlineVariant = LightMistColors.line,
    error = LightMistColors.tail,
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D)
)

private val DarkColorScheme = darkColorScheme(
    primary = DarkMistColors.accent,
    onPrimary = Color(0xFF0A1929),
    primaryContainer = DarkMistColors.activePill,
    onPrimaryContainer = DarkMistColors.activeInk,
    secondary = DarkMistColors.ink,
    onSecondary = DarkMistColors.bg,
    secondaryContainer = Color(0xFF2B313B),
    onSecondaryContainer = DarkMistColors.ink,
    tertiary = DarkMistColors.amber,
    onTertiary = Color(0xFF111317),
    background = DarkMistColors.bg,
    onBackground = DarkMistColors.text,
    surface = DarkMistColors.bgHi,
    onSurface = DarkMistColors.text,
    surfaceVariant = DarkMistColors.bgLo,
    onSurfaceVariant = DarkMistColors.muted,
    outline = DarkMistColors.lineStrong,
    outlineVariant = DarkMistColors.line,
    error = DarkMistColors.tail,
    onError = Color(0xFF1C1F24),
    errorContainer = Color(0xFF5C1E22),
    onErrorContainer = Color(0xFFFFDAD6)
)

/**
 * Resolves system animator duration scale so animations gracefully stop when reduced motion is enabled.
 */
internal fun readAnimatorDurationScale(context: Context): Float {
    return runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        )
    }.getOrDefault(1f)
}

@Composable
fun rememberIsReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        readAnimatorDurationScale(context) <= 0f
    }
}

@Composable
fun LynkCoTheme(
    themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val useDark = when (themeMode) {
        AppThemeMode.SYSTEM -> systemDark
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
    }
    LynkCoTheme(darkTheme = useDark, content = content)
}

@Composable
fun LynkCoTheme(
    darkTheme: Boolean,
    content: @Composable () -> Unit
) {
    val mistColors = if (darkTheme) DarkMistColors else LightMistColors
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    CompositionLocalProvider(LocalMistColors provides mistColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content
        )
    }
}
