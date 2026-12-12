package com.example.ai

import java.util.Locale

enum class LocalStatusType { TIME, DATE, BATTERY, WEATHER }

enum class MediaControlAction { PLAY_PAUSE, NEXT, PREVIOUS, VOLUME_UP, VOLUME_DOWN }

sealed class LocalVoiceCommand {
    data object Repeat : LocalVoiceCommand()
    data object Stop : LocalVoiceCommand()
    data object PauseScan : LocalVoiceCommand()
    data object ResumeScan : LocalVoiceCommand()
    data class BoxesToggle(val show: Boolean) : LocalVoiceCommand()
    data class VoiceMuteToggle(val mute: Boolean) : LocalVoiceCommand()
    data class LanguageChange(val language: EvaLanguage) : LocalVoiceCommand()
    data class LocalStatusQuery(val type: LocalStatusType) : LocalVoiceCommand()
    data class MediaControl(val action: MediaControlAction) : LocalVoiceCommand()
    data object TakeScreenshot : LocalVoiceCommand()
    data object TakePhoto : LocalVoiceCommand()
    data class LiveTranslateControl(
        val enabled: Boolean,
        val sourceLang: String? = null,
        val targetLang: String? = null
    ) : LocalVoiceCommand()
    data class LiveAudioToggle(val enabled: Boolean) : LocalVoiceCommand()
    data class RememberNote(val noteText: String) : LocalVoiceCommand()
    data object RecallNotes : LocalVoiceCommand()
    data class Navigate(val destination: String) : LocalVoiceCommand()
    data class RequestCall(val target: String) : LocalVoiceCommand()
    data class RequestSms(val target: String, val message: String) : LocalVoiceCommand()
    data class RequestShare(val content: String) : LocalVoiceCommand()
    data object ConfirmPendingAction : LocalVoiceCommand()
    data object CancelPendingAction : LocalVoiceCommand()
    data object OpenModelSetup : LocalVoiceCommand()
}

/**
 * Fast local fuzzy voice command matcher (Hindi, English, Hinglish).
 * Handles immediate device controls without waiting for network; anything unclear or visual
 * returns null so it routes through the single Gemini intent-classification call.
 */
object EvaVoiceCommandParser {

    private val KNOWN_LANGUAGES = listOf(
        "hindi" to "Hindi",
        "हिन्दी" to "Hindi",
        "हिंदी" to "Hindi",
        "hinglish" to "Hinglish",
        "english" to "English",
        "अंग्रेजी" to "English",
        "chinese" to "Chinese",
        "mandarin" to "Chinese",
        "japanese" to "Japanese",
        "korean" to "Korean",
        "spanish" to "Spanish",
        "french" to "French",
        "german" to "German",
        "arabic" to "Arabic",
        "punjabi" to "Punjabi",
        "tamil" to "Tamil",
        "telugu" to "Telugu",
        "bengali" to "Bengali",
        "marathi" to "Marathi",
        "gujarati" to "Gujarati",
        "urdu" to "Urdu",
        "russian" to "Russian",
        "italian" to "Italian"
    )

    fun parseLocalCommand(rawTranscript: String): LocalVoiceCommand? {
        val trimmed = rawTranscript.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.ROOT).replace(Regex("[?!।,.]+$"), "").trim()

        // 1. Live Translate ON/OFF and language-pair switching
        if (lower.matches(Regex("(?iu).*(?:live translate|live translation|interpreter|anuvad mode|अनुवाद मोड).*"))) {
            val turnOff = lower.contains("off") || lower.contains("stop") || lower.contains("band") || lower.contains("बंद")
            val pair = extractLanguagePair(lower)
            return LocalVoiceCommand.LiveTranslateControl(
                enabled = !turnOff,
                sourceLang = pair?.first,
                targetLang = pair?.second
            )
        }
        // Pure language pair command like "English se Hindi" or "Chinese to English"
        if (lower.split(Regex("\\s+")).size <= 5) {
            val pair = extractLanguagePair(lower)
            if (pair != null && !lower.contains("translate this") && !lower.contains("isko translate") && !lower.contains("sign")) {
                return LocalVoiceCommand.LiveTranslateControl(
                    enabled = true,
                    sourceLang = pair.first,
                    targetLang = pair.second
                )
            }
        }

