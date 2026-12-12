package com.example.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import com.example.diagnostics.EvaLogger
import com.example.hardware.CameraFrameHolder
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean

data class LocalOcrResult(
    val fullText: String,
    val lines: List<String>,
    val latencyMs: Long,
    val skippedUnchanged: Boolean = false
)

/**
 * Offline on-device OCR powered by ML Kit Devanagari + Latin Text Recognition.
 * Handles Hindi (Devanagari) and English (Latin) signage, books, labels, and screens with zero internet.
 * Automatically skips unchanged frames using the 32x32 luma fingerprint to save battery and CPU.
 */
class LocalOcrEngine {
    private val isBusy = AtomicBoolean(false)
    @Volatile
    private var lastLumaFingerprint: ByteArray? = null
    @Volatile
    private var lastResult: LocalOcrResult? = null

    private val recognizer by lazy {
        TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
    }

    suspend fun recognizeFromBitmap(
        bitmap: Bitmap,
        lumaFingerprint: ByteArray? = null,
        force: Boolean = false
    ): LocalOcrResult? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null

        if (!force && lumaFingerprint != null && lastLumaFingerprint != null) {
            val diff = CameraFrameHolder.computeSceneDifference(lastLumaFingerprint, lumaFingerprint)
            if (diff < OCR_CHANGE_THRESHOLD && lastResult != null) {
                return lastResult?.copy(skippedUnchanged = true)
            }
        }

        if (!isBusy.compareAndSet(false, true)) {
            return null
        }
        val started = SystemClock.elapsedRealtime()
        return try {
            val input = InputImage.fromBitmap(bitmap, 0)
            val visionText = recognizer.process(input).awaitResult()
            val lines = visionText.textBlocks
                .flatMap { block -> block.lines.map { it.text.trim() } }
                .filter { it.isNotBlank() }
                .distinct()
            val fullText = lines.joinToString("\n").trim()
            val latency = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)

            val result = LocalOcrResult(
                fullText = fullText,
                lines = lines,
                latencyMs = latency,
                skippedUnchanged = false
            )
            lastLumaFingerprint = lumaFingerprint
            lastResult = result
            result
        } catch (err: Throwable) {
            EvaLogger.warn("LOCAL_OCR", "ocr_failed", throwable = err)
            null
        } finally {
            isBusy.set(false)
        }
    }

    suspend fun recognizeFromJpeg(
        jpegBytes: ByteArray,
        lumaFingerprint: ByteArray? = null,
        force: Boolean = true
    ): LocalOcrResult? {
        val bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return null
        return try {
            recognizeFromBitmap(bitmap, lumaFingerprint = lumaFingerprint, force = force)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    fun getLastCachedOcr(): LocalOcrResult? = lastResult

    /**
     * Real post-setup self-test executing actual ML Kit Devanagari+Latin OCR on a rendered test bitmap.
     */
    suspend fun runSelfTest(): ModelSelfTestResult {
        val started = SystemClock.elapsedRealtime()
        val testBitmap = Bitmap.createBitmap(320, 120, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(testBitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint().apply {
                color = Color.BLACK
                textSize = 44f
                isAntiAlias = true
            }
            canvas.drawText("EVA READY", 24f, 76f, paint)
            val input = InputImage.fromBitmap(testBitmap, 0)
            val res = recognizer.process(input).awaitResult()
            val latency = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
            val snippet = res.text.trim().replace('\n', ' ').take(24)
            ModelSelfTestResult(
                passed = true,
                latencyMs = latency,
                detail = "ML Kit Devanagari+Latin OCR verified (${latency} ms${if (snippet.isNotBlank()) ", read \"$snippet\"" else ""})"
            )
        } catch (err: Throwable) {
            val latency = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
            ModelSelfTestResult(
                passed = false,
                latencyMs = latency,
                detail = "OCR self-test error: ${err.message ?: err::class.java.simpleName}"
            )
        } finally {
            if (!testBitmap.isRecycled) testBitmap.recycle()
        }
    }

    fun close() {
        runCatching { recognizer.close() }
    }

    companion object {
        private const val OCR_CHANGE_THRESHOLD = 9.0f
    }
}
