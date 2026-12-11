package com.example.ai

import com.example.diagnostics.EvaLogger
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tolerant parser for Eva's Gemini JSON output (auto-scan, intent routing, OCR, and live translate):
 * - Strips markdown ```json fences and surrounding text
 * - Parses {intent, args, speech, caption, objects, ocr_text, ocr_translation, source_text, translated_text, safety_alert}
 * - Accepts "box_2d", "bounding_box", or "box" in 0..1000 or 0..1 (optional)
 * - Never drops valid objects when another object in the array is malformed
 */
object EvaResponseParser {

    private const val MAX_OBJECTS = 5
    private const val MAX_CAPTION_WORDS = 24
    private const val MAX_SPEECH_CHARS = 360

    fun parseResponse(rawText: String?): EvaAiResponse {
        val raw = rawText?.trim().orEmpty()
        if (raw.isEmpty()) {
            EvaLogger.error("AI", "json_parse_failed", "reason" to "empty_response")
            throw EvaInvalidResponseException("JSON samajh nahi aaya", rawPayload = raw)
        }

        val fenceStripped = stripMarkdownFences(raw)

        // 1. Direct JSONObject parse
        parseJsonObjectOrNull(fenceStripped)?.let { json ->
            return buildFromJson(json, recovered = fenceStripped != raw, rawPayload = raw)
        }

        // 2. Balanced {...} inside surrounding prose
        extractBalancedBlock(fenceStripped, '{', '}')?.let { candidate ->
            parseJsonObjectOrNull(candidate)?.let { json ->
                return buildFromJson(json, recovered = true, rawPayload = raw)
            }
        }

        // 3. Direct or wrapped JSONArray of objects fallback
        parseJsonArrayOrNull(fenceStripped)?.let { arr ->
            return buildFromObjectArray(arr, rawPayload = raw)
        }
        extractBalancedBlock(fenceStripped, '[', ']')?.let { candidate ->
            parseJsonArrayOrNull(candidate)?.let { arr ->
                return buildFromObjectArray(arr, rawPayload = raw)
            }
        }

        // 4. Malformed JSON or unparseable output -> log raw and fail clearly
        EvaLogger.error("AI", "json_parse_failed", "raw" to raw.take(400))
        throw EvaInvalidResponseException("JSON samajh nahi aaya", rawPayload = raw)
    }

    private fun buildFromObjectArray(array: JSONArray, rawPayload: String): EvaAiResponse {
        val objects = parseObjects(array)
        if (objects.isEmpty()) {
            EvaLogger.error("AI", "json_parse_failed", "reason" to "empty_object_array", "raw" to rawPayload.take(400))
            throw EvaInvalidResponseException("JSON samajh nahi aaya", rawPayload = rawPayload)
        }
        val labelsSummary = objects.joinToString(", ") { it.label }
        return EvaAiResponse(
            speech = "",
            caption = clampCaption(labelsSummary),
            objects = objects,
            safetyAlert = null,
            isRecoveredFallback = true
        )
    }

    private fun buildFromJson(json: JSONObject, recovered: Boolean, rawPayload: String): EvaAiResponse {
        val rawIntent = json.optString("intent", "")
            .trim()
            .lowercase()
            .takeIf { it.isNotEmpty() && it != "null" }

        val argsMap = parseArgs(json.optJSONObject("args"))

        val rawSpeech = json.optString("speech", "")
            .ifBlank { json.optString("spoken_reply", "") }
            .trim()
        val rawCaption = json.optString("caption", "")
            .ifBlank { json.optString("summary", "") }
            .trim()
        val rawSafety = if (json.isNull("safety_alert")) {
            null
        } else {
            json.optString("safety_alert", "").trim()
                .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        }
        val rawOcrText = json.optString("ocr_text", "")
            .ifBlank { json.optString("visible_text", "") }
            .ifBlank { json.optString("text_detected", "") }
            .trim()
            .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        val rawOcrTranslation = json.optString("ocr_translation", "")
            .ifBlank { json.optString("translation", "") }
            .trim()
            .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        val rawExplanation = json.optString("explanation", "")
            .ifBlank { json.optString("details", "") }
            .ifBlank { json.optString("answer", "") }
            .trim()
            .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        val rawSourceText = json.optString("source_text", "")
            .ifBlank { argsMap["source_text"].orEmpty() }
            .trim()
            .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        val rawTranslatedText = json.optString("translated_text", "")
            .ifBlank { argsMap["translated_text"].orEmpty() }
            .trim()
            .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }

        val objectsArray = json.optJSONArray("objects")
            ?: json.optJSONArray("detections")
            ?: json.optJSONArray("items")
        val objects = parseObjects(objectsArray)

        val speech = sanitizeSpeech(
            rawSpeech.ifBlank { rawTranslatedText.orEmpty() }.ifBlank { rawSafety.orEmpty() }
        )
        val caption = clampCaption(
            when {
                rawCaption.isNotBlank() && !rawCaption.equals("null", ignoreCase = true) -> rawCaption
                rawSafety != null -> rawSafety
                rawTranslatedText != null -> rawTranslatedText
                speech.isNotBlank() -> speech
                rawExplanation != null -> rawExplanation
                rawOcrText != null -> "Text: $rawOcrText"
                objects.isNotEmpty() -> objects.joinToString(", ") { it.label }
                else -> ""
            }
        )

        if (speech.isBlank() && caption.isBlank() && objects.isEmpty() && rawSafety == null &&
            rawOcrText == null && rawExplanation == null && rawIntent == null
        ) {
            EvaLogger.error("AI", "json_parse_failed", "reason" to "no_fields", "raw" to rawPayload.take(400))
            throw EvaInvalidResponseException("JSON samajh nahi aaya", rawPayload = rawPayload)
        }

        return EvaAiResponse(
            speech = speech,
            caption = caption,
            objects = objects,
            safetyAlert = rawSafety?.let(::sanitizeSpeech)?.takeIf { it.isNotBlank() },
            isRecoveredFallback = recovered,
            ocrText = rawOcrText,
            ocrTranslation = rawOcrTranslation,
            explanation = rawExplanation,
            intent = rawIntent,
            args = argsMap,
            sourceText = rawSourceText,
            translatedText = rawTranslatedText
        )
    }

    private fun parseArgs(argsObj: JSONObject?): Map<String, String> {
        if (argsObj == null) return emptyMap()
        val map = LinkedHashMap<String, String>()
        val keys = argsObj.keys()
        while (keys.hasNext()) {
            val k = keys.next() ?: continue
            if (argsObj.isNull(k)) continue
            val v = argsObj.opt(k)?.toString()?.trim().orEmpty()
            if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) {
                map[k.lowercase()] = v
            }
        }
        return map
    }

    private fun parseObjects(array: JSONArray?): List<DetectedObject> {
        if (array == null || array.length() == 0) return emptyList()
        val results = ArrayList<DetectedObject>(minOf(array.length(), MAX_OBJECTS))
        val seenKeys = HashSet<String>()

        for (i in 0 until array.length()) {
            if (results.size >= MAX_OBJECTS) break
            val parsedItem = runCatching {
                val item = array.optJSONObject(i) ?: return@runCatching null
                val rawLabel = item.optString("label", "")
                    .ifBlank { item.optString("name", "") }
                    .ifBlank { item.optString("object_label", "") }
                    .trim()
                    .replace(Regex("[\\r\\n\\t]+"), " ")
                    .replace(Regex("[`*_#\\[\\]{}]"), "")
                    .trim()
                    .take(36)
                if (rawLabel.isEmpty()) return@runCatching null

                val rawDesc = item.optString("description", "")
                    .ifBlank { item.optString("desc", "") }
                    .ifBlank { item.optString("purpose", "") }
                    .trim()
                    .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }

                val rawVisText = item.optString("visible_text", "")
                    .ifBlank { item.optString("text", "") }
                    .ifBlank { item.optString("ocr", "") }
                    .trim()
                    .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }

                val rawTrans = item.optString("translation", "")
                    .trim()
                    .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }

                val rawInfo = item.optString("useful_info", "")
                    .ifBlank { item.optString("info", "") }
                    .ifBlank { item.optString("details", "") }
                    .trim()
                    .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }

                val boxArray = item.optJSONArray("box_2d")
                    ?: item.optJSONArray("bounding_box")
                    ?: item.optJSONArray("box")

                val box: NormalizedBoundingBox? = if (boxArray != null && boxArray.length() == 4) {
                    val nums = ArrayList<Number>(4)
                    var valid = true
                    for (j in 0 until 4) {
                        val value = parseNumericCoord(boxArray, j)
                        if (value == null) {
                            valid = false
                            break
                        }
                        nums.add(value)
                    }
                    if (valid) NormalizedBoundingBox.fromBox2d(nums) else null
                } else {
                    null
                }

                val centerTag = if (box != null) {
                    "${(box.centerX * 10).toInt()}_${(box.centerY * 10).toInt()}"
                } else {
                    "nobox_$i"
                }
                val stableId = "${rawLabel.lowercase()}_$centerTag"
                val uniqueId = if (seenKeys.add(stableId)) stableId else "${stableId}_$i"

                DetectedObject(
                    id = uniqueId,
                    label = rawLabel,
                    box = box,
                    description = rawDesc,
                    visibleText = rawVisText,
                    translation = rawTrans,
                    usefulInfo = rawInfo
                )
            }.getOrNull()

            if (parsedItem != null) {
                results.add(parsedItem)
            }
        }
        return results
    }

    private fun parseNumericCoord(array: JSONArray, index: Int): Double? {
        val rawVal = array.opt(index) ?: return null
        val d = when (rawVal) {
            is Number -> rawVal.toDouble()
            is String -> rawVal.trim().toDoubleOrNull() ?: return null
            else -> return null
        }
        return if (d.isNaN() || d.isInfinite()) null else d
    }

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

    private fun stripMarkdownFences(raw: String): String {
        val trimmed = raw.trim()
        val fenceRegex = Regex("^```(?:json|JSON)?\\s*([\\s\\S]*?)\\s*```$")
        val match = fenceRegex.find(trimmed)
        if (match != null) {
            return match.groupValues[1].trim()
        }
        return trimmed
            .replace(Regex("```(?:json|JSON)?"), "")
            .replace("```", "")
            .trim()
    }

    private fun parseJsonObjectOrNull(text: String): JSONObject? {
        if (!text.startsWith("{") || !text.endsWith("}")) return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    private fun parseJsonArrayOrNull(text: String): JSONArray? {
        if (!text.startsWith("[") || !text.endsWith("]")) return null
        return runCatching { JSONArray(text) }.getOrNull()
    }

    private fun extractBalancedBlock(raw: String, openChar: Char, closeChar: Char): String? {
        val start = raw.indexOf(openChar)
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
                    openChar -> depth++
                    closeChar -> {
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
