package com.example

import android.app.Application
import com.example.ai.FirebaseInitManager
import com.example.diagnostics.EvaLogger

class EvaApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        val initialized = FirebaseInitManager.initializeIfNeeded(applicationContext)
        EvaLogger.info(
            "APP",
            "application_on_create",
            "firebaseInitialized" to initialized,
            "pkg" to packageName
        )
        // NOTE: Firebase App Check must remain in MainActivity.onCreate() so it can read
        // the launch Intent extra (FIREBASE_APPCHECK_DEBUG_TOKEN) synchronously before install.
    }
}
