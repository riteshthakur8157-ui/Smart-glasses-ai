package com.example.viewmodel

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.SystemClock
import android.view.KeyEvent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.AiRouteDestination
import com.example.ai.ConversationTurn
import com.example.ai.DetectedObject
import com.example.ai.EvaAiErrorClassifier
import com.example.ai.EvaAiRepository
import com.example.ai.EvaDebugMetrics
import com.example.ai.EvaLanguage
import com.example.ai.EvaModels
import com.example.ai.EvaScanStatus
import com.example.ai.EvaSettings
import com.example.ai.EvaVisionCallOutcome
import com.example.ai.EvaVoiceCommandParser
import com.example.ai.GeminiUsageStats
import com.example.ai.InferenceSource
import com.example.ai.LiveAudioSessionCallbacks
import com.example.ai.LocalFirstAiRouter
import com.example.ai.LocalStatusType
import com.example.ai.LocalVoiceCommand
import com.example.ai.MediaControlAction
import com.example.ai.PendingSensitiveAction
import com.example.ai.ScanSpeed
import com.example.data.EvaLocalRepository
import com.example.data.EvaMemoryNote
import com.example.data.SecureApiKeyStore
import com.example.diagnostics.EvaLogger
import com.example.hardware.AndroidNetworkMonitor
import com.example.hardware.CameraFrameHolder
import com.example.hardware.DeviceCapabilityInspector
import com.example.hardware.DeviceHardwareProfile
import com.example.hardware.EvaMediaCaptureSaver
import com.example.hardware.EvaMediaNotificationListener
import com.example.hardware.EvaPermissionSnapshot
import com.example.hardware.EvaTtsManager
import com.example.hardware.HudMediaState
import com.example.hardware.HudScreenshotMetadata
import com.example.hardware.HudWeatherInfo
import com.example.hardware.LocalTtsHealth
import com.example.hardware.LocalVoiceInfo
import com.example.hardware.OpenMeteoWeatherProvider
import com.example.hardware.PermissionHelper
import com.example.hardware.SpeechWakeWordManager
import com.example.hardware.glasses.GlassesAudioInputBridge
import com.example.hardware.glasses.GlassesAudioOutputBridge
import com.example.hardware.glasses.GlassesCameraBridge
import com.example.hardware.glasses.PhoneAudioInputBridge
import com.example.hardware.glasses.PhoneAudioOutputBridge
import com.example.hardware.glasses.PhoneCameraBridge
import com.example.vision.LocalObjectDetector
import com.example.vision.LocalOcrEngine
import com.example.vision.LocalVisionEngine
import com.example.vision.ModelSelfTestResult
import com.example.vision.VisionPsyDownloadState
import com.example.vision.VisionPsyModelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class EvaHudUiState(
    val hasApiKey: Boolean = false,
    val maskedApiKey: String? = null,
    val apiKeyError: String? = null,
    val isVerifyingApiKey: Boolean = false,
    val permissions: EvaPermissionSnapshot = EvaPermissionSnapshot(),
    val settings: EvaSettings = EvaSettings(),
    val status: EvaScanStatus = EvaScanStatus.LOCAL_ACTIVE,
    val isModelSetupOpen: Boolean = false,
    val isAutoScanPaused: Boolean = false,
    val isBatterySaverPaused: Boolean = false,
    val isSettingsSheetOpen: Boolean = false,
    val isListening: Boolean = false,
    val isSpeaking: Boolean = false,
    val micRmsNormalized: Float = 0f,
    val isLiveTranslateActive: Boolean = false,
    val isLiveAudioActive: Boolean = false,
    val isDebugLineVisible: Boolean = false,
    val isApiOnline: Boolean = true,
    val clockText: String = "",
    val dateText: String = "",
    val batteryPercent: Int = 100,
    val weather: HudWeatherInfo? = null,
    val mediaState: HudMediaState = HudMediaState(),
    val partialTranscript: String = "",
    val caption: String = "",
    val liveTranslateSourceText: String? = null,
    val liveTranslateTargetText: String? = null,
    val explanation: String? = null,
    val ocrText: String? = null,
    val ocrTranslation: String? = null,
    val safetyAlert: String? = null,
    val detectedObjects: List<DetectedObject> = emptyList(),
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val debugMetrics: EvaDebugMetrics = EvaDebugMetrics(),
    val notesCount: Int = 0,
    val hardwareProfile: DeviceHardwareProfile,
    val visionPsyState: VisionPsyDownloadState = VisionPsyDownloadState(),
    val mlKitSelfTest: ModelSelfTestResult? = null,
    val ocrSelfTest: ModelSelfTestResult? = null,
    val isRunningSelfTests: Boolean = false,
    val offlineTtsHealth: LocalTtsHealth = LocalTtsHealth(),
    val availableOfflineVoices: List<LocalVoiceInfo> = emptyList(),
    val sttCapability: SpeechWakeWordManager.Companion.OfflineSttCapability =
        SpeechWakeWordManager.Companion.OfflineSttCapability(true, false, "Checking offline STT..."),
    val geminiUsage: GeminiUsageStats = GeminiUsageStats(),
    val pendingSensitiveAction: PendingSensitiveAction? = null
) {
    val showSetupScreen: Boolean
        get() = !settings.setupCompleted || isModelSetupOpen

    val bottomModeLabel: String
        get() = when {
            isLiveAudioActive -> "LIVE AUDIO"
            isLiveTranslateActive -> "${settings.translateSource} → ${settings.translateTarget}"
            settings.localOnlyMode -> "LOCAL ONLY · 0 CLOUD"
            geminiUsage.requestCount == 0 -> "LOCAL · 0 CLOUD"
            else -> "HYBRID · ${geminiUsage.requestCount} CLOUD"
        }
}

/**
 * Local-First Smart Glasses AI Assistant ViewModel:
 * - Zero continuous camera frames sent to Gemini: real-time object detection, tracking, and OCR run 100% locally via ML Kit.
 * - Runtime device profiling adapts frame cadence and OCR intervals automatically for battery and thermal health.
 * - Local-First AI Router handles device controls, local OCR, and local visual understanding offline;
 *   escalates to Gemini Cloud ONLY on demand for live web search, complex reasoning, or foreign translation.
 * - Offline Android TTS first (0 Gemini TTS calls for ordinary replies) + EXTRA_PREFER_OFFLINE STT supporting "Eva" & "Alice".
 * - Explicit confirmation flow before sensitive actions (calls, SMS, sharing).
 */
class EvaHudViewModel(application: Application) : AndroidViewModel(application) {

    val cameraBridge: GlassesCameraBridge = PhoneCameraBridge()
    val frameHolder: CameraFrameHolder get() = cameraBridge.frameHolder

    private val apiKeyStore = SecureApiKeyStore(application)
    private val localRepository = EvaLocalRepository(application)
    private val aiRepository = EvaAiRepository(apiKeyStore)
    private val networkMonitor = AndroidNetworkMonitor(application)
    private val weatherProvider = OpenMeteoWeatherProvider(application)

    // Local-first on-device AI engines
    private val localObjectDetector = LocalObjectDetector()
    private val localOcrEngine = LocalOcrEngine()
    private val localVisionEngine = LocalVisionEngine(localObjectDetector, localOcrEngine)
    val visionPsyManager = VisionPsyModelManager(application)

    private val ttsManager = EvaTtsManager(
        context = application,
        synthesizeGeminiPcm = null // Strictly local offline Android TTS first!
    )
    val audioOutputBridge: GlassesAudioOutputBridge = PhoneAudioOutputBridge(ttsManager)

    private val speechManager = SpeechWakeWordManager(
        context = application,
        onUserStartedTalking = { onUserInterruptSpeech() },
        onWakeWordDetected = { onWakeWordTriggered() },
        onVoiceQueryCaptured = { query -> handleVoiceInput(query) },
        onVoiceError = { message -> handleVoiceInputError(message) }
    )
    val audioInputBridge: GlassesAudioInputBridge = PhoneAudioInputBridge(speechManager)

    private val initialProfile = DeviceCapabilityInspector.inspect(application)

    private val _uiState = MutableStateFlow(
        EvaHudUiState(
            hasApiKey = apiKeyStore.hasSavedKey.value,
            maskedApiKey = apiKeyStore.maskedPreview.value,
            permissions = PermissionHelper.snapshot(application),
            clockText = formatClockNow(),
            dateText = formatDateNow(),
            batteryPercent = readBatteryPercent(application),
            hardwareProfile = initialProfile,
            visionPsyState = visionPsyManager.state.value,
            sttCapability = SpeechWakeWordManager.inspectOfflineSttCapability(application)
        )
    )
    val uiState: StateFlow<EvaHudUiState> = _uiState.asStateFlow()

    private val conversationHistory = ArrayDeque<ConversationTurn>(EvaAiRepository.MAX_CONVERSATION_TURNS)

