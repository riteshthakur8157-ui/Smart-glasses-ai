package com.example.hardware

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.ContextCompat

data class EvaPermissionSnapshot(
    val cameraGranted: Boolean = false,
    val audioGranted: Boolean = false
) {
    val allGranted: Boolean get() = cameraGranted && audioGranted
}

object PermissionHelper {

    val REQUIRED_PERMISSIONS: Array<String> = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    )

    fun snapshot(context: Context): EvaPermissionSnapshot = EvaPermissionSnapshot(
        cameraGranted = isGranted(context, Manifest.permission.CAMERA),
        audioGranted = isGranted(context, Manifest.permission.RECORD_AUDIO)
    )

    fun isGranted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    fun openAppSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}
