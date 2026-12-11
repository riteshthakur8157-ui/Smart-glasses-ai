package com.example.ui.components

import android.content.Context
import android.os.BatteryManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ai.AiCallState
import com.example.ai.EvaHudResponse
import com.example.ai.HudMode
import com.example.ai.NormalizedBoundingBox
import com.example.hardware.SpeechListeningState
import com.example.ui.theme.HudGlassCardBg
import com.example.ui.theme.HudGlassChipBg
import com.example.ui.theme.HudGlassDeep
import com.example.ui.theme.HudGlassElevated
import com.example.ui.theme.HudNeonBright
import com.example.ui.theme.HudNeonDim
import com.example.ui.theme.HudNeonGlow
import com.example.ui.theme.HudNeonGreen
import com.example.ui.theme.HudNeonHairline
import com.example.ui.theme.HudOnNeon
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Even G2 monochrome dark-glass container with hairline #00FF66 border and optical corner brackets.
 */
@Composable
fun HudGlassPanel(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    cornerRadius: Dp = 12.dp,
    contentPadding: PaddingValues = PaddingValues(14.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val borderColor = if (highlighted) HudNeonGreen else HudNeonHairline
    val bgColor = if (highlighted) HudGlassElevated else HudGlassCardBg

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius))
            .background(bgColor)
            .border(
                width = if (highlighted) 1.5.dp else 1.dp,
                color = borderColor,
                shape = RoundedCornerShape(cornerRadius)
            )
            .drawBehind {
                val bracket = 12.dp.toPx()
                val stroke = 2.dp.toPx()
                val accent = HudNeonGreen.copy(alpha = if (highlighted) 0.95f else 0.65f)
                // Top-left & bottom-right optical accents
                drawLine(accent, Offset(0f, bracket), Offset(0f, 0f), stroke)
                drawLine(accent, Offset(0f, 0f), Offset(bracket, 0f), stroke)
                drawLine(accent, Offset(size.width - bracket, size.height), Offset(size.width, size.height), stroke)
                drawLine(accent, Offset(size.width, size.height - bracket), Offset(size.width, size.height), stroke)
            }
            .padding(contentPadding),
        content = content
    )
}

