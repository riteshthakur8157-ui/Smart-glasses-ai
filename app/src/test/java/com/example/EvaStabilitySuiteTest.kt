package com.example

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ai.AiCallState
import com.example.ai.DeviceAction
import com.example.ai.DeviceActionType
import com.example.ai.EvaAiClient
import com.example.ai.EvaHudResponse
import com.example.ai.EvaInvalidResponseException
import com.example.ai.HudMode
import com.example.data.EvaDatabase
import com.example.data.EvaLocalRepository
import com.example.data.WeatherDataSource
import com.example.data.WeatherOutcome
import com.example.data.WeatherRepository
import com.example.data.WeatherSnapshot
import com.example.hardware.HudPermissionSnapshot
import com.example.hardware.NetworkStatusProvider
import com.example.hardware.PermissionGrantStatus
import com.example.ui.components.CameraSensorState
import com.example.ui.components.HudTopTelemetryBar
import com.example.ui.components.QuickHubModeOverlay
import com.example.ui.components.VisionModeOverlay
import com.example.hardware.SpeechListeningState
import com.example.ui.theme.EvaHudTheme
import com.example.viewmodel.EvaHudViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EvaStabilitySuiteTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application
    private lateinit var db: EvaDatabase
    private lateinit var localRepo: EvaLocalRepository
    private lateinit var fakeNetwork: FakeNetworkMonitor
    private lateinit var fakeAi: FakeEvaAiClient
    private lateinit var fakeWeather: FakeWeatherSource

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(app, EvaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        localRepo = EvaLocalRepository(app, db.evaDao())
        fakeNetwork = FakeNetworkMonitor(initialOnline = true)
        fakeAi = FakeEvaAiClient()
        fakeWeather = FakeWeatherSource()
    }

    @After
    fun teardown() {
        db.close()
    }

    private fun createViewModel(): EvaHudViewModel = EvaHudViewModel(
        application = app,
        aiClient = fakeAi,
        localRepository = localRepo,
        weatherDataSource = fakeWeather,
        networkStatusProvider = fakeNetwork
    )

    private fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            Robolectric.flushForegroundThreadScheduler()
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Timed out waiting for condition")
            }
            Thread.sleep(20L)
        }
    }

    // 1. Camera permission granted & denied UI states + Camera unavailable fallback
    @Test
    fun `camera permission denied, permanently denied, and unavailable render safe states`() {
        val permissionStatusState = androidx.compose.runtime.mutableStateOf(PermissionGrantStatus.DENIED)
        val sensorState = androidx.compose.runtime.mutableStateOf(CameraSensorState.PERMISSION_REQUIRED)

        composeRule.setContent {
            EvaHudTheme {
                VisionModeOverlay(
                    cameraPermissionStatus = permissionStatusState.value,
                    cameraSensorState = sensorState.value,
                    hasBoundingBox = false,
                    autoScanEnabled = false,
                    onRequestCameraPermission = {},
                    onOpenAppSettings = {},
                    onScanScene = {},
                    onToggleAutoScan = {},
                    onQuickPrompt = {},
                    onClearHud = {}
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("camera_permission_card").assertIsDisplayed()
        composeRule.onNodeWithTag("grant_camera_button").assertIsDisplayed()
        composeRule.onNodeWithText("ENABLE CAMERA").assertIsDisplayed()

        composeRule.runOnUiThread {
            permissionStatusState.value = PermissionGrantStatus.PERMANENTLY_DENIED
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("OPEN SETTINGS").assertIsDisplayed()

        composeRule.runOnUiThread {
            permissionStatusState.value = PermissionGrantStatus.GRANTED
            sensorState.value = CameraSensorState.UNAVAILABLE
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("camera_unavailable_card").assertIsDisplayed()
        composeRule.onNodeWithText("CAMERA HARDWARE UNAVAILABLE").assertIsDisplayed()
    }

    // 2. Microphone permission granted vs denied
    @Test
    fun `microphone permission denied updates telemetry bar and disables auto wake`() {
        val hasMicState = androidx.compose.runtime.mutableStateOf(false)
        val speechState = androidx.compose.runtime.mutableStateOf(SpeechListeningState.IDLE)

        composeRule.setContent {
            EvaHudTheme {
                HudTopTelemetryBar(
                    speechState = speechState.value,
                    rmsLevel = 0.5f,
                    isRecording = false,
                    recordingSeconds = 0,
                    ttsEnabled = true,
                    wakePulseActive = false,
                    isOnline = true,
                    hasMicPermission = hasMicState.value,
                    onToggleTts = {},
                    onToggleWakeListening = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("MIC DENIED").assertIsDisplayed()

        composeRule.runOnUiThread {
            hasMicState.value = true
            speechState.value = SpeechListeningState.STANDBY_WAKE
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("HEY EVA · STANDBY").assertIsDisplayed()
    }

    // 3. Internet disconnected: AI fails fast offline while local features remain usable
    @Test
    fun `internet disconnected blocks AI fast and preserves local tasks and notes`() = runBlocking {
        fakeNetwork.setOnline(false)
        val vm = createViewModel()

        vm.submitEvaCommand("What is in front of me?")
        awaitCondition { vm.uiState.value.aiState is AiCallState.Error }

        val err = vm.uiState.value.aiState as AiCallState.Error
        assertTrue(err.isOffline)
        assertEquals(0, fakeAi.queryCount)

        // Local notes & tasks still work 100% offline
        vm.addTask("Buy smart glass cloth")
        vm.saveCurrentTranscriptAsNote(customContent = "Offline meeting note")
        awaitCondition {
            runBlocking {
                localRepo.tasks.first().isNotEmpty() && localRepo.voiceNotes.first().isNotEmpty()
            }
        }
        assertEquals("Buy smart glass cloth", localRepo.tasks.first().first().title)
        assertEquals("Offline meeting note", localRepo.voiceNotes.first().first().content)
    }

    // 4. Gemini request timeout surfaces clear error and supports retry
    @Test
    fun `gemini request timeout sets error state without crashing`() {
        fakeAi.mode = FakeMode.TIMEOUT
        val vm = createViewModel()
        vm.updatePermissions(HudPermissionSnapshot(camera = PermissionGrantStatus.GRANTED))
        vm.updateCameraSensorState(CameraSensorState.ACTIVE)
        vm.cameraFrameHolder.attachProvider { Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888) }

        vm.submitEvaCommand("Identify object")
        awaitCondition { vm.uiState.value.aiState is AiCallState.Error }

        val err = vm.uiState.value.aiState as AiCallState.Error
        assertTrue(err.message.contains("timed out", ignoreCase = true))

        // Retry after recovery succeeds
        fakeAi.mode = FakeMode.SUCCESS
        vm.retryLastCommand()
        awaitCondition { vm.uiState.value.aiState is AiCallState.Success }
    }

    // 5. Invalid AI response surfaces clear error without crashing
    @Test
    fun `invalid AI response transitions cleanly to error state`() {
        fakeAi.mode = FakeMode.INVALID_JSON
        val vm = createViewModel()
        vm.updatePermissions(HudPermissionSnapshot(camera = PermissionGrantStatus.GRANTED))
        vm.updateCameraSensorState(CameraSensorState.ACTIVE)
        vm.cameraFrameHolder.attachProvider { Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888) }

        vm.submitEvaCommand("Scan desk")
        awaitCondition { vm.uiState.value.aiState is AiCallState.Error }

        val err = vm.uiState.value.aiState as AiCallState.Error
        assertTrue(err.message.contains("unreadable", ignoreCase = true))
    }

    // 6. Repeated voice commands are deduplicated and device actions execute at most once
    @Test
    fun `repeated voice commands do not trigger duplicate AI queries or duplicate saved notes`() = runBlocking {
        fakeAi.mode = FakeMode.SAVE_NOTE
        fakeAi.artificialDelayMs = 120L
        val vm = createViewModel()

        vm.submitEvaCommand("Save note buy coffee")
        vm.submitEvaCommand("Save note buy coffee") // Duplicate while in flight
        vm.submitEvaCommand("Save note buy coffee") // Duplicate while in flight

        awaitCondition { vm.uiState.value.aiState is AiCallState.Success }
        // Immediate cooldown duplicate after completion
        vm.submitEvaCommand("Save note buy coffee")
        delay(100L)

        assertEquals(1, fakeAi.queryCount)
        awaitCondition { runBlocking { localRepo.voiceNotes.first().size == 1 } }
        assertEquals(1, localRepo.voiceNotes.first().size)
    }

    // 7. Weather location handling never silently defaults to an incorrect city
    @Test
    fun `weather without location permission returns LocationPermissionRequired instead of wrong city`() = runBlocking {
        val shadowApp = Shadows.shadowOf(app)
        shadowApp.denyPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowApp.denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)

        val realWeatherRepo = WeatherRepository(app)
        val outcome = realWeatherRepo.fetchWeather(cityQuery = null, isOnline = true)
        assertTrue(outcome is WeatherOutcome.LocationPermissionRequired)

        val vm = EvaHudViewModel(
            application = app,
            aiClient = fakeAi,
            localRepository = localRepo,
            weatherDataSource = realWeatherRepo,
            networkStatusProvider = fakeNetwork
        )
        vm.refreshWeather(null)
        awaitCondition { !vm.uiState.value.isWeatherLoading && vm.uiState.value.weatherError != null }

        assertNull(vm.uiState.value.weatherState)
        assertTrue(vm.uiState.value.weatherNeedsLocationPermission)
    }

    // 8. Local notes and tasks persistence (insert, toggle, delete, blank validation)
    @Test
    fun `local notes and tasks persist reliably and reject blank entries`() = runBlocking {
        val blankNoteResult = localRepo.saveVoiceNote("Empty", "   ")
        assertTrue(blankNoteResult.isFailure)

        val blankTaskResult = localRepo.addTask("   ")
        assertTrue(blankTaskResult.isFailure)

        val noteId = localRepo.saveVoiceNote("Demo Note", "Remember Eva phase 1").getOrThrow()
        val taskId = localRepo.addTask("Calibrate HUD optics").getOrThrow()

        assertEquals(1, localRepo.voiceNotes.first().size)
        assertEquals(1, localRepo.tasks.first().size)

        localRepo.toggleTask(taskId, true)
        assertTrue(localRepo.tasks.first().first().isDone)

        localRepo.deleteVoiceNote(noteId)
        localRepo.deleteTask(taskId)
        assertTrue(localRepo.voiceNotes.first().isEmpty())
        assertTrue(localRepo.tasks.first().isEmpty())
    }

    // 9. App background/foreground & screen lock/unlock lifecycle recovery
    @Test
    fun `activity background and foreground lifecycle pauses and recovers cleanly`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        controller.pause().stop()
        assertFalse(activity.isFinishing)

        // Simulate screen unlock / foreground resume
        controller.start().resume()
        assertEquals(Lifecycle.State.RESUMED, activity.lifecycle.currentState)

        controller.pause().stop().destroy()
    }

    // 10. Permission revocation detection via ViewModel updates
    @Test
    fun `revoking camera permission stops auto vision scan and updates status`() {
        val vm = createViewModel()
        vm.updatePermissions(
            HudPermissionSnapshot(
                camera = PermissionGrantStatus.GRANTED,
                microphone = PermissionGrantStatus.GRANTED,
                location = PermissionGrantStatus.GRANTED
            )
        )
        vm.toggleAutoVisionScan()
        assertTrue(vm.uiState.value.autoVisionScan)

        // Simulate user revoking camera in Android Settings while backgrounded
        vm.updatePermissions(
            HudPermissionSnapshot(
                camera = PermissionGrantStatus.DENIED,
                microphone = PermissionGrantStatus.GRANTED,
                location = PermissionGrantStatus.GRANTED
            )
        )
        assertFalse(vm.uiState.value.autoVisionScan)
        assertEquals("CAMERA ACCESS REVOKED", vm.uiState.value.statusBanner)
    }

    // 11. UnknownException wrapping network error surfaces actionable message and recovers on retry
    @Test
    fun `unknown exception wrapping network error surfaces readable message and retries cleanly`() {
        fakeAi.mode = FakeMode.UNKNOWN_NETWORK_ERROR
        val vm = createViewModel()
        vm.updatePermissions(HudPermissionSnapshot(camera = PermissionGrantStatus.GRANTED))
        vm.updateCameraSensorState(CameraSensorState.ACTIVE)
        vm.cameraFrameHolder.attachProvider { Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888) }

        vm.submitEvaCommand("Identify object in front of me", forceCaptureCamera = true)
        awaitCondition { vm.uiState.value.aiState is AiCallState.Error }

        val err = vm.uiState.value.aiState as AiCallState.Error
        assertTrue(err.message.contains("connectivity", ignoreCase = true))

        fakeAi.mode = FakeMode.SUCCESS
        vm.retryLastCommand()
        awaitCondition { vm.uiState.value.aiState is AiCallState.Success }
    }

    // Helper Fakes
    private class FakeNetworkMonitor(initialOnline: Boolean) : NetworkStatusProvider {
        private val _isOnline = MutableStateFlow(initialOnline)
        override val isOnline: StateFlow<Boolean> = _isOnline

        fun setOnline(online: Boolean) {
            _isOnline.value = online
        }

        override fun refreshNow(): Boolean = _isOnline.value
    }

    private enum class FakeMode { SUCCESS, TIMEOUT, INVALID_JSON, SAVE_NOTE, UNKNOWN_NETWORK_ERROR }

    private class FakeEvaAiClient : EvaAiClient {
        var mode: FakeMode = FakeMode.SUCCESS
        var queryCount: Int = 0
        var artificialDelayMs: Long = 0L

        override suspend fun queryEvaHud(
            userPrompt: String,
            activeMode: HudMode,
            cameraFrame: Bitmap?,
            extraContext: String,
            config: com.example.ai.AiTuningConfig
        ): EvaHudResponse {
            queryCount++
            if (artificialDelayMs > 0L) delay(artificialDelayMs)
            return when (mode) {
                FakeMode.TIMEOUT -> withTimeout(1L) {
                    delay(100L)
                    error("unreachable")
                }
                FakeMode.INVALID_JSON -> throw EvaInvalidResponseException("Eva received an unreadable AI response.")
                FakeMode.UNKNOWN_NETWORK_ERROR -> throw com.google.firebase.ai.type.UnknownException::class.java
                    .getConstructor(String::class.java, Throwable::class.java)
                    .newInstance(
                        "Something unexpected happened.",
                        java.net.UnknownHostException("Unable to resolve host")
                    )
                FakeMode.SAVE_NOTE -> EvaHudResponse(
                    mode = "conversate",
                    boundingBox = null,
                    objectLabel = null,
                    hudTitle = "VOICE NOTE",
                    hudLines = listOf("Buy coffee"),
                    deviceAction = DeviceAction(DeviceActionType.SAVE_NOTE, "Buy coffee"),
                    spokenReply = "Saved your note."
                )
                FakeMode.SUCCESS -> EvaHudResponse(
                    mode = activeMode.apiName,
                    boundingBox = null,
                    objectLabel = "Keyboard",
                    hudTitle = "OPTIC SCAN",
                    hudLines = listOf("Mechanical keyboard detected"),
                    deviceAction = DeviceAction(DeviceActionType.NONE, ""),
                    spokenReply = "That is a mechanical keyboard."
                )
            }
        }

        override suspend fun generateTelepromptScript(
            topic: String,
            config: com.example.ai.AiTuningConfig
        ): Pair<String, String> =
            "Script" to "Generated body for $topic"
    }

    private class FakeWeatherSource : WeatherDataSource {
        override suspend fun fetchWeather(cityQuery: String?, isOnline: Boolean): WeatherOutcome {
            if (!isOnline) return WeatherOutcome.NetworkOffline
            return WeatherOutcome.Success(
                WeatherSnapshot(
                    locationLabel = cityQuery?.uppercase() ?: "TEST CITY",
                    temperatureC = 24.0,
                    apparentTempC = 25.0,
                    windKmh = 10.0,
                    conditionLabel = "CLEAR SKY"
                )
            )
        }
    }
}
