package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.ai.EvaLanguage
import com.example.ai.EvaSettings
import com.example.ai.ScanSpeed
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

private val Context.evaPrefsDataStore: DataStore<Preferences> by preferencesDataStore(name = "eva_glasses_prefs")

data class EvaMemoryNote(
    val text: String,
    val createdAtMs: Long = System.currentTimeMillis()
)

/**
 * Lightweight DataStore-backed preferences & local notes repository for Eva Smart Glasses.
 * - Wake word is enabled by default for hands-free AR glasses experience.
 * - Stores language, translation pair, scan speed, voice, boxes visibility, live audio toggle, and local memory notes.
 */
class EvaLocalRepository(context: Context) {

    private val dataStore = context.applicationContext.evaPrefsDataStore

    private object Keys {
        val LANGUAGE = stringPreferencesKey("eva_language")
        val SCAN_SPEED = stringPreferencesKey("eva_scan_speed")
        val VOICE_ENABLED = booleanPreferencesKey("eva_voice_enabled")
        val WAKE_WORD_ENABLED = booleanPreferencesKey("eva_wake_word_enabled")
        val SHOW_BOXES = booleanPreferencesKey("eva_show_boxes")
        val LIVE_AUDIO_ENABLED = booleanPreferencesKey("eva_live_audio_enabled")
        val TRANSLATE_SOURCE = stringPreferencesKey("eva_translate_source")
        val TRANSLATE_TARGET = stringPreferencesKey("eva_translate_target")
        val MEMORY_NOTES_JSON = stringPreferencesKey("eva_memory_notes_json")
        val RATIONALE_SHOWN = booleanPreferencesKey("eva_perm_rationale_shown")
        val SETUP_COMPLETED = booleanPreferencesKey("eva_setup_completed")
        val LOCAL_ONLY_MODE = booleanPreferencesKey("eva_local_only_mode")
        val TTS_VOICE_NAME = stringPreferencesKey("eva_tts_voice_name")
        val TTS_SPEECH_RATE = stringPreferencesKey("eva_tts_speech_rate")
        val TTS_PITCH = stringPreferencesKey("eva_tts_pitch")
    }

    val settingsFlow: Flow<EvaSettings> = dataStore.data
        .catch { err ->
            if (err is IOException) {
                EvaLogger.warn("DATA", "prefs_read_error", throwable = err)
                emit(emptyPreferences())
            } else {
                throw err
            }
        }
        .map { prefs ->
            EvaSettings(
                language = EvaLanguage.fromStorageKey(prefs[Keys.LANGUAGE]),
                scanSpeed = ScanSpeed.fromStorageKey(prefs[Keys.SCAN_SPEED]),
                voiceEnabled = prefs[Keys.VOICE_ENABLED] ?: true,
                wakeWordEnabled = prefs[Keys.WAKE_WORD_ENABLED] ?: true,
                showBoxes = prefs[Keys.SHOW_BOXES] ?: true,
                liveAudioEnabled = prefs[Keys.LIVE_AUDIO_ENABLED] ?: false,
                translateSource = prefs[Keys.TRANSLATE_SOURCE] ?: "Hinglish",
                translateTarget = prefs[Keys.TRANSLATE_TARGET] ?: "English",
                permissionRationaleShown = prefs[Keys.RATIONALE_SHOWN] ?: false,
                setupCompleted = prefs[Keys.SETUP_COMPLETED] ?: false,
                localOnlyMode = prefs[Keys.LOCAL_ONLY_MODE] ?: false,
                ttsVoiceName = prefs[Keys.TTS_VOICE_NAME]?.takeIf { it.isNotBlank() },
                ttsSpeechRate = prefs[Keys.TTS_SPEECH_RATE]?.toFloatOrNull()?.coerceIn(0.65f, 1.6f) ?: 0.97f,
                ttsPitch = prefs[Keys.TTS_PITCH]?.toFloatOrNull()?.coerceIn(0.7f, 1.4f) ?: 1.0f
            )
        }

    val notesFlow: Flow<List<EvaMemoryNote>> = dataStore.data
        .catch { err ->
            if (err is IOException) emit(emptyPreferences()) else throw err
        }
        .map { prefs ->
            parseNotesJson(prefs[Keys.MEMORY_NOTES_JSON])
        }

