package com.example.hardware

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.example.ai.EvaLanguage
import com.example.ai.EvaResponseParser
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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

/**
 * Natural speech & low-latency audio output manager for Eva Smart Glasses.
 *
 * Primary path:
 * - Synthesizes warm female speech via Gemini TTS (`gemini-2.5-flash-preview-tts` / latest resolved TTS,
 *   24 kHz 16-bit mono PCM) with sentence-by-sentence prefetching for a fast first word.
 * - Direct streaming 24 kHz PCM playback for Gemini Live Audio-to-Audio sessions with instant barge-in flush.
 * - Synthesized soft wake chime, command ack chime, and safety alert chime (zero external audio asset files).
 *
 * Offline / error fallback:
 * - Android TextToSpeech using the best on-device (non-network-required) hi-IN / en-IN voice.
 */
class EvaTtsManager(
    context: Context,
    private val synthesizeGeminiPcm: suspend (String) -> Result<ByteArray>
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val speechGeneration = AtomicLong(0L)

    @Volatile
    private var activeSpeakJob: Job? = null

    @Volatile
    private var activeAudioTrack: AudioTrack? = null

    private val audioTrackLock = Any()

    // Dedicated low-latency AudioTrack for real-time Gemini Live Audio-to-Audio playback
    private val liveTrackLock = Any()
    @Volatile
    private var liveAudioTrack: AudioTrack? = null

    // Thread-safe LRU cache for synthesized 24kHz PCM phrases
    private val pcmCacheLock = Any()
    private val pcmCache = object : LinkedHashMap<String, ByteArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean {
            return size > MAX_CACHED_PHRASES || totalCachedBytes > MAX_CACHE_BYTES
        }
    }
    private var totalCachedBytes: Long = 0L

    // Offline Android TTS fallback
    @Volatile
    private var androidTts: TextToSpeech? = null

    @Volatile
    private var androidTtsReady: Boolean = false

    @Volatile
    private var isShutDown: Boolean = false

    init {
        initOfflineFallbackTts()
    }

    /**
     * Speaks ONLY clean natural speech. Interrupts any currently playing utterance immediately.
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

                // Prefetch sentence 0 immediately, then prefetch sentence i+1 while playing sentence i
                var nextFetch = async { fetchOrCachePcm(sentences[0]) }

                for (index in sentences.indices) {
                    if (!isActive || !isGenerationActive(generation)) break

                    val currentSentence = sentences[index]
                    val currentResult = nextFetch.await()

                    // Start prefetching next sentence before blocking on AudioTrack playback
                    if (index + 1 < sentences.size && isActive && isGenerationActive(generation)) {
                        val upcoming = sentences[index + 1]
                        nextFetch = async { fetchOrCachePcm(upcoming) }
                    }

                    if (!isActive || !isGenerationActive(generation)) break

                    val pcmBytes = currentResult.getOrNull()
                    if (pcmBytes != null && pcmBytes.isNotEmpty()) {
                        val played = playPcmBlocking(pcmBytes, generation)
                        if (!played && isGenerationActive(generation)) {
                            speakWithAndroidFallback(currentSentence, language, generation)
                        }
                    } else {
                        speakWithAndroidFallback(currentSentence, language, generation)
                    }
                }
            } catch (_: CancellationException) {
                // Expected when interrupted by user speech or newer response
            } catch (err: Throwable) {
                EvaLogger.warn("TTS", "speak_pipeline_failed", throwable = err)
            } finally {
                if (isGenerationActive(generation)) {
                    _isSpeaking.value = false
                    onComplete?.invoke()
                }
            }
        }
    }

    /**
     * Plays a soft warm ascending wake chime when "Eva" wake word triggers.
     */
    fun playWakeChime() {
        if (isShutDown) return
        val gen = speechGeneration.get()
        scope.launch {
            playPcmBlocking(generateWakeChimePcm(), gen)
        }
    }

    /**
     * Plays a subtle short confirmation blip when a voice command is received.
     */
    fun playCommandAckChime() {
        if (isShutDown) return
        val gen = speechGeneration.get()
        scope.launch {
            playPcmBlocking(generateCommandAckChimePcm(), gen)
        }
    }

    /**
     * Plays a crisp, distinctive two-tone safety alert chime without needing audio assets.
     */
    fun playSafetyAlertTone() {
        if (isShutDown) return
        val gen = speechGeneration.get()
        scope.launch {
            playPcmBlocking(generateSafetyAlertChimePcm(), gen)
        }
    }

    /**
     * Direct low-latency 24kHz PCM chunk writer for real-time Gemini Live Audio-to-Audio playback.
     */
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

    /**
     * Immediately flushes buffered Gemini Live audio when the wearer barges in.
     */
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

    /**
     * Immediately halts all Gemini AudioTrack playback, Live audio playback, and offline Android TTS.
     */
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
        synchronized(pcmCacheLock) {
            pcmCache.clear()
            totalCachedBytes = 0L
        }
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

    private suspend fun fetchOrCachePcm(sentence: String): Result<ByteArray> {
        val key = normalizeCacheKey(sentence)
        synchronized(pcmCacheLock) {
            pcmCache[key]?.let { cached ->
                return Result.success(cached)
            }
        }
        val fetched = synthesizeGeminiPcm(sentence)
        fetched.getOrNull()?.let { bytes ->
            if (bytes.isNotEmpty() && bytes.size <= MAX_SINGLE_ENTRY_BYTES) {
                synchronized(pcmCacheLock) {
                    val prev = pcmCache.put(key, bytes)
                    if (prev != null) totalCachedBytes -= prev.size
                    totalCachedBytes += bytes.size
                    while (totalCachedBytes > MAX_CACHE_BYTES && pcmCache.size > 1) {
                        val firstKey = pcmCache.entries.firstOrNull()?.key ?: break
                        val removed = pcmCache.remove(firstKey)
                        if (removed != null) totalCachedBytes -= removed.size
                    }
                }
            }
        }
        return fetched
    }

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
            }.onFailure { err ->
                EvaLogger.warn("TTS", "audiotrack_build_failed", throwable = err)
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
                if (isGenerationActive(generation)) {
                    val tailMs = ((minBuf.toFloat() / (GEMINI_PCM_SAMPLE_RATE * 2f)) * 1000f)
                        .toLong()
                        .coerceIn(40L, 180L)
                    kotlinx.coroutines.delay(tailMs)
                }
                true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (err: Throwable) {
                EvaLogger.warn("TTS", "audiotrack_play_failed", throwable = err)
                false
            } finally {
                synchronized(audioTrackLock) {
                    if (activeAudioTrack === track) {
                        activeAudioTrack = null
                    }
                }
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.stop()
                    }
                    track.release()
                }
            }
        }

    private fun initOfflineFallbackTts() {
        runCatching {
            androidTts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS && !isShutDown) {
                    androidTtsReady = true
                    configureOfflineVoice(EvaLanguage.HINGLISH)
                } else {
                    androidTtsReady = false
                }
            }
        }.onFailure { err ->
            EvaLogger.warn("TTS", "android_tts_init_failed", throwable = err)
            androidTtsReady = false
        }
    }

    private fun configureOfflineVoice(language: EvaLanguage) {
        val tts = androidTts ?: return
        val preferHindi = language != EvaLanguage.ENGLISH || detectPreferredHindi(language)
        val targetLocale = if (preferHindi) Locale.forLanguageTag("hi-IN") else Locale.forLanguageTag("en-IN")

        runCatching {
            tts.setSpeechRate(0.97f)
            tts.setPitch(1.0f)

            val bestVoice = selectBestOfflineVoice(tts.voices, targetLocale)
            if (bestVoice != null) {
                tts.voice = bestVoice
            } else {
                val res = tts.setLanguage(targetLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.forLanguageTag("en-IN"))
                }
            }
        }
    }

    private fun detectPreferredHindi(language: EvaLanguage): Boolean =
        language == EvaLanguage.HINDI || language == EvaLanguage.HINGLISH

    private suspend fun speakWithAndroidFallback(
        sentence: String,
        language: EvaLanguage,
        generation: Long
    ) {
        val tts = androidTts
        if (!androidTtsReady || tts == null || !isGenerationActive(generation)) return

        val effectiveLanguage = if (containsDevanagari(sentence)) EvaLanguage.HINDI else language
        configureOfflineVoice(effectiveLanguage)

        val utteranceId = "eva_${UUID.randomUUID()}"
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
        private const val MAX_CACHED_PHRASES = 32
        private const val MAX_CACHE_BYTES = 4L * 1024L * 1024L
        private const val MAX_SINGLE_ENTRY_BYTES = 1024 * 1024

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

        /**
         * Soft, pleasant ascending two-note wake chime (24 kHz 16-bit mono PCM).
         */
        fun generateWakeChimePcm(): ByteArray {
            val sr = GEMINI_PCM_SAMPLE_RATE
            val n1 = (sr * 0.075).toInt()
            val gap = (sr * 0.025).toInt()
            val n2 = (sr * 0.11).toInt()
            val pcm = ByteArray((n1 + gap + n2) * 2)
            writeSinePulse(pcm, 0, n1, sr, 587.33, 0.28) // D5
            writeSinePulse(pcm, n1 + gap, n2, sr, 880.0, 0.30) // A5
            return pcm
        }

        /**
         * Subtle 65ms acknowledgement blip when a command starts processing.
         */
        fun generateCommandAckChimePcm(): ByteArray {
            val sr = GEMINI_PCM_SAMPLE_RATE
            val n = (sr * 0.065).toInt()
            val pcm = ByteArray(n * 2)
            writeSinePulse(pcm, 0, n, sr, 739.99, 0.20) // F#5
            return pcm
        }

        /**
         * Short, clear two-pulse alert chime (24 kHz 16-bit mono PCM) for safety warnings.
         */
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
