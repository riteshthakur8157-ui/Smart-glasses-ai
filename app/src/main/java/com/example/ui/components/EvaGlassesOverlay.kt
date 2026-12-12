package com.example.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ai.DetectedObject
import com.example.ai.EvaDebugMetrics
import com.example.ai.EvaLanguage
import com.example.ai.EvaScanStatus
import com.example.ai.PendingSensitiveAction
import com.example.ai.ScanSpeed
import com.example.hardware.CameraFrameHolder
import com.example.hardware.ThermalStateLabel
import com.example.ui.theme.EvaAmber
import com.example.ui.theme.EvaBorderSubtle
import com.example.ui.theme.EvaHairline
import com.example.ui.theme.EvaNeonGreen
import com.example.ui.theme.EvaNeonGreenDim
import com.example.ui.theme.EvaNeonGreenGlow
import com.example.ui.theme.EvaNeonGreenMuted
import com.example.ui.theme.EvaNeonGreenSoft
import com.example.ui.theme.EvaSafetyRed
import com.example.ui.theme.EvaTextPrimary
import com.example.ui.theme.EvaTextSecondary
import com.example.ui.theme.GlassesBlack
import com.example.ui.theme.GlassesSurface
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.viewmodel.EvaHudUiState
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private fun hudGlowStyle(
    sizeSp: Float,
    weight: FontWeight = FontWeight.Medium,
    color: Color = EvaNeonGreen,
    glowColor: Color = EvaNeonGreenGlow,
    glowRadius: Float = 12f,
    letterSpacingSp: Float = 0.6f
): TextStyle = TextStyle(
    fontFamily = JetBrainsMonoFontFamily,
    fontWeight = weight,
    fontSize = sizeSp.sp,
    lineHeight = (sizeSp * 1.32f).sp,
    letterSpacing = letterSpacingSp.sp,
    color = color,
    shadow = Shadow(
        color = glowColor,
        offset = Offset.Zero,
        blurRadius = glowRadius
    )
)

/**
 * Local-First AR Smart-Glasses HUD Overlay:
 * - Launches into Smart Glasses AI Setup on first run (works 100% offline with NO mandatory API key!).
 * - Monospace neon-green (#39FF88) optical HUD floating over live rear camera.
 * - Real-time tracked ML Kit bounding boxes + labels + confidence.
 * - Live neon-green voice waveform driven by microphone RMS when listening.
 * - Sensitive action confirmation strip for calls, SMS, and sharing.
 * - Swipe-up Settings sheet with Model Setup, Local-Only mode, Offline TTS voice/speed/pitch, and Gemini Usage monitor.
 */
