package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class DetailsMovieResumeLabelTest {
    @Test
    fun partlyWatchedMovieResumeUsesTheSeriesProgressWording() {
        val movie = movie(resumeMs = 2_530_000L, durationMs = 6_000_000L)
        val episode = Episode("4:episode:a", 4, "show", 1, 1, "Pilot", "https://x.invalid/e",
            durationMs = 6_000_000L, resumePositionMs = 2_530_000L)

        assertEquals("Resume · 57 min left", movie.detailsPlayActionLabel())
        assertEquals(episode.progressLabel(), movie.detailsPlayActionLabel())
        assertEquals("Resume · 1h 12m left", movie(resumeMs = 48 * 60_000L, durationMs = 120 * 60_000L)
            .detailsPlayActionLabel())
    }

    @Test
    fun aStartOnlySecondsInResumesWithoutProgressWording() {
        val movie = movie(resumeMs = 5_000L, durationMs = 6_000_000L)
        val episode = Episode("4:episode:a", 4, "show", 1, 1, "Pilot", "https://x.invalid/e",
            durationMs = 6_000_000L, resumePositionMs = 5_000L)

        // Not "Resume · 1% watched": under two minutes in, Resume says nothing of progress.
        assertEquals("Resume", movie.detailsPlayActionLabel())
        assertEquals("Resume", episode.progressLabel())
        assertEquals("Resume", movie(resumeMs = 119_000L, durationMs = 6_000_000L).detailsPlayActionLabel())
        assertEquals("Resume · 1h 38m left", movie(resumeMs = 120_000L, durationMs = 6_000_000L).detailsPlayActionLabel())
    }

    @Test
    fun movieResumeDoesNotInventProgressWithoutAKnownDurationOrNearTheEnd() {
        assertEquals("Resume", movie(resumeMs = 2_530_000L, durationMs = null).detailsPlayActionLabel())
        assertEquals("Resume", movie(resumeMs = 2_530_000L, durationMs = 0L).detailsPlayActionLabel())
        // The 92% presentation threshold hides a near-end percentage, not the checkpoint itself.
        assertEquals("Resume", movie(resumeMs = 5_700_000L, durationMs = 6_000_000L).detailsPlayActionLabel())
        assertEquals("Play", movie(resumeMs = 0L, durationMs = 6_000_000L).detailsPlayActionLabel())
    }

    @Test
    fun liveAndDirectSeriesKeepTheirExistingResumeLabel() {
        val live = MediaEntry("4:live:a", 4, "a", ContentType.LIVE, name = "News",
            durationMs = 100_000L, resumePositionMs = 30_000L)
        val directSeries = MediaEntry("4:series:a", 4, "a", ContentType.SERIES, name = "Show",
            durationMs = 100_000L, resumePositionMs = 30_000L)

        assertEquals("Resume", live.detailsPlayActionLabel())
        assertEquals("Resume", directSeries.detailsPlayActionLabel())
    }

    private fun movie(resumeMs: Long, durationMs: Long?) = MediaEntry("4:movie:a", 4, "a", ContentType.MOVIE,
        name = "The Harbour", durationMs = durationMs, resumePositionMs = resumeMs)
}
