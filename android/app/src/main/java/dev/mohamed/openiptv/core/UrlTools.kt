package dev.mohamed.openiptv.core

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

object UrlTools {
    fun normalizeServerUrl(raw: String): String {
        val value = raw.trim().trimEnd('/')
        if (value.isBlank()) return ""
        return if (value.startsWith("http://", true) || value.startsWith("https://", true)) value else "http://$value"
    }

    fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    /** RFC 3986 path-segment encoding; form-style `+` is never valid as a space in a path. */
    fun encodePathSegment(value: String): String = encode(value).replace("+", "%20")

    fun appendQuery(url: String, params: Map<String, String>): String {
        if (params.isEmpty()) return url
        val separator = if ('?' in url) '&' else '?'
        return url + separator + params.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }
    }

    fun resolve(base: String, child: String): String = runCatching { URI(base).resolve(child).toString() }.getOrDefault(child)

    fun decodeCommonUrlEntities(raw: String): String =
        urlEntityReplacements.fold(raw) { value, (pattern, replacement) -> pattern.replace(value, replacement) }

    fun decodeCommonUrlArtifacts(raw: String): String =
        urlArtifactReplacements.fold(decodeCommonUrlEntities(raw)) { value, (pattern, replacement) ->
            pattern.replace(value, replacement)
        }

    fun cleanArtworkUrl(raw: String): String {
        val value = decodeCommonUrlArtifacts(raw).trim().trim('"', '\'', '<', '>')
        if (value.isBlank() || value.isPlaceholderArtworkValue()) return ""
        return value.replace(" ", "%20")
    }

    fun loadableArtworkUrl(raw: String): String {
        val value = cleanArtworkUrl(raw)
        if (value.isBlank()) return ""
        val normalized = if (value.startsWith("//")) "https:$value" else value
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return ""
        val scheme = uri.scheme?.lowercase().orEmpty()
        return when (scheme) {
            "http", "https" -> normalized.takeIf { !uri.host.isNullOrBlank() }.orEmpty()
            "content" -> normalized.takeIf { !uri.authority.isNullOrBlank() }.orEmpty()
            "file" -> normalized.takeIf { !uri.path.isNullOrBlank() }.orEmpty()
            "android.resource" -> normalized.takeIf { uri.schemeSpecificPart.isNotBlank() }.orEmpty()
            else -> ""
        }
    }

    fun normalizeArtworkUrl(base: String, raw: String, tmdbPath: Boolean = false): String {
        val value = cleanArtworkUrl(raw)
        if (value.isBlank()) return ""
        if (value.startsWith("//")) return "${baseScheme(base) ?: "https"}:$value"
        if (value.hasUriScheme()) return value
        if (tmdbPath) {
            tmdbImageUrl(value)?.let { return it }
        }
        return if (base.isBlank()) "" else resolve(base, value)
    }

    fun extension(url: String): String {
        val value = url.trim()
        if (value.isEmpty()) return ""
        val path = runCatching { URI(value).path }.getOrNull() ?: fallbackPath(value)
        val segment = path.orEmpty().substringAfterLast('/')
        val extension = segment.substringAfterLast('.', "").lowercase()
        return extension.takeIf(safePathExtensions::contains).orEmpty()
    }

    fun mimeType(url: String, extension: String = ""): String? =
        mimeTypeForExtension(extension) ?: mimeTypeForExtension(extension(url)) ?: mimeTypeForExtension(queryFormatHint(url))

    fun playbackMimeType(url: String, fallbackExtension: String = ""): String? =
        mimeTypeForExtension(extension(url))
            ?: mimeTypeForExtension(queryFormatHint(url))
            ?: mimeTypeForExtension(fallbackExtension)

    private fun mimeTypeForExtension(extension: String): String? = when (extension.trim().trimStart('.').lowercase()) {
        "m3u8" -> "application/x-mpegURL"
        "mpd" -> "application/dash+xml"
        "ism", "isml" -> "application/vnd.ms-sstr+xml"
        "ts", "mpegts" -> "video/mp2t"
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "wav" -> "audio/wav"
        else -> null
    }

    private fun queryFormatHint(url: String): String {
        val query = url.substringAfter('?', missingDelimiterValue = "").substringBefore('#')
        if (query.isBlank()) return ""
        return query.split('&').asSequence()
            .mapNotNull { token ->
                val separator = token.indexOf('=')
                if (separator <= 0) null else token.substring(0, separator) to token.substring(separator + 1)
            }
            .mapNotNull { (name, value) -> streamFormatHint(name, value) }
            .firstOrNull()
            .orEmpty()
    }

    private fun streamFormatHint(name: String, value: String): String? {
        val key = name.trim().lowercase()
        if (key !in streamFormatHintKeys) return null
        val cleanValue = runCatching {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        }.getOrDefault(value)
            .trim()
            .trimStart('.')
            .lowercase()
        return when (cleanValue) {
            "hls" -> "m3u8"
            "dash" -> "mpd"
            "mpeg-ts", "mpegts" -> "ts"
            "m3u8", "mpd", "ism", "isml", "ts", "mp4", "m4v", "mkv", "webm" -> cleanValue
            else -> null
        }
    }
}