@Composable
fun HudActionChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    selected: Boolean = false,
    testTagName: String = ""
) {
    val bg = if (selected) HudNeonGreen else HudGlassChipBg
    val fg = if (selected) HudOnNeon else HudNeonGreen
    val border = if (selected) HudNeonGreen else HudNeonHairline

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = bg,
        border = BorderStroke(1.dp, border),
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .then(if (testTagName.isNotEmpty()) Modifier.testTag(testTagName) else Modifier)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Top optical telemetry strip respecting status bar insets.
 */
@Composable
fun HudTopTelemetryBar(
    speechState: SpeechListeningState,
    rmsLevel: Float,
    isRecording: Boolean,
    recordingSeconds: Int,
    ttsEnabled: Boolean,
    wakePulseActive: Boolean,
    isOnline: Boolean,
    hasMicPermission: Boolean,
    onToggleTts: () -> Unit,
    onToggleWakeListening: () -> Unit,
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

    val pulseTransition = rememberInfiniteTransition(label = "hudPulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "pulseAlpha"
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Left: Brand + Clock + Battery
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(HudGlassDeep)
                .border(1.dp, HudNeonHairline, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.hud_brand_title),
                style = MaterialTheme.typography.labelLarge,
                color = HudNeonGreen
            )
            Text(
                text = "·",
                style = MaterialTheme.typography.labelMedium,
                color = HudNeonDim
            )
            Text(
                text = clockText,
                style = MaterialTheme.typography.labelMedium,
                color = HudNeonBright
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.BatteryStd,
                    contentDescription = null,
                    tint = HudNeonDim,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = "$batteryPct%",
                    style = MaterialTheme.typography.labelSmall,
                    color = HudNeonDim
                )
            }
        }

        // Right: Wake-Word status pill + Recording badge + TTS toggle
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (!isOnline) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(HudGlassElevated)
                        .border(1.dp, HudNeonDim, RoundedCornerShape(10.dp))
                        .testTag("offline_status_badge")
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "OFFLINE",
                        style = MaterialTheme.typography.labelSmall,
                        color = HudNeonBright
                    )
                }
            }

            if (isRecording) {
                val mins = recordingSeconds / 60
                val secs = recordingSeconds % 60
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(HudGlassElevated)
                        .border(1.dp, HudNeonGreen, RoundedCornerShape(10.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.FiberManualRecord,
                        contentDescription = null,
                        tint = HudNeonGreen.copy(alpha = pulseAlpha),
                        modifier = Modifier.size(12.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = String.format(Locale.US, "REC %02d:%02d", mins, secs),
                        style = MaterialTheme.typography.labelSmall,
                        color = HudNeonGreen
                    )
                }
            }

            val wakeLabel = when {
                !hasMicPermission -> "MIC DENIED"
                wakePulseActive -> stringResource(R.string.hud_wake_listening)
                speechState == SpeechListeningState.DIRECT_COMMAND ||
                    speechState == SpeechListeningState.WAKE_ARMED -> stringResource(R.string.hud_wake_listening)
                speechState == SpeechListeningState.STANDBY_WAKE -> stringResource(R.string.hud_wake_standby)
                else -> stringResource(R.string.hud_wake_muted)
            }
            val activeMic = hasMicPermission && (
                speechState == SpeechListeningState.STANDBY_WAKE ||
                    speechState == SpeechListeningState.WAKE_ARMED ||
                    speechState == SpeechListeningState.DIRECT_COMMAND
                )

            Row(
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (wakePulseActive) HudNeonGlow else HudGlassDeep)
                    .border(
                        width = if (wakePulseActive) 1.5.dp else 1.dp,
                        color = if (activeMic) HudNeonGreen else HudNeonHairline,
                        shape = RoundedCornerShape(10.dp)
                    )
                    .clickable(onClick = onToggleWakeListening)
                    .testTag("wake_word_toggle")
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = if (activeMic) Icons.Filled.Mic else Icons.Filled.MicOff,
                    contentDescription = stringResource(R.string.cd_mic_toggle),
                    tint = if (activeMic) HudNeonGreen else HudNeonDim,
                    modifier = Modifier.size(15.dp)
                )
                if (activeMic) {
                    MiniWaveformBars(level = rmsLevel.coerceAtLeast(0.15f))
                }
                Text(
                    text = wakeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (activeMic) HudNeonGreen else HudNeonDim,
                    maxLines = 1
                )
            }

            IconButton(
                onClick = onToggleTts,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(HudGlassDeep)
                    .border(1.dp, HudNeonHairline, RoundedCornerShape(10.dp))
                    .testTag("tts_toggle_button")
            ) {
                Icon(
                    imageVector = if (ttsEnabled) Icons.Filled.VolumeUp else Icons.Filled.VolumeOff,
                    contentDescription = stringResource(R.string.cd_tts_toggle),
                    tint = if (ttsEnabled) HudNeonGreen else HudNeonDim,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun MiniWaveformBars(level: Float) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val heights = listOf(
            (4 + 8 * level).dp,
            (6 + 10 * level).dp,
            (4 + 7 * level).dp
        )
        heights.forEach { barH ->
            Box(
                modifier = Modifier
                    .width(2.5.dp)
                    .height(barH)
                    .background(HudNeonGreen, RoundedCornerShape(2.dp))
            )
        }
    }
}

/**
 * Full-screen AR bounding box projection over live camera feed using normalized [ymin, xmin, ymax, xmax].
 */
