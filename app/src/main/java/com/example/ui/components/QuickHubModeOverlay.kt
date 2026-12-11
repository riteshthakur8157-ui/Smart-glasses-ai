package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.AudioRecordingEntity
import com.example.data.HudTaskEntity
import com.example.data.WeatherSnapshot
import com.example.hardware.PermissionGrantStatus
import com.example.ui.theme.HudGlassChipBg
import com.example.ui.theme.HudNeonBright
import com.example.ui.theme.HudNeonDim
import com.example.ui.theme.HudNeonGreen
import com.example.ui.theme.HudNeonHairline
import java.util.Locale

@Composable
fun QuickHubModeOverlay(
    weather: WeatherSnapshot?,
    isWeatherLoading: Boolean,
    weatherError: String?,
    weatherNeedsLocationPermission: Boolean,
    locationPermissionStatus: PermissionGrantStatus,
    micPermissionStatus: PermissionGrantStatus,
    tasks: List<HudTaskEntity>,
    recordings: List<AudioRecordingEntity>,
    isRecording: Boolean,
    recordingSeconds: Int,
    recordingAmplitude: Float,
    playingPath: String?,
    onRequestLocationPermission: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onRefreshWeather: (String?) -> Unit,
    onNavigate: (String) -> Unit,
    onAddTask: (String) -> Unit,
    onToggleTask: (HudTaskEntity) -> Unit,
    onDeleteTask: (Long) -> Unit,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onTogglePlayRecording: (String) -> Unit,
    onDeleteRecording: (AudioRecordingEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    var destinationInput by remember { mutableStateOf("") }
    var weatherCityInput by remember { mutableStateOf("") }
    var taskInput by remember { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 470.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Live Weather Telemetry Card (Open-Meteo + Explicit Location Check)
        HudGlassPanel {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Cloud,
                        contentDescription = null,
                        tint = HudNeonGreen,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "WEATHER // ${weather?.locationLabel ?: "LOCATION REQUIRED"}",
                        style = MaterialTheme.typography.labelLarge,
                        color = HudNeonGreen
                    )
                }
                IconButton(
                    onClick = { onRefreshWeather(weatherCityInput.takeIf { it.isNotBlank() }) },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("hub_refresh_weather_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = stringResource(R.string.action_refresh_weather),
                        tint = HudNeonGreen,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            if (isWeatherLoading) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp),
                    color = HudNeonGreen,
                    trackColor = HudNeonHairline
                )
            } else if (weather != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom
                ) {
                    Text(
                        text = "${weather.temperatureC.toInt()}°C",
                        style = MaterialTheme.typography.displaySmall,
                        color = HudNeonGreen
                    )
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = weather.conditionLabel,
                            style = MaterialTheme.typography.titleSmall,
                            color = HudNeonBright
                        )
                        Text(
                            text = "FEELS ${weather.apparentTempC.toInt()}° · WIND ${weather.windKmh.toInt()} KM/H",
                            style = MaterialTheme.typography.labelSmall,
                            color = HudNeonDim
                        )
                    }
                }
            } else if (!weatherError.isNullOrBlank()) {
                Text(
                    text = weatherError,
                    style = MaterialTheme.typography.bodySmall,
                    color = HudNeonDim,
                    modifier = Modifier.testTag("weather_error_message")
                )
            }

            if (weatherNeedsLocationPermission && locationPermissionStatus != PermissionGrantStatus.GRANTED) {
                val permDenied = locationPermissionStatus == PermissionGrantStatus.PERMANENTLY_DENIED
                Spacer(modifier = Modifier.height(6.dp))
                HudActionChip(
                    label = if (permDenied) "OPEN SETTINGS FOR LOCATION" else "GRANT LOCATION ACCESS",
                    icon = if (permDenied) Icons.Filled.Settings else Icons.Filled.LocationOn,
                    selected = true,
                    onClick = {
                        if (permDenied) onOpenAppSettings() else onRequestLocationPermission()
                    },
                    testTagName = "grant_location_button",
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(HudGlassChipBg)
                    .border(1.dp, HudNeonHairline, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    if (weatherCityInput.isEmpty()) {
                        Text(
                            text = stringResource(R.string.hint_weather_city),
                            style = MaterialTheme.typography.bodySmall,
                            color = HudNeonDim
                        )
                    }
                    BasicTextField(
                        value = weatherCityInput,
                        onValueChange = { weatherCityInput = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodySmall.copy(color = HudNeonGreen),
                        cursorBrush = SolidColor(HudNeonGreen),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("weather_city_input")
                    )
                }
                HudActionChip(
                    label = "CHECK",
                    onClick = { onRefreshWeather(weatherCityInput.takeIf { it.isNotBlank() }) },
                    testTagName = "weather_check_city_button"
                )
            }
        }

        // 2. Navigation Launcher Card
        HudGlassPanel {
            Text(
                text = "QUICK NAVIGATION",
                style = MaterialTheme.typography.labelLarge,
                color = HudNeonGreen
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(HudGlassChipBg)
                        .border(1.dp, HudNeonHairline, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 12.dp)
                ) {
                    if (destinationInput.isEmpty()) {
                        Text(
                            text = stringResource(R.string.hint_destination),
                            style = MaterialTheme.typography.bodySmall,
                            color = HudNeonDim
                        )
                    }
                    BasicTextField(
                        value = destinationInput,
                        onValueChange = { destinationInput = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = HudNeonGreen),
                        cursorBrush = SolidColor(HudNeonGreen),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("hub_destination_input")
                    )
                }
                HudActionChip(
                    label = stringResource(R.string.action_navigate),
                    icon = Icons.Filled.Navigation,
                    selected = true,
                    onClick = {
                        if (destinationInput.isNotBlank()) {
                            onNavigate(destinationInput)
                        }
                    },
                    testTagName = "hub_navigate_button"
                )
            }
        }

        // 3. Local Audio Recording Card
        HudGlassPanel(highlighted = isRecording) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "LOCAL AUDIO RECORDER",
                        style = MaterialTheme.typography.labelLarge,
                        color = HudNeonGreen
                    )
                    if (isRecording) {
                        val m = recordingSeconds / 60
                        val s = recordingSeconds % 60
                        Text(
                            text = String.format(Locale.US, "CAPTURING AAC · %02d:%02d", m, s),
                            style = MaterialTheme.typography.labelSmall,
                            color = HudNeonBright
                        )
                    } else if (micPermissionStatus != PermissionGrantStatus.GRANTED) {
                        Text(
                            text = if (micPermissionStatus == PermissionGrantStatus.PERMANENTLY_DENIED) {
                                "Mic blocked in Settings"
                            } else {
                                "Microphone permission required"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = HudNeonDim
                        )
                    }
                }

                if (micPermissionStatus != PermissionGrantStatus.GRANTED && !isRecording) {
                    val permDenied = micPermissionStatus == PermissionGrantStatus.PERMANENTLY_DENIED
                    HudActionChip(
                        label = if (permDenied) "SETTINGS" else "ENABLE MIC",
                        icon = if (permDenied) Icons.Filled.Settings else Icons.Filled.Mic,
                        selected = true,
                        onClick = { if (permDenied) onOpenAppSettings() else onRequestMicPermission() },
                        testTagName = "hub_enable_mic_button"
                    )
                } else {
                    HudActionChip(
                        label = if (isRecording) stringResource(R.string.action_stop_rec) else stringResource(R.string.action_start_rec),
                        icon = if (isRecording) Icons.Filled.Stop else Icons.Filled.FiberManualRecord,
                        selected = isRecording,
                        onClick = { if (isRecording) onStopRecording() else onStartRecording() },
                        testTagName = "hub_record_toggle_button"
                    )
                }
            }

            if (isRecording) {
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { recordingAmplitude.coerceIn(0.05f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = HudNeonGreen,
                    trackColor = HudNeonHairline
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (recordings.isEmpty()) {
                Text(
                    text = stringResource(R.string.empty_recordings_tip),
                    style = MaterialTheme.typography.bodySmall,
                    color = HudNeonDim
                )
            } else {
                recordings.take(5).forEach { rec ->
                    val isPlaying = playingPath == rec.filePath
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(HudGlassChipBg)
                            .border(1.dp, HudNeonHairline, RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = { onTogglePlayRecording(rec.filePath) },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                                contentDescription = stringResource(R.string.cd_play_recording),
                                tint = HudNeonGreen,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = rec.label,
                                style = MaterialTheme.typography.bodySmall,
                                color = HudNeonBright
                            )
                            Text(
                                text = "${rec.durationSec}s · LOCAL M4A",
                                style = MaterialTheme.typography.labelSmall,
                                color = HudNeonDim
                            )
                        }
                        IconButton(
                            onClick = { onDeleteRecording(rec) },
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

        // 4. AR Tasks Checklist (Local Room Storage)
        HudGlassPanel {
            Text(
                text = "HUD TASKS (${tasks.count { !it.isDone }} OPEN)",
                style = MaterialTheme.typography.labelLarge,
                color = HudNeonGreen
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(HudGlassChipBg)
                    .border(1.dp, HudNeonHairline, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    if (taskInput.isEmpty()) {
                        Text(
                            text = stringResource(R.string.hint_new_task),
                            style = MaterialTheme.typography.bodySmall,
                            color = HudNeonDim
                        )
                    }
                    BasicTextField(
                        value = taskInput,
                        onValueChange = { taskInput = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = HudNeonGreen),
                        cursorBrush = SolidColor(HudNeonGreen),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("hub_task_input")
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
                IconButton(
                    onClick = {
                        if (taskInput.isNotBlank()) {
                            onAddTask(taskInput)
                            taskInput = ""
                        }
                    },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("hub_add_task_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = stringResource(R.string.cd_add_item),
                        tint = HudNeonGreen,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            if (tasks.isEmpty()) {
                Text(
                    text = stringResource(R.string.empty_tasks_tip),
                    style = MaterialTheme.typography.bodySmall,
                    color = HudNeonDim
                )
            } else {
                tasks.take(8).forEach { task ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggleTask(task) }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (task.isDone) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank,
                            contentDescription = null,
                            tint = if (task.isDone) HudNeonDim else HudNeonGreen,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = task.title,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                textDecoration = if (task.isDone) TextDecoration.LineThrough else TextDecoration.None
                            ),
                            color = if (task.isDone) HudNeonDim else HudNeonBright,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = { onDeleteTask(task.id) },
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
