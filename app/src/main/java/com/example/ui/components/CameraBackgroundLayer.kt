package com.example.ui.components

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.view.ViewGroup
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.diagnostics.EvaLogger
import com.example.hardware.CameraFrameHolder
import com.example.ui.theme.GlassesBlack
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Full-screen rear CameraX preview (`FILL_CENTER`) with non-blocking ImageAnalysis:
 * - Uses `STRATEGY_KEEP_ONLY_LATEST` so preview stays fluid and never lags behind.
 * - Drops frames cleanly if the local ML worker is busy (`busyFlag`).
 * - Respects adaptive throttle interval (`localAnalysisIntervalMs`) for battery/thermal safety.
 * - Always closes every `ImageProxy` in `finally` and recycles intermediate bitmaps.
 */
@Composable
fun CameraBackgroundLayer(
    cameraGranted: Boolean,
    frameHolder: CameraFrameHolder,
    localAnalysisIntervalMs: Long = 220L,
    onLocalFrameReady: ((uprightBitmap: Bitmap, framesDropped: Long) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentIntervalMs by rememberUpdatedState(localAnalysisIntervalMs)
    val currentLocalCallback by rememberUpdatedState(onLocalFrameReady)

    if (!cameraGranted) {
        Box(modifier = modifier.fillMaxSize().background(GlassesBlack))
        return
    }

    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val localWorkerBusy = remember { AtomicBoolean(false) }
    val lastLocalDispatchedMs = remember { AtomicLong(0L) }
    val droppedFramesCounter = remember { AtomicLong(0L) }
    var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            analysisExecutor.shutdownNow()
        }
    }

    DisposableEffect(lifecycleOwner, previewViewRef) {
        val previewView = previewViewRef
        if (previewView == null) {
            return@DisposableEffect onDispose {}
        }

        var boundProvider: ProcessCameraProvider? = null
        var isDisposed = false
        val providerFuture = ProcessCameraProvider.getInstance(context)

        providerFuture.addListener(
            {
                if (isDisposed) return@addListener
                runCatching {
                    val cameraProvider = providerFuture.get()
                    boundProvider = cameraProvider

                    val preview = Preview.Builder()
                        .setTargetAspectRatio(androidx.camera.core.AspectRatio.RATIO_16_9)
                        .build().also {
                            it.surfaceProvider = previewView.surfaceProvider
                        }

                    val imageAnalysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .setTargetAspectRatio(androidx.camera.core.AspectRatio.RATIO_16_9)
                        .build()
                        .also { analysis ->
                            analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                                try {
                                    // Always refresh CameraFrameHolder (internally rate-limited)
                                    frameHolder.updateFromImageProxy(imageProxy)

                                    val callback = currentLocalCallback
                                    val now = SystemClock.elapsedRealtime()
                                    val interval = currentIntervalMs.coerceAtLeast(100L)
                                    if (callback != null && (now - lastLocalDispatchedMs.get()) >= interval) {
                                        if (localWorkerBusy.compareAndSet(false, true)) {
                                            lastLocalDispatchedMs.set(now)
                                            val rawBitmap = runCatching { imageProxy.toBitmap() }.getOrNull()
                                            val rotation = imageProxy.imageInfo.rotationDegrees
                                            if (rawBitmap != null) {
                                                val upright = createCompactUprightBitmap(rawBitmap, rotation, maxEdge = 640)
                                                if (!rawBitmap.isRecycled && upright !== rawBitmap) {
                                                    rawBitmap.recycle()
                                                }
                                                if (upright != null) {
                                                    try {
                                                        callback(upright, droppedFramesCounter.get())
                                                    } catch (err: Throwable) {
                                                        EvaLogger.warn("CAMERA", "local_callback_failed", throwable = err)
                                                        if (!upright.isRecycled) upright.recycle()
                                                    } finally {
                                                        localWorkerBusy.set(false)
                                                    }
                                                } else {
                                                    localWorkerBusy.set(false)
                                                }
                                            } else {
                                                localWorkerBusy.set(false)
                                            }
                                        } else {
                                            droppedFramesCounter.incrementAndGet()
                                        }
                                    }
                                } finally {
                                    imageProxy.close()
                                }
                            }
                        }

                    val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                        CameraSelector.DEFAULT_BACK_CAMERA
                    } else {
                        CameraSelector.DEFAULT_FRONT_CAMERA
                    }

                    cameraProvider.unbindAll()
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        selector,
                        preview,
                        imageAnalysis
                    )
                    EvaLogger.info("CAMERA", "bound_rear_camera_local_pipeline")
                }.onFailure { err ->
                    EvaLogger.error("CAMERA", "bind_failed", throwable = err)
                }
            },
            ContextCompat.getMainExecutor(context)
        )

        onDispose {
            isDisposed = true
            runCatching { boundProvider?.unbindAll() }
        }
    }

    AndroidView(
        factory = { ctx ->
            PreviewView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                scaleType = PreviewView.ScaleType.FILL_CENTER
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                previewViewRef = this
            }
        },
        update = { view ->
            if (previewViewRef !== view) {
                previewViewRef = view
            }
        },
        modifier = modifier.fillMaxSize().background(GlassesBlack)
    )
}

private fun createCompactUprightBitmap(source: Bitmap, rotationDegrees: Int, maxEdge: Int): Bitmap? {
    if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
    val longest = max(source.width, source.height)
    val scale = if (longest > maxEdge) maxEdge.toFloat() / longest.toFloat() else 1f
    val normalizedRotation = ((rotationDegrees % 360) + 360) % 360

    var scaled: Bitmap? = null
    return try {
        val base = if (scale < 1f) {
            val w = (source.width * scale).roundToInt().coerceAtLeast(1)
            val h = (source.height * scale).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(source, w, h, true).also { scaled = it }
        } else {
            source
        }
        val rotated = if (normalizedRotation != 0) {
            val m = Matrix().apply { postRotate(normalizedRotation.toFloat()) }
            Bitmap.createBitmap(base, 0, 0, base.width, base.height, m, true)
        } else if (base === source) {
            base.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            base
        }
        if (scaled != null && scaled !== rotated && !scaled!!.isRecycled) {
            scaled!!.recycle()
        }
        rotated
    } catch (_: Throwable) {
        if (scaled != null && scaled !== source && !scaled!!.isRecycled) {
            scaled!!.recycle()
        }
        null
    }
}
