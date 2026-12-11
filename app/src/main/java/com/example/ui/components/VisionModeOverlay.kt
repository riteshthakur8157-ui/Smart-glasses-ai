package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.hardware.PermissionGrantStatus
import com.example.ui.theme.HudNeonDim
import com.example.ui.theme.HudNeonGreen

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VisionModeOverlay(
    cameraPermissionStatus: PermissionGrantStatus,
    cameraSensorState: CameraSensorState,
    hasBoundingBox: Boolean,
    autoScanEnabled: Boolean,
    onRequestCameraPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onScanScene: () -> Unit,
    onToggleAutoScan: () -> Unit,
    onQuickPrompt: (String) -> Unit,
    onClearHud: () -> Unit,
    modifier: Modifier = Modifier
) {
    val hasCameraPermission = cameraPermissionStatus == PermissionGrantStatus.GRANTED

    Box(modifier = modifier.fillMaxSize()) {
        if (!hasBoundingBox) {
            Canvas(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(156.dp)
            ) {
                val c = center
                val r = size.minDimension * 0.36f
                val stroke = 2.2f
                drawCircle(
                    color = HudNeonGreen.copy(alpha = 0.25f),
                    radius = r,
                    center = c,
                    style = Stroke(width = stroke)
                )
                drawLine(HudNeonGreen.copy(alpha = 0.5f), Offset(c.x - r - 18f, c.y), Offset(c.x - r + 10f, c.y), stroke)
                drawLine(HudNeonGreen.copy(alpha = 0.5f), Offset(c.x + r - 10f, c.y), Offset(c.x + r + 18f, c.y), stroke)
                drawLine(HudNeonGreen.copy(alpha = 0.5f), Offset(c.x, c.y - r - 18f), Offset(c.x, c.y - r + 10f), stroke)
                drawLine(HudNeonGreen.copy(alpha = 0.5f), Offset(c.x, c.y + r - 10f), Offset(c.x, c.y + r + 18f), stroke)
                drawCircle(color = HudNeonGreen.copy(alpha = 0.8f), radius = 3.5f, center = c)
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!hasCameraPermission) {
                val permanentlyDenied = cameraPermissionStatus == PermissionGrantStatus.PERMANENTLY_DENIED
                HudGlassPanel(
                    highlighted = true,
                    modifier = Modifier.testTag("camera_permission_card")
                ) {
                    Text(
                        text = if (permanentlyDenied) "CAMERA BLOCKED IN SETTINGS" else "OPTICAL SENSOR STANDBY",
                        style = MaterialTheme.typography.titleSmall,
                        color = HudNeonGreen
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (permanentlyDenied) {
                            "Camera access is permanently denied. Enable Camera in Android App Settings to activate live AR vision."
                        } else {
                            "Grant rear camera access for live AR object identification and visual translation."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = HudNeonDim
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    HudActionChip(
                        label = if (permanentlyDenied) "OPEN SETTINGS" else stringResource(R.string.action_grant_optics),
                        icon = if (permanentlyDenied) Icons.Filled.Settings else Icons.Filled.CameraAlt,
                        selected = true,
                        onClick = {
                            if (permanentlyDenied) onOpenAppSettings() else onRequestCameraPermission()
                        },
                        testTagName = "grant_camera_button"
                    )
                }
            } else if (cameraSensorState == CameraSensorState.UNAVAILABLE) {
                HudGlassPanel(
                    highlighted = true,
                    modifier = Modifier.testTag("camera_unavailable_card")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        androidx.compose.material3.Icon(
                            imageVector = Icons.Filled.VideocamOff,
                            contentDescription = null,
                            tint = HudNeonGreen,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "CAMERA HARDWARE UNAVAILABLE",
                            style = MaterialTheme.typography.titleSmall,
                            color = HudNeonGreen
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Running in optical simulation backdrop. Voice, translation, notes, teleprompter, and tasks remain operational.",
                        style = MaterialTheme.typography.bodySmall,
                        color = HudNeonDim
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HudActionChip(
                    label = stringResource(R.string.action_scan_scene),
                    icon = Icons.Filled.CenterFocusStrong,
                    selected = true,
                    onClick = onScanScene,
                    testTagName = "vision_scan_button",
                    modifier = Modifier.weight(1f)
                )
                HudActionChip(
                    label = stringResource(R.string.action_auto_scan),
                    icon = Icons.Filled.AutoAwesome,
                    selected = autoScanEnabled,
                    onClick = onToggleAutoScan,
                    testTagName = "vision_auto_scan_toggle"
                )
                if (hasBoundingBox) {
                    HudActionChip(
                        label = "CLR",
                        icon = Icons.Filled.Clear,
                        onClick = onClearHud,
                        testTagName = "vision_clear_button"
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(
                    "What is in front of me?",
                    "Yeh kya hai?",
                    "Read visible text",
                    "Estimate calories"
                ).forEach { prompt ->
                    HudActionChip(
                        label = prompt,
                        onClick = { onQuickPrompt(prompt) }
                    )
                }
            }
        }
    }
}
