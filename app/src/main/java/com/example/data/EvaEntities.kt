package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "voice_notes")
data class VoiceNoteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    val content: String,
    val sourceMode: String = "conversate",
    val createdAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "hud_tasks")
data class HudTaskEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    val isDone: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "teleprompt_scripts")
data class TelepromptScriptEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    val body: String,
    val updatedAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "audio_recordings")
data class AudioRecordingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val label: String,
    val filePath: String,
    val durationSec: Int,
    val createdAtMs: Long = System.currentTimeMillis()
)
