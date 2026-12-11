package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.example.ai.ConversationTurn
import com.example.ai.EvaAiRepository
import com.example.ai.EvaModels
import com.example.ai.GeminiDeveloperApiClient
import com.example.ai.NormalizedBoundingBox
import com.example.data.SecureApiKeyStore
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

        // Rotated 90 deg from 1600x1200 -> 576x768 upright
        assertEquals(576, frame1.width)
        assertEquals(768, frame1.height)
        assertTrue(frame1.jpegBytes.isNotEmpty())
        assertEquals(CameraFrameHolder.LUMA_GRID_SIZE * CameraFrameHolder.LUMA_GRID_SIZE, frame1.lumaFingerprint.size)

        // Identical scene diff is ~0, radically different scene diff is large
        val sameDiff = CameraFrameHolder.computeSceneDifference(frame1.lumaFingerprint, frame2.lumaFingerprint)
        val changedDiff = CameraFrameHolder.computeSceneDifference(frame1.lumaFingerprint, frame3.lumaFingerprint)
        assertTrue(sameDiff < 1.0f)
        assertTrue(changedDiff > CameraFrameHolder.SCENE_CHANGE_MAD_THRESHOLD)
    }

    @Test
    fun `FILL_CENTER projection accurately maps cropped portrait camera frame to tall phone preview`() {
        // Upright 3:4 camera frame (600x800) shown inside a tall 9:20 phone preview (900x2000)
        // scale = max(900/600=1.5, 2000/800=2.5) = 2.5 -> scaledW=1500, scaledH=2000 -> offsetX = -300, offsetY = 0
        val centerBox = NormalizedBoundingBox(yMin = 0.25f, xMin = 0.4f, yMax = 0.75f, xMax = 0.6f)
        val mapped = CameraFrameHolder.mapBoxToFillCenterPreview(
            box = centerBox,
            frameWidth = 600,
            frameHeight = 800,
            viewWidth = 900f,
            viewHeight = 2000f
        )
        // xMin = -300 + 0.4 * 1500 = 300; xMax = -300 + 0.6 * 1500 = 600
        assertEquals(300f, mapped.left, 0.5f)
        assertEquals(600f, mapped.right, 0.5f)
        assertEquals(500f, mapped.top, 0.5f)
        assertEquals(1500f, mapped.bottom, 0.5f)
    }

    @Test
    fun `ListModels selector chooses gemini-2_5-flash primary, flash-lite fallback, and preview-tts`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = EvaAiRepository(SecureApiKeyStore(context))

        val fullSet = setOf(
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash-preview-tts"
        )
        val resolvedFull = repo.selectBestModels(fullSet)
        assertEquals(EvaModels.PRIMARY_VISION_MODEL, resolvedFull.visionPrimary)
        assertEquals(EvaModels.FALLBACK_VISION_MODEL, resolvedFull.visionFallback)
        assertEquals(EvaModels.TTS_MODEL, resolvedFull.ttsModel)

        // When primary is missing, auto-fallback picks flash-lite
        val liteOnly = setOf("gemini-2.5-flash-lite")
        val resolvedLite = repo.selectBestModels(liteOnly)
        assertEquals(EvaModels.FALLBACK_VISION_MODEL, resolvedLite.visionPrimary)
        assertNull(resolvedLite.ttsModel)
    }

    @Test
    fun `GeminiDeveloperApiClient builds multi-turn payload and decodes PCM TTS audio`() {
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

        val contents = payload.getJSONArray("contents")
        // 1 user + 1 model from history + 1 current user turn = 3
        assertEquals(3, contents.length())
        assertEquals(0.3, payload.getJSONObject("generationConfig").getDouble("temperature"), 0.001)
        assertEquals("application/json", payload.getJSONObject("generationConfig").getString("responseMimeType"))

        // Verify TTS inlineData Base64 PCM extraction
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
        assertEquals(0, chime.size % 2) // 16-bit PCM alignment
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
}
