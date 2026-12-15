package dev.mohamed.openiptv.recording

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingErrorTest {
    @Test
    fun recordingFailureMessageRedactsCredentialBearingUrls() {
        val message = recordingFailureMessage(
            IllegalStateException(
                "Byte-range response for http://provider.example.test/live/demo/pass/42.ts?token=secret was 64 bytes, expected 128",
            ),
        )

        assertEquals(
            "Byte-range response for http://provider.example.test/live/<redacted>/<redacted>/42.ts?token=<redacted> was 64 bytes, expected 128",
            message,
        )
    }
}
