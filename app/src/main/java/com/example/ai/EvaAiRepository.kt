package com.example.ai

import com.example.data.SecureApiKeyStore
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * Single AI brain for Eva Smart Glasses powered exclusively by the Gemini Developer REST API.
 * - Verifies available models once via ListModels and falls back automatically.
 * - Uses gemini-2.5-flash (fallback gemini-2.5-flash-lite) for vision + voice Q&A.
 * - Uses gemini-2.5-flash-preview-tts for natural female speech synthesis.
 */
class EvaAiRepository(
    private val apiKeyStore: SecureApiKeyStore,
    private val apiClient: GeminiDeveloperApiClient = GeminiDeveloperApiClient()
) {
    private val modelResolveMutex = Mutex()

    @Volatile
    private var cachedKeyFingerprint: Int? = null

    @Volatile
    private var resolvedModels: ResolvedModels = ResolvedModels()

    suspend fun verifyApiKeyAndResolveModels(apiKeyOverride: String? = null): Result<ResolvedModels> {
        val apiKey = (apiKeyOverride ?: apiKeyStore.getApiKey())?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            return Result.failure(EvaMissingApiKeyException())
        }
        return runCatching {
            resolveModelsForKey(apiKey, forceRefresh = true)
        }
    }

    suspend fun analyzeAutoScan(
        jpegBytes: ByteArray,
        language: EvaLanguage,
        lastSpokenSentence: String?
    ): Result<EvaAiResponse> {
        val prompt = buildString {
            append("Auto-scan camera frame. ")
            append(language.promptHint)
            if (!lastSpokenSentence.isNullOrBlank()) {
                append(" Previously you already told the wearer: \"")
                append(lastSpokenSentence.take(120))
                append("\". Only mention something new or a safety hazard; if nothing meaningful changed, keep speech very brief or empty.")
            }
        }
        return executeVisionQuery(
            userPrompt = prompt,
            jpegBytes = jpegBytes,
            history = emptyList(),
            tag = "auto_scan"
        )
    }

    suspend fun askVoiceQuestion(
        question: String,
        jpegBytes: ByteArray?,
        language: EvaLanguage,
        history: List<ConversationTurn>
    ): Result<EvaAiResponse> {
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
        val models = resolveModelsIfNeeded(apiKey)
        val ttsModel = models.ttsModel
            ?: return Result.failure(EvaModelUnavailableException(EvaModels.TTS_MODEL, "Gemini TTS model unavailable"))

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
    ): Result<EvaAiResponse> {
        val apiKey = apiKeyStore.getApiKey()?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            return Result.failure(EvaMissingApiKeyException())
        }

        val models = resolveModelsIfNeeded(apiKey)
        val candidates = listOfNotNull(models.visionPrimary, models.visionFallback).distinct()
        var lastError: Throwable? = null

        for (modelName in candidates) {
            var attempt = 0
            while (attempt < MAX_ATTEMPTS_PER_MODEL) {
                attempt++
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
                    EvaLogger.info(
                        "AI",
                        "vision_ok",
                        "tag" to tag,
                        "model" to modelName,
                        "objects" to parsed.objects.size,
                        "safety" to (parsed.safetyAlert != null)
                    )
                    return Result.success(parsed)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (err: Throwable) {
                    lastError = err
                    EvaLogger.warn(
                        "AI",
                        "vision_attempt_failed",
                        "tag" to tag,
                        "model" to modelName,
                        "attempt" to attempt,
                        throwable = err
                    )
                    if (EvaAiErrorClassifier.isKeyOrAuthError(err)) {
                        return Result.failure(err)
                    }
                    if (err is EvaModelUnavailableException) {
                        // Switch immediately to fallback model
                        break
                    }
                    val shouldRetry = attempt < MAX_ATTEMPTS_PER_MODEL &&
                        (EvaAiErrorClassifier.isTransientFailure(err) || err is EvaInvalidResponseException)
                    if (shouldRetry) {
                        delay(RETRY_BACKOFF_MS * attempt)
                    } else {
                        break
                    }
                }
            }
        }

        return Result.failure(lastError ?: IllegalStateException("Gemini vision request failed."))
    }

    private suspend fun resolveModelsIfNeeded(apiKey: String): ResolvedModels {
        val fingerprint = apiKey.hashCode()
        if (cachedKeyFingerprint == fingerprint && resolvedModels.verifiedWithListModels) {
            return resolvedModels
        }
        return runCatching {
            resolveModelsForKey(apiKey, forceRefresh = false)
        }.getOrElse { err ->
            if (err is EvaApiKeyRejectedException) throw err
            EvaLogger.warn("AI", "list_models_fallback_defaults", throwable = err)
            resolvedModels
        }
    }

    private suspend fun resolveModelsForKey(apiKey: String, forceRefresh: Boolean): ResolvedModels {
        val fingerprint = apiKey.hashCode()
        return modelResolveMutex.withLock {
            if (!forceRefresh && cachedKeyFingerprint == fingerprint && resolvedModels.verifiedWithListModels) {
                return@withLock resolvedModels
            }
            val available = withTimeout(LIST_MODELS_TIMEOUT_MS) {
                apiClient.listAvailableModels(apiKey)
            }
            val selected = selectBestModels(available)
            cachedKeyFingerprint = fingerprint
            resolvedModels = selected
            EvaLogger.info(
                "AI",
                "models_resolved",
                "primary" to selected.visionPrimary,
                "fallback" to selected.visionFallback,
                "tts" to selected.ttsModel,
                "listedCount" to available.size
            )
            selected
        }
    }

    internal fun selectBestModels(available: Set<String>): ResolvedModels {
        if (available.isEmpty()) {
            return ResolvedModels(verifiedWithListModels = true)
        }
        val visionCandidates = listOf(
            EvaModels.PRIMARY_VISION_MODEL,
            EvaModels.FALLBACK_VISION_MODEL,
            "gemini-2.0-flash"
        )
        val matchedVision = visionCandidates.filter { it in available }
        val primary = matchedVision.firstOrNull()
            ?: available.firstOrNull { it.contains("flash") && !it.contains("tts") && !it.contains("embedding") }
            ?: EvaModels.PRIMARY_VISION_MODEL
        val fallback = matchedVision.drop(1).firstOrNull()
            ?: EvaModels.FALLBACK_VISION_MODEL.takeIf { it != primary }

        val tts = when {
            EvaModels.TTS_MODEL in available -> EvaModels.TTS_MODEL
            else -> available.firstOrNull { it.contains("tts") }
        }

        return ResolvedModels(
            visionPrimary = primary,
            visionFallback = fallback,
            ttsModel = tts,
            verifiedWithListModels = true
        )
    }

    companion object {
        const val MAX_CONVERSATION_TURNS = 5
        private const val MAX_ATTEMPTS_PER_MODEL = 2
        private const val RETRY_BACKOFF_MS = 700L
        private const val VISION_TIMEOUT_MS = 18_000L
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
