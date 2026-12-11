package com.example.hardware

import android.graphics.Bitmap
import android.os.Build
import androidx.core.graphics.scale
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Clean abstraction separating CameraX Preview/Capture views from Gemini AI logic.
 * Guards against recycled bitmaps, hardware bitmaps, invalid dimensions, and OOM errors.
 */
class CameraFrameHolder {
    @Volatile
    private var captureProvider: (() -> Bitmap?)? = null

    fun attachProvider(provider: (() -> Bitmap?)?) {
        captureProvider = provider
    }

    suspend fun captureDownscaledFrame(maxDimension: Int = 768): Bitmap? {
        val rawBitmap = withContext(Dispatchers.Main) {
            runCatching { captureProvider?.invoke() }
                .onFailure { EvaLogger.warn("CAM", "bitmap_capture_failed", throwable = it) }
                .getOrNull()
        } ?: return null

        if (rawBitmap.isRecycled || rawBitmap.width <= 0 || rawBitmap.height <= 0) {
            return null
        }

        return withContext(Dispatchers.Default) {
            runCatching {
                toCompressibleSoftwareFrame(rawBitmap, maxDimension)
            }.onFailure { err ->
                EvaLogger.error("CAM", "bitmap_scale_failed", throwable = err)
            }.getOrNull()
        }
    }

    companion object {
        internal fun toCompressibleSoftwareFrame(source: Bitmap, maxDimension: Int = 768): Bitmap? {
            if (source.isRecycled || source.width <= 0 || source.height <= 0) return null

            val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                source.config == Bitmap.Config.HARDWARE
            val softwareSource = if (isHardware || source.config == null || source.config != Bitmap.Config.ARGB_8888) {
                source.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                source
            } ?: return null

            return try {
                val width = softwareSource.width
                val height = softwareSource.height
                val longest = maxOf(width, height)
                if (longest <= maxDimension) {
                    if (softwareSource === source) {
                        softwareSource.copy(Bitmap.Config.ARGB_8888, false)
                    } else {
                        softwareSource
                    }
                } else {
                    val scaleFactor = maxDimension.toFloat() / longest.toFloat()
                    val targetW = (width * scaleFactor).toInt().coerceAtLeast(1)
                    val targetH = (height * scaleFactor).toInt().coerceAtLeast(1)
                    softwareSource.scale(targetW, targetH, filter = true)
                }
            } finally {
                if (softwareSource !== source && !softwareSource.isRecycled) {
                    val longest = maxOf(source.width, source.height)
                    if (longest > maxDimension) {
                        softwareSource.recycle()
                    }
                }
            }
        }
    }
}

