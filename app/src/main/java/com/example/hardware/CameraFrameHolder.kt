package com.example.hardware

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import com.example.ai.NormalizedBoundingBox
import com.example.diagnostics.EvaLogger
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Immutable compressed camera frame ready for Gemini Vision and scene-change detection.
 * Never retains a live Bitmap reference, preventing memory leaks and recycled-bitmap crashes.
 */
data class CapturedCameraFrame(
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
    val lumaFingerprint: ByteArray,
    val timestampMs: Long = SystemClock.elapsedRealtime()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CapturedCameraFrame) return false
        return width == other.width &&
            height == other.height &&
            timestampMs == other.timestampMs &&
            jpegBytes.contentEquals(other.jpegBytes) &&
            lumaFingerprint.contentEquals(other.lumaFingerprint)
    }

    override fun hashCode(): Int {
        var result = jpegBytes.contentHashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + lumaFingerprint.contentHashCode()
        result = 31 * result + timestampMs.hashCode()
        return result
    }
}

/**
 * Screen-space pixel rectangle after exact CameraX PreviewView FILL_CENTER crop + aspect mapping.
 */
data class MappedBoxRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
}

/**
 * Thread-safe camera frame processor that:
 * 1. Rotates CameraX frames upright to match display orientation
 * 2. Downscales to max 768px on the long edge and compresses to JPEG (~70 quality)
 * 3. Builds a tiny 32x32 grayscale fingerprint for cheap scene-change diffing
 * 4. Immediately recycles every intermediate Bitmap
 */
