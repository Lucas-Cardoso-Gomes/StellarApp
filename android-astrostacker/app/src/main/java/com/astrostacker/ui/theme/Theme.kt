package com.astrostacker.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkAstroColors = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF06131F),
    secondary = Color(0xFF818CF8),
    onSecondary = Color(0xFF0A0F1F),
    background = Color(0xFF05070C),
    onBackground = Color(0xFFE2E8F0),
    surface = Color(0xFF0E1420),
    onSurface = Color(0xFFE2E8F0),
    surfaceVariant = Color(0xFF172133),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF283548),
    error = Color(0xFFEF4444),
    onError = Color.White
)

// Red Night Vision preserves scotopic dark adaptation (strictly red-channel emission)
private val RedNightVisionColors = darkColorScheme(
    primary = Color(0xFFFF2A2A),
    onPrimary = Color(0xFF000000),
    secondary = Color(0xFFB71C1C),
    onSecondary = Color(0xFF000000),
    background = Color(0xFF000000),
    onBackground = Color(0xFFFF4040),
    surface = Color(0xFF140000),
    onSurface = Color(0xFFFF4545),
    surfaceVariant = Color(0xFF220000),
    onSurfaceVariant = Color(0xFFCC3333),
    outline = Color(0xFF4A0808),
    error = Color(0xFFFF5252),
    onError = Color.Black
)

@Composable
fun AstroStackerTheme(
    redNightVision: Boolean,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (redNightVision) RedNightVisionColors else DarkAstroColors,
        content = content
    )
}
