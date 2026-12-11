package com.example.ai

import android.graphics.Bitmap
import com.example.diagnostics.EvaLogger
import com.example.hardware.CameraFrameHolder
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.APINotConfiguredException
import com.google.firebase.ai.type.ContentBlockedException
import com.google.firebase.ai.type.InvalidAPIKeyException
import com.google.firebase.ai.type.InvalidLocationException
import com.google.firebase.ai.type.InvalidStateException
import com.google.firebase.ai.type.PermissionMissingException
import com.google.firebase.ai.type.PromptBlockedException
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ResponseStoppedException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.SerializationException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ServiceDisabledException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.UnknownException
import com.google.firebase.ai.type.UnsupportedUserLocationException
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

private const val PRIMARY_MODEL = "gemini-4-hydrogen"
private const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val TOTAL_BUDGET_MS = 58_000L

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
    "timed out",
    "timeout",
    "connection reset",
    "broken pipe",
    "eof",
)

internal object EvaAiErrorClassifier {

    fun collectCauseChain(throwable: Throwable): List<Throwable> {
        val chain = ArrayList<Throwable>(6)
        var current: Throwable? = throwable
        while (current != null && chain.none { it === current } && chain.size < 10) {
            chain.add(current)
            current = current.cause
        }
        return chain
    }

    fun isTransientAiFailure(throwable: Throwable): Boolean {
        val chain = collectCauseChain(throwable)

        for (node in chain) {
            if (
                node is InvalidAPIKeyException ||
                node is APINotConfiguredException ||
                node is ServiceDisabledException ||
                node is UnsupportedUserLocationException ||
                node is InvalidLocationException ||
                node is PromptBlockedException ||
                node is ContentBlockedException ||
                node is SerializationException ||
                node is InvalidStateException ||
                node is PermissionMissingException
            ) {
                return false
            }
            if (node is ServerException) {
                val message = node.message.orEmpty().lowercase()
                if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                    return false
                }
            }
        }

        for (node in chain) {
            if (
                node is TimeoutCancellationException ||
                node is RequestTimeoutException ||
                node is QuotaExceededException ||
                node is IOException ||
                node is ClosedReceiveChannelException
            ) {
                return true
            }
            if (node is ServerException) {
                val message = node.message.orEmpty().lowercase()
                if (TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                    TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
                ) {
                    return true
                }
            }
            if (node is UnknownException) {
                val msg = node.message.orEmpty().lowercase()
                if (TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in msg }) {
                    return true
                }
            }
        }
        return false
    }

    fun formatUserErrorMessage(throwable: Throwable): String {
        val chain = collectCauseChain(throwable)
        val root = chain.lastOrNull() ?: throwable

        return when {
            chain.any { it is TimeoutCancellationException || it is RequestTimeoutException || it is SocketTimeoutException } ->
                "Eva AI request timed out. Tap Retry to query again."
            chain.any { it is UnknownHostException } ->
                "Unable to reach Eva AI servers. Check internet connectivity and tap Retry."
            chain.any { it is IOException || it is ClosedReceiveChannelException } ->
                "Network stream interrupted (${root::class.java.simpleName}). Tap Retry."
            chain.any { it is QuotaExceededException } ->
                "Eva AI rate limit reached temporarily. Wait a moment and tap Retry."
            chain.any { it is PromptBlockedException || it is ContentBlockedException } ->
                "Request was blocked by safety filters. Rephrase and try again."
            chain.any { it is APINotConfiguredException || it is ServiceDisabledException } ->
                root.message?.let(EvaLogger::redact)?.takeIf { it.isNotBlank() }
                    ?: "Firebase AI Logic service is not configured for this project."
            throwable is UnknownException -> {
                val rootType = root::class.java.simpleName.ifBlank { "Error" }
                val rootMsg = root.message?.let(EvaLogger::redact).orEmpty()
                if (root !== throwable && rootMsg.isNotBlank()) {
                    "Eva AI error ($rootType): $rootMsg"
                } else {
                    "Eva AI encountered an unexpected error ($rootType). Tap Retry."
                }
            }
            else ->
                throwable.localizedMessage?.let(EvaLogger::redact)?.takeIf { it.isNotBlank() }
                    ?: "Eva AI request failed."
        }
    }
}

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

