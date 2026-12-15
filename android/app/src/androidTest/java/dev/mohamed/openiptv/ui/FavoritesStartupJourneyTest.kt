package dev.mohamed.openiptv.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.data.StartupScreenPreference
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the real cold ViewModel, saved SQLite rows and optional HTTP programme enrichment. */
@RunWith(AndroidJUnit4::class)
class FavoritesStartupJourneyTest {
    @get:Rule val compose = createComposeRule()

    @Test fun coldFavoritesPublishesCardsBeforeHeldProgrammeResponse() = checkStartup(changeProvider = false)
    @Test fun providerChangeRejectsTheHeldPreviousFavoritesProgrammeResponse() = checkStartup(changeProvider = true)

    private fun checkStartup(changeProvider: Boolean) = runBlocking {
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
        val providers = mutableListOf<Long>()
        lateinit var viewModel: AppViewModel
        var contentMounted = false
        HeldFavoritesProgramsServer().use { server ->
            try {
                val entries = withContext(Dispatchers.IO) {
                    val provider = repository.saveProvider(
                        ProviderProfile(name = "Saved favorites startup", type = ProviderType.CATALOG_SERVER,
                            serverUrl = server.baseUrl), ProviderSecrets(), syncImmediately = false,
                    ).providerId.also(providers::add)
                    val live = MediaEntry(
                        id = "$provider:live:saved-channel", providerId = provider, remoteId = "saved-channel",
                        type = ContentType.LIVE, name = "Saved startup channel", streamUrl = "${server.baseUrl}/live.ts",
                        metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "910117:live:saved-channel"),
                    )
                    val movie = MediaEntry(
                        id = "$provider:movie:saved-movie", providerId = provider, remoteId = "saved-movie",
                        type = ContentType.MOVIE, name = "Saved startup movie",
                    )
                    repository.database.replaceCatalog(provider, emptyList(), listOf(live, movie))
                    listOf(live, movie).forEach { entry ->
                        repository.database.toggleFavorite(entry.id,
                            personalizationNamespace = repository.personalizationBoundary.value.namespace)
                    }
                    repository.settings.update { it.copy(previewMode = PreviewMode.OFF,
                        startupPreference = StartupScreenPreference.FAVORITES, lastSelectedProviderId = provider) }
                    listOf(live, movie)
                }
                val replacement = if (changeProvider) withContext(Dispatchers.IO) {
                    val provider = repository.saveProvider(
                        ProviderProfile(name = "Other saved favorites", type = ProviderType.M3U,
                            playlistUrl = "${server.baseUrl}/unused.m3u"), ProviderSecrets(), syncImmediately = false,
                    ).providerId.also(providers::add)
                    MediaEntry(id = "$provider:movie:other-saved", providerId = provider, remoteId = "other-saved",
                        type = ContentType.MOVIE, name = "Other saved movie").also { entry ->
                        repository.database.replaceCatalog(provider, emptyList(), listOf(entry))
                        repository.database.toggleFavorite(entry.id,
                            personalizationNamespace = repository.personalizationBoundary.value.namespace)
                    }
                } else null
                instrumentation.runOnMainSync {
                    viewModel = AppViewModel(app).also { store.put("favorites-startup", it) }
                }
                compose.setContent {
                    if (mounted.value) OpenIptvApp(
                        viewModel = viewModel, inPictureInPicture = false, enterPictureInPicture = {},
                        openCurrentExternally = { false }, deviceClassOverride = AppDeviceClass.Television,
                    )
                }
                contentMounted = true
                assertTrue("Favorites must request its optional current programme", server.programStarted.await(15, TimeUnit.SECONDS))
                val saved = withTimeout(3_000) {
                    viewModel.state.first { state ->
                        state.route == AppRoute.Favorites && !state.busy &&
                            state.homeRows.flatMap(HomeRow::items).map(MediaEntry::id).containsAll(entries.map(MediaEntry::id))
                    }
                }
                assertEquals("The programme response must still be held when saved rows publish", 1L, server.releasePrograms.count)
                assertTrue(saved.homePrograms.isEmpty())
                compose.waitUntil(3_000) {
                    compose.onAllNodesWithText(entries.first().name).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(entries.first().name).assertIsDisplayed()

                if (replacement == null) {
                    server.releasePrograms.countDown()
                    val enriched = withTimeout(10_000) {
                        viewModel.state.first { state ->
                            state.homePrograms[entries.first().id]?.any { it.title == PROGRAM_TITLE } == true
                        }
                    }
                    assertFalse(enriched.busy)
                    assertEquals(entries.map(MediaEntry::id), enriched.homeRows.flatMap(HomeRow::items).map(MediaEntry::id))
                } else {
                    compose.runOnIdle { viewModel.selectProvider(replacement.providerId) }
                    withTimeout(5_000) {
                        viewModel.state.first { state -> !state.busy && state.selectedProviderId == replacement.providerId &&
                            state.homeRows.flatMap(HomeRow::items).map(MediaEntry::id) == listOf(replacement.id) }
                    }
                    compose.waitUntil(3_000) {
                        compose.onAllNodesWithText(replacement.name).fetchSemanticsNodes().isNotEmpty()
                    }
                    compose.onNodeWithText(replacement.name).assertIsDisplayed()
                    server.releasePrograms.countDown()
                    withTimeout(5_000) { server.responseFinished.await() }
                    compose.waitForIdle()
                    val current = viewModel.state.value
                    assertEquals(replacement.providerId, current.selectedProviderId)
                    assertEquals(listOf(replacement.id), current.homeRows.flatMap(HomeRow::items).map(MediaEntry::id))
                    assertTrue("Stale schedules must not enter the newly selected provider", current.homePrograms.isEmpty())
                }
            } finally {
                server.releasePrograms.countDown()
                if (contentMounted) {
                    compose.runOnIdle { mounted.value = false }
                    compose.waitForIdle()
                }
                instrumentation.runOnMainSync { store.clear() }
                withContext(Dispatchers.IO) { providers.forEach { repository.deleteProvider(it) } }
                repository.settings.update { originalSettings }
            }
        }
    }

