package dev.mohamed.openiptv.core

import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import dev.mohamed.openiptv.domain.stableMediaId
import java.io.BufferedReader
import java.io.Reader
import java.security.MessageDigest

internal const val M3U_ENTRY_HEADER_KEYS_METADATA = "m3u:entry_header_keys"
internal const val M3U_DIRECT_PLAYBACK_METADATA = "m3u:direct_playback"

internal fun MediaEntry.isDirectM3uSeries(): Boolean =
    type == ContentType.SERIES && metadata[M3U_DIRECT_PLAYBACK_METADATA].equals("true", ignoreCase = true)

class M3uParser {
    data class Result(val categories: List<Category>, val media: List<MediaEntry>, val epgUrl: String = "")
    data class Summary(val categoryCount: Int, val mediaCount: Int, val epgUrl: String = "")

    private data class Pending(
        val durationSeconds: Long = -1,
        val attributes: Map<String, String> = emptyMap(),
        val title: String = "",
        val group: String = "",
        val options: Map<String, String> = emptyMap(),
        val properties: Map<String, String> = emptyMap(),
        val httpHeaders: Map<String, String> = emptyMap(),
    )

    fun parse(
        providerId: Long,
        reader: Reader,
        defaultHeaders: Map<String, String> = emptyMap(),
        baseUrl: String = "",
    ): Result {
        val categories = mutableListOf<Category>()
        val media = mutableListOf<MediaEntry>()
        val summary = parseStreaming(
            providerId = providerId,
            reader = reader,
            onCategory = { categories += it },
            onMedia = { media += it },
            defaultHeaders = defaultHeaders,
            baseUrl = baseUrl,
        )
        return Result(categories, media, summary.epgUrl)
    }