        // 2. Live Audio-to-Audio voice assistant mode
        if (lower.matches(Regex("(?iu).*(?:live audio|audio mode|live voice|live conversation|voice mode|लाइव ऑडियो).*"))) {
            val off = lower.contains("off") || lower.contains("stop") || lower.contains("band") || lower.contains("बंद")
            return LocalVoiceCommand.LiveAudioToggle(enabled = !off)
        }

        // 3. Screenshot & Photo
        if (lower.matches(Regex("(?iu).*(?:take a? ?screenshot|screenshot lo|screenshot le lo|screenshot lena|स्क्रीनशॉट|capture screen).*"))) {
            return LocalVoiceCommand.TakeScreenshot
        }
        if (lower.matches(Regex("(?iu).*(?:take a? ?photo|take a? ?picture|click a? ?photo|photo lo|photo kheecho|photo khicho|फोटो लो|फोटो खींचो).*"))) {
            return LocalVoiceCommand.TakePhoto
        }

        // 4. Remember this / Recall
        val rememberRegex = Regex(
            "(?iu)^(?:please\\s+)?(?:ye\\s+yaad\\s+rakho|yeh\\s+yaad\\s+rakho|yaad\\s+rakho|yaad\\s+rakhna|याद\\s+रखो|यह\\s+याद\\s+रखो|remember\\s+that|remember|note\\s+that|note\\s+this|save\\s+note)\\s*[:,-]?\\s*(.+)$"
        )
        rememberRegex.find(trimmed)?.let { match ->
            val note = match.groupValues[1].trim()
            if (note.isNotEmpty()) return LocalVoiceCommand.RememberNote(note)
        }

        if (lower.matches(
                Regex("(?iu).*(?:kya yaad rakhne ko kaha|kya yaad rakha|yaad dilao|recall notes|my notes|mere notes|what did i ask you to remember|what did i tell you to remember|क्या याद रखने को कहा).*")
            )
        ) {
            return LocalVoiceCommand.RecallNotes
        }

        // 5. Navigation
        val navEn = Regex("(?iu)^(?:please\\s+)?(?:navigate\\s+to|directions\\s+to|take\\s+me\\s+to|route\\s+to|go\\s+to)\\s+(.+)$")
        navEn.find(trimmed)?.let { match ->
            val dest = match.groupValues[1].trim()
            if (dest.isNotEmpty()) return LocalVoiceCommand.Navigate(dest)
        }
        val navHi = Regex("(?iu)^(.+?)\\s+(?:ka\\s+rasta\\s+dikhao|ka\\s+rasta|le\\s+chalo|का\\s+रास्ता\\s+दिखाओ|ले\\s+चलो)$")
        navHi.find(trimmed)?.let { match ->
            val dest = match.groupValues[1].trim()
            if (dest.isNotEmpty()) return LocalVoiceCommand.Navigate(dest)
        }

        // 6. Boxes ON / OFF
        if (lower.matches(Regex("(?iu).*(?:boxes\\s+off|box\\s+off|hide\\s+boxes|box\\s+hatao|box\\s+band|बॉक्स\\s+बंद|बॉक्स\\s+हटाओ).*"))) {
            return LocalVoiceCommand.BoxesToggle(show = false)
        }
        if (lower.matches(Regex("(?iu).*(?:boxes\\s+on|box\\s+on|show\\s+boxes|box\\s+dikhao|box\\s+chalu|बॉक्स\\s+दिखाओ|बॉक्स\\s+चालू).*"))) {
            return LocalVoiceCommand.BoxesToggle(show = true)
        }

        // 7. Mute / Unmute voice
        if (lower.matches(Regex("(?iu)^(?:mute|mute voice|voice off|awaz band|awaz band karo|आवाज बंद|आवाज़ बंद|silent mode)$"))) {
            return LocalVoiceCommand.VoiceMuteToggle(mute = true)
        }
        if (lower.matches(Regex("(?iu)^(?:unmute|unmute voice|voice on|awaz chalu|awaz chalu karo|आवाज चालू|आवाज़ चालू)$"))) {
            return LocalVoiceCommand.VoiceMuteToggle(mute = false)
        }