    private companion object { const val PROGRAM_TITLE = "Saved channel programme" }
}

private class HeldFavoritesProgramsServer : AutoCloseable {
    val programStarted = CountDownLatch(1)
    val releasePrograms = CountDownLatch(1)
    val responseFinished = CompletableDeferred<Unit>()
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val workers = CopyOnWriteArrayList<Thread>()
    val baseUrl = "http://127.0.0.1:${server.localPort}"
    private val acceptThread = thread(isDaemon = true, name = "favorites-startup-accept") {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: SocketException) { break }
            sockets += socket
            workers += thread(isDaemon = true, name = "favorites-startup-response") {
                try { socket.use(::respond) } catch (_: java.io.IOException) { /* Cancellation closes old provider requests. */ }
                finally { sockets -= socket }
            }
        }
    }

    private fun respond(socket: Socket) {
        socket.soTimeout = 5_000
        val reader = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8)
        val request = reader.readLine() ?: return
        while (!reader.readLine().isNullOrEmpty()) { }
        val path = URI(request.split(' ')[1]).path
        val programme = path.endsWith("/programs")
        val body = when {
            programme -> {
                programStarted.countDown()
                check(releasePrograms.await(30, TimeUnit.SECONDS)) { "Programme fixture was not released" }
                val now = System.currentTimeMillis()
                JSONObject().put("items", JSONArray().put(JSONObject()
                    .put("id", "saved-programme").put("title", "Saved channel programme")
                    .put("start_at", now - 60_000L).put("end_at", now + 1_800_000L))).toString()
            }
            path == "/v1/status" -> """{"provider":{"id":910117,"name":"Favorites fixture"},"counts":{"LIVE":1,"MOVIE":1}}"""
            path == "/v1/catalog" -> """{"catalog_generation":1,"categories":[],"media":{"items":[],"total":0}}"""
            else -> """{"items":[],"total":0,"catalog_generation":1,"generated_at":1,"sections":[]}"""
        }.toByteArray(StandardCharsets.UTF_8)
        try {
            socket.getOutputStream().apply {
                write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8))
                write(body)
                flush()
            }
        } finally {
            if (programme) responseFinished.complete(Unit)
        }
    }

    override fun close() {
        releasePrograms.countDown()
        server.close()
        sockets.forEach { runCatching { it.close() } }
        acceptThread.join(1_000)
        workers.forEach { it.join(1_000) }
    }
}
