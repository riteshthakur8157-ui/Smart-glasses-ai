package com.example.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.VoiceNoteEntity
import com.example.ui.theme.HudGlassChipBg
import com.example.ui.theme.HudNeonBright
import com.example.ui.theme.HudNeonDim
import com.example.ui.theme.HudNeonGreen
import com.example.ui.theme.HudNeonHairline
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ConversateModeOverlay(
    partialSpeech: String,
    transcriptLines: List<String>,
    cues: List<String>,
    notes: List<VoiceNoteEntity>,
    showNotesDrawer: Boolean,
    onGenerateCues: () -> Unit,
    onSaveTranscriptNote: () -> Unit,
    onSaveManualNote: (String) -> Unit,
    onDeleteNote: (Long) -> Unit,
    onClearTranscript: () -> Unit,
    onToggleNotesDrawer: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    if (showNotesDrawer) {
        BackHandler { onToggleNotesDrawer(false) }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (showNotesDrawer) {
            VoiceNotesVaultPanel(
                notes = notes,
                onSaveManualNote = onSaveManualNote,
                onDeleteNote = onDeleteNote,
                onClose = { onToggleNotesDrawer(false) }
            )
        } else {
            // AI Cues HUD Strip
            if (cues.isNotEmpty()) {
                HudGlassPanel(highlighted = true) {
                    Text(
                        text = "AI CONVERSATION CUES",
                        style = MaterialTheme.typography.labelLarge,
                        color = HudNeonGreen
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    cues.forEach { cue ->
                        Text(
                            text = "◆ $cue",
                            style = MaterialTheme.typography.bodyMedium,
                            color = HudNeonBright,
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                }
            }

            // Live Transcription Glass Feed
            HudGlassPanel {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "LIVE TRANSCRIPTION",
                        style = MaterialTheme.typography.labelLarge,
                        color = HudNeonGreen
                    )
                    if (transcriptLines.isNotEmpty()) {
                        IconButton(
                            onClick = onClearTranscript,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.DeleteSweep,
                                contentDescription = "Clear live transcript",
                                tint = HudNeonDim,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                if (transcriptLines.isEmpty() && partialSpeech.isBlank()) {
                    Text(
                        text = "Speak naturally or tap the EVA orb. Live captions appear here and can be saved as local voice notes.",
                        style = MaterialTheme.typography.bodySmall,
                        color = HudNeonDim
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 150.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(transcriptLines.takeLast(8)) { line ->
                            Text(
                                text = "› $line",
                                style = MaterialTheme.typography.bodyMedium,
                                color = HudNeonBright
                            )
                        }
                        if (partialSpeech.isNotBlank()) {
                            item {
                                Text(
                                    text = "… $partialSpeech",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = HudNeonGreen
                                )
                            }
                        }
                    }
                }
            }

            // Action Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HudActionChip(
                    label = stringResource(R.string.action_ai_cue),
                    icon = Icons.Filled.AutoAwesome,
                    selected = true,
                    onClick = onGenerateCues,
                    testTagName = "conversate_ai_cue_button",
                    modifier = Modifier.weight(1f)
                )
                HudActionChip(
                    label = stringResource(R.string.action_save_note),
                    icon = Icons.Filled.BookmarkAdd,
                    onClick = onSaveTranscriptNote,
                    testTagName = "conversate_save_note_button",
                    modifier = Modifier.weight(1f)
                )
                HudActionChip(
                    label = "${stringResource(R.string.action_notes_vault)} (${notes.size})",
                    icon = Icons.Filled.Description,
                    onClick = { onToggleNotesDrawer(true) },
                    testTagName = "conversate_open_notes_button"
                )
            }
        }
    }
}

@Composable
private fun VoiceNotesVaultPanel(
    notes: List<VoiceNoteEntity>,
    onSaveManualNote: (String) -> Unit,
    onDeleteNote: (Long) -> Unit,
    onClose: () -> Unit
) {
    var quickNote by remember { mutableStateOf("") }
    val dateFmt = remember { SimpleDateFormat("dd MMM · HH:mm", Locale.getDefault()) }

    HudGlassPanel(highlighted = true) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "LOCAL VOICE NOTES (${notes.size})",
                style = MaterialTheme.typography.titleMedium,
                color = HudNeonGreen
            )
            IconButton(
                onClick = onClose,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("close_notes_drawer_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.cd_close_panel),
                    tint = HudNeonGreen,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // Quick manual note entry
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(HudGlassChipBg)
                .border(1.dp, HudNeonHairline, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(modifier = Modifier.weight(1f)) {
                if (quickNote.isEmpty()) {
                    Text(
                        text = "Quick note to local storage…",
                        style = MaterialTheme.typography.bodySmall,
                        color = HudNeonDim
                    )
                }
                BasicTextField(
                    value = quickNote,
                    onValueChange = { quickNote = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = HudNeonGreen),
                    cursorBrush = SolidColor(HudNeonGreen),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("manual_note_input")
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            IconButton(
                onClick = {
                    if (quickNote.isNotBlank()) {
                        onSaveManualNote(quickNote)
                        quickNote = ""
                    }
                },
                modifier = Modifier
                    .size(48.dp)
                    .testTag("save_manual_note_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.cd_add_item),
                    tint = HudNeonGreen,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (notes.isEmpty()) {
            Text(
                text = stringResource(R.string.empty_notes_tip),
                style = MaterialTheme.typography.bodySmall,
                color = HudNeonDim
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(notes, key = { it.id }) { note ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(HudGlassChipBg)
                            .border(1.dp, HudNeonHairline, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = note.title.uppercase(),
                                style = MaterialTheme.typography.labelMedium,
                                color = HudNeonGreen
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = note.content,
                                style = MaterialTheme.typography.bodySmall,
                                color = HudNeonBright
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = dateFmt.format(Date(note.createdAtMs)),
                                style = MaterialTheme.typography.labelSmall,
                                color = HudNeonDim
                            )
                        }
                        IconButton(
                            onClick = { onDeleteNote(note.id) },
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
            }
        }
    }
}
