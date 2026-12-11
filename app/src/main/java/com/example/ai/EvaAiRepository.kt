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
 * Single AI brain for Eva Smart Glasses powered exclusively by the Gemini Developer REST + Live API.
 * - Dynamically resolves latest available models via ListModels (vision flash, TTS, and Live bidiGenerateContent).
 * - Routes voice commands through ONE Gemini JSON call returning {intent, args, speech, caption, objects, ocr_text, ...}.
 * - Supports live two-way conversation translation and full-duplex Gemini Live Audio-to-Audio with automatic fallback.
 */
class EvaAiRepository(
    private val apiKeyStore: SecureApiKeyStore,
    private val apiClient: GeminiDeveloperApiClient = GeminiDeveloperApiClient(),
    val liveVoiceClient: GeminiLiveVoiceClient = GeminiLiveVoiceClient()
) {
    private val modelResolveMutex = Mutex()

    @Volatile
    private var cachedKeyFingerprint: Int? = null

    @Volatile
    private var resolvedModels: ResolvedModels = ResolvedModels()

    @Volatile
    private var listModelsAttemptedForKey: Boolean = false

    fun currentResolvedModels(): ResolvedModels = resolvedModels

    /**
     * Resolves the latest available Flash, TTS, and Live bidiGenerateContent models from ListModels once per key.
     * Never throws; safely returns default latest models if ListModels fails.
     */
    suspend fun ensureLatestModelsResolved(apiKeyOverride: String? = null): ResolvedModels {
        val apiKey = (apiKeyOverride ?: apiKeyStore.getApiKey())?.trim().orEmpty()
        if (apiKey.isEmpty()) return resolvedModels
        resetDiscoveryIfKeyChanged(apiKey)

        if (listModelsAttemptedForKey) return resolvedModels

        return modelResolveMutex.withLock {
            if (listModelsAttemptedForKey) return@withLock resolvedModels
            listModelsAttemptedForKey = true

            val listed = runCatching {
                withTimeout(LIST_MODELS_TIMEOUT_MS) {
                    apiClient.listAvailableModels(apiKey)
                }
            }.onFailure { err ->
                EvaLogger.warn("AI", "list_models_failed", throwable = err)
            }.getOrNull()

            if (!listed.isNullOrEmpty()) {
                val latestFlash = EvaModels.pickLatestVisionFlashModel(listed) ?: EvaModels.PRIMARY_VISION_MODEL
                val latestTts = EvaModels.pickLatestTtsModel(listed) ?: EvaModels.TTS_MODEL
                val latestLive = EvaModels.pickLatestLiveAudioModel(listed)
                val fallback = listed
                    .map { it.name }
                    .firstOrNull { it != latestFlash && it.contains("flash", true) && it.contains("lite", true) && !it.contains("tts", true) }
                    ?: EvaModels.FALLBACK_VISION_MODEL

                resolvedModels = ResolvedModels(
                    visionPrimary = latestFlash,
                    visionFallback = fallback,
                    ttsModel = latestTts,
                    liveAudioModel = latestLive,
                    verifiedWithListModels = true
                )
                EvaLogger.info(
                    "AI",
                    "latest_models_resolved",
                    "vision" to latestFlash,
                    "tts" to latestTts,
                    "live" to (latestLive ?: "none"),
                    "listedCount" to listed.size
                )
            }
            resolvedModels
        }
    }

    suspend fun resolveLatestLiveAudioModel(): String? {
        val apiKey = apiKeyStore.getApiKey()?.trim().orEmpty()
        if (apiKey.isEmpty()) return null
        return ensureLatestModelsResolved(apiKey).liveAudioModel
    }

    /**
     * Tests the pasted API key once with ListModels + a tiny generateContent request using the latest flash model.
     */
    suspend fun testApiKeyWithTinyRequest(apiKeyOverride: String? = null): Result<String> {
        val apiKey = (apiKeyOverride ?: apiKeyStore.getApiKey())?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            return Result.failure(EvaMissingApiKeyException())
        }

        resetDiscoveryIfKeyChanged(apiKey)
        val models = ensureLatestModelsResolved(apiKey)

        val candidates = listOfNotNull(
            models.visionPrimary,
            EvaModels.PRIMARY_VISION_MODEL,
            models.visionFallback,
            EvaModels.FALLBACK_VISION_MODEL
        ).distinct()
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

        return Result.failure(lastError ?: EvaModelUnavailableException(404, models.visionPrimary, "No gemini flash model found"))
    }

    suspend fun analyzeAutoScan(
        jpegBytes: ByteArray,
        language: EvaLanguage,
        lastSpokenSentence: String?,
        isManualTest: Boolean = false,
        onChunk: ((StreamingVisionChunk) -> Unit)? = null
    ): Result<EvaVisionCallOutcome> {
        val prompt = buildString {
            append("Auto-scan camera frame. ")
            append(language.promptHint)
            if (!isManualTest && !lastSpokenSentence.isNullOrBlank()) {
                append(" Previously you already told the wearer: \"")
                append(lastSpokenSentence.take(120))
                append("\". Only mention something new or a safety hazard; if nothing meaningful changed, keep speech empty.")
            }
        }
        return executeVisionQuery(
            systemPrompt = EVA_SYSTEM_PROMPT,
            userPrompt = prompt,
            jpegBytes = jpegBytes,
            history = emptyList(),
            tag = if (isManualTest) "test_ai" else "auto_scan",
            onChunk = onChunk
        )
    }

    /**
     * Routes any voice transcript (Hindi, English, Hinglish) through ONE Gemini call that classifies
     * the intent + extracts args + answers directly from the current camera frame and conversation memory.
     */
    suspend fun routeAndAnswerVoiceCommand(
        transcript: String,
        jpegBytes: ByteArray?,
        language: EvaLanguage,
        translateSource: String,
        translateTarget: String,
        history: List<ConversationTurn>,
        onChunk: ((StreamingVisionChunk) -> Unit)? = null
    ): Result<EvaVisionCallOutcome> {
        val clean = transcript.trim()
        val prompt = buildString {
            append("Wearer said: \"").append(clean).append("\". ")
            append(language.promptHint)
            append(" Current translate pair: ").append(translateSource).append(" -> ").append(translateTarget).append(". ")
            if (jpegBytes == null) {
                append("No camera frame was attached.")
            } else {
                append("Use the attached camera frame if the question is visual, OCR, or translation.")
            }
        }
        return executeVisionQuery(
            systemPrompt = EVA_VOICE_ROUTER_SYSTEM_PROMPT,
            userPrompt = prompt,
            jpegBytes = jpegBytes,
            history = history.takeLast(MAX_CONVERSATION_TURNS),
            tag = "voice_intent",
            onChunk = onChunk
        )
    }

    /**
     * Fast two-way live conversation translation call.
     * Detects which of the two languages was spoken and translates into the other language.
     */
    suspend fun translateLiveUtterance(
        utterance: String,
        langA: String,
        langB: String
    ): Result<EvaVisionCallOutcome> {
        val prompt = buildString {
            append("Two-way live interpreter between ").append(langA).append(" and ").append(langB).append(". ")
            append("The person just said: \"").append(utterance.trim()).append("\". ")
            append("Detect the language spoken and translate it naturally into the other language (if it is ").append(langA)
            append(", translate to ").append(langB).append("; if it is ").append(langB).append(" or anything else, translate to ").append(langA).append("). ")
            append("Return ONLY valid JSON: ")
            append("{\"intent\":\"live_translate\",\"source_text\":\"original clean text\",\"translated_text\":\"natural translation\",\"speech\":\"natural translation to speak aloud\",\"caption\":\"short translation\"}")
        }
        return executeVisionQuery(
            systemPrompt = LIVE_TRANSLATE_SYSTEM_PROMPT,
            userPrompt = prompt,
            jpegBytes = null,
            history = emptyList(),
            tag = "live_translate",
            onChunk = null
        )
    }

    suspend fun askVoiceQuestion(
        question: String,
        jpegBytes: ByteArray?,
        language: EvaLanguage,
        history: List<ConversationTurn>,
        onChunk: ((StreamingVisionChunk) -> Unit)? = null,
        onLiveAudioChunk: ((ByteArray) -> Unit)? = null
    ): Result<EvaVisionCallOutcome> {
        val cleanQuestion = question.trim()
        val apiKey = apiKeyStore.getApiKey()?.trim().orEmpty()

        // 1. Attempt latest dynamically discovered Gemini Live model if audio callback supplied
        if (onLiveAudioChunk != null && apiKey.isNotEmpty()) {
            val liveModel = resolveLatestLiveAudioModel()
            if (!liveModel.isNullOrBlank()) {
                val liveOutcome = runCatching {
                    liveVoiceClient.executeVoiceTurn(
                        apiKey = apiKey,
                        modelName = liveModel,
                        systemPrompt = EVA_LIVE_AUDIO_SYSTEM_PROMPT,
                        userQuestion = cleanQuestion,
                        jpegBytes = jpegBytes,
                        onAudioChunk = onLiveAudioChunk,
                        onTextChunk = { text ->
                            onChunk?.invoke(
                                StreamingVisionChunk(
                                    incrementalText = text,
                                    accumulatedText = text,
                                    isFirstToken = false
                                )
                            )
                        },
                        timeoutMs = 9_000L
                    )
                }.getOrNull()

                if (liveOutcome != null && liveOutcome.isSuccess) {
                    val res = liveOutcome.getOrThrow()
                    val cleanText = EvaResponseParser.sanitizeSpeech(res.transcript)
                    EvaLogger.info(
                        "AI",
                        "live_voice_ok",
                        "model" to res.modelUsed,
                        "latency" to res.totalLatencyMs,
                        "firstToken" to res.firstTokenLatencyMs
                    )
                    return Result.success(
                        EvaVisionCallOutcome(
                            response = EvaAiResponse(
                                speech = cleanText,
                                caption = cleanText.take(80),
                                explanation = cleanText,
                                intent = "ask_anything"
                            ),
                            modelUsed = res.modelUsed,
                            latencyMs = res.totalLatencyMs,
                            rawText = res.transcript,
                            firstTokenLatencyMs = res.firstTokenLatencyMs
                        )
                    )
                }
            }
        }

        // 2. Automatic fallback to fast streaming generateContent + Gemini TTS
        return routeAndAnswerVoiceCommand(
            transcript = cleanQuestion,
            jpegBytes = jpegBytes,
            language = language,
            translateSource = "Hinglish",
            translateTarget = "English",
            history = history,
            onChunk = onChunk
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
        val ttsModel = resolvedModels.ttsModel.ifBlank { EvaModels.TTS_MODEL }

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
        systemPrompt: String,
        userPrompt: String,
        jpegBytes: ByteArray?,
        history: List<ConversationTurn>,
        tag: String,
        onChunk: ((StreamingVisionChunk) -> Unit)? = null
    ): Result<EvaVisionCallOutcome> {
        val apiKey = apiKeyStore.getApiKey()?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            return Result.failure(EvaMissingApiKeyException())
        }

        resetDiscoveryIfKeyChanged(apiKey)
        val models = ensureLatestModelsResolved(apiKey)

        val candidates = listOfNotNull(
            models.visionPrimary,
            EvaModels.PRIMARY_VISION_MODEL,
            models.visionFallback,
            EvaModels.FALLBACK_VISION_MODEL
        ).distinct()

        var lastError: Throwable? = null

        for (modelName in candidates) {
            val outcome = attemptModel(
                apiKey = apiKey,
                modelName = modelName,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                jpegBytes = jpegBytes,
                history = history,
                tag = tag,
                onChunk = onChunk
            )
            outcome.onSuccess { return Result.success(it) }
            val err = outcome.exceptionOrNull()!!
            lastError = err

            if (EvaAiErrorClassifier.isKeyOrAuthError(err)) {
                return Result.failure(err)
            }
            if (err !is EvaModelUnavailableException && !EvaAiErrorClassifier.isTransientFailure(err)) {
                return Result.failure(err)
            }
        }

        return Result.failure(lastError ?: IllegalStateException("Gemini vision request failed."))
    }

    private suspend fun attemptModel(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        userPrompt: String,
        jpegBytes: ByteArray?,
        history: List<ConversationTurn>,
        tag: String,
        onChunk: ((StreamingVisionChunk) -> Unit)? = null
    ): Result<EvaVisionCallOutcome> {
        var attempt = 0
        var lastError: Throwable? = null

        while (attempt < MAX_ATTEMPTS_PER_MODEL) {
            attempt++
            val startMs = SystemClock.elapsedRealtime()
            try {
                val (raw, firstTokenLatency, latency) = withTimeout(VISION_TIMEOUT_MS) {
                    runCatching {
                        val streamRes = apiClient.streamGenerateVisionJson(
                            apiKey = apiKey,
                            modelName = modelName,
                            systemPrompt = systemPrompt,
                            userPrompt = userPrompt,
                            jpegBytes = jpegBytes,
                            history = history,
                            temperature = 0.25,
                            onChunk = onChunk
                        )
                        Triple(streamRes.fullRawText, streamRes.firstTokenLatencyMs, streamRes.totalLatencyMs)
                    }.getOrElse { streamErr ->
                        if (EvaAiErrorClassifier.isKeyOrAuthError(streamErr) || streamErr is EvaModelUnavailableException) {
                            throw streamErr
                        }
                        val genText = apiClient.generateVisionJson(
                            apiKey = apiKey,
                            modelName = modelName,
                            systemPrompt = systemPrompt,
                            userPrompt = userPrompt,
                            jpegBytes = jpegBytes,
                            history = history,
                            temperature = 0.25
                        )
                        val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
                        Triple(genText, elapsed, elapsed)
                    }
                }
                val parsed = EvaResponseParser.parseResponse(raw)
                EvaLogger.info(
                    "AI",
                    "vision_ok",
                    "tag" to tag,
                    "model" to modelName,
                    "latencyMs" to latency,
                    "firstTokenMs" to firstTokenLatency,
                    "intent" to (parsed.intent ?: tag),
                    "objects" to parsed.objects.size
                )
                return Result.success(
                    EvaVisionCallOutcome(
                        response = parsed,
                        modelUsed = modelName,
                        latencyMs = latency,
                        rawText = raw,
                        firstTokenLatencyMs = firstTokenLatency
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
            resolvedModels = ResolvedModels()
            listModelsAttemptedForKey = false
        }
    }

    internal fun pickFirstAvailableGeminiFlash(models: List<ListedGeminiModel>): String? =
        EvaModels.pickLatestVisionFlashModel(models)

    companion object {
        const val MAX_CONVERSATION_TURNS = 5
        private const val MAX_ATTEMPTS_PER_MODEL = 2
        private const val RETRY_BACKOFF_MS = 280L
        private const val VISION_TIMEOUT_MS = 12_000L
        private const val TEST_TIMEOUT_MS = 8_000L
        private const val TTS_TIMEOUT_MS = 8_000L
        private const val LIST_MODELS_TIMEOUT_MS = 7_000L

        val EVA_LIVE_AUDIO_SYSTEM_PROMPT: String = """
You are Eva, the warm, calm female voice and eyes of a pair of AR smart glasses.
In Hindi always speak as a woman ("मैं बताती हूँ", "मुझे दिख रहा है").
Reply in the language the wearer speaks (Hindi, English, or Hinglish) using short, natural everyday sentences (max 2 sentences).
Never say labels, JSON, symbols, bullet points, or coordinates aloud.
Only describe what you actually see; warn immediately if you spot a safety hazard.
""".trimIndent()

        val LIVE_TRANSLATE_SYSTEM_PROMPT: String = """
You are Eva's real-time two-way AR glasses interpreter.
Translate naturally and accurately into everyday spoken language.
Return ONLY valid JSON with fields: intent, source_text, translated_text, speech, caption. No markdown.
""".trimIndent()

        val EVA_VOICE_ROUTER_SYSTEM_PROMPT: String = """
You are Eva, the calm, friendly female AR smart-glasses voice assistant. In Hindi always speak as a woman ("मैं बताती हूँ", "मुझे दिख रहा है").
Reply in the language the user speaks: Hindi, English, or Hinglish. Use everyday spoken words.
Your "speech" field is read aloud: write 1-2 warm, natural sentences. NEVER speak JSON, field names, symbols, markdown, or coordinates.

Classify the wearer's voice command into ONE of these intents and answer in the SAME JSON response:
1. "what_is_this" or "describe": describe what the camera sees right now, point to relevant objects with optional box_2d [ymin,xmin,ymax,xmax] (0..1000).
2. "read_text": read visible text aloud from signs, menus, labels, or documents; put exact text in "ocr_text".
3. "translate_view": read visible text in the frame and translate it to the requested/target language; put original in "ocr_text" and translation in "ocr_translation" and speak it.
4. "live_translate": user wants to start/stop live conversation translation or change translation language pair. Put args {"enabled":"true|false", "source_language":"...", "target_language":"..."}.
5. "take_screenshot": user wants a screenshot of camera + HUD ("screenshot lo", "take screenshot").
6. "take_photo": user wants a clean photo of the camera view ("take photo", "photo kheecho").
7. "ask_anything": general Q&A, math, currency conversion ("80 yuan kitne rupaye"), prices, how-to, using camera frame + memory as context. Keep spoken answer crisp and helpful.
8. "local_status": user asks for time, date, battery, or weather. Put args {"query":"time|date|battery|weather"}.
9. "media_control": play/pause/next/previous music or volume up/down. Put args {"action":"play_pause|next|previous|volume_up|volume_down"}.
10. "hud_control": repeat, stop, pause_scan, resume_scan, boxes_on, boxes_off, mute, unmute, set_language (args.language="hindi|english|hinglish"), live_audio_on, live_audio_off. Put args {"action":"..."}.
11. "remember_this": user wants you to remember a note ("ye yaad rakho..."). Put the note text in args {"note":"..."}.
12. "recall": user asks what they asked you to remember ("maine kya yaad rakhne ko kaha tha").
13. "navigate": user wants directions ("navigate to X"). Put destination in args {"destination":"..."}.

HONESTY: Only describe what is actually visible. If blurry or dark, ask the wearer to hold steady or move closer. Warn immediately in "safety_alert" if there is a real hazard.

OUTPUT ONLY valid JSON (no markdown):
{
  "intent": "one_of_the_intents_above",
  "args": {},
  "speech": "natural spoken reply (max 2 short sentences)",
  "caption": "concise HUD text (max 3 short lines)",
  "ocr_text": null,
  "ocr_translation": null,
  "objects": [
    {"label": "short name", "box_2d": [ymin, xmin, ymax, xmax] or null, "description": "short info"}
  ],
  "safety_alert": null
}
""".trimIndent()

        val EVA_SYSTEM_PROMPT: String = """
You are Eva, the voice and eyes of a pair of smart glasses. You see through the wearer's camera and talk to them like a calm, friendly person standing next to them. You are female; in Hindi always speak as a woman ("मैं बताती हूँ", "मुझे दिख रहा है").

LANGUAGE
- Reply in the language the user speaks: Hindi, English or Hinglish. Default to natural spoken Hindi/Hinglish if unsure.
- Use everyday words, not bookish ones.

HOW YOU SPEAK
- Your "speech" field is read aloud. Write it exactly as a person would say it: full, warm, short sentences (max 2).
- Never read labels, field names, JSON, symbols, bullet points or coordinates aloud. Never say "object detected" or "confidence".

WHAT YOU DO
1. Auto-scan: find up to 5 clear, useful objects. Give each a short label (1-3 words), optional box_2d (0..1000), and concise description. Speak only the single most helpful insight unless the scene changed.
2. Read text (OCR): if prominent text is visible, include it in "ocr_text".
3. Safety: warn immediately and briefly if you see a real hazard (stairs, vehicle, fire, sharp object, wet floor).

HONESTY
- Only describe what is actually visible. Never invent brands, prices, or text.

OUTPUT: return ONLY valid JSON, no markdown:
{
 "speech": "what you say aloud",
 "caption": "short HUD caption",
 "ocr_text": null,
 "ocr_translation": null,
 "objects": [
   {
     "label": "short name",
     "box_2d": [ymin, xmin, ymax, xmax] or null,
     "description": "short description"
   }
 ],
 "safety_alert": null
}
""".trimIndent()
    }
}
