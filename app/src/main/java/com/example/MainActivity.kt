package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.HapticFeedbackConstants
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ai.HudMode
import com.example.ai.configureAppCheck
import com.example.hardware.AudioRecorderManager
import com.example.hardware.EvaTtsManager
import com.example.hardware.SpeechListeningState
import com.example.hardware.SpeechWakeWordManager
import com.example.ui.components.BoundingBoxOverlay
import com.example.ui.components.CameraBackgroundLayer
import com.example.ui.components.ConversateModeOverlay
import com.example.ui.components.EvaAiProjectionCard
import com.example.ui.components.EvaCommandBar
import com.example.ui.components.HudBottomModeDock
import com.example.ui.components.HudSideModeRail
import com.example.ui.components.HudTopTelemetryBar
import com.example.ui.components.QuickHubModeOverlay
import com.example.ui.components.TelepromptModeOverlay
import com.example.ui.components.TranslateModeOverlay
import com.example.ui.components.VisionModeOverlay
import com.example.ui.theme.EvaHudTheme
import com.example.viewmodel.EvaHudViewModel
import com.example.viewmodel.HudEffect

class MainActivity : ComponentActivity() {

    private val viewModel: EvaHudViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // STEP 1 (REQUIRED): Configure Firebase App Check with launch intent BEFORE UI, ViewModels, or Firebase calls.
        configureAppCheck(this, intent)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        setContent {
            EvaHudTheme {
                EvaSmartGlassesScreen(viewModel = viewModel)
            }
        }
    }
}

