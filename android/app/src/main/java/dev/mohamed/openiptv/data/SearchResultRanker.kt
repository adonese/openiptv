package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.MediaEntry
import java.util.IdentityHashMap
import java.util.Locale

/** Local SQLite providers only. Never apply this to a catalog-server response. */
internal object SearchResultRanker {
    private val trailingCatalogQualifier = Regex("\\s*\\((?:\\d{4}|[a-z]{2,3})\\).*$")

    fun ranker(query: String): (MediaEntry) -> Int {
        val tokens = SearchQuery.searchTokens(query)
        val normalizedQuery = tokens.joinToString(" ")
        val compactQuery = SearchQuery.compact(normalizedQuery)
        val normalizedPhrase = SearchQuery.normalizedPhrase(query)
        val compactPhrase = SearchQuery.compact(normalizedPhrase)
        // Sorting and section grouping can examine a title more than once. Keep its normalized
        // rank for this search, using identity keys to avoid hashing every catalog field.
        val ranks = IdentityHashMap<MediaEntry, Int>()
        return { entry ->
            ranks.getOrPut(entry) {
                rank(entry, tokens, normalizedQuery, compactQuery, normalizedPhrase, compactPhrase)
            }
        }
    }

    fun comparator(query: String): Comparator<MediaEntry> = comparator(ranker(query))

    fun comparator(rank: (MediaEntry) -> Int): Comparator<MediaEntry> =
        compareBy<MediaEntry> { entry -> rank(entry) }
            .thenByDescending { it.favorite }
            .thenBy { it.name.lowercase(Locale.ROOT) }

    fun rank(query: String, entry: MediaEntry): Int = ranker(query)(entry)

    private fun rank(
        entry: MediaEntry,
        tokens: List<String>,
        normalizedQuery: String,
        compactQuery: String,
        normalizedPhrase: String,
        compactPhrase: String,
    ): Int {
        val normalizedNames = titleVariants(entry.name)
        val compactNames = normalizedNames.map(SearchQuery::compact)
        val channelNumber = entry.channelNumber?.toString().orEmpty()
        return when {
            channelNumber.isNotBlank() && channelNumber == normalizedQuery -> 0
            normalizedPhrase.isNotBlank() && normalizedNames.any { it == normalizedPhrase } -> 0
            compactPhrase.isNotBlank() && compactNames.any { it == compactPhrase } -> 0
            normalizedQuery.isNotBlank() && normalizedNames.any { it == normalizedQuery } -> 0
            compactQuery.isNotBlank() && compactNames.any { it == compactQuery } -> 0
            normalizedPhrase.isNotBlank() && normalizedNames.any { it.startsWith(normalizedPhrase) } -> 1
            compactPhrase.isNotBlank() && compactNames.any { it.startsWith(compactPhrase) } -> 1
            normalizedQuery.isNotBlank() && normalizedNames.any { it.startsWith(normalizedQuery) } -> 1
            compactQuery.isNotBlank() && compactNames.any { it.startsWith(compactQuery) } -> 1
            normalizedPhrase.isNotBlank() && normalizedNames.any { it.contains(normalizedPhrase) } -> 2
            compactPhrase.isNotBlank() && compactNames.any { it.contains(compactPhrase) } -> 2
            normalizedQuery.isNotBlank() && normalizedNames.any { it.contains(normalizedQuery) } -> 2
            compactQuery.isNotBlank() && compactNames.any { it.contains(compactQuery) } -> 2
            tokens.isNotEmpty() && tokens.all { token ->
                normalizedNames.any { it.contains(token) } ||
                    compactNames.any { it.contains(SearchQuery.compact(token)) }
            } -> 3
            else -> 4
        }
    }

    /**
     * IPTV catalogs commonly decorate titles as `AR-SUBS - Lost (2004) (US)`. Search intent is
     * about the title after that source/language label, so rank both the wire name and that
     * display-title variant. The conservative spaced delimiter avoids splitting real hyphenated
     * titles such as Spider-Man.
     */
    private fun titleVariants(rawName: String): List<String> {
        val normalized = SearchQuery.normalize(rawName)
        val displayTitle = normalized.substringAfter(" - ", normalized)
        return buildList {
            add(normalized)
            add(displayTitle)
            add(displayTitle.replace(trailingCatalogQualifier, "").trim())
        }.filter(String::isNotBlank).distinct()
    }
}
