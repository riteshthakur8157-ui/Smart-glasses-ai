package com.example.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.TelepromptScriptEntity
import com.example.ui.theme.HudGlassChipBg
import com.example.ui.theme.HudNeonBright
import com.example.ui.theme.HudNeonDim
import com.example.ui.theme.HudNeonGreen
import com.example.ui.theme.HudNeonHairline
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun TelepromptModeOverlay(
    scripts: List<TelepromptScriptEntity>,
    selectedScriptId: Long?,
    isPlaying: Boolean,
    isGeneratingScript: Boolean,
    speed: Float,
    fontSp: Float,
    onSelectScript: (Long) -> Unit,
    onSetPlaying: (Boolean) -> Unit,
    onSetSpeed: (Float) -> Unit,
    onSetFontSp: (Float) -> Unit,
    onSaveScript: (String, String) -> Unit,
    onDeleteScript: (Long) -> Unit,
    onGenerateAiScript: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val activeScript = scripts.firstOrNull { it.id == selectedScriptId } ?: scripts.firstOrNull()
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    var showEditor by remember { mutableStateOf(false) }
    var showAiGenerator by remember { mutableStateOf(false) }

    if (showEditor || showAiGenerator) {
        BackHandler {
            showEditor = false
            showAiGenerator = false
        }
    }

    // Smooth 60fps frame-synced auto-scroll
    LaunchedEffect(isPlaying, speed, activeScript?.id) {
        if (!isPlaying) return@LaunchedEffect
        var lastNanos = 0L
        while (isActive && isPlaying) {
            withFrameNanos { frameNanos ->
                if (lastNanos != 0L) {
                    val deltaSec = (frameNanos - lastNanos) / 1_000_000_000f
                    val pixelsPerSec = 42f * speed
                    val remaining = scrollState.maxValue - scrollState.value
                    if (remaining > 0) {
                        scrollState.dispatchRawDelta(pixelsPerSec * deltaSec)
                    } else {
                        onSetPlaying(false)
                    }
                }
                lastNanos = frameNanos
            }
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        when {
            showEditor -> {
                ScriptEditorPanel(
                    onSave = { title, body ->
                        onSaveScript(title, body)
                        showEditor = false
                    },
                    onCancel = { showEditor = false }
                )
            }

            showAiGenerator -> {
                AiScriptPromptPanel(
                    isGenerating = isGeneratingScript,
                    onGenerate = { topic ->
                        onGenerateAiScript(topic)
                        showAiGenerator = false
                    },
                    onCancel = { showAiGenerator = false }
                )
            }

            else -> {
                // Optical Teleprompter Viewport
                HudGlassPanel(highlighted = isPlaying) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "TELEPROMPT // ${activeScript?.title?.uppercase() ?: "NO SCRIPT"}",
                            style = MaterialTheme.typography.labelLarge,
                            color = HudNeonGreen,
                            modifier = Modifier.weight(1f)
                        )
                        if (activeScript != null && scripts.size > 1) {
                            IconButton(
                                onClick = { onDeleteScript(activeScript.id) },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Delete,
                                    contentDescription = stringResource(R.string.cd_delete_item),
                                    tint = HudNeonDim,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    // Optical Eye-Line Reading Guide Bar
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(210.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 56.dp)
                                .height(2.dp)
                                .background(HudNeonGreen.copy(alpha = 0.25f))
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(scrollState)
                                .padding(top = 44.dp, bottom = 140.dp)
                        ) {
                            Text(
                                text = activeScript?.body ?: "Tap New Script or AI Script to load teleprompter text.",
                                style = MaterialTheme.typography.bodyLarge.copy(
                                    fontSize = fontSp.sp,
                                    lineHeight = (fontSp * 1.42f).sp
                                ),
                                color = HudNeonBright
                            )
                        }
                    }
                }

                // Script Selector Chips
                if (scripts.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        scripts.forEach { script ->
                            HudActionChip(
                                label = script.title.uppercase(),
                                selected = script.id == activeScript?.id,
                                onClick = {
                                    onSelectScript(script.id)
                                    scope.launch { scrollState.scrollTo(0) }
                                }
                            )
                        }
                    }
                }

                // Playback & Speed Controls
                HudGlassPanel {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HudActionChip(
                            label = if (isPlaying) stringResource(R.string.action_pause) else stringResource(R.string.action_play),
                            icon = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            selected = isPlaying,
                            onClick = { onSetPlaying(!isPlaying) },
                            testTagName = "teleprompt_play_pause_button",
                            modifier = Modifier.weight(1f)
                        )
                        HudActionChip(
                            label = stringResource(R.string.action_reset),
                            icon = Icons.Filled.Replay,
                            onClick = {
                                onSetPlaying(false)
                                scope.launch { scrollState.scrollTo(0) }
                            },
                            testTagName = "teleprompt_reset_button"
                        )
                        HudActionChip(
                            label = "${fontSp.toInt()}SP",
                            onClick = {
                                val next = when {
                                    fontSp < 18f -> 20f
                                    fontSp < 24f -> 26f
                                    else -> 16f
                                }
                                onSetFontSp(next)
                            },
                            testTagName = "teleprompt_font_size_button"
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = String.format(Locale.US, "SPEED %.1fx", speed),
                            style = MaterialTheme.typography.labelMedium,
                            color = HudNeonGreen
                        )
                        Slider(
                            value = speed,
                            onValueChange = onSetSpeed,
                            valueRange = 0.4f..3.0f,
                            colors = SliderDefaults.colors(
                                thumbColor = HudNeonGreen,
                                activeTrackColor = HudNeonGreen,
                                inactiveTrackColor = HudNeonHairline
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("teleprompt_speed_slider")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HudActionChip(
                            label = stringResource(R.string.action_new_script),
                            icon = Icons.Filled.Add,
                            onClick = {
                                onSetPlaying(false)
                                showEditor = true
                            },
                            testTagName = "teleprompt_new_script_button",
                            modifier = Modifier.weight(1f)
                        )
                        HudActionChip(
                            label = if (isGeneratingScript) "WRITING…" else stringResource(R.string.action_ai_script),
                            icon = Icons.Filled.AutoAwesome,
                            onClick = {
                                onSetPlaying(false)
                                showAiGenerator = true
                            },
                            testTagName = "teleprompt_ai_script_button",
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ScriptEditorPanel(
    onSave: (String, String) -> Unit,
    onCancel: () -> Unit
) {
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }

    HudGlassPanel(highlighted = true) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "NEW TELEPROMPTER SCRIPT",
                style = MaterialTheme.typography.titleSmall,
                color = HudNeonGreen
            )
            IconButton(onClick = onCancel, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.cd_close_panel),
                    tint = HudNeonGreen
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(HudGlassChipBg)
                .border(1.dp, HudNeonHairline, RoundedCornerShape(8.dp))
                .padding(10.dp)
        ) {
            if (title.isEmpty()) {
                Text("Script title…", style = MaterialTheme.typography.bodySmall, color = HudNeonDim)
            }
            BasicTextField(
                value = title,
                onValueChange = { title = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = HudNeonGreen),
                cursorBrush = SolidColor(HudNeonGreen),
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(140.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(HudGlassChipBg)
                .border(1.dp, HudNeonHairline, RoundedCornerShape(8.dp))
                .padding(10.dp)
        ) {
            if (body.isEmpty()) {
                Text("Paste or type your speech here…", style = MaterialTheme.typography.bodySmall, color = HudNeonDim)
            }
            BasicTextField(
                value = body,
                onValueChange = { body = it },
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = HudNeonBright),
                cursorBrush = SolidColor(HudNeonGreen),
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        HudActionChip(
            label = "SAVE SCRIPT TO HUD",
            selected = true,
            onClick = { onSave(title, body) },
            testTagName = "save_teleprompt_script_button",
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun AiScriptPromptPanel(
    isGenerating: Boolean,
    onGenerate: (String) -> Unit,
    onCancel: () -> Unit
) {
    var topic by remember { mutableStateOf("") }

    HudGlassPanel(highlighted = true) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "GEMINI TELEPROMPTER WRITER",
                style = MaterialTheme.typography.titleSmall,
                color = HudNeonGreen
            )
            IconButton(onClick = onCancel, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.cd_close_panel),
                    tint = HudNeonGreen
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(HudGlassChipBg)
                .border(1.dp, HudNeonHairline, RoundedCornerShape(8.dp))
                .padding(10.dp)
        ) {
            if (topic.isEmpty()) {
                Text("Topic (e.g. 30-sec startup pitch in Hinglish)…", style = MaterialTheme.typography.bodySmall, color = HudNeonDim)
            }
            BasicTextField(
                value = topic,
                onValueChange = { topic = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = HudNeonGreen),
                cursorBrush = SolidColor(HudNeonGreen),
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        HudActionChip(
            label = if (isGenerating) "GENERATING…" else "GENERATE WITH GEMINI",
            icon = Icons.Filled.AutoAwesome,
            selected = true,
            onClick = { if (topic.isNotBlank()) onGenerate(topic) },
            testTagName = "generate_ai_script_confirm_button",
            modifier = Modifier.fillMaxWidth()
        )
    }
}
