package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogHiddenChannelClientTest {
    @Test
    fun accountHiddenChannelPageKeepsTombstonesAndCursorInsideTrustedBoundary() = runBlocking {
        val access = HiddenChannelAccess()
        val client = CatalogServerProviderClient(
            profile = ProviderProfile(
                id = 42L,
                name = "Catalog",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
                ownerNamespace = ACCOUNT_NAMESPACE,
            ),
            secrets = ProviderSecrets(),
            http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            accountCatalogAccess = access,
        )

        val page = client.hiddenChannelPreferences(
            expectedNamespace = ACCOUNT_NAMESPACE,
            cursor = "cursor-page-1",
            limit = 25,
        )

        assertTrue(access.url.startsWith("https://catalog.example.test/v1/me/hidden-channels?"))
        assertTrue("limit=25" in access.url)
        assertTrue("cursor=cursor-page-1" in access.url)
        assertEquals(ACCOUNT_NAMESPACE, access.expectedNamespace)
        assertEquals("cursor-page-2", page.nextCursor)
        assertEquals("1:LIVE:news", page.items.single().serverMediaId)
        assertFalse(page.items.single().hidden)
        assertEquals("unhide-news-2", page.items.single().eventId)
        assertEquals(1_787_961_600_000L, page.items.single().changedAt)
    }

    private class HiddenChannelAccess : AccountCatalogAccess {
        var url = ""
        var expectedNamespace: String? = null

        override fun activeNamespace(catalogBaseUrl: String): String = ACCOUNT_NAMESPACE

        override fun isActive(namespace: String): Boolean = namespace == ACCOUNT_NAMESPACE

        override suspend fun get(
            url: String,
            expectedNamespace: String?,
            headers: Map<String, String>,
        ): AccountCatalogResponse {
            this.url = url
            this.expectedNamespace = expectedNamespace
            return AccountCatalogResponse(
                namespace = ACCOUNT_NAMESPACE,
                body = """
                    {
                      "items": [{
                        "media_id": "1:LIVE:news",
                        "hidden": false,
                        "changed_at": "2026-08-29T00:00:00.000Z",
                        "event_id": "unhide-news-2",
                        "updated_at": "2026-08-29T00:00:01.000Z",
                        "revision": 2
                      }],
                      "next_cursor": "cursor-page-2"
                    }
                """.trimIndent(),
            )
        }

        override suspend fun sendJson(
            url: String,
            method: String,
            body: String,
            expectedNamespace: String?,
        ): AccountCatalogResponse = error("No mutation expected")
    }

    private companion object {
        const val ACCOUNT_NAMESPACE = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
    }
}
