package com.example

import com.example.ai.EvaAiErrorClassifier
import com.example.ai.EvaApiKeyRejectedException
import com.example.ai.EvaInvalidResponseException
import com.example.ai.EvaLanguage
import com.example.ai.EvaRateLimitException
import com.example.ai.EvaResponseParser
import com.example.ai.NormalizedBoundingBox
import com.example.diagnostics.EvaLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EvaParserAndDiagnosticsTest {

    @Test
    fun `parses valid Eva smart-glasses JSON response with objects and safety alert`() {
        val json = """
            {
              "speech": "ये एक स्टील की पानी की बोतल है, आपके सामने टेबल पर रखी है।",
              "caption": "Steel water bottle on table",
              "objects": [
                { "label": "Water bottle", "box_2d": [150, 250, 750, 550] },
                { "label": "Laptop", "box_2d": [400, 600, 900, 950] }
              ],
              "safety_alert": null
            }
        """.trimIndent()

        val parsed = EvaResponseParser.parseResponse(json)
        assertFalse(parsed.isRecoveredFallback)
        assertEquals("ये एक स्टील की पानी की बोतल है, आपके सामने टेबल पर रखी है।", parsed.speech)
        assertEquals("Steel water bottle on table", parsed.caption)
        assertNull(parsed.safetyAlert)
        assertEquals(2, parsed.objects.size)

        val first = parsed.objects[0]
        assertEquals("Water bottle", first.label)
        assertEquals(0.15f, first.box.yMin, 0.001f)
        assertEquals(0.25f, first.box.xMin, 0.001f)
        assertEquals(0.75f, first.box.yMax, 0.001f)
        assertEquals(0.55f, first.box.xMax, 0.001f)
    }

    @Test
    fun `recovers markdown-fenced JSON and parses safety alert cleanly`() {
        val wrapped = """
            ```json
            {
              "speech": "आगे सीढ़ियाँ हैं, संभल कर चलिए।",
              "caption": "Stairs ahead carefully",
              "objects": [
                { "label": "Stairs", "box_2d": [500, 100, 980, 900] }
              ],
              "safety_alert": "Stairs ahead"
            }
            ```
        """.trimIndent()

        val parsed = EvaResponseParser.parseResponse(wrapped)
        assertTrue(parsed.isRecoveredFallback)
        assertEquals("Stairs ahead", parsed.safetyAlert)
        assertEquals(1, parsed.objects.size)
        assertEquals("Stairs", parsed.objects[0].label)
    }

    @Test(expected = EvaInvalidResponseException::class)
    fun `throws EvaInvalidResponseException on truncated JSON`() {
        EvaResponseParser.parseResponse("{\"speech\": \"hello\", \"objects\": [")
    }

    @Test(expected = EvaInvalidResponseException::class)
    fun `throws EvaInvalidResponseException on blank response`() {
        EvaResponseParser.parseResponse("   ")
    }

    @Test
    fun `sanitizes speech so symbols and markdown never get spoken aloud`() {
        val dirty = "- **Bottle** [100, 200] `steel` {ok}"
        val clean = EvaResponseParser.sanitizeSpeech(dirty)
        assertFalse(clean.contains("*"))
        assertFalse(clean.contains("["))
        assertFalse(clean.contains("{"))
        assertFalse(clean.contains("`"))
        assertTrue(clean.contains("Bottle"))
    }

    @Test
    fun `rejects degenerate bounding boxes`() {
        assertNull(NormalizedBoundingBox.fromBox2d(listOf(100, 100, 100, 100)))
        assertNull(NormalizedBoundingBox.fromBox2d(listOf(Double.NaN, 0.0, 100.0, 100.0)))
        assertNotNull(NormalizedBoundingBox.fromBox2d(listOf(100, 200, 400, 600)))
    }

    @Test
    fun `redacts API keys and tokens in diagnostic logs`() {
        val sample = "error with key=AIzaSyDummySecretValue123456789012345 and token=abc123xyz"
        val redacted = EvaLogger.redact(sample)
        assertFalse(redacted.contains("AIzaSyDummy"))
        assertFalse(redacted.contains("abc123xyz"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun `classifies transient network errors vs rejected API key errors`() {
        assertTrue(EvaAiErrorClassifier.isTransientFailure(SocketTimeoutException("read timed out")))
        assertTrue(EvaAiErrorClassifier.isTransientFailure(UnknownHostException("no internet")))
        assertTrue(EvaAiErrorClassifier.isTransientFailure(EvaRateLimitException()))
        assertTrue(EvaAiErrorClassifier.isTransientFailure(IOException("HTTP 503")))

        val authErr = EvaApiKeyRejectedException(403, "API key not valid")
        assertFalse(EvaAiErrorClassifier.isTransientFailure(authErr))
        assertTrue(EvaAiErrorClassifier.isKeyOrAuthError(authErr))

        val (caption, spoken) = EvaAiErrorClassifier.toFriendlyMessage(authErr, EvaLanguage.ENGLISH)
        assertTrue(caption.contains("API key", ignoreCase = true))
        assertTrue(spoken.contains("API key", ignoreCase = true))
    }
}
