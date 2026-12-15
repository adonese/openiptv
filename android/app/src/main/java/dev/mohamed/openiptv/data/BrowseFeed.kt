package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.PersonalizedFeed

/** Rows per browse-tab section; a TV row past this is rarely reached by remote. */
internal const val BROWSE_FEED_ROW_LIMIT = 20

/** Network plus parsing of a browse response; a slow TV CPU can spend seconds on the parse. */
internal const val BROWSE_FEED_REMOTE_BUDGET_MS = 30_000L

/**
 * Saved rows older than this are not painted first at launch: the server rebuilds picks daily, so
 * they would be replaced moments later. The tab waits for the server instead.
 */
internal const val BROWSE_SAVED_ROWS_FRESH_MS = 6L * 60L * 60L * 1_000L

/** How long a tab with only old saved rows waits for the server before showing them anyway. */
internal const val BROWSE_STALE_SAVED_ROWS_WAIT_MS = 10_000L

/** The last rows saved for a browse tab and when this device saved them (wall clock). */
data class StoredBrowseFeed(val feed: PersonalizedFeed, val storedAt: Long)

/** Outcome of one browse-tab recommendation read. */
sealed interface BrowseFeedRead {
    /** The provider (or server version) has no browse layout; use the shared feed instead. */
    data object Unsupported : BrowseFeedRead

    data class Loaded(val feed: PersonalizedFeed) : BrowseFeedRead

    /** The refresh failed; whatever rows were already shown stay valid. */
    data class Failed(val message: String) : BrowseFeedRead
}

internal fun browseFeedQueryKey(contentType: ContentType, includeLocked: Boolean, revision: Long): String =
    "browse-v1?type=${contentType.name.lowercase()}&include_locked=$includeLocked" +
        "&limit=$BROWSE_FEED_ROW_LIMIT&revision=$revision"
