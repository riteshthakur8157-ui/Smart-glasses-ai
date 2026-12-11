package com.example.hardware

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

private const val TAG = "EvaTtsManager"

class EvaTtsManager(
    context: Context,
    private val onSpeakingStateChanged: (Boolean) -> Unit
) {
    private var tts: TextToSpeech? = null
    private var isReady = false

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            isReady = status == TextToSpeech.SUCCESS
            if (isReady) {
                tts?.language = Locale.getDefault()
                tts?.setSpeechRate(1.05f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        _isSpeaking.value = true
                        onSpeakingStateChanged(true)
                    }

                    override fun onDone(utteranceId: String?) {
                        _isSpeaking.value = false
                        onSpeakingStateChanged(false)
                    }

                    @Deprecated("Deprecated in Android API")
                    override fun onError(utteranceId: String?) {
                        _isSpeaking.value = false
                        onSpeakingStateChanged(false)
                    }
                })
            } else {
                Log.w(TAG, "TextToSpeech initialization failed with status=$status")
            }
        }
    }

    fun speak(text: String, preferredLanguageTag: String = "auto") {
        if (!isReady || text.isBlank()) return
        val hasDevanagari = text.any { it in '\u0900'..'\u097F' }
        val desiredLocale = when {
            hasDevanagari || preferredLanguageTag.equals("hi-IN", ignoreCase = true) ->
                Locale.forLanguageTag("hi-IN")
            preferredLanguageTag.equals("en-IN", ignoreCase = true) ->
                Locale.forLanguageTag("en-IN")
            preferredLanguageTag.equals("en-US", ignoreCase = true) ->
                Locale.US
            else -> Locale.getDefault()
        }
        runCatching {
            tts?.language = desiredLocale
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
        }.onFailure {
            Log.w(TAG, "TTS speak failed", it)
            _isSpeaking.value = false
            onSpeakingStateChanged(false)
        }
    }

    fun stop() {
        runCatching { tts?.stop() }
        _isSpeaking.value = false
        onSpeakingStateChanged(false)
    }

    fun shutdown() {
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        isReady = false
        _isSpeaking.value = false
    }
}
