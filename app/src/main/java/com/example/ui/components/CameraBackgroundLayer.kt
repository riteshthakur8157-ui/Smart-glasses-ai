package com.example.ui.components

import android.util.Log
import android.view.ViewGroup
import androidx.camera.core.CameraSelector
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.hardware.CameraFrameHolder
import com.example.ui.theme.HudNeonGreen
import com.example.ui.theme.HudVoidBlack

private const val TAG = "CameraBgLayer"

@Composable
fun CameraBackgroundLayer(
    hasCameraPermission: Boolean,
    cameraFrameHolder: CameraFrameHolder,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var cameraAvailable by remember { mutableStateOf(true) }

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

            DisposableEffect(lifecycleOwner, previewView) {
                cameraFrameHolder.attachProvider { previewView.bitmap }

                val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
                val executor = ContextCompat.getMainExecutor(context)
                cameraProviderFuture.addListener({
                    try {
                        val cameraProvider = cameraProviderFuture.get()
                        val preview = Preview.Builder().build().also {
                            it.surfaceProvider = previewView.surfaceProvider
                        }
                        val selector = when {
                            cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) ->
                                CameraSelector.DEFAULT_BACK_CAMERA
                            cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) ->
                                CameraSelector.DEFAULT_FRONT_CAMERA
                            else -> null
                        }
                        if (selector == null) {
                            cameraAvailable = false
                            return@addListener
                        }
                        cameraProvider.unbindAll()
                        cameraProvider.bindToLifecycle(lifecycleOwner, selector, preview)
                    } catch (e: Exception) {
                        Log.e(TAG, "CameraX binding failed", e)
                        cameraAvailable = false
                    }
                }, executor)

                onDispose {
                    cameraFrameHolder.attachProvider(null)
                    runCatching {
                        if (cameraProviderFuture.isDone) {
                            cameraProviderFuture.get().unbindAll()
                        }
                    }
                }
            }

            AndroidView(
                factory = { previewView },
                modifier = Modifier.fillMaxSize()
            )
        } else {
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
            // Subtle optical waveguide corner horizon hairlines
            val tickLen = size.minDimension * 0.045f
            val inset = 22f
            val tickColor = HudNeonGreen.copy(alpha = 0.28f)
            val stroke = 2.2f

            // Top-left
            drawLine(tickColor, Offset(inset, inset), Offset(inset + tickLen, inset), stroke)
            drawLine(tickColor, Offset(inset, inset), Offset(inset, inset + tickLen), stroke)
            // Top-right
            drawLine(tickColor, Offset(size.width - inset, inset), Offset(size.width - inset - tickLen, inset), stroke)
            drawLine(tickColor, Offset(size.width - inset, inset), Offset(size.width - inset, inset + tickLen), stroke)
            // Bottom-left
            drawLine(tickColor, Offset(inset, size.height - inset), Offset(inset + tickLen, size.height - inset), stroke)
            drawLine(tickColor, Offset(inset, size.height - inset), Offset(inset, size.height - inset - tickLen), stroke)
            // Bottom-right
            drawLine(tickColor, Offset(size.width - inset, size.height - inset), Offset(size.width - inset - tickLen, size.height - inset), stroke)
            drawLine(tickColor, Offset(size.width - inset, size.height - inset), Offset(size.width - inset, size.height - inset - tickLen), stroke)
        }
    }
}
