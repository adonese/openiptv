@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelStore
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.data.EpisodeMetadataCacheSummary
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.data.StartupScreenPreference
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * These journeys cross the real app shell, repository, HTTP transport, playback service and
 * video decoder. Fixture metadata responses stay held until after a visible frame advances.
 * Timeouts are deadlock watchdogs, not device-speed assertions.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 24)
class SavedSeriesPlaybackJourneyTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun savedShowRendersAndAdvancesWhileEpisodesAndRelatedShowsAreStillPending() =
        playSavedShow(fullListFailsBeforeSavedEpisodeRecovery = false)

    @Test
    fun savedShowRendersAfterFullListFailsBeforeItsMissingEpisodeIsRecovered() =
        playSavedShow(fullListFailsBeforeSavedEpisodeRecovery = true)

    @Test
    fun oldCompleteEpisodeCacheRendersVideoWhileItsRevalidationIsHeld() =
        playSavedShow(fullListFailsBeforeSavedEpisodeRecovery = false, completeOldCache = true, staleCache = true)

    @Test
    fun retryAfterHttp404RepairsOnlyTheFailedSeriesAndRendersTheSavedEpisode() =
        playSavedShow(fullListFailsBeforeSavedEpisodeRecovery = false, completeOldCache = true,
            repairMissingEpisode = true)

    @Test
    fun pausedEpisodeRetainsFullResolutionViewingFrameAfterClosingPlayer() =
        playSavedShow(fullListFailsBeforeSavedEpisodeRecovery = false, completeOldCache = true, captureThumbnail = true)

    private fun playSavedShow(
        fullListFailsBeforeSavedEpisodeRecovery: Boolean,
        completeOldCache: Boolean = false,
        repairMissingEpisode: Boolean = false,
        captureThumbnail: Boolean = false,
        staleCache: Boolean = false,
    ) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val store = ViewModelStore()
        val mounted = mutableStateOf(true)
        val remote = DeviceRemote.create()
        val server = HeldVersionsServer(
            holdEpisodeResponses = true,
            holdSingleEpisodeResponses = fullListFailsBeforeSavedEpisodeRecovery,
        ).apply { if (fullListFailsBeforeSavedEpisodeRecovery) episodesStatusCode = 503 }
        val video = SavedResumeVideoServer(
            instrumentation.context.assets.open(if (captureThumbnail) "playback-thumbnail.mp4" else "saved-resume.mp4").use { it.readBytes() },
            failVideo = InstrumentationRegistry.getArguments().getString("savedPlaybackVideoFailure") == "true",
        )
        var providerId: Long? = null
        var contentMounted = false
        var rootView: View? = null
        var viewModel: AppViewModel? = null
        try {
            val source = withContext(Dispatchers.IO) {
                val id = repository.saveProvider(
                    ProviderProfile(name = "Saved playback journey", type = ProviderType.CATALOG_SERVER,
                        serverUrl = server.baseUrl), ProviderSecrets(), syncImmediately = false,
                ).providerId.also { providerId = it }
                val root = MediaEntry("$id:series:saved", id, "saved", ContentType.SERIES,
                    name = "Saved playback journey (2024)", year = 2024, metadata = mapOf(
                        "tmdb_id" to "910034",
                        CatalogServerProviderClient.METADATA_SERVER_ID to ROOT_ID,
                        CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to SERVER_PROVIDER_ID.toString(),
                    ))
                val episode = Episode("$id:episode:saved-1-1", id, root.remoteId, 1, 1,
                    "Saved episode", video.uri + if (repairMissingEpisode) "?missing=true" else "", durationMs = 120_000L, metadata = mapOf(
                        CatalogServerProviderClient.METADATA_SERVER_ID to EPISODE_ID,
                        CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to SERVER_PROVIDER_ID.toString(),
                        CatalogServerProviderClient.METADATA_PARENT_SERVER_ID to ROOT_ID,
                    ))
                repository.database.replaceCatalog(id, emptyList(), listOf(root))
                // Only a list fetched hours ago is re-read by Details in the background.
                repository.database.upsertSeriesEpisodes(root, mapOf(1 to listOf(episode)),
                    completeSnapshot = completeOldCache,
                    fetchedAt = if (staleCache) 1L else System.currentTimeMillis())
                val profile = requireNotNull(repository.database.provider(id))
                assertTrue(repository.database.updateProviderSync(id, profile.configurationRevision, 0L, null))
                val playedAt = System.currentTimeMillis() - 60_000L
                assertNotNull(repository.database.updateHistory(episode.id, 55_000L, 120_000L,
                    ended = false, playedAt = playedAt))
                // Acknowledge the real outbox through its normal HTTP path; later sync cannot
                // replace the fixture's saved checkpoint with an empty server response.
                val timestamp = Instant.ofEpochMilli(playedAt + 1_000L).toString()
                server.progressBodies = mapOf(EPISODE_ID to JSONObject().put("state", JSONObject()
                    .put("position_ms", 55_000L).put("duration_ms", 120_000L)
                    .put("completed", false).put("removed", false).put("played_at", timestamp)
                    .put("event_id", "saved-playback-journey")
                    .put("source_origin", JSONObject().put("media_id", EPISODE_ID)
                        .put("provider_id", SERVER_PROVIDER_ID).put("media_type", ContentType.EPISODE.name)
                        .put("parent_series_id", ROOT_ID).put("played_at", timestamp)
                        .put("event_id", "saved-playback-journey").put("available", true))).toString())
                repository.drainProgressOutbox(id, repository.personalizationBoundary.value.namespace)
                assertEquals(55_000L, repository.database.watchProgress(episode.id)?.positionMs)
                if (fullListFailsBeforeSavedEpisodeRecovery) {
                    assertTrue(repository.database.deleteMediaSnapshot(episode.id, id, profile.configurationRevision))
                    assertEquals(null, repository.cachedSeriesDetails(root.id))
                } else {
                    assertEquals(completeOldCache, requireNotNull(repository.cachedSeriesDetails(root.id)).complete)
                    if (completeOldCache) {
                        // The fixture is exactly what the background episode metadata warm-up
                        // refreshes; Details must still open it without waiting for a request.
                        assertTrue(EpisodeMetadataCacheSummary.of(repository.cachedSeriesDetails(root.id))
                            ?.needsWarmup == true)
                    }
                }
                server.mediaBodies = mapOf(ROOT_ID to JSONObject().put("id", ROOT_ID)
                    .put("provider_id", SERVER_PROVIDER_ID).put("remote_id", root.remoteId)
                    .put("type", ContentType.SERIES.name).put("name", root.name).put("year", 2024)
                    .put("external_ids", JSONObject().put("tmdb", "910034")).toString())
                server.mediaPageBody = JSONObject().put("items", JSONArray().put(
                    JSONObject(server.mediaBodies.getValue(ROOT_ID))))
                    .put("total", 1).put("catalog_generation", 1).toString()
                server.catalogBody = JSONObject().put("catalog_generation", 1)
                    .put("categories", JSONArray()).put("media", JSONObject(server.mediaPageBody)).toString()
                server.singleEpisodeBodies = mapOf(
                    "/v1/media/" + UrlTools.encodePathSegment(ROOT_ID) + "/episodes/" +
                        UrlTools.encodePathSegment(EPISODE_ID) to JSONObject().put("id", EPISODE_ID)
                        .put("provider_id", SERVER_PROVIDER_ID).put("series_id", ROOT_ID)
                        .put("series_remote_id", root.remoteId).put("season_number", 1).put("episode_number", 1)
                        .put("name", episode.name).put("stream_url", episode.streamUrl)
                        .put("duration_ms", episode.durationMs).put("headers", JSONObject()).toString(),
                )
                server.episodesBody = JSONObject().put("items", JSONArray().put(
                    JSONObject(server.singleEpisodeBodies.values.single()).put("stream_url", video.uri))).toString()
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF, useExternalPlayer = false,
                    startupPreference = StartupScreenPreference.SERIES, lastSelectedProviderId = id) }
                root to episode
            }
            remote.useLandscape(compose)
            instrumentation.runOnMainSync {
                viewModel = AppViewModel(app).also { store.put("saved-playback-journey", it) }
            }
            val active = requireNotNull(viewModel)
            var hostDescription = "No resumed test Activity"
            fun phaseFailure(name: String, failure: Throwable): AssertionError {
                val state = active.state.value
                return AssertionError("Timed out during '$name': route=${state.route}, " +
                    "message=${state.message?.text}, host=$hostDescription, " +
                    "detailsLoading=${state.details.loading}, detailsError=${state.details.error}, " +
                    "episodesLoading=${state.details.seriesLoading}, episodesError=${state.details.seriesError}, " +
                    "versionsLoading=${state.details.seriesVersionsLoading}, " +
                    "versionsError=${state.details.seriesVersionsError}, " +
                    "savedEpisode=${state.details.series?.preferredEpisode()?.id}, " +
                    "expectedEpisode=${source.second.id}, playerEpisode=${state.currentPlayback?.mediaId}, " +
                    "requests=${server.requestedPaths}, " +
                    "episodesWaiting=${server.episodesWaitingRequests.get()}, " +
                    "versionsWaiting=${server.waitingRequests.get()}", failure)
            }
            suspend fun <T> awaitPhase(name: String, block: suspend () -> T): T = try {
                withTimeout(15_000L) { block() }
            } catch (failure: TimeoutCancellationException) {
                throw phaseFailure(name, failure)
            }
            fun awaitUiPhase(name: String, condition: () -> Boolean) {
                try {
                    compose.waitUntil(15_000L, condition)
                } catch (failure: ComposeTimeoutException) {
                    throw phaseFailure(name, failure)
                }
            }
            fun activateWithRemote(tag: String) {
                compose.onNodeWithTag(tag).assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
                awaitUiPhase("TV focus reaches $tag") {
                    compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).any {
                        it.config.getOrNull(SemanticsProperties.Focused) == true
                    }
                }
                compose.onNodeWithTag(tag).assertIsFocused()
                    .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
            }
            // UiDevice's rotation wait can finish before Android replaces the Activity.
            // Mount only after the resumed host and its real window both finish rotating.
            // The empty host may not own window focus yet. Actual card/Resume focus is
            // established and asserted after content is mounted, before remote activation.
            var settledHost: ComponentActivity? = null
            awaitUiPhase("landscape test Activity and window finish rotating") {
                instrumentation.runOnMainSync {
                    val host = ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(Stage.RESUMED).filterIsInstance<ComponentActivity>().singleOrNull()
                    val decor = host?.window?.decorView
                    hostDescription = "activity=$host, orientation=${host?.resources?.configuration?.orientation}, " +
                        "window=${decor?.width}x${decor?.height}, focus=${decor?.hasWindowFocus()}, " +
                        "changing=${host?.isChangingConfigurations}, destroyed=${host?.isDestroyed}"
                    settledHost = host?.takeIf {
                        !it.isChangingConfigurations && !it.isDestroyed &&
                            it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                            decor != null && decor.isAttachedToWindow &&
                            decor.width > decor.height && decor.height > 0
                    }
                }
                settledHost != null
            }
            val mountedHost = requireNotNull(settledHost) { hostDescription }
            // Prime keyboard input on the empty settled host. Once app navigation is
            // mounted, RIGHT can change the selected route before card focus is requested.
            remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            compose.setContent {
                if (mounted.value) {
                    rootView = LocalView.current.rootView
                    OpenIptvApp(viewModel = active, inPictureInPicture = false, enterPictureInPicture = {},
                        deviceClassOverride = AppDeviceClass.Television)
                }
            }
            contentMounted = true
            // Enter Details from the actual restored library. Do not invoke openDetails or
            // requestPlayEpisode directly, and let OpenIptvApp mount the production player.
            val cardTag = TvDiscoveryTestTags.card(source.first.id)
            awaitUiPhase("restored library displays the saved show card") {
                assertFalse("The settled test Activity was recreated after mounting the app; $hostDescription",
                    mountedHost.isDestroyed)
                compose.onAllNodesWithTag(cardTag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            // Focus is setup, while activation follows the production remote-key path.
            // performClick would inject a touch tap and change the input mode back.
            activateWithRemote(cardTag)
            awaitPhase("saved show card opens Details") {
                active.state.first { it.route == AppRoute.Details(source.first.id) }
            }
            awaitPhase("episode list and related-show requests start") {
                if (!completeOldCache || staleCache) server.episodesEntered.await()
                server.entered.await()
            }
            var fullListError: String? = null
            if (fullListFailsBeforeSavedEpisodeRecovery) {
                awaitPhase("saved episode recovery request starts") { server.singleEpisodeEntered.await() }
                server.releaseEpisodes()
                val failed = awaitPhase("full-list failure is displayed while saved recovery waits") {
                    active.state.first { it.details.seriesError != null && !it.details.seriesLoading }
                }
                assertEquals("Recovery is still held when the full list fails", null, failed.details.series)
                assertTrue(failed.details.seriesVersionsLoading)
                fullListError = failed.details.seriesError
                server.releaseSingleEpisode()
            }
            awaitUiPhase("Details displays Resume for the saved episode") {
                compose.onAllNodesWithTag(DetailsTestTags.SeriesContinueAction)
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction)
                .assertIsDisplayed().assertIsEnabled().assertTextEquals("Resume S1 E1")
            val beforeResume = active.state.value.details
            assertTrue("Related discovery must still be loading when Resume is activated",
                beforeResume.seriesVersionsLoading)
            if (fullListFailsBeforeSavedEpisodeRecovery) {
                assertFalse(beforeResume.seriesLoading)
                assertNotNull("The full-list failure must stay visible after saved recovery", fullListError)
                assertEquals(fullListError, beforeResume.seriesError)
            } else if (completeOldCache) {
                assertTrue(beforeResume.seriesQueueComplete)
                assertFalse("A background revalidation shows no loading state", beforeResume.seriesLoading)
                if (staleCache) {
                    assertTrue("The old list's revalidation must still be held when Resume is activated",
                        server.episodesWaitingRequests.get() > 0)
                    assertTrue("Revalidation reads the stored collection: ${server.requestedTargets}",
                        server.requestedTargets.none { "refresh=true" in it })
                } else {
                    assertEquals("A recent complete list starts no collection request",
                        0, server.episodesRequests.get())
                }
            } else {
                assertTrue("The full episode list must still be loading when Resume is activated",
                    beforeResume.seriesLoading)
            }
            activateWithRemote(DetailsTestTags.SeriesContinueAction)
            val playing = awaitPhase("Resume opens Player for the saved episode") {
                active.state.first { it.route == AppRoute.Player && it.currentPlayback?.mediaId == source.second.id }
            }.currentPlayback!!
            assertEquals(source.second.streamUrl, playing.uri)
            assertEquals(55_000L, playing.resumeCheckpointMs)
            assertEquals(45_000L, playing.startPositionMs)
            compose.onNodeWithTag(PlayerTestTags.PlayerRoot).assertIsDisplayed()
            awaitUiPhase("production video surface attaches") {
                var attached = false
                instrumentation.runOnMainSync {
                    val playerView = rootView?.findPlayerView()
                    attached = playerView?.isAttachedToWindow == true && playerView.player != null
                }
                attached
            }

            if (repairMissingEpisode) {
                awaitUiPhase("actual HTTP 404 exposes the Retry action") {
                    compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorRetry)
                        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                assertTrue("The cached URL must actually fail in the player", video.requests.get() > 0)
                assertEquals(0, server.episodesRequests.get())
                server.releaseEpisodes()
                activateWithRemote(PlayerTestTags.PlaybackErrorRetry)
                val repaired = awaitPhase("Retry replaces only the failed episode URL") {
                    active.state.first { it.currentPlayback?.uri == video.uri }
                }.currentPlayback!!
                assertEquals(source.second.id, repaired.mediaId)
                assertEquals(55_000L, repaired.resumeCheckpointMs)
                assertEquals(1, server.episodesRequests.get())
                assertTrue(server.requestedTargets.any { it.endsWith("/episodes?refresh=true") })
                // Repository state can publish after the remote press has finished idling.
                // Let Compose apply the repaired request before observing the real decoder
                // clock, which deliberately does not advance the Compose test clock.
                awaitUiPhase("repaired episode URL reaches the production player") {
                    var applied = false
                    instrumentation.runOnMainSync {
                        val item = rootView?.findPlayerView()?.player?.currentMediaItem
                        applied = item?.mediaId == repaired.mediaId &&
                            item.localConfiguration?.uri?.toString() == repaired.uri
                    }
                    applied
                }
            }

            var lastObserved = "The playback surface has not attached"
            var positionAtFirstFrame: Long? = null
            var renderedSavedFrame = false
            // Once Compose attaches the surface, observe the real decoder clock. Advancing
            // Compose animations after a sample can block long enough to expire its watchdog
            // against stale player state, even though video is already playing.
            val decoded = withTimeoutOrNull(DECODER_FRAME_TIMEOUT_MS) {
                var ready = false
                while (!ready) {
                    var surface: SurfaceView? = null
                    var playingPosition: Long? = null
                    instrumentation.runOnMainSync {
                        val playerView = rootView?.findPlayerView()
                        val player = playerView?.player
                        surface = playerView?.videoSurfaceView as? SurfaceView
                        if (player != null) {
                            val position = player.currentPosition
                            lastObserved = "media=${player.currentMediaItem?.mediaId}, position=$position, " +
                                "playing=${player.isPlaying}, state=${player.playbackState}, " +
                                "playWhenReady=${player.playWhenReady}, suppression=${player.playbackSuppressionReason}, " +
                                "error=${player.playerError?.errorCodeName}"
                            if (player.currentMediaItem?.mediaId == source.second.id &&
                                player.isPlaying && position in 45_000L..60_000L
                            ) {
                                playingPosition = position
                            }
                        }
                    }
                    if (!renderedSavedFrame && playingPosition != null) {
                        renderedSavedFrame = surface?.hasLimeVideoFrame() == true
                    }
                    ready = renderedSavedFrame && playingPosition != null
                    if (ready) positionAtFirstFrame = playingPosition else delay(100L)
                }
                true
            }
            assertTrue("Resume must render the fixture video and advance from its saved " +
                "checkpoint before optional loading completes. Frame=$renderedSavedFrame; $lastObserved",
                decoded == true)
            // Decoder startup and observing movement are separate phases. A late first frame
            // must not consume the time needed to observe the following second of real playback.
            // The player uses real time; Compose's animation clock is not the progress clock.
            val baseline = requireNotNull(positionAtFirstFrame)
            val advanced = withTimeoutOrNull(5_000L) {
                var observedAdvance = false
                while (!observedAdvance) {
                    instrumentation.runOnMainSync {
                        val player = rootView?.findPlayerView()?.player
                        if (player != null) {
                            val position = player.currentPosition
                            lastObserved = "media=${player.currentMediaItem?.mediaId}, position=$position, " +
                                "playing=${player.isPlaying}, state=${player.playbackState}, " +
                                "playWhenReady=${player.playWhenReady}, suppression=${player.playbackSuppressionReason}, " +
                                "error=${player.playerError?.errorCodeName}"
                            observedAdvance = player.currentMediaItem?.mediaId == source.second.id &&
                                player.isPlaying && position >= baseline + 1_000L
                        }
                    }
                    if (!observedAdvance) delay(100L)
                }
                true
            }
            assertTrue("The rendered saved episode must advance at least one second from $baseline; $lastObserved",
                advanced == true)
            assertTrue("The actual decoded video surface must contain the fixture's lime frame", renderedSavedFrame)
            assertTrue("The real player must request the local video", video.requests.get() > 0)
            if (captureThumbnail) {
                val thumbnailBoundary = repository.personalizationBoundary.value
                val thumbnailSource = requireNotNull(active.state.value.currentPlayback?.progressSourceSnapshot)
                val previousThumbnail = withContext(Dispatchers.IO) { app.container.playbackThumbnails.find(thumbnailBoundary, thumbnailSource) }
                instrumentation.runOnMainSync { rootView?.findPlayerView()?.player?.pause() }
                val thumbnailUri = withTimeout(10_000L) {
                    var uri: String? = null
                    while (uri == null || uri == previousThumbnail) {
                        uri = withContext(Dispatchers.IO) { app.container.playbackThumbnails.find(thumbnailBoundary, thumbnailSource) }
                        if (uri == null || uri == previousThumbnail) delay(100)
                    }
                    uri
                }
                val saved = android.graphics.BitmapFactory.decodeFile(java.io.File(java.net.URI(thumbnailUri)).path)
                assertNotNull("Pause must save a real viewing frame", saved)
                assertEquals(1280, saved.width)
                assertEquals(720, saved.height)
                assertTrue("Capture retains the fixture video instead of player controls", android.graphics.Color.green(saved.getPixel(640, 360)) > 180)
                saved.recycle()
                if (InstrumentationRegistry.getArguments().getString("uxCapture") == "true") {
                    java.io.File(java.net.URI(thumbnailUri)).copyTo(java.io.File(app.filesDir, "ux-playback-thumbnail.jpg"), overwrite = true)
                }
                captureUiUxScreen("thumbnail-paused-player")
                repeat(3) {
                    if (active.state.value.route == AppRoute.Player) remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)
                }
                awaitPhase("Back closes playback after bounded thumbnail copy") { active.state.first { it.route != AppRoute.Player } }
                // Closing is bounded and best effort. The paused frame is already
                // current, and must survive even when another PixelCopy misses the
                // close deadline. Requiring a new filename would reject that fallback.
                val closedThumbnail = withContext(Dispatchers.IO) {
                    app.container.playbackThumbnails.find(thumbnailBoundary, thumbnailSource)
                }
                assertNotNull("Closing playback must retain its viewing frame", closedThumbnail)
                val retained = android.graphics.BitmapFactory.decodeFile(java.io.File(java.net.URI(closedThumbnail)).path)
                assertNotNull("The retained thumbnail must remain readable after close", retained)
                try {
                    assertEquals(1280, retained.width)
                    assertEquals(720, retained.height)
                    assertTrue(android.graphics.Color.green(retained.getPixel(640, 360)) > 180)
                } finally { retained.recycle() }
            }

            // Opening Player cancels outgoing Details requests. These gates prove no held
            // metadata response completed before playback, not that the client kept it alive.
            assertEquals(fullListFailsBeforeSavedEpisodeRecovery || repairMissingEpisode, server.episodesResponseReleased.get())
            if (completeOldCache) {
                assertEquals(if (repairMissingEpisode) 1 else 0, server.episodesRequests.get())
            } else if (!fullListFailsBeforeSavedEpisodeRecovery) {
                assertTrue("Video must play while the full episode request is unfinished",
                    server.episodesWaitingRequests.get() > 0)
            }
            assertFalse("Related discovery must still be held when video is visible", server.responseReleased.get())
            assertTrue("Video must play while related discovery is unfinished", server.waitingRequests.get() > 0)
        } finally {
            server.release()
            try {
                if (contentMounted) {
                    compose.runOnUiThread { mounted.value = false }
                    compose.waitForIdle()
                }
                instrumentation.runOnMainSync {
                    PlaybackRuntime.stopPlayer()
                    PlaybackRuntime.clear()
                    store.clear()
                }
                withContext(Dispatchers.IO) { providerId?.let { repository.deleteProvider(it) } }
                repository.settings.update { originalSettings }
            } finally {
                server.close()
                video.close()
                remote.restoreNaturalOrientation(compose)
            }
        }
    }

    private fun View.findPlayerView(): PlayerView? {
        if (this is PlayerView) return this
        if (this is ViewGroup) repeat(childCount) { index -> getChildAt(index).findPlayerView()?.let { return it } }
        return null
    }

    /** PixelCopy reads the video surface, excluding Compose controls and their possible colors. */
    private fun SurfaceView.hasLimeVideoFrame(): Boolean {
        val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        val copied = CountDownLatch(1)
        var result = PixelCopy.ERROR_SOURCE_NO_DATA
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                if (holder.surface.isValid) {
                    PixelCopy.request(this, bitmap, { result = it; copied.countDown() }, Handler(Looper.getMainLooper()))
                } else copied.countDown()
            }
            if (!copied.await(1, TimeUnit.SECONDS) || result != PixelCopy.SUCCESS) return false
            val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
            return Color.green(pixel) > 180 && Color.red(pixel) < 60 && Color.blue(pixel) < 60
        } finally {
            // A delayed PixelCopy callback still owns its destination; leave that small bitmap
            // for GC instead of recycling it underneath the platform request.
            if (copied.count == 0L) bitmap.recycle()
        }
    }

    private companion object {
        const val DECODER_FRAME_TIMEOUT_MS = 15_000L
        const val SERVER_PROVIDER_ID = 910034L
        const val ROOT_ID = "910034:series:saved"
        const val EPISODE_ID = "910034:episode:saved-1-1"
    }
}

