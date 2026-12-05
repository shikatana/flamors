package com.flamors.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// Night-vision-friendly red/black tactical palette (minimal scotopic glare)
val PitchBlack = Color(0xFF000000)
val ObsidianBg = Color(0xFF070202)
val ObsidianSurface = Color(0xFF110505)
val ObsidianSurfaceElevated = Color(0xFF1A0808)
val TacticalBorder = Color(0xFF3D1010)

val TacticalRed = Color(0xFFD32F2F)
val CrimsonGlow = Color(0xFFFF1744)
val DeepCrimson = Color(0xFF7F0000)
val DimRedText = Color(0xFFAA5C5C)
val SoftRedText = Color(0xFFE8A5A5)
val BrightRedText = Color(0xFFFFCDD2)
val AmberSignal = Color(0xFFFF8F00)

private val NightVisionColorScheme = darkColorScheme(
    primary = CrimsonGlow,
    onPrimary = PitchBlack,
    primaryContainer = DeepCrimson,
    onPrimaryContainer = BrightRedText,
    secondary = TacticalRed,
    onSecondary = PitchBlack,
    secondaryContainer = ObsidianSurfaceElevated,
    onSecondaryContainer = SoftRedText,
    tertiary = AmberSignal,
    onTertiary = PitchBlack,
    background = PitchBlack,
    onBackground = SoftRedText,
    surface = ObsidianSurface,
    onSurface = SoftRedText,
    surfaceVariant = ObsidianSurfaceElevated,
    onSurfaceVariant = DimRedText,
    outline = TacticalBorder,
    outlineVariant = Color(0xFF280A0A),
    error = Color(0xFFFF5252),
    onError = PitchBlack
)

private val NightVisionTypography = Typography(
    titleLarge = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        letterSpacing = 1.5.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        letterSpacing = 1.0.sp
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        letterSpacing = 0.8.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        letterSpacing = 0.8.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        letterSpacing = 0.6.sp
    )
)

@Composable
fun FlamorsTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NightVisionColorScheme,
        typography = NightVisionTypography,
        content = content
    )
}
