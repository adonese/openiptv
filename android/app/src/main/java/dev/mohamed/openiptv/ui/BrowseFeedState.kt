package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedSection

/** Library tabs that show the server's recommendation rows on TV instead of the provider catalog. */
internal val TV_RECOMMENDATION_ROW_TYPES: Set<ContentType> = setOf(ContentType.MOVIE, ContentType.SERIES)

/** The TV recommendation rows of [type]'s tab; null for a tab that always shows its catalog. */
internal fun AppUiState.browseFeed(type: ContentType): BrowseFeedState? =
    if (type in TV_RECOMMENDATION_ROW_TYPES) libraryBrowse[type] ?: BrowseFeedState() else null

/**
 * Recommendation rows for one TV library tab (Movies or Series), kept apart from the shared Home
 * feed. The tab shows these rows instead of provider categories; Continue watching still comes from
 * the shared feed, which already reflects local playback.
 */
data class BrowseFeedState(
    val providerId: Long? = null,
    val includeLocked: Boolean = false,
    val boundaryEpoch: Long = -1L,
    val sections: List<FeedSection> = emptyList(),
    /** True once stored or remote rows were published for this owner. */
    val published: Boolean = false,
    val loading: Boolean = false,
    /** False when the server has no browse layout; the tab then uses the shared feed's rows. */
    val supported: Boolean = true,
    /** Set only when nothing could be shown; saved rows are shown without a warning. */
    val error: String? = null,
    val refreshedAtElapsedMs: Long = 0L,
    /** Newer rows held back while [sections] are on screen; shown when the tab is next opened. */
    val pending: List<FeedSection>? = null,
) {
    /**
     * Shows [incoming] now unless [holdShown] and it would move rows already on screen; then the
     * shown cards take their fresh data in place and [incoming] waits in [pending].
     */
    fun receive(incoming: List<FeedSection>, holdShown: Boolean): BrowseFeedState =
        if (!published || !holdShown || !sections.hasRankedItems() || sameRankedLayout(sections, incoming)) {
            copy(sections = incoming, published = true, pending = null)
        } else {
            copy(sections = heldFeedRefresh(sections, incoming), published = true, pending = incoming)
        }

    /** The held rows, for a tab opened again from the menu. */
    fun releasePending(): BrowseFeedState =
        pending?.let { copy(sections = releasedFeedRefresh(sections, it), pending = null) } ?: this

    fun withoutCanonicalWork(canonicalWorkId: String): BrowseFeedState =
        if (canonicalWorkId.isBlank()) this else withoutItems { it.canonicalWorkId == canonicalWorkId }

    fun withoutRoot(rootMediaId: String): BrowseFeedState =
        withoutItems { item -> (item.parentSeries ?: item.media).id == rootMediaId || item.media.id == rootMediaId }

    private fun withoutItems(remove: (dev.mohamed.openiptv.domain.FeedItem) -> Boolean): BrowseFeedState {
        fun List<FeedSection>.affected() = any { section -> section.items.any(remove) }
        fun List<FeedSection>.removing() =
            map { section -> section.copy(items = section.items.filterNot(remove)) }.filter { it.items.isNotEmpty() }
        if (!sections.affected() && pending?.affected() != true) return this
        return copy(sections = sections.removing(), pending = pending?.removing())
    }
}
