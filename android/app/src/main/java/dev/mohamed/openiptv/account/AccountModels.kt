package dev.mohamed.openiptv.account

import java.net.URI
import org.json.JSONArray
import org.json.JSONObject

data class DeviceAuthorization(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String,
    val expiresInSeconds: Long,
    val intervalSeconds: Long,
    val issuedAtEpochSeconds: Long = System.currentTimeMillis() / 1000,
) {
    init {
        require(deviceCode.isNotBlank() && deviceCode.length <= 8192) {
            "Device authorization response is invalid"
        }
        require(userCode.isNotBlank() && userCode.length <= 128) {
            "Device authorization response is invalid"
        }
        require(isCredentialFreeHttpsUrl(verificationUri, allowQuery = true)) {
            "Device verification URL is invalid"
        }
        require(isCredentialFreeHttpsUrl(verificationUriComplete, allowQuery = true)) {
            "Complete device verification URL is invalid"
        }
        require(expiresInSeconds in 1..86_400 && intervalSeconds in 1..300) {
            "Device authorization lifetime is invalid"
        }
        require(issuedAtEpochSeconds > 0) { "Device authorization issue time is invalid" }
    }

    val expiresAtEpochSeconds: Long
        get() = issuedAtEpochSeconds + expiresInSeconds

    override fun toString(): String =
        "DeviceAuthorization(deviceCode=<redacted>, userCode=<redacted>, " +
            "verificationUri=<redacted>, expiresInSeconds=$expiresInSeconds, " +
            "intervalSeconds=$intervalSeconds)"
}

data class TokenBundle(
    val clientId: String,
    val accessToken: String,
    val refreshToken: String?,
    val idToken: String?,
    val tokenType: String,
    val scope: String?,
    val accessExpiresAtEpochSeconds: Long,
    val refreshExpiresAtEpochSeconds: Long?,
) {
    init {
        require(clientId.isNotBlank() && clientId.length <= 128) { "Token client is invalid" }
        require(accessToken.isNotBlank() && accessToken.length <= MAX_TOKEN_CHARS) {
            "Access token is invalid"
        }
        require(refreshToken == null || refreshToken.isNotBlank() && refreshToken.length <= MAX_TOKEN_CHARS) {
            "Refresh token is invalid"
        }
        require(idToken == null || idToken.isNotBlank() && idToken.length <= MAX_TOKEN_CHARS) {
            "Identity token is invalid"
        }
        require(tokenType.equals("Bearer", ignoreCase = true)) { "Unsupported token type" }
        require(scope == null || scope.length <= 4096 && '\r' !in scope && '\n' !in scope) {
            "Token scope is invalid"
        }
        require(accessExpiresAtEpochSeconds > 0) { "Access token expiry is invalid" }
        require(refreshExpiresAtEpochSeconds == null || refreshExpiresAtEpochSeconds > 0) {
            "Refresh token expiry is invalid"
        }
    }

    fun accessNeedsRefresh(nowEpochSeconds: Long = System.currentTimeMillis() / 1000): Boolean =
        accessExpiresAtEpochSeconds <= nowEpochSeconds + ACCESS_REFRESH_MARGIN_SECONDS

    fun toJson(): JSONObject = JSONObject().apply {
        put("client_id", clientId)
        put("access_token", accessToken)
        putOpt("refresh_token", refreshToken)
        putOpt("id_token", idToken)
        put("token_type", tokenType)
        putOpt("scope", scope)
        put("access_expires_at", accessExpiresAtEpochSeconds)
        putOpt("refresh_expires_at", refreshExpiresAtEpochSeconds)
    }

    override fun toString(): String =
        "TokenBundle(clientId=$clientId, accessToken=<redacted>, refreshToken=<redacted>, " +
            "idToken=<redacted>, tokenType=$tokenType, scope=<redacted>, " +
            "accessExpiresAtEpochSeconds=$accessExpiresAtEpochSeconds, " +
            "refreshExpiresAtEpochSeconds=$refreshExpiresAtEpochSeconds)"

    companion object {
        private const val MAX_TOKEN_CHARS = 128 * 1024
        private const val ACCESS_REFRESH_MARGIN_SECONDS = 45L

        fun fromJson(json: JSONObject): TokenBundle = TokenBundle(
            clientId = json.requiredString("client_id", 128),
            accessToken = json.requiredString("access_token", MAX_TOKEN_CHARS),
            refreshToken = json.optionalString("refresh_token", MAX_TOKEN_CHARS),
            idToken = json.optionalString("id_token", MAX_TOKEN_CHARS),
            tokenType = json.optionalString("token_type", 32) ?: "Bearer",
            scope = json.optionalString("scope", 4096),
            accessExpiresAtEpochSeconds = json.requiredLong("access_expires_at"),
            refreshExpiresAtEpochSeconds = json.optionalPositiveLong("refresh_expires_at"),
        )
    }
}

