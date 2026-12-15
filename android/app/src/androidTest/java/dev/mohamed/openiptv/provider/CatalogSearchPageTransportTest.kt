package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.HttpException
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogSearchPageTransportTest {
    @Test
    fun firstPageReturnsServerRelevanceWithoutFollowingTheContinuation() = runBlocking {
        val access = SearchAccountAccess()

        val page = client(access).remoteSearchPage("alien")

        assertEquals(1, access.requests.size)
        val request = access.requests.single()
        assertEquals("/v1/media", request.path)
        assertEquals("50", request.queryParameters()["limit"])
        assertEquals("alien", request.queryParameters()["q"])
        assertFalse(request.queryParameters().containsKey("type"))
        assertFalse(request.queryParameters().containsKey("cursor"))
        assertEquals(listOf("z-first", "a-second"), page.items.map(MediaEntry::remoteId))
        assertEquals(listOf("42:movie:z-first", "42:series:a-second"), page.items.map(MediaEntry::id))
        assertTrue(page.items.all { it.providerId == 42L })
        assertEquals("ranked-page-2", page.nextCursor)
        assertEquals(17L, page.catalogGeneration)
    }

    @Test
    fun continuationPreservesQueryVisibilityGenerationAndOpaqueCursor() = runBlocking {
        val access = SearchAccountAccess { AccountCatalogResponse(ACCOUNT, """{
            "items":[{"id":"1:movie:third","provider_id":1,"remote_id":"third","type":"MOVIE","name":"Third"}],
            "next_cursor":"","catalog_generation":17
        }""") }
        val cursor = "page/2+rank=high"
        val query = "spider:---man & friends"

        val page = client(access).remoteSearchPage(
            query = query, cursor = cursor, pageSize = 25, includeLocked = false, includeStale = true,
        )

        assertEquals(
            mapOf(
                "q" to query, "cursor" to cursor, "limit" to "25",
                "include_locked" to "false", "include_stale" to "true", "sort" to "provider_order",
            ),
            access.requests.single().queryParameters(),
        )
        assertEquals(listOf("third"), page.items.map(MediaEntry::remoteId))
        assertEquals("", page.nextCursor)
        assertEquals(17L, page.catalogGeneration)
    }

    @Test
    fun blankOrNonpositiveRequestsAvoidTransportAndLargePagesKeepTheServerBound() = runBlocking {
        val access = SearchAccountAccess()
        val client = client(access)

        assertTrue(client.remoteSearchPage(" ").items.isEmpty())
        assertTrue(client.remoteSearchPage("alien", pageSize = 0).items.isEmpty())
        assertTrue(client.remoteSearchPage("alien", pageSize = -1).items.isEmpty())
        assertTrue(access.requests.isEmpty())

        client.remoteSearchPage("alien", pageSize = Int.MAX_VALUE)

        assertEquals("500", access.requests.single().queryParameters()["limit"])
    }

    @Test
    fun staleContinuationReachesTheCallerWithoutMixingInANewFirstPage() = runBlocking {
        val access = SearchAccountAccess {
            throw AccountCatalogHttpException(409, retryable = false, errorCode = "stale_cursor")
        }

        val failure = runCatching {
            client(access).remoteSearchPage("alien", cursor = "old-generation")
        }.exceptionOrNull()

        assertTrue(failure is HttpException)
        assertEquals(409, (failure as HttpException).statusCode)
        assertEquals("stale_cursor", failure.errorCode)
        assertEquals(1, access.requests.size)
        assertEquals("old-generation", access.requests.single().queryParameters()["cursor"])
    }

    @Test
    fun accountSwitchRejectsPendingPageAndSubsequentRequests() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val access = SearchAccountAccess {
            release.await()
            AccountCatalogResponse(ACCOUNT, FIRST_PAGE)
        }
        val client = client(access)
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { client.remoteSearchPage("alien") }.exceptionOrNull()
        }
        assertEquals(1, access.requests.size)

        access.active = OTHER_ACCOUNT
        release.complete(Unit)

        assertTrue(withTimeout(2_000L) { request.await() } is StaleAccountGenerationException)
        assertTrue(
            runCatching { client.remoteSearchPage("alien", cursor = "ranked-page-2") }
                .exceptionOrNull() is StaleAccountGenerationException,
        )
        assertEquals(1, access.requests.size)
    }

    @Test
    fun cancellingSearchPageClosesTheActiveResponse() = runBlocking {
        StalledProviderServer().use { server ->
            val client = CatalogServerProviderClient(
                profile = ProviderProfile(
                    id = 42L, name = "Search cancellation", type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                secrets = ProviderSecrets(username = "fixture", password = "fixture"),
                http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            )
            val published = AtomicBoolean(false)
            val request = launch(Dispatchers.IO) {
                client.remoteSearchPage("alien")
                published.set(true)
            }
            try {
                assertTrue("Search should start its request", server.responseStarted.await(5, TimeUnit.SECONDS))
                request.cancel()
                withTimeout(2_000L) { request.join() }
                assertFalse("Cancelled search must not publish a page", published.get())
                assertTrue("Cancellation must close the response", server.connectionClosed.await(2, TimeUnit.SECONDS))
            } finally {
                request.cancel()
            }
        }
    }

    private fun client(access: SearchAccountAccess) = CatalogServerProviderClient(
        profile = ProviderProfile(
            id = 42L, ownerNamespace = ACCOUNT, name = "Search catalog", type = ProviderType.CATALOG_SERVER,
            serverUrl = "https://catalog.example.test",
        ),
        secrets = ProviderSecrets(),
        http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
        accountCatalogAccess = access,
    )

    private class SearchAccountAccess(
        private val read: suspend (URI) -> AccountCatalogResponse = { AccountCatalogResponse(ACCOUNT, FIRST_PAGE) },
    ) : AccountCatalogAccess {
        var active = ACCOUNT
        val requests = mutableListOf<URI>()
        override fun isTrustedCatalogBase(catalogBaseUrl: String) = catalogBaseUrl == "https://catalog.example.test"
        override fun activeNamespace(catalogBaseUrl: String) = active
        override fun isActive(namespace: String) = namespace == active
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
            assertEquals(ACCOUNT, expectedNamespace)
            val uri = URI(url)
            requests += uri
            return read(uri)
        }
        override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse =
            error("Search must not write account state")
    }

    private fun URI.queryParameters() = rawQuery.orEmpty().split('&').associate { parameter ->
        URLDecoder.decode(parameter.substringBefore('='), "UTF-8") to
            URLDecoder.decode(parameter.substringAfter('=', ""), "UTF-8")
    }

    companion object {
        private const val ACCOUNT = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val OTHER_ACCOUNT = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val FIRST_PAGE = """{
            "items":[
                {"id":"1:movie:z-first","provider_id":1,"remote_id":"z-first","type":"MOVIE","name":"Z first"},
                {"id":"1:series:a-second","provider_id":1,"remote_id":"a-second","type":"SERIES","name":"A second"}
            ],
            "next_cursor":"ranked-page-2","catalog_generation":17
        }"""
    }
}
