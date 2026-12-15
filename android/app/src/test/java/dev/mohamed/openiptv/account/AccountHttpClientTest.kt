package dev.mohamed.openiptv.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountHttpClientTest {
    @Test
    fun formRequestIsEncodedAndDiagnosticsRemainRedacted() {
        val transport = RecordingAccountTransport { HttpResult(200, "{}") }
        val client = AccountHttpClient(transport)

        client.postForm(
            "https://identity.example.test/token",
            linkedMapOf("grant_type" to "refresh_token", "refresh_token" to "secret + value"),
        )

        val request = transport.requests.single()
        assertEquals("POST", request.method)
        assertEquals(
            "grant_type=refresh_token&refresh_token=secret+%2B+value",
            request.body,
        )
        assertFalse(request.toString().contains("secret"))
        assertTrue(request.toString().contains("<redacted>"))
    }

    @Test
    fun rejectsNonHttpsTargetsAndHeaderInjectionBeforeTransport() {
        val transport = RecordingAccountTransport { HttpResult(200, "{}") }
        val client = AccountHttpClient(transport)

        assertThrows(IllegalArgumentException::class.java) {
            client.get("http://identity.example.test/jwks")
        }
        assertThrows(IllegalArgumentException::class.java) {
            client.get("https://identity.example.test/jwks", "token\r\nInjected: yes")
        }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun conditionalGetForwardsOnlyBoundedSafeHeaders() {
        val transport = RecordingAccountTransport { HttpResult(304, "") }
        val client = AccountHttpClient(transport)

        client.get(
            url = "https://identity.example.test/v1/me/home?limit=12",
            bearer = "account-token",
            headers = linkedMapOf(
                "If-None-Match" to "\"home-17\"",
                "X-Request-ID" to "home-request-17",
            ),
        )

        assertEquals(
            linkedMapOf(
                "If-None-Match" to "\"home-17\"",
                "X-Request-ID" to "home-request-17",
            ),
            transport.requests.single().headers,
        )
        assertThrows(IllegalArgumentException::class.java) {
            client.get(
                "https://identity.example.test/v1/me/home",
                headers = mapOf("Authorization" to "another-token"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            client.get(
                "https://identity.example.test/v1/me/home",
                headers = mapOf("If-None-Match" to "\"home-17\"\r\nInjected: yes"),
            )
        }
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun convertsTransportErrorsToCredentialSafeFailure() {
        val client = AccountHttpClient(AccountHttpTransport { throw java.io.IOException("secret") })

        val failure = assertThrows(AccountHttpTransportException::class.java) {
            client.get("https://identity.example.test/jwks")
        }

        assertFalse(failure.toString().contains("secret"))
        assertEquals(null, failure.cause)
    }
}
