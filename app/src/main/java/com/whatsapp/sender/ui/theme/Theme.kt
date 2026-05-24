package com.whatsapp.sender.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkScheme = darkColorScheme(
    primary = WaGreen,
    onPrimary = Color.Black,
    primaryContainer = WaGreenDark,
    onPrimaryContainer = Color.White,
    secondary = WaBlue,
    background = NeutralBgDark,
    onBackground = NeutralTextDark,
    surface = NeutralSurfaceDark,
    onSurface = NeutralTextDark,
    surfaceVariant = NeutralCardDark,
    onSurfaceVariant = NeutralTextDark,
    outline = NeutralBorderDark,
    error = StatusFailed,
)

private val LightScheme = lightColorScheme(
    primary = WaGreenDark,
    onPrimary = Color.White,
    primaryContainer = WaGreen,
    onPrimaryContainer = Color.Black,
    secondary = WaBlue,
    background = NeutralBgLight,
    onBackground = NeutralTextLight,
    surface = NeutralSurfaceLight,
    onSurface = NeutralTextLight,
    surfaceVariant = NeutralCardLight,
    onSurfaceVariant = NeutralTextLight,
    error = StatusFailed,
)

@Composable
fun WhatsAppSenderTheme(
    useDark: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (useDark) DarkScheme else LightScheme,
        typography = AppTypography,
        content = content,
    )
}