@Composable
fun EvaGlassesHudScreen(
    uiState: EvaHudUiState,
    frameHolder: CameraFrameHolder,
    onLocalFrameReady: (Bitmap, Long) -> Unit,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    onToggleDebugLine: () -> Unit,
    onSwipeUpSettings: () -> Unit,
    onDismissSettings: () -> Unit,
    onOpenModelSetup: () -> Unit,
    onContinueFromModelSetup: () -> Unit,
    onDownloadRequiredModels: () -> Unit,
    onPauseVisionPsy: () -> Unit,
    onResumeVisionPsy: () -> Unit,
    onCancelVisionPsy: () -> Unit,
    onDeleteVisionPsy: () -> Unit,
    onRunSelfTests: () -> Unit,
    onConfirmSensitiveAction: () -> Unit,
    onCancelSensitiveAction: () -> Unit,
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onLanguageSelected: (EvaLanguage) -> Unit,
    onScanSpeedSelected: (ScanSpeed) -> Unit,
    onVoiceToggle: (Boolean) -> Unit,
    onWakeWordToggle: (Boolean) -> Unit,
    onBoxesToggle: (Boolean) -> Unit,
    onLiveAudioToggle: (Boolean) -> Unit,
    onLocalOnlyToggle: (Boolean) -> Unit,
    onTtsVoiceSelected: (String?) -> Unit,
    onTtsRateChanged: (Float) -> Unit,
    onTtsPitchChanged: (Float) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(GlassesBlack)
    ) {
        // First-launch / On-demand Smart Glasses AI Setup screen (no Gemini key required!)
        if (uiState.showSetupScreen) {
            SmartGlassesAiSetupScreen(
                hardwareProfile = uiState.hardwareProfile,
                visionPsyState = uiState.visionPsyState,
                mlKitSelfTest = uiState.mlKitSelfTest,
                ocrSelfTest = uiState.ocrSelfTest,
                ttsHealth = uiState.offlineTtsHealth,
                sttCapability = uiState.sttCapability,
                isRunningVerification = uiState.isRunningSelfTests,
                hasApiKey = uiState.hasApiKey,
                onDownloadRequiredModels = onDownloadRequiredModels,
                onPauseVisionPsy = onPauseVisionPsy,
                onResumeVisionPsy = onResumeVisionPsy,
                onCancelVisionPsy = onCancelVisionPsy,
                onDeleteVisionPsy = onDeleteVisionPsy,
                onRunSelfTests = onRunSelfTests,
                onContinueToHud = onContinueFromModelSetup
            )
            return@Box
        }

        // Camera preview + non-blocking local ML Kit analysis pipeline
        CameraBackgroundLayer(
            cameraGranted = uiState.permissions.cameraGranted,
            frameHolder = frameHolder,
            localAnalysisIntervalMs = uiState.hardwareProfile.throttlePolicy.objectDetectIntervalMs,
            onLocalFrameReady = onLocalFrameReady,
            modifier = Modifier.fillMaxSize()
        )

        if (!uiState.permissions.cameraGranted) {
            PermissionRationaleOverlay(
                onRequestPermissions = onRequestPermissions,
                onOpenAppSettings = onOpenAppSettings
            )
            return@Box
        }

        var cumulativeVerticalDrag by remember { mutableFloatStateOf(0f) }
        var swipeTriggered by remember { mutableStateOf(false) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .testTag("eva_gesture_surface")
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { onTap() },
                        onLongPress = { onLongPress() }
                    )
                }
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragStart = {
                            cumulativeVerticalDrag = 0f
                            swipeTriggered = false
                        },
                        onVerticalDrag = { _, dragAmount ->
                            cumulativeVerticalDrag += dragAmount
                            if (!swipeTriggered && cumulativeVerticalDrag < -96f) {
                                swipeTriggered = true
                                onSwipeUpSettings()
                            }
                        },
                        onDragEnd = {
                            cumulativeVerticalDrag = 0f
                            swipeTriggered = false
                        },
                        onDragCancel = {
                            cumulativeVerticalDrag = 0f
                            swipeTriggered = false
                        }
                    )
                }
        ) {
            // 1. Subtle smooth tracked neon-green object bounding boxes + floating labels
            if (uiState.settings.showBoxes && uiState.detectedObjects.isNotEmpty()) {
                SubtleBoundingBoxesOverlay(
                    objects = uiState.detectedObjects,
                    frameWidth = uiState.frameWidth,
                    frameHeight = uiState.frameHeight,
                    modifier = Modifier.fillMaxSize()
                )
            }

            // 2. Top-left floating HUD cluster: Clock, Date, optional Weather, optional Music
            TopLeftHudCluster(
                clockText = uiState.clockText,
                dateText = uiState.dateText,
                weatherText = uiState.weather?.hudSummary,
                musicLine = uiState.mediaState.hudDisplayLine(),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(top = 14.dp, start = 18.dp, end = 110.dp)
            )

            // 3. Top-right status dot (long-press toggles debug line) + compact LOCAL/CLOUD badge
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 8.dp, end = 8.dp)
            ) {
                MinimalStatusDot(
                    status = uiState.status,
                    isListening = uiState.isListening || uiState.isLiveAudioActive,
                    onLongPress = onToggleDebugLine
                )
                Text(
                    text = if (uiState.hardwareProfile.thermalState == ThermalStateLabel.HOT ||
                        uiState.hardwareProfile.thermalState == ThermalStateLabel.CRITICAL
                    ) {
                        "THROTTLED"
                    } else {
                        uiState.debugMetrics.inferenceSource.badge
                    },
                    style = hudGlowStyle(
                        sizeSp = 9.5f,
                        weight = FontWeight.SemiBold,
                        color = if (uiState.hardwareProfile.thermalState == ThermalStateLabel.CRITICAL) EvaAmber else EvaNeonGreenDim,
                        glowRadius = 6f
                    ),
                    modifier = Modifier
                        .padding(end = 10.dp)
                        .testTag("hud_source_badge")
                )
            }

            // 4. Hidden debug telemetry line (toggled by long-pressing status dot)
            AnimatedVisibility(
                visible = uiState.isDebugLineVisible,
                enter = fadeIn(tween(140)),
                exit = fadeOut(tween(180)),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(top = 132.dp, start = 18.dp, end = 18.dp)
            ) {
                HiddenDebugLine(metrics = uiState.debugMetrics, usageSummary = "Cloud:${uiState.geminiUsage.requestCount} Tok:${uiState.geminiUsage.totalTokens} Loc:${uiState.geminiUsage.localHandledCount}")
            }

            // 5. Safety hazard floating warning
            AnimatedVisibility(
                visible = !uiState.safetyAlert.isNullOrBlank(),
                enter = fadeIn(tween(140)),
                exit = fadeOut(tween(220)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 160.dp, start = 20.dp, end = 20.dp)
            ) {
                val alertText = uiState.safetyAlert.orEmpty()
                val alertCd = stringResource(R.string.cd_safety_alert)
                Text(
                    text = "! $alertText",
                    style = hudGlowStyle(
                        sizeSp = 15f,
                        weight = FontWeight.Bold,
                        color = EvaSafetyRed,
                        glowColor = Color(0xAAFF5252),
                        glowRadius = 14f
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .testTag("safety_alert_banner")
                        .semantics { contentDescription = "$alertCd: $alertText" }
                )
            }

            // 6. Sensitive Action Confirmation Strip (Calls, SMS, Sharing)
            AnimatedVisibility(
                visible = uiState.pendingSensitiveAction != null,
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(180)),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
            ) {
                uiState.pendingSensitiveAction?.let { action ->
                    SensitiveActionConfirmationBar(
                        action = action,
                        onConfirm = onConfirmSensitiveAction,
                        onCancel = onCancelSensitiveAction
                    )
                }
            }

            // 7. Center-bottom: Live Voice Waveform + Status line + OCR strip + Live caption
            CenterBottomStatusAndCaption(
                uiState = uiState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 52.dp, start = 20.dp, end = 20.dp)
            )

            // 8. Bottom monochrome optical bar
            BottomHudStatusBar(
                clockText = uiState.clockText,
                batteryPercent = uiState.batteryPercent,
                isOnline = uiState.isApiOnline,
                modeLabel = uiState.bottomModeLabel,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            )
        }

        if (uiState.isSettingsSheetOpen) {
            EvaSettingsBottomSheet(
                uiState = uiState,
                onDismiss = onDismissSettings,
                onOpenModelSetup = onOpenModelSetup,
                onSaveApiKey = onSaveApiKey,
                onClearApiKey = onClearApiKey,
                onLanguageSelected = onLanguageSelected,
                onScanSpeedSelected = onScanSpeedSelected,
                onVoiceToggle = onVoiceToggle,
                onWakeWordToggle = onWakeWordToggle,
                onBoxesToggle = onBoxesToggle,
                onLiveAudioToggle = onLiveAudioToggle,
                onLocalOnlyToggle = onLocalOnlyToggle,
                onTtsVoiceSelected = onTtsVoiceSelected,
                onTtsRateChanged = onTtsRateChanged,
                onTtsPitchChanged = onTtsPitchChanged,
                onOpenNotificationAccess = onOpenNotificationAccess
            )
        }
    }
}

