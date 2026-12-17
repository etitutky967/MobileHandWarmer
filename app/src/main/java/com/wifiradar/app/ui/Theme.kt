package com.wifiradar.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object WrColors {
    val Bg = Color(0xFF0B0D10)
    val Tile = Color(0xFF15181D)
    val TileBorder = Color(0xFF232830)
    val TextPrimary = Color(0xFFF2F4F7)
    val TextSecondary = Color(0xFF8A93A3)
    val Accent = Color(0xFFB8F35A)
    val Warn = Color(0xFFFFB547)
    val Danger = Color(0xFFFF5C5C)
    val Info = Color(0xFF5AC8FA)
}

private val WrDarkScheme = darkColorScheme(
    primary = WrColors.Accent,
    onPrimary = WrColors.Bg,
    secondary = WrColors.Info,
    onSecondary = WrColors.Bg,
    background = WrColors.Bg,
    onBackground = WrColors.TextPrimary,
    surface = WrColors.Tile,
    onSurface = WrColors.TextPrimary,
    surfaceVariant = WrColors.Tile,
    onSurfaceVariant = WrColors.TextSecondary,
    outline = WrColors.TileBorder,
    outlineVariant = WrColors.TileBorder,
    error = WrColors.Danger,
    onError = WrColors.Bg,
)

@Composable
fun WifiRadarTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = WrDarkScheme, content = content)
}
