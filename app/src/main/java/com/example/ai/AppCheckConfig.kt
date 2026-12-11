package com.example.ai

import android.content.Context
import android.content.Intent
import com.example.BuildConfig
import com.example.diagnostics.EvaLogger
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.recaptcha.RecaptchaAppCheckProviderFactory

private const val DEBUG_TOKEN_EXTRA = "FIREBASE_APPCHECK_DEBUG_TOKEN"
private const val DEBUG_STORE_PREFIX = "com.google.firebase.appcheck.debug.store."
private const val DEBUG_SECRET_KEY = "com.google.firebase.appcheck.debug.DEBUG_SECRET"
private const val RECAPTCHA_SITE_KEY_RES = "recaptcha_site_key"

fun configureAppCheck(context: Context, intent: Intent?) {
    try {
        if (!FirebaseInitManager.initializeIfNeeded(context)) {
            FirebaseInitManager.recordAppCheckStatus(
                configured = false,
                providerLabel = "Unavailable (Firebase uninitialized)"
            )
            return
        }

        val app = FirebaseApp.getInstance()

        if (BuildConfig.DEBUG) {
            val debugToken = intent?.getStringExtra(DEBUG_TOKEN_EXTRA)

            if (!debugToken.isNullOrEmpty()) {
                val persistenceKey = app.persistenceKey
                val prefs = context.getSharedPreferences(
                    "$DEBUG_STORE_PREFIX$persistenceKey",
                    Context.MODE_PRIVATE
                )
                // Synchronous commit() is required before DebugAppCheckProviderFactory reads it.
                prefs.edit()
                    .putString(DEBUG_SECRET_KEY, debugToken)
                    .commit()
                EvaLogger.info("APPCHECK", "debug_secret_persisted")
            } else {
                EvaLogger.warn("APPCHECK", "debug_token_missing_in_intent")
            }

            FirebaseAppCheck.getInstance(app).installAppCheckProviderFactory(
                DebugAppCheckProviderFactory.getInstance()
            )
            FirebaseInitManager.recordAppCheckStatus(
                configured = true,
                providerLabel = "DebugAppCheckProvider"
            )
            EvaLogger.info("APPCHECK", "debug_provider_installed")
        } else {
            val resId = context.resources.getIdentifier(
                RECAPTCHA_SITE_KEY_RES,
                "string",
                context.packageName
            )
            if (resId != 0) {
                val siteKey = context.getString(resId)
                if (siteKey.isNotBlank()) {
                    FirebaseAppCheck.getInstance(app).installAppCheckProviderFactory(
                        RecaptchaAppCheckProviderFactory.getInstance(siteKey)
                    )
                    FirebaseInitManager.recordAppCheckStatus(
                        configured = true,
                        providerLabel = "RecaptchaAppCheckProvider"
                    )
                    EvaLogger.info("APPCHECK", "recaptcha_provider_installed")
                } else {
                    EvaLogger.error("APPCHECK", "recaptcha_site_key_blank")
                    FirebaseInitManager.recordAppCheckStatus(
                        configured = false,
                        providerLabel = "Recaptcha key blank",
                        error = "recaptcha_site_key string is blank."
                    )
                }
            } else {
                EvaLogger.error("APPCHECK", "recaptcha_site_key_missing")
                FirebaseInitManager.recordAppCheckStatus(
                    configured = false,
                    providerLabel = "Recaptcha key missing",
                    error = "recaptcha_site_key resource missing."
                )
            }
        }
    } catch (e: Exception) {
        EvaLogger.error("APPCHECK", "install_failed", throwable = e)
        FirebaseInitManager.recordAppCheckStatus(
            configured = false,
            providerLabel = "Init failed (${e::class.java.simpleName})",
            error = e.message?.let(EvaLogger::redact) ?: "Failed to initialize Firebase App Check."
        )
    }
}
