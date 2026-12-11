package com.example.ai

enum class EvaLanguage(
    val storageKey: String,
    val displayName: String,
    val speechLocaleTag: String,
    val promptHint: String
) {
    HINGLISH(
        storageKey = "hinglish",
        displayName = "Hinglish",
        speechLocaleTag = "hi-IN",
        promptHint = "Reply in natural spoken Hinglish (everyday Hindi + simple English words)."
    ),
    HINDI(
        storageKey = "hindi",
        displayName = "हिन्दी",
        speechLocaleTag = "hi-IN",
        promptHint = "Reply in natural everyday spoken Hindi (Devanagari script)."
    ),
    ENGLISH(
        storageKey = "english",
        displayName = "English",
        speechLocaleTag = "en-IN",
        promptHint = "Reply in natural everyday spoken English."
    );

    companion object {
        fun fromStorageKey(key: String?): EvaLanguage =
            entries.firstOrNull { it.storageKey.equals(key, ignoreCase = true) } ?: HINGLISH
    }
}

enum class ScanSpeed(
    val storageKey: String,
    val displayName: String,
    val intervalMs: Long
) {
    FAST("fast", "Fast (3s)", 3_000L),
    NORMAL("normal", "Normal (4s)", 4_000L),
    BATTERY("battery", "Slow (6s)", 6_000L);

    companion object {
        fun fromStorageKey(key: String?): ScanSpeed =
            entries.firstOrNull { it.storageKey.equals(key, ignoreCase = true) } ?: NORMAL
    }
}

data class EvaSettings(
    val language: EvaLanguage = EvaLanguage.HINGLISH,
    val scanSpeed: ScanSpeed = ScanSpeed.NORMAL,
    val voiceEnabled: Boolean = true,
    val wakeWordEnabled: Boolean = false
)

object EvaModels {
    const val PRIMARY_VISION_MODEL = "gemini-2.5-flash"
    const val FALLBACK_VISION_MODEL = "gemini-2.5-flash-lite"
    const val TTS_MODEL = "gemini-2.5-flash-preview-tts"
    const val PRIMARY_TTS_VOICE = "Kore"
    const val FALLBACK_TTS_VOICE = "Leda"
}

data class ResolvedModels(
    val visionPrimary: String = EvaModels.PRIMARY_VISION_MODEL,
    val visionFallback: String? = EvaModels.FALLBACK_VISION_MODEL,
    val ttsModel: String? = EvaModels.TTS_MODEL,
    val verifiedWithListModels: Boolean = false
)

data class ConversationTurn(
    val userText: String,
    val assistantSpeech: String,
    val timestampMs: Long = System.currentTimeMillis()
)
