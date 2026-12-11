package com.example.ai

import com.example.diagnostics.EvaLogger
import org.json.JSONException
import org.json.JSONObject

/**
 * Defensive JSON parser and invalid-response recovery engine for Eva HUD outputs.
 */
object EvaResponseParser {

    fun parseHudResponse(rawText: String, fallbackMode: HudMode = HudMode.VISION): EvaHudResponse {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            throw EvaInvalidResponseException("Eva returned an empty response.")
        }

        // 1. Direct strict JSON parse (primary fast path)
        val directJson = runCatching { JSONObject(trimmed) }.getOrNull()
        if (directJson != null) {
            return extractFromJsonObject(directJson, fallbackMode, recovered = false)
        }

        // 2. Recover JSON wrapped inside markdown fences or surrounded by preamble text
        val extracted = extractBalancedJsonObject(stripCodeFences(trimmed))
        if (extracted != null) {
            val recoveredJson = runCatching { JSONObject(extracted) }.getOrNull()
            if (recoveredJson != null) {
                EvaLogger.warn("AI_PARSE", "recovered_wrapped_json", "rawLen" to trimmed.length)
                return extractFromJsonObject(recoveredJson, fallbackMode, recovered = true)
            }
        }

        // 3. Salvage partial plain text if the payload looks like human-readable text rather than broken JSON syntax
        val looksLikeBrokenJson = trimmed.startsWith("{") || trimmed.startsWith("[") || trimmed.contains("\":")
        if (!looksLikeBrokenJson && trimmed.any { it.isLetterOrDigit() }) {
            val safeLines = trimmed
                .lineSequence()
                .map { it.trim().trimStart('-', '*', '•', ' ') }
                .filter { it.isNotBlank() }
                .map { it.take(72) }
                .take(3)
                .toList()
            if (safeLines.isNotEmpty()) {
                EvaLogger.warn("AI_PARSE", "salvaged_plain_text_response", "lineCount" to safeLines.size)
                return EvaHudResponse(
                    mode = fallbackMode.apiName,
                    boundingBox = null,
                    objectLabel = null,
                    hudTitle = "EVA HUD // RECOVERED",
                    hudLines = safeLines,
                    deviceAction = DeviceAction(DeviceActionType.NONE, ""),
                    spokenReply = safeLines.first(),
                    visionDetails = null,
                    isRecoveredFallback = true
                )
            }
        }

        EvaLogger.error("AI_PARSE", "unrecoverable_invalid_json", "rawLen" to trimmed.length)
        throw EvaInvalidResponseException("Eva received an unreadable AI response. Please retry.")
    }

    fun parseTelepromptScript(rawText: String): Pair<String, String> {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            throw EvaInvalidResponseException("Generated teleprompter response was empty.")
        }

        val json = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: extractBalancedJsonObject(stripCodeFences(trimmed))?.let {
                runCatching { JSONObject(it) }.getOrNull()
            }

        if (json != null) {
            val title = json.optString("title", "AI Script").trim().ifBlank { "AI Script" }
            val body = json.optString("body", "").trim()
            if (body.isNotBlank()) {
                return title to body
            }
        }

        throw EvaInvalidResponseException("Could not parse generated script. Please retry.")
    }

    private fun extractFromJsonObject(
        root: JSONObject,
        fallbackMode: HudMode,
        recovered: Boolean
    ): EvaHudResponse {
        val mode = root.optString("mode", fallbackMode.apiName)
            .trim()
            .ifBlank { fallbackMode.apiName }

        val visionDetails = parseVisionDetails(root.optJSONObject("vision_details"))

        val objectLabel = if (root.isNull("object_label")) {
            visionDetails?.mainObject
        } else {
            root.optString("object_label")
                .trim()
                .takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                ?: visionDetails?.mainObject
        }

        val bbox = if (root.isNull("bounding_box")) {
            null
        } else {
            val arr = root.optJSONArray("bounding_box")
            if (arr != null && arr.length() == 4) {
                val values = (0 until 4).map { idx -> arr.optDouble(idx, Double.NaN) }
                NormalizedBoundingBox.fromRawCoordinates(values)
            } else {
                null
            }
        }

        val hudTitle = root.optString("hud_title", "EVA HUD")
            .trim()
            .ifBlank { "EVA HUD" }
            .take(40)

        val linesArr = root.optJSONArray("hud_lines")
        val hudLines = buildList {
            if (linesArr != null) {
                for (i in 0 until minOf(linesArr.length(), 6)) {
                    val line = linesArr.optString(i).trim()
                    if (line.isNotEmpty() && !line.equals("null", ignoreCase = true)) {
                        add(line.take(96))
                    }
                }
            }
        }

        val actionObj = try {
            root.optJSONObject("device_action")
        } catch (_: JSONException) {
            null
        }
        val actionType = DeviceActionType.fromWire(actionObj?.optString("type"))
        val actionPayload = actionObj?.optString("payload", "").orEmpty().trim()

        val spokenReply = root.optString("spoken_reply", "").trim().let {
            if (it.equals("null", ignoreCase = true)) "" else it
        }

        val finalLines = when {
            hudLines.isNotEmpty() -> hudLines
            visionDetails?.description?.isNotBlank() == true -> listOf(visionDetails.description.take(96))
            spokenReply.isNotBlank() -> listOf(spokenReply.take(80))
            else -> throw EvaInvalidResponseException("Eva AI response lacked readable HUD content.")
        }

        return EvaHudResponse(
            mode = mode,
            boundingBox = bbox,
            objectLabel = objectLabel,
            hudTitle = hudTitle,
            hudLines = finalLines,
            deviceAction = DeviceAction(type = actionType, payload = actionPayload),
            spokenReply = spokenReply,
            visionDetails = visionDetails?.takeIf { it.hasAnyContent() },
            isRecoveredFallback = recovered
        )
    }

    private fun parseVisionDetails(obj: JSONObject?): VisionStructuredInfo? {
        if (obj == null) return null

        fun cleanStr(key: String): String? {
            if (obj.isNull(key)) return null
            val v = obj.optString(key, "").trim()
            return v.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
        }

        val othersArr = obj.optJSONArray("other_objects")
        val others = buildList {
            if (othersArr != null) {
                for (i in 0 until minOf(othersArr.length(), 6)) {
                    val item = othersArr.optString(i).trim()
                    if (item.isNotBlank() && !item.equals("null", ignoreCase = true)) {
                        add(item.take(40))
                    }
                }
            }
        }

        return VisionStructuredInfo(
            mainObject = cleanStr("main_object")?.take(48),
            otherObjects = others,
            description = cleanStr("description")?.take(140),
            position = cleanStr("position")?.take(48),
            visibleText = cleanStr("visible_text")?.take(180),
            scene = cleanStr("scene")?.take(80),
            safety = cleanStr("safety")?.take(120)
        )
    }

    private fun stripCodeFences(input: String): String {
        return input
            .replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*```$"), "")
            .trim()
    }

    private fun extractBalancedJsonObject(input: String): String? {
        val start = input.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until input.length) {
            val ch = input[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) {
                        return input.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }
}
