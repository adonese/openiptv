package dev.mohamed.openiptv.account

import dev.mohamed.openiptv.domain.ContentType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AccountSearchClientTest {
    private class Access : AccountCatalogAccess {
        val calls = mutableListOf<Triple<String, String, String>>()
        var response = AccountCatalogResponse("owner", "{}")
        var fail404 = false
        override fun activeNamespace(catalogBaseUrl: String) = "owner"
        override fun isActive(namespace: String) = namespace == "owner"
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
            assertEquals("owner", expectedNamespace)
            calls += Triple("GET", url, "")
            if (fail404) throw AccountCatalogHttpException(404, false)
            return response
        }
        override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse {
            assertEquals("owner", expectedNamespace)
            calls += Triple(method, url, body)
            return AccountCatalogResponse("owner", "", 204)
        }
    }

    @Test fun readsDoNotRecordAndHistoryRemovalUsesOriginalType() = runTest {
        val access = Access()
        access.response = AccountCatalogResponse("owner", """{"query":"match","suggestions":[{"query":"Match title","media_id":"id","title":"Match title","type":"LIVE"}],"recent_searches":[{"query":"old title","type":"MOVIE","searched_at":"2026-10-31T00:00:00Z"}]}""")
        val client = AccountSearchClient(access, "https://catalog.example", "owner")
        val found = client.suggestions(" match ", ContentType.LIVE)
        assertEquals("Match title", found.suggestions.single().query)
        assertEquals(1, access.calls.size)
        assertEquals("GET", access.calls.single().first)
        assertTrue(access.calls.single().second.endsWith("?q=+match+&limit=8&type=LIVE"))
        client.record("submitted", null)
        client.remove(found.recentSearches.single())
        assertTrue(access.calls.last().second.endsWith("?q=old+title&type=MOVIE"))
        client.remove(null)
        assertTrue(access.calls.last().second.endsWith("/history"))
        assertFalse(access.calls.any { "profile" in it.second || "profile" in it.third })
    }

    @Test fun olderServer404ReturnsEmptyOptionalSuggestions() = runTest {
        val access = Access().apply { fail404 = true }
        assertEquals(SearchAssistance(), AccountSearchClient(access, "https://catalog.example", "owner").suggestions("", null))
        assertEquals(1, access.calls.size)
    }
}
