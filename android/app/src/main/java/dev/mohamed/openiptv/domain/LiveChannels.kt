package dev.mohamed.openiptv.domain

import java.text.Normalizer
import java.util.Locale

/** One channel as shown in browse, with every copy of it the provider lists (best first). */
internal data class LiveChannelGroup(val best: MediaEntry, val versions: List<MediaEntry>)

/**
 * Provider live-channel naming conventions. Large Xtream lineups list one channel many times
 * ("8K: beIN SPORTS 1 SD", "… LQ", "… ᴴᴰ ◉", "F: beIN SPORTS 1 ᴴᴰ"), insert divider rows
 * ("##### beIN SPORTS #####") and keep empty event slots ("NO EVENT STREAMING"). Browsing shows
 * one card per channel; search and the long-press menu still reach every copy.
 */
internal object LiveChannels {
    private const val HEALTH_STATUS = "openiptv:health_status"
    private val divider = Regex("""^\s*(#{2,}|[=*★~]{3,})""")
    private val emptySlot = Regex("""\bno\s+event\b|^\s*end(ed)?\s*\|""", RegexOption.IGNORE_CASE)
    private val lowTierCategory = Regex("""\bLQ\b|▼|\+\d{1,2}\s*H\b|LOW INTERNET""", RegexOption.IGNORE_CASE)
    private val sourceTag = Regex("""^\s*[^:|]{1,12}:\s*""")
    private val qualityToken = Regex(
        """\b(8k|4k|uhd|fhd|hd|sd|lq|hq|raw|hevc|h26[45]|\d{3,4}p|\d{2,3}\s?fps|fps|ultra|vip|dolby|audio)\b""",
    )
    private val symbols = Regex("""[^\p{L}\p{N}+ ]""")
    private val events = Regex("""\bevents\b""")
    private val spaces = Regex("""\s+""")

    private fun fold(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC).replace('⚽', 'o').lowercase(Locale.ROOT)

    /** Divider rows and empty or finished event slots are not watchable channels. */
    fun isPlaceholder(name: String): Boolean = divider.containsMatchIn(name) || emptySlot.containsMatchIn(name)

    /** Low-bandwidth ("LQ", "▼") and time-shifted ("+6H") categories repeat channels found elsewhere. */
    fun isLowTierCategory(categoryName: String): Boolean =
        lowTierCategory.containsMatchIn(Normalizer.normalize(categoryName, Normalizer.Form.NFKC))

    /** The channel's identity without its source tag and quality labels, or null when nothing remains. */
    fun variantKey(name: String): String? = fold(name)
        .replace(sourceTag, "")
        .replace(".", "")
        .replace(symbols, " ")
        .replace(qualityToken, " ")
        .replace(events, "event")
        .replace(spaces, " ")
        .trim()
        .takeIf { it.length >= 2 }

    /** Resolution implied by the provider's label; a hint only, measured dimensions win. */
    fun labelHeight(name: String): Int {
        val tokens = fold(name).replace(sourceTag, "").replace(symbols, " ").split(' ').toSet()
        return when {
            tokens.any { it in setOf("8k", "4k", "uhd", "2160p", "3840p") } -> 2160
            tokens.any { it in setOf("fhd", "1080p", "raw") } -> 1080
            "hevc" in tokens -> 900
            tokens.any { it in setOf("hd", "720p") } -> 720
            "sd" in tokens -> 480
            "lq" in tokens -> 360
            else -> 600
        }
    }

    private fun effectiveHeight(entry: MediaEntry): Int =
        entry.mediaTechnicalInfo()?.height?.takeIf { it > 0 } ?: labelHeight(entry.name)

    /**
     * Groups copies of the same channel within one provider collection (e.g. "AR"); different
     * collections never merge, so a country's beIN feed stays apart from another's. The viewer's
     * own favorite or last-watched copy leads, then a copy not known to fail, then resolution.
     * Groups keep the position of their first copy.
     *
     * [onScreen] holds the ids of copies already shown as cards. Such a copy keeps leading its
     * group after the viewer's own choices: a preview measuring its resolution, a category fill
     * bringing a better-labelled copy or a refreshed health status must not swap the card under
     * the remote's focus, which would move focus and restart the preview on another copy.
     * A copy recently seen serving its "nothing on" clip ranks after copies that may be live.
     */
    fun collapse(
        entries: List<MediaEntry>,
        onScreen: Set<String> = emptySet(),
        now: Long = System.currentTimeMillis(),
        collectionOf: (MediaEntry) -> String,
    ): List<LiveChannelGroup> {
        val groups = LinkedHashMap<String, MutableList<IndexedValue<MediaEntry>>>()
        entries.withIndex().forEach { indexed ->
            val entry = indexed.value
            val key = variantKey(entry.name)?.let { "${entry.providerId}|${collectionOf(entry)}|$it" } ?: "id:${entry.id}"
            groups.getOrPut(key) { mutableListOf() } += indexed
        }
        return groups.values.map { members ->
            val ranked = members.sortedWith(
                compareByDescending<IndexedValue<MediaEntry>> { it.value.favorite }
                    .thenByDescending { it.value.lastPlayedAt ?: 0L }
                    .thenBy { if (it.value.id in onScreen) 0 else 1 }
                    .thenBy { if (it.value.isLiveOffAir(now)) 1 else 0 }
                    .thenBy { if (it.value.metadata[HEALTH_STATUS].equals("error", ignoreCase = true)) 1 else 0 }
                    .thenByDescending { effectiveHeight(it.value) }
                    .thenBy { it.index },
            ).map { it.value }
            LiveChannelGroup(ranked.first(), ranked)
        }
    }
}
