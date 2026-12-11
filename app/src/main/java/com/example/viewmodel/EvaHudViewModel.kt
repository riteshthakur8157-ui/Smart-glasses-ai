package com.example.viewmodel

import android.app.Application
import android.os.SystemClock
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

import android.content.Context
import android.media.AudioManager
import android.view.KeyEvent
import com.example.hardware.glasses.GlassesAudioInputBridge
import com.example.hardware.glasses.GlassesAudioOutputBridge
import com.example.hardware.glasses.GlassesCameraBridge
import com.example.hardware.glasses.PhoneAudioInputBridge
import com.example.hardware.glasses.PhoneAudioOutputBridge
import com.example.hardware.glasses.PhoneCameraBridge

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
    val explanation: String? = null,
    val ocrText: String? = null,
    val ocrTranslation: String? = null,
    val safetyAlert: String? = null,
    val detectedObjects: List<DetectedObject> = emptyList(),
    val highlightedObjectId: String? = null,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val debugMetrics: EvaDebugMetrics = EvaDebugMetrics(),
    val testAiReport: String? = null
)

/**
 * Single-screen ViewModel for Eva Smart Glasses:
 * - Never gates AI requests on ConnectivityManager; always calls Gemini REST directly
 * - Starts auto-scan immediately once camera frame & API key exist, independent of mic/wake-word
 * - Shows exact real HTTP error codes/messages + top debug telemetry line
 * - Keeps boxes visible for >=2s until replaced by newer detections
 * - Includes "Test AI" (status dot long-press) bypassing scene-change diff and showing full result/error
 */
class EvaHudViewModel(application: Application) : AndroidViewModel(application) {

    val cameraBridge: GlassesCameraBridge = PhoneCameraBridge()
    val frameHolder: CameraFrameHolder get() = cameraBridge.frameHolder

    private val apiKeyStore = SecureApiKeyStore(application)
    private val localRepository = EvaLocalRepository(application)
    private val aiRepository = EvaAiRepository(apiKeyStore)
    private val networkMonitor = AndroidNetworkMonitor(application)

    private val ttsManager = EvaTtsManager(
        context = application,
        synthesizeGeminiPcm = { sentence -> aiRepository.synthesizeSpeechPcm(sentence) }
    )
    val audioOutputBridge: GlassesAudioOutputBridge = PhoneAudioOutputBridge(ttsManager)

    private val speechManager = SpeechWakeWordManager(
        context = application,
        onUserStartedTalking = { onUserInterruptSpeech() },
        onVoiceQueryCaptured = { query -> handleVoiceQuestion(query) },
        onVoiceError = { message -> handleVoiceInputError(message) }
    )
    val audioInputBridge: GlassesAudioInputBridge = PhoneAudioInputBridge(speechManager)

