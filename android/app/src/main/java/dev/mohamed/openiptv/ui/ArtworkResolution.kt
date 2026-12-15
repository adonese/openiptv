package dev.mohamed.openiptv.ui

import java.net.URI

/** Upgrade only the known unsigned TMDB image path; preserve arbitrary/signed provider URLs. */
internal fun highResolutionArtworkUrl(model: String, requiredWidth: Int): String {
    val uri = runCatching { URI(model) }.getOrNull() ?: return model
    if (!uri.host.equals("image.tmdb.org", true) || uri.rawQuery != null || uri.rawFragment != null) return model
    val match = Regex("^/t/p/(w[0-9]+|original)/([^/]+)$").matchEntire(uri.path.orEmpty()) ?: return model
    val current = match.groupValues[1]
    if (current == "original") return model
    val width = current.removePrefix("w").toIntOrNull() ?: return model
    val target = when {
        requiredWidth <= 500 -> 500
        requiredWidth <= 780 -> 780
        requiredWidth <= 1280 -> 1280
        else -> null
    }
    if (width >= (target ?: requiredWidth)) return model
    // Large TV backgrounds need the original source; Coil still decodes to the view size.
    val rendition = target?.let { "w$it" } ?: "original"
    return URI(uri.scheme, uri.authority, "/t/p/$rendition/${match.groupValues[2]}", null, null).toASCIIString()
}

internal fun artworkNeedsLargerSource(width: Int, height: Int, targetWidth: Int, targetHeight: Int, crop: Boolean): Boolean {
    if (width <= 0 || height <= 0 || targetWidth <= 0 || targetHeight <= 0) return false
    val x = targetWidth.toFloat() / width
    val y = targetHeight.toFloat() / height
    return (if (crop) maxOf(x, y) else minOf(x, y)) > 1.25f
}
