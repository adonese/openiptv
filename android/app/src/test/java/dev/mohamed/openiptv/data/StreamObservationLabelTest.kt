package dev.mohamed.openiptv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamObservationLabelTest {
    @Test fun truncatesUtf8LabelsWithoutSplittingCharacters() {
        assertEquals("abc", "abcdef".safeStreamObservationLabel(3))
        assertEquals("مرح", "مرحبا".safeStreamObservationLabel(7))
        val emoji = "🙂🙂".safeStreamObservationLabel(5)
        assertEquals("🙂", emoji)
        assertTrue(emoji.toByteArray(Charsets.UTF_8).size <= 5)
    }
    @Test fun stripsControlCharactersThatWouldRejectAnEntireSyncBatch() {
        assertEquals("a b c ", "a\nb\rc\u0000".safeStreamObservationLabel(20))
    }
}