@Composable
fun BoundingBoxOverlay(
    boundingBox: NormalizedBoundingBox?,
    objectLabel: String?,
    modifier: Modifier = Modifier
) {
    if (boundingBox == null) return

    val scanAnim = rememberInfiniteTransition(label = "bboxScan")
    val scanProgress by scanAnim.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2200, easing = LinearEasing), RepeatMode.Reverse),
        label = "scanProgress"
    )

    Box(modifier = modifier.fillMaxSize()) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val left = boundingBox.xMin * size.width
            val top = boundingBox.yMin * size.height
            val right = boundingBox.xMax * size.width
            val bottom = boundingBox.yMax * size.height
            val boxW = (right - left).coerceAtLeast(32f)
            val boxH = (bottom - top).coerceAtLeast(32f)

            // Translucent neon glow interior
            drawRect(
                color = HudNeonGreen.copy(alpha = 0.08f),
                topLeft = Offset(left, top),
                size = androidx.compose.ui.geometry.Size(boxW, boxH)
            )

            // Hairline full perimeter
            drawRect(
                color = HudNeonGreen.copy(alpha = 0.45f),
                topLeft = Offset(left, top),
                size = androidx.compose.ui.geometry.Size(boxW, boxH),
                style = Stroke(width = 2f)
            )

            // Horizontal optical scan beam inside detected bounding box
            val scanY = top + boxH * scanProgress
            drawLine(
                color = HudNeonGreen.copy(alpha = 0.55f),
                start = Offset(left, scanY),
                end = Offset(right, scanY),
                strokeWidth = 2f
            )

            // Bold Even G2 corner brackets
            val corner = minOf(boxW, boxH) * 0.22f
            val stroke = 5.5f
            val bright = HudNeonGreen

            // Top-left
            drawLine(bright, Offset(left, top), Offset(left + corner, top), stroke)
            drawLine(bright, Offset(left, top), Offset(left, top + corner), stroke)
            // Top-right
            drawLine(bright, Offset(right, top), Offset(right - corner, top), stroke)
            drawLine(bright, Offset(right, top), Offset(right, top + corner), stroke)
            // Bottom-left
            drawLine(bright, Offset(left, bottom), Offset(left + corner, bottom), stroke)
            drawLine(bright, Offset(left, bottom), Offset(left, bottom - corner), stroke)
            // Bottom-right
            drawLine(bright, Offset(right, bottom), Offset(right - corner, bottom), stroke)
            drawLine(bright, Offset(right, bottom), Offset(right, bottom - corner), stroke)

            // Center target reticle dot
            val cx = (left + right) / 2f
            val cy = (top + bottom) / 2f
            drawCircle(color = HudNeonGreen, radius = 5f, center = Offset(cx, cy))
            drawLine(bright.copy(alpha = 0.7f), Offset(cx - 14f, cy), Offset(cx + 14f, cy), 2f)
            drawLine(bright.copy(alpha = 0.7f), Offset(cx, cy - 14f), Offset(cx, cy + 14f), 2f)
        }

        if (!objectLabel.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 64.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(HudGlassElevated)
                    .border(1.5.dp, HudNeonGreen, RoundedCornerShape(6.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    text = "TARGET LOCK // ${objectLabel.uppercase()}",
                    style = MaterialTheme.typography.labelLarge,
                    color = HudNeonGreen
                )
            }
        }
    }
}

/**
 * Floating AI HUD projection readout card displaying Gemini's structured JSON output or live error state.
 */
