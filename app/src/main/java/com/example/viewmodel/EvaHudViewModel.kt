package com.example.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.AiCallState
import com.example.ai.AiProviderType
import com.example.ai.AiSystemDiagnostics
import com.example.ai.ApiConnectionStatus
import com.example.ai.AskEvaMessage
import com.example.ai.ConnectionCheckState
import com.example.ai.DeviceActionType
import com.example.ai.EvaAiClient
import com.example.ai.EvaAiErrorClassifier
import com.example.ai.EvaAiRepository
import com.example.ai.EvaHudResponse
import com.example.ai.EvaInvalidResponseException
import com.example.ai.EvaMissingApiKeyException
import com.example.ai.EvaOfflineException
import com.example.ai.FirebaseInitManager
import com.example.ai.FirebaseStatusSnapshot
import com.example.ai.HudMode
import com.example.ai.HudVisualState
import com.example.data.AudioRecordingEntity
import com.example.data.EvaDatabase
import com.example.data.EvaLocalRepository
import com.example.data.HudPreferences
import com.example.data.HudTaskEntity
import com.example.data.SecureApiKeyStore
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
import com.example.hardware.SpeechListeningState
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed interface HudEffect {
    data class Speak(val text: String, val languageTag: String = "auto") : HudEffect
    data object StopSpeaking : HudEffect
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
    val isTtsSpeaking: Boolean = false,
    val statusBanner: String? = null,
    val isOnline: Boolean = true,
    val cameraSensorState: CameraSensorState = CameraSensorState.PERMISSION_REQUIRED,
    val permissions: HudPermissionSnapshot = HudPermissionSnapshot(),
    // Settings & Diagnostics state
    val showSettingsSheet: Boolean = false,
    val apiConnectionStatus: ApiConnectionStatus = ApiConnectionStatus(),
    val systemDiagnostics: AiSystemDiagnostics = AiSystemDiagnostics(),
    // Ask EVA conversation history
    val askEvaHistory: List<AskEvaMessage> = emptyList(),
    val showAskHistory: Boolean = false,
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
    val lastNavigationDestination: String? = null,
    val isHudPreviewMode: Boolean = false
)

