package dev.mohamed.openiptv.ui

import android.content.res.Configuration
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.UiDevice
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.catalogExactWorkContext
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.exactMediaWorkMatchContext
import dev.mohamed.openiptv.domain.json
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SeriesVersionsAuthorityRefreshTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun backgroundAuthorityCorrectionUpdatesCompletedDetailsWithoutReloadingItsQueue() {
        verifyOpenRouteRefresh(searchEditions = false)
    }

    @Test
    fun backgroundAuthorityCorrectionUpdatesAnAlreadyOpenSearchEditionsPicker() {
        verifyOpenRouteRefresh(searchEditions = true)
    }

    @Test
    fun aCorrectionWhilePlayerIsOpenAppearsOnBackWithTheSameSeasonAndEpisodeFocus() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        runBlocking(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val providers = mutableListOf<Long>()
        val store = ViewModelStore()
        val server = HeldVersionsServer(holdResponses = false)
        val media = File.createTempFile("authority-player-back", ".ts", instrumentation.targetContext.cacheDir)
        val remote = DeviceRemote.create()
        val showApp = mutableStateOf(true)
        var active: AppViewModel? = null
        var playedEpisodeId: String? = null
        try {
            instrumentation.context.assets.open("live-eof.ts").use { input ->
                media.outputStream().use { output -> input.copyTo(output) }
            }
            val entries = runBlocking { seedCatalog(app, providers, server, media.toURI().toString()) }
            val source = entries[0]
            val partial = entries[1]
            val anchor = entries[2]
            val stable = runBlocking(Dispatchers.IO) {
                // Keep the original viewport feasible after the conflicting partial offer goes.
                // This is another owned, fully identified copy of the selected work, not padding.
                val providerId = repository.saveProvider(
                    ProviderProfile(name = "$PROVIDER_PREFIX stable", type = ProviderType.M3U),
                    ProviderSecrets(), syncImmediately = false,
                ).providerId.also { providers.add(it) }
                source.copy(id = "$providerId:series:stable", providerId = providerId, remoteId = "stable")
                    .also { repository.database.replaceCatalog(providerId, emptyList(), listOf(it)) }
            }
            instrumentation.runOnMainSync {
                active = AppViewModel(app).also { store.put("authority-player-back", it) }
            }
            val viewModel = requireNotNull(active)
            // Orient the native host before creating its Compose content. No Compose root exists yet.
            prepareLandscapeHost()
            compose.setContent {
                if (showApp.value) {
                    OpenIptvApp(viewModel = viewModel, inPictureInPicture = false, enterPictureInPicture = {},
                        deviceClassOverride = AppDeviceClass.Television)
                }
            }
            remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            compose.waitUntil(timeoutMillis = 15_000L) { viewModel.state.value.initialized }
            compose.runOnIdle { viewModel.openDetails(source.id) }
            compose.waitUntil(timeoutMillis = 15_000L) {
                val state = viewModel.state.value
                state.route == AppRoute.Details(source.id) && state.details.seriesQueueComplete &&
                    !state.details.seriesLoading && !state.details.seriesVersionsLoading &&
                    state.details.seriesVersions.any { it.id == partial.id } &&
                    state.details.seriesVersions.any { it.id == stable.id }
            }
            compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
            compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).performClick().assertIsSelected()
            val selected = requireNotNull(viewModel.state.value.details.series?.seasons?.get(2)?.single())
            playedEpisodeId = selected.id
            compose.onNodeWithTag(DetailsTestTags.EpisodeList, useUnmergedTree = true)
                .performScrollToNode(hasTestTag(DetailsTestTags.episodeRow(selected.id)))
            compose.onNodeWithTag(DetailsTestTags.EpisodeRow)
                .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            compose.waitUntilFocused(DetailsTestTags.EpisodeRow)
            val beforeBounds = compose.onNodeWithTag(DetailsTestTags.EpisodeRow).fetchSemanticsNode().boundsInRoot
            observePlayerBackGeometry("beforePlayer", viewModel, selected, beforeBounds.toString())
            compose.onNodeWithTag(DetailsTestTags.EpisodeRow)
                .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
            compose.waitUntil(timeoutMillis = 15_000L) {
                viewModel.state.value.route == AppRoute.Player &&
                    viewModel.state.value.currentPlayback?.mediaId == selected.id
            }
            assertEquals(media.toURI().toString(), viewModel.state.value.currentPlayback!!.uri)
            assertEquals(source.id, viewModel.state.value.currentPlayback!!.parentSeriesMediaId)
            // The real shell consumes the episode focus before the independent background import.
            compose.waitForIdle()
            val previousRoot = requireNotNull(viewModel.state.value.details.entry)
            val versionsBefore = server.versionsRequests.get()
            val mediaReadsBefore = server.requestedPaths.count { it.startsWith("/v1/media/") }
            val catalogBefore = repository.catalogRevision.value
            val personalizationBefore = repository.personalizationRevision.value
            server.versionsBody = exactResponse(anchor, revision = 20L, conflicting = true)
            val currentRoot = runBlocking(Dispatchers.IO) {
                assertFalse(repository.seriesVersions(source.id).any { it.id == partial.id })
                assertFalse(repository.cachedSeriesVersions(source.id).any { it.id == partial.id })
                assertTrue(repository.cachedSeriesVersions(source.id).any { it.id == stable.id })
                assertEquals(20L, repository.database.mediaById(anchor.id)!!.catalogExactWorkContext()!!.revision)
                requireNotNull(repository.cachedMedia(source.id))
            }
            assertEquals(AppRoute.Player, viewModel.state.value.route)
            assertTrue(viewModel.state.value.details.seriesVersions.any { it.id == partial.id })
            assertTrue(previousRoot.exactMediaWorkMatchContext() != currentRoot.exactMediaWorkMatchContext())
            assertTrue(repository.personalizationRevision.value > personalizationBefore)
            assertEquals(catalogBefore, repository.catalogRevision.value)
            val queueBeforeBack = viewModel.state.value.details.series!!.seasons.mapValues { (_, episodes) ->
                episodes.map { it.id to it.streamUrl }
            }
            // This is the actual callback used by PlayerScreen's Close/Back behavior.
            compose.runOnUiThread { viewModel.closePlayer() }
            compose.waitUntil(timeoutMillis = 5_000L) {
                val state = viewModel.state.value
                state.route == AppRoute.Details(source.id) &&
                    state.details.entry?.exactMediaWorkMatchContext() == currentRoot.exactMediaWorkMatchContext() &&
                    !state.details.seriesVersionsLoading && state.details.seriesVersions.none { it.id == partial.id } &&
                    state.details.seriesVersions.any { it.id == stable.id }
            }
            assertEquals(queueBeforeBack, viewModel.state.value.details.series!!.seasons.mapValues { (_, episodes) ->
                episodes.map { it.id to it.streamUrl }
            })
            assertTrue(viewModel.state.value.details.seriesQueueComplete)
            assertFalse(viewModel.state.value.details.seriesLoading)
            compose.waitUntilFocused(DetailsTestTags.EpisodeRow)
            compose.onNodeWithTag(DetailsTestTags.EpisodeRow).assertIsDisplayed().assertIsFocused()
            compose.onNodeWithTag(DetailsTestTags.episodeRow(selected.id), useUnmergedTree = true).assertIsDisplayed()
            val afterBounds = compose.onNodeWithTag(DetailsTestTags.EpisodeRow).fetchSemanticsNode().boundsInRoot
            try {
                assertEquals("Back retains the selected episode row position", beforeBounds.top, afterBounds.top, 2f)
                assertEquals(beforeBounds.left, afterBounds.left, 2f)
            } catch (failure: AssertionError) {
                observePlayerBackGeometry("afterBackFailure", viewModel, selected, afterBounds.toString())
                throw failure
            }
            compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).assertIsSelected()
            assertEquals("Only the explicit correction request may query /versions",
                versionsBefore + 1, server.versionsRequests.get())
            assertEquals("Back may not fetch remote details, episodes or versions",
                mediaReadsBefore + 1, server.requestedPaths.count { it.startsWith("/v1/media/") })
        } finally {
            server.release()
            try {
                compose.runOnUiThread { showApp.value = false }
                compose.waitForIdle()
                instrumentation.runOnMainSync {
                    if (active?.state?.value?.route == AppRoute.Player) active?.closePlayer()
                    store.clear()
                    if (playedEpisodeId != null && PlaybackRuntime.current.value?.mediaId == playedEpisodeId) {
                        PlaybackRuntime.stopPlayer()
                        PlaybackRuntime.clear()
                    }
                }
                runBlocking(Dispatchers.IO) { providers.forEach { repository.deleteProvider(it) } }
                repository.settings.update { originalSettings }
                UiDevice.getInstance(instrumentation).apply { setOrientationNatural(); waitForIdle() }
            } finally {
                server.close()
                media.delete()
            }
        }
    }

    /** Observe the original bounds without scrolling, changing focus, or retrying the assertion. */
    @Suppress("DEPRECATION")
    private fun observePlayerBackGeometry(phase: String, viewModel: AppViewModel, selected: Episode, recordedBounds: String) {
        runCatching {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val state = viewModel.state.value.details
            val current = state.series?.seasons?.values?.flatten()?.singleOrNull { it.id == selected.id }
            Log.i("AuthorityFixtureBounds", "$phase recordedRowPx=$recordedBounds, offers=${state.seriesVersions.size}, " +
                "rowPresent=${current != null}, completed=${current?.watchProgress?.completed}, " +
                "removed=${current?.watchProgress?.removed}, resumeMs=${current?.resumePositionMs}, " +
                "durationMs=${current?.durationMs}, revision=${state.entry?.catalogExactWorkContext()?.revision}")
            instrumentation.runOnMainSync {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).take(2).forEach { activity ->
                    val cfg = activity.resources.configuration
                    val decor = activity.window.decorView
                    val insets = decor.rootWindowInsets
                    Log.i("AuthorityFixtureBounds", "$phase orientation=${cfg.orientation}, " +
                        "screenDp=${cfg.screenWidthDp}x${cfg.screenHeightDp}, density=${activity.resources.displayMetrics.density}, " +
                        "fontScale=${cfg.fontScale}, decorPx=${decor.width}x${decor.height}, " +
                        "windowFocused=${activity.hasWindowFocus()}, systemInsetsPx=" +
                        "${insets?.systemWindowInsetLeft},${insets?.systemWindowInsetTop}," +
                        "${insets?.systemWindowInsetRight},${insets?.systemWindowInsetBottom}")
                }
            }
            val tags = listOf(
                DetailsTestTags.EpisodeList, DetailsTestTags.EpisodeRow, DetailsTestTags.SeasonSelector,
                DetailsTestTags.Hero, DetailsTestTags.MetadataCard, SeriesVersionsTestTags.Title, SeriesVersionsTestTags.Empty,
            ) + state.seriesVersions.take(2).map { SeriesVersionsTestTags.row(it.id) }
            tags.forEach { tag ->
                runCatching {
                    val interactions = compose.onAllNodesWithTag(tag, useUnmergedTree = true)
                    val nodes = interactions.fetchSemanticsNodes()
                    Log.i("AuthorityFixtureBounds", "$phase tag=$tag count=${nodes.size}")
                    nodes.take(2).forEachIndexed { index, node ->
                        val range = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
                        Log.i("AuthorityFixtureBounds", "$phase tag=$tag[$index] clippedPx=${node.boundsInRoot}, " +
                            "unclippedDp=${interactions[index].getUnclippedBoundsInRoot()}, " +
                            "layoutPx=${node.layoutInfo.width}x${node.layoutInfo.height}, " +
                            "focused=${node.config.getOrNull(SemanticsProperties.Focused)}, " +
                            "semanticScrollValue=${range?.value?.invoke()}, semanticScrollMax=${range?.maxValue?.invoke()}")
                    }
                }.onFailure { Log.i("AuthorityFixtureBounds", "$phase tag=$tag unavailable:${it.javaClass.simpleName}") }
            }
        }.onFailure { Log.i("AuthorityFixtureBounds", "$phase unavailable:${it.javaClass.simpleName}") }
    }

    @Test
    fun canonicalSharedEpisodeProgressRefreshesCompletedDetailsAndRetainsTheFocusedSeason() =
        verifyCanonicalEpisodeProgress(removed = false)

    @Test
    fun canonicalSharedEpisodeRemovalClearsResumeWithoutTurningTheEpisodeWatched() =
        verifyCanonicalEpisodeProgress(removed = true)

    private fun verifyCanonicalEpisodeProgress(removed: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        runBlocking(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        assertEquals(LEGACY_PERSONALIZATION_NAMESPACE, repository.personalizationBoundary.value.namespace)
        val originalSettings = repository.settings.settings.value
        val providers = mutableListOf<Long>()
        val store = ViewModelStore()
        val server = HeldVersionsServer(holdResponses = false)
        val remote = DeviceRemote.create()
        val showApp = mutableStateOf(true)
        try {
            val entries = runBlocking { seedCatalog(app, providers, server) }
            val source = entries[0]
            val anchor = entries[2]
            val initialPlayedAt = System.currentTimeMillis() - 60_000L
            val episodes = runBlocking(Dispatchers.IO) {
                val local = requireNotNull(repository.cachedSeriesDetails(source.id)).details.seasons
                    .mapValues { (_, rows) -> rows.map { it.copy(durationMs = 100_000L) } }
                repository.database.upsertSeriesEpisodes(source, local)
                val first = local.getValue(1).single()
                val initial = requireNotNull(repository.database.updateHistory(first.id, 40_000L, 100_000L,
                    ended = false, playedAt = initialPlayedAt))
                assertFalse("No catalog episode exists yet, so startup cannot drain this checkpoint",
                    initial.queuedForServer)
                val aliases = local.mapValues { (season, rows) ->
                    rows.map { it.copy(id = "${anchor.providerId}:episode:anchor-$season-1",
                        providerId = anchor.providerId, seriesRemoteId = anchor.remoteId,
                        streamUrl = "https://authority-observer.invalid/catalog-$season.mp4",
                        metadata = mapOf(
                            CatalogServerProviderClient.METADATA_SERVER_ID to "$SERVER_PROVIDER_ID:episode:anchor-$season-1",
                            CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to SERVER_PROVIDER_ID.toString())) }
                }
                repository.database.upsertSeriesEpisodes(anchor, aliases)
                assertTrue(repository.database.pendingProgressMutations(anchor.providerId).isEmpty())
                local to aliases
            }
            lateinit var active: AppViewModel
            instrumentation.runOnMainSync {
                active = AppViewModel(app).also { store.put("canonical-progress-details", it) }
            }
            prepareLandscapeHost()
            compose.setContent {
                if (showApp.value) {
                    OpenIptvApp(viewModel = active, inPictureInPicture = false, enterPictureInPicture = {},
                        deviceClassOverride = AppDeviceClass.Television)
                }
            }
            remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            compose.waitUntil(timeoutMillis = 15_000L) { active.state.value.initialized }
            compose.runOnIdle { active.openDetails(source.id) }
            val first = episodes.first.getValue(1).single()
            val second = episodes.first.getValue(2).single()
            compose.waitUntil(timeoutMillis = 15_000L) {
                val state = active.state.value
                state.route == AppRoute.Details(source.id) && state.details.seriesQueueComplete &&
                    !state.details.seriesLoading && !state.details.seriesVersionsLoading &&
                    state.details.series?.preferredEpisode()?.id == first.id &&
                    state.details.series?.seasons?.get(1)?.single()?.watchProgress?.positionMs == 40_000L
            }
            compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
            // Focus the default Season1 row without changing the season list.
            compose.onNodeWithTag(DetailsTestTags.EpisodeList, useUnmergedTree = true)
                .performScrollToNode(hasTestTag(DetailsTestTags.episodeRow(first.id)))
            compose.onNodeWithTag(DetailsTestTags.EpisodeRow)
                .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            compose.waitUntilFocused(DetailsTestTags.EpisodeRow)
            val beforeBounds = compose.onNodeWithTag(DetailsTestTags.EpisodeRow).fetchSemanticsNode().boundsInRoot
            val before = active.state.value
            val previousRoot = requireNotNull(before.details.entry)
            val previousQueue = requireNotNull(before.details.series).seasons.mapValues { (_, rows) ->
                rows.map { it.copy(resumePositionMs = 0L, lastPlayedAt = null, watchProgress = null) }
            }
            val versionsBefore = server.versionsRequests.get()
            val mediaReadsBefore = server.requestedPaths.count { it.startsWith("/v1/media/") }
            val catalogBefore = repository.catalogRevision.value
            val personalizationBefore = repository.personalizationRevision.value
            val canonicalAt = System.currentTimeMillis() + 1_000L
            val firstServerId = "$SERVER_PROVIDER_ID:episode:anchor-1-1"
            val secondServerId = "$SERVER_PROVIDER_ID:episode:anchor-2-1"
            server.progressBodies = if (removed) mapOf(
                firstServerId to canonicalProgressResponse(firstServerId, ContentType.EPISODE, 0L, false,
                    canonicalAt, "canonical-shared-removal", SERVER_ROOT_ID, removed = true),
            ) else mapOf(
                firstServerId to canonicalProgressResponse(firstServerId, ContentType.EPISODE, 100_000L, true,
                    canonicalAt, "canonical-shared-first", SERVER_ROOT_ID),
                secondServerId to canonicalProgressResponse(secondServerId, ContentType.EPISODE, 55_000L, false,
                    canonicalAt + 1L, "canonical-shared-second", SERVER_ROOT_ID),
            )
            val current = runBlocking(Dispatchers.IO) {
                // Requeue after startup's useful snapshot, without any VM optimistic projection.
                assertTrue(requireNotNull(repository.database.updateHistory(first.id, 40_000L, 100_000L,
                    ended = false, playedAt = initialPlayedAt + 1L)).queuedForServer)
                val secondAlias = episodes.second.getValue(2).single()
                if (!removed) {
                    assertTrue(requireNotNull(repository.database.updateHistory(secondAlias.id, 20_000L, 100_000L,
                        ended = false, playedAt = initialPlayedAt + 2L)).queuedForServer)
                }
                assertEquals(if (removed) setOf(firstServerId) else setOf(firstServerId, secondServerId),
                    repository.database.pendingProgressMutations(anchor.providerId).map { it.serverMediaId }.toSet())
                repository.drainProgressOutbox(anchor.providerId, LEGACY_PERSONALIZATION_NAMESPACE)
                assertTrue(repository.database.pendingProgressMutations(anchor.providerId).isEmpty())
                if (removed) {
                    val sourceTombstone = requireNotNull(repository.database.watchProgress(first.id))
                    val aliasTombstone = requireNotNull(
                        repository.database.watchProgress(episodes.second.getValue(1).single().id))
                    assertTrue(sourceTombstone.removed)
                    assertTrue(aliasTombstone.removed)
                    assertFalse(sourceTombstone.completed)
                    assertEquals(0L, sourceTombstone.positionMs)
                    assertEquals("canonical-shared-removal", sourceTombstone.eventId)
                } else {
                    assertTrue(repository.database.watchProgress(first.id)!!.completed)
                    assertTrue(repository.database.watchProgress(episodes.second.getValue(1).single().id)!!.completed)
                    assertEquals(55_000L, repository.database.watchProgress(second.id)!!.positionMs)
                    assertEquals(55_000L, repository.database.watchProgress(secondAlias.id)!!.positionMs)
                }
                requireNotNull(repository.cachedSeriesDetails(source.id)).details
            }
            assertTrue(repository.personalizationRevision.value > personalizationBefore)
            assertEquals("Canonical progress publishes only personalization", catalogBefore, repository.catalogRevision.value)
            assertEquals(previousRoot.exactMediaWorkMatchContext(), runBlocking(Dispatchers.IO) {
                repository.cachedMedia(source.id)!!.exactMediaWorkMatchContext()
            })
            if (removed) {
                val cleared = current.seasons.getValue(1).single()
                assertTrue(requireNotNull(cleared.watchProgress).removed)
                assertFalse(cleared.isWatched())
                assertEquals(0L, cleared.resumePositionMs)
                assertEquals(first.id, current.preferredEpisode()!!.id)
            } else {
                assertTrue(current.seasons.getValue(1).single().isWatched())
                assertEquals(second.id, current.preferredEpisode()!!.id)
            }
            assertEquals(previousQueue, current.seasons.mapValues { (_, rows) ->
                rows.map { it.copy(resumePositionMs = 0L, lastPlayedAt = null, watchProgress = null) }
            })
            instrumentation.runOnMainSync { /* Deliver the production sync's published revision. */ }
            val refreshed = runBlocking {
                withTimeoutOrNull(5_000L) {
                    active.state.first { state ->
                        val selected = state.details.series?.seasons?.get(1)?.single()
                        state.route == AppRoute.Details(source.id) && if (removed) {
                            selected != null && selected.watchProgress?.removed == true && !selected.isWatched() &&
                                selected.resumePositionMs == 0L &&
                                state.details.series?.preferredEpisode()?.id == first.id
                        } else {
                            selected?.isWatched() == true &&
                                state.details.series?.preferredEpisode()?.id == second.id &&
                                state.details.series?.seasons?.get(2)?.single()?.watchProgress?.positionMs == 55_000L
                        }
                    }
                }
            }
            assertNotNull(if (removed) "Canonical removal must clear open episode Resume without marking it watched"
                else "Completed Details must merge canonical shared checkpoints even when work context is unchanged",
                refreshed)
            assertEquals(previousQueue, refreshed!!.details.series!!.seasons.mapValues { (_, rows) ->
                rows.map { it.copy(resumePositionMs = 0L, lastPlayedAt = null, watchProgress = null) }
            })
            assertTrue(refreshed.details.seriesQueueComplete)
            assertFalse(refreshed.details.seriesLoading)
            assertEquals(before.details.seriesVersionsRequestId, refreshed.details.seriesVersionsRequestId)
            assertEquals(before.details.seriesVersions, refreshed.details.seriesVersions)
            try {
                compose.waitUntilFocused(DetailsTestTags.EpisodeRow)
            } catch (failure: Throwable) {
                runCatching {
                    val currentDetails = active.state.value.details
                    Log.i("EpisodeProgressFocus", "root=" + currentDetails.entry?.id +
                        ", preferred=" + currentDetails.series?.preferredEpisode()?.id +
                        ", expectedFocused=" + first.id + ", removed=" + removed)
                    listOf(DetailsTestTags.EpisodeRow, DetailsTestTags.seasonOption(1),
                        DetailsTestTags.seasonOption(2), DetailsTestTags.SeriesContinueAction).forEach { tag ->
                        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().take(4).forEach { node ->
                            Log.i("EpisodeProgressFocus", "tag=" + tag + ", node=" + node.id +
                                ", bounds=" + node.boundsInRoot + ", focused=" +
                                node.config.getOrNull(SemanticsProperties.Focused) + ", selected=" +
                                node.config.getOrNull(SemanticsProperties.Selected) + ", longClick=" +
                                (node.config.getOrNull(SemanticsActions.OnLongClick) != null))
                        }
                    }
                    compose.onAllNodes(SemanticsMatcher("focused node") {
                        it.config.getOrNull(SemanticsProperties.Focused) == true
                    }).fetchSemanticsNodes().take(4).forEach { node ->
                        Log.i("EpisodeProgressFocus", "actualFocused=" +
                            node.config.getOrNull(SemanticsProperties.TestTag) + ", bounds=" + node.boundsInRoot)
                    }
                }
                throw failure
            }
            compose.onNodeWithTag(DetailsTestTags.episodeRow(first.id), useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithTag(DetailsTestTags.EpisodeRow).assertIsDisplayed().assertIsFocused()
            val afterBounds = compose.onNodeWithTag(DetailsTestTags.EpisodeRow).fetchSemanticsNode().boundsInRoot
            assertEquals("Shared progress retains the focused row rather than selecting the new Resume season",
                beforeBounds.top, afterBounds.top, 2f)
            compose.onNodeWithTag(DetailsTestTags.seasonOption(1)).assertIsSelected()
            if (removed) {
                compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction).assertTextEquals("Play S1 E1")
            }
            assertEquals(versionsBefore, server.versionsRequests.get())
            assertEquals(mediaReadsBefore, server.requestedPaths.count { it.startsWith("/v1/media/") })
        } finally {
            server.release()
            try {
                compose.runOnUiThread { showApp.value = false }
                compose.waitForIdle()
                instrumentation.runOnMainSync { store.clear() }
                runBlocking(Dispatchers.IO) { providers.forEach { repository.deleteProvider(it) } }
                repository.settings.update { originalSettings }
                UiDevice.getInstance(instrumentation).apply { setOrientationNatural(); waitForIdle() }
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun canonicalSharedMovieCompletionClearsTheAlreadyOpenResumeAction() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        runBlocking(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        assertEquals(LEGACY_PERSONALIZATION_NAMESPACE, repository.personalizationBoundary.value.namespace)
        val originalSettings = repository.settings.settings.value
        val providers = mutableListOf<Long>()
        val store = ViewModelStore()
        val server = HeldVersionsServer(holdResponses = false)
        val showApp = mutableStateOf(true)
        try {
            val entries = runBlocking { seedCatalog(app, providers, server) }
            val sourceProviderId = entries[0].providerId
            val catalogProviderId = entries[2].providerId
            val initialPlayedAt = System.currentTimeMillis() - 60_000L
            val serverId = "$SERVER_PROVIDER_ID:movie:progress-movie"
            val source = MediaEntry("$sourceProviderId:movie:progress-movie", sourceProviderId, "progress-movie",
                ContentType.MOVIE, name = "Ordinary shared movie fixture (2023)", year = 2023,
                streamUrl = "https://authority-observer.invalid/movie.mp4", durationMs = 100_000L,
                metadata = mapOf("tmdb_id" to "2026100373"))
            val alias = source.copy(id = "$catalogProviderId:movie:progress-movie", providerId = catalogProviderId,
                streamUrl = "https://authority-observer.invalid/catalog-movie.mp4",
                metadata = source.metadata + mapOf(
                    CatalogServerProviderClient.METADATA_SERVER_ID to serverId,
                    CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to SERVER_PROVIDER_ID.toString()))
            runBlocking(Dispatchers.IO) {
                repository.database.replaceCatalog(sourceProviderId, emptyList(), listOf(entries[0], source))
                assertFalse(requireNotNull(repository.database.updateHistory(source.id, 40_000L, 100_000L,
                    ended = false, playedAt = initialPlayedAt)).queuedForServer)
                repository.database.replaceCatalog(catalogProviderId, emptyList(), listOf(entries[2], alias))
                assertTrue(repository.database.pendingProgressMutations(catalogProviderId).isEmpty())
                assertEquals(40_000L, repository.database.watchProgress(alias.id)!!.positionMs)
            }
            lateinit var active: AppViewModel
            instrumentation.runOnMainSync {
                active = AppViewModel(app).also { store.put("canonical-movie-progress-details", it) }
            }
            compose.setContent {
                if (showApp.value) {
                    OpenIptvApp(viewModel = active, inPictureInPicture = false, enterPictureInPicture = {},
                        deviceClassOverride = AppDeviceClass.Television)
                }
            }
            compose.waitUntil(timeoutMillis = 15_000L) { active.state.value.initialized }
            compose.runOnIdle { active.openDetails(source.id) }
            compose.waitUntil(timeoutMillis = 15_000L) {
                active.state.value.route == AppRoute.Details(source.id) &&
                    active.state.value.details.entry?.resumePositionMs == 40_000L &&
                    !active.state.value.details.loading
            }
            compose.onNodeWithTag(DetailsTestTags.PlayAction).assertTextContains("Resume", substring = true)
            compose.onNodeWithTag(DetailsTestTags.StartOverAction).assertIsDisplayed()
            val before = active.state.value
            val previousRoot = requireNotNull(before.details.entry)
            val mediaReadsBefore = server.requestedPaths.count { it.startsWith("/v1/media/") }
            val versionsBefore = server.versionsRequests.get()
            val catalogBefore = repository.catalogRevision.value
            val personalizationBefore = repository.personalizationRevision.value
            server.progressBodies = mapOf(serverId to canonicalProgressResponse(serverId, ContentType.MOVIE,
                100_000L, true, System.currentTimeMillis() + 1_000L, "canonical-shared-movie"))
            val current = runBlocking(Dispatchers.IO) {
                assertTrue(requireNotNull(repository.database.updateHistory(source.id, 40_000L, 100_000L,
                    ended = false, playedAt = initialPlayedAt + 1L)).queuedForServer)
                assertEquals(listOf(serverId),
                    repository.database.pendingProgressMutations(catalogProviderId).map { it.serverMediaId })
                repository.drainProgressOutbox(catalogProviderId, LEGACY_PERSONALIZATION_NAMESPACE)
                assertTrue(repository.database.pendingProgressMutations(catalogProviderId).isEmpty())
                assertTrue(repository.database.watchProgress(source.id)!!.completed)
                assertTrue(repository.database.watchProgress(alias.id)!!.completed)
                requireNotNull(repository.cachedMedia(source.id))
            }
            assertEquals(0L, current.resumePositionMs)
            assertEquals(previousRoot.exactMediaWorkMatchContext(), current.exactMediaWorkMatchContext())
            assertTrue(repository.personalizationRevision.value > personalizationBefore)
            assertEquals(catalogBefore, repository.catalogRevision.value)
            instrumentation.runOnMainSync { /* Deliver the production sync's published revision. */ }
            val refreshed = runBlocking {
                withTimeoutOrNull(5_000L) {
                    active.state.first { state ->
                        state.route == AppRoute.Details(source.id) && state.details.entry?.resumePositionMs == 0L &&
                            state.details.entry?.lastPlayedAt == current.lastPlayedAt
                    }
                }
            }
            assertNotNull("Canonical movie completion must clear the already-open Details Resume state", refreshed)
            assertEquals(previousRoot.copy(resumePositionMs = 0L, lastPlayedAt = current.lastPlayedAt),
                refreshed!!.details.entry)
            compose.onNodeWithTag(DetailsTestTags.PlayAction).assertTextContains("Play", substring = true)
            compose.onNodeWithTag(DetailsTestTags.StartOverAction).assertDoesNotExist()
            assertEquals(versionsBefore, server.versionsRequests.get())
            assertEquals(mediaReadsBefore, server.requestedPaths.count { it.startsWith("/v1/media/") })
        } finally {
            server.release()
            try {
                compose.runOnUiThread { showApp.value = false }
                compose.waitForIdle()
                instrumentation.runOnMainSync { store.clear() }
                runBlocking(Dispatchers.IO) { providers.forEach { repository.deleteProvider(it) } }
                repository.settings.update { originalSettings }
            } finally {
                server.close()
            }
        }
    }

    private fun prepareLandscapeHost() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        // Natural TV orientation is already landscape. Rotating it left makes the host portrait.
        if (instrumentation.targetContext.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) {
            device.setOrientationLeft()
            device.waitForIdle()
        }
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            var resumedLandscape = false
            instrumentation.runOnMainSync {
                resumedLandscape = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .any { activity ->
                        !activity.isFinishing && !activity.isDestroyed &&
                            activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                    }
            }
            if (resumedLandscape) return
            SystemClock.sleep(20L)
        }
        throw AssertionError("The native fixture host must be resumed in landscape before Compose content is mounted")
    }

    private fun canonicalProgressResponse(
        serverId: String,
        type: ContentType,
        positionMs: Long,
        completed: Boolean,
        playedAt: Long,
        eventId: String,
        parentServerId: String? = null,
        removed: Boolean = false,
    ): String {
        val timestamp = Instant.ofEpochMilli(playedAt).toString()
        val origin = JSONObject().put("media_id", serverId).put("provider_id", SERVER_PROVIDER_ID)
            .put("media_type", type.name).put("event_id", eventId).put("played_at", timestamp)
            .put("available", true)
        parentServerId?.let { origin.put("parent_series_id", it) }
        return JSONObject().put("state", JSONObject().put("position_ms", positionMs).put("duration_ms", 100_000L)
            .put("completed", completed).put("removed", removed)
            .put("played_at", timestamp).put("event_id", eventId)
            .put("source_origin", origin)).toString()
    }

    private fun verifyOpenRouteRefresh(searchEditions: Boolean) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val providers = mutableListOf<Long>()
        val store = ViewModelStore()
        val server = HeldVersionsServer(holdResponses = false)
        try {
            val entries = seedCatalog(app, providers, server)
            val source = entries[0]
            val partial = entries[1]
            val anchor = entries[2]
            lateinit var active: AppViewModel
            instrumentation.runOnMainSync {
                active = AppViewModel(app)
                store.put("background-authority-observer", active)
            }
            withTimeout(15_000L) { active.state.first { it.initialized } }
            val initialRows = withContext(Dispatchers.IO) {
                listOf(requireNotNull(repository.cachedMedia(source.id)), requireNotNull(repository.cachedMedia(partial.id)))
            }
            instrumentation.runOnMainSync {
                if (searchEditions) active.openSearchEditions(initialRows) else active.openDetails(source.id)
            }
            val before = withTimeout(15_000L) {
                active.state.first { state ->
                    if (searchEditions) {
                        state.route == AppRoute.SearchEditions(source.id) &&
                            state.searchEditions.map { it.id } == listOf(source.id, partial.id)
                    } else {
                        state.route == AppRoute.Details(source.id) && state.details.entry?.id == source.id &&
                            state.details.seriesQueueComplete && !state.details.seriesLoading &&
                            !state.details.seriesVersionsLoading &&
                            state.details.series?.seasons?.keys == setOf(1, 2) &&
                            state.details.seriesVersions.any { it.id == partial.id }
                    }
                }
            }
            instrumentation.waitForIdleSync()
            val personalizationBefore = repository.personalizationRevision.value
            val versionsRequestsBefore = server.versionsRequests.get()
            val catalogBefore = repository.catalogRevision.value
            server.versionsBody = exactResponse(anchor, revision = 20L, conflicting = true)
            val currentRoot = withContext(Dispatchers.IO) {
                // This is independent of the visible route's already-completed discovery child.
                assertFalse(repository.seriesVersions(source.id).any { it.id == partial.id })
                assertFalse(repository.cachedSeriesVersions(source.id).any { it.id == partial.id })
                assertEquals(20L, repository.database.mediaById(anchor.id)!!.catalogExactWorkContext()!!.revision)
                assertEquals(1, repository.database.mediaForProviderType(anchor.providerId, ContentType.SERIES).size)
                requireNotNull(repository.cachedMedia(source.id))
            }
            assertTrue(repository.personalizationRevision.value > personalizationBefore)
            assertEquals("Only personalization changed; no incidental catalog reload may repair the page",
                catalogBefore, repository.catalogRevision.value)
            assertEquals(source.exactMediaWorkIdentity(), currentRoot.exactMediaWorkIdentity())
            val priorRoot = if (searchEditions) before.searchEditions.first() else requireNotNull(before.details.entry)
            assertTrue(priorRoot.exactMediaWorkMatchContext() != currentRoot.exactMediaWorkMatchContext())
            instrumentation.runOnMainSync { /* Deliver the already-published repository revision. */ }
            val refreshed = withTimeoutOrNull(5_000L) {
                active.state.first { state ->
                    state.route == before.route && if (searchEditions) {
                        state.searchEditions.map { it.id } == listOf(source.id) &&
                            state.searchEditions.single().exactMediaWorkMatchContext() == currentRoot.exactMediaWorkMatchContext()
                    } else {
                        state.details.entry?.exactMediaWorkMatchContext() == currentRoot.exactMediaWorkMatchContext() &&
                            !state.details.seriesVersionsLoading &&
                            state.details.seriesVersions.none { it.id == partial.id }
                    }
                }
            }
            assertNotNull("The already-open route must reconcile the published current authority", refreshed)
            assertEquals("Background publication must use the cache instead of repeating discovery",
                versionsRequestsBefore + 1, server.versionsRequests.get())
            if (!searchEditions) {
                assertEquals(before.details.series!!.seasons, refreshed!!.details.series!!.seasons)
                assertTrue(refreshed.details.seriesQueueComplete)
                assertFalse(refreshed.details.seriesLoading)
            }
        } finally {
            server.release()
            try {
                instrumentation.runOnMainSync { store.clear() }
                withContext(Dispatchers.IO) { providers.forEach { repository.deleteProvider(it) } }
                repository.settings.update { originalSettings }
            } finally {
                server.close()
            }
        }
    }

    private suspend fun seedCatalog(
        app: OpenIptvApplication,
        providers: MutableList<Long>,
        server: HeldVersionsServer,
        episodeStreamUrl: String? = null,
    ): List<MediaEntry> = withContext(Dispatchers.IO) {
        val repository = app.container.repository
        repository.settings.update { it.copy(previewMode = PreviewMode.OFF,
            useExternalPlayer = false, lastSelectedProviderId = null) }
        repository.providersSnapshot().filter { it.name.startsWith(PROVIDER_PREFIX) }
            .forEach { repository.deleteProvider(it.id) }
        suspend fun provider(label: String, type: ProviderType, url: String = "") =
            repository.saveProvider(ProviderProfile(name = "$PROVIDER_PREFIX $label", type = type,
                serverUrl = url), ProviderSecrets(), syncImmediately = false)
                .providerId.also { providers.add(it) }
        val sourceId = provider("source", ProviderType.M3U)
        val partialId = provider("partial", ProviderType.M3U)
        val catalogId = provider("catalog", ProviderType.CATALOG_SERVER, server.baseUrl)
        val source = MediaEntry("$sourceId:series:source", sourceId, "source", ContentType.SERIES,
            name = "Authority observer fixture (2022)", year = 2022,
            metadata = mapOf("tmdb_id" to TMDB_ID, "imdb_id" to "tt15469618"))
        val partial = source.copy(id = "$partialId:series:partial", providerId = partialId,
            remoteId = "partial", metadata = mapOf("tmdb_id" to TMDB_ID))
        val anchor = source.copy(id = "$catalogId:series:anchor", providerId = catalogId,
            remoteId = "anchor", metadata = source.metadata + mapOf(
                CatalogServerProviderClient.METADATA_SERVER_ID to SERVER_ROOT_ID,
                CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to SERVER_PROVIDER_ID.toString()))
        listOf(source, partial, anchor).forEach {
            repository.database.replaceCatalog(it.providerId, emptyList(), listOf(it))
        }
        val profile = requireNotNull(repository.database.provider(catalogId))
        assertTrue(repository.database.updateProviderSync(catalogId, profile.configurationRevision, 0L, null))
        val seasons = (1..2).associateWith { season ->
            listOf(Episode("$sourceId:episode:source-$season-1", sourceId, source.remoteId, season, 1,
                "Fixture season $season", episodeStreamUrl ?: "https://authority-observer.invalid/$season.mp4"))
        }
        repository.database.upsertSeriesEpisodes(source, seasons)
        server.versionsBody = exactResponse(anchor, revision = 10L, conflicting = false)
        assertTrue(repository.seriesVersions(source.id).any { it.id == partial.id })
        assertEquals(10L, repository.database.mediaById(anchor.id)!!.catalogExactWorkContext()!!.revision)
        listOf(source, partial, anchor)
    }

    private fun exactResponse(anchor: MediaEntry, revision: Long, conflicting: Boolean): String {
        val identity = anchor.exactMediaWorkIdentity()
        val root = identity.json().put("id", SERVER_ROOT_ID).put("provider_id", SERVER_PROVIDER_ID)
            .put("remote_id", "anchor").put("name", anchor.name).put("locked", false).put("current_generation", 12)
        val witnesses = JSONArray().put(identity.json())
        if (conflicting) {
            witnesses.put(anchor.copy(name = "Autoridad oculta",
                metadata = mapOf("tmdb_id" to TMDB_ID, "imdb_id" to "tt1234567")).exactMediaWorkIdentity().json())
        }
        return JSONObject().put("items", JSONArray()).put("exact_work", JSONObject().put("revision", revision)
            .put("root", root).put("root_ids", JSONArray().put(SERVER_ROOT_ID)).put("witnesses", witnesses)).toString()
    }

    private companion object {
        const val PROVIDER_PREFIX = "Background authority observer test"
        const val TMDB_ID = "2026100361"
        const val SERVER_PROVIDER_ID = 910000L
        const val SERVER_ROOT_ID = "910000:series:anchor"
    }
}
