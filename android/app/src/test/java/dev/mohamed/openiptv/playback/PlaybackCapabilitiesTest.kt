package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.domain.PlaybackSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackCapabilitiesTest {
    @Test
    fun seekableLiveWindowAllowsDvrSeekingButNotDurableProgress() {
        val capabilities = playbackSpec(catalogSaysLive = true).classifyPlaybackCapabilities(
            observation(
                isLive = true,
                isDynamic = false,
                isSeekable = true,
                durationMs = TWO_HOURS_MS,
            ),
        )

        assertEquals(PlaybackTimelineKind.LIVE, capabilities.timelineKind)
        assertTrue(capabilities.canSeekWithinSession)
        assertFalse(capabilities.supportsDurableProgress)
        assertFalse(capabilities.correctedLiveCatalogHint)
    }

    @Test
    fun dynamicWindowIsConservativelyTreatedAsLiveEvenWithoutLiveFlag() {
        val capabilities = playbackSpec(catalogSaysLive = false).classifyPlaybackCapabilities(
            observation(
                isLive = false,
                isDynamic = true,
                isSeekable = true,
                durationMs = TWO_HOURS_MS,
            ),
        )

        assertEquals(PlaybackTimelineKind.LIVE, capabilities.timelineKind)
        assertTrue(capabilities.canSeekWithinSession)
        assertFalse(capabilities.supportsDurableProgress)
    }

    @Test
    fun runtimeConfirmedStaticFiniteSeekableMediaSupportsSeekAndResume() {
        val capabilities = playbackSpec(catalogSaysLive = false).classifyPlaybackCapabilities(
            observation(
                isLive = false,
                isDynamic = false,
                isSeekable = true,
                durationMs = TWO_HOURS_MS,
            ),
        )

        assertEquals(PlaybackTimelineKind.STATIC, capabilities.timelineKind)
        assertTrue(capabilities.canSeekWithinSession)
        assertTrue(capabilities.supportsDurableProgress)
        assertFalse(capabilities.correctedLiveCatalogHint)
    }

    @Test
    fun liveCatalogHintCanBeCorrectedByAConfirmedStaticTimeline() {
        val capabilities = playbackSpec(catalogSaysLive = true).classifyPlaybackCapabilities(
            observation(
                isLive = false,
                isDynamic = false,
                isSeekable = true,
                durationMs = TWO_HOURS_MS,
            ),
        )

        assertEquals(PlaybackTimelineKind.STATIC, capabilities.timelineKind)
        assertTrue(capabilities.canSeekWithinSession)
        assertTrue(capabilities.supportsDurableProgress)
        assertTrue(capabilities.correctedLiveCatalogHint)
    }

    @Test
    fun finiteButNonSeekableStaticMediaSupportsNeitherSeekNorResume() {
        val capabilities = playbackSpec(catalogSaysLive = true).classifyPlaybackCapabilities(
            observation(
                isLive = false,
                isDynamic = false,
                isSeekable = false,
                durationMs = TWO_HOURS_MS,
            ),
        )

        assertFalse(capabilities.canSeekWithinSession)
        assertFalse(capabilities.supportsDurableProgress)
        assertFalse(capabilities.correctedLiveCatalogHint)
    }

    @Test
    fun unknownOrInvalidDurationNeverEnablesDurableProgress() {
        val unknownDurations = listOf(null, 0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE)

        unknownDurations.forEach { durationMs ->
            val capabilities = playbackSpec(catalogSaysLive = false).classifyPlaybackCapabilities(
                observation(
                    isLive = false,
                    isDynamic = false,
                    isSeekable = true,
                    durationMs = durationMs,
                ),
            )

            assertTrue("seekability should still follow the runtime window for $durationMs", capabilities.canSeekWithinSession)
            assertFalse("duration $durationMs must not be persisted", capabilities.supportsDurableProgress)
        }
    }

    @Test
    fun catalogHintAloneNeverEnablesCapabilitiesBeforeTimelineExists() {
        listOf(false, true).forEach { catalogSaysLive ->
            val capabilities = playbackSpec(catalogSaysLive).classifyPlaybackCapabilities(
                PlaybackTimelineObservation(
                    hasTimeline = false,
                    isLive = false,
                    isDynamic = false,
                    isSeekable = true,
                    durationMs = TWO_HOURS_MS,
                ),
            )

            assertEquals(PlaybackTimelineKind.UNKNOWN, capabilities.timelineKind)
            assertFalse(capabilities.canSeekWithinSession)
            assertFalse(capabilities.supportsDurableProgress)
            assertFalse(capabilities.correctedLiveCatalogHint)
        }
    }

    private fun playbackSpec(catalogSaysLive: Boolean): PlaybackSpec = PlaybackSpec(
        mediaId = "provider:media:42",
        title = "Playback capability fixture",
        uri = "https://example.invalid/media.m3u8",
        isLive = catalogSaysLive,
    )

    private fun observation(
        isLive: Boolean,
        isDynamic: Boolean,
        isSeekable: Boolean,
        durationMs: Long?,
    ): PlaybackTimelineObservation = PlaybackTimelineObservation(
        hasTimeline = true,
        isLive = isLive,
        isDynamic = isDynamic,
        isSeekable = isSeekable,
        durationMs = durationMs,
    )

    private companion object {
        const val TWO_HOURS_MS = 2 * 60 * 60 * 1_000L
    }
}
