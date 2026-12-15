package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.playback.LiveStreamRecoveryException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackErrorUiTextTest {
    @Test
    fun serviceConnectionFailureOffersReconnectionWithoutBlamingTheProvider() {
        val text = playbackErrorUiText(
            "ERROR_CODE_UNSPECIFIED",
            "Connection to private-service failed",
            PlayerControllerConnectionException(IllegalStateException("token=fixture-secret")),
        )
        assertEquals("Player connection failed", text.title)
        assertTrue(text.guidance.startsWith("Retry to reconnect"))
        assertFalse(text.toString().contains("fixture-secret"))
        assertFalse(text.toString().contains("private-service"))
    }

    @Test
    fun exhaustedLiveRecoveryOffersAnExplicitRetry() {
        val text = playbackErrorUiText("ERROR_CODE_UNSPECIFIED", null, LiveStreamRecoveryException())
        assertEquals("Live stream stopped responding", text.title)
        assertEquals("Retry or choose another channel.", text.guidance)
    }

    @Test
    fun http458ExplainsTheStreamLimitInPlainWords() {
        val text = playbackErrorUiText(
            errorCodeName = "ERROR_CODE_IO_BAD_HTTP_STATUS",
            message = "Source error: Response code: 458",
            cause = null,
        )

        assertEquals("Too many streams at once", text.title)
        assertTrue(text.message.contains("streams at a time"))
        assertTrue(text.guidance.contains("Stop watching on other devices"))
        assertEquals("HTTP 458", text.detail)
        assertPlain(text)
    }

    @Test
    fun httpErrorsKeepTheStatusOutOfTheMessage() {
        val text = playbackErrorUiText(
            errorCodeName = "ERROR_CODE_IO_BAD_HTTP_STATUS",
            message = "Source error: HTTP 403 for https://user:secret@example.test/live/1.ts",
            cause = null,
        )

        assertEquals("This stream isn't available", text.title)
        assertEquals("The provider didn't send it.", text.message)
        assertEquals("HTTP 403", text.detail)
        assertFalse(text.toString().contains("secret"))
        assertFalse(text.toString().contains("example.test"))
        assertPlain(text)
    }

    @Test
    fun serverAndMissingStreamFailuresSayWhatHappened() {
        val unavailable = playbackErrorUiText("ERROR_CODE_IO_BAD_HTTP_STATUS", "Response code: 503", null)
        assertEquals("The provider isn't responding", unavailable.title)
        assertEquals("HTTP 503", unavailable.detail)
        assertPlain(unavailable)

        val gone = playbackErrorUiText("ERROR_CODE_IO_BAD_HTTP_STATUS", "Response code: 404", null)
        assertEquals("This stream is gone", gone.title)
        assertPlain(gone)

        val unknown = playbackErrorUiText("ERROR_CODE_UNSPECIFIED", "Source error", null)
        assertPlain(unknown)
        assertEquals("", unknown.detail)
    }

    private fun assertPlain(text: PlaybackErrorUiText) {
        listOf(text.title, text.message, text.guidance).forEach { line ->
            assertFalse(line, line.contains("HTTP"))
            assertFalse(line, line.contains("header", ignoreCase = true))
        }
    }

    @Test
    fun decoderErrorUsesFriendlyDeviceGuidance() {
        val text = playbackErrorUiText(
            errorCodeName = "ERROR_CODE_DECODING_FAILED",
            message = "Decoder failed",
            cause = null,
        )

        assertEquals("This stream format isn't supported", text.title)
        assertEquals("This device could not decode the stream's video or audio format.", text.message)
        assertTrue(text.guidance.contains("external player"))
        assertTrue(text.guidance.contains("another copy"))
    }
}
