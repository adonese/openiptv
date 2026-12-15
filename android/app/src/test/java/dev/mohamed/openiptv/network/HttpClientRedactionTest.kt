package dev.mohamed.openiptv.network

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpClientRedactionTest {
    @Test
    fun redactsApiKeysEmbyAuthorizationAndJsonSecrets() {
        val raw = """
            HTTP 401 for https://jellyfin.example.test/Videos/1/stream?api_key=secret&access_token=token
            X-Emby-Authorization: MediaBrowser Client="Open IPTV", Token="abc"
            Authorization: Bearer secret-token
            {"password":"hunter2","accessToken":"abc","mac":"00:11:22:33:44:55"}
        """.trimIndent()

        assertEquals(
            """
                HTTP 401 for https://jellyfin.example.test/Videos/1/stream?api_key=<redacted>&access_token=<redacted>
                X-Emby-Authorization: <redacted>
                Authorization: <redacted>
                {"password":"<redacted>","accessToken":"<redacted>","mac":"<redacted>"}
            """.trimIndent(),
            HttpClient.redact(raw),
        )
    }

    @Test
    fun redactsEveryQueryValueEvenWhenTheParameterNameIsUnknown() {
        val redacted = HttpClient.redact(
            "https://media.example.test/watch?opaque=secret-value&quality=1080p#fragment",
        )

        assertEquals(
            "https://media.example.test/watch?opaque=<redacted>&quality=<redacted>#fragment",
            redacted,
        )
    }

    @Test
    fun httpErrorMessageContainsOnlyStatusMethodAndOrigin() {
        val request = Request.Builder()
            .url("https://user:password@media.example.test:8443/private/token-value?opaque=secret-value")
            .header("Authorization", "Bearer secret-token")
            .build()

        val message = HttpClient.httpErrorMessage(401, request)

        assertEquals("HTTP 401 for GET https://media.example.test:8443", message)
        listOf("user", "password", "private", "token-value", "opaque", "secret-value", "Authorization")
            .forEach { sensitiveValue -> assertFalse(message.contains(sensitiveValue)) }
    }

    @Test
    fun httpFailureDoesNotCopyResponseBodyIntoException() {
        val request = Request.Builder()
            .url("https://media.example.test/private/token-value?opaque=secret-value")
            .build()
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(403)
            .message("Forbidden")
            .body("{\"password\":\"body-secret\",\"token\":\"response-token\"}".toResponseBody())
            .build()

        val failure = httpFailure(response)

        assertEquals(403, failure.statusCode)
        assertEquals(null, failure.errorCode)
        assertEquals("HTTP 403 for GET https://media.example.test", failure.message)
        listOf("body-secret", "response-token", "private", "token-value", "secret-value")
            .forEach { sensitiveValue -> assertFalse(failure.message.orEmpty().contains(sensitiveValue)) }
    }

    @Test
    fun httpFailureRetainsOnlyWhitelistedMachineCode() {
        val request = Request.Builder().url("https://media.example.test/v1/media").build()
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(409)
            .message("Conflict")
            .body(
                """{"code":"stale_cursor","error":"secret response detail","token":"response-token"}"""
                    .toResponseBody(),
            )
            .build()

        val failure = httpFailure(response)

        assertEquals("stale_cursor", failure.errorCode)
        assertEquals("HTTP 409 for GET https://media.example.test", failure.message)
        assertFalse(failure.message.orEmpty().contains("secret response detail"))
        assertFalse(failure.message.orEmpty().contains("response-token"))
    }

    @Test
    fun transportFailureRetainsTypeButNotRawMessage() {
        val failure = IllegalStateException(
            "server replied with {\"password\":\"secret\"} at /private/token-value",
        ).let { credentialSafeFailure(it, "GET https://media.example.test") }

        assertEquals("IllegalStateException", failure.failureType)
        assertEquals(
            "GET https://media.example.test failed (IllegalStateException)",
            failure.message,
        )
        assertTrue(failure.cause == null)
        assertFalse(failure.message.orEmpty().contains("secret"))
        assertFalse(failure.message.orEmpty().contains("token-value"))
    }
}
