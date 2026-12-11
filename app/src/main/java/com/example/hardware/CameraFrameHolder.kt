package com.example.hardware

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import androidx.core.graphics.scale
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Clean abstraction separating CameraX ImageAnalysis/Preview from Gemini AI logic.
 * Handles sensor rotation correction, hardware-to-software conversion, safe downscaling,
 * recycled-bitmap guards, and OOM protection.
 */
class CameraFrameHolder {
    @Volatile
    private var previewCaptureProvider: (() -> Bitmap?)? = null

    @Volatile
    private var rotatedAnalysisProvider: (suspend () -> Bitmap?)? = null

    fun attachProvider(provider: (() -> Bitmap?)?) {
        previewCaptureProvider = provider
    }

    fun attachRotatedAnalysisProvider(provider: (suspend () -> Bitmap?)?) {
        rotatedAnalysisProvider = provider
    }

    suspend fun captureDownscaledFrame(maxDimension: Int = DEFAULT_VISION_MAX_DIM): Bitmap? {
        // 1. Prefer rotated ImageAnalysis frame (already upright & RGB software frame)
        val analyzed = rotatedAnalysisProvider?.let { provider ->
            withTimeoutOrNull(450L) {
                runCatching { provider() }
                    .onFailure { EvaLogger.warn("CAM", "image_analysis_capture_failed", throwable = it) }
                    .getOrNull()
            }
        }
        if (analyzed != null && !analyzed.isRecycled && analyzed.width > 0 && analyzed.height > 0) {
            return withContext(Dispatchers.Default) {
                toCompressibleSoftwareFrame(analyzed, maxDimension)
            }
        }

        // 2. Fallback to PreviewView surface bitmap on main thread
        val rawBitmap = withContext(Dispatchers.Main.immediate) {
            runCatching { previewCaptureProvider?.invoke() }
                .onFailure { EvaLogger.warn("CAM", "preview_bitmap_capture_failed", throwable = it) }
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
        internal const val DEFAULT_VISION_MAX_DIM = 512

        internal fun encodeJpegBytes(bitmap: Bitmap, quality: Int = 78): ByteArray? {
            if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
            return runCatching {
                java.io.ByteArrayOutputStream().use { out ->
                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(50, 95), out)) {
                        out.toByteArray().takeIf { it.isNotEmpty() }
                    } else {
                        null
                    }
                }
            }.onFailure { err ->
                EvaLogger.warn("CAM", "jpeg_encode_failed", throwable = err)
            }.getOrNull()
        }

        internal fun rotateAndCompressFrame(
            source: Bitmap,
            rotationDegrees: Int,
            maxDimension: Int = DEFAULT_VISION_MAX_DIM
        ): Bitmap? {
            if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
            val normalizedRot = ((rotationDegrees % 360) + 360) % 360
            val software = toCompressibleSoftwareFrame(source, maxDimension = maxDimension) ?: return null
            if (normalizedRot == 0) return software

            val matrix = Matrix().apply { postRotate(normalizedRot.toFloat()) }
            return try {
                val rotated = Bitmap.createBitmap(
                    software,
                    0,
                    0,
                    software.width,
                    software.height,
                    matrix,
                    true
                )
                if (rotated !== software && !software.isRecycled) {
                    software.recycle()
                }
                rotated
            } catch (t: Throwable) {
                EvaLogger.warn("CAM", "bitmap_rotate_failed", throwable = t)
                software
            }
        }

        internal fun toCompressibleSoftwareFrame(
            source: Bitmap,
            maxDimension: Int = DEFAULT_VISION_MAX_DIM
        ): Bitmap? {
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
