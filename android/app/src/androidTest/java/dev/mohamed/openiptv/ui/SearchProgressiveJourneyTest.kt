@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent as NativeKeyEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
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
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.data.StartupScreenPreference
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Search results remain playable while optional metadata and cache work continue. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 24)
class SearchProgressiveJourneyTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun firstSearchMovieRendersAndPlaysWhileTheNextPageAndDatabaseWriterAreHeld() = playFirstSearchMovie()

    @Test
    fun freshSearchEditionResumesSharedCheckpointBeforeCacheAdmission() = playFirstSearchMovie(savedSiblingTmdbId = "910048")

    @Test
    fun freshSearchMovieNeverInheritsConflictingWorkCheckpointBeforeCacheAdmission() = playFirstSearchMovie(savedSiblingTmdbId = "910049")

    @Test
    fun admittedSearchEditionResumesWhilePriorDetailsRefreshAndLaterWorkAreHeld() =
        playFirstSearchMovie(savedSiblingTmdbId = "910048", waitForCacheAdmission = true)

    private fun playFirstSearchMovie(
        savedSiblingTmdbId: String? = null,
        waitForCacheAdmission: Boolean = false,
    ) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val expectedCheckpoint = if (savedSiblingTmdbId == "910048") 55_000L else 0L
        val expectedStart = if (expectedCheckpoint > 0L) expectedCheckpoint - 10_000L else 0L
        val remote = DeviceRemote.create()
        val store = ViewModelStore()
        val mounted = mutableStateOf(true)
        val server = ProgressiveSearchJourneyServer(
            instrumentation.context.assets.open("saved-resume.mp4").use { it.readBytes() },
            failVideo = InstrumentationRegistry.getArguments().getString("searchPlaybackVideoFailure") == "true",
            holdMediaDetails = waitForCacheAdmission,
        )
        val releaseWriter = CountDownLatch(1)
        val writerFailure = AtomicReference<Throwable?>()
        var writer: Thread? = null
        var optionalDetailsRead: Job? = null
        var providerId: Long? = null
        var contentMounted = false
        var rootView: View? = null
        var diagnosticViewModel: AppViewModel? = null
        var stage = "prepare provider and saved checkpoint"
        var admittedCheckpoint: Long? = null
        var observed = "No decoder sample yet"
        try {
            val id = withContext(Dispatchers.IO) {
                val saved = repository.saveProvider(
                    ProviderProfile(name = "Progressive search journey", type = ProviderType.CATALOG_SERVER,
                        serverUrl = server.baseUrl), ProviderSecrets(), syncImmediately = false,
                ).providerId.also { providerId = it }
                if (savedSiblingTmdbId != null) {
                    val watched = MediaEntry("$saved:movie:watched-copy", saved, "watched-copy", ContentType.MOVIE,
                        name = ProgressiveSearchJourneyServer.QUERY, year = 2024, streamUrl = server.videoUri,
                        durationMs = 120_000L, metadata = mapOf(
                            "tmdb_id" to savedSiblingTmdbId,
                            CatalogServerProviderClient.METADATA_SERVER_ID to "910048:movie:watched-copy",
                            CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to "910048",
                        ))
                    repository.database.replaceCatalog(saved, emptyList(), listOf(watched))
                    assertNotNull(repository.database.updateHistory(watched.id, 55_000L, 120_000L, false,
                        playedAt = System.currentTimeMillis() - 60_000L,
                        accountNamespace = repository.personalizationBoundary.value.namespace))
                }
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF, useExternalPlayer = false,
                    startupPreference = StartupScreenPreference.SEARCH, lastSelectedProviderId = saved) }
                saved
            }
            val movieId = "$id:movie:first-search-movie"
            val boundary = repository.personalizationBoundary.value
            assertNull("The first result must not already exist in the durable cache",
                withContext(Dispatchers.IO) { repository.database.mediaById(movieId) })
            stage = "settle landscape Activity"
            remote.useLandscape(compose)
            // Rotation can recreate the Activity after UiDevice reports completion. Mount the
            // real app only after the resumed host and its actual window settle in landscape.
            compose.waitUntil(15_000L) {
                var settled = false
                instrumentation.runOnMainSync {
                    val host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<ComponentActivity>().singleOrNull()
                    val decor = host?.window?.decorView
                    settled = host != null && !host.isDestroyed && !host.isChangingConfigurations &&
                        host.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                        decor != null && decor.isAttachedToWindow && decor.width > decor.height && decor.height > 0
                }
                settled
            }
            lateinit var active: AppViewModel
            instrumentation.runOnMainSync {
                active = AppViewModel(app).also {
                    store.put("progressive-search", it)
                    diagnosticViewModel = it
                }
            }
            stage = "mount production Search"
            compose.setContent {
                if (mounted.value) {
                    rootView = LocalView.current.rootView
                    OpenIptvApp(viewModel = active, inPictureInPicture = false, enterPictureInPicture = {},
                        deviceClassOverride = AppDeviceClass.Television)
                }
            }
            contentMounted = true
            stage = "await initialized Search state"
            withTimeout(15_000L) {
                active.state.first { it.initialized && it.route == AppRoute.Search && it.selectedProviderId == id }
            }
            stage = "await Search keyboard"
            awaitTag(TvSearchTestTags.Keyboard)
            remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            fun holdDatabaseWriter() {
                stage = "hold unrelated SQLite writer"
                val writerEntered = CountDownLatch(1)
                writer = thread(name = "progressive-search-database-writer") {
                    try {
                        val db = repository.database.writableDatabase
                        db.beginTransaction()
                        try {
                            db.execSQL("UPDATE providers SET name=name WHERE id=?", arrayOf<Any>(id))
                            writerEntered.countDown()
                            check(releaseWriter.await(120, TimeUnit.SECONDS)) { "Search writer was not released" }
                        } finally {
                            db.endTransaction() // Roll back the unrelated no-op write.
                        }
                    } catch (failure: Throwable) {
                        writerFailure.set(failure)
                        writerEntered.countDown()
                    }
                }
                assertTrue("The unrelated database writer must enter its gate", writerEntered.await(5, TimeUnit.SECONDS))
                assertNull(writerFailure.get())
            }
            if (waitForCacheAdmission) {
                // Start real optional metadata work before Search knows this offer. Its server
                // response stays held, so the production card/Play path cannot depend on it.
                optionalDetailsRead = launch(Dispatchers.IO) {
                    try {
                        repository.media(movieId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // A held optional request may time out; its response must remain gated.
                    }
                }
                stage = "await prior optional media-detail request gate"
                withTimeout(15_000L) { server.mediaDetailsEntered.await() }
            } else {
                holdDatabaseWriter()
            }

            stage = "type query on the production Search keyboard"
            compose.typeTvSearch(ProgressiveSearchJourneyServer.QUERY)
            stage = "await second Search page gate"
            withTimeout(15_000L) { server.nextPageEntered.await() }
            val cardTag = TvDiscoveryTestTags.card(movieId)
            stage = "await first displayed Search card"
            awaitTag(cardTag)
            assertEquals(listOf(movieId), active.state.value.searchResults.map { it.id })
            assertTrue("Later pages must still be loading while the first card is usable", active.state.value.searchLoading)
            if (waitForCacheAdmission) {
                stage = "await durable cache admission"
                val admitted = withTimeout(15_000L) {
                    var cached = withContext(Dispatchers.IO) { repository.database.mediaById(movieId) }
                    while (cached == null) {
                        delay(50L)
                        cached = withContext(Dispatchers.IO) { repository.database.mediaById(movieId) }
                    }
                    requireNotNull(cached)
                }
                admittedCheckpoint = admitted.resumePositionMs
                assertEquals("Durable admission must preserve the compatible checkpoint",
                    expectedCheckpoint, admitted.resumePositionMs)
                // This writer starts only after the result has reached durable storage. The
                // user must retain the same responsive card even after initial admission.
                holdDatabaseWriter()
                assertTrue(server.mediaDetailsRequests.get() > 0)
                assertFalse(server.mediaDetailsResponseReleased.get())
            } else {
                assertNull("Rendering the result cannot wait for its durable cache write",
                    withContext(Dispatchers.IO) { repository.database.mediaById(movieId) })
            }
            assertEquals(1L, releaseWriter.count)
            assertEquals(1L, server.releaseNextPage.count)

            stage = "activate displayed Search card"
            activate(cardTag)
            stage = "await Details entry"
            withTimeout(15_000L) { active.state.first { it.route == AppRoute.Details(movieId) && it.details.entry?.id == movieId } }
            stage = "await Details Play or Resume action"
            awaitTag(DetailsTestTags.PlayAction)
            stage = "await Details checkpoint"
            withTimeout(15_000L) {
                active.state.first { it.details.entry?.resumePositionMs == expectedCheckpoint }
            }
            compose.onNodeWithTag(DetailsTestTags.PlayAction).assertIsDisplayed().assertIsEnabled()
                // TV movie Details: Resume names the action; the line under the row says how far.
                .assertTextEquals(if (expectedCheckpoint > 0L) "Resume" else "Play")
            assertEquals(id, active.state.value.details.entry?.providerId)
            if (savedSiblingTmdbId != null) {
                assertEquals("Discovering a new edition must preserve the original checkpoint", 55_000L,
                    withContext(Dispatchers.IO) { repository.database.watchProgress("$id:movie:watched-copy")?.positionMs })
            }
            stage = "activate actual Play or Resume action"
            activate(DetailsTestTags.PlayAction)
            stage = "await Player route for the selected Search result"
            val playing = withTimeout(15_000L) {
                active.state.first { it.route == AppRoute.Player && it.currentPlayback?.mediaId == movieId }
            }.currentPlayback!!
            assertEquals(server.videoUri, playing.uri)
            assertEquals(movieId, playing.progressSourceSnapshot?.mediaId)
            assertEquals(boundary.namespace, playing.progressAccountNamespace)
            assertEquals(boundary.epoch, playing.progressAccountEpoch)
            assertEquals(expectedStart, playing.startPositionMs)
            assertEquals(expectedCheckpoint, playing.resumeCheckpointMs)
            compose.onNodeWithTag(PlayerTestTags.PlayerRoot).assertIsDisplayed()
            stage = "await attached production player surface"
            compose.waitUntil(15_000L) {
                var attached = false
                instrumentation.runOnMainSync {
                    val playerView = rootView?.findSearchPlayerView()
                    attached = playerView?.isAttachedToWindow == true && playerView.player != null
                }
                attached
            }
            stage = "observe decoded fixture pixels"
            var firstFramePosition: Long? = null
            val decoded = withTimeoutOrNull(15_000L) {
                while (firstFramePosition == null) {
                    var surface: SurfaceView? = null
                    var position: Long? = null
                    instrumentation.runOnMainSync {
                        val view = rootView?.findSearchPlayerView()
                        val player = view?.player
                        surface = view?.videoSurfaceView as? SurfaceView
                        if (player != null) {
                            observed = "media=${player.currentMediaItem?.mediaId}, position=${player.currentPosition}, " +
                                "playing=${player.isPlaying}, state=${player.playbackState}, error=${player.playerError?.errorCodeName}"
                            if (player.currentMediaItem?.mediaId == movieId && player.isPlaying &&
                                player.currentPosition in expectedStart..(expectedStart + 15_000L)
                            ) position = player.currentPosition
                        }
                    }
                    if (position != null && surface?.hasSearchFixtureFrame() == true) firstFramePosition = position
                    else delay(100L)
                }
                true
            }
            assertTrue("The displayed Search result must decode video before either blocker is released; $observed", decoded == true)
            val baseline = requireNotNull(firstFramePosition)
            stage = "observe one second of actual video advancement"
            val advanced = withTimeoutOrNull(5_000L) {
                var moved = false
                while (!moved) {
                    instrumentation.runOnMainSync {
                        val player = rootView?.findSearchPlayerView()?.player
                        moved = player != null && player.currentMediaItem?.mediaId == movieId && player.isPlaying &&
                            player.currentPosition >= baseline + 1_000L
                    }
                    if (!moved) delay(100L)
                }
                true
            }
            assertTrue("The decoded first Search result must continue playing for a second", advanced == true)
            stage = "verify background responses and writer stayed held"
            assertTrue(server.videoRequests.get() > 0)
            assertEquals("Playback cannot wait for the background cache writer", 1L, releaseWriter.count)
            assertEquals("Playback cannot wait for later search pages", 1L, server.releaseNextPage.count)
            assertTrue("The later-page request must have actually entered its gate", server.nextPageRequests.get() > 0)
            if (waitForCacheAdmission) {
                assertTrue("The optional details request must have actually entered its gate",
                    server.mediaDetailsRequests.get() > 0)
                assertFalse("Playback cannot wait for the optional media-detail response",
                    server.mediaDetailsResponseReleased.get())
                assertEquals(1L, server.releaseMediaDetails.count)
            }
            assertNull(writerFailure.get())
        } catch (failure: Throwable) {
            val state = diagnosticViewModel?.state?.value
            throw AssertionError("Search playback failed during '$stage': " +
                "route=${state?.route}, searchLoading=${state?.searchLoading}, " +
                "results=${state?.searchResults?.map(MediaEntry::id)}, searchError=${state?.searchError}, " +
                "details=${state?.details?.entry?.id}, detailsCheckpoint=${state?.details?.entry?.resumePositionMs}, " +
                "detailsLoading=${state?.details?.loading}, detailsError=${state?.details?.error}, " +
                "player=${state?.currentPlayback?.mediaId}, playerStart=${state?.currentPlayback?.startPositionMs}, " +
                "admittedCheckpoint=$admittedCheckpoint, expectedCheckpoint=$expectedCheckpoint, " +
                "metadataRequests=${server.mediaDetailsRequests.get()}, metadataEntered=${server.mediaDetailsEntered.isCompleted}, " +
                "metadataReleased=${server.mediaDetailsResponseReleased.get()}, optionalReadComplete=${optionalDetailsRead?.isCompleted}, " +
                "pageRequests=${server.nextPageRequests.get()}, pageEntered=${server.nextPageEntered.isCompleted}, " +
                "pageGate=${server.releaseNextPage.count}, writerGate=${releaseWriter.count}, " +
                "writerFailure=${writerFailure.get()?.javaClass?.simpleName}, videoRequests=${server.videoRequests.get()}, " +
                "paths=${server.requestedPaths.takeLast(12)}, playback=[$observed]", failure)
        } finally {
            optionalDetailsRead?.cancel()
            releaseWriter.countDown()
            server.releaseNextPage.countDown()
            server.releaseMediaDetails.countDown()
            writer?.join(5_000L)
            optionalDetailsRead?.join()
            try {
                if (contentMounted) {
                    compose.runOnUiThread { mounted.value = false }
                    compose.waitForIdle()
                }
                instrumentation.runOnMainSync { PlaybackRuntime.stopPlayer(); PlaybackRuntime.clear(); store.clear() }
                withContext(Dispatchers.IO) { providerId?.let { repository.deleteProvider(it) } }
                repository.settings.update { originalSettings }
            } finally {
                server.close()
                remote.restoreNaturalOrientation(compose)
            }
        }
        assertNull(writerFailure.get())
    }

    private fun awaitTag(tag: String) = compose.waitUntil(15_000L) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }

    private fun activate(tag: String) {
        compose.onNodeWithTag(tag).assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(tag)
        compose.onNodeWithTag(tag).assertIsFocused().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
    }
}

