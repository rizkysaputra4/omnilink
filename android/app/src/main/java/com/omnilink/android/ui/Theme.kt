package com.omnilink.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * OmniLink design tokens. Shared visual language with the Windows host app:
 * deep neutral surfaces, a single periwinkle accent and semantic status colors.
 */
object Omni {
    val Bg = Color(0xFF0B0D12)
    val Panel = Color(0xFF0F1218)
    val Card = Color(0xFF151921)
    val CardHi = Color(0xFF1C212C)
    val Border = Color(0xFF242A37)
    val BorderHi = Color(0xFF343C4E)
    val TermBg = Color(0xFF08090D)

    val Text = Color(0xFFE6E9F0)
    val TermText = Color(0xFFD4D9E2)
    val Muted = Color(0xFF8B93A7)
    val Subtle = Color(0xFF5C6478)

    val Accent = Color(0xFF7C8CFF)
    val OnAccent = Color(0xFF0C0E18)
    val Success = Color(0xFF34D399)
    val Warning = Color(0xFFFBBF24)
    val Danger = Color(0xFFF87171)
}

private val OmniColors = darkColorScheme(
    primary = Omni.Accent,
    onPrimary = Omni.OnAccent,
    secondary = Omni.Accent,
    background = Omni.Bg,
    onBackground = Omni.Text,
    surface = Omni.Card,
    onSurface = Omni.Text,
    surfaceVariant = Omni.CardHi,
    onSurfaceVariant = Omni.Muted,
    surfaceContainer = Omni.Card,
    surfaceContainerHigh = Omni.CardHi,
    outline = Omni.Border,
    outlineVariant = Omni.Border,
    error = Omni.Danger,
)

private val OmniTypography = Typography(
    headlineSmall = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp),
)

@Composable
fun OmniTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = OmniColors, typography = OmniTypography, content = content)
}
