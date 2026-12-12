package com.example.hardware

import android.content.Context
import android.content.Intent
import android.media.AudioManager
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
 * Always-on hands-free wake-word ("Eva", "ईवा", "Hey Eva", "Ok Eva") and command recognizer
 * built on Android SpeechRecognizer:
 * - Enabled by default for AR smart glasses hands-free operation.
 * - Mutes notification/system beep streams cleanly during silent standby restarts and restores immediately.
 * - Matches wake word in BOTH partial and final results so Eva interrupts speech, plays a soft chime,
 *   shows "Hi, I'm listening", and captures the command for ~6 seconds.
 * - Supports continuous Live Translate capture mode and yields cleanly when Gemini Live Audio holds the mic.
 */
class SpeechWakeWordManager(
    context: Context,
    private val onUserStartedTalking: () -> Unit,
    private val onWakeWordDetected: () -> Unit,
    private val onVoiceQueryCaptured: (String) -> Unit,
    private val onVoiceError: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var speechRecognizer: SpeechRecognizer? = null
    private var isDestroyed = false
    private var wakeWordEnabled = true
    private var isActiveCommandCapture = false
    private var isContinuousTranslateMode = false
    private var isExternalAudioCaptureActive = false
    private var isEvaSpeaking = false
    private var isAppForeground = true
    private var currentLanguage = EvaLanguage.HINGLISH
    private var continuousLocaleTag: String? = null
    private var triedLocaleFallback = false
    private var triedOnlineSttFallback = false
    private var preferOfflineStt = true
    private var consecutiveStandbyErrors = 0
    private var wakeTriggeredInCurrentUtterance = false
    private var beepStreamsMutedByUs = false

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _wakeWordState = MutableStateFlow("STANDBY")
    val wakeWordState: StateFlow<String> = _wakeWordState.asStateFlow()

    private val _micRmsNormalized = MutableStateFlow(0f)
    val micRmsNormalized: StateFlow<Float> = _micRmsNormalized.asStateFlow()

    private val restartStandbyRunnable = Runnable {
        if (!isDestroyed && isAppForeground && !isActiveCommandCapture && !isExternalAudioCaptureActive && !isEvaSpeaking) {
            if (isContinuousTranslateMode) {
                startRecognizerInternal(
                    localeTag = continuousLocaleTag ?: currentLanguage.speechLocaleTag,
                    activeCommand = false,
                    silentStandby = true
                )
            } else if (wakeWordEnabled) {
                startRecognizerInternal(
                    localeTag = currentLanguage.speechLocaleTag,
                    activeCommand = false,
                    silentStandby = true
                )
            }
        }
    }

    private val activeWindowWatchdogRunnable = Runnable {
        if (!isDestroyed && isActiveCommandCapture) {
            EvaLogger.info("SPEECH", "active_command_window_elapsed")
            val partial = _partialTranscript.value.trim()
            isActiveCommandCapture = false
            _isListening.value = false
            _partialTranscript.value = ""
            runCatching { speechRecognizer?.stopListening() }
            if (partial.isNotEmpty()) {
                onVoiceQueryCaptured(partial)
            } else {
                updateWakeState()
                scheduleStandbyRestart(600L)
            }
        }
    }

    private val unmuteBeepStreamsRunnable = Runnable {
        restoreBeepStreamsIfMuted()
    }

    /**
     * Opens the ~6-second active command capture window (triggered by wake word or screen tap).
     */
    fun startPushToTalk(language: EvaLanguage) {
        if (isDestroyed) return
        currentLanguage = language
        triedLocaleFallback = false
        triedOnlineSttFallback = false
        mainHandler.post {
            if (isDestroyed || isExternalAudioCaptureActive) return@post
            mainHandler.removeCallbacks(restartStandbyRunnable)
            mainHandler.removeCallbacks(activeWindowWatchdogRunnable)
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                isActiveCommandCapture = false
                _isListening.value = false
                updateWakeState()
                onVoiceError("Speech recognition unavailable on this device.")
                return@post
            }
            onUserStartedTalking()
            isActiveCommandCapture = true
            wakeTriggeredInCurrentUtterance = false
            _partialTranscript.value = ""
            _isListening.value = true
            _wakeWordState.value = "LISTENING"
            mainHandler.postDelayed(activeWindowWatchdogRunnable, ACTIVE_COMMAND_WINDOW_MS)
            startRecognizerInternal(
                localeTag = language.speechLocaleTag,
                activeCommand = true,
                silentStandby = true
            )
        }
    }

    fun cancelListening() {
        mainHandler.post {
            mainHandler.removeCallbacks(restartStandbyRunnable)
            mainHandler.removeCallbacks(activeWindowWatchdogRunnable)
            isActiveCommandCapture = false
            wakeTriggeredInCurrentUtterance = false
            _isListening.value = false
            _partialTranscript.value = ""
            runCatching { speechRecognizer?.cancel() }
            restoreBeepStreamsIfMuted()
            updateWakeState()
            if ((wakeWordEnabled || isContinuousTranslateMode) && isAppForeground && !isEvaSpeaking && !isExternalAudioCaptureActive) {
                scheduleStandbyRestart(700L)
            }
        }
    }

    fun setWakeWordEnabled(enabled: Boolean, language: EvaLanguage) {
        currentLanguage = language
        mainHandler.post {
            wakeWordEnabled = enabled
            mainHandler.removeCallbacks(restartStandbyRunnable)
            updateWakeState()
            if (enabled || isContinuousTranslateMode) {
                consecutiveStandbyErrors = 0
                if (isAppForeground && !isActiveCommandCapture && !isEvaSpeaking && !isExternalAudioCaptureActive) {
                    scheduleStandbyRestart(350L)
                }
            } else if (!isActiveCommandCapture) {
                _isListening.value = false
                runCatching { speechRecognizer?.cancel() }
                restoreBeepStreamsIfMuted()
            }
        }
    }

    fun setContinuousCaptureMode(enabled: Boolean, localeTag: String? = null) {
        mainHandler.post {
            isContinuousTranslateMode = enabled
            continuousLocaleTag = localeTag
            mainHandler.removeCallbacks(restartStandbyRunnable)
            updateWakeState()
            if (enabled && isAppForeground && !isEvaSpeaking && !isExternalAudioCaptureActive) {
                isActiveCommandCapture = false
                scheduleStandbyRestart(250L)
            } else if (!enabled && !wakeWordEnabled && !isActiveCommandCapture) {
                runCatching { speechRecognizer?.cancel() }
                restoreBeepStreamsIfMuted()
            }
        }
    }

    fun setExternalAudioCaptureActive(active: Boolean) {
        mainHandler.post {
            isExternalAudioCaptureActive = active
            mainHandler.removeCallbacks(restartStandbyRunnable)
            mainHandler.removeCallbacks(activeWindowWatchdogRunnable)
            if (active) {
                isActiveCommandCapture = false
                _isListening.value = false
                _partialTranscript.value = ""
                runCatching { speechRecognizer?.cancel() }
                restoreBeepStreamsIfMuted()
            } else if ((wakeWordEnabled || isContinuousTranslateMode) && isAppForeground && !isEvaSpeaking) {
                scheduleStandbyRestart(500L)
            }
            updateWakeState()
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
                if (!isActiveCommandCapture) {
                    _isListening.value = false
                    runCatching { speechRecognizer?.cancel() }
                    restoreBeepStreamsIfMuted()
                }
            } else if ((wakeWordEnabled || isContinuousTranslateMode) && isAppForeground && !isActiveCommandCapture && !isExternalAudioCaptureActive) {
                scheduleStandbyRestart(450L)
            }
            updateWakeState()
        }
    }

    fun setForeground(foreground: Boolean) {
        mainHandler.post {
            isAppForeground = foreground
            mainHandler.removeCallbacks(restartStandbyRunnable)
            mainHandler.removeCallbacks(activeWindowWatchdogRunnable)
            if (!foreground) {
                isActiveCommandCapture = false
                wakeTriggeredInCurrentUtterance = false
                _isListening.value = false
                _partialTranscript.value = ""
                runCatching { speechRecognizer?.cancel() }
                restoreBeepStreamsIfMuted()
            } else if ((wakeWordEnabled || isContinuousTranslateMode) && !isActiveCommandCapture && !isEvaSpeaking && !isExternalAudioCaptureActive) {
                scheduleStandbyRestart(450L)
            }
            updateWakeState()
        }
    }

    fun destroy() {
        isDestroyed = true
        mainHandler.post {
            mainHandler.removeCallbacks(restartStandbyRunnable)
            mainHandler.removeCallbacks(activeWindowWatchdogRunnable)
            mainHandler.removeCallbacks(unmuteBeepStreamsRunnable)
            isActiveCommandCapture = false
            _isListening.value = false
            _partialTranscript.value = ""
            runCatching {
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
            }
            speechRecognizer = null
            restoreBeepStreamsIfMuted()
            _wakeWordState.value = "OFF"
        }
    }

    private fun updateWakeState() {
        _wakeWordState.value = when {
            isExternalAudioCaptureActive -> "LIVE_AUDIO"
            isActiveCommandCapture -> "LISTENING"
            isContinuousTranslateMode -> "LIVE_TRANSLATE"
            !wakeWordEnabled -> "OFF"
            isEvaSpeaking -> "PAUSED_SPEAKING"
            !isAppForeground -> "BG"
            else -> "STANDBY"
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

    private fun muteBeepStreamsTemporarily() {
        val am = audioManager ?: return
        if (beepStreamsMutedByUs) return
        runCatching {
            am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
            am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_MUTE, 0)
            beepStreamsMutedByUs = true
            mainHandler.removeCallbacks(unmuteBeepStreamsRunnable)
            mainHandler.postDelayed(unmuteBeepStreamsRunnable, 900L)
        }
    }

    private fun restoreBeepStreamsIfMuted() {
        mainHandler.removeCallbacks(unmuteBeepStreamsRunnable)
        if (!beepStreamsMutedByUs) return
        val am = audioManager ?: return
        runCatching {
            am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
            am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0)
        }
        beepStreamsMutedByUs = false
    }

    private fun startRecognizerInternal(
        localeTag: String,
        activeCommand: Boolean,
        silentStandby: Boolean
    ) {
        if (isDestroyed || !isAppForeground || isExternalAudioCaptureActive) return
        val recognizer = ensureRecognizer() ?: run {
            if (activeCommand) {
                isActiveCommandCapture = false
                _isListening.value = false
                updateWakeState()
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
            // Local-first: prefer on-device offline speech recognition; never sends mic audio to Gemini.
            if (preferOfflineStt && !triedOnlineSttFallback) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, if (activeCommand) 1_600L else 1_200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, if (activeCommand) 1_100L else 900L)
        }

        if (silentStandby) {
            muteBeepStreamsTemporarily()
        }

        runCatching {
            recognizer.cancel()
            recognizer.startListening(intent)
            _isListening.value = activeCommand || isContinuousTranslateMode
            updateWakeState()
        }.onFailure { err ->
            EvaLogger.warn("SPEECH", "start_listening_failed", throwable = err)
            restoreBeepStreamsIfMuted()
            isActiveCommandCapture = false
            _isListening.value = false
            updateWakeState()
            if (activeCommand) {
                onVoiceError("Could not start microphone.")
            } else if (wakeWordEnabled || isContinuousTranslateMode) {
                scheduleStandbyRestart(2_000L)
            }
        }
    }

    private fun scheduleStandbyRestart(delayMs: Long) {
        if (isDestroyed || (!wakeWordEnabled && !isContinuousTranslateMode) ||
            !isAppForeground || isActiveCommandCapture || isEvaSpeaking || isExternalAudioCaptureActive
        ) {
            return
        }
        mainHandler.removeCallbacks(restartStandbyRunnable)
        mainHandler.postDelayed(restartStandbyRunnable, delayMs)
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            // Unmute beep streams shortly after Android plays its start tone
            mainHandler.postDelayed(unmuteBeepStreamsRunnable, 220L)
            if (isActiveCommandCapture || isContinuousTranslateMode) {
                _isListening.value = true
            }
        }

        override fun onBeginningOfSpeech() {
            if (isActiveCommandCapture || isContinuousTranslateMode) {
                onUserStartedTalking()
            }
        }

        override fun onRmsChanged(rmsdB: Float) {
            // Normalize Android SpeechRecognizer rmsdB (typically -2..12 dB) into [0f, 1f]
            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            _micRmsNormalized.value = normalized
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            _micRmsNormalized.value = 0f
            if (isActiveCommandCapture) {
                _isListening.value = false
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val snippet = matches.firstOrNull()?.trim().orEmpty()
            if (snippet.isEmpty()) return

            if (isActiveCommandCapture || isContinuousTranslateMode) {
                _partialTranscript.value = snippet
                return
            }

            // Standby wake-word matching on partial results for snappy response!
            val wakeTrailing = extractWakeWordCommand(matches)
            if (wakeTrailing != null && !wakeTriggeredInCurrentUtterance) {
                wakeTriggeredInCurrentUtterance = true
                _wakeWordState.value = "WAKE_TRIGGERED"
                onUserStartedTalking()
                onWakeWordDetected()
                _isListening.value = true
                _partialTranscript.value = wakeTrailing
            } else if (wakeTriggeredInCurrentUtterance && wakeTrailing != null) {
                _partialTranscript.value = wakeTrailing
            }
        }

        override fun onResults(results: Bundle?) {
            mainHandler.removeCallbacks(activeWindowWatchdogRunnable)
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val best = matches.firstOrNull()?.trim().orEmpty()
            val wasActive = isActiveCommandCapture
            val hadWakePartial = wakeTriggeredInCurrentUtterance
            isActiveCommandCapture = false
            wakeTriggeredInCurrentUtterance = false
            _isListening.value = false
            _partialTranscript.value = ""
            consecutiveStandbyErrors = 0

            if (wasActive || isContinuousTranslateMode) {
                if (best.isNotEmpty()) {
                    // Strip leading wake word if user repeated it inside active capture window
                    val cleaned = extractWakeWordCommand(matches)?.takeIf { it.isNotBlank() } ?: best
                    onVoiceQueryCaptured(cleaned)
                }
                updateWakeState()
                if ((wakeWordEnabled || isContinuousTranslateMode) && isAppForeground && !isEvaSpeaking && !isExternalAudioCaptureActive) {
                    scheduleStandbyRestart(650L)
                }
                return
            }

            // Standby wake-word mode
            val wakeMatch = extractWakeWordCommand(matches)
            if (wakeMatch != null) {
                if (!hadWakePartial) {
                    onUserStartedTalking()
                    onWakeWordDetected()
                }
                if (wakeMatch.isNotBlank()) {
                    onVoiceQueryCaptured(wakeMatch)
                    updateWakeState()
                    if (wakeWordEnabled && isAppForeground && !isEvaSpeaking && !isExternalAudioCaptureActive) {
                        scheduleStandbyRestart(900L)
                    }
                    return
                } else {
                    // Wearer said "Eva" / "Hey Eva" -> open 6-second active command capture window
                    startPushToTalk(currentLanguage)
                    return
                }
            } else if (hadWakePartial) {
                // Partial matched "Eva" but final didn't include trailing command -> open 6s command window
                startPushToTalk(currentLanguage)
                return
            }

            updateWakeState()
            if (wakeWordEnabled && isAppForeground && !isEvaSpeaking && !isExternalAudioCaptureActive) {
                scheduleStandbyRestart(450L)
            }
        }

        override fun onError(error: Int) {
            mainHandler.removeCallbacks(activeWindowWatchdogRunnable)
            val wasActive = isActiveCommandCapture
            val hadWakePartial = wakeTriggeredInCurrentUtterance
            wakeTriggeredInCurrentUtterance = false
            _isListening.value = false
            _partialTranscript.value = ""
            _micRmsNormalized.value = 0f

            // If device lacks offline speech pack for active capture, retry once with standard Android STT
            if (wasActive && preferOfflineStt && !triedOnlineSttFallback &&
                (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_NETWORK)
            ) {
                triedOnlineSttFallback = true
                EvaLogger.info("SPEECH", "offline_pack_missing_retry_standard_stt", "error" to error)
                mainHandler.postDelayed(activeWindowWatchdogRunnable, ACTIVE_COMMAND_WINDOW_MS)
                startRecognizerInternal(localeTag = currentLanguage.speechLocaleTag, activeCommand = true, silentStandby = true)
                return
            }

            if (wasActive && !triedLocaleFallback && currentLanguage.speechLocaleTag == "hi-IN" &&
                (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
            ) {
                triedLocaleFallback = true
                EvaLogger.info("SPEECH", "fallback_to_en_in", "error" to error)
                mainHandler.postDelayed(activeWindowWatchdogRunnable, ACTIVE_COMMAND_WINDOW_MS)
                startRecognizerInternal(localeTag = "en-IN", activeCommand = true, silentStandby = true)
                return
            }

            isActiveCommandCapture = false

            // If wake word triggered in partial results right before silence timeout, open 6s command capture!
            if (!wasActive && hadWakePartial &&
                (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
            ) {
                startPushToTalk(currentLanguage)
                return
            }

            updateWakeState()

            if (wasActive) {
                if (error != SpeechRecognizer.ERROR_NO_MATCH &&
                    error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT &&
                    error != SpeechRecognizer.ERROR_CLIENT
                ) {
                    EvaLogger.warn("SPEECH", "active_error", "code" to error)
                    onVoiceError(mapErrorCode(error))
                }
                if ((wakeWordEnabled || isContinuousTranslateMode) && isAppForeground && !isEvaSpeaking && !isExternalAudioCaptureActive) {
                    scheduleStandbyRestart(700L)
                }
            } else if ((wakeWordEnabled || isContinuousTranslateMode) && isAppForeground && !isEvaSpeaking && !isExternalAudioCaptureActive) {
                consecutiveStandbyErrors = (consecutiveStandbyErrors + 1).coerceAtMost(6)
                val backoff = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 450L
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 900L
                    else -> 1_200L * consecutiveStandbyErrors
                }
                scheduleStandbyRestart(backoff)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    companion object {
        const val ACTIVE_COMMAND_WINDOW_MS = 6_000L

        private val WAKE_WORD_REGEX = Regex(
            pattern = "(?iu)(?:^|[\\s,?!।])(?:hey|hi|ok|okay|hello|हे|हाय|ओके)?\\s*(?:eva|eeva|iva|eava|alice|alis|alise|ईवा|एवा|इवा|एलिस|ऐलिस)(?=$|[\\s,?!।])[,\\s]*",
            options = setOf(RegexOption.IGNORE_CASE)
        )

        /**
         * Returns the trailing command if a wake word ("eva", "alice", "ईवा", "एलिस", "hey eva", "hey alice")
         * was spoken (or empty string if only the wake word was heard), or null if no wake word appeared.
         */
        fun extractWakeWordCommand(candidates: List<String>): String? {
            for (candidate in candidates) {
                val match = WAKE_WORD_REGEX.find(candidate) ?: continue
                return candidate.substring(match.range.last + 1).trim()
            }
            return null
        }

        data class OfflineSttCapability(
            val recognizerAvailable: Boolean,
            val onDeviceAvailable: Boolean,
            val detail: String
        )

        fun inspectOfflineSttCapability(context: Context): OfflineSttCapability {
            val standardAvailable = runCatching {
                SpeechRecognizer.isRecognitionAvailable(context.applicationContext)
            }.getOrDefault(false)
            val onDeviceAvailable = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                runCatching {
                    SpeechRecognizer.isOnDeviceRecognitionAvailable(context.applicationContext)
                }.getOrDefault(false)
            } else {
                false
            }
            val detail = when {
                onDeviceAvailable -> "On-device offline STT supported (EXTRA_PREFER_OFFLINE enabled)"
                standardAvailable -> "Android SpeechRecognizer available (EXTRA_PREFER_OFFLINE requested; install Hindi/English offline packs in Android Settings for full offline STT)"
                else -> "Android SpeechRecognizer service unavailable on this device"
            }
            return OfflineSttCapability(
                recognizerAvailable = standardAvailable,
                onDeviceAvailable = onDeviceAvailable,
                detail = detail
            )
        }

        private fun mapErrorCode(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission needed."
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Offline speech pack missing or network unavailable."
            SpeechRecognizer.ERROR_AUDIO -> "Audio recording issue."
            else -> "Couldn't hear that clearly."
        }
    }
}
