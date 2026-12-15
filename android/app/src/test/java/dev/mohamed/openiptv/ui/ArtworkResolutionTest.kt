package dev.mohamed.openiptv.ui

import org.junit.Assert.*
import org.junit.Test

class ArtworkResolutionTest {
    @Test fun upgradesKnownImageRenditionsAndPreservesSignedAndUnknownUrls() {
        assertEquals("https://image.tmdb.org/t/p/w1280/scene.jpg",
            highResolutionArtworkUrl("https://image.tmdb.org/t/p/w185/scene.jpg", 900))
        assertEquals("https://image.tmdb.org/t/p/w500/poster.jpg",
            highResolutionArtworkUrl("https://image.tmdb.org/t/p/w154/poster.jpg", 334))
        for (url in listOf("https://cdn.example/w96/logo.png", "https://image.tmdb.org/t/p/w185/a.jpg?token=keep",
            "https://image.tmdb.org/t/p/original/a.jpg", "file:/cache/frame.jpg")) {
            assertEquals(url, highResolutionArtworkUrl(url, 1000))
        }
    }
    @Test fun largeBackgroundsUseOriginalWhileTilesKeepSizedRenditions() {
        val source = "https://image.tmdb.org/t/p/w1280/scene.jpg"
        assertEquals(source, highResolutionArtworkUrl(source, 1280))
        for (width in listOf(1281, 1920, 3840)) {
            assertEquals("https://image.tmdb.org/t/p/original/scene.jpg",
                highResolutionArtworkUrl(source, width))
        }
        assertEquals("https://image.tmdb.org/t/p/w780/scene.jpg",
            highResolutionArtworkUrl("https://image.tmdb.org/t/p/w300/scene.jpg", 600))
        for (url in listOf("https://cdn.example/w96/logo.png", "$source?token=keep",
            "$source#keep", "https://image.tmdb.org/t/p/original/scene.jpg")) {
            assertEquals(url, highResolutionArtworkUrl(url, 3840))
        }
    }

    @Test fun detectsActualUpscalingAndAccountsForFittedLogos() {
        assertTrue(artworkNeedsLargerSource(96, 96, 384, 384, false))
        assertFalse(artworkNeedsLargerSource(1280, 720, 711, 400, true))
        assertFalse(artworkNeedsLargerSource(667, 1000, 711, 400, false))
        assertTrue(artworkNeedsLargerSource(185, 104, 711, 400, true))
    }
}
