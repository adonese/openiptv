package dev.mohamed.openiptv.data

import android.content.ContextWrapper
import com.sun.net.httpserver.HttpServer
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.EpisodeExternalMetadataKeys
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.stableMediaId
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The episode metadata warm-up reads the catalog server's stored collection. Only a user Refresh
 * and the failed-playback repair (`seriesDetails(forceRefresh = true)`) send `refresh=true`, which
 * makes the server re-read the IPTV provider. Either read replaces the local cached list.
 */
class SeriesEpisodeReadTest {
    @get:Rule val temporary = TemporaryFolder()

    private val requests = CopyOnWriteArrayList<String>()
    private lateinit var server: HttpServer

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange ->
            try {
                val uri = exchange.requestURI
                requests += uri.path + (uri.rawQuery?.let { "?$it" } ?: "")
                val body = when (uri.path) {
                    "/v1/media/$SERVER_ID/episodes" -> EPISODES
                    "/v1/media/$SERVER_ID" -> ROOT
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
    fun theWarmUpReadReplacesTheCacheFromTheServersStoredCollection(): Unit = runBlocking {
        assertEquals("Details and the warm-up read the stored collection by default",
            SeriesEpisodeRead.SERVER_COLLECTION, SeriesEpisodeRead.of(forceRefresh = false))
        var cached: SeriesDetails? = null

        val returned = client().readSeriesDetails(selected, SeriesEpisodeRead.SERVER_COLLECTION) { cached = it; it }

        assertEquals("/v1/media/$SERVER_ID/episodes", requests.first())
        assertTrue("No request asks the server to re-read the provider: $requests", requests.none { "refresh" in it })
        val episode = requireNotNull(cached).seasons.getValue(1).single()
        assertEquals("A storm cuts the island off.", episode.plot)
        assertEquals("tmdb", episode.metadata[EpisodeExternalMetadataKeys.SOURCE])
        assertEquals("The Keeper's Daughter", episode.metadata[EpisodeExternalMetadataKeys.TITLE])
        assertTrue(episode.hasExternalMetadata())
        assertSame(cached, returned)
    }

    @Test
    fun playbackRepairStillAsksTheServerToRereadTheProvider(): Unit = runBlocking {
        // IptvRepository.refreshEpisodePlayback reads seriesDetails(seriesId, forceRefresh = true).
        val repair = SeriesEpisodeRead.of(forceRefresh = true)
        assertEquals(SeriesEpisodeRead.PROVIDER_REFRESH, repair)
        var cached: SeriesDetails? = null

        client().readSeriesDetails(selected, repair) { cached = it; it }

        assertEquals("/v1/media/$SERVER_ID/episodes?refresh=true", requests.first())
        assertEquals("The repaired list replaces the cache too",
            listOf("${PROFILE_ID}:episode:501"), requireNotNull(cached).seasons.getValue(1).map { it.id })
    }

    private val selected = MediaEntry(
        id = stableMediaId(PROFILE_ID, ContentType.SERIES, "77"),
        providerId = PROFILE_ID,
        remoteId = "77",
        type = ContentType.SERIES,
        name = "Island",
        metadata = mapOf(
            CatalogServerProviderClient.METADATA_SERVER_ID to SERVER_ID,
            CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to "9",
        ),
    )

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
        const val SERVER_ID = "9:series:77"
        const val ROOT = """{"id": "$SERVER_ID", "provider_id": 9, "remote_id": "77", "type": "series", "name": "Island"}"""
        const val EPISODES = """{"items": [{
            "id": "9:episode:501", "season_number": 1, "episode_number": 1, "name": "S01E01",
            "plot": "A storm cuts the island off.",
            "external_title": "The Keeper's Daughter", "air_date": "2021-03-21",
            "external_metadata": {"source": "tmdb", "language": "en-US",
              "fields": [{"field": "plot", "language": "en-US"}, {"field": "external_title"}]}
        }]}"""
    }
}
