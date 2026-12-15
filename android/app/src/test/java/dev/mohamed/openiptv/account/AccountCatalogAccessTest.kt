package dev.mohamed.openiptv.account

import dev.mohamed.openiptv.data.PersonalizationScope
import dev.mohamed.openiptv.sync.PersonalizationSyncWorker
import dev.mohamed.openiptv.sync.ProgressSyncWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.test.runTest

class AccountCatalogAccessTest {
    @Test
    fun repeatedCatalogRejectionRetainsRefreshedCredentialForRecovery() = runTest {
        var savedToken = "initial"
        var refreshes = 0
        val requests = mutableListOf<String>()
        val token: suspend (Boolean, String?) -> String = { force, rejected ->
            if (force) {
                assertEquals("initial", rejected)
                refreshes++
                savedToken = "refreshed"
            }
            savedToken
        }
        val failed = requestWithAccountTokenRefresh(token) { bearer ->
            requests += bearer
            HttpResult(401, "")
        }
        assertEquals(401, failed.status)
        assertEquals(listOf("initial", "refreshed"), requests)
        assertEquals(1, refreshes)
        val recovered = requestWithAccountTokenRefresh(token) { bearer ->
            assertEquals("refreshed", bearer)
            HttpResult(200, "catalog")
        }
        assertEquals(200, recovered.status)
        assertEquals(1, refreshes)
    }

    @Test
    fun verificationOutageDoesNotRefreshTheCredential() = runTest {
        var requests = 0
        val response = requestWithAccountTokenRefresh(
            token = { force, rejected ->
                assertFalse(force)
                assertEquals(null, rejected)
                "saved"
            },
            execute = { requests++; HttpResult(503, "") },
        )
        assertEquals(503, response.status)
        assertEquals(1, requests)
    }

    @Test
    fun managedProviderSelectorIsPresentOnReadAndMutationRequests() = runTest {
        val seen = mutableListOf<Map<String, String>>()
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String) = "account"
            override fun isActive(namespace: String) = true
            override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
                seen += headers
                return AccountCatalogResponse("account", "{}")
            }
            override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse? = error("A selected mutation must carry its headers")
            override suspend fun sendJsonWithHeaders(url: String, method: String, body: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
                seen += headers
                return AccountCatalogResponse("account", "{}")
            }
        }.forManagedProvider(mapOf(MANAGED_PROVIDER_HEADER to "provider-one", "Authorization" to "must-not-forward"))
        access.get("https://catalog.example.test/v1/media", "account", mapOf("If-None-Match" to "etag"))
        access.sendJson("https://catalog.example.test/v1/me/sync", "POST", "{}", "account")
        assertEquals(mapOf("If-None-Match" to "etag", MANAGED_PROVIDER_HEADER to "provider-one"), seen[0])
        assertEquals(mapOf(MANAGED_PROVIDER_HEADER to "provider-one"), seen[1])
    }

    @Test
    fun namespaceIsStableOpaqueAndSeparatedByIssuerSubjectAndProfile() {
        val issuer = "https://identity.example.test/realms/openiptv"
        val subject = "private-keycloak-subject"
        val first = accountPersonalizationNamespace(issuer, subject)

        assertEquals(first, accountPersonalizationNamespace(issuer, subject))
        assertTrue(first.matches(Regex("acct-[0-9a-f]{48}")))
        assertFalse(first.contains(subject))
        assertNotEquals(first, accountPersonalizationNamespace(issuer, "another-subject"))
        assertNotEquals(
            first,
            accountPersonalizationNamespace("https://other.example.test/realms/openiptv", subject),
        )
        assertNotEquals(first, accountPersonalizationNamespace(issuer, subject, "kids"))
    }

    @Test
    fun durableWorkNamesAreAccountScopedWithoutRawSubject() {
        val namespace = accountPersonalizationNamespace(
            "https://identity.example.test/realms/openiptv",
            "private-keycloak-subject",
        )

        val personalization = PersonalizationSyncWorker.workName(PersonalizationScope(7L, namespace))
        val progress = ProgressSyncWorker.workName(7L, namespace)

        assertTrue(personalization.endsWith(namespace))
        assertTrue(progress.endsWith(namespace))
        assertFalse(personalization.contains("private-keycloak-subject"))
        assertFalse(progress.contains("private-keycloak-subject"))
        assertNotEquals(progress, ProgressSyncWorker.workName(7L, LEGACY_PERSONALIZATION_NAMESPACE))
    }
}