    @Volatile
    private var isForeground: Boolean = true

    @Volatile
    private var activeAiJob: Job? = null

    @Volatile
    private var lastLocalOcrAtMs: Long = 0L

    @Volatile
    private var latestSceneLabels: List<Pair<String, Float>> = emptyList()

    private var captionFadeJob: Job? = null
    private var liveFrameFeedJob: Job? = null
    private var lastSpokenRaw: String? = null
    private var cachedNotes: List<EvaMemoryNote> = emptyList()

    init {
        networkMonitor.start()
        EvaMediaNotificationListener.refreshPermissionOnly(application)
        observeSettings()
        observeHardwareFlows()
        startHudTelemetryLoops()
        recomputeStatus()
        if (apiKeyStore.hasSavedKey.value) {
            viewModelScope.launch { aiRepository.ensureLatestModelsResolved() }
        }
        // Run initial bundled local model verification automatically in background
        runLocalModelsSelfTest()
    }

    private fun observeSettings() {
        viewModelScope.launch {
            localRepository.settingsFlow.collectLatest { settings ->
                _uiState.update { it.copy(settings = settings) }
                speechManager.setLanguage(settings.language)
                ttsManager.updateVoiceSettings(
                    voiceName = settings.ttsVoiceName,
                    rate = settings.ttsSpeechRate,
                    pitch = settings.ttsPitch
                )
                syncWakeWordActiveState()
            }
        }
        viewModelScope.launch {
            localRepository.notesFlow.collectLatest { notes ->
                cachedNotes = notes
                _uiState.update { it.copy(notesCount = notes.size) }
            }
        }
        viewModelScope.launch {
            apiKeyStore.hasSavedKey.collectLatest { hasKey ->
                _uiState.update {
                    it.copy(
                        hasApiKey = hasKey,
                        maskedApiKey = apiKeyStore.maskedPreview.value
                    )
                }
                if (hasKey) {
                    viewModelScope.launch { aiRepository.ensureLatestModelsResolved() }
                }
                syncWakeWordActiveState()
                recomputeStatus()
            }
        }
    }

    private fun observeHardwareFlows() {
        viewModelScope.launch {
            ttsManager.isSpeaking.collectLatest { speaking ->
                speechManager.setEvaSpeaking(speaking)
                _uiState.update { it.copy(isSpeaking = speaking) }
                if (!speaking) scheduleCaptionAutoFade()
                recomputeStatus()
            }
        }
        viewModelScope.launch {
            ttsManager.offlineVoiceHealth.collectLatest { health ->
                _uiState.update { it.copy(offlineTtsHealth = health) }
            }
        }
        viewModelScope.launch {
            ttsManager.availableOfflineVoices.collectLatest { voices ->
                _uiState.update { it.copy(availableOfflineVoices = voices) }
            }
        }
        viewModelScope.launch {
            speechManager.isListening.collectLatest { listening ->
                _uiState.update { it.copy(isListening = listening) }
                recomputeStatus()
            }
        }
        viewModelScope.launch {
            speechManager.micRmsNormalized.collectLatest { rms ->
                _uiState.update { it.copy(micRmsNormalized = rms) }
            }
        }
        viewModelScope.launch {
            speechManager.partialTranscript.collectLatest { partial ->
                _uiState.update { it.copy(partialTranscript = partial) }
            }
        }
        viewModelScope.launch {
            speechManager.wakeWordState.collectLatest { wwState ->
                _uiState.update {
                    it.copy(debugMetrics = it.debugMetrics.copy(wakeWordState = wwState))
                }
            }
        }
        viewModelScope.launch {
            visionPsyManager.state.collectLatest { vpState ->
                _uiState.update { it.copy(visionPsyState = vpState) }
            }
        }
        viewModelScope.launch {
            aiRepository.usageStats.collectLatest { stats ->
                _uiState.update { it.copy(geminiUsage = stats) }
            }
        }
        viewModelScope.launch {
            EvaMediaNotificationListener.mediaState.collectLatest { media ->
                _uiState.update { it.copy(mediaState = media) }
            }
        }
        viewModelScope.launch {
            networkMonitor.isOnline.collectLatest { online ->
                _uiState.update { it.copy(isApiOnline = online) }
            }
        }
    }

    private fun startHudTelemetryLoops() {
        // Clock, date, battery, and runtime thermal/hardware profiler ticker
        viewModelScope.launch {
            while (isActive) {
                val app = getApplication<Application>()
                val freshProfile = DeviceCapabilityInspector.inspect(app)
                _uiState.update {
                    it.copy(
                        clockText = formatClockNow(),
                        dateText = formatDateNow(),
                        batteryPercent = if (freshProfile.batteryPercent >= 0) freshProfile.batteryPercent else readBatteryPercent(app),
                        hardwareProfile = freshProfile
                    )
                }
                delay(15_000L)
            }
        }
        // Optional Open-Meteo weather refresher (fails silently if denied or offline)
        viewModelScope.launch {
            while (isActive) {
                refreshWeatherSilently()
                delay(WEATHER_REFRESH_INTERVAL_MS)
            }
        }
    }

    /**
     * Real-time 100% LOCAL CameraX frame handler.
     * Runs on a background dispatcher: executes ML Kit STREAM_MODE Object Detection + Tracking +
     * throttled Devanagari/Latin OCR. Makes ZERO Gemini API calls!
     * Always recycles [uprightBitmap] in `finally`.
     */
    fun onLocalCameraBitmap(uprightBitmap: Bitmap, framesDropped: Long) {
        val state = _uiState.value
        if (!isForeground || state.isAutoScanPaused || state.showSetupScreen || state.isSettingsSheetOpen) {
            if (!uprightBitmap.isRecycled) uprightBitmap.recycle()
            return
        }
        if (localObjectDetector.isProcessing()) {
            if (!uprightBitmap.isRecycled) uprightBitmap.recycle()
            return
        }

        viewModelScope.launch(Dispatchers.Default) {
            try {
                val detectRes = localObjectDetector.detectFrame(uprightBitmap, runDetailedLabeling = false)
                if (detectRes != null) {
                    latestSceneLabels = detectRes.sceneLabels
                    var ocrSnippet: String? = null
                    var ocrLatency = _uiState.value.debugMetrics.localOcrMs

                    val policy = _uiState.value.hardwareProfile.throttlePolicy
                    val now = SystemClock.elapsedRealtime()
                    if (!policy.shouldPauseContinuousOcr && (now - lastLocalOcrAtMs) >= policy.ocrIntervalMs) {
                        lastLocalOcrAtMs = now
                        val latestLuma = frameHolder.snapshotLatestFrame()?.lumaFingerprint
                        val ocrRes = localOcrEngine.recognizeFromBitmap(
                            bitmap = uprightBitmap,
                            lumaFingerprint = latestLuma,
                            force = false
                        )
                        if (ocrRes != null && !ocrRes.skippedUnchanged) {
                            ocrLatency = ocrRes.latencyMs
                            ocrSnippet = ocrRes.fullText.takeIf { it.isNotBlank() }?.take(120)
                        }
                    }

                    _uiState.update { st ->
                        st.copy(
                            detectedObjects = detectRes.objects,
                            frameWidth = detectRes.frameWidth,
                            frameHeight = detectRes.frameHeight,
                            ocrText = ocrSnippet ?: st.ocrText,
                            debugMetrics = st.debugMetrics.copy(
                                lastStatus = "LOCAL OK",
                                modelUsed = if (st.visionPsyState.isNativeMtmdAvailable && st.visionPsyState.isWeightsInstalled) {
                                    "VisionPsy-460M + ML Kit"
                                } else {
                                    "ML Kit Local (Offline)"
                                },
                                localDetectMs = detectRes.latencyMs,
                                localOcrMs = ocrLatency,
                                latencyMs = detectRes.latencyMs,
                                objectCount = detectRes.objects.size,
                                inferenceSource = InferenceSource.LOCAL_MLKIT,
                                framesDroppedBusy = framesDropped
                            )
                        )
                    }
                }
            } catch (err: Throwable) {
                EvaLogger.warn("LOCAL_VISION", "frame_pipeline_error", throwable = err)
            } finally {
                if (!uprightBitmap.isRecycled) {
                    uprightBitmap.recycle()
                }
            }
        }
    }

    // --- Smart Glasses AI Setup & Model Management ---

    fun openModelSetup() {
        visionPsyManager.refreshLocalStatus()
        ttsManager.refreshOfflineVoices()
        val profile = DeviceCapabilityInspector.inspect(getApplication())
        _uiState.update {
            it.copy(
                isSettingsSheetOpen = false,
                isModelSetupOpen = true,
                hardwareProfile = profile
            )
        }
    }