private fun View.findSearchPlayerView(): PlayerView? {
    if (this is PlayerView) return this
    if (this is ViewGroup) repeat(childCount) { getChildAt(it).findSearchPlayerView()?.let { found -> return found } }
    return null
}

/** Inspect the actual video surface so an empty Player route cannot satisfy the regression. */
private fun SurfaceView.hasSearchFixtureFrame(): Boolean {
    val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
    val copied = CountDownLatch(1)
    var result = PixelCopy.ERROR_SOURCE_NO_DATA
    try {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            if (holder.surface.isValid) PixelCopy.request(this, bitmap, { result = it; copied.countDown() }, Handler(Looper.getMainLooper()))
            else copied.countDown()
        }
        if (!copied.await(1, TimeUnit.SECONDS) || result != PixelCopy.SUCCESS) return false
        val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
        return Color.green(pixel) > 180 && Color.red(pixel) < 60 && Color.blue(pixel) < 60
    } finally {
        if (copied.count == 0L) bitmap.recycle()
    }
}

/** Synthetic video and catalog with independent gates for page two and optional media details. */
private class ProgressiveSearchJourneyServer(
    private val video: ByteArray,
    private val failVideo: Boolean,
    private val holdMediaDetails: Boolean = false,
) : AutoCloseable {
    val nextPageEntered = CompletableDeferred<Unit>()
    val releaseNextPage = CountDownLatch(1)
    val mediaDetailsEntered = CompletableDeferred<Unit>()
    val releaseMediaDetails = CountDownLatch(1)
    val mediaDetailsRequests = AtomicInteger()
    val mediaDetailsResponseReleased = AtomicBoolean(false)
    val nextPageRequests = AtomicInteger()
    val videoRequests = AtomicInteger()
    val requestedPaths = CopyOnWriteArrayList<String>()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val workers = CopyOnWriteArrayList<Thread>()
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val baseUrl = "http://127.0.0.1:${server.localPort}"
    val videoUri = "$baseUrl/search-video.mp4"
    private val movie = JSONObject().put("id", "910048:movie:first-search-movie").put("provider_id", 910048L)
        .put("remote_id", "first-search-movie").put("type", "MOVIE").put("name", "Progressive search fixture")
        .put("year", 2024).put("stream_url", videoUri).put("duration_ms", 120_000L).put("container_extension", "mp4")
        .put("external_ids", JSONObject().put("tmdb", "910048"))
    private val acceptThread = thread(isDaemon = true, name = "progressive-search-accept") {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: SocketException) { break }
            sockets += socket
            workers += thread(isDaemon = true, name = "progressive-search-response") {
                try { socket.use(::respond) } catch (_: java.io.IOException) { /* Route cancellation closes HTTP. */ }
                finally { sockets -= socket }
            }
        }
    }

    private fun respond(socket: Socket) {
        socket.soTimeout = 5_000
        val reader = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8)
        val request = reader.readLine() ?: return
        val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
        val target = URI(request.split(' ')[1])
        requestedPaths += target.path
        val params = target.rawQuery.orEmpty().split('&').filter(String::isNotBlank).associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        if (target.path == "/search-video.mp4") {
            videoRequests.incrementAndGet()
            if (failVideo) return respondBody(socket, ByteArray(0), status = "404 Not Found")
            val range = headers.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                ?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull()
            val start = range ?: 0
            require(start in video.indices)
            val head = buildString {
                append(if (range == null) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 206 Partial Content\r\n")
                append("Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\n")
                if (range != null) append("Content-Range: bytes $start-${video.lastIndex}/${video.size}\r\n")
                append("Content-Length: ${video.size - start}\r\nConnection: close\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(head.toByteArray(StandardCharsets.UTF_8))
                if (!request.startsWith("HEAD ")) write(video, start, video.size - start)
                flush()
            }
            return
        }
        val body = when {
            // The catalog matches words whatever their case; TV Search types lower case.
            target.path == "/v1/media" && params["q"].equals(QUERY, ignoreCase = true) -> {
                if (params["cursor"].isNullOrBlank()) {
                    JSONObject().put("items", JSONArray().put(movie)).put("next_cursor", "held-page-two")
                        .put("total", 2).put("catalog_generation", 1).toString()
                } else {
                    nextPageRequests.incrementAndGet()
                    nextPageEntered.complete(Unit)
                    releaseNextPage.await()
                    EMPTY_BODY
                }
            }
            target.path == "/v1/catalog" -> JSONObject().put("catalog_generation", 1)
                .put("categories", JSONArray()).put("media", JSONObject(EMPTY_BODY)).toString()
            target.path == "/v1/media/910048:movie:first-search-movie" -> {
                mediaDetailsRequests.incrementAndGet()
                if (holdMediaDetails) {
                    mediaDetailsEntered.complete(Unit)
                    releaseMediaDetails.await()
                    mediaDetailsResponseReleased.set(true)
                }
                movie.toString()
            }
            target.path == "/v1/status" -> """{"provider":{"id":910048,"name":"Search fixture"},"counts":{"MOVIE":2}}"""
            else -> EMPTY_BODY
        }
        respondBody(socket, body.toByteArray(StandardCharsets.UTF_8))
    }

    private fun respondBody(socket: Socket, body: ByteArray, status: String = "200 OK") {
        socket.getOutputStream().apply {
            write(("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8))
            write(body)
            flush()
        }
    }

    override fun close() {
        releaseNextPage.countDown()
        releaseMediaDetails.countDown()
        server.close()
        sockets.forEach { runCatching { it.close() } }
        acceptThread.join(1_000L)
        workers.forEach { it.join(1_000L) }
    }

    companion object {
        const val QUERY = "Progressive search fixture"
        const val EMPTY_BODY = """{"items":[],"total":0,"catalog_generation":1,"generated_at":1,"sections":[]}"""
    }
}
