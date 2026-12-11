package com.example.ui.components

import android.content.Context
import android.os.BatteryManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ai.AiCallState
import com.example.ai.EvaHudResponse
import com.example.ai.HudVisualState
import com.example.hardware.SpeechListeningState
import com.example.ui.theme.HudGlassCardBg
import com.example.ui.theme.HudGlassDeep
import com.example.ui.theme.HudGlassElevated
import com.example.ui.theme.HudNeonBright
import com.example.ui.theme.HudNeonDim
import com.example.ui.theme.HudNeonGreen
import com.example.ui.theme.HudNeonHairline
import com.example.ui.theme.HudStateError
import com.example.ui.theme.HudStateThinking
import com.example.ui.theme.accentColor
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * MODE A: GLASSES HUD PREVIEW
 * Real-time optical waveguide simulation (Even G2 style).
 * Shows only essential floating telemetry, status indicators, object labels, and concise AI readouts.
 */
@Composable
fun EvaGlassesHudPreview(
    speechState: SpeechListeningState,
    rmsLevel: Float,
    isOnline: Boolean,
    visualState: HudVisualState,
    aiState: AiCallState,
    lastResponse: EvaHudResponse?,
    statusBanner: String?,
    lastNavigationDestination: String?,
    onToggleCompanionMode: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var clockText by remember { mutableStateOf("") }
    var batteryPct by remember { mutableIntStateOf(100) }

    LaunchedEffect(Unit) {
        val formatter = SimpleDateFormat("HH:mm", Locale.getDefault())
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        while (true) {
            clockText = formatter.format(Date())
            val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            if (pct in 1..100) batteryPct = pct
            delay(15_000L)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("glasses_hud_preview_root")
    ) {
        // Optical Waveguide Guidance Ticks & Corner Brackets
        Canvas(modifier = Modifier.fillMaxSize()) {
            val tick = size.minDimension * 0.05f
            val inset = 18f
            val color = HudNeonGreen.copy(alpha = 0.35f)
            val stroke = 2f

            drawLine(color, Offset(inset, inset), Offset(inset + tick, inset), stroke)
            drawLine(color, Offset(inset, inset), Offset(inset, inset + tick), stroke)
            drawLine(color, Offset(size.width - inset, inset), Offset(size.width - inset - tick, inset), stroke)
            drawLine(color, Offset(size.width - inset, inset), Offset(size.width - inset, inset + tick), stroke)
            drawLine(color, Offset(inset, size.height - inset), Offset(inset + tick, size.height - inset), stroke)
            drawLine(color, Offset(inset, size.height - inset), Offset(inset, size.height - inset - tick), stroke)
            drawLine(color, Offset(size.width - inset, size.height - inset), Offset(size.width - inset - tick, size.height - inset), stroke)
            drawLine(color, Offset(size.width - inset, size.height - inset), Offset(size.width - inset, size.height - inset - tick), stroke)
        }

        // Top Floating Telemetry Bar (Minimalist HUD style)
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(HudGlassDeep.copy(alpha = 0.85f))
                    .border(1.dp, HudNeonHairline, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(visualState.accentColor())
                )
                Text(
                    text = "EVA ● ${visualState.label}",
                    style = MaterialTheme.typography.labelLarge,
                    color = HudNeonGreen
                )
                Text("·", color = HudNeonDim)
                Text(clockText, style = MaterialTheme.typography.labelMedium, color = HudNeonBright)
                Text("·", color = HudNeonDim)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.BatteryStd, null, tint = HudNeonDim, modifier = Modifier.size(13.dp))
                    Text("$batteryPct%", style = MaterialTheme.typography.labelSmall, color = HudNeonDim)
                }

                Spacer(modifier = Modifier.width(4.dp))

                HudActionChip(
                    label = "COMPANION",
                    icon = Icons.Filled.Visibility,
                    onClick = onToggleCompanionMode,
                    testTagName = "hud_switch_to_companion"
                )

                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.size(36.dp).testTag("hud_preview_settings")
                ) {
                    Icon(Icons.Filled.Settings, "Settings", tint = HudNeonGreen, modifier = Modifier.size(16.dp))
                }
            }

            AnimatedVisibility(
                visible = !statusBanner.isNullOrBlank(),
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                if (!statusBanner.isNullOrBlank()) {
                    Text(
                        text = "▸ $statusBanner",
                        style = MaterialTheme.typography.labelSmall,
                        color = HudNeonBright,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(HudGlassElevated)
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
        }

        // Center Floating Target Lock / Object Label if detected
        if (lastResponse?.boundingBox != null && !lastResponse.objectLabel.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(bottom = 120.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(HudGlassElevated.copy(alpha = 0.9f))
                    .border(1.5.dp, HudNeonGreen, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    text = "OBJECT DETECTED // ${lastResponse.objectLabel!!.uppercase()}",
                    style = MaterialTheme.typography.labelLarge,
                    color = HudNeonGreen
                )
            }
        }

        // Navigation floating indicator if active
        if (!lastNavigationDestination.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(start = 16.dp, top = 64.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(HudGlassDeep)
                    .border(1.dp, HudNeonGreen.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(Icons.Filled.Navigation, null, tint = HudNeonGreen, modifier = Modifier.size(14.dp))
                Text(
                    text = "NAV: ${lastNavigationDestination.uppercase()}",
                    style = MaterialTheme.typography.labelSmall,
                    color = HudNeonGreen
                )
            }
        }

        // Bottom Floating AI Response Readout (Minimalist HUD style)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 36.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            when (aiState) {
                is AiCallState.Loading -> {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(HudGlassDeep)
                            .border(1.dp, HudStateThinking, RoundedCornerShape(10.dp))
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = aiState.statusLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = HudStateThinking
                        )
                    }
                }
                is AiCallState.Error -> {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(HudGlassDeep)
                            .border(1.dp, HudStateError, RoundedCornerShape(10.dp))
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = "HUD ALERT: ${aiState.message}",
                            style = MaterialTheme.typography.labelMedium,
                            color = HudStateError
                        )
                    }
                }
                else -> {
                    if (lastResponse != null) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(HudGlassCardBg.copy(alpha = 0.92f))
                                .border(1.2.dp, HudNeonGreen.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = lastResponse.hudTitle.uppercase(),
                                style = MaterialTheme.typography.titleSmall,
                                color = HudNeonGreen
                            )
                            for (line in lastResponse.hudLines.take(3)) {
                                Text(
                                    text = "▸ $line",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = HudNeonBright,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (lastResponse.spokenReply.isNotBlank()) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "“${lastResponse.spokenReply}”",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = HudNeonDim
                                )
                            }
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(HudGlassDeep.copy(alpha = 0.7f))
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.hud_wake_standby),
                                style = MaterialTheme.typography.labelMedium,
                                color = HudNeonDim
                            )
                        }
                    }
                }
            }
        }
    }
}
