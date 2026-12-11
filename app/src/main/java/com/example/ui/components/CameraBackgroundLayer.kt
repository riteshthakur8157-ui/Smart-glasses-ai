package com.example.ui.components

import android.graphics.Bitmap
import android.view.ViewGroup
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.diagnostics.EvaLogger
import com.example.hardware.CameraFrameHolder
import com.example.ui.theme.HudNeonGreen
import com.example.ui.theme.HudVoidBlack
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

enum class CameraSensorState {
    ACTIVE,
    PERMISSION_REQUIRED,
    UNAVAILABLE
}

@Composable
fun CameraBackgroundLayer(
    hasCameraPermission: Boolean,
    cameraFrameHolder: CameraFrameHolder,
    onCameraSensorStateChanged: (CameraSensorState) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var cameraAvailable by remember(hasCameraPermission) { mutableStateOf(true) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(HudVoidBlack)
    ) {
        if (hasCameraPermission && cameraAvailable) {
            val previewView = remember {
                PreviewView(context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                }
            }

            DisposableEffect(lifecycleOwner, previewView, hasCameraPermission) {
                var disposed = false
                var boundProvider: ProcessCameraProvider? = null
                val analysisExecutor = Executors.newSingleThreadExecutor()
                val pendingCapture = AtomicReference<CompletableDeferred<Bitmap?>?>(null)

                cameraFrameHolder.attachProvider {
                    if (previewView.isAttachedToWindow && previewView.width > 0 && previewView.height > 0) {
                        previewView.bitmap
                    } else {
                        null
                    }
                }
                cameraFrameHolder.attachRotatedAnalysisProvider {
                    val deferred = CompletableDeferred<Bitmap?>()
                    val previous = pendingCapture.getAndSet(deferred)
                    previous?.cancel()
                    deferred.await()
                }

                val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
                val mainExecutor = ContextCompat.getMainExecutor(context)
                cameraProviderFuture.addListener({
                    if (disposed) return@addListener
                    val currentState = lifecycleOwner.lifecycle.currentState
                    if (currentState == Lifecycle.State.DESTROYED) return@addListener

                    try {
                        val cameraProvider = cameraProviderFuture.get()
                        boundProvider = cameraProvider
                        val preview = Preview.Builder().build().also {
                            it.surfaceProvider = previewView.surfaceProvider
                        }
                        val imageAnalysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                            .build()
                        imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
                            try {
                                val waiter = pendingCapture.getAndSet(null)
                                if (waiter != null && waiter.isActive) {
                                    val raw = runCatching { imageProxy.toBitmap() }.getOrNull()
                                    val processed = if (raw != null) {
                                        val rotated = CameraFrameHolder.rotateAndCompressFrame(
                                            source = raw,
                                            rotationDegrees = imageProxy.imageInfo.rotationDegrees,
                                            maxDimension = CameraFrameHolder.DEFAULT_VISION_MAX_DIM
                                        )
                                        if (rotated !== raw && !raw.isRecycled) {
                                            raw.recycle()
                                        }
                                        rotated
                                    } else {
                                        null
                                    }
                                    waiter.complete(processed)
                                }
                            } catch (t: Throwable) {
                                EvaLogger.warn("CAM", "analyzer_frame_error", throwable = t)
                            } finally {
                                imageProxy.close()
                            }
                        }

                        val selector = when {
                            cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) ->
                                CameraSelector.DEFAULT_BACK_CAMERA
                            cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) ->
                                CameraSelector.DEFAULT_FRONT_CAMERA
                            else -> null
                        }
                        if (selector == null) {
                            EvaLogger.warn("CAM", "no_camera_hardware_detected")
                            cameraAvailable = false
                            cameraFrameHolder.attachProvider(null)
                            cameraFrameHolder.attachRotatedAnalysisProvider(null)
                            onCameraSensorStateChanged(CameraSensorState.UNAVAILABLE)
                            return@addListener
                        }
                        cameraProvider.unbindAll()
                        cameraProvider.bindToLifecycle(lifecycleOwner, selector, preview, imageAnalysis)
                        EvaLogger.info("CAM", "camerax_bound_with_analysis")
                        onCameraSensorStateChanged(CameraSensorState.ACTIVE)
                    } catch (e: Exception) {
                        EvaLogger.error("CAM", "camerax_bind_failed", throwable = e)
                        cameraAvailable = false
                        cameraFrameHolder.attachProvider(null)
                        cameraFrameHolder.attachRotatedAnalysisProvider(null)
                        onCameraSensorStateChanged(CameraSensorState.UNAVAILABLE)
                    }
                }, mainExecutor)

                onDispose {
                    disposed = true
                    pendingCapture.getAndSet(null)?.cancel()
                    cameraFrameHolder.attachProvider(null)
                    cameraFrameHolder.attachRotatedAnalysisProvider(null)
                    runCatching {
                        boundProvider?.unbindAll()
                            ?: if (cameraProviderFuture.isDone) cameraProviderFuture.get().unbindAll() else Unit
                    }.onFailure { err ->
                        EvaLogger.warn("CAM", "camerax_unbind_warning", throwable = err)
                    }
                    runCatching { analysisExecutor.shutdownNow() }
                    EvaLogger.info("CAM", "camerax_released")
                }
            }

            AndroidView(
                factory = { previewView },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            DisposableEffect(hasCameraPermission, cameraAvailable) {
                cameraFrameHolder.attachProvider(null)
                cameraFrameHolder.attachRotatedAnalysisProvider(null)
                onCameraSensorStateChanged(
                    if (!hasCameraPermission) CameraSensorState.PERMISSION_REQUIRED
                    else CameraSensorState.UNAVAILABLE
                )
                onDispose { }
            }

            Image(
                painter = painterResource(id = R.drawable.img_ar_lens_backdrop_1796968453808),
                contentDescription = stringResource(R.string.cd_fallback_optics),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }

        // Subtle dark-glass smart-glasses lens vignette & optical waveguide edge ticks
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color(0xA6020804),
                        Color(0x18001A0A),
                        Color(0x12001A0A),
                        Color(0xBF020804)
                    )
                )
            )
            val tickLen = size.minDimension * 0.045f
            val inset = 22f
            val tickColor = HudNeonGreen.copy(alpha = 0.28f)
            val stroke = 2.2f

            drawLine(tickColor, Offset(inset, inset), Offset(inset + tickLen, inset), stroke)
            drawLine(tickColor, Offset(inset, inset), Offset(inset, inset + tickLen), stroke)
            drawLine(tickColor, Offset(size.width - inset, inset), Offset(size.width - inset - tickLen, inset), stroke)
            drawLine(tickColor, Offset(size.width - inset, inset), Offset(size.width - inset, inset + tickLen), stroke)
            drawLine(tickColor, Offset(inset, size.height - inset), Offset(inset + tickLen, size.height - inset), stroke)
            drawLine(tickColor, Offset(inset, size.height - inset), Offset(inset, size.height - inset - tickLen), stroke)
            drawLine(tickColor, Offset(size.width - inset, size.height - inset), Offset(size.width - inset - tickLen, size.height - inset), stroke)
            drawLine(tickColor, Offset(size.width - inset, size.height - inset), Offset(size.width - inset, size.height - inset - tickLen), stroke)
        }
    }
}
