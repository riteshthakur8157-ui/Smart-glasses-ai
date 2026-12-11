package com.example.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.AiCallState
import com.example.ai.DeviceActionType
import com.example.ai.EvaAiClient
import com.example.ai.EvaAiErrorClassifier
import com.example.ai.EvaAiRepository
import com.example.ai.EvaHudResponse
import com.example.ai.EvaInvalidResponseException
import com.example.ai.EvaOfflineException
import com.example.ai.HudMode
import com.example.data.AudioRecordingEntity
import com.example.data.EvaDatabase
import com.example.data.EvaLocalRepository
import com.example.data.HudPreferences
import com.example.data.HudTaskEntity
import com.example.data.TelepromptScriptEntity
import com.example.data.VoiceNoteEntity
import com.example.data.WeatherDataSource
import com.example.data.WeatherOutcome
import com.example.data.WeatherRepository
import com.example.data.WeatherSnapshot
import com.example.diagnostics.EvaLogger
import com.example.hardware.AndroidNetworkMonitor
import com.example.hardware.CameraFrameHolder
import com.example.hardware.HudPermissionSnapshot
import com.example.hardware.NetworkStatusProvider
import com.example.ui.components.CameraSensorState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

sealed interface HudEffect {
    data class Speak(val text: String) : HudEffect
    data class OpenNavigation(val destination: String) : HudEffect
    data class StartRecording(val label: String) : HudEffect
    data object StopRecording : HudEffect
    data object WakePulseHaptic : HudEffect
}

