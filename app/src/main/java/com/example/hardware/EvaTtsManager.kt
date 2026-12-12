package com.example.hardware

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.example.ai.EvaLanguage
import com.example.ai.EvaResponseParser
import com.example.diagnostics.EvaLogger
import com.example.vision.ModelSelfTestResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.sin

data class LocalVoiceInfo(
    val name: String,
    val displayLabel: String,
    val localeTag: String,
    val isOffline: Boolean,
    val quality: Int
)

data class LocalTtsHealth(
    val isInitialized: Boolean = false,
    val offlineVoiceCount: Int = 0,
    val hasOfflineHindi: Boolean = false,
    val hasOfflineEnglish: Boolean = false,
    val activeVoiceName: String = "System Default",
    val statusDetail: String = "Initializing offline TTS..."
)

/**
 * Local-First Natural Speech & Low-Latency Audio Output Manager for Eva Smart Glasses.
 *
 * LOCAL-FIRST POLICY:
 * - ALL ordinary spoken responses use Android on-device offline [TextToSpeech] FIRST (0 Gemini TTS API calls!).
 * - Automatically detects installed offline Hindi (`hi-IN`) and English (`en-IN`/`en-US`) voices,
 *   never promising a natural Hindi voice unless one is genuinely installed offline.
 * - Supports user voice selection, speech speed (0.65x..1.6x), and pitch (0.7x..1.4x).
 * - Synthesizes crisp local wake chime, ack blip, and safety alert tone directly in PCM.
 * - Preserves low-latency 24 kHz PCM AudioTrack streaming for optional Gemini Live Audio sessions.
 */
