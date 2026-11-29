package com.xjay512.zettashare.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
}

object ZettaColors {
    // Authentic Zapya 7.1.1 palette tokens
    val AccentCoral = Color(0xFFF13370)
    val RoyalBlue = Color(0xFF257AFF)
    val SkyCyan = Color(0xFF16B6FA)
    val RadarIndigo = Color(0xFF465BFC)
    val InkNavy = Color(0xFF071136)

    val SendStart = Color(0xFF3E5BFE)
    val SendEnd = Color(0xFF5674FF)
    val ReceiveStart = Color(0xFF12B2FA)
    val ReceiveEnd = Color(0xFF28CCFF)

    val PhotoGreen = Color(0xFF12C78C)
    val VideoViolet = Color(0xFF7B3DF5)
    val MusicPink = Color(0xFFF13370)
    val AppCyan = Color(0xFF16B6FA)
    val DocAmber = Color(0xFFFFA000)

    // Soft sky-blue card used in Zapya Prepare-to-Transfer permission groups
    val PermCardBgLight = Color(0xFFEAF6FE)
    val PermCardBgDark = Color(0xFF17273C)
    val TransferTrackSlate = Color(0xFF64697E)

    val RadarBgTop = Color(0xFF212B49)
    val RadarBgBottom = Color(0xFF151C32)
    val RadarRingStroke = Color(0xFF42598C)
    val RadarAccentCyan = Color(0xFF16B6FA)

    val LightBg = Color(0xFFF5F6FA)
    val LightCard = Color(0xFFFFFFFF)
    val LightText = Color(0xFF071136)
    val LightMuted = Color(0xFF6E778C)
    val LightTabUnselected = Color(0xFFB3B3B3)
    val LightBorder = Color(0xFFECEEF4)

    val DarkBg = Color(0xFF121212)
    val DarkCard = Color(0xFF1C212E)
    val DarkText = Color(0xFFF3F6FC)
    val DarkMuted = Color(0xFF9BA4B8)
    val DarkBorder = Color(0xFF2A3142)

    val SendGradient = Brush.linearGradient(listOf(SendStart, SendEnd))
    val ReceiveGradient = Brush.linearGradient(listOf(ReceiveStart, ReceiveEnd))
    val RadarPulseGradient = Brush.linearGradient(listOf(RadarIndigo, SkyCyan))
    val FeatureWarmGradient = Brush.linearGradient(listOf(Color(0xFFFFF4DC), Color(0xFFFFE6F0)))
    val FeatureMintGradient = Brush.linearGradient(listOf(Color(0xFF7FFFD0), Color(0xFF62E6FF)))
    val FeatureOrchidGradient = Brush.linearGradient(listOf(Color(0xFF7BE8FF), Color(0xFFC59BFF)))
}

private val ZettaLightScheme = lightColorScheme(
    primary = ZettaColors.RoyalBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE7EEFF),
    onPrimaryContainer = Color(0xFF0B2466),
    secondary = ZettaColors.SkyCyan,
    onSecondary = Color.White,
    secondaryContainer = ZettaColors.PermCardBgLight,
    onSecondaryContainer = Color(0xFF073A57),
    tertiary = ZettaColors.AccentCoral,
    onTertiary = Color.White,
    background = ZettaColors.LightBg,
    onBackground = ZettaColors.LightText,
    surface = ZettaColors.LightCard,
    onSurface = ZettaColors.LightText,
    surfaceVariant = Color(0xFFEEF1F7),
    onSurfaceVariant = ZettaColors.LightMuted,
    outline = ZettaColors.LightBorder,
    error = Color(0xFFE53935),
    errorContainer = Color(0xFFFFECEC),
    onErrorContainer = Color(0xFF7F1D1D),
)

private val ZettaDarkScheme = darkColorScheme(
    primary = Color(0xFF5D98FF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF1D2C52),
    onPrimaryContainer = Color(0xFFDCE6FF),
    secondary = Color(0xFF29C2FF),
    onSecondary = Color(0xFF002536),
    secondaryContainer = ZettaColors.PermCardBgDark,
    onSecondaryContainer = Color(0xFFCDEEFF),
    tertiary = ZettaColors.AccentCoral,
    onTertiary = Color.White,
    background = ZettaColors.DarkBg,
    onBackground = ZettaColors.DarkText,
    surface = ZettaColors.DarkCard,
    onSurface = ZettaColors.DarkText,
    surfaceVariant = Color(0xFF252B3A),
    onSurfaceVariant = ZettaColors.DarkMuted,
    outline = ZettaColors.DarkBorder,
    error = Color(0xFFFF6B6B),
    errorContainer = Color(0xFF471C22),
    onErrorContainer = Color(0xFFFFD8D8),
)

private val ZettaShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
)

@Composable
fun ZettaShareTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val useDark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    MaterialTheme(
        colorScheme = if (useDark) ZettaDarkScheme else ZettaLightScheme,
        shapes = ZettaShapes,
        content = content,
    )
}
