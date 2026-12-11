package com.example.ai

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.TimeoutCancellationException

/**
 * Normalized bounding box in [0f, 1f] coordinates relative to the full camera frame.
 * Gemini returns box_2d as [ymin, xmin, ymax, xmax] integers in 0..1000.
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
        private const val MIN_SPAN = 0.015f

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

data class DetectedObject(
    val id: String,
    val label: String,
    val box: NormalizedBoundingBox
)

data class EvaAiResponse(
    val speech: String,
    val caption: String,
    val objects: List<DetectedObject>,
    val safetyAlert: String? = null,
    val isRecoveredFallback: Boolean = false
)

enum class EvaScanStatus {
    NEEDS_KEY,
    NEEDS_PERMISSION,
    SCANNING,
    LISTENING,
    THINKING,
    SPEAKING,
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
    val modelName: String,
    message: String
) : Exception(message)

class EvaRateLimitException(
    message: String = "Too many requests to Gemini API."
) : Exception(message)

class EvaInvalidResponseException(
    message: String,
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

    /**
     * Returns a pair of (short caption, natural spoken sentence) for user-friendly error reporting.
     */
    fun toFriendlyMessage(throwable: Throwable, language: EvaLanguage): Pair<String, String> {
        val root = rootCause(throwable)
        return when {
            isKeyOrAuthError(throwable) -> when (language) {
                EvaLanguage.ENGLISH -> "Check Gemini API key" to "Your Gemini API key looks invalid. Swipe up to update it."
                EvaLanguage.HINDI -> "API key जांचें" to "आपकी Gemini API key काम नहीं कर रही, कृपया सेटिंग्स में बदलें।"
                EvaLanguage.HINGLISH -> "Gemini API key check karein" to "Aapki Gemini API key kaam nahi kar rahi, swipe up karke check karein."
            }
            root is UnknownHostException || root is ConnectException -> when (language) {
                EvaLanguage.ENGLISH -> "No internet connection" to "I am offline right now. I will retry when internet is back."
                EvaLanguage.HINDI -> "इंटरनेट नहीं है" to "अभी इंटरनेट कनेक्शन नहीं है, कनेक्ट होते ही मैं फिर से देखूँगी।"
                EvaLanguage.HINGLISH -> "Internet nahi hai" to "Abhi internet nahi hai, connection aate hi main phir se scan karungi."
            }
            root is EvaRateLimitException -> when (language) {
                EvaLanguage.ENGLISH -> "Slowing down briefly" to "Too many requests right now, give me a few seconds."
                EvaLanguage.HINDI -> "थोड़ा रुकिए" to "अभी थोड़ा ज़्यादा लोड है, मैं कुछ सेकंड में फिर कोशिश करूँगी।"
                EvaLanguage.HINGLISH -> "Thoda rukiye" to "Abhi request limit aa gayi hai, kuch second mein phir try karti hoon."
            }
            root is SocketTimeoutException || root is TimeoutCancellationException -> when (language) {
                EvaLanguage.ENGLISH -> "Connection slow, retrying" to "The network is a bit slow right now, trying again."
                EvaLanguage.HINDI -> "नेटवर्क धीमा है" to "नेटवर्क थोड़ा धीमा है, मैं फिर कोशिश करती हूँ।"
                EvaLanguage.HINGLISH -> "Network dheema hai" to "Network thoda slow hai, main phir try karti hoon."
            }
            else -> when (language) {
                EvaLanguage.ENGLISH -> "Couldn't read the scene" to "I had trouble checking that. Let me try again shortly."
                EvaLanguage.HINDI -> "अभी देख नहीं पाई" to "माफ़ कीजिए, अभी ठीक से समझ नहीं पाई। थोड़ी देर में फिर देखती हूँ।"
                EvaLanguage.HINGLISH -> "Abhi samajh nahi aaya" to "Sorry, abhi theek se dekh nahi paayi. Main phir try karti hoon."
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
