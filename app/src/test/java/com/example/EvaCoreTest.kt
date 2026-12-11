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
import com.example.ai.EvaLanguage
import com.example.ai.EvaModels
import com.example.ai.EvaSettings
import com.example.ai.EvaVoiceCommandParser
import com.example.ai.GeminiDeveloperApiClient
import com.example.ai.GeminiLiveVoiceClient
import com.example.ai.ListedGeminiModel
import com.example.ai.LocalStatusType
import com.example.ai.LocalVoiceCommand
import com.example.ai.MediaControlAction
import com.example.ai.NormalizedBoundingBox
import com.example.data.EvaLocalRepository
import com.example.data.EvaMemoryNote
import com.example.data.SecureApiKeyStore
import com.example.hardware.AndroidNetworkMonitor
import com.example.hardware.CameraFrameHolder
import com.example.hardware.EvaMediaCaptureSaver
import com.example.hardware.EvaTtsManager
import com.example.hardware.HudMediaState
import com.example.hardware.HudScreenshotMetadata
import com.example.hardware.OpenMeteoWeatherProvider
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
    fun `AndroidManifest declares required and optional permissions safely`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        val perms = pkgInfo.requestedPermissions?.toList().orEmpty()
        assertTrue(perms.contains(Manifest.permission.ACCESS_NETWORK_STATE))
        assertTrue(perms.contains(Manifest.permission.INTERNET))
        assertTrue(perms.contains(Manifest.permission.CAMERA))
        assertTrue(perms.contains(Manifest.permission.RECORD_AUDIO))
        assertTrue(perms.contains(Manifest.permission.ACCESS_FINE_LOCATION))

        val monitor = AndroidNetworkMonitor(context)
        assertNotNull(monitor.isOnline.value)
        assertTrue(EvaSettings().wakeWordEnabled)
    }

    @Test
    fun `CameraFrameHolder compresses to max 1024px upright JPEG and detects scene change`() {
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
        requireNotNull(frame1)
        requireNotNull(frame2)
        requireNotNull(frame3)

        assertEquals(768, frame1.width)
        assertEquals(1024, frame1.height)
        assertTrue(frame1.jpegBytes.isNotEmpty())

        val sameDiff = CameraFrameHolder.computeSceneDifference(frame1.lumaFingerprint, frame2.lumaFingerprint)
        val changedDiff = CameraFrameHolder.computeSceneDifference(frame1.lumaFingerprint, frame3.lumaFingerprint)
        assertTrue(sameDiff < 1.0f)
        assertTrue(changedDiff > CameraFrameHolder.SCENE_CHANGE_MAD_THRESHOLD)
    }

    @Test
    fun `ListModels dynamic selectors pick latest vision, TTS, and Live native-audio models and reject retired 2_0 exp`() {
        val listed = listOf(
            ListedGeminiModel("gemini-2.0-flash-exp", setOf("generateContent", "bidiGenerateContent")),
            ListedGeminiModel("gemini-2.0-flash", setOf("generateContent")),
            ListedGeminiModel("gemini-2.5-flash-lite", setOf("generateContent")),
            ListedGeminiModel("gemini-2.5-flash", setOf("generateContent")),
            ListedGeminiModel("gemini-3.0-flash", setOf("generateContent")),
            ListedGeminiModel("gemini-2.5-flash-preview-tts", setOf("generateContent")),
            ListedGeminiModel("gemini-2.5-flash-native-audio-preview-09-2025", setOf("bidiGenerateContent"))
        )

        assertEquals("gemini-3.0-flash", EvaModels.pickLatestVisionFlashModel(listed))
        assertEquals("gemini-2.5-flash-preview-tts", EvaModels.pickLatestTtsModel(listed))
        assertEquals("gemini-2.5-flash-native-audio-preview-09-2025", EvaModels.pickLatestLiveAudioModel(listed))

        // If only retired gemini-2.0-flash-exp exists for bidiGenerateContent, return null so fallback triggers cleanly
        val retiredOnly = listOf(
            ListedGeminiModel("gemini-2.0-flash-exp", setOf("bidiGenerateContent"))
        )
        assertNull(EvaModels.pickLatestLiveAudioModel(retiredOnly))
    }

    @Test
    fun `GeminiLiveVoiceClient builds audio-to-audio setup payload with transcription enabled`() {
        val payload = GeminiLiveVoiceClient.buildSetupPayload(
            modelResource = "gemini-2.5-flash-native-audio-preview-09-2025",
            systemPrompt = EvaAiRepository.EVA_LIVE_AUDIO_SYSTEM_PROMPT,
            voiceName = EvaModels.PRIMARY_TTS_VOICE,
            audioOnlyOutput = true
        )
        val setup = payload.getJSONObject("setup")
        assertEquals("models/gemini-2.5-flash-native-audio-preview-09-2025", setup.getString("model"))
        assertTrue(setup.has("inputAudioTranscription"))
        assertTrue(setup.has("outputAudioTranscription"))
        val modalities = setup.getJSONObject("generationConfig").getJSONArray("responseModalities")
        assertEquals(1, modalities.length())
        assertEquals("AUDIO", modalities.getString(0))
    }

    @Test
    fun `EvaVoiceCommandParser matches Hindi English and Hinglish local commands accurately`() {
        assertEquals(
            LocalVoiceCommand.BoxesToggle(false),
            EvaVoiceCommandParser.parseLocalCommand("boxes off")
        )
        assertEquals(
            LocalVoiceCommand.BoxesToggle(true),
            EvaVoiceCommandParser.parseLocalCommand("box dikhao")
        )
        assertEquals(
            LocalVoiceCommand.TakeScreenshot,
            EvaVoiceCommandParser.parseLocalCommand("screenshot lo")
        )
        assertEquals(
            LocalVoiceCommand.TakePhoto,
            EvaVoiceCommandParser.parseLocalCommand("take photo")
        )
        assertEquals(
            LocalVoiceCommand.LocalStatusQuery(LocalStatusType.BATTERY),
            EvaVoiceCommandParser.parseLocalCommand("battery kitni hai")
        )
        assertEquals(
            LocalVoiceCommand.LocalStatusQuery(LocalStatusType.TIME),
            EvaVoiceCommandParser.parseLocalCommand("kitne baje hain")
        )
        assertEquals(
            LocalVoiceCommand.MediaControl(MediaControlAction.VOLUME_UP),
            EvaVoiceCommandParser.parseLocalCommand("awaz badhao")
        )
        assertEquals(
            LocalVoiceCommand.RememberNote("keys are on the top shelf"),
            EvaVoiceCommandParser.parseLocalCommand("ye yaad rakho keys are on the top shelf")
        )
        assertEquals(
            LocalVoiceCommand.RecallNotes,
            EvaVoiceCommandParser.parseLocalCommand("maine kya yaad rakhne ko kaha tha")
        )
        assertEquals(
            LocalVoiceCommand.Navigate("India Gate"),
            EvaVoiceCommandParser.parseLocalCommand("navigate to India Gate")
        )
        assertEquals(
            LocalVoiceCommand.LiveTranslateControl(true, "Chinese", "English"),
            EvaVoiceCommandParser.parseLocalCommand("Chinese to English")
        )
        assertEquals(
            LocalVoiceCommand.LiveTranslateControl(true, "English", "Hindi"),
            EvaVoiceCommandParser.parseLocalCommand("English se Hindi")
        )
        assertEquals(
            LocalVoiceCommand.LiveAudioToggle(true),
            EvaVoiceCommandParser.parseLocalCommand("live audio on")
        )
        // Visual & general Q&A must return null so they route to the single Gemini call
        assertNull(EvaVoiceCommandParser.parseLocalCommand("ye kya hai"))
        assertNull(EvaVoiceCommandParser.parseLocalCommand("80 yuan kitne rupaye hote hain"))
    }

    @Test
    fun `OpenMeteoWeatherProvider parses temperature and WMO condition cleanly`() {
        val sample = """{"current":{"temperature_2m":27.6,"weather_code":2}}"""
        val info = OpenMeteoWeatherProvider.parseOpenMeteoJson(sample)
        assertNotNull(info)
        assertEquals(28, info?.tempC)
        assertEquals("Partly Cloudy", info?.condition)
        assertEquals("28°C Partly Cloudy", info?.hudSummary)
        assertNull(OpenMeteoWeatherProvider.parseOpenMeteoJson("{}"))
    }

    @Test
    fun `HudMediaState hides line when listener unavailable and shows track or No music playing when available`() {
        assertNull(HudMediaState(isListenerAvailable = false).hudDisplayLine())
        assertEquals("No music playing", HudMediaState(isListenerAvailable = true, isPlaying = false).hudDisplayLine())
        assertEquals(
            "♪ Kesariya · Arijit Singh",
            HudMediaState(isListenerAvailable = true, isPlaying = true, trackTitle = "Kesariya", artist = "Arijit Singh").hudDisplayLine()
        )
    }

    @Test
    fun `EvaMediaCaptureSaver composites HUD overlay onto camera bitmap cleanly`() {
        val bmp = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLACK)
        }
        EvaMediaCaptureSaver.renderHudOntoBitmap(
            bitmap = bmp,
            hud = HudScreenshotMetadata(
                clockText = "14:20",
                dateText = "Fri, 11 Dec",
                weatherText = "24°C Clear",
                captionText = "Steel water bottle",
                modeText = "Hinglish → English",
                batteryPercent = 88,
                isOnline = true,
                detectedObjects = emptyList(),
                showBoxes = true
            )
        )
        assertEquals(640, bmp.width)
        assertEquals(480, bmp.height)
        bmp.recycle()
    }

    @Test
    fun `EvaLocalRepository serializes and deserializes local memory notes`() {
        val notes = listOf(
            EvaMemoryNote("Park car at level B2", 1000L),
            EvaMemoryNote("Buy milk", 2000L)
        )
        val encoded = EvaLocalRepository.serializeNotesJson(notes)
        val decoded = EvaLocalRepository.parseNotesJson(encoded)
        assertEquals(2, decoded.size)
        assertEquals("Park car at level B2", decoded[0].text)
        assertEquals("Buy milk", decoded[1].text)
    }

    @Test
    fun `EvaTtsManager generates wake chime, command ack chime, and alert chime`() {
        val wake = EvaTtsManager.generateWakeChimePcm()
        val ack = EvaTtsManager.generateCommandAckChimePcm()
        val alert = EvaTtsManager.generateSafetyAlertChimePcm()
        assertTrue(wake.size > 4000 && wake.size % 2 == 0)
        assertTrue(ack.size > 1000 && ack.size % 2 == 0)
        assertTrue(alert.size > 4000 && alert.size % 2 == 0)
    }

    @Test
    fun `SpeechWakeWordManager extracts Eva wake word across Hindi and English`() {
        assertEquals("ye kya hai", SpeechWakeWordManager.extractWakeWordCommand(listOf("Hey Eva ye kya hai")))
        assertEquals("", SpeechWakeWordManager.extractWakeWordCommand(listOf("Eva")))
        assertEquals("इस पर क्या लिखा है", SpeechWakeWordManager.extractWakeWordCommand(listOf("ईवा इस पर क्या लिखा है")))
        assertEquals("what is this", SpeechWakeWordManager.extractWakeWordCommand(listOf("ok eva what is this")))
        assertNull(SpeechWakeWordManager.extractWakeWordCommand(listOf("hello world")))
    }

    @Test
    fun `GeminiDeveloperApiClient builds canonical camelCase payload and decodes PCM TTS audio`() {
        val client = GeminiDeveloperApiClient()
        val history = listOf(ConversationTurn("ये क्या है?", "ये एक स्टील की बोतल है।"))
        val payload = client.buildVisionRequestPayload(
            systemPrompt = EvaAiRepository.EVA_VOICE_ROUTER_SYSTEM_PROMPT,
            userPrompt = "और इसके पास क्या रखा है?",
            jpegBytes = byteArrayOf(1, 2, 3, 4),
            history = history,
            temperature = 0.25
        )
        assertTrue(payload.has("systemInstruction"))
        val contents = payload.getJSONArray("contents")
        assertEquals(3, contents.length())

        val expectedPcm = byteArrayOf(10, 20, 30, 40, 50, 60)
        val b64 = Base64.encodeToString(expectedPcm, Base64.NO_WRAP)
        val ttsJson = """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/L16;codec=pcm;rate=24000","data":"$b64"}}]}}]}"""
        assertTrue(expectedPcm.contentEquals(client.extractAudioPcmBytes(ttsJson)))
    }

    @Test
    fun `SecureApiKeyStore saves masks and clears user Gemini API key`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SecureApiKeyStore(context)
        store.clearApiKey()
        assertFalse(store.hasSavedKey.value)

        val saveResult = store.saveApiKey("AIzaSyTestKey1234567890abcdef")
        assertTrue(saveResult.isSuccess)
        assertEquals("AIzaSyTestKey1234567890abcdef", store.getApiKey())
        store.clearApiKey()
        assertNull(store.getApiKey())
    }

    @Test
    fun `FILL_CENTER projection accurately maps portrait camera frame to preview`() {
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
}
