package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONTEXT
import dev.mohamed.openiptv.domain.CatalogExactWorkContext
import dev.mohamed.openiptv.domain.catalogExactWorkContext
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.network.HttpClient
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogSavedEpisodeTransportTest {
    @Test fun oneSelectedEpisodeUsesItsOwnRawServerNamespaceAndKeepsSpecialsAndPlaybackFields() = runBlocking {
        val access = EpisodeAccess()
        val result = requireNotNull(client(access).remoteSeriesEpisode(selected(), "42:episode:pilot"))
        assertEquals(listOf("/v1/media/8:series:lost-4k/episodes/8:episode:pilot"), access.paths)
        assertEquals("42:episode:pilot", result.id)
        assertEquals(42L, result.providerId)
        assertEquals("lost-4k", result.seriesRemoteId)
        assertEquals(0, result.seasonNumber)
        assertEquals(1, result.episodeNumber)
        assertEquals("https://episode.invalid/4k/pilot.mp4", result.streamUrl)
        assertEquals(mapOf("X-Source" to "4k"), result.headers)
        assertEquals(120_000L, result.durationMs)
        assertEquals("8:episode:pilot", result.metadata[CatalogServerProviderClient.METADATA_SERVER_ID])
        assertEquals("8:series:lost-4k", result.metadata[CatalogServerProviderClient.METADATA_PARENT_SERVER_ID])
    }

    @Test fun missingTargetDoesNotFetchTheFullEpisodeListOrBorrowAnOriginOffer() = runBlocking {
        val missing = EpisodeAccess(status = 404)
        assertNull(client(missing).remoteSeriesEpisode(selected(), "42:episode:pilot"))
        assertEquals(1, missing.paths.size)
        val foreign = EpisodeAccess()
        assertTrue(runCatching { client(foreign).remoteSeriesEpisode(selected(), "43:episode:pilot") }
            .exceptionOrNull() is ProviderException)
        assertTrue(foreign.paths.isEmpty())
    }

    @Test fun strictTargetedResponseRejectsForeignParentProviderCoordinatesAndAbsentUrl() = runBlocking {
        val invalid = listOf(
            "id" to "8:episode:another", "provider_id" to 9L, "series_id" to "8:series:another",
            "series_remote_id" to "another", "season_number" to -1, "episode_number" to 0,
            "stream_url" to "",
        )
        for ((key, value) in invalid) {
            val access = EpisodeAccess(body = JSONObject(BODY).put(key, value).toString())
            assertTrue(key, runCatching {
                client(access).remoteSeriesEpisode(selected(), "42:episode:pilot")
            }.exceptionOrNull() is ProviderException)
        }
        for (key in listOf("id", "provider_id", "series_id", "series_remote_id", "season_number", "episode_number")) {
            val response = JSONObject(BODY).apply { remove(key) }.toString()
            assertTrue(key, runCatching {
                client(EpisodeAccess(body = response)).remoteSeriesEpisode(selected(), "42:episode:pilot")
            }.exceptionOrNull() is ProviderException)
        }
    }

    @Test fun aTargetedEpisodeWithContradictoryCurrentRootEvidenceNeverExposesItsUrl() = runBlocking {
        val expected = selected().copy(year = 2004, metadata = selected().metadata + ("tmdb_id" to "4607"))
        val work = JSONObject().put("media_type", "SERIES").put("canonical_title", "dark")
            .put("year", 2017).put("external_ids", JSONObject().put("tmdb", "70523"))
        val currentRoot = JSONObject(work.toString()).put("id", "8:series:lost-4k").put("provider_id", 8L)
            .put("remote_id", "lost-4k").put("name", "Dark").put("locked", false).put("current_generation", 2L)
        val response = JSONObject(BODY).put("name", "Dark pilot")
            .put("stream_url", "https://episode.invalid/dark/pilot.mp4")
            .put("exact_work", JSONObject().put("revision", 20L).put("root", currentRoot)
                .put("root_ids", org.json.JSONArray().put("8:series:lost-4k"))
                .put("witnesses", org.json.JSONArray().put(work)))
        val access = EpisodeAccess(body = response.toString())
        assertEquals("Lost", expected.name)
        assertEquals(2004, expected.year)
        assertEquals("4607", expected.metadata["tmdb_id"])
        // The local root has not yet received its independent metadata refresh. Raw ids,
        // provider, parent and coordinates all still match, but the server changed the show.
        val failure = runCatching { client(access).remoteSeriesEpisode(expected, "42:episode:pilot") }
            .exceptionOrNull()
        assertTrue("Known contradictory current-root evidence must reject the reused episode URL",
            failure is ProviderException)
        assertEquals(listOf("/v1/media/8:series:lost-4k/episodes/8:episode:pilot"), access.paths)
    }

    @Test fun aFullEpisodeCollectionWithContradictoryCurrentRootEvidenceNeverHydratesTheOldShow() = runBlocking {
        val expected = selected().copy(year = 2004, metadata = selected().metadata + ("tmdb_id" to "4607"))
        val work = JSONObject().put("media_type", "SERIES").put("canonical_title", "dark")
            .put("year", 2017).put("external_ids", JSONObject().put("tmdb", "70523"))
        val currentRoot = JSONObject(work.toString()).put("id", "8:series:lost-4k").put("provider_id", 8L)
            .put("remote_id", "lost-4k").put("name", "Dark").put("locked", false).put("current_generation", 2L)
        val episode = JSONObject(BODY).put("name", "Dark pilot")
            .put("stream_url", "https://episode.invalid/dark/full-pilot.mp4")
        val response = JSONObject().put("items", org.json.JSONArray().put(episode)).put("total", 1)
            .put("exact_work", JSONObject().put("revision", 20L).put("root", currentRoot)
                .put("root_ids", org.json.JSONArray().put("8:series:lost-4k"))
                .put("witnesses", org.json.JSONArray().put(work)))
        val access = EpisodeAccess(body = response.toString())
        assertEquals("Lost", expected.name)
        assertEquals(2004, expected.year)
        assertEquals("4607", expected.metadata["tmdb_id"])
        assertEquals("8:episode:pilot", episode.getString("id"))
        assertEquals("8:series:lost-4k", episode.getString("series_id"))
        // The full response must enforce the same selected work as the short target lookup,
        // even when its independent metadata request has not corrected the local root yet.
        val failure = runCatching { client(access).seriesDetails(expected) }.exceptionOrNull()
        assertTrue("A reused full collection must not hydrate Dark URLs under a captured Lost root",
            failure is ProviderException)
        assertEquals(listOf("/v1/media/8:series:lost-4k/episodes"), access.paths)
    }

    @Test fun compatibleNewRootProofTravelsWithTheSelectedEpisodeAndTheFullCollection() = runBlocking {
        val known = selected().copy(year = 2004, metadata = selected().metadata + ("tmdb_id" to "4607"))
        val expected = known.copy(metadata = known.metadata + (CATALOG_EXACT_WORK_CONTEXT to CatalogExactWorkContext(
            10L, known.id, known.providerId, known.exactMediaWorkIdentity(), setOf(known.id),
            setOf(known.exactMediaWorkIdentity()),
        ).metadataJson()))
        val response = JSONObject(BODY).apply { getJSONObject("exact_work").put("revision", 20L) }
        val single = EpisodeAccess(body = response.toString())
        val result = requireNotNull(client(single).remoteSeriesEpisode(expected, "42:episode:pilot"))
        assertEquals(20L, result.currentSeriesRoot!!.catalogExactWorkContext()!!.revision)
        assertEquals(expected.id, result.currentSeriesRoot!!.id)
        assertEquals("https://episode.invalid/4k/pilot.mp4", result.streamUrl)
        assertEquals(mapOf("X-Source" to "4k"), result.headers)
        assertEquals(1, single.paths.size)
        val full = EpisodeAccess(body = JSONObject().put("items", org.json.JSONArray().put(response))
            .put("exact_work", response.getJSONObject("exact_work")).toString())
        val details = client(full).seriesDetails(expected)
        assertEquals(20L, details.series.catalogExactWorkContext()!!.revision)
        assertEquals(result.streamUrl, details.seasons.getValue(0).single().streamUrl)
        assertEquals(listOf("/v1/media/8:series:lost-4k/episodes"), full.paths)
        val older = EpisodeAccess(body = JSONObject(BODY).apply {
            getJSONObject("exact_work").put("revision", 9L)
        }.toString())
        assertTrue(runCatching { client(older).remoteSeriesEpisode(expected, "42:episode:pilot") }
            .exceptionOrNull() is ProviderException)
    }

    @Test fun canonicalTargetContradictionsRejectTheCheckpointButAbsentLegacyHintsRemainUsable() = runBlocking {
        val state = JSONObject(BODY).put("media_id", "8:episode:pilot").put("media_type", "EPISODE")
            .put("parent_series_id", "8:series:lost-4k").put("position_ms", 55_000L)
            .put("duration_ms", 120_000L).put("played_at", "1970-01-01T00:00:02Z").put("event_id", "canonical-target")
        val requested = WatchProgress("42:episode:pilot", 40_000L, 120_000L, false, 1_000L, "requested")
        val invalid = listOf<Pair<String, Any>>("media_id" to "8:episode:foreign", "media_type" to "MOVIE",
            "parent_series_id" to "8:series:foreign", "season_number" to -1, "episode_number" to 0)
        for ((key, value) in invalid) {
            val access = EpisodeAccess(progressBody = JSONObject().put("state",
                JSONObject(state.toString()).put(key, value)).toString())
            assertTrue(key, runCatching { client(access).pushProgress("8:episode:pilot", requested, ACCOUNT) }
                .exceptionOrNull() is ProviderException)
            assertEquals(1, access.paths.size)
        }
        val valid = client(EpisodeAccess(progressBody = JSONObject().put("state", state).toString()))
            .pushProgress("8:episode:pilot", requested, ACCOUNT)
        assertEquals(55_000L, valid.positionMs)
        assertEquals(0, valid.episodeTarget!!.snapshot.seasonNumber)
        assertEquals(1, valid.episodeTarget!!.snapshot.episodeNumber)
        assertEquals("42:series:lost-4k", valid.episodeTarget!!.snapshot.rootMediaId)
        val legacy = JSONObject(state.toString()).apply { remove("season_number"); remove("episode_number") }
        val fallback = client(EpisodeAccess(progressBody = JSONObject().put("state", legacy).toString()))
            .pushProgress("8:episode:pilot", requested, ACCOUNT)
        assertEquals(55_000L, fallback.positionMs)
        assertNull(fallback.episodeTarget)
        assertNotNull(fallback.exactWorkRoot)
    }

    @Test fun malformedPresentRootProofCannotFallBackToAnotherRead() = runBlocking {
        for (proof in listOf<Any>("invalid", JSONObject())) {
            val access = EpisodeAccess(body = JSONObject(BODY).put("exact_work", proof).toString())
            assertTrue(runCatching { client(access).remoteSeriesEpisode(selected(), "42:episode:pilot") }
                .exceptionOrNull() is ProviderException)
            assertEquals(listOf("/v1/media/8:series:lost-4k/episodes/8:episode:pilot"), access.paths)
        }
    }

    @Test fun legacyEpisodeResponsesValidateOneCurrentRootAndNeverLoadTheWholeList() = runBlocking {
        val legacy = JSONObject(BODY).apply { remove("exact_work") }.toString()
        val root = JSONObject().put("id", "8:series:lost-4k").put("provider_id", 8L)
            .put("remote_id", "lost-4k").put("type", "SERIES").put("name", "Lost")
            .put("year", 2004).put("active", true).toString()
        val access = EpisodeAccess(body = legacy, rootBody = root)
        assertEquals("https://episode.invalid/4k/pilot.mp4",
            client(access).remoteSeriesEpisode(selected(), "42:episode:pilot")!!.streamUrl)
        assertEquals(listOf("/v1/media/8:series:lost-4k/episodes/8:episode:pilot",
            "/v1/media/8:series:lost-4k"), access.paths)
        val dark = EpisodeAccess(body = legacy, rootBody = JSONObject(root).put("name", "Dark").put("year", 2017).toString())
        assertTrue(runCatching { client(dark).remoteSeriesEpisode(selected().copy(year = 2004), "42:episode:pilot") }
            .exceptionOrNull() is ProviderException)
        val retired = EpisodeAccess(body = legacy, rootBody = JSONObject(root).put("active", false).toString())
        assertTrue(runCatching { client(retired).remoteSeriesEpisode(selected(), "42:episode:pilot") }
            .exceptionOrNull() is ProviderException)
    }

    @Test fun accountChangeBeforeOrDuringTheOneEpisodeReadRejectsItsResult() = runBlocking {
        val before = EpisodeAccess()
        val staleClient = client(before)
        before.active = OTHER
        assertTrue(runCatching { staleClient.remoteSeriesEpisode(selected(), "42:episode:pilot") }
            .exceptionOrNull() is StaleAccountGenerationException)
        assertTrue(before.paths.isEmpty())
        val during = EpisodeAccess(switchDuringRead = true)
        assertTrue(runCatching { client(during).remoteSeriesEpisode(selected(), "42:episode:pilot") }
            .exceptionOrNull() is StaleAccountGenerationException)
        assertEquals(1, during.paths.size)
    }

    private fun selected() = MediaEntry(
        id = "42:series:lost-4k", providerId = 42L, remoteId = "lost-4k",
        type = ContentType.SERIES, name = "Lost",
        metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "8:series:lost-4k",
            CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to "8"),
    )

    private fun client(access: EpisodeAccess) = CatalogServerProviderClient(
        ProviderProfile(id = 42L, ownerNamespace = ACCOUNT, name = "Catalog",
            type = ProviderType.CATALOG_SERVER, serverUrl = "https://saved.example.test"),
        ProviderSecrets(), HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
        accountCatalogAccess = access,
    )

    private class EpisodeAccess(
        private val status: Int = 200,
        private val body: String = BODY,
        private val switchDuringRead: Boolean = false,
        private val rootBody: String? = null,
        private val progressBody: String? = null,
    ) : AccountCatalogAccess {
        var active = ACCOUNT
        val paths = mutableListOf<String>()
        override fun isTrustedCatalogBase(catalogBaseUrl: String) = catalogBaseUrl == "https://saved.example.test"
        override fun activeNamespace(catalogBaseUrl: String) = active
        override fun isActive(namespace: String) = namespace == active
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
            assertEquals(ACCOUNT, expectedNamespace)
            paths += URI(url).path
            if (status != 200) throw AccountCatalogHttpException(status, retryable = false)
            if (switchDuringRead) active = OTHER
            return AccountCatalogResponse(ACCOUNT,
                if (URI(url).path == "/v1/media/8:series:lost-4k") rootBody ?: error("Unexpected root fallback") else body)
        }
        override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse {
            assertEquals(ACCOUNT, expectedNamespace)
            paths += URI(url).path
            return AccountCatalogResponse(ACCOUNT, progressBody ?: error("A saved target read must not send progress"))
        }
    }

    companion object {
        private const val ACCOUNT = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val OTHER = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val BODY = """{"id":"8:episode:pilot","provider_id":8,"series_id":"8:series:lost-4k",
            "series_remote_id":"lost-4k","season_number":0,"episode_number":1,"name":"Pilot",
            "stream_url":"https://episode.invalid/4k/pilot.mp4","duration_ms":120000,"headers":{"X-Source":"4k"},
            "exact_work":{"revision":10,"root":{"id":"8:series:lost-4k","provider_id":8,"media_type":"SERIES",
            "remote_id":"lost-4k","name":"Lost","canonical_title":"lost","year":2004,"external_ids":{"tmdb":"4607"},
            "locked":false,"current_generation":1},"root_ids":["8:series:lost-4k"],
            "witnesses":[{"media_type":"SERIES","canonical_title":"lost","year":2004,"external_ids":{"tmdb":"4607"}}]}}"""
    }
}