@Composable
private fun SensitiveActionConfirmationBar(
    action: PendingSensitiveAction,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier
            .widthIn(max = 380.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(GlassesSurface.copy(alpha = 0.92f))
            .padding(16.dp)
            .testTag("sensitive_action_confirm_bar")
    ) {
        Text(
            text = action.promptLabel,
            style = hudGlowStyle(sizeSp = 15f, weight = FontWeight.Bold, color = EvaAmber, glowColor = Color(0x88FFB74D)),
            textAlign = TextAlign.Center
        )
        Text(
            text = "Say \"Yes\" / \"No\" or tap below",
            color = EvaTextSecondary,
            fontFamily = JetBrainsMonoFontFamily,
            fontSize = 11.sp
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            OutlinedButton(
                onClick = onCancel,
                border = BorderStroke(1.dp, EvaSafetyRed),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = EvaSafetyRed),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("sensitive_action_cancel_button")
            ) {
                Text(stringResource(R.string.cancel_action_button))
            }
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = EvaNeonGreen, contentColor = GlassesBlack),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("sensitive_action_confirm_button")
            ) {
                Text(stringResource(R.string.confirm_action_button), fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun LiveVoiceWaveform(
    rmsNormalized: Float,
    isSpeaking: Boolean,
    modifier: Modifier = Modifier
) {
    val waveformCd = stringResource(R.string.cd_voice_waveform)
    val transition = rememberInfiniteTransition(label = "wave_anim")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "wave_phase"
    )
    val energy = if (isSpeaking) (0.35f + phase * 0.55f) else rmsNormalized.coerceIn(0.15f, 1f)

    Canvas(
        modifier = modifier
            .width(128.dp)
            .height(22.dp)
            .testTag("hud_voice_waveform")
            .semantics { contentDescription = waveformCd }
    ) {
        val barCount = 11
        val barWidth = size.width / (barCount * 2f)
        val centerIdx = barCount / 2f
        for (i in 0 until barCount) {
            val distFactor = 1f - (abs(i - centerIdx) / (centerIdx + 0.5f))
            val waveMod = 0.55f + 0.45f * kotlin.math.sin((phase * 6.28f) + i * 0.7f).toFloat().let { (it + 1f) * 0.5f }
            val barH = (size.height * energy * distFactor * waveMod).coerceIn(3.dp.toPx(), size.height)
            val x = i * barWidth * 2f + barWidth * 0.5f
            val top = (size.height - barH) * 0.5f
            drawRoundRect(
                color = EvaNeonGreen.copy(alpha = 0.9f),
                topLeft = Offset(x, top),
                size = Size(barWidth, barH),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }
    }
}

@Composable
private fun TopLeftHudCluster(
    clockText: String,
    dateText: String,
    weatherText: String?,
    musicLine: String?,
    modifier: Modifier = Modifier
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = modifier.testTag("hud_top_left_cluster")
    ) {
        Text(
            text = clockText.ifBlank { "--:--" },
            style = hudGlowStyle(
                sizeSp = 44f,
                weight = FontWeight.Bold,
                color = EvaNeonGreen,
                glowRadius = 16f,
                letterSpacingSp = 1.5f
            ),
            maxLines = 1,
            modifier = Modifier.testTag("hud_clock")
        )
        Text(
            text = dateText,
            style = hudGlowStyle(
                sizeSp = 13f,
                weight = FontWeight.Medium,
                color = EvaNeonGreenDim,
                glowRadius = 8f
            ),
            maxLines = 1
        )
        if (!weatherText.isNullOrBlank()) {
            Text(
                text = weatherText,
                style = hudGlowStyle(
                    sizeSp = 13f,
                    weight = FontWeight.Normal,
                    color = EvaNeonGreenDim,
                    glowRadius = 8f
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("hud_weather")
            )
        }
        if (!musicLine.isNullOrBlank()) {
            Text(
                text = musicLine,
                style = hudGlowStyle(
                    sizeSp = 12f,
                    weight = FontWeight.Normal,
                    color = EvaNeonGreenMuted,
                    glowRadius = 6f
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("hud_music_line")
            )
        }
    }
}

@Composable
private fun MinimalStatusDot(
    status: EvaScanStatus,
    isListening: Boolean,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier
) {
    val dotColor = when (status) {
        EvaScanStatus.LOCAL_ACTIVE,
        EvaScanStatus.SCANNING,
        EvaScanStatus.SPEAKING,
        EvaScanStatus.LISTENING,
        EvaScanStatus.LIVE_AUDIO,
        EvaScanStatus.LIVE_TRANSLATE -> EvaNeonGreen
        EvaScanStatus.THINKING -> Color(0xFF9BFFBF)
        EvaScanStatus.PAUSED,
        EvaScanStatus.BATTERY_SAVER -> EvaAmber
        EvaScanStatus.OFFLINE,
        EvaScanStatus.ERROR -> EvaSafetyRed
        EvaScanStatus.NEEDS_KEY,
        EvaScanStatus.NEEDS_PERMISSION -> EvaNeonGreenMuted
    }

    val pulseAlpha = if (isListening || status == EvaScanStatus.THINKING) {
        val infiniteTransition = rememberInfiniteTransition(label = "dot_pulse")
        val anim by infiniteTransition.animateFloat(
            initialValue = 0.45f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(550, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "dot_alpha"
        )
        anim
    } else {
        0.92f
    }

    val statusCd = stringResource(R.string.cd_status_indicator)

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(48.dp)
            .pointerInput(Unit) {
                detectTapGestures(onLongPress = { onLongPress() })
            }
            .testTag("status_dot")
            .semantics { contentDescription = "$statusCd: ${status.name}" }
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .alpha(pulseAlpha)
                .clip(CircleShape)
                .background(dotColor)
        )
    }
}

@Composable
private fun HiddenDebugLine(
    metrics: EvaDebugMetrics,
    usageSummary: String,
    modifier: Modifier = Modifier
) {
    val transcriptPart = metrics.lastTranscript.ifBlank { "-" }
    val summary = "WW:${metrics.wakeWordState} | Det:${metrics.localDetectMs}ms OCR:${metrics.localOcrMs}ms | ${metrics.modelUsed} | $usageSummary | \"$transcriptPart\""
    Text(
        text = summary,
        style = hudGlowStyle(
            sizeSp = 10f,
            weight = FontWeight.Normal,
            color = EvaNeonGreenDim,
            glowRadius = 6f,
            letterSpacingSp = 0.3f
        ),
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.testTag("hidden_debug_line")
    )
}

@Composable
private fun CenterBottomStatusAndCaption(
    uiState: EvaHudUiState,
    modifier: Modifier = Modifier
) {
    val statusLine = when {
        uiState.isLiveAudioActive && uiState.isSpeaking -> "Speaking..."
        uiState.isLiveAudioActive -> "Hi, I'm listening (Live Audio)"
        uiState.isListening -> "Hi, I'm listening"
        uiState.status == EvaScanStatus.THINKING -> "Thinking..."
        uiState.isSpeaking -> "Speaking..."
        uiState.isLiveTranslateActive -> "Live Translate · Listening"
        uiState.status == EvaScanStatus.PAUSED -> "Local scan paused"
        uiState.status == EvaScanStatus.BATTERY_SAVER -> "Battery saver"
        else -> ""
    }

    val displayCaption = when {
        uiState.isListening && uiState.partialTranscript.isNotBlank() -> uiState.partialTranscript
        uiState.caption.isNotBlank() -> uiState.caption
        else -> ""
    }

    val isErrorCaption = uiState.status == EvaScanStatus.ERROR || uiState.status == EvaScanStatus.OFFLINE

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp)
    ) {
        // Real live voice waveform when listening or speaking
        AnimatedVisibility(
            visible = uiState.isListening || uiState.isSpeaking || uiState.isLiveAudioActive,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(180))
        ) {
            LiveVoiceWaveform(
                rmsNormalized = uiState.micRmsNormalized,
                isSpeaking = uiState.isSpeaking
            )
        }

        if (uiState.isLiveTranslateActive &&
            (!uiState.liveTranslateSourceText.isNullOrBlank() || !uiState.liveTranslateTargetText.isNullOrBlank())
        ) {
            if (!uiState.liveTranslateSourceText.isNullOrBlank()) {
                Text(
                    text = uiState.liveTranslateSourceText,
                    style = hudGlowStyle(sizeSp = 12.5f, weight = FontWeight.Normal, color = EvaNeonGreenMuted, glowRadius = 6f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("live_translate_source")
                )
            }
            if (!uiState.liveTranslateTargetText.isNullOrBlank()) {
                Text(
                    text = uiState.liveTranslateTargetText,
                    style = hudGlowStyle(sizeSp = 21f, weight = FontWeight.Bold, color = EvaNeonGreen, glowRadius = 14f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("live_translate_target")
                )
            }
        } else {
            AnimatedVisibility(
                visible = !uiState.ocrText.isNullOrBlank() && uiState.ocrTranslation.isNullOrBlank(),
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(220))
            ) {
                Text(
                    text = "OCR: \"${uiState.ocrText.orEmpty().replace('\n', ' ').take(64)}\"",
                    style = hudGlowStyle(sizeSp = 11.5f, weight = FontWeight.Normal, color = EvaNeonGreenMuted, glowRadius = 6f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("ocr_context_line")
                )
            }
        }

        AnimatedVisibility(
            visible = statusLine.isNotBlank(),
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(200))
        ) {
            Text(
                text = statusLine,
                style = hudGlowStyle(sizeSp = 13f, weight = FontWeight.SemiBold, color = EvaNeonGreenDim, glowRadius = 10f, letterSpacingSp = 0.9f),
                maxLines = 1,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("hud_status_line")
            )
        }

        AnimatedVisibility(
            visible = displayCaption.isNotBlank() && !uiState.isLiveTranslateActive,
            enter = fadeIn(tween(160)),
            exit = fadeOut(tween(380))
        ) {
            Text(
                text = displayCaption,
                style = hudGlowStyle(
                    sizeSp = 17f,
                    weight = FontWeight.Medium,
                    color = if (isErrorCaption) EvaSafetyRed else EvaNeonGreen,
                    glowColor = if (isErrorCaption) Color(0x99FF5252) else EvaNeonGreenGlow,
                    glowRadius = 12f
                ),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("bottom_caption_bar")
            )
        }
    }
}

