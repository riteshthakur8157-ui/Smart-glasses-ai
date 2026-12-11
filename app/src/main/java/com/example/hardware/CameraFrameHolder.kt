package com.example.hardware

import android.graphics.Bitmap
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Clean abstraction separating CameraX Preview/Capture views from Gemini AI logic.
 */
class CameraFrameHolder {
    @Volatile
    private var captureProvider: (() -> Bitmap?)? = null

    fun attachProvider(provider: (() -> Bitmap?)?) {
        captureProvider = provider
    }

    suspend fun captureDownscaledFrame(maxDimension: Int = 960): Bitmap? {
        val rawBitmap = withContext(Dispatchers.Main) {
            runCatching { captureProvider?.invoke() }.getOrNull()
        } ?: return null

        return withContext(Dispatchers.Default) {
            val width = rawBitmap.width
            val height = rawBitmap.height
            if (width <= 0 || height <= 0) return@withContext null

            val longest = maxOf(width, height)
            if (longest <= maxDimension) {
                rawBitmap
            } else {
                val scaleFactor = maxDimension.toFloat() / longest.toFloat()
                val targetW = (width * scaleFactor).toInt().coerceAtLeast(1)
                val targetH = (height * scaleFactor).toInt().coerceAtLeast(1)
                rawBitmap.scale(targetW, targetH, filter = true)
            }
        }
    }
}
