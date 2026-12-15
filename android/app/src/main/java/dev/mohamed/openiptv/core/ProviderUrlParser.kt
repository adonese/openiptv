package dev.mohamed.openiptv.core

import dev.mohamed.openiptv.domain.ProviderType
import java.net.URI
import java.net.URLDecoder

data class ProviderUrlHint(
    val type: ProviderType,
    val serverUrl: String = "",
    val playlistUrl: String = "",
    val epgUrl: String = "",
    val username: String = "",
    val password: String = "",
)

object ProviderUrlParser {
    fun parse(raw: String): ProviderUrlHint? {
        for (value in normalizeInputCandidates(raw)) {
            parseCandidate(value)?.let { return it }
        }
        return null
    }

    private fun parseCandidate(value: String): ProviderUrlHint? {
        if (value.isBlank()) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") return null
        val path = uri.path.orEmpty().trimEnd('/')
        val query = parseQuery(uri.rawQuery.orEmpty())
        val username = query["username"].orEmpty()
        val password = query["password"].orEmpty()
        val serverUrl = serverRoot(uri).ifBlank { return null }

        val endpoint = xtreamEndpoint(path)
        val streamCredentials = xtreamPathCredentials(uri)
        return when {
            endpoint != null && username.isNotBlank() && password.isNotBlank() -> xtreamHint(
                serverUrl = serverUrl,
                username = username,
                password = password,
                playlistUrl = if (endpoint == "get.php") value else "",
            )
            streamCredentials != null -> xtreamHint(
                serverUrl = streamCredentials.serverUrl,
                username = streamCredentials.username,
                password = streamCredentials.password,
            )
            isM3uPlaylist(path) -> ProviderUrlHint(
                type = ProviderType.M3U,
                playlistUrl = value,
            )
            else -> null
        }
    }

    private fun normalizeInputCandidates(raw: String): List<String> {
        val value = UrlTools.decodeCommonUrlArtifacts(raw).trim()
        if (value.isBlank()) return emptyList()
        val httpCandidates = embeddedHttpUrlRegex.findAll(value)
            .map { UrlCandidate(it.range, it.value.cleanUrlCandidate()) }
            .toList()
        val schemelessCandidates = embeddedSchemelessUrlRegex.findAll(value)
            .mapNotNull { match ->
                val group = match.groups[1] ?: return@mapNotNull null
                val range = group.range
                if (httpCandidates.any { it.range overlaps range }) null else UrlCandidate(range, "http://${group.value.cleanUrlCandidate()}")
            }
            .toList()
        val embeddedCandidates = (httpCandidates + schemelessCandidates)
            .sortedBy { it.range.first }
            .map(UrlCandidate::value)
            .distinct()
        if (embeddedCandidates.isNotEmpty()) return embeddedCandidates
        val candidate = value.cleanUrlCandidate()
        if (candidate.startsWith("http://", ignoreCase = true) || candidate.startsWith("https://", ignoreCase = true)) return listOf(candidate)
        if ("://" in candidate) return emptyList()
        return listOf("http://$candidate")
    }

    private fun xtreamEndpoint(path: String): String? {
        val endpoint = path.substringAfterLast('/').lowercase()
        return endpoint.takeIf { it == "get.php" || it == "player_api.php" || it == "xmltv.php" }
    }

    private fun xtreamPathCredentials(uri: URI): XtreamPathCredentials? {
        val authority = uri.rawAuthority.orEmpty()
        if (authority.isBlank()) return null
        val segments = uri.rawPath.orEmpty()
            .trim('/')
            .split('/')
            .filter(String::isNotBlank)
        val markerIndex = segments.indexOfFirst { it.lowercase() in xtreamStreamMarkers }
        if (markerIndex < 0 || segments.size <= markerIndex + 2) return null

        val username = decode(segments[markerIndex + 1])
        val password = decode(segments[markerIndex + 2])
        if (username.isBlank() || password.isBlank()) return null

        val base = "${uri.scheme}://$authority"
        val prefix = segments.take(markerIndex).joinToString("/")
        val serverUrl = if (prefix.isBlank()) base else "$base/$prefix"
        return XtreamPathCredentials(
            serverUrl = serverUrl.trimEnd('/'),
            username = username,
            password = password,
        )
    }

    private fun isM3uPlaylist(path: String): Boolean {
        val extension = UrlTools.extension(path)
        return extension == "m3u" || extension == "m3u8"
    }

    private fun serverRoot(uri: URI): String {
        val authority = uri.rawAuthority.orEmpty()
        if (authority.isBlank()) return ""
        val base = "${uri.scheme}://$authority"
        val path = uri.path.orEmpty()
        val prefix = path.substringBeforeLast('/', "")
        return (base + prefix).trimEnd('/')
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split('&').mapNotNull { token ->
            val separator = token.indexOf('=')
            if (separator <= 0) null else decode(token.substring(0, separator)).lowercase() to decode(token.substring(separator + 1))
        }.toMap()
    }

    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

    private fun String.cleanUrlCandidate(): String =
        trim().trimEnd(',', '.', ';', ')', ']', '}', '>', '"', '\'')

    private infix fun IntRange.overlaps(other: IntRange): Boolean =
        first <= other.last && other.first <= last

    private fun xtreamHint(
        serverUrl: String,
        username: String,
        password: String,
        playlistUrl: String = "",
    ): ProviderUrlHint = ProviderUrlHint(
        type = ProviderType.XTREAM,
        serverUrl = serverUrl,
        playlistUrl = playlistUrl,
        username = username,
        password = password,
        epgUrl = "$serverUrl/xmltv.php?username=${UrlTools.encode(username)}&password=${UrlTools.encode(password)}",
    )

    private data class XtreamPathCredentials(
        val serverUrl: String,
        val username: String,
        val password: String,
    )

    private data class UrlCandidate(
        val range: IntRange,
        val value: String,
    )

    private val xtreamStreamMarkers = setOf("live", "movie", "series", "timeshift")
    private val embeddedHttpUrlRegex = Regex("""https?://[^\s"'<>\[\]{}]+""", RegexOption.IGNORE_CASE)
    private val embeddedSchemelessUrlRegex = Regex(
        """(?<![A-Za-z0-9+.-])((?:(?:[A-Za-z0-9-]+\.)+[A-Za-z]{2,}|localhost|\d{1,3}(?:\.\d{1,3}){3})(?::\d{1,5})?/[^\s"'<>\[\]{}]+)""",
        RegexOption.IGNORE_CASE,
    )
}