class CameraFrameHolder(
    private val minCaptureIntervalMs: Long = 350L
) {
    private val lock = Any()
    private var latestFrame: CapturedCameraFrame? = null
    private var lastEncodedAtMs: Long = 0L

    fun updateFromImageProxy(imageProxy: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (latestFrame != null && (now - lastEncodedAtMs) < minCaptureIntervalMs) {
                return
            }
        }

        val rawBitmap = runCatching { imageProxy.toBitmap() }.getOrNull() ?: return
        val rotationDegrees = imageProxy.imageInfo.rotationDegrees
        try {
            val captured = encodeBitmapToFrame(
                source = rawBitmap,
                rotationDegrees = rotationDegrees,
                maxDimension = MAX_FRAME_EDGE_PX,
                jpegQuality = JPEG_QUALITY,
                timestampMs = now
            ) ?: return
            synchronized(lock) {
                latestFrame = captured
                lastEncodedAtMs = now
            }
        } catch (err: Throwable) {
            EvaLogger.warn("CAMERA", "frame_encode_failed", throwable = err)
        } finally {
            if (!rawBitmap.isRecycled) {
                rawBitmap.recycle()
            }
        }
    }

    fun updateFromBitmap(bitmap: Bitmap, rotationDegrees: Int = 0) {
        if (bitmap.isRecycled) return
        val captured = encodeBitmapToFrame(
            source = bitmap,
            rotationDegrees = rotationDegrees,
            maxDimension = MAX_FRAME_EDGE_PX,
            jpegQuality = JPEG_QUALITY,
            timestampMs = SystemClock.elapsedRealtime()
        ) ?: return
        synchronized(lock) {
            latestFrame = captured
            lastEncodedAtMs = captured.timestampMs
        }
    }

    fun snapshotLatestFrame(): CapturedCameraFrame? = synchronized(lock) { latestFrame }

    /**
     * Ensures user questions and manual scans evaluate the latest valid camera frame
     * rather than an old or stale frame.
     */
    suspend fun awaitFreshFrame(maxAgeMs: Long = 500L, timeoutMs: Long = 400L): CapturedCameraFrame? {
        val current = snapshotLatestFrame()
        val now = SystemClock.elapsedRealtime()
        if (current != null && (now - current.timestampMs) <= maxAgeMs) {
            return current
        }
        val startTime = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - startTime < timeoutMs) {
            kotlinx.coroutines.delay(40L)
            val candidate = snapshotLatestFrame()
            if (candidate != null && (SystemClock.elapsedRealtime() - candidate.timestampMs) <= maxAgeMs) {
                return candidate
            }
        }
        return snapshotLatestFrame()
    }

    fun clear() {
        synchronized(lock) {
            latestFrame = null
            lastEncodedAtMs = 0L
        }
    }

    companion object {
        const val MAX_FRAME_EDGE_PX = 1024
        const val OCR_FRAME_EDGE_PX = 1280
        const val JPEG_QUALITY = 82
        const val OCR_JPEG_QUALITY = 88
        const val LUMA_GRID_SIZE = 32
        const val SCENE_CHANGE_MAD_THRESHOLD = 11.5f

        /**
         * Encodes an arbitrary Bitmap into an upright, high-clarity JPEG ByteArray + 32x32 luma grid.
         * Never recycles [source]; recycles every intermediate Bitmap it creates.
         */
        fun encodeBitmapToFrame(
            source: Bitmap,
            rotationDegrees: Int = 0,
            maxDimension: Int = MAX_FRAME_EDGE_PX,
            jpegQuality: Int = JPEG_QUALITY,
            timestampMs: Long = SystemClock.elapsedRealtime()
        ): CapturedCameraFrame? {
            if (source.isRecycled || source.width <= 0 || source.height <= 0) return null

            val normalizedRotation = ((rotationDegrees % 360) + 360) % 360
            val srcW = source.width
            val srcH = source.height
            val longest = max(srcW, srcH)
            val scale = if (longest > maxDimension) maxDimension.toFloat() / longest.toFloat() else 1f

            var scaled: Bitmap? = null
            var upright: Bitmap? = null
            try {
                val targetW = (srcW * scale).roundToInt().coerceAtLeast(1)
                val targetH = (srcH * scale).roundToInt().coerceAtLeast(1)

                val baseForRotate = if (scale < 1f) {
                    Bitmap.createScaledBitmap(source, targetW, targetH, true).also { scaled = it }
                } else {
                    source
                }

                upright = if (normalizedRotation != 0) {
                    val matrix = Matrix().apply { postRotate(normalizedRotation.toFloat()) }
                    Bitmap.createBitmap(
                        baseForRotate,
                        0,
                        0,
                        baseForRotate.width,
                        baseForRotate.height,
                        matrix,
                        true
                    )
                } else if (baseForRotate.config != Bitmap.Config.ARGB_8888 || baseForRotate === source) {
                    baseForRotate.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    baseForRotate
                }

                if (upright == null || upright.isRecycled) return null
                if (upright.config != Bitmap.Config.ARGB_8888) {
                    val converted = upright.copy(Bitmap.Config.ARGB_8888, false)
                    if (upright !== source && upright !== scaled && !upright.isRecycled) {
                        upright.recycle()
                    }
                    upright = converted
                }

                val width = upright.width
                val height = upright.height

                // Compress to JPEG
                val out = ByteArrayOutputStream(32 * 1024)
                val compressed = upright.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                if (!compressed) return null
                val jpegBytes = out.toByteArray()

                // Compute tiny 32x32 upright luma fingerprint directly from source pixels
                val luma = extractLumaGrid(source, normalizedRotation)

                return CapturedCameraFrame(
                    jpegBytes = jpegBytes,
                    width = width,
                    height = height,
                    lumaFingerprint = luma,
                    timestampMs = timestampMs
                )
            } finally {
                if (upright != null && upright !== source && upright !== scaled && !upright.isRecycled) {
                    upright.recycle()
                }
                if (scaled != null && scaled !== source && !scaled.isRecycled) {
                    scaled.recycle()
                }
            }
        }

        private fun extractLumaGrid(bitmap: Bitmap, rotationDegrees: Int): ByteArray {
            val w = bitmap.width
            val h = bitmap.height
            val luma = ByteArray(LUMA_GRID_SIZE * LUMA_GRID_SIZE)
            var idx = 0
            for (gy in 0 until LUMA_GRID_SIZE) {
                val ny = (gy + 0.5f) / LUMA_GRID_SIZE
                for (gx in 0 until LUMA_GRID_SIZE) {
                    val nx = (gx + 0.5f) / LUMA_GRID_SIZE
                    val (sx, sy) = when (rotationDegrees) {
                        90 -> ny to (1f - nx)
                        180 -> (1f - nx) to (1f - ny)
                        270 -> (1f - ny) to nx
                        else -> nx to ny
                    }
                    val px = (sx * w).toInt().coerceIn(0, w - 1)
                    val py = (sy * h).toInt().coerceIn(0, h - 1)
                    val argb = bitmap.getPixel(px, py)
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    // Standard Rec. 601 luma approximation
                    val y = ((77 * r + 150 * g + 29 * b) ushr 8).coerceIn(0, 255)
                    luma[idx++] = y.toByte()
                }
            }
            return luma
        }

        /**
         * Returns Mean Absolute Difference (0..255) between two 32x32 grayscale fingerprints.
         * Returns 255f if either is null or sizes differ (forces initial scan).
         */
        fun computeSceneDifference(previous: ByteArray?, current: ByteArray?): Float {
            if (previous == null || current == null || previous.size != current.size || previous.isEmpty()) {
                return 255f
            }
            var sum = 0L
            for (i in previous.indices) {
                val a = previous[i].toInt() and 0xFF
                val b = current[i].toInt() and 0xFF
                sum += abs(a - b)
            }
            return sum.toFloat() / previous.size.toFloat()
        }

        /**
         * Exact mapping from Gemini normalized bounding box (0..1 relative to upright camera frame)
         * to CameraX PreviewView screen coordinates using ScaleType.FILL_CENTER.
         */
        fun mapBoxToFillCenterPreview(
            box: NormalizedBoundingBox,
            frameWidth: Int,
            frameHeight: Int,
            viewWidth: Float,
            viewHeight: Float
        ): MappedBoxRect {
            if (frameWidth <= 0 || frameHeight <= 0 || viewWidth <= 0f || viewHeight <= 0f) {
                return MappedBoxRect(
                    left = box.xMin * viewWidth,
                    top = box.yMin * viewHeight,
                    right = box.xMax * viewWidth,
                    bottom = box.yMax * viewHeight
                )
            }
            val scale = max(viewWidth / frameWidth.toFloat(), viewHeight / frameHeight.toFloat())
            val scaledW = frameWidth.toFloat() * scale
            val scaledH = frameHeight.toFloat() * scale
            val offsetX = (viewWidth - scaledW) * 0.5f
            val offsetY = (viewHeight - scaledH) * 0.5f

            val left = (offsetX + box.xMin * scaledW).coerceIn(0f, viewWidth)
            val top = (offsetY + box.yMin * scaledH).coerceIn(0f, viewHeight)
            val right = (offsetX + box.xMax * scaledW).coerceIn(0f, viewWidth)
            val bottom = (offsetY + box.yMax * scaledH).coerceIn(0f, viewHeight)
            return MappedBoxRect(
                left = minOf(left, right),
                top = minOf(top, bottom),
                right = maxOf(left, right),
                bottom = maxOf(top, bottom)
            )
        }
    }
}
