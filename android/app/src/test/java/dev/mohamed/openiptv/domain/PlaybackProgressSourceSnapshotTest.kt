package dev.mohamed.openiptv.domain

import org.junit.Assert.*
import org.junit.Test

class PlaybackProgressSourceSnapshotTest {
    @Test fun originalIntentRejectsReusedWorkCoordinatesAndProviderRevision() {
        val source = MediaEntry("1:series:show", 1L, "show", ContentType.SERIES,
            name = "Lost", year = 2004, metadata = mapOf("tmdb_id" to "4607"))
        val episode = Episode("1:episode:one", 1L, "show", 1, 1, "Pilot", "https://proof.invalid/pilot")
        val expected = source.playbackProgressSourceSnapshot(episode, 7L)
        val dark = source.copy(name = "Dark", year = 2017, metadata = mapOf("tmdb_id" to "70523"))
        assertFalse(compatiblePlaybackProgressSnapshots(expected, dark.playbackProgressSourceSnapshot(episode, 7L)))
        assertFalse(compatiblePlaybackProgressSnapshots(expected, expected.copy(episodeNumber = 2)))
        assertFalse(compatiblePlaybackProgressSnapshots(expected, expected.copy(providerConfigurationRevision = 8L)))
        assertFalse(compatiblePlaybackProgressSnapshots(expected, expected.copy(providerId = 2L)))
    }

    @Test fun harmlessEnrichmentAndUnknownCoordinateRepairKeepOriginalIntent() {
        val weak = MediaEntry("1:series:show", 1L, "show", ContentType.SERIES, name = "Lost")
        val unknown = Episode("1:episode:one", 1L, "show", 0, 0, "Pilot", "https://proof.invalid/pilot")
        val expected = weak.playbackProgressSourceSnapshot(unknown, 7L)
        val known = weak.copy(year = 2004, metadata = mapOf("tmdb_id" to "4607"))
            .playbackProgressSourceSnapshot(unknown.copy(episodeNumber = 1), 7L)
        assertTrue(compatiblePlaybackProgressSnapshots(expected, known))
        assertFalse(compatiblePlaybackProgressSnapshots(expected, known.copy(seasonNumber = 1)))
    }

    @Test fun episodeMetadataAndOriginalSeriesResolveTheSameCredentialFreeProof() {
        val root = MediaEntry("1:series:show", 1L, "show", ContentType.SERIES, name = "Lost",
            year = 2004, metadata = mapOf("tmdb_id" to "4607"))
        val episode = Episode("1:episode:one", 1L, "show", 1, 1, "Pilot", "https://proof.invalid/pilot")
        val media = root.copy(id = episode.id, remoteId = "one", type = ContentType.EPISODE, name = episode.name,
            streamUrl = episode.streamUrl, metadata = root.metadata + mapOf(
                "series_id" to root.id, "series_name" to root.name, "season_number" to "1", "episode_number" to "1"))
        assertEquals(root.playbackProgressSourceSnapshot(episode, 7L), media.playbackProgressSourceSnapshot(providerConfigurationRevision = 7L))
    }
}