    fun continueFromModelSetup() {
        viewModelScope.launch { localRepository.setSetupCompleted(true) }
        _uiState.update { it.copy(isModelSetupOpen = false) }
        syncWakeWordActiveState()
        recomputeStatus()
    }

    fun downloadRequiredModels() {
        visionPsyManager.startOrResumeDownload()
        runLocalModelsSelfTest()
    }

    fun pauseVisionPsyDownload() = visionPsyManager.pauseDownload()
    fun resumeVisionPsyDownload() = visionPsyManager.startOrResumeDownload()
    fun cancelVisionPsyDownload() = visionPsyManager.cancelDownload()
    fun deleteVisionPsyWeights() = visionPsyManager.deleteInstalledWeights()

    fun runLocalModelsSelfTest() {
        if (_uiState.value.isRunningSelfTests) return
        viewModelScope.launch(Dispatchers.Default) {
            _uiState.update { it.copy(isRunningSelfTests = true) }
            val mlResult = localObjectDetector.runSelfTest()
            val ocrResult = localOcrEngine.runSelfTest()
            ttsManager.runSelfTest()
            val sttCap = SpeechWakeWordManager.inspectOfflineSttCapability(getApplication())
            visionPsyManager.refreshLocalStatus()
            _uiState.update {
                it.copy(
                    mlKitSelfTest = mlResult,
                    ocrSelfTest = ocrResult,
                    sttCapability = sttCap,
                    isRunningSelfTests = false
                )
            }
        }
    }

    // --- Lifecycle & Permissions ---

    private suspend fun refreshWeatherSilently() {
        val fetched = weatherProvider.fetchWeatherSilently()
        if (fetched != null) {
            _uiState.update { it.copy(weather = fetched) }
        }
    }

    private fun syncWakeWordActiveState() {
        val state = _uiState.value
        val allowWake = state.settings.wakeWordEnabled &&
            state.permissions.audioGranted &&
            !state.showSetupScreen &&
            !state.isLiveAudioActive
        speechManager.setWakeWordEnabled(enabled = allowWake, language = state.settings.language)
    }

    fun onAppForegroundChanged(foreground: Boolean) {
        isForeground = foreground
        speechManager.setForeground(foreground)
        if (!foreground) {
            activeAiJob?.cancel()
            activeAiJob = null
            stopLiveAudioSession(silent = true)
            ttsManager.stop()
        } else {
            refreshPermissions()
            syncWakeWordActiveState()
            recomputeStatus()
        }
    }

    fun refreshPermissions() {
        val app = getApplication<Application>()
        val snapshot = PermissionHelper.snapshot(app)
        EvaMediaNotificationListener.refreshPermissionOnly(app)
        _uiState.update { it.copy(permissions = snapshot) }
        if (snapshot.locationGranted && _uiState.value.weather == null) {
            viewModelScope.launch { refreshWeatherSilently() }
        }
        syncWakeWordActiveState()
        recomputeStatus()
    }

    fun markPermissionRationaleShown() {
        viewModelScope.launch { localRepository.markPermissionRationaleShown() }
    }

    // --- Optional Gemini API Key Management ---

    fun saveApiKey(rawKey: String) {
        val cleaned = rawKey.trim()
        val saveResult = apiKeyStore.saveApiKey(cleaned)
        if (saveResult.isFailure) {
            _uiState.update {
                it.copy(
                    apiKeyError = saveResult.exceptionOrNull()?.message ?: "Please paste a valid Gemini API key."
                )
            }
            return
        }

        _uiState.update {
            it.copy(
                hasApiKey = true,
                maskedApiKey = apiKeyStore.maskedPreview.value,
                apiKeyError = null,
                isVerifyingApiKey = true
            )
        }

        viewModelScope.launch {
            val verify = aiRepository.testApiKeyWithTinyRequest(cleaned)
            _uiState.update { state ->
                if (verify.isSuccess) {
                    val workingModel = verify.getOrDefault(EvaModels.PRIMARY_VISION_MODEL)
                    state.copy(
                        isVerifyingApiKey = false,
                        isApiOnline = true,
                        apiKeyError = null,
                        debugMetrics = state.debugMetrics.copy(
                            lastStatus = "KEY OK",
                            modelUsed = workingModel
                        )
                    )
                } else {
                    val err = verify.exceptionOrNull()!!
                    val (realMsg, _) = EvaAiErrorClassifier.toFriendlyMessage(err, state.settings.language)
                    val isOffline = EvaAiErrorClassifier.isRealNetworkOffline(err)
                    state.copy(
                        isVerifyingApiKey = false,
                        isApiOnline = !isOffline,
                        apiKeyError = if (EvaAiErrorClassifier.isKeyOrAuthError(err)) realMsg else null,
                        caption = realMsg,
                        debugMetrics = state.debugMetrics.copy(
                            lastStatus = EvaAiErrorClassifier.extractHttpStatusLabel(err)
                        )
                    )
                }
            }
            recomputeStatus()
        }
    }

    fun clearApiKey() {
        activeAiJob?.cancel()
        activeAiJob = null
        stopLiveAudioSession(silent = true)
        apiKeyStore.clearApiKey()
        conversationHistory.clear()
        _uiState.update {
            it.copy(
                hasApiKey = false,
                maskedApiKey = null,
                apiKeyError = null,
                isLiveTranslateActive = false
            )
        }
        recomputeStatus()
    }

    // --- Touch & HUD Interactions ---

    fun onScreenTap() {
        val state = _uiState.value
        if (state.showSetupScreen || state.isSettingsSheetOpen) return

        if (state.isLiveAudioActive) {
            stopLiveAudioSession(silent = false)
            return
        }

        if (state.isListening) {
            speechManager.cancelListening()
            return
        }

        onUserInterruptSpeech()

        if (!state.permissions.audioGranted) {
            showCaptionWithFade("Mic permission required for voice")
            return
        }

        audioOutputBridge.playWakeChime()
        speechManager.startPushToTalk(state.settings.language)
    }

    fun onScreenLongPress() {
        val state = _uiState.value
        if (state.showSetupScreen || state.isSettingsSheetOpen) return

        val nowPaused = !state.isAutoScanPaused
        if (nowPaused) {
            activeAiJob?.cancel()
            activeAiJob = null
            ttsManager.stop()
            val msg = if (state.settings.language == EvaLanguage.ENGLISH) "Local scan paused" else "Local scan paused"
            _uiState.update { it.copy(isAutoScanPaused = true) }
            showCaptionWithFade(msg)
        } else {
            val msg = if (state.settings.language == EvaLanguage.ENGLISH) "Local scan resumed" else "Local scan chalu"
            _uiState.update { it.copy(isAutoScanPaused = false) }
            showCaptionWithFade(msg)
        }
        recomputeStatus()
    }

    fun toggleHiddenDebugLine() {
        _uiState.update { it.copy(isDebugLineVisible = !it.isDebugLineVisible) }
    }

    fun openSettingsSheet() {
        ttsManager.refreshOfflineVoices()
        _uiState.update { it.copy(isSettingsSheetOpen = true) }
    }

    fun closeSettingsSheet() {
        _uiState.update { it.copy(isSettingsSheetOpen = false) }
    }

    // --- Settings Updaters ---

    fun updateLanguage(language: EvaLanguage) {
        viewModelScope.launch { localRepository.setLanguage(language) }
    }

    fun updateScanSpeed(speed: ScanSpeed) {
        viewModelScope.launch { localRepository.setScanSpeed(speed) }
    }

    fun updateVoiceEnabled(enabled: Boolean) {
        if (!enabled) ttsManager.stop()
        viewModelScope.launch { localRepository.setVoiceEnabled(enabled) }
    }

    fun updateWakeWordEnabled(enabled: Boolean) {
        viewModelScope.launch { localRepository.setWakeWordEnabled(enabled) }
    }

    fun updateShowBoxes(show: Boolean) {
        viewModelScope.launch { localRepository.setShowBoxes(show) }
    }

    fun updateLiveAudioEnabled(enabled: Boolean) {
        viewModelScope.launch { localRepository.setLiveAudioEnabled(enabled) }
        if (!enabled && _uiState.value.isLiveAudioActive) {
            stopLiveAudioSession(silent = true)
        }
    }

    fun updateLocalOnlyMode(enabled: Boolean) {
        viewModelScope.launch { localRepository.setLocalOnlyMode(enabled) }
        if (enabled && _uiState.value.isLiveAudioActive) {
            stopLiveAudioSession(silent = true)
        }
    }

    fun updateTtsVoice(voiceName: String?) {
        viewModelScope.launch { localRepository.setTtsVoiceName(voiceName) }
    }

    fun updateTtsSpeechRate(rate: Float) {
        viewModelScope.launch { localRepository.setTtsSpeechRate(rate) }
    }

    fun updateTtsPitch(pitch: Float) {
        viewModelScope.launch { localRepository.setTtsPitch(pitch) }
    }

    // --- Sensitive Action Confirmation ---

