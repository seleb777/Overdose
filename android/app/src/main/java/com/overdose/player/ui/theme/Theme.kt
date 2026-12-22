package com.overdose.player.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val ObsidianBg = Color(0xFF0A0C10)
val SurfaceCard = Color(0xFF131720)
val SurfaceElevated = Color(0xFF1C2230)
val TextPrimary = Color(0xFFF5F7FA)
val TextSecondary = Color(0xFF94A3B8)
val AccentMint = Color(0xFF1ED760)
val AccentCyan = Color(0xFF38BDF8)
val AccentViolet = Color(0xFFA855F7)
val DangerRed = Color(0xFFF43F5E)

private val OverdoseDarkColors = darkColorScheme(
    primary = AccentMint,
    onPrimary = Color(0xFF04120A),
    secondary = AccentCyan,
    onSecondary = Color(0xFF03131A),
    tertiary = AccentViolet,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = SurfaceCard,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceElevated,
    onSurfaceVariant = TextSecondary
)

@Composable
fun OverdoseTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = OverdoseDarkColors,
        content = content
    )
}
