package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_SIZE_BYTES
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_VIDEO_HEIGHT
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_VIDEO_WIDTH
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.ProviderRequestScope
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JellyfinProviderClientTest {
    @Test
    fun streamingSyncPagesMediaAndGuideWhileUpdatingCategoriesInPlace() = runBlocking {
        LocalJellyfinPagingServer().use { server ->
            val client = JellyfinProviderClient(
                profile = ProviderProfile(
                    id = 42L,
                    name = "Local Jellyfin",
                    type = ProviderType.JELLYFIN,
                    serverUrl = server.baseUrl,
                ),
                initialSecrets = ProviderSecrets(
                    accessToken = "local-token",
                    userId = "local-user",
                ),
                http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
                epgOffsetMinutes = 0,
            )
            val categoryWrites = mutableListOf<Category>()
            val mediaWrites = mutableListOf<MediaEntry>()
            val programWrites = mutableListOf<Program>()
            val writeEvents = mutableListOf<String>()

            client.syncCatalog(
                replaceCatalog = { writeCatalog ->
                    writeCatalog(
                        { category ->
                            categoryWrites += category
                            writeEvents += "category:${category.type}:${category.remoteId}:${category.locked}"
                        },
                        { entry ->
                            mediaWrites += entry
                            writeEvents += "media:${entry.remoteId}"
                        },
                    )
                },
                replacePrograms = { writePrograms -> writePrograms(programWrites::add) },
                progress = { _, _, _ -> },
            )

            assertTrue(client.preferIncomingWatchState)
            assertEquals(7, mediaWrites.size)
            assertEquals(3, programWrites.size)
            assertEquals(listOf(0), server.startIndexes("/LiveTv/Channels"))
            assertEquals(listOf(0, 2, 4), server.startIndexes("/Users/local-user/Items"))
            assertEquals(listOf(0, 2), server.startIndexes("/LiveTv/Programs"))
            assertTrue(server.requestedLimits().all { it == 250 })

            val movieDramaWrites = categoryWrites.filter {
                it.type == ContentType.MOVIE && it.name == "Drama"
            }
            assertEquals(listOf(false, true), movieDramaWrites.map(Category::locked))
            val firstDramaCategory = writeEvents.indexOfFirst {
                it.startsWith("category:${ContentType.MOVIE}:") && it.endsWith(":false")
            }
            val firstDramaMovie = writeEvents.indexOf("media:movie-1")
            val lockedDramaCategory = writeEvents.indexOfFirst {
                it.startsWith("category:${ContentType.MOVIE}:") && it.endsWith(":true")
            }
            val lockedDramaMovie = writeEvents.indexOf("media:movie-2")
            assertTrue(firstDramaCategory in 0 until firstDramaMovie)
            assertTrue(lockedDramaCategory in 0 until lockedDramaMovie)
            assertEquals(
                listOf(
                    ContentType.LIVE,
                    ContentType.LIVE,
                    ContentType.MOVIE,
                    ContentType.SERIES,
                    ContentType.MOVIE,
                    ContentType.SERIES,
                ),
                categoryWrites.distinctBy { it.type to it.remoteId }.map(Category::type),
            )
            assertEquals(1_800_000L, mediaWrites.single { it.remoteId == "movie-1" }.resumePositionMs)
            val technicalMovie = mediaWrites.single { it.remoteId == "movie-1" }
            assertEquals("1920", technicalMovie.metadata[MEDIA_TECHNICAL_VIDEO_WIDTH])
            assertEquals("1080", technicalMovie.metadata[MEDIA_TECHNICAL_VIDEO_HEIGHT])
            assertEquals("1500000000", technicalMovie.metadata[MEDIA_TECHNICAL_SIZE_BYTES])
        }
    }

    @Test
    fun streamingSyncPropagatesRequestScopeCancellationBetweenItems() = runBlocking {
        LocalJellyfinPagingServer().use { server ->
            val scope = ProviderRequestScope(providerId = 42L, operationId = "jellyfin-cancellation-test")
            val http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext)
            val client = JellyfinProviderClient(
                profile = ProviderProfile(
                    id = 42L,
                    name = "Local Jellyfin",
                    type = ProviderType.JELLYFIN,
                    serverUrl = server.baseUrl,
                ),
                initialSecrets = ProviderSecrets(accessToken = "local-token", userId = "local-user"),
                http = http,
                epgOffsetMinutes = 0,
                requestScope = scope,
            )
            var mediaWrites = 0
            var cancelled = false
            try {
                client.syncCatalog(
                    replaceCatalog = { writeCatalog ->
                        writeCatalog(
                            { _ -> },
                            { _ ->
                                mediaWrites++
                                http.cancelRequests(scope)
                            },
                        )
                    },
                    replacePrograms = { writePrograms -> writePrograms { _ -> } },
                    progress = { _, _, _ -> },
                )
            } catch (_: CancellationException) {
                cancelled = true
            } finally {
                http.releaseScope(scope)
            }

            assertTrue(cancelled)
            assertEquals(1, mediaWrites)
            assertTrue(server.startIndexes("/Users/local-user/Items").isEmpty())
            assertTrue(server.startIndexes("/LiveTv/Programs").isEmpty())
        }
    }

    @Test
    fun streamingSyncPropagatesProgramSinkFailureUnchanged() = runBlocking {
        LocalJellyfinPagingServer().use { server ->
            val client = JellyfinProviderClient(
                profile = ProviderProfile(
                    id = 42L,
                    name = "Local Jellyfin",
                    type = ProviderType.JELLYFIN,
                    serverUrl = server.baseUrl,
                ),
                initialSecrets = ProviderSecrets(accessToken = "local-token", userId = "local-user"),
                http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
                epgOffsetMinutes = 0,
            )
            val sentinel = IllegalStateException("program staging failed")
            var propagated: Exception? = null

            try {
                client.syncCatalog(
                    replaceCatalog = { writeCatalog -> writeCatalog({ _ -> }, { _ -> }) },
                    replacePrograms = { writePrograms ->
                        writePrograms { throw sentinel }
                    },
                    progress = { _, _, _ -> },
                )
            } catch (error: Exception) {
                propagated = error
            }

            assertSame(sentinel, propagated)
        }
    }
}

