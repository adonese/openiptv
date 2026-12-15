package dev.mohamed.openiptv.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteCursor
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.CanonicalEpisodeTarget
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.CatalogExactWorkContext
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONTEXT
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONFIGURATION_REVISION
import dev.mohamed.openiptv.domain.catalogExactWorkContext
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.exactMediaWorkMatchContext
import dev.mohamed.openiptv.domain.groupedExactMediaCandidates
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.PersonalizedFeed
import dev.mohamed.openiptv.domain.PlaybackSourceOrigin
import dev.mohamed.openiptv.domain.PlaybackOriginEvidence
import dev.mohamed.openiptv.ui.visibleContinuationSections
import dev.mohamed.openiptv.ui.HeldVersionsServer
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.provider.ProviderFactory
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.playbackProgressSourceSnapshot
import java.io.File
import java.util.UUID
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExactVersionProgressPersistenceTest {
    private lateinit var context: TempDatabaseContext
    private lateinit var database: IptvDatabase

    @Before fun setUp() {
        context = TempDatabaseContext(InstrumentationRegistry.getInstrumentation().targetContext)
        database = IptvDatabase(context)
    }

    @After fun tearDown() {
        database.close()
        context.deleteAll()
    }

    @Test fun canonicalGuestProgressWithoutChildIdentityBindsItsSelectedTargetInsteadOfItsActualSource() =
        verifyColdCanonicalTarget(removeOwnerPlaceholder = false)

    @Test fun canonicalGuestProgressWithoutAChildIdentityOrOwnershipPlaceholderBindsOnlyItsVerifiedTarget() =
        verifyColdCanonicalTarget(removeOwnerPlaceholder = true)

    private fun verifyColdCanonicalTarget(removeOwnerPlaceholder: Boolean) = runBlocking {
        HeldVersionsServer(holdResponses = false).use { server ->
            val provider = database.saveProvider(ProviderProfile(name = "Cold selected target",
                type = ProviderType.CATALOG_SERVER, serverUrl = server.baseUrl))
            val selected = MediaEntry(provider.toString() + ":series:cold-4k", provider, "cold-4k",
                ContentType.SERIES, name = "Lost", year = 2004,
                metadata = mapOf("tmdb_id" to "4607", "openiptv:server_id" to "8:series:cold-4k",
                    "openiptv:server_provider_id" to "8"))
            val source = selected.copy(id = provider.toString() + ":series:actual-hd", remoteId = "actual-hd",
                metadata = selected.metadata + ("openiptv:server_id" to "8:series:actual-hd"))
            val selectedEpisode = episode(selected, season = 0).boundResponse(selected).copy(
                streamUrl = "https://cold-target.invalid/selected-4k.mp4", durationMs = 120_000L)
            val sourceEpisode = episode(source, season = 0).boundResponse(source).copy(
                streamUrl = "https://cold-target.invalid/actual-hd.mp4")
            database.replaceCatalog(provider, emptyList(), listOf(selected, source))
            database.upsertSeriesEpisodes(source, mapOf(0 to listOf(sourceEpisode)), completeSnapshot = false)
            database.upsertSeriesEpisodes(selected, mapOf(0 to listOf(selectedEpisode)), completeSnapshot = false)
            assertTrue(database.updateHistory(selectedEpisode.id, 55_000L, 120_000L, false, 1_000L)!!.queuedForServer)
            val mutation = database.pendingProgressMutations(provider).single()
            assertEquals("8:episode:cold-4k-0-1", mutation.serverMediaId)
            val revision = database.provider(provider)!!.configurationRevision
            assertTrue(database.deleteMediaSnapshot(selectedEpisode.id, provider, revision))
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                db.execSQL("DELETE FROM media_work_identity WHERE media_id=? AND provider_id=?",
                    arrayOf<Any>(selectedEpisode.id, provider))
                db.execSQL("DELETE FROM progress_work_sources WHERE media_id IN (?,?) AND account_namespace=?",
                    arrayOf<Any>(selectedEpisode.id, sourceEpisode.id, LEGACY_PERSONALIZATION_NAMESPACE))
                // The first control keeps the owned zero-progress ACK placeholder. The second
                // removes it too; only the validated canonical root can establish target ownership.
                // Neither variant retains target child identity, checkpoint or inferred origin.
                db.execSQL("UPDATE media_user_state SET resume_position_ms=0,last_played_at=NULL," +
                    "progress_position_ms=0,duration_ms=0,completed=0,progress_updated_at=0," +
                    "progress_event_id='',feed_removed=0,feed_reconciled_at=0 " +
                    "WHERE media_id IN (?,?) AND provider_id=?",
                    arrayOf<Any>(selectedEpisode.id, sourceEpisode.id, provider))
                if (removeOwnerPlaceholder) {
                    db.execSQL("DELETE FROM media_user_state WHERE media_id=? AND provider_id=?",
                        arrayOf<Any>(selectedEpisode.id, provider))
                    db.execSQL("DELETE FROM personalization_user_state WHERE media_id=? AND provider_id=? AND account_namespace=?",
                        arrayOf<Any>(selectedEpisode.id, provider, LEGACY_PERSONALIZATION_NAMESPACE))
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            if (removeOwnerPlaceholder) {
                assertEquals(0, db.rawQuery("SELECT 1 FROM media_user_state WHERE media_id=?",
                    arrayOf(selectedEpisode.id)).use { it.count })
                assertEquals(0, db.rawQuery("SELECT 1 FROM personalization_user_state WHERE media_id=? AND account_namespace=?",
                    arrayOf(selectedEpisode.id, LEGACY_PERSONALIZATION_NAMESPACE)).use { it.count })
            }
            assertNull(database.watchProgress(selectedEpisode.id))
            assertNull(database.watchProgress(sourceEpisode.id))
            assertNull(database.playbackSourceOrigin(selectedEpisode.id))
            assertNull(database.mediaById(selectedEpisode.id))
            assertNotNull(database.mediaById(sourceEpisode.id))
            assertEquals(0, db.rawQuery("SELECT 1 FROM media_work_identity WHERE media_id=?",
                arrayOf(selectedEpisode.id)).use { it.count })
            assertNull(database.cachedSeriesDetails(selected.id))
            assertEquals(mutation.progress.eventId, database.pendingProgressMutations(provider).single().progress.eventId)

            val timestamp = Instant.ofEpochMilli(2_000L).toString()
            val work = JSONObject().put("media_type", "SERIES").put("canonical_title", "lost")
                .put("year", 2004).put("external_ids", JSONObject().put("tmdb", "4607"))
            val root = JSONObject(work.toString()).put("id", "8:series:cold-4k").put("provider_id", 8L)
                .put("remote_id", "cold-4k").put("name", "Lost").put("locked", false).put("current_generation", 1L)
            val state = JSONObject().put("media_id", mutation.serverMediaId).put("media_type", "EPISODE")
                .put("parent_series_id", "8:series:cold-4k").put("season_number", 0).put("episode_number", 1)
                .put("position_ms", 55_000L)
                .put("duration_ms", 120_000L).put("completed", false).put("removed", false)
                .put("played_at", timestamp).put("event_id", "cold-canonical")
                .put("source_origin", JSONObject().put("media_id", "8:episode:actual-hd-0-1")
                    .put("parent_series_id", "8:series:actual-hd").put("provider_id", 8L)
                    .put("media_type", "EPISODE").put("played_at", timestamp)
                    .put("event_id", "cold-canonical").put("available", true))
                .put("exact_work", JSONObject().put("revision", 10L).put("root", root)
                    .put("root_ids", JSONArray(listOf("8:series:cold-4k", "8:series:actual-hd")))
                    .put("witnesses", JSONArray().put(work)))
            server.progressBodies = mapOf(mutation.serverMediaId to JSONObject().put("state", state).toString())
            val targetPath = "/v1/media/" + UrlTools.encodePathSegment("8:series:cold-4k") +
                "/episodes/" + UrlTools.encodePathSegment(mutation.serverMediaId)
            server.singleEpisodeBodies = mapOf(targetPath to JSONObject().put("id", mutation.serverMediaId)
                .put("provider_id", 8L).put("series_id", "8:series:cold-4k").put("series_remote_id", "cold-4k")
                .put("season_number", 0).put("episode_number", 1).put("name", "Selected special")
                .put("stream_url", selectedEpisode.streamUrl).put("duration_ms", selectedEpisode.durationMs)
                .put("exact_work", state.getJSONObject("exact_work")).toString())
            val base = InstrumentationRegistry.getInstrumentation().targetContext
            val settings = SettingsStore(base)
            val secrets = object : ProviderSecretStore {
                override fun prepare(value: ProviderSecrets): PreparedProviderSecret = error("No secret writes")
                override fun materialize(providerId: Long, prepared: PreparedProviderSecret) { error("No secret writes") }
                override fun get(providerId: Long) = ProviderSecrets()
                override fun delete(providerId: Long) { error("No secret writes") }
            }
            val repository = IptvRepository(context, database, secrets, settings,
                ProviderFactory(base, settings, HttpClient(base) { false }))
            repository.drainProgressOutbox(provider, LEGACY_PERSONALIZATION_NAMESPACE)
            assertTrue(server.requestedPaths.contains("/v1/progress/" + UrlTools.encodePathSegment(mutation.serverMediaId)))
            assertTrue(database.pendingProgressMutations(provider).isEmpty())
            val accepted = requireNotNull(database.watchProgress(selectedEpisode.id))
            assertEquals(55_000L, accepted.positionMs)
            assertEquals("cold-canonical", accepted.eventId)
            val origin = requireNotNull(database.playbackSourceOrigin(selectedEpisode.id))
            assertEquals(PlaybackOriginEvidence.REMOTE, origin.evidence)
            assertEquals(sourceEpisode.id, origin.mediaId)
            assertEquals(source.id, origin.parentSeriesMediaId)
            assertEquals(10L, database.mediaById(selected.id)!!.catalogExactWorkContext()!!.revision)
            assertNull(database.mediaById(selectedEpisode.id))
            assertNull(database.cachedSeriesDetails(selected.id))

            // Current canonical TARGET coordinates bind this selected child; the other
            // offer named by its playback origin supplies neither child id nor coordinates.
            val target = database.savedSeriesEpisodeTarget(selected.id)
            assertNotNull("Canonical target-parent evidence must survive without a retained child identity", target)
            assertEquals(selectedEpisode.id, target!!.snapshot.mediaId)
            assertEquals(selected.id, target.snapshot.rootMediaId)
            assertEquals(0, target.snapshot.seasonNumber)
            assertEquals(1, target.snapshot.episodeNumber)
            val recovered = requireNotNull(repository.recoverSavedSeriesEpisode(selected.id))
            assertFalse(recovered.complete)
            val row = recovered.details.seasons.getValue(0).single()
            assertEquals(selectedEpisode.id, row.id)
            assertEquals(selectedEpisode.streamUrl, row.streamUrl)
            assertEquals(120_000L, row.durationMs)
            assertEquals(55_000L, row.resumePositionMs)
            assertEquals(selectedEpisode.id, recovered.details.savedResumeTarget!!.mediaId)
            assertEquals(sourceEpisode.id, database.playbackSourceOrigin(row.id)!!.mediaId)
            assertEquals(55_000L, database.watchProgress(sourceEpisode.id)!!.positionMs)
            assertEquals("cold-canonical", database.watchProgress(sourceEpisode.id)!!.eventId)
            assertEquals(sourceEpisode.streamUrl, database.episodeQueue(source).single().streamUrl)
            assertEquals(100_000L, database.episodeQueue(source).single().durationMs)
            assertEquals(2, server.requestedPaths.size)
            assertEquals(targetPath, server.requestedPaths.last())
        }
    }

    @Test fun missingSavedEpisodeRecoveryUsesItsSelectedAliasIdentityAndFreshCheckpoint() {
        val source = catalog("saved-source")
        val selected = catalog("saved-selected", providerType = ProviderType.CATALOG_SERVER)
        val neverHydrated = catalog("never-hydrated", providerType = ProviderType.CATALOG_SERVER)
        val original = episode(source)
        val target = episode(selected).boundResponse(selected).copy(streamUrl = "https://selected.invalid/4k/1.mp4", durationMs = 120_000L)
        hydrate(source, original)
        database.upsertSeriesEpisodes(selected, mapOf(1 to listOf(target)), completeSnapshot = false)
        database.updateHistory(original.id, 55_000L, 100_000L, false, 1_000L)
        val revision = database.provider(selected.providerId)!!.configurationRevision
        assertTrue(database.deleteMediaSnapshot(target.id, selected.providerId, revision))
        assertNull(database.cachedSeriesDetails(selected.id))
        val retained = requireNotNull(database.savedSeriesEpisodeTarget(selected.id))
        assertEquals(target.id, retained.snapshot.mediaId)
        assertEquals(selected.id, retained.snapshot.rootMediaId)
        assertEquals(selected.providerId, retained.snapshot.providerId)
        assertEquals(original.id, database.playbackSourceOrigin(target.id)!!.mediaId)
        assertNull(database.savedSeriesEpisodeTarget(neverHydrated.id))

        // A new accepted checkpoint arrives while the one-target response is in flight.
        database.updateHistory(original.id, 70_000L, 100_000L, false, 2_000L)
        val response = target.boundResponse(selected).copy(watchProgress = WatchProgress(target.id, 1_000L, 120_000L, false, 500L, "old-provider"),
            resumePositionMs = 1_000L, lastPlayedAt = 500L)
        val recovered = database.cacheRecoveredSeriesEpisode(retained, response,
            database.activePersonalizationUserStateNamespace())
        assertTrue(recovered.materialized)
        assertFalse(requireNotNull(recovered.cached).complete)
        val row = recovered.cached!!.details.seasons.values.flatten().single()
        assertEquals(target.id, row.id)
        assertEquals(target.id, recovered.cached!!.details.savedResumeTarget!!.mediaId)
        assertEquals(2_000L, recovered.cached!!.details.savedResumeTarget!!.activityPlayedAt)
        assertEquals(target.streamUrl, row.streamUrl)
        assertEquals(120_000L, row.durationMs)
        assertEquals(70_000L, row.resumePositionMs)
        assertEquals(2_000L, row.watchProgress!!.playedAt)
        assertEquals(original.id, database.playbackSourceOrigin(target.id)!!.mediaId)
        val cachedAgain = requireNotNull(database.cachedSavedSeriesEpisodeDetails(selected.id))
        assertEquals(target.id, cachedAgain.details.savedResumeTarget!!.mediaId)
        assertEquals(row, cachedAgain.details.seasons.values.flatten().single())
    }

    @Test fun fullSeriesPublicationWinsOverHeldSingleEpisodeRecovery() {
        val selected = catalog("full-wins", providerType = ProviderType.CATALOG_SERVER)
        val old = episode(selected).boundResponse(selected)
        database.upsertSeriesEpisodes(selected, mapOf(1 to listOf(old)), completeSnapshot = false)
        database.updateHistory(old.id, 55_000L, 100_000L, false, 1_000L)
        val revision = database.provider(selected.providerId)!!.configurationRevision
        database.deleteMediaSnapshot(old.id, selected.providerId, revision)
        val retained = requireNotNull(database.savedSeriesEpisodeTarget(selected.id))
        val fresh = old.copy(streamUrl = "https://fresh.invalid/4k/1.mp4", headers = mapOf("X-Version" to "full"))
        val next = episode(selected, number = 2).boundResponse(selected)
        database.upsertSeriesEpisodes(selected, mapOf(1 to listOf(fresh, next)), completeSnapshot = true, fetchedAt = 3_000L)

        val result = database.cacheRecoveredSeriesEpisode(retained,
            old.boundResponse(selected).copy(streamUrl = "https://old.invalid/held.mp4", headers = mapOf("X-Version" to "old")),
            database.activePersonalizationUserStateNamespace())
        assertFalse(result.materialized)
        assertTrue(requireNotNull(result.cached).complete)
        assertEquals(3_000L, result.cached!!.fetchedAt)
        assertEquals(listOf(fresh.id, next.id), result.cached!!.details.seasons.getValue(1).map(Episode::id))
        assertEquals(fresh.streamUrl, result.cached!!.details.seasons.getValue(1).first().streamUrl)
        assertEquals(fresh.headers, result.cached!!.details.seasons.getValue(1).first().headers)
    }

    @Test fun savedSpecialAndCompletedNextRecoveryNeverInventsAnUnknownChild() {
        val selected = catalog("known-next", providerType = ProviderType.CATALOG_SERVER)
        val older = episode(selected, season = 0, number = 1).boundResponse(selected)
        val special = episode(selected, season = 0, number = 2).boundResponse(selected)
        val next = episode(selected, season = 1).boundResponse(selected)
        database.upsertSeriesEpisodes(selected, mapOf(0 to listOf(older, special), 1 to listOf(next)), completeSnapshot = false)
        database.updateHistory(older.id, 40_000L, 100_000L, false, 500L)
        database.updateHistory(special.id, 40_000L, 100_000L, false, 1_000L)
        assertEquals(0, requireNotNull(database.savedSeriesEpisodeTarget(selected.id)).snapshot.seasonNumber)
        database.updateHistory(special.id, 100_000L, 100_000L, true, 2_000L)
        val revision = database.provider(selected.providerId)!!.configurationRevision
        database.deleteMediaSnapshot(next.id, selected.providerId, revision)
        database.deleteMediaSnapshot(special.id, selected.providerId, revision)
        val nextTarget = requireNotNull(database.savedSeriesEpisodeTarget(selected.id))
        assertEquals(next.id, nextTarget.snapshot.mediaId)
        val recovered = database.cacheRecoveredSeriesEpisode(nextTarget, next.boundResponse(selected),
            database.activePersonalizationUserStateNamespace())
        assertTrue(recovered.materialized)
        assertNull(recovered.cached!!.details.seasons.getValue(1).single().watchProgress)
        assertEquals(40_000L, recovered.cached!!.details.seasons.getValue(0).single().resumePositionMs)
        assertEquals(next.id, recovered.cached!!.details.savedResumeTarget!!.mediaId)
        assertEquals(2_000L, recovered.cached!!.details.savedResumeTarget!!.activityPlayedAt)
        database.updateHistory(next.id, 100_000L, 100_000L, true, 3_000L)
        assertEquals(next.id, requireNotNull(database.savedSeriesEpisodeTarget(selected.id)).snapshot.mediaId)
    }

    @Test fun completedRetiredEpisodeCanAnchorOnlyAnAvailableKnownNextTarget() {
        val selected = catalog("retired-next", providerType = ProviderType.CATALOG_SERVER)
        val completed = episode(selected).boundResponse(selected)
        val next = episode(selected, number = 2).boundResponse(selected)
        hydrate(selected, completed, next)
        database.updateHistory(completed.id, 100_000L, 100_000L, true, 2_000L)
        hydrate(selected, next)
        val revision = database.provider(selected.providerId)!!.configurationRevision
        database.deleteMediaSnapshot(next.id, selected.providerId, revision)
        val target = requireNotNull(database.savedSeriesEpisodeTarget(selected.id))
        assertEquals(next.id, target.snapshot.mediaId)
        assertTrue(database.cacheRecoveredSeriesEpisode(target, next.boundResponse(selected),
            database.activePersonalizationUserStateNamespace()).materialized)
        hydrate(selected)
        assertNull(database.savedSeriesEpisodeTarget(selected.id))
    }

    @Test fun resetAndRemovalDoNotReviveTheCapturedSavedTarget() {
        val selected = catalog("saved-reset", providerType = ProviderType.CATALOG_SERVER)
        val target = episode(selected).boundResponse(selected)
        database.upsertSeriesEpisodes(selected, mapOf(1 to listOf(target)), completeSnapshot = false)
        database.updateHistory(target.id, 55_000L, 100_000L, false, 1_000L)
        val retained = requireNotNull(database.savedSeriesEpisodeTarget(selected.id))
        database.deleteMediaSnapshot(target.id, selected.providerId,
            database.provider(selected.providerId)!!.configurationRevision)
        database.importRemoteProgress(
            WatchProgress(target.id, 0L, 100_000L, false, 2_000L, "remote-reset"),
            providerIdIfMediaIsMissing = selected.providerId)
        assertNull(database.savedSeriesEpisodeTarget(selected.id))
        assertFalse(database.cacheRecoveredSeriesEpisode(retained, target.boundResponse(selected),
            database.activePersonalizationUserStateNamespace()).materialized)
        assertNull(database.mediaById(target.id))
        database.importRemoteProgress(
            WatchProgress(target.id, 0L, 100_000L, false, 3_000L, "remote-remove", removed = true),
            providerIdIfMediaIsMissing = selected.providerId)
        assertNull(database.savedSeriesEpisodeTarget(selected.id))
    }

    @Test fun savedTargetRecoveryRejectsWrongCoordinatesAndChangedRootWork() {
        val selected = catalog("saved-guards", providerType = ProviderType.CATALOG_SERVER)
        val target = episode(selected).boundResponse(selected)
        database.upsertSeriesEpisodes(selected, mapOf(1 to listOf(target)), completeSnapshot = false)
        database.updateHistory(target.id, 55_000L, 100_000L, false, 1_000L)
        database.deleteMediaSnapshot(target.id, selected.providerId,
            database.provider(selected.providerId)!!.configurationRevision)
        val retained = requireNotNull(database.savedSeriesEpisodeTarget(selected.id))
        val namespace = database.activePersonalizationUserStateNamespace()
        val validResponse = target.boundResponse(selected)
        listOf(validResponse.copy(episodeNumber = 2), validResponse.copy(seasonNumber = 0),
            validResponse.copy(providerId = selected.providerId + 500L), validResponse.copy(seriesRemoteId = "another-root"),
            validResponse.copy(id = target.id + "-other"), validResponse.copy(streamUrl = ""),
            validResponse.copy(metadata = validResponse.metadata + ("openiptv:parent_server_id" to "8:series:other")),
            validResponse.copy(metadata = validResponse.metadata + ("openiptv:server_id" to "9:episode:other")),
        ).forEach { wrong ->
            assertFalse(database.cacheRecoveredSeriesEpisode(retained, wrong, namespace).materialized)
            assertNull(database.mediaById(target.id))
        }
        val corrected = selected.copy(name = "Dark", year = 2017, metadata = selected.metadata + ("tmdb_id" to "70523"))
        database.upsertMediaSnapshots(listOf(corrected))
        assertNull(database.savedSeriesEpisodeTarget(corrected.id))
        assertFalse(database.cacheRecoveredSeriesEpisode(retained, target.boundResponse(selected), namespace).materialized)
        assertNull(database.mediaById(target.id))
    }

    @Test fun aRawServerRootRemapCannotPublishAHeldSavedEpisodeForTheOldProvider() {
        val selected = catalog("saved-raw-binding", providerType = ProviderType.CATALOG_SERVER)
        val episode = episode(selected).boundResponse(selected)
        database.upsertSeriesEpisodes(selected, mapOf(1 to listOf(episode)), completeSnapshot = false)
        database.updateHistory(episode.id, 55_000L, 100_000L, false, 1_000L)
        val retained = requireNotNull(database.savedSeriesEpisodeTarget(selected.id))
        database.deleteMediaSnapshot(episode.id, selected.providerId,
            database.provider(selected.providerId)!!.configurationRevision)
        val remapped = selected.copy(metadata = selected.metadata + mapOf(
            "openiptv:server_id" to "9:series:" + selected.remoteId,
            "openiptv:server_provider_id" to "9",
        ))
        database.upsertMediaSnapshots(listOf(remapped))
        assertFalse(database.cacheRecoveredSeriesEpisode(retained, episode.boundResponse(selected),
            database.activePersonalizationUserStateNamespace()).materialized)
        assertNull(database.mediaById(episode.id))
    }

    @Test fun savedTargetRecoveryIsBoundToItsAccountAndProviderConfiguration() {
        val selected = catalog("saved-owner", providerType = ProviderType.CATALOG_SERVER)
        val episode = episode(selected).boundResponse(selected)
        database.upsertSeriesEpisodes(selected, mapOf(1 to listOf(episode)), completeSnapshot = false)
        database.updateHistory(episode.id, 55_000L, 100_000L, false, 1_000L)
        val retained = requireNotNull(database.savedSeriesEpisodeTarget(selected.id))
        val namespace = database.activePersonalizationUserStateNamespace()
        database.deleteMediaSnapshot(episode.id, selected.providerId,
            database.provider(selected.providerId)!!.configurationRevision)
        database.saveProvider(database.provider(selected.providerId)!!.copy(name = "Changed profile"))
        assertNotNull(runCatching {
            database.cacheRecoveredSeriesEpisode(retained, episode.boundResponse(selected), namespace)
        }.exceptionOrNull())
        assertNull(database.mediaById(episode.id))

        val current = requireNotNull(database.savedSeriesEpisodeTarget(selected.id))
        database.switchPersonalizationUserState("acct-" + "f".repeat(48), false)
        assertNull(database.savedSeriesEpisodeTarget(selected.id))
        assertFalse(database.cacheRecoveredSeriesEpisode(current, episode.boundResponse(selected), namespace).materialized)
        assertNull(database.mediaById(episode.id))
    }

    @Test fun canonicalTargetFactsRemainUnavailableAndRejectForeignOrChangedBindings() {
        val selected = catalog("cold-boundaries", providerType = ProviderType.CATALOG_SERVER).withCanonicalContext(10L)
        database.upsertMediaSnapshots(listOf(selected))
        val child = episode(selected, season = 0).boundResponse(selected)
        val hint = canonicalTarget(selected, child)
        val checkpoint = WatchProgress(child.id, 55_000L, 100_000L, false, 1_000L, "bound-cold",
            exactWorkRootId = selected.id, episodeTarget = hint)
        val bad = listOf(
            hint.copy(serverSeriesId = "8:series:foreign"),
            hint.copy(serverProviderId = 9L),
            hint.copy(serverMediaId = "8:episode:another"),
            hint.copy(accountNamespace = "acct-" + "f".repeat(48)),
            hint.copy(snapshot = hint.snapshot.copy(providerConfigurationRevision = 99L)),
            hint.copy(snapshot = hint.snapshot.copy(year = 2017, externalIds = mapOf("tmdb" to "70523"))),
            hint.copy(snapshot = hint.snapshot.copy(seasonNumber = -1)),
            hint.copy(snapshot = hint.snapshot.copy(episodeNumber = 0)),
        )
        bad.forEach { assertFalse(database.importRemoteProgress(checkpoint.copy(episodeTarget = it),
            providerIdIfMediaIsMissing = selected.providerId)) }
        assertNull(database.watchProgress(child.id))
        assertEquals(0, database.readableDatabase.rawQuery("SELECT 1 FROM media_work_identity WHERE media_id=?",
            arrayOf(child.id)).use { it.count })
        assertTrue(database.importRemoteProgress(checkpoint, providerIdIfMediaIsMissing = selected.providerId))
        assertNull(database.mediaById(child.id))
        val target = requireNotNull(database.savedSeriesEpisodeTarget(selected.id))
        assertEquals(child.id, target.snapshot.mediaId)
        assertEquals(0, target.snapshot.seasonNumber)
        assertEquals(1, target.snapshot.episodeNumber)
        database.readableDatabase.rawQuery("SELECT episode_available FROM media_work_identity WHERE media_id=?",
            arrayOf(child.id)).use { cursor -> assertTrue(cursor.moveToFirst()); assertEquals(0, cursor.getInt(0)) }
        val before = requireNotNull(database.watchProgress(child.id))
        assertFalse(database.importRemoteProgress(checkpoint.copy(positionMs = 70_000L, playedAt = 2_000L,
            eventId = "wrong-known-coordinate", episodeTarget = hint.copy(snapshot = hint.snapshot.copy(episodeNumber = 2)))))
        assertEquals(before, database.watchProgress(child.id))
        assertNull(database.mediaById(child.id))
    }

    @Test fun canonicalTargetLearnsUnknownCoordinatesButNeverRevivesAResetOrRemovedTarget() {
        val selected = catalog("cold-repair", providerType = ProviderType.CATALOG_SERVER).withCanonicalContext(10L)
        database.upsertMediaSnapshots(listOf(selected))
        val child = episode(selected, season = 0).boundResponse(selected)
        database.upsertSeriesEpisodes(selected, mapOf(0 to listOf(child.copy(episodeNumber = 0))), completeSnapshot = false)
        val revision = database.provider(selected.providerId)!!.configurationRevision
        database.deleteMediaSnapshot(child.id, selected.providerId, revision)
        val hint = canonicalTarget(selected, child)
        val checkpoint = WatchProgress(child.id, 55_000L, 100_000L, false, 1_000L, "known-cold",
            exactWorkRootId = selected.id, episodeTarget = hint)
        assertTrue(database.importRemoteProgress(checkpoint, providerIdIfMediaIsMissing = selected.providerId))
        val captured = requireNotNull(database.savedSeriesEpisodeTarget(selected.id))
        assertEquals(0, captured.snapshot.seasonNumber)
        assertEquals(1, captured.snapshot.episodeNumber)
        assertTrue(database.importRemoteProgress(checkpoint.copy(positionMs = 0L, playedAt = 2_000L, eventId = "reset-cold")))
        assertNull(database.savedSeriesEpisodeTarget(selected.id))
        assertFalse(database.importRemoteProgress(checkpoint))
        assertNull(database.savedSeriesEpisodeTarget(selected.id))
        assertFalse(database.cacheRecoveredSeriesEpisode(captured, child,
            database.activePersonalizationUserStateNamespace()).materialized)
        assertNull(database.mediaById(child.id))
        assertTrue(database.importRemoteProgress(checkpoint.copy(positionMs = 0L, removed = true,
            playedAt = 3_000L, eventId = "remove-cold")))
        assertNull(database.savedSeriesEpisodeTarget(selected.id))
    }

    @Test fun recoveredCurrentRootProofAdvancesWithFreshProgressAndACompleteCollectionStillWins() {
        val selected = catalog("proof-arrival", providerType = ProviderType.CATALOG_SERVER).withCanonicalContext(10L)
        database.upsertMediaSnapshots(listOf(selected))
        val child = episode(selected).boundResponse(selected)
        database.upsertSeriesEpisodes(selected, mapOf(1 to listOf(child)), completeSnapshot = false)
        database.updateHistory(child.id, 55_000L, 100_000L, false, 1_000L)
        val revision = database.provider(selected.providerId)!!.configurationRevision
        database.deleteMediaSnapshot(child.id, selected.providerId, revision)
        val captured = requireNotNull(database.savedSeriesEpisodeTarget(selected.id))
        database.importRemoteProgress(WatchProgress(child.id, 70_000L, 100_000L, false, 2_000L, "fresh-canonical"))
        val proof = selected.withCanonicalContext(20L)
        val response = child.copy(currentSeriesRoot = proof, resumePositionMs = 1_000L,
            watchProgress = WatchProgress(child.id, 1_000L, 100_000L, false, 500L, "old-payload"))
        val result = database.cacheRecoveredSeriesEpisode(captured, response, database.activePersonalizationUserStateNamespace())
        assertTrue(result.materialized)
        assertEquals(20L, result.cached!!.details.series.catalogExactWorkContext()!!.revision)
        assertEquals(70_000L, result.cached!!.details.seasons.getValue(1).single().resumePositionMs)
        assertEquals(child.streamUrl, result.cached!!.details.seasons.getValue(1).single().streamUrl)
        val complete = child.copy(streamUrl = "https://complete.invalid/current.mp4", headers = mapOf("X-Cache" to "full"))
        database.upsertSeriesEpisodes(proof, mapOf(1 to listOf(complete)), completeSnapshot = true, fetchedAt = 3_000L)
        val after = database.cacheRecoveredSeriesEpisode(captured,
            response.copy(currentSeriesRoot = selected.withCanonicalContext(30L)),
            database.activePersonalizationUserStateNamespace())
        assertFalse(after.materialized)
        assertTrue(after.cached!!.complete)
        assertEquals(3_000L, after.cached!!.fetchedAt)
        assertEquals(complete.streamUrl, after.cached!!.details.seasons.getValue(1).single().streamUrl)
        assertEquals(complete.headers, after.cached!!.details.seasons.getValue(1).single().headers)
    }

    @Test fun fullEpisodePublicationChecksCurrentRawRootAndContextBeforeAcceptingUrls() {
        val selected = catalog("full-proof-binding", providerType = ProviderType.CATALOG_SERVER).withCanonicalContext(10L)
        database.upsertMediaSnapshots(listOf(selected))
        val child = episode(selected).boundResponse(selected)
        val revision = database.provider(selected.providerId)!!.configurationRevision
        val namespace = database.activePersonalizationUserStateNamespace()
        val details = dev.mohamed.openiptv.domain.SeriesDetails(selected.withCanonicalContext(20L), mapOf(1 to listOf(child)))
        val remapped = selected.copy(metadata = selected.metadata + mapOf(
            "openiptv:server_id" to "9:series:" + selected.remoteId, "openiptv:server_provider_id" to "9"))
        database.upsertMediaSnapshots(listOf(remapped))
        assertTrue(runCatching { database.cacheVerifiedSeriesDetails(selected, details, revision, namespace) }
            .exceptionOrNull() is SeriesIdentityChangedException)
        assertNull(database.mediaById(child.id))
        database.upsertMediaSnapshots(listOf(selected.withCanonicalContext(30L)))
        assertTrue(runCatching { database.cacheVerifiedSeriesDetails(selected, details, revision, namespace) }
            .exceptionOrNull() is SeriesIdentityChangedException)
        assertNull(database.mediaById(child.id))
        assertFalse(database.cacheVerifiedSeriesDetails(selected,
            details.copy(series = selected.withCanonicalContext(40L)), revision, namespace))
        assertEquals(child.streamUrl, database.episodeQueue(selected).single().streamUrl)
        assertEquals(40L, database.mediaById(selected.id)!!.catalogExactWorkContext()!!.revision)
    }

    @Test fun accountProjectionReplayReusesTheBoundedWorkCohortWithoutRelabelingItsSource() {
        // Modern SQLiteOpenHelper opens directly from OpenParams rather than the Context
        // openOrCreateDatabase override. Attach the observer before the helper first opens.
        context.installWorkQueryCounter(database)
        val source = catalog("replay-source", providerType = ProviderType.CATALOG_SERVER)
        val roots = listOf(source) + (1..15).map { number ->
            source.copy(id = source.providerId.toString() + ":series:replay-" + number,
                remoteId = "replay-" + number, streamUrl = "https://replay.invalid/root-" + number,
                metadata = source.metadata + ("openiptv:server_id" to "8:series:replay-" + number))
        }
        database.upsertMediaSnapshots(roots.map { it.withCanonicalContext(10L, roots.mapTo(mutableSetOf(), MediaEntry::id)) })
        val rows = roots.associateWith { root ->
            (1..12).map { number -> episode(root, number = number).copy(
                streamUrl = "https://replay.invalid/" + root.remoteId + "/" + number + ".mp4",
                durationMs = 100_000L + roots.indexOf(root) * 1_000L) }
        }
        rows.forEach { (root, episodes) -> hydrate(root, *episodes.toTypedArray()) }
        rows.getValue(source).forEachIndexed { index, episode ->
            database.updateHistory(episode.id, 40_000L + index, 100_000L, false, 1_000L + index)
        }
        val projections = rows.flatMap { (root, episodes) ->
            episodes.map { episode ->
                val checkpoint = requireNotNull(database.watchProgress(episode.id))
                val original = rows.getValue(source).single { it.episodeNumber == episode.episodeNumber }
                checkpoint.copy(sourceOrigin = remoteOrigin(original, source, checkpoint),
                    episodeTarget = canonicalTarget(database.mediaById(root.id)!!, episode))
            }
        }
        val pending = database.pendingProgressMutations(source.providerId).size
        val revision = database.provider(source.providerId)!!.configurationRevision
        context.workIdentityQueries.set(0)
        database.readableDatabase.rawQuery(
            "SELECT work.*, root.metadata_json AS root_metadata_json FROM media_work_identity work " +
                "LEFT JOIN media root ON root.id=work.root_media_id LIMIT 0", null,
        ).use { assertEquals(0, it.count) }
        assertEquals("Work query observer did not count its real SQL calibration", 1,
            context.workIdentityQueries.get())
        context.workIdentityQueries.set(0)
        assertFalse(database.importRemoteProgressPage(projections,
            dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE, source.providerId, revision))
        val queries = context.workIdentityQueries.get()
        assertTrue("Work cursor counter did not observe the page: queries=" + queries +
            ", projections=" + projections.size, queries > 0)
        Log.i("ExactWorkReplayProbe", "workIdentityQueries=" + queries + ", projections=" + projections.size)
        // One bounded page contains many copies of the same events. Work rows are reused
        // with the complete namespace/witness universe of each bound root/source context.
        assertTrue("Projection replay rebuilt work facts " + queries + " times", queries < projections.size * 3)
        assertEquals(pending, database.pendingProgressMutations(source.providerId).size)
        rows.forEach { (root, episodes) ->
            val cached = database.episodeQueue(root)
            assertEquals(episodes.map(Episode::id), cached.map(Episode::id))
            cached.forEachIndexed { index, episode ->
                assertEquals(40_000L + index, episode.watchProgress!!.positionMs)
                assertEquals(episodes[index].streamUrl, episode.streamUrl)
                assertEquals(episodes[index].durationMs, episode.durationMs)
                val origin = database.playbackSourceOrigin(episode.id)!!
                assertEquals(PlaybackOriginEvidence.LOCAL, origin.evidence)
                assertEquals(rows.getValue(source)[index].id, origin.mediaId)
            }
        }
        // A later write within another page is visible to the remaining copies; immutable
        // fact reuse must never cache the mutable checkpoint or its actual-played provenance.
        val latestTarget = rows.getValue(roots.last()).first()
        val latest = projections.first().copy(mediaId = latestTarget.id, positionMs = 60_000L,
            playedAt = 2_000L, eventId = "newer-cloud-event").let { checkpoint ->
                checkpoint.copy(sourceOrigin = remoteOrigin(latestTarget, roots.last(), checkpoint),
                    episodeTarget = canonicalTarget(database.mediaById(roots.last().id)!!, latestTarget))
            }
        assertTrue(database.importRemoteProgressPage(listOf(latest) + projections.take(32),
            dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE, source.providerId, revision))
        rows.forEach { (root, _) ->
            val checkpoint = database.episodeQueue(root).first().watchProgress!!
            assertEquals(60_000L, checkpoint.positionMs)
            assertEquals("newer-cloud-event", checkpoint.eventId)
            assertEquals(latestTarget.id, database.playbackSourceOrigin(rows.getValue(root).first().id)!!.mediaId)
        }
        // Cache lifetime ends at publication. A subsequent known conflict cannot inherit
        // either the old checkpoint or a previously parsed compatible cohort.
        val conflict = roots.last().copy(name = "Dark", year = 2017,
            metadata = roots.last().metadata + ("tmdb_id" to "70523")).withCanonicalContext(20L)
        database.upsertMediaSnapshots(listOf(conflict))
        val correctedRoot = requireNotNull(database.mediaById(conflict.id))
        assertEquals("Dark", correctedRoot.name)
        assertEquals(20L, requireNotNull(correctedRoot.catalogExactWorkContext()).revision)
        hydrate(conflict, latestTarget.copy(name = "Dark pilot", streamUrl = "https://replay.invalid/dark.mp4"))
        assertNull(database.watchProgress(latestTarget.id))
        assertTrue(database.exactWorkMediaVersions(conflict.id).isEmpty())
        assertFalse(database.importRemoteProgressPage(listOf(latest),
            dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE, source.providerId, revision))
        assertNull(database.watchProgress(latestTarget.id))
        assertEquals("https://replay.invalid/dark.mp4", database.episodeQueue(conflict).single().streamUrl)
    }

    @Test fun cachedSeriesSnapshotNeverCombinesAReusedRootWithAnotherWorksRows() {
        val source = catalog("atomic-series", providerType = ProviderType.CATALOG_SERVER)
        val original = episode(source)
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = SettingsStore(base)
        val secrets = object : ProviderSecretStore {
            override fun prepare(value: ProviderSecrets): PreparedProviderSecret = error("Cached read needs no secrets")
            override fun materialize(providerId: Long, prepared: PreparedProviderSecret) {
                error("Cached read needs no secrets")
            }
            override fun get(providerId: Long): ProviderSecrets = error("Cached read needs no secrets")
            override fun delete(providerId: Long) { error("Cached read needs no secrets") }
        }
        val repository = IptvRepository(context, database, secrets, settings,
            ProviderFactory(base, settings, HttpClient(base) { false }))
        fun publish(number: Int) {
            val isLost = number % 2 == 0
            val root = source.copy(
                name = if (isLost) "Lost" else "Dark",
                year = if (isLost) 2004 else 2017,
                metadata = source.metadata + ("tmdb_id" to if (isLost) "4607" else "70523"),
            ).let { it.evidence(100L + number, setOf(it.id), listOf(it)) }
            val row = original.copy(name = root.name + " pilot",
                streamUrl = "https://snapshot.invalid/" + root.name.lowercase() + ".mp4")
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                database.upsertMediaSnapshots(listOf(root))
                hydrate(root, row)
                database.updateHistory(row.id, if (isLost) 40_000L else 60_000L,
                    100_000L, false, 1_000L + number)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        publish(0)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val writer = executor.submit<Unit> {
                ready.countDown()
                assertTrue(start.await(5, TimeUnit.SECONDS))
                repeat(30) { index ->
                    if (Thread.currentThread().isInterrupted) return@submit
                    publish(index + 1)
                }
            }
            val reader = executor.submit<Unit> {
                ready.countDown()
                assertTrue(start.await(5, TimeUnit.SECONDS))
                repeat(60) {
                    val cached = requireNotNull(runBlocking { repository.cachedSeriesDetails(source.id) })
                    val root = cached.details.series
                    val row = cached.details.seasons.values.flatten().single()
                    assertTrue(cached.complete)
                    assertEquals(source.id, root.id)
                    assertEquals(source.providerId, row.providerId)
                    assertEquals(source.remoteId, row.seriesRemoteId)
                    assertEquals(original.id, row.id)
                    assertEquals(root.name + " pilot", row.name)
                    assertEquals("https://snapshot.invalid/" + root.name.lowercase() + ".mp4", row.streamUrl)
                    assertEquals(if (root.name == "Lost") 40_000L else 60_000L, row.watchProgress!!.positionMs)
                    assertEquals(root.exactMediaWorkIdentity(), root.catalogExactWorkContext()!!.work)
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            writer.get(30, TimeUnit.SECONDS)
            reader.get(30, TimeUnit.SECONDS)
        } finally {
            start.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun episodeProgressUsesTheTargetOfferAndKeepsItsDurationAndPlaybackFields() {
        val source = catalog("source")
        val alias = catalog("alias")
        val original = episode(source)
        val alternate = episode(alias).copy(durationMs = 150_000L)
        hydrate(source, original)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)

        val projected = database.episodeQueue(alias).single()
        assertEquals(alternate.id, projected.id)
        assertEquals(alternate.streamUrl, projected.streamUrl)
        assertEquals(150_000L, projected.durationMs)
        assertEquals(40_000L, projected.resumePositionMs)
        assertEquals(alternate.id, projected.watchProgress?.mediaId)
        assertEquals(100_000L, projected.watchProgress?.durationMs)
        assertEquals(setOf(source.id, alias.id), database.cachedWatchHistory(listOf(source, alias)).keys)
        val continuation = database.localPersonalizedFeed(true, 30).sections.flatMap { it.items }
        assertEquals(1, continuation.size)
        assertEquals(original.id, continuation.single().media.id)
        database.markWatched(alternate.id, 2_000L)
        assertEquals(150_000L, database.mediaById(alternate.id)!!.durationMs)
        database.startOver(alternate.id, 3_000L)
        assertEquals(150_000L, database.mediaById(alternate.id)!!.durationMs)
    }

    @Test fun continuationPagesPastManyVersionsAndPrefersThePlayedSourceOutsideItsFirstPage() {
        val source = catalog("zz-source")
        val original = episode(source)
        val aliases = (1..33).map { number ->
            source.copy(id = source.providerId.toString() + ":series:alias-" + number,
                remoteId = "alias-" + number)
        }
        val olderMovie = source.copy(
            id = source.providerId.toString() + ":movie:older", remoteId = "older",
            type = ContentType.MOVIE, name = "Other work", metadata = mapOf("tmdb_id" to "42"),
        )
        database.upsertMediaSnapshots(aliases + olderMovie)
        hydrate(source, original)
        aliases.forEach { hydrate(it, episode(it)) }
        database.updateHistory(olderMovie.id, 30_000L, 100_000L, false, 1_000L)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 2_000L)

        val items = database.localPersonalizedFeed(true, 2).sections.single().items
        assertEquals(listOf(original.id, olderMovie.id), items.map { it.media.id })
        assertEquals(original.id, database.localPersonalizedFeed(true, 1).sections.single().items.single().media.id)
    }

    @Test fun projectedRemoteContinuationKeepsTheActuallyPlayed4kOffer() {
        val fourK = catalog("4k-provider", name = "Bad Sisters (2022) [4K]",
            year = 2022, tmdb = "123456", providerType = ProviderType.CATALOG_SERVER)
        val hd = catalog("hd-provider", name = "Bad Sisters (2022) [HD]",
            year = 2022, tmdb = "123456", providerType = ProviderType.CATALOG_SERVER)
        val original = episode(fourK, number = 3).copy(durationMs = 150_000L)
        val alternate = episode(hd, number = 3).copy(durationMs = 100_000L)
        hydrate(fourK, original)
        hydrate(hd, alternate)
        val checkpoint = database.updateHistory(original.id, 43_000L, 150_000L, false, 1_000L)!!.progress

        // Cloud/feed projection order must not turn a never-played HD offer into the source.
        assertFalse(database.importRemoteProgress(checkpoint.copy(mediaId = alternate.id)))
        assertFalse(database.importRemoteProgress(checkpoint))
        val local = database.localPersonalizedFeed(true, 30)
        assertEquals(original.id, local.sections.single().items.single().media.id)
        val history = database.cachedWatchHistory(listOf(fourK, hd))
        assertEquals(original.id, history.getValue(fourK.id).mediaId)
        assertEquals(alternate.id, history.getValue(hd.id).mediaId)
        assertEquals(43_000L, history.getValue(hd.id).positionMs)
        assertEquals(original.streamUrl, database.mediaById(original.id)!!.streamUrl)
        assertEquals(alternate.streamUrl, database.mediaById(alternate.id)!!.streamUrl)
        assertEquals(150_000L, database.mediaById(original.id)!!.durationMs)
        assertEquals(100_000L, database.mediaById(alternate.id)!!.durationMs)

        val projectedFeed = PersonalizedFeed(
            generatedAt = 2_000L,
            sections = listOf(FeedSection("continue_watching", "Continue watching", listOf(
                FeedItem(
                    id = "continue_watching:remote-hd",
                    continuationType = FeedContinuationType.CONTINUE,
                    media = database.mediaById(alternate.id)!!,
                    episode = database.episodeQueue(hd).single(),
                    parentSeries = database.mediaById(hd.id)!!,
                    progress = database.watchProgress(alternate.id),
                    canonicalWorkId = "bad-sisters-2022",
                    personalizationNamespace = "legacy-v1",
                ),
            ))),
            profileId = "legacy-v1",
        )
        val merged = mergePersonalizedFeeds(local, listOf(projectedFeed), limit = 30)
            .sections.single().items
        assertEquals("A projected cloud offer must not replace the played 4K stream",
            original.id, merged.first().media.id)
        assertEquals("One exact show should have one continuation card", 1, merged.size)
        assertEquals(original.streamUrl, merged.single().media.streamUrl)
        assertEquals(150_000L, merged.single().media.durationMs)
        assertEquals(original.id, merged.single().progress?.mediaId)
        assertEquals(original.id, listOf(FeedSection("continue_watching", "Continue watching", merged))
            .visibleContinuationSections(null).single().items.single().media.id)
    }

    @Test fun anUnplayedConflictingCatalogRootCannotBecomeInvisibleDuringContinuationGrouping() {
        val strong = catalog("4k-with-imdb", name = "Bad Sisters", year = 2022, tmdb = "124008").copy(
            metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt15469618"))
        database.upsertMediaSnapshots(listOf(strong))
        val partial = catalog("hd-without-imdb", name = "Bad Sisters", year = 2022, tmdb = "124008")
        val unplayedConflict = catalog("unplayed-translated", name = "Malas hermanas", year = 2022, tmdb = "124008").copy(
            metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt0000001"))
        database.upsertMediaSnapshots(listOf(unplayedConflict))
        val original = episode(strong)
        val other = episode(partial)
        hydrate(strong, original)
        hydrate(partial, other)

        database.updateHistory(original.id, 43_000L, 100_000L, false, 1_000L)
        assertNull("The full catalog must reject the partial-id bridge", database.watchProgress(other.id))
        database.updateHistory(other.id, 55_000L, 100_000L, false, 2_000L)
        assertEquals(43_000L, database.watchProgress(original.id)!!.positionMs)
        assertEquals(55_000L, database.watchProgress(other.id)!!.positionMs)
        assertTrue(database.cachedWatchHistory(listOf(unplayedConflict)).isEmpty())
        val local = database.localPersonalizedFeed(true, 30)
        assertEquals(setOf(original.id, other.id), local.sections.single().items.map { it.media.id }.toSet())

        val merged = mergePersonalizedFeeds(local, emptyList(), 30)
        assertEquals("Removing an unplayed root from the feed must not make its conflicting evidence disappear",
            setOf(original.id, other.id), merged.sections.single().items.map { it.media.id }.toSet())
        assertEquals(setOf(original.id, other.id), merged.sections.visibleContinuationSections(null)
            .single().items.map { it.media.id }.toSet())
    }

    @Test fun v22InferredAliasRepairsFromUnchangedWireOriginAndSurvivesReopen() {
        val source = catalog("4k", providerType = ProviderType.CATALOG_SERVER)
        val alias = catalog("hd", providerType = ProviderType.CATALOG_SERVER)
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        val checkpoint = database.updateHistory(original.id, 43_000L, 100_000L, false, 1_000L)!!.progress
        database.close()
        // Faithful v22 origin schema, carrying the historically inferred first cloud alias.
        context.openOrCreateDatabase("open_iptv.db", 0, null).use { legacy ->
            legacy.execSQL("""CREATE TABLE progress_work_sources_v22(
                account_namespace TEXT NOT NULL,media_id TEXT NOT NULL,provider_id INTEGER NOT NULL,
                source_media_id TEXT NOT NULL,source_root_media_id TEXT NOT NULL,
                work_type TEXT NOT NULL,canonical_title TEXT NOT NULL,work_year INTEGER,
                imdb_id TEXT NOT NULL DEFAULT '',tmdb_id TEXT NOT NULL DEFAULT '',tvdb_id TEXT NOT NULL DEFAULT '',
                season_number INTEGER,episode_number INTEGER,event_id TEXT NOT NULL DEFAULT '',
                PRIMARY KEY(account_namespace,media_id),
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE)""")
            legacy.execSQL("""INSERT INTO progress_work_sources_v22
                SELECT account_namespace,media_id,provider_id,?,?,work_type,canonical_title,work_year,
                    imdb_id,tmdb_id,tvdb_id,season_number,episode_number,event_id
                FROM progress_work_sources""", arrayOf(alternate.id, alias.id))
            legacy.execSQL("DROP TABLE progress_work_sources")
            legacy.execSQL("ALTER TABLE progress_work_sources_v22 RENAME TO progress_work_sources")
            legacy.execSQL("CREATE INDEX progress_work_origin ON progress_work_sources(account_namespace,source_root_media_id)")
            legacy.version = 22
        }
        database = IptvDatabase(context)
        assertEquals(PlaybackOriginEvidence.INFERRED, database.playbackSourceOrigin(alternate.id)!!.evidence)
        val remote = checkpoint.copy(mediaId = alternate.id, sourceOrigin = remoteOrigin(original, source, checkpoint))
        assertTrue("Same-state replay must repair origin before its no-op guard", database.importRemoteProgress(remote))
        assertFalse("Repeated proof must avoid another cohort walk", database.importRemoteProgress(remote))
        reopen()
        assertEquals(23, database.readableDatabase.version)
        assertEquals(original.id, database.playbackSourceOrigin(alternate.id)!!.mediaId)
        assertEquals(PlaybackOriginEvidence.REMOTE, database.playbackSourceOrigin(alternate.id)!!.evidence)
        assertEquals(original.id, database.localPersonalizedFeed(true, 30).sections.single().items.single().media.id)
        assertEquals(checkpoint.copy(mediaId = alternate.id), database.watchProgress(alternate.id))
        assertEquals(original.streamUrl, database.mediaById(original.id)!!.streamUrl)
        assertEquals(alternate.streamUrl, database.mediaById(alternate.id)!!.streamUrl)
    }

    @Test fun coldAliasFirstImportKeepsActualSourceThenANewerRemotePlaySelectsItsOwnOffer() {
        val source = catalog("4k")
        val alias = catalog("hd")
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        val initial = WatchProgress(alternate.id, 43_000L, 100_000L, false, 1_000L, "first")
        val first = initial.copy(sourceOrigin = remoteOrigin(original, source, initial))
        assertTrue(database.importRemoteProgress(first))
        assertFalse(database.importRemoteProgress(first.copy(mediaId = original.id)))
        reopen()
        assertEquals(original.id, database.localPersonalizedFeed(true, 30).sections.single().items.single().media.id)
        val newer = initial.copy(playedAt = 2_000L, eventId = "newer-hd", positionMs = 50_000L)
            .let { it.copy(sourceOrigin = remoteOrigin(alternate, alias, it)) }
        assertTrue(database.importRemoteProgress(newer.copy(mediaId = original.id)))
        val changed = database.localPersonalizedFeed(true, 30).sections.single().items.single()
        assertEquals(alternate.id, changed.media.id)
        assertEquals(alternate.streamUrl, changed.media.streamUrl)
        assertEquals(50_000L, database.watchProgress(original.id)!!.positionMs)
        assertEquals(alternate.id, changed.sourceOrigin!!.mediaId)
        assertFalse(database.importRemoteProgress(first))
    }

    @Test fun legacyNonCatalogSelectionSurvivesSameEventSyncTargetOriginUntilNewerPlay() {
        val source = catalog("legacy-4k")
        val alias = catalog("catalog-hd", providerType = ProviderType.CATALOG_SERVER)
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        val checkpoint = database.updateHistory(original.id, 43_000L, 100_000L, false, 1_000L)!!.progress
        // Values assigned by the sparse v22 upgrade, before any new player callback.
        database.writableDatabase.execSQL("UPDATE progress_work_sources SET source_kind='INFERRED',source_provider_id=0,source_played_at=0")
        val local = database.localPersonalizedFeed(true, 30).sections.single().items.single()
        assertEquals(original.id, local.media.id)
        assertEquals(PlaybackOriginEvidence.RETAINED, local.sourceOrigin!!.evidence)
        val remote = checkpoint.copy(mediaId = alternate.id, sourceOrigin = remoteOrigin(alternate, alias, checkpoint))
        assertTrue(database.importRemoteProgress(remote))
        assertFalse(database.importRemoteProgress(remote))
        reopen()
        val retained = database.localPersonalizedFeed(true, 30).sections.single().items.single()
        val projected = retained.copy(id = "cloud-hd", media = database.mediaById(alternate.id)!!,
            episode = alternate, parentSeries = alias, progress = remote, sourceOrigin = remote.sourceOrigin)
        val merged = mergePersonalizedFeeds(
            PersonalizedFeed(2_000L, listOf(FeedSection("continue_watching", "Continue watching", listOf(retained)))),
            listOf(PersonalizedFeed(2_000L, listOf(FeedSection("continue_watching", "Continue watching", listOf(projected))))), 1)
        assertEquals(original.id, merged.sections.single().items.single().media.id)
        assertEquals(PlaybackOriginEvidence.RETAINED, database.playbackSourceOrigin(original.id)!!.evidence)
        val newer = remote.copy(playedAt = 3_000L, eventId = "actually-played-hd")
            .let { it.copy(sourceOrigin = remoteOrigin(alternate, alias, it)) }
        assertTrue(database.importRemoteProgress(newer))
        assertEquals(alternate.id, database.localPersonalizedFeed(true, 30).sections.single().items.single().media.id)
    }

    @Test fun localActualSourceSurvivesAliasAckButExplicitNewPlaybackChangesIt() {
        val source = catalog("4k")
        val alias = catalog("hd", providerType = ProviderType.CATALOG_SERVER)
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        val checkpoint = database.updateHistory(original.id, 43_000L, 100_000L, false, 1_000L)!!.progress
        val aliasAck = checkpoint.copy(mediaId = alternate.id,
            sourceOrigin = remoteOrigin(alternate, alias, checkpoint))
        assertFalse(database.importRemoteProgress(aliasAck, forceMatchingEvent = true))
        reopen()
        assertEquals(original.id, database.playbackSourceOrigin(alternate.id)!!.mediaId)
        assertEquals(PlaybackOriginEvidence.LOCAL, database.playbackSourceOrigin(alternate.id)!!.evidence)
        database.startOver(alternate.id, 2_000L)
        assertEquals(0L, database.watchProgress(original.id)!!.positionMs)
        assertEquals("Preparing another offer must not invent playback there", original.id,
            database.playbackSourceOrigin(alternate.id)!!.mediaId)
        database.updateHistory(alternate.id, 5_000L, 100_000L, false, 3_000L)
        assertEquals(alternate.id, database.playbackSourceOrigin(original.id)!!.mediaId)
        assertEquals(PlaybackOriginEvidence.LOCAL, database.playbackSourceOrigin(original.id)!!.evidence)
    }

    @Test fun completedOriginalActivitySelectsItsAvailableNextEvenAfterPreviousEpisodeRetires() {
        val source = catalog("4k")
        val alias = catalog("hd")
        val original = episode(source)
        val next = episode(source, number = 2)
        val alternate = episode(alias)
        val alternateNext = episode(alias, number = 2)
        hydrate(source, original, next)
        hydrate(alias, alternate, alternateNext)
        val completed = database.updateHistory(original.id, 100_000L, 100_000L, true, 5_000L)!!.progress
        hydrate(source, next) // Retire the completed coordinate while the watched offer's NEXT is valid.
        val local = database.localPersonalizedFeed(true, 30)
        val item = local.sections.single().items.single()
        assertEquals(next.id, item.media.id)
        assertNull(item.progress)
        assertEquals(completed.eventId, item.sourceOrigin!!.eventId)
        assertEquals(5_000L, item.sourceOrigin.playedAt)
        assertFalse(item.sourceOrigin.available)
        val projected = PersonalizedFeed(6_000L, listOf(FeedSection("continue_watching", "Continue watching",
            listOf(FeedItem("remote-hd-next", FeedContinuationType.NEXT, database.mediaById(alternateNext.id)!!,
                parentSeries = alias, sourceOrigin = remoteOrigin(original, source, completed).copy(available = false),
                personalizationNamespace = "legacy-v1")))), profileId = "legacy-v1")
        val chosen = mergePersonalizedFeeds(local, listOf(projected), 30).sections
            .visibleContinuationSections(null).single().items.single()
        assertEquals(next.id, chosen.media.id)
        assertEquals(next.streamUrl, chosen.media.streamUrl)
        assertNull(chosen.progress)
        assertNull(database.watchProgress(next.id))
        database.startOver(alternate.id, 6_000L)
        assertEquals(original.id, database.playbackSourceOrigin(alternate.id)!!.mediaId)
        assertEquals(0L, database.watchProgress(original.id)!!.positionMs)
    }

    @Test fun conflictingRemoteOriginCannotRelabelAnotherKnownWork() {
        val source = catalog("lost", name = "Lost", year = 2004, tmdb = "4607")
        val remake = catalog("remake", name = "Lost", year = 2018, tmdb = "70523")
        val original = episode(source)
        val other = episode(remake)
        hydrate(source, original)
        hydrate(remake, other)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        val incoming = WatchProgress(other.id, 50_000L, 100_000L, false, 2_000L, "new-remake")
        assertTrue(database.importRemoteProgress(incoming.copy(sourceOrigin = remoteOrigin(original, source, incoming))))
        assertEquals(40_000L, database.watchProgress(original.id)!!.positionMs)
        assertEquals(other.id, database.playbackSourceOrigin(other.id)!!.mediaId)
        assertEquals(PlaybackOriginEvidence.INFERRED, database.playbackSourceOrigin(other.id)!!.evidence)
        assertEquals(2, database.localPersonalizedFeed(true, 30).sections.single().items.size)
        reopen()
        assertFalse(database.importRemoteProgress(incoming.copy(sourceOrigin = remoteOrigin(original, source, incoming))))
        assertEquals(PlaybackOriginEvidence.INFERRED, database.playbackSourceOrigin(other.id)!!.evidence)
        assertEquals(50_000L, database.watchProgress(other.id)!!.positionMs)
        assertEquals(40_000L, database.watchProgress(original.id)!!.positionMs)
    }

    @Test fun staleOriginalIntentAndCheckpointCannotWriteIntoAReusedShowOrEpisodeId() {
        val source = catalog("source")
        val original = episode(source)
        hydrate(source, original)
        val frozen = source.playbackProgressSourceSnapshot(original,
            database.provider(source.providerId)!!.configurationRevision)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L, expectedSnapshot = frozen)
        val undo = database.removeFromFeed(original.id, 1_500L, expectedSnapshot = frozen)!!.first
        val replacement = source.copy(name = "Dark", year = 2017, metadata = mapOf("tmdb_id" to "70523"))
        database.upsertMediaSnapshots(listOf(replacement))
        hydrate(replacement, original.copy(name = "Dark pilot", streamUrl = "https://proof.invalid/dark"))
        assertNull(database.watchProgress(original.id))
        assertThrows(IllegalStateException::class.java) { database.requirePlaybackProgressSourceSnapshot(original.id, frozen) }
        assertNull(database.updateHistory(original.id, 65_000L, 100_000L, false, 2_000L, expectedSnapshot = frozen))
        assertNull(database.startOver(original.id, 3_000L, expectedSnapshot = frozen))
        assertNull(database.markWatched(original.id, 3_001L, expectedSnapshot = frozen))
        assertNull(database.removeFromFeed(original.id, 3_002L, expectedSnapshot = frozen))
        assertNull(database.restoreWatchProgress(undo, 3_003L))
        assertNull(database.watchProgress(original.id))
        assertEquals(0L, database.episodeQueue(replacement).single().resumePositionMs)
        assertTrue(database.localPersonalizedFeed(true, 30).sections.flatMap { it.items }.isEmpty())

        val rightful = replacement.playbackProgressSourceSnapshot(original)
        assertNotNull(database.updateHistory(original.id, 5_000L, 100_000L, false, 4_000L, expectedSnapshot = rightful))
        hydrate(replacement, original.copy(episodeNumber = 2))
        assertNull(database.updateHistory(original.id, 70_000L, 100_000L, false, 5_000L, expectedSnapshot = rightful))
        assertNull(database.watchProgress(original.id))
    }

    @Test fun originalIntentAllowsMetadataEnrichmentButRejectsAChangedProviderRevision() {
        val source = catalog("source", year = null, tmdb = "")
        val original = episode(source, number = 0)
        hydrate(source, original)
        val frozen = source.playbackProgressSourceSnapshot(original,
            database.provider(source.providerId)!!.configurationRevision)
        val enriched = source.copy(year = 2004, metadata = mapOf("tmdb_id" to "4607"))
        database.upsertMediaSnapshots(listOf(enriched))
        hydrate(enriched, original.copy(episodeNumber = 1))
        assertNotNull(database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L, expectedSnapshot = frozen))
        val previous = database.watchProgress(original.id)
        database.saveProvider(database.provider(source.providerId)!!.copy(name = "Renamed provider"))
        assertNull(database.updateHistory(original.id, 60_000L, 100_000L, false, 2_000L, expectedSnapshot = frozen))
        assertEquals(previous, database.watchProgress(original.id))
    }

    @Test fun normalizedSameEventAckAlignsAllSourceClocksBeforeANewerRemoteDevicePlay() {
        val source = catalog("4k")
        val alias = catalog("hd")
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        val future = database.updateHistory(original.id, 43_000L, 100_000L, false, 10_000L)!!.progress
        val canonical = future.copy(mediaId = alternate.id, playedAt = 1_000L)
            .let { it.copy(sourceOrigin = remoteOrigin(alternate, alias, it)) }
        assertTrue(database.importRemoteProgress(canonical, forceMatchingEvent = true))
        assertEquals(1_000L, database.watchProgress(original.id)!!.playedAt)
        assertEquals(1_000L, database.playbackSourceOrigin(original.id)!!.playedAt)
        assertEquals(original.id, database.playbackSourceOrigin(alternate.id)!!.mediaId)
        assertFalse(database.importRemoteProgress(canonical, forceMatchingEvent = true))
        val nextDevice = canonical.copy(playedAt = 2_000L, eventId = "new-device", positionMs = 50_000L)
            .let { it.copy(sourceOrigin = remoteOrigin(alternate, alias, it)) }
        assertTrue(database.importRemoteProgress(nextDevice))
        assertEquals(alternate.id, database.localPersonalizedFeed(true, 30).sections.single().items.single().media.id)
        assertEquals(PlaybackOriginEvidence.REMOTE, database.playbackSourceOrigin(original.id)!!.evidence)
    }

    @Test fun remoteActualSourceArrivingBeforeEitherEpisodeSnapshotSurvivesColdHydration() {
        val source = catalog("4k")
        val alias = catalog("hd")
        val original = episode(source)
        val alternate = episode(alias)
        val progress = WatchProgress(alternate.id, 43_000L, 100_000L, false, 1_000L, "before-hydration")
        assertTrue(database.importRemoteProgress(progress.copy(sourceOrigin = remoteOrigin(original, source, progress)),
            providerIdIfMediaIsMissing = alias.providerId))
        reopen()
        hydrate(alias, alternate)
        hydrate(source, original)
        assertEquals(43_000L, database.watchProgress(original.id)!!.positionMs)
        assertEquals(original.id, database.playbackSourceOrigin(alternate.id)!!.mediaId)
        assertEquals(PlaybackOriginEvidence.REMOTE, database.playbackSourceOrigin(alternate.id)!!.evidence)
        assertEquals(original.id, database.localPersonalizedFeed(true, 30).sections.single().items.single().media.id)
    }

    @Test fun boundedContinuationUsesEventIdTieOrderAndFallsBackOnlyWhenActualNextIsAbsent() {
        val movie = catalog("movie", contentType = ContentType.MOVIE)
        val others = (1..33).map { number -> movie.copy(
            id = movie.providerId.toString() + ":movie:old-" + number, remoteId = "old-" + number,
            name = "Other work " + number, metadata = mapOf("tmdb_id" to (1000 + number).toString())) }
        val newest = movie.copy(id = movie.providerId.toString() + ":movie:zz-last", remoteId = "zz-last",
            name = "Latest work", metadata = mapOf("tmdb_id" to "9999"))
        database.upsertMediaSnapshots(others + newest)
        others.forEach { database.importRemoteProgress(WatchProgress(it.id, 10_000L, 100_000L, false, 1_000L, "a-event")) }
        database.importRemoteProgress(WatchProgress(newest.id, 20_000L, 100_000L, false, 1_000L, "z-event"))
        assertEquals(newest.id, database.localPersonalizedFeed(true, 1).sections.single().items.single().media.id)

        val source = catalog("4k")
        val alias = catalog("hd")
        val original = episode(source)
        val alternate = episode(alias)
        val aliasNext = episode(alias, number = 2)
        hydrate(source, original)
        hydrate(alias, alternate, aliasNext)
        database.updateHistory(original.id, 100_000L, 100_000L, true, 2_000L)
        val item = database.localPersonalizedFeed(true, 1).sections.single().items.single()
        assertEquals(aliasNext.id, item.media.id)
        assertEquals(aliasNext.streamUrl, item.media.streamUrl)
        assertEquals(alias.id, item.parentSeries!!.id)
        assertEquals(source.id, item.sourceOrigin!!.parentSeriesMediaId)
        assertNull(item.progress)
    }

    @Test fun progressBeforeEpisodeHydrationSurvivesReopenAndNewProviderEpisodeIds() {
        val source = catalog("source")
        val alias = catalog("alias")
        val original = episode(source)
        hydrate(source, original)
        database.updateHistory(original.id, 45_000L, 100_000L, false, 1_000L)
        val evidence = database.cachedWatchHistory(listOf(alias)).getValue(alias.id)
        assertEquals(original.id, evidence.mediaId)
        assertFalse(evidence.available)
        reopen()

        val alternate = episode(alias)
        hydrate(alias, alternate)
        assertEquals(45_000L, database.episodeQueue(alias).single().resumePositionMs)
        assertEquals(alternate.id, database.cachedWatchHistory(listOf(alias)).getValue(alias.id).mediaId)
        database.removeFromFeed(original.id, 2_000L)
        val changedId = alternate.copy(id = alias.providerId.toString() + ":episode:new-id")
        hydrate(alias, changedId)
        assertTrue(database.watchProgress(changedId.id)!!.removed)
        assertTrue(database.cachedWatchHistory(listOf(source, alias)).isEmpty())
    }

    @Test fun completionStartOverRemovalAndUndoShareOneAbsoluteState() {
        val source = catalog("source")
        val alias = catalog("alias")
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 35_000L, 100_000L, false, 1_000L)
        database.markWatched(alternate.id, 2_000L)
        assertTrue(database.watchProgress(original.id)!!.completed)
        assertEquals(0L, database.episodeQueue(source).single().resumePositionMs)

        database.startOver(original.id, 3_000L)
        assertFalse(database.watchProgress(alternate.id)!!.completed)
        assertEquals(0L, database.watchProgress(alternate.id)!!.positionMs)
        val (restore, _) = database.removeFromFeed(alternate.id, 4_000L)!!
        assertTrue(database.watchProgress(original.id)!!.removed)
        database.restoreWatchProgress(restore, 5_000L)
        assertFalse(database.watchProgress(original.id)!!.removed)
        assertFalse(database.watchProgress(original.id)!!.completed)
    }

    @Test fun anOlderRemoteAliasOrInFlightAckCannotOverwriteNewerPendingProgress() {
        val source = catalog("source", providerType = ProviderType.CATALOG_SERVER)
        val alias = catalog("alias", providerType = ProviderType.CATALOG_SERVER)
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        val old = database.updateHistory(original.id, 20_000L, 100_000L, false, 1_000L)!!
        val newest = database.updateHistory(alternate.id, 55_000L, 100_000L, false, 2_000L)!!
        assertTrue(database.pendingProgressMutations(source.providerId).isEmpty())
        assertEquals(1, database.pendingProgressMutations(alias.providerId).size)
        assertFalse(database.importRemoteProgress(old.progress, forceMatchingEvent = true))
        assertEquals(55_000L, database.watchProgress(original.id)!!.positionMs)
        assertEquals(newest.progress.eventId, database.watchProgress(original.id)!!.eventId)
        val server = WatchProgress(original.id, 65_000L, 120_000L, false, 3_000L, "remote-event")
        assertTrue(database.importRemoteProgress(server))
        assertEquals(65_000L, database.watchProgress(alternate.id)!!.positionMs)
        assertFalse(database.importRemoteProgress(server, forceMatchingEvent = true))
        assertEquals(100_000L, database.mediaById(alternate.id)!!.durationMs)
    }

    @Test fun aDirectSourceQueuesOnTheActualCatalogAliasProvider() {
        val source = catalog("direct")
        val alias = catalog("server", providerType = ProviderType.CATALOG_SERVER)
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        val result = database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)!!

        assertTrue(result.queuedForServer)
        assertEquals(alias.providerId, result.providerId)
        assertEquals(original.id, result.progress.mediaId)
        assertTrue(database.pendingProgressMutations(source.providerId).isEmpty())
        val pending = database.pendingProgressMutations(alias.providerId).single()
        assertEquals(alternate.id, pending.mediaId)
        assertEquals("8:episode:" + alternate.id.substringAfterLast(':'), pending.serverMediaId)
        assertEquals(result.progress.eventId, pending.progress.eventId)
    }

    @Test fun knownYearOrExternalIdConflictsNeverShareProgress() {
        val source = catalog("source")
        val remake = catalog("remake", year = 2026)
        val conflict = catalog("conflict", tmdb = "999")
        val original = episode(source)
        hydrate(source, original)
        hydrate(remake, episode(remake))
        hydrate(conflict, episode(conflict))
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        assertNull(database.watchProgress(episode(remake).id))
        assertNull(database.watchProgress(episode(conflict).id))
        assertEquals(emptyList<MediaEntry>(), database.exactWorkMediaVersions(source.id))
    }

    @Test fun unknownOrDuplicateEpisodeCoordinatesCannotShare() {
        val source = catalog("source")
        val alias = catalog("alias")
        val unknown = episode(source, number = 0)
        val unknownAlias = episode(alias, number = 0)
        hydrate(source, unknown)
        hydrate(alias, unknownAlias)
        database.updateHistory(unknown.id, 40_000L, 100_000L, false, 1_000L)
        assertNull(database.watchProgress(unknownAlias.id))

        val original = episode(source)
        val duplicate = original.copy(id = source.providerId.toString() + ":episode:duplicate")
        val alternate = episode(alias)
        hydrate(source, original, duplicate)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 50_000L, 100_000L, false, 2_000L)
        assertNull(database.watchProgress(alternate.id))
    }

    @Test fun seasonZeroSpecialsShareOnlyWithTheSameNumber() {
        val source = catalog("source")
        val alias = catalog("alias")
        val special = episode(source, season = 0, number = 1)
        val same = episode(alias, season = 0, number = 1)
        val different = episode(alias, season = 0, number = 2)
        hydrate(source, special)
        hydrate(alias, same, different)
        database.updateHistory(special.id, 40_000L, 100_000L, false, 1_000L)
        assertEquals(40_000L, database.watchProgress(same.id)!!.positionMs)
        assertNull(database.watchProgress(different.id))
    }

    @Test fun reusedProviderShowIdsRetireOldPlaybackAndOriginalProgress() {
        val source = catalog("source")
        val original = episode(source)
        hydrate(source, original)
        val captured = database.mediaById(original.id)!!
        val checkpoint = database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)!!.progress
        val replacement = source.copy(name = "Dark", year = 2017, metadata = source.metadata + ("tmdb_id" to "70523"))
        database.upsertMediaSnapshots(listOf(replacement))
        assertNull(database.watchProgress(original.id))
        assertNull(database.mediaById(original.id))
        assertTrue(database.episodeQueue(replacement).isEmpty())
        assertNull(database.seriesSnapshotFetchedAt(replacement, 0))
        assertTrue(database.localPersonalizedFeed(true, 30).sections.flatMap { it.items }.isEmpty())
        assertFalse(database.importRemoteProgress(checkpoint, forceMatchingEvent = true))
        assertThrows(IllegalStateException::class.java) {
            database.requirePlayableMediaSnapshot(captured, source.exactMediaWorkIdentity())
        }

        val darkPilot = original.copy(name = "Dark pilot", streamUrl = "https://example.invalid/dark-pilot.mp4")
        hydrate(replacement, darkPilot)
        val restored = database.episodeQueue(replacement).single()
        assertEquals(darkPilot.streamUrl, restored.streamUrl)
        assertEquals(0L, restored.resumePositionMs)
        assertNull(database.watchProgress(original.id))
        assertEquals(0L, database.mediaById(original.id)!!.resumePositionMs)
        assertThrows(IllegalStateException::class.java) {
            database.requirePlayableMediaSnapshot(captured, source.exactMediaWorkIdentity())
        }
        val darkAlias = catalog("dark", name = "Dark", year = 2017, tmdb = "70523")
        hydrate(darkAlias, episode(darkAlias))
        assertNull(database.watchProgress(episode(darkAlias).id))
        database.updateHistory(darkPilot.id, 15_000L, 100_000L, false, 2_000L)
        assertEquals(15_000L, database.watchProgress(episode(darkAlias).id)!!.positionMs)
        reopen()
        assertEquals(15_000L, database.watchProgress(darkPilot.id)!!.positionMs)
    }

    @Test fun aKnownWorkChangeWhileDisabledStillRetiresTheOldEpisodeSnapshot() {
        val source = catalog("source")
        val original = episode(source)
        hydrate(source, original)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        database.saveProvider(database.provider(source.providerId)!!.copy(enabled = false))
        val replacement = source.copy(name = "Dark", year = 2017, metadata = mapOf("tmdb_id" to "70523"))
        database.upsertMediaSnapshots(listOf(replacement))
        assertNull(database.watchProgress(original.id))
        assertTrue(database.episodeQueue(replacement).isEmpty())
        database.saveProvider(database.provider(source.providerId)!!.copy(enabled = true))
        assertTrue(database.episodeQueue(replacement).isEmpty())
        assertNull(database.mediaById(original.id))
        assertNull(database.seriesSnapshotFetchedAt(replacement, 0))
    }

    @Test fun aDelayedOldParentCannotOverwriteFreshReplacementEpisodesOrCompleteness() {
        val source = catalog("source")
        val original = episode(source)
        hydrate(source, original)
        val replacement = source.copy(name = "Dark", year = 2017, metadata = mapOf("tmdb_id" to "70523"))
        database.upsertMediaSnapshots(listOf(replacement))
        val darkPilot = original.copy(name = "Dark pilot", streamUrl = "https://example.invalid/dark-pilot.mp4")
        database.upsertSeriesEpisodes(replacement, mapOf(1 to listOf(darkPilot)), fetchedAt = 2_000L)

        assertThrows(SeriesIdentityChangedException::class.java) {
            database.upsertSeriesEpisodes(source, mapOf(1 to listOf(original)), fetchedAt = 3_000L)
        }
        assertEquals("Dark", database.mediaById(source.id)!!.name)
        assertEquals(darkPilot.streamUrl, database.episodeQueue(replacement).single().streamUrl)
        assertEquals(2_000L, database.seriesSnapshotFetchedAt(replacement, 1))
    }

    @Test fun sourceEpisodeIdReusedAtADifferentKnownCoordinateCannotCarryTheOldCheckpoint() {
        val source = catalog("source")
        val alias = catalog("alias")
        val original = episode(source)
        val first = episode(alias)
        val second = episode(alias, number = 2)
        hydrate(source, original)
        hydrate(alias, first, second)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        val replacement = original.copy(episodeNumber = 2, name = "Second episode")
        hydrate(source, replacement)
        assertNull(database.watchProgress(original.id))
        assertNull(database.watchProgress(first.id))
        assertNull(database.watchProgress(second.id))
        assertEquals(2, database.episodeQueue(source).single().episodeNumber)
        assertEquals(0L, database.episodeQueue(source).single().resumePositionMs)
    }

    @Test fun aLateSourceCoordinateCorrectionClearsCachedAliasProgressWithoutChangingRootAuthority() {
        val source = catalog("source")
        val alias = catalog("alias")
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        val before = requireNotNull(database.cachedSeriesDetails(alias.id))
        val previous = before.details.seasons.getValue(1).single()
        assertEquals(40_000L, previous.watchProgress!!.positionMs)

        assertTrue(database.upsertSeriesEpisodes(source,
            mapOf(1 to listOf(original.copy(episodeNumber = 2, name = "New provider coordinate")))))
        val fresh = requireNotNull(database.cachedSeriesDetails(alias.id))
        val current = fresh.details.seasons.getValue(1).single()
        assertEquals(before.details.series.exactMediaWorkMatchContext(),
            fresh.details.series.exactMediaWorkMatchContext())
        assertTrue(fresh.complete)
        assertEquals(before.details.series.id, fresh.details.series.id)
        assertEquals(previous.id, current.id)
        assertEquals(previous.providerId, current.providerId)
        assertEquals(previous.seriesRemoteId, current.seriesRemoteId)
        assertEquals(previous.seasonNumber, current.seasonNumber)
        assertEquals(previous.episodeNumber, current.episodeNumber)
        assertEquals(previous.streamUrl, current.streamUrl)
        assertEquals(previous.durationMs, current.durationMs)
        assertNull(current.watchProgress)
        assertEquals(0L, current.resumePositionMs)
        assertNull(current.lastPlayedAt)
    }

    @Test fun unknownEpisodeCoordinateRepairKeepsOnlyTheActualSourcesCheckpoint() {
        val source = catalog("source")
        val alias = catalog("alias")
        val original = episode(source, number = 0)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        hydrate(source, original.copy(episodeNumber = 1))
        assertEquals(40_000L, database.watchProgress(original.id)!!.positionMs)
        assertEquals(40_000L, database.episodeQueue(source).single().resumePositionMs)
        assertNull(database.watchProgress(alternate.id))
    }

    @Test fun harmlessSourceEnrichmentPreservesOriginalProgressAndCompleteSnapshot() {
        val source = catalog("source", year = null, tmdb = "")
        val original = episode(source)
        hydrate(source, original)
        val captured = database.mediaById(original.id)!!
        val fetchedAt = database.seriesSnapshotFetchedAt(source, 1)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        val remake = catalog("remake", year = 2018, tmdb = "842")
        hydrate(remake, episode(remake))
        val enriched = source.copy(year = 2004, metadata = mapOf("tmdb_id" to "4607"))
        database.upsertMediaSnapshots(listOf(enriched))
        assertEquals(40_000L, database.watchProgress(original.id)!!.positionMs)
        assertEquals(fetchedAt, database.seriesSnapshotFetchedAt(enriched, 1))
        // The compatible older request must not roll the root year/external id back.
        hydrate(source, original)
        assertEquals(2004, database.mediaById(source.id)!!.year)
        assertEquals("4607", database.mediaById(source.id)!!.metadata["tmdb_id"])
        assertEquals(40_000L, database.episodeQueue(enriched).single().resumePositionMs)
        assertNull(database.watchProgress(episode(remake).id))
        database.requirePlayableMediaSnapshot(captured, source.exactMediaWorkIdentity())
    }

    @Test fun correctedSourceIdentityImmediatelyClearsPriorAliasesAndRejectsTheirLateAck() {
        val source = catalog("source")
        val alias = catalog("alias")
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        val checkpoint = database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)!!.progress
        database.toggleFavorite(alternate.id)
        val changed = database.upsertMediaSnapshots(listOf(source.copy(
            name = "Dark", year = 2017, metadata = mapOf("tmdb_id" to "70523"))))
        assertTrue(changed)
        // These reads intentionally precede any watch-history lookup or another playback write.
        assertNull(database.watchProgress(alternate.id))
        assertEquals(0L, database.episodeQueue(alias).single().resumePositionMs)
        assertEquals(0L, database.mediaById(alternate.id)!!.resumePositionMs)
        assertTrue(database.mediaById(alternate.id)!!.favorite)
        assertFalse(database.importRemoteProgress(checkpoint.copy(mediaId = alternate.id), forceMatchingEvent = true))
        assertFalse(database.localPersonalizedFeed(true, 30).sections.flatMap { it.items }
            .any { it.parentSeries?.id == alias.id })
    }

    @Test fun providerRenameKeepsRetainedCatalogVersionsAndProgressEligible() {
        val source = catalog("source")
        val alias = catalog("alias")
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 30_000L, 100_000L, false, 1_000L)
        val profile = database.provider(source.providerId)!!
        database.saveProvider(profile.copy(name = "Renamed", syncIntervalHours = 12))
        assertEquals(listOf(alias.id), database.exactWorkMediaVersions(source.id).map(MediaEntry::id))
        database.updateHistory(alternate.id, 55_000L, 100_000L, false, 2_000L)
        assertEquals(55_000L, database.watchProgress(original.id)!!.positionMs)
    }

    @Test fun newlyDiscoveredConflictingIdsDiscardOldProjectedBridges() {
        val source = catalog("source", tmdb = "")
        val alias = catalog("alias", tmdb = "")
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        assertEquals(40_000L, database.watchProgress(alternate.id)!!.positionMs)
        database.upsertMediaSnapshots(listOf(source.copy(metadata = mapOf("tmdb_id" to "1"))))
        database.upsertMediaSnapshots(listOf(alias.copy(metadata = mapOf("tmdb_id" to "2"))))
        assertNull(database.watchProgress(alternate.id))
        assertEquals(40_000L, database.watchProgress(original.id)!!.positionMs)
        assertTrue(database.cachedWatchHistory(listOf(alias)).isEmpty())
    }

    @Test fun aNewPartialIdConflictInvalidatesEarlierProjectionsAcrossTranslatedTitles() {
        val first = catalog("first", name = "Lost").copy(
            metadata = mapOf("tmdb_id" to "4607", "imdb_id" to "tt0411008"))
        database.upsertMediaSnapshots(listOf(first))
        val partial = catalog("partial", name = "Perdidos")
        val firstEpisode = episode(first)
        val played = episode(partial)
        hydrate(first, firstEpisode)
        hydrate(partial, played)
        database.updateHistory(played.id, 40_000L, 100_000L, false, 1_000L)
        assertEquals(40_000L, database.watchProgress(firstEpisode.id)!!.positionMs)

        val conflict = catalog("conflict", name = "Verloren").copy(
            metadata = mapOf("tmdb_id" to "4607", "imdb_id" to "tt1234567"))
        database.upsertMediaSnapshots(listOf(conflict))
        hydrate(conflict, episode(conflict))
        assertNull(database.watchProgress(firstEpisode.id))
        assertNull(database.watchProgress(episode(conflict).id))
        assertEquals(40_000L, database.watchProgress(played.id)!!.positionMs)
        assertTrue(database.exactWorkMediaVersions(partial.id).isEmpty())
    }

    @Test fun enablingARetainedConflictingProviderInvalidatesProjectedProgressImmediately() {
        val first = catalog("first", name = "Lost").copy(
            metadata = mapOf("tmdb_id" to "4607", "imdb_id" to "tt0411008"))
        database.upsertMediaSnapshots(listOf(first))
        val partial = catalog("partial", name = "Perdidos")
        val conflict = catalog("conflict", name = "Verloren").copy(
            metadata = mapOf("tmdb_id" to "4607", "imdb_id" to "tt1234567"))
        database.upsertMediaSnapshots(listOf(conflict))
        database.saveProvider(database.provider(conflict.providerId)!!.copy(enabled = false))
        hydrate(first, episode(first))
        hydrate(partial, episode(partial))
        database.updateHistory(episode(partial).id, 40_000L, 100_000L, false, 1_000L)
        assertEquals(40_000L, database.watchProgress(episode(first).id)!!.positionMs)

        database.saveProvider(database.provider(conflict.providerId)!!.copy(enabled = true))
        assertNull(database.watchProgress(episode(first).id))
        assertEquals(0L, database.episodeQueue(first).single().resumePositionMs)
        assertEquals(40_000L, database.watchProgress(episode(partial).id)!!.positionMs)
        assertTrue(database.exactWorkMediaVersions(partial.id).isEmpty())

        database.saveProvider(database.provider(conflict.providerId)!!.copy(enabled = false))
        assertEquals(40_000L, database.episodeQueue(first).single().resumePositionMs)
    }

    @Test fun serverPickingOneVersionDoesNotInferDeletionOfOtherVersions() {
        val source = catalog("source")
        val alias = catalog("alias")
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        database.reconcileRemoteContinuationSnapshot(alias.providerId, setOf(source.id), 2_000L, true)
        assertFalse(database.watchProgress(alternate.id)!!.removed)
        val live = alias.copy(id = alias.providerId.toString() + ":live:channel",
            remoteId = "channel", type = ContentType.LIVE)
        database.upsertMediaSnapshots(listOf(live))
        for (id in listOf(alias.id, live.id)) database.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO media_user_state(media_id,provider_id,progress_updated_at) VALUES(?,?,?)",
            arrayOf<Any>(id, alias.providerId, 1_000L),
        )
        database.reconcileRemoteContinuationSnapshot(alias.providerId, emptySet(), 3_000L, true)
        assertTrue(database.watchProgress(alternate.id)!!.removed)
        for (id in listOf(alias.id, live.id)) assertFalse(database.watchProgress(id)!!.removed)
        database.reconcileRemoteContinuationSnapshot(alias.providerId, setOf(source.id), 4_000L, true)
        assertFalse(database.watchProgress(alternate.id)!!.removed)
    }

    @Test fun progressAndIdentityStayWithinTheirOwningAccount() {
        val accountA = "acct-" + "a".repeat(48)
        val accountB = "acct-" + "b".repeat(48)
        database.switchPersonalizationUserState(accountA, false)
        val sourceA = catalog("source", providerType = ProviderType.CATALOG_SERVER)
        val aliasA = catalog("alias", providerType = ProviderType.CATALOG_SERVER)
        hydrate(sourceA, episode(sourceA))
        hydrate(aliasA, episode(aliasA))
        database.updateHistory(episode(sourceA).id, 40_000L, 100_000L, false, 1_000L, accountA)

        database.switchPersonalizationUserState(accountB, false)
        val sourceB = catalog("source", providerType = ProviderType.CATALOG_SERVER)
        hydrate(sourceB, episode(sourceB))
        assertTrue(database.cachedWatchHistory(listOf(sourceA, aliasA, sourceB)).isEmpty())
        assertNull(database.watchProgress(episode(sourceB).id))
        database.updateHistory(episode(sourceB).id, 60_000L, 100_000L, false, 2_000L, accountB)
        database.switchPersonalizationUserState(accountA, false)
        assertEquals(40_000L, database.watchProgress(episode(aliasA).id)!!.positionMs)
        assertNull(database.watchProgress(episode(sourceB).id))
    }

    @Test fun legacyAccountMergeReconcilesOnlyChangedCheckpointsBeforeSameOwnerStartup() {
        context.installWorkQueryCounter(database)
        val account = "acct-" + "a".repeat(48)
        database.switchPersonalizationUserState(account, false)
        val source = catalog("adopted-source", providerType = ProviderType.CATALOG_SERVER)
        val alias = catalog("adopted-alias", providerType = ProviderType.CATALOG_SERVER)
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        // A retained pre-event-ID ledger on an explicitly adopted provider. No account
        // playback or catalog refresh should be needed to make its aliases resumable.
        database.writableDatabase.execSQL(
            "INSERT INTO personalization_user_state(account_namespace,media_id,provider_id," +
                "resume_position_ms,last_played_at,progress_position_ms,duration_ms,progress_updated_at,progress_event_id) " +
                "VALUES(?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(LEGACY_PERSONALIZATION_NAMESPACE, original.id, source.providerId,
                45_000L, 1_000L, 45_000L, 100_000L, 1_000L, ""),
        )
        assertNull(database.watchProgress(original.id))
        assertNull(database.watchProgress(alternate.id))

        database.mergeLegacyPersonalizationUserStateIntoAccount(source.providerId, account, mergedAt = 2_000L)

        val shared = requireNotNull(database.watchProgress(alternate.id))
        assertEquals(45_000L, shared.positionMs)
        assertEquals(1_000L, shared.playedAt)
        assertEquals("", shared.eventId)
        assertEquals(45_000L, database.episodeQueue(alias).single().resumePositionMs)
        context.workIdentityQueries.set(0)
        database.mergeLegacyPersonalizationUserStateIntoAccount(source.providerId, account, mergedAt = 3_000L)
        assertEquals("Replaying the same legacy merge must not reconcile unchanged work", 0,
            context.workIdentityQueries.get())
        reopen()
        database.switchPersonalizationUserState(account, false)
        assertEquals(shared, database.watchProgress(alternate.id))
        assertEquals(45_000L, database.episodeQueue(alias).single().resumePositionMs)
        database.readableDatabase.rawQuery(
            "SELECT progress_position_ms,progress_updated_at,progress_event_id FROM personalization_user_state " +
                "WHERE account_namespace=? AND media_id=?",
            arrayOf(LEGACY_PERSONALIZATION_NAMESPACE, original.id),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(45_000L, cursor.getLong(0))
            assertEquals(1_000L, cursor.getLong(1))
            assertEquals("", cursor.getString(2))
        }
    }

    @Test fun coldAccountActivationReusesReconciledWatchHistory() {
        verifyColdActivationReusesReconciledHistory("acct-" + "a".repeat(48))
    }

    @Test fun coldGuestActivationReusesReconciledWatchHistory() {
        verifyColdActivationReusesReconciledHistory(LEGACY_PERSONALIZATION_NAMESPACE)
    }

    private fun verifyColdActivationReusesReconciledHistory(namespace: String) {
        context.installWorkQueryCounter(database)
        database.switchPersonalizationUserState(namespace, false)
        val checkpoints = (1..8).map { index ->
            val source = catalog("startup-source-$index", name = "Startup show $index", tmdb = "${9000 + index}",
                providerType = ProviderType.CATALOG_SERVER)
            val alias = catalog("startup-alias-$index", name = source.name, tmdb = "${9000 + index}",
                providerType = ProviderType.CATALOG_SERVER)
            val original = episode(source)
            val alternate = episode(alias)
            hydrate(source, original)
            hydrate(alias, alternate)
            database.updateHistory(original.id, 40_000L + index, 100_000L, false, 1_000L + index, namespace)
            Triple(alias, alternate, database.watchProgress(alternate.id)!!)
        }
        assertTrue("The observer must see exact-work reads during history setup", context.workIdentityQueries.get() > 0)
        database.close()
        database = IptvDatabase(context)
        context.installWorkQueryCounter(database)
        database.readableDatabase
        context.workIdentityQueries.set(0)
        val startedAt = android.os.SystemClock.elapsedRealtime()

        // MainActivity waits for account activation before it creates the browse ViewModel.
        // A cold process with the same durable owner must reuse the saved checkpoints.
        database.switchPersonalizationUserState(namespace, false)

        val workReads = context.workIdentityQueries.get()
        Log.i("StartupHistoryProbe", "namespaceKind=" + if (namespace == LEGACY_PERSONALIZATION_NAMESPACE) "guest" else "account")
        Log.i("StartupHistoryProbe", "workIdentityQueries=$workReads, elapsedMs=" +
            (android.os.SystemClock.elapsedRealtime() - startedAt))
        checkpoints.forEach { (alias, episode, checkpoint) ->
            assertEquals(checkpoint, database.watchProgress(episode.id))
            assertEquals(checkpoint.positionMs, database.episodeQueue(alias).single().resumePositionMs)
        }
        assertEquals("Cold activation must not replay exact-work reconciliation for unchanged history", 0, workReads)
    }

    @Test fun version21UpgradeBackfillsIdentitiesWithoutLosingHistory() {
        val source = catalog("source")
        val alias = catalog("alias")
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        database.writableDatabase.delete("media_user_state", "media_id=?", arrayOf(alternate.id))
        database.writableDatabase.execSQL("UPDATE media SET resume_position_ms=0,last_played_at=NULL WHERE id=?", arrayOf(alternate.id))
        database.close()
        context.openOrCreateDatabase("open_iptv.db", 0, null).use { legacy ->
            legacy.execSQL("DROP TABLE progress_work_sources")
            legacy.execSQL("DROP TABLE media_work_identity")
            legacy.version = 21
        }
        database = IptvDatabase(context)
        assertEquals(40_000L, database.episodeQueue(alias).single().resumePositionMs)
        assertEquals(2, database.providers().size)
        assertEquals(IptvDatabase.DATABASE_VERSION, database.readableDatabase.version)
        reopen()
        assertEquals(40_000L, database.watchProgress(alternate.id)!!.positionMs)
    }

    @Test fun anInactiveAccountBindsItsMigratedHistoryBeforeDirectAliasReads() {
        val accountA = "acct-" + "a".repeat(48)
        val accountB = "acct-" + "b".repeat(48)
        database.switchPersonalizationUserState(accountA, false)
        val source = catalog("source", providerType = ProviderType.CATALOG_SERVER)
        val alias = catalog("alias", providerType = ProviderType.CATALOG_SERVER)
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L, accountA)
        database.writableDatabase.delete("media_user_state", "media_id=?", arrayOf(alternate.id))
        database.writableDatabase.execSQL(
            "UPDATE media SET resume_position_ms=0,last_played_at=NULL WHERE id=?", arrayOf(alternate.id))
        database.switchPersonalizationUserState(accountB, false)
        database.close()
        context.openOrCreateDatabase("open_iptv.db", 0, null).use { legacy ->
            legacy.execSQL("DROP TABLE progress_work_sources")
            legacy.execSQL("DROP TABLE media_work_identity")
            legacy.version = 21
        }
        database = IptvDatabase(context)
        assertNull(database.watchProgress(alternate.id))
        database.switchPersonalizationUserState(accountA, false)
        assertEquals(40_000L, database.episodeQueue(alias).single().resumePositionMs)
        assertEquals(40_000L, database.watchProgress(alternate.id)!!.positionMs)
        reopen()
        assertEquals(40_000L, database.watchProgress(alternate.id)!!.positionMs)
    }

    @Test fun aDeferredSwitchBindsTheMigratedHistoryInShortSteps() {
        val accountA = "acct-" + "a".repeat(48)
        val accountB = "acct-" + "b".repeat(48)
        database.switchPersonalizationUserState(accountA, false)
        val source = catalog("source", providerType = ProviderType.CATALOG_SERVER)
        val alias = catalog("alias", providerType = ProviderType.CATALOG_SERVER)
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L, accountA)
        database.writableDatabase.delete("media_user_state", "media_id=?", arrayOf(alternate.id))
        database.writableDatabase.execSQL(
            "UPDATE media SET resume_position_ms=0,last_played_at=NULL WHERE id=?", arrayOf(alternate.id))
        database.switchPersonalizationUserState(accountB, false)
        database.close()
        context.openOrCreateDatabase("open_iptv.db", 0, null).use { legacy ->
            legacy.execSQL("DROP TABLE progress_work_sources")
            legacy.execSQL("DROP TABLE media_work_identity")
            legacy.version = 21
        }
        database = IptvDatabase(context)

        // A viewer switch publishes at once and leaves the replay to short later steps.
        assertTrue(database.switchPersonalizationUserState(accountA, false, deferProgressReconcile = true))
        assertNull(database.watchProgress(alternate.id))
        var after = ""
        var steps = 0
        while (steps < 10) {
            val batch = requireNotNull(database.reconcileActiveProgressBatch(accountA, after, limit = 1))
            steps += 1
            after = batch.lastMediaId ?: break
            if (batch.finished) break
        }
        assertEquals(40_000L, database.episodeQueue(alias).single().resumePositionMs)
        assertEquals(40_000L, database.watchProgress(alternate.id)!!.positionMs)
        assertFalse(database.switchPersonalizationUserState(accountA, false, deferProgressReconcile = true))

        // A step queued for an owner that is no longer active changes nothing.
        assertTrue(database.switchPersonalizationUserState(accountB, false, deferProgressReconcile = true))
        assertNull(database.reconcileActiveProgressBatch(accountA, ""))
        assertNull(database.watchProgress(alternate.id))
    }

    @Test fun inactiveMigratedOriginsSurviveManagedCacheInvalidationBeforeActivation() {
        val accountA = "acct-" + "a".repeat(48)
        val accountB = "acct-" + "b".repeat(48)
        database.switchPersonalizationUserState(accountA, false)
        val source = catalog("source", providerType = ProviderType.CATALOG_SERVER)
        val original = episode(source)
        hydrate(source, original)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L, accountA)
        database.switchPersonalizationUserState(accountB, false)
        database.close()
        context.openOrCreateDatabase("open_iptv.db", 0, null).use { legacy ->
            legacy.execSQL("DROP TABLE progress_work_sources")
            legacy.execSQL("DROP TABLE media_work_identity")
            legacy.version = 21
        }
        database = IptvDatabase(context)
        database.saveProviderWithSecretMutation(
            database.providerForOwner(source.providerId, accountA)!!, "test-ciphertext",
            invalidateCatalog = true, ownerNamespace = accountA, preserveAccountProgress = true)
        database.switchPersonalizationUserState(accountA, false)
        val replacement = source.copy(name = "Dark", year = 2017, metadata = mapOf("tmdb_id" to "70523"))
        database.replaceCatalog(source.providerId, emptyList(), listOf(replacement))
        hydrate(replacement, original.copy(name = "Dark pilot", streamUrl = "https://example.invalid/dark.mp4"))
        assertNull(database.watchProgress(original.id))
        assertEquals(0L, database.episodeQueue(replacement).single().resumePositionMs)
        assertTrue(database.localPersonalizedFeed(true, 30).sections.flatMap { it.items }.isEmpty())
    }

    @Test fun rootRefreshReconcilesDurableEpisodeEventsWithoutPromotingUnwatchedRows() = verifyRootLegacyProgress(true)

    @Test fun unchangedRootStillBindsRetainedLegacyEpisodeEventsOnce() = verifyRootLegacyProgress(false)

    private fun verifyRootLegacyProgress(metadataChanged: Boolean) {
        val source = catalog("root-refresh-source")
        val alias = catalog("root-refresh-alias")
        val originals = (1..6).map { episode(source, number = it) }
        val alternates = (1..6).map { episode(alias, number = it) }
        hydrate(source, *originals.toTypedArray())
        hydrate(alias, *alternates.toTypedArray())
        val db = database.writableDatabase
        // Model retained legacy checkpoints that precede root-evidence reconciliation. Include
        // a zero-position event, completion/removal, a missing row and a favorite-only row.
        db.delete("media_user_state", "provider_id IN (?,?)",
            arrayOf(source.providerId.toString(), alias.providerId.toString()))
        for (index in 0..3) {
            db.execSQL("""
                INSERT INTO media_user_state(media_id,provider_id,resume_position_ms,progress_position_ms,
                    duration_ms,completed,feed_removed,progress_updated_at,progress_event_id)
                VALUES(?,?,?,?,?,?,?,?,?)
            """.trimIndent(), arrayOf<Any>(
                originals[index].id, source.providerId,
                if (index == 0) 40_000L else 0L,
                when (index) { 0 -> 40_000L; 2 -> 100_000L; else -> 0L },
                100_000L, if (index == 2) 1 else 0, if (index == 3) 1 else 0,
                (index + 1) * 1_000L, if (index == 1) "" else "retained-event-$index",
            ))
        }
        db.execSQL("INSERT INTO media_user_state(media_id,provider_id,favorite) VALUES(?,?,1)",
            arrayOf<Any>(originals[5].id, source.providerId))
        val retained = originals.take(4).map { requireNotNull(database.watchProgress(it.id)) }

        val refreshed = if (metadataChanged) source.copy(plot = "Refreshed root metadata") else source
        assertTrue(database.upsertMediaSnapshots(listOf(refreshed)))
        assertFalse("The repaired bindings must make the next refresh a no-op", database.upsertMediaSnapshots(listOf(refreshed)))
        retained.forEachIndexed { index, checkpoint ->
            assertEquals(checkpoint.copy(mediaId = alternates[index].id), database.watchProgress(alternates[index].id))
            assertEquals(alternates[index].streamUrl, database.mediaById(alternates[index].id)!!.streamUrl)
        }
        assertEquals(0L, database.watchProgress(alternates[1].id)!!.positionMs)
        assertTrue(database.watchProgress(alternates[2].id)!!.completed)
        assertTrue(database.watchProgress(alternates[3].id)!!.removed)
        for (index in 4..5) {
            assertNull(database.watchProgress(originals[index].id))
            assertNull(database.watchProgress(alternates[index].id))
        }
        // This fixture inserts retained user state directly, so apply its supported overlay
        // before checking favorites; mediaById alone reads the raw catalog snapshot.
        val favoriteRows = database.withStoredUserState(
            listOf(originals[5].id, alternates[5].id).map { requireNotNull(database.mediaById(it)) },
        ).associateBy(MediaEntry::id)
        assertTrue(favoriteRows.getValue(originals[5].id).favorite)
        assertFalse(favoriteRows.getValue(alternates[5].id).favorite)

        // The same root lookup must also visit these events when new facts invalidate their
        // projected copies; zero-position and removed checkpoints are not exempt from identity.
        database.upsertMediaSnapshots(listOf(source.copy(
            name = "Dark", year = 2017, metadata = mapOf("tmdb_id" to "70523"))))
        alternates.forEach { assertNull(database.watchProgress(it.id)) }
    }

    @Test fun zeroPositionLegacyEventsStillSupersedeOlderSharedCheckpointsAfterReopen() {
        val source = catalog("source")
        val alias = catalog("alias")
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        assertTrue(database.importRemoteProgress(WatchProgress(original.id, 0L, 100_000L, false, 2_000L, "")))
        reopen()
        database.switchPersonalizationUserState(database.activePersonalizationUserStateNamespace(), false)
        assertEquals(0L, database.watchProgress(alternate.id)!!.positionMs)
        assertEquals(2_000L, database.watchProgress(alternate.id)!!.playedAt)
    }

    @Test fun groupedMoviesShareProgressWithoutChangingProviderUrls() {
        val source = catalog("source", contentType = ContentType.MOVIE)
        val alias = catalog("alias", contentType = ContentType.MOVIE)
        database.updateHistory(source.id, 40_000L, 100_000L, false, 1_000L)
        assertEquals(40_000L, database.mediaById(alias.id)!!.resumePositionMs)
        assertEquals(alias.streamUrl, database.mediaById(alias.id)!!.streamUrl)
        assertEquals(setOf(source.id, alias.id), database.cachedWatchHistory(listOf(source, alias)).keys)
        assertEquals(1, database.localPersonalizedFeed(true, 30).sections.flatMap { it.items }.size)
    }

    @Test fun aColdCurrentRootCarriesHiddenConflictEvidenceBeforeEpisodeProgressHydration() {
        val provider = database.saveProvider(ProviderProfile(name = "Cold catalog", type = ProviderType.CATALOG_SERVER))
        val source = MediaEntry("$provider:series:cold", provider, "cold", ContentType.SERIES,
            name = "Bad Sisters", year = 2022,
            metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt15469618"))
        val conflict = source.copy(name = "Malas hermanas",
            metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt0000001"))
        val original = episode(source)
        val wireRoot = source.evidence(10, setOf(source.id), listOf(source, conflict))
        val checkpoint = WatchProgress(original.id, 43_000L, 100_000L, false, 1_000L, "cold-event")
        assertTrue(database.importRemoteProgress(checkpoint.copy(exactWorkRoot = wireRoot,
            sourceOrigin = remoteOrigin(original, source, checkpoint)), providerIdIfMediaIsMissing = provider))
        assertEquals(1, database.mediaForProviderType(provider, ContentType.SERIES).size)
        assertTrue("Witnesses never become catalog rows",
            database.mediaForProviderType(provider, ContentType.SERIES).none { it.name == conflict.name })
        reopen()
        val partial = catalog("outside-partial", name = "Bad Sisters", year = 2022, tmdb = "124008")
        hydrate(partial, episode(partial))
        hydrate(source, original)
        assertEquals(43_000L, database.episodeQueue(source).single().resumePositionMs)
        assertNull(database.watchProgress(episode(partial).id))
        assertTrue(database.exactWorkMediaVersions(source.id).isEmpty())
        val searchRoots = database.withCurrentExactWorkContext(listOf(database.mediaById(source.id)!!, partial))
        assertEquals(2, groupedExactMediaCandidates(searchRoots).size)
        assertEquals(original.id, database.localPersonalizedFeed(true, 30).sections.single().items.single().media.id)
    }

    @Test fun newerWitnessesClearOldProjectionsBeforeAnUnchangedEventAndOldAckCannotRestoreThem() {
        val source = catalog("source", providerType = ProviderType.CATALOG_SERVER).copy(
            metadata = mapOf("tmdb_id" to "4607", "imdb_id" to "tt0411008"))
        database.upsertMediaSnapshots(listOf(source))
        val alias = catalog("outside-partial")
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        val checkpoint = database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)!!.progress
        assertEquals(40_000L, database.watchProgress(alternate.id)!!.positionMs)
        val conflict = source.copy(name = "Perdus", metadata = mapOf("tmdb_id" to "4607", "imdb_id" to "tt1234567"))
        val corrected = checkpoint.copy(exactWorkRoot = source.evidence(20, setOf(source.id), listOf(source, conflict)),
            sourceOrigin = remoteOrigin(original, source, checkpoint))
        assertTrue(database.importRemoteProgress(corrected))
        assertNull(database.watchProgress(alternate.id))
        assertEquals(0L, database.episodeQueue(alias).single().resumePositionMs)
        assertEquals(original.id, database.localPersonalizedFeed(true, 30).sections.single().items.single().media.id)
        val old = checkpoint.copy(mediaId = alternate.id,
            exactWorkRoot = source.evidence(10, setOf(source.id), listOf(source)),
            sourceOrigin = remoteOrigin(original, source, checkpoint))
        assertFalse(database.importRemoteProgress(old, forceMatchingEvent = true))
        val forbiddenNewEvent = old.copy(positionMs = 65_000L, playedAt = 2_000L, eventId = "new-forbidden-copy",
            exactWorkRoot = null,
            sourceOrigin = old.sourceOrigin!!.copy(playedAt = 2_000L, eventId = "new-forbidden-copy"))
        assertFalse(database.importRemoteProgress(forbiddenNewEvent))
        reopen()
        assertNull(database.watchProgress(alternate.id))
        assertEquals(40_000L, database.watchProgress(original.id)!!.positionMs)
        assertEquals(20L, database.mediaById(source.id)!!.catalogExactWorkContext()!!.revision)
    }

    @Test fun correctedCompleteContextCanSupersedeAnOlderPeerDenialWithoutAnUnrelatedEpochDrop() {
        val source = catalog("source", providerType = ProviderType.CATALOG_SERVER).copy(
            metadata = mapOf("tmdb_id" to "4607", "imdb_id" to "tt0411008"))
        val alias = source.copy(id = source.providerId.toString() + ":series:partial", remoteId = "partial",
            metadata = mapOf("tmdb_id" to "4607"))
        val conflict = source.copy(name = "Perdus", metadata = mapOf("tmdb_id" to "4607", "imdb_id" to "tt1234567"))
        database.upsertMediaSnapshots(listOf(source.evidence(10, setOf(source.id), listOf(source, alias, conflict)),
            alias.evidence(10, setOf(alias.id), listOf(source, alias, conflict))))
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        assertNull(database.watchProgress(alternate.id))
        database.mergeRemoteExactWorkRoots(listOf(source.evidence(20, setOf(source.id, alias.id),
            listOf(source, alias))), "legacy-v1")
        assertEquals(40_000L, database.watchProgress(alternate.id)!!.positionMs)
        database.mergeRemoteExactWorkRoots(listOf(alias.evidence(15, setOf(alias.id),
            listOf(source, alias, conflict))), "legacy-v1")
        reopen()
        assertEquals(40_000L, database.watchProgress(alternate.id)!!.positionMs)
        assertEquals(listOf(alias.id), database.exactWorkMediaVersions(source.id).map { it.id })
    }

    @Test fun staleOrdinaryRootSnapshotsCannotRelabelACorrectedIdentityOrRestoreItsOldUrl() {
        val source = catalog("source", providerType = ProviderType.CATALOG_SERVER, contentType = ContentType.MOVIE)
        val old = source.evidence(10, setOf(source.id), listOf(source))
        database.upsertMediaSnapshots(listOf(old))
        database.updateHistory(source.id, 40_000L, 100_000L, false, 1_000L)
        val replacement = source.copy(name = "Dark", year = 2017, streamUrl = "https://example.invalid/dark.mp4",
            metadata = source.metadata + ("tmdb_id" to "70523"))
        database.upsertMediaSnapshots(listOf(replacement.evidence(20, setOf(source.id), listOf(replacement))))
        assertNull(database.watchProgress(source.id))
        database.upsertMediaSnapshots(listOf(source.evidence(19, setOf(source.id), listOf(source))))
        assertEquals("Dark", database.mediaById(source.id)!!.name)
        assertEquals(replacement.streamUrl, database.mediaById(source.id)!!.streamUrl)
        database.upsertMediaSnapshots(listOf(source))
        assertEquals("Dark", database.mediaById(source.id)!!.name)
        assertEquals(replacement.streamUrl, database.mediaById(source.id)!!.streamUrl)
        assertNull(database.watchProgress(source.id))
    }

    @Test fun completeCatalogPublicationRetainsContextAndRechecksCorrectionsMadeAfterStaging() {
        val source = catalog("source", providerType = ProviderType.CATALOG_SERVER, contentType = ContentType.MOVIE)
        val conflict = source.copy(name = "Perdus", metadata = source.metadata + ("tmdb_id" to "999"))
        database.upsertMediaSnapshots(listOf(source.evidence(10, setOf(source.id), listOf(source, conflict))))
        assertTrue("New evidence must refresh visible grouping even without watched aliases",
            database.mergeRemoteExactWorkRoots(listOf(source.evidence(11, setOf(source.id), listOf(source))),
                "legacy-v1").changed)
        database.replaceCatalog(source.providerId, emptyList(), listOf(source))
        assertEquals(11L, database.mediaById(source.id)!!.catalogExactWorkContext()!!.revision)
        val replacement = source.copy(name = "Dark", year = 2017, streamUrl = "https://example.invalid/dark.mp4",
            metadata = source.metadata + ("tmdb_id" to "70523"))
        database.replaceCatalogStreaming(source.providerId, emptyList()) { insert ->
            insert(source.evidence(19, setOf(source.id), listOf(source)))
            // A detail response corrects this root while the older full catalog is being staged.
            database.upsertMediaSnapshots(listOf(replacement.evidence(20, setOf(source.id), listOf(replacement))))
        }
        reopen()
        assertEquals("Dark", database.mediaById(source.id)!!.name)
        assertEquals(replacement.streamUrl, database.mediaById(source.id)!!.streamUrl)
        assertEquals(20L, database.mediaById(source.id)!!.catalogExactWorkContext()!!.revision)
    }

    @Test fun revisionOnlyReplayUpdatesEvidenceWithoutCreatingANewCheckpointOrPeerMutation() {
        val source = catalog("source", providerType = ProviderType.CATALOG_SERVER)
        val alias = catalog("alias")
        database.upsertMediaSnapshots(listOf(source.evidence(10, setOf(source.id), listOf(source))))
        val original = episode(source)
        val alternate = episode(alias)
        hydrate(source, original)
        hydrate(alias, alternate)
        val checkpoint = database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)!!.progress
        val pendingBefore = database.pendingProgressMutations(source.providerId).size
        val replay = checkpoint.copy(exactWorkRoot = source.evidence(11, setOf(source.id), listOf(source)),
            sourceOrigin = remoteOrigin(original, source, checkpoint))
        assertFalse(database.importRemoteProgress(replay))
        assertFalse(database.importRemoteProgress(replay, forceMatchingEvent = true))
        assertEquals(checkpoint, database.watchProgress(original.id))
        assertEquals(checkpoint.copy(mediaId = alternate.id), database.watchProgress(alternate.id))
        assertEquals(pendingBefore, database.pendingProgressMutations(source.providerId).size)
        assertEquals(11L, database.mediaById(source.id)!!.catalogExactWorkContext()!!.revision)
    }

    @Test fun translatedPeerNamespaceLookupIncludesTheUnplayedConflictInProgressAndSearch() {
        val source = catalog("source").copy(metadata = mapOf("tmdb_id" to "4607", "imdb_id" to "tt0411008"))
        val partial = catalog("partial", name = "مفقود").copy(metadata = mapOf("tmdb_id" to "4607", "tvdb_id" to "73739"))
        val conflict = catalog("unplayed", name = "Perdus", tmdb = "").copy(
            metadata = mapOf("tvdb_id" to "73739", "imdb_id" to "tt1234567"))
        database.upsertMediaSnapshots(listOf(source, partial, conflict))
        val original = episode(source)
        val alternate = episode(partial)
        hydrate(source, original)
        hydrate(partial, alternate)
        database.updateHistory(original.id, 40_000L, 100_000L, false, 1_000L)
        assertNull(database.watchProgress(alternate.id))
        assertTrue(database.exactWorkMediaVersions(source.id).isEmpty())
        assertEquals(2, groupedExactMediaCandidates(database.withCurrentExactWorkContext(listOf(source, partial))).size)
        assertTrue(database.cachedWatchHistory(listOf(conflict)).isEmpty())
    }

    @Test fun unchangedCatalogAndPartialFeedDoNoProgressWorkOrWrites() {
        context.installWorkQueryCounter(database)
        val source = catalog("noop-source")
        val alias = catalog("noop-alias")
        val originals = (1..160).map { episode(source, number = it) }
        val alternatives = (1..160).map { episode(alias, number = it) }
        hydrate(source, *originals.toTypedArray())
        hydrate(alias, *alternatives.toTypedArray())
        originals.forEach { database.updateHistory(it.id, 40_000L, 100_000L, false, 1_000L) }
        val unrelated = (1..800).map { n -> source.copy(id = "${source.providerId}:series:unrelated-$n",
            remoteId = "unrelated-$n", name = "Unrelated $n", metadata = emptyMap()) }
        val page = listOf(source, alias) + unrelated
        database.upsertMediaSnapshots(unrelated)
        val checkpoint = database.watchProgress(alternatives.last().id)
        assertNotNull(checkpoint)
        // Observe writes on the same writer connection; timing is supporting evidence only.
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            fun changes() = db.rawQuery("SELECT total_changes()", null).use { it.moveToFirst(); it.getLong(0) }
            val before = changes()
            context.workIdentityQueries.set(0)
            context.progressSourceQueries.set(0)
            context.pointStateQueries.set(0)
            context.unboundChecks.set(0)
            val start = android.os.SystemClock.elapsedRealtime()
            assertFalse(database.upsertMediaSnapshots(page))
            assertEquals("Only bounded identity batch reads are needed", 3, context.workIdentityQueries.get())
            assertEquals(0, context.progressSourceQueries.get())
            assertEquals(0, context.pointStateQueries.get())
            assertEquals("Legacy binding checks must be bounded SQL batches", 5, context.unboundChecks.get())
            assertEquals("A repeated page must be a database no-op", before, changes())
            Log.i("CatalogSnapshotProbe", "roots=${page.size}, projectedEpisodes=320, elapsedMs=" +
                (android.os.SystemClock.elapsedRealtime() - start) + ", workQueries=" + context.workIdentityQueries.get() +
                ", unboundChecks=" + context.unboundChecks.get())
            assertFalse(database.upsertSeriesEpisodes(source, mapOf(1 to listOf(originals.first())), completeSnapshot = false))
            assertEquals("Partial Home hydration must not re-walk the watched series", 0, context.progressSourceQueries.get())
            assertEquals(before, changes())
        } finally { db.endTransaction() }
        assertEquals(checkpoint, database.watchProgress(alternatives.last().id))
    }

    @Test fun artworkAndUrlRefreshPreservesProgressWithoutReconciliation() {
        context.installWorkQueryCounter(database)
        val source = catalog("cosmetic-source")
        val alias = catalog("cosmetic-alias")
        hydrate(source, episode(source))
        hydrate(alias, episode(alias))
        database.updateHistory(episode(source).id, 40_000L, 100_000L, false, 1_000L)
        val checkpoint = database.watchProgress(episode(alias).id)
        context.progressSourceQueries.set(0)
        val refreshed = source.copy(logoUrl = "https://example.invalid/new.jpg", plot = "New plot",
            streamUrl = "https://example.invalid/new.mp4", durationMs = 200_000L)
        assertFalse(database.upsertMediaSnapshots(listOf(refreshed)))
        assertEquals(0, context.progressSourceQueries.get())
        assertEquals(refreshed.logoUrl, database.mediaById(source.id)!!.logoUrl)
        assertEquals(refreshed.streamUrl, database.mediaById(source.id)!!.streamUrl)
        assertEquals(checkpoint, database.watchProgress(episode(alias).id))
    }

    @Test fun addingAndRemovingAnUnplayedAmbiguityWitnessReconcilesBothCohorts() {
        val source = catalog("witness-source").copy(metadata = mapOf("tmdb_id" to "4607", "imdb_id" to "tt0411008"))
        val alias = catalog("witness-alias")
        database.upsertMediaSnapshots(listOf(source))
        hydrate(source, episode(source))
        hydrate(alias, episode(alias))
        database.updateHistory(episode(source).id, 40_000L, 100_000L, false, 1_000L)
        assertEquals(40_000L, database.watchProgress(episode(alias).id)!!.positionMs)
        val conflict = source.copy(id = "${source.providerId}:series:unplayed-witness", remoteId = "unplayed-witness",
            metadata = mapOf("tmdb_id" to "4607", "imdb_id" to "tt9999999"))
        assertTrue(database.upsertMediaSnapshots(listOf(source, alias, conflict)))
        assertNull(database.watchProgress(episode(alias).id))
        val unrelated = conflict.copy(name = "Another show", year = 2020,
            metadata = mapOf("tmdb_id" to "99999", "imdb_id" to "tt9999999"))
        assertTrue(database.upsertMediaSnapshots(listOf(source, alias, unrelated)))
        assertEquals(40_000L, database.watchProgress(episode(alias).id)!!.positionMs)
    }

    @Test fun newerContextEpochCanSupersedeAPeersDenialEvenWithTheSameOwnFacts() = verifyNewerContextEpoch(false)

    @Test fun canonicalRootEpochSupersedesDenialBeforeAnUnchangedCatalogReplay() = verifyNewerContextEpoch(true)

    private fun verifyNewerContextEpoch(canonicalImport: Boolean) {
        val source = catalog("epoch-source", providerType = ProviderType.CATALOG_SERVER)
        val alias = source.copy(id = "${source.providerId}:series:epoch-alias", remoteId = "epoch-alias")
        val roots = setOf(source.id, alias.id)
        val older = source.withCanonicalContext(10L, roots)
        val denial = alias.withCanonicalContext(20L)
        database.upsertMediaSnapshots(listOf(older, denial))
        hydrate(older, episode(older))
        hydrate(denial, episode(denial))
        database.updateHistory(episode(source).id, 40_000L, 100_000L, false, 1_000L)
        assertNull(database.watchProgress(episode(alias).id))
        val newer = source.withCanonicalContext(30L, roots)
        if (canonicalImport) {
            assertTrue(database.mergeRemoteExactWorkRoots(listOf(newer), LEGACY_PERSONALIZATION_NAMESPACE,
                database.provider(source.providerId)!!.configurationRevision).changed)
        } else assertTrue(database.upsertMediaSnapshots(listOf(newer)))
        assertEquals(40_000L, database.watchProgress(episode(alias).id)!!.positionMs)
        assertFalse(database.upsertMediaSnapshots(listOf(newer, denial)))
        assertEquals(40_000L, database.watchProgress(episode(alias).id)!!.positionMs)
    }

    @Test fun unchangedSnapshotStillChecksPublicationAuthorityAndChangedWritesRollBack() {
        val source = catalog("authority-source")
        var checks = 0
        assertFalse(database.upsertMediaSnapshots(listOf(source), requirePublicationAuthority = { checks++ }))
        assertEquals(2, checks)
        checks = 0
        assertThrows(IllegalStateException::class.java) {
            database.upsertMediaSnapshots(listOf(source.copy(name = "A different show", metadata = emptyMap())),
                requirePublicationAuthority = { if (++checks == 2) error("Revoked session") })
        }
        assertEquals(source.name, database.mediaById(source.id)!!.name)
    }

    /**
     * 2026-11-06: after the owner watched "GR - Son-In-Law (2026)", Continue watching led with
     * "PT - O Genro 2026". The catalog shares that one checkpoint across seven copies, played on GR.
     * This device listed PT without its TMDB id, so it does not match "O Genro" to GR, kept PT's
     * imported checkpoint without an origin and listed PT, the lowest id, as its own viewing.
     */
    @Test fun continueWatchingShowsThePlayedMovieCopyWhenAnUnmatchedLowerIdCopyCarriesItsCheckpoint() {
        val provider = database.saveProvider(ProviderProfile(name = "Son-in-Law copies", type = ProviderType.CATALOG_SERVER))
        val copies = listOf("1969234" to "PT - O Genro 2026", "1969266" to "GR - Son-In-Law (2026)",
            "1971071" to "AR-SUBS - Son-In-Law (2026)", "1976451" to "4K-NF - Son-in-Law (2026)",
            "1978525" to "NF - Son-in-Law (2026)", "1978555" to "AL - Son-in-Law (2026)",
            "1981047" to "SC - Son-in-Law (2026)").map { (remote, name) ->
            MediaEntry("$provider:movie:$remote", provider, remote, ContentType.MOVIE, name = name, year = 2026,
                durationMs = 6_232_000L, streamUrl = "https://example.invalid/$remote.mkv",
                metadata = buildMap {
                    // The library listed PT without its TMDB id; every other copy has it.
                    if (remote != "1969234") put("tmdb_id", "1651233")
                    put("openiptv:server_provider_id", "1")
                    put("openiptv:server_id", "1:movie:$remote")
                })
        }
        database.replaceCatalog(provider, emptyList(), copies)
        val (pt, gr) = copies[0] to copies[1]
        assertTrue("PT must sort before the played GR copy", pt.id < gr.id)
        val event = "0a866c56-0ff5-407a-86a1-de5b66f7e72d"
        // The account's progress page: the catalog's one checkpoint on every copy, played on GR.
        copies.forEach { copy ->
            database.importRemoteProgress(WatchProgress(copy.id, 458_901L, 6_232_000L, false, 1_000L, event,
                sourceOrigin = PlaybackSourceOrigin(gr.id, null, provider, event, 1_000L)))
        }
        assertEquals(458_901L, database.watchProgress(pt.id)?.positionMs)

        val local = database.localPersonalizedFeed(true, 30).sections.flatMap { it.items }
        assertEquals("Continue watching shows the copy that was played, once",
            listOf(gr.id), local.map { it.media.id })
        assertEquals(gr.id, local.single().sourceOrigin?.mediaId)
        assertEquals(458_901L, local.single().progress?.positionMs)
        assertEquals(gr.streamUrl, local.single().media.streamUrl)

        // Merged with the catalog's own row for GR it stays one GR card.
        val namespace = database.activePersonalizationUserStateNamespace()
        val remote = PersonalizedFeed(generatedAt = 2_000L, profileId = namespace, sections = listOf(
            FeedSection("continue_watching", "Continue watching", listOf(FeedItem(
                id = "continue_watching:remote-gr", continuationType = FeedContinuationType.CONTINUE,
                media = database.mediaById(gr.id)!!, progress = database.watchProgress(gr.id),
                sourceOrigin = PlaybackSourceOrigin(gr.id, null, provider, event, 1_000L),
                personalizationNamespace = namespace,
            )))))
        val merged = mergePersonalizedFeeds(database.localPersonalizedFeed(true, 30), listOf(remote), limit = 30)
            .sections.single().items
        assertEquals(listOf(gr.id), merged.map { it.media.id })

        // Once GR is gone the current tie-break stays: PT, the lowest id, leads again.
        database.replaceCatalog(provider, emptyList(), copies - gr)
        val fallback = database.localPersonalizedFeed(true, 30).sections.flatMap { it.items }.map { it.media.id }
        assertFalse(gr.id in fallback)
        assertEquals(pt.id, fallback.first())
    }

    private fun MediaEntry.evidence(revision: Long, roots: Set<String>, witnesses: List<MediaEntry>): MediaEntry = copy(
        metadata = metadata + mapOf(
            CATALOG_EXACT_WORK_CONTEXT to CatalogExactWorkContext(revision, id, providerId,
                exactMediaWorkIdentity(), roots, witnesses.map { it.exactMediaWorkIdentity() }.toSet()).metadataJson(),
            CATALOG_EXACT_WORK_CONFIGURATION_REVISION to database.provider(providerId)!!.configurationRevision.toString(),
        ),
    )

    private fun remoteOrigin(episode: Episode, root: MediaEntry, progress: WatchProgress) = PlaybackSourceOrigin(
        mediaId = episode.id, parentSeriesMediaId = root.id, providerId = root.providerId,
        eventId = progress.eventId, playedAt = progress.playedAt,
    )

    private fun MediaEntry.withCanonicalContext(
        revision: Long,
        roots: Set<String> = setOf(id),
    ): MediaEntry = copy(metadata = metadata + mapOf(
        CATALOG_EXACT_WORK_CONTEXT to CatalogExactWorkContext(
            revision, id, providerId, exactMediaWorkIdentity(), roots, setOf(exactMediaWorkIdentity()),
        ).metadataJson(),
        CATALOG_EXACT_WORK_CONFIGURATION_REVISION to database.provider(providerId)!!.configurationRevision.toString(),
    ))

    private fun canonicalTarget(root: MediaEntry, episode: Episode) = CanonicalEpisodeTarget(
        snapshot = root.playbackProgressSourceSnapshot(episode, database.provider(root.providerId)!!.configurationRevision),
        serverMediaId = "8:episode:" + episode.id.substringAfter(":episode:"),
        serverSeriesId = root.metadata.getValue("openiptv:server_id"),
        serverProviderId = 8L,
        exactWorkRevision = root.catalogExactWorkContext()!!.revision,
        accountNamespace = database.activePersonalizationUserStateNamespace(),
    )

    private fun catalog(
        remote: String,
        name: String = "Lost",
        year: Int? = 2004,
        tmdb: String = "4607",
        providerType: ProviderType = ProviderType.M3U,
        contentType: ContentType = ContentType.SERIES,
    ): MediaEntry {
        val provider = database.saveProvider(ProviderProfile(name = remote, type = providerType))
        val entry = MediaEntry(
            provider.toString() + ":" + contentType.name.lowercase() + ":" + remote,
            provider, remote, contentType, name = name, year = year, durationMs = 100_000L,
            streamUrl = "https://example.invalid/" + remote + ".mp4",
            metadata = buildMap {
                if (tmdb.isNotBlank()) put("tmdb_id", tmdb)
                if (providerType == ProviderType.CATALOG_SERVER) {
                    put("openiptv:server_provider_id", "8")
                    put("openiptv:server_id", "8:" + contentType.name.lowercase() + ":" + remote)
                }
            },
        )
        database.replaceCatalog(provider, emptyList(), listOf(entry))
        return entry
    }

    private fun episode(series: MediaEntry, season: Int = 1, number: Int = 1) = Episode(
        id = series.providerId.toString() + ":episode:" + series.remoteId + "-" + season + "-" + number,
        providerId = series.providerId, seriesRemoteId = series.remoteId,
        seasonNumber = season, episodeNumber = number, name = "Episode " + number,
        streamUrl = "https://example.invalid/" + series.remoteId + "-" + season + "-" + number + ".mp4",
        durationMs = 100_000L,
    )

    private fun Episode.boundResponse(series: MediaEntry) = copy(metadata = metadata + mapOf(
        "openiptv:parent_server_id" to series.metadata.getValue("openiptv:server_id"),
        "openiptv:server_id" to "8:episode:" + id.substringAfter(":episode:"),
    ))

    private fun hydrate(series: MediaEntry, vararg episodes: Episode) {
        database.upsertSeriesEpisodes(series, episodes.toList().groupBy(Episode::seasonNumber))
    }

    private fun reopen() { database.close(); database = IptvDatabase(context) }

    private class TempDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.filesDir, "exact-progress-test-" + UUID.randomUUID()).apply { mkdirs() }
        val workIdentityQueries = AtomicInteger()
        val progressSourceQueries = AtomicInteger()
        val pointStateQueries = AtomicInteger()
        val unboundChecks = AtomicInteger()
        fun installWorkQueryCounter(helper: IptvDatabase) {
            assumeTrue("OpenParams cursor observation requires API 28", Build.VERSION.SDK_INT >= 28)
            if (Build.VERSION.SDK_INT >= 28) {
                // Preserve the ordinary read/write/create mode; IptvDatabase.onConfigure
                // still enables WAL exactly as it does without this test-only factory.
                helper.setOpenParams(SQLiteDatabase.OpenParams.Builder()
                    .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY)
                    .setCursorFactory(countedFactory(null))
                    .build())
            }
        }
        private fun countedFactory(delegate: SQLiteDatabase.CursorFactory?) = SQLiteDatabase.CursorFactory {
                db, driver, table, query ->
            val sql = query.toString()
            if (sql.contains("SELECT work.*, root.metadata_json")) workIdentityQueries.incrementAndGet()
            if (sql.contains("FROM progress_work_sources")) progressSourceQueries.incrementAndGet()
            if (sql.contains("source.media_id IS NULL")) unboundChecks.incrementAndGet()
            if (sql.contains("FROM media_user_state WHERE media_id=?")) pointStateQueries.incrementAndGet()
            delegate?.newCursor(db, driver, table, query) ?: SQLiteCursor(driver, table, query)
        }
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, countedFactory(factory), SQLiteDatabase.CREATE_IF_NECESSARY)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?): SQLiteDatabase = SQLiteDatabase.openDatabase(
                getDatabasePath(name).path, countedFactory(factory), SQLiteDatabase.CREATE_IF_NECESSARY, errorHandler)
        fun deleteAll() { root.deleteRecursively() }
    }
}
