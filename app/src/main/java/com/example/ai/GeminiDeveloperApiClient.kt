package com.example.ai

import android.util.Base64
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pure REST client for the Gemini Developer API (generativelanguage.googleapis.com/v1beta).
 * Supports:
 * - ListModels discovery for automatic model verification and fallback
 * - Multimodal JSON vision/chat generation (gemini-2.5-flash / gemini-2.5-flash-lite)
 * - Gemini native TTS PCM synthesis (gemini-2.5-flash-preview-tts, 24 kHz 16-bit mono)
 */
class GeminiDeveloperApiClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 22_000
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    }

    suspend fun listAvailableModels(apiKey: String): Set<String> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) throw EvaMissingApiKeyException()

        val endpoint = "$baseUrl/models?pageSize=100"
        val responseBody = executeHttp(
            urlString = endpoint,
            method = "GET",
            apiKey = cleanKey,
            bodyJson = null,
            modelLabel = "list_models"
        )
        val root = JSONObject(responseBody)
        val modelsArray = root.optJSONArray("models") ?: return@withContext emptySet()
        val names = LinkedHashSet<String>(modelsArray.length())
        for (i in 0 until modelsArray.length()) {
            val item = modelsArray.optJSONObject(i) ?: continue
            val rawName = item.optString("name", "").trim()
            if (rawName.isNotEmpty()) {
                names.add(rawName.removePrefix("models/"))
            }
        }
        names
    }

    suspend fun generateVisionJson(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        userPrompt: String,
        jpegBytes: ByteArray? = null,
        history: List<ConversationTurn> = emptyList(),
        temperature: Double = 0.3
    ): String = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) throw EvaMissingApiKeyException()

        val payload = buildVisionRequestPayload(
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            jpegBytes = jpegBytes,
            history = history,
            temperature = temperature
        )

        val endpoint = "$baseUrl/models/$modelName:generateContent"
        val responseBody = executeHttp(
            urlString = endpoint,
            method = "POST",
            apiKey = cleanKey,
            bodyJson = payload.toString(),
            modelLabel = modelName
        )

        extractTextCandidate(responseBody)
    }

    /**
     * Synthesizes natural female speech via Gemini TTS (`gemini-2.5-flash-preview-tts`).
     * Returns raw 24 kHz, 16-bit signed little-endian mono PCM audio bytes.
     */
    suspend fun synthesizeSpeechPcm(
        apiKey: String,
        modelName: String,
        text: String,
        voiceName: String = EvaModels.PRIMARY_TTS_VOICE
    ): ByteArray = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) throw EvaMissingApiKeyException()

        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put(
                            "parts",
                            JSONArray().put(
                                JSONObject().put(
                                    "text",
                                    "Speak this naturally and warmly in one smooth voice: $text"
                                )
                            )
                        )
                    }
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", voiceName)
                            )
                        )
                    )
                }
            )
        }

        val endpoint = "$baseUrl/models/$modelName:generateContent"
        val responseBody = executeHttp(
            urlString = endpoint,
            method = "POST",
            apiKey = cleanKey,
            bodyJson = payload.toString(),
            modelLabel = modelName
        )

        extractAudioPcmBytes(responseBody)
    }

    internal fun buildVisionRequestPayload(
        systemPrompt: String,
        userPrompt: String,
        jpegBytes: ByteArray?,
        history: List<ConversationTurn>,
        temperature: Double
    ): JSONObject {
        val contents = JSONArray()

        // Include recent voice Q&A exchanges for follow-ups like "और ये?"
        for (turn in history) {
            if (turn.userText.isNotBlank()) {
                contents.put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", turn.userText)))
                    }
                )
            }
            if (turn.assistantSpeech.isNotBlank()) {
                contents.put(
                    JSONObject().apply {
                        put("role", "model")
                        put("parts", JSONArray().put(JSONObject().put("text", turn.assistantSpeech)))
                    }
                )
            }
        }

        val currentParts = JSONArray()
        if (jpegBytes != null && jpegBytes.isNotEmpty()) {
            val base64Image = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            currentParts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().apply {
                        put("mime_type", "image/jpeg")
                        put("data", base64Image)
                    }
                )
            )
        }
        currentParts.put(JSONObject().put("text", userPrompt))

        contents.put(
            JSONObject().apply {
                put("role", "user")
                put("parts", currentParts)
            }
        )

        return JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))
                )
            )
            put("contents", contents)
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", temperature)
                    put("responseMimeType", "application/json")
                    put("responseSchema", buildEvaResponseSchema())
                }
            )
        }
    }

    private fun buildEvaResponseSchema(): JSONObject {
        val objectItemSchema = JSONObject().apply {
            put("type", "OBJECT")
            put(
                "properties",
                JSONObject().apply {
                    put("label", JSONObject().put("type", "STRING"))
                    put(
                        "box_2d",
                        JSONObject().apply {
                            put("type", "ARRAY")
                            put("items", JSONObject().put("type", "INTEGER"))
                        }
                    )
                }
            )
            put("required", JSONArray().put("label").put("box_2d"))
        }

        return JSONObject().apply {
            put("type", "OBJECT")
            put(
                "properties",
                JSONObject().apply {
                    put("speech", JSONObject().put("type", "STRING"))
                    put("caption", JSONObject().put("type", "STRING"))
                    put(
                        "objects",
                        JSONObject().apply {
                            put("type", "ARRAY")
                            put("items", objectItemSchema)
                        }
                    )
                    put(
                        "safety_alert",
                        JSONObject().apply {
                            put("type", "STRING")
                            put("nullable", true)
                        }
                    )
                }
            )
            put(
                "required",
                JSONArray().put("speech").put("caption").put("objects").put("safety_alert")
            )
        }
    }

    private fun executeHttp(
        urlString: String,
        method: String,
        apiKey: String,
        bodyJson: String?,
        modelLabel: String
    ): String {
        val connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("x-goog-api-key", apiKey)
            setRequestProperty("Accept", "application/json")
            if (bodyJson != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }

        try {
            if (bodyJson != null) {
                connection.outputStream.use { os ->
                    os.write(bodyJson.toByteArray(Charsets.UTF_8))
                }
            }

            val statusCode = connection.responseCode
            val stream = if (statusCode in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (statusCode in 200..299) {
                return body
            }

            val apiMessage = parseApiErrorMessage(body)
            EvaLogger.warn(
                "GEMINI_REST",
                "http_error",
                "code" to statusCode,
                "model" to modelLabel,
                "msg" to apiMessage
            )

            when (statusCode) {
                401, 403 -> throw EvaApiKeyRejectedException(
                    httpCode = statusCode,
                    message = "Gemini API key rejected (HTTP $statusCode): $apiMessage"
                )
                400 -> {
                    val lower = apiMessage.lowercase()
                    if (lower.contains("api key") || lower.contains("api_key")) {
                        throw EvaApiKeyRejectedException(
                            httpCode = 400,
                            message = "Invalid Gemini API key: $apiMessage"
                        )
                    }
                    throw IOException("Gemini API request error (HTTP 400): $apiMessage")
                }
                404 -> throw EvaModelUnavailableException(
                    modelName = modelLabel,
                    message = "Model '$modelLabel' is unavailable (HTTP 404): $apiMessage"
                )
                429 -> throw EvaRateLimitException("Gemini API rate limit (HTTP 429): $apiMessage")
                else -> throw IOException("Gemini API HTTP $statusCode: $apiMessage")
            }
        } finally {
            connection.disconnect()
        }
    }

    internal fun extractTextCandidate(responseJson: String): String {
        val root = JSONObject(responseJson)
        val candidates = root.optJSONArray("candidates")
            ?: throw EvaInvalidResponseException("Gemini response had no candidates.")
        val first = candidates.optJSONObject(0)
            ?: throw EvaInvalidResponseException("Gemini candidates array was empty.")
        val parts = first.optJSONObject("content")?.optJSONArray("parts")
            ?: throw EvaInvalidResponseException("Gemini candidate had no content parts.")

        val text = buildString {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val t = part.optString("text", "")
                if (t.isNotEmpty()) append(t)
            }
        }.trim()

        if (text.isEmpty()) {
            throw EvaInvalidResponseException("Gemini response candidate text was empty.")
        }
        return text
    }

    internal fun extractAudioPcmBytes(responseJson: String): ByteArray {
        val root = JSONObject(responseJson)
        val candidates = root.optJSONArray("candidates")
            ?: throw EvaInvalidResponseException("Gemini TTS response had no candidates.")
        val first = candidates.optJSONObject(0)
            ?: throw EvaInvalidResponseException("Gemini TTS candidates array was empty.")
        val parts = first.optJSONObject("content")?.optJSONArray("parts")
            ?: throw EvaInvalidResponseException("Gemini TTS candidate had no parts.")

        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val inlineData = part.optJSONObject("inlineData")
                ?: part.optJSONObject("inline_data")
                ?: continue
            val b64 = inlineData.optString("data", "").trim()
            if (b64.isNotEmpty()) {
                val decoded = Base64.decode(b64, Base64.DEFAULT)
                if (decoded.isNotEmpty()) return decoded
            }
        }
        throw EvaInvalidResponseException("Gemini TTS response contained no inline PCM audio.")
    }

    private fun parseApiErrorMessage(body: String): String {
        return runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message")
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: body.take(160).ifBlank { "Unknown error" }
    }
}
