package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import java.net.URI
import java.security.MessageDigest

internal fun validStreamObservationUrl(raw: String): Boolean =
    raw.toByteArray(Charsets.UTF_8).size <= 8192 && !raw.any { it < ' ' || it == '\u007f' || it == '\\' } &&
        runCatching {
            URI(raw).let {
                it.scheme in setOf("http", "https") && !it.host.isNullOrEmpty() &&
                    it.fragment == null && (it.port == -1 || it.port in 1..65535)
            }
        }.getOrDefault(false)

/** Local provider row IDs differ between installations; catalog IDs need their catalog base too. */
internal fun streamObservationProviderId(
    media: MediaEntry?,
    provider: ProviderProfile?,
    installationId: String,
    managedProviderId: String? = null,
): String {
    val serverId = media?.metadata?.get(CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID)
    val identity = if (provider?.type == ProviderType.CATALOG_SERVER && serverId != null) {
        "catalog\u0000${provider.serverUrl.trimEnd('/')}\u0000${managedProviderId.orEmpty()}\u0000$serverId"
    } else {
        "local\u0000$installationId\u0000${provider?.id ?: "unknown"}"
    }
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
