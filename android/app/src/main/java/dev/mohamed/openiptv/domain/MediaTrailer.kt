package dev.mohamed.openiptv.domain

import java.net.URI
import java.util.Locale

/**
 * The catalog's `metadata.trailer`, a bare YouTube video key ("dQw4w9WgXcQ"). The catalog client
 * flattens the media `metadata` object into [MediaEntry.metadata], so the key arrives under this
 * name and survives in the local cache with the rest of the map.
 */
internal const val MEDIA_TRAILER_METADATA = "trailer"

/** The title's YouTube trailer key, or null when the catalog has none or sent something else. */
internal val MediaEntry.trailerYouTubeKey: String?
    get() = youTubeTrailerKey(metadata[MEDIA_TRAILER_METADATA])

/**
 * A YouTube video key from a bare key, or from a youtube.com/watch or youtu.be link. Anything
 * else (a search page, another host, a malformed key) has no trailer.
 */
internal fun youTubeTrailerKey(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    if (YOUTUBE_KEY.matches(value)) return value
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) return null
    val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.")?.removePrefix("m.") ?: return null
    val key = when (host) {
        "youtu.be" -> uri.path.orEmpty().removePrefix("/")
        "youtube.com" -> if (uri.path == "/watch") {
            uri.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("v=") }?.removePrefix("v=")
        } else null
        else -> null
    }
    return key?.takeIf(YOUTUBE_KEY::matches)
}

/** The page an ACTION_VIEW intent opens: the YouTube app when installed, else a browser. */
internal fun youTubeWatchUrl(key: String): String = "https://www.youtube.com/watch?v=$key"

private val YOUTUBE_KEY = Regex("^[A-Za-z0-9_-]{11}$")
