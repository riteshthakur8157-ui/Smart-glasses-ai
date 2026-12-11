package com.example

import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.hardware.PermissionHelper
import com.example.ui.components.EvaGlassesHudScreen
import com.example.ui.theme.EvaHudTheme
import com.example.viewmodel.EvaHudViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: EvaHudViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep smart-glasses display awake continuously while Eva is active
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        setContent {
            EvaHudTheme {
                val context = LocalContext.current
                val lifecycleOwner = LocalLifecycleOwner.current
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()

                var hasPromptedInitialPermissions by rememberSaveable { mutableStateOf(false) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    viewModel.refreshPermissions()
                }

                // Automatically request CAMERA + RECORD_AUDIO once API key is configured
                LaunchedEffect(uiState.hasApiKey, uiState.permissions.allGranted) {
                    if (uiState.hasApiKey && !uiState.permissions.allGranted && !hasPromptedInitialPermissions) {
                        hasPromptedInitialPermissions = true
                        permissionLauncher.launch(PermissionHelper.REQUIRED_PERMISSIONS)
                    }
                }

                // Sync foreground/background lifecycle for battery & mic hygiene
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_RESUME -> viewModel.onAppForegroundChanged(true)
                            Lifecycle.Event.ON_PAUSE -> viewModel.onAppForegroundChanged(false)
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                EvaGlassesHudScreen(
                    uiState = uiState,
                    frameHolder = viewModel.frameHolder,
                    onTap = viewModel::onScreenTap,
                    onLongPress = viewModel::onScreenLongPress,
                    onTestAiLongPress = viewModel::runTestAiOnce,
                    onDismissTestAiReport = viewModel::dismissTestAiReport,
                    onSwipeUpSettings = viewModel::openSettingsSheet,
                    onDismissSettings = viewModel::closeSettingsSheet,
                    onSaveApiKey = viewModel::saveApiKey,
                    onClearApiKey = viewModel::clearApiKey,
                    onRequestPermissions = {
                        permissionLauncher.launch(PermissionHelper.REQUIRED_PERMISSIONS)
                    },
                    onOpenAppSettings = { PermissionHelper.openAppSettings(context) },
                    onLanguageSelected = viewModel::updateLanguage,
                    onScanSpeedSelected = viewModel::updateScanSpeed,
                    onVoiceToggle = viewModel::updateVoiceEnabled,
                    onWakeWordToggle = viewModel::updateWakeWordEnabled
                )
            }
        }
    }
}
