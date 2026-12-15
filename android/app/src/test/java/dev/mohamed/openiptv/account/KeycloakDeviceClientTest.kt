package dev.mohamed.openiptv.account

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class KeycloakDeviceClientTest {
    private val now = 1_800_000_000L

    @Test
    fun onlyDefinitiveRefreshRevocationRequiresDeletingTheSession() {
        val stored = TokenBundle(
            testAuthConfig().tvClientId, "access", "refresh", null, "Bearer", null, now + 300, null,
        )
        for ((response, revoked) in listOf(
            HttpResult(400, """{"error":"invalid_grant"}""") to true,
            HttpResult(400, """{"error":"invalid_request"}""") to false,
            HttpResult(401, """{"error":"invalid_grant"}""") to false,
            HttpResult(403, "upstream proxy denied the request") to false,
            HttpResult(503, "unavailable") to false,
            HttpResult(200, "malformed response") to false,
        )) {
            val client = KeycloakDeviceClient(testAuthConfig(), AccountHttpClient(RecordingAccountTransport { response }), nowEpochSeconds = { now })
            val failure = assertThrows(AuthException::class.java) { client.refresh(stored) }
            assertEquals("status=${response.status}", revoked, failure.requiresReauthentication)
            assertEquals(!revoked, failure.retryable)
        }
    }

    @Test
    fun requestsAndParsesRfc8628DeviceAuthorization() {
        val transport = RecordingAccountTransport {
            HttpResult(
                200,
                """
                    {"device_code":"private-device-code","user_code":"ABCD-EFGH",
                     "verification_uri":"https://identity.example.test/activate",
                     "verification_uri_complete":"https://identity.example.test/activate?user_code=ABCD-EFGH",
                     "expires_in":600,"interval":5}
                """.trimIndent(),
            )
        }
        val client = KeycloakDeviceClient(
            testAuthConfig(),
            AccountHttpClient(transport),
            nowEpochSeconds = { now },
        )

        val authorization = client.requestDeviceAuthorization()

        assertEquals("ABCD-EFGH", authorization.userCode)
        assertEquals(now + 600, authorization.expiresAtEpochSeconds)
        assertEquals(testAuthConfig().deviceAuthorizationEndpoint, transport.requests.single().url)
        assertTrue(transport.requests.single().body.orEmpty().contains("client_id=openiptv-tv"))
        assertFalse(authorization.toString().contains("private-device-code"))
        assertFalse(authorization.toString().contains("ABCD-EFGH"))
    }

    @Test
    fun mapsEveryRfc8628PollingCondition() {
        assertEquals(TokenPollResult.Pending, pollError("authorization_pending"))
        assertEquals(TokenPollResult.SlowDown, pollError("slow_down"))
        assertEquals(TokenPollResult.Denied, pollError("access_denied"))
        assertEquals(TokenPollResult.Expired, pollError("expired_token"))
        val transient = pollError("temporarily_unavailable") as TokenPollResult.Failed
        assertTrue(transient.retryable)
        val unknown = pollError("invalid_request") as TokenPollResult.Failed
        assertFalse(unknown.retryable)
    }

    @Test
    fun requestAndPollTransportFailuresKeepTheirDifferentContracts() {
        val transportSecret = "transport-secret"
        val client = KeycloakDeviceClient(
            testAuthConfig(),
            AccountHttpClient(
                AccountHttpTransport { throw java.io.IOException(transportSecret) },
            ),
            nowEpochSeconds = { now },
        )

        val requestFailure = assertThrows(AuthException::class.java) {
            client.requestDeviceAuthorization()
        }
        val pollFailure = client.poll("private-device-code") as TokenPollResult.Failed

        assertTrue(requestFailure.retryable)
        assertEquals("Authentication service is unavailable.", requestFailure.message)
        assertTrue(pollFailure.retryable)
        assertEquals("Network unavailable. We will keep trying.", pollFailure.message)
        assertFalse(requestFailure.toString().contains(transportSecret))
        assertFalse(pollFailure.toString().contains(transportSecret))
    }

    @Test
    fun createsPkceStateAndNonceWithAnS256Challenge() {
        val client = KeycloakDeviceClient(
            testAuthConfig(),
            AccountHttpClient(RecordingAccountTransport { error("No request expected") }),
            nowEpochSeconds = { now },
        )

        val pending = client.beginMobileAuthorization()
        val query = parseQuery(pending.authorizationUri)
        val expectedChallenge = encodeBase64Url(
            MessageDigest.getInstance("SHA-256")
                .digest(pending.verifier.toByteArray(StandardCharsets.US_ASCII)),
        )

        assertEquals("code", query["response_type"])
        assertEquals(testAuthConfig().mobileClientId, query["client_id"])
        assertEquals(testAuthConfig().mobileRedirectUri, query["redirect_uri"])
        assertEquals(pending.state, query["state"])
        assertEquals(pending.nonce, query["nonce"])
        assertEquals("S256", query["code_challenge_method"])
        assertEquals(expectedChallenge, query["code_challenge"])
        assertTrue(pending.verifier.length in 43..128)
        assertFalse(pending.toString().contains(pending.verifier))
        assertEquals(pending.authorizationUri, MobileAuthorization.fromJson(pending.toJson()).authorizationUri)
    }

    @Test
    fun completesMobileCallbackOnlyAfterStatePkceAndSignedNonceValidation() {
        val fixture = JwtFixture()
        lateinit var pending: MobileAuthorization
        val transport = RecordingAccountTransport { request ->
            when (request.url) {
                testAuthConfig().tokenEndpoint -> HttpResult(
                    200,
                    JSONObject()
                        .put("access_token", "access-secret")
                        .put("refresh_token", "refresh-secret")
                        .put("id_token", fixture.token(pending.nonce, now))
                        .put("token_type", "Bearer")
                        .put("expires_in", 300)
                        .put("refresh_expires_in", 3600)
                        .put("scope", "openid profile email offline_access")
                        .toString(),
                )
                testAuthConfig().jwksEndpoint -> HttpResult(200, fixture.jwks())
                else -> error("Unexpected request target")
            }
        }
        val client = KeycloakDeviceClient(
            testAuthConfig(),
            AccountHttpClient(transport),
            nowEpochSeconds = { now },
        )
        pending = client.beginMobileAuthorization()
        val callback = "openiptv-community://oauth/callback?code=authorization-code&state=" +
            URLEncoder.encode(pending.state, StandardCharsets.UTF_8.name())

        val tokens = client.completeMobileAuthorization(callback, pending)

        assertEquals("access-secret", tokens.accessToken)
        assertEquals("refresh-secret", tokens.refreshToken)
        assertEquals(2, transport.requests.size)
        val tokenRequest = transport.requests.first { it.url == testAuthConfig().tokenEndpoint }
        assertTrue(tokenRequest.body.orEmpty().contains("code_verifier=${pending.verifier}"))
        assertFalse(tokens.toString().contains("access-secret"))
    }

    @Test
    fun rejectsMismatchedStateBeforeSendingCodeOrCredentials() {
        val transport = RecordingAccountTransport { error("Transport must not be called") }
        val client = KeycloakDeviceClient(
            testAuthConfig(),
            AccountHttpClient(transport),
            nowEpochSeconds = { now },
        )
        val pending = client.beginMobileAuthorization()

        assertThrows(AuthException::class.java) {
            client.completeMobileAuthorization(
                "openiptv-community://oauth/callback?code=code&state=wrong-state-value",
                pending,
            )
        }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun rejectsCorrectlySignedIdTokenWithWrongNonce() {
        val fixture = JwtFixture()
        lateinit var pending: MobileAuthorization
        val transport = RecordingAccountTransport { request ->
            when (request.url) {
                testAuthConfig().tokenEndpoint -> HttpResult(
                    200,
                    JSONObject()
                        .put("access_token", "access")
                        .put("id_token", fixture.token(encodeBase64Url(ByteArray(32) { 9 }), now))
                        .put("token_type", "Bearer")
                        .put("expires_in", 300)
                        .toString(),
                )
                testAuthConfig().jwksEndpoint -> HttpResult(200, fixture.jwks())
                else -> error("Unexpected request")
            }
        }
        val client = KeycloakDeviceClient(
            testAuthConfig(),
            AccountHttpClient(transport),
            nowEpochSeconds = { now },
        )
        pending = client.beginMobileAuthorization()

        assertThrows(AuthException::class.java) {
            client.completeMobileAuthorization(
                "openiptv-community://oauth/callback?code=authorization-code&state=${pending.state}",
                pending,
            )
        }
    }

    @Test
    fun neverSurfacesOauthResponseBodiesOrTokensInFailures() {
        val secret = "server-body-secret"
        val client = KeycloakDeviceClient(
            testAuthConfig(),
            AccountHttpClient(
                RecordingAccountTransport {
                    HttpResult(400, "{\"error\":\"invalid_request\",\"error_description\":\"$secret\"}")
                },
            ),
            nowEpochSeconds = { now },
        )

        val failure = assertThrows(AuthException::class.java) {
            client.requestDeviceAuthorization()
        }

        assertFalse(failure.toString().contains(secret))
    }

    private fun pollError(error: String): TokenPollResult {
        val client = KeycloakDeviceClient(
            testAuthConfig(),
            AccountHttpClient(
                RecordingAccountTransport { HttpResult(400, "{\"error\":\"$error\"}") },
            ),
            nowEpochSeconds = { now },
        )
        return client.poll("private-device-code")
    }
}
