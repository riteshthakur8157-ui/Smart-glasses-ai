package com.example.ai

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.SystemClock
import android.util.Base64
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class LiveTurnResult(
    val transcript: String,
    val pcmAudioBytes: ByteArray,
    val modelUsed: String,
    val firstTokenLatencyMs: Long,
    val totalLatencyMs: Long
)

interface LiveAudioSessionCallbacks {
    fun onConnected(modelName: String)
    fun onInputTranscript(text: String)
    fun onOutputTranscript(text: String)
    fun onAudioChunk(pcm24kMono: ByteArray)
    fun onInterrupted()
    fun onTurnComplete()
    fun onError(error: Throwable)
    fun onClosed()
}

/**
 * Real-time bidirectional Gemini Live Audio-to-Audio assistant over WebSocket (BidiGenerateContent).
 *
 * Key properties:
 * - Never hardcodes retired models (such as gemini-2.0-flash-exp); ALWAYS uses the latest
 *   available bidiGenerateContent / native-audio model discovered from ListModels.
 * - Supports true full-duplex Audio-to-Audio streaming: streams 16kHz PCM mic audio + optional
 *   JPEG camera frames to Gemini Live, and receives low-latency 24kHz native audio + live
 *   input/output transcriptions back.
 * - Gracefully fails and signals callbacks so Eva falls back automatically to generateContent + TTS
 *   without ever blocking commands.
 */
class GeminiLiveVoiceClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
) {
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var micStreamJob: Job? = null

    private val sessionActive = AtomicBoolean(false)

    val isSessionActive: Boolean get() = sessionActive.get()

    /**
     * Starts a continuous bidirectional Audio-to-Audio Live session:
     * Mic (16 kHz PCM16 mono) -> Gemini Live native-audio model -> 24 kHz PCM16 mono audio + live captions.
     */
    fun startAudioToAudioSession(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        voiceName: String = EvaModels.PRIMARY_TTS_VOICE,
        initialFrameJpeg: ByteArray? = null,
        callbacks: LiveAudioSessionCallbacks
    ) {
        stopSession()
        val cleanKey = apiKey.trim()
        val cleanModel = normalizeModelResource(modelName)
        if (cleanKey.isEmpty() || cleanModel.isEmpty()) {
            callbacks.onError(EvaModelUnavailableException(404, modelName, "No live audio model available"))
            return
        }

        sessionActive.set(true)
        val requestUrl = "$LIVE_WS_V1BETA_URL?key=$cleanKey"
        val request = Request.Builder().url(requestUrl).build()

        val wsListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setupJson = buildSetupPayload(
                    modelResource = cleanModel,
                    systemPrompt = systemPrompt,
                    voiceName = voiceName,
                    audioOnlyOutput = true
                )
                webSocket.send(setupJson.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val json = JSONObject(text)
                    if (json.has("setupComplete")) {
                        EvaLogger.info("LIVE_AUDIO", "session_ready", "model" to cleanModel)
                        callbacks.onConnected(cleanModel.removePrefix("models/"))
                        if (initialFrameJpeg != null && initialFrameJpeg.isNotEmpty()) {
                            sendCameraFrame(initialFrameJpeg)
                        }
                        startMicCaptureLoop(webSocket)
                        return@runCatching
                    }

                    val serverContent = json.optJSONObject("serverContent") ?: return@runCatching

                    if (serverContent.optBoolean("interrupted", false)) {
                        callbacks.onInterrupted()
                    }

                    serverContent.optJSONObject("inputTranscription")
                        ?.optString("text", "")
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { callbacks.onInputTranscript(it) }

                    serverContent.optJSONObject("outputTranscription")
                        ?.optString("text", "")
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { callbacks.onOutputTranscript(it) }

                    val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val part = parts.optJSONObject(i) ?: continue
                            val partText = part.optString("text", "").trim()
                            if (partText.isNotEmpty()) {
                                callbacks.onOutputTranscript(partText)
                            }
                            val inlineData = part.optJSONObject("inlineData") ?: continue
                            val b64 = inlineData.optString("data", "")
                            if (b64.isNotEmpty()) {
                                val pcm = Base64.decode(b64, Base64.DEFAULT)
                                if (pcm.isNotEmpty()) {
                                    callbacks.onAudioChunk(pcm)
                                }
                            }
                        }
                    }

                    if (serverContent.optBoolean("turnComplete", false)) {
                        callbacks.onTurnComplete()
                    }
                }.onFailure { err ->
                    EvaLogger.warn("LIVE_AUDIO", "parse_error", throwable = err)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val wasActive = sessionActive.getAndSet(false)
                stopMicCapture()
                if (wasActive) {
                    val code = response?.code ?: 0
                    EvaLogger.warn("LIVE_AUDIO", "ws_failure", "code" to code, "model" to cleanModel, throwable = t)
                    val ex = when (code) {
                        401, 403 -> EvaApiKeyRejectedException(code, "Gemini Live API key rejected")
                        404 -> EvaModelUnavailableException(404, cleanModel, "Gemini Live model unavailable")
                        else -> t
                    }
                    callbacks.onError(ex)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                sessionActive.set(false)
                stopMicCapture()
                callbacks.onClosed()
            }
        }

        activeWebSocket = client.newWebSocket(request, wsListener)
    }

    /**
     * Sends a live camera frame (JPEG) into the active Audio-to-Audio session so Eva sees what the wearer sees.
     */
    fun sendCameraFrame(jpegBytes: ByteArray) {
        val ws = activeWebSocket ?: return
        if (!sessionActive.get() || jpegBytes.isEmpty()) return
        runCatching {
            val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            val payload = JSONObject().apply {
                put("realtimeInput", JSONObject().apply {
                    put("mediaChunks", JSONArray().put(JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", b64)
                    }))
                })
            }
            ws.send(payload.toString())
        }
    }

    fun stopSession() {
        sessionActive.set(false)
        stopMicCapture()
        val ws = activeWebSocket
        activeWebSocket = null
        runCatching { ws?.close(1000, "Stopped by user") }
    }

    /**
     * Executes a single fast bidirectional Live turn (text/image -> streaming native audio + transcript)
     * using the latest dynamically discovered bidiGenerateContent model.
     */
    suspend fun executeVoiceTurn(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        userQuestion: String,
        jpegBytes: ByteArray?,
        voiceName: String = EvaModels.PRIMARY_TTS_VOICE,
        onAudioChunk: ((ByteArray) -> Unit)? = null,
        onTextChunk: ((String) -> Unit)? = null,
        timeoutMs: Long = 10_000L
    ): Result<LiveTurnResult> {
        val cleanKey = apiKey.trim()
        val cleanModel = normalizeModelResource(modelName)
        if (cleanKey.isEmpty()) {
            return Result.failure(EvaMissingApiKeyException())
        }
        if (cleanModel.isEmpty()) {
            return Result.failure(EvaModelUnavailableException(404, modelName, "No bidiGenerateContent model available"))
        }

        val requestUrl = "$LIVE_WS_V1BETA_URL?key=$cleanKey"
        val request = Request.Builder().url(requestUrl).build()

        val textBuffer = StringBuilder()
        val pcmAudioStream = ByteArrayOutputStream()
        val turnCompleted = CompletableDeferred<Result<LiveTurnResult>>()
        val startMs = SystemClock.elapsedRealtime()
        var firstTokenMs = 0L
        val isClosed = AtomicBoolean(false)

        val wsListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setupPayload = buildSetupPayload(
                    modelResource = cleanModel,
                    systemPrompt = systemPrompt,
                    voiceName = voiceName,
                    audioOnlyOutput = true
                )
                webSocket.send(setupPayload.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val json = JSONObject(text)
                    if (json.has("setupComplete")) {
                        val parts = JSONArray()
                        parts.put(JSONObject().put("text", userQuestion))
                        if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                            val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
                            parts.put(JSONObject().put("inlineData", JSONObject().apply {
                                put("mimeType", "image/jpeg")
                                put("data", b64)
                            }))
                        }
                        val userTurn = JSONObject().apply {
                            put("clientContent", JSONObject().apply {
                                put("turns", JSONArray().put(JSONObject().apply {
                                    put("role", "user")
                                    put("parts", parts)
                                }))
                                put("turnComplete", true)
                            })
                        }
                        webSocket.send(userTurn.toString())
                        return@runCatching
                    }

                    val serverContent = json.optJSONObject("serverContent") ?: return@runCatching

                    serverContent.optJSONObject("outputTranscription")
                        ?.optString("text", "")
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { t ->
                            if (firstTokenMs == 0L) firstTokenMs = SystemClock.elapsedRealtime() - startMs
                            textBuffer.append(t)
                            onTextChunk?.invoke(t)
                        }

                    val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val part = parts.optJSONObject(i) ?: continue
                            val chunkText = part.optString("text", "")
                            if (chunkText.isNotEmpty()) {
                                if (firstTokenMs == 0L) firstTokenMs = SystemClock.elapsedRealtime() - startMs
                                textBuffer.append(chunkText)
                                onTextChunk?.invoke(chunkText)
                            }
                            val inlineData = part.optJSONObject("inlineData")
                            if (inlineData != null) {
                                val b64Audio = inlineData.optString("data", "")
                                if (b64Audio.isNotEmpty()) {
                                    if (firstTokenMs == 0L) firstTokenMs = SystemClock.elapsedRealtime() - startMs
                                    val pcmChunk = Base64.decode(b64Audio, Base64.DEFAULT)
                                    if (pcmChunk.isNotEmpty()) {
                                        pcmAudioStream.write(pcmChunk)
                                        onAudioChunk?.invoke(pcmChunk)
                                    }
                                }
                            }
                        }
                    }

                    if (serverContent.optBoolean("turnComplete", false)) {
                        val totalMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
                        val result = LiveTurnResult(
                            transcript = textBuffer.toString().trim(),
                            pcmAudioBytes = pcmAudioStream.toByteArray(),
                            modelUsed = cleanModel.removePrefix("models/"),
                            firstTokenLatencyMs = if (firstTokenMs > 0L) firstTokenMs else totalMs,
                            totalLatencyMs = totalMs
                        )
                        turnCompleted.complete(Result.success(result))
                        webSocket.close(1000, "Turn completed")
                    }
                }.onFailure { err ->
                    EvaLogger.warn("LIVE_WS", "message_parse_error", throwable = err)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (isClosed.compareAndSet(false, true)) {
                    val code = response?.code ?: 0
                    EvaLogger.warn("LIVE_WS", "failure", "code" to code, "model" to cleanModel, throwable = t)
                    val ex = when (code) {
                        401, 403 -> EvaApiKeyRejectedException(code, "API key rejected on Gemini Live")
                        404 -> EvaModelUnavailableException(404, cleanModel, "Gemini Live model not found")
                        else -> t
                    }
                    turnCompleted.complete(Result.failure(ex))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isClosed.set(true)
                if (!turnCompleted.isCompleted) {
                    turnCompleted.complete(Result.failure(EvaHttpException(code, "Gemini Live closed: $reason")))
                }
            }
        }

        val webSocket = client.newWebSocket(request, wsListener)
        return withTimeoutOrNull(timeoutMs) {
            turnCompleted.await()
        } ?: run {
            webSocket.cancel()
            Result.failure(EvaHttpException(408, "Gemini Live turn timed out"))
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicCaptureLoop(webSocket: WebSocket) {
        stopMicCapture()
        micStreamJob = sessionScope.launch {
            val minBuf = AudioRecord.getMinBufferSize(
                MIC_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return@launch

            val bufferSize = maxOf(minBuf * 2, MIC_CHUNK_BYTES * 2)
            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MIC_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            }.getOrNull() ?: return@launch

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { recorder.release() }
                return@launch
            }

            val aec = runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                } else null
            }.getOrNull()

            val buffer = ByteArray(MIC_CHUNK_BYTES)
            try {
                recorder.startRecording()
                while (isActive && sessionActive.get()) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        val b64 = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                        val chunkMsg = JSONObject().apply {
                            put("realtimeInput", JSONObject().apply {
                                put("mediaChunks", JSONArray().put(JSONObject().apply {
                                    put("mimeType", "audio/pcm;rate=$MIC_SAMPLE_RATE")
                                    put("data", b64)
                                }))
                            })
                        }
                        if (!webSocket.send(chunkMsg.toString())) {
                            break
                        }
                    }
                }
            } catch (err: Throwable) {
                EvaLogger.warn("LIVE_AUDIO", "mic_stream_stopped", throwable = err)
            } finally {
                runCatching { aec?.release() }
                runCatching {
                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                    }
                    recorder.release()
                }
            }
        }
    }

    private fun stopMicCapture() {
        micStreamJob?.cancel()
        micStreamJob = null
    }

    companion object {
        const val LIVE_WS_V1BETA_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val MIC_SAMPLE_RATE = 16_000
        private const val MIC_CHUNK_BYTES = 3200 // ~100 ms of 16kHz 16-bit mono PCM

        fun normalizeModelResource(modelName: String): String {
            val clean = modelName.trim()
            if (clean.isEmpty()) return ""
            return if (clean.startsWith("models/")) clean else "models/$clean"
        }

        internal fun buildSetupPayload(
            modelResource: String,
            systemPrompt: String,
            voiceName: String,
            audioOnlyOutput: Boolean
        ): JSONObject {
            val modalities = JSONArray().apply {
                put("AUDIO")
                if (!audioOnlyOutput) put("TEXT")
            }
            return JSONObject().apply {
                put("setup", JSONObject().apply {
                    put("model", normalizeModelResource(modelResource))
                    put("generationConfig", JSONObject().apply {
                        put("responseModalities", modalities)
                        put("speechConfig", JSONObject().put(
                            "voiceConfig", JSONObject().put(
                                "prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName)
                            )
                        ))
                    })
                    put("inputAudioTranscription", JSONObject())
                    put("outputAudioTranscription", JSONObject())
                    put("systemInstruction", JSONObject().put(
                        "parts", JSONArray().put(JSONObject().put("text", systemPrompt))
                    ))
                })
            }
        }
    }
}
