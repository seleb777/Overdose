package com.overdose.player.ui.theme

import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.overdose.player.R

val Graphite = Color(0xFF040E20)
val Raised = Color(0xFF223149)
val Ink = Color(0xFFF6FCFF)
val Subtle = Color(0xFFB3C5DB)
val Muted = Color(0xFF96A8BF)
val Ice = Color(0xFF76E3FF)
val Danger = Color(0xFFFF968E)
val Accent: Color @Composable get() = MaterialTheme.colorScheme.primary
val Panel: Color @Composable get() = MaterialTheme.colorScheme.surface

private val TitleFace = FontFamily(Font(R.font.unbounded_medium, FontWeight.Medium))
private val BodyFace = FontFamily(Font(R.font.manrope_medium, FontWeight.Medium))
val Display = TextStyle(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Medium,
    letterSpacing = (-1).sp, fontFamily = TitleFace)
val Heading = Display.copy(fontSize = 18.sp, lineHeight = 26.sp, letterSpacing = (-.5).sp)
val Figures = TextStyle(fontSize = 13.sp, fontFamily = BodyFace, fontFeatureSettings = "tnum")
private val TideType = Typography().let {
    it.copy(bodyLarge = it.bodyLarge.copy(fontFamily = BodyFace),
        bodyMedium = it.bodyMedium.copy(fontFamily = BodyFace),
        labelLarge = it.labelLarge.copy(fontFamily = BodyFace))
}

@Composable
fun OverdoseTheme(amoled: Boolean = false, accent: Color = Ice, content: @Composable () -> Unit) {
    val base = if (amoled) Color.Black else Graphite
    val panel = if (amoled) Color.Black else Color(0xFF0B192F)
    val colors = darkColorScheme(
        primary = accent, onPrimary = Graphite, primaryContainer = Raised, onPrimaryContainer = Ink,
        secondary = accent, onSecondary = Graphite, secondaryContainer = Raised,
        onSecondaryContainer = Ink, background = base, onBackground = Ink,
        surface = panel, surfaceContainer = panel, surfaceContainerHigh = panel,
        surfaceVariant = Raised, onSurface = Ink, onSurfaceVariant = Subtle, error = Danger,
        outline = Muted, outlineVariant = Raised, surfaceTint = Color.Transparent
    )
    MaterialTheme(colorScheme = colors, typography = TideType, content = content)
}