    suspend fun setLanguage(language: EvaLanguage) {
        updatePrefs { it[Keys.LANGUAGE] = language.storageKey }
    }

    suspend fun setScanSpeed(speed: ScanSpeed) {
        updatePrefs { it[Keys.SCAN_SPEED] = speed.storageKey }
    }

    suspend fun setVoiceEnabled(enabled: Boolean) {
        updatePrefs { it[Keys.VOICE_ENABLED] = enabled }
    }

    suspend fun setWakeWordEnabled(enabled: Boolean) {
        updatePrefs { it[Keys.WAKE_WORD_ENABLED] = enabled }
    }

    suspend fun setShowBoxes(show: Boolean) {
        updatePrefs { it[Keys.SHOW_BOXES] = show }
    }

    suspend fun setLiveAudioEnabled(enabled: Boolean) {
        updatePrefs { it[Keys.LIVE_AUDIO_ENABLED] = enabled }
    }

    suspend fun setTranslatePair(source: String, target: String) {
        updatePrefs {
            it[Keys.TRANSLATE_SOURCE] = source.trim().ifBlank { "Hinglish" }
            it[Keys.TRANSLATE_TARGET] = target.trim().ifBlank { "English" }
        }
    }

    suspend fun markPermissionRationaleShown() {
        updatePrefs { it[Keys.RATIONALE_SHOWN] = true }
    }

    suspend fun setSetupCompleted(completed: Boolean) {
        updatePrefs { it[Keys.SETUP_COMPLETED] = completed }
    }

    suspend fun setLocalOnlyMode(enabled: Boolean) {
        updatePrefs { it[Keys.LOCAL_ONLY_MODE] = enabled }
    }

    suspend fun setTtsVoiceName(voiceName: String?) {
        updatePrefs {
            if (voiceName.isNullOrBlank()) {
                it.remove(Keys.TTS_VOICE_NAME)
            } else {
                it[Keys.TTS_VOICE_NAME] = voiceName
            }
        }
    }

    suspend fun setTtsSpeechRate(rate: Float) {
        updatePrefs { it[Keys.TTS_SPEECH_RATE] = rate.coerceIn(0.65f, 1.6f).toString() }
    }

    suspend fun setTtsPitch(pitch: Float) {
        updatePrefs { it[Keys.TTS_PITCH] = pitch.coerceIn(0.7f, 1.4f).toString() }
    }

    suspend fun addMemoryNote(noteText: String): List<EvaMemoryNote> {
        val clean = noteText.trim().take(240)
        if (clean.isEmpty()) return getMemoryNotes()
        var updated: List<EvaMemoryNote> = emptyList()
        updatePrefs { prefs ->
            val current = parseNotesJson(prefs[Keys.MEMORY_NOTES_JSON]).toMutableList()
            current.add(0, EvaMemoryNote(text = clean, createdAtMs = System.currentTimeMillis()))
            updated = current.take(MAX_MEMORY_NOTES)
            prefs[Keys.MEMORY_NOTES_JSON] = serializeNotesJson(updated)
        }
        return updated
    }

    suspend fun getMemoryNotes(): List<EvaMemoryNote> {
        return runCatching { notesFlow.first() }.getOrDefault(emptyList())
    }

    private suspend fun updatePrefs(block: (MutablePreferences) -> Unit) {
        runCatching {
            dataStore.edit(block)
        }.onFailure { err ->
            EvaLogger.warn("DATA", "prefs_write_error", throwable = err)
        }
    }

    companion object {
        private const val MAX_MEMORY_NOTES = 25

        internal fun parseNotesJson(raw: String?): List<EvaMemoryNote> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                val list = ArrayList<EvaMemoryNote>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val text = obj.optString("text", "").trim()
                    if (text.isNotEmpty()) {
                        list.add(EvaMemoryNote(text = text, createdAtMs = obj.optLong("ts", 0L)))
                    }
                }
                list
            }.getOrDefault(emptyList())
        }

        internal fun serializeNotesJson(notes: List<EvaMemoryNote>): String {
            val arr = JSONArray()
            for (note in notes) {
                arr.put(JSONObject().apply {
                    put("text", note.text)
                    put("ts", note.createdAtMs)
                })
            }
            return arr.toString()
        }
    }
}
