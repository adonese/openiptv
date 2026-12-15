package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_FRAME_RATE_FPS
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_SIZE_BYTES
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_VIDEO_HEIGHT
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_VIDEO_WIDTH
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.technicalInfoCompactLabel
import dev.mohamed.openiptv.domain.videoQualityDetailLabel
import dev.mohamed.openiptv.network.HttpClient
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class XtreamProviderClientTest {
    @Test
    fun fetchCatalogKeepsVodPosterAndBackdropArtwork() = runBlocking {
        LocalXtreamArtworkServer().use { server ->
            val client = client(server)
            val catalog = client.fetchCatalog { _, _, _ -> }
            val movie = catalog.media.single { it.type == ContentType.MOVIE }
            val series = catalog.media.single { it.type == ContentType.SERIES }
            val episode = client.seriesDetails(series).seasons.getValue(1).single()
            val playback = client.resolvePlayback(movie)

            assertEquals("Xtream Poster Backdrop Movie", movie.name)
            assertEquals("https://image.tmdb.org/t/p/w780/movie-poster.jpg", movie.logoUrl)
            assertEquals("https://image.tmdb.org/t/p/w780/movie-backdrop.jpg", movie.backdropUrl)
            assertEquals("", movie.streamUrl)
            assertEquals("3840", movie.metadata[MEDIA_TECHNICAL_VIDEO_WIDTH])
            assertEquals("2160", movie.metadata[MEDIA_TECHNICAL_VIDEO_HEIGHT])
            assertEquals("8250000000", movie.metadata[MEDIA_TECHNICAL_SIZE_BYTES])
            assertEquals("23.976", movie.metadata[MEDIA_TECHNICAL_FRAME_RATE_FPS])
            assertEquals("Up to 4K UHD", series.videoQualityDetailLabel())
            assertEquals("30.0", series.metadata[MEDIA_TECHNICAL_FRAME_RATE_FPS])
            assertEquals("FHD · 29.97 fps · 1.5 GB", episode.technicalInfoCompactLabel())
            assertTrue(playback.uri.endsWith("/movie/demo/secret/501.mp4"))
        }
    }

    @Test
    fun catchupCapabilityResolvesAFiniteArchiveAndNeverLabelsItLive() = runBlocking {
        LocalXtreamArtworkServer().use { server ->
            val client = client(server)
            val entry = MediaEntry(
                id = "42:live:7",
                providerId = 42L,
                remoteId = "7",
                type = ContentType.LIVE,
                name = "News",
                hasCatchup = true,
            )
            val program = Program(
                id = "programme-7",
                providerId = 42L,
                channelId = "news",
                title = "Bulletin",
                startAt = 0L,
                endAt = 30 * 60_000L,
            )

            assertTrue(client.supportsProgramArchivePlayback(entry, program))
            val playback = client.resolvePlayback(entry, program)
            assertTrue(playback.uri.contains("/timeshift/demo/secret/30/"))
            assertEquals(false, playback.isLive)
        }
    }

    @Test
    fun streamingSyncPropagatesProgramSinkFailureUnchanged() = runBlocking {
        val guide = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <programme channel="local-news" start="20260802010000 +0000" stop="20260802020000 +0000">
                <title>Local bulletin</title>
              </programme>
            </tv>
        """.trimIndent()
        LocalXtreamArtworkServer(guideBody = guide).use { server ->
            val sentinel = IllegalStateException("program staging failed")
            var propagated: Exception? = null

            try {
                client(server).syncCatalog(
                    replaceCatalog = { writeCatalog -> writeCatalog({ _ -> }, { _ -> }) },
                    replacePrograms = { writePrograms -> writePrograms { throw sentinel } },
                    progress = { _, _, _ -> },
                )
            } catch (error: Exception) {
                propagated = error
            }

            assertSame(sentinel, propagated)
        }
    }

    @Test
    fun streamingSyncKeepsPublishedGuideWhenSourceParsingFails() = runBlocking {
        val malformedGuide = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <programme channel="local-news" start="20260802010000 +0000" stop="20260802020000 +0000">
                <title>Partially loaded bulletin</title>
              </programme>
              <programme
        """.trimIndent()
        LocalXtreamArtworkServer(guideBody = malformedGuide).use { server ->
            val cached = Program(
                id = "cached-program",
                providerId = 42L,
                channelId = "local-news",
                title = "Cached bulletin",
                startAt = 0L,
                endAt = 60_000L,
            )
            var published = listOf(cached)
            var stagedCount = 0
            val phases = mutableListOf<String>()

            client(server).syncCatalog(
                replaceCatalog = { writeCatalog -> writeCatalog({ _ -> }, { _ -> }) },
                replacePrograms = { writePrograms ->
                    val staged = mutableListOf<Program>()
                    writePrograms { program ->
                        staged += program
                        stagedCount++
                    }
                    published = staged
                },
                progress = { phase, _, _ -> phases += phase },
            )

            assertEquals(1, stagedCount)
            assertEquals(listOf(cached), published)
            assertTrue(phases.any { it.startsWith("Guide skipped:") })
        }
    }

    private fun client(server: LocalXtreamArtworkServer): XtreamProviderClient =
        XtreamProviderClient(
            profile = ProviderProfile(
                id = 42L,
                name = "Local Xtream",
                type = ProviderType.XTREAM,
                serverUrl = server.baseUrl,
            ),
            secrets = ProviderSecrets(username = "demo", password = "secret"),
            http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            epgOffsetMinutes = 0,
        )
}

