package com.example.hardware

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.example.ai.EvaLanguage
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Voice input manager built on Android SpeechRecognizer.
 * - Default mode: reliable Tap-to-Talk (push-to-talk) in hi-IN with automatic en-IN fallback.
 * - Optional mode: passive "Hey Eva" wake-word standby (disabled by default).
 * - Fires [onUserStartedTalking] the moment speech starts so Eva immediately stops speaking.
 */
class SpeechWakeWordManager(
    context: Context,
    private val onUserStartedTalking: () -> Unit,
    private val onVoiceQueryCaptured: (String) -> Unit,
    private val onVoiceError: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var speechRecognizer: SpeechRecognizer? = null
    private var isDestroyed = false
    private var wakeWordEnabled = false
    private var isPushToTalkActive = false
    private var isEvaSpeaking = false
    private var isAppForeground = true
    private var currentLanguage = EvaLanguage.HINGLISH
    private var triedLocaleFallback = false
    private var consecutiveStandbyErrors = 0

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val restartStandbyRunnable = Runnable {
        if (!isDestroyed && isAppForeground && wakeWordEnabled && !isPushToTalkActive && !isEvaSpeaking) {
            startRecognizerInternal(
                localeTag = currentLanguage.speechLocaleTag,
                forPushToTalk = false
            )
        }
    }

    private val pushToTalkWatchdogRunnable = Runnable {
        if (!isDestroyed && isPushToTalkActive) {
            EvaLogger.warn("SPEECH", "ptt_watchdog_reset")
            isPushToTalkActive = false
            _isListening.value = false
            _partialTranscript.value = ""
            runCatching { speechRecognizer?.cancel() }
        }
    }

    fun startPushToTalk(language: EvaLanguage) {
        if (isDestroyed) return
        currentLanguage = language
        triedLocaleFallback = false
        mainHandler.post {
            if (isDestroyed) return@post
            mainHandler.removeCallbacks(restartStandbyRunnable)
            mainHandler.removeCallbacks(pushToTalkWatchdogRunnable)
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                isPushToTalkActive = false
                _isListening.value = false
                onVoiceError("Speech recognition unavailable on this device.")
                return@post
            }
            onUserStartedTalking()
            isPushToTalkActive = true
            _partialTranscript.value = ""
            mainHandler.postDelayed(pushToTalkWatchdogRunnable, 8_000L)
            startRecognizerInternal(localeTag = language.speechLocaleTag, forPushToTalk = true)
        }
    }

    fun cancelListening() {
        mainHandler.post {
            mainHandler.removeCallbacks(restartStandbyRunnable)
            mainHandler.removeCallbacks(pushToTalkWatchdogRunnable)
            isPushToTalkActive = false
            _isListening.value = false
            _partialTranscript.value = ""
            runCatching { speechRecognizer?.cancel() }
            if (wakeWordEnabled && isAppForeground && !isEvaSpeaking) {
                scheduleStandbyRestart(900L)
            }
        }
    }

    fun setWakeWordEnabled(enabled: Boolean, language: EvaLanguage) {
        currentLanguage = language
        mainHandler.post {
            wakeWordEnabled = enabled
            mainHandler.removeCallbacks(restartStandbyRunnable)
            if (enabled) {
                consecutiveStandbyErrors = 0
                if (isAppForeground && !isPushToTalkActive && !isEvaSpeaking) {
                    scheduleStandbyRestart(500L)
                }
            } else if (!isPushToTalkActive) {
                _isListening.value = false
                runCatching { speechRecognizer?.cancel() }
            }
        }
    }

    fun setLanguage(language: EvaLanguage) {
        currentLanguage = language
    }

    fun setEvaSpeaking(speaking: Boolean) {
        mainHandler.post {
            isEvaSpeaking = speaking
            if (speaking) {
                mainHandler.removeCallbacks(restartStandbyRunnable)
                if (!isPushToTalkActive) {
                    _isListening.value = false
                    runCatching { speechRecognizer?.cancel() }
                }
            } else if (wakeWordEnabled && isAppForeground && !isPushToTalkActive) {
                scheduleStandbyRestart(700L)
            }
        }
    }

    fun setForeground(foreground: Boolean) {
        mainHandler.post {
            isAppForeground = foreground
            mainHandler.removeCallbacks(restartStandbyRunnable)
            mainHandler.removeCallbacks(pushToTalkWatchdogRunnable)
            if (!foreground) {
                isPushToTalkActive = false
                _isListening.value = false
                _partialTranscript.value = ""
                runCatching { speechRecognizer?.cancel() }
            } else if (wakeWordEnabled && !isPushToTalkActive && !isEvaSpeaking) {
                scheduleStandbyRestart(600L)
            }
        }
    }

    fun destroy() {
        isDestroyed = true
        mainHandler.post {
            mainHandler.removeCallbacks(restartStandbyRunnable)
            mainHandler.removeCallbacks(pushToTalkWatchdogRunnable)
            isPushToTalkActive = false
            _isListening.value = false
            _partialTranscript.value = ""
            runCatching {
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
            }
            speechRecognizer = null
        }
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        if (speechRecognizer == null && SpeechRecognizer.isRecognitionAvailable(appContext)) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(appContext).apply {
                setRecognitionListener(recognitionListener)
            }
        }
        return speechRecognizer
    }

    private fun startRecognizerInternal(localeTag: String, forPushToTalk: Boolean) {
        if (isDestroyed || !isAppForeground) return
        val recognizer = ensureRecognizer() ?: run {
            if (forPushToTalk) {
                isPushToTalkActive = false
                _isListening.value = false
                onVoiceError("Voice input unavailable.")
            }
            return
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, localeTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            if (forPushToTalk) {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_100L)
            }
        }

        runCatching {
            recognizer.cancel()
            recognizer.startListening(intent)
            _isListening.value = forPushToTalk
        }.onFailure { err ->
            EvaLogger.warn("SPEECH", "start_listening_failed", throwable = err)
            isPushToTalkActive = false
            _isListening.value = false
            if (forPushToTalk) {
                onVoiceError("Could not start microphone.")
            } else if (wakeWordEnabled) {
                scheduleStandbyRestart(2_500L)
            }
        }
    }

    private fun scheduleStandbyRestart(delayMs: Long) {
        if (isDestroyed || !wakeWordEnabled || !isAppForeground || isPushToTalkActive || isEvaSpeaking) return
        mainHandler.removeCallbacks(restartStandbyRunnable)
        mainHandler.postDelayed(restartStandbyRunnable, delayMs)
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (isPushToTalkActive) {
                _isListening.value = true
            }
        }

        override fun onBeginningOfSpeech() {
            if (isPushToTalkActive) {
                onUserStartedTalking()
            }
        }

        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            if (isPushToTalkActive) {
                _isListening.value = false
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val snippet = matches?.firstOrNull()?.trim().orEmpty()
            if (snippet.isNotEmpty() && isPushToTalkActive) {
                _partialTranscript.value = snippet
            }
        }

        override fun onResults(results: Bundle?) {
            mainHandler.removeCallbacks(pushToTalkWatchdogRunnable)
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val best = matches.firstOrNull()?.trim().orEmpty()
            val wasPtt = isPushToTalkActive
            isPushToTalkActive = false
            _isListening.value = false
            _partialTranscript.value = ""
            consecutiveStandbyErrors = 0

            if (wasPtt) {
                if (best.isNotEmpty()) {
                    onVoiceQueryCaptured(best)
                }
                if (wakeWordEnabled && isAppForeground && !isEvaSpeaking) {
                    scheduleStandbyRestart(1_200L)
                }
                return
            }

            // Standby wake-word mode
            val wakeMatch = extractWakeWordCommand(matches)
            if (wakeMatch != null) {
                onUserStartedTalking()
                if (wakeMatch.isNotBlank()) {
                    onVoiceQueryCaptured(wakeMatch)
                } else {
                    // User only said "Hey Eva" — open active listening for the actual question
                    startPushToTalk(currentLanguage)
                    return
                }
            }

            if (wakeWordEnabled && isAppForeground && !isEvaSpeaking) {
                scheduleStandbyRestart(1_000L)
            }
        }

        override fun onError(error: Int) {
            mainHandler.removeCallbacks(pushToTalkWatchdogRunnable)
            val wasPtt = isPushToTalkActive
            _isListening.value = false
            _partialTranscript.value = ""

            // Fallback from hi-IN to en-IN once if language pack/recognition failed in PTT mode
            if (wasPtt && !triedLocaleFallback && currentLanguage.speechLocaleTag == "hi-IN" &&
                (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                    error == SpeechRecognizer.ERROR_NO_MATCH)
            ) {
                if (error != SpeechRecognizer.ERROR_NO_MATCH) {
                    triedLocaleFallback = true
                    EvaLogger.info("SPEECH", "fallback_to_en_in", "error" to error)
                    mainHandler.postDelayed(pushToTalkWatchdogRunnable, 8_000L)
                    startRecognizerInternal(localeTag = "en-IN", forPushToTalk = true)
                    return
                }
            }

            isPushToTalkActive = false

            if (wasPtt) {
                if (error != SpeechRecognizer.ERROR_NO_MATCH &&
                    error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT &&
                    error != SpeechRecognizer.ERROR_CLIENT
                ) {
                    EvaLogger.warn("SPEECH", "ptt_error", "code" to error)
                    onVoiceError(mapErrorCode(error))
                }
                if (wakeWordEnabled && isAppForeground && !isEvaSpeaking) {
                    scheduleStandbyRestart(1_200L)
                }
            } else if (wakeWordEnabled && isAppForeground && !isEvaSpeaking) {
                consecutiveStandbyErrors = (consecutiveStandbyErrors + 1).coerceAtMost(6)
                val backoff = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 900L
                    else -> 1_500L * consecutiveStandbyErrors
                }
                scheduleStandbyRestart(backoff)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    companion object {
        private val WAKE_WORD_REGEX = Regex(
            pattern = "(?iu)(?:^|[\\s,?!।])(?:hey|hi|ok|okay|hello|हे|हाय)?\\s*(?:eva|eeva|iva|ईवा|एवा)(?=$|[\\s,?!।])[,\\s]*",
            options = setOf(RegexOption.IGNORE_CASE)
        )

        /**
         * Returns the trailing question if a wake word was spoken (or empty string if only "Hey Eva" was heard),
         * or null if no wake word appeared in any hypothesis.
         */
        fun extractWakeWordCommand(candidates: List<String>): String? {
            for (candidate in candidates) {
                val match = WAKE_WORD_REGEX.find(candidate) ?: continue
                return candidate.substring(match.range.last + 1).trim()
            }
            return null
        }

        private fun mapErrorCode(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission needed."
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error while listening."
            SpeechRecognizer.ERROR_AUDIO -> "Audio recording issue."
            else -> "Couldn't hear that clearly."
        }
    }
}
