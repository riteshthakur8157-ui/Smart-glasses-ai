package com.example

import com.example.ai.EvaAiErrorClassifier
import com.example.ai.EvaApiKeyRejectedException
import com.example.ai.EvaHttpException
import com.example.ai.EvaInvalidResponseException
import com.example.ai.EvaLanguage
import com.example.ai.EvaModelUnavailableException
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
        assertNotNull(first.box)
        val firstBox = first.box!!
        assertEquals(0.15f, firstBox.yMin, 0.001f)
        assertEquals(0.25f, firstBox.xMin, 0.001f)
        assertEquals(0.75f, firstBox.yMax, 0.001f)
        assertEquals(0.55f, firstBox.xMax, 0.001f)
    }

    @Test
    fun `tolerant parser accepts bounding_box, 0-to-1 floats, and skips single malformed object`() {
        val wrapped = """
            ```json
            {
              "speech": "Table par cup aur phone rakha hai.",
              "caption": "Cup and phone on table",
              "objects": [
                { "label": "Broken item", "box_2d": [10, "nan"] },
                { "label": "Coffee Cup", "bounding_box": [0.2, 0.3, 0.6, 0.7] }
              ],
              "safety_alert": null
            }
            ```
        """.trimIndent()

        val parsed = EvaResponseParser.parseResponse(wrapped)
        assertTrue(parsed.isRecoveredFallback)
        assertEquals(2, parsed.objects.size)
        assertEquals("Broken item", parsed.objects[0].label)
        assertNull(parsed.objects[0].box)
        assertEquals("Coffee Cup", parsed.objects[1].label)
        assertNotNull(parsed.objects[1].box)
        val coffeeBox = parsed.objects[1].box!!
        assertEquals(0.2f, coffeeBox.yMin, 0.001f)
        assertEquals(0.3f, coffeeBox.xMin, 0.001f)
        assertEquals(0.6f, coffeeBox.yMax, 0.001f)
        assertEquals(0.7f, coffeeBox.xMax, 0.001f)
    }

    @Test
    fun `parses object descriptions OCR text translation and handles optional missing boxes`() {
        val json = """
            {
              "speech": "यह एक दर्द निवारक गोली का पत्ता है।",
              "caption": "Paracetamol medicine strip",
              "explanation": "Paracetamol 500mg tablets used for pain and fever relief.",
              "ocr_text": "PARACETAMOL IP 500mg EXP 12/28",
              "ocr_translation": "पैरासिटामोल 500 मिलीग्राम, एक्सपायरी दिसम्बर 2028",
              "objects": [
                {
                  "label": "Paracetamol Strip",
                  "box_2d": null,
                  "description": "Blister pack of pain relief tablets",
                  "visible_text": "PARACETAMOL 500mg",
                  "useful_info": "Batch 489, 10 tablets"
                }
              ]
            }
        """.trimIndent()

        val parsed = EvaResponseParser.parseResponse(json)
        assertEquals("यह एक दर्द निवारक गोली का पत्ता है।", parsed.speech)
        assertEquals("Paracetamol medicine strip", parsed.caption)
        assertEquals("PARACETAMOL IP 500mg EXP 12/28", parsed.ocrText)
        assertEquals("पैरासिटामोल 500 मिलीग्राम, एक्सपायरी दिसम्बर 2028", parsed.ocrTranslation)
        assertTrue(parsed.explanation.orEmpty().contains("500mg"))

        assertEquals(1, parsed.objects.size)
        val obj = parsed.objects[0]
        assertEquals("Paracetamol Strip", obj.label)
        assertNull(obj.box) // Bounding box optional!
        assertEquals("Blister pack of pain relief tablets", obj.description)
        assertEquals("PARACETAMOL 500mg", obj.visibleText)
        assertEquals("Batch 489, 10 tablets", obj.usefulInfo)
    }

    @Test
    fun `parses voice intent args and live translate fields from single Gemini JSON call`() {
        val intentJson = """
            {
              "intent": "live_translate",
              "args": {
                "enabled": "true",
                "source_language": "Chinese",
                "target_language": "English"
              },
              "source_text": "你好，请问这个多少钱？",
              "translated_text": "Hello, how much is this?",
              "speech": "Hello, how much is this?",
              "caption": "Hello, how much is this?"
            }
        """.trimIndent()

        val parsed = EvaResponseParser.parseResponse(intentJson)
        assertEquals("live_translate", parsed.intent)
        assertEquals("Chinese", parsed.args["source_language"])
        assertEquals("English", parsed.args["target_language"])
        assertEquals("你好，请问这个多少钱？", parsed.sourceText)
        assertEquals("Hello, how much is this?", parsed.translatedText)
        assertEquals("Hello, how much is this?", parsed.speech)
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
    fun `shows exact real HTTP error messages instead of masking as offline`() {
        val authErr = EvaApiKeyRejectedException(403, "API key not valid")
        val modelErr = EvaModelUnavailableException(404, "gemini-2.5-flash", "Not found")
        val quotaErr = EvaRateLimitException("Quota exceeded")
        val jsonErr = EvaInvalidResponseException("JSON samajh nahi aaya")
        val http500 = EvaHttpException(500, "Backend failure")

        assertEquals("API key galat hai (403)", EvaAiErrorClassifier.toFriendlyMessage(authErr, EvaLanguage.HINGLISH).first)
        assertTrue(EvaAiErrorClassifier.toFriendlyMessage(modelErr, EvaLanguage.HINGLISH).first.contains("404"))
        assertEquals("Quota khatam (429)", EvaAiErrorClassifier.toFriendlyMessage(quotaErr, EvaLanguage.HINGLISH).first)
        assertEquals("JSON samajh nahi aaya", EvaAiErrorClassifier.toFriendlyMessage(jsonErr, EvaLanguage.HINGLISH).first)
        assertTrue(EvaAiErrorClassifier.toFriendlyMessage(http500, EvaLanguage.HINGLISH).first.contains("500"))
        assertTrue(EvaAiErrorClassifier.isTransientFailure(SocketTimeoutException("read timed out")))
        assertTrue(EvaAiErrorClassifier.isTransientFailure(UnknownHostException("no internet")))
        assertTrue(EvaAiErrorClassifier.isTransientFailure(IOException("HTTP 503")))
    }
}
