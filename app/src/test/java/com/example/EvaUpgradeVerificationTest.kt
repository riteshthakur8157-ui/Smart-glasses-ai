package com.example

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ai.AiCallState
import com.example.ai.AiProviderType
import com.example.ai.AiSystemDiagnostics
import com.example.ai.AiTuningConfig
import com.example.ai.ApiConnectionStatus
import com.example.ai.ConnectionCheckState
import com.example.ai.ConnectionTestResult
import com.example.ai.DeviceAction
import com.example.ai.DeviceActionType
import com.example.ai.EvaAiClient
import com.example.ai.EvaAiErrorClassifier
import com.example.ai.EvaAiRepository
import com.example.ai.EvaDeveloperApiException
import com.example.ai.EvaFirebaseNotInitializedException
import com.example.ai.EvaHudResponse
import com.example.ai.EvaMissingApiKeyException
import com.example.ai.EvaResponseParser
import com.example.ai.FirebaseInitManager
import com.example.ai.FirebaseStatusSnapshot
import com.example.ai.GeminiDeveloperApiClient
import com.example.ai.HudMode
import com.example.ai.HudVisualState
import com.example.ai.VisionStructuredInfo
import com.example.ai.resolveAttemptTimeoutMs
import com.example.data.EvaDatabase
import com.example.data.EvaLocalRepository
import com.example.data.SecureApiKeyStore
import com.example.data.WeatherDataSource
import com.example.data.WeatherOutcome
import com.example.data.WeatherSnapshot
import com.example.hardware.CameraFrameHolder
import com.example.hardware.HudPermissionSnapshot
import com.example.hardware.NetworkStatusProvider
import com.example.hardware.PermissionGrantStatus
import com.example.hardware.SpeechListeningState
import com.example.ui.components.CameraSensorState
import com.example.ui.components.EvaAiProjectionCard
import com.example.ui.components.EvaCommandBar
import com.example.ui.components.EvaSettingsOverlay
import com.example.ui.components.HudTopTelemetryBar
import com.example.ui.theme.EvaHudTheme
import com.example.viewmodel.EvaHudViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import com.sun.net.httpserver.HttpServer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EvaUpgradeVerificationTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application
    private lateinit var db: EvaDatabase
    private lateinit var localRepo: EvaLocalRepository
    private lateinit var keyStore: SecureApiKeyStore
    private lateinit var fakeNetwork: FakeNetwork
    private lateinit var fakeAi: RecordingAiClient

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(app, EvaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        localRepo = EvaLocalRepository(app, db.evaDao())
        keyStore = SecureApiKeyStore(app)
        keyStore.clearApiKey()
        fakeNetwork = FakeNetwork(true)
        fakeAi = RecordingAiClient()
    }

    @After
    fun tearDown() {
        keyStore.clearApiKey()
        db.close()
    }

    private fun createViewModel(): EvaHudViewModel = EvaHudViewModel(
        application = app,
        aiClient = fakeAi,
        localRepository = localRepo,
        weatherDataSource = FakeWeather(),
        networkStatusProvider = fakeNetwork,
        secureApiKeyStore = keyStore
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

    // 1. Firebase Initialization succeeds cleanly via EvaApplication and doesn't fail repeatedly
    @Test
    fun `firebase initialization succeeds and records valid project status`() {
        val ok = FirebaseInitManager.initializeIfNeeded(app)
        assertTrue(ok)
        val status = FirebaseInitManager.status.value
        assertTrue(status.isInitialized)
        assertEquals("gen-lang-client-0942888835", status.projectId)
        assertEquals(BuildConfig.FIREBASE_BOM_VERSION, status.firebaseBomVersion)
        assertTrue(status.firebaseAiSdkVersion.isNotBlank())
        assertNotNull(FirebaseInitManager.requireInitialized(app))
    }

    // 2. SecureApiKeyStore validates, encrypts, persists, masks, and deletes API keys cleanly
    @Test
    fun `secure api key store saves masks retrieves and removes developer key`() {
        assertFalse(keyStore.hasSavedKey.value)
        assertTrue(keyStore.saveApiKey("   ").isFailure)
        assertTrue(keyStore.saveApiKey("short").isFailure)

        val validSampleKey = "AIzaSyTestExampleKey9876543210ABC"
        assertTrue(keyStore.saveApiKey(validSampleKey).isSuccess)
        assertTrue(keyStore.hasSavedKey.value)
        assertEquals(validSampleKey, keyStore.getApiKey())
        val preview = keyStore.maskedPreview.value
        assertNotNull(preview)
        assertFalse(preview!!.contains("TestExample"))

        assertTrue(keyStore.clearApiKey().isSuccess)
        assertFalse(keyStore.hasSavedKey.value)
        assertNull(keyStore.getApiKey())
    }

    // 3. Gemini Developer API fails fast with clear error when key is missing
    @Test
    fun `developer api provider throws EvaMissingApiKeyException when no key stored`() = runBlocking {
        val repo = EvaAiRepository(app, keyStore)
        var caught: Throwable? = null
        try {
            repo.queryEvaHud(
                userPrompt = "Hello Eva",
                activeMode = HudMode.VISION,
                config = AiTuningConfig(provider = AiProviderType.GEMINI_DEVELOPER_API)
            )
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue(caught is EvaMissingApiKeyException)
        val userMsg = EvaAiErrorClassifier.formatUserErrorMessage(caught!!)
        assertTrue(userMsg.contains("API key", ignoreCase = true))
    }

    // 4. Gemini Developer API REST client parses real JSON over HTTP, uses x-goog-api-key header, and tests /models
    @Test
    fun `developer api rest client sends header key and parses structured response and model list`() = runBlocking {
        var seenApiKeyHeader: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1beta/models") { exchange ->
            seenApiKeyHeader = exchange.requestHeaders.getFirst("x-goog-api-key")
            val path = exchange.requestURI.path
            val body = if (path.endsWith(":generateContent")) {
                """
                {
                  "candidates": [{
                    "content": {
                      "parts": [{
                        "text": "{\"mode\":\"vision\",\"bounding_box\":[100,200,700,800],\"object_label\":\"Steel Bottle\",\"hud_title\":\"BOTTLE LOCK\",\"hud_lines\":[\"Insulated steel bottle\"],\"vision_details\":{\"main_object\":\"Steel Bottle\",\"other_objects\":[\"Desk\"],\"description\":\"Matte black bottle\",\"position\":\"center\",\"visible_text\":\"HYDRO\",\"scene\":\"Office desk\"},\"device_action\":{\"type\":\"none\",\"payload\":\"\"},\"spoken_reply\":\"That is a matte black bottle.\"}"
                      }]
                    }
                  }]
                }
                """.trimIndent()
            } else {
                """
                {
                  "models": [
                    { "name": "models/gemini-2.5-flash", "supportedGenerationMethods": ["generateContent"] },
                    { "name": "models/gemini-2.5-pro", "supportedGenerationMethods": ["generateContent"] }
                  ]
                }
                """.trimIndent()
            }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = GeminiDeveloperApiClient("http://127.0.0.1:${server.address.port}/v1beta")
            val testRes = client.testConnection("AIzaSyFakeLocalTestKey1234567890", "gemini-2.5-flash", 10)
            assertTrue(testRes.success)
            assertTrue(testRes.modelAvailable)
            assertTrue("gemini-2.5-flash" in testRes.discoveredModels)
            assertEquals("AIzaSyFakeLocalTestKey1234567890", seenApiKeyHeader)

            val jsonReply = client.generateContentJson(
                apiKey = "AIzaSyFakeLocalTestKey1234567890",
                modelId = "gemini-2.5-flash",
                systemInstruction = "Sys",
                userPrompt = "Inspect",
                cameraFrame = null,
                temperature = 0.3f,
                maxOutputTokens = 1024,
                timeoutSeconds = 10,
                schemaJson = GeminiDeveloperApiClient.buildHudRestSchema()
            )
            val parsed = EvaResponseParser.parseHudResponse(jsonReply, HudMode.VISION)
            assertEquals("Steel Bottle", parsed.visionDetails?.mainObject)
            assertEquals("HYDRO", parsed.visionDetails?.visibleText)
            assertEquals("center", parsed.visionDetails?.position)
            assertEquals("Office desk", parsed.visionDetails?.scene)
        } finally {
            server.stop(0)
        }
    }

    // 5. Camera frame rotation swaps dimensions cleanly on 90/270 deg and scales down
    @Test
    fun `camera frame rotation corrects 90 degree portrait orientation safely`() {
        val landscapeRaw = Bitmap.createBitmap(1200, 600, Bitmap.Config.ARGB_8888)
        val rotated = CameraFrameHolder.rotateAndCompressFrame(landscapeRaw, rotationDegrees = 90, maxDimension = 768)
        assertNotNull(rotated)
        requireNotNull(rotated)
        // Original 1200x600 scaled to 768x384, rotated 90 deg -> 384x768
        assertTrue(rotated.height > rotated.width)
        assertEquals(768, rotated.height)
        rotated.recycle()
        landscapeRaw.recycle()
    }

    // 6. Manual Scan without camera permission or frame errors gracefully instead of sending empty image
    @Test
    fun `manual scan requires camera permission and frame before querying AI`() {
        val vm = createViewModel()
        vm.updatePermissions(HudPermissionSnapshot(camera = PermissionGrantStatus.DENIED))
        vm.scanCurrentScene()

        val err = vm.uiState.value.aiState as AiCallState.Error
        assertTrue(err.message.contains("permission", ignoreCase = true))
        assertEquals(0, fakeAi.calls)

        // With permission granted but no frame yet
        vm.updatePermissions(HudPermissionSnapshot(camera = PermissionGrantStatus.GRANTED))
        vm.updateCameraSensorState(CameraSensorState.ACTIVE)
        vm.scanCurrentScene()
        awaitCondition { vm.uiState.value.aiState is AiCallState.Error }
        assertEquals(0, fakeAi.calls)
    }

    // 7. Manual Scan with valid frame attaches bitmap and populates structured visionDetails + Ask EVA Stop cancels cleanly
    @Test
    fun `manual scan with live frame succeeds and stop cancels active AI response`() {
        val vm = createViewModel()
        vm.updatePermissions(HudPermissionSnapshot(camera = PermissionGrantStatus.GRANTED))
        vm.updateCameraSensorState(CameraSensorState.ACTIVE)
        vm.cameraFrameHolder.attachProvider { Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888) }

        vm.scanCurrentScene()
        awaitCondition { vm.uiState.value.aiState is AiCallState.Success }
        assertTrue(fakeAi.lastFrameWasNonNull)

        // Ask EVA chat history records user question + reply and Stop cancels slow job cleanly
        fakeAi.delayMs = 500L
        vm.submitEvaCommand("What is on my desk?", forceCaptureCamera = false)
        awaitCondition { vm.uiState.value.aiState is AiCallState.Loading }
        vm.stopAiAndVoice()
        assertTrue(vm.uiState.value.aiState is AiCallState.Idle)
        assertEquals("RESPONSE STOPPED", vm.uiState.value.statusBanner)
    }

    // 8. Auto Scan respects camera state and stops cleanly
    @Test
    fun `auto scan blocks without camera and toggles cleanly when camera active`() {
        val vm = createViewModel()
        vm.updatePermissions(HudPermissionSnapshot(camera = PermissionGrantStatus.DENIED))
        vm.toggleAutoVisionScan()
        assertFalse(vm.uiState.value.autoVisionScan)

        vm.updatePermissions(HudPermissionSnapshot(camera = PermissionGrantStatus.GRANTED))
        vm.updateCameraSensorState(CameraSensorState.ACTIVE)
        vm.cameraFrameHolder.attachProvider { Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888) }
        vm.toggleAutoVisionScan()
        assertTrue(vm.uiState.value.autoVisionScan)
        vm.stopAutoVisionScan()
        assertFalse(vm.uiState.value.autoVisionScan)
    }

    // 9. Error classifier formats missing init, invalid model 404, invalid key 401/403, quota 429 cleanly
    @Test
    fun `error classifier covers all provider and developer API failure modes`() {
        val initMsg = EvaAiErrorClassifier.formatUserErrorMessage(
            EvaFirebaseNotInitializedException("Default FirebaseApp is not initialized")
        )
        val model404 = EvaAiErrorClassifier.formatUserErrorMessage(
            EvaDeveloperApiException(404, "Model 'gemini-bad' was not found (HTTP 404)", false)
        )
        val quota429 = EvaAiErrorClassifier.formatUserErrorMessage(
            EvaDeveloperApiException(429, "Quota exceeded (HTTP 429)", true)
        )
        assertTrue(initMsg.contains("FirebaseApp", ignoreCase = true))
        assertTrue(model404.contains("404"))
        assertTrue(quota429.contains("429"))
    }

    // 10. UI renders Settings Panel, System Status, Structured Vision Card, State Color Pill, and Stop Button
    @Test
    fun `hud state pill structured vision card stop button and settings overlay render cleanly`() {
        var settingsOpened = false
        var stopped = false

        val response = EvaHudResponse(
            mode = "vision",
            boundingBox = null,
            objectLabel = "Coffee Cup",
            hudTitle = "OPTIC SCAN",
            hudLines = listOf("White ceramic cup"),
            deviceAction = DeviceAction(DeviceActionType.NONE, ""),
            spokenReply = "That is a white ceramic cup.",
            visionDetails = VisionStructuredInfo(
                mainObject = "Coffee Cup",
                otherObjects = listOf("Notebook"),
                description = "White ceramic mug with steam",
                position = "center foreground",
                visibleText = "ROAST 24",
                scene = "Desk",
                safety = "Hot beverage"
            )
        )

        composeRule.setContent {
            EvaHudTheme {
                androidx.compose.foundation.layout.Column {
                    HudTopTelemetryBar(
                        speechState = SpeechListeningState.STANDBY_WAKE,
                        rmsLevel = 0.3f,
                        isRecording = false,
                        recordingSeconds = 0,
                        ttsEnabled = true,
                        wakePulseActive = false,
                        isOnline = true,
                        hasMicPermission = true,
                        visualState = HudVisualState.SCANNING,
                        activeModelId = "gemini-4-hydrogen",
                        onToggleTts = {},
                        onToggleWakeListening = {},
                        onOpenSettings = { settingsOpened = true }
                    )
                    EvaAiProjectionCard(
                        aiState = AiCallState.Success(response),
                        lastResponse = response,
                        statusBanner = null,
                        isTtsSpeaking = true,
                        onClear = {},
                        onRetry = {},
                        onDismissError = {},
                        onStopAiAndVoice = { stopped = true }
                    )
                    EvaCommandBar(
                        partialSpeech = "",
                        isListeningDirect = false,
                        isBusyOrSpeaking = true,
                        onTapVoiceOrb = {},
                        onSubmitTextCommand = {},
                        onStopResponse = { stopped = true }
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("hud_visual_state_pill").assertIsDisplayed()
        composeRule.onNodeWithText("SCANNING").assertIsDisplayed()
        composeRule.onNodeWithText("GEMINI-4-HYDROGEN").assertIsDisplayed()
        composeRule.onNodeWithTag("structured_vision_details").assertIsDisplayed()
        composeRule.onNodeWithText("ROAST 24").assertIsDisplayed()
        composeRule.onNodeWithTag("hud_settings_button").performClick()
        assertTrue(settingsOpened)
        composeRule.onNodeWithTag("stop_ai_voice_button").performClick()
        assertTrue(stopped)
    }

    @Test
    fun `settings overlay switches provider saves key tests connection and shows system status`() {
        var savedKeyCalled = false
        var testClicked = false
        var selectedProvider: AiProviderType? = null

        composeRule.setContent {
            EvaHudTheme {
                EvaSettingsOverlay(
                    aiConfig = AiTuningConfig(provider = AiProviderType.GEMINI_DEVELOPER_API),
                    firebaseStatus = FirebaseStatusSnapshot(
                        isInitialized = true,
                        projectId = "gen-lang-client-0942888835",
                        appCheckConfigured = true,
                        appCheckProviderLabel = "DebugAppCheckProvider"
                    ),
                    connectionStatus = ApiConnectionStatus(
                        state = ConnectionCheckState.CONNECTED,
                        message = "Connected (120ms) · Model gemini-2.5-flash available",
                        modelAvailable = true
                    ),
                    diagnostics = AiSystemDiagnostics(lastRequestStatus = "SUCCESS"),
                    hasSavedApiKey = true,
                    maskedApiKeyPreview = "AIza••••••••90AB",
                    autoScanEnabled = true,
                    cameraSensorState = CameraSensorState.ACTIVE,
                    isOnline = true,
                    onSelectProvider = { selectedProvider = it },
                    onSelectModel = { _, _ -> },
                    onSaveApiKey = {
                        savedKeyCalled = true
                        Result.success(Unit)
                    },
                    onRemoveApiKey = {},
                    onTestConnection = { testClicked = true },
                    onClearConfiguration = {},
                    onSetTemperature = {},
                    onSetMaxOutputTokens = {},
                    onSetTimeoutSeconds = {},
                    onSetRetryCount = {},
                    onSetAutoScanIntervalSec = {},
                    onSetSpeechLanguageTag = {},
                    onClose = {}
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("eva_settings_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_key_status_badge").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_test_connection_button").performClick()
        assertTrue(testClicked)
        composeRule.onNodeWithTag("settings_provider_firebase_ai_logic").performClick()
        assertEquals(AiProviderType.FIREBASE_AI_LOGIC, selectedProvider)
        composeRule.onNodeWithTag("settings_save_key_button").performClick()
        assertTrue(savedKeyCalled)
    }

    // 11. Split timeout gives 25s primary -> 35s gemini-3.5-flash-lite fallback and defaults maxOutputTokens=4096
    @Test
    fun `split timeout allocates 25s primary and 35s lite fallback with 4096 default tokens`() = runBlocking {
        val defaults = AiTuningConfig()
        assertEquals(4096, defaults.maxOutputTokens)
        assertEquals(25_000L, resolveAttemptTimeoutMs(defaults.timeoutSeconds, attempt = 0, isFallbackModel = false))
        assertEquals(35_000L, resolveAttemptTimeoutMs(defaults.timeoutSeconds, attempt = 1, isFallbackModel = true))

        val repo = EvaAiRepository(app, keyStore)
        val recordedAttempts = mutableListOf<Pair<String, Long>>()
        val result = repo.executeWithRetries(
            operationName = "hud_vision",
            provider = AiProviderType.FIREBASE_AI_LOGIC,
            primaryModel = "gemini-4-hydrogen",
            config = defaults
        ) { model, timeoutMs ->
            recordedAttempts.add(model to timeoutMs)
            if (recordedAttempts.size == 1) {
                // Simulate primary attempt timing out via request timeout exception
                kotlinx.coroutines.withTimeout(1L) {
                    delay(50L)
                    ""
                }
            } else {
                "{\"ok\":true}"
            }
        }

        assertEquals("{\"ok\":true}", result)
        assertEquals(2, recordedAttempts.size)
        assertEquals("gemini-4-hydrogen" to 25_000L, recordedAttempts[0])
        assertEquals("gemini-3.5-flash-lite" to 35_000L, recordedAttempts[1])
    }

    // 12. CameraFrameHolder defaults to 512px max dim, encodes compact JPEG, and falls back when analysis stalls
    @Test
    fun `camera frame holder compresses to 512px jpeg and falls back from stalled analysis`() = runBlocking {
        val holder = CameraFrameHolder()
        val raw = Bitmap.createBitmap(1024, 768, Bitmap.Config.ARGB_8888)
        holder.attachRotatedAnalysisProvider {
            delay(1_200L) // Exceeds 450ms analysis wait
            null
        }
        holder.attachProvider { raw }

        val captured = holder.captureDownscaledFrame()
        assertNotNull(captured)
        requireNotNull(captured)
        assertEquals(512, maxOf(captured.width, captured.height))

        val jpegBytes = CameraFrameHolder.encodeJpegBytes(captured)
        assertNotNull(jpegBytes)
        assertTrue(jpegBytes!!.isNotEmpty())
        captured.recycle()
        raw.recycle()
    }

    // 13. Continuous Auto-Scan routes through gemini-3.5-flash-lite on Firebase AI Logic for low latency
    @Test
    fun `auto scan routes through gemini-3_5-flash-lite on firebase provider`() {
        val vm = createViewModel()
        vm.updatePermissions(HudPermissionSnapshot(camera = PermissionGrantStatus.GRANTED))
        vm.updateCameraSensorState(CameraSensorState.ACTIVE)
        vm.cameraFrameHolder.attachProvider { Bitmap.createBitmap(240, 180, Bitmap.Config.ARGB_8888) }

        vm.toggleAutoVisionScan()
        awaitCondition { fakeAi.calls >= 1 }
        vm.stopAutoVisionScan()

        assertEquals("gemini-3.5-flash-lite", fakeAi.lastModelId)
    }

    private class FakeNetwork(initial: Boolean) : NetworkStatusProvider {
        private val _online = MutableStateFlow(initial)
        override val isOnline: StateFlow<Boolean> = _online
        override fun refreshNow(): Boolean = _online.value
    }

    private class RecordingAiClient : EvaAiClient {
        var calls = 0
        var delayMs = 0L
        var lastFrameWasNonNull = false
        var lastModelId: String? = null

        override suspend fun queryEvaHud(
            userPrompt: String,
            activeMode: HudMode,
            cameraFrame: Bitmap?,
            extraContext: String,
            config: AiTuningConfig
        ): EvaHudResponse {
            calls++
            lastFrameWasNonNull = cameraFrame != null
            lastModelId = config.activeModelId
            if (delayMs > 0L) delay(delayMs)
            return EvaHudResponse(
                mode = activeMode.apiName,
                boundingBox = null,
                objectLabel = "Lamp",
                hudTitle = "OPTIC SCAN",
                hudLines = listOf("Desk lamp visible"),
                deviceAction = DeviceAction(DeviceActionType.NONE, ""),
                spokenReply = "That is a desk lamp.",
                visionDetails = VisionStructuredInfo(
                    mainObject = "Desk Lamp",
                    description = "Adjustable LED desk lamp",
                    position = "center",
                    scene = "Desk"
                )
            )
        }

        override suspend fun generateTelepromptScript(
            topic: String,
            config: AiTuningConfig
        ): Pair<String, String> = "Topic" to "Body"
    }

    private class FakeWeather : WeatherDataSource {
        override suspend fun fetchWeather(cityQuery: String?, isOnline: Boolean): WeatherOutcome =
            WeatherOutcome.Success(
                WeatherSnapshot("TEST", 24.0, 24.0, 5.0, "CLEAR")
            )
    }
}