@Composable
fun EvaAiProjectionCard(
    aiState: AiCallState,
    lastResponse: EvaHudResponse?,
    statusBanner: String?,
    onClear: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        AnimatedVisibility(
            visible = !statusBanner.isNullOrBlank(),
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            if (!statusBanner.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(HudGlassElevated)
                        .border(1.dp, HudNeonGreen, RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = "▸ $statusBanner",
                        style = MaterialTheme.typography.labelMedium,
                        color = HudNeonBright
                    )
                }
            }
        }

        when (aiState) {
            is AiCallState.Loading -> {
                HudGlassPanel(highlighted = true) {
                    Text(
                        text = aiState.statusLabel,
                        style = MaterialTheme.typography.labelLarge,
                        color = HudNeonGreen
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp)),
                        color = HudNeonGreen,
                        trackColor = HudNeonHairline
                    )
                }
            }

            is AiCallState.Error -> {
                HudGlassPanel(highlighted = true) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "HUD SIGNAL ALERT",
                            style = MaterialTheme.typography.labelLarge,
                            color = HudNeonBright
                        )
                        IconButton(
                            onClick = onDismissError,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = stringResource(R.string.cd_close_panel),
                                tint = HudNeonGreen,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    Text(
                        text = aiState.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = HudNeonGreen
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    HudActionChip(
                        label = "RETRY GEMINI",
                        onClick = onRetry,
                        testTagName = "retry_ai_button"
                    )
                }
            }

            is AiCallState.Success, AiCallState.Idle -> {
                if (lastResponse != null) {
                    HudGlassPanel(highlighted = false) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = lastResponse.hudTitle.uppercase(),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = HudNeonGreen,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (!lastResponse.objectLabel.isNullOrBlank()) {
                                    Text(
                                        text = "[${lastResponse.objectLabel}]",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = HudNeonBright,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            IconButton(
                                onClick = onClear,
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("clear_hud_card_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.action_clear_hud),
                                    tint = HudNeonDim,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        lastResponse.hudLines.forEach { line ->
                            Text(
                                text = "▸ $line",
                                style = MaterialTheme.typography.bodyMedium,
                                color = HudNeonBright,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }

                        if (lastResponse.spokenReply.isNotBlank()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "“${lastResponse.spokenReply}”",
                                style = MaterialTheme.typography.bodySmall,
                                color = HudNeonDim
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Voice + Text command bar allowing hands-free "Hey Eva", one-tap mic capture, or direct EN/Hinglish commands.
 */
@Composable
fun EvaCommandBar(
    partialSpeech: String,
    isListeningDirect: Boolean,
    onTapVoiceOrb: () -> Unit,
    onSubmitTextCommand: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var inputText by remember { mutableStateOf("") }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(HudGlassDeep)
            .border(
                width = if (isListeningDirect) 1.5.dp else 1.dp,
                color = if (isListeningDirect) HudNeonGreen else HudNeonHairline,
                shape = RoundedCornerShape(14.dp)
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Primary EVA Voice Orb
        Surface(
            onClick = onTapVoiceOrb,
            shape = CircleShape,
            color = if (isListeningDirect) HudNeonGreen else HudGlassElevated,
            border = BorderStroke(1.5.dp, HudNeonGreen),
            modifier = Modifier
                .size(48.dp)
                .testTag("eva_voice_orb")
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Filled.Mic,
                    contentDescription = stringResource(R.string.action_ask_eva),
                    tint = if (isListeningDirect) HudOnNeon else HudNeonGreen,
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        Spacer(modifier = Modifier.width(10.dp))

        Box(
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            if (inputText.isEmpty()) {
                Text(
                    text = partialSpeech.ifBlank { stringResource(R.string.hint_command_input) },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (partialSpeech.isNotBlank()) HudNeonBright else HudNeonDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            BasicTextField(
                value = inputText,
                onValueChange = { inputText = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = HudNeonGreen),
                cursorBrush = SolidColor(HudNeonGreen),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (inputText.isNotBlank()) {
                            onSubmitTextCommand(inputText)
                            inputText = ""
                        }
                    }
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("eva_command_input")
            )
        }

        IconButton(
            onClick = {
                if (inputText.isNotBlank()) {
                    onSubmitTextCommand(inputText)
                    inputText = ""
                }
            },
            modifier = Modifier
                .size(48.dp)
                .testTag("eva_command_send")
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.Send,
                contentDescription = stringResource(R.string.cd_send_command),
                tint = if (inputText.isNotBlank()) HudNeonGreen else HudNeonDim,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

private data class HudModeTab(
    val mode: HudMode,
    val labelRes: Int,
    val icon: ImageVector,
    val tag: String
)

private val hudModeTabs = listOf(
    HudModeTab(HudMode.VISION, R.string.mode_vision, Icons.Filled.Visibility, "mode_tab_vision"),
    HudModeTab(HudMode.CONVERSATE, R.string.mode_conversate, Icons.Filled.Forum, "mode_tab_conversate"),
    HudModeTab(HudMode.TRANSLATE, R.string.mode_translate, Icons.Filled.Translate, "mode_tab_translate"),
    HudModeTab(HudMode.TELEPROMPT, R.string.mode_teleprompt, Icons.Filled.Subtitles, "mode_tab_teleprompt"),
    HudModeTab(HudMode.HUB, R.string.mode_hub, Icons.Filled.GridView, "mode_tab_hub")
)

/**
 * Compact bottom Even G2 optical mode dock respecting navigation bar insets.
 */
@Composable
fun HudBottomModeDock(
    activeMode: HudMode,
    onSelectMode: (HudMode) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(HudGlassDeep)
            .border(1.dp, HudNeonHairline, RoundedCornerShape(16.dp))
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        hudModeTabs.forEach { tab ->
            val selected = tab.mode == activeMode
            Column(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 52.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selected) HudNeonGreen else Color.Transparent)
                    .clickable { onSelectMode(tab.mode) }
                    .testTag(tab.tag)
                    .padding(vertical = 6.dp, horizontal = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = tab.icon,
                    contentDescription = stringResource(tab.labelRes),
                    tint = if (selected) HudOnNeon else HudNeonDim,
                    modifier = Modifier.size(19.dp)
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = tab.mode.displayLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) HudOnNeon else HudNeonDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * Expanded-screen optical side NavigationRail for tablets/foldables.
 */
@Composable
fun HudSideModeRail(
    activeMode: HudMode,
    onSelectMode: (HudMode) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(12.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(HudGlassDeep)
            .border(1.dp, HudNeonHairline, RoundedCornerShape(16.dp))
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        hudModeTabs.forEach { tab ->
            val selected = tab.mode == activeMode
            Column(
                modifier = Modifier
                    .defaultMinSize(minWidth = 76.dp, minHeight = 56.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selected) HudNeonGreen else Color.Transparent)
                    .clickable { onSelectMode(tab.mode) }
                    .testTag(tab.tag)
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = tab.icon,
                    contentDescription = stringResource(tab.labelRes),
                    tint = if (selected) HudOnNeon else HudNeonDim,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = tab.mode.displayLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) HudOnNeon else HudNeonDim,
                    maxLines = 1
                )
            }
        }
    }
}
