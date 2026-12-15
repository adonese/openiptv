package dev.mohamed.openiptv.playback

import androidx.media3.common.Format
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryPreviewBudgetTest {
    @Test
    fun hardwareHdRemainsEligibleButUhdAlwaysFallsBackToArtwork() {
        assertFalse(previewVideoExceedsBudget(video(1920, 1080), true))
        assertFalse(previewVideoExceedsBudget(video(1080, 1920), true))
        assertTrue(previewVideoExceedsBudget(video(3840, 2160), true))
        assertTrue(previewVideoExceedsBudget(video(3840, 2160), null))
    }

    @Test
    fun softwareDecodingStopsAboveThePreviewResolutionBudget() {
        assertFalse(previewVideoExceedsBudget(video(1280, 720), false))
        assertFalse(previewVideoExceedsBudget(video(720, 1280), false))
        assertTrue(previewVideoExceedsBudget(video(1920, 1080), false))
        assertTrue(previewVideoExceedsBudget(video(1920, 800), false))
    }

    @Test
    fun unknownMetadataWaitsForSelectedFormatAndDecoder() {
        assertFalse(previewVideoExceedsBudget(Format.Builder().build(), null))
        assertFalse(previewVideoExceedsBudget(video(1920, 1080), null))
        assertTrue(previewVideoExceedsBudget(video(3840, Format.NO_VALUE), null))
    }

    private fun video(width: Int, height: Int) = Format.Builder().setWidth(width).setHeight(height).build()
}
