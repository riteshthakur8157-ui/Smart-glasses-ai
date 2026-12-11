package com.example.ui.components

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
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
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
import com.example.ai.ScanSpeed
import com.example.hardware.CameraFrameHolder
import com.example.ui.theme.EvaAmber
import com.example.ui.theme.EvaBorderSubtle
import com.example.ui.theme.EvaNeonGreen
import com.example.ui.theme.EvaNeonGreenSoft
import com.example.ui.theme.EvaSafetyBacking
import com.example.ui.theme.EvaSafetyRed
import com.example.ui.theme.EvaTextPrimary
import com.example.ui.theme.EvaTextSecondary
import com.example.ui.theme.GlassesBacking
import com.example.ui.theme.GlassesBlack
import com.example.ui.theme.GlassesLabelBacking
import com.example.ui.theme.GlassesSurface
import com.example.viewmodel.EvaHudUiState
import kotlin.math.roundToInt

/**
 * Minimal smart-glasses AR HUD overlay:
 * - Full-screen gesture surface: Tap = Ask, Long-press = Pause/Resume, Swipe-up = Settings
 * - Top debug telemetry line: status, model used, latency, object count
 * - Top-right status dot (long-press triggers "Test AI" one-shot diagnostic scan)
 * - Thin neon-green (#00FF66) rounded bounding boxes + short labels mapped with FILL_CENTER math
 * - Bottom high-contrast caption bar
 */
