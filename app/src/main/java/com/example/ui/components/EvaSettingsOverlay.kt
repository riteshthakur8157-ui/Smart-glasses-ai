package com.example.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ai.AiProviderType
import com.example.ai.AiSystemDiagnostics
import com.example.ai.AiTuningConfig
import com.example.ai.ApiConnectionStatus
import com.example.ai.ConnectionCheckState
import com.example.ai.EvaModelCatalog
import com.example.ai.FirebaseStatusSnapshot
import com.example.ui.theme.HudGlassChipBg
import com.example.ui.theme.HudGlassDeep
import com.example.ui.theme.HudNeonBright
import com.example.ui.theme.HudNeonDim
import com.example.ui.theme.HudNeonGreen
import com.example.ui.theme.HudNeonHairline
import com.example.ui.theme.HudOnNeon
import com.example.ui.theme.HudStateError
import com.example.ui.theme.HudStateOffline
import com.example.ui.theme.HudStateScanning
import com.example.ui.theme.HudStateThinking
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun EvaSettingsOverlay(
    aiConfig: AiTuningConfig,
    firebaseStatus: FirebaseStatusSnapshot,
    connectionStatus: ApiConnectionStatus,
    diagnostics: AiSystemDiagnostics,
    hasSavedApiKey: Boolean,
    maskedApiKeyPreview: String?,
    autoScanEnabled: Boolean,
    cameraSensorState: CameraSensorState,
    isOnline: Boolean,
    onSelectProvider: (AiProviderType) -> Unit,
    onSelectModel: (AiProviderType, String) -> Unit,
    onSaveApiKey: (String) -> Result<Unit>,
    onRemoveApiKey: () -> Unit,
    onTestConnection: () -> Unit,
    onClearConfiguration: () -> Unit,
    onSetTemperature: (Float) -> Unit,
    onSetMaxOutputTokens: (Int) -> Unit,
    onSetTimeoutSeconds: (Int) -> Unit,
    onSetRetryCount: (Int) -> Unit,
    onSetAutoScanIntervalSec: (Int) -> Unit,
    onSetSpeechLanguageTag: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler(onBack = onClose)

    var apiKeyDraft by remember { mutableStateOf("") }
    var showApiKey by remember { mutableStateOf(false) }
    var keyActionFeedback by remember { mutableStateOf<String?>(null) }

    val availableModels = remember(aiConfig.provider, connectionStatus.discoveredModels) {
        EvaModelCatalog.modelsFor(aiConfig.provider, connectionStatus.discoveredModels)
    }

    val dateFormatter = remember { SimpleDateFormat("dd MMM · HH:mm:ss", Locale.getDefault()) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(HudGlassDeep.copy(alpha = 0.94f))
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(12.dp)
            .testTag("eva_settings_screen")
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Top Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "EVA AI SETTINGS & STATUS",
                        style = MaterialTheme.typography.titleMedium,
                        color = HudNeonGreen
                    )
                    Text(
                        text = "DUAL PROVIDER · KEYSTORE VAULT · TELEMETRY",
                        style = MaterialTheme.typography.labelSmall,
                        color = HudNeonDim
                    )
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("settings_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.cd_close_panel),
                        tint = HudNeonGreen
                    )
                }
            }

            // A. AI PROVIDER
            HudGlassPanel(highlighted = true) {
                Text(
                    text = "A. AI PROVIDER",
                    style = MaterialTheme.typography.labelLarge,
                    color = HudNeonGreen
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AiProviderType.entries.forEach { provider ->
                        val selected = aiConfig.provider == provider
                        HudActionChip(
                            label = if (provider == AiProviderType.FIREBASE_AI_LOGIC) {
                                "FIREBASE AI LOGIC"
                            } else {
                                "GEMINI DEV API"
                            },
                            selected = selected,
                            onClick = { onSelectProvider(provider) },
                            testTagName = "settings_provider_${provider.wireId}",
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (aiConfig.provider == AiProviderType.FIREBASE_AI_LOGIC) {
                        "Uses Firebase AI Logic SDK + App Check (${firebaseStatus.appCheckProviderLabel}). No manual API key required."
                    } else {
                        "Direct REST calls to generativelanguage.googleapis.com/v1beta authenticated with your Keystore-encrypted API key."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = HudNeonBright
                )
            }

            // B. API CONFIGURATION
            HudGlassPanel(highlighted = aiConfig.provider == AiProviderType.GEMINI_DEVELOPER_API) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "B. API CONFIGURATION",
                        style = MaterialTheme.typography.labelLarge,
                        color = HudNeonGreen
                    )
                    Text(
                        text = if (hasSavedApiKey) "KEY: ${maskedApiKeyPreview ?: "SAVED"}" else "NO KEY SAVED",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (hasSavedApiKey) HudNeonBright else HudNeonDim,
                        modifier = Modifier.testTag("settings_key_status_badge")
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Key Input Box + Show/Hide Toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(HudGlassChipBg)
                        .border(1.dp, HudNeonHairline, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.Key,
                        contentDescription = null,
                        tint = HudNeonDim,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(modifier = Modifier.weight(1f)) {
                        if (apiKeyDraft.isEmpty()) {
                            Text(
                                text = if (hasSavedApiKey) {
                                    "Enter new Gemini API key to update…"
                                } else {
                                    "Paste Gemini Developer API key (AIza…)"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = HudNeonDim
                            )
                        }
                        BasicTextField(
                            value = apiKeyDraft,
                            onValueChange = {
                                apiKeyDraft = it
                                keyActionFeedback = null
                            },
                            singleLine = true,
                            visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = HudNeonGreen),
                            cursorBrush = SolidColor(HudNeonGreen),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_api_key_input")
                        )
                    }
                    IconButton(
                        onClick = { showApiKey = !showApiKey },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("settings_toggle_key_visibility")
                    ) {
                        Icon(
                            imageVector = if (showApiKey) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = if (showApiKey) "Hide API key" else "Show API key",
                            tint = HudNeonGreen,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                if (!keyActionFeedback.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = keyActionFeedback!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = HudNeonBright
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HudActionChip(
                        label = if (hasSavedApiKey) "UPDATE KEY" else "SAVE KEY",
                        selected = true,
                        onClick = {
                            val res = onSaveApiKey(apiKeyDraft)
                            if (res.isSuccess) {
                                apiKeyDraft = ""
                                keyActionFeedback = "Key encrypted with Android Keystore & saved."
                            } else {
                                keyActionFeedback = res.exceptionOrNull()?.message ?: "Unable to save key."
                            }
                        },
                        testTagName = "settings_save_key_button",
                        modifier = Modifier.weight(1f)
                    )
                    HudActionChip(
                        label = "REMOVE KEY",
                        onClick = {
                            onRemoveApiKey()
                            apiKeyDraft = ""
                            keyActionFeedback = "Saved key removed."
                        },
                        testTagName = "settings_remove_key_button",
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HudActionChip(
                        label = if (connectionStatus.state == ConnectionCheckState.TESTING) {
                            "TESTING…"
                        } else {
                            "TEST API CONNECTION"
                        },
                        icon = Icons.Filled.NetworkCheck,
                        selected = connectionStatus.state == ConnectionCheckState.CONNECTED,
                        onClick = onTestConnection,
                        testTagName = "settings_test_connection_button",
                        modifier = Modifier.weight(1f)
                    )
                    HudActionChip(
                        label = "RESET ALL",
                        icon = Icons.Filled.DeleteForever,
                        onClick = {
                            apiKeyDraft = ""
                            keyActionFeedback = null
                            onClearConfiguration()
                        },
                        testTagName = "settings_clear_config_button"
                    )
                }

                // Connection Status Result Card
                Spacer(modifier = Modifier.height(8.dp))
                val connColor = when (connectionStatus.state) {
                    ConnectionCheckState.CONNECTED -> HudNeonGreen
                    ConnectionCheckState.TESTING -> HudStateScanning
                    ConnectionCheckState.FAILED -> HudStateError
                    ConnectionCheckState.NOT_TESTED -> HudNeonDim
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(HudGlassChipBg)
                        .border(1.dp, connColor.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (connectionStatus.state == ConnectionCheckState.FAILED) {
                            Icons.Filled.ErrorOutline
                        } else {
                            Icons.Filled.CheckCircle
                        },
                        contentDescription = null,
                        tint = connColor,
                        modifier = Modifier.size(18.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = connectionStatus.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = connColor,
                            modifier = Modifier.testTag("settings_connection_status_text")
                        )
                        connectionStatus.lastSuccessAtMs?.let { ts ->
                            Text(
                                text = "Last verified: ${dateFormatter.format(Date(ts))}",
                                style = MaterialTheme.typography.labelSmall,
                                color = HudNeonDim
                            )
                        }
                    }
                }
                if (connectionStatus.state == ConnectionCheckState.TESTING) {
                    Spacer(modifier = Modifier.height(6.dp))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                        color = HudStateScanning,
                        trackColor = HudNeonHairline
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(HudGlassChipBg)
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Filled.Security,
                        contentDescription = null,
                        tint = HudStateThinking,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Security notice: Keys are encrypted via Android Keystore AES-GCM locally. Client-side keys in APKs can still be extracted on compromised devices; use Firebase AI Logic + App Check or a backend proxy for production.",
                        style = MaterialTheme.typography.labelSmall,
                        color = HudNeonDim
                    )
                }
            }

            // C. MODEL CONFIGURATION
            HudGlassPanel {
                Text(
                    text = "C. MODEL CONFIGURATION",
                    style = MaterialTheme.typography.labelLarge,
                    color = HudNeonGreen
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Active Model: ${aiConfig.activeModelId} · ${aiConfig.provider.integrationType}",
                    style = MaterialTheme.typography.bodySmall,
                    color = HudNeonBright
                )
                Spacer(modifier = Modifier.height(8.dp))

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    availableModels.forEach { spec ->
                        val selected = aiConfig.activeModelId == spec.id
                        Surface(
                            onClick = { onSelectModel(aiConfig.provider, spec.id) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) HudNeonGreen else HudGlassChipBg,
                            border = BorderStroke(1.dp, if (selected) HudNeonGreen else HudNeonHairline),
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("settings_model_${spec.id}")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = spec.displayName,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) HudOnNeon else HudNeonGreen
                                    )
                                    Text(
                                        text = "${spec.id} · ${spec.summary}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (selected) HudOnNeon else HudNeonDim
                                    )
                                }
                                if (selected) {
                                    Text(
                                        text = "ACTIVE",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = HudOnNeon
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // D. AI TUNING & SCAN PARAMETERS
            HudGlassPanel {
                Text(
                    text = "D. AI & SCAN SETTINGS",
                    style = MaterialTheme.typography.labelLarge,
                    color = HudNeonGreen
                )
                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = String.format(Locale.US, "TEMPERATURE: %.1f (0.0 – 2.0)", aiConfig.temperature),
                    style = MaterialTheme.typography.labelMedium,
                    color = HudNeonBright
                )
                Slider(
                    value = aiConfig.temperature,
                    onValueChange = { onSetTemperature((kotlin.math.round(it * 10f) / 10f)) },
                    valueRange = 0.0f..2.0f,
                    colors = SliderDefaults.colors(
                        thumbColor = HudNeonGreen,
                        activeTrackColor = HudNeonGreen,
                        inactiveTrackColor = HudNeonHairline
                    )
                )

                Text(
                    text = "MAX OUTPUT TOKENS: ${aiConfig.maxOutputTokens}",
                    style = MaterialTheme.typography.labelMedium,
                    color = HudNeonBright
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(512, 1024, 2048, 4096, 8192).forEach { tokens ->
                        HudActionChip(
                            label = "$tokens",
                            selected = aiConfig.maxOutputTokens == tokens,
                            onClick = { onSetMaxOutputTokens(tokens) }
                        )
                    }
                }

                Text(
                    text = if (aiConfig.provider == AiProviderType.FIREBASE_AI_LOGIC) {
                        "REQUEST TIMEOUT: ${aiConfig.timeoutSeconds}s PRIMARY · ${maxOf(35, aiConfig.timeoutSeconds).coerceAtMost(45)}s LITE FALLBACK"
                    } else {
                        "REQUEST TIMEOUT: ${aiConfig.timeoutSeconds}s"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = HudNeonBright
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(10, 15, 25, 40, 60).forEach { sec ->
                        HudActionChip(
                            label = "${sec}S",
                            selected = aiConfig.timeoutSeconds == sec,
                            onClick = { onSetTimeoutSeconds(sec) }
                        )
                    }
                }

                Text(
                    text = "RETRY COUNT: ${aiConfig.retryCount}",
                    style = MaterialTheme.typography.labelMedium,
                    color = HudNeonBright
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(0, 1, 2, 3).forEach { count ->
                        HudActionChip(
                            label = "$count",
                            selected = aiConfig.retryCount == count,
                            onClick = { onSetRetryCount(count) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Text(
                    text = "AUTO-SCAN INTERVAL: ${aiConfig.autoScanIntervalSec}s",
                    style = MaterialTheme.typography.labelMedium,
                    color = HudNeonBright
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(3, 4, 5, 8, 10).forEach { sec ->
                        HudActionChip(
                            label = "${sec}S",
                            selected = aiConfig.autoScanIntervalSec == sec,
                            onClick = { onSetAutoScanIntervalSec(sec) }
                        )
                    }
                }

                Text(
                    text = "VOICE INPUT / OUTPUT LANGUAGE",
                    style = MaterialTheme.typography.labelMedium,
                    color = HudNeonBright
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "auto" to "AUTO",
                        "en-IN" to "HINGLISH / EN-IN",
                        "hi-IN" to "HINDI",
                        "en-US" to "EN-US"
                    ).forEach { (tag, label) ->
                        HudActionChip(
                            label = label,
                            selected = aiConfig.speechLanguageTag == tag,
                            onClick = { onSetSpeechLanguageTag(tag) }
                        )
                    }
                }
            }

            // E. AI SYSTEM STATUS
            HudGlassPanel(modifier = Modifier.testTag("settings_system_status_card")) {
                Text(
                    text = "E. AI SYSTEM STATUS",
                    style = MaterialTheme.typography.labelLarge,
                    color = HudNeonGreen
                )
                Spacer(modifier = Modifier.height(6.dp))
                StatusLine("Provider", aiConfig.provider.displayName)
                StatusLine("Integration", aiConfig.provider.integrationType)
                StatusLine("Active Model ID", aiConfig.activeModelId)
                StatusLine(
                    "Model Availability",
                    when {
                        connectionStatus.modelAvailable == true -> "Verified Available"
                        connectionStatus.modelAvailable == false -> "Unavailable / Check Key"
                        aiConfig.provider == AiProviderType.FIREBASE_AI_LOGIC && firebaseStatus.isInitialized ->
                            "Configured (Firebase)"
                        else -> "Unverified"
                    }
                )
                StatusLine(
                    "Firebase Init",
                    if (firebaseStatus.isInitialized) {
                        "Initialized (${firebaseStatus.projectId ?: firebaseStatus.appName ?: "OK"})"
                    } else {
                        "Failed: ${firebaseStatus.lastError ?: "Uninitialized"}"
                    }
                )
                StatusLine("App Check", firebaseStatus.appCheckProviderLabel)
                StatusLine("Firebase BoM", firebaseStatus.firebaseBomVersion)
                StatusLine("firebase-ai SDK", firebaseStatus.firebaseAiSdkVersion)
                StatusLine(
                    "API Version",
                    if (aiConfig.provider == AiProviderType.GEMINI_DEVELOPER_API) {
                        "Gemini REST v1beta"
                    } else {
                        "Firebase AI v${firebaseStatus.firebaseAiSdkVersion}"
                    }
                )
                StatusLine("API Connection", connectionStatus.state.name)
                StatusLine("Network", if (isOnline) "ONLINE" else "OFFLINE")
                StatusLine(
                    "Scan Mode",
                    if (autoScanEnabled) "AUTO (${aiConfig.autoScanIntervalSec}s)" else "MANUAL"
                )
                StatusLine("Camera Status", cameraSensorState.name)
                StatusLine("Last Request", diagnostics.lastRequestStatus)
                diagnostics.lastErrorMessage?.let { err ->
                    StatusLine("Last Error", err, isError = true)
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun StatusLine(
    label: String,
    value: String,
    isError: Boolean = false
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = HudNeonDim,
            modifier = Modifier.weight(0.42f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            color = if (isError) HudStateError else HudNeonBright,
            modifier = Modifier.weight(0.58f)
        )
    }
}
