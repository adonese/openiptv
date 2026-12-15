package dev.mohamed.openiptv.account

import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import org.json.JSONArray
import org.json.JSONObject

internal data class ValidatedIdToken(
    val subject: String,
    val name: String?,
    val email: String?,
    val expiresAtEpochSeconds: Long,
)

/** Verifies Keycloak ID tokens before any identity claim is used. */
internal class IdTokenValidator(
    private val config: AccountAuthConfig,
    private val http: AccountHttpClient = AccountHttpClient(),
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val allowedClockSkewSeconds: Long = DEFAULT_CLOCK_SKEW_SECONDS,
) {
    init {
        require(allowedClockSkewSeconds in 0..MAX_CLOCK_SKEW_SECONDS) {
            "OIDC clock skew is outside the safe range"
        }
    }

    @Volatile
    private var cachedKeys: CachedKeys? = null

    fun validate(idToken: String, expectedNonce: String): ValidatedIdToken {
        try {
            require(
                idToken.length in 32..MAX_JWT_CHARS &&
                    expectedNonce.length in 16..MAX_NONCE_CHARS &&
                    expectedNonce.all(::isBase64UrlCharacter),
            )
            val segments = idToken.split('.', limit = 4)
            require(segments.size == 3 && segments.all(String::isNotEmpty))
            require(segments[0].length <= MAX_HEADER_SEGMENT_CHARS)
            require(segments[1].length <= MAX_PAYLOAD_SEGMENT_CHARS)
            require(segments[2].length <= MAX_SIGNATURE_SEGMENT_CHARS)

            val header = JSONObject(String(decodeBase64Url(segments[0]), Charsets.UTF_8))
            require(header.opt("alg") == "RS256")
            require(!header.has("crit") && header.opt("b64") != false)
            val keyId = (header.opt("kid") as? String)
                ?.takeIf { it.isNotBlank() && it.length <= MAX_KEY_ID_CHARS }
                ?: throw IllegalArgumentException()
            val signature = decodeBase64Url(segments[2])
            val signingInput = "${segments[0]}.${segments[1]}".toByteArray(StandardCharsets.US_ASCII)
            require(verifySignature(signingInput, signature, signingKey(keyId)))

            // Payload claims are parsed only after the signature has been authenticated.
            val claims = JSONObject(String(decodeBase64Url(segments[1]), Charsets.UTF_8))
            require(claims.opt("iss") == config.issuer)
            require(hasExactAudience(claims.opt("aud"), config.mobileClientId))
            require(claims.opt("azp") == config.mobileClientId)
            require(constantTimeEquals(claims.opt("nonce") as? String, expectedNonce))

            val now = nowEpochSeconds()
            require(now > 0)
            val expiresAt = claims.requiredEpochClaim("exp")
            require(expiresAt > now - allowedClockSkewSeconds)
            claims.optionalEpochClaim("nbf")?.let { notBefore ->
                require(notBefore <= now + allowedClockSkewSeconds)
            }
            val subject = (claims.opt("sub") as? String)
                ?.takeIf { it.isNotBlank() && it.length <= MAX_SUBJECT_CHARS }
                ?: throw IllegalArgumentException()

            return ValidatedIdToken(
                subject = subject,
                name = claims.safeOptionalClaim("name", MAX_DISPLAY_CLAIM_CHARS),
                email = claims.safeOptionalClaim("email", MAX_DISPLAY_CLAIM_CHARS),
                expiresAtEpochSeconds = expiresAt,
            )
        } catch (_: AuthException) {
            throw invalidToken()
        } catch (_: Exception) {
            throw invalidToken()
        }
    }

    private fun verifySignature(input: ByteArray, signatureBytes: ByteArray, key: PublicKey): Boolean =
        Signature.getInstance("SHA256withRSA").run {
            initVerify(key)
            update(input)
            verify(signatureBytes)
        }

    @Synchronized
    private fun signingKey(keyId: String): PublicKey {
        val now = nowEpochSeconds()
        val cached = cachedKeys
        if (cached != null && now < cached.expiresAtEpochSeconds) {
            cached.keys[keyId]?.let { return it }
        }

        val refreshed = fetchKeys(now)
        cachedKeys = refreshed
        return refreshed.keys[keyId] ?: throw invalidToken()
    }

    private fun fetchKeys(now: Long): CachedKeys {
        val response = http.get(config.jwksEndpoint)
        if (response.status !in 200..299) throw invalidToken()
        val root = JSONObject(response.body)
        val keysJson = root.opt("keys") as? JSONArray ?: throw invalidToken()
        require(keysJson.length() in 1..MAX_JWKS_KEYS)
        val keys = linkedMapOf<String, PublicKey>()
        repeat(keysJson.length()) { index ->
            val jwk = keysJson.opt(index) as? JSONObject ?: throw invalidToken()
            if (jwk.opt("kty") != "RSA") return@repeat
            if (jwk.has("use") && jwk.opt("use") != "sig") return@repeat
            if (jwk.has("alg") && jwk.opt("alg") != "RS256") return@repeat
            val keyId = (jwk.opt("kid") as? String)
                ?.takeIf { it.isNotBlank() && it.length <= MAX_KEY_ID_CHARS }
                ?: throw invalidToken()
            require(!keys.containsKey(keyId))
            val modulusBytes = decodeBase64Url(jwk.requiredJwkValue("n"))
            val exponentBytes = decodeBase64Url(jwk.requiredJwkValue("e"))
            require(modulusBytes.size in MIN_RSA_BYTES..MAX_RSA_BYTES)
            require(exponentBytes.size in 1..MAX_EXPONENT_BYTES)
            val modulus = BigInteger(1, modulusBytes)
            val exponent = BigInteger(1, exponentBytes)
            require(modulus.bitLength() >= MIN_RSA_BITS)
            require(exponent >= BigInteger.valueOf(3) && exponent.testBit(0))
            keys[keyId] = KeyFactory.getInstance("RSA")
                .generatePublic(RSAPublicKeySpec(modulus, exponent))
        }
        require(keys.isNotEmpty())
        return CachedKeys(
            keys = keys.toMap(),
            expiresAtEpochSeconds = now + JWKS_CACHE_SECONDS,
        )
    }

    private data class CachedKeys(
        val keys: Map<String, PublicKey>,
        val expiresAtEpochSeconds: Long,
    )

    private companion object {
        const val DEFAULT_CLOCK_SKEW_SECONDS = 60L
        const val MAX_CLOCK_SKEW_SECONDS = 120L
        const val JWKS_CACHE_SECONDS = 300L
        const val MAX_JWT_CHARS = 192 * 1024
        const val MAX_HEADER_SEGMENT_CHARS = 16 * 1024
        const val MAX_PAYLOAD_SEGMENT_CHARS = 128 * 1024
        const val MAX_SIGNATURE_SEGMENT_CHARS = 16 * 1024
        const val MAX_NONCE_CHARS = 256
        const val MAX_KEY_ID_CHARS = 512
        const val MAX_SUBJECT_CHARS = 2048
        const val MAX_DISPLAY_CLAIM_CHARS = 2048
        const val MAX_JWKS_KEYS = 64
        const val MIN_RSA_BITS = 2048
        const val MIN_RSA_BYTES = MIN_RSA_BITS / 8
        const val MAX_RSA_BYTES = 1024
        const val MAX_EXPONENT_BYTES = 8
    }
}