/** A seekable, in-memory VOD endpoint. It serves only a synthetic test asset on loopback. */
internal class SavedResumeVideoServer(
    private val video: ByteArray,
    private val failVideo: Boolean = false,
) : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val uri = "http://127.0.0.1:${server.localPort}/saved-resume.mp4"
    val requests = AtomicInteger()
    private val worker = thread(isDaemon = true, name = "saved-resume-video") {
        while (!server.isClosed) {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val reader = socket.getInputStream().bufferedReader()
                    val request = reader.readLine() ?: return@use
                    val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                    val range = headers.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                        ?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull()
                    val start = range ?: 0
                    require(start in video.indices)
                    requests.incrementAndGet()
                    // Test-only negative control: reaching Player with a bad stream must fail
                    // the rendered-video assertion. Ordinary suite runs leave this disabled.
                    if (failVideo || request.contains("?missing=true")) {
                        socket.getOutputStream().apply {
                            write(("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n" +
                                "Connection: close\r\n\r\n").toByteArray())
                            flush()
                        }
                        return@use
                    }
                    val bodyLength = video.size - start
                    val response = buildString {
                        append(if (range == null) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 206 Partial Content\r\n")
                        append("Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\n")
                        if (range != null) append("Content-Range: bytes $start-${video.lastIndex}/${video.size}\r\n")
                        append("Content-Length: $bodyLength\r\nConnection: close\r\n\r\n")
                    }
                    socket.getOutputStream().apply {
                        write(response.toByteArray())
                        if (!request.startsWith("HEAD ")) write(video, start, bodyLength)
                        flush()
                    }
                }
            } catch (_: java.io.IOException) {
                // The production player may close an in-flight request when leaving the route.
            }
        }
    }

    override fun close() {
        server.close()
        worker.join(5_000L)
    }
}