    fun parseStreaming(
        providerId: Long,
        reader: Reader,
        onCategory: (Category) -> Unit,
        onMedia: (MediaEntry) -> Unit,
        defaultHeaders: Map<String, String> = emptyMap(),
        baseUrl: String = "",
        checkCancelled: () -> Unit = {},
    ): Summary {
        val categories = linkedMapOf<Pair<ContentType, String>, Category>()
        val usedRemoteIds = mutableSetOf<Pair<ContentType, String>>()
        var pending: Pending? = null
        var epgUrl = ""
        var order = 0
        var mediaCount = 0

        BufferedReader(reader).useLines { lines ->
            lines.forEach { raw ->
                checkCancelled()
                val line = raw.trim().removePrefix("\uFEFF")
                when {
                    line.isBlank() -> Unit
                    line.startsWith("#EXTM3U", true) -> {
                        val attrs = parseAttributes(line.substringAfter("#EXTM3U", ""))
                        epgUrl = (attrs["url-tvg"] ?: attrs["x-tvg-url"] ?: attrs["tvg-url"])?.cleanUrlArtifact() ?: epgUrl
                    }
                    line.startsWith("#EXTINF:", true) -> {
                        val payload = line.substringAfter(':')
                        val comma = unquotedComma(payload)
                        val left = if (comma >= 0) payload.substring(0, comma) else payload
                        val fallbackTitle = if (comma >= 0) payload.substring(comma + 1).cleanTextArtifact().ifBlank { "Untitled" } else "Untitled"
                        val duration = left.substringBefore(' ').trim().toLongOrNull() ?: -1
                        val attrs = parseAttributes(left.substringAfter(' ', ""))
                        pending = Pending(
                            durationSeconds = duration,
                            attributes = attrs,
                            title = attrs["tvg-name"].orEmpty().ifBlank { fallbackTitle },
                            group = attrs["group-title"].orEmpty(),
                        )
                    }
                    line.startsWith("#EXTGRP:", true) -> pending = (pending ?: Pending()).copy(group = line.substringAfter(':').cleanTextArtifact())
                    line.startsWith("#EXTVLCOPT:", true) -> parsePair(line.substringAfter(':'))?.let { pair ->
                        val current = pending ?: Pending()
                        pending = current.copy(options = current.options + pair)
                    }
                    line.startsWith("#KODIPROP:", true) -> parsePair(line.substringAfter(':'))?.let { pair ->
                        val current = pending ?: Pending()
                        pending = current.copy(properties = current.properties + pair)
                    }
                    line.startsWith("#EXTHTTP:", true) -> {
                        val current = pending ?: Pending()
                        pending = current.copy(httpHeaders = current.httpHeaders + parseJsonHeaders(line.substringAfter(':')))
                    }
                    line.startsWith('#') -> Unit
                    else -> {
                        val meta = pending ?: Pending(title = nameFromUrl(line))
                        val (rawUrl, pipeHeaders) = splitPipeHeaders(line)
                        val cleanUrl = normalizeStreamUrl(baseUrl, rawUrl.cleanUrlArtifact())
                        val title = meta.title.ifBlank { nameFromUrl(cleanUrl) }
                        val type = inferType(meta.durationSeconds, cleanUrl, meta.group, meta.attributes)
                        val group = meta.group.ifBlank { defaultGroup(type) }
                        val categoryKey = type to group
                        val category = categories.getOrPut(categoryKey) {
                            Category(
                                providerId = providerId,
                                remoteId = sha1("${type.name}|$group"),
                                name = group,
                                type = type,
                                sortOrder = categories.size,
                                locked = AdultClassifier.isAdult(group),
                            ).also(onCategory)
                        }
                        val entryHeaders = buildMap {
                            putAll(meta.httpHeaders)
                            putAll(streamHeaders(meta.properties))
                            meta.options["http-user-agent"]?.let { put("User-Agent", it.cleanHeaderValue()) }
                            meta.options["http-referrer"]?.let { put("Referer", it.cleanHeaderValue()) }
                            meta.options["http-origin"]?.let { put("Origin", it.cleanHeaderValue()) }
                            putAll(pipeHeaders)
                        }
                        val headers = defaultHeaders + entryHeaders
                        val remoteId = uniqueRemoteId(
                            type = type,
                            preferred = meta.attributes["tvg-id"].orEmpty(),
                            fallback = sha1("$cleanUrl|$title"),
                            uniqueSuffix = sha1("$cleanUrl|$title|$mediaCount"),
                            used = usedRemoteIds,
                        )
                        val catchupMode = meta.attributes["catchup"].orEmpty()
                        val catchupSource = meta.attributes["catchup-source"].orEmpty()
                        onMedia(MediaEntry(
                            id = stableMediaId(providerId, type, remoteId),
                            providerId = providerId,
                            remoteId = remoteId,
                            type = type,
                            categoryRemoteId = category.remoteId,
                            name = title,
                            streamUrl = cleanUrl,
                            logoUrl = UrlTools.normalizeArtworkUrl(baseUrl, meta.attributes.artworkAttribute()),
                            genre = meta.attributes["tvg-genre"].orEmpty(),
                            containerExtension = UrlTools.extension(cleanUrl),
                            epgChannelId = meta.attributes["tvg-id"].orEmpty().ifBlank { title },
                            channelNumber = meta.attributes["tvg-chno"]?.toIntOrNull()
                                ?: meta.attributes["channel-number"]?.toIntOrNull()
                                ?: ++order,
                            hasCatchup = (catchupMode.isNotBlank() && !catchupMode.equals("none", true)) || catchupSource.isNotBlank(),
                            catchupSource = catchupSource,
                            catchupDays = meta.attributes["catchup-days"]?.toIntOrNull()
                                ?: meta.attributes["timeshift"]?.toIntOrNull() ?: 0,
                            headers = headers,
                            metadata = buildMap {
                                putAll(meta.attributes)
                                putAll(meta.attributes.m3uTechnicalMetadata(includeFileSize = type != ContentType.LIVE))
                                meta.properties.forEach { (key, value) -> put("kodi:$key", value) }
                                if (entryHeaders.isNotEmpty()) put(M3U_ENTRY_HEADER_KEYS_METADATA, entryHeaders.keys.joinToString(","))
                                if (type == ContentType.SERIES) put(M3U_DIRECT_PLAYBACK_METADATA, "true")
                            },
                            locked = AdultClassifier.isAdult(group, title),
                        ))
                        mediaCount++
                        pending = null
                    }
                }
            }
        }
        return Summary(categories.size, mediaCount, epgUrl)
    }

