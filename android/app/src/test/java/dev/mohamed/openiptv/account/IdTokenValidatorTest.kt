package dev.mohamed.openiptv.account

import java.security.KeyPairGenerator
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IdTokenValidatorTest {
    private val now = 1_800_000_000L
    private val nonce = encodeBase64Url(ByteArray(32) { (it + 1).toByte() })
    private val fixture = JwtFixture()
    private val transport = RecordingAccountTransport { request ->
        require(request.method == "GET")
        require(request.url == testAuthConfig().jwksEndpoint)
        HttpResult(200, fixture.jwks())
    }
    private val validator = IdTokenValidator(
        config = testAuthConfig(),
        http = AccountHttpClient(transport),
        nowEpochSeconds = { now },
    )

    @Test
    fun verifiesRs256BeforeReturningIdentityClaims() {
        val identity = validator.validate(fixture.token(nonce, now), nonce)

        assertEquals("account-subject-123", identity.subject)
        assertEquals("Test Person", identity.name)
        assertEquals("person@example.test", identity.email)
        assertEquals(now + 300, identity.expiresAtEpochSeconds)
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun rejectsTokenSignedByDifferentKeyEvenWhenClaimsLookValid() {
        val attackerKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val token = fixture.token(nonce, now, signingKeyPair = attackerKey)

        val failure = assertThrows(AuthException::class.java) {
            validator.validate(token, nonce)
        }

        assertFalse(failure.message.orEmpty().contains(token))
        assertFalse(failure.message.orEmpty().contains(nonce))
    }

    @Test
    fun rejectsUnsignedTokensWithoutFetchingKeys() {
        val unsigned = fixture.token(nonce, now).split('.').let { parts ->
            val header = encodeBase64Url("{\"alg\":\"none\",\"kid\":\"test-key\"}".toByteArray())
            "$header.${parts[1]}.AA"
        }
        val freshTransport = RecordingAccountTransport { HttpResult(200, fixture.jwks()) }
        val freshValidator = IdTokenValidator(
            testAuthConfig(),
            AccountHttpClient(freshTransport),
            nowEpochSeconds = { now },
        )

        assertThrows(AuthException::class.java) { freshValidator.validate(unsigned, nonce) }
        assertTrue(freshTransport.requests.isEmpty())
    }

    @Test
    fun enforcesExactIssuerAudienceAuthorizedPartyAndNonce() {
        val invalidTokens = listOf(
            fixture.token(nonce, now, mutateClaims = { put("iss", "https://other.example.test") }),
            fixture.token(nonce, now, mutateClaims = { put("aud", "some-other-client") }),
            fixture.token(
                nonce,
                now,
                mutateClaims = {
                    put("aud", JSONArray().put(testAuthConfig().mobileClientId).put("extra-audience"))
                },
            ),
            fixture.token(nonce, now, mutateClaims = { put("azp", "openiptv-tv") }),
            fixture.token(nonce, now, mutateClaims = { put("nonce", "different-nonce-value") }),
        )

        invalidTokens.forEach { token ->
            assertThrows(AuthException::class.java) { validator.validate(token, nonce) }
        }
    }

    @Test
    fun enforcesExpiryAndNotBeforeWithBoundedClockSkew() {
        val expired = fixture.token(nonce, now, mutateClaims = { put("exp", now - 60) })
        val notYetValid = fixture.token(nonce, now, mutateClaims = { put("nbf", now + 61) })
        val insideSkew = fixture.token(
            nonce,
            now,
            mutateClaims = {
                put("exp", now - 59)
                put("nbf", now + 60)
            },
        )

        assertThrows(AuthException::class.java) { validator.validate(expired, nonce) }
        assertThrows(AuthException::class.java) { validator.validate(notYetValid, nonce) }
        assertEquals("account-subject-123", validator.validate(insideSkew, nonce).subject)
    }

    @Test
    fun rejectsUnknownKeyAndMalformedJwks() {
        val unknownKidToken = fixture.token(
            nonce,
            now,
            mutateHeader = { put("kid", "unknown-key") },
        )
        assertThrows(AuthException::class.java) { validator.validate(unknownKidToken, nonce) }

        val malformedTransport = RecordingAccountTransport {
            HttpResult(200, "{\"keys\":[]}")
        }
        val malformedValidator = IdTokenValidator(
            testAuthConfig(),
            AccountHttpClient(malformedTransport),
            nowEpochSeconds = { now },
        )
        assertThrows(AuthException::class.java) {
            malformedValidator.validate(fixture.token(nonce, now), nonce)
        }
    }

    @Test
    fun base64UrlCodecIsCanonicalAcrossBoundaryLengths() {
        (0..128).forEach { size ->
            val input = ByteArray(size) { (it * 37).toByte() }
            val encoded = encodeBase64Url(input)

            assertFalse(encoded.contains('='))
            assertTrue(input.contentEquals(decodeBase64Url(encoded)))
        }
        assertThrows(IllegalArgumentException::class.java) { decodeBase64Url("A") }
        assertThrows(IllegalArgumentException::class.java) { decodeBase64Url("AB=") }
        assertThrows(IllegalArgumentException::class.java) { decodeBase64Url("AB") }
    }
}
