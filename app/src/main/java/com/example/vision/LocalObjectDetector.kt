package com.example.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import com.example.ai.DetectedObject
import com.example.ai.InferenceSource
import com.example.ai.NormalizedBoundingBox
import com.example.diagnostics.EvaLogger
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

data class RawLocalDetection(
    val trackingId: Int?,
    val label: String,
    val confidence: Float,
    val box: NormalizedBoundingBox
)

data class LocalDetectionResult(
    val objects: List<DetectedObject>,
    val sceneLabels: List<Pair<String, Float>>,
    val latencyMs: Long,
    val frameWidth: Int,
    val frameHeight: Int
)

data class ModelSelfTestResult(
    val passed: Boolean,
    val latencyMs: Long,
    val detail: String
)

/**
 * Pure Kotlin track stabilizer and per-object description cache.
 * - Uses trackingId (with spatial IoU fallback) to maintain identity across frames.
 * - Applies Exponential Moving Average (EMA) smoothing to bounding boxes so HUD overlays stay steady.
 * - Holds short persistence window (450 ms) to suppress single-frame flicker.
 * - Caches enriched object descriptions per tracking ID and label so stationary objects are not re-queried.
 */
class ObjectTrackStabilizer(
    private val smoothingAlpha: Float = 0.45f,
    private val holdDurationMs: Long = 450L,
    private val maxTracks: Int = 5
) {
    private data class TrackState(
        val key: String,
        val trackingId: Int?,
        val label: String,
        val confidence: Float,
        val box: NormalizedBoundingBox,
        val lastSeenMs: Long
    )

    private val activeTracks = LinkedHashMap<String, TrackState>()
    private val descriptionCacheByTrack = ConcurrentHashMap<Int, String>()
    private val descriptionCacheByLabel = ConcurrentHashMap<String, String>()
    private var syntheticIdCounter = 1000

    @Synchronized
    fun update(
        detections: List<RawLocalDetection>,
        nowMs: Long = SystemClock.elapsedRealtime()
    ): List<DetectedObject> {
        val matchedKeys = HashSet<String>()

        for (det in detections) {
            val existingKey = findMatchingTrackKey(det, matchedKeys)
            val key = existingKey ?: det.trackingId?.let { "trk_$it" } ?: "syn_${syntheticIdCounter++}"
            matchedKeys.add(key)

            val prev = activeTracks[key]
            val smoothedBox = if (prev != null) {
                NormalizedBoundingBox(
                    yMin = lerp(prev.box.yMin, det.box.yMin, smoothingAlpha),
                    xMin = lerp(prev.box.xMin, det.box.xMin, smoothingAlpha),
                    yMax = lerp(prev.box.yMax, det.box.yMax, smoothingAlpha),
                    xMax = lerp(prev.box.xMax, det.box.xMax, smoothingAlpha)
                )
            } else {
                det.box
            }

            // Keep a more specific label if the new frame only returned a generic "Object"
            val chosenLabel = if (prev != null && isGenericLabel(det.label) && !isGenericLabel(prev.label)) {
                prev.label
            } else {
                det.label
            }

            activeTracks[key] = TrackState(
                key = key,
                trackingId = det.trackingId ?: prev?.trackingId,
                label = chosenLabel,
                confidence = det.confidence,
                box = smoothedBox,
                lastSeenMs = nowMs
            )
        }

        // Expire stale tracks past the hold window
        val iterator = activeTracks.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if ((nowMs - entry.value.lastSeenMs) > holdDurationMs) {
                entry.value.trackingId?.let { descriptionCacheByTrack.remove(it) }
                iterator.remove()
            }
        }

        return activeTracks.values
            .sortedByDescending { it.box.width * it.box.height }
            .take(maxTracks)
            .map { track ->
                val cachedDesc = track.trackingId?.let { descriptionCacheByTrack[it] }
                    ?: descriptionCacheByLabel[track.label.lowercase()]
                DetectedObject(
                    id = track.key,
                    label = track.label,
                    box = track.box,
                    description = cachedDesc,
                    trackingId = track.trackingId,
                    confidence = track.confidence,
                    source = InferenceSource.LOCAL_MLKIT
                )
            }
    }

    fun cacheDescription(trackingId: Int?, label: String, description: String) {
        val clean = description.trim()
        if (clean.isEmpty()) return
        if (trackingId != null) {
            descriptionCacheByTrack[trackingId] = clean
        }
        val key = label.trim().lowercase()
        if (key.isNotEmpty() && !isGenericLabel(key)) {
            descriptionCacheByLabel[key] = clean
        }
    }

    fun getCachedDescription(trackingId: Int?, label: String): String? {
        if (trackingId != null) {
            descriptionCacheByTrack[trackingId]?.let { return it }
        }
        return descriptionCacheByLabel[label.trim().lowercase()]
    }

    @Synchronized
    fun clear() {
        activeTracks.clear()
        descriptionCacheByTrack.clear()
    }

    private fun findMatchingTrackKey(det: RawLocalDetection, alreadyMatched: Set<String>): String? {
        if (det.trackingId != null) {
            val byId = "trk_${det.trackingId}"
            if (activeTracks.containsKey(byId) && byId !in alreadyMatched) {
                return byId
            }
        }
        var bestKey: String? = null
        var bestIou = 0.35f
        for ((key, state) in activeTracks) {
            if (key in alreadyMatched) continue
            val iou = computeIou(state.box, det.box)
            if (iou > bestIou) {
                bestIou = iou
                bestKey = key
            }
        }
        return bestKey
    }

    companion object {
        fun computeIou(a: NormalizedBoundingBox, b: NormalizedBoundingBox): Float {
            val interLeft = max(a.xMin, b.xMin)
            val interTop = max(a.yMin, b.yMin)
            val interRight = min(a.xMax, b.xMax)
            val interBottom = min(a.yMax, b.yMax)
            val interArea = max(0f, interRight - interLeft) * max(0f, interBottom - interTop)
            if (interArea <= 0f) return 0f
            val areaA = a.width * a.height
            val areaB = b.width * b.height
            val union = areaA + areaB - interArea
            return if (union <= 0f) 0f else interArea / union
        }

        private fun lerp(from: Float, to: Float, alpha: Float): Float =
            from + (to - from) * alpha.coerceIn(0.05f, 1f)

        private fun isGenericLabel(label: String): Boolean {
            val lower = label.trim().lowercase()
            return lower.isEmpty() || lower == "object" || lower == "item" ||
                lower == "home good" || lower == "fashion good" || lower == "unknown"
        }
    }
}

