package dev.mohamed.openiptv.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaTrailerTest {
    @Test
    fun theCatalogTrailerKeyReachesTheEntryFromItsMetadata() {
        val movie = MediaEntry("1:movie:a", 1L, "a", ContentType.MOVIE, name = "A",
            metadata = mapOf(MEDIA_TRAILER_METADATA to " dQw4w9WgXcQ "))
        assertEquals("dQw4w9WgXcQ", movie.trailerYouTubeKey)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", youTubeWatchUrl(movie.trailerYouTubeKey!!))
        assertNull(movie.copy(metadata = emptyMap()).trailerYouTubeKey)
    }

    @Test
    fun onlyAnElevenCharacterYouTubeKeyOrWatchLinkIsATrailer() {
        assertEquals("a-B_c1D2e3F", youTubeTrailerKey("a-B_c1D2e3F"))
        assertEquals("dQw4w9WgXcQ", youTubeTrailerKey("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=10"))
        assertEquals("dQw4w9WgXcQ", youTubeTrailerKey("https://m.youtube.com/watch?feature=share&v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", youTubeTrailerKey("https://youtu.be/dQw4w9WgXcQ"))
        for (raw in listOf(null, "", "   ", "dQw4w9WgXc", "dQw4w9WgXcQQ", "dQw4w9WgXc!", "not a key at all",
            "https://www.youtube.com/results?search_query=film", "https://example.com/watch?v=dQw4w9WgXcQ",
            "javascript:alert(1)", "ftp://youtu.be/dQw4w9WgXcQ")) {
            assertNull(raw, youTubeTrailerKey(raw))
        }
    }
}
