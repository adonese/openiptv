package dev.mohamed.openiptv.account

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import org.json.JSONObject

internal class KeycloakDeviceClient(
    private val config: AccountAuthConfig,
    private val http: AccountHttpClient = AccountHttpClient(),
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val idTokenValidator: IdTokenValidator =
        IdTokenValidator(config, http, nowEpochSeconds),
    private val secureRandom: SecureRandom = SecureRandom(),
) {
    fun requestDeviceAuthorization(): DeviceAuthorization {
        val response = try {
            http.postForm(
                config.deviceAuthorizationEndpoint,
                linkedMapOf(
                    "client_id" to config.tvClientId,
                    "scope" to OIDC_SCOPE,
                ),
            )
        } catch (_: AccountHttpTransportException) {
            throw AuthException(NETWORK_FAILURE, retryable = true)
        }
        if (response.status !in 200..299) throw authenticationFailure(response)
        return try {
            val json = JSONObject(response.body)
            val verificationUri = json.requiredString("verification_uri", 4096)
            DeviceAuthorization(
                deviceCode = json.requiredString("device_code", 8192),
                userCode = json.requiredString("user_code", 128),
                verificationUri = verificationUri,
                verificationUriComplete =
                    json.optionalString("verification_uri_complete", 4096) ?: verificationUri,
                expiresInSeconds = json.requiredLong("expires_in"),
                intervalSeconds = json.optionalOAuthLong("interval")?.coerceAtLeast(1) ?: 5,
                issuedAtEpochSeconds = nowEpochSeconds(),
            )
        } catch (_: Exception) {
            throw AuthException(INVALID_AUTH_RESPONSE, retryable = false)
        }
    }

    /** One RFC 8628 token poll. Scheduling and `slow_down` interval growth remain caller-owned. */
    fun poll(deviceCode: String): TokenPollResult {
        if (!isValidProtocolValue(deviceCode, 8192)) {
            return TokenPollResult.Failed(INVALID_AUTH_RESPONSE, retryable = false)
        }
        val response = try {
            http.postForm(
                config.tokenEndpoint,
                linkedMapOf(
                    "grant_type" to DEVICE_GRANT_TYPE,
                    "device_code" to deviceCode,
                    "client_id" to config.tvClientId,
                ),
            )
        } catch (_: AccountHttpTransportException) {
            return TokenPollResult.Failed(NETWORK_RETRY, retryable = true)
        }

        if (response.status in 200..299) {
            return try {
                TokenPollResult.Authorized(parseTokens(JSONObject(response.body), config.tvClientId))
            } catch (_: Exception) {
                TokenPollResult.Failed(INVALID_AUTH_RESPONSE, retryable = false)
            }
        }

        return when (oauthError(response.body)) {
            "authorization_pending" -> TokenPollResult.Pending
            "slow_down" -> TokenPollResult.SlowDown
            "access_denied" -> TokenPollResult.Denied
            "expired_token" -> TokenPollResult.Expired
            "temporarily_unavailable", "server_error" ->
                TokenPollResult.Failed(NETWORK_RETRY, retryable = true)
            else -> TokenPollResult.Failed(
                message = AUTHENTICATION_FAILURE,
                retryable = response.isRetryableStatus(),
            )
        }
    }

    fun refresh(bundle: TokenBundle): TokenBundle {
        requireKnownClient(bundle.clientId)
        val refreshToken = bundle.refreshToken
            ?: throw AuthException("No refresh credential is available.", retryable = false, requiresReauthentication = true)
        val response = try {
            http.postForm(
                config.tokenEndpoint,
                linkedMapOf(
                    "grant_type" to "refresh_token",
                    "refresh_token" to refreshToken,
                    "client_id" to bundle.clientId,
                ),
            )
        } catch (_: AccountHttpTransportException) {
            throw AuthException(NETWORK_FAILURE, retryable = true)
        }
        if (response.status !in 200..299) {
            val expired = response.status == 400 && oauthError(response.body) == "invalid_grant"
            throw AuthException(
                message = if (expired) "Your sign-in has expired." else AUTHENTICATION_FAILURE,
                retryable = !expired,
                requiresReauthentication = expired,
            )
        }
        return try {
            parseTokens(
                json = JSONObject(response.body),
                clientId = bundle.clientId,
                fallbackRefreshToken = refreshToken,
                retainIdToken = false,
            )
        } catch (_: Exception) {
            throw AuthException(INVALID_AUTH_RESPONSE, retryable = true)
        }
    }

    fun revoke(bundle: TokenBundle) {
        if (bundle.clientId != config.tvClientId && bundle.clientId != config.mobileClientId) return
        val token = bundle.refreshToken ?: bundle.accessToken
        try {
            http.postForm(
                config.revocationEndpoint,
                linkedMapOf(
                    "client_id" to bundle.clientId,
                    "token" to token,
                    "token_type_hint" to
                        if (bundle.refreshToken != null) "refresh_token" else "access_token",
                ),
            )
        } catch (_: Exception) {
            // Revocation is best effort. Local token deletion must proceed even while offline.
        }
    }

    fun beginMobileAuthorization(): MobileAuthorization {
        val state = randomBase64Url(32)
        val verifier = randomBase64Url(64)
        val nonce = randomBase64Url(32)
        val challenge = encodeBase64Url(
            MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(StandardCharsets.US_ASCII)),
        )
        val authorizationUri = config.authorizationEndpoint + "?" + formEncode(
            linkedMapOf(
                "client_id" to config.mobileClientId,
                "redirect_uri" to config.mobileRedirectUri,
                "response_type" to "code",
                "scope" to OIDC_SCOPE,
                "state" to state,
                "nonce" to nonce,
                "code_challenge" to challenge,
                "code_challenge_method" to "S256",
            ),
        )
        return MobileAuthorization(
            authorizationUri = authorizationUri,
            state = state,
            verifier = verifier,
            nonce = nonce,
            expiresAtEpochSeconds = nowEpochSeconds() + MOBILE_AUTHORIZATION_LIFETIME_SECONDS,
        )
    }

    /**
     * Completes a browser callback only after exact redirect-target, state, PKCE, and nonce checks.
     */
    fun completeMobileAuthorization(
        callbackUri: String,
        authorization: MobileAuthorization,
    ): TokenBundle = exchangeMobileCode(validatedMobileCode(callbackUri, authorization), authorization)

    /** Pure preflight used before an exported callback is allowed to cancel any active work. */
    fun validateMobileCallback(callbackUri: String, authorization: MobileAuthorization) {
        validatedMobileCode(callbackUri, authorization)
    }

    private fun validatedMobileCode(
        callbackUri: String,
        authorization: MobileAuthorization,
    ): String {
        if (!config.acceptsMobileCallback(callbackUri) ||
            nowEpochSeconds() > authorization.expiresAtEpochSeconds
        ) {
            throw AuthException("The sign-in request expired or is invalid.", retryable = false)
        }
        val parameters = try {
            parseUniqueQuery(callbackUri)
        } catch (_: Exception) {
            throw AuthException("The sign-in response could not be verified.", retryable = false)
        }
        if (!constantTimeState(parameters["state"], authorization.state)) {
            throw AuthException("The sign-in response could not be verified.", retryable = false)
        }
        parameters["error"]?.let {
            throw AuthException("Sign-in was cancelled or declined.", retryable = false)
        }
        return parameters["code"]
            ?.takeIf { isValidProtocolValue(it, MAX_AUTHORIZATION_CODE_CHARS) }
            ?: throw AuthException("The sign-in response is incomplete.", retryable = false)
    }

    private fun exchangeMobileCode(code: String, authorization: MobileAuthorization): TokenBundle {
        if (!isValidProtocolValue(code, MAX_AUTHORIZATION_CODE_CHARS) ||
            nowEpochSeconds() > authorization.expiresAtEpochSeconds
        ) {
            throw AuthException("The sign-in request expired or is invalid.", retryable = false)
        }
        val response = try {
            http.postForm(
                config.tokenEndpoint,
                linkedMapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "client_id" to config.mobileClientId,
                    "redirect_uri" to config.mobileRedirectUri,
                    "code_verifier" to authorization.verifier,
                ),
            )
        } catch (_: AccountHttpTransportException) {
            throw AuthException(NETWORK_FAILURE, retryable = true)
        }
        if (response.status !in 200..299) throw authenticationFailure(response)
        val tokens = try {
            parseTokens(JSONObject(response.body), config.mobileClientId)
        } catch (_: Exception) {
            throw AuthException(INVALID_AUTH_RESPONSE, retryable = false)
        }
        val idToken = tokens.idToken
            ?: throw AuthException("Identity response is missing.", retryable = false)
        idTokenValidator.validate(idToken, authorization.nonce)
        return tokens
    }

    private fun parseTokens(
        json: JSONObject,
        clientId: String,
        fallbackRefreshToken: String? = null,
        retainIdToken: Boolean = true,
    ): TokenBundle {
        val now = nowEpochSeconds()
        val accessLifetime = json.requiredLong("expires_in")
        require(accessLifetime in 1..MAX_ACCESS_LIFETIME_SECONDS)
        val refreshLifetime = json.optionalOAuthLong("refresh_expires_in")
        require(refreshLifetime == null || refreshLifetime in 0..MAX_REFRESH_LIFETIME_SECONDS)
        return TokenBundle(
            clientId = clientId,
            accessToken = json.requiredString("access_token", MAX_TOKEN_CHARS),
            refreshToken = json.optionalString("refresh_token", MAX_TOKEN_CHARS)
                ?: fallbackRefreshToken,
            idToken = if (retainIdToken) json.optionalString("id_token", MAX_TOKEN_CHARS) else null,
            tokenType = json.optionalString("token_type", 32) ?: "Bearer",
            scope = json.optionalString("scope", 4096),
            accessExpiresAtEpochSeconds = safeExpiry(now, accessLifetime),
            refreshExpiresAtEpochSeconds = refreshLifetime
                ?.takeIf { it > 0 }
                ?.let { safeExpiry(now, it) },
        )
    }

    private fun requireKnownClient(clientId: String) {
        if (clientId != config.tvClientId && clientId != config.mobileClientId) {
            throw AuthException("Stored authentication state is invalid.", retryable = false)
        }
    }

    private fun authenticationFailure(response: HttpResult): AuthException {
        val error = oauthError(response.body)
        val retryable = response.isRetryableStatus() ||
            error == "temporarily_unavailable" || error == "server_error"
        return AuthException(AUTHENTICATION_FAILURE, retryable)
    }

    private fun randomBase64Url(byteCount: Int): String =
        ByteArray(byteCount).also(secureRandom::nextBytes).let(::encodeBase64Url)

    private companion object {
        const val OIDC_SCOPE = "openid profile email offline_access"
        const val DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"
        const val MOBILE_AUTHORIZATION_LIFETIME_SECONDS = 600L
        const val MAX_AUTHORIZATION_CODE_CHARS = 16 * 1024
        const val MAX_TOKEN_CHARS = 128 * 1024
        const val MAX_ACCESS_LIFETIME_SECONDS = 31L * 24 * 60 * 60
        const val MAX_REFRESH_LIFETIME_SECONDS = 400L * 24 * 60 * 60
        const val AUTHENTICATION_FAILURE = "Authentication request failed."
        const val INVALID_AUTH_RESPONSE = "Authentication service returned an invalid response."
        const val NETWORK_FAILURE = "Authentication service is unavailable."
        const val NETWORK_RETRY = "Network unavailable. We will keep trying."
    }
}