data class RemoteProviderProfile(
    val id: String,
    val displayName: String,
    val kind: String,
    val endpoint: String,
    val username: String,
    val password: String,
    val extra: Map<String, String>,
    val revision: Long,
) {
    init {
        require(id.isNotBlank() && id.length <= 128) { "Provider ID is invalid" }
        require(displayName.isNotBlank() && displayName.length <= 256) { "Provider name is invalid" }
        require(kind.matches(Regex("[a-z][a-z0-9_-]{0,63}"))) { "Provider kind is invalid" }
        require(isProviderEndpoint(endpoint)) { "Provider endpoint is invalid" }
        require(username.length <= 4096 && password.length <= 16_384) {
            "Provider credential is invalid"
        }
        require(extra.size <= 128 && extra.all { (key, value) ->
            key.isNotBlank() && key.length <= 256 && value.length <= 16_384
        }) { "Provider options are invalid" }
        require(revision > 0) { "Provider revision is invalid" }
    }

    /** Snapshot used only inside the encrypted local account store. */
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("display_name", displayName)
        put("kind", kind)
        put("endpoint", endpoint)
        put("username", username)
        put("password", password)
        put("revision", revision)
        put("extra", JSONObject(extra))
    }

    override fun toString(): String =
        "RemoteProviderProfile(id=$id, displayName=<redacted>, kind=$kind, " +
            "endpoint=<redacted>, username=<redacted>, password=<redacted>, " +
            "extra=<redacted>, revision=$revision)"

    companion object {
        fun fromJson(json: JSONObject): RemoteProviderProfile {
            val configuration = json.requiredObject("configuration")
            return fromObjects(json, configuration)
        }

        fun fromSnapshot(json: JSONObject): RemoteProviderProfile = fromObjects(json, json)

        private fun fromObjects(
            provider: JSONObject,
            configuration: JSONObject,
        ): RemoteProviderProfile = RemoteProviderProfile(
            id = provider.requiredString("id", 128),
            displayName = provider.requiredString("display_name", 256),
            kind = provider.requiredString("kind", 64),
            endpoint = configuration.requiredString("endpoint", 4096).trim(),
            username = configuration.optionalString("username", 4096).orEmpty(),
            password = configuration.optionalString("password", 16_384).orEmpty(),
            extra = configuration.optionalStringMap("extra"),
            revision = provider.requiredLong("revision"),
        )
    }
}

data class AccountBootstrap(
    val accountSubject: String,
    val accountName: String?,
    val accountEmail: String?,
    val providers: List<RemoteProviderProfile>,
    val providerSetupUrl: String,
    val syncVersion: Int,
) {
    override fun toString(): String =
        "AccountBootstrap(account=<redacted>, providers=${providers.size}, " +
            "providerSetupUrl=<redacted>, syncVersion=$syncVersion)"

    companion object {
        fun parse(raw: String): AccountBootstrap {
            if (raw.length > MAX_BOOTSTRAP_CHARS) throw AccountPayloadException()
            return try {
                val root = JSONObject(raw)
                val syncVersion = root.requiredLong("sync_version")
                require(syncVersion == SUPPORTED_SYNC_VERSION.toLong())
                val account = root.requiredObject("account")
                val subject = account.requiredString("subject", 1024)
                val providerArray = root.requiredArray("providers")
                require(providerArray.length() <= MAX_PROVIDERS)
                val providers = buildList(providerArray.length()) {
                    repeat(providerArray.length()) { index ->
                        add(RemoteProviderProfile.fromJson(providerArray.getJSONObject(index)))
                    }
                }
                require(providers.map(RemoteProviderProfile::id).toSet().size == providers.size)
                val setupUrl = root.requiredString("provider_setup_url", 4096)
                require(isCredentialFreeHttpsUrl(setupUrl, allowQuery = true))
                AccountBootstrap(
                    accountSubject = subject,
                    accountName = account.optionalString("name", 1024),
                    accountEmail = account.optionalString("email", 1024),
                    providers = providers,
                    providerSetupUrl = setupUrl,
                    syncVersion = syncVersion.toInt(),
                )
            } catch (_: AccountPayloadException) {
                throw AccountPayloadException()
            } catch (_: Exception) {
                throw AccountPayloadException()
            }
        }

        private const val SUPPORTED_SYNC_VERSION = 1
        private const val MAX_PROVIDERS = 100
        private const val MAX_BOOTSTRAP_CHARS = 1024 * 1024
    }
}

