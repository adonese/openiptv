package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_SIZE_BYTES
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_VIDEO_HEIGHT
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_VIDEO_WIDTH
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StalkerProviderClientTest {
    @Test
    fun fetchCatalogLoadsVodPastTwentiethPage() = runBlocking {
        LocalStalkerPortal(pageCount = 21, includeTotalItems = true).use { server ->
            val catalog = client(server).fetchCatalog()
            val movies = catalog.media.filter { it.type == ContentType.MOVIE }

            assertEquals(21, movies.size)
            assertTrue(movies.any { it.name == "Movie Page 21" })
            assertEquals("1920", movies.first().metadata[MEDIA_TECHNICAL_VIDEO_WIDTH])
            assertEquals("1080", movies.first().metadata[MEDIA_TECHNICAL_VIDEO_HEIGHT])
            assertEquals("1500000000", movies.first().metadata[MEDIA_TECHNICAL_SIZE_BYTES])
        }
    }

    @Test
    fun fetchCatalogContinuesVodUntilEmptyPageWhenTotalItemsMissing() = runBlocking {
        LocalStalkerPortal(pageCount = 3, includeTotalItems = false).use { server ->
            val catalog = client(server).fetchCatalog()
            val movies = catalog.media.filter { it.type == ContentType.MOVIE }

            assertEquals(listOf("Movie Page 1", "Movie Page 2", "Movie Page 3"), movies.map { it.name })
        }
    }

    @Test
    fun optionalFailuresAreMarkedNonAuthoritative() = runBlocking {
        LocalStalkerPortal(
            pageCount = 1,
            includeTotalItems = true,
            failVod = true,
            failEpg = true,
        ).use { server ->
            val catalog = client(server).fetchCatalog()

            assertTrue(ContentType.MOVIE in catalog.preserveMediaTypes)
            assertFalse(catalog.epgProgramsAuthoritative)
            assertTrue(catalog.media.any { it.type == ContentType.LIVE })
        }
    }

    @Test
    fun repositoryKeepsCachedVodAndGuideWhenOptionalPortalCallsFail() = runBlocking {
        LocalStalkerPortal(
            pageCount = 1,
            includeTotalItems = true,
            failVod = true,
            failEpg = true,
        ).use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val providerId = repository.saveProvider(
                profile = ProviderProfile(
                    name = "Stalker preserve ${UUID.randomUUID()}",
                    type = ProviderType.STALKER,
                    serverUrl = server.baseUrl,
                    macAddress = "00:1A:79:00:00:01",
                    enabled = false,
                ),
                secrets = ProviderSecrets(),
                syncImmediately = false,
            ).providerId
            val oldMovie = MediaEntry(
                id = "$providerId:movie:cached",
                providerId = providerId,
                remoteId = "cached",
                type = ContentType.MOVIE,
                name = "Cached Movie",
            )
            val now = System.currentTimeMillis()
            val oldProgram = Program(
                id = "$providerId:program:cached",
                providerId = providerId,
                channelId = "cached-channel",
                title = "Cached Programme",
                startAt = now - 60 * 60_000L,
                endAt = now + 60 * 60_000L,
            )
            try {
                repository.database.replaceCatalog(providerId, emptyList(), listOf(oldMovie))
                repository.database.replacePrograms(providerId, listOf(oldProgram))

                repository.syncProvider(providerId)

                assertEquals(
                    listOf("Cached Movie"),
                    repository.database.queryMedia(
                        ContentType.MOVIE,
                        LibraryFilter(providerId = providerId),
                        limit = 10,
                    ).map(MediaEntry::name),
                )
                assertEquals(
                    listOf("Cached Programme"),
                    repository.database.programsForChannel(
                        providerId,
                        "cached-channel",
                        now - 2 * 60 * 60_000L,
                        now + 2 * 60 * 60_000L,
                    )
                        .map(Program::title),
                )
            } finally {
                repository.deleteProvider(providerId)
            }
        }
    }

    private fun client(server: LocalStalkerPortal): StalkerProviderClient =
        StalkerProviderClient(
            profile = ProviderProfile(
                id = 42L,
                name = "Local Stalker",
                type = ProviderType.STALKER,
                serverUrl = server.baseUrl,
                macAddress = "00:1A:79:00:00:01",
            ),
            secrets = ProviderSecrets(),
            http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
        )
}

private class LocalStalkerPortal(
    private val pageCount: Int,
    private val includeTotalItems: Boolean,
    private val failVod: Boolean = false,
    private val failEpg: Boolean = false,
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "local-stalker-portal")
    val baseUrl: String = "http://127.0.0.1:${server.localPort}"

    init {
        thread.start()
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
        val params = queryParams(target)
        val type = params["type"].orEmpty()
        val action = params["action"].orEmpty()
        val page = params["p"]?.toIntOrNull() ?: 1
        val body = when {
            type == "stb" && action == "handshake" -> """{"js":{"token":"local-token"}}"""
            type == "stb" && action == "get_profile" -> """{"js":{"id":"profile"}}"""
            type == "itv" && action == "get_genres" -> """{"js":[{"id":"live","title":"Live"}]}"""
            type == "itv" && action == "get_all_channels" ->
                """{"js":[{"id":"live-1","name":"Local Live","tv_genre_id":"live","cmd":"$baseUrl/live.m3u8"}]}"""
            type == "itv" && action == "get_epg_info" && failEpg -> "not-json"
            type == "itv" && action == "get_epg_info" -> """{"js":[]}"""
            type == "vod" && action == "get_categories" -> """{"js":[{"id":"movies","title":"Movies"}]}"""
            type == "vod" && action == "get_ordered_list" && failVod -> "not-json"
            type == "vod" && action == "get_ordered_list" -> vodPage(page)
            else -> """{"js":[]}"""
        }
        writeResponse(socket, body)
    }

    private fun queryParams(target: String): Map<String, String> =
        URI.create("http://127.0.0.1$target")
            .rawQuery
            .orEmpty()
            .split('&')
            .mapNotNull { part ->
                val index = part.indexOf('=')
                if (index <= 0) null else part.substring(0, index) to part.substring(index + 1)
            }
            .toMap()

    private fun vodPage(page: Int): String {
        if (page !in 1..pageCount) return """{"js":{"data":[]}}"""
        val total = if (includeTotalItems) ""","total_items":$pageCount""" else ""
        return """
            {
              "js": {
                "data": [
                  {
                    "id": "vod-$page",
                    "name": "Movie Page $page",
                    "category_id": "movies",
                    "cmd": "$baseUrl/movie-$page.mp4",
                    "video_width": 1920,
                    "video_height": 1080,
                    "size_bytes": 1500000000
                  }
                ]$total
              }
            }
        """.trimIndent()
    }

    private fun writeResponse(socket: Socket, responseBody: String) {
        val body = responseBody.toByteArray(Charsets.UTF_8)
        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n" +
                "\r\n"
            ).toByteArray(Charsets.UTF_8)
        val output = socket.getOutputStream()
        output.write(headers)
        output.write(body)
        output.flush()
    }
}
