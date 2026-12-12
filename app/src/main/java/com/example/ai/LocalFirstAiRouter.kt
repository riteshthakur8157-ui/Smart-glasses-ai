package com.example.ai

import java.util.Locale

enum class AiRouteDestination {
    LOCAL_DEVICE_COMMAND,
    LOCAL_OCR,
    LOCAL_VISION,
    CLOUD_GEMINI_SEARCH,
    CLOUD_GEMINI_REASONING
}

data class AiRouteDecision(
    val destination: AiRouteDestination,
    val reason: String,
    val localCommand: LocalVoiceCommand? = null,
    val enableGoogleSearch: Boolean = false
)

/**
 * Central Local-First AI Router for Eva Smart Glasses.
 *
 * Strictly minimizes Gemini API usage:
 * 1. Device/HUD/Voice/Status/Sensitive commands -> LOCAL_DEVICE_COMMAND (0 cloud calls)
 * 2. Reading visible text ("read this", "is par kya likha hai", "padho") -> LOCAL_OCR via ML Kit Devanagari+Latin (0 cloud calls)
 * 3. Everyday visual identification ("ye kya hai?", "what is in front of me?", "describe", "color kya hai?") -> LOCAL_VISION (0 cloud calls)
 * 4. Explicit internet search / live price / latest news -> CLOUD_GEMINI_SEARCH (Gemini + google_search tool)
 * 5. Complex reasoning, math, currency conversion, foreign translation, or explicit "ask gemini" -> CLOUD_GEMINI_REASONING
 */
object LocalFirstAiRouter {

    private val SEARCH_PATTERNS = listOf(
        "search", "internet", "online", "google", "latest price", "current price",
        "price kitna", "kitne ka", "kitne ki", "rate kya", "today's news", "aaj ki news",
        "khabar", "weather forecast", "stock price", "cricket score", "match score",
        "इंटरनेट", "सर्च", "कीमत", "ताज़ा खबर"
    )

    private val CLOUD_REASONING_PATTERNS = listOf(
        "translate", "anuvad", "अनुवाद", "meaning of", "matlab kya", "मतलब क्या",
        "explain in detail", "detail mein", "compare", "recipe", "plan", "summarize",
        "how to make", "kaise banaye", "why does", "kyun hota", "history of",
        "yuan", "dollar", "euro", "rupees", "rupaye", "convert", "calculate",
        "ask gemini", "gemini se", "cloud ai", "web"
    )

    private val OCR_PATTERNS = listOf(
        "read this", "read text", "read it", "read aloud", "read sign", "read label",
        "what does it say", "what is written", "kya likha", "likha hai", "padho",
        "padh ke batao", "scan text", "ocr", "पढ़ो", "क्या लिखा"
    )

    private val LOCAL_VISION_PATTERNS = listOf(
        "what is this", "what's this", "what is in front", "what do you see", "what can you see",
        "describe", "identify", "ye kya hai", "yeh kya hai", "mere saamne kya", "saamne kya",
        "aage kya hai", "kya dikh raha", "batao kya hai", "color kya", "colour kya",
        "kaun sa rang", "rang kya", "यह क्या है", "ये क्या है", "सामने क्या", "क्या दिख रहा",
        "रंग क्या", "kitne object", "how many objects"
    )

    fun decideRoute(
        rawTranscript: String,
        hasCameraFrame: Boolean,
        hasPendingSensitiveAction: Boolean = false
    ): AiRouteDecision {
        val trimmed = rawTranscript.trim()
        val lower = trimmed.lowercase(Locale.ROOT)

        // 1. Deterministic local device/HUD/status/sensitive commands first
        val parsedLocal = EvaVoiceCommandParser.parseLocalCommand(trimmed)
        if (parsedLocal != null) {
            // Confirm/Cancel only hijack when a sensitive action is actually pending
            val isConfirmOrCancel = parsedLocal is LocalVoiceCommand.ConfirmPendingAction ||
                parsedLocal is LocalVoiceCommand.CancelPendingAction
            if (!isConfirmOrCancel || hasPendingSensitiveAction) {
                return AiRouteDecision(
                    destination = AiRouteDestination.LOCAL_DEVICE_COMMAND,
                    reason = "Handled locally by voice command engine",
                    localCommand = parsedLocal
                )
            }
        }

        // 2. Explicit internet search / latest price / live web lookup -> Gemini + Google Search
        if (SEARCH_PATTERNS.any { lower.contains(it) }) {
            return AiRouteDecision(
                destination = AiRouteDestination.CLOUD_GEMINI_SEARCH,
                reason = "Requires live internet search",
                enableGoogleSearch = true
            )
        }

        // 3. Explicit cloud reasoning / foreign translation / math / currency -> Gemini Cloud
        if (CLOUD_REASONING_PATTERNS.any { lower.contains(it) } || containsMathExpression(lower)) {
            return AiRouteDecision(
                destination = AiRouteDestination.CLOUD_GEMINI_REASONING,
                reason = "Requires cloud reasoning, translation, or calculation"
            )
        }

        // 4. Local OCR ("read this", "is par kya likha hai", "padho") -> ML Kit offline OCR (0 cloud calls)
        if (hasCameraFrame && OCR_PATTERNS.any { lower.contains(it) }) {
            return AiRouteDecision(
                destination = AiRouteDestination.LOCAL_OCR,
                reason = "Handled offline by ML Kit Devanagari+Latin OCR"
            )
        }

        // 5. Everyday visual identification ("ye kya hai?", "what is in front of me?", "color kya hai?") -> Local Vision Engine (0 cloud calls)
        if (hasCameraFrame && LOCAL_VISION_PATTERNS.any { lower.contains(it) }) {
            return AiRouteDecision(
                destination = AiRouteDestination.LOCAL_VISION,
                reason = "Handled offline by Local Vision Engine"
            )
        }

        // 6. Default complex/open-ended questions escalate to Gemini Cloud
        return AiRouteDecision(
            destination = AiRouteDestination.CLOUD_GEMINI_REASONING,
            reason = "Open-ended question routed to Gemini on-demand"
        )
    }

    private fun containsMathExpression(lower: String): Boolean {
        return Regex("\\d+\\s*(?:\\+|\\-|\\*|/|x|into|plus|minus|percent|%|divided)\\s*\\d+").containsMatchIn(lower)
    }
}
