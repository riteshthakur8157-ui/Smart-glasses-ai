package com.example.ai

import android.graphics.Bitmap
import android.util.Base64
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class ConnectionTestResult(
    val success: Boolean,
    val message: String,
    val latencyMs: Long,
    val discoveredModels: List<String> = emptyList(),
    val modelAvailable: Boolean = false
)

/**
 * Direct REST client for Gemini Developer API (v1beta).
 * Strictly separated from Firebase AI Logic and passes API key only via x-goog-api-key header.
 */
class GeminiDeveloperApiClient(
    private val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta"
) {

    suspend fun generateContentJson(
        apiKey: String,
        modelId: String,
        systemInstruction: String,
        userPrompt: String,
        cameraFrame: Bitmap?,
        temperature: Float,
        maxOutputTokens: Int,
        timeoutSeconds: Int,
        schemaJson: JSONObject
    ): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            throw EvaMissingApiKeyException()
        }
        val cleanModel = modelId.trim().removePrefix("models/")
        val encodedModel = URLEncoder.encode(cleanModel, "UTF-8")
        val endpoint = "$baseUrl/models/$encodedModel:generateContent"

        val partsArray = JSONArray()
        if (cameraFrame != null && !cameraFrame.isRecycled && cameraFrame.width > 0 && cameraFrame.height > 0) {
            val jpegBytes = ByteArrayOutputStream().use { out ->
                cameraFrame.compress(Bitmap.CompressFormat.JPEG, 82, out)
                out.toByteArray()
            }
            val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            partsArray.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", b64)
                )
            )
        }
        partsArray.put(JSONObject().put("text", userPrompt))

        val payload = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemInstruction))
                )
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", partsArray)
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", temperature.toDouble())
                    .put("maxOutputTokens", maxOutputTokens)
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", schemaJson)
            )

        val timeoutMs = timeoutSeconds.coerceIn(10, 60) * 1000
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = minOf(15_000, timeoutMs)
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("x-goog-api-key", apiKey)
        }

        try {
            conn.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val rawBody = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (code !in 200..299) {
                throw mapHttpError(code, rawBody, cleanModel)
            }

            val root = JSONObject(rawBody)
            val promptFeedback = root.optJSONObject("promptFeedback")
            val blockReason = promptFeedback?.optString("blockReason", "")?.trim().orEmpty()
            if (blockReason.isNotEmpty()) {
                throw EvaDeveloperApiException(
                    httpStatus = code,
                    message = "Request blocked by safety filters ($blockReason).",
                    isTransient = false
                )
            }

            val candidates = root.optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                throw EvaInvalidResponseException("Gemini Developer API returned no response candidates.")
            }
            val first = candidates.getJSONObject(0)
            val finishReason = first.optString("finishReason", "")
            if (finishReason == "SAFETY" || finishReason == "RECITATION") {
                throw EvaDeveloperApiException(
                    httpStatus = code,
                    message = "Response filtered ($finishReason). Rephrase and retry.",
                    isTransient = false
                )
            }

            val contentObj = first.optJSONObject("content")
            val parts = contentObj?.optJSONArray("parts")
            val text = buildString {
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val t = parts.getJSONObject(i).optString("text", "")
                        if (t.isNotEmpty()) append(t)
                    }
                }
            }
            if (text.isBlank()) {
                throw EvaInvalidResponseException("Gemini Developer API returned empty response text.")
            }
            text
        } finally {
            conn.disconnect()
        }
    }

    suspend fun testConnection(
        apiKey: String,
        selectedModelId: String,
        timeoutSeconds: Int = 15
    ): ConnectionTestResult = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext ConnectionTestResult(
                success = false,
                message = "No API key saved. Enter a Gemini Developer API key first.",
                latencyMs = 0L,
                modelAvailable = false
            )
        }

        val startMs = System.currentTimeMillis()
        val timeoutMs = timeoutSeconds.coerceIn(10, 30) * 1000
        val conn = (URL("$baseUrl/models?pageSize=50").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = minOf(12_000, timeoutMs)
            readTimeout = timeoutMs
            setRequestProperty("x-goog-api-key", apiKey)
        }

        try {
            val code = conn.responseCode
            val latency = System.currentTimeMillis() - startMs
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val rawBody = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (code !in 200..299) {
                val mapped = mapHttpError(code, rawBody, selectedModelId)
                EvaLogger.warn("DEV_API", "test_connection_failed", "http" to code, "latencyMs" to latency)
                return@withContext ConnectionTestResult(
                    success = false,
                    message = mapped.message,
                    latencyMs = latency,
                    modelAvailable = false
                )
            }

            val root = JSONObject(rawBody)
            val modelsArr = root.optJSONArray("models")
            val generateModels = buildList {
                if (modelsArr != null) {
                    for (i in 0 until modelsArr.length()) {
                        val obj = modelsArr.getJSONObject(i)
                        val name = obj.optString("name", "").removePrefix("models/").trim()
                        val methods = obj.optJSONArray("supportedGenerationMethods")
                        var supportsGen = false
                        if (methods != null) {
                            for (m in 0 until methods.length()) {
                                if (methods.optString(m) == "generateContent") {
                                    supportsGen = true
                                    break
                                }
                            }
                        }
                        if (name.isNotBlank() && supportsGen) {
                            add(name)
                        }
                    }
                }
            }

            val targetClean = selectedModelId.trim().removePrefix("models/")
            val hasModel = generateModels.any { it.equals(targetClean, ignoreCase = true) }
            val statusMessage = if (hasModel) {
                "Connected (${latency}ms) · Model $targetClean available"
            } else {
                "Connected (${latency}ms) · Warning: $targetClean not listed in key's models"
            }
            EvaLogger.info("DEV_API", "test_connection_ok", "latencyMs" to latency, "modelCount" to generateModels.size)

            ConnectionTestResult(
                success = true,
                message = statusMessage,
                latencyMs = latency,
                discoveredModels = generateModels,
                modelAvailable = hasModel
            )
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - startMs
            EvaLogger.error("DEV_API", "test_connection_error", throwable = e)
            ConnectionTestResult(
                success = false,
                message = EvaAiErrorClassifier.formatUserErrorMessage(e),
                latencyMs = latency,
                modelAvailable = false
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun mapHttpError(code: Int, rawBody: String, modelId: String): EvaDeveloperApiException {
        val apiMsg = runCatching {
            JSONObject(rawBody).optJSONObject("error")?.optString("message", "").orEmpty()
        }.getOrDefault("").let(EvaLogger::redact)

        return when (code) {
            400 -> EvaDeveloperApiException(
                httpStatus = code,
                message = if (apiMsg.contains("API_KEY_INVALID", ignoreCase = true) || apiMsg.contains("API key", ignoreCase = true)) {
                    "Invalid Gemini Developer API key. Verify your key in EVA Settings."
                } else {
                    apiMsg.ifBlank { "Invalid request to Gemini Developer API (HTTP 400)." }
                },
                isTransient = false
            )
            401, 403 -> EvaDeveloperApiException(
                httpStatus = code,
                message = "API key rejected (HTTP $code). Verify key permissions and Generative Language API access.",
                isTransient = false
            )
            404 -> EvaDeveloperApiException(
                httpStatus = code,
                message = "Model '$modelId' was not found on Gemini Developer API (HTTP 404). Choose another model in Settings.",
                isTransient = false
            )
            429 -> EvaDeveloperApiException(
                httpStatus = code,
                message = "Gemini Developer API quota/rate limit exceeded (HTTP 429). Wait and retry.",
                isTransient = true
            )
            500, 502, 503, 504 -> EvaDeveloperApiException(
                httpStatus = code,
                message = "Gemini Developer API temporarily unavailable (HTTP $code). Retry shortly.",
                isTransient = true
            )
            else -> EvaDeveloperApiException(
                httpStatus = code,
                message = apiMsg.ifBlank { "Gemini Developer API error (HTTP $code)." },
                isTransient = false
            )
        }
    }

    companion object {
        fun buildHudRestSchema(): JSONObject = JSONObject(
            """
            {
              "type": "OBJECT",
              "properties": {
                "mode": {
                  "type": "STRING",
                  "enum": ["vision", "conversate", "translate", "teleprompt", "navigate", "weather", "notes", "dashboard"]
                },
                "bounding_box": {
                  "type": "ARRAY",
                  "nullable": true,
                  "items": { "type": "NUMBER" }
                },
                "object_label": { "type": "STRING", "nullable": true },
                "hud_title": { "type": "STRING" },
                "hud_lines": {
                  "type": "ARRAY",
                  "items": { "type": "STRING" }
                },
                "vision_details": {
                  "type": "OBJECT",
                  "nullable": true,
                  "properties": {
                    "main_object": { "type": "STRING", "nullable": true },
                    "other_objects": {
                      "type": "ARRAY",
                      "nullable": true,
                      "items": { "type": "STRING" }
                    },
                    "description": { "type": "STRING", "nullable": true },
                    "position": { "type": "STRING", "nullable": true },
                    "visible_text": { "type": "STRING", "nullable": true },
                    "scene": { "type": "STRING", "nullable": true },
                    "safety": { "type": "STRING", "nullable": true }
                  }
                },
                "device_action": {
                  "type": "OBJECT",
                  "properties": {
                    "type": {
                      "type": "STRING",
                      "enum": ["save_note", "start_recording", "stop_recording", "open_navigation", "clear_hud", "none"]
                    },
                    "payload": { "type": "STRING" }
                  },
                  "required": ["type", "payload"]
                },
                "spoken_reply": { "type": "STRING" }
              },
              "required": ["mode", "hud_title", "hud_lines", "device_action", "spoken_reply"]
            }
            """.trimIndent()
        )

        fun buildTelepromptRestSchema(): JSONObject = JSONObject(
            """
            {
              "type": "OBJECT",
              "properties": {
                "title": { "type": "STRING" },
                "body": { "type": "STRING" }
              },
              "required": ["title", "body"]
            }
            """.trimIndent()
        )
    }
}
