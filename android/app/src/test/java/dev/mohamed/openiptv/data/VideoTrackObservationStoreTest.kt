package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoTrackObservationStoreTest {
    @Test
    fun previewObservationExpiresQuicklyAndAFreshPreviewRenewsUnchangedDimensions() {
        var now = 1_000L
        val persistence = MemoryVideoPersistence()
        val store = VideoTrackObservationStore(persistence, now = { now })
        val scope = dev.mohamed.openiptv.domain.MEDIA3_PREVIEW_SOURCE
        val ttl = dev.mohamed.openiptv.domain.PREVIEW_VIDEO_OBSERVATION_TTL_MS
        store.recordSelectedTrack(MEDIA_ID, SECRET_STREAM_URI, 1280, 720, scope)
        now += ttl - 1L
        store.recordSelectedTrack(MEDIA_ID, SECRET_STREAM_URI, 1280, 720, scope)
        val restored = VideoTrackObservationStore(persistence, now = { now })
        assertEquals(now, restored.observation(MEDIA_ID)?.updatedAt)
        now += ttl - 1L
        assertEquals(720, restored.observation(MEDIA_ID)?.height)
        now += 2L
        assertNull(restored.observation(MEDIA_ID))
    }

    @Test
    fun adaptiveDowngradeReplacesPreviewReadingAndFullPlaybackCanReplaceItsScope() {
        val store = VideoTrackObservationStore(MemoryVideoPersistence(), now = { 42L })
        val scope = dev.mohamed.openiptv.domain.MEDIA3_PREVIEW_SOURCE
        store.recordSelectedTrack(MEDIA_ID, SECRET_STREAM_URI, 1920, 1080, scope)
        store.recordSelectedTrack(MEDIA_ID, SECRET_STREAM_URI, 854, 480, scope)
        assertEquals(480, store.observation(MEDIA_ID)?.height)
        store.recordSelectedTrack(MEDIA_ID, SECRET_STREAM_URI, 3840, 2160)
        assertEquals(2160, store.observation(MEDIA_ID)?.height)
        assertEquals(VIDEO_TRACK_SCOPE_MEDIA, store.observation(MEDIA_ID)?.verificationScope)
    }

    @Test
    fun sourceCeilingSurvivesRestartLowPlaybackAndNewerCatalogSelectedTracks() {
        var now = 1_000L
        val persistence = MemoryVideoPersistence()
        val scope = dev.mohamed.openiptv.domain.MEDIA3_MANIFEST_SOURCE
        VideoTrackObservationStore(persistence, now = { now })
            .recordSelectedTrack(MEDIA_ID, SECRET_STREAM_URI, 3840, 2160, scope)
        now += 24 * 60 * 60 * 1000L
        val restored = VideoTrackObservationStore(persistence, now = { now })
        restored.recordSelectedTrack(MEDIA_ID, SECRET_STREAM_URI, 640, 360)
        restored.recordTrustedCatalogObservation(media("Channel").copy(
            observedVideoWidth = 640, observedVideoHeight = 360, videoTrackObservedAt = now,
            videoTrackVerificationScope = VIDEO_TRACK_SCOPE_CATALOG_MEDIA3,
        ))
        assertEquals(2160, restored.observation(MEDIA_ID)?.height)
        assertEquals(scope, restored.observation(MEDIA_ID)?.verificationScope)
        restored.recordSelectedTrack(MEDIA_ID, SECRET_STREAM_URI, 1920, 1080, scope)
        assertEquals(1080, restored.observation(MEDIA_ID)?.height)
        now += VIDEO_TRACK_OBSERVATION_TTL_MS + 1
        restored.recordSelectedTrack(MEDIA_ID, SECRET_STREAM_URI, 640, 360)
        assertEquals(360, restored.observation(MEDIA_ID)?.height)
    }

    @Test
    fun selectedTrackDimensionsOverlayMediaWithoutPersistingStreamSecrets() {
        val persistence = MemoryVideoPersistence()
        val store = VideoTrackObservationStore(persistence, now = { 42L })

        store.recordSelectedTrack(MEDIA_ID, SECRET_STREAM_URI, 3_840, 2_160)
        val overlaid = store.overlay(media(name = "Ordinary title", streamUrl = SECRET_STREAM_URI))

        assertEquals(3_840, overlaid.observedVideoWidth)
        assertEquals(2_160, overlaid.observedVideoHeight)
        assertEquals(VIDEO_TRACK_SCOPE_MEDIA, overlaid.videoTrackVerificationScope)
        assertFalse(persistence.raw.orEmpty().contains(SECRET_STREAM_URI))
        assertFalse(persistence.raw.orEmpty().contains("password"))
    }

    @Test
    fun qualityLookingTitleWithoutAnObservationStaysUnknown() {
        val store = VideoTrackObservationStore(MemoryVideoPersistence(), now = { 42L })

        val entry = store.overlay(media(name = "4K UHD MAX - Feature"))

        assertNull(entry.observedVideoWidth)
        assertNull(entry.observedVideoHeight)
    }

    @Test
    fun changedStreamInvalidatesDeviceLocalObservation() {
        val store = VideoTrackObservationStore(MemoryVideoPersistence(), now = { 42L })
        store.recordSelectedTrack(MEDIA_ID, "https://example.test/one.mkv", 1_920, 1_080)

        assertNull(store.observation(MEDIA_ID, "https://example.test/two.mkv"))
        assertEquals(0, store.size())
    }

    @Test
    fun authenticatedCatalogObservationSurvivesLocalCacheRoundTrip() {
        var now = 1_000L
        val persistence = MemoryVideoPersistence()
        val store = VideoTrackObservationStore(persistence, now = { now })
        val catalogEntry = media(name = "Provider title", streamUrl = "https://old.example/stream").copy(
            observedVideoWidth = 1_920,
            observedVideoHeight = 1_080,
            videoTrackObservedAt = now,
            videoTrackVerificationScope = VIDEO_TRACK_SCOPE_CATALOG_MEDIA3,
        )

        assertTrue(store.recordTrustedCatalogObservation(catalogEntry) != null)
        val restored = VideoTrackObservationStore(persistence, now = { now })
            .overlay(media(name = "Changed title", streamUrl = "https://new.example/stream"))

        assertEquals(1_920, restored.observedVideoWidth)
        assertEquals(1_080, restored.observedVideoHeight)
        assertEquals(VIDEO_TRACK_SCOPE_CATALOG_MEDIA3, restored.videoTrackVerificationScope)

        now += VIDEO_TRACK_OBSERVATION_TTL_MS + 1L
        assertNull(store.observation(MEDIA_ID))
    }

    @Test
    fun olderCatalogMediaObservationCannotReplaceANewerLocalSelection() {
        val now = 2_000L
        val store = VideoTrackObservationStore(MemoryVideoPersistence(), now = { now })
        store.recordSelectedTrack(MEDIA_ID, SECRET_STREAM_URI, 3_840, 2_160)
        val olderCatalogEntry = media(name = "Provider title", streamUrl = SECRET_STREAM_URI).copy(
            observedVideoWidth = 1_920,
            observedVideoHeight = 1_080,
            videoTrackObservedAt = 1_000L,
            videoTrackVerificationScope = VIDEO_TRACK_SCOPE_CATALOG_MEDIA3,
        )

        val accepted = requireNotNull(store.recordTrustedCatalogObservation(olderCatalogEntry))
        val overlaid = store.overlay(media(name = "Provider title", streamUrl = SECRET_STREAM_URI))

        assertEquals(2_000L, accepted.updatedAt)
        assertEquals(3_840, overlaid.observedVideoWidth)
        assertEquals(2_160, overlaid.observedVideoHeight)
    }

    @Test
    fun catalogPagePersistsOnceAndUnchangedRefreshDoesNotWriteAgain() {
        val persistence = MemoryVideoPersistence()
        val store = VideoTrackObservationStore(persistence, now = { 2_000L })
        val entries = (1..200).map { index ->
            media("Movie $index").copy(
                id = "1:movie:$index",
                observedVideoWidth = 1_920,
                observedVideoHeight = 1_080,
                videoTrackObservedAt = 1_000L,
                videoTrackVerificationScope = VIDEO_TRACK_SCOPE_CATALOG_MEDIA3,
            )
        }

        assertEquals(200, store.recordTrustedCatalogMediaObservations(entries).size)
        assertEquals(1, persistence.writes)
        assertEquals(200, VideoTrackObservationStore(persistence, now = { 2_000L }).size())

        store.recordTrustedCatalogMediaObservations(entries)
        assertEquals(1, persistence.writes)

        store.recordTrustedCatalogMediaObservations(entries.map { it.copy(videoTrackObservedAt = 2_000L) })
        assertEquals(2, persistence.writes)
    }

    @Test
    fun trustedEpisodeObservationsCanBeRecordedAsOneBatchAndOverlaid() {
        val persistence = MemoryVideoPersistence()
        val store = VideoTrackObservationStore(persistence, now = { 1_000L })
        val episode = Episode(
            id = "1:episode:pilot",
            providerId = 1L,
            seriesRemoteId = "series-1",
            seasonNumber = 1,
            episodeNumber = 1,
            name = "Pilot",
            streamUrl = "https://changed.example/pilot.mkv",
            observedVideoWidth = 3_840,
            observedVideoHeight = 2_160,
            videoTrackObservedAt = 1_000L,
            videoTrackVerificationScope = VIDEO_TRACK_SCOPE_CATALOG_MEDIA3_EPISODE,
        )

        assertEquals(1, store.recordTrustedCatalogObservations(listOf(episode)).size)
        assertEquals(1, persistence.writes)
        assertEquals(1, store.recordTrustedCatalogObservations(listOf(episode)).size)
        assertEquals(1, persistence.writes)
        val restored = VideoTrackObservationStore(persistence, now = { 1_000L }).overlay(
            episode.copy(
                streamUrl = "https://new.example/pilot.mkv",
                observedVideoWidth = null,
                observedVideoHeight = null,
                videoTrackObservedAt = null,
                videoTrackVerificationScope = "",
            ),
        )

        assertEquals(3_840, restored.observedVideoWidth)
        assertEquals(2_160, restored.observedVideoHeight)
        assertEquals(VIDEO_TRACK_SCOPE_CATALOG_MEDIA3_EPISODE, restored.videoTrackVerificationScope)
    }

    @Test
    fun olderBatchedEpisodeObservationCannotReplaceANewerLocalSelection() {
        val store = VideoTrackObservationStore(MemoryVideoPersistence(), now = { 2_000L })
        val episodeId = "1:episode:pilot"
        val streamUri = "https://example.test/pilot.mkv"
        store.recordSelectedTrack(
            mediaId = episodeId,
            streamUri = streamUri,
            width = 3_840,
            height = 2_160,
            verificationScope = VIDEO_TRACK_SCOPE_OBSERVED_EPISODE,
        )
        val olderCatalogEpisode = Episode(
            id = episodeId,
            providerId = 1L,
            seriesRemoteId = "series-1",
            seasonNumber = 1,
            episodeNumber = 1,
            name = "Pilot",
            streamUrl = streamUri,
            observedVideoWidth = 1_920,
            observedVideoHeight = 1_080,
            videoTrackObservedAt = 1_000L,
            videoTrackVerificationScope = VIDEO_TRACK_SCOPE_CATALOG_MEDIA3_EPISODE,
        )

        store.recordTrustedCatalogObservations(listOf(olderCatalogEpisode))
        val overlaid = store.overlay(
            olderCatalogEpisode.copy(
                observedVideoWidth = null,
                observedVideoHeight = null,
                videoTrackObservedAt = null,
                videoTrackVerificationScope = "",
            ),
        )

        assertEquals(3_840, overlaid.observedVideoWidth)
        assertEquals(2_160, overlaid.observedVideoHeight)
        assertEquals(VIDEO_TRACK_SCOPE_OBSERVED_EPISODE, overlaid.videoTrackVerificationScope)
    }

    private fun media(name: String, streamUrl: String = "") = MediaEntry(
        id = MEDIA_ID,
        providerId = 1L,
        remoteId = "movie-1",
        type = ContentType.MOVIE,
        name = name,
        streamUrl = streamUrl,
    )

    private class MemoryVideoPersistence(var raw: String? = null) : VideoTrackObservationPersistence {
        var writes = 0
            private set

        override fun read(): String? = raw

        override fun write(value: String): Boolean {
            writes += 1
            raw = value
            return true
        }
    }

    private companion object {
        const val MEDIA_ID = "1:movie:1"
        const val SECRET_STREAM_URI = "https://user:password@example.test/movie.mkv?token=very-secret"
    }
}
