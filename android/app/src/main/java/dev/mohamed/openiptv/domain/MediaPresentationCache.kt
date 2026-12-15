package dev.mohamed.openiptv.domain

/**
 * Route-owned, bounded presentation reuse. Keys include all presentation inputs, not media IDs:
 * refreshes with new metadata invalidate naturally, while EPG/progress changes reuse titles only.
 * This cache is confined to its caller's thread and never retains whole media entries.
 */
internal class MediaPresentationCache(
    private val maxEntries: Int = 6_000,
    private val parseBatch: (List<String>) -> List<MediaPresentation> = { it.map(::parseProviderTitle) },
) {
    init { require(maxEntries > 0) }

    private data class Key(val name: String, val year: Int?, val metadata: Map<String, String>)
    private val cache = object : LinkedHashMap<Key, MediaPresentation>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, MediaPresentation>): Boolean =
            size > maxEntries
    }

    fun clear() = cache.clear()

    fun presentations(entries: List<MediaEntry>): List<MediaPresentation> {
        // Snapshot maps so a caller mutating a metadata map cannot corrupt a stored hash key.
        val keys = entries.map { Key(it.name, it.year, it.metadata.toMap()) }
        val resolved = LinkedHashMap<Key, MediaPresentation>()
        val missing = LinkedHashMap<Key, MediaEntry>()
        keys.forEachIndexed { index, key ->
            val existing = cache[key]
            if (existing != null) resolved[key] = existing else missing.getOrPut(key) { entries[index] }
        }
        if (missing.isNotEmpty()) {
            val parsed = HashMap<String, MediaPresentation>()
            fun prepare(titles: Iterable<String>) {
                val uncached = titles.filterNot { it in parsed }.distinct()
                if (uncached.isEmpty()) return
                val outputs = parseBatch(uncached)
                check(outputs.size == uncached.size) { "Title parser returned the wrong batch size" }
                uncached.forEachIndexed { index, title -> parsed[title] = outputs[index] }
            }
            prepare(missing.keys.map(Key::name))
            // mediaPresentation cleans the locally parsed display title again (nested prefixes
            // and suffixes are intentionally preserved by the first pass). Include every
            // structured-title alias so exactly the same precedence/fallback rules apply.
            val nextTitles = buildList {
                missing.keys.forEach { key ->
                    val raw = parsed.getValue(key.name)
                    add(raw.displayTitle)
                    add(raw.canonicalTitle)
                    TITLE_KEYS.forEach { alias -> key.metadata[alias]?.trim()?.let(::add) }
                }
            }
            prepare(nextTitles)
            missing.forEach { (key, entry) ->
                val presentation = entry.mediaPresentation(parsed::getValue)
                resolved[key] = presentation
                cache[key] = presentation
            }
        }
        // Resolve through this batch too: an oversized batch may exceed the LRU capacity.
        return keys.map(resolved::getValue)
    }

    private companion object {
        val TITLE_KEYS = listOf(
            MEDIA_PRESENTATION_DISPLAY_TITLE, "presentation.display_title", "display_title",
            MEDIA_PRESENTATION_CANONICAL_TITLE, "presentation.canonical_title", "canonical_title",
        )
    }
}
