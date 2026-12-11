package com.example.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface EvaDao {
    // Voice Notes
    @Query("SELECT * FROM voice_notes ORDER BY createdAtMs DESC")
    fun observeVoiceNotes(): Flow<List<VoiceNoteEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertVoiceNote(note: VoiceNoteEntity): Long

    @Query("DELETE FROM voice_notes WHERE id = :id")
    suspend fun deleteVoiceNote(id: Long)

    // Tasks
    @Query("SELECT * FROM hud_tasks ORDER BY isDone ASC, createdAtMs DESC")
    fun observeTasks(): Flow<List<HudTaskEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTask(task: HudTaskEntity): Long

    @Query("UPDATE hud_tasks SET isDone = :done WHERE id = :id")
    suspend fun setTaskDone(id: Long, done: Boolean)

    @Query("DELETE FROM hud_tasks WHERE id = :id")
    suspend fun deleteTask(id: Long)

    // Teleprompter Scripts
    @Query("SELECT * FROM teleprompt_scripts ORDER BY updatedAtMs DESC")
    fun observeScripts(): Flow<List<TelepromptScriptEntity>>

    @Query("SELECT COUNT(*) FROM teleprompt_scripts")
    suspend fun scriptCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertScript(script: TelepromptScriptEntity): Long

    @Update
    suspend fun updateScript(script: TelepromptScriptEntity)

    @Query("DELETE FROM teleprompt_scripts WHERE id = :id")
    suspend fun deleteScript(id: Long)

    // Audio Recordings
    @Query("SELECT * FROM audio_recordings ORDER BY createdAtMs DESC")
    fun observeRecordings(): Flow<List<AudioRecordingEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRecording(recording: AudioRecordingEntity): Long

    @Query("DELETE FROM audio_recordings WHERE id = :id")
    suspend fun deleteRecording(id: Long)
}