    fun confirmPendingSensitiveAction() {
        val pending = _uiState.value.pendingSensitiveAction ?: return
        _uiState.update { it.copy(pendingSensitiveAction = null) }
        val app = getApplication<Application>()
        val lang = _uiState.value.settings.language

        val (ok, msg) = when (pending.kind) {
            "call" -> {
                val cleanNumber = pending.target.filter { it.isDigit() || it == '+' }
                if (cleanNumber.length >= 3) {
                    val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$cleanNumber")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val launched = launchVerifiedIntent(app, dialIntent)
                    if (launched) {
                        true to (if (lang == EvaLanguage.ENGLISH) "Opened dialer for ${pending.target}." else "${pending.target} ke liye dialer khol diya.")
                    } else {
                        false to "No dialer app available on this device."
                    }
                } else {
                    // Name-based contact call without READ_CONTACTS: open dialer search/pad cleanly
                    val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val launched = launchVerifiedIntent(app, dialIntent)
                    if (launched) {
                        true to (if (lang == EvaLanguage.ENGLISH) "Opened phone dialer. Please select ${pending.target}." else "Phone dialer khol diya, ${pending.target} select kijiye.")
                    } else {
                        false to "Phone app unavailable."
                    }
                }
            }
            "sms" -> {
                val smsUri = Uri.parse("smsto:${Uri.encode(pending.target)}")
                val smsIntent = Intent(Intent.ACTION_SENDTO, smsUri).apply {
                    if (pending.body.isNotBlank()) putExtra("sms_body", pending.body)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val launched = launchVerifiedIntent(app, smsIntent)
                if (launched) {
                    true to (if (lang == EvaLanguage.ENGLISH) "Opened message composer for ${pending.target}." else "${pending.target} ke liye message app khol diya.")
                } else {
                    false to "No SMS app available on this device."
                }
            }
            "share" -> {
                val shareBody = pending.body.ifBlank {
                    _uiState.value.ocrText ?: _uiState.value.explanation ?: _uiState.value.caption
                }.ifBlank { "Shared from Eva Smart Glasses" }
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, shareBody)
                }
                val chooser = Intent.createChooser(sendIntent, "Share via Eva").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val launched = launchVerifiedIntent(app, chooser)
                if (launched) {
                    true to (if (lang == EvaLanguage.ENGLISH) "Opened share sheet." else "Share options khol diye hain.")
                } else {
                    false to "Could not open share menu."
                }
            }
            else -> false to "Unsupported action."
        }

