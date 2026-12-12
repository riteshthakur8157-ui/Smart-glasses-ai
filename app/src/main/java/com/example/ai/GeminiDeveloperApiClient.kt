package com.example.ai

import android.os.SystemClock
import android.util.Base64
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pure REST client for the Gemini Developer API (generativelanguage.googleapis.com/v1beta).
 * - Uses canonical camelCase payload fields: systemInstruction, inlineData (mimeType, data), generationConfig
 * - Supports ListModels with supportedGenerationMethods filtering
 * - Supports tiny API-key validation call
 * - Preserves exact HTTP status codes and messages for transparent diagnostics
 */
class GeminiDeveloperApiClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 22_000
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    }

    suspend fun listAvailableModels(apiKey: String): List<ListedGeminiModel> = withContext(Dispatchers.IO) {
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
        val modelsArray = root.optJSONArray("models") ?: return@withContext emptyList()
        val models = ArrayList<ListedGeminiModel>(modelsArray.length())
        for (i in 0 until modelsArray.length()) {
            val item = modelsArray.optJSONObject(i) ?: continue
            val rawName = item.optString("name", "").trim()
            if (rawName.isEmpty()) continue
            val methodsArray = item.optJSONArray("supportedGenerationMethods")
            val methods = HashSet<String>()
            if (methodsArray != null) {
                for (m in 0 until methodsArray.length()) {
                    val methodName = methodsArray.optString(m, "").trim()
                    if (methodName.isNotEmpty()) methods.add(methodName)
                }
            }
            models.add(
                ListedGeminiModel(
                    name = rawName.removePrefix("models/"),
                    supportedMethods = methods
                )
            )
        }
        models
    }

    suspend fun testGenerateContent(
        apiKey: String,
        modelName: String
    ): String = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) throw EvaMissingApiKeyException()

        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK.")))
                    }
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.0)
                    put("maxOutputTokens", 8)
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
        extractTextCandidate(responseBody)
    }

    suspend fun streamGenerateVisionJson(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        userPrompt: String,
        jpegBytes: ByteArray? = null,
        history: List<ConversationTurn> = emptyList(),
        temperature: Double = 0.3,
        enableGoogleSearch: Boolean = false,
        onChunk: ((StreamingVisionChunk) -> Unit)? = null
    ): StreamingVisionOutcome = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) throw EvaMissingApiKeyException()

        val payload = buildVisionRequestPayload(
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            jpegBytes = jpegBytes,
            history = history,
            temperature = temperature,
            enableGoogleSearch = enableGoogleSearch
        )

        val endpoint = "$baseUrl/models/$modelName:streamGenerateContent?alt=sse"
        val startMs = SystemClock.elapsedRealtime()
        var firstTokenMs = 0L
        val accumulated = StringBuilder()
        var promptTokens = 0L
        var candidateTokens = 0L
        var totalTokens = 0L
        val groundingSources = LinkedHashSet<String>()

        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("x-goog-api-key", cleanKey)
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            doOutput = true
        }

        try {
            connection.outputStream.use { os ->
                os.write(payload.toString().toByteArray(Charsets.UTF_8))
            }

            val statusCode = connection.responseCode
            if (statusCode !in 200..299) {
                val errorBody = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val apiMessage = parseApiErrorMessage(errorBody)
                when (statusCode) {
                    401, 403 -> throw EvaApiKeyRejectedException(statusCode, apiMessage)
                    400 -> throw EvaModelUnavailableException(400, modelName, apiMessage)
                    404 -> throw EvaModelUnavailableException(404, modelName, apiMessage)
                    429 -> throw EvaRateLimitException("Quota khatam (429): $apiMessage")
                    else -> throw EvaHttpException(statusCode, apiMessage)
                }
            }

            connection.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("data:")) continue
                    val jsonStr = trimmed.removePrefix("data:").trim()
                    if (jsonStr.isEmpty() || jsonStr == "[DONE]") continue

                    runCatching {
                        val usage = extractUsageMetadata(jsonStr)
                        if (usage.totalTokens > 0L) {
                            promptTokens = usage.promptTokens
                            candidateTokens = usage.candidateTokens
                            totalTokens = usage.totalTokens
                        }
                        groundingSources.addAll(extractGroundingSources(jsonStr))
                    }

                    val text = runCatching { extractTextPart(jsonStr) }.getOrNull()
                    if (!text.isNullOrEmpty()) {
                        val isFirst = firstTokenMs == 0L
                        if (isFirst) {
                            firstTokenMs = SystemClock.elapsedRealtime() - startMs
                        }
                        accumulated.append(text)
                        onChunk?.invoke(
                            StreamingVisionChunk(
                                incrementalText = text,
                                accumulatedText = accumulated.toString(),
                                isFirstToken = isFirst
                            )
                        )
                    }
                }
            }

            val totalMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
            val finalString = accumulated.toString().trim()
            if (finalString.isEmpty()) {
                throw EvaInvalidResponseException("Streaming response was empty")
            }

            StreamingVisionOutcome(
                fullRawText = finalString,
                firstTokenLatencyMs = if (firstTokenMs > 0L) firstTokenMs else totalMs,
                totalLatencyMs = totalMs,
                promptTokens = promptTokens,
                candidateTokens = candidateTokens,
                totalTokens = totalTokens,
                groundingSources = groundingSources.toList()
            )
        } finally {
            connection.disconnect()
        }
    }

    suspend fun generateVisionJson(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        userPrompt: String,
        jpegBytes: ByteArray? = null,
        history: List<ConversationTurn> = emptyList(),
        temperature: Double = 0.3,
        enableGoogleSearch: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        generateVisionDetailed(
            apiKey = apiKey,
            modelName = modelName,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            jpegBytes = jpegBytes,
            history = history,
            temperature = temperature,
            enableGoogleSearch = enableGoogleSearch
        ).fullRawText
    }

    suspend fun generateVisionDetailed(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        userPrompt: String,
        jpegBytes: ByteArray? = null,
        history: List<ConversationTurn> = emptyList(),
        temperature: Double = 0.3,
        enableGoogleSearch: Boolean = false
    ): StreamingVisionOutcome = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) throw EvaMissingApiKeyException()

        val startMs = SystemClock.elapsedRealtime()
        val payload = buildVisionRequestPayload(
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            jpegBytes = jpegBytes,
            history = history,
            temperature = temperature,
            enableGoogleSearch = enableGoogleSearch
        )

        val endpoint = "$baseUrl/models/$modelName:generateContent"
        val responseBody = executeHttp(
            urlString = endpoint,
            method = "POST",
            apiKey = cleanKey,
            bodyJson = payload.toString(),
            modelLabel = modelName
        )

        val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
        val usage = runCatching { extractUsageMetadata(responseBody) }.getOrDefault(TokenUsage())
        val sources = runCatching { extractGroundingSources(responseBody) }.getOrDefault(emptyList())
        StreamingVisionOutcome(
            fullRawText = extractTextCandidate(responseBody),
            firstTokenLatencyMs = elapsed,
            totalLatencyMs = elapsed,
            promptTokens = usage.promptTokens,
            candidateTokens = usage.candidateTokens,
            totalTokens = usage.totalTokens,
            groundingSources = sources
        )
    }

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
        temperature: Double,
        enableGoogleSearch: Boolean = false
    ): JSONObject {
        val contents = JSONArray()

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
                    "inlineData",
                    JSONObject().apply {
                        put("mimeType", "image/jpeg")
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
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))
                )
            )
            put("contents", contents)
            if (enableGoogleSearch) {
                put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            }
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", temperature)
                    // Gemini API rejects responseMimeType=application/json combined with google_search tool
                    if (!enableGoogleSearch) {
                        put("responseMimeType", "application/json")
                    }
                }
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
                    message = apiMessage
                )
                400 -> {
                    val lower = apiMessage.lowercase()
                    if (lower.contains("api key") || lower.contains("api_key")) {
                        throw EvaApiKeyRejectedException(
                            httpCode = 400,
                            message = apiMessage
                        )
                    }
                    // Allow fallback on 400 per model compatibility rules
                    throw EvaModelUnavailableException(
                        httpCode = 400,
                        modelName = modelLabel,
                        message = apiMessage
                    )
                }
                404 -> throw EvaModelUnavailableException(
                    httpCode = 404,
                    modelName = modelLabel,
                    message = apiMessage
                )
                429 -> throw EvaRateLimitException("Quota khatam (429): $apiMessage")
                else -> throw EvaHttpException(httpCode = statusCode, rawMessage = apiMessage)
            }
        } finally {
            connection.disconnect()
        }
    }

    internal fun extractTextCandidate(responseJson: String): String {
        val root = JSONObject(responseJson)
        val candidates = root.optJSONArray("candidates")
            ?: throw EvaInvalidResponseException("JSON samajh nahi aaya", rawPayload = responseJson)
        val first = candidates.optJSONObject(0)
            ?: throw EvaInvalidResponseException("JSON samajh nahi aaya", rawPayload = responseJson)
        val parts = first.optJSONObject("content")?.optJSONArray("parts")
            ?: throw EvaInvalidResponseException("JSON samajh nahi aaya", rawPayload = responseJson)

        val text = buildString {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val t = part.optString("text", "")
                if (t.isNotEmpty()) append(t)
            }
        }.trim()

        if (text.isEmpty()) {
            throw EvaInvalidResponseException("JSON samajh nahi aaya", rawPayload = responseJson)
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

    internal fun extractTextPart(jsonStr: String): String {
        val root = JSONObject(jsonStr)
        val candidates = root.optJSONArray("candidates") ?: return ""
        val first = candidates.optJSONObject(0) ?: return ""
        val parts = first.optJSONObject("content")?.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val t = part.optString("text", "")
            if (t.isNotEmpty()) sb.append(t)
        }
        return sb.toString()
    }

    internal fun extractUsageMetadata(jsonStr: String): TokenUsage {
        val root = JSONObject(jsonStr)
        val usage = root.optJSONObject("usageMetadata") ?: return TokenUsage()
        return TokenUsage(
            promptTokens = usage.optLong("promptTokenCount", 0L),
            candidateTokens = usage.optLong("candidatesTokenCount", 0L),
            totalTokens = usage.optLong("totalTokenCount", 0L)
        )
    }

    internal fun extractGroundingSources(jsonStr: String): List<String> {
        val root = JSONObject(jsonStr)
        val candidates = root.optJSONArray("candidates") ?: return emptyList()
        val first = candidates.optJSONObject(0) ?: return emptyList()
        val meta = first.optJSONObject("groundingMetadata") ?: return emptyList()
        val chunks = meta.optJSONArray("groundingChunks") ?: return emptyList()
        val list = ArrayList<String>()
        for (i in 0 until chunks.length()) {
            val web = chunks.optJSONObject(i)?.optJSONObject("web") ?: continue
            val title = web.optString("title", "").trim()
            val uri = web.optString("uri", "").trim()
            val label = title.ifBlank { uri }
            if (label.isNotBlank()) list.add(label)
        }
        return list.distinct().take(4)
    }

    private fun parseApiErrorMessage(body: String): String {
        return runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message")
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: body.take(160).ifBlank { "Unknown error" }
    }
}

data class TokenUsage(
    val promptTokens: Long = 0L,
    val candidateTokens: Long = 0L,
    val totalTokens: Long = 0L
)

data class StreamingVisionChunk(
    val incrementalText: String,
    val accumulatedText: String,
    val isFirstToken: Boolean
)

data class StreamingVisionOutcome(
    val fullRawText: String,
    val firstTokenLatencyMs: Long,
    val totalLatencyMs: Long,
    val promptTokens: Long = 0L,
    val candidateTokens: Long = 0L,
    val totalTokens: Long = 0L,
    val groundingSources: List<String> = emptyList()
)