private class LocalJellyfinPagingServer : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "local-jellyfin-paging-server")
    private val requests = mutableListOf<Pair<String, Map<String, String>>>()
    val baseUrl: String = "http://127.0.0.1:${server.localPort}"

    private val live = listOf(
        JSONObject()
            .put("Id", "live-1")
            .put("Name", "Local News")
            .put("Type", "TvChannel")
            .put("Genres", JSONArray().put("News")),
        JSONObject()
            .put("Id", "live-2")
            .put("Name", "Local Sports")
            .put("Type", "TvChannel")
            .put("Genres", JSONArray().put("Sports")),
    )
    private val library = listOf(
        libraryItem("movie-1", "Drama One", "Movie", "Drama", resumeTicks = 18_000_000_000L),
        libraryItem("movie-2", "XXX Drama", "Movie", "Drama"),
        libraryItem("series-1", "Drama Series", "Series", "Drama"),
        libraryItem("movie-3", "Comedy Movie", "Movie", "Comedy"),
        libraryItem("series-2", "Science Series", "Series", "Science Fiction"),
    )
    private val programs = listOf(
        program("program-1", "Morning News", "2026-08-02T08:00:00.000Z", "2026-08-02T09:00:00.000Z"),
        program("program-2", "Midday News", "2026-08-02T12:00:00.000Z", "2026-08-02T13:00:00.000Z"),
        program("program-3", "Evening News", "2026-08-02T18:00:00.000Z", "2026-08-02T19:00:00.000Z"),
    )

    init {
        thread.start()
    }

    fun startIndexes(path: String): List<Int> = synchronized(requests) {
        requests.filter { it.first == path }.map { it.second["StartIndex"]?.toIntOrNull() ?: -1 }
    }

    fun requestedLimits(): List<Int> = synchronized(requests) {
        requests.mapNotNull { it.second["Limit"]?.toIntOrNull() }
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        runCatching { thread.join(1_000L) }
    }

    private fun serve() {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                return
            }
            runCatching { socket.use(::respond) }
        }
    }

    private fun respond(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val requestLine = reader.readLine().orEmpty()
        while (reader.readLine()?.isNotBlank() == true) Unit
        val target = requestLine.split(' ').getOrNull(1).orEmpty()
        val uri = URI.create("http://127.0.0.1$target")
        val query = queryParameters(uri)
        synchronized(requests) { requests += uri.path to query }
        val allItems = when (uri.path) {
            "/LiveTv/Channels" -> live
            "/Users/local-user/Items" -> library
            "/LiveTv/Programs" -> programs
            else -> emptyList()
        }
        val start = query["StartIndex"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val page = allItems.drop(start).take(SERVER_PAGE_CAP)
        val response = JSONObject()
            .put("Items", JSONArray(page))
            .put("TotalRecordCount", allItems.size)
        writeResponse(socket, response.toString())
    }

    private fun queryParameters(uri: URI): Map<String, String> = uri.rawQuery
        .orEmpty()
        .split('&')
        .mapNotNull { part ->
            val separator = part.indexOf('=')
            if (separator <= 0) return@mapNotNull null
            URLDecoder.decode(part.substring(0, separator), StandardCharsets.UTF_8.name()) to
                URLDecoder.decode(part.substring(separator + 1), StandardCharsets.UTF_8.name())
        }
        .toMap()

    private fun writeResponse(socket: Socket, responseBody: String) {
        val body = responseBody.toByteArray(Charsets.UTF_8)
        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n" +
                "\r\n"
            ).toByteArray(Charsets.UTF_8)
        socket.getOutputStream().run {
            write(headers)
            write(body)
            flush()
        }
    }

    private companion object {
        const val SERVER_PAGE_CAP = 2

        fun libraryItem(
            id: String,
            name: String,
            type: String,
            genre: String,
            resumeTicks: Long = 0L,
        ): JSONObject = JSONObject()
            .put("Id", id)
            .put("Name", name)
            .put("Type", type)
            .put("Genres", JSONArray().put(genre))
            .put("UserData", JSONObject().put("PlaybackPositionTicks", resumeTicks))
            .apply {
                if (id == "movie-1") {
                    put(
                        "MediaSources",
                        JSONArray().put(
                            JSONObject()
                                .put("Size", 1_500_000_000L)
                                .put(
                                    "MediaStreams",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("Type", "Video")
                                            .put("Width", 1_920)
                                            .put("Height", 1_080),
                                    ),
                                ),
                        ),
                    )
                }
            }

        fun program(id: String, name: String, start: String, end: String): JSONObject = JSONObject()
            .put("Id", id)
            .put("ChannelId", "live-1")
            .put("Name", name)
            .put("StartDate", start)
            .put("EndDate", end)
    }
}
