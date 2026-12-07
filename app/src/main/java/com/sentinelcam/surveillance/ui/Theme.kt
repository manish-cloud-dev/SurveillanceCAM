package com.sentinelcam.surveillance.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val SentinelDarkColors = darkColorScheme(
    primary = Color(0xFF00E5FF),
    onPrimary = Color(0xFF001F24),
    primaryContainer = Color(0xFF004F58),
    onPrimaryContainer = Color(0xFF97F0FF),
    secondary = Color(0xFF38BDF8),
    onSecondary = Color(0xFF001E2E),
    background = Color(0xFF0A0E14),
    onBackground = Color(0xFFE6EDF3),
    surface = Color(0xFF161B22),
    onSurface = Color(0xFFE6EDF3),
    surfaceVariant = Color(0xFF21262D),
    onSurfaceVariant = Color(0xFF8B949E),
    error = Color(0xFFFF453A),
    onError = Color(0xFF2B0002),
    outline = Color(0xFF30363D)
)

@Composable
fun SentinelCamTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SentinelDarkColors,
        content = content
    )
}
