package com.example

import android.graphics.Bitmap
import com.example.ai.DeviceActionType
import com.example.ai.EvaAiErrorClassifier
import com.example.ai.EvaInvalidResponseException
import com.example.ai.EvaResponseParser
import com.example.ai.HudMode
import com.example.ai.NormalizedBoundingBox
import com.example.diagnostics.EvaLogger
import com.example.hardware.CameraFrameHolder
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.UnknownException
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
    fun `parses valid strict Eva HUD JSON response`() {
        val json = """
            {
              "mode": "vision",
              "bounding_box": [100, 200, 500, 600],
              "object_label": "Espresso Cup",
              "hud_title": "OPTIC SCAN",
              "hud_lines": ["Ceramic espresso cup on desk", "Approx 250ml capacity"],
              "device_action": { "type": "none", "payload": "" },
              "spoken_reply": "That is a ceramic espresso cup."
            }
        """.trimIndent()

        val parsed = EvaResponseParser.parseHudResponse(json)
        assertEquals("vision", parsed.mode)
        assertEquals("Espresso Cup", parsed.objectLabel)
        val bbox = parsed.boundingBox
        assertNotNull(bbox)
        requireNotNull(bbox)
        assertEquals(0.1f, bbox.yMin, 0.001f)
        assertEquals(0.2f, bbox.xMin, 0.001f)
        assertEquals(0.5f, bbox.yMax, 0.001f)
        assertEquals(0.6f, bbox.xMax, 0.001f)
        assertEquals(2, parsed.hudLines.size)
        assertEquals(DeviceActionType.NONE, parsed.deviceAction.type)
    }

    @Test
    fun `recovers markdown-fenced JSON response cleanly`() {
        val wrapped = """
            Here is the HUD output:
            ```json
            {
              "mode": "notes",
              "bounding_box": null,
              "object_label": null,
              "hud_title": "NOTE CAPTURED",
              "hud_lines": ["Buy oat milk at 6 PM"],
              "device_action": { "type": "save_note", "payload": "Buy oat milk at 6 PM" },
              "spoken_reply": "Saved your reminder."
            }
            ```
        """.trimIndent()

        val parsed = EvaResponseParser.parseHudResponse(wrapped, HudMode.CONVERSATE)
        assertTrue(parsed.isRecoveredFallback)
        assertEquals(DeviceActionType.SAVE_NOTE, parsed.deviceAction.type)
        assertEquals("Buy oat milk at 6 PM", parsed.deviceAction.payload)
    }

    @Test(expected = EvaInvalidResponseException::class)
    fun `throws EvaInvalidResponseException on broken empty JSON`() {
        EvaResponseParser.parseHudResponse("{\"mode\": \"vision\", \"hud_lines\": [")
    }

    @Test(expected = EvaInvalidResponseException::class)
    fun `throws EvaInvalidResponseException on blank response`() {
        EvaResponseParser.parseHudResponse("   ")
    }

    @Test
    fun `salvages plain text response without device action`() {
        val parsed = EvaResponseParser.parseHudResponse("Coffee mug detected on table.", HudMode.VISION)
        assertTrue(parsed.isRecoveredFallback)
        assertEquals(DeviceActionType.NONE, parsed.deviceAction.type)
        assertEquals("Coffee mug detected on table.", parsed.hudLines.first())
    }

    @Test
    fun `rejects degenerate bounding boxes`() {
        assertNull(NormalizedBoundingBox.fromRawCoordinates(listOf(10.0, 10.0, 10.0, 10.0)))
        assertNull(NormalizedBoundingBox.fromRawCoordinates(listOf(Double.NaN, 0.0, 100.0, 100.0)))
    }

    @Test
    fun `redacts API keys and bearer tokens in diagnostic logs`() {
        val sample = "error with key=AIzaSyDummySecretValue123456789012345 and token=abc123xyz"
        val redacted = EvaLogger.redact(sample)
        assertTrue(!redacted.contains("AIzaSyDummy"))
        assertTrue(!redacted.contains("abc123xyz"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    private fun makeUnknownException(cause: Throwable): Throwable =
        UnknownException::class.java
            .getConstructor(String::class.java, Throwable::class.java)
            .newInstance("Something unexpected happened.", cause)

    private fun makeServerException(message: String, cause: Throwable? = null): Throwable =
        ServerException::class.java
            .getConstructor(String::class.java, Throwable::class.java)
            .newInstance(message, cause)

    @Test
    fun `treats UnknownException wrapping IOException or SocketTimeoutException as transient`() {
        val wrappedTimeout = makeUnknownException(SocketTimeoutException("read timed out"))
        val wrappedIo = makeUnknownException(IOException("Connection reset by peer"))
        val wrappedHost = makeUnknownException(UnknownHostException("firebasevertexai.googleapis.com"))
        val server503 = makeServerException("503 Service Unavailable")

        assertTrue(EvaAiErrorClassifier.isTransientAiFailure(wrappedTimeout))
        assertTrue(EvaAiErrorClassifier.isTransientAiFailure(wrappedIo))
        assertTrue(EvaAiErrorClassifier.isTransientAiFailure(wrappedHost))
        assertTrue(EvaAiErrorClassifier.isTransientAiFailure(server503))
    }

    @Test
    fun `does not treat non-transient config or App Check errors wrapped in UnknownException as transient`() {
        val wrappedAppCheck = makeUnknownException(makeServerException("HTTP 403 App Check token invalid"))
        val wrappedIllegalState = makeUnknownException(IllegalStateException("Unsupported state"))

        assertFalse(EvaAiErrorClassifier.isTransientAiFailure(wrappedAppCheck))
        assertFalse(EvaAiErrorClassifier.isTransientAiFailure(wrappedIllegalState))
    }

    @Test
    fun `formats UnknownException root causes into actionable user error messages`() {
        val timeoutMsg = EvaAiErrorClassifier.formatUserErrorMessage(
            makeUnknownException(SocketTimeoutException("read timed out"))
        )
        val dnsMsg = EvaAiErrorClassifier.formatUserErrorMessage(
            makeUnknownException(UnknownHostException("unreachable"))
        )
        val ioMsg = EvaAiErrorClassifier.formatUserErrorMessage(
            makeUnknownException(IOException("stream reset"))
        )

        assertTrue(timeoutMsg.contains("timed out", ignoreCase = true))
        assertTrue(dnsMsg.contains("connectivity", ignoreCase = true))
        assertTrue(ioMsg.contains("IOException"))
    }

    @Test
    fun `logger summary exposes root causeType and redacted causeMsg for UnknownException`() {
        val err = makeUnknownException(
            IOException("key=AIzaSyDummySecretValue123456789012345 stream reset")
        )
        val summary = EvaLogger.formatThrowableSummary(err)
        assertTrue(summary.contains("errType=UnknownException"))
        assertTrue(summary.contains("causeType=IOException"))
        assertTrue(summary.contains("[REDACTED]"))
        assertFalse(summary.contains("AIzaSyDummy"))
    }

    @Test
    fun `camera frame holder converts and downscales to ARGB_8888 and guards recycled bitmaps`() {
        val large = Bitmap.createBitmap(1600, 800, Bitmap.Config.RGB_565)
        val processed = CameraFrameHolder.toCompressibleSoftwareFrame(large, maxDimension = 768)
        assertNotNull(processed)
        requireNotNull(processed)
        assertEquals(Bitmap.Config.ARGB_8888, processed.config)
        assertEquals(768, maxOf(processed.width, processed.height))
        processed.recycle()

        large.recycle()
        assertNull(CameraFrameHolder.toCompressibleSoftwareFrame(large, maxDimension = 768))
    }
}
