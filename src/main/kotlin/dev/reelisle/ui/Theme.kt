package dev.reelisle.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Brand colour: coral #F4513C (双帧映屿 logo, finalised 2026-12-14,
 * replacing the old teal #0E7C86). Filled surfaces use a deepened
 * variant so white text keeps >= 4.5:1 contrast; text/icon accents use
 * a brightened variant on dark and a deepened one on light.
 *
 * The palette is snapshot state: the top-level colour vals below read
 * it, so composables that touched them recompose on theme switch
 * without threading a palette object through the whole UI.
 */
data class Palette(
    val dark: Boolean,
    val brand: Color,
    val brandBright: Color,
    val brandSoft: Color,
    val ink: Color,
    val panel: Color,
    val panel2: Color,
    val panel3: Color,
    val line: Color,
    val muted: Color,
    val faint: Color,
    val warning: Color,
)

val DarkPalette = Palette(
    dark = true,
    brand = Color(0xFFD93A26),
    brandBright = Color(0xFFFF8A75),
    brandSoft = Color(0xFF4A1F18),
    ink = Color(0xFF161111),
    panel = Color(0xFF1E1818),
    panel2 = Color(0xFF282020),
    panel3 = Color(0xFF332828),
    line = Color(0xFF453636),
    muted = Color(0xFFC9B8B4),
    faint = Color(0xFFA8948F),
    warning = Color(0xFFF2C94C),
)

val LightPalette = Palette(
    dark = false,
    brand = Color(0xFFC93A26),
    brandBright = Color(0xFFBE3520),
    brandSoft = Color(0xFFFDECE8),
    ink = Color(0xFFFFFFFF),
    panel = Color(0xFFFFFFFF),
    panel2 = Color(0xFFF5F4F3),
    panel3 = Color(0xFFECE8E6),
    line = Color(0xFFE3DDDA),
    muted = Color(0xFF5C5350),
    faint = Color(0xFF6E625D),
    warning = Color(0xFF9A6B00),
)

object ThemeState {
    var palette by mutableStateOf(LightPalette)
    val isDark: Boolean get() = palette.dark
}

val Brand: Color get() = ThemeState.palette.brand
val BrandBright: Color get() = ThemeState.palette.brandBright
val BrandSoft: Color get() = ThemeState.palette.brandSoft
val Ink: Color get() = ThemeState.palette.ink
val Panel: Color get() = ThemeState.palette.panel
val Panel2: Color get() = ThemeState.palette.panel2
val Panel3: Color get() = ThemeState.palette.panel3
val Line: Color get() = ThemeState.palette.line
val Muted: Color get() = ThemeState.palette.muted
val Faint: Color get() = ThemeState.palette.faint
val Warning: Color get() = ThemeState.palette.warning

// Semantic colour: primary is neutral ink (filled buttons / switches /
    // sliders / progress), coral is reserved for brand + selection accents,
    // error alone signals danger. Previously primary == coral == error-ish,
    // so every action looked dangerous and danger looked ordinary.
private val DarkScheme = darkColorScheme(
    primary = Color(0xFFF3E9E6),
    onPrimary = Color(0xFF241B19),
    primaryContainer = Color(0xFF4A1F18),
    onPrimaryContainer = Color(0xFFFFD9D2),
    secondary = Color(0xFFC9A79E),
    background = DarkPalette.ink,
    onBackground = Color(0xFFF3E9E6),
    surface = DarkPalette.panel,
    onSurface = Color(0xFFF3E9E6),
    surfaceVariant = DarkPalette.panel2,
    onSurfaceVariant = DarkPalette.muted,
    outline = DarkPalette.line,
    outlineVariant = DarkPalette.line,
    error = Color(0xFFFF8A7A),
)

private val LightScheme = lightColorScheme(
    primary = Color(0xFF2B1D1A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFBE3DE),
    onPrimaryContainer = Color(0xFF5C160C),
    secondary = Color(0xFF7A5A52),
    background = LightPalette.ink,
    onBackground = Color(0xFF241B19),
    surface = LightPalette.panel,
    onSurface = Color(0xFF2B1D1A),
    surfaceVariant = LightPalette.panel2,
    onSurfaceVariant = LightPalette.muted,
    outline = LightPalette.line,
    outlineVariant = LightPalette.line,
    error = Color(0xFFB3261E),
)

@Composable
fun ReelIsleTheme(content: @Composable () -> Unit) {
    val dark = when (UiPrefs.themeMode) {
        ThemeMode.Dark -> true
        ThemeMode.Light -> false
        ThemeMode.System -> isSystemInDarkTheme()
    }
    ThemeState.palette = if (dark) DarkPalette else LightPalette
    MaterialTheme(
        colorScheme = if (dark) DarkScheme else LightScheme,
        typography = Typography(
            headlineSmall = TextStyle(fontFamily = FontFamily.Default, fontWeight = FontWeight.SemiBold, fontSize = 22.sp),
            titleMedium = TextStyle(fontFamily = FontFamily.Default, fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
            titleSmall = TextStyle(fontFamily = FontFamily.Default, fontWeight = FontWeight.SemiBold, fontSize = 13.sp),
            bodyMedium = TextStyle(fontFamily = FontFamily.Default, fontSize = 13.sp, lineHeight = 18.sp),
            bodySmall = TextStyle(fontFamily = FontFamily.Default, fontSize = 12.sp, lineHeight = 16.sp),
            labelMedium = TextStyle(fontFamily = FontFamily.Default, fontWeight = FontWeight.Medium, fontSize = 12.sp),
            labelSmall = TextStyle(fontFamily = FontFamily.Default, fontSize = 11.sp),
        ),
        content = content,
    )
}

/** User colour labels: data semantics, unchanged by the brand recolour. */
val ColorLabels: List<Pair<String, Color>> = listOf(
    "red" to Color(0xFFE5484D),
    "orange" to Color(0xFFF08A24),
    "yellow" to Color(0xFFF2C94C),
    "green" to Color(0xFF4CAF7D),
    "blue" to Color(0xFF4A90D9),
    "purple" to Color(0xFF9B6DD6),
    "gray" to Color(0xFF8A9499),
)

fun colorLabelColor(name: String?): Color? = ColorLabels.firstOrNull { it.first == name }?.second


fun colorLabelName(name: String): String = when (name) {
    "red" -> "红"; "orange" -> "橙"; "yellow" -> "黄"; "green" -> "绿"
    "blue" -> "蓝"; "purple" -> "紫"; "gray" -> "灰"; else -> name
}
