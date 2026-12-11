package com.example

import android.app.Application
import com.example.diagnostics.EvaLogger

/**
 * Application entry point for Eva Smart Glasses.
 * Uses Gemini Developer API (REST) directly with no Firebase dependencies.
 */
class EvaApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        EvaLogger.info("APP", "created", "engine" to "gemini_developer_rest_api")
    }
}