/**
 * Real-time on-device ML Kit Object Detector (STREAM_MODE) + ML Kit Image Labeler (400+ categories).
 * Runs 100% offline with zero Gemini API calls.
 */
class LocalObjectDetector(
    val stabilizer: ObjectTrackStabilizer = ObjectTrackStabilizer()
) {
    private val isBusy = AtomicBoolean(false)
    @Volatile
    private var lastSceneLabels: List<Pair<String, Float>> = emptyList()
    @Volatile
    private var lastLabelRunAtMs: Long = 0L

    private val objectDetector by lazy {
        val options = ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
            .enableMultipleObjects()
            .enableClassification()
            .build()
        ObjectDetection.getClient(options)
    }

    private val imageLabeler by lazy {
        val options = ImageLabelerOptions.Builder()
            .setConfidenceThreshold(0.60f)
            .build()
        ImageLabeling.getClient(options)
    }

    fun isProcessing(): Boolean = isBusy.get()

    /**
     * Runs real-time ML Kit object detection + throttled 400-class image labeling on an upright Bitmap.
     * Drops the call immediately if a previous frame is still being processed.
     */
    suspend fun detectFrame(
        uprightBitmap: Bitmap,
        runDetailedLabeling: Boolean = false
    ): LocalDetectionResult? {
        if (uprightBitmap.isRecycled || uprightBitmap.width <= 0 || uprightBitmap.height <= 0) {
            return null
        }
        if (!isBusy.compareAndSet(false, true)) {
            return null
        }
        val startedAt = SystemClock.elapsedRealtime()
        return try {
            val inputImage = InputImage.fromBitmap(uprightBitmap, 0)
            val width = uprightBitmap.width.toFloat()
            val height = uprightBitmap.height.toFloat()

            val mlObjects = objectDetector.process(inputImage).awaitResult()

            val now = SystemClock.elapsedRealtime()
            val shouldRunLabeler = runDetailedLabeling || (now - lastLabelRunAtMs) >= LABELER_THROTTLE_MS
            val sceneLabels = if (shouldRunLabeler) {
                runCatching {
                    imageLabeler.process(inputImage).awaitResult()
                        .sortedByDescending { it.confidence }
                        .take(5)
                        .map { it.text to it.confidence }
                }.getOrDefault(lastSceneLabels).also {
                    lastSceneLabels = it
                    lastLabelRunAtMs = now
                }
            } else {
                lastSceneLabels
            }

            val topSpecificSceneLabel = sceneLabels.firstOrNull()?.first

            val rawDetections = mlObjects.mapNotNull { obj ->
                val rect = obj.boundingBox
                val xMin = (rect.left / width).coerceIn(0f, 1f)
                val yMin = (rect.top / height).coerceIn(0f, 1f)
                val xMax = (rect.right / width).coerceIn(0f, 1f)
                val yMax = (rect.bottom / height).coerceIn(0f, 1f)
                if ((xMax - xMin) < 0.02f || (yMax - yMin) < 0.02f) return@mapNotNull null

                val topLabelObj = obj.labels.maxByOrNull { it.confidence }
                val rawLabel = topLabelObj?.text?.trim().orEmpty()
                val label = when {
                    rawLabel.isNotBlank() && !isGenericCategory(rawLabel) -> rawLabel
                    !topSpecificSceneLabel.isNullOrBlank() && mlObjects.size <= 2 -> topSpecificSceneLabel
                    rawLabel.isNotBlank() -> rawLabel
                    else -> "Object"
                }
                val confidence = topLabelObj?.confidence ?: sceneLabels.firstOrNull()?.second ?: 0.55f

                RawLocalDetection(
                    trackingId = obj.trackingId,
                    label = label,
                    confidence = confidence,
                    box = NormalizedBoundingBox(yMin = yMin, xMin = xMin, yMax = yMax, xMax = xMax)
                )
            }

            val stabilized = stabilizer.update(rawDetections, nowMs = now)
            val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)

            LocalDetectionResult(
                objects = stabilized,
                sceneLabels = sceneLabels,
                latencyMs = elapsed,
                frameWidth = uprightBitmap.width,
                frameHeight = uprightBitmap.height
            )
        } catch (err: Throwable) {
            EvaLogger.warn("LOCAL_VISION", "mlkit_detect_failed", throwable = err)
            null
        } finally {
            isBusy.set(false)
        }
    }

    /**
     * Real post-setup self-test executing actual ML Kit bundled inference on a generated test image.
     */
    suspend fun runSelfTest(): ModelSelfTestResult {
        val started = SystemClock.elapsedRealtime()
        val testBitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(testBitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint().apply {
                color = Color.DKGRAY
                style = Paint.Style.FILL
            }
            canvas.drawRect(48f, 48f, 208f, 208f, paint)
            val input = InputImage.fromBitmap(testBitmap, 0)
            objectDetector.process(input).awaitResult()
            val labels = imageLabeler.process(input).awaitResult()
            val latency = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
            ModelSelfTestResult(
                passed = true,
                latencyMs = latency,
                detail = "ML Kit Object Detection + Labeling verified (${latency} ms, ${labels.size} labels)"
            )
        } catch (err: Throwable) {
            val latency = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
            ModelSelfTestResult(
                passed = false,
                latencyMs = latency,
                detail = "Self-test error: ${err.message ?: err::class.java.simpleName}"
            )
        } finally {
            if (!testBitmap.isRecycled) testBitmap.recycle()
        }
    }

    fun close() {
        runCatching { objectDetector.close() }
        runCatching { imageLabeler.close() }
    }

    private fun isGenericCategory(label: String): Boolean {
        val lower = label.lowercase()
        return lower == "home good" || lower == "fashion good" || lower == "place" || lower == "object"
    }

    companion object {
        private const val LABELER_THROTTLE_MS = 1_200L
    }
}
