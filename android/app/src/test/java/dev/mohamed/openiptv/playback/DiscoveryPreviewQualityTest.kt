package dev.mohamed.openiptv.playback

import androidx.media3.common.Format
import dev.mohamed.openiptv.domain.MEDIA3_MANIFEST_SOURCE
import dev.mohamed.openiptv.domain.PlaybackSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryPreviewQualityTest {
    @Test
    fun unknownDimensionsAndNonFiniteFrameRatesNeverInventQuality() {
        assertNull(PreviewVideoQuality.from(-1, -1))
        assertNull(PreviewVideoQuality.from(1920, 0))
        assertNull(PreviewVideoQuality.from(100_000, 1080))
        assertEquals("Stream · 1080p", PreviewVideoQuality.from(1920, 1080, Float.NaN, -1)?.label)
        assertEquals("Stream · 1080p", PreviewVideoQuality.from(1920, 1080, Float.POSITIVE_INFINITY, 0)?.label)
    }

    @Test
    fun readoutUsesTheCurrentRenditionIncludingFractionalFrameRate() {
        assertEquals("Stream · 2160p · 4K · 59.94 fps · 12.5 Mbps",
            PreviewVideoQuality.from(3840, 2160, 59.94f, 12_500_000)?.label)
        assertEquals("Stream · 720p · 25 fps · 1.5 Mbps",
            PreviewVideoQuality.from(1280, 720, 25f, 1_500_000)?.label)
    }

    @Test
    fun onlyTheRenderedActiveMediaCanPublishQuality() {
        val descriptor = descriptor(PreviewSource.LIVE)
        val active = DiscoveryPreviewState.Playing(2, descriptor)
        assertTrue(active.acceptsQualityObservation(2, "preview:channel"))
        assertFalse(active.acceptsQualityObservation(1, "preview:channel"))
        assertFalse(active.acceptsQualityObservation(2, "preview:previous-channel"))
        assertFalse(active.acceptsQualityObservation(2, null))
        assertFalse(DiscoveryPreviewState.Loading(2, descriptor).acceptsQualityObservation(2, "preview:channel"))
        assertFalse(DiscoveryPreviewState.Finished(descriptor).acceptsQualityObservation(2, "preview:channel"))
        assertFalse(DiscoveryPreviewState.Idle.acceptsQualityObservation(2, "preview:channel"))
    }

    @Test
    fun samplesKeepTheCatalogIdentityWhileDedicatedTrailersStayIsolated() {
        val spec = PlaybackSpec("preview:channel", "Channel", uri = "https://example.test/video", videoObservationServerMediaId = "remote-channel")
        for (source in listOf(PreviewSource.LIVE, PreviewSource.RESUME_SAMPLE, PreviewSource.DISCOVERY_SAMPLE)) {
            val observation = requireNotNull(descriptor(source).qualityObservationSpec(spec))
            assertEquals("channel", observation.mediaId)
            assertEquals(spec.uri, observation.uri)
            assertEquals("remote-channel", observation.videoObservationServerMediaId)
        }
        assertNull(descriptor(PreviewSource.DEDICATED).qualityObservationSpec(spec))
        assertNull(descriptor(PreviewSource.LIVE).qualityObservationSpec(spec.copy(mediaId = "preview:other")))
    }

    @Test
    fun advertised4kIsIndependentOfTheLowPreviewRendition() {
        val low = Format.Builder().setWidth(640).setHeight(360).setAverageBitrate(400_000).build()
        val high = Format.Builder().setWidth(3840).setHeight(2160).setAverageBitrate(12_000_000).build()
        val ordered = listOf(high, low).sortedWith(previewHlsFormatOrder)
        assertEquals(listOf(low, high), ordered)
        val quality = requireNotNull(advertisedPreviewQuality(ordered))
        assertEquals(2160, quality.height)
        assertEquals(MEDIA3_MANIFEST_SOURCE, quality.source)
        assertEquals("Available up to · 2160p · 4K · 12 Mbps", quality.label)
        assertNull(advertisedPreviewQuality(listOf(low, Format.Builder().build())))
        assertNull(advertisedPreviewQuality(emptyList()))
    }

    private fun descriptor(source: PreviewSource) = PreviewDescriptor(
        key = "key", mediaId = "channel", providerId = 1, title = "Channel",
        uri = "https://example.test/video", headers = emptyMap(), isLive = true,
        startPositionMs = 0, source = source,
    )
}