internal data class MobileAuthorization(
    val authorizationUri: String,
    val state: String,
    val verifier: String,
    val nonce: String,
    val expiresAtEpochSeconds: Long,
) {
    init {
        require(isCredentialFreeHttpsUrl(authorizationUri, allowQuery = true)) {
            "Mobile authorization URL is invalid"
        }
        require(state.length in 32..256 && state.all(::isProtocolBase64UrlCharacter)) {
            "Mobile authorization state is invalid"
        }
        require(verifier.length in 43..128 && verifier.all(::isProtocolBase64UrlCharacter)) {
            "PKCE verifier is invalid"
        }
        require(nonce.length in 32..256 && nonce.all(::isProtocolBase64UrlCharacter)) {
            "Mobile authorization nonce is invalid"
        }
        require(expiresAtEpochSeconds > 0) { "Mobile authorization expiry is invalid" }
    }

    val uri: String
        get() = authorizationUri

    fun toJson(): JSONObject = JSONObject().apply {
        put("authorization_uri", authorizationUri)
        put("state", state)
        put("verifier", verifier)
        put("nonce", nonce)
        put("expires", expiresAtEpochSeconds)
    }

    override fun toString(): String =
        "MobileAuthorization(authorizationUri=<redacted>, state=<redacted>, " +
            "verifier=<redacted>, nonce=<redacted>, " +
            "expiresAtEpochSeconds=$expiresAtEpochSeconds)"

    companion object {
        fun fromJson(json: JSONObject): MobileAuthorization = MobileAuthorization(
            authorizationUri = json.requiredString("authorization_uri", 4096),
            state = json.requiredString("state", 256),
            verifier = json.requiredString("verifier", 128),
            nonce = json.requiredString("nonce", 256),
            expiresAtEpochSeconds = json.requiredLong("expires"),
        )
    }
}

