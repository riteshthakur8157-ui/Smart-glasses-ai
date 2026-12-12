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

        // Keep AR smart-glasses display awake continuously while Eva is active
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

                // One-time permission prompt after entering HUD from Model Setup (works 100% offline without API key!)
                LaunchedEffect(
                    uiState.showSetupScreen,
                    uiState.permissions.requiredGranted,
                    uiState.settings.permissionRationaleShown
                ) {
                    if (!uiState.showSetupScreen &&
                        !uiState.permissions.requiredGranted &&
                        !hasPromptedInitialPermissions &&
                        uiState.settings.permissionRationaleShown
                    ) {
                        hasPromptedInitialPermissions = true
                        permissionLauncher.launch(PermissionHelper.INITIAL_REQUEST_PERMISSIONS)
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
                    onLocalFrameReady = viewModel::onLocalCameraBitmap,
                    onTap = viewModel::onScreenTap,
                    onLongPress = viewModel::onScreenLongPress,
                    onToggleDebugLine = viewModel::toggleHiddenDebugLine,
                    onSwipeUpSettings = viewModel::openSettingsSheet,
                    onDismissSettings = viewModel::closeSettingsSheet,
                    onOpenModelSetup = viewModel::openModelSetup,
                    onContinueFromModelSetup = viewModel::continueFromModelSetup,
                    onDownloadRequiredModels = viewModel::downloadRequiredModels,
                    onPauseVisionPsy = viewModel::pauseVisionPsyDownload,
                    onResumeVisionPsy = viewModel::resumeVisionPsyDownload,
                    onCancelVisionPsy = viewModel::cancelVisionPsyDownload,
                    onDeleteVisionPsy = viewModel::deleteVisionPsyWeights,
                    onRunSelfTests = viewModel::runLocalModelsSelfTest,
                    onConfirmSensitiveAction = viewModel::confirmPendingSensitiveAction,
                    onCancelSensitiveAction = viewModel::cancelPendingSensitiveAction,
                    onSaveApiKey = viewModel::saveApiKey,
                    onClearApiKey = viewModel::clearApiKey,
                    onRequestPermissions = {
                        viewModel.markPermissionRationaleShown()
                        permissionLauncher.launch(PermissionHelper.INITIAL_REQUEST_PERMISSIONS)
                    },
                    onOpenAppSettings = { PermissionHelper.openAppSettings(context) },
                    onOpenNotificationAccess = { PermissionHelper.openNotificationListenerSettings(context) },
                    onLanguageSelected = viewModel::updateLanguage,
                    onScanSpeedSelected = viewModel::updateScanSpeed,
                    onVoiceToggle = viewModel::updateVoiceEnabled,
                    onWakeWordToggle = viewModel::updateWakeWordEnabled,
                    onBoxesToggle = viewModel::updateShowBoxes,
                    onLiveAudioToggle = viewModel::updateLiveAudioEnabled,
                    onLocalOnlyToggle = viewModel::updateLocalOnlyMode,
                    onTtsVoiceSelected = viewModel::updateTtsVoice,
                    onTtsRateChanged = viewModel::updateTtsSpeechRate,
                    onTtsPitchChanged = viewModel::updateTtsPitch
                )
            }
        }
    }
}
