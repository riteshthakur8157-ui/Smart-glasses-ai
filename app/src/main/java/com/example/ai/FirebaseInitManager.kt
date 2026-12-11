package com.example.ai

import android.content.Context
import com.example.BuildConfig
import com.example.diagnostics.EvaLogger
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class FirebaseStatusSnapshot(
    val isInitialized: Boolean = false,
    val appName: String? = null,
    val projectId: String? = null,
    val applicationId: String? = null,
    val appCheckConfigured: Boolean = false,
    val appCheckProviderLabel: String = "Pending",
    val lastError: String? = null,
    val firebaseAiSdkVersion: String = resolveFirebaseAiSdkVersion(),
    val firebaseBomVersion: String = BuildConfig.FIREBASE_BOM_VERSION
)

class EvaFirebaseNotInitializedException(
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

private fun resolveFirebaseAiSdkVersion(): String =
    runCatching { com.google.firebase.ai.BuildConfig.VERSION_NAME }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: "unavailable"

/**
 * Single guarded initializer and diagnostic status source for FirebaseApp.
 * Prevents duplicate FirebaseApp.initializeApp() calls and surfaces real init failures.
 */
object FirebaseInitManager {

    private val _status = MutableStateFlow(FirebaseStatusSnapshot())
    val status: StateFlow<FirebaseStatusSnapshot> = _status.asStateFlow()

    @Synchronized
    fun initializeIfNeeded(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        val existingApps = runCatching { FirebaseApp.getApps(appContext) }.getOrNull().orEmpty()
        if (existingApps.isNotEmpty()) {
            val app = runCatching { FirebaseApp.getInstance() }.getOrNull() ?: existingApps.first()
            val opts = app.options
            _status.update {
                it.copy(
                    isInitialized = true,
                    appName = app.name,
                    projectId = opts.projectId,
                    applicationId = opts.applicationId,
                    lastError = null
                )
            }
            return true
        }

        val resourceOptions = runCatching { FirebaseOptions.fromResource(appContext) }.getOrNull()
        if (resourceOptions == null) {
            val errMsg = "Firebase options missing. Verify google-services.json matches ${appContext.packageName}."
            EvaLogger.error("FIREBASE", "init_failed_missing_options", "pkg" to appContext.packageName)
            _status.update {
                it.copy(
                    isInitialized = false,
                    appName = null,
                    projectId = null,
                    applicationId = null,
                    lastError = errMsg
                )
            }
            return false
        }

        return try {
            val initializedApp = FirebaseApp.initializeApp(appContext)
            if (initializedApp == null) {
                val errMsg = "FirebaseApp.initializeApp(Context) returned null."
                EvaLogger.error("FIREBASE", "init_returned_null")
                _status.update {
                    it.copy(isInitialized = false, lastError = errMsg)
                }
                false
            } else {
                val opts = initializedApp.options
                EvaLogger.info(
                    "FIREBASE",
                    "initialized",
                    "appName" to initializedApp.name,
                    "projectId" to opts.projectId
                )
                _status.update {
                    it.copy(
                        isInitialized = true,
                        appName = initializedApp.name,
                        projectId = opts.projectId,
                        applicationId = opts.applicationId,
                        lastError = null
                    )
                }
                true
            }
        } catch (t: Throwable) {
            val errMsg = t.message?.let(EvaLogger::redact)?.takeIf { it.isNotBlank() }
                ?: "Firebase initialization failed (${t::class.java.simpleName})."
            EvaLogger.error("FIREBASE", "init_exception", throwable = t)
            _status.update {
                it.copy(isInitialized = false, lastError = errMsg)
            }
            false
        }
    }

    fun requireInitialized(context: Context): FirebaseApp {
        val ok = initializeIfNeeded(context)
        if (!ok) {
            val reason = _status.value.lastError
                ?: "Default FirebaseApp is not initialized in this process."
            throw EvaFirebaseNotInitializedException(reason)
        }
        return runCatching { FirebaseApp.getInstance() }
            .getOrElse { err ->
                val reason = "Default FirebaseApp unavailable: ${err.message.orEmpty()}"
                _status.update { it.copy(isInitialized = false, lastError = reason) }
                throw EvaFirebaseNotInitializedException(reason, err)
            }
    }

    fun recordAppCheckStatus(
        configured: Boolean,
        providerLabel: String,
        error: String? = null
    ) {
        _status.update {
            it.copy(
                appCheckConfigured = configured,
                appCheckProviderLabel = providerLabel,
                lastError = error ?: it.lastError
            )
        }
    }
}
