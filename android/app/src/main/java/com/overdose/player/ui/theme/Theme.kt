package com.overdose.player.ui.theme

import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val Graphite = Color(0xFF0B0D11)
val Panel = Color(0xFF15191F)
val Raised = Color(0xFF242931)
val Ink = Color(0xFFF3F5F8)
val Subtle = Color(0xFFAFBAC8)
val Muted = Color(0xFF909CAC)
val Ice = Color(0xFF81DCFF)
val Danger = Color(0xFFFF968E)
val Accent: Color @Composable get() = MaterialTheme.colorScheme.primary

val Display = TextStyle(fontSize = 36.sp, lineHeight = 40.sp, fontWeight = FontWeight.Medium,
    letterSpacing = (-1).sp, fontFamily = FontFamily.SansSerif)
val Heading = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Medium)
val Figures = TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum")

@Composable
fun OverdoseTheme(amoled: Boolean = false, accent: Color = Ice, content: @Composable () -> Unit) {
    val colors = darkColorScheme(
        primary = accent, onPrimary = Graphite, primaryContainer = Raised, onPrimaryContainer = Ink,
        secondary = accent, onSecondary = Graphite, secondaryContainer = Raised,
        onSecondaryContainer = Ink, background = if (amoled) Color.Black else Graphite,
        onBackground = Ink, surface = Panel, surfaceContainer = Panel, surfaceContainerHigh = Raised,
        surfaceVariant = Raised, onSurface = Ink, onSurfaceVariant = Subtle, error = Danger,
        outline = Muted, outlineVariant = Raised, surfaceTint = Color.Transparent
    )
    MaterialTheme(colorScheme = colors, content = content)
}
