package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.HttpException
import dev.mohamed.openiptv.ui.burnedInSubtitleWarning
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The catalog lists a film's copies best first on the series versions endpoint (2026-11-06). */
@RunWith(AndroidJUnit4::class)
class CatalogMovieVersionsTransportTest {
    @Test
    fun movieVersionsKeepTheCatalogsOrderAndItsBurnedInHint() = runBlocking {
        val access = VersionsAccountAccess()
        val versions = client(access).remoteSeriesVersions(selected(), includeLocked = false)

        assertEquals(listOf("/v1/media/1:movie:sil-gr/versions"), access.paths)
        assertEquals(listOf("include_locked=false"), access.queries)
        // Best first as served: 4K, then the clean HD copy, then the Albanian one; never a
        // series row, another server provider's copy, a hidden or a locked one.
        assertEquals(listOf("42:movie:sil-4k", "42:movie:sil-nf", "42:movie:sil-al"), versions.map(MediaEntry::id))
        assertTrue(versions.all { it.type == ContentType.MOVIE && it.providerId == 42L })
        assertEquals("1:movie:sil-4k", versions.first().metadata[CatalogServerProviderClient.METADATA_SERVER_ID])
        assertNull(versions.first().burnedInSubtitleWarning())
        assertEquals("Likely Albanian subtitles burned in", versions.last().burnedInSubtitleWarning())
    }

    @Test
    fun anOlderCatalogsRefusalKeepsItsStatusForTheRepository() = runBlocking {
        for (status in listOf(400, 404, 405)) {
            val access = VersionsAccountAccess(status = status)
            val failure = runCatching { client(access).remoteSeriesVersions(selected()) }.exceptionOrNull()
            assertTrue("status $status", failure is HttpException)
            assertEquals(status, (failure as HttpException).statusCode)
        }
    }

    @Test
    fun liveChannelsNeverAskForVersions() = runBlocking {
        val access = VersionsAccountAccess()
        val failure = runCatching {
            client(access).remoteSeriesVersions(selected().copy(id = "42:live:bbc", remoteId = "bbc", type = ContentType.LIVE))
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(access.paths.isEmpty())
    }

    private fun selected() = MediaEntry(
        id = "42:movie:sil-gr", providerId = 42L, remoteId = "sil-gr", type = ContentType.MOVIE,
        name = "GR - Son-In-Law (2026)", metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "1:movie:sil-gr"),
    )

    private fun client(access: VersionsAccountAccess) = CatalogServerProviderClient(
        profile = ProviderProfile(
            id = 42L, ownerNamespace = ACCOUNT, name = "Catalog", type = ProviderType.CATALOG_SERVER,
            serverUrl = "https://catalog.example.test",
        ),
        secrets = ProviderSecrets(),
        http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
        accountCatalogAccess = access,
    )

    private class VersionsAccountAccess(
        private val status: Int = 200,
        private val body: String = """{
            "items":[
              {"id":"1:movie:sil-4k","provider_id":1,"remote_id":"sil-4k","type":"MOVIE","name":"4K-NF - Son-in-Law (2026)"},
              {"id":"1:series:sil","provider_id":1,"remote_id":"sil","type":"SERIES","name":"Son-in-Law"},
              {"id":"2:movie:sil-other","provider_id":2,"remote_id":"sil-other","type":"MOVIE","name":"EN - Son-in-Law (2026)"},
              {"id":"1:movie:sil-nf","provider_id":1,"remote_id":"sil-nf","type":"MOVIE","name":"NF - Son-in-Law (2026)"},
              {"id":"1:movie:sil-hidden","provider_id":1,"remote_id":"sil-hidden","type":"MOVIE","name":"SC - Son-in-Law (2026)","hidden":true},
              {"id":"1:movie:sil-locked","provider_id":1,"remote_id":"sil-locked","type":"MOVIE","name":"PT - O Genro 2026","locked":true},
              {"id":"1:movie:sil-al","provider_id":1,"remote_id":"sil-al","type":"MOVIE","name":"AL - Son-In-Law (2026)",
               "presentation":{"display_title":"Son-In-Law","canonical_title":"Son-In-Law","year":2026,
                 "subtitle_hint":{"burned_in":"LIKELY","languages":["sq"],"provenance":"provider_market_sample"}}}
            ]
        }""",
    ) : AccountCatalogAccess {
        val paths = mutableListOf<String>()
        val queries = mutableListOf<String>()
        override fun isTrustedCatalogBase(catalogBaseUrl: String) = catalogBaseUrl == "https://catalog.example.test"
        override fun activeNamespace(catalogBaseUrl: String): String = ACCOUNT
        override fun isActive(namespace: String) = namespace == ACCOUNT
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
            val uri = URI(url)
            paths += uri.path
            queries += uri.query.orEmpty()
            if (status != 200) throw AccountCatalogHttpException(status, retryable = false)
            return AccountCatalogResponse(ACCOUNT, body)
        }
        override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse =
            error("Version discovery must not send account writes")
    }

    companion object {
        private const val ACCOUNT = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}
