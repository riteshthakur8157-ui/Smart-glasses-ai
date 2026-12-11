package com.example.ai

import android.os.SystemClock
import android.util.Base64
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.CompletableDeferred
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
    val firstTokenLatencyMs: Long,
    val totalLatencyMs: Long
)

/**
 * Real-time bidirectional Gemini Live client over WebSocket for ultra low-latency
 * conversational interactions on Eva Smart Glasses.
 */
class GeminiLiveVoiceClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
) {
    companion object {
        const val LIVE_WS_BASE_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent"
        const val LIVE_MODEL = "models/gemini-2.0-flash-exp"
    }

    /**
     * Executes a single conversational voice turn with real-time streaming audio & text.
     */
    suspend fun executeVoiceTurn(
        apiKey: String,
        systemPrompt: String,
        userQuestion: String,
        jpegBytes: ByteArray?,
        voiceName: String = EvaModels.PRIMARY_TTS_VOICE,
        onAudioChunk: ((ByteArray) -> Unit)? = null,
        onTextChunk: ((String) -> Unit)? = null,
        timeoutMs: Long = 12_000L
    ): Result<LiveTurnResult> {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return Result.failure(EvaMissingApiKeyException())
        }

        val requestUrl = "$LIVE_WS_BASE_URL?key=$cleanKey"
        val request = Request.Builder().url(requestUrl).build()

        val textBuffer = StringBuilder()
        val pcmAudioStream = ByteArrayOutputStream()
        val turnCompleted = CompletableDeferred<Result<LiveTurnResult>>()
        val setupCompleted = CompletableDeferred<Boolean>()
        val startMs = SystemClock.elapsedRealtime()
        var firstTokenMs = 0L
        val isClosed = AtomicBoolean(false)

        val wsListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // Send setup message
                val setupPayload = JSONObject().apply {
                    put("setup", JSONObject().apply {
                        put("model", LIVE_MODEL)
                        put("generationConfig", JSONObject().apply {
                            put("responseModalities", JSONArray().put("AUDIO").put("TEXT"))
                            put("speechConfig", JSONObject().put(
                                "voiceConfig", JSONObject().put(
                                    "prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName)
                                )
                            ))
                        })
                        put("systemInstruction", JSONObject().put(
                            "parts", JSONArray().put(JSONObject().put("text", systemPrompt))
                        ))
                    })
                }
                webSocket.send(setupPayload.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val json = JSONObject(text)
                    if (json.has("setupComplete")) {
                        setupCompleted.complete(true)
                        // Setup acknowledged, send user prompt & camera frame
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
                    val modelTurn = serverContent.optJSONObject("modelTurn")
                    val parts = modelTurn?.optJSONArray("parts")
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val part = parts.optJSONObject(i) ?: continue
                            // Text chunk
                            val chunkText = part.optString("text", "")
                            if (chunkText.isNotEmpty()) {
                                if (firstTokenMs == 0L) {
                                    firstTokenMs = SystemClock.elapsedRealtime() - startMs
                                }
                                textBuffer.append(chunkText)
                                onTextChunk?.invoke(chunkText)
                            }
                            // Audio PCM chunk
                            val inlineData = part.optJSONObject("inlineData")
                            if (inlineData != null) {
                                val b64Audio = inlineData.optString("data", "")
                                if (b64Audio.isNotEmpty()) {
                                    if (firstTokenMs == 0L) {
                                        firstTokenMs = SystemClock.elapsedRealtime() - startMs
                                    }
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
                        val totalMs = SystemClock.elapsedRealtime() - startMs
                        val result = LiveTurnResult(
                            transcript = textBuffer.toString().trim(),
                            pcmAudioBytes = pcmAudioStream.toByteArray(),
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
                    EvaLogger.warn("LIVE_WS", "failure", "code" to code, throwable = t)
                    val ex = when (code) {
                        401, 403 -> EvaApiKeyRejectedException(code, "API key rejected on Gemini Live: ${t.message}")
                        404 -> EvaModelUnavailableException(404, LIVE_MODEL, "Gemini Live model not found")
                        else -> t
                    }
                    setupCompleted.complete(false)
                    turnCompleted.complete(Result.failure(ex))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isClosed.set(true)
            }
        }

        val webSocket = client.newWebSocket(request, wsListener)

        val outcome = withTimeoutOrNull(timeoutMs) {
            turnCompleted.await()
        } ?: run {
            webSocket.cancel()
            Result.failure(EvaHttpException(408, "Gemini Live turn timed out"))
        }

        return outcome
    }
}
