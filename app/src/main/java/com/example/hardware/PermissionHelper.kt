package com.example.hardware

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.ContextCompat

data class EvaPermissionSnapshot(
    val cameraGranted: Boolean = false,
    val audioGranted: Boolean = false,
    val locationGranted: Boolean = false,
    val notificationAccessGranted: Boolean = false
) {
    val allGranted: Boolean get() = cameraGranted && audioGranted
    val requiredGranted: Boolean get() = cameraGranted && audioGranted
}

object PermissionHelper {

    val REQUIRED_PERMISSIONS: Array<String> = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    )

    val INITIAL_REQUEST_PERMISSIONS: Array<String> = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )

    fun snapshot(context: Context): EvaPermissionSnapshot = EvaPermissionSnapshot(
        cameraGranted = isGranted(context, Manifest.permission.CAMERA),
        audioGranted = isGranted(context, Manifest.permission.RECORD_AUDIO),
        locationGranted = isGranted(context, Manifest.permission.ACCESS_FINE_LOCATION) ||
            isGranted(context, Manifest.permission.ACCESS_COARSE_LOCATION),
        notificationAccessGranted = isNotificationListenerEnabled(context)
    )

    fun isGranted(context: Context, permission: String): Boolean =
        runCatching {
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    fun isNotificationListenerEnabled(context: Context): Boolean {
        return runCatching {
            val enabledListeners = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
            val expected = ComponentName(context, EvaMediaNotificationListener::class.java).flattenToString()
            enabledListeners.split(':').any { entry ->
                entry.equals(expected, ignoreCase = true) ||
                    entry.contains(context.packageName, ignoreCase = true)
            }
        }.getOrDefault(false)
    }

    fun openAppSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun openNotificationListenerSettings(context: Context) {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}
