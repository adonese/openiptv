package dev.mohamed.openiptv.account

import java.math.BigInteger
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import org.json.JSONObject

internal fun testAuthConfig(): AccountAuthConfig = AccountAuthConfig(
    issuer = "https://identity.example.test/realms/openiptv",
    accountBaseUrl = "https://account.example.test/account",
    tvClientId = "openiptv-tv",
    mobileClientId = "openiptv-mobile",
    mobileRedirectUri = "openiptv-community://oauth/callback",
)

internal class RecordingAccountTransport(
    private val handler: (AccountHttpRequest) -> HttpResult,
) : AccountHttpTransport {
    val requests = mutableListOf<AccountHttpRequest>()

    override fun execute(request: AccountHttpRequest): HttpResult {
        requests += request
        return handler(request)
    }
}

internal class JwtFixture(
    val keyId: String = "test-key",
    val keyPair: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair(),
) {
    fun token(
        nonce: String,
        now: Long,
        mutateHeader: JSONObject.() -> Unit = {},
        mutateClaims: JSONObject.() -> Unit = {},
        signingKeyPair: KeyPair = keyPair,
    ): String {
        val header = JSONObject()
            .put("alg", "RS256")
            .put("typ", "JWT")
            .put("kid", keyId)
            .apply(mutateHeader)
        val claims = JSONObject()
            .put("iss", testAuthConfig().issuer)
            .put("aud", testAuthConfig().mobileClientId)
            .put("azp", testAuthConfig().mobileClientId)
            .put("sub", "account-subject-123")
            .put("name", "Test Person")
            .put("email", "person@example.test")
            .put("nonce", nonce)
            .put("nbf", now - 10)
            .put("exp", now + 300)
            .apply(mutateClaims)
        val headerPart = encodeBase64Url(header.toString().toByteArray(StandardCharsets.UTF_8))
        val claimsPart = encodeBase64Url(claims.toString().toByteArray(StandardCharsets.UTF_8))
        val input = "$headerPart.$claimsPart"
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(signingKeyPair.private)
            update(input.toByteArray(StandardCharsets.US_ASCII))
            sign()
        }
        return "$input.${encodeBase64Url(signature)}"
    }

    fun jwks(): String {
        val rsa = keyPair.public as RSAPublicKey
        return JSONObject().put(
            "keys",
            org.json.JSONArray().put(
                JSONObject()
                    .put("kty", "RSA")
                    .put("use", "sig")
                    .put("alg", "RS256")
                    .put("kid", keyId)
                    .put("n", encodeBase64Url(rsa.modulus.toUnsignedByteArray()))
                    .put("e", encodeBase64Url(rsa.publicExponent.toUnsignedByteArray())),
            ),
        ).toString()
    }
}

internal fun parseQuery(uri: String): Map<String, String> =
    URI(uri).rawQuery.split('&').associate { field ->
        val separator = field.indexOf('=')
        val key = field.substring(0, separator)
        val value = field.substring(separator + 1)
        URLDecoder.decode(key, StandardCharsets.UTF_8.name()) to
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
    }

private fun BigInteger.toUnsignedByteArray(): ByteArray =
    toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
