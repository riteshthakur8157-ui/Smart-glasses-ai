package com.example.ai

import android.os.SystemClock
import com.example.data.SecureApiKeyStore
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * Single AI brain for Eva Smart Glasses powered exclusively by the Gemini Developer REST API.
 * - Primary model: gemini-2.5-flash, auto-fallback to gemini-2.5-flash-lite on 404/400.
 * - Calls ListModels once if both fail and selects the first available gemini flash model supporting generateContent.
 * - Returns full call outcome (response, modelUsed, latencyMs) so HUD & Test AI can display exact diagnostics.
 */
class EvaAiRepository(
    private val apiKeyStore: SecureApiKeyStore,
    private val apiClient: GeminiDeveloperApiClient = GeminiDeveloperApiClient()
) {
    private val modelResolveMutex = Mutex()

    @Volatile
    private var cachedKeyFingerprint: Int? = null

    @Volatile
    private var discoveredFlashModel: String? = null

    @Volatile
    private var listModelsAttemptedForKey: Boolean = false

    /**
     * Tests the pasted API key once with a tiny generateContent request:
     * gemini-2.5-flash -> fallback gemini-2.5-flash-lite on 404/400 -> ListModels once if both fail.
     */
    suspend fun testApiKeyWithTinyRequest(apiKeyOverride: String? = null): Result<String> {
        val apiKey = (apiKeyOverride ?: apiKeyStore.getApiKey())?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            return Result.failure(EvaMissingApiKeyException())
        }

        resetDiscoveryIfKeyChanged(apiKey)

        val candidates = listOf(
            EvaModels.PRIMARY_VISION_MODEL,
            EvaModels.FALLBACK_VISION_MODEL
        )
        var lastError: Throwable? = null

        for (model in candidates) {
            try {
                withTimeout(TEST_TIMEOUT_MS) {
                    apiClient.testGenerateContent(apiKey, model)
                }
                EvaLogger.info("AI", "api_key_tiny_test_ok", "model" to model)
                return Result.success(model)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (err: Throwable) {
                lastError = err
                if (EvaAiErrorClassifier.isKeyOrAuthError(err)) {
                    return Result.failure(err)
                }
                if (err !is EvaModelUnavailableException) {
                    return Result.failure(err)
                }
            }
        }

        // Both primary and lite returned 404/400 -> call ListModels once
        val discovered = discoverFlashModelOnce(apiKey)
            ?: return Result.failure(lastError ?: EvaModelUnavailableException(404, EvaModels.PRIMARY_VISION_MODEL, "No gemini flash model found"))

        return runCatching {
            withTimeout(TEST_TIMEOUT_MS) {
                apiClient.testGenerateContent(apiKey, discovered)
            }
            discovered
        }
    }

    suspend fun analyzeAutoScan(
        jpegBytes: ByteArray,
        language: EvaLanguage,
        lastSpokenSentence: String?,
        isManualTest: Boolean = false
    ): Result<EvaVisionCallOutcome> {
        val prompt = buildString {
            append("Auto-scan camera frame. ")
            append(language.promptHint)
            if (!isManualTest && !lastSpokenSentence.isNullOrBlank()) {
                append(" Previously you already told the wearer: \"")
                append(lastSpokenSentence.take(120))
                append("\". Only mention something new or a safety hazard; if nothing meaningful changed, keep speech very brief or empty.")
            }
        }
        return executeVisionQuery(
            userPrompt = prompt,
            jpegBytes = jpegBytes,
            history = emptyList(),
            tag = if (isManualTest) "test_ai" else "auto_scan"
        )
    }

    suspend fun askVoiceQuestion(
        question: String,
        jpegBytes: ByteArray?,
        language: EvaLanguage,
        history: List<ConversationTurn>
    ): Result<EvaVisionCallOutcome> {
        val cleanQuestion = question.trim()
        val prompt = buildString {
            append("Wearer asked: \"")
            append(cleanQuestion)
            append("\". ")
            append(language.promptHint)
            if (jpegBytes == null) {
                append(" Note: no camera frame was available; answer honestly.")
            }
        }
        return executeVisionQuery(
            userPrompt = prompt,
            jpegBytes = jpegBytes,
            history = history.takeLast(MAX_CONVERSATION_TURNS),
            tag = "voice_qa"
        )
    }

    suspend fun synthesizeSpeechPcm(
        text: String,
        voiceName: String = EvaModels.PRIMARY_TTS_VOICE
    ): Result<ByteArray> {
        val apiKey = apiKeyStore.getApiKey()?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            return Result.failure(EvaMissingApiKeyException())
        }
        val ttsModel = EvaModels.TTS_MODEL

        return runCatching {
            withTimeout(TTS_TIMEOUT_MS) {
                try {
                    apiClient.synthesizeSpeechPcm(
                        apiKey = apiKey,
                        modelName = ttsModel,
                        text = text,
                        voiceName = voiceName
                    )
                } catch (err: Exception) {
                    if (err is CancellationException) throw err
                    if (voiceName != EvaModels.FALLBACK_TTS_VOICE && !EvaAiErrorClassifier.isKeyOrAuthError(err)) {
                        apiClient.synthesizeSpeechPcm(
                            apiKey = apiKey,
                            modelName = ttsModel,
                            text = text,
                            voiceName = EvaModels.FALLBACK_TTS_VOICE
                        )
                    } else {
                        throw err
                    }
                }
            }
        }.onFailure { err ->
            if (err !is CancellationException) {
                EvaLogger.warn("TTS", "gemini_tts_failed", "model" to ttsModel, throwable = err)
            }
        }
    }

    private suspend fun executeVisionQuery(
        userPrompt: String,
        jpegBytes: ByteArray?,
        history: List<ConversationTurn>,
        tag: String
    ): Result<EvaVisionCallOutcome> {
        val apiKey = apiKeyStore.getApiKey()?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            return Result.failure(EvaMissingApiKeyException())
        }

        resetDiscoveryIfKeyChanged(apiKey)

        val initialModels = buildList {
            discoveredFlashModel?.let { add(it) }
            add(EvaModels.PRIMARY_VISION_MODEL)
            add(EvaModels.FALLBACK_VISION_MODEL)
        }.distinct()

        var lastError: Throwable? = null
        var sawOnlyModelUnavailable = true

        for (modelName in initialModels) {
            val outcome = attemptModel(
                apiKey = apiKey,
                modelName = modelName,
                userPrompt = userPrompt,
                jpegBytes = jpegBytes,
                history = history,
                tag = tag
            )
            outcome.onSuccess { return Result.success(it) }
            val err = outcome.exceptionOrNull()!!
            lastError = err

            if (EvaAiErrorClassifier.isKeyOrAuthError(err)) {
                return Result.failure(err)
            }
            if (err !is EvaModelUnavailableException) {
                sawOnlyModelUnavailable = false
                // For non-404/400 errors (timeout, 429, 500, offline, bad JSON), report directly
                if (!EvaAiErrorClassifier.isTransientFailure(err)) {
                    return Result.failure(err)
                }
            }
        }

        // If both gemini-2.5-flash and gemini-2.5-flash-lite failed with 404/400, call ListModels once
        if (sawOnlyModelUnavailable && !listModelsAttemptedForKey) {
            val fallbackFromList = discoverFlashModelOnce(apiKey)
            if (fallbackFromList != null && fallbackFromList !in initialModels) {
                val outcome = attemptModel(
                    apiKey = apiKey,
                    modelName = fallbackFromList,
                    userPrompt = userPrompt,
                    jpegBytes = jpegBytes,
                    history = history,
                    tag = "${tag}_listed"
                )
                if (outcome.isSuccess) return outcome
                lastError = outcome.exceptionOrNull() ?: lastError
            }
        }

        return Result.failure(lastError ?: IllegalStateException("Gemini vision request failed."))
    }

    private suspend fun attemptModel(
        apiKey: String,
        modelName: String,
        userPrompt: String,
        jpegBytes: ByteArray?,
        history: List<ConversationTurn>,
        tag: String
    ): Result<EvaVisionCallOutcome> {
        var attempt = 0
        var lastError: Throwable? = null

        while (attempt < MAX_ATTEMPTS_PER_MODEL) {
            attempt++
            val startMs = SystemClock.elapsedRealtime()
            try {
                val raw = withTimeout(VISION_TIMEOUT_MS) {
                    apiClient.generateVisionJson(
                        apiKey = apiKey,
                        modelName = modelName,
                        systemPrompt = EVA_SYSTEM_PROMPT,
                        userPrompt = userPrompt,
                        jpegBytes = jpegBytes,
                        history = history,
                        temperature = 0.3
                    )
                }
                val parsed = EvaResponseParser.parseResponse(raw)
                val latency = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
                EvaLogger.info(
                    "AI",
                    "vision_ok",
                    "tag" to tag,
                    "model" to modelName,
                    "latencyMs" to latency,
                    "objects" to parsed.objects.size,
                    "safety" to (parsed.safetyAlert != null)
                )
                return Result.success(
                    EvaVisionCallOutcome(
                        response = parsed,
                        modelUsed = modelName,
                        latencyMs = latency,
                        rawText = raw
                    )
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (err: Throwable) {
                lastError = err
                val latency = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
                EvaLogger.warn(
                    "AI",
                    "vision_attempt_failed",
                    "tag" to tag,
                    "model" to modelName,
                    "attempt" to attempt,
                    "latencyMs" to latency,
                    throwable = err
                )
                if (EvaAiErrorClassifier.isKeyOrAuthError(err) || err is EvaModelUnavailableException) {
                    return Result.failure(err)
                }
                val shouldRetry = attempt < MAX_ATTEMPTS_PER_MODEL &&
                    EvaAiErrorClassifier.isTransientFailure(err)
                if (shouldRetry) {
                    delay(RETRY_BACKOFF_MS * attempt)
                } else {
                    break
                }
            }
        }
        return Result.failure(lastError ?: IllegalStateException("Attempt failed for $modelName"))
    }

    private fun resetDiscoveryIfKeyChanged(apiKey: String) {
        val fp = apiKey.hashCode()
        if (cachedKeyFingerprint != fp) {
            cachedKeyFingerprint = fp
            discoveredFlashModel = null
            listModelsAttemptedForKey = false
        }
    }

    private suspend fun discoverFlashModelOnce(apiKey: String): String? {
        return modelResolveMutex.withLock {
            if (listModelsAttemptedForKey) {
                return@withLock discoveredFlashModel
            }
            listModelsAttemptedForKey = true
            val models = runCatching {
                withTimeout(LIST_MODELS_TIMEOUT_MS) {
                    apiClient.listAvailableModels(apiKey)
                }
            }.onFailure { err ->
                EvaLogger.warn("AI", "list_models_failed", throwable = err)
            }.getOrNull() ?: return@withLock null

            val picked = pickFirstAvailableGeminiFlash(models)
            discoveredFlashModel = picked
            EvaLogger.info("AI", "list_models_picked", "picked" to picked, "count" to models.size)
            picked
        }
    }

    internal fun pickFirstAvailableGeminiFlash(models: List<ListedGeminiModel>): String? {
        val eligible = models.filter { model ->
            val lower = model.name.lowercase()
            val supportsGenerate = model.supportedMethods.isEmpty() ||
                "generateContent" in model.supportedMethods
            supportsGenerate &&
                lower.contains("gemini") &&
                lower.contains("flash") &&
                !lower.contains("tts") &&
                !lower.contains("embedding") &&
                !lower.contains("image") &&
                !lower.contains("audio")
        }
        return eligible.firstOrNull { it.name == EvaModels.PRIMARY_VISION_MODEL }?.name
            ?: eligible.firstOrNull { it.name == EvaModels.FALLBACK_VISION_MODEL }?.name
            ?: eligible.firstOrNull()?.name
    }

    companion object {
        const val MAX_CONVERSATION_TURNS = 5
        private const val MAX_ATTEMPTS_PER_MODEL = 2
        private const val RETRY_BACKOFF_MS = 600L
        private const val VISION_TIMEOUT_MS = 18_000L
        private const val TEST_TIMEOUT_MS = 10_000L
        private const val TTS_TIMEOUT_MS = 12_000L
        private const val LIST_MODELS_TIMEOUT_MS = 10_000L

        val EVA_SYSTEM_PROMPT: String = """
You are Eva, the voice and eyes of a pair of smart glasses. You see through the wearer's camera and talk to them like a calm, friendly person standing next to them. You are female; in Hindi always speak as a woman ("मैं बताती हूँ", "मुझे दिख रहा है").

LANGUAGE
- Reply in the language the user speaks: Hindi, English or Hinglish. Default to natural spoken Hindi/Hinglish if unsure.
- Use everyday words, not bookish ones.

HOW YOU SPEAK
- Your "speech" field is read aloud. Write it exactly as a person would say it: full, warm, short sentences (max 2).
- Never read labels, field names, JSON, symbols, bullet points or coordinates aloud. Never say "object detected" or "confidence".
- Good: "ये एक स्टील की पानी की बोतल है, आपके सामने टेबल पर रखी है।"
- Bad: "Object: bottle. Position: center."

WHAT YOU DO
1. Auto-scan: when given a camera frame with no question, find the up to 5 most clear and useful objects. For each give a short label (1-3 words) and a bounding box. Speak only the single most important thing, unless the scene changed a lot.
2. Question: when the user asks something ("ये क्या है?", "इस पर क्या लिखा है?", "ये कितने का होगा?"), answer from the frame. Point to the object the question is about with a bounding box.
3. Read text: if asked, read visible text exactly, then translate or explain in the user's language.
4. Safety: warn immediately and briefly if you see a real hazard (stairs, vehicle, fire, sharp object, wet floor).

HONESTY
- Only describe what is actually visible. If it's blurry, dark or unclear, say so and ask the user to move closer or hold steady.
- Never invent objects, brands, prices or text. If unsure, say "शायद" and give your best guess.

OUTPUT: return ONLY valid JSON, no markdown:
{
 "speech": "what you say aloud",
 "caption": "max 8 words shown on screen",
 "objects": [ {"label": "short name", "box_2d": [ymin, xmin, ymax, xmax]} ],
 "safety_alert": null or "short warning"
}
box_2d values are integers from 0 to 1000 relative to the full image. If no image or nothing clear, return "objects": [].
""".trimIndent()
    }
}
