package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.hardware.DeviceHardwareProfile
import com.example.hardware.LocalTtsHealth
import com.example.hardware.SpeechWakeWordManager
import com.example.ui.theme.EvaAmber
import com.example.ui.theme.EvaBorderSubtle
import com.example.ui.theme.EvaNeonGreen
import com.example.ui.theme.EvaNeonGreenDim
import com.example.ui.theme.EvaNeonGreenSoft
import com.example.ui.theme.EvaSafetyRed
import com.example.ui.theme.EvaTextPrimary
import com.example.ui.theme.EvaTextSecondary
import com.example.ui.theme.GlassesBlack
import com.example.ui.theme.GlassesSurface
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.vision.ModelDownloadPhase
import com.example.vision.ModelSelfTestResult
import com.example.vision.VisionPsyDownloadState
import com.example.vision.VisionPsyModelManager

/**
 * First-Launch & On-Demand "Smart Glasses AI Setup" Screen.
 * Displays real runtime hardware telemetry, 3 local AI module cards
 * (VisionPsy-Nano-460M-Flash, Bundled ML Kit Object Detection + OCR, and Local Offline Voice),
 * resumable model downloads with Pause/Resume/Cancel/Retry, storage check, and real self-test verification.
 */
@Composable
fun SmartGlassesAiSetupScreen(
    hardwareProfile: DeviceHardwareProfile,
    visionPsyState: VisionPsyDownloadState,
    mlKitSelfTest: ModelSelfTestResult?,
    ocrSelfTest: ModelSelfTestResult?,
    ttsHealth: LocalTtsHealth,
    sttCapability: SpeechWakeWordManager.Companion.OfflineSttCapability,
    isRunningVerification: Boolean,
    hasApiKey: Boolean,
    onDownloadRequiredModels: () -> Unit,
    onPauseVisionPsy: () -> Unit,
    onResumeVisionPsy: () -> Unit,
    onCancelVisionPsy: () -> Unit,
    onDeleteVisionPsy: () -> Unit,
    onRunSelfTests: () -> Unit,
    onContinueToHud: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        contentAlignment = Alignment.TopCenter,
        modifier = modifier
            .fillMaxSize()
            .background(GlassesBlack)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 16.dp)
                .testTag("ai_model_setup_screen")
        ) {
            // Header
            Text(
                text = stringResource(R.string.model_setup_title),
                color = EvaNeonGreen,
                fontFamily = JetBrainsMonoFontFamily,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.model_setup_subtitle),
                color = EvaTextSecondary,
                style = MaterialTheme.typography.bodyMedium
            )

            // Runtime Hardware Profile Card
            Card(
                colors = CardDefaults.cardColors(containerColor = GlassesSurface),
                border = BorderStroke(1.dp, EvaBorderSubtle),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("device_hardware_card")
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(14.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Memory,
                            contentDescription = "Device Hardware",
                            tint = EvaNeonGreen,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "${hardwareProfile.manufacturer} ${hardwareProfile.model}",
                            color = EvaTextPrimary,
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = "SoC: ${hardwareProfile.socName} · ${hardwareProfile.cpuCores} Cores · ${hardwareProfile.accelerationSummary}",
                        color = EvaNeonGreenDim,
                        fontFamily = JetBrainsMonoFontFamily,
                        fontSize = 11.sp
                    )
                    Text(
                        text = "RAM: ${hardwareProfile.totalRamGbLabel} (${hardwareProfile.availableRamGbLabel}) · Storage: ${hardwareProfile.availableStorageGbLabel}",
                        color = EvaTextSecondary,
                        fontFamily = JetBrainsMonoFontFamily,
                        fontSize = 11.sp
                    )
                    Text(
                        text = "Android ${hardwareProfile.androidVersion} (API ${hardwareProfile.sdkInt}) · Thermal: ${hardwareProfile.thermalState.display} · Policy: ${hardwareProfile.throttlePolicy.reason}",
                        color = EvaTextSecondary,
                        fontFamily = JetBrainsMonoFontFamily,
                        fontSize = 10.5.sp
                    )
                }
            }

            // Card A: VisionPsy-Nano-460M-Flash
            SetupModelCard(
                icon = Icons.Outlined.Visibility,
                title = visionPsyState.modelName,
                purpose = "Local Vision AI Weights (${visionPsyState.quantization})",
                sizeText = "Size: ${visionPsyState.sizeLabelMb} · Free: ${VisionPsyModelManager.formatMb(visionPsyState.availableStorageBytes)}",
                statusBadge = when (visionPsyState.phase) {
                    ModelDownloadPhase.INSTALLED -> "INSTALLED"
                    ModelDownloadPhase.DOWNLOADING -> "DOWNLOADING"
                    ModelDownloadPhase.VERIFYING -> "VERIFYING"
                    ModelDownloadPhase.PAUSED -> "PAUSED"
                    ModelDownloadPhase.FAILED -> "FAILED"
                    ModelDownloadPhase.CHECKING_METADATA -> "CHECKING"
                    ModelDownloadPhase.NOT_INSTALLED -> "NOT INSTALLED"
                },
                statusColor = when (visionPsyState.phase) {
                    ModelDownloadPhase.INSTALLED -> EvaNeonGreen
                    ModelDownloadPhase.FAILED -> EvaSafetyRed
                    ModelDownloadPhase.PAUSED -> EvaAmber
                    else -> EvaNeonGreenDim
                },
                detailLine = visionPsyState.verificationStatus,
                compatibilityNote = visionPsyState.nativeRuntimeStatus,
                errorLine = visionPsyState.errorMessage,
                cardTag = "model_card_visionpsy"
            ) {
                if (visionPsyState.phase == ModelDownloadPhase.DOWNLOADING ||
                    visionPsyState.phase == ModelDownloadPhase.PAUSED ||
                    visionPsyState.phase == ModelDownloadPhase.VERIFYING
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LinearProgressIndicator(
                            progress = { visionPsyState.progressFraction },
                            color = EvaNeonGreen,
                            trackColor = EvaBorderSubtle,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = "${visionPsyState.downloadedLabelMb} / ${visionPsyState.sizeLabelMb} (${(visionPsyState.progressFraction * 100).toInt()}%)",
                            color = EvaNeonGreenDim,
                            fontFamily = JetBrainsMonoFontFamily,
                            fontSize = 11.sp
                        )
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    when (visionPsyState.phase) {
                        ModelDownloadPhase.DOWNLOADING, ModelDownloadPhase.CHECKING_METADATA -> {
                            OutlinedButton(
                                onClick = onPauseVisionPsy,
                                border = BorderStroke(1.dp, EvaAmber),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = EvaAmber),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("visionpsy_pause_button")
                            ) {
                                Icon(Icons.Outlined.Pause, contentDescription = "Pause", modifier = Modifier.size(16.dp))
                                Spacer(Modifier.size(6.dp))
                                Text("Pause")
                            }
                            OutlinedButton(
                                onClick = onCancelVisionPsy,
                                border = BorderStroke(1.dp, EvaSafetyRed),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = EvaSafetyRed),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("visionpsy_cancel_button")
                            ) {
                                Text("Cancel")
                            }
                        }
                        ModelDownloadPhase.PAUSED, ModelDownloadPhase.FAILED -> {
                            Button(
                                onClick = onResumeVisionPsy,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = EvaNeonGreen,
                                    contentColor = GlassesBlack
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("visionpsy_resume_button")
                            ) {
                                Icon(Icons.Outlined.PlayArrow, contentDescription = "Resume", modifier = Modifier.size(16.dp))
                                Spacer(Modifier.size(6.dp))
                                Text(if (visionPsyState.phase == ModelDownloadPhase.FAILED) "Retry" else "Resume")
                            }
                            OutlinedButton(
                                onClick = onCancelVisionPsy,
                                border = BorderStroke(1.dp, EvaBorderSubtle),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = EvaTextSecondary),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("visionpsy_cancel_button")
                            ) {
                                Text("Cancel")
                            }
                        }
                        ModelDownloadPhase.INSTALLED -> {
                            OutlinedButton(
                                onClick = onDeleteVisionPsy,
                                border = BorderStroke(1.dp, EvaBorderSubtle),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = EvaTextSecondary),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("visionpsy_delete_button")
                            ) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete Weights", modifier = Modifier.size(16.dp))
                                Spacer(Modifier.size(6.dp))
                                Text("Remove Downloaded Weights")
                            }
                        }
                        ModelDownloadPhase.VERIFYING -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(
                                    color = EvaNeonGreen,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "Verifying GGUF header & SHA-256...",
                                    color = EvaNeonGreenDim,
                                    fontSize = 12.sp
                                )
                            }
                        }
                        ModelDownloadPhase.NOT_INSTALLED -> {
                            OutlinedButton(
                                onClick = onResumeVisionPsy,
                                border = BorderStroke(1.dp, EvaNeonGreen),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = EvaNeonGreen),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("visionpsy_download_button")
                            ) {
                                Icon(Icons.Outlined.CloudDownload, contentDescription = "Download VisionPsy", modifier = Modifier.size(16.dp))
                                Spacer(Modifier.size(6.dp))
                                Text("Download VisionPsy Weights (~365 MB)")
                            }
                        }
                    }
                }
            }

            // Card B: Object Detection & OCR (Bundled ML Kit)
            val mlKitVerified = mlKitSelfTest?.passed == true && ocrSelfTest?.passed == true
            val mlKitDetail = buildString {
                append(mlKitSelfTest?.detail ?: "Bundled ML Kit Object Detection + 400-class Image Labeling ready")
                ocrSelfTest?.let {
                    append("\n")
                    append(it.detail)
                }
            }
            SetupModelCard(
                icon = Icons.Outlined.CheckCircle,
                title = "Object Detection & Local OCR",
                purpose = "ML Kit STREAM_MODE Tracking + Devanagari (Hindi) & Latin (English) OCR",
                sizeText = "Bundled On-Device (~22 MB in APK · 100% Offline)",
                statusBadge = if (mlKitVerified) "READY" else "INSTALLED",
                statusColor = EvaNeonGreen,
                detailLine = mlKitDetail,
                compatibilityNote = "Zero internet required. Runs real-time local bounding boxes & OCR with 0 Gemini calls.",
                errorLine = null,
                cardTag = "model_card_mlkit_ocr",
                actions = {}
            )

            // Card C: Local Voice (Offline STT + Android Offline TTS)
            val voiceReady = ttsHealth.isInitialized && sttCapability.recognizerAvailable
            SetupModelCard(
                icon = Icons.Outlined.Mic,
                title = "Local Voice (Offline STT + TTS)",
                purpose = "Wake words \"Eva\" & \"Alice\" · On-device speech recognition & Android offline TTS",
                sizeText = "Offline Voices Installed: ${ttsHealth.offlineVoiceCount} (Hindi: ${if (ttsHealth.hasOfflineHindi) "Yes" else "Not installed"}, English: ${if (ttsHealth.hasOfflineEnglish) "Yes" else "System"})",
                statusBadge = if (voiceReady) "READY" else "CHECK DEVICE",
                statusColor = if (voiceReady) EvaNeonGreen else EvaAmber,
                detailLine = "${sttCapability.detail}\n${ttsHealth.statusDetail}",
                compatibilityNote = "Ordinary spoken responses use Android offline TTS first (0 Gemini TTS calls).",
                errorLine = null,
                cardTag = "model_card_voice",
                actions = {}
            )

            // Primary Action: Download Required Models & Run Verification
            Button(
                onClick = onDownloadRequiredModels,
                enabled = !isRunningVerification,
                colors = ButtonDefaults.buttonColors(
                    containerColor = EvaNeonGreen,
                    contentColor = GlassesBlack
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("download_required_models_button")
            ) {
                if (isRunningVerification) {
                    CircularProgressIndicator(
                        color = GlassesBlack,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.size(8.dp))
                    Text("Verifying Local Models...", fontWeight = FontWeight.Bold)
                } else {
                    Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = stringResource(R.string.model_setup_download_all),
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedButton(
                    onClick = onRunSelfTests,
                    enabled = !isRunningVerification,
                    border = BorderStroke(1.dp, EvaBorderSubtle),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = EvaNeonGreen),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("verify_local_models_button")
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Verify", modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text("Run Self-Test")
                }

                Button(
                    onClick = onContinueToHud,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = EvaNeonGreenSoft,
                        contentColor = EvaNeonGreen
                    ),
                    border = BorderStroke(1.dp, EvaNeonGreen),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("continue_to_hud_button")
                ) {
                    Text(
                        text = stringResource(R.string.model_setup_continue),
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            Text(
                text = if (hasApiKey) {
                    "Gemini Cloud Brain: Configured (used on-demand only for web search, complex Q&A, or foreign translation)."
                } else {
                    "Gemini Cloud Brain: Not configured (optional — add API key anytime in swipe-up Settings for web search & deep Q&A)."
                },
                color = EvaTextSecondary,
                fontFamily = JetBrainsMonoFontFamily,
                fontSize = 11.sp,
                modifier = Modifier.padding(bottom = 12.dp)
            )
        }
    }
}

