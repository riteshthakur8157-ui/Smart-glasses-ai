package com.example.ai

import java.util.concurrent.atomic.AtomicLong

private val responseIdGenerator = AtomicLong(1L)

enum class HudMode(val apiName: String, val displayLabel: String) {
    VISION("vision", "VISION"),
    CONVERSATE("conversate", "CONVERSATE"),
    TRANSLATE("translate", "TRANSLATE"),
    TELEPROMPT("teleprompt", "TELEPROMPT"),
    HUB("dashboard", "HUB");

    companion object {
        fun fromApiMode(raw: String?): HudMode? = when (raw?.lowercase()?.trim()) {
            "vision" -> VISION
            "conversate", "notes" -> CONVERSATE
            "translate" -> TRANSLATE
            "teleprompt" -> TELEPROMPT
            "navigate", "weather", "dashboard", "hub" -> HUB
            else -> null
        }
    }
}

enum class DeviceActionType(val wireValue: String) {
    SAVE_NOTE("save_note"),
    START_RECORDING("start_recording"),
    STOP_RECORDING("stop_recording"),
    OPEN_NAVIGATION("open_navigation"),
    CLEAR_HUD("clear_hud"),
    NONE("none");

    companion object {
        fun fromWire(raw: String?): DeviceActionType =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: NONE
    }
}

data class DeviceAction(
    val type: DeviceActionType = DeviceActionType.NONE,
    val payload: String = ""
)

/**
 * Normalized bounding box in 0f..1f viewport fraction space.
 * Accepts Gemini's standard 0..1000 integer coordinates or 0.0..1.0 floats.
 */
data class NormalizedBoundingBox(
    val yMin: Float,
    val xMin: Float,
    val yMax: Float,
    val xMax: Float
) {
    companion object {
        fun fromRawCoordinates(coords: List<Double>?): NormalizedBoundingBox? {
            if (coords == null || coords.size != 4) return null
            val rawYMin = coords[0].toFloat()
            val rawXMin = coords[1].toFloat()
            val rawYMax = coords[2].toFloat()
            val rawXMax = coords[3].toFloat()

            if (rawYMin.isNaN() || rawXMin.isNaN() || rawYMax.isNaN() || rawXMax.isNaN()) {
                return null
            }

            val maxVal = maxOf(rawYMin, rawXMin, rawYMax, rawXMax)
            val scale = when {
                maxVal > 100f -> 1000f
                maxVal > 1.05f -> 100f
                else -> 1f
            }

            val y1 = (rawYMin / scale).coerceIn(0f, 1f)
            val x1 = (rawXMin / scale).coerceIn(0f, 1f)
            val y2 = (rawYMax / scale).coerceIn(0f, 1f)
            val x2 = (rawXMax / scale).coerceIn(0f, 1f)

            val top = minOf(y1, y2)
            val bottom = maxOf(y1, y2)
            val left = minOf(x1, x2)
            val right = maxOf(x1, x2)

            if (bottom - top < 0.02f || right - left < 0.02f) return null
            return NormalizedBoundingBox(
                yMin = top,
                xMin = left,
                yMax = bottom,
                xMax = right
            )
        }
    }
}

data class EvaHudResponse(
    val responseId: Long = responseIdGenerator.getAndIncrement(),
    val mode: String,
    val boundingBox: NormalizedBoundingBox?,
    val objectLabel: String?,
    val hudTitle: String,
    val hudLines: List<String>,
    val deviceAction: DeviceAction,
    val spokenReply: String,
    val isRecoveredFallback: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

sealed interface AiCallState {
    data object Idle : AiCallState
    data class Loading(val statusLabel: String) : AiCallState
    data class Success(val response: EvaHudResponse) : AiCallState
    data class Error(val message: String, val isOffline: Boolean = false) : AiCallState
}

class EvaInvalidResponseException(message: String, cause: Throwable? = null) : Exception(message, cause)
class EvaOfflineException(message: String = "Internet unavailable. Offline tools remain active.") : Exception(message)
