package dev.mohamed.openiptv.ui

import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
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
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SeriesVersionsPlaybackIndependenceTest {
    @Test
    fun resumeOpensFreshSelectedEpisodeBeforePendingVersionsDiscoveryIsReleased() = runBlocking {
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
        val server = HeldVersionsServer()
        var viewModel: AppViewModel? = null
        var episodeId: String? = null
        try {
            val source = withContext(Dispatchers.IO) {
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF,
                    useExternalPlayer = false, lastSelectedProviderId = null) }
                repository.providersSnapshot().filter { it.name.startsWith(PROVIDER_PREFIX) }
                    .forEach { repository.deleteProvider(it.id) }
                suspend fun provider(label: String, type: ProviderType, url: String = "") =
                    repository.saveProvider(ProviderProfile(name = "$PROVIDER_PREFIX $label", type = type,
                        serverUrl = url), ProviderSecrets(), syncImmediately = false)
                        .providerId.also { providers.add(it) }
                val localId = provider("local", ProviderType.M3U)
                val catalogId = provider("catalog", ProviderType.CATALOG_SERVER, server.baseUrl)
                val root = MediaEntry("$localId:series:held-resume", localId, "held-resume", ContentType.SERIES,
                    name = "Held discovery resume fixture (2024)", year = 2024)
                val anchor = root.copy(id = "$catalogId:series:held-anchor", providerId = catalogId,
                    remoteId = "held-anchor", metadata = mapOf(
                        CatalogServerProviderClient.METADATA_SERVER_ID to "910000:series:held-anchor",
                        CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to "910000"))
                repository.database.replaceCatalog(localId, emptyList(), listOf(root))
                repository.database.replaceCatalog(catalogId, emptyList(), listOf(anchor))
                val profile = requireNotNull(repository.database.provider(catalogId))
                assertTrue(repository.database.updateProviderSync(catalogId, profile.configurationRevision, 0L, null))
                val episode = Episode("$localId:episode:held-resume-1-1", localId, root.remoteId, 1, 1,
                    "Held discovery episode", "https://held-discovery.invalid/episode.mp4", durationMs = 120_000L)
                repository.database.upsertSeriesEpisodes(root, mapOf(1 to listOf(episode)))
                repository.updateHistory(episode.id, 55_000L, 120_000L, ended = false)
                episodeId = episode.id
                root to episode
            }
            instrumentation.runOnMainSync {
                viewModel = AppViewModel(app)
                store.put("held-versions-resume", requireNotNull(viewModel))
            }
            val active = requireNotNull(viewModel)
            withTimeout(15_000L) { active.state.first { it.initialized } }
            instrumentation.runOnMainSync { active.openDetails(source.first.id) }
            withTimeout(15_000L) { server.entered.await() }
            val details = withTimeout(15_000L) {
                active.state.first {
                    it.route == AppRoute.Details(source.first.id) &&
                        it.details.series?.preferredEpisode()?.id == source.second.id &&
                        !it.details.seriesLoading && it.details.seriesVersionsLoading
                }.details
            }
            val selected = requireNotNull(details.series?.preferredEpisode())
            assertEquals(55_000L, selected.watchProgress?.positionMs)
            assertFalse(server.responseReleased.get())
            assertTrue(server.waitingRequests.get() > 0)
            // This is the Details Resume action's actual VM call, without mounting a player.
            instrumentation.runOnMainSync { active.requestPlayEpisode(selected, requireNotNull(details.entry)) }
            val playing = withTimeout(15_000L) {
                active.state.first { it.route == AppRoute.Player && it.currentPlayback?.mediaId == selected.id }
            }.currentPlayback!!
            assertEquals(source.second.streamUrl, playing.uri)
            assertEquals(source.first.id, playing.parentSeriesMediaId)
            assertFalse("Resume must open while /versions is still held", server.responseReleased.get())
            assertTrue(server.waitingRequests.get() > 0)
            // The existing Resume behavior rewinds ten seconds but retains the durable floor.
            assertEquals(45_000L, playing.startPositionMs)
            assertEquals(55_000L, playing.resumeCheckpointMs)
        } finally {
            server.release()
            try {
                instrumentation.runOnMainSync {
                    store.clear()
                    if (episodeId != null && PlaybackRuntime.current.value?.mediaId == episodeId) {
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
        const val PROVIDER_PREFIX = "Held versions resume test"
    }
}

/** Hold optional enrichment independently; no stream is served or requested by this fixture. */
internal class HeldVersionsServer(
    holdResponses: Boolean = true,
    holdEpisodeResponses: Boolean = false,
    holdSingleEpisodeResponses: Boolean = false,
    holdMediaResponses: Boolean = false,
    holdProgramResponses: Boolean = false,
) : AutoCloseable {
    val programsEntered = CompletableDeferred<Unit>()
    val programsResponseReleased = AtomicBoolean(!holdProgramResponses)
    val programsWaitingRequests = AtomicInteger()
    private val programsGate = CountDownLatch(if (holdProgramResponses) 1 else 0)
    val mediaEntered = CompletableDeferred<Unit>()
    val mediaResponseReleased = AtomicBoolean(!holdMediaResponses)
    val mediaWaitingRequests = AtomicInteger()
    val mediaRequests = AtomicInteger()
    private val mediaGate = CountDownLatch(if (holdMediaResponses) 1 else 0)
    val entered = CompletableDeferred<Unit>()
    val responseReleased = AtomicBoolean(!holdResponses)
    val waitingRequests = AtomicInteger()
    val versionsRequests = AtomicInteger()
    val episodesEntered = CompletableDeferred<Unit>()
    val episodesResponseReleased = AtomicBoolean(!holdEpisodeResponses)
    val episodesWaitingRequests = AtomicInteger()
    val episodesRequests = AtomicInteger()
    val singleEpisodeEntered = CompletableDeferred<Unit>()
    @Volatile var episodesStatusCode: Int = 200
    @Volatile var versionsStatusCode: Int = 200
    val requestedPaths = CopyOnWriteArrayList<String>()
    val requestedTargets = CopyOnWriteArrayList<String>()
    @Volatile var episodesBody: String = EMPTY_BODY
    @Volatile var versionsBody: String = EMPTY_BODY
    @Volatile var progressBodies: Map<String, String> = emptyMap()
    @Volatile var mediaBodies: Map<String, String> = emptyMap()
    @Volatile var mediaPageBody: String = EMPTY_BODY
    @Volatile var catalogBody: String = EMPTY_BODY
    @Volatile var singleEpisodeBodies: Map<String, String> = emptyMap()
    private val gate = CountDownLatch(if (holdResponses) 1 else 0)
    private val episodesGate = CountDownLatch(if (holdEpisodeResponses) 1 else 0)
    private val singleEpisodeGate = CountDownLatch(if (holdSingleEpisodeResponses) 1 else 0)
    private val running = AtomicBoolean(true)
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val workers = CopyOnWriteArrayList<Thread>()
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val baseUrl = "http://127.0.0.1:${server.localPort}"
    private val acceptThread = Thread({
        while (running.get()) {
            val socket = try { server.accept() } catch (_: SocketException) { break }
            sockets += socket
            val worker = Thread({
                try { socket.use(::respond) } catch (_: Exception) { /* Cancellation closes requests. */ }
                finally { sockets -= socket }
            }, "held-versions-response").apply { isDaemon = true }
            workers += worker
            worker.start()
        }
    }, "held-versions-accept").apply { isDaemon = true; start() }

    fun release() {
        releasePrograms()
        mediaResponseReleased.set(true)
        mediaGate.countDown()
        responseReleased.set(true)
        gate.countDown()
        releaseEpisodes()
        releaseSingleEpisode()
    }

    fun releasePrograms() {
        programsResponseReleased.set(true)
        programsGate.countDown()
    }

    fun releaseSingleEpisode() {
        singleEpisodeGate.countDown()
    }

    fun releaseEpisodes() {
        episodesResponseReleased.set(true)
        episodesGate.countDown()
    }

    override fun close() {
        release()
        running.set(false)
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        acceptThread.join(1_000L)
        workers.forEach { it.join(1_000L) }
    }

    private fun respond(socket: Socket) {
        socket.soTimeout = 5_000
        val reader = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8)
        val request = reader.readLine().orEmpty()
        var contentLength = 0
        while (true) {
            val header = reader.readLine().orEmpty()
            if (header.isBlank()) break
            if (header.substringBefore(':').equals("Content-Length", ignoreCase = true)) {
                contentLength = header.substringAfter(':').trim().toInt()
            }
        }
        require(contentLength in 0..16_384)
        // The fixture's progress JSON is ASCII; drain the entire PUT body before answering.
        val requestBody = CharArray(contentLength)
        var consumed = 0
        while (consumed < contentLength) {
            val read = reader.read(requestBody, consumed, contentLength - consumed)
            require(read > 0) { "Truncated fixture request" }
            consumed += read
        }
        val target = request.split(' ').getOrNull(1).orEmpty()
        requestedTargets += target
        val path = target.substringBefore('?')
        requestedPaths += path
        if (path.endsWith("/programs")) {
            programsWaitingRequests.incrementAndGet()
            programsEntered.complete(Unit)
            try { programsGate.await() } finally { programsWaitingRequests.decrementAndGet() }
        }
        if (path.startsWith("/v1/media/") && '/' !in path.removePrefix("/v1/media/")) {
            mediaRequests.incrementAndGet()
            mediaWaitingRequests.incrementAndGet()
            mediaEntered.complete(Unit)
            try { mediaGate.await() } finally { mediaWaitingRequests.decrementAndGet() }
        }
        if (path.endsWith("/versions")) {
            versionsRequests.incrementAndGet()
            waitingRequests.incrementAndGet()
            entered.complete(Unit)
            try {
                gate.await()
            } finally {
                waitingRequests.decrementAndGet()
            }
        }
        if (path.endsWith("/episodes")) {
            episodesRequests.incrementAndGet()
            episodesWaitingRequests.incrementAndGet()
            episodesEntered.complete(Unit)
            try {
                episodesGate.await()
            } finally {
                episodesWaitingRequests.decrementAndGet()
            }
        }
        if (path.startsWith("/v1/media/") && path.contains("/episodes/")) {
            singleEpisodeEntered.complete(Unit)
            singleEpisodeGate.await()
        }
        val body = when {
            path.endsWith("/versions") -> versionsBody
            path.endsWith("/episodes") -> episodesBody
            path == "/v1/media" -> mediaPageBody
            path == "/v1/catalog" -> catalogBody
            path.startsWith("/v1/progress/") -> progressBodies[
                URLDecoder.decode(path.substringAfterLast('/'), StandardCharsets.UTF_8.name())] ?: EMPTY_BODY
            path.startsWith("/v1/media/") && path.contains("/episodes/") ->
                singleEpisodeBodies[path] ?: EMPTY_BODY
            path.startsWith("/v1/media/") -> mediaBodies[
                URLDecoder.decode(path.substringAfterLast('/'), StandardCharsets.UTF_8.name())] ?: EMPTY_BODY
            else -> EMPTY_BODY
        }.toByteArray(StandardCharsets.UTF_8)
        val status = when {
            path.endsWith("/episodes") -> episodesStatusCode
            path.endsWith("/versions") -> versionsStatusCode
            else -> 200
        }
        val head = "HTTP/1.1 $status ${if (status == 200) "OK" else "Unavailable"}\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply { write(head.toByteArray(StandardCharsets.UTF_8)); write(body); flush() }
    }

    private companion object {
        const val EMPTY_BODY = """{"items":[],"total":0,"catalog_generation":1,"generated_at":1,"sections":[]}"""
    }
}
