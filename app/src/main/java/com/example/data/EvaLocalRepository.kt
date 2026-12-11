package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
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
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.evaPrefsDataStore: DataStore<Preferences> by preferencesDataStore(name = "eva_glasses_prefs")

/**
 * Lightweight DataStore-backed preferences repository for Eva Smart Glasses.
 * Stores language, auto-scan speed, voice toggle, and optional wake-word toggle.
 */
class EvaLocalRepository(context: Context) {

    private val dataStore = context.applicationContext.evaPrefsDataStore

    private object Keys {
        val LANGUAGE = stringPreferencesKey("eva_language")
        val SCAN_SPEED = stringPreferencesKey("eva_scan_speed")
        val VOICE_ENABLED = booleanPreferencesKey("eva_voice_enabled")
        val WAKE_WORD_ENABLED = booleanPreferencesKey("eva_wake_word_enabled")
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
                wakeWordEnabled = prefs[Keys.WAKE_WORD_ENABLED] ?: false
            )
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

    private suspend fun updatePrefs(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        runCatching {
            dataStore.edit(block)
        }.onFailure { err ->
            EvaLogger.warn("DATA", "prefs_write_error", throwable = err)
        }
    }
}
