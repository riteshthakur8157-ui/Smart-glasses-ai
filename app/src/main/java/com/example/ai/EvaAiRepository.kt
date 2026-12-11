package com.example.ai

import android.graphics.Bitmap
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val TAG = "EvaAiRepository"
private const val PRIMARY_MODEL = "gemini-4-hydrogen"
private const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

private const val EVA_SYSTEM_PROMPT = """
You are Eva, an AI AR HUD assistant for monochrome neon-green smart glasses (Even G2 style). You listen for the wake word "Hey Eva."

Your job is to analyze the camera frame (if provided) and user voice commands to deliver ultra-concise, actionable information projected onto a heads-up display.

Rules:
1. Respond strictly in valid JSON conforming to the required schema.
2. Keep hud_lines ultra-concise (each line max 12 words, 2 to 4 lines max) for effortless AR reading.
3. Match the user's language automatically (English, Hindi, or Hinglish).
4. When identifying a prominent object in an image, provide normalized bounding_box coordinates [ymin, xmin, ymax, xmax] scaled 0 to 1000 and a short object_label. If no image or no clear single object, set bounding_box and object_label to null.
5. Set device_action.type appropriately when the user asks to save a note ("save_note"), start/stop recording ("start_recording"/"stop_recording"), navigate somewhere ("open_navigation" with destination in payload), or clear HUD ("clear_hud"), otherwise "none".
6. Keep spoken_reply natural, brief, and warm (1-2 short sentences).
"""

class EvaAiRepository {

    private val evaHudSchema: Schema = Schema.obj(
        properties = mapOf(
            "mode" to Schema.enumeration(
                values = listOf(
                    "vision",
                    "conversate",
                    "translate",
                    "teleprompt",
                    "navigate",
                    "weather",
                    "notes",
                    "dashboard"
                ),
                description = "Active HUD mode matching the user request"
            ),
            "bounding_box" to Schema.array(
                items = Schema.double(),
                description = "Normalized bounding box [ymin, xmin, ymax, xmax] scaled 0..1000 when identifying an object, or null",
                nullable = true
            ),
            "object_label" to Schema.string(
                description = "Short object name or null",
                nullable = true
            ),
            "hud_title" to Schema.string(
                description = "Short uppercase HUD header (max 4 words)"
            ),
            "hud_lines" to Schema.array(
                items = Schema.string(),
                description = "2 to 4 ultra-concise HUD lines (max 12 words each)"
            ),
            "device_action" to Schema.obj(
                properties = mapOf(
                    "type" to Schema.enumeration(
                        values = listOf(
                            "save_note",
                            "start_recording",
                            "stop_recording",
                            "open_navigation",
                            "clear_hud",
                            "none"
                        ),
                        description = "Device action to trigger on the smart glasses"
                    ),
                    "payload" to Schema.string(
                        description = "Action payload such as note text or navigation destination, or empty string"
                    )
                )
            ),
            "spoken_reply" to Schema.string(
                description = "Natural concise voice reply matching the user's language"
            )
        )
    )

    private val telepromptSchema: Schema = Schema.obj(
        properties = mapOf(
            "title" to Schema.string(description = "Short title for the teleprompter script"),
            "body" to Schema.string(description = "Clean spoken teleprompter script formatted into short natural paragraphs")
        )
    )

    private fun createHudModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content { text(EVA_SYSTEM_PROMPT.trimIndent()) },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = evaHudSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private fun createTelepromptModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content {
                text("You write concise, natural-sounding teleprompter scripts for smart glasses presenters. Match the user's language (English, Hindi, or Hinglish).")
            },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = telepromptSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private val primaryHudModel: GenerativeModel by lazy {
        createHudModel(PRIMARY_MODEL, ThinkingLevel.LOW)
    }

    private val fallbackHudModel: GenerativeModel by lazy {
        createHudModel(FALLBACK_MODEL, ThinkingLevel.MINIMAL)
    }

    private val primaryTelepromptModel: GenerativeModel by lazy {
        createTelepromptModel(PRIMARY_MODEL, ThinkingLevel.LOW)
    }

    private val fallbackTelepromptModel: GenerativeModel by lazy {
        createTelepromptModel(FALLBACK_MODEL, ThinkingLevel.MINIMAL)
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient failure; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    /**
     * Core multimodal Eva query: accepts optional live camera frame + user voice/text prompt + current HUD mode context.
     */
    suspend fun queryEvaHud(
        userPrompt: String,
        activeMode: HudMode,
        cameraFrame: Bitmap? = null,
        extraContext: String = ""
    ): EvaHudResponse {
        val promptContent = content {
            if (cameraFrame != null) {
                image(cameraFrame)
            }
            text(
                buildString {
                    appendLine("Current HUD mode: ${activeMode.apiName}")
                    if (extraContext.isNotBlank()) {
                        appendLine("Context: $extraContext")
                    }
                    appendLine("User command: $userPrompt")
                }
            )
        }

        val jsonText = runWithFallback(primaryHudModel, fallbackHudModel) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(promptContent).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString()
        }

        if (jsonText.isBlank()) {
            error("Eva AI returned an empty response.")
        }
        return parseEvaHudJson(jsonText)
    }

    suspend fun generateTelepromptScript(topic: String): Pair<String, String> {
        val prompt = "Write a clear 45-second spoken teleprompter script about: $topic"
        val jsonText = runWithFallback(primaryTelepromptModel, fallbackTelepromptModel) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString()
        }
        if (jsonText.isBlank()) {
            error("Could not generate script.")
        }
        val json = JSONObject(jsonText)
        val title = json.optString("title", "AI Script").trim().ifBlank { "AI Script" }
        val body = json.optString("body", "").trim()
        if (body.isBlank()) {
            error("Generated script body was empty.")
        }
        return title to body
    }

    private fun parseEvaHudJson(jsonText: String): EvaHudResponse {
        val root = JSONObject(jsonText)
        val mode = root.optString("mode", "vision")
        val objectLabel = if (root.isNull("object_label")) {
            null
        } else {
            root.optString("object_label").takeIf { it.isNotBlank() && !it.equals("null", true) }
        }

        val bbox = if (root.isNull("bounding_box")) {
            null
        } else {
            val arr = root.optJSONArray("bounding_box")
            if (arr != null && arr.length() == 4) {
                val values = (0 until 4).map { idx -> arr.optDouble(idx, Double.NaN) }
                if (values.all { !it.isNaN() }) {
                    NormalizedBoundingBox.fromRawCoordinates(values)
                } else {
                    null
                }
            } else {
                null
            }
        }

        val hudTitle = root.optString("hud_title", "EVA HUD").trim().ifBlank { "EVA HUD" }
        val linesArr = root.optJSONArray("hud_lines")
        val hudLines = buildList {
            if (linesArr != null) {
                for (i in 0 until linesArr.length()) {
                    val line = linesArr.optString(i).trim()
                    if (line.isNotEmpty()) add(line)
                }
            }
        }

        val actionObj = root.optJSONObject("device_action")
        val actionType = DeviceActionType.fromWire(actionObj?.optString("type"))
        val actionPayload = actionObj?.optString("payload", "").orEmpty().trim()
        val spokenReply = root.optString("spoken_reply", "").trim()

        return EvaHudResponse(
            mode = mode,
            boundingBox = bbox,
            objectLabel = objectLabel,
            hudTitle = hudTitle,
            hudLines = hudLines,
            deviceAction = DeviceAction(type = actionType, payload = actionPayload),
            spokenReply = spokenReply
        )
    }
}