@Composable
private fun BottomHudStatusBar(
    clockText: String,
    batteryPercent: Int,
    isOnline: Boolean,
    modeLabel: String,
    modifier: Modifier = Modifier
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier.testTag("hud_bottom_bar")
    ) {
        HorizontalDivider(thickness = 0.8.dp, color = EvaHairline)
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "$clockText · ${batteryPercent}% · ${if (isOnline) "Online" else "Offline"}",
                style = hudGlowStyle(
                    sizeSp = 11.5f,
                    weight = FontWeight.Medium,
                    color = if (isOnline) EvaNeonGreenDim else EvaAmber,
                    glowRadius = 6f,
                    letterSpacingSp = 0.4f
                ),
                maxLines = 1
            )
            Text(
                text = modeLabel,
                style = hudGlowStyle(
                    sizeSp = 11.5f,
                    weight = FontWeight.SemiBold,
                    color = EvaNeonGreen,
                    glowRadius = 8f,
                    letterSpacingSp = 0.5f
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SubtleBoundingBoxesOverlay(
    objects: List<DetectedObject>,
    frameWidth: Int,
    frameHeight: Int,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier = modifier) {
        val density = LocalDensity.current
        val viewWidthPx = with(density) { maxWidth.toPx() }
        val viewHeightPx = with(density) { maxHeight.toPx() }

        objects.forEach { detected ->
            val box = detected.box ?: return@forEach
            key(detected.id) {
                val mapped = CameraFrameHolder.mapBoxToFillCenterPreview(
                    box = box,
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    viewWidth = viewWidthPx,
                    viewHeight = viewHeightPx
                )
                val badgeLabel = buildString {
                    append(detected.label)
                    detected.confidence?.let { conf ->
                        if (conf > 0.05f) append(" ${(conf * 100).roundToInt()}%")
                    }
                }
                SubtleAnimatedObjectBox(
                    label = badgeLabel,
                    targetLeft = mapped.left,
                    targetTop = mapped.top,
                    targetRight = mapped.right,
                    targetBottom = mapped.bottom,
                    maxViewWidth = viewWidthPx
                )
            }
        }
    }
}

@Composable
private fun SubtleAnimatedObjectBox(
    label: String,
    targetLeft: Float,
    targetTop: Float,
    targetRight: Float,
    targetBottom: Float,
    maxViewWidth: Float
) {
    val animSpec = tween<Float>(durationMillis = 150, easing = FastOutSlowInEasing)
    val left by animateFloatAsState(targetLeft, animSpec, label = "box_left")
    val top by animateFloatAsState(targetTop, animSpec, label = "box_top")
    val right by animateFloatAsState(targetRight, animSpec, label = "box_right")
    val bottom by animateFloatAsState(targetBottom, animSpec, label = "box_bottom")

    val boxW = (right - left).coerceAtLeast(20f)
    val boxH = (bottom - top).coerceAtLeast(20f)

    Canvas(modifier = Modifier.fillMaxSize()) {
        val strokePx = 1.2.dp.toPx()
        val cornerPx = 6.dp.toPx()
        drawRoundRect(
            color = EvaNeonGreen.copy(alpha = 0.62f),
            topLeft = Offset(left, top),
            size = Size(boxW, boxH),
            cornerRadius = CornerRadius(cornerPx, cornerPx),
            style = Stroke(width = strokePx)
        )
    }

    val density = LocalDensity.current
    val labelHeightPx = with(density) { 18.dp.toPx() }
    val labelTopPx = (top - labelHeightPx - with(density) { 3.dp.toPx() }).coerceAtLeast(
        with(density) { 42.dp.toPx() }
    )
    val labelLeftPx = left.coerceIn(
        with(density) { 8.dp.toPx() },
        (maxViewWidth - with(density) { 150.dp.toPx() }).coerceAtLeast(8f)
    )

    Text(
        text = label,
        style = hudGlowStyle(
            sizeSp = 11.5f,
            weight = FontWeight.Medium,
            color = EvaNeonGreen.copy(alpha = 0.90f),
            glowRadius = 8f
        ),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.offset { IntOffset(labelLeftPx.roundToInt(), labelTopPx.roundToInt()) }
    )
}

@Composable
private fun PermissionRationaleOverlay(
    onRequestPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            .background(GlassesBlack)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 460.dp)
        ) {
            Text(
                text = stringResource(R.string.perm_title),
                style = hudGlowStyle(sizeSp = 20f, weight = FontWeight.Bold),
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(R.string.perm_body),
                color = EvaTextSecondary,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                textAlign = TextAlign.Center
            )
            Button(
                onClick = onRequestPermissions,
                colors = ButtonDefaults.buttonColors(containerColor = EvaNeonGreen, contentColor = GlassesBlack),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("grant_permissions_button")
            ) {
                Text(
                    text = stringResource(R.string.perm_grant_button),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
            }
            OutlinedButton(
                onClick = onOpenAppSettings,
                border = BorderStroke(1.dp, EvaBorderSubtle),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = EvaTextSecondary),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("open_settings_button")
            ) {
                Text(text = stringResource(R.string.perm_open_settings))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EvaSettingsBottomSheet(
    uiState: EvaHudUiState,
    onDismiss: () -> Unit,
    onOpenModelSetup: () -> Unit,
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
    onLanguageSelected: (EvaLanguage) -> Unit,
    onScanSpeedSelected: (ScanSpeed) -> Unit,
    onVoiceToggle: (Boolean) -> Unit,
    onWakeWordToggle: (Boolean) -> Unit,
    onBoxesToggle: (Boolean) -> Unit,
    onLiveAudioToggle: (Boolean) -> Unit,
    onLocalOnlyToggle: (Boolean) -> Unit,
    onTtsVoiceSelected: (String?) -> Unit,
    onTtsRateChanged: (Float) -> Unit,
    onTtsPitchChanged: (Float) -> Unit,
    onOpenNotificationAccess: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var apiKeyDraft by remember { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = GlassesSurface,
        contentColor = EvaTextPrimary
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .verticalScroll(rememberScrollState())
                .testTag("eva_settings_sheet")
        ) {
            Text(
                text = stringResource(R.string.settings_title),
                style = hudGlowStyle(sizeSp = 18f, weight = FontWeight.Bold)
            )

            // Runtime Hardware & Gemini Usage Monitor summary
            Text(
                text = "Hardware: ${uiState.hardwareProfile.compactHeaderSummary} · Thermal: ${uiState.hardwareProfile.thermalState.display}\n" +
                    "AI Usage: ${uiState.geminiUsage.localHandledCount} local · ${uiState.geminiUsage.requestCount} Gemini req · ${uiState.geminiUsage.totalTokens} tokens · ${uiState.geminiUsage.cacheHits} cache hits",
                color = EvaNeonGreenDim,
                fontFamily = JetBrainsMonoFontFamily,
                fontSize = 11.sp,
                modifier = Modifier.testTag("settings_usage_summary")
            )

            // Open AI Model Setup & Downloads button
            Button(
                onClick = onOpenModelSetup,
                colors = ButtonDefaults.buttonColors(containerColor = EvaNeonGreenSoft, contentColor = EvaNeonGreen),
                border = BorderStroke(1.dp, EvaNeonGreen),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("settings_open_model_setup_button")
            ) {
                Text(stringResource(R.string.settings_open_model_setup), fontWeight = FontWeight.SemiBold)
            }

            // Language selection
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.settings_language_section),
                    color = EvaTextSecondary,
                    style = MaterialTheme.typography.labelLarge
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    EvaLanguage.entries.forEach { lang ->
                        val selected = uiState.settings.language == lang
                        FilterChip(
                            selected = selected,
                            onClick = { onLanguageSelected(lang) },
                            label = { Text(lang.displayName) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = EvaNeonGreenSoft,
                                selectedLabelColor = EvaNeonGreen,
                                labelColor = EvaTextSecondary
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = selected,
                                borderColor = EvaBorderSubtle,
                                selectedBorderColor = EvaNeonGreen
                            ),
                            modifier = Modifier.testTag("lang_chip_${lang.storageKey}")
                        )
                    }
                }
            }

            // Toggles
            SettingsSwitchRow(
                label = stringResource(R.string.settings_local_only_toggle),
                checked = uiState.settings.localOnlyMode,
                onCheckedChange = onLocalOnlyToggle,
                tag = "local_only_switch"
            )
            SettingsSwitchRow(
                label = stringResource(R.string.settings_voice_toggle),
                checked = uiState.settings.voiceEnabled,
                onCheckedChange = onVoiceToggle,
                tag = "voice_enabled_switch"
            )
            SettingsSwitchRow(
                label = stringResource(R.string.settings_wake_word_toggle),
                checked = uiState.settings.wakeWordEnabled,
                onCheckedChange = onWakeWordToggle,
                tag = "wake_word_switch"
            )
            SettingsSwitchRow(
                label = stringResource(R.string.settings_boxes_toggle),
                checked = uiState.settings.showBoxes,
                onCheckedChange = onBoxesToggle,
                tag = "boxes_toggle_switch"
            )
            SettingsSwitchRow(
                label = stringResource(R.string.settings_live_audio_toggle),
                checked = uiState.settings.liveAudioEnabled,
                onCheckedChange = onLiveAudioToggle,
                tag = "live_audio_switch"
            )

            // Offline TTS Voice, Speed & Pitch controls
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.settings_tts_voice_section),
                    color = EvaTextSecondary,
                    style = MaterialTheme.typography.labelLarge
                )
                Text(
                    text = uiState.offlineTtsHealth.statusDetail,
                    color = EvaNeonGreenDim,
                    fontSize = 11.sp
                )
                if (uiState.availableOfflineVoices.isNotEmpty()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        uiState.availableOfflineVoices.take(3).forEach { voice ->
                            val selected = uiState.settings.ttsVoiceName == voice.name
                            FilterChip(
                                selected = selected,
                                onClick = { onTtsVoiceSelected(if (selected) null else voice.name) },
                                label = { Text(voice.localeTag, maxLines = 1) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = EvaNeonGreenSoft,
                                    selectedLabelColor = EvaNeonGreen,
                                    labelColor = EvaTextSecondary
                                ),
                                border = FilterChipDefaults.filterChipBorder(
                                    enabled = true,
                                    selected = selected,
                                    borderColor = EvaBorderSubtle,
                                    selectedBorderColor = EvaNeonGreen
                                )
                            )
                        }
                    }
                }
                Text(
                    text = "Speed: ${String.format(Locale.US, "%.2fx", uiState.settings.ttsSpeechRate)}",
                    color = EvaTextSecondary,
                    fontSize = 12.sp
                )
                Slider(
                    value = uiState.settings.ttsSpeechRate,
                    onValueChange = onTtsRateChanged,
                    valueRange = 0.7f..1.5f,
                    colors = SliderDefaults.colors(thumbColor = EvaNeonGreen, activeTrackColor = EvaNeonGreen),
                    modifier = Modifier.testTag("tts_rate_slider")
                )
                Text(
                    text = "Pitch: ${String.format(Locale.US, "%.2f", uiState.settings.ttsPitch)}",
                    color = EvaTextSecondary,
                    fontSize = 12.sp
                )
                Slider(
                    value = uiState.settings.ttsPitch,
                    onValueChange = onTtsPitchChanged,
                    valueRange = 0.75f..1.35f,
                    colors = SliderDefaults.colors(thumbColor = EvaNeonGreen, activeTrackColor = EvaNeonGreen),
                    modifier = Modifier.testTag("tts_pitch_slider")
                )
            }

            OutlinedButton(
                onClick = onOpenNotificationAccess,
                border = BorderStroke(1.dp, EvaBorderSubtle),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = EvaNeonGreen),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("notification_access_button")
            ) {
                Text(text = stringResource(R.string.perm_notif_access_button), style = MaterialTheme.typography.labelMedium)
            }

            // Optional Gemini Cloud API Key
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.settings_api_key_section) +
                        (uiState.maskedApiKey?.let { " ($it)" } ?: " (Not set)"),
                    color = EvaTextSecondary,
                    style = MaterialTheme.typography.labelLarge
                )
                OutlinedTextField(
                    value = apiKeyDraft,
                    onValueChange = { apiKeyDraft = it },
                    placeholder = { Text(stringResource(R.string.setup_api_key_hint)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = EvaNeonGreen,
                        unfocusedBorderColor = EvaBorderSubtle,
                        focusedTextColor = EvaTextPrimary,
                        unfocusedTextColor = EvaTextPrimary,
                        cursorColor = EvaNeonGreen
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_api_key_input")
                )
                if (!uiState.apiKeyError.isNullOrBlank()) {
                    Text(text = uiState.apiKeyError, color = EvaSafetyRed, style = MaterialTheme.typography.bodySmall)
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Button(
                        onClick = {
                            if (apiKeyDraft.isNotBlank()) {
                                onSaveApiKey(apiKeyDraft)
                                apiKeyDraft = ""
                            }
                        },
                        enabled = apiKeyDraft.trim().length >= 16,
                        colors = ButtonDefaults.buttonColors(containerColor = EvaNeonGreen, contentColor = GlassesBlack),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("settings_save_key_button")
                    ) {
                        Text(stringResource(R.string.settings_save_key))
                    }
                    OutlinedButton(
                        onClick = onClearApiKey,
                        border = BorderStroke(1.dp, EvaSafetyRed),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = EvaSafetyRed),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("settings_clear_key_button")
                    ) {
                        Text(stringResource(R.string.settings_clear_key))
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tag: String
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(text = label, color = EvaTextPrimary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = GlassesBlack, checkedTrackColor = EvaNeonGreen),
            modifier = Modifier.testTag(tag)
        )
    }
}
