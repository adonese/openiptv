package dev.mohamed.openiptv.ui

import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.IptvRepository
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.URLDecoder
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Movie Details › Other versions through the real repository and database: the catalog's
 * best-first order survives caching, the burned-in hint survives too, a copy picked from the
 * list resumes where the watched copy stopped, and an older catalog simply lists none.
 */
@RunWith(AndroidJUnit4::class)
class MovieVersionsRepositoryTest {
    @Test
    fun copiesKeepTheCatalogsOrderAndThePickedCopyResumesTheWatchedOne() = runBlocking {
        withFixture { app, repository, server, catalogId ->
            val watched = movie(catalogId, "sil-gr", "GR - Son-In-Law (2026)")
            // The database already knows the copies in another order than the catalog serves.
            val al = movie(catalogId, "a-sil-al", "AL - Son-In-Law (2026)")
            val nf = movie(catalogId, "m-sil-nf", "NF - Son-in-Law (2026)")
            val fourK = movie(catalogId, "z-sil-4k", "4K-NF - Son-in-Law (2026)")
            withContext(Dispatchers.IO) {
                repository.database.replaceCatalog(catalogId, emptyList(), listOf(watched, al, nf, fourK))
                // The viewer watched 7.6 minutes of the Greek copy before looking for another.
                repository.updateHistory(watched.id, 456_000L, 6_000_000L, ended = false)
            }
            server.versionsBody = versionsBody(fourK to null, nf to null, al to "sq")
            server.serve(watched to "el", fourK to null, nf to null, al to "sq")

            val versions = withContext(Dispatchers.IO) { repository.seriesVersions(watched.id) }
            assertEquals(listOf(fourK.id, nf.id, al.id), versions.map(MediaEntry::id))
            assertEquals(listOf(fourK.id, nf.id, al.id),
                withContext(Dispatchers.IO) { repository.cachedSeriesVersions(watched.id) }.map(MediaEntry::id))
            assertEquals("Likely Albanian subtitles burned in", versions.last().burnedInSubtitleWarning())
            assertEquals(null, versions.first().burnedInSubtitleWarning())
            assertTrue(server.requestedPaths.any {
                URLDecoder.decode(it, "UTF-8") == "/v1/media/910000:movie:sil-gr/versions"
            })

            // Progress is shared across exact copies: the 4K copy resumes at the Greek copy's point.
            val picked = withContext(Dispatchers.IO) { requireNotNull(repository.cachedMedia(fourK.id)) }
            assertEquals(456_000L, picked.resumePositionMs)
            assertEquals("Resume", picked.movieDetailsActionState().primaryLabel)
            val playback = withContext(Dispatchers.IO) { repository.playback(fourK.id) }
            assertEquals(fourK.id, playback.mediaId)
            assertEquals(fourK.streamUrl, playback.uri)
            assertEquals(456_000L, playback.resumeCheckpointMs)

            // Details publishes the same list, best first, for More › Other versions.
            val store = ViewModelStore()
            try {
                var viewModel: AppViewModel? = null
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    viewModel = AppViewModel(app).also { store.put("movie-versions", it) }
                }
                val active = requireNotNull(viewModel)
                withTimeout(15_000L) { active.state.first { it.initialized } }
                InstrumentationRegistry.getInstrumentation().runOnMainSync { active.openDetails(watched.id) }
                val details = withTimeout(15_000L) {
                    active.state.first {
                        it.route == AppRoute.Details(watched.id) && it.details.entry?.id == watched.id &&
                            !it.details.seriesVersionsLoading && it.details.seriesVersions.size == 3
                    }.details
                }
                assertEquals(listOf(fourK.id, nf.id, al.id), details.seriesVersions.map(MediaEntry::id))
                assertEquals(null, details.seriesVersionsError)
                // Picking the 4K row opens its Details, whose primary action resumes.
                InstrumentationRegistry.getInstrumentation().runOnMainSync { active.openDetails(fourK.id) }
                val pickedDetails = withTimeout(15_000L) {
                    active.state.first {
                        it.route == AppRoute.Details(fourK.id) && it.details.entry?.id == fourK.id &&
                            !it.details.seriesVersionsLoading
                    }.details
                }
                assertEquals(456_000L, pickedDetails.entry?.resumePositionMs)
                assertTrue(pickedDetails.seriesVersions.any { it.id == watched.id })
            } finally {
                InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
            }
        }
    }

    @Test
    fun resumeOpensTheMovieWhileItsOtherVersionsAreStillLoading() = runBlocking {
        withFixture(holdVersions = true) { app, repository, server, catalogId ->
            val watched = movie(catalogId, "held-gr", "GR - Son-In-Law (2026)")
            withContext(Dispatchers.IO) {
                repository.database.replaceCatalog(catalogId, emptyList(), listOf(watched))
                repository.updateHistory(watched.id, 456_000L, 6_000_000L, ended = false)
            }
            server.serve(watched to "el")
            val store = ViewModelStore()
            try {
                var viewModel: AppViewModel? = null
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    viewModel = AppViewModel(app).also { store.put("movie-versions-held", it) }
                }
                val active = requireNotNull(viewModel)
                withTimeout(15_000L) { active.state.first { it.initialized } }
                InstrumentationRegistry.getInstrumentation().runOnMainSync { active.openDetails(watched.id) }
                withTimeout(15_000L) { server.entered.await() }
                val details = withTimeout(15_000L) {
                    active.state.first {
                        it.route == AppRoute.Details(watched.id) && it.details.entry?.id == watched.id &&
                            it.details.seriesVersionsLoading
                    }.details
                }
                val entry = requireNotNull(details.entry)
                assertEquals(456_000L, entry.resumePositionMs)
                // The Details Resume action's own call, without mounting a player.
                InstrumentationRegistry.getInstrumentation().runOnMainSync { active.requestPlay(entry) }
                val playing = withTimeout(15_000L) {
                    active.state.first { it.route == AppRoute.Player && it.currentPlayback?.mediaId == watched.id }
                }.currentPlayback!!
                assertFalse("Resume must open while /versions is still held", server.responseReleased.get())
                assertEquals(watched.streamUrl, playing.uri)
                assertEquals(456_000L, playing.resumeCheckpointMs)
            } finally {
                server.release()
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    store.clear()
                    if (PlaybackRuntime.current.value?.mediaId == watched.id) {
                        PlaybackRuntime.stopPlayer()
                        PlaybackRuntime.clear()
                    }
                }
            }
        }
    }

    @Test
    fun anOlderCatalogThatCannotListAMoviesCopiesShowsNoneWithoutAnError() = runBlocking {
        for (status in listOf(400, 404, 405)) {
            withFixture { _, repository, server, catalogId ->
                val selected = movie(catalogId, "lonely-$status", "EN - Back to the Future (1985)", tmdb = "105")
                withContext(Dispatchers.IO) { repository.database.replaceCatalog(catalogId, emptyList(), listOf(selected)) }
                server.versionsStatusCode = status
                server.serve(selected to null)
                server.versionsBody = """{"error":"media is not a series"}"""

                val versions = withContext(Dispatchers.IO) { repository.seriesVersions(selected.id) }

                assertTrue("status $status", versions.isEmpty())
                assertEquals(1, server.versionsRequests.get())
                // Unlike series, a movie never falls back to reading the whole catalog.
                assertFalse(server.requestedPaths.any { it == "/v1/media" })
            }
        }
    }

    private suspend fun withFixture(
        holdVersions: Boolean = false,
        block: suspend (OpenIptvApplication, IptvRepository, HeldVersionsServer, Long) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val providers = mutableListOf<Long>()
        val server = HeldVersionsServer(holdResponses = holdVersions)
        try {
            val catalogId = withContext(Dispatchers.IO) {
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF,
                    useExternalPlayer = false, lastSelectedProviderId = null) }
                repository.providersSnapshot().filter { it.name.startsWith(PROVIDER_PREFIX) }
                    .forEach { repository.deleteProvider(it.id) }
                val id = repository.saveProvider(ProviderProfile(name = "$PROVIDER_PREFIX catalog",
                    type = ProviderType.CATALOG_SERVER, serverUrl = server.baseUrl), ProviderSecrets(),
                    syncImmediately = false).providerId.also { providers.add(it) }
                val profile = requireNotNull(repository.database.provider(id))
                assertTrue(repository.database.updateProviderSync(id, profile.configurationRevision,
                    System.currentTimeMillis(), null))
                id
            }
            block(app, repository, server, catalogId)
        } finally {
            server.release()
            try {
                withContext(Dispatchers.IO) { providers.forEach { repository.deleteProvider(it) } }
                repository.settings.update { originalSettings }
            } finally {
                server.close()
            }
        }
    }

    private fun movie(catalogId: Long, remoteId: String, name: String, tmdb: String = TMDB_ID) = MediaEntry(
        id = "$catalogId:movie:$remoteId", providerId = catalogId, remoteId = remoteId, type = ContentType.MOVIE,
        name = name, year = 2026, durationMs = 6_000_000L,
        streamUrl = "https://movie-versions.invalid/$remoteId.mkv",
        metadata = mapOf(
            CatalogServerProviderClient.METADATA_SERVER_ID to "$SERVER_PROVIDER_ID:movie:$remoteId",
            CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to SERVER_PROVIDER_ID.toString(),
            "tmdb_id" to tmdb,
        ),
    )

    /** The catalog's response: copies in its order, each with an optional burned-in language. */
    private fun versionsBody(vararg copies: Pair<MediaEntry, String?>): String = JSONObject().put("items",
        JSONArray().apply { copies.forEach { (copy, burnedIn) -> put(serverMedia(copy, burnedIn)) } }).toString()

    private fun serverMedia(copy: MediaEntry, burnedIn: String? = null): JSONObject = JSONObject()
        .put("id", copy.metadata.getValue(CatalogServerProviderClient.METADATA_SERVER_ID))
        .put("provider_id", SERVER_PROVIDER_ID)
        .put("remote_id", copy.remoteId)
        .put("type", "MOVIE")
        .put("name", copy.name)
        .put("year", 2026)
        .put("duration_ms", 6_000_000L)
        .put("stream_url", copy.streamUrl)
        .put("external_ids", JSONObject().put("tmdb", copy.metadata.getValue("tmdb_id")))
        .apply {
            if (burnedIn != null) put("presentation", JSONObject().put("subtitle_hint", JSONObject()
                .put("burned_in", "LIKELY").put("languages", JSONArray().put(burnedIn))
                .put("provenance", "provider_market_sample")))
        }

    /** Details refreshes its card from the catalog; serve each copy as it is stored. */
    private fun HeldVersionsServer.serve(vararg copies: Pair<MediaEntry, String?>) {
        mediaBodies = copies.associate { (copy, burnedIn) ->
            copy.metadata.getValue(CatalogServerProviderClient.METADATA_SERVER_ID) to serverMedia(copy, burnedIn).toString()
        }
    }

    private companion object {
        const val PROVIDER_PREFIX = "Movie versions repository test"
        const val TMDB_ID = "2026110601"
        const val SERVER_PROVIDER_ID = 910000L
    }
}
