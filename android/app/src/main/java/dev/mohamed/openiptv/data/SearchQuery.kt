package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import java.text.Normalizer
import java.util.Locale

internal object SearchQuery {
    private val splitRegex = Regex("[^\\p{L}\\p{Nd}]+")
    private val channelPrefixNumberRegex = Regex("^(ch|chan|channel|channels)(\\p{Nd}+)$")
    private val possessiveRegex = Regex("\\b([\\p{L}\\p{Nd}]+)'s\\b")
    private val combiningMarkRegex = Regex("\\p{Mn}+")

    fun aliasGroups(raw: String): List<List<String>> {
        val groups = searchTokens(raw)
            .asSequence()
            .take(8)
            .map(::aliasesFor)
            .filter(List<String>::isNotEmpty)
            .toList()
        return groups
    }

    fun searchTokens(raw: String): List<String> {
        val tokens = rawTokens(raw)
        var titleTermSeen = false
        return tokens.filter { token ->
            val noise = isNoiseToken(token)
            val keepAmbiguousTvTitle = token in tvTokens && titleTermSeen
            val keep = !noise || keepAmbiguousTvTitle
            if (!noise) titleTermSeen = true
            keep
        }
    }

    /** Normalized user wording before command/noise tokens are removed, used for exact ranking. */
    fun normalizedPhrase(raw: String): String = rawTokens(raw).joinToString(" ")

    fun contentTypes(raw: String): Set<ContentType> {
        val tokens = rawTokens(raw)
        return buildSet {
            if (isStandaloneSingularShowQuery(tokens)) {
                add(ContentType.SERIES)
            }
            var index = 0
            while (index < tokens.size) {
                val token = tokens[index]
                val next = tokens.getOrNull(index + 1)
                val tvPhraseTypes = if (token in tvTokens && next != null) contentTypesForTvPhrase(next) else emptySet()
                if (tvPhraseTypes.isNotEmpty()) {
                    addAll(tvPhraseTypes)
                    index += 2
                } else {
                    addAll(contentTypesForToken(token))
                    index++
                }
            }
        }
    }

    private fun rawTokens(raw: String): List<String> =
        splitRegex.split(normalize(raw))
            .asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .flatMap(::expandCompactChannelToken)
            .toList()

    private fun expandCompactChannelToken(token: String): Sequence<String> {
        val match = channelPrefixNumberRegex.matchEntire(token) ?: return sequenceOf(token)
        return sequenceOf(match.groupValues[1], match.groupValues[2])
    }

    private fun contentTypesForToken(token: String): Set<ContentType> = when (token) {
        "ch", "chan", "channel", "channels", "live" -> setOf(ContentType.LIVE)
        "film", "films", "movie", "movies", "vod" -> setOf(ContentType.MOVIE)
        "series", "shows" -> setOf(ContentType.SERIES)
        "episode", "episodes" -> setOf(ContentType.SERIES, ContentType.EPISODE)
        else -> emptySet()
    }

    private fun isStandaloneSingularShowQuery(tokens: List<String>): Boolean =
        tokens.any { it == "show" } && tokens.all { it == "show" || it in singularShowQualifierTokens }

    private fun contentTypesForTvPhrase(token: String): Set<ContentType> = when (token) {
        "film", "films", "movie", "movies", "vod" -> setOf(ContentType.MOVIE)
        "series", "show", "shows" -> setOf(ContentType.SERIES)
        "episode", "episodes" -> setOf(ContentType.SERIES, ContentType.EPISODE)
        else -> emptySet()
    }

    fun normalize(raw: String): String =
        raw.trim()
            .lowercase(Locale.ROOT)
            .replace('’', '\'')
            .stripCombiningMarks()
            .replace(possessiveRegex, "$1")

    fun compact(value: String): String =
        normalize(value).filter(Char::isLetterOrDigit)

    private fun String.stripCombiningMarks(): String =
        Normalizer.normalize(this, Normalizer.Form.NFD).replace(combiningMarkRegex, "")

    private fun aliasesFor(token: String): List<String> = buildList {
        add(token)
        if (token.length > 3 && token.endsWith("s")) add(token.dropLast(1))
        if (token.length > 4 && token.endsWith("ies")) add(token.dropLast(3) + "y")
        when (token) {
            "4k" -> addAll(listOf("uhd", "ultra", "UHD", "\u1D41\u1D34\u1D30"))
            "uhd" -> addAll(listOf("4k", "ultra", "UHD", "\u1D41\u1D34\u1D30"))
            "ultra" -> addAll(listOf("uhd", "4k", "UHD", "\u1D41\u1D34\u1D30"))
            "hd" -> addAll(listOf("HD", "\u1D34\u1D30"))
            "fhd" -> addAll(listOf("full hd", "1080", "1080p", "hd", "HD", "\u1D34\u1D30"))
            "full" -> addAll(listOf("fhd", "full hd", "1080", "1080p", "hd"))
            "1080", "1080p" -> addAll(listOf("fhd", "full hd", "hd", "HD", "\u1D34\u1D30"))
        }
    }.distinct().take(6)

    private fun isNoiseToken(token: String): Boolean = token in noiseTokens

    private val noiseTokens = setOf(
        "a",
        "an",
        "and",
        "ch",
        "chan",
        "channel",
        "channels",
        "episode",
        "episodes",
        "find",
        "film",
        "films",
        "for",
        "in",
        "live",
        "me",
        "movie",
        "movies",
        "now",
        "of",
        "on",
        "open",
        "or",
        "play",
        "please",
        "search",
        "show",
        "shows",
        "stream",
        "series",
        "television",
        "the",
        "to",
        "tv",
        "v",
        "versus",
        "vod",
        "vs",
        "watch",
    )

    private val tvTokens = setOf("television", "tv")
    private val singularShowQualifierTokens = setOf("a", "an", "the")
}