data class TranslateEntry(
    val sourceText: String,
    val translatedText: String,
    val targetLanguage: String,
    val fromCamera: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

data class EvaHudUiState(
    val activeMode: HudMode = HudMode.VISION,
    val aiState: AiCallState = AiCallState.Idle,
    val lastResponse: EvaHudResponse? = null,
    val autoVisionScan: Boolean = false,
    val wakePulseActive: Boolean = false,
    val statusBanner: String? = null,
    val isOnline: Boolean = true,
    val cameraSensorState: CameraSensorState = CameraSensorState.PERMISSION_REQUIRED,
    val permissions: HudPermissionSnapshot = HudPermissionSnapshot(),
    // Conversate state
    val transcriptLines: List<String> = emptyList(),
    val conversationCues: List<String> = emptyList(),
    val showNotesDrawer: Boolean = false,
    // Translate state
    val translateHistory: List<TranslateEntry> = emptyList(),
    // Teleprompt state
    val selectedScriptId: Long? = null,
    val isTelepromptPlaying: Boolean = false,
    val isGeneratingScript: Boolean = false,
    // Quick Hub state
    val weatherState: WeatherSnapshot? = null,
    val isWeatherLoading: Boolean = false,
    val weatherError: String? = null,
    val weatherNeedsLocationPermission: Boolean = false,
    val lastNavigationDestination: String? = null
)

class EvaHudViewModel internal constructor(
    application: Application,
    private val aiClient: EvaAiClient,
    private val localRepository: EvaLocalRepository,
    private val weatherDataSource: WeatherDataSource,
    private val networkStatusProvider: NetworkStatusProvider
) : AndroidViewModel(application) {

    @Suppress("unused")
    constructor(application: Application) : this(
        application = application,
        aiClient = EvaAiRepository(),
        localRepository = EvaLocalRepository(
            context = application.applicationContext,
            dao = EvaDatabase.getInstance(application.applicationContext).evaDao()
        ),
        weatherDataSource = WeatherRepository(application.applicationContext),
        networkStatusProvider = AndroidNetworkMonitor(application.applicationContext).apply { start() }
    )

    val cameraFrameHolder = CameraFrameHolder()

    private val _uiState = MutableStateFlow(
        EvaHudUiState(isOnline = networkStatusProvider.isOnline.value)
    )
    val uiState: StateFlow<EvaHudUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<HudEffect>(extraBufferCapacity = 16)
    val effects: SharedFlow<HudEffect> = _effects.asSharedFlow()

    val preferences: StateFlow<HudPreferences> = localRepository.preferences.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HudPreferences()
    )

    val voiceNotes: StateFlow<List<VoiceNoteEntity>> = localRepository.voiceNotes.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val tasks: StateFlow<List<HudTaskEntity>> = localRepository.tasks.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val scripts: StateFlow<List<TelepromptScriptEntity>> = localRepository.scripts.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val recordings: StateFlow<List<AudioRecordingEntity>> = localRepository.recordings.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    private var autoScanJob: Job? = null
    private var activeAiJob: Job? = null
    private var lastSubmittedCommand: String? = null
    private var lastForceCapture: Boolean = false

    // Request deduplication & monotonic sequence guard
    private val requestIdGen = AtomicLong(0L)
    private var activeRequestId: Long = 0L
    private var inFlightSignature: String? = null
    private var lastCompletedSignature: String? = null
    private var lastCompletedAtMs: Long = 0L

    // Device action idempotency & cooldown guard
    private val actionMutex = Mutex()
    private val executedResponseIds = mutableSetOf<Long>()
    private var lastActionKey: String? = null
    private var lastActionAtMs: Long = 0L

    init {
        viewModelScope.launch {
            localRepository.ensureStarterScripts()
        }
        viewModelScope.launch {
            scripts.collect { list ->
                if (_uiState.value.selectedScriptId == null && list.isNotEmpty()) {
                    _uiState.update { it.copy(selectedScriptId = list.first().id) }
                }
            }
        }
        viewModelScope.launch {
            networkStatusProvider.isOnline.collect { online ->
                _uiState.update { it.copy(isOnline = online) }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        (networkStatusProvider as? AndroidNetworkMonitor)?.stop()
    }

    fun updatePermissions(snapshot: HudPermissionSnapshot) {
        val prev = _uiState.value.permissions
        _uiState.update { it.copy(permissions = snapshot) }
        if (prev.hasCamera && !snapshot.hasCamera) {
            EvaLogger.warn("PERM", "camera_permission_revoked")
            stopAutoVisionScan()
            _uiState.update { it.copy(statusBanner = "CAMERA ACCESS REVOKED") }
        }
        if (prev.hasMicrophone && !snapshot.hasMicrophone) {
            EvaLogger.warn("PERM", "mic_permission_revoked")
            _uiState.update { it.copy(statusBanner = "MICROPHONE ACCESS REVOKED") }
        }
        if (!prev.hasLocation && snapshot.hasLocation && _uiState.value.activeMode == HudMode.HUB) {
            refreshWeather()
        }
    }

    fun updateCameraSensorState(state: CameraSensorState) {
        _uiState.update { it.copy(cameraSensorState = state) }
    }

    fun refreshConnectivity() {
        val online = networkStatusProvider.refreshNow()
        _uiState.update { it.copy(isOnline = online) }
    }

    fun selectMode(mode: HudMode) {
        _uiState.update {
            it.copy(
                activeMode = mode,
                showNotesDrawer = false,
                statusBanner = null
            )
        }
        if (mode == HudMode.HUB && _uiState.value.weatherState == null && !_uiState.value.isWeatherLoading) {
            refreshWeather()
        }
    }

    fun onWakeWordDetected() {
        _effects.tryEmit(HudEffect.WakePulseHaptic)
        viewModelScope.launch {
            _uiState.update { it.copy(wakePulseActive = true, statusBanner = "EVA LISTENING…") }
            delay(2_200L)
            _uiState.update { it.copy(wakePulseActive = false) }
        }
    }

    fun onContinuousSpeechCaptured(line: String) {
        val cleaned = line.trim()
        if (cleaned.isEmpty()) return

        when (_uiState.value.activeMode) {
            HudMode.CONVERSATE -> {
                _uiState.update { state ->
                    if (state.transcriptLines.lastOrNull() == cleaned) state
                    else state.copy(transcriptLines = (state.transcriptLines + cleaned).takeLast(14))
                }
            }
            HudMode.TRANSLATE -> {
                translateUtterance(cleaned)
            }
            else -> {
                _uiState.update { state ->
                    if (state.transcriptLines.lastOrNull() == cleaned) state
                    else state.copy(transcriptLines = (state.transcriptLines + cleaned).takeLast(14))
                }
            }
        }
    }

    /**
     * Primary entry point for "Hey Eva <command>", tap-to-speak, or typed HUD commands.
     * Prevents duplicate in-flight requests and rapid duplicate voice re-triggers.
     */
    fun submitEvaCommand(
        rawCommand: String,
        forceCaptureCamera: Boolean = false,
        allowDuplicate: Boolean = false
    ) {
        val command = rawCommand.trim()
        if (command.isEmpty()) return

        val currentMode = _uiState.value.activeMode
        val signature = command.lowercase()
        val now = System.currentTimeMillis()

        if (!allowDuplicate) {
            if (inFlightSignature == signature && activeAiJob?.isActive == true) {
                EvaLogger.info("AI", "suppressed_duplicate_inflight", "mode" to currentMode.apiName)
                return
            }
            if (lastCompletedSignature == signature && (now - lastCompletedAtMs) < 2_500L) {
                EvaLogger.info("AI", "suppressed_duplicate_cooldown", "mode" to currentMode.apiName)
                return
            }
        }

        lastSubmittedCommand = command
        lastForceCapture = forceCaptureCamera

        if (!networkStatusProvider.refreshNow()) {
            EvaLogger.info("AI", "blocked_offline", "mode" to currentMode.apiName)
            _uiState.update {
                it.copy(
                    isOnline = false,
                    aiState = AiCallState.Error(
                        message = "Offline: No internet connection. Notes, Tasks, Teleprompter, and Audio Recorder still work locally.",
                        isOffline = true
                    )
                )
            }
            return
        }

        val lower = command.lowercase()
        val wantsCamera = forceCaptureCamera ||
            currentMode == HudMode.VISION ||
            listOf("what is", "identify", "scan", "look", "see", "kya hai", "dekho", "read", "translate this", "front").any {
                it in lower
            }

        val requestId = requestIdGen.incrementAndGet()
        activeRequestId = requestId
        inFlightSignature = signature

        activeAiJob?.cancel()
        activeAiJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    aiState = AiCallState.Loading(if (wantsCamera) "SCANNING OPTICS…" else "PROCESSING…"),
                    statusBanner = null
                )
            }
            try {
                val frame = if (wantsCamera) cameraFrameHolder.captureDownscaledFrame() else null
                val contextInfo = buildModeContext(currentMode)
                val response = aiClient.queryEvaHud(
                    userPrompt = command,
                    activeMode = currentMode,
                    cameraFrame = frame,
                    extraContext = contextInfo
                )
                if (requestId != activeRequestId) return@launch

                lastCompletedSignature = signature
                lastCompletedAtMs = System.currentTimeMillis()
                applyEvaResponse(response, rawUserCommand = command)
            } catch (e: TimeoutCancellationException) {
                if (requestId != activeRequestId) return@launch
                EvaLogger.error("AI", "request_timeout", "mode" to currentMode.apiName, throwable = e)
                _uiState.update {
                    it.copy(aiState = AiCallState.Error("Gemini timed out. Tap Retry to query Eva again."))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: EvaOfflineException) {
                if (requestId != activeRequestId) return@launch
                _uiState.update {
                    it.copy(aiState = AiCallState.Error(e.message ?: "Offline.", isOffline = true))
                }
            } catch (e: EvaInvalidResponseException) {
                if (requestId != activeRequestId) return@launch
                EvaLogger.error("AI", "invalid_json_response", "mode" to currentMode.apiName, throwable = e)
                _uiState.update {
                    it.copy(aiState = AiCallState.Error(e.message ?: "Eva received an unreadable response."))
                }
            } catch (e: Exception) {
                if (requestId != activeRequestId) return@launch
                EvaLogger.error("AI", "query_failed", "mode" to currentMode.apiName, throwable = e)
                _uiState.update {
                    it.copy(aiState = AiCallState.Error(EvaAiErrorClassifier.formatUserErrorMessage(e)))
                }
            } finally {
                if (requestId == activeRequestId) {
                    inFlightSignature = null
                }
            }
        }
    }

    fun retryLastCommand() {
        val cmd = lastSubmittedCommand
        if (!cmd.isNullOrBlank()) {
            submitEvaCommand(cmd, forceCaptureCamera = lastForceCapture, allowDuplicate = true)
        } else {
            scanCurrentScene()
        }
    }

    fun scanCurrentScene() {
        submitEvaCommand(
            rawCommand = "Identify the primary object or scene in front of me with bounding box coordinates and concise AR HUD info.",
            forceCaptureCamera = true,
            allowDuplicate = true
        )
    }

    fun toggleAutoVisionScan() {
        if (_uiState.value.autoVisionScan) {
            stopAutoVisionScan()
            return
        }
        if (!_uiState.value.permissions.hasCamera) {
            _uiState.update { it.copy(statusBanner = "GRANT CAMERA FOR AUTO SCAN") }
            return
        }
        _uiState.update { it.copy(autoVisionScan = true) }
        autoScanJob?.cancel()
        autoScanJob = viewModelScope.launch {
            while (isActive && _uiState.value.autoVisionScan) {
                if (
                    _uiState.value.activeMode == HudMode.VISION &&
                    _uiState.value.permissions.hasCamera &&
                    _uiState.value.aiState !is AiCallState.Loading &&
                    networkStatusProvider.refreshNow()
                ) {
                    scanCurrentScene()
                }
                delay(9_000L)
            }
        }
    }

    fun stopAutoVisionScan() {
        autoScanJob?.cancel()
        autoScanJob = null
        _uiState.update { it.copy(autoVisionScan = false) }
    }

    fun clearHudProjection() {
        _uiState.update {
            it.copy(
                aiState = AiCallState.Idle,
                lastResponse = null,
                statusBanner = "HUD CLEARED"
            )
        }
    }

    // --- Conversate Mode ---

    fun generateConversationCues() {
        if (!networkStatusProvider.refreshNow()) {
            _uiState.update {
                it.copy(
                    isOnline = false,
                    aiState = AiCallState.Error("Offline: AI Cues require internet. Live note saving still works locally.", isOffline = true)
                )
            }
            return
        }
        val recent = _uiState.value.transcriptLines.takeLast(6).joinToString(" | ")
        val prompt = if (recent.isNotBlank()) {
            "Based on this live conversation transcript, give me 3 ultra-concise AR talking cues or smart reply points: \"$recent\""
        } else {
            "Give me 3 concise conversation starter cues for a smart glasses demo."
        }
        val requestId = requestIdGen.incrementAndGet()
        activeRequestId = requestId

        activeAiJob?.cancel()
        activeAiJob = viewModelScope.launch {
            _uiState.update { it.copy(aiState = AiCallState.Loading("GENERATING AI CUES…")) }
            try {
                val response = aiClient.queryEvaHud(
                    userPrompt = prompt,
                    activeMode = HudMode.CONVERSATE,
                    cameraFrame = null,
                    extraContext = "Return concise talking cues in hud_lines."
                )
                if (requestId != activeRequestId) return@launch
                _uiState.update {
                    it.copy(
                        aiState = AiCallState.Success(response),
                        lastResponse = response,
                        conversationCues = response.hudLines.ifEmpty { listOf(response.spokenReply) }
                    )
                }
            } catch (e: TimeoutCancellationException) {
                if (requestId != activeRequestId) return@launch
                EvaLogger.error("AI", "cues_timeout", throwable = e)
                _uiState.update { it.copy(aiState = AiCallState.Error("Cue generation timed out. Please retry.")) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (requestId != activeRequestId) return@launch
                EvaLogger.error("AI", "cues_failed", throwable = e)
                _uiState.update { it.copy(aiState = AiCallState.Error(EvaAiErrorClassifier.formatUserErrorMessage(e))) }
            }
        }
    }

    fun saveCurrentTranscriptAsNote(customContent: String? = null, customTitle: String? = null) {
        val content = customContent?.trim().takeIf { !it.isNullOrBlank() }
            ?: _uiState.value.transcriptLines.takeLast(8).joinToString("\n").trim()
        if (content.isBlank()) {
            _uiState.update { it.copy(statusBanner = "NO SPEECH TO SAVE YET") }
            return
        }
        viewModelScope.launch {
            val title = customTitle?.trim().takeIf { !it.isNullOrBlank() }
                ?: content.lineSequence().first().take(34)
            localRepository.saveVoiceNote(title = title, content = content, sourceMode = "conversate")
                .onSuccess {
                    _uiState.update { it.copy(statusBanner = "VOICE NOTE SAVED LOCALLY") }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(statusBanner = err.localizedMessage ?: "FAILED TO SAVE NOTE") }
                }
        }
    }

    fun clearTranscript() {
        _uiState.update { it.copy(transcriptLines = emptyList(), conversationCues = emptyList()) }
    }

    fun toggleNotesDrawer(show: Boolean) {
        _uiState.update { it.copy(showNotesDrawer = show) }
    }

    fun deleteVoiceNote(id: Long) {
        viewModelScope.launch {
            localRepository.deleteVoiceNote(id)
                .onFailure { _uiState.update { it.copy(statusBanner = "FAILED TO DELETE NOTE") } }
        }
    }

    // --- Live Translate Mode ---

    fun setTranslateTarget(language: String) {
        viewModelScope.launch { localRepository.setTranslateTarget(language) }
    }

    fun translateUtterance(sourceText: String) {
        val cleaned = sourceText.trim()
        if (cleaned.isEmpty()) return
        if (!networkStatusProvider.refreshNow()) {
            _uiState.update {
                it.copy(
                    isOnline = false,
                    aiState = AiCallState.Error("Offline: Live translation needs internet access.", isOffline = true)
                )
            }
            return
        }
        val targetLang = preferences.value.translateTargetLang
        val requestId = requestIdGen.incrementAndGet()
        activeRequestId = requestId

        activeAiJob?.cancel()
        activeAiJob = viewModelScope.launch {
            _uiState.update { it.copy(aiState = AiCallState.Loading("TRANSLATING -> ${targetLang.uppercase()}…")) }
            try {
                val response = aiClient.queryEvaHud(
                    userPrompt = "Translate the following speech cleanly into $targetLang. Put the translated subtitle in hud_lines[0] and original language tag in hud_title: \"$cleaned\"",
                    activeMode = HudMode.TRANSLATE,
                    cameraFrame = null,
                    extraContext = "Target language: $targetLang"
                )
                if (requestId != activeRequestId) return@launch
                val translated = response.hudLines.joinToString(" ").ifBlank { response.spokenReply }
                val entry = TranslateEntry(
                    sourceText = cleaned,
                    translatedText = translated,
                    targetLanguage = targetLang,
                    fromCamera = false
                )
                _uiState.update { state ->
                    state.copy(
                        aiState = AiCallState.Success(response),
                        lastResponse = response,
                        translateHistory = (state.translateHistory + entry).takeLast(12)
                    )
                }
            } catch (e: TimeoutCancellationException) {
                if (requestId != activeRequestId) return@launch
                EvaLogger.error("AI", "translate_timeout", throwable = e)
                _uiState.update { it.copy(aiState = AiCallState.Error("Translation timed out. Please try again.")) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (requestId != activeRequestId) return@launch
                EvaLogger.error("AI", "translate_failed", throwable = e)
                _uiState.update { it.copy(aiState = AiCallState.Error(EvaAiErrorClassifier.formatUserErrorMessage(e))) }
            }
        }
    }

    fun translateCameraText() {
        if (!networkStatusProvider.refreshNow()) {
            _uiState.update {
                it.copy(
                    isOnline = false,
                    aiState = AiCallState.Error("Offline: Visual translation needs internet access.", isOffline = true)
                )
            }
            return
        }
        val targetLang = preferences.value.translateTargetLang
        val requestId = requestIdGen.incrementAndGet()
        activeRequestId = requestId

        activeAiJob?.cancel()
        activeAiJob = viewModelScope.launch {
            _uiState.update { it.copy(aiState = AiCallState.Loading("SCANNING VISUAL TEXT…")) }
            try {
                val frame = cameraFrameHolder.captureDownscaledFrame()
                if (frame == null) {
                    _uiState.update {
                        it.copy(aiState = AiCallState.Error("Camera frame unavailable. Grant camera access to scan visual text."))
                    }
                    return@launch
                }
                val response = aiClient.queryEvaHud(
                    userPrompt = "Read any visible text, signs, labels, or menus in this camera frame and translate it into $targetLang. Provide bounding_box around the text region and concise translated subtitle lines in hud_lines.",
                    activeMode = HudMode.TRANSLATE,
                    cameraFrame = frame,
                    extraContext = "Live Camera Visual Translate -> $targetLang"
                )
                if (requestId != activeRequestId) return@launch
                val translated = response.hudLines.joinToString(" ").ifBlank { response.spokenReply }
                val entry = TranslateEntry(
                    sourceText = response.objectLabel ?: "CAMERA TEXT",
                    translatedText = translated,
                    targetLanguage = targetLang,
                    fromCamera = true
                )
                _uiState.update { state ->
                    state.copy(
                        aiState = AiCallState.Success(response),
                        lastResponse = response,
                        translateHistory = (state.translateHistory + entry).takeLast(12)
                    )
                }
            } catch (e: TimeoutCancellationException) {
                if (requestId != activeRequestId) return@launch
                EvaLogger.error("AI", "camera_translate_timeout", throwable = e)
                _uiState.update { it.copy(aiState = AiCallState.Error("Visual translation timed out.")) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (requestId != activeRequestId) return@launch
                EvaLogger.error("AI", "camera_translate_failed", throwable = e)
                _uiState.update { it.copy(aiState = AiCallState.Error(EvaAiErrorClassifier.formatUserErrorMessage(e))) }
            }
        }
    }

    // --- Teleprompt Mode ---

    fun selectScript(scriptId: Long) {
        _uiState.update { it.copy(selectedScriptId = scriptId, isTelepromptPlaying = false) }
    }

    fun setTelepromptPlaying(playing: Boolean) {
        _uiState.update { it.copy(isTelepromptPlaying = playing) }
    }

    fun setTelepromptSpeed(speed: Float) {
        viewModelScope.launch { localRepository.setTelepromptSpeed(speed) }
    }

    fun setTelepromptFontSp(sizeSp: Float) {
        viewModelScope.launch { localRepository.setTelepromptFontSp(sizeSp) }
    }

    fun saveCustomScript(title: String, body: String) {
        if (body.isBlank()) return
        viewModelScope.launch {
            localRepository.saveScript(title.ifBlank { "Untitled Script" }, body)
                .onSuccess { id ->
                    _uiState.update { it.copy(selectedScriptId = id, statusBanner = "SCRIPT SAVED") }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(statusBanner = err.localizedMessage ?: "FAILED TO SAVE SCRIPT") }
                }
        }
    }

    fun deleteScript(id: Long) {
        viewModelScope.launch {
            localRepository.deleteScript(id)
            if (_uiState.value.selectedScriptId == id) {
                _uiState.update { it.copy(selectedScriptId = null, isTelepromptPlaying = false) }
            }
        }
    }

    fun generateAiTelepromptScript(topic: String) {
        val cleaned = topic.trim()
        if (cleaned.isEmpty()) return
        if (!networkStatusProvider.refreshNow()) {
            _uiState.update {
                it.copy(
                    isOnline = false,
                    aiState = AiCallState.Error("Offline: AI Script Writer requires internet. You can still write custom scripts offline.", isOffline = true)
                )
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isGeneratingScript = true, statusBanner = "WRITING SCRIPT…") }
            try {
                val (title, body) = aiClient.generateTelepromptScript(cleaned)
                localRepository.saveScript(title, body)
                    .onSuccess { id ->
                        _uiState.update {
                            it.copy(
                                selectedScriptId = id,
                                isGeneratingScript = false,
                                statusBanner = "AI SCRIPT READY"
                            )
                        }
                    }
                    .onFailure { err ->
                        _uiState.update {
                            it.copy(
                                isGeneratingScript = false,
                                statusBanner = err.localizedMessage ?: "SCRIPT SAVE FAILED"
                            )
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                EvaLogger.error("AI", "teleprompt_gen_failed", throwable = e)
                _uiState.update {
                    it.copy(
                        isGeneratingScript = false,
                        aiState = AiCallState.Error(EvaAiErrorClassifier.formatUserErrorMessage(e))
                    )
                }
            }
        }
    }

    // --- Quick Hub (Weather, Navigation, Tasks, Recordings) ---

    fun refreshWeather(cityQuery: String? = null) {
        viewModelScope.launch {
            val online = networkStatusProvider.refreshNow()
            _uiState.update {
                it.copy(
                    isOnline = online,
                    isWeatherLoading = true,
                    weatherError = null,
                    weatherNeedsLocationPermission = false
                )
            }
            when (val outcome = weatherDataSource.fetchWeather(cityQuery = cityQuery, isOnline = online)) {
                is WeatherOutcome.Success -> {
                    _uiState.update {
                        it.copy(
                            weatherState = outcome.snapshot,
                            isWeatherLoading = false,
                            weatherError = null,
                            weatherNeedsLocationPermission = false
                        )
                    }
                }
                WeatherOutcome.LocationPermissionRequired -> {
                    _uiState.update {
                        it.copy(
                            weatherState = null,
                            isWeatherLoading = false,
                            weatherNeedsLocationPermission = true,
                            weatherError = "Location permission denied. Grant Location for local weather or enter a city below."
                        )
                    }
                }
                is WeatherOutcome.LocationUnavailable -> {
                    _uiState.update {
                        it.copy(
                            weatherState = null,
                            isWeatherLoading = false,
                            weatherNeedsLocationPermission = false,
                            weatherError = outcome.reason
                        )
                    }
                }
                WeatherOutcome.NetworkOffline -> {
                    _uiState.update {
                        it.copy(
                            isWeatherLoading = false,
                            weatherNeedsLocationPermission = false,
                            weatherError = "Offline: Live weather unavailable without internet."
                        )
                    }
                }
                is WeatherOutcome.Error -> {
                    _uiState.update {
                        it.copy(
                            isWeatherLoading = false,
                            weatherNeedsLocationPermission = false,
                            weatherError = outcome.message
                        )
                    }
                }
            }
        }
    }

    fun triggerNavigation(destination: String) {
        val cleaned = destination.trim()
        if (cleaned.isEmpty()) return
        _uiState.update {
            it.copy(
                lastNavigationDestination = cleaned,
                statusBanner = "NAVIGATING -> ${cleaned.uppercase()}"
            )
        }
        _effects.tryEmit(HudEffect.OpenNavigation(cleaned))
    }

    fun addTask(title: String) {
        val cleaned = title.trim()
        if (cleaned.isEmpty()) return
        viewModelScope.launch {
            localRepository.addTask(cleaned)
                .onSuccess { _uiState.update { it.copy(statusBanner = "TASK ADDED") } }
                .onFailure { _uiState.update { it.copy(statusBanner = "FAILED TO SAVE TASK") } }
        }
    }

    fun toggleTask(task: HudTaskEntity) {
        viewModelScope.launch { localRepository.toggleTask(task.id, !task.isDone) }
    }

    fun deleteTask(id: Long) {
        viewModelScope.launch { localRepository.deleteTask(id) }
    }

    fun onRecordingSaved(label: String, filePath: String, durationSec: Int) {
        viewModelScope.launch {
            localRepository.addRecording(label = label, filePath = filePath, durationSec = durationSec)
                .onSuccess {
                    _uiState.update { it.copy(statusBanner = "RECORDING SAVED (${durationSec}s)") }
                }
                .onFailure {
                    _uiState.update { it.copy(statusBanner = "FAILED TO SAVE RECORDING METADATA") }
                }
        }
    }

    fun deleteRecording(id: Long) {
        viewModelScope.launch { localRepository.deleteRecording(id) }
    }

    fun setTtsEnabled(enabled: Boolean) {
        viewModelScope.launch { localRepository.setTtsEnabled(enabled) }
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        viewModelScope.launch { localRepository.setWakeWordEnabled(enabled) }
    }

    fun dismissError() {
        if (_uiState.value.aiState is AiCallState.Error) {
            _uiState.update { it.copy(aiState = AiCallState.Idle) }
        }
    }

    private fun buildModeContext(mode: HudMode): String = buildString {
        append("Target translation language: ${preferences.value.translateTargetLang}. ")
        val weather = _uiState.value.weatherState
        if (weather != null) {
            append("Current weather telemetry: ${weather.locationLabel} ${weather.temperatureC.toInt()}C, ${weather.conditionLabel}. ")
        }
        val recent = _uiState.value.transcriptLines.takeLast(3).joinToString(" / ")
        if (mode == HudMode.CONVERSATE && recent.isNotBlank()) {
            append("Recent live speech: $recent.")
        }
    }

    private suspend fun applyEvaResponse(response: EvaHudResponse, rawUserCommand: String) {
        val suggestedMode = HudMode.fromApiMode(response.mode)
        _uiState.update { current ->
            val updatedCues = if (suggestedMode == HudMode.CONVERSATE || response.mode == "conversate") {
                response.hudLines
            } else {
                current.conversationCues
            }
            val updatedTranslations = if (response.mode.equals("translate", ignoreCase = true)) {
                val translated = response.hudLines.joinToString(" ").ifBlank { response.spokenReply }
                (current.translateHistory + TranslateEntry(
                    sourceText = rawUserCommand,
                    translatedText = translated,
                    targetLanguage = preferences.value.translateTargetLang
                )).takeLast(12)
            } else {
                current.translateHistory
            }

            current.copy(
                activeMode = suggestedMode ?: current.activeMode,
                aiState = AiCallState.Success(response),
                lastResponse = response,
                conversationCues = updatedCues,
                translateHistory = updatedTranslations
            )
        }

        if (response.mode.equals("weather", ignoreCase = true)) {
            refreshWeather(response.deviceAction.payload.takeIf { it.isNotBlank() })
        }

        executeDeviceActionIdempotently(response, rawUserCommand)

        if (preferences.value.ttsEnabled && response.spokenReply.isNotBlank()) {
            _effects.tryEmit(HudEffect.Speak(response.spokenReply))
        }
    }

    private suspend fun executeDeviceActionIdempotently(
        response: EvaHudResponse,
        rawUserCommand: String
    ) {
        val actionType = response.deviceAction.type
        if (actionType == DeviceActionType.NONE) return

        actionMutex.withLock {
            if (!executedResponseIds.add(response.responseId)) {
                EvaLogger.info("ACTION", "suppressed_duplicate_response_id", "type" to actionType.wireValue)
                return
            }

            val payload = response.deviceAction.payload.trim()
            val actionKey = "${actionType.wireValue}:${payload.lowercase()}"
            val now = System.currentTimeMillis()
            if (lastActionKey == actionKey && (now - lastActionAtMs) < 3_500L) {
                EvaLogger.info("ACTION", "suppressed_duplicate_cooldown", "type" to actionType.wireValue)
                return
            }
            lastActionKey = actionKey
            lastActionAtMs = now
        }

        EvaLogger.info("ACTION", "executing", "type" to response.deviceAction.type.wireValue)
        when (actionType) {
            DeviceActionType.SAVE_NOTE -> {
                val payload = response.deviceAction.payload.ifBlank {
                    response.hudLines.joinToString(" ").ifBlank { rawUserCommand }
                }
                localRepository.saveVoiceNote(
                    title = response.hudTitle.ifBlank { "Eva Voice Note" },
                    content = payload,
                    sourceMode = response.mode
                ).onSuccess {
                    _uiState.update { it.copy(statusBanner = "NOTE SAVED LOCALLY") }
                }.onFailure {
                    _uiState.update { it.copy(statusBanner = "NOTE SAVE FAILED") }
                }
            }
            DeviceActionType.START_RECORDING -> {
                _effects.tryEmit(HudEffect.StartRecording(response.deviceAction.payload))
            }
            DeviceActionType.STOP_RECORDING -> {
                _effects.tryEmit(HudEffect.StopRecording)
            }
            DeviceActionType.OPEN_NAVIGATION -> {
                val dest = response.deviceAction.payload.ifBlank { rawUserCommand }
                triggerNavigation(dest)
            }
            DeviceActionType.CLEAR_HUD -> {
                clearHudProjection()
            }
            DeviceActionType.NONE -> Unit
        }
    }
}
