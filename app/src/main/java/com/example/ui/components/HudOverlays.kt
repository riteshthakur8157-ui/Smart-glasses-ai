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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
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
import com.example.ai.AskEvaMessage
import com.example.ai.ConnectionCheckState
import com.example.ai.EvaHudResponse
import com.example.ai.HudMode
import com.example.ai.HudVisualState
import com.example.ai.NormalizedBoundingBox
import com.example.ai.VisionStructuredInfo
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
import com.example.ui.theme.HudStateError
import com.example.ui.theme.HudStateOffline
import com.example.ui.theme.HudStateScanning
import com.example.ui.theme.HudStateThinking
import com.example.ui.theme.accentColor
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Even G2 monochrome dark-glass container with hairline border and optical corner brackets.
 */
@Composable
fun HudGlassPanel(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    accentColor: Color = HudNeonGreen,
    cornerRadius: Dp = 12.dp,
    contentPadding: PaddingValues = PaddingValues(14.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val borderColor = if (highlighted) accentColor else accentColor.copy(alpha = 0.36f)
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
                val bracketAccent = accentColor.copy(alpha = if (highlighted) 0.95f else 0.65f)
                drawLine(bracketAccent, Offset(0f, bracket), Offset(0f, 0f), stroke)
                drawLine(bracketAccent, Offset(0f, 0f), Offset(bracket, 0f), stroke)
                drawLine(bracketAccent, Offset(size.width - bracket, size.height), Offset(size.width, size.height), stroke)
                drawLine(bracketAccent, Offset(size.width, size.height - bracket), Offset(size.width, size.height), stroke)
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
    accentColor: Color = HudNeonGreen,
    testTagName: String = ""
) {
    val bg = if (selected) accentColor else HudGlassChipBg
    val fg = if (selected) HudOnNeon else accentColor
    val border = if (selected) accentColor else accentColor.copy(alpha = 0.4f)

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
 * Top optical telemetry strip respecting status bar insets, showing state colors,
 * active model pill, mic/TTS controls, and Settings trigger.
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
    modifier: Modifier = Modifier,
    visualState: HudVisualState = if (!isOnline) HudVisualState.OFFLINE else HudVisualState.SPEAKING,
    activeModelId: String = "gemini-4-hydrogen",
    cameraSensorState: CameraSensorState = CameraSensorState.ACTIVE,
    apiConnectionState: ConnectionCheckState = ConnectionCheckState.NOT_TESTED,
    isHudPreviewMode: Boolean = false,
    onToggleHudPreviewMode: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null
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

    Column(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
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
                horizontalArrangement = Arrangement.spacedBy(6.dp)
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

            // Right: Mode Toggle + Mic toggle + TTS toggle + Settings gear
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (onToggleHudPreviewMode != null) {
                    HudActionChip(
                        label = if (isHudPreviewMode) "COMPANION" else "HUD PREVIEW",
                        icon = Icons.Filled.Visibility,
                        selected = isHudPreviewMode,
                        onClick = onToggleHudPreviewMode,
                        testTagName = "toggle_hud_preview_mode"
                    )
                }

                if (!isOnline) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(HudGlassElevated)
                            .border(1.dp, HudStateOffline, RoundedCornerShape(10.dp))
                            .testTag("offline_status_badge")
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "OFFLINE",
                            style = MaterialTheme.typography.labelSmall,
                            color = HudStateOffline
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
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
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

                if (onOpenSettings != null) {
                    IconButton(
                        onClick = onOpenSettings,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(HudGlassDeep)
                            .border(1.dp, HudNeonHairline, RoundedCornerShape(10.dp))
                            .testTag("hud_settings_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Settings,
                            contentDescription = stringResource(R.string.cd_open_settings),
                            tint = HudNeonGreen,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }

        // Secondary compact status strip: HUD State Color Pill · Model Badge · Camera · API Connection
        val stateColor = visualState.accentColor()
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(HudGlassDeep)
                    .border(1.dp, stateColor.copy(alpha = 0.85f), RoundedCornerShape(8.dp))
                    .testTag("hud_visual_state_pill")
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(stateColor)
                )
                Text(
                    text = visualState.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = stateColor
                )
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(HudGlassDeep)
                    .border(1.dp, HudNeonHairline, RoundedCornerShape(8.dp))
                    .testTag("hud_active_model_badge")
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = activeModelId.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = HudNeonBright,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            val camLabel = when (cameraSensorState) {
                CameraSensorState.ACTIVE -> "CAM OK"
                CameraSensorState.PERMISSION_REQUIRED -> "CAM DENIED"
                CameraSensorState.UNAVAILABLE -> "CAM OFF"
            }
            val camColor = if (cameraSensorState == CameraSensorState.ACTIVE) HudNeonDim else HudStateThinking
            Text(
                text = camLabel,
                style = MaterialTheme.typography.labelSmall,
                color = camColor,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(HudGlassDeep)
                    .border(1.dp, camColor.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 7.dp, vertical = 4.dp)
            )

            if (apiConnectionState == ConnectionCheckState.CONNECTED || apiConnectionState == ConnectionCheckState.FAILED) {
                val apiOk = apiConnectionState == ConnectionCheckState.CONNECTED
                val apiCol = if (apiOk) HudNeonGreen else HudStateError
                Text(
                    text = if (apiOk) "API OK" else "API ERR",
                    style = MaterialTheme.typography.labelSmall,
                    color = apiCol,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(HudGlassDeep)
                        .border(1.dp, apiCol.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 7.dp, vertical = 4.dp)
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

            drawRect(
                color = HudNeonGreen.copy(alpha = 0.08f),
                topLeft = Offset(left, top),
                size = androidx.compose.ui.geometry.Size(boxW, boxH)
            )
            drawRect(
                color = HudNeonGreen.copy(alpha = 0.45f),
                topLeft = Offset(left, top),
                size = androidx.compose.ui.geometry.Size(boxW, boxH),
                style = Stroke(width = 2f)
            )

            val scanY = top + boxH * scanProgress
            drawLine(
                color = HudStateScanning.copy(alpha = 0.65f),
                start = Offset(left, scanY),
                end = Offset(right, scanY),
                strokeWidth = 2.2f
            )

            val corner = minOf(boxW, boxH) * 0.22f
            val stroke = 5.5f
            val bright = HudNeonGreen

            drawLine(bright, Offset(left, top), Offset(left + corner, top), stroke)
            drawLine(bright, Offset(left, top), Offset(left, top + corner), stroke)
            drawLine(bright, Offset(right, top), Offset(right - corner, top), stroke)
            drawLine(bright, Offset(right, top), Offset(right, top + corner), stroke)
            drawLine(bright, Offset(left, bottom), Offset(left + corner, bottom), stroke)
            drawLine(bright, Offset(left, bottom), Offset(left, bottom - corner), stroke)
            drawLine(bright, Offset(right, bottom), Offset(right - corner, bottom), stroke)
            drawLine(bright, Offset(right, bottom), Offset(right, bottom - corner), stroke)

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
                    .padding(top = 86.dp)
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
 * Floating AI HUD projection readout card displaying Gemini's structured JSON output,
 * structured Vision fields, Stop voice/AI controls, Ask EVA chat history, and error recovery.
 */
@Composable
fun EvaAiProjectionCard(
    aiState: AiCallState,
    lastResponse: EvaHudResponse?,
    statusBanner: String?,
    onClear: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier,
    isTtsSpeaking: Boolean = false,
    askEvaHistory: List<AskEvaMessage> = emptyList(),
    showAskHistory: Boolean = false,
    onStopAiAndVoice: () -> Unit = {},
    onCloseAskHistory: () -> Unit = {},
    onClearAskHistory: () -> Unit = {},
    onOpenSettings: (() -> Unit)? = null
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

        if (showAskHistory && askEvaHistory.isNotEmpty()) {
            AskEvaHistoryPanel(
                history = askEvaHistory,
                onClear = onClearAskHistory,
                onClose = onCloseAskHistory
            )
        }

        when (aiState) {
            is AiCallState.Loading -> {
                val activeAccent = if (aiState.isVisionScan) HudStateScanning else HudStateThinking
                HudGlassPanel(highlighted = true, accentColor = activeAccent) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = aiState.statusLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = activeAccent,
                            modifier = Modifier.weight(1f)
                        )
                        HudActionChip(
                            label = "STOP",
                            icon = Icons.Filled.Stop,
                            accentColor = HudStateError,
                            onClick = onStopAiAndVoice,
                            testTagName = "stop_ai_voice_button"
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp)),
                        color = activeAccent,
                        trackColor = activeAccent.copy(alpha = 0.25f)
                    )
                }
            }

            is AiCallState.Error -> {
                HudGlassPanel(highlighted = true, accentColor = HudStateError) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (aiState.isOffline) "HUD OFFLINE" else "HUD SIGNAL ALERT",
                            style = MaterialTheme.typography.labelLarge,
                            color = HudStateError
                        )
                        IconButton(
                            onClick = onDismissError,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = stringResource(R.string.cd_close_panel),
                                tint = HudStateError,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    Text(
                        text = aiState.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = HudNeonBright
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HudActionChip(
                            label = "RETRY GEMINI",
                            onClick = onRetry,
                            testTagName = "retry_ai_button"
                        )
                        if (onOpenSettings != null) {
                            HudActionChip(
                                label = "SETTINGS",
                                icon = Icons.Filled.Settings,
                                accentColor = HudStateThinking,
                                onClick = onOpenSettings,
                                testTagName = "error_open_settings_button"
                            )
                        }
                    }
                }
            }

            is AiCallState.Success, AiCallState.Idle -> {
                if (lastResponse != null) {
                    HudGlassPanel(highlighted = isTtsSpeaking) {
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
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (isTtsSpeaking) {
                                    HudActionChip(
                                        label = "STOP VOICE",
                                        icon = Icons.Filled.Stop,
                                        accentColor = HudStateError,
                                        onClick = onStopAiAndVoice,
                                        testTagName = "stop_ai_voice_button"
                                    )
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
                        }

                        if (lastResponse.visionDetails != null && lastResponse.visionDetails.hasAnyContent()) {
                            StructuredVisionBlock(lastResponse.visionDetails)
                        } else {
                            lastResponse.hudLines.forEach { line ->
                                Text(
                                    text = "▸ $line",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = HudNeonBright,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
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

@Composable
private fun StructuredVisionBlock(details: VisionStructuredInfo) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp)
            .testTag("structured_vision_details"),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        details.mainObject?.let { VisionFieldRow("MAIN OBJECT", it) }
        if (details.otherObjects.isNotEmpty()) {
            VisionFieldRow("OTHER OBJECTS", details.otherObjects.joinToString(", "))
        }
        details.description?.let { VisionFieldRow("DESCRIPTION", it) }
        details.position?.let { VisionFieldRow("POSITION", it) }
        details.visibleText?.let { VisionFieldRow("VISIBLE TEXT", it) }
        details.scene?.let { VisionFieldRow("SCENE", it) }
        details.safety?.let { VisionFieldRow("SAFETY", it, isWarning = true) }
    }
}

@Composable
private fun VisionFieldRow(label: String, value: String, isWarning: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = "$label:",
            style = MaterialTheme.typography.labelSmall,
            color = if (isWarning) HudStateThinking else HudNeonDim
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = if (isWarning) HudStateThinking else HudNeonBright,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun AskEvaHistoryPanel(
    history: List<AskEvaMessage>,
    onClear: () -> Unit,
    onClose: () -> Unit
) {
    HudGlassPanel(highlighted = true, modifier = Modifier.testTag("ask_eva_history_panel")) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "ASK EVA CONVERSATION (${history.size / 2})",
                style = MaterialTheme.typography.labelLarge,
                color = HudNeonGreen
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                HudActionChip(label = "CLR", onClick = onClear)
                IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.cd_close_panel),
                        tint = HudNeonGreen
                    )
                }
            }
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 175.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(history, key = { it.id }) { msg ->
                val prefix = if (msg.isUser) {
                    if (msg.attachedCamera) "YOU [CAM]" else "YOU"
                } else {
                    "EVA"
                }
                val color = when {
                    msg.isError -> HudStateError
                    msg.isUser -> HudNeonGreen
                    else -> HudNeonBright
                }
                Text(
                    text = "$prefix: ${msg.text}",
                    style = MaterialTheme.typography.bodySmall,
                    color = color
                )
            }
        }
    }
}

/**
 * Voice + Text command bar allowing hands-free "Hey Eva", one-tap mic capture,
 * Ask EVA chat history toggle, Stop Response button, and EN/Hinglish/Hindi commands.
 */
@Composable
fun EvaCommandBar(
    partialSpeech: String,
    isListeningDirect: Boolean,
    onTapVoiceOrb: () -> Unit,
    onSubmitTextCommand: (String) -> Unit,
    modifier: Modifier = Modifier,
    isBusyOrSpeaking: Boolean = false,
    hasChatHistory: Boolean = false,
    showChatHistory: Boolean = false,
    onStopResponse: () -> Unit = {},
    onToggleChatHistory: () -> Unit = {}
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

        Spacer(modifier = Modifier.width(8.dp))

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

        if (hasChatHistory) {
            IconButton(
                onClick = onToggleChatHistory,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("ask_eva_history_toggle")
            ) {
                Icon(
                    imageVector = Icons.Filled.History,
                    contentDescription = "Toggle Ask EVA history",
                    tint = if (showChatHistory) HudNeonGreen else HudNeonDim,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        if (isBusyOrSpeaking) {
            IconButton(
                onClick = onStopResponse,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("command_bar_stop_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.Stop,
                    contentDescription = stringResource(R.string.cd_stop_response),
                    tint = HudStateError,
                    modifier = Modifier.size(22.dp)
                )
            }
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
