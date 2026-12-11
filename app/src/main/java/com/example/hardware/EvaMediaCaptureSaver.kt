package com.example.hardware

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.ai.DetectedObject
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class HudScreenshotMetadata(
    val clockText: String,
    val dateText: String,
    val weatherText: String?,
    val captionText: String,
    val modeText: String,
    val batteryPercent: Int,
    val isOnline: Boolean,
    val detectedObjects: List<DetectedObject>,
    val showBoxes: Boolean
)

/**
 * Saves camera photos ("take photo") and AR HUD screenshots ("take screenshot") into Pictures/Eva
 * via MediaStore (zero legacy storage permissions needed on Android 10+).
 */
object EvaMediaCaptureSaver {

    private const val NEON_GREEN = 0xFF39FF88.toInt()
    private const val NEON_GREEN_SOFT = 0xB839FF88.toInt()

    suspend fun savePhotoOnly(
        context: Context,
        jpegBytes: ByteArray
    ): Result<String> = withContext(Dispatchers.IO) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "EVA_PHOTO_$stamp.jpg"
        writeJpegToMediaStore(context, jpegBytes, fileName)
    }

    suspend fun saveHudScreenshot(
        context: Context,
        frameJpegBytes: ByteArray,
        hud: HudScreenshotMetadata
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val decoded = BitmapFactory.decodeByteArray(frameJpegBytes, 0, frameJpegBytes.size)
                ?: throw IllegalStateException("Could not decode camera frame.")
            val mutable = decoded.copy(Bitmap.Config.ARGB_8888, true)
            decoded.recycle()

            try {
                renderHudOntoBitmap(mutable, hud)
                val out = ByteArrayOutputStream(64 * 1024)
                check(mutable.compress(Bitmap.CompressFormat.JPEG, 92, out)) {
                    "Failed to encode screenshot JPEG."
                }
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "EVA_HUD_$stamp.jpg"
                writeJpegToMediaStore(context, out.toByteArray(), fileName).getOrThrow()
            } finally {
                if (!mutable.isRecycled) mutable.recycle()
            }
        }
    }

    internal fun renderHudOntoBitmap(bitmap: Bitmap, hud: HudScreenshotMetadata) {
        val canvas = Canvas(bitmap)
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        val unit = minOf(w, h) / 360f

        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = NEON_GREEN
            style = Paint.Style.STROKE
            strokeWidth = (1.4f * unit).coerceAtLeast(1.5f)
            setShadowLayer(6f * unit, 0f, 0f, NEON_GREEN)
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = NEON_GREEN
            typeface = Typeface.MONOSPACE
            setShadowLayer(8f * unit, 0f, 0f, NEON_GREEN)
        }
        val dimTextPaint = Paint(textPaint).apply {
            color = NEON_GREEN_SOFT
        }

        // Draw subtle bounding boxes if enabled
        if (hud.showBoxes) {
            textPaint.textSize = (11f * unit).coerceAtLeast(14f)
            for (obj in hud.detectedObjects) {
                val box = obj.box ?: continue
                val rect = RectF(box.xMin * w, box.yMin * h, box.xMax * w, box.yMax * h)
                canvas.drawRoundRect(rect, 6f * unit, 6f * unit, boxPaint)
                val labelY = (rect.top - 6f * unit).coerceAtLeast(24f * unit)
                canvas.drawText(obj.label, rect.left, labelY, textPaint)
            }
        }

        // Top-left clock, date, weather
        val pad = 16f * unit
        textPaint.textSize = (36f * unit).coerceAtLeast(36f)
        canvas.drawText(hud.clockText, pad, pad + textPaint.textSize, textPaint)

        var y = pad + textPaint.textSize + 18f * unit
        dimTextPaint.textSize = (13f * unit).coerceAtLeast(16f)
        canvas.drawText(hud.dateText, pad, y, dimTextPaint)

        if (!hud.weatherText.isNullOrBlank()) {
            y += 18f * unit
            canvas.drawText(hud.weatherText, pad, y, dimTextPaint)
        }

        // Center-bottom caption
        if (hud.captionText.isNotBlank()) {
            textPaint.textSize = (15f * unit).coerceAtLeast(18f)
            textPaint.textAlign = Paint.Align.CENTER
            val clean = hud.captionText.take(72)
            canvas.drawText(clean, w * 0.5f, h - 48f * unit, textPaint)
            textPaint.textAlign = Paint.Align.LEFT
        }

        // Bottom hairline + status bar
        val linePaint = Paint().apply {
            color = Color.argb(90, 57, 255, 136)
            strokeWidth = (1f * unit).coerceAtLeast(1f)
        }
        val bottomY = h - 26f * unit
        canvas.drawLine(pad, bottomY - 14f * unit, w - pad, bottomY - 14f * unit, linePaint)

        dimTextPaint.textSize = (11f * unit).coerceAtLeast(14f)
        val onlineStr = if (hud.isOnline) "Online" else "Offline"
        val bottomLine = "${hud.clockText}  ${hud.batteryPercent}%  $onlineStr  ${hud.modeText}"
        canvas.drawText(bottomLine, pad, bottomY, dimTextPaint)
    }

    private fun writeJpegToMediaStore(
        context: Context,
        jpegBytes: ByteArray,
        fileName: String
    ): Result<String> {
        return runCatching {
            val resolver = context.applicationContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Eva")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert returned null")

            resolver.openOutputStream(uri)?.use { stream ->
                stream.write(jpegBytes)
                stream.flush()
            } ?: throw IllegalStateException("Unable to open MediaStore output stream")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val finalizeValues = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(uri, finalizeValues, null, null)
            }
            EvaLogger.info("MEDIA_SAVE", "saved_to_pictures_eva", "file" to fileName, "bytes" to jpegBytes.size)
            fileName
        }.onFailure { err ->
            EvaLogger.warn("MEDIA_SAVE", "save_failed", throwable = err)
        }
    }
}
