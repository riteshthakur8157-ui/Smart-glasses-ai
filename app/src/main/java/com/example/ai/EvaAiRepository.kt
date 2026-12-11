package com.example.ai

import android.content.Context
import android.graphics.Bitmap
import com.example.data.SecureApiKeyStore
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

private const val FIREBASE_FALLBACK_MODEL = "gemini-3.5-flash-lite"
private const val FALLBACK_MIN_TIMEOUT_MS = 35_000L
private const val FALLBACK_MAX_TIMEOUT_MS = 45_000L

internal fun resolveAttemptTimeoutMs(
    configTimeoutSeconds: Int,
    attempt: Int,
    isFallbackModel: Boolean
): Long {
    val primaryMs = configTimeoutSeconds.coerceIn(10, 60) * 1000L
    if (attempt <= 0) return primaryMs
    return if (isFallbackModel) {
        maxOf(FALLBACK_MIN_TIMEOUT_MS, primaryMs).coerceAtMost(FALLBACK_MAX_TIMEOUT_MS)
    } else {
        maxOf(30_000L, primaryMs).coerceAtMost(60_000L)
    }
}

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|500|502|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403|404)\\b")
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
            if (node is EvaDeveloperApiException) {
                return node.isTransient
            }
            if (
                node is EvaMissingApiKeyException ||
                node is EvaFirebaseNotInitializedException ||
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

    fun isFatalAuthOrConfigFailure(throwable: Throwable): Boolean {
        val chain = collectCauseChain(throwable)
        return chain.any { node ->
            node is EvaMissingApiKeyException ||
                node is EvaFirebaseNotInitializedException ||
                node is InvalidAPIKeyException ||
                node is APINotConfiguredException ||
                node is ServiceDisabledException ||
                (node is EvaDeveloperApiException && node.httpStatus in setOf(401, 403, 404))
        }
    }

    fun formatUserErrorMessage(throwable: Throwable): String {
        val chain = collectCauseChain(throwable)
        val root = chain.lastOrNull() ?: throwable

        return when {
            chain.any { it is EvaMissingApiKeyException } ->
                chain.first { it is EvaMissingApiKeyException }.message
                    ?: "Gemini Developer API key not configured. Open Settings to enter a key."
            chain.any { it is EvaFirebaseNotInitializedException } ->
                chain.first { it is EvaFirebaseNotInitializedException }.message
                    ?: "Firebase initialization failed. Check google-services.json or switch to Gemini Developer API in Settings."
            chain.any { it is EvaDeveloperApiException } ->
                chain.first { it is EvaDeveloperApiException }.message ?: "Gemini Developer API request failed."
            chain.any { it is TimeoutCancellationException || it is RequestTimeoutException || it is SocketTimeoutException } ->
                "Eva AI request timed out. Tap Retry or switch to Gemini 3.5 Flash Lite in Settings for faster Vision."
            chain.any { it is UnknownHostException } ->
                "Unable to reach Eva AI servers. Check internet connectivity and tap Retry."
            chain.any { it is IOException || it is ClosedReceiveChannelException } ->
                "Network stream interrupted (${root::class.java.simpleName}). Tap Retry."
            chain.any { it is QuotaExceededException } ->
                "Eva AI quota/rate limit reached temporarily. Wait a moment and tap Retry."
            chain.any { it is InvalidAPIKeyException } ->
                "API key is invalid or unauthorized. Verify configuration in EVA Settings."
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

Your job is to analyze the camera frame (if provided) and user voice commands to deliver concise, accurate, actionable information projected onto a heads-up display.

Rules:
1. Respond strictly in valid JSON conforming to the required schema.
2. Keep hud_lines ultra-concise (each line max 12 words, 2 to 4 lines max) for effortless AR reading.
3. Match the user's language automatically (English, Hindi, or Hinglish).
4. Ground all descriptions strictly in what is actually visible in the camera frame. Never guess, fabricate objects, or invent confidence numbers.
5. When analyzing a camera frame, populate bounding_box [ymin, xmin, ymax, xmax] (0..1000), object_label, AND vision_details (main_object, other_objects, description, position, visible_text if readable text exists, scene, and safety only if a genuine caution applies). If no image or unclear, omit or set unused fields to null.
6. Set device_action.type appropriately when the user asks to save a note ("save_note"), start/stop recording ("start_recording"/"stop_recording"), navigate ("open_navigation" with destination payload), or clear HUD ("clear_hud"), otherwise "none".
7. Keep spoken_reply natural, brief, and warm (1-2 short sentences).
"""

interface EvaAiClient {
    suspend fun queryEvaHud(
        userPrompt: String,
        activeMode: HudMode,
        cameraFrame: Bitmap? = null,
        extraContext: String = "",
        config: AiTuningConfig = AiTuningConfig()
    ): EvaHudResponse

    suspend fun generateTelepromptScript(
        topic: String,
        config: AiTuningConfig = AiTuningConfig()
    ): Pair<String, String>

    suspend fun testConnection(config: AiTuningConfig): ConnectionTestResult =
        ConnectionTestResult(
            success = true,
            message = "Test client ready",
            latencyMs = 1L,
            modelAvailable = true
        )
}

private data class FirebaseModelCacheKey(
    val isTeleprompt: Boolean,
    val modelName: String,
    val temperatureTenths: Int,
    val maxOutputTokens: Int
)

class EvaAiRepository(
    private val context: Context,
    private val secureApiKeyStore: SecureApiKeyStore,
    private val developerApiClient: GeminiDeveloperApiClient = GeminiDeveloperApiClient()
) : EvaAiClient {

    private val appContext = context.applicationContext ?: context
    private val modelCache = ConcurrentHashMap<FirebaseModelCacheKey, GenerativeModel>()

    private val visionDetailsSchema: Schema = Schema.obj(
        properties = mapOf(
            "main_object" to Schema.string(description = "Primary visible object name or null", nullable = true),
            "other_objects" to Schema.array(
                items = Schema.string(),
                description = "Other clearly visible objects (max 5)",
                nullable = true
            ),
            "description" to Schema.string(description = "Concise factual visual description", nullable = true),
            "position" to Schema.string(description = "Position in view e.g. center, foreground-left", nullable = true),
            "visible_text" to Schema.string(description = "Exact legible OCR text seen in image, or null", nullable = true),
            "scene" to Schema.string(description = "Overall environment/scene or null", nullable = true),
            "safety" to Schema.string(description = "Safety caution only if a clear hazard is present", nullable = true)
        ),
        optionalProperties = listOf("other_objects", "position", "visible_text", "scene", "safety"),
        nullable = true
    )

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
                description = "Normalized bounding box [ymin, xmin, ymax, xmax] scaled 0..1000, or null",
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
            "vision_details" to visionDetailsSchema,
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
        ),
        optionalProperties = listOf("bounding_box", "object_label", "vision_details")
    )

    private val telepromptSchema: Schema = Schema.obj(
        properties = mapOf(
            "title" to Schema.string(description = "Short title for the teleprompter script"),
            "body" to Schema.string(description = "Clean spoken teleprompter script formatted into short natural paragraphs")
        )
    )

    private fun thinkingLevelForModel(modelName: String): ThinkingLevel =
        if (modelName.contains("lite", ignoreCase = true)) ThinkingLevel.MINIMAL else ThinkingLevel.LOW

    private fun getOrCreateFirebaseHudModel(modelName: String, config: AiTuningConfig): GenerativeModel {
        val temp = config.temperature.coerceIn(0.0f, 2.0f)
        val tokens = config.maxOutputTokens.coerceIn(512, 8192)
        val key = FirebaseModelCacheKey(
            isTeleprompt = false,
            modelName = modelName,
            temperatureTenths = kotlin.math.round(temp * 10f).toInt(),
            maxOutputTokens = tokens
        )
        return modelCache.getOrPut(key) {
            Firebase.ai.generativeModel(
                modelName = modelName,
                systemInstruction = content { text(EVA_SYSTEM_PROMPT.trimIndent()) },
                generationConfig = generationConfig {
                    temperature = temp
                    maxOutputTokens = tokens
                    responseMimeType = "application/json"
                    responseSchema = evaHudSchema
                    thinkingConfig = thinkingConfig {
                        thinkingLevel = thinkingLevelForModel(modelName)
                    }
                }
            )
        }
    }

    private fun getOrCreateFirebaseTelepromptModel(modelName: String, config: AiTuningConfig): GenerativeModel {
        val temp = config.temperature.coerceIn(0.0f, 2.0f)
        val tokens = config.maxOutputTokens.coerceIn(512, 8192)
        val key = FirebaseModelCacheKey(
            isTeleprompt = true,
            modelName = modelName,
            temperatureTenths = kotlin.math.round(temp * 10f).toInt(),
            maxOutputTokens = tokens
        )
        return modelCache.getOrPut(key) {
            Firebase.ai.generativeModel(
                modelName = modelName,
                systemInstruction = content {
                    text("You write concise, natural-sounding teleprompter scripts for smart glasses presenters. Match the user's language (English, Hindi, or Hinglish).")
                },
                generationConfig = generationConfig {
                    temperature = temp
                    maxOutputTokens = tokens
                    responseMimeType = "application/json"
                    responseSchema = telepromptSchema
                    thinkingConfig = thinkingConfig {
                        thinkingLevel = thinkingLevelForModel(modelName)
                    }
                }
            )
        }
    }

    internal suspend fun executeWithRetries(
        operationName: String,
        provider: AiProviderType,
        primaryModel: String,
        config: AiTuningConfig,
        callBlock: suspend (attemptModel: String, attemptTimeoutMs: Long) -> String
    ): String {
        val maxRetries = config.retryCount.coerceIn(0, 3)
        var lastError: Throwable? = null

        for (attempt in 0..maxRetries) {
            currentCoroutineContext().ensureActive()
            val isFallback = provider == AiProviderType.FIREBASE_AI_LOGIC &&
                attempt > 0 &&
                !primaryModel.equals(FIREBASE_FALLBACK_MODEL, ignoreCase = true)
            val modelToUse = if (isFallback) FIREBASE_FALLBACK_MODEL else primaryModel
            val attemptTimeoutMs = resolveAttemptTimeoutMs(
                configTimeoutSeconds = config.timeoutSeconds,
                attempt = attempt,
                isFallbackModel = isFallback
            )

            val attemptStart = System.currentTimeMillis()
            EvaLogger.info(
                "AI",
                "attempt_start",
                "provider" to provider.wireId,
                "op" to operationName,
                "model" to modelToUse,
                "attempt" to attempt,
                "timeoutMs" to attemptTimeoutMs,
                "fallback" to isFallback
            )
            try {
                val result = withTimeout(attemptTimeoutMs) { callBlock(modelToUse, attemptTimeoutMs) }
                EvaLogger.info(
                    "AI",
                    "query_success",
                    "provider" to provider.wireId,
                    "op" to operationName,
                    "model" to modelToUse,
                    "attempt" to attempt,
                    "elapsedMs" to (System.currentTimeMillis() - attemptStart)
                )
                return result
            } catch (e: CancellationException) {
                if (e is TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    lastError = e
                    EvaLogger.warn(
                        "AI",
                        "attempt_timeout",
                        "provider" to provider.wireId,
                        "op" to operationName,
                        "model" to modelToUse,
                        "attempt" to attempt,
                        "timeoutMs" to attemptTimeoutMs
                    )
                    if (attempt >= maxRetries) throw e
                    delay(250L)
                } else {
                    throw e
                }
            } catch (e: ResponseStoppedException) {
                currentCoroutineContext().ensureActive()
                lastError = e
                EvaLogger.warn("AI", "attempt_stopped_early", "model" to modelToUse, "attempt" to attempt, throwable = e)
                if (attempt >= maxRetries) throw e
                delay(250L)
            } catch (e: Exception) {
                lastError = e
                if (!EvaAiErrorClassifier.isTransientAiFailure(e) || attempt >= maxRetries) {
                    EvaLogger.error(
                        "AI",
                        "attempt_failed",
                        "provider" to provider.wireId,
                        "op" to operationName,
                        "model" to modelToUse,
                        "attempt" to attempt,
                        throwable = e
                    )
                    throw e
                }
                EvaLogger.warn(
                    "AI",
                    "attempt_transient_retry",
                    "provider" to provider.wireId,
                    "op" to operationName,
                    "model" to modelToUse,
                    "attempt" to attempt,
                    throwable = e
                )
                delay(350L * (attempt + 1))
            }
        }

        throw lastError ?: IllegalStateException("AI request failed without details.")
    }

    override suspend fun queryEvaHud(
        userPrompt: String,
        activeMode: HudMode,
        cameraFrame: Bitmap?,
        extraContext: String,
        config: AiTuningConfig
    ): EvaHudResponse = withContext(Dispatchers.IO) {
        val safeFrame = cameraFrame
            ?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
            ?.let { frame ->
                if (frame.config == Bitmap.Config.ARGB_8888 &&
                    maxOf(frame.width, frame.height) <= CameraFrameHolder.DEFAULT_VISION_MAX_DIM
                ) {
                    frame
                } else {
                    CameraFrameHolder.toCompressibleSoftwareFrame(
                        frame,
                        maxDimension = CameraFrameHolder.DEFAULT_VISION_MAX_DIM
                    )
                }
            }

        val combinedText = buildString {
            appendLine("Current HUD mode: ${activeMode.apiName}")
            appendLine("Camera frame attached: ${safeFrame != null}")
            if (extraContext.isNotBlank()) {
                appendLine("Context: $extraContext")
            }
            appendLine("User command: $userPrompt")
        }

        val jsonText = when (config.provider) {
            AiProviderType.FIREBASE_AI_LOGIC -> {
                FirebaseInitManager.requireInitialized(appContext)
                val jpegBytes = safeFrame?.let { CameraFrameHolder.encodeJpegBytes(it, quality = 78) }
                if (safeFrame != null) {
                    EvaLogger.info(
                        "VISION",
                        "frame_prepared",
                        "w" to safeFrame.width,
                        "h" to safeFrame.height,
                        "frameKB" to (jpegBytes?.size?.div(1024) ?: -1)
                    )
                }
                val promptContent = content {
                    if (jpegBytes != null) {
                        inlineData(jpegBytes, "image/jpeg")
                    } else if (safeFrame != null) {
                        image(safeFrame)
                    }
                    text(combinedText)
                }
                executeWithRetries(
                    operationName = "hud_${activeMode.apiName}",
                    provider = AiProviderType.FIREBASE_AI_LOGIC,
                    primaryModel = config.firebaseModelId,
                    config = config
                ) { attemptModel, _ ->
                    val model = getOrCreateFirebaseHudModel(attemptModel, config)
                    val buffer = StringBuilder()
                    model.generateContentStream(promptContent).collect { chunk ->
                        val delta = chunk.text
                        if (!delta.isNullOrEmpty()) {
                            buffer.append(delta)
                        }
                    }
                    val out = buffer.toString()
                    if (out.isBlank()) {
                        throw IOException("Empty response stream from $attemptModel")
                    }
                    out
                }
            }

            AiProviderType.GEMINI_DEVELOPER_API -> {
                val apiKey = secureApiKeyStore.getApiKey()
                    ?.takeIf { it.isNotBlank() }
                    ?: throw EvaMissingApiKeyException()

                executeWithRetries(
                    operationName = "hud_${activeMode.apiName}",
                    provider = AiProviderType.GEMINI_DEVELOPER_API,
                    primaryModel = config.developerApiModelId,
                    config = config
                ) { attemptModel, attemptTimeoutMs ->
                    developerApiClient.generateContentJson(
                        apiKey = apiKey,
                        modelId = attemptModel,
                        systemInstruction = EVA_SYSTEM_PROMPT.trimIndent(),
                        userPrompt = combinedText,
                        cameraFrame = safeFrame,
                        temperature = config.temperature,
                        maxOutputTokens = config.maxOutputTokens,
                        timeoutSeconds = (attemptTimeoutMs / 1000L).toInt(),
                        schemaJson = GeminiDeveloperApiClient.buildHudRestSchema()
                    )
                }
            }
        }

        EvaResponseParser.parseHudResponse(jsonText, fallbackMode = activeMode)
    }

    override suspend fun generateTelepromptScript(
        topic: String,
        config: AiTuningConfig
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val prompt = "Write a clear 45-second spoken teleprompter script about: $topic"
        val jsonText = when (config.provider) {
            AiProviderType.FIREBASE_AI_LOGIC -> {
                FirebaseInitManager.requireInitialized(appContext)
                executeWithRetries(
                    operationName = "teleprompt_generate",
                    provider = AiProviderType.FIREBASE_AI_LOGIC,
                    primaryModel = config.firebaseModelId,
                    config = config
                ) { attemptModel, _ ->
                    val model = getOrCreateFirebaseTelepromptModel(attemptModel, config)
                    val buffer = StringBuilder()
                    model.generateContentStream(prompt).collect { chunk ->
                        val delta = chunk.text
                        if (!delta.isNullOrEmpty()) {
                            buffer.append(delta)
                        }
                    }
                    val out = buffer.toString()
                    if (out.isBlank()) {
                        throw IOException("Empty response stream from $attemptModel")
                    }
                    out
                }
            }

            AiProviderType.GEMINI_DEVELOPER_API -> {
                val apiKey = secureApiKeyStore.getApiKey()
                    ?.takeIf { it.isNotBlank() }
                    ?: throw EvaMissingApiKeyException()

                executeWithRetries(
                    operationName = "teleprompt_generate",
                    provider = AiProviderType.GEMINI_DEVELOPER_API,
                    primaryModel = config.developerApiModelId,
                    config = config
                ) { attemptModel, attemptTimeoutMs ->
                    developerApiClient.generateContentJson(
                        apiKey = apiKey,
                        modelId = attemptModel,
                        systemInstruction = "You write concise, natural-sounding teleprompter scripts for smart glasses presenters. Match the user's language (English, Hindi, or Hinglish).",
                        userPrompt = prompt,
                        cameraFrame = null,
                        temperature = config.temperature,
                        maxOutputTokens = config.maxOutputTokens,
                        timeoutSeconds = (attemptTimeoutMs / 1000L).toInt(),
                        schemaJson = GeminiDeveloperApiClient.buildTelepromptRestSchema()
                    )
                }
            }
        }
        EvaResponseParser.parseTelepromptScript(jsonText)
    }

    override suspend fun testConnection(config: AiTuningConfig): ConnectionTestResult = withContext(Dispatchers.IO) {
        when (config.provider) {
            AiProviderType.GEMINI_DEVELOPER_API -> {
                val apiKey = secureApiKeyStore.getApiKey().orEmpty()
                developerApiClient.testConnection(
                    apiKey = apiKey,
                    selectedModelId = config.developerApiModelId,
                    timeoutSeconds = config.timeoutSeconds
                )
            }

            AiProviderType.FIREBASE_AI_LOGIC -> {
                val startMs = System.currentTimeMillis()
                try {
                    FirebaseInitManager.requireInitialized(appContext)
                    val status = FirebaseInitManager.status.value
                    val model = Firebase.ai.generativeModel(
                        modelName = config.firebaseModelId,
                        generationConfig = generationConfig {
                            maxOutputTokens = 64
                            thinkingConfig = thinkingConfig {
                                thinkingLevel = thinkingLevelForModel(config.firebaseModelId)
                            }
                        }
                    )
                    val reply = withTimeout(config.timeoutSeconds.coerceIn(10, 35) * 1000L) {
                        model.generateContent("Reply with the single word READY.")
                    }
                    val latency = System.currentTimeMillis() - startMs
                    val ok = !reply.text.isNullOrBlank()
                    val appCheckNote = if (status.appCheckConfigured) status.appCheckProviderLabel else "App Check pending"
                    ConnectionTestResult(
                        success = ok,
                        message = if (ok) {
                            "Firebase AI connected (${latency}ms) · $appCheckNote · ${config.firebaseModelId} ready"
                        } else {
                            "Firebase AI returned empty probe response."
                        },
                        latencyMs = latency,
                        modelAvailable = ok
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val latency = System.currentTimeMillis() - startMs
                    EvaLogger.error("FIREBASE", "connection_probe_failed", throwable = e)
                    ConnectionTestResult(
                        success = false,
                        message = EvaAiErrorClassifier.formatUserErrorMessage(e),
                        latencyMs = latency,
                        modelAvailable = false
                    )
                }
            }
        }
    }
}