        EvaLogger.info("ACTION", "sensitive_action_executed", "kind" to pending.kind, "ok" to ok)
        showCaptionWithFade(msg)
        speakIfEnabled(msg, lang)
    }

    fun cancelPendingSensitiveAction() {
        val hadPending = _uiState.value.pendingSensitiveAction != null
        _uiState.update { it.copy(pendingSensitiveAction = null) }
        if (hadPending) {
            val lang = _uiState.value.settings.language
            val msg = if (lang == EvaLanguage.ENGLISH) "Action canceled." else "Theek hai, cancel kar diya."
            showCaptionWithFade(msg)
            speakIfEnabled(msg, lang)
        }
    }

    private fun launchVerifiedIntent(context: Context, intent: Intent): Boolean {
        return runCatching {
            val resolved = intent.resolveActivity(context.packageManager)
            if (resolved != null) {
                context.startActivity(intent)
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    // --- Voice Input & Central Local-First Router ---

    private fun onUserInterruptSpeech() {
        ttsManager.stop()
        recomputeStatus()
    }

    private fun onWakeWordTriggered() {
        ttsManager.stop()
        audioOutputBridge.playWakeChime()
        _uiState.update {
            it.copy(
                isListening = true,
                status = EvaScanStatus.LISTENING,
                debugMetrics = it.debugMetrics.copy(wakeWordState = "WAKE_TRIGGERED")
            )
        }
    }

    private fun handleVoiceInputError(message: String) {
        EvaLogger.warn("SPEECH", "ignored_voice_error_keep_scanning", "msg" to message)
        recomputeStatus()
    }

    /**
     * Central entry point for every voice query.
     * Routes strictly through [LocalFirstAiRouter] so everyday commands, OCR, and visual identification
     * execute 100% locally with ZERO Gemini API calls.
     */
    fun handleVoiceInput(transcript: String) {
        val trimmed = transcript.trim()
        if (trimmed.isEmpty()) return

        val state = _uiState.value
        audioOutputBridge.playCommandAckChime()
        _uiState.update {
            it.copy(
                debugMetrics = it.debugMetrics.copy(lastTranscript = trimmed.take(44))
            )
        }

        // If Live Translate is active and it's not a stop/control command, translate directly
        val route = LocalFirstAiRouter.decideRoute(
            rawTranscript = trimmed,
            hasCameraFrame = frameHolder.snapshotLatestFrame() != null || state.permissions.cameraGranted,
            hasPendingSensitiveAction = state.pendingSensitiveAction != null
        )

        if (route.destination == AiRouteDestination.LOCAL_DEVICE_COMMAND && route.localCommand != null) {
            aiRepository.recordLocalHandled()
            executeLocalVoiceCommand(route.localCommand)
            return
        }

        if (state.isLiveTranslateActive) {
            handleLiveTranslateUtterance(trimmed)
            return
        }

        when (route.destination) {
            AiRouteDestination.LOCAL_OCR -> {
                aiRepository.recordLocalHandled()
                runLocalOcrQuery(trimmed)
            }
            AiRouteDestination.LOCAL_VISION -> {
                aiRepository.recordLocalHandled()
                runLocalVisionQuery(trimmed)
            }
            AiRouteDestination.CLOUD_GEMINI_SEARCH,
            AiRouteDestination.CLOUD_GEMINI_REASONING -> {
                if (state.settings.localOnlyMode || !state.hasApiKey) {
                    handleCloudUnavailableFallback(trimmed, route.enableGoogleSearch)
                } else {
                    routeCommandThroughGemini(trimmed, enableGoogleSearch = route.enableGoogleSearch)
                }
            }
            AiRouteDestination.LOCAL_DEVICE_COMMAND -> Unit
        }
    }

    private fun runLocalOcrQuery(question: String) {
        val lang = _uiState.value.settings.language
        activeAiJob?.cancel()
        audioOutputBridge.stop()
        _uiState.update { it.copy(status = EvaScanStatus.THINKING, caption = "Reading text offline...") }

        activeAiJob = viewModelScope.launch(Dispatchers.Default) {
            val started = SystemClock.elapsedRealtime()
            try {
                val frame = cameraBridge.awaitFreshFrame(maxAgeMs = 700L, timeoutMs = 400L)
                val response = localVisionEngine.readTextLocally(frame, lang)
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
                applyLocalResponse(response, elapsed, modelLabel = "ML Kit OCR (Offline)", intentLabel = "local_ocr", userQuestion = question)
            } catch (_: CancellationException) {
                // Clean cancel
            } finally {
                if (activeAiJob === coroutineContext[Job]) activeAiJob = null
                recomputeStatus()
            }
        }
    }

    private fun runLocalVisionQuery(question: String) {
        val state = _uiState.value
        val lang = state.settings.language
        activeAiJob?.cancel()
        audioOutputBridge.stop()
        _uiState.update { it.copy(status = EvaScanStatus.THINKING, caption = "Analyzing locally...") }

        activeAiJob = viewModelScope.launch(Dispatchers.Default) {
            val started = SystemClock.elapsedRealtime()
            try {
                val frame = cameraBridge.awaitFreshFrame(maxAgeMs = 700L, timeoutMs = 400L)
                val response = localVisionEngine.answerVisualQuestionLocally(
                    frame = frame,
                    question = question,
                    language = lang,
                    trackedObjects = _uiState.value.detectedObjects,
                    latestSceneLabels = latestSceneLabels,
                    visionPsyState = _uiState.value.visionPsyState
                )
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
                val modelTag = if (_uiState.value.visionPsyState.isNativeMtmdAvailable &&
                    _uiState.value.visionPsyState.isWeightsInstalled
                ) {
                    "VisionPsy-460M (Local)"
                } else {
                    "Local Vision AI (Offline)"
                }
                applyLocalResponse(response, elapsed, modelLabel = modelTag, intentLabel = "local_vision", userQuestion = question)
            } catch (_: CancellationException) {
                // Clean cancel
            } finally {
                if (activeAiJob === coroutineContext[Job]) activeAiJob = null
                recomputeStatus()
            }
        }
    }

    private fun applyLocalResponse(
        response: com.example.ai.EvaAiResponse,
        elapsedMs: Long,
        modelLabel: String,
        intentLabel: String,
        userQuestion: String
    ) {
        if (response.speech.isNotBlank()) {
            if (conversationHistory.size >= EvaAiRepository.MAX_CONVERSATION_TURNS) {
                conversationHistory.removeFirst()
            }
            conversationHistory.addLast(ConversationTurn(userQuestion, response.speech))
        }
        val lang = _uiState.value.settings.language
        _uiState.update { st ->
            st.copy(
                detectedObjects = if (response.objects.isNotEmpty()) response.objects else st.detectedObjects,
                caption = response.caption.ifBlank { response.speech },
                explanation = response.explanation ?: response.speech,
                ocrText = response.ocrText ?: st.ocrText,
                safetyAlert = response.safetyAlert,
                debugMetrics = st.debugMetrics.copy(
                    lastStatus = "LOCAL OK",
                    modelUsed = modelLabel,
                    latencyMs = elapsedMs,
                    firstTokenLatencyMs = elapsedMs,
                    lastIntent = intentLabel,
                    inferenceSource = response.inferenceSource
                )
            )
        }
        scheduleCaptionAutoFade()
        if (response.speech.isNotBlank()) {
            lastSpokenRaw = response.speech
            if (_uiState.value.settings.voiceEnabled) {
                ttsManager.speak(
                    text = response.speech,
                    language = lang,
                    playAlertToneFirst = !response.safetyAlert.isNullOrBlank()
                )
            }
        }
    }

    private fun handleCloudUnavailableFallback(question: String, wantedSearch: Boolean) {
        val state = _uiState.value
        val lang = state.settings.language
        val msg = when {
            state.settings.localOnlyMode -> {
                if (lang == EvaLanguage.ENGLISH) {
                    "Local-Only mode is on. Turn it off in Settings for internet search or cloud Q&A."
                } else {
                    "Abhi Local-Only mode chalu hai. Internet search ya cloud Q&A ke liye Settings mein ise band kijiye."
                }
            }
            wantedSearch -> {
                if (lang == EvaLanguage.ENGLISH) {
                    "Internet search needs a Gemini API key. Add it anytime in swipe-up Settings."
                } else {
                    "Internet search ke liye Gemini API key chahiye. Swipe-up Settings mein add kar sakte hain."
                }
            }
            else -> {
                if (lang == EvaLanguage.ENGLISH) {
                    "This question needs Gemini cloud AI. Add your optional API key in Settings, or ask me what's in front of the camera offline."
                } else {
                    "Is sawal ke liye Gemini cloud AI chahiye. Settings mein optional API key add kijiye, ya camera ke baare mein offline puchiye."
                }
            }
        }
        showCaptionWithFade(msg)
        speakIfEnabled(msg, lang)
    }

    private fun executeLocalVoiceCommand(command: LocalVoiceCommand) {
        val state = _uiState.value
        val lang = state.settings.language
        val intentLabel = command::class.java.simpleName.lowercase(Locale.ROOT)
        _uiState.update {
            it.copy(
                debugMetrics = it.debugMetrics.copy(
                    lastIntent = intentLabel,
                    inferenceSource = InferenceSource.LOCAL_MLKIT
                )
            )
        }

        when (command) {
            is LocalVoiceCommand.Repeat -> {
                val last = lastSpokenRaw
                val msg = last ?: if (lang == EvaLanguage.ENGLISH) "Nothing to repeat yet." else "Abhi tak maine kuch nahi bola."
                showCaptionWithFade(msg)
                speakIfEnabled(msg, lang)
            }

            is LocalVoiceCommand.Stop -> {
                activeAiJob?.cancel()
                activeAiJob = null
                stopLiveAudioSession(silent = true)
                if (state.isLiveTranslateActive) setLiveTranslateMode(enabled = false)
                _uiState.update { it.copy(pendingSensitiveAction = null) }
                audioOutputBridge.stop()
                audioInputBridge.cancelListening()
                val msg = if (lang == EvaLanguage.ENGLISH) "Stopped." else "Theek hai, ruk gayi."
                showCaptionWithFade(msg)
                recomputeStatus()
            }

            is LocalVoiceCommand.PauseScan -> {
                activeAiJob?.cancel()
                activeAiJob = null
                audioOutputBridge.stop()
                val msg = if (lang == EvaLanguage.ENGLISH) "Local scan paused." else "Local scan rok diya hai."
                _uiState.update { it.copy(isAutoScanPaused = true) }
                showCaptionWithFade(msg)
                speakIfEnabled(msg, lang)
                recomputeStatus()
            }

            is LocalVoiceCommand.ResumeScan -> {
                val msg = if (lang == EvaLanguage.ENGLISH) "Local scan resumed." else "Local scan phir se shuru kar diya."
                _uiState.update { it.copy(isAutoScanPaused = false) }
                showCaptionWithFade(msg)
                speakIfEnabled(msg, lang)
                recomputeStatus()
            }

            is LocalVoiceCommand.BoxesToggle -> {
                updateShowBoxes(command.show)
                val msg = if (command.show) {
                    if (lang == EvaLanguage.ENGLISH) "Object boxes on." else "Object boxes dikha rahi hoon."
                } else {
                    if (lang == EvaLanguage.ENGLISH) "Object boxes off." else "Object boxes hata diye hain."
                }
                showCaptionWithFade(msg)
                speakIfEnabled(msg, lang)
            }

            is LocalVoiceCommand.VoiceMuteToggle -> {
                updateVoiceEnabled(!command.mute)
                val msg = if (command.mute) "Voice muted" else {
                    if (lang == EvaLanguage.ENGLISH) "Voice is back on." else "Awaz phir se chalu ho gayi."
                }
                showCaptionWithFade(msg)
                if (!command.mute) audioOutputBridge.speak(msg, lang)
            }

            is LocalVoiceCommand.LanguageChange -> {
                updateLanguage(command.language)
                val msg = when (command.language) {
                    EvaLanguage.ENGLISH -> "Switched to English."
                    EvaLanguage.HINDI -> "अब मैं हिन्दी में बात करूँगी।"
                    EvaLanguage.HINGLISH -> "Theek hai, ab Hinglish mein baat karungi."
                }
                showCaptionWithFade(msg)
                speakIfEnabled(msg, command.language)
            }

            is LocalVoiceCommand.LocalStatusQuery -> handleLocalStatusQuery(command.type)
            is LocalVoiceCommand.MediaControl -> handleMediaControl(command.action)
            is LocalVoiceCommand.TakeScreenshot -> captureAndSaveMedia(includeHudOverlay = true)
            is LocalVoiceCommand.TakePhoto -> captureAndSaveMedia(includeHudOverlay = false)
            is LocalVoiceCommand.LiveTranslateControl -> setLiveTranslateMode(command.enabled, command.sourceLang, command.targetLang)
            is LocalVoiceCommand.LiveAudioToggle -> {
                if (command.enabled) startLiveAudioSession() else stopLiveAudioSession(silent = false)
            }
            is LocalVoiceCommand.RememberNote -> saveMemoryNote(command.noteText)
            is LocalVoiceCommand.RecallNotes -> recallMemoryNotes()
            is LocalVoiceCommand.Navigate -> launchGoogleMapsNavigation(command.destination)
            is LocalVoiceCommand.OpenModelSetup -> openModelSetup()

            is LocalVoiceCommand.RequestCall -> {
                val prompt = if (lang == EvaLanguage.ENGLISH) {
                    "Open dialer to call ${command.target}? Say Yes or tap Confirm."
                } else {
                    "${command.target} ko call karne ke liye dialer kholun? Haan boliye ya Confirm tap kijiye."
                }
                _uiState.update {
                    it.copy(
                        pendingSensitiveAction = PendingSensitiveAction(
                            id = UUID.randomUUID().toString(),
                            kind = "call",
                            target = command.target,
                            promptLabel = "Call ${command.target}?"
                        )
                    )
                }
                showCaptionWithFade(prompt, fadeAfterMs = 12_000L)
                speakIfEnabled(prompt, lang)
            }

            is LocalVoiceCommand.RequestSms -> {
                val prompt = if (lang == EvaLanguage.ENGLISH) {
                    "Open SMS for ${command.target}? Say Yes or tap Confirm."
                } else {
                    "${command.target} ko message bhejne ke liye SMS app kholun? Haan boliye ya Confirm tap kijiye."
                }
                _uiState.update {
                    it.copy(
                        pendingSensitiveAction = PendingSensitiveAction(
                            id = UUID.randomUUID().toString(),
                            kind = "sms",
                            target = command.target,
                            body = command.message,
                            promptLabel = "Message ${command.target}?"
                        )
                    )
                }
                showCaptionWithFade(prompt, fadeAfterMs = 12_000L)
                speakIfEnabled(prompt, lang)
            }

            is LocalVoiceCommand.RequestShare -> {
                val prompt = if (lang == EvaLanguage.ENGLISH) {
                    "Share this text now? Say Yes or tap Confirm."
                } else {
                    "Ise share karun? Haan boliye ya Confirm tap kijiye."
                }
                _uiState.update {
                    it.copy(
                        pendingSensitiveAction = PendingSensitiveAction(
                            id = UUID.randomUUID().toString(),
                            kind = "share",
                            target = "Share",
                            body = command.content,
                            promptLabel = "Share current text?"
                        )
                    )
                }
                showCaptionWithFade(prompt, fadeAfterMs = 12_000L)
                speakIfEnabled(prompt, lang)
            }

            is LocalVoiceCommand.ConfirmPendingAction -> confirmPendingSensitiveAction()
            is LocalVoiceCommand.CancelPendingAction -> cancelPendingSensitiveAction()
        }
    }

    private fun handleLocalStatusQuery(type: LocalStatusType) {
        val state = _uiState.value
        val lang = state.settings.language
        val app = getApplication<Application>()

        val reply = when (type) {
            LocalStatusType.TIME -> {
                val timeStr = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
                if (lang == EvaLanguage.ENGLISH) "It is $timeStr." else "Abhi $timeStr baje hain."
            }
            LocalStatusType.DATE -> {
                val dateStr = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date())
                if (lang == EvaLanguage.ENGLISH) "Today is $dateStr." else "Aaj $dateStr hai."
            }
            LocalStatusType.BATTERY -> {
                val pct = readBatteryPercent(app)
                _uiState.update { it.copy(batteryPercent = pct) }
                if (lang == EvaLanguage.ENGLISH) "Battery is at $pct percent." else "Battery abhi $pct percent hai."
            }
            LocalStatusType.WEATHER -> {
                val w = state.weather
                if (w != null) {
                    if (lang == EvaLanguage.ENGLISH) "It is ${w.tempC} degrees and ${w.condition}."
                    else "Abhi mausam ${w.tempC} degree hai, ${w.condition}."
                } else if (!state.permissions.locationGranted) {
                    if (lang == EvaLanguage.ENGLISH) "Location permission is off, so I cannot check local weather."
                    else "Location permission band hai, isliye mausam nahi dekh paa rahi."
                } else {
                    viewModelScope.launch { refreshWeatherSilently() }
                    if (lang == EvaLanguage.ENGLISH) "Weather is updating right now." else "Mausam ki jankari update ho rahi hai."
                }
            }
        }
        showCaptionWithFade(reply)
        speakIfEnabled(reply, lang)
    }

    private fun handleMediaControl(action: MediaControlAction) {
        val app = getApplication<Application>()
        val lang = _uiState.value.settings.language
        val msg = when (action) {
            MediaControlAction.PLAY_PAUSE -> {
                EvaMediaNotificationListener.dispatchMediaKey(app, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                if (lang == EvaLanguage.ENGLISH) "Toggled playback." else "Music toggle kar diya."
            }
            MediaControlAction.NEXT -> {
                EvaMediaNotificationListener.dispatchMediaKey(app, KeyEvent.KEYCODE_MEDIA_NEXT)
                if (lang == EvaLanguage.ENGLISH) "Next track." else "Agla gana laga diya."
            }
            MediaControlAction.PREVIOUS -> {
                EvaMediaNotificationListener.dispatchMediaKey(app, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                if (lang == EvaLanguage.ENGLISH) "Previous track." else "Pichla gana laga diya."
            }
            MediaControlAction.VOLUME_UP -> {
                EvaMediaNotificationListener.adjustMediaVolume(app, AudioManager.ADJUST_RAISE)
                if (lang == EvaLanguage.ENGLISH) "Volume up." else "Awaz badha di hai."
            }
            MediaControlAction.VOLUME_DOWN -> {
                EvaMediaNotificationListener.adjustMediaVolume(app, AudioManager.ADJUST_LOWER)
                if (lang == EvaLanguage.ENGLISH) "Volume down." else "Awaz kam kar di hai."
            }
        }
        showCaptionWithFade(msg)
        speakIfEnabled(msg, lang)
    }

    private fun captureAndSaveMedia(includeHudOverlay: Boolean) {
        val lang = _uiState.value.settings.language
        val app = getApplication<Application>()
        viewModelScope.launch {
            val frame = cameraBridge.awaitFreshFrame(maxAgeMs = 800L, timeoutMs = 400L)
            if (frame == null) {
                val msg = if (lang == EvaLanguage.ENGLISH) "Camera frame not ready yet." else "Camera frame abhi ready nahi hai."
                showCaptionWithFade(msg)
                speakIfEnabled(msg, lang)
                return@launch
            }
            val state = _uiState.value
            val result = if (includeHudOverlay) {
                EvaMediaCaptureSaver.saveHudScreenshot(
                    context = app,
                    frameJpegBytes = frame.jpegBytes,
                    hud = HudScreenshotMetadata(
                        clockText = state.clockText,
                        dateText = state.dateText,
                        weatherText = state.weather?.hudSummary,
                        captionText = state.caption,
                        modeText = state.bottomModeLabel,
                        batteryPercent = state.batteryPercent,
                        isOnline = state.isApiOnline,
                        detectedObjects = state.detectedObjects,
                        showBoxes = state.settings.showBoxes
                    )
                )
            } else {
                EvaMediaCaptureSaver.savePhotoOnly(app, frame.jpegBytes)
            }

            result.fold(
                onSuccess = {
                    val spoken = if (includeHudOverlay) {
                        if (lang == EvaLanguage.ENGLISH) "Screenshot saved to Pictures Eva." else "Screenshot le liya, Pictures Eva mein save ho gaya."
                    } else {
                        if (lang == EvaLanguage.ENGLISH) "Photo saved to Pictures Eva." else "Photo le liya, Pictures Eva mein save ho gaya."
                    }
                    showCaptionWithFade(spoken)
                    speakIfEnabled(spoken, lang)
                },
                onFailure = { err ->
                    val errText = "Save failed: ${err.message?.take(48) ?: "MediaStore error"}"
                    showCaptionWithFade(errText)
                    speakIfEnabled(
                        if (lang == EvaLanguage.ENGLISH) "Could not save image." else "Image save nahi ho payi.",
                        lang
                    )
                }
            )
        }
    }

    private fun saveMemoryNote(noteText: String) {
        val lang = _uiState.value.settings.language
        viewModelScope.launch {
            localRepository.addMemoryNote(noteText)
            val msg = if (lang == EvaLanguage.ENGLISH) "Got it, I'll remember: $noteText"
            else "Theek hai, maine yaad rakh liya: $noteText"
            showCaptionWithFade(msg)
            speakIfEnabled(msg, lang)
        }
    }

    private fun recallMemoryNotes() {
        val lang = _uiState.value.settings.language
        viewModelScope.launch {
            val notes = localRepository.getMemoryNotes()
            val msg = if (notes.isEmpty()) {
                if (lang == EvaLanguage.ENGLISH) "You haven't asked me to remember anything yet."
                else "Aapne abhi tak kuch yaad rakhne ko nahi kaha hai."
            } else {
                val recent = notes.take(3).joinToString("; ") { it.text }
                if (lang == EvaLanguage.ENGLISH) "You asked me to remember: $recent."
                else "Aapne yaad rakhne ko kaha tha: $recent."
            }
            showCaptionWithFade(msg)
            speakIfEnabled(msg, lang)
        }
    }

    private fun launchGoogleMapsNavigation(destination: String) {
        val app = getApplication<Application>()
        val lang = _uiState.value.settings.language
        val encoded = Uri.encode(destination)
        val navIntent = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$encoded")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = launchVerifiedIntent(app, navIntent) || launchVerifiedIntent(
            app,
            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$encoded")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        val msg = if (launched) {
            if (lang == EvaLanguage.ENGLISH) "Opening navigation to $destination." else "$destination ke liye navigation khol rahi hoon."
        } else {
            if (lang == EvaLanguage.ENGLISH) "Could not open Google Maps." else "Google Maps nahi khul paya."
        }
        showCaptionWithFade(msg)
        speakIfEnabled(msg, lang)
    }

    private fun setLiveTranslateMode(
        enabled: Boolean,
        sourceLang: String? = null,
        targetLang: String? = null
    ) {
        val state = _uiState.value
        val src = sourceLang ?: state.settings.translateSource
        val dst = targetLang ?: state.settings.translateTarget
        if (sourceLang != null || targetLang != null) {
            viewModelScope.launch { localRepository.setTranslatePair(src, dst) }
        }

        if (enabled) {
            if (state.settings.localOnlyMode || !state.hasApiKey) {
                handleCloudUnavailableFallback("live translate", wantedSearch = false)
                return
            }
            stopLiveAudioSession(silent = true)
            _uiState.update {
                it.copy(
                    isLiveTranslateActive = true,
                    liveTranslateSourceText = null,
                    liveTranslateTargetText = null,
                    status = EvaScanStatus.LIVE_TRANSLATE
                )
            }
            val localeTag = EvaVoiceCommandParser.languageToLocaleTag(src)
            speechManager.setContinuousCaptureMode(true, localeTag)
            val msg = if (state.settings.language == EvaLanguage.ENGLISH) "Live translate on: $src to $dst."
            else "Live translate chalu: $src se $dst."
            showCaptionWithFade(msg)
            speakIfEnabled(msg, state.settings.language)
        } else {
            speechManager.setContinuousCaptureMode(false, null)
            _uiState.update {
                it.copy(
                    isLiveTranslateActive = false,
                    liveTranslateSourceText = null,
                    liveTranslateTargetText = null
                )
            }
            val msg = if (state.settings.language == EvaLanguage.ENGLISH) "Live translate off." else "Live translate band kar diya."
            showCaptionWithFade(msg)
            speakIfEnabled(msg, state.settings.language)
            recomputeStatus()
        }
    }

    private fun handleLiveTranslateUtterance(utterance: String) {
        val state = _uiState.value
        activeAiJob?.cancel()
        _uiState.update { it.copy(status = EvaScanStatus.THINKING, liveTranslateSourceText = utterance) }

        activeAiJob = viewModelScope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            try {
                val res = aiRepository.translateLiveUtterance(
                    utterance = utterance,
                    langA = state.settings.translateSource,
                    langB = state.settings.translateTarget
                )
                res.fold(
                    onSuccess = { outcome ->
                        val src = outcome.response.sourceText ?: utterance
                        val dst = outcome.response.translatedText ?: outcome.response.speech
                        _uiState.update {
                            it.copy(
                                isApiOnline = true,
                                liveTranslateSourceText = src,
                                liveTranslateTargetText = dst,
                                caption = dst,
                                debugMetrics = it.debugMetrics.copy(
                                    lastStatus = "OK 200",
                                    modelUsed = outcome.modelUsed,
                                    latencyMs = outcome.latencyMs,
                                    lastIntent = "live_translate",
                                    inferenceSource = InferenceSource.CLOUD_GEMINI
                                )
                            )
                        }
                        if (dst.isNotBlank()) {
                            lastSpokenRaw = dst
                            speakIfEnabled(dst, state.settings.language)
                        }
                        scheduleCaptionAutoFade()
                    },
                    onFailure = { err ->
                        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
                        onAiFailure(err, elapsedMs = elapsed)
                    }
                )
            } catch (_: CancellationException) {
                // Clean cancellation
            } finally {
                if (activeAiJob === coroutineContext[Job]) activeAiJob = null
                recomputeStatus()
            }
        }
    }

    fun startLiveAudioSession() {
        val state = _uiState.value
        val apiKey = apiKeyStore.getApiKey()?.trim().orEmpty()
        if (state.settings.localOnlyMode || apiKey.isEmpty() || !state.permissions.audioGranted) {
            showCaptionWithFade("Optional Live Audio needs Mic + Gemini API key (and Local-Only off)")
            return
        }

        activeAiJob?.cancel()
        activeAiJob = null
        ttsManager.stop()
        if (state.isLiveTranslateActive) speechManager.setContinuousCaptureMode(false, null)
        _uiState.update {
            it.copy(
                isLiveTranslateActive = false,
                status = EvaScanStatus.THINKING,
                caption = "Connecting Live Audio..."
            )
        }

        viewModelScope.launch {
            val liveModel = aiRepository.resolveLatestLiveAudioModel()
            if (liveModel.isNullOrBlank()) {
                val msg = if (state.settings.language == EvaLanguage.ENGLISH) {
                    "Live audio model unavailable; using local voice mode."
                } else {
                    "Live audio model nahi mila, local voice mode chalu hai."
                }
                showCaptionWithFade(msg)
                speakIfEnabled(msg, state.settings.language)
                recomputeStatus()
                return@launch
            }

            speechManager.setExternalAudioCaptureActive(true)
            val initialFrame = cameraBridge.awaitFreshFrame(maxAgeMs = 800L, timeoutMs = 300L)?.jpegBytes
            aiRepository.liveVoiceClient.startAudioToAudioSession(
                apiKey = apiKey,
                modelName = liveModel,
                systemPrompt = EvaAiRepository.EVA_LIVE_AUDIO_SYSTEM_PROMPT,
                voiceName = EvaModels.PRIMARY_TTS_VOICE,
                initialFrameJpeg = initialFrame,
                callbacks = object : LiveAudioSessionCallbacks {
                    override fun onConnected(modelName: String) {
                        _uiState.update {
                            it.copy(
                                isLiveAudioActive = true,
                                isApiOnline = true,
                                status = EvaScanStatus.LIVE_AUDIO,
                                caption = "Live Audio active — speak naturally",
                                debugMetrics = it.debugMetrics.copy(
                                    lastStatus = "LIVE OK",
                                    modelUsed = modelName,
                                    lastIntent = "live_audio",
                                    inferenceSource = InferenceSource.CLOUD_GEMINI
                                )
                            )
                        }
                        audioOutputBridge.playWakeChime()
                        startLiveAudioCameraFeeder()
                    }

                    override fun onInputTranscript(text: String) {
                        _uiState.update {
                            it.copy(
                                partialTranscript = text,
                                debugMetrics = it.debugMetrics.copy(lastTranscript = text.take(44))
                            )
                        }
                    }

                    override fun onOutputTranscript(text: String) {
                        val clean = text.trim()
                        if (clean.isNotEmpty()) {
                            lastSpokenRaw = clean
                            showCaptionWithFade(clean)
                        }
                    }

                    override fun onAudioChunk(pcm24kMono: ByteArray) {
                        if (_uiState.value.settings.voiceEnabled) {
                            audioOutputBridge.enqueueLivePcmChunk(pcm24kMono)
                        }
                    }

                    override fun onInterrupted() {
                        audioOutputBridge.flushLiveAudioStream()
                    }

                    override fun onTurnComplete() {
                        scheduleCaptionAutoFade()
                    }

                    override fun onError(error: Throwable) {
                        stopLiveAudioSession(silent = true)
                        val (realErr, _) = EvaAiErrorClassifier.toFriendlyMessage(error, _uiState.value.settings.language)
                        showCaptionWithFade("Live fallback: $realErr")
                    }

                    override fun onClosed() {
                        liveFrameFeedJob?.cancel()
                        liveFrameFeedJob = null
                        audioOutputBridge.stopLiveAudioStream()
                        speechManager.setExternalAudioCaptureActive(false)
                        _uiState.update { it.copy(isLiveAudioActive = false) }
                        syncWakeWordActiveState()
                        recomputeStatus()
                    }
                }
            )
        }
    }

    private fun startLiveAudioCameraFeeder() {
        liveFrameFeedJob?.cancel()
        liveFrameFeedJob = viewModelScope.launch {
            while (isActive && aiRepository.liveVoiceClient.isSessionActive) {
                delay(2_500L)
                val frame = frameHolder.snapshotLatestFrame() ?: continue
                aiRepository.liveVoiceClient.sendCameraFrame(frame.jpegBytes)
            }
        }
    }

    fun stopLiveAudioSession(silent: Boolean = false) {
        liveFrameFeedJob?.cancel()
        liveFrameFeedJob = null
        aiRepository.liveVoiceClient.stopSession()
        audioOutputBridge.stopLiveAudioStream()
        speechManager.setExternalAudioCaptureActive(false)
        val wasActive = _uiState.value.isLiveAudioActive
        _uiState.update { it.copy(isLiveAudioActive = false) }
        syncWakeWordActiveState()
        recomputeStatus()
        if (!silent && wasActive) {
            val lang = _uiState.value.settings.language
            val msg = if (lang == EvaLanguage.ENGLISH) "Live audio ended." else "Live audio band kar diya."
            showCaptionWithFade(msg)
            speakIfEnabled(msg, lang)
        }
    }

    /**
     * On-demand Gemini Cloud query — invoked ONLY when LocalFirstAiRouter determines
     * live web search, complex reasoning, math, or foreign translation is genuinely required.
     */
    private fun routeCommandThroughGemini(transcript: String, enableGoogleSearch: Boolean) {
        val state = _uiState.value
        activeAiJob?.cancel()
        audioOutputBridge.stop()
        _uiState.update {
            it.copy(
                status = EvaScanStatus.THINKING,
                caption = if (enableGoogleSearch) "Searching web via Gemini..." else transcript.take(64)
            )
        }

        val historySnapshot = conversationHistory.toList()
        val language = state.settings.language
        val srcLang = state.settings.translateSource
        val dstLang = state.settings.translateTarget

        activeAiJob = viewModelScope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            try {
                // Attach camera frame only if user refers to visual context ("this", "ye", "is", "car", "sign", etc.)
                val lower = transcript.lowercase(Locale.ROOT)
                val needsFrame = lower.contains("this") || lower.contains("ye ") || lower.contains("yeh ") ||
                    lower.contains("is ") || lower.contains("ise") || lower.contains("sign") ||
                    lower.contains("car") || lower.contains("product") || lower.contains("bottle") ||
                    lower.contains("translate") || lower.contains("front") || lower.contains("saamne")
                val capturedFrame = if (needsFrame) {
                    cameraBridge.awaitFreshFrame(maxAgeMs = 500L, timeoutMs = 350L)
                } else {
                    null
                }
                val result = aiRepository.routeAndAnswerVoiceCommand(
                    transcript = transcript,
                    jpegBytes = capturedFrame?.jpegBytes,
                    language = language,
                    translateSource = srcLang,
                    translateTarget = dstLang,
                    history = historySnapshot,
                    enableGoogleSearch = enableGoogleSearch,
                    onChunk = null
                )
                result.fold(
                    onSuccess = { outcome ->
                        onCloudSuccess(
                            outcome = outcome,
                            frameWidth = capturedFrame?.width ?: _uiState.value.frameWidth,
                            frameHeight = capturedFrame?.height ?: _uiState.value.frameHeight,
                            userQuestion = transcript
                        )
                    },
                    onFailure = { err ->
                        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
                        // Offline graceful fallback: if real network offline & camera frame available, try local vision!
                        if (EvaAiErrorClassifier.isRealNetworkOffline(err) && capturedFrame != null) {
                            val localFallback = localVisionEngine.answerVisualQuestionLocally(
                                frame = capturedFrame,
                                question = transcript,
                                language = language,
                                trackedObjects = _uiState.value.detectedObjects,
                                latestSceneLabels = latestSceneLabels,
                                visionPsyState = _uiState.value.visionPsyState
                            )
                            _uiState.update { it.copy(isApiOnline = false) }
                            applyLocalResponse(localFallback, elapsed, "Offline Fallback Vision", "offline_fallback", transcript)
                        } else {
                            onAiFailure(err, elapsedMs = elapsed)
                        }
                    }
                )
            } catch (_: CancellationException) {
                // Clean cancellation
            } finally {
                if (activeAiJob === coroutineContext[Job]) activeAiJob = null
                recomputeStatus()
            }
        }
    }

    private fun onCloudSuccess(
        outcome: EvaVisionCallOutcome,
        frameWidth: Int,
        frameHeight: Int,
        userQuestion: String
    ) {
        val response = outcome.response
        val safety = response.safetyAlert
        val effectiveSpeech = when {
            !safety.isNullOrBlank() && response.speech.isBlank() -> safety
            !safety.isNullOrBlank() && !response.speech.contains(safety, ignoreCase = true) ->
                "$safety. ${response.speech}"
            else -> response.speech
        }

        if (effectiveSpeech.isNotBlank()) {
            if (conversationHistory.size >= EvaAiRepository.MAX_CONVERSATION_TURNS) {
                conversationHistory.removeFirst()
            }
            conversationHistory.addLast(ConversationTurn(userQuestion, effectiveSpeech))
        }

        val sourceSuffix = if (response.groundingSources.isNotEmpty()) {
            " [${response.groundingSources.first().take(24)}]"
        } else {
            ""
        }

        _uiState.update { state ->
            val nextCaption = (when {
                !response.ocrTranslation.isNullOrBlank() -> response.ocrTranslation
                response.caption.isNotBlank() -> response.caption
                effectiveSpeech.isNotBlank() -> effectiveSpeech
                else -> state.caption
            }) + sourceSuffix

            state.copy(
                isApiOnline = true,
                detectedObjects = if (response.objects.isNotEmpty()) response.objects else state.detectedObjects,
                frameWidth = if (frameWidth > 0) frameWidth else state.frameWidth,
                frameHeight = if (frameHeight > 0) frameHeight else state.frameHeight,
                caption = nextCaption,
                explanation = response.explanation ?: effectiveSpeech,
                ocrText = response.ocrText ?: state.ocrText,
                ocrTranslation = response.ocrTranslation ?: state.ocrTranslation,
                safetyAlert = safety,
                apiKeyError = null,
                debugMetrics = state.debugMetrics.copy(
                    lastStatus = "CLOUD OK",
                    modelUsed = outcome.modelUsed,
                    latencyMs = outcome.latencyMs,
                    firstTokenLatencyMs = outcome.firstTokenLatencyMs,
                    lastIntent = response.intent ?: "cloud_qa",
                    inferenceSource = response.inferenceSource
                )
            )
        }
        scheduleCaptionAutoFade()

        val state = _uiState.value
        if (state.settings.voiceEnabled && effectiveSpeech.isNotBlank()) {
            lastSpokenRaw = effectiveSpeech
            ttsManager.speak(
                text = effectiveSpeech,
                language = state.settings.language,
                playAlertToneFirst = !safety.isNullOrBlank()
            )
        }
    }

    private fun onAiFailure(throwable: Throwable, elapsedMs: Long) {
        val language = _uiState.value.settings.language
        val (realScreenError, spoken) = EvaAiErrorClassifier.toFriendlyMessage(throwable, language)
        val statusLabel = EvaAiErrorClassifier.extractHttpStatusLabel(throwable)
        val isRealOffline = EvaAiErrorClassifier.isRealNetworkOffline(throwable)

        _uiState.update { state ->
            state.copy(
                isApiOnline = !isRealOffline,
                caption = realScreenError,
                status = if (isRealOffline) EvaScanStatus.OFFLINE else EvaScanStatus.ERROR,
                apiKeyError = if (EvaAiErrorClassifier.isKeyOrAuthError(throwable)) realScreenError else state.apiKeyError,
                debugMetrics = state.debugMetrics.copy(
                    lastStatus = statusLabel,
                    latencyMs = elapsedMs
                )
            )
        }
        scheduleCaptionAutoFade(delayMs = CAPTION_FADE_MS)
        if (_uiState.value.settings.voiceEnabled) {
            runCatching { ttsManager.speak(text = spoken, language = language) }
        }
    }

    private fun showCaptionWithFade(text: String, fadeAfterMs: Long = CAPTION_FADE_MS) {
        _uiState.update { it.copy(caption = text) }
        scheduleCaptionAutoFade(fadeAfterMs)
    }

    private fun scheduleCaptionAutoFade(delayMs: Long = CAPTION_FADE_MS) {
        captionFadeJob?.cancel()
        captionFadeJob = viewModelScope.launch {
            delay(delayMs)
            _uiState.update { st ->
                if (!st.isSpeaking && !st.isListening && st.status != EvaScanStatus.THINKING) {
                    st.copy(
                        caption = "",
                        liveTranslateSourceText = if (st.isLiveTranslateActive) st.liveTranslateSourceText else null,
                        liveTranslateTargetText = if (st.isLiveTranslateActive) st.liveTranslateTargetText else null
                    )
                } else st
            }
        }
    }

    private fun speakIfEnabled(text: String, language: EvaLanguage) {
        lastSpokenRaw = text
        if (_uiState.value.settings.voiceEnabled) {
            runCatching { ttsManager.speak(text, language) }
        }
    }

    private fun recomputeStatus() {
        _uiState.update { state ->
            val nextStatus = when {
                !state.permissions.cameraGranted -> EvaScanStatus.NEEDS_PERMISSION
                state.isLiveAudioActive -> EvaScanStatus.LIVE_AUDIO
                state.isListening -> EvaScanStatus.LISTENING
                activeAiJob?.isActive == true -> EvaScanStatus.THINKING
                state.isSpeaking -> EvaScanStatus.SPEAKING
                state.isLiveTranslateActive -> EvaScanStatus.LIVE_TRANSLATE
                state.isAutoScanPaused -> EvaScanStatus.PAUSED
                state.hardwareProfile.isPowerSaveMode -> EvaScanStatus.BATTERY_SAVER
                else -> EvaScanStatus.LOCAL_ACTIVE
            }
            state.copy(status = nextStatus)
        }
    }

    override fun onCleared() {
        super.onCleared()
        activeAiJob?.cancel()
        captionFadeJob?.cancel()
        liveFrameFeedJob?.cancel()
        aiRepository.liveVoiceClient.stopSession()
        localObjectDetector.close()
        localOcrEngine.close()
        networkMonitor.stop()
        audioInputBridge.destroy()
        audioOutputBridge.shutdown()
        cameraBridge.stop()
    }

    companion object {
        const val CAPTION_FADE_MS = 6_000L
        private const val WEATHER_REFRESH_INTERVAL_MS = 15 * 60_000L

        internal fun formatClockNow(): String =
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

        internal fun formatDateNow(): String =
            SimpleDateFormat("EEE, d MMM", Locale.getDefault()).format(Date())

        internal fun readBatteryPercent(context: Context): Int {
            return runCatching {
                val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
                if (pct in 0..100) pct else 100
            }.getOrDefault(100)
        }
    }
}
