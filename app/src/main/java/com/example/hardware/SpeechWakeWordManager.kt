package com.example.hardware

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

private const val TAG = "SpeechWakeWord"

enum class SpeechListeningState {
    IDLE,
    STANDBY_WAKE,
    WAKE_ARMED,
    DIRECT_COMMAND,
    PAUSED,
    UNAVAILABLE
}

/**
 * Wraps Android SpeechRecognizer to detect the "Hey Eva" wake word,
 * capture direct voice commands, and stream live transcription for Conversate/Translate modes.
 */
class SpeechWakeWordManager(
    private val context: Context,
    private val onWakeTriggered: () -> Unit,
    private val onCommandCaptured: (String) -> Unit,
    private val onContinuousSpeechLine: (String) -> Unit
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

    private val wakePatterns = listOf(
        Regex("\\b(?:hey|hi|ok|okay|hello)?\\s*e+v+a+\\b", RegexOption.IGNORE_CASE),
        Regex("\\b(?:hey|hi|ok)\\s+a+v+a+\\b", RegexOption.IGNORE_CASE),
        Regex("(?:हे|हाय|ओके)?\\s*ईवा")
    )

    private val restartRunnable = Runnable {
        if (keepRunning && !isPausedExternally) {
            beginRecognitionInternal()
        }
    }

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun startStandby(localeTag: String = Locale.getDefault().toLanguageTag()) {
        mainHandler.post {
            lastLocaleTag = localeTag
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

    fun startDirectCommandCapture() {
        mainHandler.post {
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
            if (_state.value != SpeechListeningState.UNAVAILABLE) {
                _state.value = SpeechListeningState.PAUSED
            }
        }
    }

    fun resumeIfEnabled(enabled: Boolean) {
        mainHandler.post {
            isPausedExternally = false
            if (enabled && keepRunning) {
                isDirectCapture = false
                _state.value = if (awaitNextAsCommand) {
                    SpeechListeningState.WAKE_ARMED
                } else {
                    SpeechListeningState.STANDBY_WAKE
                }
                scheduleRestart(350L)
            } else if (!enabled) {
                stopAll()
            }
        }
    }

    fun stopAll() {
        mainHandler.post {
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
        if (keepRunning && !isPausedExternally) {
            mainHandler.postDelayed(restartRunnable, delayMs)
        }
    }

    private fun beginRecognitionInternal() {
        if (isPausedExternally) return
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
                Log.d(TAG, "SpeechRecognizer error=$error")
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
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 450L
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1_100L
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        keepRunning = false
                        _state.value = SpeechListeningState.IDLE
                        return
                    }
                    else -> 1_400L
                }
                scheduleRestart(backoffMs)
            }

            override fun onResults(results: Bundle?) {
                _rmsLevel.value = 0f
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val spoken = matches?.firstOrNull()?.trim().orEmpty()
                _partialText.value = ""

                if (spoken.isNotEmpty()) {
                    handleFinalTranscript(spoken)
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
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }
        runCatching { sr.startListening(intent) }.onFailure {
            Log.w(TAG, "Failed to start SpeechRecognizer", it)
            scheduleRestart(1500L)
        }
    }

    private fun handleFinalTranscript(transcript: String) {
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
                onCommandCaptured(afterWake)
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
