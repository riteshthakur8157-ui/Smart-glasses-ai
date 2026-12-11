package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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

    private val seedMutex = Mutex()

    val preferences: Flow<HudPreferences> = context.evaPrefsDataStore.data
        .catch { err ->
            EvaLogger.error("PREFS", "datastore_read_failed", throwable = err)
            emit(emptyPreferences())
        }
        .map { prefs ->
            HudPreferences(
                ttsEnabled = prefs[Keys.TTS_ENABLED] ?: true,
                wakeWordEnabled = prefs[Keys.WAKE_WORD_ENABLED] ?: true,
                translateTargetLang = prefs[Keys.TRANSLATE_TARGET] ?: "English",
                telepromptSpeed = (prefs[Keys.TELEPROMPT_SPEED] ?: 1.0f).coerceIn(0.4f, 3.0f),
                telepromptFontSp = (prefs[Keys.TELEPROMPT_FONT_SP] ?: 20f).coerceIn(14f, 32f)
            )
        }

    val voiceNotes: Flow<List<VoiceNoteEntity>> = dao.observeVoiceNotes()
        .catch { err ->
            EvaLogger.error("ROOM", "observe_notes_failed", throwable = err)
            emit(emptyList())
        }

    val tasks: Flow<List<HudTaskEntity>> = dao.observeTasks()
        .catch { err ->
            EvaLogger.error("ROOM", "observe_tasks_failed", throwable = err)
            emit(emptyList())
        }

    val scripts: Flow<List<TelepromptScriptEntity>> = dao.observeScripts()
        .catch { err ->
            EvaLogger.error("ROOM", "observe_scripts_failed", throwable = err)
            emit(emptyList())
        }

    val recordings: Flow<List<AudioRecordingEntity>> = dao.observeRecordings()
        .catch { err ->
            EvaLogger.error("ROOM", "observe_recordings_failed", throwable = err)
            emit(emptyList())
        }

    suspend fun ensureStarterScripts(): Result<Unit> = seedMutex.withLock {
        safeDbCall("seed_starter_scripts") {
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
    }

    suspend fun saveVoiceNote(title: String, content: String, sourceMode: String = "conversate"): Result<Long> {
        val cleanContent = content.trim().take(2000)
        if (cleanContent.isEmpty()) {
            return Result.failure(IllegalArgumentException("Voice note content cannot be empty."))
        }
        val cleanTitle = title.trim().ifBlank { "Voice Note" }.take(64)
        return safeDbCall("save_voice_note") {
            dao.insertVoiceNote(
                VoiceNoteEntity(
                    title = cleanTitle,
                    content = cleanContent,
                    sourceMode = sourceMode.ifBlank { "conversate" }
                )
            )
        }
    }

    suspend fun deleteVoiceNote(id: Long): Result<Unit> =
        safeDbCall("delete_voice_note") { dao.deleteVoiceNote(id) }

    suspend fun addTask(title: String): Result<Long> {
        val cleanTitle = title.trim().take(160)
        if (cleanTitle.isEmpty()) {
            return Result.failure(IllegalArgumentException("Task title cannot be empty."))
        }
        return safeDbCall("add_task") {
            dao.insertTask(HudTaskEntity(title = cleanTitle))
        }
    }

    suspend fun toggleTask(id: Long, isDone: Boolean): Result<Unit> =
        safeDbCall("toggle_task") { dao.setTaskDone(id, isDone) }

    suspend fun deleteTask(id: Long): Result<Unit> =
        safeDbCall("delete_task") { dao.deleteTask(id) }

    suspend fun saveScript(title: String, body: String): Result<Long> {
        val cleanBody = body.trim().take(8000)
        if (cleanBody.isEmpty()) {
            return Result.failure(IllegalArgumentException("Script body cannot be empty."))
        }
        val cleanTitle = title.trim().ifBlank { "Untitled Script" }.take(64)
        return safeDbCall("save_script") {
            dao.insertScript(TelepromptScriptEntity(title = cleanTitle, body = cleanBody))
        }
    }

    suspend fun deleteScript(id: Long): Result<Unit> =
        safeDbCall("delete_script") { dao.deleteScript(id) }

    suspend fun addRecording(label: String, filePath: String, durationSec: Int): Result<Long> {
        if (filePath.isBlank()) {
            return Result.failure(IllegalArgumentException("Invalid recording file path."))
        }
        return safeDbCall("add_recording") {
            dao.insertRecording(
                AudioRecordingEntity(
                    label = label.trim().ifBlank { "HUD Memo" }.take(64),
                    filePath = filePath,
                    durationSec = durationSec.coerceAtLeast(1)
                )
            )
        }
    }

    suspend fun deleteRecording(id: Long): Result<Unit> =
        safeDbCall("delete_recording") { dao.deleteRecording(id) }

    suspend fun setTtsEnabled(enabled: Boolean) {
        safePrefWrite("set_tts") { it[Keys.TTS_ENABLED] = enabled }
    }

    suspend fun setWakeWordEnabled(enabled: Boolean) {
        safePrefWrite("set_wake_word") { it[Keys.WAKE_WORD_ENABLED] = enabled }
    }

    suspend fun setTranslateTarget(language: String) {
        val clean = language.trim().ifBlank { "English" }
        safePrefWrite("set_translate_target") { it[Keys.TRANSLATE_TARGET] = clean }
    }

    suspend fun setTelepromptSpeed(speed: Float) {
        safePrefWrite("set_teleprompt_speed") { it[Keys.TELEPROMPT_SPEED] = speed.coerceIn(0.4f, 3.0f) }
    }

    suspend fun setTelepromptFontSp(sizeSp: Float) {
        safePrefWrite("set_teleprompt_font_sp") { it[Keys.TELEPROMPT_FONT_SP] = sizeSp.coerceIn(14f, 32f) }
    }

    private suspend inline fun <T> safeDbCall(op: String, block: () -> T): Result<T> {
        return try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            EvaLogger.error("ROOM", "${op}_failed", throwable = e)
            Result.failure(e)
        }
    }

    private suspend inline fun safePrefWrite(
        op: String,
        crossinline transform: (androidx.datastore.preferences.core.MutablePreferences) -> Unit
    ) {
        try {
            context.evaPrefsDataStore.edit { prefs -> transform(prefs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            EvaLogger.error("PREFS", "${op}_failed", throwable = e)
        }
    }
}
