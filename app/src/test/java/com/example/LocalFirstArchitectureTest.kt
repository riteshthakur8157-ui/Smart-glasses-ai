package com.example

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.ai.AiRouteDestination
import com.example.ai.EvaVoiceCommandParser
import com.example.ai.GeminiDeveloperApiClient
import com.example.ai.LocalFirstAiRouter
import com.example.ai.LocalVoiceCommand
import com.example.ai.NormalizedBoundingBox
import com.example.hardware.DeviceCapabilityInspector
import com.example.hardware.DevicePerformanceTier
import com.example.hardware.SpeechWakeWordManager
import com.example.hardware.ThermalStateLabel
import com.example.vision.LocalVisionEngine
import com.example.vision.ObjectTrackStabilizer
import com.example.vision.RawLocalDetection
import com.example.vision.VisionPsyModelManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalFirstArchitectureTest {

    @Test
    fun deviceCapabilityInspector_detectsRuntimeHardwareAndAdaptsThrottling() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val profile = DeviceCapabilityInspector.inspect(app)

        assertTrue(profile.cpuCores >= 1)
        assertTrue(profile.sdkInt >= 24)
        assertTrue(profile.supportedAbis.isNotEmpty())
        assertTrue(profile.throttlePolicy.objectDetectIntervalMs >= 100L)

        // Thermal critical or power save must throttle aggressively & pause continuous OCR
        val criticalPolicy = DeviceCapabilityInspector.computeThrottlePolicy(
            tier = DevicePerformanceTier.HIGH,
            batteryPercent = 80,
            isPowerSaveMode = false,
            thermalState = ThermalStateLabel.CRITICAL,
            lowMemory = false
        )
        assertTrue(criticalPolicy.shouldPauseContinuousOcr)
        assertTrue(criticalPolicy.objectDetectIntervalMs >= 800L)

        val highPolicy = DeviceCapabilityInspector.computeThrottlePolicy(
            tier = DevicePerformanceTier.HIGH,
            batteryPercent = 90,
            isPowerSaveMode = false,
            thermalState = ThermalStateLabel.NORMAL,
            lowMemory = false
        )
        assertFalse(highPolicy.shouldPauseContinuousOcr)
        assertTrue(highPolicy.objectDetectIntervalMs < criticalPolicy.objectDetectIntervalMs)
    }

    @Test
    fun objectTrackStabilizer_smoothsBoxesRetainsTracksAndCachesDescriptions() {
        val stabilizer = ObjectTrackStabilizer(smoothingAlpha = 0.5f, holdDurationMs = 450L)

        val frame1 = stabilizer.update(
            detections = listOf(
                RawLocalDetection(
                    trackingId = 42,
                    label = "Bottle",
                    confidence = 0.88f,
                    box = NormalizedBoundingBox(yMin = 0.2f, xMin = 0.2f, yMax = 0.6f, xMax = 0.4f)
                )
            ),
            nowMs = 1000L
        )
        assertEquals(1, frame1.size)
        assertEquals(42, frame1[0].trackingId)
        assertEquals("Bottle", frame1[0].label)

        // Cache a local description for trackingId 42
        stabilizer.cacheDescription(42, "Bottle", "Ye steel ki bottle hai.")

        // Frame 2 shifts box slightly; EMA smoothing should interpolate halfway (alpha=0.5)
        val frame2 = stabilizer.update(
            detections = listOf(
                RawLocalDetection(
                    trackingId = 42,
                    label = "Object", // generic label should preserve specific "Bottle" label
                    confidence = 0.85f,
                    box = NormalizedBoundingBox(yMin = 0.3f, xMin = 0.3f, yMax = 0.7f, xMax = 0.5f)
                )
            ),
            nowMs = 1150L
        )
        assertEquals(1, frame2.size)
        assertEquals("Bottle", frame2[0].label)
        assertEquals("Ye steel ki bottle hai.", frame2[0].description)
        assertEquals(0.25f, frame2[0].box!!.yMin, 0.01f)
        assertEquals(0.25f, frame2[0].box!!.xMin, 0.01f)

        // Frame 3 drops detection briefly (within 450ms hold) -> box persists without flicker
        val frame3 = stabilizer.update(detections = emptyList(), nowMs = 1400L)
        assertEquals(1, frame3.size)

        // Frame 4 past holdDurationMs -> expires cleanly
        val frame4 = stabilizer.update(detections = emptyList(), nowMs = 2000L)
        assertTrue(frame4.isEmpty())
    }

    @Test
    fun localFirstAiRouter_keepsEverydayVisionOcrAndCommandsOfflineZeroCloud() {
        // 1. Everyday local device command -> LOCAL_DEVICE_COMMAND (0 Gemini calls)
        val batteryRoute = LocalFirstAiRouter.decideRoute("battery kitni hai", hasCameraFrame = true)
        assertEquals(AiRouteDestination.LOCAL_DEVICE_COMMAND, batteryRoute.destination)
        assertTrue(batteryRoute.localCommand is LocalVoiceCommand.LocalStatusQuery)

        // 2. Reading text -> LOCAL_OCR (0 Gemini calls)
        val ocrRoute = LocalFirstAiRouter.decideRoute("is par kya likha hai", hasCameraFrame = true)
        assertEquals(AiRouteDestination.LOCAL_OCR, ocrRoute.destination)
        assertFalse(ocrRoute.enableGoogleSearch)

        // 3. Everyday object identification -> LOCAL_VISION (0 Gemini calls)
        val visionRouteHi = LocalFirstAiRouter.decideRoute("ye kya hai", hasCameraFrame = true)
        assertEquals(AiRouteDestination.LOCAL_VISION, visionRouteHi.destination)

        val visionRouteEn = LocalFirstAiRouter.decideRoute("what is in front of me", hasCameraFrame = true)
        assertEquals(AiRouteDestination.LOCAL_VISION, visionRouteEn.destination)

        // 4. Internet search / latest price -> CLOUD_GEMINI_SEARCH with Google Search grounding
        val searchRoute = LocalFirstAiRouter.decideRoute(
            "Is car ki latest price internet par search karo",
            hasCameraFrame = true
        )
        assertEquals(AiRouteDestination.CLOUD_GEMINI_SEARCH, searchRoute.destination)
        assertTrue(searchRoute.enableGoogleSearch)

        // 5. Currency / math / complex reasoning -> CLOUD_GEMINI_REASONING
        val currencyRoute = LocalFirstAiRouter.decideRoute("80 yuan kitne rupaye hote hain", hasCameraFrame = false)
        assertEquals(AiRouteDestination.CLOUD_GEMINI_REASONING, currencyRoute.destination)
    }

    @Test
    fun wakeWordMatcher_supportsBothEvaAndAliceInHindiAndEnglish() {
        assertEquals("ye kya hai", SpeechWakeWordManager.extractWakeWordCommand(listOf("Hey Eva ye kya hai")))
        assertEquals("read this", SpeechWakeWordManager.extractWakeWordCommand(listOf("Hey Alice read this")))
        assertEquals("समय क्या हुआ", SpeechWakeWordManager.extractWakeWordCommand(listOf("ईवा समय क्या हुआ")))
        assertEquals("क्या दिख रहा है", SpeechWakeWordManager.extractWakeWordCommand(listOf("एलिस क्या दिख रहा है")))
        assertEquals("", SpeechWakeWordManager.extractWakeWordCommand(listOf("Alice")))
        assertNull(SpeechWakeWordManager.extractWakeWordCommand(listOf("hello world")))
    }

    @Test
    fun sensitiveActions_parseAndRequireExplicitConfirmation() {
        val callCmd = EvaVoiceCommandParser.parseLocalCommand("call 9876543210")
        assertTrue(callCmd is LocalVoiceCommand.RequestCall)
        assertEquals("9876543210", (callCmd as LocalVoiceCommand.RequestCall).target)

        val smsCmd = EvaVoiceCommandParser.parseLocalCommand("send message to Rahul saying I am on my way")
        assertTrue(smsCmd is LocalVoiceCommand.RequestSms)
        assertEquals("Rahul", (smsCmd as LocalVoiceCommand.RequestSms).target)
        assertEquals("I am on my way", smsCmd.message)

        val confirmRouteWithPending = LocalFirstAiRouter.decideRoute("yes", hasCameraFrame = true, hasPendingSensitiveAction = true)
        assertEquals(AiRouteDestination.LOCAL_DEVICE_COMMAND, confirmRouteWithPending.destination)
        assertTrue(confirmRouteWithPending.localCommand is LocalVoiceCommand.ConfirmPendingAction)
    }

    @Test
    fun visionPsyModelManager_verifiesGgufMagicHeaderAndSha256() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val validFile = File(app.cacheDir, "test_valid.gguf")
        val corruptFile = File(app.cacheDir, "test_corrupt.gguf")
        try {
            validFile.writeBytes(byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte(), 3, 0, 0, 0, 1, 2, 3, 4))
            corruptFile.writeBytes("<html>not a model</html>".toByteArray())

            assertTrue(VisionPsyModelManager.verifyGgufMagicHeader(validFile))
            assertFalse(VisionPsyModelManager.verifyGgufMagicHeader(corruptFile))

            val hash = VisionPsyModelManager.computeSha256(validFile)
            assertEquals(64, hash.length)
            assertTrue(VisionPsyModelManager.verifyArtifactIntegrity(validFile, hash))
            assertFalse(VisionPsyModelManager.verifyArtifactIntegrity(validFile, "0".repeat(64)))
        } finally {
            validFile.delete()
            corruptFile.delete()
        }
    }

    @Test
    fun localVisionEngine_analyzesDominantColorAndDarknessAccurately() {
        val blueBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val darkBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            blueBitmap.eraseColor(Color.rgb(20, 60, 220))
            darkBitmap.eraseColor(Color.rgb(4, 4, 4))

            val blueAnalysis = LocalVisionEngine.analyzeRegionColorAndLighting(blueBitmap, null)
            assertEquals("blue", blueAnalysis.dominantColorNameEn)
            assertEquals("neela", blueAnalysis.dominantColorNameHi)
            assertFalse(blueAnalysis.isTooDark)

            val darkAnalysis = LocalVisionEngine.analyzeRegionColorAndLighting(darkBitmap, null)
            assertTrue(darkAnalysis.isTooDark)
            assertEquals("black", darkAnalysis.dominantColorNameEn)
        } finally {
            blueBitmap.recycle()
            darkBitmap.recycle()
        }
    }

    @Test
    fun geminiDeveloperApiClient_buildsGoogleSearchToolAndParsesUsageMetadata() {
        val client = GeminiDeveloperApiClient()
        val payloadWithSearch = client.buildVisionRequestPayload(
            systemPrompt = "Sys",
            userPrompt = "Latest car price",
            jpegBytes = null,
            history = emptyList(),
            temperature = 0.2,
            enableGoogleSearch = true
        )
        assertNotNull(payloadWithSearch.optJSONArray("tools"))
        assertFalse(payloadWithSearch.getJSONObject("generationConfig").has("responseMimeType"))

        val sampleResp = """
            {
              "candidates": [{
                "content": {"parts": [{"text": "Price is 10 lakh."}]},
                "groundingMetadata": {
                  "groundingChunks": [
                    {"web": {"title": "CarDekho", "uri": "https://cardekho.com"}}
                  ]
                }
              }],
              "usageMetadata": {
                "promptTokenCount": 120,
                "candidatesTokenCount": 35,
                "totalTokenCount": 155
              }
            }
        """.trimIndent()

        val usage = client.extractUsageMetadata(sampleResp)
        assertEquals(120L, usage.promptTokens)
        assertEquals(35L, usage.candidateTokens)
        assertEquals(155L, usage.totalTokens)

        val sources = client.extractGroundingSources(sampleResp)
        assertEquals(listOf("CarDekho"), sources)
    }
}
