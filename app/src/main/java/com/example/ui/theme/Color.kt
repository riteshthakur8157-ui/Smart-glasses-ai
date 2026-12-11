package com.example.ui.theme

import androidx.compose.ui.graphics.Color
import com.example.ai.HudVisualState

// Monochrome Even G2 Neon-Green Optical Waveguide Palette
val HudNeonGreen = Color(0xFF00FF66)
val HudNeonBright = Color(0xFF9BFFBF)
val HudNeonDim = Color(0xFF00B84A)
val HudNeonMuted = Color(0xFF1F6E3D)
val HudNeonHairline = Color(0x5500FF66)
val HudNeonGlow = Color(0x2E00FF66)

// Dark-Glass Optical Backing Surfaces
val HudVoidBlack = Color(0xFF020704)
val HudGlassDeep = Color(0xCC041008)
val HudGlassCardBg = Color(0xBA05140B)
val HudGlassElevated = Color(0xD9071C10)
val HudGlassChipBg = Color(0x9906190E)
val HudOnNeon = Color(0xFF021A0A)
val HudAlertGreen = Color(0xFF66FF99)

// Explicit AI & Hardware State Indicator Colors
val HudStateListening = Color(0xFF38BDF8) // Blue
val HudStateScanning = Color(0xFF00E5FF)  // Cyan
val HudStateThinking = Color(0xFFFF9800)  // Orange
val HudStateSpeaking = Color(0xFF00FF66)  // Neon Green
val HudStateError = Color(0xFFFF4D4D)     // Red
val HudStateOffline = Color(0xFF8B9890)   // Grey

fun HudVisualState.accentColor(): Color = when (this) {
    HudVisualState.LISTENING -> HudStateListening
    HudVisualState.SCANNING -> HudStateScanning
    HudVisualState.THINKING -> HudStateThinking
    HudVisualState.SPEAKING -> HudStateSpeaking
    HudVisualState.ERROR -> HudStateError
    HudVisualState.OFFLINE -> HudStateOffline
}
