package com.example.viewmodel

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.SystemClock
import android.view.KeyEvent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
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
import com.example.ai.LiveAudioSessionCallbacks
import com.example.ai.LocalStatusType
import com.example.ai.LocalVoiceCommand
import com.example.ai.MediaControlAction
import com.example.ai.ScanSpeed
import com.example.data.EvaLocalRepository
import com.example.data.EvaMemoryNote
import com.example.data.SecureApiKeyStore
import com.example.diagnostics.EvaLogger
import com.example.hardware.AndroidNetworkMonitor
import com.example.hardware.CameraFrameHolder
import com.example.hardware.EvaMediaCaptureSaver
import com.example.hardware.EvaMediaNotificationListener
import com.example.hardware.EvaPermissionSnapshot
import com.example.hardware.EvaTtsManager
import com.example.hardware.HudMediaState
import com.example.hardware.HudScreenshotMetadata
import com.example.hardware.HudWeatherInfo
import com.example.hardware.OpenMeteoWeatherProvider
import com.example.hardware.PermissionHelper
import com.example.hardware.SpeechWakeWordManager
import com.example.hardware.glasses.GlassesAudioInputBridge
import com.example.hardware.glasses.GlassesAudioOutputBridge
import com.example.hardware.glasses.GlassesCameraBridge
import com.example.hardware.glasses.PhoneAudioInputBridge
import com.example.hardware.glasses.PhoneAudioOutputBridge
import com.example.hardware.glasses.PhoneCameraBridge
import kotlinx.coroutines.CancellationException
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

data class EvaHudUiState(
    val hasApiKey: Boolean = false,
    val maskedApiKey: String? = null,
    val apiKeyError: String? = null,
    val isVerifyingApiKey: Boolean = false,
    val permissions: EvaPermissionSnapshot = EvaPermissionSnapshot(),
    val settings: EvaSettings = EvaSettings(),
    val status: EvaScanStatus = EvaScanStatus.NEEDS_KEY,
    val isAutoScanPaused: Boolean = false,
    val isBatterySaverPaused: Boolean = false,
    val isSettingsSheetOpen: Boolean = false,
    val isListening: Boolean = false,
    val isSpeaking: Boolean = false,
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
    val notesCount: Int = 0
) {
    val bottomModeLabel: String
        get() = when {
            isLiveAudioActive -> "LIVE AUDIO"
            isLiveTranslateActive -> "${settings.translateSource} → ${settings.translateTarget}"
            else -> "${settings.translateSource} → ${settings.translateTarget}"
        }
}

/**
 * AR Smart-Glasses Voice Assistant ViewModel:
 * - Always-on "Eva" wake word (default enabled) with soft chime and instant speech barge-in
 * - Hybrid local fuzzy command parser + single Gemini JSON intent router ({intent, args, speech})
 * - Full-duplex Gemini Live Audio-to-Audio assistant (dynamically resolved latest bidiGenerateContent model)
 *   with automatic seamless fallback to generateContent + Gemini TTS
 * - Live two-way conversation translation, local notes memory, MediaStore screenshot/photo saving,
 *   Open-Meteo weather (fail silent), NotificationListener media title, BatteryManager %, and 6s caption auto-fade
 */
class EvaHudViewModel(application: Application) : AndroidViewModel(application) {

    val cameraBridge: GlassesCameraBridge = PhoneCameraBridge()
    val frameHolder: CameraFrameHolder get() = cameraBridge.frameHolder

    private val apiKeyStore = SecureApiKeyStore(application)
    private val localRepository = EvaLocalRepository(application)
    private val aiRepository = EvaAiRepository(apiKeyStore)
    private val networkMonitor = AndroidNetworkMonitor(application)
    private val weatherProvider = OpenMeteoWeatherProvider(application)

