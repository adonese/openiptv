package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.domain.PlaybackOriginEvidence
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONFIGURATION_REVISION
import dev.mohamed.openiptv.domain.catalogExactWorkContext
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.network.HttpClient
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogPlaybackOriginTransportTest {
    @Test fun projectedAccountProgressCarriesActualOriginScopedToTheLocalProfile() = runBlocking {
        val body = JSONObject().put("items", JSONArray().put(progress("hd").put("source_origin", origin("4k")))).toString()
        listOf(42L, 99L).forEach { localProvider ->
            val parsed = client(Access(body), localProvider).accountProgress(ACCOUNT, limit = 30).items.single().progress
            assertEquals(localProvider.toString() + ":episode:hd", parsed.mediaId)
            val actual = parsed.sourceOrigin!!
            assertEquals(localProvider.toString() + ":episode:4k", actual.mediaId)
            assertEquals(localProvider.toString() + ":series:4k-series", actual.parentSeriesMediaId)
            assertEquals(localProvider, actual.providerId)
            assertEquals(PlaybackOriginEvidence.REMOTE, actual.evidence)
            assertEquals(parsed.eventId, actual.eventId)
            assertEquals(parsed.playedAt, actual.playedAt)
            assertTrue(actual.available)
        }
    }

    @Test fun foreignProviderOrMalformedOriginCannotAcquireThisProfilesPlaybackIdentity() = runBlocking {
        val badOrigins = listOf(
            origin("4k").put("provider_id", 2),
            origin("4k").put("media_id", "2:episode:4k").put("provider_id", 2),
            origin("4k").put("parent_series_id", "2:series:4k-series"),
            origin("4k").put("media_type", "MOVIE"),
            origin("4k").put("media_id", "1:live:channel").put("media_type", "LIVE"),
            origin("4k").put("played_at", "invalid"),
            origin("4k").put("event_id", ""),
        )
        badOrigins.forEach { bad ->
            val body = JSONObject().put("items", JSONArray().put(progress("hd").put("source_origin", bad))).toString()
            val parsed = client(Access(body)).accountProgress(ACCOUNT, limit = 30).items.single().progress
            assertNull(parsed.sourceOrigin)
            assertEquals("42:episode:hd", parsed.mediaId)
        }
    }

    @Test fun homeNextCarriesPreviousSourceActivityWithoutProgressOnTheNextTarget() = runBlocking {
        val item = JSONObject().put("id", "next").put("media_id", "1:episode:hd-next")
            .put("continuation_type", "NEXT")
            .put("parent_series", JSONObject().put("id", "1:series:hd-series").put("provider_id", 1)
                .put("remote_id", "hd-series").put("type", "SERIES").put("name", "Bad Sisters"))
            .put("episode", JSONObject().put("id", "1:episode:hd-next").put("episode_number", 2)
                .put("season_number", 1).put("name", "Next").put("stream_url", "https://wire.invalid/hd-next"))
            .put("source_origin", origin("4k").put("available", false))
            .put("exact_work", exactWork())
        val body = JSONObject().put("generated_at", TIME)
            .put("sections", JSONArray().put(JSONObject().put("id", "continue_watching")
                .put("items", JSONArray().put(item)))).toString()
        val parsed = client(Access(body)).personalizedFeed(true, 30).sections.single().items.single()
        assertEquals("42:episode:hd-next", parsed.media.id)
        assertEquals("42:series:hd-series", parsed.parentSeries!!.id)
        assertNull(parsed.progress)
        assertEquals("42:episode:4k", parsed.sourceOrigin!!.mediaId)
        assertEquals("42:series:4k-series", parsed.sourceOrigin.parentSeriesMediaId)
        assertFalse(parsed.sourceOrigin.available)
        assertEquals("actual-event", parsed.sourceOrigin.eventId)
        assertEquals("42:series:hd-series", parsed.parentSeries.catalogExactWorkContext()!!.rootId)
        assertEquals("https://wire.invalid/hd-next", parsed.media.streamUrl)
    }

    @Test fun accountProgressCarriesCurrentTargetRootAndContextOnlyWitnesses() = runBlocking {
        val body = JSONObject().put("items", JSONArray().put(progress("hd")
            .put("source_origin", origin("4k")).put("exact_work", exactWork()))).toString()
        listOf(42L, 99L).forEach { provider ->
            val parsed = client(Access(body), provider).accountProgress(ACCOUNT, limit = 30).items.single().progress
            val root = parsed.exactWorkRoot!!
            assertEquals(provider.toString() + ":series:hd-series", root.id)
            assertEquals(root.id, parsed.exactWorkRootId)
            assertEquals(ContentType.SERIES, root.type)
            assertEquals("", root.streamUrl)
            assertEquals("Bad Sisters", root.name)
            assertTrue(root.locked)
            assertEquals("7", root.metadata[CATALOG_EXACT_WORK_CONFIGURATION_REVISION])
            assertEquals("12", root.metadata["openiptv:catalog_generation"])
            val context = root.catalogExactWorkContext()!!
            assertEquals(20L, context.revision)
            assertEquals(setOf(root.id), context.rootIds)
            assertEquals(2, context.witnesses.size)
            assertTrue(context.witnesses.any { it.title == "malas hermanas" })
            assertEquals(provider.toString() + ":series:4k-series", parsed.sourceOrigin!!.parentSeriesMediaId)
        }
    }

    @Test fun malformedOrForeignCurrentRootEvidenceCannotBeMappedIntoThisProfile() = runBlocking {
        val invalid = listOf(
            exactWork().apply { getJSONObject("root").put("provider_id", 2) },
            exactWork().apply { getJSONObject("root").put("id", "2:series:hd-series").put("provider_id", 2) },
            exactWork().apply { getJSONObject("root").put("media_type", "MOVIE") },
            exactWork().apply { getJSONObject("root").put("remote_id", "other-root") },
            exactWork().apply { getJSONObject("root").put("current_generation", -1) },
            exactWork().put("revision", 0),
            exactWork().put("root_ids", JSONArray().put("2:series:hd-series")),
            exactWork().put("root_ids", JSONArray().put("1:series:other-root")),
            exactWork().put("witnesses", JSONArray().put(
                work("bad sisters", "tt15469618").put("media_type", "MOVIE"))),
        )
        invalid.forEach { evidence ->
            val body = JSONObject().put("items", JSONArray().put(progress("hd").put("exact_work", evidence))).toString()
            assertTrue(runCatching { client(Access(body)).accountProgress(ACCOUNT, limit = 30) }
                .exceptionOrNull() is ProviderException)
        }
    }

    @Test fun emptyVersionsStillPublishesSelectedRootEvidenceWithoutInventingAlternatives() = runBlocking {
        val body = JSONObject().put("items", JSONArray()).put("exact_work", exactWork()).toString()
        val provider = client(Access(body))
        val selected = selectedRoot()
        val snapshot = provider.remoteSeriesVersionsSnapshot(selected, true)
        assertTrue(snapshot.items.isEmpty())
        assertEquals(selected.id, snapshot.anchor!!.id)
        assertEquals(2, snapshot.anchor.catalogExactWorkContext()!!.witnesses.size)
        assertTrue(provider.remoteSeriesVersions(selected, true).isEmpty())
    }

    @Test fun ordinaryDetailKeepsItsPlayableFieldsWhileAddingBoundIdentityEvidence() = runBlocking {
        val root = JSONObject().put("id", "1:series:hd-series").put("provider_id", 1)
            .put("remote_id", "hd-series").put("type", "SERIES").put("name", "Bad Sisters")
            .put("year", 2022).put("external_ids", JSONObject().put("tmdb", "124008").put("imdb", "tt15469618"))
            .put("stream_url", "https://wire.invalid/selected").put("plot", "Current details")
            .put("exact_work", exactWork())
        val parsed = client(Access(root.toString())).remoteMediaById(selectedRoot().id, selectedRoot())!!
        assertEquals("https://wire.invalid/selected", parsed.streamUrl)
        assertEquals("Current details", parsed.plot)
        assertEquals(20L, parsed.catalogExactWorkContext()!!.revision)
        assertEquals(setOf(parsed.id), parsed.catalogExactWorkContext()!!.rootIds)
    }

    @Test fun aColdMovieFetchesItsRealUrlWithoutResettingTheCapturedCheckpoint() = runBlocking {
        val evidence = exactWork().apply {
            getJSONObject("root").put("id", "1:movie:film").put("remote_id", "film").put("media_type", "MOVIE")
            put("root_ids", JSONArray().put("1:movie:film"))
            val witnesses = getJSONArray("witnesses")
            repeat(witnesses.length()) { witnesses.getJSONObject(it).put("media_type", "MOVIE") }
        }
        val incoming = progress("film").put("media_id", "1:movie:film").put("media_type", "MOVIE")
            .put("exact_work", evidence)
        val root = client(Access(JSONObject().put("items", JSONArray().put(incoming)).toString()))
            .accountProgress(ACCOUNT, limit = 30).items.single().progress.exactWorkRoot!!
            .copy(resumePositionMs = 43_000L)
        assertEquals("", root.streamUrl)
        val fresh = JSONObject().put("id", "1:movie:film").put("provider_id", 1).put("remote_id", "film")
            .put("type", "MOVIE").put("name", "Bad Sisters").put("year", 2022)
            .put("external_ids", JSONObject().put("tmdb", "124008").put("imdb", "tt15469618"))
            .put("stream_url", "https://wire.invalid/movie.mp4")
        val resolved = client(Access(fresh.toString())).resolvePlayback(root)
        assertEquals("https://wire.invalid/movie.mp4", resolved.uri)
        assertEquals(43_000L, resolved.startPositionMs)
        assertEquals(root.id, resolved.mediaId)
    }

    @Test fun oldServerWithoutOriginKeepsItsExistingProgressContract() = runBlocking {
        val body = JSONObject().put("items", JSONArray().put(progress("hd"))).toString()
        val parsed = client(Access(body)).accountProgress(ACCOUNT, limit = 30).items.single().progress
        assertNull(parsed.sourceOrigin)
        assertEquals(43_000L, parsed.positionMs)
        assertEquals("actual-event", parsed.eventId)
    }

    @Test fun directProgressReplyOriginUsesTheRequestServerProviderInsteadOfTheLocalIdPrefix() = runBlocking {
        val body = JSONObject().put("state", progress("hd").put("source_origin", origin("4k"))).toString()
        val parsed = client(Access(body)).pushProgress(
            "1:episode:hd", WatchProgress("42:episode:hd", 43_000L, 100_000L, false, 1_000L, "actual-event"), ACCOUNT,
        )
        assertEquals("42:episode:4k", parsed.sourceOrigin!!.mediaId)
    }

    @Test fun accountChangeCannotImportAnOldOwnersSourceProof() = runBlocking {
        val access = Access(JSONObject().put("items", JSONArray().put(progress("hd").put("source_origin", origin("4k")))).toString())
        val client = client(access)
        access.active = OTHER_ACCOUNT
        assertTrue(runCatching { client.accountProgress(ACCOUNT, limit = 30) }.exceptionOrNull() is StaleAccountGenerationException)
        assertEquals(0, access.reads)
    }

    private fun selectedRoot() = MediaEntry("42:series:hd-series", 42L, "hd-series", ContentType.SERIES,
        name = "Bad Sisters", metadata = mapOf("openiptv:server_id" to "1:series:hd-series"))

    private fun work(title: String, imdb: String) = JSONObject()
        .put("media_type", "SERIES").put("canonical_title", title).put("year", 2022)
        .put("external_ids", JSONObject().put("tmdb", "124008").put("imdb", imdb))

    private fun exactWork(): JSONObject {
        val identity = work("bad sisters", "tt15469618")
        val root = JSONObject(identity.toString()).put("id", "1:series:hd-series").put("provider_id", 1)
            .put("remote_id", "hd-series").put("name", "Bad Sisters").put("locked", true)
            .put("current_generation", 12)
        return JSONObject().put("revision", 20).put("root", root)
            .put("root_ids", JSONArray().put("1:series:hd-series"))
            .put("witnesses", JSONArray().put(identity).put(work("malas hermanas", "tt0000001")))
    }

    private fun progress(tag: String) = JSONObject()
        .put("media_id", "1:episode:" + tag).put("media_type", "EPISODE")
        .put("position_ms", 43_000).put("duration_ms", 100_000).put("completed", false)
        .put("played_at", TIME).put("event_id", "actual-event")

    private fun origin(tag: String) = JSONObject()
        .put("media_id", "1:episode:" + tag).put("parent_series_id", "1:series:" + tag + "-series")
        .put("provider_id", 1).put("media_type", "EPISODE").put("played_at", TIME)
        .put("event_id", "actual-event").put("available", true)

    @Test fun unchangedHistoryRequiresTheExactRequestedSnapshot() = runBlocking {
        val revision = "a".repeat(64)
        val access = Access(JSONObject().put("unchanged", true).put("snapshot_revision", revision).toString())
        val client = client(access)
        val page = client.accountProgress(ACCOUNT, knownRevision = revision)
        assertTrue(page.unchanged)
        assertTrue(access.lastRead.contains("known_revision=$revision"))
        assertEquals(revision, page.snapshotRevision)
        assertTrue(runCatching { client.accountProgress(ACCOUNT) }.isFailure)
        assertTrue(runCatching { client.accountProgress(ACCOUNT, knownRevision = "b".repeat(64)) }.isFailure)
    }

    private fun client(access: Access, localProvider: Long = 42L) = CatalogServerProviderClient(
        ProviderProfile(id = localProvider, ownerNamespace = ACCOUNT, configurationRevision = 7L,
            name = "Catalog", type = ProviderType.CATALOG_SERVER,
            serverUrl = "https://catalog.example.test"),
        ProviderSecrets(), HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
        accountCatalogAccess = access,
    )

    private class Access(private val body: String) : AccountCatalogAccess {
        var active = ACCOUNT
        var lastRead = ""
        var reads = 0
        override fun isTrustedCatalogBase(catalogBaseUrl: String) = catalogBaseUrl == "https://catalog.example.test"
        override fun activeNamespace(catalogBaseUrl: String) = active
        override fun isActive(namespace: String) = namespace == active
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
            assertEquals(ACCOUNT, expectedNamespace)
            lastRead = url
            reads++
            return AccountCatalogResponse(ACCOUNT, body)
        }
        override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse {
            assertEquals(ACCOUNT, expectedNamespace)
            return AccountCatalogResponse(ACCOUNT, this.body)
        }
    }

    companion object {
        private const val ACCOUNT = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val OTHER_ACCOUNT = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val TIME = "1970-01-01T00:00:01.000Z"
    }
}
