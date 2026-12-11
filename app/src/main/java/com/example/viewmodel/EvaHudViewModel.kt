package com.example.viewmodel

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.ConversationTurn
import com.example.ai.DetectedObject
import com.example.ai.EvaAiErrorClassifier
import com.example.ai.EvaAiRepository
import com.example.ai.EvaAiResponse
import com.example.ai.EvaLanguage
import com.example.ai.EvaScanStatus
import com.example.ai.EvaSettings
import com.example.ai.ScanSpeed
import com.example.data.EvaLocalRepository
import com.example.data.SecureApiKeyStore
import com.example.diagnostics.EvaLogger
import com.example.hardware.AndroidNetworkMonitor
import com.example.hardware.CameraFrameHolder
import com.example.hardware.EvaPermissionSnapshot
import com.example.hardware.EvaTtsManager
import com.example.hardware.PermissionHelper
import com.example.hardware.SpeechWakeWordManager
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
    val partialTranscript: String = "",
    val caption: String = "",
    val safetyAlert: String? = null,
    val detectedObjects: List<DetectedObject> = emptyList(),
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val isOnline: Boolean = true
)

/**
 * Single-screen ViewModel orchestrating Eva Smart Glasses:
 * - Continuous scene-change-gated auto-scan (with 60s inactivity battery saver)
 * - Tap-to-talk voice Q&A with 5-turn conversation memory
 * - Gemini 2.5 TTS natural voice output with instant user-speech interruption
 * - Safety hazard alerts with distinctive alert tone
 * - Single-announcement offline/error handling with exponential backoff
 */
class EvaHudViewModel(application: Application) : AndroidViewModel(application) {

    val frameHolder = CameraFrameHolder()

    private val apiKeyStore = SecureApiKeyStore(application)
    private val localRepository = EvaLocalRepository(application)
    private val aiRepository = EvaAiRepository(apiKeyStore)
    private val networkMonitor = AndroidNetworkMonitor(application)

    private val ttsManager = EvaTtsManager(
        context = application,
        synthesizeGeminiPcm = { sentence -> aiRepository.synthesizeSpeechPcm(sentence) }
    )

    private val speechManager = SpeechWakeWordManager(
        context = application,
        onUserStartedTalking = { onUserInterruptSpeech() },
        onVoiceQueryCaptured = { query -> handleVoiceQuestion(query) },
        onVoiceError = { message -> handleVoiceInputError(message) }
    )

    private val _uiState = MutableStateFlow(
        EvaHudUiState(
            hasApiKey = apiKeyStore.hasSavedKey.value,
            maskedApiKey = apiKeyStore.maskedPreview.value,
            permissions = PermissionHelper.snapshot(application),
            isOnline = networkMonitor.isOnline.value
        )
    )
    val uiState: StateFlow<EvaHudUiState> = _uiState.asStateFlow()

    private val conversationHistory = ArrayDeque<ConversationTurn>(EvaAiRepository.MAX_CONVERSATION_TURNS)

    @Volatile
    private var isForeground: Boolean = true

    @Volatile
    private var activeAiJob: Job? = null

    private var autoScanLoopJob: Job? = null
    private var lastAnalyzedLuma: ByteArray? = null
    private var lastSceneActivityAtMs: Long = SystemClock.elapsedRealtime()
    private var lastSpokenNormalized: String = ""
    private var lastSpokenRaw: String? = null
    private var lastAnnouncedErrorKey: String? = null
    private var consecutiveErrorCount: Int = 0
    private var nextAllowedScanAtMs: Long = 0L

    init {
        networkMonitor.start()
        observeSettings()
        observeHardwareFlows()
        recomputeStatus()
        startAutoScanLoop()
    }

    private fun observeSettings() {
        viewModelScope.launch {
            localRepository.settingsFlow.collectLatest { settings ->
                _uiState.update { it.copy(settings = settings) }
                speechManager.setLanguage(settings.language)
                speechManager.setWakeWordEnabled(
                    enabled = settings.wakeWordEnabled && _uiState.value.permissions.audioGranted && _uiState.value.hasApiKey,
                    language = settings.language
                )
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
                recomputeStatus()
            }
        }
    }

