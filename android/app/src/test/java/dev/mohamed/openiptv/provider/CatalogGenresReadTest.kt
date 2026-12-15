package dev.mohamed.openiptv.provider

import android.content.ContextWrapper
import com.sun.net.httpserver.HttpServer
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaGenre
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.SortMode
import dev.mohamed.openiptv.network.HttpClient
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The catalog's genre browse (`GET /v1/genres`, `GET /v1/media?genre=`) as the TV genre rail reads it. */
class CatalogGenresReadTest {
    @get:Rule val temporary = TemporaryFolder()

    private val requests = CopyOnWriteArrayList<String>()
    private var genresBody: String? = GENRES
    private lateinit var server: HttpServer

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange ->
            try {
                val uri = exchange.requestURI
                requests += uri.path + (uri.rawQuery?.let { "?$it" } ?: "")
                val body = when (uri.path) {
                    "/v1/genres" -> genresBody
                    "/v1/media" -> MEDIA
                    else -> null
                }
                val bytes = (body ?: "{}").toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(if (body == null) 404 else 200, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            } finally {
                exchange.close()
            }
        }
        server.start()
    }

    @After
    fun stopServer() = server.stop(0)

    @Test
    fun genresKeepTheCatalogsOrderWithoutEmptyOrRepeatedOnes() {
        assertEquals(
            listOf(MediaGenre("drama", "Drama", 5123), MediaGenre("science_fiction", "science_fiction", 12)),
            parseCatalogGenres(JSONObject(GENRES)),
        )
        assertEquals(emptyList<MediaGenre>(), parseCatalogGenres(JSONObject("{}")))
    }

    @Test
    fun genresAreReadForTheTabsType(): Unit = runBlocking {
        val genres = client().mediaGenres(ContentType.SERIES, includeLocked = false)

        assertEquals(listOf("drama", "science_fiction"), genres?.map(MediaGenre::id))
        val request = requests.single()
        assertTrue(request, request.startsWith("/v1/genres?"))
        assertTrue(request, "type=SERIES" in request)
        assertTrue(request, "include_locked=false" in request)
    }

    @Test
    fun aCatalogWithoutGenresHasNoRail(): Unit = runBlocking {
        genresBody = null

        assertNull(client().mediaGenres(ContentType.MOVIE, includeLocked = true))
    }

    @Test
    fun aGenrePageAsksForThatGenreAndCarriesItsCursor(): Unit = runBlocking {
        val page = client().genreMediaPage(
            type = ContentType.MOVIE,
            genre = "science_fiction",
            cursor = "page-2",
            pageSize = 60,
            includeLocked = true,
            sort = SortMode.NEWEST,
        )

        assertEquals(listOf("arrival"), page.items.map { it.remoteId })
        assertEquals("page-3", page.nextCursor)
        val request = requests.single()
        assertTrue(request, request.startsWith("/v1/media?"))
        listOf("type=MOVIE", "genre=science_fiction", "cursor=page-2", "limit=60", "sort=newest", "include_locked=true")
            .forEach { assertTrue("$it in $request", it in request) }
    }

    private fun client() = CatalogServerProviderClient(
        profile = ProviderProfile(
            id = PROFILE_ID,
            name = "Catalog",
            type = ProviderType.CATALOG_SERVER,
            serverUrl = "http://127.0.0.1:${server.address.port}",
        ),
        secrets = ProviderSecrets(accessToken = "read-token"),
        http = HttpClient(CacheContext(temporary.newFolder())),
    )

    private class CacheContext(private val directory: File) : ContextWrapper(null) {
        override fun getCacheDir(): File = directory
    }

    private companion object {
        const val PROFILE_ID = 4L
        const val GENRES = """{"items": [
            {"id": "drama", "name": "Drama", "count": 5123},
            {"id": "western", "name": "Western", "count": 0},
            {"id": "", "name": "Nameless", "count": 3},
            {"id": "drama", "name": "Drama again", "count": 9},
            {"id": "science_fiction", "count": 12}
        ]}"""
        const val MEDIA = """{"items": [
            {"id": "9:movie:arrival", "provider_id": 9, "remote_id": "arrival", "type": "movie", "name": "Arrival",
             "genre": "Drama / Sci-Fi", "genres": ["science_fiction", "drama"]}
        ], "next_cursor": "page-3"}"""
    }
}
