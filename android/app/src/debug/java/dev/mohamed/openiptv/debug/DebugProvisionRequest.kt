package dev.mohamed.openiptv.debug

import android.content.Intent
import android.util.Base64
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import org.json.JSONObject

internal data class DebugProvisionRequest(
    val providerId: Long?,
    val type: ProviderType,
    val name: String,
    val serverUrl: String,
    val playlistUrl: String,
    val epgUrl: String,
    val userAgent: String,
    val macAddress: String,
    val enabled: Boolean,
    val syncIntervalHours: Int?,
    val syncImmediately: Boolean,
    val secrets: ProviderSecrets,
)

internal fun Intent.debugProvisionRequest(): DebugProvisionRequest {
    val encodedPayload = getStringExtra(DebugProvisionReceiver.PAYLOAD_EXTRA)
        ?.takeIf(String::isNotBlank)
        ?: return legacyDebugProvisionRequest()
    require(encodedPayload.length <= MAX_ENCODED_PAYLOAD_LENGTH) {
        "Debug provisioning payload is too large"
    }
    require(encodedPayload.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
        "Debug provisioning payload is not base64url"
    }
    val decoded = try {
        Base64.decode(encodedPayload, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("Debug provisioning payload is not valid base64url")
    }
    require(decoded.size <= MAX_DECODED_PAYLOAD_LENGTH) {
        "Debug provisioning payload is too large"
    }
    val json = JSONObject(decoded.toString(Charsets.UTF_8))
    require(json.optInt("version", 0) == PAYLOAD_VERSION) {
        "Unsupported debug provisioning payload version"
    }
    return DebugProvisionRequest(
        providerId = json.optLong("providerId", 0L).takeIf { it > 0L },
        type = json.providerType(),
        name = json.string("name"),
        serverUrl = json.string("serverUrl"),
        playlistUrl = json.string("playlistUrl"),
        epgUrl = json.string("epgUrl"),
        userAgent = json.string("userAgent"),
        macAddress = json.string("macAddress"),
        enabled = json.optBoolean("enabled", true),
        syncIntervalHours = json.optIntOrNull("syncIntervalHours")?.coerceIn(1, 24),
        syncImmediately = json.optBoolean("syncImmediately", true),
        secrets = ProviderSecrets(
            username = json.string("username").trim(),
            password = json.string("password"),
            accessToken = json.string("accessToken").trim(),
            userId = json.string("userId").trim(),
            customHeaders = json.stringMap("customHeaders"),
        ),
    )
}

private fun Intent.legacyDebugProvisionRequest(): DebugProvisionRequest = DebugProvisionRequest(
    providerId = getLongExtra("providerId", 0L).takeIf { it > 0L },
    type = getStringExtra("type")
        ?.trim()
        ?.takeIf(String::isNotBlank)
        ?.let(ProviderType::valueOf)
        ?: ProviderType.XTREAM,
    name = stringExtra("name"),
    serverUrl = stringExtra("serverUrl"),
    playlistUrl = stringExtra("playlistUrl"),
    epgUrl = stringExtra("epgUrl"),
    userAgent = stringExtra("userAgent"),
    macAddress = stringExtra("macAddress"),
    enabled = getBooleanExtra("enabled", true),
    syncIntervalHours = if (hasExtra("syncIntervalHours")) {
        getIntExtra("syncIntervalHours", 6).coerceIn(1, 24)
    } else {
        null
    },
    syncImmediately = getBooleanExtra("syncImmediately", true),
    secrets = ProviderSecrets(
        username = stringExtra("username"),
        password = getStringExtra("password").orEmpty(),
        accessToken = stringExtra("accessToken"),
        userId = stringExtra("userId"),
        customHeaders = stringMapExtra("customHeadersJson"),
    ),
)

private fun Intent.stringExtra(name: String): String = getStringExtra(name)?.trim().orEmpty()

private fun Intent.stringMapExtra(name: String): Map<String, String> {
    val raw = getStringExtra(name)?.takeIf(String::isNotBlank) ?: return emptyMap()
    return JSONObject(raw).stringMapContents()
}

private fun JSONObject.providerType(): ProviderType = string("type")
    .takeIf(String::isNotBlank)
    ?.let(ProviderType::valueOf)
    ?: ProviderType.XTREAM

private fun JSONObject.string(name: String): String =
    if (isNull(name)) "" else optString(name, "")

private fun JSONObject.optIntOrNull(name: String): Int? =
    if (has(name) && !isNull(name)) optInt(name) else null

private fun JSONObject.stringMap(name: String): Map<String, String> =
    optJSONObject(name)?.stringMapContents().orEmpty()

private fun JSONObject.stringMapContents(): Map<String, String> = buildMap {
    keys().forEach { key -> put(key, string(key)) }
}

private const val PAYLOAD_VERSION = 1
private const val MAX_DECODED_PAYLOAD_LENGTH = 48 * 1024
private const val MAX_ENCODED_PAYLOAD_LENGTH = 64 * 1024