@Composable
private fun EvaSmartGlassesScreen(
    viewModel: EvaHudViewModel
) {
    val context = LocalContext.current
    val view = LocalView.current

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val voiceNotes by viewModel.voiceNotes.collectAsStateWithLifecycle()
    val tasks by viewModel.tasks.collectAsStateWithLifecycle()
    val scripts by viewModel.scripts.collectAsStateWithLifecycle()
    val recordings by viewModel.recordings.collectAsStateWithLifecycle()

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var hasAudioPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasCameraPermission = results[Manifest.permission.CAMERA] ?: hasCameraPermission
        hasAudioPermission = results[Manifest.permission.RECORD_AUDIO] ?: hasAudioPermission
    }

    // Request rear camera + mic access on launch for seamless AR smart glasses boot
    LaunchedEffect(Unit) {
        val needed = buildList {
            if (!hasCameraPermission) add(Manifest.permission.CAMERA)
            if (!hasAudioPermission) add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    // Hardware managers kept cleanly decoupled from Gemini logic
    val recorderManager = remember { AudioRecorderManager(context.applicationContext) }
    val isRecording by recorderManager.isRecording.collectAsStateWithLifecycle()
    val recordingSeconds by recorderManager.elapsedSeconds.collectAsStateWithLifecycle()
    val recordingAmplitude by recorderManager.amplitude.collectAsStateWithLifecycle()
    val playingPath by recorderManager.playingPath.collectAsStateWithLifecycle()

    var speechManagerRef by remember { mutableStateOf<SpeechWakeWordManager?>(null) }

    val ttsManager = remember {
        EvaTtsManager(
            context = context.applicationContext,
            onSpeakingStateChanged = { speaking ->
                if (speaking) {
                    speechManagerRef?.pauseTemporarily()
                } else if (!recorderManager.isRecording.value) {
                    speechManagerRef?.resumeIfEnabled(prefs.wakeWordEnabled && hasAudioPermission)
                }
            }
        )
    }

    val speechManager = remember {
        SpeechWakeWordManager(
            context = context.applicationContext,
            onWakeTriggered = { viewModel.onWakeWordDetected() },
            onCommandCaptured = { cmd -> viewModel.submitEvaCommand(cmd) },
            onContinuousSpeechLine = { line -> viewModel.onContinuousSpeechCaptured(line) }
        ).also { speechManagerRef = it }
    }

    val speechState by speechManager.state.collectAsStateWithLifecycle()
    val partialSpeech by speechManager.partialText.collectAsStateWithLifecycle()
    val rmsLevel by speechManager.rmsLevel.collectAsStateWithLifecycle()

    DisposableEffect(Unit) {
        onDispose {
            speechManager.destroy()
            recorderManager.release()
            ttsManager.shutdown()
        }
    }

    // Sync wake-word continuous standby with permission, user toggle, and recording state
    LaunchedEffect(hasAudioPermission, prefs.wakeWordEnabled, isRecording) {
        when {
            !hasAudioPermission -> speechManager.stopAll()
            isRecording -> speechManager.pauseTemporarily()
            prefs.wakeWordEnabled -> speechManager.startStandby()
            else -> speechManager.stopAll()
        }
    }

    // Handle one-shot hardware & navigation side effects from ViewModel
    LaunchedEffect(Unit) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is HudEffect.Speak -> ttsManager.speak(effect.text)
                is HudEffect.WakePulseHaptic -> {
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                }
                is HudEffect.OpenNavigation -> {
                    val uri = Uri.parse("geo:0,0?q=${Uri.encode(effect.destination)}")
                    val mapIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching { context.startActivity(mapIntent) }
                }
                is HudEffect.StartRecording -> {
                    if (hasAudioPermission) {
                        speechManager.pauseTemporarily()
                        recorderManager.startRecording(effect.label)
                    } else {
                        permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                    }
                }
                is HudEffect.StopRecording -> {
                    val finished = recorderManager.stopRecording()
                    if (finished != null) {
                        viewModel.onRecordingSaved(finished.label, finished.filePath, finished.durationSec)
                    }
                }
            }
        }
    }

    // Back returns from secondary modes to primary Vision viewfinder
    if (uiState.activeMode != HudMode.VISION) {
        BackHandler {
            viewModel.selectMode(HudMode.VISION)
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isExpanded = maxWidth >= 840.dp

        // Layer 1: Full-screen live rear camera background (or optical lens fallback)
        CameraBackgroundLayer(
            hasCameraPermission = hasCameraPermission,
            cameraFrameHolder = viewModel.cameraFrameHolder,
            modifier = Modifier.fillMaxSize()
        )

        // Layer 2: Full-screen AR Bounding Box Overlay (Vision & Visual Translate)
        val activeBox = if (uiState.activeMode == HudMode.VISION || uiState.activeMode == HudMode.TRANSLATE) {
            uiState.lastResponse?.boundingBox
        } else {
            null
        }
        BoundingBoxOverlay(
            boundingBox = activeBox,
            objectLabel = uiState.lastResponse?.objectLabel,
            modifier = Modifier.fillMaxSize()
        )

        // Layer 3: Adaptive Monochrome Neon-Green AR HUD Shell
        Row(modifier = Modifier.fillMaxSize()) {
            if (isExpanded) {
                HudSideModeRail(
                    activeMode = uiState.activeMode,
                    onSelectMode = viewModel::selectMode,
                    modifier = Modifier.align(Alignment.CenterVertically)
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .imePadding(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Top Telemetry Strip
                HudTopTelemetryBar(
                    speechState = speechState,
                    rmsLevel = rmsLevel,
                    isRecording = isRecording,
                    recordingSeconds = recordingSeconds,
                    ttsEnabled = prefs.ttsEnabled,
                    wakePulseActive = uiState.wakePulseActive,
                    onToggleTts = {
                        val next = !prefs.ttsEnabled
                        viewModel.setTtsEnabled(next)
                        if (!next) ttsManager.stop()
                    },
                    onToggleWakeListening = {
                        if (!hasAudioPermission) {
                            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                        } else {
                            viewModel.setWakeWordEnabled(!prefs.wakeWordEnabled)
                        }
                    },
                    modifier = Modifier.widthIn(max = 680.dp)
                )

                // Main Focal HUD Projection Area
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .widthIn(max = 640.dp)
                        .padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    // Upper AI Projection Readout (hidden only in Teleprompt to keep eye-line unobstructed)
                    if (uiState.activeMode != HudMode.TELEPROMPT) {
                        EvaAiProjectionCard(
                            aiState = uiState.aiState,
                            lastResponse = uiState.lastResponse,
                            statusBanner = uiState.statusBanner,
                            onClear = viewModel::clearHudProjection,
                            onRetry = viewModel::retryLastCommand,
                            onDismissError = viewModel::dismissError
                        )
                    } else {
                        Spacer(modifier = Modifier.height(4.dp))
                    }

                    // Active Mode HUD Layer
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        when (uiState.activeMode) {
                            HudMode.VISION -> VisionModeOverlay(
                                hasCameraPermission = hasCameraPermission,
                                hasBoundingBox = uiState.lastResponse?.boundingBox != null,
                                autoScanEnabled = uiState.autoVisionScan,
                                onRequestCameraPermission = {
                                    permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                                },
                                onScanScene = viewModel::scanCurrentScene,
                                onToggleAutoScan = viewModel::toggleAutoVisionScan,
                                onQuickPrompt = { prompt -> viewModel.submitEvaCommand(prompt, forceCaptureCamera = true) },
                                onClearHud = viewModel::clearHudProjection
                            )

                            HudMode.CONVERSATE -> ConversateModeOverlay(
                                partialSpeech = partialSpeech,
                                transcriptLines = uiState.transcriptLines,
                                cues = uiState.conversationCues,
                                notes = voiceNotes,
                                showNotesDrawer = uiState.showNotesDrawer,
                                onGenerateCues = viewModel::generateConversationCues,
                                onSaveTranscriptNote = { viewModel.saveCurrentTranscriptAsNote() },
                                onSaveManualNote = { text -> viewModel.saveCurrentTranscriptAsNote(customContent = text) },
                                onDeleteNote = viewModel::deleteVoiceNote,
                                onClearTranscript = viewModel::clearTranscript,
                                onToggleNotesDrawer = viewModel::toggleNotesDrawer
                            )

                            HudMode.TRANSLATE -> TranslateModeOverlay(
                                targetLanguage = prefs.translateTargetLang,
                                partialSpeech = partialSpeech,
                                history = uiState.translateHistory,
                                onSelectTargetLanguage = viewModel::setTranslateTarget,
                                onScanCameraText = viewModel::translateCameraText,
                                onTriggerVoiceTranslate = {
                                    if (hasAudioPermission) {
                                        speechManager.startDirectCommandCapture()
                                    } else {
                                        permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                                    }
                                }
                            )

                            HudMode.TELEPROMPT -> TelepromptModeOverlay(
                                scripts = scripts,
                                selectedScriptId = uiState.selectedScriptId,
                                isPlaying = uiState.isTelepromptPlaying,
                                isGeneratingScript = uiState.isGeneratingScript,
                                speed = prefs.telepromptSpeed,
                                fontSp = prefs.telepromptFontSp,
                                onSelectScript = viewModel::selectScript,
                                onSetPlaying = viewModel::setTelepromptPlaying,
                                onSetSpeed = viewModel::setTelepromptSpeed,
                                onSetFontSp = viewModel::setTelepromptFontSp,
                                onSaveScript = viewModel::saveCustomScript,
                                onDeleteScript = viewModel::deleteScript,
                                onGenerateAiScript = viewModel::generateAiTelepromptScript
                            )

                            HudMode.HUB -> QuickHubModeOverlay(
                                weather = uiState.weatherState,
                                isWeatherLoading = uiState.isWeatherLoading,
                                weatherError = uiState.weatherError,
                                tasks = tasks,
                                recordings = recordings,
                                isRecording = isRecording,
                                recordingSeconds = recordingSeconds,
                                recordingAmplitude = recordingAmplitude,
                                playingPath = playingPath,
                                onRefreshWeather = viewModel::refreshWeather,
                                onNavigate = viewModel::triggerNavigation,
                                onAddTask = viewModel::addTask,
                                onToggleTask = viewModel::toggleTask,
                                onDeleteTask = viewModel::deleteTask,
                                onStartRecording = {
                                    if (hasAudioPermission) {
                                        speechManager.pauseTemporarily()
                                        recorderManager.startRecording()
                                    } else {
                                        permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                                    }
                                },
                                onStopRecording = {
                                    val finished = recorderManager.stopRecording()
                                    if (finished != null) {
                                        viewModel.onRecordingSaved(finished.label, finished.filePath, finished.durationSec)
                                    }
                                },
                                onTogglePlayRecording = recorderManager::togglePlayback,
                                onDeleteRecording = { rec ->
                                    recorderManager.deleteFile(rec.filePath)
                                    viewModel.deleteRecording(rec.id)
                                }
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // Universal Voice / Text Command Bar
                    EvaCommandBar(
                        partialSpeech = partialSpeech,
                        isListeningDirect = speechState == SpeechListeningState.DIRECT_COMMAND ||
                            speechState == SpeechListeningState.WAKE_ARMED,
                        onTapVoiceOrb = {
                            if (hasAudioPermission) {
                                ttsManager.stop()
                                viewModel.onWakeWordDetected()
                                speechManager.startDirectCommandCapture()
                            } else {
                                permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                            }
                        },
                        onSubmitTextCommand = { cmd -> viewModel.submitEvaCommand(cmd) }
                    )
                }

                if (!isExpanded) {
                    HudBottomModeDock(
                        activeMode = uiState.activeMode,
                        onSelectMode = viewModel::selectMode,
                        modifier = Modifier.widthIn(max = 640.dp)
                    )
                }
            }
        }
    }
}
