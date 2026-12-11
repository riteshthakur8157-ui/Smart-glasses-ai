package com.example.hardware

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

enum class PermissionGrantStatus {
    GRANTED,
    DENIED,
    PERMANENTLY_DENIED
}

data class HudPermissionSnapshot(
    val camera: PermissionGrantStatus = PermissionGrantStatus.DENIED,
    val microphone: PermissionGrantStatus = PermissionGrantStatus.DENIED,
    val location: PermissionGrantStatus = PermissionGrantStatus.DENIED
) {
    val hasCamera: Boolean get() = camera == PermissionGrantStatus.GRANTED
    val hasMicrophone: Boolean get() = microphone == PermissionGrantStatus.GRANTED
    val hasLocation: Boolean get() = location == PermissionGrantStatus.GRANTED
}

object PermissionHelper {

    fun checkSnapshot(
        context: Context,
        activity: Activity?,
        askedPermissions: Set<String>
    ): HudPermissionSnapshot {
        return HudPermissionSnapshot(
            camera = checkSingle(context, activity, Manifest.permission.CAMERA, askedPermissions),
            microphone = checkSingle(context, activity, Manifest.permission.RECORD_AUDIO, askedPermissions),
            location = checkSingle(context, activity, Manifest.permission.ACCESS_COARSE_LOCATION, askedPermissions)
        )
    }

    fun checkSingle(
        context: Context,
        activity: Activity?,
        permission: String,
        askedPermissions: Set<String>
    ): PermissionGrantStatus {
        val granted = ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) return PermissionGrantStatus.GRANTED

        if (permission !in askedPermissions) {
            return PermissionGrantStatus.DENIED
        }

        val showRationale = activity != null &&
            ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
        return if (showRationale) {
            PermissionGrantStatus.DENIED
        } else {
            PermissionGrantStatus.PERMANENTLY_DENIED
        }
    }

    fun openAppSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null)
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}
