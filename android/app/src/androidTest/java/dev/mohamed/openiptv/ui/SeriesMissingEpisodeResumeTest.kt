package dev.mohamed.openiptv.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.PlaybackOriginEvidence
import dev.mohamed.openiptv.domain.catalogExactWorkContext
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class SeriesMissingEpisodeResumeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun savedResumeHydratesOnlyItsLostEpisodeBeforeFullEpisodesOrVersionsComplete() =
        verifySavedResume(withoutRetainedIdentity = false)

    @Test
    fun canonicalProgressWithoutRetainedChildIdentityRecoversItsSelectedEpisodeBeforeFullLoadingCompletes() =
        verifySavedResume(withoutRetainedIdentity = true)

    @Test
    fun savedResumeSurvivesFullEpisodeListFailureWhileVersionsStayPending() =
        verifySavedResume(withoutRetainedIdentity = false, fullListFails = true)

    private fun verifySavedResume(withoutRetainedIdentity: Boolean, fullListFails: Boolean = false) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        // Exercise real guest canonical progress ingress without changing any account lease.
        assertEquals(LEGACY_PERSONALIZATION_NAMESPACE, repository.personalizationBoundary.value.namespace)
        val originalSettings = repository.settings.settings.value
        val providers = mutableListOf<Long>()
        val store = ViewModelStore()
        val server = HeldVersionsServer(holdEpisodeResponses = true,
            holdSingleEpisodeResponses = fullListFails).apply {
            if (fullListFails) episodesStatusCode = 503
        }
        val mounted = mutableStateOf(true)
        var contentMounted = false
        var viewModel: AppViewModel? = null
        var selectedEpisodeId: String? = null
        try {
            val source = withContext(Dispatchers.IO) {
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF,
                    useExternalPlayer = false, lastSelectedProviderId = null) }
                repository.providersSnapshot().filter { it.name.startsWith(PROVIDER_PREFIX) }
                    .forEach { repository.deleteProvider(it.id) }
                val providerId = repository.saveProvider(
                    ProviderProfile(name = PROVIDER_PREFIX + " selected 4K",
                        type = ProviderType.CATALOG_SERVER, serverUrl = server.baseUrl),
                    ProviderSecrets(), syncImmediately = false,
                ).providerId.also { providers.add(it) }
                val root = MediaEntry(providerId.toString() + ":series:selected", providerId,
                    "selected", ContentType.SERIES, name = SHOW_NAME, year = 2024, metadata = mapOf(
                        "tmdb_id" to "910032",
                        CatalogServerProviderClient.METADATA_SERVER_ID to SERVER_ROOT_ID,
                        CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to SERVER_PROVIDER_ID.toString()))
                val episode = Episode(providerId.toString() + ":episode:selected-1-1", providerId,
                    root.remoteId, 1, 1, "Saved selected 4K episode",
                    "https://missing-episode.invalid/selected-4k.mp4", durationMs = 120_000L,
                    metadata = mapOf(
                        CatalogServerProviderClient.METADATA_SERVER_ID to SERVER_EPISODE_ID,
                        CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to SERVER_PROVIDER_ID.toString(),
                        CatalogServerProviderClient.METADATA_PARENT_SERVER_ID to SERVER_ROOT_ID))
                val originalRoot = if (withoutRetainedIdentity) root.copy(
                    id = providerId.toString() + ":series:original", remoteId = "original",
                    metadata = root.metadata + (CatalogServerProviderClient.METADATA_SERVER_ID to SERVER_ORIGINAL_ROOT_ID),
                ) else null
                val originalEpisode = originalRoot?.let { parent -> episode.copy(
                    id = providerId.toString() + ":episode:original-1-1", seriesRemoteId = parent.remoteId,
                    streamUrl = "https://missing-episode.invalid/original.mp4",
                    metadata = episode.metadata + mapOf(
                        CatalogServerProviderClient.METADATA_SERVER_ID to SERVER_ORIGINAL_EPISODE_ID,
                        CatalogServerProviderClient.METADATA_PARENT_SERVER_ID to SERVER_ORIGINAL_ROOT_ID),
                ) }
                repository.database.replaceCatalog(providerId, emptyList(), listOfNotNull(root, originalRoot))
                if (originalRoot != null && originalEpisode != null) {
                    repository.database.upsertSeriesEpisodes(originalRoot, mapOf(1 to listOf(originalEpisode)),
                        completeSnapshot = false)
                }
                repository.database.upsertSeriesEpisodes(root, mapOf(1 to listOf(episode)),
                    completeSnapshot = false)
                val profile = requireNotNull(repository.database.provider(providerId))
                assertTrue(repository.database.updateProviderSync(providerId, profile.configurationRevision, 0L, null))
                val initialAt = System.currentTimeMillis() - 60_000L
                val saved = requireNotNull(repository.database.updateHistory(episode.id,
                    55_000L, 120_000L, ended = false, playedAt = initialAt))
                assertTrue(saved.queuedForServer)
                assertEquals(listOf(SERVER_EPISODE_ID),
                    repository.database.pendingProgressMutations(providerId).map { it.serverMediaId })
                // Lose only the playable cache row. Durable progress, its exact root/coordinate
                // evidence, and the genuine pending canonical request remain intact.
                assertTrue(repository.database.deleteMediaSnapshot(episode.id, providerId,
                    profile.configurationRevision))
                assertNull(repository.database.mediaById(episode.id))
                assertEquals(55_000L, repository.database.watchProgress(episode.id)?.positionMs)
                assertNull(repository.cachedSeriesDetails(root.id))
                if (withoutRetainedIdentity) {
                    val original = requireNotNull(originalEpisode)
                    val db = repository.database.writableDatabase
                    db.beginTransaction()
                    try {
                        // This fixture removes only its owned child evidence/checkpoints. A
                        // zero-progress ownership placeholder remains for genuine guest ACK
                        // ingress; an entirely absent owner is a separate import boundary.
                        db.execSQL("DELETE FROM media_work_identity WHERE media_id=? AND provider_id=?",
                            arrayOf<Any>(episode.id, providerId))
                        db.execSQL("DELETE FROM progress_work_sources WHERE media_id IN (?,?) AND account_namespace=?",
                            arrayOf(episode.id, original.id, LEGACY_PERSONALIZATION_NAMESPACE))
                        db.execSQL("UPDATE media_user_state SET resume_position_ms=0,last_played_at=NULL," +
                            "progress_position_ms=0,duration_ms=0,completed=0,progress_updated_at=0," +
                            "progress_event_id='',feed_removed=0,feed_reconciled_at=0 WHERE media_id IN (?,?) AND provider_id=?",
                            arrayOf<Any>(episode.id, original.id, providerId))
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                    assertNull(repository.database.watchProgress(episode.id))
                    assertNull(repository.database.watchProgress(original.id))
                    assertNull(repository.database.playbackSourceOrigin(episode.id))
                    assertNull(repository.database.playbackSourceOrigin(original.id))
                    assertTrue(db.rawQuery("SELECT 1 FROM media_work_identity WHERE media_id=?",
                        arrayOf(episode.id)).use { it.count == 0 })
                    assertEquals(listOf(SERVER_EPISODE_ID),
                        repository.database.pendingProgressMutations(providerId).map { it.serverMediaId })
                    assertNotNull(repository.database.mediaById(original.id))
                    assertNull(repository.database.mediaById(episode.id))
                    assertNull(repository.cachedSeriesDetails(root.id))
                }
                val canonicalAt = initialAt + 1_000L
                val timestamp = Instant.ofEpochMilli(canonicalAt).toString()
                val originEpisodeId = if (withoutRetainedIdentity) SERVER_ORIGINAL_EPISODE_ID else SERVER_EPISODE_ID
                val originRootId = if (withoutRetainedIdentity) SERVER_ORIGINAL_ROOT_ID else SERVER_ROOT_ID
                val canonical = JSONObject()
                    .put("position_ms", 55_000L).put("duration_ms", 120_000L)
                    .put("completed", false).put("removed", false).put("played_at", timestamp)
                    .put("event_id", "missing-cache-canonical")
                    .put("source_origin", JSONObject().put("media_id", originEpisodeId)
                        .put("provider_id", SERVER_PROVIDER_ID).put("media_type", ContentType.EPISODE.name)
                        .put("parent_series_id", originRootId).put("played_at", timestamp)
                        .put("event_id", "missing-cache-canonical").put("available", true))
                if (withoutRetainedIdentity) {
                    val work = JSONObject().put("media_type", ContentType.SERIES.name)
                        .put("canonical_title", "Missing episode resume fixture").put("year", 2024)
                        .put("external_ids", JSONObject().put("tmdb", "910032"))
                    val currentRoot = JSONObject(work.toString()).put("id", SERVER_ROOT_ID)
                        .put("provider_id", SERVER_PROVIDER_ID).put("remote_id", root.remoteId)
                        .put("name", SHOW_NAME).put("locked", false).put("current_generation", 1L)
                    canonical.put("media_id", SERVER_EPISODE_ID).put("media_type", ContentType.EPISODE.name)
                        .put("parent_series_id", SERVER_ROOT_ID).put("season_number", 1).put("episode_number", 1)
                        .put("exact_work", JSONObject().put("revision", 10L).put("root", currentRoot)
                            .put("root_ids", JSONArray(listOf(SERVER_ROOT_ID, SERVER_ORIGINAL_ROOT_ID)))
                            .put("witnesses", JSONArray().put(work)))
                }
                server.progressBodies = mapOf(SERVER_EPISODE_ID to JSONObject().put("state", canonical).toString())
                repository.drainProgressOutbox(providerId, LEGACY_PERSONALIZATION_NAMESPACE)
                assertTrue(server.requestedPaths.contains(
                    "/v1/progress/" + UrlTools.encodePathSegment(SERVER_EPISODE_ID)))
                assertTrue(repository.database.pendingProgressMutations(providerId).isEmpty())
                assertEquals(55_000L, repository.database.watchProgress(episode.id)?.positionMs)
                assertEquals("missing-cache-canonical", repository.database.watchProgress(episode.id)?.eventId)
                if (withoutRetainedIdentity) {
                    val origin = requireNotNull(repository.database.playbackSourceOrigin(episode.id))
                    assertEquals(PlaybackOriginEvidence.REMOTE, origin.evidence)
                    assertEquals(requireNotNull(originalEpisode).id, origin.mediaId)
                    assertEquals(requireNotNull(originalRoot).id, origin.parentSeriesMediaId)
                    assertEquals(10L, requireNotNull(repository.cachedMedia(root.id)?.catalogExactWorkContext()).revision)
                    // Canonical target facts are unavailable identity evidence, never a playable row.
                    repository.database.readableDatabase.rawQuery(
                        "SELECT * FROM media_work_identity WHERE media_id=?", arrayOf(episode.id),
                    ).use { cursor ->
                        assertEquals(1, cursor.count)
                        assertTrue(cursor.moveToFirst())
                        assertEquals(providerId, cursor.getLong(cursor.getColumnIndexOrThrow("provider_id")))
                        assertEquals(profile.configurationRevision,
                            cursor.getLong(cursor.getColumnIndexOrThrow("configuration_revision")))
                        assertEquals(root.id, cursor.getString(cursor.getColumnIndexOrThrow("root_media_id")))
                        assertEquals(ContentType.EPISODE.name, cursor.getString(cursor.getColumnIndexOrThrow("content_type")))
                        assertEquals(1, cursor.getInt(cursor.getColumnIndexOrThrow("season_number")))
                        assertEquals(1, cursor.getInt(cursor.getColumnIndexOrThrow("episode_number")))
                        assertEquals(0, cursor.getInt(cursor.getColumnIndexOrThrow("episode_available")))
                    }
                }
                assertNull("Progress import must not invent a playable episode row",
                    repository.database.mediaById(episode.id))
                assertNull(repository.cachedSeriesDetails(root.id))
                // The existing single-target backend route has the real selected offer. It
                // answers independently while the full episode list and alternatives wait.
                server.mediaBodies = mapOf(
                    SERVER_ROOT_ID to JSONObject().put("id", SERVER_ROOT_ID)
                        .put("provider_id", SERVER_PROVIDER_ID).put("remote_id", root.remoteId)
                        .put("type", ContentType.SERIES.name).put("name", SHOW_NAME)
                        .put("year", 2024).put("presentation", JSONObject()
                            .put("canonical_title", "Missing episode resume fixture"))
                        .put("external_ids", JSONObject().put("tmdb", "910032")).toString(),
                )
                server.singleEpisodeBodies = mapOf(
                    "/v1/media/" + UrlTools.encodePathSegment(SERVER_ROOT_ID) + "/episodes/" +
                        UrlTools.encodePathSegment(SERVER_EPISODE_ID) to JSONObject().put("id", SERVER_EPISODE_ID)
                        .put("provider_id", SERVER_PROVIDER_ID).put("series_id", SERVER_ROOT_ID)
                        .put("series_remote_id", root.remoteId).put("season_number", 1).put("episode_number", 1)
                        .put("name", episode.name).put("stream_url", episode.streamUrl)
                        .put("duration_ms", episode.durationMs).put("headers", JSONObject()).toString(),
                )
                selectedEpisodeId = episode.id
                root to episode
            }
            instrumentation.runOnMainSync {
                viewModel = AppViewModel(app).also { store.put("missing-episode-resume", it) }
            }
            val active = requireNotNull(viewModel)
            withTimeout(15_000L) { active.state.first { it.initialized } }
            instrumentation.runOnMainSync {
                active.selectProvider(source.first.providerId)
                active.openDetails(source.first.id)
            }
            val account = repository.personalizationBoundary.value
            withTimeout(15_000L) {
                active.state.first { state ->
                    state.route == AppRoute.Details(source.first.id) &&
                        state.details.entry?.id == source.first.id && !state.details.loading &&
                        state.details.seriesLoading && state.details.seriesVersionsLoading
                }
                server.episodesEntered.await()
                server.entered.await()
            }
            assertFalse(server.episodesResponseReleased.get())
            assertFalse(server.responseReleased.get())
            assertTrue(server.episodesWaitingRequests.get() > 0)
            assertTrue(server.waitingRequests.get() > 0)
            compose.setContent {
                if (mounted.value) {
                    val state by active.state.collectAsState()
                    CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                        OpenIptvTheme(dynamic = false) { DetailsScreen(state.details, active) }
                    }
                }
            }
            contentMounted = true
            val fullListError = if (fullListFails) {
                withTimeout(15_000L) { server.singleEpisodeEntered.await() }
                server.releaseEpisodes()
                val failed = withTimeout(15_000L) {
                    active.state.first { it.details.seriesError != null && !it.details.seriesLoading }
                }
                assertNull("The one-target response must still be held", failed.details.series)
                assertTrue("Related discovery must remain pending", failed.details.seriesVersionsLoading)
                server.releaseSingleEpisode()
                failed.details.seriesError
            } else null
            val ready = withTimeoutOrNull(5_000L) {
                active.state.first { state ->
                    state.route == AppRoute.Details(source.first.id) &&
                        state.details.series?.preferredEpisode()?.id == source.second.id
                }
            }
            assertNotNull(if (withoutRetainedIdentity)
                "A canonical checkpoint without retained child identity must recover its selected target"
                else "A saved checkpoint must recover its selected episode without waiting for the full list", ready)
            if (fullListFails) {
                assertEquals("The full-list error stays visible and retryable", fullListError,
                    requireNotNull(ready).details.seriesError)
                assertFalse(ready.details.seriesLoading)
                assertFalse(ready.details.seriesQueueComplete)
            }
            compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction)
                .assertIsDisplayed().assertIsEnabled().assertTextEquals("Resume S1 E1").performClick()
            val playingState = withTimeout(15_000L) {
                active.state.first { it.route == AppRoute.Player && it.currentPlayback?.mediaId == source.second.id }
            }
            val playing = requireNotNull(playingState.currentPlayback)
            assertEquals(source.second.streamUrl, playing.uri)
            assertEquals(source.first.id, playing.parentSeriesMediaId)
            assertEquals(source.first.providerId, playingState.selectedProviderId)
            assertEquals(45_000L, playing.startPositionMs)
            assertEquals(55_000L, playing.resumeCheckpointMs)
            assertEquals(account.namespace, playing.progressAccountNamespace)
            assertEquals(account.epoch, playing.progressAccountEpoch)
            assertEquals(source.second.id, playing.progressSourceSnapshot?.mediaId)
            assertEquals(source.first.id, playing.progressSourceSnapshot?.rootMediaId)
            assertEquals(source.first.providerId, playing.progressSourceSnapshot?.providerId)
            assertEquals(listOf(source.second.id), playing.episodeQueue.map(Episode::id))
            assertFalse(playing.episodeQueueComplete)
            assertTrue("Recover only the selected saved episode through the existing single-target route",
                server.requestedPaths.contains("/v1/media/" + UrlTools.encodePathSegment(SERVER_ROOT_ID) +
                    "/episodes/" + UrlTools.encodePathSegment(SERVER_EPISODE_ID)))
            assertEquals(fullListFails, server.episodesResponseReleased.get())
            assertFalse(server.responseReleased.get())
            if (!fullListFails) assertTrue(server.episodesWaitingRequests.get() > 0)
            assertTrue(server.waitingRequests.get() > 0)
        } finally {
            server.release()
            try {
                if (contentMounted) {
                    compose.runOnUiThread { mounted.value = false }
                    compose.waitForIdle()
                }
                instrumentation.runOnMainSync {
                    store.clear()
                    if (selectedEpisodeId != null && PlaybackRuntime.current.value?.mediaId == selectedEpisodeId) {
                        PlaybackRuntime.stopPlayer()
                        PlaybackRuntime.clear()
                    }
                }
                withContext(Dispatchers.IO) { providers.forEach { repository.deleteProvider(it) } }
                repository.settings.update { originalSettings }
            } finally {
                server.close()
            }
        }
    }

    private companion object {
        const val PROVIDER_PREFIX = "Missing episode resume test"
        const val SHOW_NAME = "Missing episode resume fixture (2024) [4K]"
        const val SERVER_PROVIDER_ID = 910032L
        const val SERVER_ROOT_ID = "910032:series:selected"
        const val SERVER_EPISODE_ID = "910032:episode:selected-1-1"
        const val SERVER_ORIGINAL_ROOT_ID = "910032:series:original"
        const val SERVER_ORIGINAL_EPISODE_ID = "910032:episode:original-1-1"
    }
}