        // 8. Repeat / Stop / Pause Scan / Resume Scan
        if (lower.matches(Regex("(?iu)^(?:repeat|repeat that|say again|again|fir se bolo|phir se bolo|fir se batao|phir se batao|dohrao|kya bola|दोहराओ|फिर से बोलो)$"))) {
            return LocalVoiceCommand.Repeat
        }
        if (lower.matches(Regex("(?iu)^(?:stop|chup|chup raho|ruk jao|shant|quiet|cancel|band karo|चुप|रुक जाओ|बंद करो)$"))) {
            return LocalVoiceCommand.Stop
        }
        if (lower.matches(Regex("(?iu)^(?:pause|pause scan|pause scanning|auto scan pause|scan pause|scan roko|scan band karo|रोको|स्कैन रोको)$"))) {
            return LocalVoiceCommand.PauseScan
        }
        if (lower.matches(Regex("(?iu)^(?:resume|resume scan|resume scanning|start scan|scan chalu karo|chalu karo|shuru karo|continue|स्कैन शुरू करो)$"))) {
            return LocalVoiceCommand.ResumeScan
        }

        // 9. Language switch (explicit assistant language)
        if (lower.matches(Regex("(?iu)^(?:switch to hindi|hindi mode|hindi mein bolo|speak hindi|हिन्दी में बोलो|हिंदी में बोलो)$"))) {
            return LocalVoiceCommand.LanguageChange(EvaLanguage.HINDI)
        }
        if (lower.matches(Regex("(?iu)^(?:switch to english|english mode|english mein bolo|speak english|अंग्रेजी में बोलो)$"))) {
            return LocalVoiceCommand.LanguageChange(EvaLanguage.ENGLISH)
        }
        if (lower.matches(Regex("(?iu)^(?:switch to hinglish|hinglish mode|hinglish mein bolo|speak hinglish)$"))) {
            return LocalVoiceCommand.LanguageChange(EvaLanguage.HINGLISH)
        }

        // 10. Local Time / Date / Battery / Weather (zero AI calls!)
        if (lower.matches(Regex("(?iu)^(?:what\\s+time\\s+is\\s+it|what'?s\\s+the\\s+time|time\\s+please|time|kitne\\s+baje\\s+hain|kitna\\s+baja\\s+hai|time\\s+kya\\s+hua|samay\\s+kya\\s+hua|कितने\\s+बजे\\s+हैं|समय\\s+क्या\\s+हुआ)$"))) {
            return LocalVoiceCommand.LocalStatusQuery(LocalStatusType.TIME)
        }
        if (lower.matches(Regex("(?iu)^(?:what\\s+is\\s+today'?s\\s+date|what'?s\\s+the\\s+date|today'?s\\s+date|date|aaj\\s+kya\\s+tarikh\\s+hai|aaj\\s+ki\\s+tarikh|aaj\\s+kaun\\s+sa\\s+din\\s+hai|आज\\s+क्या\\s+तारीख\\s+है)$"))) {
            return LocalVoiceCommand.LocalStatusQuery(LocalStatusType.DATE)
        }
        if (lower.matches(Regex("(?iu)^(?:battery|battery\\s+level|battery\\s+percent|battery\\s+percentage|battery\\s+status|battery\\s+kitni\\s+hai|charge\\s+kitna\\s+hai|बैटरी\\s+कितनी\\s+है)$"))) {
            return LocalVoiceCommand.LocalStatusQuery(LocalStatusType.BATTERY)
        }
        if (lower.matches(Regex("(?iu)^(?:weather|what'?s\\s+the\\s+weather|how\\s+is\\s+the\\s+weather|mausam\\s+kaisa\\s+hai|aaj\\s+ka\\s+mausam|मौसम\\s+कैसा\\s+है)$"))) {
            return LocalVoiceCommand.LocalStatusQuery(LocalStatusType.WEATHER)
        }

        // 11. Media & Volume control
        if (lower.matches(Regex("(?iu)^(?:play|play music|pause music|music play|music pause|media play|media pause|gana bajao|gana roko|गाना बजाओ|गाना रोको)$"))) {
            return LocalVoiceCommand.MediaControl(MediaControlAction.PLAY_PAUSE)
        }
        if (lower.matches(Regex("(?iu)^(?:next|next song|next track|skip song|agla gana|अगला गाना)$"))) {
            return LocalVoiceCommand.MediaControl(MediaControlAction.NEXT)
        }
        if (lower.matches(Regex("(?iu)^(?:previous|previous song|previous track|pichla gana|पिछला गाना)$"))) {
            return LocalVoiceCommand.MediaControl(MediaControlAction.PREVIOUS)
        }
        if (lower.matches(Regex("(?iu)^(?:volume up|increase volume|louder|awaz badhao|आवाज बढ़ाओ|आवाज़ बढ़ाओ)$"))) {
            return LocalVoiceCommand.MediaControl(MediaControlAction.VOLUME_UP)
        }
        if (lower.matches(Regex("(?iu)^(?:volume down|decrease volume|quieter|awaz kam karo|आवाज कम करो|आवाज़ कम करो)$"))) {
            return LocalVoiceCommand.MediaControl(MediaControlAction.VOLUME_DOWN)
        }

