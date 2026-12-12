package com.example.ai

import kotlinx.coroutines.TimeoutCancellationException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Normalized bounding box in [0f, 1f] coordinates relative to the full camera frame.
 * Supports box_2d / bounding_box in either 0..1000 or 0..1 coordinates.
 */
data class NormalizedBoundingBox(
    val yMin: Float,
    val xMin: Float,
    val yMax: Float,
    val xMax: Float
) {
    val width: Float get() = (xMax - xMin).coerceAtLeast(0f)
    val height: Float get() = (yMax - yMin).coerceAtLeast(0f)
    val centerX: Float get() = (xMin + xMax) * 0.5f
    val centerY: Float get() = (yMin + yMax) * 0.5f

    companion object {
        private const val MIN_SPAN = 0.01f

        fun fromBox2d(raw: List<Number>): NormalizedBoundingBox? {
            if (raw.size != 4) return null
            val values = raw.map { it.toDouble() }
            if (values.any { it.isNaN() || it.isInfinite() }) return null

            val maxAbs = values.maxOf { kotlin.math.abs(it) }
            val scale = if (maxAbs > 1.0) 1000.0 else 1.0

            val y0 = (values[0] / scale).toFloat().coerceIn(0f, 1f)
            val x0 = (values[1] / scale).toFloat().coerceIn(0f, 1f)
            val y1 = (values[2] / scale).toFloat().coerceIn(0f, 1f)
            val x1 = (values[3] / scale).toFloat().coerceIn(0f, 1f)

            val top = minOf(y0, y1)
            val left = minOf(x0, x1)
            val bottom = maxOf(y0, y1)
            val right = maxOf(x0, x1)

            if ((bottom - top) < MIN_SPAN || (right - left) < MIN_SPAN) {
                return null
            }
            return NormalizedBoundingBox(
                yMin = top,
                xMin = left,
                yMax = bottom,
                xMax = right
            )
        }
    }
}

enum class InferenceSource(val badge: String) {
    LOCAL_MLKIT("LOCAL"),
    LOCAL_OCR("LOCAL OCR"),
    LOCAL_VISION("LOCAL AI"),
    CLOUD_GEMINI("GEMINI"),
    CLOUD_SEARCH("WEB + GEMINI")
}

data class DetectedObject(
    val id: String,
    val label: String,
    val box: NormalizedBoundingBox? = null,
    val description: String? = null,
    val visibleText: String? = null,
    val translation: String? = null,
    val usefulInfo: String? = null,
    val trackingId: Int? = null,
    val confidence: Float? = null,
    val source: InferenceSource = InferenceSource.LOCAL_MLKIT
)

data class EvaAiResponse(
    val speech: String,
    val caption: String,
    val objects: List<DetectedObject> = emptyList(),
    val safetyAlert: String? = null,
    val isRecoveredFallback: Boolean = false,
    val ocrText: String? = null,
    val ocrTranslation: String? = null,
    val explanation: String? = null,
    val intent: String? = null,
    val args: Map<String, String> = emptyMap(),
    val sourceText: String? = null,
    val translatedText: String? = null,
    val inferenceSource: InferenceSource = InferenceSource.CLOUD_GEMINI,
    val groundingSources: List<String> = emptyList()
)

data class GeminiUsageStats(
    val requestCount: Int = 0,
    val promptTokens: Long = 0L,
    val candidateTokens: Long = 0L,
    val totalTokens: Long = 0L,
    val cacheHits: Int = 0,
    val localHandledCount: Int = 0
)

data class PendingSensitiveAction(
    val id: String,
    val kind: String, // "call", "sms", "share"
    val target: String,
    val body: String = "",
    val promptLabel: String
)

data class EvaVisionCallOutcome(
    val response: EvaAiResponse,
    val modelUsed: String,
    val latencyMs: Long,
    val rawText: String,
    val firstTokenLatencyMs: Long = 0L,
    val promptTokens: Long = 0L,
    val candidateTokens: Long = 0L,
    val totalTokens: Long = 0L
)

data class EvaDebugMetrics(
    val lastStatus: String = "LOCAL READY",
    val modelUsed: String = "ML Kit Local",
    val latencyMs: Long = 0L,
    val firstTokenLatencyMs: Long = 0L,
    val localDetectMs: Long = 0L,
    val localOcrMs: Long = 0L,
    val objectCount: Int = 0,
    val hardwareSource: String = "Phone Cam (Local)",
    val isStreaming: Boolean = false,
    val wakeWordState: String = "STANDBY",
    val lastTranscript: String = "",
    val lastIntent: String = "none",
    val inferenceSource: InferenceSource = InferenceSource.LOCAL_MLKIT,
    val framesDroppedBusy: Long = 0L
)

data class ListedGeminiModel(
    val name: String,
    val supportedMethods: Set<String>
)

enum class EvaScanStatus {
    NEEDS_KEY,
    NEEDS_PERMISSION,
    LOCAL_ACTIVE,
    SCANNING,
    LISTENING,
    THINKING,
    SPEAKING,
    LIVE_AUDIO,
    LIVE_TRANSLATE,
    PAUSED,
    BATTERY_SAVER,
    OFFLINE,
    ERROR
}

class EvaMissingApiKeyException(
    message: String = "Gemini API key missing."
) : Exception(message)

class EvaApiKeyRejectedException(
    val httpCode: Int,
    message: String
) : Exception(message)

class EvaModelUnavailableException(
    val httpCode: Int,
    val modelName: String,
    message: String
) : Exception(message)

