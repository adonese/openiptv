package dev.mohamed.openiptv.account

import dev.mohamed.openiptv.data.ProviderConfiguration
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import java.net.IDN
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONObject

/** Credential-free review model shown before any local provider is uploaded. */
data class ProviderAdoptionPreview(
    val localProviderId: Long,
    val localConfigurationRevision: Long,
    val displayName: String,
    val kind: String,
    val sanitizedHost: String,
    val confirmationToken: String,
)

internal data class AccountProviderWrite(
    val displayName: String,
    val kind: String,
    val endpoint: String,
    val username: String,
    val password: String,
    val extra: Map<String, String>,
) {
    fun toJson(): String = JSONObject()
        .put("display_name", displayName)
        .put("kind", kind)
        .put(
            "configuration",
            JSONObject()
                .put("endpoint", endpoint)
                .put("username", username)
                .put("password", password)
                .put("extra", JSONObject(extra)),
        )
        .toString()

    fun fingerprint(): String = sha256Hex(
        buildString {
            listOf(displayName, kind, endpoint, username, password).forEach { value ->
                append(value.length).append(':').append(value).append('|')
            }
            extra.toSortedMap().forEach { (key, value) ->
                append(key.length).append(':').append(key).append('|')
                append(value.length).append(':').append(value).append('|')
            }
        },
    ).take(48)

    override fun toString(): String =
        "AccountProviderWrite(displayName=<redacted>, kind=$kind, endpoint=<redacted>, " +
            "username=<redacted>, password=<redacted>, extra=<redacted>)"
}

internal data class PreparedProviderAdoption(
    val preview: ProviderAdoptionPreview,
    val write: AccountProviderWrite,
)

internal fun RemoteProviderProfile.adoptionRequestFingerprint(): String = AccountProviderWrite(
    displayName = displayName.trim(),
    kind = kind.lowercase(Locale.US),
    endpoint = endpoint,
    username = username,
    password = password,
    extra = extra,
).fingerprint()

internal fun pendingAdoptionRemoteCandidates(
    requestFingerprint: String,
    providers: List<RemoteProviderProfile>,
): List<RemoteProviderProfile> = providers.filter {
    it.adoptionRequestFingerprint() == requestFingerprint
}

internal data class AdoptionRecoveryFence(
    val remoteRevision: Long,
    val compensatable: Boolean,
)

/** Never promotes a live/bootstrap revision into an exact-create compensation fence. */
internal fun adoptionRecoveryFence(
    persistedRemoteRevision: Long?,
    persistedCompensatable: Boolean,
    liveRemoteRevision: Long,
): AdoptionRecoveryFence {
    require(liveRemoteRevision > 0L)
    val persisted = persistedRemoteRevision?.takeIf { it > 0L }
    return AdoptionRecoveryFence(
        remoteRevision = persisted ?: liveRemoteRevision,
        compensatable = persistedCompensatable && persisted != null,
    )
}

/** Fixed-length secure-store key; provider database IDs can span the full positive Long range. */
internal fun adoptionCheckpointRecordKey(
    subjectNamespace: String,
    localProviderId: Long,
): String {
    require(subjectNamespace.isAccountPersonalizationNamespace() && localProviderId > 0L)
    return "adp_" + sha256Hex("$subjectNamespace\u0000$localProviderId").take(48)
}

internal fun prepareProviderAdoption(
    subjectNamespace: String,
    configuration: ProviderConfiguration,
): PreparedProviderAdoption? {
    val profile = configuration.profile
    val preview = previewProviderAdoption(subjectNamespace, profile) ?: return null
    if (configuration.credentialsUnavailable) return null
    val uri = canonicalProviderUri(profile.adoptionEndpoint()) ?: return null
    val secrets = configuration.secrets
    val extra = buildMap {
        profile.epgUrl.takeIf(String::isNotBlank)?.let { put("epg_url", it) }
        profile.userAgent.takeIf(String::isNotBlank)?.let { put("user_agent", it) }
        profile.macAddress.takeIf(String::isNotBlank)?.let { put("mac_address", it) }
        secrets.accessToken.takeIf(String::isNotBlank)?.let { put("access_token", it) }
        secrets.userId.takeIf(String::isNotBlank)?.let { put("user_id", it) }
        secrets.customHeaders.toSortedMap(String.CASE_INSENSITIVE_ORDER).forEach { (name, value) ->
            if (SAFE_HEADER_NAME.matches(name) && '\r' !in value && '\n' !in value) {
                put("header.$name", value)
            }
        }
    }
    val write = AccountProviderWrite(
        displayName = profile.name.trim().takeIf(String::isNotEmpty) ?: "IPTV provider",
        kind = preview.kind,
        endpoint = uri.toASCIIString(),
        username = secrets.username,
        password = secrets.password,
        extra = extra,
    )
    return PreparedProviderAdoption(
        preview = preview,
        write = write,
    )
}

/** Builds the review card from the non-secret provider row; the vault is not opened here. */
internal fun previewProviderAdoption(
    subjectNamespace: String,
    profile: ProviderProfile,
): ProviderAdoptionPreview? {
    if (
        !subjectNamespace.isAccountPersonalizationNamespace() ||
        profile.id <= 0L ||
        profile.configurationRevision <= 0L ||
        !profile.enabled
    ) return null
    val endpoint = profile.adoptionEndpoint()
    val uri = canonicalProviderUri(endpoint) ?: return null
    val kind = profile.adoptionKind()
    val confirmationToken = sha256Hex(
        listOf(
            subjectNamespace,
            profile.id.toString(),
            profile.configurationRevision.toString(),
            kind,
            uri.toASCIIString(),
            profile.name,
        ).joinToString("\u0000"),
    ).take(48)
    val safeHost = runCatching { IDN.toUnicode(uri.host) }.getOrDefault(uri.host)
        .lowercase(Locale.US)
        .take(MAX_PREVIEW_HOST_CHARS)
    return ProviderAdoptionPreview(
        localProviderId = profile.id,
        localConfigurationRevision = profile.configurationRevision,
        displayName = profile.name.trim().take(MAX_PREVIEW_NAME_CHARS),
        kind = kind,
        sanitizedHost = safeHost,
        confirmationToken = confirmationToken,
    )
}

private fun ProviderProfile.adoptionEndpoint(): String = when (type) {
    ProviderType.M3U -> playlistUrl
    else -> serverUrl
}.trim()

private fun ProviderProfile.adoptionKind(): String = when (type) {
    ProviderType.XTREAM -> "xtream"
    ProviderType.M3U -> "m3u"
    ProviderType.STALKER -> "stalker"
    ProviderType.JELLYFIN -> "jellyfin"
    ProviderType.CATALOG_SERVER -> "catalog_server"
}

private fun canonicalProviderUri(value: String): URI? {
    if (value.length !in 8..4096 || value != value.trim() || '\\' in value) return null
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    return uri.takeIf {
        it.scheme?.lowercase(Locale.US) in setOf("http", "https") &&
            !it.host.isNullOrBlank() &&
            it.rawUserInfo == null &&
            it.rawFragment == null &&
            it.normalize() == it
    }
}

private fun sha256Hex(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8))
    .joinToString("") { byte -> String.format(Locale.US, "%02x", byte.toInt() and 0xff) }

private val SAFE_HEADER_NAME = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")
private const val MAX_PREVIEW_HOST_CHARS = 253
private const val MAX_PREVIEW_NAME_CHARS = 128
