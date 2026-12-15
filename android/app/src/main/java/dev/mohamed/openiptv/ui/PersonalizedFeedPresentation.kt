package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection

/** Length-delimited segments make arbitrary provider/category IDs unambiguous. */
internal fun tvBrowseStableKey(kind: String, vararg segments: String): String = buildString {
    append("tvbrowse:")
    append(kind)
    segments.forEach { segment ->
        append(':')
        append(segment.length)
        append(':')
        append(segment)
    }
}

/** Stable across the local-first and server-enriched versions of the same visible card. */
internal fun FeedItem.tvPersonalizedFocusKey(): String {
    val visibleWork = parentSeries ?: media
    return tvBrowseStableKey(
        "personalized-focus",
        visibleWork.providerId.toString(),
        visibleWork.type.name,
        visibleWork.remoteId.ifBlank { visibleWork.id },
    )
}

/**
 * Background revalidation updates metadata and removes ineligible cards immediately,
 * but does not gratuitously reorder surviving focus targets. Explicit refresh uses
 * the server's order; a cold session also starts in server order. Progress keeps its
 * newest-first order, independently of ranking shelves.
 */
internal fun stablePersonalizedRefresh(
    previous: List<FeedSection>,
    incoming: List<FeedSection>,
): List<FeedSection> {
    if (previous.isEmpty()) return incoming
    val latest = incoming.associateBy(FeedSection::id)
    val prior = previous.associateBy(FeedSection::id)
    val ids = buildList {
        if ("continue_watching" in latest) add("continue_watching")
        (previous.map(FeedSection::id) + incoming.map(FeedSection::id))
            .distinct().filterTo(this) { it != "continue_watching" && it in latest }
    }
    return ids.map { id ->
        val section = latest.getValue(id)
        if (id == "continue_watching") section else {
            val byKey = section.items.associateBy { it.tvPersonalizedFocusKey() }.toMutableMap()
            val items = buildList {
                prior[id]?.items.orEmpty().forEach { old -> byKey.remove(old.tvPersonalizedFocusKey())?.let(::add) }
                section.items.forEach { fresh -> byKey.remove(fresh.tvPersonalizedFocusKey())?.let(::add) }
            }
            section.copy(items = items)
        }
    }
}
