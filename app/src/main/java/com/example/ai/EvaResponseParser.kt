package com.example.ai

import org.json.JSONArray
import org.json.JSONObject

/**
 * Parses Gemini's strict JSON response for Eva:
 * {
 *   "speech": "what you say aloud",
 *   "caption": "max 8 words shown on screen",
 *   "objects": [ {"label": "short name", "box_2d": [ymin, xmin, ymax, xmax]} ],
 *   "safety_alert": null or "short warning"
 * }
 */
object EvaResponseParser {

    private const val MAX_OBJECTS = 5
    private const val MAX_CAPTION_WORDS = 8
    private const val MAX_SPEECH_CHARS = 320

    fun parseResponse(rawText: String?): EvaAiResponse {
        val trimmed = rawText?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            throw EvaInvalidResponseException("Model returned an empty response.")
        }

        // 1. Direct JSON parse
        parseJsonObjectOrNull(trimmed)?.let { json ->
            return buildFromJson(json, recovered = false)
        }

        // 2. Recover JSON wrapped in markdown fences or surrounding prose
        extractBalancedJsonObject(trimmed)?.let { candidate ->
            parseJsonObjectOrNull(candidate)?.let { json ->
                return buildFromJson(json, recovered = true)
            }
        }

        // 3. Reject clearly broken JSON fragments
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            throw EvaInvalidResponseException("Malformed JSON payload from model.")
        }

        // 4. Plain-text fallback salvage
        val cleanedSpeech = sanitizeSpeech(trimmed)
        if (cleanedSpeech.isEmpty()) {
            throw EvaInvalidResponseException("Response contained no usable content.")
        }
        return EvaAiResponse(
            speech = cleanedSpeech,
            caption = clampCaption(cleanedSpeech),
            objects = emptyList(),
            safetyAlert = null,
            isRecoveredFallback = true
        )
    }

    private fun buildFromJson(json: JSONObject, recovered: Boolean): EvaAiResponse {
        val rawSpeech = json.optString("speech", "").trim()
        val rawCaption = json.optString("caption", "").trim()
        val rawSafety = if (json.isNull("safety_alert")) {
            null
        } else {
            json.optString("safety_alert", "").trim()
                .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        }

        val objects = parseObjects(json.optJSONArray("objects"))

        val speech = sanitizeSpeech(
            rawSpeech.ifBlank { rawSafety.orEmpty() }
        )
        val caption = clampCaption(
            when {
                rawCaption.isNotBlank() && !rawCaption.equals("null", ignoreCase = true) -> rawCaption
                rawSafety != null -> rawSafety
                speech.isNotBlank() -> speech
                objects.isNotEmpty() -> objects.joinToString(", ") { it.label }
                else -> ""
            }
        )

        if (speech.isBlank() && caption.isBlank() && objects.isEmpty() && rawSafety == null) {
            throw EvaInvalidResponseException("Parsed JSON contained no speech, caption, or objects.")
        }

        return EvaAiResponse(
            speech = speech,
            caption = caption,
            objects = objects,
            safetyAlert = rawSafety?.let(::sanitizeSpeech)?.takeIf { it.isNotBlank() },
            isRecoveredFallback = recovered
        )
    }

    private fun parseObjects(array: JSONArray?): List<DetectedObject> {
        if (array == null || array.length() == 0) return emptyList()
        val results = ArrayList<DetectedObject>(minOf(array.length(), MAX_OBJECTS))
        val seenKeys = HashSet<String>()

        for (i in 0 until array.length()) {
            if (results.size >= MAX_OBJECTS) break
            val item = array.optJSONObject(i) ?: continue
            val rawLabel = item.optString("label", "").trim()
                .replace(Regex("[\\r\\n\\t]+"), " ")
                .replace(Regex("[`*_#\\[\\]{}]"), "")
                .trim()
                .take(28)
            if (rawLabel.isEmpty()) continue

            val boxArray = item.optJSONArray("box_2d") ?: continue
            if (boxArray.length() != 4) continue
            val nums = ArrayList<Number>(4)
            var valid = true
            for (j in 0 until 4) {
                val value = boxArray.optDouble(j, Double.NaN)
                if (value.isNaN() || value.isInfinite()) {
                    valid = false
                    break
                }
                nums.add(value)
            }
            if (!valid) continue

            val box = NormalizedBoundingBox.fromBox2d(nums) ?: continue
            val stableId = "${rawLabel.lowercase()}_${(box.centerX * 10).toInt()}_${(box.centerY * 10).toInt()}"
            val uniqueId = if (seenKeys.add(stableId)) stableId else "${stableId}_$i"
            results.add(
                DetectedObject(
                    id = uniqueId,
                    label = rawLabel,
                    box = box
                )
            )
        }
        return results
    }

    /**
     * Ensures spoken output is clean natural speech — never reads JSON braces, markdown bullets,
     * brackets, or technical coordinates aloud.
     */
    fun sanitizeSpeech(text: String): String {
        return text
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("[{}\\[\\]<>`*_#~|]"), " ")
            .replace(Regex("(?m)^\\s*[-•]\\s+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_SPEECH_CHARS)
    }

    private fun clampCaption(text: String): String {
        val cleaned = sanitizeSpeech(text)
        if (cleaned.isEmpty()) return ""
        val words = cleaned.split(Regex("\\s+"))
        return if (words.size <= MAX_CAPTION_WORDS) {
            cleaned
        } else {
            words.take(MAX_CAPTION_WORDS).joinToString(" ")
        }
    }

    private fun parseJsonObjectOrNull(text: String): JSONObject? {
        if (!text.startsWith("{") || !text.endsWith("}")) return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    private fun extractBalancedJsonObject(raw: String): String? {
        val start = raw.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false

        for (i in start until raw.length) {
            val ch = raw[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return raw.substring(start, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }
}
