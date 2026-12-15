package dev.mohamed.openiptv.playback

import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class PlaybackMediaItemsTest {
    @Test
    fun playbackRequestHeadersDropBlankNamesAndValues() {
        assertEquals(
            mapOf(
                "User-Agent" to "IPTV Client",
                "X-Test" to "1",
            ),
            mapOf(
                " User-Agent " to " IPTV Client ",
                "Referer" to "",
                "" to "ignored",
                "X-Test" to "1",
            ).toPlaybackRequestHeaders(),
        )
    }

    @Test
    fun playbackRequestHeadersDropTransportManagedHeaders() {
        assertEquals(
            mapOf(
                "User-Agent" to "IPTV Client",
                "Referer" to "https://example.invalid",
            ),
            mapOf(
                "User-Agent" to "IPTV Client",
                "Range" to "bytes=10-20",
                "Host" to "cdn.example.invalid",
                "Accept-Encoding" to "gzip",
                "Content-Length" to "100",
                "Connection" to "keep-alive",
                "Referer" to "https://example.invalid",
            ).toPlaybackRequestHeaders(),
        )
    }

    @Test
    fun multiviewTileHeadersUseSameSanitizationAsMediaItems() {
        val spec = PlaybackSpec(
            mediaId = "live:1",
            title = "Live",
            uri = "https://example.invalid/live.ts",
            isLive = true,
            headers = mapOf(" User-Agent " to " IPTV Client ", "Referer" to "", "X-Test" to " 1 "),
        )

        assertEquals(
            spec.playbackRequestHeaders(),
            spec.headers.toPlaybackRequestHeaders(),
        )
    }

    @Test
    fun externalPlaybackHeadersUseSameSanitizationAsMediaItems() {
        val spec = PlaybackSpec(
            mediaId = "live:1",
            title = "Live",
            uri = "https://example.invalid/live.ts",
            isLive = true,
            headers = mapOf(
                " User-Agent " to " IPTV Client ",
                "Host" to "cdn.example.invalid",
                "Referer" to "",
                "X-Test" to " 1 ",
            ),
        )

        assertEquals(
            mapOf("User-Agent" to "IPTV Client", "X-Test" to "1"),
            spec.externalPlaybackRequestHeaders(),
        )
    }

    @Test
    fun playbackMediaRequestKeyTracksEffectiveRequestIdentity() {
        val spec = PlaybackSpec(
            mediaId = "live:1",
            title = "Live",
            subtitle = "News",
            uri = "https://example.invalid/live.ts",
            artworkUri = "https://example.invalid/live.png",
            mimeType = "video/mp2t",
            isLive = true,
            headers = mapOf(" User-Agent " to " IPTV Client ", "Referer" to "", "X-Test" to " 1 "),
            playbackAttempt = 7L,
        )

        val key = spec.playbackMediaRequestKey()

        assertEquals("live:1", key.mediaId)
        assertEquals("https://example.invalid/live.ts", key.uri)
        assertEquals("video/mp2t", key.mimeType)
        assertEquals(mapOf("User-Agent" to "IPTV Client", "X-Test" to "1"), key.requestHeaders)
        assertEquals("Live", key.title)
        assertEquals("News", key.subtitle)
        assertEquals("https://example.invalid/live.png", key.artworkUri)
        assertEquals(0L, key.vodStartPositionMs)
        assertEquals(7L, key.playbackAttempt)
    }

    @Test
    fun playbackMediaRequestKeyIgnoresLineupOnlyChanges() {
        val spec = PlaybackSpec(
            mediaId = "live:1",
            title = "Live",
            uri = "https://example.invalid/live.ts",
            isLive = true,
            channelList = emptyList(),
            selectedChannelIndex = 0,
        )
        val enriched = spec.copy(
            channelList = listOf(
                MediaEntry(
                    id = "live:1",
                    providerId = 1L,
                    remoteId = "1",
                    type = ContentType.LIVE,
                    name = "Live",
                ),
            ),
            selectedChannelIndex = 0,
        )

        assertEquals(
            spec.playbackMediaRequestKey(),
            enriched.playbackMediaRequestKey(),
        )
    }

    @Test
    fun playbackMediaRequestKeyTracksVodStartPosition() {
        val spec = PlaybackSpec(
            mediaId = "movie:1",
            title = "Movie",
            uri = "https://example.invalid/movie.mp4",
            isLive = false,
            startPositionMs = -500L,
            playbackAttempt = 3L,
        )

        val key = spec.playbackMediaRequestKey()

        assertEquals(0L, key.vodStartPositionMs)
        assertEquals(3L, key.playbackAttempt)
    }

    @Test
    fun playbackMediaRequestKeySeparatesLiveAndCatchupForSameMediaId() {
        val live = PlaybackSpec(
            mediaId = "1:live:bbc",
            title = "BBC",
            uri = "https://example.invalid/live/bbc.ts",
            isLive = true,
            playbackAttempt = 7L,
        )
        val catchup = live.copy(
            uri = "https://example.invalid/timeshift/bbc/1700000000.ts",
            isLive = false,
            startPositionMs = 45_000L,
        )

        val liveKey = live.playbackMediaRequestKey()
        val catchupKey = catchup.playbackMediaRequestKey()

        assertNotEquals(liveKey, catchupKey)
        assertEquals(45_000L, catchupKey.vodStartPositionMs)
    }

    @Test
    fun liveConfigurationsUseProfileSpecificOffsets() {
        val lowLatency = BufferProfile.LOW_LATENCY.toLiveConfiguration()
        val balanced = BufferProfile.BALANCED.toLiveConfiguration()
        val stable = BufferProfile.STABLE.toLiveConfiguration()

        assertEquals(4_000L, lowLatency.targetOffsetMs)
        assertEquals(15_000L, balanced.targetOffsetMs)
        assertEquals(30_000L, stable.targetOffsetMs)
        assertTrue(lowLatency.targetOffsetMs < balanced.targetOffsetMs)
        assertTrue(balanced.targetOffsetMs < stable.targetOffsetMs)
    }

    @Test
    fun lowLatencyLiveConfigurationsAllowMoreCatchUpThanStableOnes() {
        val lowLatency = BufferProfile.LOW_LATENCY.toLiveConfiguration()
        val stable = BufferProfile.STABLE.toLiveConfiguration()

        assertEquals(2_000L, lowLatency.minOffsetMs)
        assertEquals(10_000L, lowLatency.maxOffsetMs)
        assertEquals(15_000L, stable.minOffsetMs)
        assertEquals(75_000L, stable.maxOffsetMs)
        assertTrue(lowLatency.maxPlaybackSpeed > stable.maxPlaybackSpeed)
        assertTrue(lowLatency.minPlaybackSpeed < stable.minPlaybackSpeed)
    }

    @Test
    fun liveTargetOffsetsFitWithinLoadControlBufferFloors() {
        BufferProfile.entries.forEach { profile ->
            val liveConfiguration = profile.toLiveConfiguration()
            val durations = bufferDurationsMs(profile)

            // At its target offset a live stream is always below the floor, so it keeps loading.
            assertTrue(liveConfiguration.targetOffsetMs <= durations.minBufferMs.toLong())
            assertTrue(liveConfiguration.minOffsetMs <= liveConfiguration.targetOffsetMs)
            assertTrue(liveConfiguration.targetOffsetMs <= liveConfiguration.maxOffsetMs)
            assertTrue(durations.bufferForPlaybackAfterRebufferMs <= liveConfiguration.targetOffsetMs)
            assertTrue(liveConfiguration.maxOffsetMs <= durations.maxBufferMs.toLong())
        }
    }

    @Test
    fun playerBufferDurationsIncreaseWithStabilityProfile() {
        val lowLatency = bufferDurationsMs(BufferProfile.LOW_LATENCY)
        val balanced = bufferDurationsMs(BufferProfile.BALANCED)
        val stable = bufferDurationsMs(BufferProfile.STABLE)

        assertEquals(4_000, lowLatency.minBufferMs)
        assertEquals(18_000, lowLatency.maxBufferMs)
        // Balanced tops the buffer up continuously instead of waiting until it falls to a floor.
        assertEquals(50_000, balanced.minBufferMs)
        assertEquals(50_000, balanced.maxBufferMs)
        assertEquals(30_000, stable.minBufferMs)
        assertEquals(120_000, stable.maxBufferMs)
        assertTrue(lowLatency.maxBufferMs < balanced.maxBufferMs)
        assertTrue(balanced.maxBufferMs < stable.maxBufferMs)
        assertTrue(lowLatency.bufferForPlaybackMs < stable.bufferForPlaybackMs)
        assertTrue(lowLatency.bufferForPlaybackAfterRebufferMs < stable.bufferForPlaybackAfterRebufferMs)
    }

    @Test
    fun multiviewTilesUseLowLatencyBufferingWithCappedMaxBuffer() {
        val fullLowLatency = bufferDurationsMs(BufferProfile.LOW_LATENCY)
        val tileLowLatency = bufferDurationsMs(BufferProfile.LOW_LATENCY, multiviewTile = true)

        assertEquals(fullLowLatency.minBufferMs, tileLowLatency.minBufferMs)
        assertEquals(15_000, tileLowLatency.maxBufferMs)
        assertEquals(fullLowLatency.bufferForPlaybackMs, tileLowLatency.bufferForPlaybackMs)
        assertEquals(fullLowLatency.bufferForPlaybackAfterRebufferMs, tileLowLatency.bufferForPlaybackAfterRebufferMs)
    }

    @Test
    fun multiviewTilesPrioritizeByteCapOverTimeThresholds() {
        val normal = loadControlPolicy(BufferProfile.LOW_LATENCY)
        val tile = loadControlPolicy(BufferProfile.LOW_LATENCY, multiviewTile = true)

        assertTrue(normal.prioritizeTimeOverSizeThresholds)
        assertEquals(null, normal.targetBufferBytes)
        assertEquals(false, tile.prioritizeTimeOverSizeThresholds)
        assertEquals(3 * 1024 * 1024, tile.targetBufferBytes)
    }

    @Test
    fun constrainedStreamingLeavesHeapSpaceOutsideTheSampleBufferForEveryProfile() {
        val normal = loadControlPolicy(BufferProfile.BALANCED)
        assertTrue(normal.prioritizeTimeOverSizeThresholds)
        assertEquals(null, normal.targetBufferBytes)

        // The physical Firestick exhausted its 192 MiB Java heap before the old
        // 256 MiB sample-buffer target could stop the loader.
        for (profile in BufferProfile.entries) {
            for (heapMiB in listOf(64, 128, 192, 256, 384, 512)) {
                val heapBytes = heapMiB * 1024L * 1024
                val constrained = loadControlPolicy(
                    profile,
                    constrainedStreaming = true,
                    maxHeapBytes = heapBytes,
                )
                val target = requireNotNull(constrained.targetBufferBytes)
                assertEquals(false, constrained.prioritizeTimeOverSizeThresholds)
                assertTrue(target <= heapBytes / 4)
                assertTrue(target <= 96 * 1024 * 1024)
                assertEquals(minOf(heapMiB / 4, 96) * 1024 * 1024, target)
            }
        }
    }

    @Test
    fun televisionTileBufferDoesNotExpandToTheMainPlayerHeapBudget() {
        val tile = loadControlPolicy(
            BufferProfile.LOW_LATENCY,
            multiviewTile = true,
            constrainedStreaming = true,
            maxHeapBytes = 192L * 1024 * 1024,
        )
        assertEquals(3 * 1024 * 1024, tile.targetBufferBytes)
        assertEquals(false, tile.prioritizeTimeOverSizeThresholds)
    }

    @Test
    fun televisionDevicesDoNotUseDecoderFallback() {
        assertEquals(false, decoderFallbackEnabled(televisionDevice = true))
        assertEquals(true, decoderFallbackEnabled(televisionDevice = false))
    }

    @Test
    fun televisionTrackConstraintsLimitAdaptiveSelectionsToHd() {
        val tv = videoTrackConstraints(televisionDevice = true)
        val phone = videoTrackConstraints(televisionDevice = false)
        val tile = videoTrackConstraints(televisionDevice = true, multiviewTile = true)

        assertEquals(VideoTrackConstraints(maxWidth = 1920, maxHeight = 1080, maxBitrate = 12_000_000), tv)
        assertEquals(null, phone)
        assertEquals(VideoTrackConstraints(maxWidth = 1280, maxHeight = 720, maxBitrate = 4_000_000), tile)
    }

    @Test
    fun discoveryPreviewAdaptsWithinHdBudgetAndAllowsTheOnlyProviderTrackToExceedCaps() {
        val parameters = discoveryPreviewTrackSelectionParameters(DefaultTrackSelector.Parameters.Builder())

        assertEquals(DISCOVERY_PREVIEW_MAX_WIDTH, parameters.maxVideoWidth)
        assertEquals(DISCOVERY_PREVIEW_MAX_HEIGHT, parameters.maxVideoHeight)
        assertEquals(DISCOVERY_PREVIEW_MAX_BITRATE, parameters.maxVideoBitrate)
        assertTrue(parameters.exceedVideoConstraintsIfNecessary)
        assertFalse(parameters.forceLowestBitrate)
    }

    @Test
    fun discoveryPreviewStaysFocusCapableWhileParkedMuted() {
        assertEquals(
            DiscoveryPreviewAudioPolicy(handleAudioFocus = true, volume = 0f),
            discoveryPreviewAudioPolicy(audible = false),
        )
        assertEquals(
            DiscoveryPreviewAudioPolicy(handleAudioFocus = true, volume = 1f),
            discoveryPreviewAudioPolicy(audible = true),
        )
    }
}