class EvaHudViewModel internal constructor(
    application: Application,
    private val aiClient: EvaAiClient,
    private val localRepository: EvaLocalRepository,
    private val weatherDataSource: WeatherDataSource,
    private val networkStatusProvider: NetworkStatusProvider,
    val secureApiKeyStore: SecureApiKeyStore = SecureApiKeyStore(application.applicationContext)
) : AndroidViewModel(application) {

    @Suppress("unused")
    constructor(application: Application) : this(
        application = application,
        aiClient = EvaAiRepository(
            context = application.applicationContext,
            secureApiKeyStore = SecureApiKeyStore(application.applicationContext)
        ),
        localRepository = EvaLocalRepository(
            context = application.applicationContext,
            dao = EvaDatabase.getInstance(application.applicationContext).evaDao()
        ),
        weatherDataSource = WeatherRepository(application.applicationContext),
        networkStatusProvider = AndroidNetworkMonitor(application.applicationContext).apply { start() },
        secureApiKeyStore = SecureApiKeyStore(application.applicationContext)
    )

    val cameraFrameHolder = CameraFrameHolder()

    val firebaseStatus: StateFlow<FirebaseStatusSnapshot> = FirebaseInitManager.status
    val hasSavedApiKey: StateFlow<Boolean> = secureApiKeyStore.hasSavedKey
    val maskedApiKeyPreview: StateFlow<String?> = secureApiKeyStore.maskedPreview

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
    private val autoScanInFlight = AtomicBoolean(false)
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
        FirebaseInitManager.initializeIfNeeded(application.applicationContext)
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
        viewModelScope.launch {
            preferences.collect { prefs ->
                val ts = prefs.lastApiConnectionSuccessMs
                if (ts != null && _uiState.value.apiConnectionStatus.lastSuccessAtMs == null) {
                    _uiState.update { state ->
                        state.copy(
                            apiConnectionStatus = state.apiConnectionStatus.copy(lastSuccessAtMs = ts)
                        )
                    }
                }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        (networkStatusProvider as? AndroidNetworkMonitor)?.stop()
    }

    fun computeVisualState(speechState: SpeechListeningState): HudVisualState {
        val state = _uiState.value
        return when {
            !state.isOnline -> HudVisualState.OFFLINE
            state.aiState is AiCallState.Error -> HudVisualState.ERROR
            state.aiState is AiCallState.Loading && (state.aiState as AiCallState.Loading).isVisionScan ->
                HudVisualState.SCANNING
            state.aiState is AiCallState.Loading -> HudVisualState.THINKING
            state.isTtsSpeaking -> HudVisualState.SPEAKING
            state.wakePulseActive ||
                speechState == SpeechListeningState.DIRECT_COMMAND ||
                speechState == SpeechListeningState.WAKE_ARMED -> HudVisualState.LISTENING
            else -> HudVisualState.SPEAKING
        }
    }

    fun setTtsSpeaking(speaking: Boolean) {
        _uiState.update { it.copy(isTtsSpeaking = speaking) }
    }

    fun stopAiAndVoice() {
        val hadActiveJob = activeAiJob?.isActive == true
        activeRequestId = requestIdGen.incrementAndGet()
        activeAiJob?.cancel()
        activeAiJob = null
        inFlightSignature = null
        autoScanInFlight.set(false)
        _effects.tryEmit(HudEffect.StopSpeaking)
        _uiState.update { state ->
            state.copy(
                aiState = if (hadActiveJob) AiCallState.Idle else state.aiState,
                isTtsSpeaking = false,
                statusBanner = if (hadActiveJob) "RESPONSE STOPPED" else state.statusBanner
            )
        }
        EvaLogger.info("AI", "stopped_by_user", "hadJob" to hadActiveJob)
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

    fun openSettings() {
        _uiState.update { it.copy(showSettingsSheet = true) }
    }

    fun toggleHudPreviewMode(preview: Boolean? = null) {
        _uiState.update { it.copy(isHudPreviewMode = preview ?: !it.isHudPreviewMode) }
    }

    fun closeSettings() {
        _uiState.update { it.copy(showSettingsSheet = false) }
    }

    fun toggleAskHistory(show: Boolean? = null) {
        _uiState.update { it.copy(showAskHistory = show ?: !it.showAskHistory) }
    }

    fun clearAskHistory() {
        _uiState.update { it.copy(askEvaHistory = emptyList(), statusBanner = "CONVERSATION CLEARED") }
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
     * Primary entry point for "Hey Eva <command>", Manual Scan, or Ask EVA text/voice queries.
     * Enforces single-flight safety, offline fast-fail, camera availability checks, and Ask EVA history tracking.
     */
    fun submitEvaCommand(
        rawCommand: String,
        forceCaptureCamera: Boolean = false,
        allowDuplicate: Boolean = false,
        recordInChat: Boolean = true,
        isAutoScan: Boolean = false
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
            val msg = "Offline: No internet connection. Notes, Tasks, Teleprompter, and Audio Recorder still work locally."
            _uiState.update {
                it.copy(
                    isOnline = false,
                    aiState = AiCallState.Error(message = msg, isOffline = true),
                    systemDiagnostics = it.systemDiagnostics.copy(
                        lastRequestStatus = "OFFLINE",
                        lastErrorMessage = msg
                    )
                )
            }
            return
        }

        val lower = command.lowercase()
        val explicitlyVisual = forceCaptureCamera ||
            listOf(
                "what is", "identify", "scan", "look", "see", "front of me",
                "kya hai", "dekho", "read visible", "describe scene", "in front", "camera"
            ).any { it in lower }

        val wantsCamera = explicitlyVisual || currentMode == HudMode.VISION

        // Explicit camera check if user requested an optics scan while camera access is unavailable
        if (forceCaptureCamera && !_uiState.value.permissions.hasCamera) {
            val msg = "Camera permission is required for Vision scanning. Tap Enable Camera to continue."
            _uiState.update {
                it.copy(
                    aiState = AiCallState.Error(msg),
                    systemDiagnostics = it.systemDiagnostics.copy(
                        lastRequestStatus = "CAMERA_PERMISSION_REQUIRED",
                        lastErrorMessage = msg
                    )
                )
            }
            if (isAutoScan) stopAutoVisionScan()
            return
        }

        if (explicitlyVisual && !_uiState.value.permissions.hasCamera && !isAutoScan) {
            val guideMsg = "Camera access is disabled. Grant Camera permission so I can inspect what is in front of you."
            if (recordInChat) {
                appendAskEvaExchange(
                    userText = command,
                    attachedCamera = false,
                    assistantText = guideMsg,
                    response = null,
                    isError = true
                )
            }
            _uiState.update {
                it.copy(
                    aiState = AiCallState.Error(guideMsg),
                    statusBanner = "ENABLE CAMERA TO INSPECT SCENE"
                )
            }
            return
        }

        val requestId = requestIdGen.incrementAndGet()
        activeRequestId = requestId
        inFlightSignature = signature

        val activeConfig = preferences.value.aiConfig
        val effectiveConfig = if (
            isAutoScan && activeConfig.provider == AiProviderType.FIREBASE_AI_LOGIC
        ) {
            activeConfig.copy(firebaseModelId = "gemini-3.5-flash-lite")
        } else {
            activeConfig
        }
        val startedAt = System.currentTimeMillis()

        activeAiJob?.cancel()
        activeAiJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    aiState = AiCallState.Loading(
                        statusLabel = if (wantsCamera) "SCANNING OPTICS…" else "EVA THINKING…",
                        isVisionScan = wantsCamera
                    ),
                    statusBanner = null
                )
            }
            try {
                val captureStart = System.currentTimeMillis()
                val frame = if (wantsCamera) cameraFrameHolder.captureDownscaledFrame() else null
                val captureMs = System.currentTimeMillis() - captureStart
                if (wantsCamera) {
                    EvaLogger.info(
                        "CAM",
                        "frame_capture_done",
                        "captureMs" to captureMs,
                        "hasFrame" to (frame != null),
                        "w" to (frame?.width ?: 0),
                        "h" to (frame?.height ?: 0)
                    )
                }

                if (forceCaptureCamera && frame == null) {
                    val noFrameMsg = if (_uiState.value.cameraSensorState == CameraSensorState.UNAVAILABLE) {
                        "Camera sensor is unavailable on this device. Visual scanning requires a live camera feed."
                    } else {
                        "Camera frame is not ready yet. Keep the rear camera open and retry scan."
                    }
                    if (recordInChat && !isAutoScan) {
                        appendAskEvaExchange(command, attachedCamera = false, assistantText = noFrameMsg, response = null, isError = true)
                    }
                    _uiState.update {
                        it.copy(
                            aiState = AiCallState.Error(noFrameMsg),
                            systemDiagnostics = it.systemDiagnostics.copy(
                                lastRequestStatus = "EMPTY_CAMERA_FRAME",
                                lastErrorMessage = noFrameMsg
                            )
                        )
                    }
                    return@launch
                }

                val contextInfo = buildModeContext(currentMode)
                val response = aiClient.queryEvaHud(
                    userPrompt = command,
                    activeMode = currentMode,
                    cameraFrame = frame,
                    extraContext = contextInfo,
                    config = effectiveConfig
                )
                if (requestId != activeRequestId) return@launch

                val elapsed = System.currentTimeMillis() - startedAt
                lastCompletedSignature = signature
                lastCompletedAtMs = System.currentTimeMillis()

                _uiState.update { state ->
                    state.copy(
                        systemDiagnostics = state.systemDiagnostics.copy(
                            lastRequestStatus = "SUCCESS (${effectiveConfig.provider.displayName})",
                            lastErrorMessage = null,
                            lastActiveModelUsed = effectiveConfig.activeModelId,
                            lastLatencyMs = elapsed
                        )
                    )
                }

                if (recordInChat && !isAutoScan) {
                    val replySummary = response.spokenReply.ifBlank {
                        response.hudLines.joinToString(" · ")
                    }
                    appendAskEvaExchange(
                        userText = command,
                        attachedCamera = frame != null,
                        assistantText = replySummary,
                        response = response,
                        isError = false
                    )
                }

                applyEvaResponse(response, rawUserCommand = command, languageTag = activeConfig.speechLanguageTag)
            } catch (e: TimeoutCancellationException) {
                if (requestId != activeRequestId) return@launch
                EvaLogger.error("AI", "request_timeout", "mode" to currentMode.apiName, throwable = e)
                val msg = EvaAiErrorClassifier.formatUserErrorMessage(e)
                handleAiFailure(msg, command, recordInChat && !isAutoScan, isAutoScan, e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: EvaOfflineException) {
                if (requestId != activeRequestId) return@launch
                val msg = e.message ?: "Offline."
                handleAiFailure(msg, command, recordInChat && !isAutoScan, isAutoScan, e, isOffline = true)
            } catch (e: EvaInvalidResponseException) {
                if (requestId != activeRequestId) return@launch
                EvaLogger.error("AI", "invalid_json_response", "mode" to currentMode.apiName, throwable = e)
                val msg = e.message ?: "Eva received an unreadable response."
                handleAiFailure(msg, command, recordInChat && !isAutoScan, isAutoScan, e)
            } catch (e: Exception) {
                if (requestId != activeRequestId) return@launch
                EvaLogger.error("AI", "query_failed", "mode" to currentMode.apiName, throwable = e)
                val msg = EvaAiErrorClassifier.formatUserErrorMessage(e)
                handleAiFailure(msg, command, recordInChat && !isAutoScan, isAutoScan, e)
            } finally {
                if (requestId == activeRequestId) {
                    inFlightSignature = null
                }
                if (isAutoScan) {
                    autoScanInFlight.set(false)
                }
            }
        }
    }

    private fun handleAiFailure(
        message: String,
        command: String,
        recordInChat: Boolean,
        isAutoScan: Boolean,
        throwable: Throwable,
        isOffline: Boolean = false
    ) {
        if (recordInChat) {
            appendAskEvaExchange(
                userText = command,
                attachedCamera = false,
                assistantText = message,
                response = null,
                isError = true
            )
        }
        _uiState.update { state ->
            state.copy(
                aiState = AiCallState.Error(message = message, isOffline = isOffline),
                systemDiagnostics = state.systemDiagnostics.copy(
                    lastRequestStatus = "FAILED (${throwable::class.java.simpleName})",
                    lastErrorMessage = message
                )
            )
        }
        if (isAutoScan && EvaAiErrorClassifier.isFatalAuthOrConfigFailure(throwable)) {
            EvaLogger.warn("VISION", "stopping_autoscan_on_fatal_config_error")
            stopAutoVisionScan()
        }
    }

    private fun appendAskEvaExchange(
        userText: String,
        attachedCamera: Boolean,
        assistantText: String,
        response: EvaHudResponse?,
        isError: Boolean
    ) {
        _uiState.update { state ->
            val next = (state.askEvaHistory +
                AskEvaMessage(isUser = true, text = userText, attachedCamera = attachedCamera) +
                AskEvaMessage(isUser = false, text = assistantText, structuredResponse = response, isError = isError)
                ).takeLast(20)
            state.copy(askEvaHistory = next)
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
            rawCommand = "Analyze the camera view carefully. Identify the main object, any other visible objects, factual description, position in frame, any legible visible text, overall scene, and bounding box [ymin, xmin, ymax, xmax].",
            forceCaptureCamera = true,
            allowDuplicate = true,
            recordInChat = false,
            isAutoScan = false
        )
    }

    fun toggleAutoVisionScan() {
        if (_uiState.value.autoVisionScan) {
            stopAutoVisionScan()
            return
        }
        if (!_uiState.value.permissions.hasCamera) {
            _uiState.update {
                it.copy(
                    statusBanner = "GRANT CAMERA FOR AUTO SCAN",
                    aiState = AiCallState.Error("Camera permission required for Auto Scan.")
                )
            }
            return
        }
        if (_uiState.value.cameraSensorState == CameraSensorState.UNAVAILABLE) {
            _uiState.update {
                it.copy(
                    statusBanner = "CAMERA UNAVAILABLE FOR AUTO SCAN",
                    aiState = AiCallState.Error("Camera hardware unavailable on this device.")
                )
            }
            return
        }
        val activeConfig = preferences.value.aiConfig
        if (activeConfig.provider == AiProviderType.GEMINI_DEVELOPER_API && !secureApiKeyStore.hasSavedKey.value) {
            _uiState.update {
                it.copy(
                    statusBanner = "API KEY REQUIRED FOR AUTO SCAN",
                    aiState = AiCallState.Error(EvaMissingApiKeyException().message!!)
                )
            }
            return
        }

        _uiState.update { it.copy(autoVisionScan = true, statusBanner = "AUTO SCAN ACTIVE (${activeConfig.autoScanIntervalSec}S)") }
        autoScanJob?.cancel()
        autoScanJob = viewModelScope.launch {
            while (isActive && _uiState.value.autoVisionScan) {
                val intervalMs = (preferences.value.aiConfig.autoScanIntervalSec.coerceIn(3, 10)) * 1000L
                val canRun = _uiState.value.activeMode == HudMode.VISION &&
                    _uiState.value.permissions.hasCamera &&
                    _uiState.value.cameraSensorState == CameraSensorState.ACTIVE &&
                    _uiState.value.aiState !is AiCallState.Loading &&
                    activeAiJob?.isActive != true &&
                    networkStatusProvider.refreshNow() &&
                    autoScanInFlight.compareAndSet(false, true)

                if (canRun) {
                    submitEvaCommand(
                        rawCommand = "Identify the primary object, concise description, position, any visible text, and scene with bounding box.",
                        forceCaptureCamera = true,
                        allowDuplicate = true,
                        recordInChat = false,
                        isAutoScan = true
                    )
                    // Wait until single-flight AI job finishes before starting interval countdown
                    activeAiJob?.join()
                    autoScanInFlight.set(false)
                }
                delay(intervalMs)
            }
        }
    }

    fun stopAutoVisionScan() {
        autoScanJob?.cancel()
        autoScanJob = null
        autoScanInFlight.set(false)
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

    // --- Settings & API Configuration ---

    fun setAiProvider(provider: AiProviderType) {
        viewModelScope.launch {
            localRepository.setAiProvider(provider)
            _uiState.update { state ->
                state.copy(
                    apiConnectionStatus = ApiConnectionStatus(
                        state = ConnectionCheckState.NOT_TESTED,
                        message = "Provider switched to ${provider.displayName}. Tap Test Connection.",
                        lastSuccessAtMs = state.apiConnectionStatus.lastSuccessAtMs
                    )
                )
            }
        }
    }

    fun setModelForProvider(provider: AiProviderType, modelId: String) {
        viewModelScope.launch { localRepository.setModelForProvider(provider, modelId) }
    }

    fun setTemperature(temp: Float) {
        viewModelScope.launch { localRepository.setTemperature(temp) }
    }

    fun setMaxOutputTokens(tokens: Int) {
        viewModelScope.launch { localRepository.setMaxOutputTokens(tokens) }
    }

    fun setTimeoutSeconds(seconds: Int) {
        viewModelScope.launch { localRepository.setTimeoutSeconds(seconds) }
    }

    fun setRetryCount(retries: Int) {
        viewModelScope.launch { localRepository.setRetryCount(retries) }
    }

    fun setAutoScanIntervalSec(seconds: Int) {
        viewModelScope.launch { localRepository.setAutoScanIntervalSec(seconds) }
    }

    fun setSpeechLanguageTag(tag: String) {
        viewModelScope.launch { localRepository.setSpeechLanguageTag(tag) }
    }

    fun saveDeveloperApiKey(rawKey: String): Result<Unit> {
        val result = secureApiKeyStore.saveApiKey(rawKey)
        if (result.isSuccess) {
            _uiState.update { state ->
                state.copy(
                    statusBanner = "API KEY SAVED SECURELY",
                    apiConnectionStatus = ApiConnectionStatus(
                        state = ConnectionCheckState.NOT_TESTED,
                        message = "Key saved via Keystore. Tap Test API Connection to verify.",
                        lastSuccessAtMs = state.apiConnectionStatus.lastSuccessAtMs
                    )
                )
            }
        } else {
            val err = result.exceptionOrNull()?.message ?: "Invalid API key."
            _uiState.update { state ->
                state.copy(
                    apiConnectionStatus = state.apiConnectionStatus.copy(
                        state = ConnectionCheckState.FAILED,
                        message = err
                    )
                )
            }
        }
        return result
    }

    fun removeDeveloperApiKey() {
        secureApiKeyStore.clearApiKey()
        _uiState.update { state ->
            state.copy(
                statusBanner = "API KEY REMOVED",
                apiConnectionStatus = ApiConnectionStatus(
                    state = ConnectionCheckState.NOT_TESTED,
                    message = "Stored Gemini Developer API key removed."
                )
            )
        }
    }

    fun clearAllApiConfiguration() {
        secureApiKeyStore.clearApiKey()
        viewModelScope.launch {
            localRepository.resetAiConfiguration()
            _uiState.update {
                it.copy(
                    statusBanner = "AI SETTINGS RESET",
                    apiConnectionStatus = ApiConnectionStatus(
                        state = ConnectionCheckState.NOT_TESTED,
                        message = "Configuration reset to Firebase AI Logic defaults."
                    ),
                    systemDiagnostics = AiSystemDiagnostics()
                )
            }
        }
    }

    fun testApiConnection() {
        if (!networkStatusProvider.refreshNow()) {
            _uiState.update {
                it.copy(
                    isOnline = false,
                    apiConnectionStatus = it.apiConnectionStatus.copy(
                        state = ConnectionCheckState.FAILED,
                        message = "Offline: Cannot test API connection without internet access."
                    )
                )
            }
            return
        }

        val config = preferences.value.aiConfig
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    apiConnectionStatus = it.apiConnectionStatus.copy(
                        state = ConnectionCheckState.TESTING,
                        message = "Testing ${config.provider.displayName} (${config.activeModelId})…"
                    )
                )
            }
            val result = aiClient.testConnection(config)
            val nowMs = System.currentTimeMillis()
            if (result.success) {
                localRepository.recordApiConnectionSuccess(nowMs)
            }
            _uiState.update { state ->
                state.copy(
                    apiConnectionStatus = ApiConnectionStatus(
                        state = if (result.success) ConnectionCheckState.CONNECTED else ConnectionCheckState.FAILED,
                        message = result.message,
                        lastSuccessAtMs = if (result.success) nowMs else state.apiConnectionStatus.lastSuccessAtMs,
                        latencyMs = result.latencyMs,
                        discoveredModels = result.discoveredModels,
                        modelAvailable = result.modelAvailable
                    ),
                    systemDiagnostics = state.systemDiagnostics.copy(
                        lastRequestStatus = if (result.success) "CONNECTION OK" else "CONNECTION FAILED",
                        lastErrorMessage = if (result.success) null else result.message,
                        lastActiveModelUsed = config.activeModelId,
                        lastLatencyMs = result.latencyMs
                    )
                )
            }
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
        val activeConfig = preferences.value.aiConfig

        activeAiJob?.cancel()
        activeAiJob = viewModelScope.launch {
            _uiState.update { it.copy(aiState = AiCallState.Loading("GENERATING AI CUES…", isVisionScan = false)) }
            try {
                val response = aiClient.queryEvaHud(
                    userPrompt = prompt,
                    activeMode = HudMode.CONVERSATE,
                    cameraFrame = null,
                    extraContext = "Return concise talking cues in hud_lines.",
                    config = activeConfig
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
        val activeConfig = preferences.value.aiConfig
        val requestId = requestIdGen.incrementAndGet()
        activeRequestId = requestId

        activeAiJob?.cancel()
        activeAiJob = viewModelScope.launch {
            _uiState.update { it.copy(aiState = AiCallState.Loading("TRANSLATING -> ${targetLang.uppercase()}…", isVisionScan = false)) }
            try {
                val response = aiClient.queryEvaHud(
                    userPrompt = "Translate the following speech cleanly into $targetLang. Put the translated subtitle in hud_lines[0] and original language tag in hud_title: \"$cleaned\"",
                    activeMode = HudMode.TRANSLATE,
                    cameraFrame = null,
                    extraContext = "Target language: $targetLang",
                    config = activeConfig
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
        val activeConfig = preferences.value.aiConfig
        val requestId = requestIdGen.incrementAndGet()
        activeRequestId = requestId

        activeAiJob?.cancel()
        activeAiJob = viewModelScope.launch {
            _uiState.update { it.copy(aiState = AiCallState.Loading("SCANNING VISUAL TEXT…", isVisionScan = true)) }
            try {
                val frame = cameraFrameHolder.captureDownscaledFrame()
                if (frame == null) {
                    _uiState.update {
                        it.copy(aiState = AiCallState.Error("Camera frame unavailable. Grant camera access to scan visual text."))
                    }
                    return@launch
                }
                val response = aiClient.queryEvaHud(
                    userPrompt = "Read any visible text, signs, labels, or menus in this camera frame and translate it into $targetLang. Populate vision_details.visible_text, bounding_box around the text region, and concise translated subtitle lines in hud_lines.",
                    activeMode = HudMode.TRANSLATE,
                    cameraFrame = frame,
                    extraContext = "Live Camera Visual Translate -> $targetLang",
                    config = activeConfig
                )
                if (requestId != activeRequestId) return@launch
                val translated = response.hudLines.joinToString(" ").ifBlank { response.spokenReply }
                val entry = TranslateEntry(
                    sourceText = response.visionDetails?.visibleText ?: response.objectLabel ?: "CAMERA TEXT",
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
        val activeConfig = preferences.value.aiConfig
        viewModelScope.launch {
            _uiState.update { it.copy(isGeneratingScript = true, statusBanner = "WRITING SCRIPT…") }
            try {
                val (title, body) = aiClient.generateTelepromptScript(cleaned, config = activeConfig)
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

    private suspend fun applyEvaResponse(
        response: EvaHudResponse,
        rawUserCommand: String,
        languageTag: String
    ) {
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
            _effects.tryEmit(HudEffect.Speak(response.spokenReply, languageTag))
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