@Composable
fun EvaGlassesHudScreen(
    uiState: EvaHudUiState,
    frameHolder: CameraFrameHolder,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    onTestAiLongPress: () -> Unit,
    onDismissTestAiReport: () -> Unit,
    onSwipeUpSettings: () -> Unit,
    onDismissSettings: () -> Unit,
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onLanguageSelected: (EvaLanguage) -> Unit,
    onScanSpeedSelected: (ScanSpeed) -> Unit,
    onVoiceToggle: (Boolean) -> Unit,
    onWakeWordToggle: (Boolean) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(GlassesBlack)
    ) {
        if (uiState.hasApiKey) {
            CameraBackgroundLayer(
                cameraGranted = uiState.permissions.cameraGranted,
                frameHolder = frameHolder,
                modifier = Modifier.fillMaxSize()
            )
        }

        if (!uiState.hasApiKey) {
            FirstRunApiKeyScreen(
                errorText = uiState.apiKeyError,
                isVerifying = uiState.isVerifyingApiKey,
                onSaveApiKey = onSaveApiKey
            )
            return@Box
        }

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
            BoundingBoxesOverlay(
                objects = uiState.detectedObjects,
                frameWidth = uiState.frameWidth,
                frameHeight = uiState.frameHeight,
                modifier = Modifier.fillMaxSize()
            )

            // Small top debug line: last request status • model used • latency • object count
            TopDebugTelemetryLine(
                metrics = uiState.debugMetrics,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(top = 12.dp, start = 14.dp, end = 96.dp)
            )

            // Top-right status dot (long-press triggers "Test AI") + small mic pulse
            TopMinimalIndicators(
                status = uiState.status,
                isListening = uiState.isListening,
                onTestAiLongPress = onTestAiLongPress,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 10.dp, end = 12.dp)
            )

            // Safety hazard banner when present
            AnimatedVisibility(
                visible = !uiState.safetyAlert.isNullOrBlank(),
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(250)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 48.dp, start = 16.dp, end = 16.dp)
            ) {
                val alertText = uiState.safetyAlert.orEmpty()
                val alertCd = stringResource(R.string.cd_safety_alert)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .testTag("safety_alert_banner")
                        .semantics { contentDescription = "$alertCd: $alertText" }
                        .clip(RoundedCornerShape(12.dp))
                        .background(EvaSafetyBacking)
                        .border(1.5.dp, EvaSafetyRed, RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = null,
                        tint = EvaSafetyRed,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = alertText,
                        color = EvaTextPrimary,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Full result / error report card when "Test AI" is triggered
            if (!uiState.testAiReport.isNullOrBlank()) {
                TestAiReportCard(
                    report = uiState.testAiReport,
                    onDismiss = onDismissTestAiReport,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 20.dp)
                )
            }

            // Visible OCR text & translation chip
            AnimatedVisibility(
                visible = !uiState.ocrText.isNullOrBlank(),
                enter = fadeIn(tween(160)),
                exit = fadeOut(tween(200)),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 86.dp, start = 18.dp, end = 18.dp)
            ) {
                val ocr = uiState.ocrText.orEmpty()
                val trans = uiState.ocrTranslation
                Box(
                    modifier = Modifier
                        .widthIn(max = 560.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(GlassesBacking)
                        .border(1.dp, EvaNeonGreen, RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                        .testTag("ocr_context_pill")
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "OCR: \"$ocr\"",
                            color = EvaNeonGreen,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!trans.isNullOrBlank()) {
                            Text(
                                text = "→ $trans",
                                color = EvaTextPrimary,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Bottom high-contrast caption line (partial transcript never blocks auto-scan captions)
            val displayCaption = when {
                uiState.isListening && uiState.partialTranscript.isNotBlank() -> uiState.partialTranscript
                uiState.caption.isNotBlank() -> uiState.caption
                uiState.isListening -> when (uiState.settings.language) {
                    EvaLanguage.ENGLISH -> "Listening…"
                    EvaLanguage.HINDI -> "सुन रही हूँ…"
                    EvaLanguage.HINGLISH -> "Sun rahi hoon…"
                }
                else -> ""
            }

            AnimatedVisibility(
                visible = displayCaption.isNotBlank(),
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(220)),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 22.dp)
            ) {
                val isErrorCaption = uiState.status == EvaScanStatus.ERROR || uiState.status == EvaScanStatus.OFFLINE
                Box(
                    modifier = Modifier
                        .widthIn(max = 600.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(GlassesBacking)
                        .border(
                            1.dp,
                            if (isErrorCaption) EvaSafetyRed else EvaBorderSubtle,
                            RoundedCornerShape(14.dp)
                        )
                        .padding(horizontal = 18.dp, vertical = 12.dp)
                        .testTag("bottom_caption_bar")
                ) {
                    Text(
                        text = displayCaption,
                        color = when {
                            uiState.isListening && uiState.partialTranscript.isNotBlank() -> EvaNeonGreen
                            isErrorCaption -> EvaSafetyRed
                            else -> EvaTextPrimary
                        },
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = 19.sp,
                            lineHeight = 25.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        if (uiState.isSettingsSheetOpen) {
            EvaSettingsBottomSheet(
                uiState = uiState,
                onDismiss = onDismissSettings,
                onSaveApiKey = onSaveApiKey,
                onClearApiKey = onClearApiKey,
                onLanguageSelected = onLanguageSelected,
                onScanSpeedSelected = onScanSpeedSelected,
                onVoiceToggle = onVoiceToggle,
                onWakeWordToggle = onWakeWordToggle
            )
        }
    }
}

@Composable
private fun TopDebugTelemetryLine(
    metrics: EvaDebugMetrics,
    modifier: Modifier = Modifier
) {
    val lineColor = when {
        metrics.lastStatus.startsWith("OK") -> EvaNeonGreen
        metrics.lastStatus.startsWith("ERR") ||
            metrics.lastStatus == "BAD JSON" ||
            metrics.lastStatus == "OFFLINE" ||
            metrics.lastStatus == "TIMEOUT" -> EvaSafetyRed
        else -> EvaTextSecondary
    }
    val firstTokenStr = if (metrics.firstTokenLatencyMs > 0L) " (${metrics.firstTokenLatencyMs}ms)" else ""
    val summary = "${metrics.lastStatus} • ${metrics.modelUsed} • ${metrics.latencyMs}ms$firstTokenStr • ${metrics.objectCount} obj • ${metrics.hardwareSource}"
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(GlassesBacking)
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .testTag("top_debug_line")
    ) {
        Text(
            text = summary,
            color = lineColor,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun TestAiReportCard(
    report: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .widthIn(max = 480.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xEB070C09))
            .border(1.5.dp, EvaNeonGreen, RoundedCornerShape(14.dp))
            .padding(14.dp)
            .testTag("test_ai_report_card")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "Test AI",
                color = EvaNeonGreen,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Close Test AI",
                    tint = EvaTextSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        Text(
            text = report,
            color = EvaTextPrimary,
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
        )
    }
}

@Composable
private fun BoundingBoxesOverlay(
    objects: List<DetectedObject>,
    frameWidth: Int,
    frameHeight: Int,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier = modifier) {
        val density = LocalDensity.current
        val viewWidthPx = with(density) { maxWidth.toPx() }
        val viewHeightPx = with(density) { maxHeight.toPx() }

        val boxed = objects.filter { it.box != null }
        val unboxed = objects.filter { it.box == null }

        boxed.forEach { detected ->
            val box = detected.box ?: return@forEach
            key(detected.id) {
                val mapped = CameraFrameHolder.mapBoxToFillCenterPreview(
                    box = box,
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    viewWidth = viewWidthPx,
                    viewHeight = viewHeightPx
                )
                AnimatedObjectBox(
                    label = detected.label,
                    description = detected.description,
                    targetLeft = mapped.left,
                    targetTop = mapped.top,
                    targetRight = mapped.right,
                    targetBottom = mapped.bottom,
                    maxViewWidth = viewWidthPx
                )
            }
        }

        if (unboxed.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(top = 42.dp, start = 14.dp, end = 14.dp)
            ) {
                unboxed.take(3).forEach { unboxedObj ->
                    val text = if (!unboxedObj.description.isNullOrBlank()) {
                        "${unboxedObj.label}: ${unboxedObj.description}"
                    } else {
                        unboxedObj.label
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(GlassesLabelBacking)
                            .border(1.dp, EvaNeonGreen, RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = text,
                            color = EvaNeonGreen,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AnimatedObjectBox(
    label: String,
    description: String?,
    targetLeft: Float,
    targetTop: Float,
    targetRight: Float,
    targetBottom: Float,
    maxViewWidth: Float
) {
    val animSpec = tween<Float>(durationMillis = 220, easing = FastOutSlowInEasing)
    val left by animateFloatAsState(targetLeft, animSpec, label = "box_left")
    val top by animateFloatAsState(targetTop, animSpec, label = "box_top")
    val right by animateFloatAsState(targetRight, animSpec, label = "box_right")
    val bottom by animateFloatAsState(targetBottom, animSpec, label = "box_bottom")

    val boxW = (right - left).coerceAtLeast(24f)
    val boxH = (bottom - top).coerceAtLeast(24f)

    Canvas(modifier = Modifier.fillMaxSize()) {
        val strokePx = 2.dp.toPx()
        val cornerPx = 10.dp.toPx()
        drawRoundRect(
            color = EvaNeonGreen,
            topLeft = Offset(left, top),
            size = Size(boxW, boxH),
            cornerRadius = CornerRadius(cornerPx, cornerPx),
            style = Stroke(width = strokePx)
        )
    }

    val density = LocalDensity.current
    val labelHeightPx = with(density) { 32.dp.toPx() }
    val labelTopPx = (top - labelHeightPx - with(density) { 4.dp.toPx() }).coerceAtLeast(
        with(density) { 44.dp.toPx() }
    )
    val labelLeftPx = left.coerceIn(
        with(density) { 8.dp.toPx() },
        (maxViewWidth - with(density) { 180.dp.toPx() }).coerceAtLeast(8f)
    )

    val labelText = if (!description.isNullOrBlank()) "$label • $description" else label

    Box(
        modifier = Modifier
            .offset { IntOffset(labelLeftPx.roundToInt(), labelTopPx.roundToInt()) }
            .clip(RoundedCornerShape(8.dp))
            .background(GlassesLabelBacking)
            .border(1.dp, EvaNeonGreen, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            text = labelText,
            color = EvaNeonGreen,
            style = MaterialTheme.typography.labelLarge.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun TopMinimalIndicators(
    status: EvaScanStatus,
    isListening: Boolean,
    onTestAiLongPress: () -> Unit,
    modifier: Modifier = Modifier
) {
    val dotColor = when (status) {
        EvaScanStatus.SCANNING,
        EvaScanStatus.SPEAKING,
        EvaScanStatus.LISTENING -> EvaNeonGreen
        EvaScanStatus.THINKING -> Color(0xFF66FFB2)
        EvaScanStatus.PAUSED,
        EvaScanStatus.BATTERY_SAVER -> EvaAmber
        EvaScanStatus.OFFLINE,
        EvaScanStatus.ERROR -> EvaSafetyRed
        EvaScanStatus.NEEDS_KEY,
        EvaScanStatus.NEEDS_PERMISSION -> EvaTextSecondary
    }

    val statusCd = stringResource(R.string.cd_status_indicator)
    val listenCd = stringResource(R.string.cd_listening_indicator)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
    ) {
        if (isListening) {
            val infiniteTransition = rememberInfiniteTransition(label = "mic_pulse")
            val pulseScale by infiniteTransition.animateFloat(
                initialValue = 0.92f,
                targetValue = 1.16f,
                animationSpec = infiniteRepeatable(
                    animation = tween(550, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "mic_scale"
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(34.dp)
                    .scale(pulseScale)
                    .clip(CircleShape)
                    .background(GlassesBacking)
                    .border(1.5.dp, EvaNeonGreen, CircleShape)
                    .testTag("mic_listening_indicator")
                    .semantics { contentDescription = listenCd }
            ) {
                Icon(
                    imageVector = Icons.Filled.Mic,
                    contentDescription = null,
                    tint = EvaNeonGreen,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        // Long-press on status dot (or tap "Test AI") triggers one-shot AI diagnostic scan
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(GlassesBacking)
                .border(1.dp, EvaBorderSubtle, RoundedCornerShape(14.dp))
                .pointerInput(Unit) {
                    detectTapGestures(
                        onLongPress = { onTestAiLongPress() }
                    )
                }
                .clickable(onClick = onTestAiLongPress)
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .testTag("status_dot")
                .semantics { contentDescription = "$statusCd: ${status.name}. Hold for Test AI" }
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = "Test AI",
                color = EvaTextSecondary,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp)
            )
        }
    }
}

@Composable
private fun FirstRunApiKeyScreen(
    errorText: String?,
    isVerifying: Boolean,
    onSaveApiKey: (String) -> Unit
) {
    var keyInput by remember { mutableStateOf("") }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            .background(GlassesBlack)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(24.dp)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 460.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Text(
                text = stringResource(R.string.setup_title),
                color = EvaNeonGreen,
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold
                ),
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(R.string.setup_subtitle),
                color = EvaTextSecondary,
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                textAlign = TextAlign.Center
            )

            OutlinedTextField(
                value = keyInput,
                onValueChange = { keyInput = it },
                label = { Text(stringResource(R.string.setup_api_key_label)) },
                placeholder = { Text(stringResource(R.string.setup_api_key_hint)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onSaveApiKey(keyInput) }),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = EvaNeonGreen,
                    unfocusedBorderColor = EvaBorderSubtle,
                    focusedLabelColor = EvaNeonGreen,
                    unfocusedLabelColor = EvaTextSecondary,
                    focusedTextColor = EvaTextPrimary,
                    unfocusedTextColor = EvaTextPrimary,
                    cursorColor = EvaNeonGreen
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("first_run_api_key_input")
            )

            if (!errorText.isNullOrBlank()) {
                Text(
                    text = errorText,
                    color = EvaSafetyRed,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
            }

            Button(
                onClick = { onSaveApiKey(keyInput) },
                enabled = keyInput.trim().length >= 16 && !isVerifying,
                colors = ButtonDefaults.buttonColors(
                    containerColor = EvaNeonGreen,
                    contentColor = GlassesBlack
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("first_run_continue_button")
            ) {
                if (isVerifying) {
                    CircularProgressIndicator(
                        color = GlassesBlack,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp)
                    )
                } else {
                    Text(
                        text = stringResource(R.string.setup_continue),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                    )
                }
            }
        }
    }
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
                color = EvaNeonGreen,
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(R.string.perm_body),
                color = EvaTextPrimary,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center
            )
            Button(
                onClick = onRequestPermissions,
                colors = ButtonDefaults.buttonColors(
                    containerColor = EvaNeonGreen,
                    contentColor = GlassesBlack
                ),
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
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
    onLanguageSelected: (EvaLanguage) -> Unit,
    onScanSpeedSelected: (ScanSpeed) -> Unit,
    onVoiceToggle: (Boolean) -> Unit,
    onWakeWordToggle: (Boolean) -> Unit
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
            verticalArrangement = Arrangement.spacedBy(16.dp),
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
                color = EvaNeonGreen,
                style = MaterialTheme.typography.titleLarge
            )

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

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.settings_scan_speed_section),
                    color = EvaTextSecondary,
                    style = MaterialTheme.typography.labelLarge
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    ScanSpeed.entries.forEach { speed ->
                        val selected = uiState.settings.scanSpeed == speed
                        FilterChip(
                            selected = selected,
                            onClick = { onScanSpeedSelected(speed) },
                            label = { Text(speed.displayName) },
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
                            modifier = Modifier.testTag("speed_chip_${speed.storageKey}")
                        )
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = stringResource(R.string.settings_voice_toggle),
                    color = EvaTextPrimary,
                    style = MaterialTheme.typography.bodyLarge
                )
                Switch(
                    checked = uiState.settings.voiceEnabled,
                    onCheckedChange = onVoiceToggle,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = GlassesBlack,
                        checkedTrackColor = EvaNeonGreen
                    ),
                    modifier = Modifier.testTag("voice_enabled_switch")
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = stringResource(R.string.settings_wake_word_toggle),
                    color = EvaTextPrimary,
                    style = MaterialTheme.typography.bodyLarge
                )
                Switch(
                    checked = uiState.settings.wakeWordEnabled,
                    onCheckedChange = onWakeWordToggle,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = GlassesBlack,
                        checkedTrackColor = EvaNeonGreen
                    ),
                    modifier = Modifier.testTag("wake_word_switch")
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.settings_api_key_section) +
                        (uiState.maskedApiKey?.let { " ($it)" } ?: ""),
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
                    Text(
                        text = uiState.apiKeyError,
                        color = EvaSafetyRed,
                        style = MaterialTheme.typography.bodySmall
                    )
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
                        colors = ButtonDefaults.buttonColors(
                            containerColor = EvaNeonGreen,
                            contentColor = GlassesBlack
                        ),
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