interface EvaAiClient {
    suspend fun queryEvaHud(
        userPrompt: String,
        activeMode: HudMode,
        cameraFrame: Bitmap? = null,
        extraContext: String = ""
    ): EvaHudResponse

    suspend fun generateTelepromptScript(topic: String): Pair<String, String>
}

class EvaAiRepository : EvaAiClient {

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

    private suspend fun <T> runWithFallback(
        operationName: String,
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        val startMs = System.currentTimeMillis()
        try {
            val result = withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
            EvaLogger.info(
                "AI",
                "primary_success",
                "op" to operationName,
                "model" to PRIMARY_MODEL,
                "elapsedMs" to (System.currentTimeMillis() - startMs)
            )
            return result
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            EvaLogger.warn("AI", "primary_timeout", "op" to operationName, "timeoutMs" to PRIMARY_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ResponseStoppedException) {
            currentCoroutineContext().ensureActive()
            EvaLogger.warn("AI", "primary_stopped_early", "op" to operationName, throwable = e)
        } catch (e: Exception) {
            if (!EvaAiErrorClassifier.isTransientAiFailure(e)) {
                EvaLogger.error("AI", "primary_non_transient_error", "op" to operationName, throwable = e)
                throw e
            }
            EvaLogger.warn("AI", "primary_transient_failover", "op" to operationName, throwable = e)
            delay(350L)
        }

        val fallbackStartMs = System.currentTimeMillis()
        return try {
            val fallbackResult = withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
            EvaLogger.info(
                "AI",
                "fallback_success",
                "op" to operationName,
                "model" to FALLBACK_MODEL,
                "elapsedMs" to (System.currentTimeMillis() - fallbackStartMs)
            )
            fallbackResult
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val remainingBudgetMs = TOTAL_BUDGET_MS - (System.currentTimeMillis() - startMs)
            if (EvaAiErrorClassifier.isTransientAiFailure(e) &&
                e !is TimeoutCancellationException &&
                remainingBudgetMs >= 5_000L
            ) {
                EvaLogger.warn("AI", "fallback_retry_once", "op" to operationName, throwable = e)
                delay(500L)
                withTimeout(minOf(15_000L, remainingBudgetMs)) { block(fallback) }
            } else {
                throw e
            }
        }
    }

    override suspend fun queryEvaHud(
        userPrompt: String,
        activeMode: HudMode,
        cameraFrame: Bitmap?,
        extraContext: String
    ): EvaHudResponse {
        val safeFrame = cameraFrame
            ?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
            ?.let { frame ->
                if (frame.config == Bitmap.Config.ARGB_8888 && maxOf(frame.width, frame.height) <= 960) {
                    frame
                } else {
                    CameraFrameHolder.toCompressibleSoftwareFrame(frame)
                }
            }
        val promptContent = content {
            if (safeFrame != null) {
                image(safeFrame)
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

        val jsonText = runWithFallback(
            operationName = "hud_${activeMode.apiName}",
            primary = primaryHudModel,
            fallback = fallbackHudModel
        ) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(promptContent).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString()
        }

        return EvaResponseParser.parseHudResponse(jsonText, fallbackMode = activeMode)
    }

    override suspend fun generateTelepromptScript(topic: String): Pair<String, String> {
        val prompt = "Write a clear 45-second spoken teleprompter script about: $topic"
        val jsonText = runWithFallback(
            operationName = "teleprompt_generate",
            primary = primaryTelepromptModel,
            fallback = fallbackTelepromptModel
        ) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString()
        }
        return EvaResponseParser.parseTelepromptScript(jsonText)
    }
}