    private val ttsManager = EvaTtsManager(
        context = application,
        synthesizeGeminiPcm = { sentence -> aiRepository.synthesizeSpeechPcm(sentence) }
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

    private val _uiState = MutableStateFlow(
        EvaHudUiState(
            hasApiKey = apiKeyStore.hasSavedKey.value,
            maskedApiKey = apiKeyStore.maskedPreview.value,
            permissions = PermissionHelper.snapshot(application),
            clockText = formatClockNow(),
            dateText = formatDateNow(),
            batteryPercent = readBatteryPercent(application)
        )
    )
    val uiState: StateFlow<EvaHudUiState> = _uiState.asStateFlow()

    private val conversationHistory = ArrayDeque<ConversationTurn>(EvaAiRepository.MAX_CONVERSATION_TURNS)

    @Volatile
    private var isForeground: Boolean = true

    @Volatile
    private var activeAiJob: Job? = null

    private var autoScanLoopJob: Job? = null
    private var captionFadeJob: Job? = null
    private var liveFrameFeedJob: Job? = null
    private var lastAnalyzedLuma: ByteArray? = null
    private var lastSceneActivityAtMs: Long = SystemClock.elapsedRealtime()
    private var lastObjectsUpdatedAtMs: Long = 0L
    private var lastSpokenNormalized: String = ""
    private var lastSpokenRaw: String? = null
    private var lastAnnouncedErrorKey: String? = null
    private var consecutiveErrorCount: Int = 0
    private var nextAllowedScanAtMs: Long = 0L
    private var lastStationaryScanAtMs: Long = 0L
    private var cachedNotes: List<EvaMemoryNote> = emptyList()

    init {
        networkMonitor.start()
        EvaMediaNotificationListener.refreshPermissionOnly(application)
        observeSettings()
        observeHardwareFlows()
        startHudTelemetryLoops()
        recomputeStatus()
        startAutoScanLoop()
        if (apiKeyStore.hasSavedKey.value) {
            viewModelScope.launch { aiRepository.ensureLatestModelsResolved() }
        }
    }

    private fun observeSettings() {
        viewModelScope.launch {
            localRepository.settingsFlow.collectLatest { settings ->
                _uiState.update { it.copy(settings = settings) }
                speechManager.setLanguage(settings.language)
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
                if (!speaking) {
                    scheduleCaptionAutoFade()
                }
                recomputeStatus()
            }
        }
        viewModelScope.launch {
            speechManager.isListening.collectLatest { listening ->
                _uiState.update { it.copy(isListening = listening) }
                recomputeStatus()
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
            EvaMediaNotificationListener.mediaState.collectLatest { media ->
                _uiState.update { it.copy(mediaState = media) }
            }
        }
        viewModelScope.launch {
            networkMonitor.isOnline.collectLatest { online ->
                if (online) {
                    consecutiveErrorCount = 0
                    nextAllowedScanAtMs = 0L
                }
            }
        }
    }

    private fun startHudTelemetryLoops() {
        // Clock, date, battery ticker
        viewModelScope.launch {
            while (isActive) {
                val app = getApplication<Application>()
                _uiState.update {
                    it.copy(
                        clockText = formatClockNow(),
                        dateText = formatDateNow(),
                        batteryPercent = readBatteryPercent(app)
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
            state.hasApiKey &&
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
            lastSceneActivityAtMs = SystemClock.elapsedRealtime()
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
        lastAnnouncedErrorKey = null
        consecutiveErrorCount = 0
        nextAllowedScanAtMs = 0L
        lastAnalyzedLuma = null
        lastSceneActivityAtMs = SystemClock.elapsedRealtime()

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
            syncWakeWordActiveState()
            recomputeStatus()
        }
    }

    fun clearApiKey() {
        activeAiJob?.cancel()
        activeAiJob = null
        stopLiveAudioSession(silent = true)
        ttsManager.stop()
        speechManager.cancelListening()
        apiKeyStore.clearApiKey()
        conversationHistory.clear()
        lastAnalyzedLuma = null
        lastSpokenNormalized = ""
        lastSpokenRaw = null
        _uiState.update {
            it.copy(
                hasApiKey = false,
                maskedApiKey = null,
                apiKeyError = null,
                detectedObjects = emptyList(),
                caption = "",
                liveTranslateSourceText = null,
                liveTranslateTargetText = null,
                isLiveTranslateActive = false,
                safetyAlert = null,
                isSettingsSheetOpen = false,
                debugMetrics = EvaDebugMetrics()
            )
        }
        recomputeStatus()
    }

    fun onScreenTap() {
        val state = _uiState.value
        if (!state.hasApiKey || state.isSettingsSheetOpen) return

        if (state.isBatterySaverPaused) {
            lastSceneActivityAtMs = SystemClock.elapsedRealtime()
            _uiState.update { it.copy(isBatterySaverPaused = false) }
        }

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
        if (!state.hasApiKey || state.isSettingsSheetOpen) return

        val nowPaused = !state.isAutoScanPaused
        if (nowPaused) {
            activeAiJob?.cancel()
            activeAiJob = null
            ttsManager.stop()
            val msg = when (state.settings.language) {
                EvaLanguage.ENGLISH -> "Auto-scan paused"
                EvaLanguage.HINDI -> "ऑटो-स्कैन रुका हुआ है"
                EvaLanguage.HINGLISH -> "Auto-scan paused"
            }
            _uiState.update { it.copy(isAutoScanPaused = true, isBatterySaverPaused = false) }
            showCaptionWithFade(msg)
        } else {
            lastSceneActivityAtMs = SystemClock.elapsedRealtime()
            lastAnalyzedLuma = null
            nextAllowedScanAtMs = 0L
            val msg = when (state.settings.language) {
                EvaLanguage.ENGLISH -> "Auto-scan resumed"
                EvaLanguage.HINDI -> "ऑटो-स्कैन शुरू"
                EvaLanguage.HINGLISH -> "Auto-scan chalu"
            }
            _uiState.update { it.copy(isAutoScanPaused = false, isBatterySaverPaused = false) }
            showCaptionWithFade(msg)
        }
        recomputeStatus()
    }

    /**
     * Long-pressing the top-right status dot toggles the hidden monochrome debug line
     * (wake word state, last transcript, last intent, model used, latency).
     */
    fun toggleHiddenDebugLine() {
        _uiState.update { it.copy(isDebugLineVisible = !it.isDebugLineVisible) }
    }

    fun openSettingsSheet() {
        _uiState.update { it.copy(isSettingsSheetOpen = true) }
    }

    fun closeSettingsSheet() {
        _uiState.update { it.copy(isSettingsSheetOpen = false) }
    }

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
     * Entry point for every captured voice transcript (from wake word, tap-to-talk, or live translate).
     */
    private fun handleVoiceInput(transcript: String) {
        val trimmed = transcript.trim()
        if (trimmed.isEmpty()) return

        val state = _uiState.value
        if (!state.hasApiKey) return

        // Instant acknowledgement feedback
        audioOutputBridge.playCommandAckChime()
        _uiState.update {
            it.copy(
                debugMetrics = it.debugMetrics.copy(lastTranscript = trimmed.take(44))
            )
        }

        // 1. Check fast local fuzzy commands first (even inside live translate so "stop" / "live translate off" works immediately!)
        val localCmd = EvaVoiceCommandParser.parseLocalCommand(trimmed)
        if (localCmd != null) {
            executeLocalVoiceCommand(localCmd, rawTranscript = trimmed)
            return
        }

        // 2. If Live Translate mode is active, translate utterance continuously
        if (state.isLiveTranslateActive) {
            handleLiveTranslateUtterance(trimmed)
            return
        }

        // 3. Route through ONE Gemini intent-classification + vision/Q&A call
        routeCommandThroughGemini(trimmed)
    }

    private fun executeLocalVoiceCommand(command: LocalVoiceCommand, rawTranscript: String) {
        val state = _uiState.value
        val lang = state.settings.language
        val intentLabel = command::class.java.simpleName.lowercase(Locale.ROOT)
        _uiState.update { it.copy(debugMetrics = it.debugMetrics.copy(lastIntent = intentLabel)) }

        when (command) {
            is LocalVoiceCommand.Repeat -> {
                val last = lastSpokenRaw
                if (!last.isNullOrBlank()) {
                    showCaptionWithFade(last)
                    speakIfEnabled(last, lang)
                } else {
                    val msg = if (lang == EvaLanguage.ENGLISH) "Nothing to repeat yet." else "Abhi tak maine kuch nahi bola."
                    showCaptionWithFade(msg)
                    speakIfEnabled(msg, lang)
                }
            }

            is LocalVoiceCommand.Stop -> {
                activeAiJob?.cancel()
                activeAiJob = null
                stopLiveAudioSession(silent = true)
                if (state.isLiveTranslateActive) {
                    setLiveTranslateMode(enabled = false)
                }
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
                val msg = if (lang == EvaLanguage.ENGLISH) "Auto-scan paused." else "Auto-scan rok diya hai."
                _uiState.update { it.copy(isAutoScanPaused = true, isBatterySaverPaused = false) }
                showCaptionWithFade(msg)
                speakIfEnabled(msg, lang)
                recomputeStatus()
            }

            is LocalVoiceCommand.ResumeScan -> {
                lastSceneActivityAtMs = SystemClock.elapsedRealtime()
                lastAnalyzedLuma = null
                nextAllowedScanAtMs = 0L
                val msg = if (lang == EvaLanguage.ENGLISH) "Auto-scan resumed." else "Auto-scan phir se shuru kar diya."
                _uiState.update { it.copy(isAutoScanPaused = false, isBatterySaverPaused = false) }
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
                val msg = if (command.mute) {
                    "Voice muted"
                } else {
                    if (lang == EvaLanguage.ENGLISH) "Voice is back on." else "Awaz phir se chalu ho gayi."
                }
                showCaptionWithFade(msg)
                if (!command.mute) {
                    audioOutputBridge.speak(msg, lang)
                }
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

            is LocalVoiceCommand.LocalStatusQuery -> {
                handleLocalStatusQuery(command.type)
            }

            is LocalVoiceCommand.MediaControl -> {
                handleMediaControl(command.action)
            }

            is LocalVoiceCommand.TakeScreenshot -> {
                captureAndSaveMedia(includeHudOverlay = true)
            }

            is LocalVoiceCommand.TakePhoto -> {
                captureAndSaveMedia(includeHudOverlay = false)
            }

            is LocalVoiceCommand.LiveTranslateControl -> {
                setLiveTranslateMode(
                    enabled = command.enabled,
                    sourceLang = command.sourceLang,
                    targetLang = command.targetLang
                )
            }

            is LocalVoiceCommand.LiveAudioToggle -> {
                if (command.enabled) {
                    startLiveAudioSession()
                } else {
                    stopLiveAudioSession(silent = false)
                }
            }

            is LocalVoiceCommand.RememberNote -> {
                saveMemoryNote(command.noteText)
            }

            is LocalVoiceCommand.RecallNotes -> {
                recallMemoryNotes()
            }

            is LocalVoiceCommand.Navigate -> {
                launchGoogleMapsNavigation(command.destination)
            }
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
                    if (lang == EvaLanguage.ENGLISH) {
                        "It is ${w.tempC} degrees and ${w.condition}."
                    } else {
                        "Abhi mausam ${w.tempC} degree hai, ${w.condition}."
                    }
                } else if (!state.permissions.locationGranted) {
                    if (lang == EvaLanguage.ENGLISH) {
                        "Location permission is off, so I cannot check local weather."
                    } else {
                        "Location permission band hai, isliye mausam nahi dekh paa rahi."
                    }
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
            val msg = if (lang == EvaLanguage.ENGLISH) {
                "Got it, I'll remember: $noteText"
            } else {
                "Theek hai, maine yaad rakh liya: $noteText"
            }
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
        val launched = runCatching {
            app.startActivity(navIntent)
            true
        }.getOrElse {
            runCatching {
                val webIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$encoded")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                app.startActivity(webIntent)
                true
            }.getOrDefault(false)
        }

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
            val msg = if (state.settings.language == EvaLanguage.ENGLISH) {
                "Live translate on: $src to $dst."
            } else {
                "Live translate chalu: $src se $dst."
            }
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
            val msg = if (state.settings.language == EvaLanguage.ENGLISH) {
                "Live translate off."
            } else {
                "Live translate band kar diya."
            }
            showCaptionWithFade(msg)
            speakIfEnabled(msg, state.settings.language)
            recomputeStatus()
        }
    }

    private fun handleLiveTranslateUtterance(utterance: String) {
        val state = _uiState.value
        activeAiJob?.cancel()
        _uiState.update {
            it.copy(
                status = EvaScanStatus.THINKING,
                liveTranslateSourceText = utterance
            )
        }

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
                                    lastIntent = "live_translate"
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
                        onAiFailure(err, isVoiceAnswer = true, elapsedMs = elapsed)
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

    /**
     * Starts real-time Gemini Live Audio-to-Audio conversation using the latest discovered
     * bidiGenerateContent model. Automatically falls back to normal voice pipeline if unavailable.
     */
    fun startLiveAudioSession() {
        val state = _uiState.value
        val apiKey = apiKeyStore.getApiKey()?.trim().orEmpty()
        if (apiKey.isEmpty() || !state.permissions.audioGranted) {
            showCaptionWithFade("Mic and API key required for Live Audio")
            return
        }

        activeAiJob?.cancel()
        activeAiJob = null
        ttsManager.stop()
        if (state.isLiveTranslateActive) {
            speechManager.setContinuousCaptureMode(false, null)
        }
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
                    "Live audio model unavailable; using fast voice mode."
                } else {
                    "Live audio model nahi mila, normal voice mode chalu hai."
                }
                showCaptionWithFade(msg)
                speakIfEnabled(msg, state.settings.language)
                recomputeStatus()
                return@launch
            }

            // Pause SpeechRecognizer so Gemini Live has exclusive AudioRecord access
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
                                    lastIntent = "live_audio"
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
                        EvaLogger.warn("LIVE_AUDIO", "fallback_to_rest_tts", throwable = error)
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
     * Routes any non-local or ambiguous voice transcript through ONE Gemini call returning JSON {intent, args, speech, ...}.
     */
    private fun routeCommandThroughGemini(transcript: String) {
        val state = _uiState.value
        activeAiJob?.cancel()
        audioOutputBridge.stop()
        lastSceneActivityAtMs = SystemClock.elapsedRealtime()
        _uiState.update {
            it.copy(
                isBatterySaverPaused = false,
                status = EvaScanStatus.THINKING,
                caption = transcript.take(64)
            )
        }

        val historySnapshot = conversationHistory.toList()
        val language = state.settings.language
        val srcLang = state.settings.translateSource
        val dstLang = state.settings.translateTarget

        activeAiJob = viewModelScope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            try {
                val capturedFrame = cameraBridge.awaitFreshFrame(maxAgeMs = 500L, timeoutMs = 350L)
                val result = aiRepository.routeAndAnswerVoiceCommand(
                    transcript = transcript,
                    jpegBytes = capturedFrame?.jpegBytes,
                    language = language,
                    translateSource = srcLang,
                    translateTarget = dstLang,
                    history = historySnapshot,
                    onChunk = null
                )
                result.fold(
                    onSuccess = { outcome ->
                        handleGeminiRoutedOutcome(
                            outcome = outcome,
                            frameWidth = capturedFrame?.width ?: _uiState.value.frameWidth,
                            frameHeight = capturedFrame?.height ?: _uiState.value.frameHeight,
                            userQuestion = transcript
                        )
                    },
                    onFailure = { err ->
                        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
                        onAiFailure(err, isVoiceAnswer = true, elapsedMs = elapsed)
                    }
                )
            } catch (_: CancellationException) {
                // Superseded cleanly
            } finally {
                if (activeAiJob === coroutineContext[Job]) {
                    activeAiJob = null
                }
                recomputeStatus()
            }
        }
    }

    private fun handleGeminiRoutedOutcome(
        outcome: EvaVisionCallOutcome,
        frameWidth: Int,
        frameHeight: Int,
        userQuestion: String
    ) {
        val resp = outcome.response
        val intent = resp.intent.orEmpty().lowercase(Locale.ROOT)
        val args = resp.args

        _uiState.update {
            it.copy(
                isApiOnline = true,
                debugMetrics = it.debugMetrics.copy(
                    lastStatus = "OK 200",
                    modelUsed = outcome.modelUsed,
                    latencyMs = outcome.latencyMs,
                    firstTokenLatencyMs = outcome.firstTokenLatencyMs,
                    lastIntent = intent.ifBlank { "ask_anything" }
                )
            )
        }

        // Dispatch device-level intents returned by Gemini intent classifier
        when (intent) {
            "take_screenshot" -> {
                captureAndSaveMedia(includeHudOverlay = true)
                return
            }
            "take_photo" -> {
                captureAndSaveMedia(includeHudOverlay = false)
                return
            }
            "remember_this" -> {
                val note = args["note"]?.takeIf { it.isNotBlank() } ?: userQuestion
                saveMemoryNote(note)
                return
            }
            "recall" -> {
                recallMemoryNotes()
                return
            }
            "navigate" -> {
                val dest = args["destination"]?.takeIf { it.isNotBlank() } ?: userQuestion
                launchGoogleMapsNavigation(dest)
                return
            }
            "local_status" -> {
                val q = when (args["query"]?.lowercase(Locale.ROOT)) {
                    "date" -> LocalStatusType.DATE
                    "battery" -> LocalStatusType.BATTERY
                    "weather" -> LocalStatusType.WEATHER
                    else -> LocalStatusType.TIME
                }
                handleLocalStatusQuery(q)
                return
            }
            "media_control" -> {
                val act = when (args["action"]?.lowercase(Locale.ROOT)) {
                    "next" -> MediaControlAction.NEXT
                    "previous" -> MediaControlAction.PREVIOUS
                    "volume_up" -> MediaControlAction.VOLUME_UP
                    "volume_down" -> MediaControlAction.VOLUME_DOWN
                    else -> MediaControlAction.PLAY_PAUSE
                }
                handleMediaControl(act)
                return
            }
            "live_translate" -> {
                val enable = args["enabled"]?.equals("false", ignoreCase = true) != true
                setLiveTranslateMode(
                    enabled = enable,
                    sourceLang = args["source_language"],
                    targetLang = args["target_language"]
                )
                return
            }
            "hud_control" -> {
                when (args["action"]?.lowercase(Locale.ROOT)) {
                    "repeat" -> executeLocalVoiceCommand(LocalVoiceCommand.Repeat, userQuestion)
                    "stop" -> executeLocalVoiceCommand(LocalVoiceCommand.Stop, userQuestion)
                    "pause_scan" -> executeLocalVoiceCommand(LocalVoiceCommand.PauseScan, userQuestion)
                    "resume_scan" -> executeLocalVoiceCommand(LocalVoiceCommand.ResumeScan, userQuestion)
                    "boxes_on" -> executeLocalVoiceCommand(LocalVoiceCommand.BoxesToggle(true), userQuestion)
                    "boxes_off" -> executeLocalVoiceCommand(LocalVoiceCommand.BoxesToggle(false), userQuestion)
                    "mute" -> executeLocalVoiceCommand(LocalVoiceCommand.VoiceMuteToggle(true), userQuestion)
                    "unmute" -> executeLocalVoiceCommand(LocalVoiceCommand.VoiceMuteToggle(false), userQuestion)
                    "live_audio_on" -> executeLocalVoiceCommand(LocalVoiceCommand.LiveAudioToggle(true), userQuestion)
                    "live_audio_off" -> executeLocalVoiceCommand(LocalVoiceCommand.LiveAudioToggle(false), userQuestion)
                    "set_language" -> {
                        val target = EvaLanguage.fromStorageKey(args["language"])
                        executeLocalVoiceCommand(LocalVoiceCommand.LanguageChange(target), userQuestion)
                    }
                    else -> onAiSuccess(outcome, frameWidth, frameHeight, isVoiceAnswer = true, userQuestion = userQuestion)
                }
                return
            }
        }

        // Standard vision / OCR / translate_view / ask_anything answer
        onAiSuccess(
            outcome = outcome,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            isVoiceAnswer = true,
            userQuestion = userQuestion
        )
    }

    private fun startAutoScanLoop() {
        autoScanLoopJob?.cancel()
        autoScanLoopJob = viewModelScope.launch {
            var waitedMs = 0L
            while (isActive && frameHolder.snapshotLatestFrame() == null && waitedMs < 3_000L) {
                delay(200L)
                waitedMs += 200L
            }

            while (isActive) {
                val intervalMs = _uiState.value.settings.scanSpeed.intervalMs
                runCatching {
                    maybeRunAutoScanCycle()
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    EvaLogger.warn("SCAN", "loop_cycle_error", throwable = err)
                }
                val delayMs = if (frameHolder.snapshotLatestFrame() == null) 350L else intervalMs
                delay(delayMs)
            }
        }
    }

    private suspend fun maybeRunAutoScanCycle() {
        val state = _uiState.value
        if (!isForeground || !state.hasApiKey || !state.permissions.cameraGranted) return
        if (state.isAutoScanPaused || state.isSettingsSheetOpen || state.isLiveTranslateActive || state.isLiveAudioActive) return
        if (activeAiJob?.isActive == true) return

        val now = SystemClock.elapsedRealtime()
        if (now < nextAllowedScanAtMs) return

        val frame = frameHolder.snapshotLatestFrame() ?: return
        val sceneDiff = CameraFrameHolder.computeSceneDifference(lastAnalyzedLuma, frame.lumaFingerprint)
        val isStationary = lastAnalyzedLuma != null && sceneDiff < CameraFrameHolder.SCENE_CHANGE_MAD_THRESHOLD

        if (state.isBatterySaverPaused) {
            if (sceneDiff >= CameraFrameHolder.SCENE_CHANGE_MAD_THRESHOLD * 1.4f) {
                lastSceneActivityAtMs = now
                lastStationaryScanAtMs = now
                _uiState.update { it.copy(isBatterySaverPaused = false) }
            } else {
                return
            }
        } else if (isStationary) {
            if ((now - lastSceneActivityAtMs) >= BATTERY_SAVER_IDLE_MS) {
                val msg = when (state.settings.language) {
                    EvaLanguage.ENGLISH -> "Battery saver paused — move or speak"
                    EvaLanguage.HINDI -> "बैटरी सेवर चालू"
                    EvaLanguage.HINGLISH -> "Battery saver paused"
                }
                _uiState.update {
                    it.copy(
                        isBatterySaverPaused = true,
                        status = EvaScanStatus.BATTERY_SAVER
                    )
                }
                showCaptionWithFade(msg)
                EvaLogger.info("SCAN", "battery_saver_paused")
                return
            }
            val timeSinceLastScan = now - lastStationaryScanAtMs
            if (timeSinceLastScan < STATIONARY_SCAN_INTERVAL_MS) {
                return
            }
        }

        if (!isStationary) {
            lastSceneActivityAtMs = now
        }
        lastStationaryScanAtMs = now

        _uiState.update {
            it.copy(
                debugMetrics = it.debugMetrics.copy(lastStatus = "SCANNING", isStreaming = true)
            )
        }
        val language = state.settings.language
        val startedAt = SystemClock.elapsedRealtime()

        val job = viewModelScope.launch {
            try {
                val result = aiRepository.analyzeAutoScan(
                    jpegBytes = frame.jpegBytes,
                    language = language,
                    lastSpokenSentence = lastSpokenRaw,
                    isManualTest = false,
                    onChunk = null
                )
                result.fold(
                    onSuccess = { outcome ->
                        lastAnalyzedLuma = frame.lumaFingerprint
                        onAiSuccess(
                            outcome = outcome,
                            frameWidth = frame.width,
                            frameHeight = frame.height,
                            isVoiceAnswer = false,
                            userQuestion = null
                        )
                    },
                    onFailure = { err ->
                        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
                        onAiFailure(err, isVoiceAnswer = false, elapsedMs = elapsed)
                    }
                )
            } catch (_: CancellationException) {
                // Cancelled cleanly
            } finally {
                if (activeAiJob === coroutineContext[Job]) {
                    activeAiJob = null
                }
                recomputeStatus()
            }
        }
        activeAiJob = job
        job.join()
    }

    private fun onAiSuccess(
        outcome: EvaVisionCallOutcome,
        frameWidth: Int,
        frameHeight: Int,
        isVoiceAnswer: Boolean,
        userQuestion: String?
    ) {
        val response = outcome.response
        consecutiveErrorCount = 0
        nextAllowedScanAtMs = 0L
        lastAnnouncedErrorKey = null

        val safety = response.safetyAlert
        val effectiveSpeech = when {
            !safety.isNullOrBlank() && response.speech.isBlank() -> safety
            !safety.isNullOrBlank() && !response.speech.contains(safety, ignoreCase = true) ->
                "$safety. ${response.speech}"
            else -> response.speech
        }

        if (isVoiceAnswer && !userQuestion.isNullOrBlank() && effectiveSpeech.isNotBlank()) {
            if (conversationHistory.size >= EvaAiRepository.MAX_CONVERSATION_TURNS) {
                conversationHistory.removeFirst()
            }
            conversationHistory.addLast(
                ConversationTurn(
                    userText = userQuestion,
                    assistantSpeech = effectiveSpeech
                )
            )
        }

        val now = SystemClock.elapsedRealtime()
        _uiState.update { state ->
            val isSceneStationary = lastAnalyzedLuma != null &&
                frameHolder.snapshotLatestFrame()?.let {
                    CameraFrameHolder.computeSceneDifference(lastAnalyzedLuma, it.lumaFingerprint) < CameraFrameHolder.SCENE_CHANGE_MAD_THRESHOLD
                } ?: true

            val keepPreviousBoxes = response.objects.isEmpty() &&
                !isVoiceAnswer &&
                state.detectedObjects.isNotEmpty() &&
                (isSceneStationary || (now - lastObjectsUpdatedAtMs) < MIN_BOX_RETENTION_MS)

            val nextObjects = if (keepPreviousBoxes) state.detectedObjects else response.objects
            if (response.objects.isNotEmpty()) {
                lastObjectsUpdatedAtMs = now
            }

            val nextCaption = when {
                !response.ocrTranslation.isNullOrBlank() -> response.ocrTranslation
                response.caption.isNotBlank() -> response.caption
                effectiveSpeech.isNotBlank() -> effectiveSpeech
                else -> state.caption
            }

            state.copy(
                isApiOnline = true,
                detectedObjects = nextObjects,
                frameWidth = if (keepPreviousBoxes && state.frameWidth > 0) state.frameWidth else frameWidth,
                frameHeight = if (keepPreviousBoxes && state.frameHeight > 0) state.frameHeight else frameHeight,
                caption = nextCaption,
                explanation = response.explanation ?: state.explanation,
                ocrText = response.ocrText ?: (if (isSceneStationary) state.ocrText else null),
                ocrTranslation = response.ocrTranslation ?: (if (isSceneStationary) state.ocrTranslation else null),
                safetyAlert = safety,
                apiKeyError = null,
                debugMetrics = state.debugMetrics.copy(
                    lastStatus = "OK 200",
                    modelUsed = outcome.modelUsed,
                    latencyMs = outcome.latencyMs,
                    firstTokenLatencyMs = outcome.firstTokenLatencyMs,
                    objectCount = nextObjects.size,
                    hardwareSource = cameraBridge.sourceName,
                    isStreaming = true,
                    lastIntent = response.intent ?: if (isVoiceAnswer) "voice_qa" else "auto_scan"
                )
            )
        }

        scheduleCaptionAutoFade()

        val state = _uiState.value
        val normalizedSpeech = normalizeSpeechForDedup(effectiveSpeech)
        val shouldSpeak = state.settings.voiceEnabled &&
            effectiveSpeech.isNotBlank() &&
            (isVoiceAnswer || !safety.isNullOrBlank() || normalizedSpeech != lastSpokenNormalized)

        if (shouldSpeak) {
            lastSpokenNormalized = normalizedSpeech
            lastSpokenRaw = effectiveSpeech
            runCatching {
                ttsManager.speak(
                    text = effectiveSpeech,
                    language = state.settings.language,
                    playAlertToneFirst = !safety.isNullOrBlank()
                )
            }.onFailure { err ->
                EvaLogger.warn("TTS", "non_blocking_tts_error", throwable = err)
            }
        } else if (!safety.isNullOrBlank()) {
            runCatching { ttsManager.playSafetyAlertTone() }
        }
    }

    private fun onAiFailure(throwable: Throwable, isVoiceAnswer: Boolean, elapsedMs: Long) {
        consecutiveErrorCount = (consecutiveErrorCount + 1).coerceAtMost(5)
        val backoffMs = (BASE_ERROR_BACKOFF_MS * (1L shl (consecutiveErrorCount - 1)))
            .coerceAtMost(MAX_ERROR_BACKOFF_MS)
        nextAllowedScanAtMs = SystemClock.elapsedRealtime() + backoffMs

        val language = _uiState.value.settings.language
        val (realScreenError, spoken) = EvaAiErrorClassifier.toFriendlyMessage(throwable, language)
        val statusLabel = EvaAiErrorClassifier.extractHttpStatusLabel(throwable)
        val isRealOffline = EvaAiErrorClassifier.isRealNetworkOffline(throwable)
        val errorKey = statusLabel + ":" + realScreenError

        _uiState.update { state ->
            state.copy(
                isApiOnline = !isRealOffline,
                caption = realScreenError,
                status = if (isRealOffline) EvaScanStatus.OFFLINE else EvaScanStatus.ERROR,
                apiKeyError = if (EvaAiErrorClassifier.isKeyOrAuthError(throwable)) realScreenError else state.apiKeyError,
                debugMetrics = state.debugMetrics.copy(
                    lastStatus = statusLabel,
                    latencyMs = elapsedMs,
                    objectCount = 0
                )
            )
        }
        scheduleCaptionAutoFade(delayMs = CAPTION_FADE_MS)

        if (isVoiceAnswer || lastAnnouncedErrorKey != errorKey) {
            lastAnnouncedErrorKey = errorKey
            if (_uiState.value.settings.voiceEnabled) {
                runCatching { ttsManager.speak(text = spoken, language = language) }
            }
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
                !state.hasApiKey -> EvaScanStatus.NEEDS_KEY
                !state.permissions.cameraGranted -> EvaScanStatus.NEEDS_PERMISSION
                state.isLiveAudioActive -> EvaScanStatus.LIVE_AUDIO
                state.isListening -> EvaScanStatus.LISTENING
                activeAiJob?.isActive == true -> EvaScanStatus.THINKING
                state.isSpeaking -> EvaScanStatus.SPEAKING
                state.isLiveTranslateActive -> EvaScanStatus.LIVE_TRANSLATE
                state.isAutoScanPaused -> EvaScanStatus.PAUSED
                state.isBatterySaverPaused -> EvaScanStatus.BATTERY_SAVER
                !state.isApiOnline -> EvaScanStatus.OFFLINE
                state.debugMetrics.lastStatus.startsWith("ERR") || state.debugMetrics.lastStatus == "BAD JSON" -> EvaScanStatus.ERROR
                else -> EvaScanStatus.SCANNING
            }
            state.copy(status = nextStatus)
        }
    }

    override fun onCleared() {
        super.onCleared()
        autoScanLoopJob?.cancel()
        activeAiJob?.cancel()
        captionFadeJob?.cancel()
        liveFrameFeedJob?.cancel()
        aiRepository.liveVoiceClient.stopSession()
        networkMonitor.stop()
        audioInputBridge.destroy()
        audioOutputBridge.shutdown()
        cameraBridge.stop()
    }

    companion object {
        const val BATTERY_SAVER_IDLE_MS = 60_000L
        const val STATIONARY_SCAN_INTERVAL_MS = 9_000L
        const val MIN_BOX_RETENTION_MS = 4_000L
        const val CAPTION_FADE_MS = 6_000L
        private const val WEATHER_REFRESH_INTERVAL_MS = 15 * 60_000L
        private const val BASE_ERROR_BACKOFF_MS = 3_000L
        private const val MAX_ERROR_BACKOFF_MS = 16_000L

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

        internal fun normalizeSpeechForDedup(text: String): String =
            text.trim().lowercase().replace(Regex("[^\\p{L}\\p{N}\\s]"), "").replace(Regex("\\s+"), " ")
    }
}
