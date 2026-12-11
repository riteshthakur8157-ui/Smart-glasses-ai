package com.example

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ai.AiCallState
import com.example.ai.HudMode
import com.example.ai.configureAppCheck
import com.example.diagnostics.EvaLogger
import com.example.hardware.AudioRecorderManager
import com.example.hardware.EvaTtsManager
import com.example.hardware.PermissionGrantStatus
import com.example.hardware.PermissionHelper
import com.example.hardware.SpeechListeningState
import com.example.hardware.SpeechWakeWordManager
import com.example.ui.components.BoundingBoxOverlay
import com.example.ui.components.CameraBackgroundLayer
import com.example.ui.components.ConversateModeOverlay
import com.example.ui.components.EvaAiProjectionCard
import com.example.ui.components.EvaCommandBar
import com.example.ui.components.EvaSettingsOverlay
import com.example.ui.components.HudBottomModeDock
import com.example.ui.components.HudSideModeRail
import com.example.ui.components.HudTopTelemetryBar
import com.example.ui.components.QuickHubModeOverlay
import com.example.ui.components.TelepromptModeOverlay
import com.example.ui.components.TranslateModeOverlay
import com.example.ui.components.EvaGlassesHudPreview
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

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun EvaSmartGlassesScreen(
    viewModel: EvaHudViewModel
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val firebaseStatus by viewModel.firebaseStatus.collectAsStateWithLifecycle()
    val hasSavedApiKey by viewModel.hasSavedApiKey.collectAsStateWithLifecycle()
    val maskedApiKeyPreview by viewModel.maskedApiKeyPreview.collectAsStateWithLifecycle()
    val voiceNotes by viewModel.voiceNotes.collectAsStateWithLifecycle()
    val tasks by viewModel.tasks.collectAsStateWithLifecycle()
    val scripts by viewModel.scripts.collectAsStateWithLifecycle()
    val recordings by viewModel.recordings.collectAsStateWithLifecycle()

    var askedPermissions by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var initialLaunchRequested by rememberSaveable { mutableStateOf(false) }

    fun refreshPermissions() {
        val snapshot = PermissionHelper.checkSnapshot(
            context = context,
            activity = activity,
            askedPermissions = askedPermissions.toSet()
        )
        viewModel.updatePermissions(snapshot)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        askedPermissions = (askedPermissions + results.keys).distinct()
        refreshPermissions()
    }

    // Request Camera & Microphone on initial launch while respecting existing grants
    LaunchedEffect(Unit) {
        refreshPermissions()
        if (!initialLaunchRequested) {
            initialLaunchRequested = true
            val current = PermissionHelper.checkSnapshot(context, activity, askedPermissions.toSet())
            val needed = buildList {
                if (!current.hasCamera) add(Manifest.permission.CAMERA)
                if (!current.hasMicrophone) add(Manifest.permission.RECORD_AUDIO)
            }
            if (needed.isNotEmpty()) {
                askedPermissions = (askedPermissions + needed).distinct()
                permissionLauncher.launch(needed.toTypedArray())
            }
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
                viewModel.setTtsSpeaking(speaking)
                if (speaking) {
                    speechManagerRef?.pauseTemporarily()
                } else if (!recorderManager.isRecording.value) {
                    speechManagerRef?.resumeIfEnabled(
                        prefs.wakeWordEnabled && uiState.permissions.hasMicrophone
                    )
                }
            }
        )
    }

    val speechManager = remember {
        SpeechWakeWordManager(
            context = context.applicationContext,
            onWakeTriggered = { viewModel.onWakeWordDetected() },
            onCommandCaptured = { cmd -> viewModel.submitEvaCommand(cmd) },
            onContinuousSpeechLine = { line -> viewModel.onContinuousSpeechCaptured(line) },
            onPermissionRevoked = { refreshPermissions() },
            onStopVoiceRequested = { viewModel.stopAiAndVoice() }
        ).also { speechManagerRef = it }
    }

    val speechState by speechManager.state.collectAsStateWithLifecycle()
    val partialSpeech by speechManager.partialText.collectAsStateWithLifecycle()
    val rmsLevel by speechManager.rmsLevel.collectAsStateWithLifecycle()

    // Keep speech recognizer language aligned with user settings
    LaunchedEffect(prefs.aiConfig.speechLanguageTag) {
        speechManager.setLanguagePreference(prefs.aiConfig.speechLanguageTag)
    }

    // Lifecycle-aware foreground/background/rotation/screen-lock recovery
    DisposableEffect(lifecycleOwner, activity) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    EvaLogger.info("LIFECYCLE", "on_resume")
                    refreshPermissions()
                    viewModel.refreshConnectivity()
                    val snap = PermissionHelper.checkSnapshot(context, activity, askedPermissions.toSet())
                    if (snap.hasMicrophone && prefs.wakeWordEnabled && !recorderManager.isRecording.value) {
                        speechManager.startStandby(prefs.aiConfig.speechLanguageTag)
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    val rotating = activity?.isChangingConfigurations == true
                    EvaLogger.info("LIFECYCLE", "on_stop", "isConfigChange" to rotating)
                    speechManager.pauseTemporarily()
                    ttsManager.stop()
                    recorderManager.stopPlayback()
                    if (!rotating) {
                        viewModel.stopAutoVisionScan()
                        viewModel.setTelepromptPlaying(false)
                        if (recorderManager.isRecording.value) {
                            val finished = recorderManager.stopRecording()
                            if (finished != null) {
                                viewModel.onRecordingSaved(
                                    label = finished.label,
                                    filePath = finished.filePath,
                                    durationSec = finished.durationSec
                                )
                            }
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            speechManager.destroy()
            recorderManager.release()
            ttsManager.shutdown()
        }
    }

    // Sync wake-word continuous standby with permission, user toggle, and recording state
    LaunchedEffect(uiState.permissions.hasMicrophone, prefs.wakeWordEnabled, isRecording) {
        when {
            !uiState.permissions.hasMicrophone -> speechManager.stopAll()
            isRecording -> speechManager.pauseTemporarily()
            prefs.wakeWordEnabled -> speechManager.startStandby(prefs.aiConfig.speechLanguageTag)
            else -> speechManager.stopAll()
        }
    }

    // Handle one-shot hardware & navigation side effects from ViewModel
    LaunchedEffect(Unit) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is HudEffect.Speak -> ttsManager.speak(effect.text, effect.languageTag)
                is HudEffect.StopSpeaking -> ttsManager.stop()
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
                    if (uiState.permissions.hasMicrophone) {
                        speechManager.pauseTemporarily()
                        recorderManager.startRecording(effect.label)
                    } else {
                        askedPermissions = (askedPermissions + Manifest.permission.RECORD_AUDIO).distinct()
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

    if (uiState.activeMode != HudMode.VISION && !uiState.showSettingsSheet) {
        BackHandler {
            viewModel.selectMode(HudMode.VISION)
        }
    }

    val visualState = viewModel.computeVisualState(speechState)
    val isBusyOrSpeaking = uiState.aiState is AiCallState.Loading || uiState.isTtsSpeaking

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isExpanded = maxWidth >= 840.dp

        // Layer 1: Full-screen live rear camera background (or optical lens fallback)
        CameraBackgroundLayer(
            hasCameraPermission = uiState.permissions.hasCamera,
            cameraFrameHolder = viewModel.cameraFrameHolder,
            onCameraSensorStateChanged = viewModel::updateCameraSensorState,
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
                HudTopTelemetryBar(
                    speechState = speechState,
                    rmsLevel = rmsLevel,
                    isRecording = isRecording,
                    recordingSeconds = recordingSeconds,
                    ttsEnabled = prefs.ttsEnabled,
                    wakePulseActive = uiState.wakePulseActive,
                    isOnline = uiState.isOnline,
                    hasMicPermission = uiState.permissions.hasMicrophone,
                    visualState = visualState,
                    activeModelId = prefs.aiConfig.activeModelId,
                    cameraSensorState = uiState.cameraSensorState,
                    apiConnectionState = uiState.apiConnectionStatus.state,
                    isHudPreviewMode = uiState.isHudPreviewMode,
                    onToggleHudPreviewMode = { viewModel.toggleHudPreviewMode() },
                    onToggleTts = {
                        val next = !prefs.ttsEnabled
                        viewModel.setTtsEnabled(next)
                        if (!next) ttsManager.stop()
                    },
                    onToggleWakeListening = {
                        when (uiState.permissions.microphone) {
                            PermissionGrantStatus.GRANTED ->
                                viewModel.setWakeWordEnabled(!prefs.wakeWordEnabled)
                            PermissionGrantStatus.DENIED -> {
                                askedPermissions = (askedPermissions + Manifest.permission.RECORD_AUDIO).distinct()
                                permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                            }
                            PermissionGrantStatus.PERMANENTLY_DENIED ->
                                PermissionHelper.openAppSettings(context)
                        }
                    },
                    onOpenSettings = viewModel::openSettings,
                    modifier = Modifier.widthIn(max = 680.dp)
                )

                if (uiState.isHudPreviewMode) {
                    EvaGlassesHudPreview(
                        speechState = speechState,
                        rmsLevel = rmsLevel,
                        isOnline = uiState.isOnline,
                        visualState = visualState,
                        aiState = uiState.aiState,
                        lastResponse = uiState.lastResponse,
                        statusBanner = uiState.statusBanner,
                        lastNavigationDestination = uiState.lastNavigationDestination,
                        onToggleCompanionMode = { viewModel.toggleHudPreviewMode(false) },
                        onOpenSettings = viewModel::openSettings,
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    )
                } else {

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .widthIn(max = 640.dp)
                        .padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    if (uiState.activeMode != HudMode.TELEPROMPT) {
                        EvaAiProjectionCard(
                            aiState = uiState.aiState,
                            lastResponse = uiState.lastResponse,
                            statusBanner = uiState.statusBanner,
                            isTtsSpeaking = uiState.isTtsSpeaking,
                            askEvaHistory = uiState.askEvaHistory,
                            showAskHistory = uiState.showAskHistory,
                            onClear = viewModel::clearHudProjection,
                            onRetry = viewModel::retryLastCommand,
                            onDismissError = viewModel::dismissError,
                            onStopAiAndVoice = viewModel::stopAiAndVoice,
                            onCloseAskHistory = { viewModel.toggleAskHistory(false) },
                            onClearAskHistory = viewModel::clearAskHistory,
                            onOpenSettings = viewModel::openSettings
                        )
                    } else {
                        Spacer(modifier = Modifier.height(4.dp))
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        when (uiState.activeMode) {
                            HudMode.VISION -> VisionModeOverlay(
                                cameraPermissionStatus = uiState.permissions.camera,
                                cameraSensorState = uiState.cameraSensorState,
                                hasBoundingBox = uiState.lastResponse?.boundingBox != null,
                                autoScanEnabled = uiState.autoVisionScan,
                                onRequestCameraPermission = {
                                    askedPermissions = (askedPermissions + Manifest.permission.CAMERA).distinct()
                                    permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                                },
                                onOpenAppSettings = { PermissionHelper.openAppSettings(context) },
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
                                    when (uiState.permissions.microphone) {
                                        PermissionGrantStatus.GRANTED ->
                                            speechManager.startDirectCommandCapture(prefs.aiConfig.speechLanguageTag)
                                        PermissionGrantStatus.DENIED -> {
                                            askedPermissions = (askedPermissions + Manifest.permission.RECORD_AUDIO).distinct()
                                            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                                        }
                                        PermissionGrantStatus.PERMANENTLY_DENIED ->
                                            PermissionHelper.openAppSettings(context)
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
                                weatherNeedsLocationPermission = uiState.weatherNeedsLocationPermission,
                                locationPermissionStatus = uiState.permissions.location,
                                micPermissionStatus = uiState.permissions.microphone,
                                tasks = tasks,
                                recordings = recordings,
                                isRecording = isRecording,
                                recordingSeconds = recordingSeconds,
                                recordingAmplitude = recordingAmplitude,
                                playingPath = playingPath,
                                onRequestLocationPermission = {
                                    askedPermissions = (askedPermissions + Manifest.permission.ACCESS_COARSE_LOCATION).distinct()
                                    permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION))
                                },
                                onRequestMicPermission = {
                                    askedPermissions = (askedPermissions + Manifest.permission.RECORD_AUDIO).distinct()
                                    permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                                },
                                onOpenAppSettings = { PermissionHelper.openAppSettings(context) },
                                onRefreshWeather = viewModel::refreshWeather,
                                onNavigate = viewModel::triggerNavigation,
                                onAddTask = viewModel::addTask,
                                onToggleTask = viewModel::toggleTask,
                                onDeleteTask = viewModel::deleteTask,
                                onStartRecording = {
                                    if (uiState.permissions.hasMicrophone) {
                                        speechManager.pauseTemporarily()
                                        recorderManager.startRecording()
                                    } else {
                                        askedPermissions = (askedPermissions + Manifest.permission.RECORD_AUDIO).distinct()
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

                    EvaCommandBar(
                        partialSpeech = partialSpeech,
                        isListeningDirect = speechState == SpeechListeningState.DIRECT_COMMAND ||
                            speechState == SpeechListeningState.WAKE_ARMED,
                        isBusyOrSpeaking = isBusyOrSpeaking,
                        hasChatHistory = uiState.askEvaHistory.isNotEmpty(),
                        showChatHistory = uiState.showAskHistory,
                        onTapVoiceOrb = {
                            when (uiState.permissions.microphone) {
                                PermissionGrantStatus.GRANTED -> {
                                    ttsManager.stop()
                                    viewModel.onWakeWordDetected()
                                    speechManager.startDirectCommandCapture(prefs.aiConfig.speechLanguageTag)
                                }
                                PermissionGrantStatus.DENIED -> {
                                    askedPermissions = (askedPermissions + Manifest.permission.RECORD_AUDIO).distinct()
                                    permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                                }
                                PermissionGrantStatus.PERMANENTLY_DENIED ->
                                    PermissionHelper.openAppSettings(context)
                            }
                        },
                        onSubmitTextCommand = { cmd -> viewModel.submitEvaCommand(cmd) },
                        onStopResponse = viewModel::stopAiAndVoice,
                        onToggleChatHistory = { viewModel.toggleAskHistory() }
                    )
                }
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

        // Layer 4: Dedicated EVA AI Settings & System Status Overlay
        if (uiState.showSettingsSheet) {
            EvaSettingsOverlay(
                aiConfig = prefs.aiConfig,
                firebaseStatus = firebaseStatus,
                connectionStatus = uiState.apiConnectionStatus,
                diagnostics = uiState.systemDiagnostics,
                hasSavedApiKey = hasSavedApiKey,
                maskedApiKeyPreview = maskedApiKeyPreview,
                autoScanEnabled = uiState.autoVisionScan,
                cameraSensorState = uiState.cameraSensorState,
                isOnline = uiState.isOnline,
                onSelectProvider = viewModel::setAiProvider,
                onSelectModel = viewModel::setModelForProvider,
                onSaveApiKey = viewModel::saveDeveloperApiKey,
                onRemoveApiKey = viewModel::removeDeveloperApiKey,
                onTestConnection = viewModel::testApiConnection,
                onClearConfiguration = viewModel::clearAllApiConfiguration,
                onSetTemperature = viewModel::setTemperature,
                onSetMaxOutputTokens = viewModel::setMaxOutputTokens,
                onSetTimeoutSeconds = viewModel::setTimeoutSeconds,
                onSetRetryCount = viewModel::setRetryCount,
                onSetAutoScanIntervalSec = viewModel::setAutoScanIntervalSec,
                onSetSpeechLanguageTag = viewModel::setSpeechLanguageTag,
                onClose = viewModel::closeSettings
            )
        }
    }
}
