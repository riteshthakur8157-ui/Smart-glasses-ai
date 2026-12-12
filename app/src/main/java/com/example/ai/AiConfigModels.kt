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
    val wakeWordEnabled: Boolean = true,
    val showBoxes: Boolean = true,
    val liveAudioEnabled: Boolean = false,
    val translateSource: String = "Hinglish",
    val translateTarget: String = "English",
    val permissionRationaleShown: Boolean = false,
    val setupCompleted: Boolean = false,
    val localOnlyMode: Boolean = false,
    val ttsVoiceName: String? = null,
    val ttsSpeechRate: Float = 0.97f,
    val ttsPitch: Float = 1.0f
)

/**
 * Latest-version Gemini model defaults & dynamic ListModels selector.
 * Never hardcodes retired preview models (such as gemini-2.0-flash-exp).
 */
object EvaModels {
    const val PRIMARY_VISION_MODEL = "gemini-2.5-flash"
    const val FALLBACK_VISION_MODEL = "gemini-2.5-flash-lite"
    const val TTS_MODEL = "gemini-2.5-flash-preview-tts"
    const val PRIMARY_TTS_VOICE = "Kore"
    const val FALLBACK_TTS_VOICE = "Leda"

    private val VERSION_REGEX = Regex("gemini-(\\d+)(?:\\.(\\d+))?")

    /**
     * Extracts comparable numeric version score (e.g. 2.5 -> 205, 3.0 -> 300) so ListModels
     * always picks the latest available version dynamically.
     */
    fun extractVersionScore(modelName: String): Int {
        val lower = modelName.lowercase()
        val match = VERSION_REGEX.find(lower)
        val major = match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val minor = match?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
        val latestBonus = if (lower.contains("latest")) 50 else 0
        return major * 100 + minor + latestBonus
    }

    /**
     * Picks the latest available Gemini Flash model supporting generateContent.
     */
    fun pickLatestVisionFlashModel(models: List<ListedGeminiModel>): String? {
        val eligible = models.filter { model ->
            val lower = model.name.lowercase()
            val supportsGenerate = model.supportedMethods.isEmpty() ||
                "generateContent" in model.supportedMethods
            supportsGenerate &&
                lower.contains("gemini") &&
                lower.contains("flash") &&
                !lower.contains("tts") &&
                !lower.contains("embedding") &&
                !lower.contains("image") &&
                !lower.contains("audio") &&
                !lower.contains("exp")
        }
        return eligible
            .sortedWith(
                compareByDescending<ListedGeminiModel> { extractVersionScore(it.name) }
                    .thenByDescending { !it.name.lowercase().contains("lite") }
                    .thenByDescending { !it.name.lowercase().contains("preview") }
            )
            .firstOrNull()?.name
    }

    /**
     * Picks the latest available Gemini TTS model supporting generateContent.
     */
    fun pickLatestTtsModel(models: List<ListedGeminiModel>): String? {
        val eligible = models.filter { model ->
            val lower = model.name.lowercase()
            val supportsGenerate = model.supportedMethods.isEmpty() ||
                "generateContent" in model.supportedMethods
            supportsGenerate &&
                lower.contains("gemini") &&
                lower.contains("tts")
        }
        return eligible
            .sortedWith(
                compareByDescending<ListedGeminiModel> { extractVersionScore(it.name) }
                    .thenByDescending { it.name.lowercase().contains("flash") }
            )
            .firstOrNull()?.name
    }

    /**
     * Picks the latest available Live / native-audio model supporting bidiGenerateContent.
     * Excludes retired experimental models like gemini-2.0-flash-exp.
     */
    fun pickLatestLiveAudioModel(models: List<ListedGeminiModel>): String? {
        val eligible = models.filter { model ->
            val lower = model.name.lowercase()
            val supportsBidi = "bidiGenerateContent" in model.supportedMethods
            supportsBidi &&
                lower.contains("gemini") &&
                !lower.contains("gemini-2.0-flash-exp")
        }
        return eligible
            .sortedWith(
                compareByDescending<ListedGeminiModel> { it.name.lowercase().contains("native-audio") }
                    .thenByDescending { extractVersionScore(it.name) }
                    .thenByDescending { it.name.lowercase().contains("flash") }
                    .thenByDescending { it.name.lowercase().contains("live") }
            )
            .firstOrNull()?.name
    }
}

data class ResolvedModels(
    val visionPrimary: String = EvaModels.PRIMARY_VISION_MODEL,
    val visionFallback: String? = EvaModels.FALLBACK_VISION_MODEL,
    val ttsModel: String = EvaModels.TTS_MODEL,
    val liveAudioModel: String? = null,
    val verifiedWithListModels: Boolean = false
)

data class ConversationTurn(
    val userText: String,
    val assistantSpeech: String,
    val timestampMs: Long = System.currentTimeMillis()
)