    fun hasPlayableEntry(reader: Reader): Boolean =
        BufferedReader(reader).useLines { lines ->
            lines.any { raw ->
                val line = raw.trim().removePrefix("\uFEFF")
                line.isNotBlank() && !line.startsWith('#') && line.cleanUrlArtifact().isNotBlank()
            }
        }

    private fun inferType(duration: Long, url: String, group: String, attrs: Map<String, String>): ContentType {
        when (attrs.firstTypeHint()) {
            "movie", "vod", "video" -> return ContentType.MOVIE
            "series", "show" -> return ContentType.SERIES
            "live", "channel", "tv" -> return ContentType.LIVE
        }
        val urlText = url.lowercase()
        if (seriesTypeRegex.containsMatchIn(urlText)) return ContentType.SERIES
        if (movieTypeRegex.containsMatchIn(urlText)) return ContentType.MOVIE
        if (url.hasProgressiveVodHint()) return ContentType.MOVIE

        val groupText = group.lowercase()
        val groupHasMovie = movieTypeRegex.containsMatchIn(groupText)
        val groupHasSeries = seriesTypeRegex.containsMatchIn(groupText)
        when {
            groupHasMovie && !groupHasSeries -> return ContentType.MOVIE
            groupHasSeries && !groupHasMovie -> return ContentType.SERIES
            groupHasMovie && groupHasSeries && duration > 0 -> return ContentType.MOVIE
        }
        if (duration > 0) return ContentType.MOVIE
        return ContentType.LIVE
    }

    private fun Map<String, String>.firstTypeHint(): String =
        typeHintAttributeKeys.firstNotNullOfOrNull { key -> this[key]?.lowercase()?.trim() }.orEmpty()

    private fun Map<String, String>.artworkAttribute(): String =
        artworkAttributeKeys.firstNotNullOfOrNull { key -> this[key]?.takeIf(String::isNotBlank) }.orEmpty()

    private fun Map<String, String>.m3uTechnicalMetadata(includeFileSize: Boolean): Map<String, String> =
        declaredMediaTechnicalMetadata(
            width = firstValue("video-width", "width").toIntOrNull(),
            height = firstValue("video-height", "height").toIntOrNull(),
            resolution = firstValue("video-resolution", "resolution"),
            quality = firstValue("stream-quality", "quality", "video-resolution", "resolution"),
            fileSizeBytes = if (includeFileSize) {
                firstValue("size-bytes", "file-size-bytes").toLongOrNull()
            } else {
                null
            },
            source = "M3U_ATTRIBUTE",
        )

    private fun Map<String, String>.firstValue(vararg keys: String): String =
        keys.firstNotNullOfOrNull { key -> get(key)?.trim()?.takeIf(String::isNotBlank) }.orEmpty()

    private fun String.hasProgressiveVodHint(): Boolean {
        val extension = UrlTools.extension(this)
        if (extension in progressiveVodExtensions) return true
        return UrlTools.mimeType(this) in progressiveVodMimeTypes
    }

    private fun parseAttributes(input: String): Map<String, String> {
        val decodedInput = UrlTools.decodeCommonUrlArtifacts(input)
        val result = linkedMapOf<String, String>()
        Regex("([A-Za-z0-9_-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s]+))").findAll(decodedInput).forEach { match ->
            result[match.groupValues[1].lowercase()] = (
                match.groups[2]?.value
                    ?: match.groups[3]?.value
                    ?: match.groups[4]?.value.orEmpty()
                ).cleanTextArtifact()
        }
        return result
    }

    private fun unquotedComma(value: String): Int {
        var quote: Char? = null
        value.forEachIndexed { index, char ->
            when {
                quote == null && (char == '"' || char == '\'') -> quote = char
                quote == char -> quote = null
                quote == null && char == ',' -> return index
            }
        }
        return -1
    }

