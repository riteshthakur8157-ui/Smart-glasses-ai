package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.evaPrefsDataStore by preferencesDataStore(name = "eva_hud_prefs")

data class HudPreferences(
    val ttsEnabled: Boolean = true,
    val wakeWordEnabled: Boolean = true,
    val translateTargetLang: String = "English",
    val telepromptSpeed: Float = 1.0f,
    val telepromptFontSp: Float = 20f
)

class EvaLocalRepository(
    private val context: Context,
    private val dao: EvaDao
) {
    private object Keys {
        val TTS_ENABLED = booleanPreferencesKey("tts_enabled")
        val WAKE_WORD_ENABLED = booleanPreferencesKey("wake_word_enabled")
        val TRANSLATE_TARGET = stringPreferencesKey("translate_target")
        val TELEPROMPT_SPEED = floatPreferencesKey("teleprompt_speed")
        val TELEPROMPT_FONT_SP = floatPreferencesKey("teleprompt_font_sp")
    }

    val preferences: Flow<HudPreferences> = context.evaPrefsDataStore.data.map { prefs ->
        HudPreferences(
            ttsEnabled = prefs[Keys.TTS_ENABLED] ?: true,
            wakeWordEnabled = prefs[Keys.WAKE_WORD_ENABLED] ?: true,
            translateTargetLang = prefs[Keys.TRANSLATE_TARGET] ?: "English",
            telepromptSpeed = prefs[Keys.TELEPROMPT_SPEED] ?: 1.0f,
            telepromptFontSp = prefs[Keys.TELEPROMPT_FONT_SP] ?: 20f
        )
    }

    val voiceNotes: Flow<List<VoiceNoteEntity>> = dao.observeVoiceNotes()
    val tasks: Flow<List<HudTaskEntity>> = dao.observeTasks()
    val scripts: Flow<List<TelepromptScriptEntity>> = dao.observeScripts()
    val recordings: Flow<List<AudioRecordingEntity>> = dao.observeRecordings()

    suspend fun ensureStarterScripts() {
        if (dao.scriptCount() == 0) {
            dao.insertScript(
                TelepromptScriptEntity(
                    title = "Product Keynote Intro",
                    body = "Welcome everyone. Today we are previewing Eva HUD — a monochrome optical display designed to keep your eyes up and hands free.\n\nNotice how every piece of telemetry floats in crisp neon green without blocking your view of the real world.\n\nJust say Hey Eva to identify objects in front of you, translate a live conversation, or capture a quick voice note without ever reaching for your phone.\n\nKeep your gaze steady, breathe naturally, and let the teleprompter guide your pace."
                )
            )
            dao.insertScript(
                TelepromptScriptEntity(
                    title = "Hinglish Demo Pitch",
                    body = "Namaste dosto! Yeh hai Eva HUD — aapka smart glasses AI assistant.\n\nBas boliye Hey Eva, aur yeh camera se cheezein identify karega, live translation dikhayega, aur aapke voice notes locally save karega.\n\nClean monochrome green optics ka fayda yeh hai ki aankhon par bilkul strain nahi aata aur har important line seedhe nazar ke saamne rehti hai."
                )
            )
        }
    }

    suspend fun saveVoiceNote(title: String, content: String, sourceMode: String = "conversate"): Long {
        return dao.insertVoiceNote(
            VoiceNoteEntity(
                title = title.ifBlank { "Voice Note" },
                content = content.trim(),
                sourceMode = sourceMode
            )
        )
    }

    suspend fun deleteVoiceNote(id: Long) = dao.deleteVoiceNote(id)

    suspend fun addTask(title: String): Long =
        dao.insertTask(HudTaskEntity(title = title.trim()))

    suspend fun toggleTask(id: Long, isDone: Boolean) = dao.setTaskDone(id, isDone)

    suspend fun deleteTask(id: Long) = dao.deleteTask(id)

    suspend fun saveScript(title: String, body: String): Long =
        dao.insertScript(TelepromptScriptEntity(title = title.trim(), body = body.trim()))

    suspend fun deleteScript(id: Long) = dao.deleteScript(id)

    suspend fun addRecording(label: String, filePath: String, durationSec: Int): Long =
        dao.insertRecording(
            AudioRecordingEntity(
                label = label,
                filePath = filePath,
                durationSec = durationSec
            )
        )

    suspend fun deleteRecording(id: Long) = dao.deleteRecording(id)

    suspend fun setTtsEnabled(enabled: Boolean) {
        context.evaPrefsDataStore.edit { it[Keys.TTS_ENABLED] = enabled }
    }

    suspend fun setWakeWordEnabled(enabled: Boolean) {
        context.evaPrefsDataStore.edit { it[Keys.WAKE_WORD_ENABLED] = enabled }
    }

    suspend fun setTranslateTarget(language: String) {
        context.evaPrefsDataStore.edit { it[Keys.TRANSLATE_TARGET] = language }
    }

    suspend fun setTelepromptSpeed(speed: Float) {
        context.evaPrefsDataStore.edit { it[Keys.TELEPROMPT_SPEED] = speed.coerceIn(0.4f, 3.0f) }
    }

    suspend fun setTelepromptFontSp(sizeSp: Float) {
        context.evaPrefsDataStore.edit { it[Keys.TELEPROMPT_FONT_SP] = sizeSp.coerceIn(14f, 32f) }
    }
}
