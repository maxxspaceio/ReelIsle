package dev.reelisle.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val Brand = Color(0xFF0E7C86)
val BrandBright = Color(0xFF2FB3BE)
val Ink = Color(0xFF0B1114)
val Panel = Color(0xFF121A1E)
val Panel2 = Color(0xFF182227)
val Panel3 = Color(0xFF1F2C33)
val Line = Color(0xFF26363E)
val Muted = Color(0xFF93A7AF)
val Faint = Color(0xFF647A83)

private val DarkScheme = darkColorScheme(
    primary = BrandBright,
    onPrimary = Color(0xFF04282C),
    primaryContainer = Color(0xFF0E3A40),
    onPrimaryContainer = Color(0xFFBDEEF2),
    secondary = Color(0xFF8FB8BE),
    background = Ink,
    onBackground = Color(0xFFE6EEF0),
    surface = Panel,
    onSurface = Color(0xFFE6EEF0),
    surfaceVariant = Panel2,
    onSurfaceVariant = Muted,
    outline = Line,
    outlineVariant = Line,
    error = Color(0xFFFF8A7A),
)

@Composable
fun ReelIsleTheme(content: @Composable () -> Unit) {
    // Dark-first: the library is a viewing surface, photos read best on near-black.
    val scheme = DarkScheme
    MaterialTheme(
        colorScheme = scheme,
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
