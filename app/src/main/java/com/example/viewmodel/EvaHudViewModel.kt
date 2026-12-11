package com.example.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.AiCallState
import com.example.ai.DeviceActionType
import com.example.ai.EvaAiRepository
import com.example.ai.EvaHudResponse
import com.example.ai.HudMode
import com.example.data.AudioRecordingEntity
import com.example.data.EvaDatabase
import com.example.data.EvaLocalRepository
import com.example.data.HudPreferences
import com.example.data.HudTaskEntity
import com.example.data.TelepromptScriptEntity
import com.example.data.VoiceNoteEntity
import com.example.data.WeatherRepository
import com.example.data.WeatherSnapshot
import com.example.hardware.CameraFrameHolder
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

private const val TAG = "EvaHudViewModel"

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
    val lastNavigationDestination: String? = null
)

class EvaHudViewModel(application: Application) : AndroidViewModel(application) {

    val cameraFrameHolder = CameraFrameHolder()

    private val aiRepository = EvaAiRepository()
    private val localRepository = EvaLocalRepository(
        context = application.applicationContext,
        dao = EvaDatabase.getInstance(application.applicationContext).evaDao()
    )
    private val weatherRepository = WeatherRepository(application.applicationContext)

    private val _uiState = MutableStateFlow(EvaHudUiState())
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
                    state.copy(transcriptLines = (state.transcriptLines + cleaned).takeLast(14))
                }
            }
            HudMode.TRANSLATE -> {
                translateUtterance(cleaned)
            }
            else -> {
                // Keep a rolling transcript buffer even in other modes so user can switch to Conversate seamlessly
                _uiState.update { state ->
                    state.copy(transcriptLines = (state.transcriptLines + cleaned).takeLast(14))
                }
            }
        }
    }

    /**
     * Primary entry point for "Hey Eva <command>", tap-to-speak, or typed HUD commands.
     */
    fun submitEvaCommand(rawCommand: String, forceCaptureCamera: Boolean = false) {
        val command = rawCommand.trim()
        if (command.isEmpty()) return
        lastSubmittedCommand = command

        val currentMode = _uiState.value.activeMode
        val lower = command.lowercase()

        // Fast-path local task voice addition while still querying Eva for conversational confirmation
        val wantsCamera = forceCaptureCamera ||
            currentMode == HudMode.VISION ||
            listOf("what is", "identify", "scan", "look", "see", "kya hai", "dekho", "read", "translate this", "front").any {
                it in lower
            }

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
                val response = aiRepository.queryEvaHud(
                    userPrompt = command,
                    activeMode = currentMode,
                    cameraFrame = frame,
                    extraContext = contextInfo
                )
                applyEvaResponse(response, rawUserCommand = command)
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Eva AI request timed out", e)
                _uiState.update {
                    it.copy(aiState = AiCallState.Error("Gemini timed out. Tap retry to query Eva again."))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Eva AI query failed", e)
                _uiState.update {
                    it.copy(aiState = AiCallState.Error(e.localizedMessage ?: "Eva AI request failed."))
                }
            }
        }
    }

    fun retryLastCommand() {
        val cmd = lastSubmittedCommand
        if (!cmd.isNullOrBlank()) {
            submitEvaCommand(cmd)
        } else {
            scanCurrentScene()
        }
    }

    fun scanCurrentScene() {
        submitEvaCommand(
            rawCommand = "Identify the primary object or scene in front of me with bounding box coordinates and concise AR HUD info.",
            forceCaptureCamera = true
        )
    }

    fun toggleAutoVisionScan() {
        val next = !_uiState.value.autoVisionScan
        _uiState.update { it.copy(autoVisionScan = next) }
        autoScanJob?.cancel()
        if (next) {
            autoScanJob = viewModelScope.launch {
                while (isActive && _uiState.value.autoVisionScan) {
                    if (_uiState.value.activeMode == HudMode.VISION && _uiState.value.aiState !is AiCallState.Loading) {
                        scanCurrentScene()
                    }
                    delay(9_000L)
                }
            }
        }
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
        val recent = _uiState.value.transcriptLines.takeLast(6).joinToString(" | ")
        val prompt = if (recent.isNotBlank()) {
            "Based on this live conversation transcript, give me 3 ultra-concise AR talking cues or smart reply points: \"$recent\""
        } else {
            "Give me 3 concise conversation starter cues for a smart glasses demo."
        }
        activeAiJob?.cancel()
        activeAiJob = viewModelScope.launch {
            _uiState.update { it.copy(aiState = AiCallState.Loading("GENERATING AI CUES…")) }
            try {
                val response = aiRepository.queryEvaHud(
                    userPrompt = prompt,
                    activeMode = HudMode.CONVERSATE,
                    cameraFrame = null,
                    extraContext = "Return concise talking cues in hud_lines."
                )
                _uiState.update {
                    it.copy(
                        aiState = AiCallState.Success(response),
                        lastResponse = response,
                        conversationCues = response.hudLines.ifEmpty { listOf(response.spokenReply) }
                    )
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "AI cues timed out", e)
                _uiState.update { it.copy(aiState = AiCallState.Error("Cue generation timed out. Please retry.")) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "AI cues failed", e)
                _uiState.update { it.copy(aiState = AiCallState.Error(e.localizedMessage ?: "Failed to generate cues.")) }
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
            _uiState.update { it.copy(statusBanner = "VOICE NOTE SAVED LOCALLY") }
        }
    }

    fun clearTranscript() {
        _uiState.update { it.copy(transcriptLines = emptyList(), conversationCues = emptyList()) }
    }

    fun toggleNotesDrawer(show: Boolean) {
        _uiState.update { it.copy(showNotesDrawer = show) }
    }

    fun deleteVoiceNote(id: Long) {
        viewModelScope.launch { localRepository.deleteVoiceNote(id) }
    }

    // --- Live Translate Mode ---

    fun setTranslateTarget(language: String) {
        viewModelScope.launch { localRepository.setTranslateTarget(language) }
    }

    fun translateUtterance(sourceText: String) {
        val cleaned = sourceText.trim()
        if (cleaned.isEmpty()) return
        val targetLang = preferences.value.translateTargetLang

        activeAiJob?.cancel()
        activeAiJob = viewModelScope.launch {
            _uiState.update { it.copy(aiState = AiCallState.Loading("TRANSLATING -> ${targetLang.uppercase()}…")) }
            try {
                val response = aiRepository.queryEvaHud(
                    userPrompt = "Translate the following speech cleanly into $targetLang. Put the translated subtitle in hud_lines[0] and original language tag in hud_title: \"$cleaned\"",
                    activeMode = HudMode.TRANSLATE,
                    cameraFrame = null,
                    extraContext = "Target language: $targetLang"
                )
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
                Log.e(TAG, "Translation timed out", e)
                _uiState.update { it.copy(aiState = AiCallState.Error("Translation timed out. Please try again.")) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Translation failed", e)
                _uiState.update { it.copy(aiState = AiCallState.Error(e.localizedMessage ?: "Translation failed.")) }
            }
        }
    }

    fun translateCameraText() {
        val targetLang = preferences.value.translateTargetLang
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
                val response = aiRepository.queryEvaHud(
                    userPrompt = "Read any visible text, signs, labels, or menus in this camera frame and translate it into $targetLang. Provide bounding_box around the text region and concise translated subtitle lines in hud_lines.",
                    activeMode = HudMode.TRANSLATE,
                    cameraFrame = frame,
                    extraContext = "Live Camera Visual Translate -> $targetLang"
                )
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
                Log.e(TAG, "Camera text translation timed out", e)
                _uiState.update { it.copy(aiState = AiCallState.Error("Visual translation timed out.")) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Camera text translation failed", e)
                _uiState.update { it.copy(aiState = AiCallState.Error(e.localizedMessage ?: "Visual translation failed.")) }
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
            val id = localRepository.saveScript(title.ifBlank { "Untitled Script" }, body)
            _uiState.update { it.copy(selectedScriptId = id, statusBanner = "SCRIPT SAVED") }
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
        viewModelScope.launch {
            _uiState.update { it.copy(isGeneratingScript = true, statusBanner = "WRITING SCRIPT…") }
            try {
                val (title, body) = aiRepository.generateTelepromptScript(cleaned)
                val id = localRepository.saveScript(title, body)
                _uiState.update {
                    it.copy(
                        selectedScriptId = id,
                        isGeneratingScript = false,
                        statusBanner = "AI SCRIPT READY"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Teleprompt script generation failed", e)
                _uiState.update {
                    it.copy(
                        isGeneratingScript = false,
                        aiState = AiCallState.Error(e.localizedMessage ?: "Failed to generate script.")
                    )
                }
            }
        }
    }

    // --- Quick Hub (Weather, Navigation, Tasks, Recordings) ---

    fun refreshWeather(cityQuery: String? = null) {
        viewModelScope.launch {
            _uiState.update { it.copy(isWeatherLoading = true, weatherError = null) }
            weatherRepository.fetchWeather(cityQuery)
                .onSuccess { snapshot ->
                    _uiState.update {
                        it.copy(
                            weatherState = snapshot,
                            isWeatherLoading = false,
                            weatherError = null
                        )
                    }
                }
                .onFailure { err ->
                    Log.e(TAG, "Weather fetch failed", err)
                    _uiState.update {
                        it.copy(
                            isWeatherLoading = false,
                            weatherError = err.localizedMessage ?: "Weather unavailable."
                        )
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
            _uiState.update { it.copy(statusBanner = "TASK ADDED") }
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
            _uiState.update { it.copy(statusBanner = "RECORDING SAVED (${durationSec}s)") }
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
        // Switch HUD mode if Gemini explicitly targeted a mode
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

        // Handle weather mode live refresh
        if (response.mode.equals("weather", ignoreCase = true)) {
            refreshWeather(response.deviceAction.payload.takeIf { it.isNotBlank() })
        }

        // Execute device action returned by Gemini
        when (response.deviceAction.type) {
            DeviceActionType.SAVE_NOTE -> {
                val payload = response.deviceAction.payload.ifBlank {
                    response.hudLines.joinToString(" ").ifBlank { rawUserCommand }
                }
                localRepository.saveVoiceNote(
                    title = response.hudTitle.ifBlank { "Eva Voice Note" },
                    content = payload,
                    sourceMode = response.mode
                )
                _uiState.update { it.copy(statusBanner = "NOTE SAVED LOCALLY") }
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

        // Speak natural reply if TTS enabled
        if (preferences.value.ttsEnabled && response.spokenReply.isNotBlank()) {
            _effects.tryEmit(HudEffect.Speak(response.spokenReply))
        }
    }
}
