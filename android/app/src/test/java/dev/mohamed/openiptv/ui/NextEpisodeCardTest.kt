package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaSegment
import dev.mohamed.openiptv.domain.MediaSegmentType
import dev.mohamed.openiptv.domain.PlaybackSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NextEpisodeCardTest {
    private val duration = 50 * 60_000L

    @Test
    fun withoutMarkersTheCardComesTwentySecondsBeforeTheEnd() {
        assertEquals(duration - 20_000L, nextEpisodeCardStartMs(emptyList(), duration))
        assertNull(nextEpisodeCardStartMs(emptyList(), 0L))
    }

    @Test
    fun theCreditsMarkerDecidesWhenItIsThere() {
        val credits = MediaSegment(MediaSegmentType.CREDITS, duration - 120_000L, duration)
        val outro = MediaSegment(MediaSegmentType.OUTRO, duration - 150_000L, duration - 120_000L)
        val intro = MediaSegment(MediaSegmentType.INTRO, 0L, 60_000L)
        // An early "credits" marker (opening credits) does not end the episode.
        val opening = MediaSegment(MediaSegmentType.CREDITS, 30_000L, 90_000L)

        assertEquals(duration - 150_000L, nextEpisodeCardStartMs(listOf(intro, credits, outro, opening), duration))
        assertEquals(duration - 20_000L, nextEpisodeCardStartMs(listOf(intro, opening), duration))
    }

    @Test
    fun theCardNamesTheNextEpisodeCleanly() {
        val card = requireNotNull(nextEpisodeCardContent(spec(), duration - 10_000L, duration, dismissed = false, autoPlay = true, ended = false))

        assertEquals("2:episode:3", card.next.id)
        assertEquals("S1 E3 · The Reunion", card.title)
        assertEquals("The Good Fight · 48 min", card.meta)
        assertTrue(card.countdown)
    }

    @Test
    fun theCardShowsOnlyAtTheCreditsOfAnEpisodeWithANextOne() {
        fun card(spec: PlaybackSpec = spec(), position: Long = duration - 10_000L, dismissed: Boolean = false, ended: Boolean = false) =
            nextEpisodeCardContent(spec, position, duration, dismissed, autoPlay = true, ended = ended)

        assertNotNull(card())
        assertNull("Before the credits", card(position = duration - 60_000L))
        assertNull("Watch credits or Back", card(dismissed = true))
        assertNull("Ended: the queue's own auto-play takes over", card(ended = true))
        assertNull("Last episode", card(spec = spec().copy(mediaId = "2:episode:3", selectedEpisodeIndex = 2)))
        assertNull("Live", card(spec = spec().copy(isLive = true)))
        assertNull("Queue index out of step", card(spec = spec().copy(selectedEpisodeIndex = 0)))
        val otherShow = spec().let { it.copy(episodeQueue = it.episodeQueue.mapIndexed { i, e -> if (i == 2) e.copy(seriesRemoteId = "other") else e }) }
        assertNull("Next entry from another show", card(spec = otherShow))
    }

    @Test
    fun withAutoPlayOffThereIsNoCountdown() {
        val card = nextEpisodeCardContent(spec(), duration - 10_000L, duration, dismissed = false, autoPlay = false, ended = false)
        assertFalse(requireNotNull(card).countdown)
    }

    @Test
    fun theCountdownDrainsOverTenSeconds() {
        assertEquals(10, nextEpisodeCountdownSeconds(0L))
        assertEquals(10, nextEpisodeCountdownSeconds(500L))
        assertEquals(1, nextEpisodeCountdownSeconds(9_001L))
        assertEquals(0, nextEpisodeCountdownSeconds(12_000L))
        assertEquals(1f, nextEpisodeCountdownFraction(0L), 0f)
        assertEquals(.25f, nextEpisodeCountdownFraction(7_500L), 0.001f)
        assertEquals(0f, nextEpisodeCountdownFraction(20_000L), 0f)
        assertFalse(nextEpisodeCountdownDone(9_999L))
        assertTrue(nextEpisodeCountdownDone(NEXT_EPISODE_COUNTDOWN_MS))
    }

    @Test
    fun theCardTakesOkAndUpDownWhileLeftAndRightKeepSeeking() {
        // OK presses the focused button; Down reaches Watch credits and Up returns to Play now.
        listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)
            .forEach { assertTrue(nextEpisodeCardOwnsKey(it)) }
        // Left and Right seek as usual; Back hides the card through the player's Back; media keys keep pausing.
        listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            .forEach { assertFalse(nextEpisodeCardOwnsKey(it)) }
    }

    @Test
    fun runtimeReadsInMinutes() {
        assertEquals("48 min", episodeRuntimeLabel(48 * 60_000L))
        assertEquals("1h 5m", episodeRuntimeLabel(65 * 60_000L))
        assertEquals("2h 0m", episodeRuntimeLabel(120 * 60_000L))
        assertNull(episodeRuntimeLabel(0L))
    }

    @Test
    fun countdownNamesItsUnit() {
        assertEquals("Playing in 7s", nextEpisodeCountdownLabel(7))
    }

    private fun spec(): PlaybackSpec {
        val episodes = (1..3).map { number ->
            Episode(
                id = "2:episode:$number",
                providerId = 2L,
                seriesRemoteId = "fight",
                seasonNumber = 1,
                episodeNumber = number,
                name = if (number == 3) "FR - The Good Fight - S01E03 - The Reunion" else "Episode $number",
                streamUrl = "https://example.invalid/$number.mkv",
                durationMs = 48 * 60_000L,
            )
        }
        return PlaybackSpec(
            mediaId = episodes[1].id,
            title = episodes[1].name,
            uri = episodes[1].streamUrl,
            episodeQueue = episodes,
            selectedEpisodeIndex = 1,
            seriesTitle = "FR - The Good Fight",
        )
    }
}