private fun invalidToken(): AuthException =
    AuthException("Identity response could not be verified.", retryable = false)

private fun JSONObject.requiredJwkValue(name: String): String =
    (opt(name) as? String)
        ?.takeIf { it.isNotBlank() && it.length <= 16 * 1024 }
        ?: throw invalidToken()

private fun JSONObject.requiredEpochClaim(name: String): Long =
    optionalEpochClaim(name) ?: throw invalidToken()

private fun JSONObject.optionalEpochClaim(name: String): Long? {
    val value = opt(name)
    if (value == null || value == JSONObject.NULL) return null
    return when (value) {
        is Byte, is Short, is Int, is Long -> value.toString().toLongOrNull()
        else -> null
    } ?: throw invalidToken()
}

private fun JSONObject.safeOptionalClaim(name: String, maxLength: Int): String? {
    val value = opt(name)
    if (value == null || value == JSONObject.NULL) return null
    return (value as? String)
        ?.takeIf { it.isNotBlank() && it.length <= maxLength && '\u0000' !in it }
        ?: throw invalidToken()
}

private fun hasExactAudience(raw: Any?, expected: String): Boolean = when (raw) {
    is String -> raw == expected
    is JSONArray -> raw.length() == 1 && raw.opt(0) == expected
    else -> false
}

private fun constantTimeEquals(actual: String?, expected: String): Boolean {
    if (actual == null || actual.length > 4096) return false
    return MessageDigest.isEqual(
        actual.toByteArray(StandardCharsets.UTF_8),
        expected.toByteArray(StandardCharsets.UTF_8),
    )
}

internal fun encodeBase64Url(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val alphabet = BASE64_URL_ALPHABET
    val output = StringBuilder((bytes.size * 4 + 2) / 3)
    var buffer = 0
    var bits = 0
    for (byte in bytes) {
        buffer = (buffer shl 8) or (byte.toInt() and 0xff)
        bits += 8
        while (bits >= 6) {
            bits -= 6
            output.append(alphabet[(buffer ushr bits) and 0x3f])
            buffer = buffer and ((1 shl bits) - 1)
        }
    }
    if (bits > 0) output.append(alphabet[(buffer shl (6 - bits)) and 0x3f])
    return output.toString()
}

internal fun decodeBase64Url(value: String): ByteArray {
    require(value.length % 4 != 1 && value.all(::isBase64UrlCharacter))
    val output = ByteArray(value.length * 6 / 8)
    var outputIndex = 0
    var buffer = 0
    var bits = 0
    for (character in value) {
        buffer = (buffer shl 6) or decodeBase64UrlCharacter(character)
        bits += 6
        if (bits >= 8) {
            bits -= 8
            output[outputIndex++] = (buffer ushr bits).toByte()
            buffer = buffer and ((1 shl bits) - 1)
        }
    }
    require(buffer == 0)
    return output
}

private fun isBase64UrlCharacter(character: Char): Boolean =
    character in 'A'..'Z' || character in 'a'..'z' || character in '0'..'9' ||
        character == '-' || character == '_'

private fun decodeBase64UrlCharacter(character: Char): Int = when (character) {
    in 'A'..'Z' -> character - 'A'
    in 'a'..'z' -> character - 'a' + 26
    in '0'..'9' -> character - '0' + 52
    '-' -> 62
    '_' -> 63
    else -> throw IllegalArgumentException()
}

private const val BASE64_URL_ALPHABET =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
