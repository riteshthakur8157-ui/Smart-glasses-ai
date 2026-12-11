package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val EvaGlassesColorScheme = darkColorScheme(
    primary = EvaNeonGreen,
    onPrimary = GlassesBlack,
    primaryContainer = EvaNeonGreenSoft,
    onPrimaryContainer = EvaNeonGreen,
    secondary = EvaNeonGreenDim,
    onSecondary = GlassesBlack,
    background = GlassesBlack,
    onBackground = EvaTextPrimary,
    surface = GlassesSurface,
    onSurface = EvaTextPrimary,
    surfaceVariant = GlassesSurfaceElevated,
    onSurfaceVariant = EvaTextSecondary,
    outline = EvaBorderSubtle,
    error = EvaSafetyRed,
    onError = GlassesBlack
)

@Composable
fun EvaHudTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = EvaGlassesColorScheme,
        typography = EvaHudTypography,
        content = content
    )
}
