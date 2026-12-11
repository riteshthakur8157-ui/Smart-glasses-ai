package com.example.hardware

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

enum class SpeechListeningState {
    IDLE,
    STANDBY_WAKE,
    WAKE_ARMED,
    DIRECT_COMMAND,
    PAUSED,
    UNAVAILABLE
}

/**
 * Wraps Android SpeechRecognizer to detect "Hey Eva", capture direct commands,
 * detect voice stop triggers ("stop speaking" / "band karo"), and stream live speech
 * while deduplicating OEM double-result callbacks and respecting permissions/lifecycle.
 */
class SpeechWakeWordManager(
    private val context: Context,
    private val onWakeTriggered: () -> Unit,
    private val onCommandCaptured: (String) -> Unit,
    private val onContinuousSpeechLine: (String) -> Unit,
    private val onPermissionRevoked: () -> Unit = {},
    private val onStopVoiceRequested: () -> Unit = {}
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    private val _state = MutableStateFlow(SpeechListeningState.IDLE)
    val state: StateFlow<SpeechListeningState> = _state.asStateFlow()

    private val _partialText = MutableStateFlow("")
    val partialText: StateFlow<String> = _partialText.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private var keepRunning = false
    private var isPausedExternally = false
    private var awaitNextAsCommand = false
    private var isDirectCapture = false
    private var lastLocaleTag: String = Locale.getDefault().toLanguageTag()

    // Duplicate callback suppression
    private var lastFinalTranscript: String = ""
    private var lastFinalAtMs: Long = 0L

    private val wakePatterns = listOf(
        Regex("\\b(?:hey|hi|ok|okay|hello)?\\s*e+v+a+\\b", RegexOption.IGNORE_CASE),
        Regex("\\b(?:hey|hi|ok)\\s+a+v+a+\\b", RegexOption.IGNORE_CASE),
        Regex("(?:हे|हाय|ओके)?\\s*ईवा")
    )

    private val stopVoiceCommands = setOf(
        "stop",
        "stop speaking",
        "eva stop",
        "quiet",
        "cancel",
        "chup",
        "band karo",
        "ruko",
        "बंद करो",
        "रुको"
    )

    private val restartRunnable = Runnable {
        if (keepRunning && !isPausedExternally) {
            beginRecognitionInternal()
        }
    }

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun setLanguagePreference(tag: String) {
        lastLocaleTag = when (tag.trim().lowercase()) {
            "", "auto" -> Locale.getDefault().toLanguageTag()
            else -> tag.trim()
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun startStandby(localeTag: String = lastLocaleTag) {
        mainHandler.post {
            setLanguagePreference(localeTag)
            if (!hasMicPermission()) {
                keepRunning = false
                _state.value = SpeechListeningState.IDLE
                onPermissionRevoked()
                return@post
            }
            if (!isAvailable()) {
                _state.value = SpeechListeningState.UNAVAILABLE
                return@post
            }
            keepRunning = true
            isPausedExternally = false
            isDirectCapture = false
            awaitNextAsCommand = false
            _state.value = SpeechListeningState.STANDBY_WAKE
            beginRecognitionInternal()
        }
    }

    fun startDirectCommandCapture(localeTag: String = lastLocaleTag) {
        mainHandler.post {
            setLanguagePreference(localeTag)
            if (!hasMicPermission()) {
                keepRunning = false
                _state.value = SpeechListeningState.IDLE
                onPermissionRevoked()
                return@post
            }
            if (!isAvailable()) {
                _state.value = SpeechListeningState.UNAVAILABLE
                return@post
            }
            mainHandler.removeCallbacks(restartRunnable)
            isPausedExternally = false
            isDirectCapture = true
            awaitNextAsCommand = true
            _partialText.value = ""
            _state.value = SpeechListeningState.DIRECT_COMMAND
            stopRecognizerInternal()
            beginRecognitionInternal()
        }
    }

    fun pauseTemporarily() {
        mainHandler.post {
            isPausedExternally = true
            mainHandler.removeCallbacks(restartRunnable)
            stopRecognizerInternal()
            _rmsLevel.value = 0f
            _partialText.value = ""
            if (_state.value != SpeechListeningState.UNAVAILABLE) {
                _state.value = SpeechListeningState.PAUSED
            }
        }
    }

    fun resumeIfEnabled(enabled: Boolean) {
        mainHandler.post {
            isPausedExternally = false
            if (!hasMicPermission()) {
                stopAllInternal()
                onPermissionRevoked()
                return@post
            }
            if (enabled && keepRunning) {
                isDirectCapture = false
                _state.value = if (awaitNextAsCommand) {
                    SpeechListeningState.WAKE_ARMED
                } else {
                    SpeechListeningState.STANDBY_WAKE
                }
                scheduleRestart(350L)
            } else if (!enabled) {
                stopAllInternal()
            }
        }
    }

    fun stopAll() {
        mainHandler.post { stopAllInternal() }
    }

    private fun stopAllInternal() {
        keepRunning = false
        isDirectCapture = false
        awaitNextAsCommand = false
        mainHandler.removeCallbacks(restartRunnable)
        stopRecognizerInternal()
        _partialText.value = ""
        _rmsLevel.value = 0f
        if (_state.value != SpeechListeningState.UNAVAILABLE) {
            _state.value = SpeechListeningState.IDLE
        }
    }

    fun destroy() {
        mainHandler.post {
            keepRunning = false
            mainHandler.removeCallbacks(restartRunnable)
            stopRecognizerInternal()
        }
    }

    private fun stopRecognizerInternal() {
        runCatching {
            recognizer?.cancel()
            recognizer?.destroy()
        }
        recognizer = null
    }

    private fun scheduleRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        if (keepRunning && !isPausedExternally && hasMicPermission()) {
            mainHandler.postDelayed(restartRunnable, delayMs)
        }
    }

    private fun beginRecognitionInternal() {
        if (isPausedExternally) return
        if (!hasMicPermission()) {
            stopAllInternal()
            onPermissionRevoked()
            return
        }
        stopRecognizerInternal()
        val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (sr == null) {
            _state.value = SpeechListeningState.UNAVAILABLE
            return
        }
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                _state.value = when {
                    isDirectCapture -> SpeechListeningState.DIRECT_COMMAND
                    awaitNextAsCommand -> SpeechListeningState.WAKE_ARMED
                    else -> SpeechListeningState.STANDBY_WAKE
                }
            }

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {
                val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                _rmsLevel.value = normalized
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                _rmsLevel.value = 0f
            }

            override fun onError(error: Int) {
                _rmsLevel.value = 0f
                EvaLogger.info("SPEECH", "recognizer_error", "code" to error)
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    stopAllInternal()
                    onPermissionRevoked()
                    return
                }
                if (isDirectCapture) {
                    isDirectCapture = false
                    awaitNextAsCommand = false
                    _partialText.value = ""
                    if (keepRunning && !isPausedExternally) {
                        _state.value = SpeechListeningState.STANDBY_WAKE
                        scheduleRestart(600L)
                    } else {
                        _state.value = SpeechListeningState.IDLE
                    }
                    return
                }

                val backoffMs = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 500L
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1_200L
                    else -> 1_500L
                }
                scheduleRestart(backoffMs)
            }

            override fun onResults(results: Bundle?) {
                _rmsLevel.value = 0f
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val spoken = matches?.firstOrNull()?.trim().orEmpty()
                _partialText.value = ""

                if (spoken.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    val normalized = spoken.lowercase()
                    val isDuplicateCallback = normalized == lastFinalTranscript && (now - lastFinalAtMs) < 1_500L
                    if (!isDuplicateCallback) {
                        lastFinalTranscript = normalized
                        lastFinalAtMs = now
                        handleFinalTranscript(spoken)
                    } else {
                        EvaLogger.info("SPEECH", "suppressed_duplicate_callback")
                    }
                }

                if (isDirectCapture) {
                    isDirectCapture = false
                    awaitNextAsCommand = false
                    if (keepRunning && !isPausedExternally) {
                        _state.value = SpeechListeningState.STANDBY_WAKE
                        scheduleRestart(650L)
                    } else {
                        _state.value = SpeechListeningState.IDLE
                    }
                } else {
                    scheduleRestart(450L)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    _partialText.value = partial
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lastLocaleTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lastLocaleTag)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }
        runCatching { sr.startListening(intent) }.onFailure { err ->
            EvaLogger.warn("SPEECH", "start_listening_failed", throwable = err)
            scheduleRestart(1500L)
        }
    }

    private fun handleFinalTranscript(transcript: String) {
        val cleanedNormalized = stripWakeWord(transcript).lowercase().trim()
        if (cleanedNormalized in stopVoiceCommands || transcript.lowercase().trim() in stopVoiceCommands) {
            awaitNextAsCommand = false
            isDirectCapture = false
            onStopVoiceRequested()
            return
        }

        if (isDirectCapture || awaitNextAsCommand) {
            awaitNextAsCommand = false
            isDirectCapture = false
            val cleaned = stripWakeWord(transcript).ifBlank { transcript }
            onCommandCaptured(cleaned)
            return
        }

        val wakeMatch = findWakeWordMatch(transcript)
        if (wakeMatch != null) {
            onWakeTriggered()
            val afterWake = transcript.substring(wakeMatch.range.last + 1)
                .trimStart(',', ' ', '.', '!', '?', ':', '-')
                .trim()
            if (afterWake.isNotEmpty()) {
                if (afterWake.lowercase() in stopVoiceCommands) {
                    onStopVoiceRequested()
                } else {
                    onCommandCaptured(afterWake)
                }
            } else {
                awaitNextAsCommand = true
                _state.value = SpeechListeningState.WAKE_ARMED
            }
        } else {
            onContinuousSpeechLine(transcript)
        }
    }

    private fun findWakeWordMatch(text: String): MatchResult? {
        for (pattern in wakePatterns) {
            val match = pattern.find(text)
            if (match != null) return match
        }
        return null
    }

    private fun stripWakeWord(text: String): String {
        val match = findWakeWordMatch(text) ?: return text
        return text.substring(match.range.last + 1)
            .trimStart(',', ' ', '.', '!', '?', ':', '-')
            .trim()
    }
}
