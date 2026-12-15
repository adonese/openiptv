package dev.mohamed.openiptv.ui

import coil3.network.NetworkHeaders
import dev.mohamed.openiptv.core.UrlTools
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

internal data class ArtworkRequestKey(
    val model: String,
    val headers: Map<String, String>,
) {
    val cacheKey: String = artworkCacheKey(model, headers)
}

internal fun artworkRequestKey(model: String, headers: Map<String, String>): ArtworkRequestKey =
    ArtworkRequestKey(model = UrlTools.loadableArtworkUrl(model), headers = headers.cleanArtworkHeaders())

internal fun artworkHeadersForRequest(
    model: String,
    headers: Map<String, String>,
    sourceUrl: String,
): Map<String, String> {
    val cleanModel = UrlTools.loadableArtworkUrl(model)
    if (cleanModel.isBlank()) return emptyMap()
    val cleaned = headers.cleanArtworkHeaders()
    if (cleaned.isEmpty() || sameHttpOrigin(cleanModel, sourceUrl)) return cleaned
    return cleaned.filterKeys { key -> !key.isSensitiveCrossOriginArtworkHeader() }
}

internal fun Map<String, String>.toArtworkNetworkHeaders(): NetworkHeaders? {
    val cleaned = cleanArtworkHeaders()
    if (cleaned.isEmpty()) return null
    return NetworkHeaders.Builder().apply {
        cleaned.forEach { (name, value) -> set(name, value) }
    }.build()
}

internal fun artworkCacheKey(model: String, headers: Map<String, String>): String {
    if (model.isBlank()) return ""
    val headerKey = headers.entries
        .sortedWith(compareBy<Map.Entry<String, String>> { it.key.lowercase(Locale.ROOT) }.thenBy { it.key })
        .joinToString(separator = "&") { (name, value) -> "${name.length}:$name=${value.length}:$value" }
    return "artwork:${sha256("$model#$headerKey")}"
}

private fun sha256(value: String): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte -> "%02x".format(byte) }

private fun Map<String, String>.cleanArtworkHeaders(): Map<String, String> =
    entries.mapNotNull { (name, value) ->
        val cleanName = name.trim()
        val cleanValue = value.trim()
        if (cleanName.isBlank() || cleanValue.isBlank()) null else cleanName to cleanValue
    }.toMap()

private fun sameHttpOrigin(left: String, right: String): Boolean {
    val leftUri = httpUri(left) ?: return false
    val rightUri = httpUri(right) ?: return false
    return leftUri.scheme.equals(rightUri.scheme, ignoreCase = true) &&
        leftUri.host.equals(rightUri.host, ignoreCase = true) &&
        leftUri.resolvedPort() == rightUri.resolvedPort()
}

private fun httpUri(value: String): URI? =
    runCatching { URI(value) }
        .getOrNull()
        ?.takeIf { uri -> uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true) }
        ?.takeIf { uri -> !uri.host.isNullOrBlank() }

private fun URI.resolvedPort(): Int =
    if (port >= 0) port else when (scheme.lowercase(Locale.ROOT)) {
        "http" -> 80
        "https" -> 443
        else -> -1
    }

private fun String.isSensitiveCrossOriginArtworkHeader(): Boolean {
    val name = trim().lowercase(Locale.ROOT)
    return name in sensitiveCrossOriginArtworkHeaders ||
        name.startsWith("x-emby-") ||
        name.startsWith("x-jellyfin-")
}

private val sensitiveCrossOriginArtworkHeaders = setOf(
    "authorization",
    "cookie",
    "origin",
    "proxy-authorization",
    "referer",
    "set-cookie",
    "x-emby-authorization",
    "x-emby-token",
)