        // 12. Sensitive actions (always routed through explicit confirmation!)
        val callRegex = Regex("(?iu)^(?:please\\s+)?(?:call|dial|phone)\\s+([+\\d\\s\\-]{4,}|[\\p{L}\\s]{2,28})$")
        callRegex.find(trimmed)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.isNotBlank() && !target.equals("me", true)) {
                return LocalVoiceCommand.RequestCall(target)
            }
        }
        val callHiRegex = Regex("(?iu)^([+\\d\\s\\-]{4,}|[\\p{L}\\s]{2,28})\\s+(?:ko\\s+call\\s+karo|ko\\s+phone\\s+karo|को\\s+कॉल\\s+करो)$")
        callHiRegex.find(trimmed)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.isNotBlank()) return LocalVoiceCommand.RequestCall(target)
        }

        val smsRegex = Regex("(?iu)^(?:send\\s+(?:a\\s+)?(?:message|sms|text)\\s+to|message|sms)\\s+([^:,]+?)(?:\\s+(?:saying|that|:)\\s+(.+))?$")
        smsRegex.find(trimmed)?.let { m ->
            val target = m.groupValues[1].trim()
            val body = m.groupValues[2].trim()
            if (target.isNotBlank()) return LocalVoiceCommand.RequestSms(target, body)
        }

        val shareRegex = Regex("(?iu)^(?:share\\s+(?:this|text|screen|summary)|ise\\s+share\\s+karo|इसे\\s+शेयर\\s+करो)(?:\\s+(.+))?$")
        shareRegex.find(trimmed)?.let { m ->
            return LocalVoiceCommand.RequestShare(m.groupValues[1].trim())
        }

        // 13. Confirmation / Cancellation for pending sensitive actions
        if (lower.matches(Regex("(?iu)^(?:yes|confirm|proceed|haan|ha|han|kar do|bhej do|हाँ|हां|कन्फर्म)$"))) {
            return LocalVoiceCommand.ConfirmPendingAction
        }
        if (lower.matches(Regex("(?iu)^(?:no|don'?t|mat karo|nahi|nahin|cancel action|नहीं|मत करो)$"))) {
            return LocalVoiceCommand.CancelPendingAction
        }

        // 14. Model setup screen
        if (lower.matches(Regex("(?iu).*(?:model setup|download models|ai setup|local models).*"))) {
            return LocalVoiceCommand.OpenModelSetup
        }

        return null
    }

    fun extractLanguagePair(lowerText: String): Pair<String, String>? {
        val pairRegex = Regex("(?iu)([\\p{L}]+)\\s+(?:to|se|से|into|->|→)\\s+([\\p{L}]+)")
        val match = pairRegex.find(lowerText) ?: return null
        val src = normalizeLanguageName(match.groupValues[1]) ?: return null
        val dst = normalizeLanguageName(match.groupValues[2]) ?: return null
        if (src.equals(dst, ignoreCase = true)) return null
        return src to dst
    }

    fun normalizeLanguageName(token: String): String? {
        val clean = token.trim().lowercase(Locale.ROOT)
        return KNOWN_LANGUAGES.firstOrNull { it.first == clean }?.second
    }

    fun languageToLocaleTag(langName: String): String = when (langName.lowercase(Locale.ROOT)) {
        "hindi", "hinglish" -> "hi-IN"
        "english" -> "en-IN"
        "chinese" -> "zh-CN"
        "japanese" -> "ja-JP"
        "korean" -> "ko-KR"
        "spanish" -> "es-ES"
        "french" -> "fr-FR"
        "german" -> "de-DE"
        "arabic" -> "ar-SA"
        else -> "en-US"
    }
}