class EvaRateLimitException(
    message: String = "Quota khatam (429)"
) : Exception(message)

class EvaHttpException(
    val httpCode: Int,
    val rawMessage: String
) : Exception("HTTP $httpCode: $rawMessage")

class EvaInvalidResponseException(
    message: String,
    val rawPayload: String = "",
    cause: Throwable? = null
) : Exception(message, cause)

object EvaAiErrorClassifier {

    fun isTransientFailure(throwable: Throwable): Boolean {
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < 8) {
            when (current) {
                is EvaMissingApiKeyException,
                is EvaApiKeyRejectedException -> return false
                is EvaRateLimitException,
                is TimeoutCancellationException,
                is SocketTimeoutException,
                is UnknownHostException,
                is ConnectException,
                is IOException -> return true
                is EvaHttpException -> return current.httpCode >= 500
            }
            val msg = current.message.orEmpty().lowercase()
            if (msg.contains("503") || msg.contains("500") || msg.contains("502") ||
                msg.contains("504") || msg.contains("429") || msg.contains("timed out")
            ) {
                return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    fun isKeyOrAuthError(throwable: Throwable): Boolean {
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < 8) {
            if (current is EvaMissingApiKeyException || current is EvaApiKeyRejectedException) {
                return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    fun isRealNetworkOffline(throwable: Throwable): Boolean {
        val root = rootCause(throwable)
        return root is UnknownHostException || root is ConnectException
    }

    fun extractHttpStatusLabel(throwable: Throwable): String {
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < 8) {
            when (current) {
                is EvaApiKeyRejectedException -> return "ERR ${current.httpCode}"
                is EvaModelUnavailableException -> return "ERR ${current.httpCode}"
                is EvaRateLimitException -> return "ERR 429"
                is EvaHttpException -> return "ERR ${current.httpCode}"
                is EvaInvalidResponseException -> return "BAD JSON"
                is UnknownHostException, is ConnectException -> return "OFFLINE"
                is SocketTimeoutException, is TimeoutCancellationException -> return "TIMEOUT"
            }
            current = current.cause
            depth++
        }
        return "ERR"
    }

    /**
     * Returns (one-line real screen error, natural spoken line).
     * Never masks real HTTP errors as "Internet nahi hai".
     */
    fun toFriendlyMessage(throwable: Throwable, language: EvaLanguage): Pair<String, String> {
        val root = rootCause(throwable)
        return when {
            root is EvaMissingApiKeyException -> {
                val msg = "API key missing"
                msg to msg
            }
            root is EvaApiKeyRejectedException -> {
                val msg = "API key galat hai (${root.httpCode})"
                val spoken = if (language == EvaLanguage.ENGLISH) {
                    "Your Gemini API key was rejected with error ${root.httpCode}."
                } else {
                    "Aapki Gemini API key galat hai, error ${root.httpCode}."
                }
                msg to spoken
            }
            root is EvaModelUnavailableException -> {
                val msg = "Model nahi mila (${root.httpCode}): ${root.modelName}"
                val spoken = if (language == EvaLanguage.ENGLISH) {
                    "Gemini model unavailable, error ${root.httpCode}."
                } else {
                    "Model nahi mila, error ${root.httpCode}."
                }
                msg to spoken
            }
            root is EvaRateLimitException -> {
                val msg = "Quota khatam (429)"
                val spoken = if (language == EvaLanguage.ENGLISH) {
                    "Gemini quota limit reached, retrying shortly."
                } else {
                    "Quota khatam ho gaya hai, thodi der mein phir koshish karti hoon."
                }
                msg to spoken
            }
            root is EvaInvalidResponseException -> {
                val msg = "JSON samajh nahi aaya"
                val spoken = if (language == EvaLanguage.ENGLISH) {
                    "I could not read the model response."
                } else {
                    "Model ka jawab samajh nahi aaya."
                }
                msg to spoken
            }
            root is EvaHttpException -> {
                val detail = root.rawMessage.replace('\n', ' ').trim().take(52)
                val msg = if (detail.isNotBlank()) "HTTP ${root.httpCode}: $detail" else "HTTP ${root.httpCode}"
                msg to "Gemini error ${root.httpCode}"
            }
            root is UnknownHostException || root is ConnectException -> {
                val detail = root.message?.take(42)?.ifBlank { "No internet" } ?: "No internet"
                val msg = "Internet nahi hai ($detail)"
                val spoken = if (language == EvaLanguage.ENGLISH) {
                    "No internet connection right now."
                } else {
                    "Abhi internet connection nahi hai."
                }
                msg to spoken
            }
            root is SocketTimeoutException || root is TimeoutCancellationException -> {
                val msg = "Timeout: Gemini jawab nahi de raha"
                val spoken = if (language == EvaLanguage.ENGLISH) {
                    "Connection timed out, retrying."
                } else {
                    "Network timeout ho gaya, phir try karti hoon."
                }
                msg to spoken
            }
            else -> {
                val errName = root::class.java.simpleName.ifBlank { "Error" }
                val detail = root.message?.replace('\n', ' ')?.trim()?.take(48).orEmpty()
                val msg = if (detail.isNotBlank()) "$errName: $detail" else errName
                msg to "Error: $errName"
            }
        }
    }

    private fun rootCause(throwable: Throwable): Throwable {
        var root = throwable
        var depth = 0
        while (root.cause != null && root.cause !== root && depth < 8) {
            root = root.cause!!
            depth++
        }
        return root
    }
}