    private fun uniqueRemoteId(
        type: ContentType,
        preferred: String,
        fallback: String,
        uniqueSuffix: String,
        used: MutableSet<Pair<ContentType, String>>,
    ): String {
        val base = preferred.ifBlank { fallback }
        if (used.add(type to base)) return base
        var candidate = "$base:${uniqueSuffix.take(10)}"
        var counter = 2
        while (!used.add(type to candidate)) candidate = "$base:${uniqueSuffix.take(10)}:$counter".also { counter++ }
        return candidate
    }

    private fun parsePair(input: String): Pair<String, String>? {
        val index = input.indexOf('=')
        if (index <= 0) return null
        return input.substring(0, index).trim().lowercase() to input.substring(index + 1).trim()
    }

    private fun streamHeaders(properties: Map<String, String>): Map<String, String> = buildMap {
        properties.forEach { (key, value) ->
            if (key.endsWith("stream_headers") || key.endsWith("common_headers")) putAll(parseHeaderList(value))
        }
    }

    private fun splitPipeHeaders(raw: String): Pair<String, Map<String, String>> {
        val index = raw.indexOf('|')
        if (index < 0) return raw to emptyMap()
        val url = raw.substring(0, index).trim()
        return url to parseHeaderList(raw.substring(index + 1))
    }

    private fun parseHeaderList(raw: String): Map<String, String> {
        val headers = UrlTools.decodeCommonUrlArtifacts(raw).split('&').mapNotNull { token ->
            val separator = token.indexOf('=')
            if (separator <= 0) null else decode(token.substring(0, separator)) to decode(token.substring(separator + 1)).cleanHeaderValue()
        }.toMap()
        return headers
    }

    private fun normalizeStreamUrl(baseUrl: String, raw: String): String =
        if (baseUrl.isBlank()) raw else UrlTools.resolve(baseUrl, raw)

    private fun parseJsonHeaders(raw: String): Map<String, String> {
        val decodedInput = UrlTools.decodeCommonUrlArtifacts(raw)
        return Regex("\"([^\"]+)\"\\s*:\\s*\"([^\"]*)\"").findAll(decodedInput).associate { match ->
            match.groupValues[1] to match.groupValues[2].cleanHeaderValue()
        }
    }

    private fun decode(value: String): String = runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
    private fun String.cleanUrlArtifact(): String = UrlTools.decodeCommonUrlArtifacts(this).trim().trim('"', '\'', '<', '>')
    private fun String.cleanHeaderValue(): String = UrlTools.decodeCommonUrlArtifacts(this).trim()
    private fun String.cleanTextArtifact(): String = UrlTools.decodeCommonUrlArtifacts(this).trim()
    private fun nameFromUrl(url: String): String = url.substringBefore('?').substringAfterLast('/').substringBeforeLast('.').ifBlank { "Untitled" }
    private fun defaultGroup(type: ContentType): String = when (type) {
        ContentType.LIVE -> "Live TV"
        ContentType.MOVIE -> "Movies"
        ContentType.SERIES -> "Series"
        ContentType.EPISODE -> "Episodes"
    }

    private companion object {
        val movieTypeRegex = Regex("(^|[/ _-])(vod|movies?|cinema|films?)([/ _-]|$)")
        val seriesTypeRegex = Regex("(^|[/ _-])(series|shows?|episodes?)([/ _-]|$)")
        val typeHintAttributeKeys = listOf("type", "tvg-type", "stream-type", "content-type", "media-type")
        val artworkAttributeKeys = listOf("tvg-logo", "logo", "channel-logo", "icon", "poster", "cover", "thumbnail", "thumb", "image")
        val progressiveVodExtensions = setOf("mp4", "m4v", "mkv", "webm", "mov", "avi", "wmv", "flv")
        val progressiveVodMimeTypes = setOf("video/mp4", "video/x-matroska", "video/webm")
    }

    private fun sha1(value: String): String = MessageDigest.getInstance("SHA-1").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
}