sealed interface TokenPollResult {
    data class Authorized(val tokens: TokenBundle) : TokenPollResult
    data object Pending : TokenPollResult
    data object SlowDown : TokenPollResult
    data object Denied : TokenPollResult
    data object Expired : TokenPollResult
    data class Failed(val message: String, val retryable: Boolean) : TokenPollResult
}

internal class AccountPayloadException : IllegalArgumentException("Account response is invalid")

private fun JSONObject.requiredObject(name: String): JSONObject =
    opt(name) as? JSONObject ?: throw AccountPayloadException()

private fun JSONObject.requiredArray(name: String): JSONArray =
    opt(name) as? JSONArray ?: throw AccountPayloadException()

internal fun JSONObject.requiredString(name: String, maxLength: Int): String {
    val value = opt(name) as? String ?: throw AccountPayloadException()
    if (value.isBlank() || value.length > maxLength || '\u0000' in value) throw AccountPayloadException()
    return value
}

internal fun JSONObject.optionalString(name: String, maxLength: Int): String? {
    val raw = opt(name)
    if (raw == null || raw == JSONObject.NULL) return null
    val value = raw as? String ?: throw AccountPayloadException()
    if (value.isBlank()) return null
    if (value.length > maxLength || '\u0000' in value) throw AccountPayloadException()
    return value
}

internal fun JSONObject.requiredLong(name: String): Long {
    val raw = opt(name) ?: throw AccountPayloadException()
    val encoded = when (raw) {
        is Byte, is Short, is Int, is Long -> raw.toString()
        else -> throw AccountPayloadException()
    }
    return encoded.toLongOrNull() ?: throw AccountPayloadException()
}

private fun JSONObject.optionalPositiveLong(name: String): Long? {
    val raw = opt(name)
    if (raw == null || raw == JSONObject.NULL) return null
    val value = when (raw) {
        is Byte, is Short, is Int, is Long -> raw.toString().toLongOrNull()
        else -> null
    } ?: throw AccountPayloadException()
    return value.takeIf { it > 0 }
}

private fun JSONObject.optionalStringMap(name: String): Map<String, String> {
    val raw = opt(name)
    if (raw == null || raw == JSONObject.NULL) return emptyMap()
    val json = raw as? JSONObject ?: throw AccountPayloadException()
    if (json.length() > 128) throw AccountPayloadException()
    return buildMap {
        for (key in json.keys()) {
            if (key.isBlank() || key.length > 256) throw AccountPayloadException()
            val value = json.opt(key) as? String ?: throw AccountPayloadException()
            if (value.length > 16_384 || '\u0000' in value) throw AccountPayloadException()
            put(key, value)
        }
    }
}

private fun isProviderEndpoint(value: String): Boolean {
    if (value.length !in 8..4096 || value != value.trim() || '\\' in value) return false
    val uri = runCatching { URI(value) }.getOrNull() ?: return false
    return uri.scheme in setOf("http", "https") &&
        !uri.host.isNullOrBlank() &&
        uri.rawUserInfo == null &&
        uri.rawFragment == null
}

internal fun isCredentialFreeHttpsUrl(value: String, allowQuery: Boolean): Boolean {
    if (value.length !in 12..4096 || value != value.trim() || '\\' in value) return false
    if (!value.all { it.code in 0x21..0x7e }) return false
    val uri = runCatching { URI(value) }.getOrNull() ?: return false
    return uri.scheme == "https" &&
        !uri.host.isNullOrBlank() &&
        uri.rawUserInfo == null &&
        uri.rawFragment == null &&
        (allowQuery || uri.rawQuery == null)
}
