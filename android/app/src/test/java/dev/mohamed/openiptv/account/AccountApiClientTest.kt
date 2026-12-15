package dev.mohamed.openiptv.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountApiClientTest {
    @Test
    fun adoptionMarksOnlyAnHttp201ResponseAsNewlyCreated() {
        val transport = RecordingAccountTransport {
            HttpResult(
                201,
                """
                    {"id":"4fb62b49-cd21-4990-8dc8-1b14533edb24","display_name":"Server",
                     "kind":"catalog_server","revision":1,
                     "configuration":{"endpoint":"https://catalog.example.test","username":"",
                     "password":"","extra":{}}}
                """.trimIndent(),
                headers = mapOf("etag" to listOf("\"1\"")),
            )
        }

        val result = AccountApiClient(testAuthConfig(), AccountHttpClient(transport)).createProvider(
            accessToken = "access-token",
            write = AccountProviderWrite(
                displayName = "Server",
                kind = "catalog_server",
                endpoint = "https://catalog.example.test",
                username = "",
                password = "",
                extra = emptyMap(),
            ),
            idempotencyKey = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        )

        assertTrue(result.newlyCreated)
        assertEquals(1L, result.provider.revision)
    }

    @Test
    fun adoptionUsesCanonicalUuidV4HeaderAndAcceptsIdempotentReplay() {
        val key = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val transport = RecordingAccountTransport { request ->
            assertEquals("POST", request.method)
            assertEquals("https://account.example.test/account/v1/providers", request.url)
            assertEquals(mapOf("Idempotency-Key" to key), request.headers)
            HttpResult(
                200,
                """
                    {"id":"4fb62b49-cd21-4990-8dc8-1b14533edb24","display_name":"Server",
                     "kind":"catalog_server","revision":2,
                     "configuration":{"endpoint":"https://catalog.example.test","username":"",
                     "password":"","extra":{"access_token":"secret"}}}
                """.trimIndent(),
                headers = mapOf("etag" to listOf("\"2\"")),
            )
        }
        val write = AccountProviderWrite(
            displayName = "Server",
            kind = "catalog_server",
            endpoint = "https://catalog.example.test",
            username = "",
            password = "",
            extra = mapOf("access_token" to "secret"),
        )

        val created = AccountApiClient(testAuthConfig(), AccountHttpClient(transport))
            .createProvider("access-token", write, key)

        assertEquals("4fb62b49-cd21-4990-8dc8-1b14533edb24", created.provider.id)
        assertEquals(2L, created.provider.revision)
        assertFalse(created.newlyCreated)
        assertThrows(IllegalArgumentException::class.java) {
            AccountApiClient(testAuthConfig(), AccountHttpClient(transport))
                .createProvider("access-token", write, "aaaaaaaa-aaaa-3aaa-8aaa-aaaaaaaaaaaa")
        }
    }

    @Test
    fun compensationDeletesOnlyExactCreatedRevision() {
        val id = "4fb62b49-cd21-4990-8dc8-1b14533edb24"
        val transport = RecordingAccountTransport { request ->
            assertEquals("DELETE", request.method)
            assertEquals("https://account.example.test/account/v1/providers/$id", request.url)
            assertEquals(mapOf("If-Match" to "\"2\""), request.headers)
            HttpResult(204, "")
        }

        AccountApiClient(testAuthConfig(), AccountHttpClient(transport))
            .deleteCreatedProvider("access-token", id, revision = 2L)

        assertEquals(1, transport.requests.size)
    }

    @Test
    fun fetchesAndParsesAuthenticatedBootstrap() {
        val transport = RecordingAccountTransport { request ->
            assertEquals(testAuthConfig().accountBootstrapEndpoint, request.url)
            assertEquals("access-token", request.bearer)
            HttpResult(
                200,
                """
                    {"sync_version":1,"account":{"subject":"subject","name":"Name"},
                     "providers":[],
                     "provider_setup_url":"https://account.example.test/account/portal/providers"}
                """.trimIndent(),
            )
        }

        val result = AccountApiClient(testAuthConfig(), AccountHttpClient(transport))
            .bootstrap("access-token")

        assertEquals("subject", result.accountSubject)
        assertEquals("Name", result.accountName)
    }

    @Test
    fun mapsUnauthorizedAndRetryableFailuresWithoutExposingBodies() {
        val unauthorized = AccountApiClient(
            testAuthConfig(),
            AccountHttpClient(RecordingAccountTransport { HttpResult(401, "token-secret") }),
        )
        assertThrows(AccountUnauthorized::class.java) { unauthorized.bootstrap("access-token") }

        val unavailable = AccountApiClient(
            testAuthConfig(),
            AccountHttpClient(RecordingAccountTransport { HttpResult(503, "backend-secret") }),
        )
        val failure = assertThrows(AccountApiException::class.java) {
            unavailable.bootstrap("access-token")
        }
        assertTrue(failure.retryable)
        assertFalse(failure.toString().contains("backend-secret"))
        assertFalse(failure.toString().contains("access-token"))
    }
}
