package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.subtitle.SubtitleMediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaSubtitleIdentityTest {
    @Test
    fun decoratedMovieUsesCanonicalTitleAndExtractedYear() {
        val identity = media(
            type = ContentType.MOVIE,
            name = "AR-SUBS - Inception (2010)",
            metadata = mapOf("tmdb_id" to "27205"),
        ).subtitleMediaIdentity()

        requireNotNull(identity)
        assertEquals("Inception", identity.title)
        assertEquals(2010, identity.year)
        assertEquals(27205L, identity.tmdbId)
        assertEquals(SubtitleMediaType.MOVIE, identity.type)
    }

    @Test
    fun decoratedSeriesEpisodeUsesCanonicalParentTitle() {
        val series = media(
            type = ContentType.SERIES,
            name = "AR-SUBS - Lost (2004) (US)",
            metadata = mapOf("parent_imdb_id" to "tt0411008"),
        )
        val identity = series.subtitleEpisodeIdentity(
            Episode(
                id = "1:episode:14",
                providerId = 1L,
                seriesRemoteId = "lost",
                seasonNumber = 1,
                episodeNumber = 14,
                name = "Special",
                streamUrl = "https://example.test/lost/14.mkv",
            ),
        )

        assertEquals("Lost", identity.title)
        assertEquals(2004, identity.year)
        assertEquals("tt0411008", identity.imdbId)
        assertEquals(1, identity.seasonNumber)
        assertEquals(14, identity.episodeNumber)
        assertEquals(SubtitleMediaType.EPISODE, identity.type)
    }

    @Test
    fun liveContentStillHasNoSubtitleSearchIdentity() {
        assertNull(media(ContentType.LIVE, "EN - News").subtitleMediaIdentity())
    }

    private fun media(
        type: ContentType,
        name: String,
        metadata: Map<String, String> = emptyMap(),
    ): MediaEntry = MediaEntry(
        id = "1:${type.name.lowercase()}:test",
        providerId = 1L,
        remoteId = "test",
        type = type,
        name = name,
        metadata = metadata,
    )
}
