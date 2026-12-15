package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.mediaPresentation
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.HttpException
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogSeriesVersionsTransportTest {
    @Test
    fun versionsUseServerIdentityAndPreservePlayableLocalProviderBindings() = runBlocking {
        val access = VersionsAccountAccess()
        val client = client(access)
        val versions = client.remoteSeriesVersions(selected(), includeLocked = false)

        assertEquals(listOf("/v1/media/1:series:lost/versions"), access.paths)
        assertEquals(listOf("include_locked=false"), access.queries)
        val version = versions.single()
        assertEquals("42:series:lost-hd", version.id)
        assertEquals(42L, version.providerId)
        assertEquals("lost-hd", version.remoteId)
        assertEquals(ContentType.SERIES, version.type)
        assertEquals("1:series:lost-hd", version.metadata[CatalogServerProviderClient.METADATA_SERVER_ID])
        assertEquals("HD source", version.metadata[CatalogServerProviderClient.METADATA_SERVER_PROVIDER_NAME])
        assertEquals("Lost", version.mediaPresentation().canonicalTitle)
    }

    @Test
    fun accountSwitchCannotFetchVersionsUnderThePreviousAccount() = runBlocking {
        val access = VersionsAccountAccess()
        val client = client(access)
        access.active = OTHER_ACCOUNT

        val failure = runCatching { client.remoteSeriesVersions(selected()) }.exceptionOrNull()

        assertTrue(failure is StaleAccountGenerationException)
        assertTrue(access.paths.isEmpty())
    }

    @Test
    fun oldBackendNotFoundRetainsHttpStatusForTheRepositoryCompatibilityRead() = runBlocking {
        val access = VersionsAccountAccess(status = 404)

        val failure = runCatching { client(access).remoteSeriesVersions(selected()) }.exceptionOrNull()

        assertTrue(failure is HttpException)
        assertEquals(404, (failure as HttpException).statusCode)
        assertEquals(1, access.paths.size)
    }

    @Test
    fun missingItemsIsAnActionableFailureRatherThanAnEmptyVersionsResult() = runBlocking {
        val access = VersionsAccountAccess(body = "{}")

        val failure = runCatching { client(access).remoteSeriesVersions(selected()) }.exceptionOrNull()

        assertTrue(failure is ProviderException)
        assertTrue(requireNotNull(failure).message.orEmpty().contains("items"))
    }

    private fun selected() = MediaEntry(
        id = "42:series:lost", providerId = 42L, remoteId = "lost", type = ContentType.SERIES,
        name = "Lost", metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "1:series:lost"),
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
              {"id":"1:series:lost","provider_id":1,"remote_id":"lost","type":"SERIES","name":"Lost"},
              {"id":"2:series:lost-hd","provider_id":2,"remote_id":"lost-hd","type":"SERIES","name":"Lost",
               "metadata":{"openiptv:server_provider_name":"Foreign source must not reuse local bindings"}},
              {"id":"1:series:lost-hd","provider_id":1,"remote_id":"lost-hd","type":"SERIES","name":"Lost",
               "metadata":{"openiptv:server_provider_name":"HD source"},
               "presentation":{"display_title":"Lost","canonical_title":"Lost","year":2004}},
              {"id":"1:movie:lost","provider_id":1,"remote_id":"lost","type":"MOVIE","name":"Lost"},
              {"id":"1:series:hidden","provider_id":1,"remote_id":"hidden","type":"SERIES","name":"Lost","hidden":true},
              {"id":"1:series:locked","provider_id":1,"remote_id":"locked","type":"SERIES","name":"Lost","locked":true}
            ]
        }""",
    ) : AccountCatalogAccess {
        var active = ACCOUNT
        val paths = mutableListOf<String>()
        val queries = mutableListOf<String>()
        override fun isTrustedCatalogBase(catalogBaseUrl: String) = catalogBaseUrl == "https://catalog.example.test"
        override fun activeNamespace(catalogBaseUrl: String): String = active
        override fun isActive(namespace: String) = namespace == active
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
            assertEquals(ACCOUNT, expectedNamespace)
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
        private const val OTHER_ACCOUNT = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    }
}
