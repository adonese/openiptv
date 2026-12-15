package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.EpisodeFillerKeys
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeFillerPresentationTest {
    private val duration = 24 * 60_000L

    @Test
    fun rowsBadgeFillerMixedAndRecapOnly() {
        assertEquals("Filler", episode(1, "FILLER", skippable = true).fillerBadgeLabel())
        // A filler kind the sources did not agree on is still shown.
        assertEquals("Filler", episode(1, "FILLER").fillerBadgeLabel())
        assertEquals("Mixed", episode(1, "MIXED").fillerBadgeLabel())
        assertEquals("Recap", episode(1, "RECAP", skippable = true).fillerBadgeLabel())
        assertNull(episode(1, "CANON").fillerBadgeLabel())
        assertNull(episode(1, "ANIME_CANON").fillerBadgeLabel())
        assertNull(episode(1).fillerBadgeLabel())
    }

    @Test
    fun theSwitchSaysHowManyEpisodesItPassesOver() {
        assertNull(skipFillerSummary(listOf(episode(1, "CANON"), episode(2, "MIXED"), episode(3, "FILLER"))))
        assertEquals("Skips 1 filler episode", skipFillerSummary(listOf(episode(1), episode(2, "FILLER", skippable = true))))
        assertEquals("Skips 2 recap episodes", skipFillerSummary(listOf(
            episode(1, "RECAP", skippable = true), episode(2, "RECAP", skippable = true),
        )))
        assertEquals("Skips 3 filler and recap episodes", skipFillerSummary(listOf(
            episode(1, "FILLER", skippable = true), episode(2, "FILLER", skippable = true),
            episode(3, "RECAP", skippable = true), episode(4, "MIXED"),
        )))
    }

    @Test
    fun theCreditsCardSaysWhatItSkips() {
        assertNull(fillerSkipNote(emptyList()))
        assertEquals("Skipping 3 filler", fillerSkipNote(listOf(
            episode(54, "FILLER", skippable = true), episode(55, "FILLER", skippable = true), episode(56, "RECAP", skippable = true),
        )))
        assertEquals("Skipping 1 recap", fillerSkipNote(listOf(episode(54, "RECAP", skippable = true))))
        assertEquals("Skipping 2 recaps", fillerSkipNote(listOf(
            episode(54, "RECAP", skippable = true), episode(55, "RECAP", skippable = true),
        )))
    }

    @Test
    fun withTheSwitchOnTheCardNextAndAutoplayAllAgreeOnTheNextCanonEpisode() {
        val spec = playback(skipFiller = true)
        val card = requireNotNull(nextEpisodeCardContent(spec, duration - 10_000L, duration, dismissed = false, autoPlay = true, ended = false))
        assertEquals("7:episode:58", card.next.id)
        assertEquals("Skipping 4 filler · One Piece · 24 min", card.meta)
        assertEquals(5, spec.nextEpisodeQueueIndex())
        assertTrue(spec.hasNextEpisode())

        val off = playback(skipFiller = false)
        val plain = requireNotNull(nextEpisodeCardContent(off, duration - 10_000L, duration, dismissed = false, autoPlay = true, ended = false))
        assertEquals("7:episode:54", plain.next.id)
        assertEquals("One Piece · 24 min", plain.meta)
        assertEquals(1, off.nextEpisodeQueueIndex())
    }

    @Test
    fun withOnlyFillerLeftThereIsNoNextEpisodeOrCard() {
        val queue = playback(skipFiller = true).episodeQueue.take(5)
        val spec = playback(skipFiller = true).copy(episodeQueue = queue)
        assertFalse(spec.hasNextEpisode())
        assertNull(nextEpisodeCardContent(spec, duration - 10_000L, duration, dismissed = false, autoPlay = true, ended = false))
        assertTrue(spec.copy(skipFillerEpisodes = false).hasNextEpisode())
    }

    @Test
    fun detailsNextUpPassesOverFillerOnlyWhenTheSwitchIsOn() {
        val series = SeriesDetails(show, mapOf(1 to listOf(
            watched(episode(53, "CANON")),
            episode(54, "FILLER", skippable = true),
            episode(55, "RECAP", skippable = true),
            episode(56, "MIXED"),
        )))
        assertEquals("7:episode:54", series.preferredEpisode()?.id)
        assertEquals("7:episode:54", series.preferredEpisode(skipFiller = false)?.id)
        // Mixed is never passed over.
        assertEquals("7:episode:56", series.preferredEpisode(skipFiller = true)?.id)

        // A filler episode already started still resumes.
        val started = SeriesDetails(show, mapOf(1 to listOf(
            watched(episode(53, "CANON")),
            episode(54, "FILLER", skippable = true).copy(
                resumePositionMs = 60_000L,
                watchProgress = WatchProgress("7:episode:54", 60_000L, duration, false, 2_000L),
            ),
            episode(55, "CANON"),
        )))
        assertEquals("7:episode:54", started.preferredEpisode(skipFiller = true)?.id)

        // Nothing watched yet: the first episode the switch does not pass over.
        val fresh = SeriesDetails(show, mapOf(1 to listOf(episode(1, "RECAP", skippable = true), episode(2, "CANON"))))
        assertEquals("7:episode:2", fresh.preferredEpisode(skipFiller = true)?.id)
        assertEquals("7:episode:1", fresh.preferredEpisode()?.id)
    }

    private val show = MediaEntry(id = "7:series:one-piece", providerId = 7L, remoteId = "one-piece", type = ContentType.SERIES, name = "One Piece")

    private fun playback(skipFiller: Boolean): PlaybackSpec {
        val queue = listOf(
            episode(53, "CANON"), episode(54, "FILLER", skippable = true), episode(55, "FILLER", skippable = true),
            episode(56, "FILLER", skippable = true), episode(57, "RECAP", skippable = true), episode(58, "CANON"),
        )
        return PlaybackSpec(
            mediaId = queue[0].id,
            title = queue[0].name,
            uri = queue[0].streamUrl,
            episodeQueue = queue,
            selectedEpisodeIndex = 0,
            seriesTitle = "One Piece",
            skipFillerEpisodes = skipFiller,
        )
    }

    private fun watched(episode: Episode) = episode.copy(
        watchProgress = WatchProgress(episode.id, duration, duration, true, 1_000L),
    )

    private fun episode(number: Int, kind: String? = null, skippable: Boolean = false) = Episode(
        id = "7:episode:$number",
        providerId = 7L,
        seriesRemoteId = "one-piece",
        seasonNumber = 1,
        episodeNumber = number,
        name = "Episode $number",
        streamUrl = "https://example.invalid/$number.mkv",
        durationMs = duration,
        metadata = buildMap {
            kind?.let { put(EpisodeFillerKeys.KIND, it) }
            if (skippable) put(EpisodeFillerKeys.SKIPPABLE, "true")
        },
    )
}
