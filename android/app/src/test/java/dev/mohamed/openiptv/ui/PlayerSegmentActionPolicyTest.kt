package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaSegment
import dev.mohamed.openiptv.domain.MediaSegmentType
import dev.mohamed.openiptv.domain.PlaybackSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSegmentActionPolicyTest {
    @Test
    fun introEntryIsInclusiveAndExitIsExclusive() {
        val intro = segment(MediaSegmentType.INTRO, startMs = 10_000L, endMs = 70_000L)

        assertNull(playerSegmentActionAt(listOf(intro), 9_999L, hasNextEpisode = true))
        val action = playerSegmentActionAt(listOf(intro), 10_000L, hasNextEpisode = true)
        assertEquals(PlayerSegmentActionKind.SKIP_INTRO, action?.kind)
        assertEquals("Skip intro", action?.label)
        assertEquals(70_000L, action?.segment?.endMs)
        assertNull(playerSegmentActionAt(listOf(intro), 70_000L, hasNextEpisode = true))
    }

    @Test
    fun recapMapsToItsOwnSkipAction() {
        val action = playerSegmentActionAt(
            listOf(segment(MediaSegmentType.RECAP, 0L, 25_000L)),
            positionMs = 12_000L,
            hasNextEpisode = true,
        )

        assertEquals(PlayerSegmentActionKind.SKIP_RECAP, action?.kind)
        assertEquals("Skip recap", action?.label)
        assertEquals(25_000L, action?.segment?.endMs)
    }

    @Test
    fun outroAndCreditsExposeOnlyOneNextEpisodeActionWhenAQueueTargetExists() {
        val segments = listOf(
            segment(MediaSegmentType.OUTRO, 2_400_000L, 2_460_000L),
            segment(MediaSegmentType.CREDITS, 2_430_000L, 2_500_000L),
        )

        val action = playerSegmentActionAt(segments, 2_440_000L, hasNextEpisode = true)
        assertEquals(PlayerSegmentActionKind.NEXT_EPISODE, action?.kind)
        assertEquals("Next episode", action?.label)
        assertEquals(PlayerSegmentActionKind.NEXT_EPISODE.name, action?.stableKey)
        assertNull(playerSegmentActionAt(segments, 2_440_000L, hasNextEpisode = false))
        assertNull(playerSegmentActionAt(segments, 2_500_000L, hasNextEpisode = true))
    }

    @Test
    fun anEndedEpisodeWithANextOneKeepsOfferingIt() {
        // No credits markers at all: the end alone offers Next Episode, instead of OK replaying.
        val action = playerSegmentActionAt(emptyList(), 2_500_000L, hasNextEpisode = true, ended = true)
        assertEquals(PlayerSegmentActionKind.NEXT_EPISODE, action?.kind)
        assertEquals(PlayerSegmentActionKind.NEXT_EPISODE.name, action?.stableKey)
        assertNull(playerSegmentActionAt(emptyList(), 2_500_000L, hasNextEpisode = false, ended = true))
    }

    @Test
    fun previewCommercialAndMalformedRangesNeverCreatePlayerActions() {
        val segments = listOf(
            segment(MediaSegmentType.PREVIEW, 0L, 10_000L),
            segment(MediaSegmentType.COMMERCIAL, 0L, 10_000L),
            segment(MediaSegmentType.INTRO, -1L, 10_000L),
            segment(MediaSegmentType.RECAP, 5_000L, 5_000L),
        )

        assertNull(playerSegmentActionAt(segments, 0L, hasNextEpisode = true))
    }

    @Test
    fun skipTakesPriorityIfNormalizedRegionsOverlap() {
        val action = playerSegmentActionAt(
            listOf(
                segment(MediaSegmentType.CREDITS, 0L, 30_000L),
                segment(MediaSegmentType.INTRO, 0L, 20_000L),
            ),
            positionMs = 5_000L,
            hasNextEpisode = true,
        )

        assertEquals(PlayerSegmentActionKind.SKIP_INTRO, action?.kind)
    }

    @Test
    fun playbackQueueDeterminesWhetherNextEpisodeIsActionable() {
        val first = episode("episode-1")
        val second = episode("episode-2")

        assertTrue(
            PlaybackSpec(
                mediaId = first.id,
                title = first.name,
                uri = first.streamUrl,
                episodeQueue = listOf(first, second),
                selectedEpisodeIndex = 0,
            ).hasNextEpisode(),
        )
    }

    @Test
    fun startingManualNextEpisodeCompletesTheCurrentEpisodeAtFullDuration() {
        val completion = nextEpisodeCompletion(
            nextEpisodeStarted = true,
            progressMediaId = "episode-current",
            currentProgress = PlaybackProgressSnapshot(positionMs = 2_440_000L, durationMs = 2_500_000L),
        )

        assertEquals(
            NextEpisodeCompletion(
                mediaId = "episode-current",
                progress = PlaybackProgressSnapshot(positionMs = 2_500_000L, durationMs = 2_500_000L),
            ),
            completion,
        )
        assertNull(
            nextEpisodeCompletion(
                nextEpisodeStarted = false,
                progressMediaId = "episode-current",
                currentProgress = PlaybackProgressSnapshot(positionMs = 2_440_000L, durationMs = 2_500_000L),
            ),
        )
        assertNull(
            nextEpisodeCompletion(
                nextEpisodeStarted = true,
                progressMediaId = null,
                currentProgress = PlaybackProgressSnapshot(positionMs = 2_440_000L, durationMs = 2_500_000L),
            ),
        )
    }

    @Test
    fun skipIntroSitsJustAboveTheControlsAndLowWhenTheyHide() {
        // Above the timeline as measured (a rating row makes the band taller), never inside it.
        assertEquals(122.dp, playerSegmentActionBottomInset(controlsVisible = true, controlsContentHeight = 106.dp))
        assertEquals(230.dp, playerSegmentActionBottomInset(controlsVisible = true, controlsContentHeight = 214.dp))
        assertEquals(122.dp, playerSegmentActionBottomInset(controlsVisible = true, controlsContentHeight = 0.dp))
        assertEquals(46.dp, playerSegmentActionBottomInset(controlsVisible = false, controlsContentHeight = 106.dp))
    }

    @Test
    fun subtitlesRiseAboveTheControlsAndSkipIntroOnlyWhileTheyShow() {
        assertEquals(0.dp, playerSubtitleBottomLift(controlsContentHeight = null, segmentActionInset = null))
        assertEquals(122.dp, playerSubtitleBottomLift(controlsContentHeight = 106.dp, segmentActionInset = null))
        // Skip Intro low in the corner (46 dp, 52 dp tall) keeps a recap's subtitles above it.
        assertEquals(106.dp, playerSubtitleBottomLift(controlsContentHeight = null, segmentActionInset = 46.dp))
        // With both, the higher of the two: above Skip Intro, which sits over the timeline.
        assertEquals(182.dp, playerSubtitleBottomLift(controlsContentHeight = 106.dp, segmentActionInset = 122.dp))
        // Not measured yet: no lift from the controls.
        assertEquals(0.dp, playerSubtitleBottomLift(controlsContentHeight = 0.dp, segmentActionInset = null))
    }

    @Test
    fun theLiftBecomesMedia3PaddingNeverLowerThanItsDefault() {
        assertEquals(.08f, subtitleBottomPaddingFraction(liftPx = 0, heightPx = 1080), 0.0001f)
        assertEquals(.25f, subtitleBottomPaddingFraction(liftPx = 270, heightPx = 1080), 0.0001f)
        assertEquals(.5f, subtitleBottomPaddingFraction(liftPx = 900, heightPx = 1080), 0.0001f)
        assertEquals(.08f, subtitleBottomPaddingFraction(liftPx = 270, heightPx = 0), 0.0001f)
    }

    @Test
    fun upOrDownOnSkipIntroEntersTheControlsOnceLeftAndRightSeek() {
        assertTrue(skipActionKeyEntersControls(KeyEvent.KEYCODE_DPAD_UP, repeatCount = 0))
        assertTrue(skipActionKeyEntersControls(KeyEvent.KEYCODE_DPAD_DOWN, repeatCount = 0))
        assertFalse("A held key does not keep re-entering", skipActionKeyEntersControls(KeyEvent.KEYCODE_DPAD_DOWN, repeatCount = 2))
        assertFalse(skipActionKeyEntersControls(KeyEvent.KEYCODE_DPAD_LEFT, repeatCount = 0))
        assertFalse(skipActionKeyEntersControls(KeyEvent.KEYCODE_DPAD_RIGHT, repeatCount = 0))
    }

    private fun segment(type: MediaSegmentType, startMs: Long, endMs: Long) = MediaSegment(
        type = type,
        startMs = startMs,
        endMs = endMs,
        source = "NORMALIZED_TEST",
    )

    private fun episode(id: String) = Episode(
        id = id,
        providerId = 1L,
        seriesRemoteId = "series",
        seasonNumber = 1,
        episodeNumber = id.takeLast(1).toInt(),
        name = id,
        streamUrl = "https://example.invalid/$id.mp4",
    )
}
