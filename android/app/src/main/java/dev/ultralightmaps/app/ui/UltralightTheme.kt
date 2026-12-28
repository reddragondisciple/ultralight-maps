package dev.ultralightmaps.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Палитра приложения. Дневная — светлые карточки; ночная (астрономический красный режим) —
 * почти чёрный фон и красноватые акценты, чтобы не сбивать адаптацию глаз.
 */
data class AppPalette(
    val night: Boolean,
    val card: Color,
    val textSecondary: Color,
    val link: Color,
    val positive: Color,
    val negative: Color,
    val warning: Color,
    val bodyText: Color,
    val mapBackground: Color,
    val offTrackBg: Color,
    val progressTrack: Color,
    val horizon: Color,
    val horizonGrid: Color,
    val recording: Color,
    val startGreen: Color,
    val sunColor: Color,
    val moonColor: Color,
    val mwColor: Color,
)

val DayPalette = AppPalette(
    night = false,
    card = Color(0xF2FFFFFF),
    textSecondary = Color(0xFF5B6259),
    link = Color(0xFF2F4A7A),
    positive = Color(0xFF1F5B3A),
    negative = Color(0xFF8B1E1E),
    warning = Color(0xFF8A5A00),
    bodyText = Color(0xFF1F2A22),
    mapBackground = Color(0xFFE9ECE2),
    offTrackBg = Color(0xFFFDE7E7),
    progressTrack = Color(0xFFD9D6CE),
    horizon = Color(0xFF6B5B45),
    horizonGrid = Color(0x556B5B45),
    recording = Color(0xFFB3261E),
    startGreen = Color(0xFF1B6E3A),
    sunColor = Color(0xFFE08A00),
    moonColor = Color(0xFF7C8A99),
    mwColor = Color(0xFF6A4C93),
)

val NightPalette = AppPalette(
    night = true,
    card = Color(0xF2100808),
    textSecondary = Color(0xFFB07A6E),
    link = Color(0xFFE09070),
    positive = Color(0xFFE8A468),
    negative = Color(0xFFFF7060),
    warning = Color(0xFFF0A050),
    bodyText = Color(0xFFE8B8A8),
    mapBackground = Color(0xFF0C0707),
    offTrackBg = Color(0xFF3A1412),
    progressTrack = Color(0xFF3A2220),
    horizon = Color(0xFFA87860),
    horizonGrid = Color(0x55A87860),
    recording = Color(0xFFFF6B5E),
    startGreen = Color(0xFFE8A468),
    sunColor = Color(0xFFFF7A50),
    moonColor = Color(0xFFD5DCE4),
    mwColor = Color(0xFFD07080),
)

val LocalAppPalette = staticCompositionLocalOf { DayPalette }

private val LightColors = lightColorScheme(
    primary = Color(0xFF2F6B4F),
    onPrimary = Color.White,
    background = Color(0xFFF4F1EA),
    onBackground = Color(0xFF1F241E),
    surface = Color(0xFFF4F1EA),
    onSurface = Color(0xFF1F241E),
)

private val NightColors = darkColorScheme(
    primary = Color(0xFFD96A5A),
    onPrimary = Color(0xFF1A0B08),
    primaryContainer = Color(0xFF4A1F1A),
    onPrimaryContainer = Color(0xFFFFD0C4),
    background = Color(0xFF0C0707),
    onBackground = Color(0xFFE8B8A8),
    surface = Color(0xFF120B0A),
    onSurface = Color(0xFFE8B8A8),
    surfaceVariant = Color(0xFF2A1816),
    onSurfaceVariant = Color(0xFFD0A090),
    outline = Color(0xFF8A5A50),
)

@Composable
fun UltralightTheme(night: Boolean = false, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalAppPalette provides if (night) NightPalette else DayPalette) {
        MaterialTheme(colorScheme = if (night) NightColors else LightColors, content = content)
    }
}