internal class AuthException(
    message: String,
    val retryable: Boolean,
    val requiresReauthentication: Boolean = false,
) : RuntimeException(message)

private fun oauthError(raw: String): String? = try {
    (JSONObject(raw).opt("error") as? String)
        ?.takeIf { it.length <= 128 && it.matches(Regex("[a-z_]+")) }
} catch (_: Exception) {
    null
}

private fun HttpResult.isRetryableStatus(): Boolean =
    status == 408 || status == 425 || status == 429 || status in 500..599

private fun JSONObject.optionalOAuthLong(name: String): Long? {
    val value = opt(name)
    if (value == null || value == JSONObject.NULL) return null
    return when (value) {
        is Byte, is Short, is Int, is Long -> value.toString().toLongOrNull()
        else -> null
    } ?: throw AccountPayloadException()
}

private fun formEncode(values: Map<String, String>): String = values.entries.joinToString("&") {
    "${encodeFormValue(it.key)}=${encodeFormValue(it.value)}"
}

private fun encodeFormValue(value: String): String =
    URLEncoder.encode(value, StandardCharsets.UTF_8.name())

private fun parseUniqueQuery(uriValue: String): Map<String, String> {
    val query = runCatching { URI(uriValue).rawQuery }.getOrNull()
        ?: throw AuthException("The sign-in response is incomplete.", retryable = false)
    require(query.length <= 32 * 1024)
    val result = linkedMapOf<String, String>()
    for (field in query.split('&')) {
        require(field.isNotEmpty() && result.size < 16)
        val separator = field.indexOf('=')
        val rawName = if (separator < 0) field else field.substring(0, separator)
        val rawValue = if (separator < 0) "" else field.substring(separator + 1)
        val name = URLDecoder.decode(rawName, StandardCharsets.UTF_8.name())
        val value = URLDecoder.decode(rawValue, StandardCharsets.UTF_8.name())
        require(name.isNotBlank() && !result.containsKey(name))
        result[name] = value
    }
    return result
}

private fun constantTimeState(actual: String?, expected: String): Boolean {
    if (actual == null || actual.length > 4096) return false
    return MessageDigest.isEqual(
        actual.toByteArray(StandardCharsets.UTF_8),
        expected.toByteArray(StandardCharsets.UTF_8),
    )
}

private fun isValidProtocolValue(value: String, maxLength: Int): Boolean =
    value.isNotBlank() && value.length <= maxLength && value.none { it == '\r' || it == '\n' }

private fun safeExpiry(nowEpochSeconds: Long, lifetimeSeconds: Long): Long {
    require(nowEpochSeconds > 0 && lifetimeSeconds > 0)
    require(nowEpochSeconds <= Long.MAX_VALUE - lifetimeSeconds)
    return nowEpochSeconds + lifetimeSeconds
}

private fun isProtocolBase64UrlCharacter(character: Char): Boolean =
    character in 'A'..'Z' || character in 'a'..'z' || character in '0'..'9' ||
        character == '-' || character == '_'
