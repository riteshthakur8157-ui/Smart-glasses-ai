package com.example

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.example.ai.ConversationTurn
import com.example.ai.EvaAiRepository
import com.example.ai.EvaModels
import com.example.ai.GeminiDeveloperApiClient
import com.example.ai.ListedGeminiModel
import com.example.ai.NormalizedBoundingBox
import com.example.data.SecureApiKeyStore
import com.example.hardware.AndroidNetworkMonitor
import com.example.hardware.CameraFrameHolder
import com.example.hardware.EvaTtsManager
import com.example.hardware.SpeechWakeWordManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EvaCoreTest {

    @Test
    fun `AndroidManifest declares ACCESS_NETWORK_STATE and NetworkMonitor defaults safely`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        val perms = pkgInfo.requestedPermissions?.toList().orEmpty()
        assertTrue(perms.contains(Manifest.permission.ACCESS_NETWORK_STATE))
        assertTrue(perms.contains(Manifest.permission.INTERNET))
        assertTrue(perms.contains(Manifest.permission.CAMERA))

        val monitor = AndroidNetworkMonitor(context)
        // Must not throw SecurityException and must not return false solely from inconclusive checks
        assertNotNull(monitor.isOnline.value)
    }

    @Test
    fun `CameraFrameHolder compresses to max 768px upright JPEG and detects scene change`() {
        val darkBitmap = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(20, 20, 20))
        }
        val brightBitmap = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(210, 210, 210))
        }

        val frame1 = CameraFrameHolder.encodeBitmapToFrame(darkBitmap, rotationDegrees = 90)
        val frame2 = CameraFrameHolder.encodeBitmapToFrame(darkBitmap, rotationDegrees = 90)
        val frame3 = CameraFrameHolder.encodeBitmapToFrame(brightBitmap, rotationDegrees = 90)
        darkBitmap.recycle()
        brightBitmap.recycle()

        assertNotNull(frame1)
        assertNotNull(frame2)
        assertNotNull(frame3)
        requireNotNull(frame1)
        requireNotNull(frame2)
        requireNotNull(frame3)

        assertEquals(768, frame1.width)
        assertEquals(1024, frame1.height)
        assertTrue(frame1.jpegBytes.isNotEmpty())
        assertEquals(CameraFrameHolder.LUMA_GRID_SIZE * CameraFrameHolder.LUMA_GRID_SIZE, frame1.lumaFingerprint.size)

        val sameDiff = CameraFrameHolder.computeSceneDifference(frame1.lumaFingerprint, frame2.lumaFingerprint)
        val changedDiff = CameraFrameHolder.computeSceneDifference(frame1.lumaFingerprint, frame3.lumaFingerprint)
        assertTrue(sameDiff < 1.0f)
        assertTrue(changedDiff > CameraFrameHolder.SCENE_CHANGE_MAD_THRESHOLD)
    }

    @Test
    fun `FILL_CENTER projection accurately maps cropped portrait camera frame to tall phone preview`() {
        val centerBox = NormalizedBoundingBox(yMin = 0.25f, xMin = 0.4f, yMax = 0.75f, xMax = 0.6f)
        val mapped = CameraFrameHolder.mapBoxToFillCenterPreview(
            box = centerBox,
            frameWidth = 600,
            frameHeight = 800,
            viewWidth = 900f,
            viewHeight = 2000f
        )
        assertEquals(300f, mapped.left, 0.5f)
        assertEquals(600f, mapped.right, 0.5f)
        assertEquals(500f, mapped.top, 0.5f)
        assertEquals(1500f, mapped.bottom, 0.5f)
    }

    @Test
    fun `ListModels selector picks first available gemini flash model supporting generateContent`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = EvaAiRepository(SecureApiKeyStore(context))

        val listed = listOf(
            ListedGeminiModel("gemini-2.5-flash-preview-tts", setOf("generateContent")),
            ListedGeminiModel("gemini-2.0-flash-lite", setOf("embedContent")),
            ListedGeminiModel("gemini-2.0-flash", setOf("generateContent"))
        )
        val picked = repo.pickFirstAvailableGeminiFlash(listed)
        assertEquals("gemini-2.0-flash", picked)

        val withPrimary = listOf(
            ListedGeminiModel(EvaModels.FALLBACK_VISION_MODEL, setOf("generateContent")),
            ListedGeminiModel(EvaModels.PRIMARY_VISION_MODEL, setOf("generateContent"))
        )
        assertEquals(EvaModels.PRIMARY_VISION_MODEL, repo.pickFirstAvailableGeminiFlash(withPrimary))
    }

    @Test
    fun `GeminiDeveloperApiClient builds canonical camelCase payload and decodes PCM TTS audio`() {
        val client = GeminiDeveloperApiClient()
        val history = listOf(
            ConversationTurn("ये क्या है?", "ये एक स्टील की बोतल है।")
        )
        val payload = client.buildVisionRequestPayload(
            systemPrompt = EvaAiRepository.EVA_SYSTEM_PROMPT,
            userPrompt = "और इसके पास क्या रखा है?",
            jpegBytes = byteArrayOf(1, 2, 3, 4),
            history = history,
            temperature = 0.3
        )

        assertTrue(payload.has("systemInstruction"))
        val contents = payload.getJSONArray("contents")
        assertEquals(3, contents.length())
        val lastParts = contents.getJSONObject(2).getJSONArray("parts")
        val inlineData = lastParts.getJSONObject(0).getJSONObject("inlineData")
        assertEquals("image/jpeg", inlineData.getString("mimeType"))
        assertEquals(0.3, payload.getJSONObject("generationConfig").getDouble("temperature"), 0.001)
        assertEquals("application/json", payload.getJSONObject("generationConfig").getString("responseMimeType"))

        val expectedPcm = byteArrayOf(10, 20, 30, 40, 50, 60)
        val b64 = Base64.encodeToString(expectedPcm, Base64.NO_WRAP)
        val ttsJson = """
            {
              "candidates": [{
                "content": {
                  "parts": [{
                    "inlineData": {
                      "mimeType": "audio/L16;codec=pcm;rate=24000",
                      "data": "$b64"
                    }
                  }]
                }
              }]
            }
        """.trimIndent()
        val extracted = client.extractAudioPcmBytes(ttsJson)
        assertTrue(expectedPcm.contentEquals(extracted))
    }

    @Test
    fun `EvaTtsManager splits Hindi and English sentences cleanly and generates alert chime`() {
        val hindi = "ये एक स्टील की पानी की बोतल है। आपके सामने टेबल पर रखी है।"
        val split = EvaTtsManager.splitIntoSentences(hindi)
        assertEquals(2, split.size)
        assertTrue(EvaTtsManager.containsDevanagari(hindi))

        val chime = EvaTtsManager.generateSafetyAlertChimePcm()
        assertTrue(chime.size > 4000)
        assertEquals(0, chime.size % 2)
    }

    @Test
    fun `SpeechWakeWordManager extracts optional Hey Eva wake-word queries cleanly`() {
        assertEquals(
            "ye kya hai",
            SpeechWakeWordManager.extractWakeWordCommand(listOf("Hey Eva ye kya hai"))
        )
        assertEquals(
            "",
            SpeechWakeWordManager.extractWakeWordCommand(listOf("Hey Eva"))
        )
        assertEquals(
            "इस पर क्या लिखा है",
            SpeechWakeWordManager.extractWakeWordCommand(listOf("ईवा इस पर क्या लिखा है"))
        )
        assertNull(
            SpeechWakeWordManager.extractWakeWordCommand(listOf("hello world"))
        )
    }

    @Test
    fun `SecureApiKeyStore saves masks and clears user Gemini API key`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SecureApiKeyStore(context)
        store.clearApiKey()
        assertFalse(store.hasSavedKey.value)

        val saveResult = store.saveApiKey("AIzaSyTestKey1234567890abcdef")
        assertTrue(saveResult.isSuccess)
        assertTrue(store.hasSavedKey.value)
        assertEquals("AIzaSyTestKey1234567890abcdef", store.getApiKey())
        assertTrue(store.maskedPreview.value.orEmpty().contains("••••"))

        store.clearApiKey()
        assertFalse(store.hasSavedKey.value)
        assertNull(store.getApiKey())
    }

    @Test
    fun `PhoneCameraBridge provides fresh frames and separates glasses hardware interfaces`() = kotlinx.coroutines.test.runTest {
        val bridge = com.example.hardware.glasses.PhoneCameraBridge()
        assertTrue(bridge.sourceName.contains("Phone Camera"))
        assertNull(bridge.snapshotLatestFrame())

        val bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        bridge.frameHolder.updateFromBitmap(bitmap)
        bitmap.recycle()

        val freshFrame = bridge.awaitFreshFrame(maxAgeMs = 1000L, timeoutMs = 200L)
        assertNotNull(freshFrame)
        assertEquals(400, freshFrame?.width)
        assertEquals(300, freshFrame?.height)

        bridge.stop()
        assertNull(bridge.snapshotLatestFrame())
    }

    @Test
    fun `GeminiDeveloperApiClient extracts incremental SSE streaming chunks`() {
        val client = GeminiDeveloperApiClient()
        val sseChunk = """
            {
              "candidates": [{
                "content": {
                  "parts": [{ "text": "ये एक किताब है" }]
                }
              }]
            }
        """.trimIndent()

        val text = client.extractTextPart(sseChunk)
        assertEquals("ये एक किताब है", text)
    }
}
