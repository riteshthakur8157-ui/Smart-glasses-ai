package com.example.ui.components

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

/**
 * Full-screen rear CameraX preview (`FILL_CENTER`) with upright RGBA_8888 ImageAnalysis
 * feeding [CameraFrameHolder]. Unbinds cleanly and shuts down its executor on disposal.
 */
@Composable
fun CameraBackgroundLayer(
    cameraGranted: Boolean,
    frameHolder: CameraFrameHolder,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    if (!cameraGranted) {
        Box(modifier = modifier.fillMaxSize().background(GlassesBlack))
        return
    }

    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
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
                                    frameHolder.updateFromImageProxy(imageProxy)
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
                    EvaLogger.info("CAMERA", "bound_rear_camera")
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
