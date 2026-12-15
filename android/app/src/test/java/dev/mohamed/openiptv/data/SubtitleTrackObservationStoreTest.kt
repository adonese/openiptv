package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTrackObservationStoreTest {
    @Test
    fun fingerprintsRetainThePersistedLowercaseSha256Format() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            subtitleStreamFingerprint(" abc "),
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            trackObservationFingerprint(byteArrayOf()),
        )
    }

    @Test
    fun positiveObservationOverlaysOnlyVerifiedSelectableMetadata() {
        val persistence = MemoryPersistence()
        val store = SubtitleTrackObservationStore(persistence, now = { 42L })

        val observation = store.recordSelectable(
            mediaId = MEDIA_ID,
            streamUri = SECRET_STREAM_URI,
            languages = listOf("eng", "AR_sa", "und", "en"),
        )
        val overlaid = store.overlay(media(streamUrl = SECRET_STREAM_URI))

        assertEquals(setOf("ar", "en"), observation?.languages)
        assertEquals(VERIFIED_SUBTITLE_VALUE, overlaid.metadata[SUBTITLE_SELECTABLE_METADATA])
        assertEquals("ar,en", overlaid.metadata[SUBTITLE_LANGUAGES_METADATA])
        assertEquals(SUBTITLE_SCOPE_MEDIA, overlaid.metadata[SUBTITLE_VERIFICATION_SCOPE_METADATA])
        assertFalse(persistence.raw.orEmpty().contains(SECRET_STREAM_URI))
        assertFalse(persistence.raw.orEmpty().contains("password"))
    }

    @Test
    fun absentObservationAndEmptyLanguageRemainSemanticallyDistinct() {
        val store = SubtitleTrackObservationStore(MemoryPersistence(), now = { 10L })

        assertNull(store.observation(MEDIA_ID, SECRET_STREAM_URI))
        assertFalse(store.overlay(media()).metadata.containsKey(SUBTITLE_SELECTABLE_METADATA))

        val positiveWithoutLanguage = store.recordSelectable(MEDIA_ID, SECRET_STREAM_URI, emptyList())
        val overlaid = store.overlay(media(streamUrl = SECRET_STREAM_URI))
        assertTrue(positiveWithoutLanguage != null)
        assertTrue(positiveWithoutLanguage?.languages.orEmpty().isEmpty())
        assertEquals(VERIFIED_SUBTITLE_VALUE, overlaid.metadata[SUBTITLE_SELECTABLE_METADATA])
        assertFalse(overlaid.metadata.containsKey(SUBTITLE_LANGUAGES_METADATA))
        assertFalse(overlaid.metadata.containsKey("subtitle:burned_in"))
    }

    @Test
    fun changedStreamFingerprintInvalidatesObservation() {
        val persistence = MemoryPersistence()
        val store = SubtitleTrackObservationStore(persistence, now = { 10L })
        store.recordSelectable(MEDIA_ID, "https://example.test/first.mkv?token=one", listOf("en"))

        assertNull(store.observation(MEDIA_ID, "https://example.test/second.mkv?token=two"))
        assertEquals(0, store.size())
        assertNull(SubtitleTrackObservationStore(persistence).observation(MEDIA_ID))
    }

    @Test
    fun parentSeriesEvidenceIsMarkedAsAnObservedEpisodeSample() {
        val store = SubtitleTrackObservationStore(MemoryPersistence(), now = { 10L })
        store.recordSelectable(
            mediaId = "1:series:lost",
            streamUri = SECRET_STREAM_URI,
            languages = listOf("ara"),
            verificationScope = SUBTITLE_SCOPE_OBSERVED_EPISODE,
        )

        val series = media().copy(
            id = "1:series:lost",
            remoteId = "lost",
            type = ContentType.SERIES,
        )
        val overlaid = store.overlay(series)

        assertEquals(VERIFIED_SUBTITLE_VALUE, overlaid.metadata[SUBTITLE_SELECTABLE_METADATA])
        assertEquals("ar", overlaid.metadata[SUBTITLE_LANGUAGES_METADATA])
        assertEquals(
            SUBTITLE_SCOPE_OBSERVED_EPISODE,
            overlaid.metadata[SUBTITLE_VERIFICATION_SCOPE_METADATA],
        )
    }

    @Test
    fun parentSeriesEpisodeSampleExpiresWithoutAComparableSeriesStream() {
        var now = 1_000L
        val persistence = MemoryPersistence()
        val store = SubtitleTrackObservationStore(persistence, now = { now })
        store.recordSelectable(
            mediaId = "1:series:lost",
            streamUri = SECRET_STREAM_URI,
            languages = listOf("en"),
            verificationScope = SUBTITLE_SCOPE_OBSERVED_EPISODE,
        )

        now += OBSERVED_EPISODE_SUBTITLE_TTL_MS
        assertTrue(store.observation("1:series:lost") != null)

        now += 1L
        assertNull(store.observation("1:series:lost"))
        assertNull(SubtitleTrackObservationStore(persistence, now = { now }).observation("1:series:lost"))
    }

    @Test
    fun boundedAccessOrderAndPersistenceSurviveRecreation() {
        var timestamp = 0L
        val persistence = MemoryPersistence()
        val store = SubtitleTrackObservationStore(
            persistence = persistence,
            maxEntries = 2,
            now = { ++timestamp },
        )
        store.recordSelectable("media-1", "https://example.test/1", listOf("en"))
        store.recordSelectable("media-2", "https://example.test/2", listOf("ar"))
        assertTrue(store.observation("media-1", "https://example.test/1") != null)
        store.recordSelectable("media-3", "https://example.test/3", listOf("spa"))

        val restored = SubtitleTrackObservationStore(persistence, maxEntries = 2)
        assertEquals(2, restored.size())
        assertEquals(setOf("en"), restored.observation("media-1")?.languages)
        assertNull(restored.observation("media-2"))
        assertEquals(setOf("es"), restored.observation("media-3")?.languages)
    }

    private fun media(streamUrl: String = "") = MediaEntry(
        id = MEDIA_ID,
        providerId = 1L,
        remoteId = "movie-1",
        type = ContentType.MOVIE,
        name = "Example",
        streamUrl = streamUrl,
    )

    private class MemoryPersistence(var raw: String? = null) : SubtitleTrackObservationPersistence {
        override fun read(): String? = raw

        override fun write(value: String): Boolean {
            raw = value
            return true
        }
    }

    private companion object {
        const val MEDIA_ID = "1:movie:1"
        const val SECRET_STREAM_URI = "https://user:password@example.test/movie.mkv?token=very-secret"
    }
}