class EvaTtsManager(
    context: Context,
    @Suppress("unused")
    private val synthesizeGeminiPcm: (suspend (String) -> Result<ByteArray>)? = null
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _availableOfflineVoices = MutableStateFlow<List<LocalVoiceInfo>>(emptyList())
    val availableOfflineVoices: StateFlow<List<LocalVoiceInfo>> = _availableOfflineVoices.asStateFlow()

    private val _offlineVoiceHealth = MutableStateFlow(LocalTtsHealth())
    val offlineVoiceHealth: StateFlow<LocalTtsHealth> = _offlineVoiceHealth.asStateFlow()

    private val speechGeneration = AtomicLong(0L)

    @Volatile
    private var activeSpeakJob: Job? = null

    @Volatile
    private var activeAudioTrack: AudioTrack? = null
    private val audioTrackLock = Any()

    // Dedicated low-latency AudioTrack for optional real-time Gemini Live Audio playback
    private val liveTrackLock = Any()
    @Volatile
    private var liveAudioTrack: AudioTrack? = null

    @Volatile
    private var androidTts: TextToSpeech? = null

    @Volatile
    private var androidTtsReady: Boolean = false

    @Volatile
    private var isShutDown: Boolean = false

    @Volatile
    private var preferredVoiceName: String? = null

    @Volatile
    private var speechRate: Float = 0.97f

    @Volatile
    private var speechPitch: Float = 1.0f

    init {
        initOfflineTts()
    }

    fun updateVoiceSettings(voiceName: String?, rate: Float, pitch: Float) {
        preferredVoiceName = voiceName?.takeIf { it.isNotBlank() }
        speechRate = rate.coerceIn(0.65f, 1.6f)
        speechPitch = pitch.coerceIn(0.7f, 1.4f)
        if (androidTtsReady) {
            configureOfflineVoice(EvaLanguage.HINGLISH)
            refreshOfflineVoices()
        }
    }

    fun refreshOfflineVoices() {
        val tts = androidTts
        if (!androidTtsReady || tts == null) return
        runCatching {
            val allVoices = tts.voices.orEmpty()
            val offline = allVoices
                .filter { !it.isNetworkConnectionRequired }
                .filter { v ->
                    val lang = v.locale.language.lowercase(Locale.ROOT)
                    lang == "hi" || lang == "en"
                }
                .sortedWith(
                    compareByDescending<Voice> { it.locale.language.equals("hi", true) }
                        .thenByDescending { it.locale.country.equals("IN", true) }
                        .thenByDescending { it.quality }
                        .thenBy { it.name }
                )

            val infos = offline.take(16).map { v ->
                val region = v.locale.toLanguageTag()
                val shortId = v.name.substringAfterLast('#').substringAfterLast('-').take(12)
                LocalVoiceInfo(
                    name = v.name,
                    displayLabel = "${v.locale.displayLanguage} ($region) · $shortId",
                    localeTag = region,
                    isOffline = !v.isNetworkConnectionRequired,
                    quality = v.quality
                )
            }

            val hasHi = offline.any { it.locale.language.equals("hi", ignoreCase = true) }
            val hasEn = offline.any { it.locale.language.equals("en", ignoreCase = true) }
            val currentName = tts.voice?.name ?: preferredVoiceName ?: "Default"

            val status = when {
                hasHi && hasEn -> "Offline Hindi & English TTS ready (${offline.size} local voices)"
                hasEn -> "Offline English TTS ready; install Hindi voice data in Android TTS Settings for local Hindi"
                hasHi -> "Offline Hindi TTS ready (${offline.size} local voices)"
                else -> "Android TTS initialized; no offline hi/en voices detected — install local voice data in Android Settings"
            }

            _availableOfflineVoices.value = infos
            _offlineVoiceHealth.value = LocalTtsHealth(
                isInitialized = true,
                offlineVoiceCount = offline.size,
                hasOfflineHindi = hasHi,
                hasOfflineEnglish = hasEn,
                activeVoiceName = currentName,
                statusDetail = status
            )
        }
    }

    fun runSelfTest(): ModelSelfTestResult {
        val started = SystemClock.elapsedRealtime()
        refreshOfflineVoices()
        val health = _offlineVoiceHealth.value
        val latency = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
        return ModelSelfTestResult(
            passed = health.isInitialized,
            latencyMs = latency,
            detail = health.statusDetail
        )
    }

    /**
     * Speaks ONLY clean natural speech using LOCAL Android offline TextToSpeech FIRST (zero Gemini API calls).
     * Interrupts any currently playing utterance immediately.
     */
    fun speak(
        text: String,
        language: EvaLanguage = EvaLanguage.HINGLISH,
        playAlertToneFirst: Boolean = false,
        onComplete: (() -> Unit)? = null
    ) {
        if (isShutDown) return
        val cleaned = EvaResponseParser.sanitizeSpeech(text)
        if (cleaned.isEmpty()) {
            onComplete?.invoke()
            return
        }

        val generation = stopInternal()
        val sentences = splitIntoSentences(cleaned)
        if (sentences.isEmpty()) {
            onComplete?.invoke()
            return
        }

        _isSpeaking.value = true
        activeSpeakJob = scope.launch {
            try {
                if (playAlertToneFirst && isGenerationActive(generation)) {
                    playPcmBlocking(generateSafetyAlertChimePcm(), generation)
                }

                for (sentence in sentences) {
                    if (!isActive || !isGenerationActive(generation)) break
                    speakWithLocalAndroidTts(sentence, language, generation)
                }
            } catch (_: CancellationException) {
                // Expected when interrupted by user speech or newer response
            } catch (err: Throwable) {
                EvaLogger.warn("TTS", "local_speak_pipeline_failed", throwable = err)
            } finally {
                if (isGenerationActive(generation)) {
                    _isSpeaking.value = false
                    onComplete?.invoke()
                }
            }
        }
    }

    fun playWakeChime() {
        if (isShutDown) return
        val gen = speechGeneration.get()
        scope.launch {
            playPcmBlocking(generateWakeChimePcm(), gen)
        }
    }

    fun playCommandAckChime() {
        if (isShutDown) return
        val gen = speechGeneration.get()
        scope.launch {
            playPcmBlocking(generateCommandAckChimePcm(), gen)
        }
    }

    fun playSafetyAlertTone() {
        if (isShutDown) return
        val gen = speechGeneration.get()
        scope.launch {
            playPcmBlocking(generateSafetyAlertChimePcm(), gen)
        }
    }

    fun enqueueLivePcmChunk(pcm24kMono: ByteArray) {
        if (isShutDown || pcm24kMono.isEmpty()) return
        synchronized(liveTrackLock) {
            val track = ensureLiveAudioTrackLocked() ?: return
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                runCatching { track.play() }
            }
            _isSpeaking.value = true
            runCatching {
                track.write(pcm24kMono, 0, pcm24kMono.size, AudioTrack.WRITE_BLOCKING)
            }
        }
    }

    fun flushLiveAudioStream() {
        synchronized(liveTrackLock) {
            liveAudioTrack?.let { track ->
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                    }
                    track.flush()
                }
            }
        }
        _isSpeaking.value = false
    }

    fun stopLiveAudioStream() {
        synchronized(liveTrackLock) {
            liveAudioTrack?.let { track ->
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                        track.flush()
                        track.stop()
                    }
                    track.release()
                }
            }
            liveAudioTrack = null
        }
        _isSpeaking.value = false
    }

    fun stop() {
        stopInternal()
        flushLiveAudioStream()
        _isSpeaking.value = false
    }

    fun shutdown() {
        isShutDown = true
        stopInternal()
        stopLiveAudioStream()
        _isSpeaking.value = false
        scope.cancel()
        runCatching {
            androidTts?.stop()
            androidTts?.shutdown()
        }
        androidTts = null
        androidTtsReady = false
    }

    private fun ensureLiveAudioTrackLocked(): AudioTrack? {
        liveAudioTrack?.let { existing ->
            if (existing.state == AudioTrack.STATE_INITIALIZED) return existing
        }
        val minBuf = runCatching {
            AudioTrack.getMinBufferSize(
                GEMINI_PCM_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
        }.getOrDefault(-1)
        if (minBuf <= 0) return null

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(GEMINI_PCM_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, WRITE_CHUNK_BYTES))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return null

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            return null
        }
        liveAudioTrack = track
        return track
    }

    private fun stopInternal(): Long {
        val nextGen = speechGeneration.incrementAndGet()
        activeSpeakJob?.cancel()
        activeSpeakJob = null
        synchronized(audioTrackLock) {
            activeAudioTrack?.let { track ->
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                        track.flush()
                        track.stop()
                    }
                    track.release()
                }
            }
            activeAudioTrack = null
        }
        runCatching { androidTts?.stop() }
        return nextGen
    }

    private fun isGenerationActive(generation: Long): Boolean =
        !isShutDown && speechGeneration.get() == generation

    private suspend fun playPcmBlocking(pcmBytes: ByteArray, generation: Long): Boolean =
        withContext(Dispatchers.IO) {
            if (!isGenerationActive(generation) || pcmBytes.isEmpty()) return@withContext false

            val minBuf = runCatching {
                AudioTrack.getMinBufferSize(
                    GEMINI_PCM_SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
            }.getOrDefault(-1)

            if (minBuf <= 0) return@withContext false

            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(GEMINI_PCM_SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(minBuf * 2, WRITE_CHUNK_BYTES))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull() ?: return@withContext false

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { track.release() }
                return@withContext false
            }

            synchronized(audioTrackLock) {
                if (!isGenerationActive(generation)) {
                    runCatching { track.release() }
                    return@withContext false
                }
                activeAudioTrack = track
            }

            try {
                track.play()
                var offset = 0
                while (offset < pcmBytes.size && isGenerationActive(generation)) {
                    val count = minOf(WRITE_CHUNK_BYTES, pcmBytes.size - offset)
                    val written = track.write(pcmBytes, offset, count, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    offset += written
                }
                true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                false
            } finally {
                synchronized(audioTrackLock) {
                    if (activeAudioTrack === track) activeAudioTrack = null
                }
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
                    track.release()
                }
            }
        }

    private fun initOfflineTts() {
        runCatching {
            androidTts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS && !isShutDown) {
                    androidTtsReady = true
                    configureOfflineVoice(EvaLanguage.HINGLISH)
                    refreshOfflineVoices()
                } else {
                    androidTtsReady = false
                    _offlineVoiceHealth.value = LocalTtsHealth(
                        isInitialized = false,
                        statusDetail = "Android TTS engine unavailable (status=$status)"
                    )
                }
            }
        }.onFailure { err ->
            EvaLogger.warn("TTS", "android_tts_init_failed", throwable = err)
            androidTtsReady = false
            _offlineVoiceHealth.value = LocalTtsHealth(
                isInitialized = false,
                statusDetail = "TTS init error: ${err.message ?: err::class.java.simpleName}"
            )
        }
    }

    private fun configureOfflineVoice(language: EvaLanguage) {
        val tts = androidTts ?: return
        val preferHindi = language == EvaLanguage.HINDI || language == EvaLanguage.HINGLISH
        val targetLocale = if (preferHindi) Locale.forLanguageTag("hi-IN") else Locale.forLanguageTag("en-IN")

        runCatching {
            tts.setSpeechRate(speechRate)
            tts.setPitch(speechPitch)

            val allVoices = tts.voices
            val explicit = preferredVoiceName?.let { wanted ->
                allVoices?.firstOrNull { it.name == wanted && !it.isNetworkConnectionRequired }
            }
            val chosen = explicit ?: selectBestOfflineVoice(allVoices, targetLocale)
            if (chosen != null) {
                tts.voice = chosen
            } else {
                val res = tts.setLanguage(targetLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.forLanguageTag("en-IN"))
                }
            }
        }
    }

    private suspend fun speakWithLocalAndroidTts(
        sentence: String,
        language: EvaLanguage,
        generation: Long
    ) {
        val tts = androidTts
        if (!androidTtsReady || tts == null || !isGenerationActive(generation)) return

        val effectiveLanguage = if (containsDevanagari(sentence)) EvaLanguage.HINDI else language
        configureOfflineVoice(effectiveLanguage)

        val utteranceId = "eva_local_${UUID.randomUUID()}"
        suspendCancellableCoroutine<Unit> { cont ->
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit
                override fun onDone(id: String?) {
                    if (id == utteranceId && cont.isActive) cont.resume(Unit)
                }
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) {
                    if (id == utteranceId && cont.isActive) cont.resume(Unit)
                }
                override fun onError(id: String?, errorCode: Int) {
                    if (id == utteranceId && cont.isActive) cont.resume(Unit)
                }
            })

            cont.invokeOnCancellation {
                runCatching { tts.stop() }
            }

            val queued = runCatching {
                tts.speak(sentence, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            }.getOrDefault(TextToSpeech.ERROR)

            if (queued != TextToSpeech.SUCCESS && cont.isActive) {
                cont.resume(Unit)
            }
        }
    }

    companion object {
        const val GEMINI_PCM_SAMPLE_RATE = 24_000
        private const val WRITE_CHUNK_BYTES = 4096

        fun splitIntoSentences(text: String): List<String> {
            val cleaned = EvaResponseParser.sanitizeSpeech(text)
            if (cleaned.isEmpty()) return emptyList()
            val rawParts = cleaned.split(Regex("(?<=[.!?।])\\s+"))
            val result = ArrayList<String>(rawParts.size)
            for (part in rawParts) {
                val trimmed = part.trim()
                if (trimmed.isNotEmpty()) {
                    result.add(trimmed)
                }
            }
            return result
        }

        fun normalizeCacheKey(sentence: String): String =
            sentence.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

        fun containsDevanagari(text: String): Boolean =
            text.any { ch -> ch in '\u0900'..'\u097F' }

        fun selectBestOfflineVoice(voices: Set<Voice>?, preferredLocale: Locale): Voice? {
            if (voices.isNullOrEmpty()) return null
            val offlineVoices = voices.filter { !it.isNetworkConnectionRequired }
            if (offlineVoices.isEmpty()) return null

            val lang = preferredLocale.language.lowercase(Locale.ROOT)
            val country = preferredLocale.country.lowercase(Locale.ROOT)

            val exactRegion = offlineVoices.filter {
                it.locale.language.equals(lang, ignoreCase = true) &&
                    it.locale.country.equals(country, ignoreCase = true)
            }
            val sameLang = offlineVoices.filter {
                it.locale.language.equals(lang, ignoreCase = true)
            }
            val indianEnglish = offlineVoices.filter {
                it.locale.language.equals("en", ignoreCase = true) &&
                    it.locale.country.equals("IN", ignoreCase = true)
            }

            val pool = when {
                exactRegion.isNotEmpty() -> exactRegion
                sameLang.isNotEmpty() -> sameLang
                indianEnglish.isNotEmpty() -> indianEnglish
                else -> return null
            }

            return pool.maxByOrNull { voice ->
                val name = voice.name.lowercase(Locale.ROOT)
                val femaleBonus = if (name.contains("female") || name.contains("-f-") || name.contains("hid")) 100 else 0
                voice.quality * 10 - voice.latency + femaleBonus
            }
        }

        fun generateWakeChimePcm(): ByteArray {
            val sr = GEMINI_PCM_SAMPLE_RATE
            val n1 = (sr * 0.075).toInt()
            val gap = (sr * 0.025).toInt()
            val n2 = (sr * 0.11).toInt()
            val pcm = ByteArray((n1 + gap + n2) * 2)
            writeSinePulse(pcm, 0, n1, sr, 587.33, 0.28)
            writeSinePulse(pcm, n1 + gap, n2, sr, 880.0, 0.30)
            return pcm
        }

        fun generateCommandAckChimePcm(): ByteArray {
            val sr = GEMINI_PCM_SAMPLE_RATE
            val n = (sr * 0.065).toInt()
            val pcm = ByteArray(n * 2)
            writeSinePulse(pcm, 0, n, sr, 739.99, 0.20)
            return pcm
        }

        fun generateSafetyAlertChimePcm(): ByteArray {
            val sr = GEMINI_PCM_SAMPLE_RATE
            val n1 = (sr * 0.09).toInt()
            val gap = (sr * 0.04).toInt()
            val n2 = (sr * 0.12).toInt()
            val pcm = ByteArray((n1 + gap + n2) * 2)
            writeSinePulse(pcm, 0, n1, sr, 880.0, 0.42)
            writeSinePulse(pcm, n1 + gap, n2, sr, 1175.0, 0.48)
            return pcm
        }

        private fun writeSinePulse(
            pcm: ByteArray,
            startSample: Int,
            sampleCount: Int,
            sampleRate: Int,
            freqHz: Double,
            amplitude: Double
        ) {
            val ramp = minOf(220, sampleCount / 3).coerceAtLeast(1)
            for (i in 0 until sampleCount) {
                val env = when {
                    i < ramp -> i.toDouble() / ramp
                    i > sampleCount - ramp -> (sampleCount - i).coerceAtLeast(0).toDouble() / ramp
                    else -> 1.0
                }
                val sample = (sin(2.0 * PI * freqHz * i / sampleRate) * amplitude * env * 32767.0)
                    .toInt()
                    .coerceIn(-32768, 32767)
                val idx = (startSample + i) * 2
                pcm[idx] = (sample and 0xFF).toByte()
                pcm[idx + 1] = ((sample ushr 8) and 0xFF).toByte()
            }
        }
    }
}