private class LocalXtreamArtworkServer(
    private val guideBody: String = """<?xml version="1.0" encoding="UTF-8"?><tv></tv>""",
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "local-xtream-artwork-server")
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
        val uri = URI.create("http://127.0.0.1$target")
        if (uri.path == "/xmltv.php") {
            writeResponse(socket, guideBody, "application/xml; charset=utf-8")
            return
        }
        val action = queryParams(uri)["action"].orEmpty()
        val body = when (action) {
            "" -> """
                {
                  "user_info": {"auth": 1, "status": "Active"},
                  "server_info": {"timezone": "UTC"}
                }
            """.trimIndent()
            "get_live_categories" -> "[]"
            "get_vod_categories" -> """[{"category_id":"101","category_name":"Movies"}]"""
            "get_series_categories" -> """[{"category_id":"201","category_name":"Series"}]"""
            "get_live_streams" -> "[]"
            "get_vod_streams" -> """
                [
                  {
                    "stream_id": "501",
                    "name": "Xtream Poster Backdrop Movie",
                    "category_id": "101",
                    "container_extension": "mp4",
                    "video_width": 3840,
                    "video_height": 2160,
                    "video_fps": "24000/1001",
                    "size_bytes": 8250000000,
                    "cover_big": "/movie-poster.jpg",
                    "backdrop_path": ["/movie-backdrop.jpg"]
                  }
                ]
            """.trimIndent()
            "get_series" -> """
                [
                  {
                    "series_id": "601",
                    "name": "Xtream Aggregate Series",
                    "category_id": "201",
                    "video_width": 3840,
                    "video_height": 2160,
                    "frame_rate_fps": 30
                  }
                ]
            """.trimIndent()
            "get_series_info" -> """
                {
                  "episodes": {
                    "1": [
                      {
                        "id": "701",
                        "episode_num": 1,
                        "title": "Measured metadata episode",
                        "container_extension": "mp4",
                        "info": {
                          "video": {
                            "width": 1920,
                            "height": 1080,
                            "avg_frame_rate": "30000/1001"
                          },
                          "size_bytes": 1500000000
                        }
                      }
                    ]
                  }
                }
            """.trimIndent()
            else -> "[]"
        }
        writeResponse(socket, body, "application/json; charset=utf-8")
    }

    private fun queryParams(uri: URI): Map<String, String> =
        uri.rawQuery
            .orEmpty()
            .split('&')
            .mapNotNull { part ->
                val index = part.indexOf('=')
                if (index <= 0) null else part.substring(0, index) to part.substring(index + 1)
            }
            .toMap()

    private fun writeResponse(socket: Socket, responseBody: String, contentType: String) {
        val body = responseBody.toByteArray(Charsets.UTF_8)
        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $contentType\r\n" +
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