    private fun observeHardwareFlows() {
        viewModelScope.launch {
            ttsManager.isSpeaking.collectLatest { speaking ->
                speechManager.setEvaSpeaking(speaking)
                _uiState.update { it.copy(isSpeaking = speaking) }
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
            networkMonitor.isOnline.collectLatest { online ->
                _uiState.update { it.copy(isOnline = online) }
                if (online) {
                    if (lastAnnouncedErrorKey == ERROR_KEY_OFFLINE) {
                        lastAnnouncedErrorKey = null
                    }
                    consecutiveErrorCount = 0
                    nextAllowedScanAtMs = 0L
                } else {
                    announceOfflineOnce()
                }
                recomputeStatus()
            }
        }
    }

    fun onAppForegroundChanged(foreground: Boolean) {
        isForeground = foreground
        speechManager.setForeground(foreground)
        if (!foreground) {
            activeAiJob?.cancel()
            activeAiJob = null
            ttsManager.stop()
        } else {
            refreshPermissions()
            lastSceneActivityAtMs = SystemClock.elapsedRealtime()
            val settings = _uiState.value.settings
            speechManager.setWakeWordEnabled(
                enabled = settings.wakeWordEnabled && _uiState.value.permissions.audioGranted && _uiState.value.hasApiKey,
                language = settings.language
            )
            recomputeStatus()
        }
    }

    fun refreshPermissions() {
        val snapshot = PermissionHelper.snapshot(getApplication())
        _uiState.update { it.copy(permissions = snapshot) }
        val settings = _uiState.value.settings
        speechManager.setWakeWordEnabled(
            enabled = settings.wakeWordEnabled && snapshot.audioGranted && _uiState.value.hasApiKey,
            language = settings.language
        )
        recomputeStatus()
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

        // Verify key & cache ListModels asynchronously
        viewModelScope.launch {
            val verify = aiRepository.verifyApiKeyAndResolveModels(cleaned)
            _uiState.update { state ->
                if (verify.isSuccess) {
                    state.copy(isVerifyingApiKey = false, apiKeyError = null)
                } else {
                    val err = verify.exceptionOrNull()
                    if (err != null && EvaAiErrorClassifier.isKeyOrAuthError(err)) {
                        state.copy(
                            isVerifyingApiKey = false,
                            apiKeyError = "API key rejected by Gemini. Please check and re-paste."
                        )
                    } else {
                        // Offline or transient network issue — keep saved key and retry later
                        state.copy(isVerifyingApiKey = false, apiKeyError = null)
                    }
                }
            }
            recomputeStatus()
        }
    }

    fun clearApiKey() {
        activeAiJob?.cancel()
        activeAiJob = null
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
                safetyAlert = null,
                isSettingsSheetOpen = false
            )
        }
        recomputeStatus()
    }

    // --- Gesture handlers ---

    /**
     * Single tap on screen: interrupt Eva and start push-to-talk voice question (or cancel if listening).
     */
    fun onScreenTap() {
        val state = _uiState.value
        if (!state.hasApiKey || state.isSettingsSheetOpen) return

        // Wake up from battery saver immediately
        if (state.isBatterySaverPaused) {
            lastSceneActivityAtMs = SystemClock.elapsedRealtime()
            _uiState.update { it.copy(isBatterySaverPaused = false) }
        }

        if (state.isListening) {
            speechManager.cancelListening()
            return
        }

        onUserInterruptSpeech()

        if (!state.permissions.audioGranted) {
            val msg = when (state.settings.language) {
                EvaLanguage.ENGLISH -> "Allow microphone to ask Eva"
                EvaLanguage.HINDI -> "सवाल पूछने के लिए माइक की अनुमति दें"
                EvaLanguage.HINGLISH -> "Sawal poochne ke liye mic allow karein"
            }
            _uiState.update { it.copy(caption = msg) }
            return
        }

        speechManager.startPushToTalk(state.settings.language)
    }

    /**
     * Long-press on screen: pause or resume continuous auto-scan.
     */
    fun onScreenLongPress() {
        val state = _uiState.value
        if (!state.hasApiKey || state.isSettingsSheetOpen) return

        val nowPaused = !state.isAutoScanPaused
        if (nowPaused) {
            activeAiJob?.cancel()
            activeAiJob = null
            ttsManager.stop()
            val caption = when (state.settings.language) {
                EvaLanguage.ENGLISH -> "Auto-scan paused"
                EvaLanguage.HINDI -> "ऑटो-स्कैन रुका हुआ है"
                EvaLanguage.HINGLISH -> "Auto-scan paused"
            }
            _uiState.update {
                it.copy(
                    isAutoScanPaused = true,
                    isBatterySaverPaused = false,
                    caption = caption
                )
            }
        } else {
            lastSceneActivityAtMs = SystemClock.elapsedRealtime()
            lastAnalyzedLuma = null
            nextAllowedScanAtMs = 0L
            val caption = when (state.settings.language) {
                EvaLanguage.ENGLISH -> "Auto-scan resumed"
                EvaLanguage.HINDI -> "ऑटो-स्कैन शुरू"
                EvaLanguage.HINGLISH -> "Auto-scan chalu"
            }
            _uiState.update {
                it.copy(
                    isAutoScanPaused = false,
                    isBatterySaverPaused = false,
                    caption = caption
                )
            }
        }
        recomputeStatus()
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

    private fun onUserInterruptSpeech() {
        ttsManager.stop()
        // Cancel any in-flight auto-scan so voice query gets immediate priority
        activeAiJob?.cancel()
        activeAiJob = null
        recomputeStatus()
    }

    private fun handleVoiceInputError(message: String) {
        _uiState.update { it.copy(caption = message) }
        recomputeStatus()
    }

    private fun handleVoiceQuestion(question: String) {
        val trimmed = question.trim()
        if (trimmed.isEmpty()) return

        val state = _uiState.value
        if (!state.hasApiKey) return

        if (!networkMonitor.refreshNow()) {
            announceOfflineOnce()
            return
        }

        // Cancel stale request and stop any speech
        activeAiJob?.cancel()
        ttsManager.stop()
        lastSceneActivityAtMs = SystemClock.elapsedRealtime()
        _uiState.update {
            it.copy(
                isBatterySaverPaused = false,
                status = EvaScanStatus.THINKING,
                caption = trimmed.take(48)
            )
        }

        val capturedFrame = frameHolder.snapshotLatestFrame()
        val historySnapshot = conversationHistory.toList()
        val language = state.settings.language

        activeAiJob = viewModelScope.launch {
            try {
                val result = aiRepository.askVoiceQuestion(
                    question = trimmed,
                    jpegBytes = capturedFrame?.jpegBytes,
                    language = language,
                    history = historySnapshot
                )
                result.fold(
                    onSuccess = { response ->
                        onAiSuccess(
                            response = response,
                            frameWidth = capturedFrame?.width ?: _uiState.value.frameWidth,
                            frameHeight = capturedFrame?.height ?: _uiState.value.frameHeight,
                            isVoiceAnswer = true,
                            userQuestion = trimmed
                        )
                    },
                    onFailure = { err ->
                        onAiFailure(err, isVoiceAnswer = true)
                    }
                )
            } catch (_: CancellationException) {
                // Superseded by newer gesture or lifecycle pause
            } finally {
                if (activeAiJob === coroutineContext[Job]) {
                    activeAiJob = null
                }
                recomputeStatus()
            }
        }
    }

    private fun startAutoScanLoop() {
        autoScanLoopJob?.cancel()
        autoScanLoopJob = viewModelScope.launch {
            // Brief warm-up delay so CameraX produces its first frame
            delay(1_200L)
            while (isActive) {
                val intervalMs = _uiState.value.settings.scanSpeed.intervalMs
                runCatching {
                    maybeRunAutoScanCycle()
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    EvaLogger.warn("SCAN", "loop_cycle_error", throwable = err)
                }
                delay(intervalMs)
            }
        }
    }

    private suspend fun maybeRunAutoScanCycle() {
        val state = _uiState.value
        if (!isForeground || !state.hasApiKey || !state.permissions.cameraGranted) return
        if (state.isAutoScanPaused || state.isSettingsSheetOpen) return
        if (state.isListening || state.isSpeaking) return
        if (activeAiJob?.isActive == true) return

        val now = SystemClock.elapsedRealtime()
        if (now < nextAllowedScanAtMs) return

        val frame = frameHolder.snapshotLatestFrame() ?: return
        val sceneDiff = CameraFrameHolder.computeSceneDifference(lastAnalyzedLuma, frame.lumaFingerprint)

        // Battery saver: after 60 seconds of no noticeable scene change, auto-pause network scanning
        if (state.isBatterySaverPaused) {
            // Wake automatically if the user moves the camera noticeably
            if (sceneDiff >= CameraFrameHolder.SCENE_CHANGE_MAD_THRESHOLD * 1.4f) {
                lastSceneActivityAtMs = now
                _uiState.update { it.copy(isBatterySaverPaused = false) }
            } else {
                return
            }
        } else if (lastAnalyzedLuma != null && sceneDiff < CameraFrameHolder.SCENE_CHANGE_MAD_THRESHOLD) {
            if ((now - lastSceneActivityAtMs) >= BATTERY_SAVER_IDLE_MS) {
                val msg = when (state.settings.language) {
                    EvaLanguage.ENGLISH -> "Battery saver paused — move or tap"
                    EvaLanguage.HINDI -> "बैटरी सेवर चालू — टैप करें"
                    EvaLanguage.HINGLISH -> "Battery saver paused — tap karein"
                }
                _uiState.update {
                    it.copy(
                        isBatterySaverPaused = true,
                        status = EvaScanStatus.BATTERY_SAVER,
                        caption = msg
                    )
                }
                EvaLogger.info("SCAN", "battery_saver_paused")
            }
            return
        }

        // Scene changed noticeably (or first scan)
        lastSceneActivityAtMs = now

        if (!networkMonitor.refreshNow()) {
            announceOfflineOnce()
            return
        }

        _uiState.update { it.copy(status = EvaScanStatus.THINKING) }
        val language = state.settings.language

        val job = viewModelScope.launch {
            try {
                val result = aiRepository.analyzeAutoScan(
                    jpegBytes = frame.jpegBytes,
                    language = language,
                    lastSpokenSentence = lastSpokenRaw
                )
                result.fold(
                    onSuccess = { response ->
                        lastAnalyzedLuma = frame.lumaFingerprint
                        onAiSuccess(
                            response = response,
                            frameWidth = frame.width,
                            frameHeight = frame.height,
                            isVoiceAnswer = false,
                            userQuestion = null
                        )
                    },
                    onFailure = { err ->
                        onAiFailure(err, isVoiceAnswer = false)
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
        response: EvaAiResponse,
        frameWidth: Int,
        frameHeight: Int,
        isVoiceAnswer: Boolean,
        userQuestion: String?
    ) {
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

        _uiState.update { state ->
            state.copy(
                detectedObjects = response.objects,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                caption = response.caption.ifBlank { state.caption },
                safetyAlert = safety,
                apiKeyError = null
            )
        }

        val state = _uiState.value
        val normalizedSpeech = normalizeSpeechForDedup(effectiveSpeech)
        val shouldSpeak = state.settings.voiceEnabled &&
            effectiveSpeech.isNotBlank() &&
            (isVoiceAnswer || !safety.isNullOrBlank() || normalizedSpeech != lastSpokenNormalized)

        if (shouldSpeak) {
            lastSpokenNormalized = normalizedSpeech
            lastSpokenRaw = effectiveSpeech
            ttsManager.speak(
                text = effectiveSpeech,
                language = state.settings.language,
                playAlertToneFirst = !safety.isNullOrBlank()
            )
        } else if (!safety.isNullOrBlank()) {
            ttsManager.playSafetyAlertTone()
        }
    }

    private fun onAiFailure(throwable: Throwable, isVoiceAnswer: Boolean) {
        consecutiveErrorCount = (consecutiveErrorCount + 1).coerceAtMost(6)
        val backoffMs = (BASE_ERROR_BACKOFF_MS * (1L shl (consecutiveErrorCount - 1)))
            .coerceAtMost(MAX_ERROR_BACKOFF_MS)
        nextAllowedScanAtMs = SystemClock.elapsedRealtime() + backoffMs

        val language = _uiState.value.settings.language
        val (caption, spoken) = EvaAiErrorClassifier.toFriendlyMessage(throwable, language)
        val errorKey = throwable::class.java.simpleName + ":" + EvaAiErrorClassifier.isKeyOrAuthError(throwable)

        _uiState.update { state ->
            state.copy(
                caption = caption,
                status = if (!state.isOnline) EvaScanStatus.OFFLINE else EvaScanStatus.ERROR,
                apiKeyError = if (EvaAiErrorClassifier.isKeyOrAuthError(throwable)) caption else state.apiKeyError
            )
        }

        // Speak error ONCE (never spam in a loop), or always answer if user explicitly asked a question
        if (isVoiceAnswer || lastAnnouncedErrorKey != errorKey) {
            lastAnnouncedErrorKey = errorKey
            if (_uiState.value.settings.voiceEnabled) {
                ttsManager.speak(text = spoken, language = language)
            }
        }
    }

    private fun announceOfflineOnce() {
        val state = _uiState.value
        val language = state.settings.language
        val (caption, spoken) = EvaAiErrorClassifier.toFriendlyMessage(
            java.net.UnknownHostException("offline"),
            language
        )
        _uiState.update {
            it.copy(
                status = EvaScanStatus.OFFLINE,
                caption = caption
            )
        }
        if (lastAnnouncedErrorKey != ERROR_KEY_OFFLINE && state.hasApiKey && state.permissions.cameraGranted) {
            lastAnnouncedErrorKey = ERROR_KEY_OFFLINE
            if (state.settings.voiceEnabled) {
                ttsManager.speak(text = spoken, language = language)
            }
        }
    }

    private fun recomputeStatus() {
        _uiState.update { state ->
            val nextStatus = when {
                !state.hasApiKey -> EvaScanStatus.NEEDS_KEY
                !state.permissions.cameraGranted -> EvaScanStatus.NEEDS_PERMISSION
                state.isListening -> EvaScanStatus.LISTENING
                activeAiJob?.isActive == true -> EvaScanStatus.THINKING
                state.isSpeaking -> EvaScanStatus.SPEAKING
                !state.isOnline -> EvaScanStatus.OFFLINE
                state.isAutoScanPaused -> EvaScanStatus.PAUSED
                state.isBatterySaverPaused -> EvaScanStatus.BATTERY_SAVER
                else -> EvaScanStatus.SCANNING
            }
            state.copy(status = nextStatus)
        }
    }

    override fun onCleared() {
        super.onCleared()
        autoScanLoopJob?.cancel()
        activeAiJob?.cancel()
        networkMonitor.stop()
        speechManager.destroy()
        ttsManager.shutdown()
        frameHolder.clear()
    }

    companion object {
        const val BATTERY_SAVER_IDLE_MS = 60_000L
        private const val BASE_ERROR_BACKOFF_MS = 5_000L
        private const val MAX_ERROR_BACKOFF_MS = 30_000L
        private const val ERROR_KEY_OFFLINE = "offline"

        internal fun normalizeSpeechForDedup(text: String): String =
            text.trim().lowercase().replace(Regex("[^\\p{L}\\p{N}\\s]"), "").replace(Regex("\\s+"), " ")
    }
}