    private val _uiState = MutableStateFlow(
        EvaHudUiState(
            hasApiKey = apiKeyStore.hasSavedKey.value,
            maskedApiKey = apiKeyStore.maskedPreview.value,
            permissions = PermissionHelper.snapshot(application)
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
    private var lastObjectsUpdatedAtMs: Long = 0L
    private var lastSpokenNormalized: String = ""
    private var lastSpokenRaw: String? = null
    private var lastAnnouncedErrorKey: String? = null
    private var consecutiveErrorCount: Int = 0
    private var nextAllowedScanAtMs: Long = 0L
    private var lastStationaryScanAtMs: Long = 0L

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
                if (online) {
                    // Connectivity hint turned back on -> allow immediate retry without waiting backoff
                    consecutiveErrorCount = 0
                    nextAllowedScanAtMs = 0L
                }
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

        // Test the key once with a tiny generateContent request
        viewModelScope.launch {
            val verify = aiRepository.testApiKeyWithTinyRequest(cleaned)
            _uiState.update { state ->
                if (verify.isSuccess) {
                    val workingModel = verify.getOrDefault(EvaModels.PRIMARY_VISION_MODEL)
                    state.copy(
                        isVerifyingApiKey = false,
                        apiKeyError = null,
                        debugMetrics = state.debugMetrics.copy(
                            lastStatus = "KEY OK",
                            modelUsed = workingModel
                        )
                    )
                } else {
                    val err = verify.exceptionOrNull()!!
                    val (realMsg, _) = EvaAiErrorClassifier.toFriendlyMessage(err, state.settings.language)
                    state.copy(
                        isVerifyingApiKey = false,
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
                testAiReport = null,
                isSettingsSheetOpen = false,
                debugMetrics = EvaDebugMetrics()
            )
        }
        recomputeStatus()
    }

    fun onScreenTap() {
        val state = _uiState.value
        if (!state.hasApiKey || state.isSettingsSheetOpen) return

        if (state.testAiReport != null) {
            _uiState.update { it.copy(testAiReport = null) }
            return
        }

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
            return
        }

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

    /**
     * Triggered by long-pressing the top status dot ("Test AI"):
     * sends current frame once immediately, ignores scene-change diff, and displays full result or error.
     */
    fun runTestAiOnce() {
        val state = _uiState.value
        if (!state.hasApiKey) return

        val frame = frameHolder.snapshotLatestFrame()
        if (frame == null) {
            _uiState.update {
                it.copy(
                    testAiReport = "No camera frame available yet. Wait 1 second after camera opens."
                )
            }
            return
        }

        activeAiJob?.cancel()
        lastSceneActivityAtMs = SystemClock.elapsedRealtime()
        nextAllowedScanAtMs = 0L
        _uiState.update {
            it.copy(
                isBatterySaverPaused = false,
                status = EvaScanStatus.THINKING,
                testAiReport = "Running Test AI (${frame.width}x${frame.height}, ${frame.jpegBytes.size / 1024} KB JPEG)..."
            )
        }

        val language = state.settings.language
        activeAiJob = viewModelScope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            try {
                val result = aiRepository.analyzeAutoScan(
                    jpegBytes = frame.jpegBytes,
                    language = language,
                    lastSpokenSentence = null,
                    isManualTest = true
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
                        val objList = if (outcome.response.objects.isEmpty()) {
                            "none"
                        } else {
                            outcome.response.objects.joinToString(", ") { obj ->
                                if (!obj.description.isNullOrBlank()) "${obj.label} (${obj.description})" else obj.label
                            }
                        }
                        val fullReport = buildString {
                            append("STATUS: OK 200 (Streaming)\n")
                            append("HARDWARE: ").append(cameraBridge.sourceName).append("\n")
                            append("MODEL: ").append(outcome.modelUsed).append("\n")
                            append("LATENCY: ").append(outcome.latencyMs).append(" ms (first token: ")
                                .append(outcome.firstTokenLatencyMs).append(" ms)\n")
                            append("FRAME: ").append(frame.width).append("x").append(frame.height)
                                .append(" (").append(frame.jpegBytes.size / 1024).append(" KB)\n")
                            append("OBJECTS (").append(outcome.response.objects.size).append("): ").append(objList).append("\n")
                            outcome.response.ocrText?.let { ocr ->
                                append("OCR TEXT: \"").append(ocr).append("\"\n")
                            }
                            outcome.response.ocrTranslation?.let { trans ->
                                append("TRANSLATION: \"").append(trans).append("\"\n")
                            }
                            outcome.response.explanation?.let { exp ->
                                append("EXPLANATION: ").append(exp).append("\n")
                            }
                            append("CAPTION: ").append(outcome.response.caption).append("\n")
                            append("SPEECH: ").append(outcome.response.speech)
                        }
                        _uiState.update { it.copy(testAiReport = fullReport) }
                    },
                    onFailure = { err ->
                        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
                        onAiFailure(err, isVoiceAnswer = false, elapsedMs = elapsed)
                        val (realMsg, _) = EvaAiErrorClassifier.toFriendlyMessage(err, language)
                        val fullError = buildString {
                            append("STATUS: ").append(EvaAiErrorClassifier.extractHttpStatusLabel(err)).append("\n")
                            append("LATENCY: ").append(elapsed).append(" ms\n")
                            append("ERROR: ").append(realMsg).append("\n")
                            append("DETAIL: ").append(err::class.java.simpleName)
                            err.message?.takeIf { it.isNotBlank() }?.let { msg ->
                                append(" — ").append(msg.take(260))
                            }
                        }
                        _uiState.update { it.copy(testAiReport = fullError) }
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
    }

    fun dismissTestAiReport() {
        _uiState.update { it.copy(testAiReport = null) }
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
        recomputeStatus()
    }

    /**
     * Never let mic/speech recognizer failures block or corrupt detection HUD state.
     */
    private fun handleVoiceInputError(message: String) {
        EvaLogger.warn("SPEECH", "ignored_voice_error_keep_scanning", "msg" to message)
        recomputeStatus()
    }

    private fun handleLocalVoiceCommand(command: String): Boolean {
        val clean = command.trim().lowercase()
        val state = _uiState.value
        val lang = state.settings.language

        // 1. REPEAT: "repeat", "fir se bolo", "fir se batao", "dohrao", "say again", "kya bola", "repeat that"
        if (clean.matches(Regex("(?iu)^(?:repeat|fir se bolo|fir se batao|dohrao|say again|kya bola|repeat that|again)$"))) {
            val lastSpeech = lastSpokenRaw
            if (!lastSpeech.isNullOrBlank()) {
                val repText = if (lang == EvaLanguage.ENGLISH) "Repeating" else "दोहरा रही हूँ"
                _uiState.update { it.copy(caption = "$repText: ${lastSpeech.take(36)}") }
                audioOutputBridge.speak(lastSpeech, lang)
            } else {
                val nothingMsg = if (lang == EvaLanguage.ENGLISH) "Nothing to repeat yet" else "Abhi tak kuch nahi bola"
                _uiState.update { it.copy(caption = nothingMsg) }
                audioOutputBridge.speak(nothingMsg, lang)
            }
            return true
        }

        // 2. STOP / SILENCE: "stop", "chup", "ruk jao", "shant", "quiet", "cancel", "chup raho", "shut up"
        if (clean.matches(Regex("(?iu)^(?:stop|chup|ruk jao|shant|quiet|cancel|chup raho|shut up)$"))) {
            activeAiJob?.cancel()
            activeAiJob = null
            audioOutputBridge.stop()
            audioInputBridge.cancelListening()
            val stopMsg = if (lang == EvaLanguage.ENGLISH) "Stopped" else "शांत"
            _uiState.update { it.copy(caption = stopMsg, status = EvaScanStatus.SCANNING) }
            return true
        }

        // 3. PAUSE AUTO-SCAN: "pause", "pause scan", "auto scan pause", "roko", "rok do"
        if (clean.matches(Regex("(?iu)^(?:pause|pause scan|auto scan pause|roko|rok do)$"))) {
            activeAiJob?.cancel()
            activeAiJob = null
            audioOutputBridge.stop()
            val pauseMsg = when (lang) {
                EvaLanguage.ENGLISH -> "Auto-scan paused"
                EvaLanguage.HINDI -> "ऑटो-स्कैन रुका हुआ है"
                EvaLanguage.HINGLISH -> "Auto-scan paused"
            }
            _uiState.update {
                it.copy(
                    isAutoScanPaused = true,
                    isBatterySaverPaused = false,
                    caption = pauseMsg,
                    status = EvaScanStatus.PAUSED
                )
            }
            audioOutputBridge.speak(pauseMsg, lang)
            return true
        }

        // 4. RESUME AUTO-SCAN: "resume", "start scan", "resume scan", "chalu karo", "shuru karo", "continue", "chalu"
        if (clean.matches(Regex("(?iu)^(?:resume|start scan|resume scan|chalu karo|shuru karo|continue|chalu)$"))) {
            lastSceneActivityAtMs = SystemClock.elapsedRealtime()
            lastAnalyzedLuma = null
            nextAllowedScanAtMs = 0L
            val resumeMsg = when (lang) {
                EvaLanguage.ENGLISH -> "Auto-scan resumed"
                EvaLanguage.HINDI -> "ऑटो-स्कैन शुरू"
                EvaLanguage.HINGLISH -> "Auto-scan chalu"
            }
            _uiState.update {
                it.copy(
                    isAutoScanPaused = false,
                    isBatterySaverPaused = false,
                    caption = resumeMsg,
                    status = EvaScanStatus.SCANNING
                )
            }
            audioOutputBridge.speak(resumeMsg, lang)
            return true
        }

        // 5. MEDIA PLAY / PAUSE
        if (clean.matches(Regex("(?iu)^(?:media play|media pause|play music|pause music|gana bajao|gana roko|music play|music pause|play|pause)$"))) {
            val am = getApplication<Application>().getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
            am?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
            val mediaMsg = if (lang == EvaLanguage.ENGLISH) "Media playback toggled" else "Media toggle kiya"
            _uiState.update { it.copy(caption = mediaMsg) }
            audioOutputBridge.speak(mediaMsg, lang)
            return true
        }

        return false
    }

    private fun handleVoiceQuestion(question: String) {
        val trimmed = question.trim()
        if (trimmed.isEmpty()) return

        val state = _uiState.value
        if (!state.hasApiKey) return

        // Check local smart-glasses voice commands first
        if (handleLocalVoiceCommand(trimmed)) {
            return
        }

        activeAiJob?.cancel()
        audioOutputBridge.stop()
        lastSceneActivityAtMs = SystemClock.elapsedRealtime()
        _uiState.update {
            it.copy(
                isBatterySaverPaused = false,
                status = EvaScanStatus.THINKING,
                caption = trimmed.take(48)
            )
        }

        val historySnapshot = conversationHistory.toList()
        val language = state.settings.language

        activeAiJob = viewModelScope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            try {
                // Ensure fresh camera frame is used for Point-and-Explain
                val capturedFrame = cameraBridge.awaitFreshFrame(maxAgeMs = 500L, timeoutMs = 350L)
                val result = aiRepository.askVoiceQuestion(
                    question = trimmed,
                    jpegBytes = capturedFrame?.jpegBytes,
                    language = language,
                    history = historySnapshot,
                    onChunk = { chunk ->
                        _uiState.update { st ->
                            if (st.status == EvaScanStatus.THINKING) {
                                st.copy(caption = chunk.accumulatedText.take(48))
                            } else st
                        }
                    }
                )
                result.fold(
                    onSuccess = { outcome ->
                        onAiSuccess(
                            outcome = outcome,
                            frameWidth = capturedFrame?.width ?: _uiState.value.frameWidth,
                            frameHeight = capturedFrame?.height ?: _uiState.value.frameHeight,
                            isVoiceAnswer = true,
                            userQuestion = trimmed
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

    private fun startAutoScanLoop() {
        autoScanLoopJob?.cancel()
        autoScanLoopJob = viewModelScope.launch {
            // Poll quickly on launch until the first camera frame arrives so first detection happens <5s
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
                // If no frame existed yet, retry quickly; otherwise wait configured scan interval
                val delayMs = if (frameHolder.snapshotLatestFrame() == null) 350L else intervalMs
                delay(delayMs)
            }
        }
    }

    private suspend fun maybeRunAutoScanCycle() {
        val state = _uiState.value
        if (!isForeground || !state.hasApiKey || !state.permissions.cameraGranted) return
        if (state.isAutoScanPaused || state.isSettingsSheetOpen) return
        // IMPORTANT: Listening state ("Sun rahi hoon") NEVER blocks auto-scan!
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
                return
            }
            // Scheduled maintenance scan for stationary scene: refresh every STATIONARY_SCAN_INTERVAL_MS
            val timeSinceLastScan = now - lastStationaryScanAtMs
            if (timeSinceLastScan < STATIONARY_SCAN_INTERVAL_MS) {
                // Keep stationary objects rendered; don't make duplicate API calls
                return
            }
        }

        if (!isStationary) {
            lastSceneActivityAtMs = now
        }
        lastStationaryScanAtMs = now

        _uiState.update {
            it.copy(
                status = EvaScanStatus.THINKING,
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
                    onChunk = { chunk ->
                        _uiState.update { st ->
                            if (st.status == EvaScanStatus.THINKING) {
                                st.copy(caption = chunk.accumulatedText.take(48))
                            } else st
                        }
                    }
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

            // Keep boxes visible if stationary or within retention window
            val keepPreviousBoxes = response.objects.isEmpty() &&
                !isVoiceAnswer &&
                state.detectedObjects.isNotEmpty() &&
                (isSceneStationary || (now - lastObjectsUpdatedAtMs) < MIN_BOX_RETENTION_MS)

            val nextObjects = if (keepPreviousBoxes) state.detectedObjects else response.objects
            if (response.objects.isNotEmpty()) {
                lastObjectsUpdatedAtMs = now
            }

            state.copy(
                detectedObjects = nextObjects,
                frameWidth = if (keepPreviousBoxes && state.frameWidth > 0) state.frameWidth else frameWidth,
                frameHeight = if (keepPreviousBoxes && state.frameHeight > 0) state.frameHeight else frameHeight,
                caption = response.caption.ifBlank { state.caption },
                explanation = response.explanation ?: state.explanation,
                ocrText = response.ocrText ?: (if (isSceneStationary) state.ocrText else null),
                ocrTranslation = response.ocrTranslation ?: (if (isSceneStationary) state.ocrTranslation else null),
                safetyAlert = safety,
                apiKeyError = null,
                debugMetrics = EvaDebugMetrics(
                    lastStatus = "OK 200",
                    modelUsed = outcome.modelUsed,
                    latencyMs = outcome.latencyMs,
                    firstTokenLatencyMs = outcome.firstTokenLatencyMs,
                    objectCount = nextObjects.size,
                    hardwareSource = cameraBridge.sourceName,
                    isStreaming = true
                )
            )
        }

        // Fire-and-forget voice output; TTS failures never block detection or corrupt UI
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

        if (isVoiceAnswer || lastAnnouncedErrorKey != errorKey) {
            lastAnnouncedErrorKey = errorKey
            if (_uiState.value.settings.voiceEnabled) {
                runCatching { ttsManager.speak(text = spoken, language = language) }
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
                state.isAutoScanPaused -> EvaScanStatus.PAUSED
                state.isBatterySaverPaused -> EvaScanStatus.BATTERY_SAVER
                state.debugMetrics.lastStatus == "OFFLINE" -> EvaScanStatus.OFFLINE
                state.debugMetrics.lastStatus.startsWith("ERR") || state.debugMetrics.lastStatus == "BAD JSON" -> EvaScanStatus.ERROR
                state.isSpeaking -> EvaScanStatus.SPEAKING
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
        audioInputBridge.destroy()
        audioOutputBridge.shutdown()
        cameraBridge.stop()
    }

    companion object {
        const val BATTERY_SAVER_IDLE_MS = 60_000L
        const val STATIONARY_SCAN_INTERVAL_MS = 9_000L
        const val MIN_BOX_RETENTION_MS = 4_000L
        private const val BASE_ERROR_BACKOFF_MS = 3_000L
        private const val MAX_ERROR_BACKOFF_MS = 16_000L

        internal fun normalizeSpeechForDedup(text: String): String =
            text.trim().lowercase().replace(Regex("[^\\p{L}\\p{N}\\s]"), "").replace(Regex("\\s+"), " ")
    }
}
