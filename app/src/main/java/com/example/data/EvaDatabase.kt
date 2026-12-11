package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        VoiceNoteEntity::class,
        HudTaskEntity::class,
        TelepromptScriptEntity::class,
        AudioRecordingEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class EvaDatabase : RoomDatabase() {
    abstract fun evaDao(): EvaDao

    companion object {
        @Volatile
        private var INSTANCE: EvaDatabase? = null

        fun getInstance(context: Context): EvaDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    EvaDatabase::class.java,
                    "eva_hud_local.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}
