package dev.mohamed.openiptv.subtitle

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SubtitlePreferenceStoreTest {
    private val store = SubtitlePreferenceStore(
        InstrumentationRegistry.getInstrumentation().targetContext,
    )

    @Test
    fun embeddedAndOffPreferencesSurviveStoreRecreation() {
        val mediaId = "episode:${UUID.randomUUID()}"
        val namespace = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        store.selectEmbedded(
            namespace = namespace,
            mediaId = mediaId,
            track = SubtitleTrackDescriptor(
                trackId = "track-en",
                language = "EN-us",
                label = "English SDH",
                mimeType = "text/vtt",
                roleFlags = 1_088,
            ),
            changedAt = 100L,
            eventId = "embedded-event",
        )

        val restored = SubtitlePreferenceStore(
            InstrumentationRegistry.getInstrumentation().targetContext,
        ).preference(namespace, mediaId)
        assertEquals(SubtitlePreferenceKind.EMBEDDED, restored?.kind)
        assertEquals("en-us", restored?.track?.language)

        store.selectOff(namespace, mediaId, changedAt = 200L, eventId = "off-event")
        assertEquals(SubtitlePreferenceKind.OFF, store.preference(namespace, mediaId)?.kind)
    }

    @Test
    fun exactEpisodeAndAccountNamespacesNeverLeak() {
        val mediaA = "episode:${UUID.randomUUID()}"
        val mediaB = "episode:${UUID.randomUUID()}"
        val accountA = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val accountB = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        store.selectOff(accountA, mediaA, changedAt = 100L, eventId = "off-a")

        assertNull(store.preference(accountA, mediaB))
        assertNull(store.preference(accountB, mediaA))
        assertEquals(SubtitlePreferenceKind.OFF, store.preference(accountA, mediaA)?.kind)
    }

    @Test
    fun seriesPreferenceSurvivesRecreationAndResolvesForANewEpisode() {
        val seriesId = "series:${UUID.randomUUID()}"
        val episodeId = "episode:${UUID.randomUUID()}"
        val account = "acct-dddddddddddddddddddddddddddddddddddddddddddddddd"
        store.selectEmbedded(
            namespace = account,
            mediaId = seriesId,
            track = SubtitleTrackDescriptor(language = "EN", label = "English"),
            changedAt = 300L,
            eventId = "series-english",
        )

        val recreated = SubtitlePreferenceStore(
            InstrumentationRegistry.getInstrumentation().targetContext,
        )
        val resolved = resolvedSubtitlePreference(
            exact = recreated.preference(account, episodeId),
            series = recreated.preference(account, seriesId),
        )

        assertEquals(SubtitlePreferenceKind.EMBEDDED, resolved?.kind)
        assertEquals("en", resolved?.track?.language)
    }

    @Test
    fun remoteMergeUsesChangedAtThenEventIdOrdering() {
        val mediaId = "movie:${UUID.randomUUID()}"
        val namespace = "acct-cccccccccccccccccccccccccccccccccccccccccccccccc"
        val local = store.selectOff(namespace, mediaId, changedAt = 500L, eventId = "event-b")
        val older = local.copy(
            kind = SubtitlePreferenceKind.EMBEDDED,
            track = SubtitleTrackDescriptor(trackId = "old", language = "en"),
            changedAt = 499L,
            eventId = "event-z",
        )
        val equalButLower = older.copy(changedAt = 500L, eventId = "event-a")
        val equalButHigher = older.copy(changedAt = 500L, eventId = "event-z")

        assertNull(store.merge(older))
        assertNull(store.merge(equalButLower))
        assertTrue(store.merge(equalButHigher) != null)
        assertEquals("old", store.preference(namespace, mediaId)?.track?.trackId)
    }
}