@Composable
private fun SetupModelCard(
    icon: ImageVector,
    title: String,
    purpose: String,
    sizeText: String,
    statusBadge: String,
    statusColor: Color,
    detailLine: String,
    compatibilityNote: String,
    errorLine: String?,
    cardTag: String,
    actions: @Composable () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = GlassesSurface),
        border = BorderStroke(1.dp, EvaBorderSubtle),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(cardTag)
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = title,
                        tint = EvaNeonGreen,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = title,
                        color = EvaTextPrimary,
                        fontFamily = JetBrainsMonoFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = statusBadge,
                    color = statusColor,
                    fontFamily = JetBrainsMonoFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp
                )
            }

            Text(
                text = purpose,
                color = EvaTextPrimary,
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = sizeText,
                color = EvaNeonGreenDim,
                fontFamily = JetBrainsMonoFontFamily,
                fontSize = 11.sp
            )
            Text(
                text = detailLine,
                color = EvaTextSecondary,
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = compatibilityNote,
                color = EvaNeonGreenDim.copy(alpha = 0.85f),
                fontFamily = JetBrainsMonoFontFamily,
                fontSize = 10.5.sp
            )
            if (!errorLine.isNullOrBlank()) {
                Text(
                    text = errorLine,
                    color = EvaSafetyRed,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            actions()
        }
    }
}
