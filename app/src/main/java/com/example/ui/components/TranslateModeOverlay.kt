package com.example.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.HudNeonBright
import com.example.ui.theme.HudNeonDim
import com.example.ui.theme.HudNeonGreen
import com.example.viewmodel.TranslateEntry

private val TARGET_LANGUAGES = listOf(
    "English",
    "Hindi",
    "Hinglish",
    "Spanish",
    "Japanese",
    "French",
    "German"
)

@Composable
fun TranslateModeOverlay(
    targetLanguage: String,
    partialSpeech: String,
    history: List<TranslateEntry>,
    onSelectTargetLanguage: (String) -> Unit,
    onScanCameraText: () -> Unit,
    onTriggerVoiceTranslate: () -> Unit,
    modifier: Modifier = Modifier
) {
    val latest = history.lastOrNull()

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Primary Even G2 Floating Subtitle Projection Box
        HudGlassPanel(highlighted = latest != null) {
            Text(
                text = "LIVE SUBTITLES // -> ${targetLanguage.uppercase()}",
                style = MaterialTheme.typography.labelMedium,
                color = HudNeonDim
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (latest != null) {
                Text(
                    text = if (latest.fromCamera) "[OPTICS] ${latest.sourceText}" else "“${latest.sourceText}”",
                    style = MaterialTheme.typography.bodySmall,
                    color = HudNeonDim,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = latest.translatedText,
                    style = MaterialTheme.typography.headlineSmall,
                    color = HudNeonGreen,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            } else {
                Text(
                    text = if (partialSpeech.isNotBlank()) {
                        "Listening: $partialSpeech"
                    } else {
                        "Speak for live translated subtitles or tap Scan Text to translate signs & screens through the camera."
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = HudNeonBright,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            }

            if (history.size > 1) {
                Spacer(modifier = Modifier.height(8.dp))
                history.dropLast(1).takeLast(2).forEach { prev ->
                    Text(
                        text = "▸ ${prev.translatedText}",
                        style = MaterialTheme.typography.bodySmall,
                        color = HudNeonDim,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }

        // Target Language Selector Strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            TARGET_LANGUAGES.forEach { lang ->
                HudActionChip(
                    label = lang.uppercase(),
                    selected = targetLanguage.equals(lang, ignoreCase = true),
                    onClick = { onSelectTargetLanguage(lang) },
                    testTagName = "translate_lang_${lang.lowercase()}"
                )
            }
        }

        // Speech + Visual Camera Text Translation Triggers
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HudActionChip(
                label = stringResource(R.string.action_scan_text),
                icon = Icons.Filled.DocumentScanner,
                selected = true,
                onClick = onScanCameraText,
                testTagName = "translate_scan_text_button",
                modifier = Modifier.weight(1f)
            )
            HudActionChip(
                label = stringResource(R.string.action_listen_translate),
                icon = Icons.Filled.RecordVoiceOver,
                onClick = onTriggerVoiceTranslate,
                testTagName = "translate_voice_button",
                modifier = Modifier.weight(1f)
            )
        }
    }
}
