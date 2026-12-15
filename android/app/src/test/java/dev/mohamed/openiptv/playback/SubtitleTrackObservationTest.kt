package dev.mohamed.openiptv.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTrackObservationTest {
    @Test
    fun supportedTextTracksProduceNormalizedDistinctLanguages() {
        val result = selectableSubtitleTracks(
            listOf(
                true to "eng",
                true to "AR_sa",
                true to "en-US",
                true to "und",
                false to "fra",
            ),
        )

        assertEquals(4, result?.trackCount)
        assertEquals(setOf("ar", "en"), result?.languages)
    }

    @Test
    fun noSupportedTextTracksRemainUnknown() {
        assertNull(selectableSubtitleTracks(emptyList()))
        assertNull(selectableSubtitleTracks(listOf(false to "en")))
    }

    @Test
    fun supportedTrackWithoutLanguageStillVerifiesSelectability() {
        val result = selectableSubtitleTracks(listOf(true to null, true to "zxx"))

        assertEquals(2, result?.trackCount)
        assertTrue(result?.languages.orEmpty().isEmpty())
    }
}