private fun fallbackPath(value: String): String {
    val withoutQuery = value.substringBefore('#').substringBefore('?')
    if ("://" !in withoutQuery) return withoutQuery
    return withoutQuery.substringAfter("://").substringAfter('/', "")
}

private val safePathExtensions = setOf(
    "aac", "avi", "bmp", "flac", "flv", "gif", "ism", "isml", "jpeg", "jpg", "m3u", "m3u8",
    "m4a", "m4v", "mkv", "mov", "mp3", "mp4", "mpd", "mpeg", "mpegts", "mpg", "oga", "ogg",
    "opus", "png", "ts", "wav", "webm", "webp",
)

private val streamFormatHintKeys = setOf("output", "format", "ext", "extension", "container", "container_extension")

private fun String.hasUriScheme(): Boolean {
    val separator = indexOf(':')
    if (separator <= 0) return false
    if (!this[0].isLetter()) return false
    return take(separator).all { it.isLetterOrDigit() || it == '+' || it == '.' || it == '-' }
}

private fun String.isPlaceholderArtworkValue(): Boolean {
    val value = lowercase().trim().trimEnd('/')
    return value in setOf(
        "-",
        "--",
        "0",
        "null",
        "none",
        "n/a",
        "na",
        "noimage",
        "no-image",
        "no_image",
        "placeholder",
        "http:",
        "https:",
        "http://",
        "https://",
    )
}

private fun isTmdbImagePath(value: String): Boolean {
    if (!value.startsWith("/") || value.drop(1).contains("/")) return false
    return UrlTools.extension(value) in setOf("jpg", "jpeg", "png", "webp")
}

private fun tmdbImageUrl(value: String): String? {
    if (value.startsWith("/t/p/") && UrlTools.extension(value) in setOf("jpg", "jpeg", "png", "webp")) {
        return "https://image.tmdb.org$value"
    }
    return if (isTmdbImagePath(value)) "https://image.tmdb.org/t/p/w780$value" else null
}

private fun baseScheme(base: String): String? =
    runCatching { URI(base).scheme?.takeIf { it == "http" || it == "https" } }.getOrNull()

private val urlEntityReplacements = listOf(
    Regex("&amp;", RegexOption.IGNORE_CASE) to "&",
    Regex("&#38;", RegexOption.IGNORE_CASE) to "&",
    Regex("&#x26;", RegexOption.IGNORE_CASE) to "&",
    Regex("&quot;", RegexOption.IGNORE_CASE) to "\"",
    Regex("&#34;", RegexOption.IGNORE_CASE) to "\"",
    Regex("&apos;", RegexOption.IGNORE_CASE) to "'",
    Regex("&#39;", RegexOption.IGNORE_CASE) to "'",
    Regex("&lt;", RegexOption.IGNORE_CASE) to "<",
    Regex("&#60;", RegexOption.IGNORE_CASE) to "<",
    Regex("&gt;", RegexOption.IGNORE_CASE) to ">",
    Regex("&#62;", RegexOption.IGNORE_CASE) to ">",
)

private val urlArtifactReplacements = listOf(
    Regex("""\\/""") to "/",
    Regex("\\\\\"") to "\"",
    Regex("""\\'""") to "'",
    Regex("""\\u002f""", RegexOption.IGNORE_CASE) to "/",
    Regex("""\\u0022""", RegexOption.IGNORE_CASE) to "\"",
    Regex("""\\u0027""", RegexOption.IGNORE_CASE) to "'",
    Regex("""\\u003a""", RegexOption.IGNORE_CASE) to ":",
    Regex("""\\u003f""", RegexOption.IGNORE_CASE) to "?",
    Regex("""\\u003d""", RegexOption.IGNORE_CASE) to "=",
    Regex("""\\u0026""", RegexOption.IGNORE_CASE) to "&",
)

object AdultClassifier {
    private val tokens = setOf(
        "adult", "xxx", "porn", "erotic", "18+", "+18", "playboy", "private spice",
        "للكبار", "بالغين", "اباحي", "إباحي", "اباحية", "إباحية",
        "adulte", "porno", "erotique", "erótico", "erotico", "erwachsene", "erotik",
        "взросл", "порно", "成人", "情色", "성인",
    )

    fun isAdult(vararg values: String): Boolean {
        val text = values.joinToString(" ").lowercase()
        return tokens.any { token -> text.contains(token) }
    }
}
