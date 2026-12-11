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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ai.NormalizedBoundingBox
import com.example.ui.theme.HudNeonDim
import com.example.ui.theme.HudNeonGreen

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VisionModeOverlay(
    hasCameraPermission: Boolean,
    hasBoundingBox: Boolean,
    autoScanEnabled: Boolean,
    onRequestCameraPermission: () -> Unit,
    onScanScene: () -> Unit,
    onToggleAutoScan: () -> Unit,
    onQuickPrompt: (String) -> Unit,
    onClearHud: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier.fillMaxSize()) {
        // Subtle optical center reticle when no active target lock box is displayed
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
                HudGlassPanel(highlighted = true) {
                    Text(
                        text = "OPTICAL SENSOR STANDBY",
                        style = MaterialTheme.typography.titleSmall,
                        color = HudNeonGreen
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Grant rear camera access for live AR object identification and visual translation.",
                        style = MaterialTheme.typography.bodySmall,
                        color = HudNeonDim
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    HudActionChip(
                        label = stringResource(R.string.action_grant_optics),
                        icon = Icons.Filled.CameraAlt,
                        selected = true,
                        onClick = onRequestCameraPermission,
                        testTagName = "grant_camera_button"
                    )
                }
            }

            // Primary Vision Controls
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

            // Quick bilingual voice/tap vision prompts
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
