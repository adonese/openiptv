package dev.mohamed.openiptv.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkFallbackStateTest {
    @Test
    fun blankModelAlwaysShowsFallback() {
        assertTrue(shouldShowArtworkFallback(model = "", loaded = false, failed = false))
        assertTrue(shouldShowArtworkFallback(model = "", loaded = true, failed = false))
    }

    @Test
    fun nonBlankModelShowsFallbackWhileLoading() {
        assertTrue(shouldShowArtworkFallback(model = "https://cdn.example/logo.png", loaded = false, failed = false))
    }

    @Test
    fun nonBlankModelHidesFallbackAfterSuccessfulLoad() {
        assertFalse(shouldShowArtworkFallback(model = "https://cdn.example/logo.png", loaded = true, failed = false))
    }

    @Test
    fun failedModelShowsFallbackEvenIfPreviouslyLoaded() {
        assertTrue(shouldShowArtworkFallback(model = "https://cdn.example/logo.png", loaded = true, failed = true))
    }
}
