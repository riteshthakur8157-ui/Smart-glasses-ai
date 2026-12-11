package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val EvaHudColorScheme = darkColorScheme(
    primary = HudNeonGreen,
    onPrimary = HudOnNeon,
    primaryContainer = HudGlassElevated,
    onPrimaryContainer = HudNeonGreen,
    secondary = HudNeonDim,
    onSecondary = HudOnNeon,
    secondaryContainer = HudGlassChipBg,
    onSecondaryContainer = HudNeonBright,
    tertiary = HudNeonBright,
    onTertiary = HudOnNeon,
    background = HudVoidBlack,
    onBackground = HudNeonGreen,
    surface = HudGlassDeep,
    onSurface = HudNeonGreen,
    surfaceVariant = HudGlassCardBg,
    onSurfaceVariant = HudNeonDim,
    outline = HudNeonHairline,
    outlineVariant = HudNeonMuted,
    error = HudAlertGreen,
    onError = HudOnNeon,
    errorContainer = HudGlassElevated,
    onErrorContainer = HudNeonBright
)

val EvaHudShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun EvaHudTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = EvaHudColorScheme,
        typography = EvaHudTypography,
        shapes = EvaHudShapes,
        content = content
    )
}
