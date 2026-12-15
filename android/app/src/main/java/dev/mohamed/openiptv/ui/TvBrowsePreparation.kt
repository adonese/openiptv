package dev.mohamed.openiptv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class TvBrowseShelfPreparation(
    val shelves: List<TvBrowseShelf> = emptyList(),
    val preparing: Boolean = true,
)

internal data class TvBrowseProjectionPreparation<T>(
    val projection: T,
    val preparing: Boolean = true,
)

/**
 * The last prepared projection of each browse surface, held by the app shell above route content.
 *
 * Opening Details or the player disposes the browse route's composition. Without this, returning
 * re-prepared thousands of cards from an empty projection, so the tab was blank behind
 * "Refreshing library…" even when nothing had changed. Entries are keyed by the surface's reset
 * key (which already carries the account boundary, route and filter) and bounded.
 */
internal class TvBrowsePreparationCache(
    private val maxEntries: Int = TV_BROWSE_PREPARATION_CACHE_ENTRIES,
    val lockedContentVisible: Boolean = true,
) {
    internal class Entry(val inputs: List<Any?>, val projection: Any?)

    private val entries = object : LinkedHashMap<Any, Entry>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, Entry>?): Boolean = size > maxEntries
    }

    fun get(key: Any): Entry? = entries[key]

    fun put(key: Any, inputs: List<Any?>, projection: Any?) {
        entries[key] = Entry(inputs, projection)
    }

    val size: Int get() = entries.size
}

internal const val TV_BROWSE_PREPARATION_CACHE_ENTRIES = 6

internal val LocalTvBrowsePreparationCache = staticCompositionLocalOf<TvBrowsePreparationCache?> { null }

/** A visibility change discards snapshots before a disposed route can restore forbidden cards. */
@Composable
internal fun rememberTvBrowsePreparationCache(
    accountBoundaryEpoch: Long,
    lockedContentVisible: Boolean,
): TvBrowsePreparationCache = remember(accountBoundaryEpoch, lockedContentVisible) {
    TvBrowsePreparationCache(lockedContentVisible = lockedContentVisible)
}

/** Same instance or equal value at every position; identity short-circuits large catalog lists. */
internal fun sameTvBrowseInputs(first: List<Any?>, second: List<Any?>): Boolean =
    first.size == second.size && first.indices.all { index ->
        first[index] === second[index] || first[index] == second[index]
    }

/**
 * Publish cards and their action/identity maps together, without blocking remote input.
 *
 * [prepare] receives the projection currently on screen (empty after a reset), so a projection
 * that picks one card among several entries can keep the card the viewer is already looking at.
 */
@Composable
internal fun <T> rememberPreparedTvBrowseProjection(
    resetKey: Any?,
    emptyProjection: T,
    vararg inputs: Any?,
    prepare: suspend (onScreen: T) -> T,
): State<TvBrowseProjectionPreparation<T>> {
    // A cancelled CPU batch may still be unwinding. Serialize access to the route's mutable
    // presentation cache without making Main wait for a monitor or another batch.
    val preparationMutex = remember { Mutex() }
    val retainedProjections = LocalTvBrowsePreparationCache.current
    // The cache instance also owns the visibility boundary. Reset a still-mounted surface's
    // published state immediately, rather than retaining it until the replacement batch finishes.
    return key(retainedProjections, resetKey) {
        val cacheKey = remember { (emptyProjection?.let { it::class.java.name } ?: "") to resetKey }
        // Read once when this surface is (re)created, e.g. on Back from Details or the player.
        val retained = remember { retainedProjections?.get(cacheKey) }
        @Suppress("UNCHECKED_CAST")
        val initial = retained?.let { entry ->
            TvBrowseProjectionPreparation(
                entry.projection as T,
                preparing = !sameTvBrowseInputs(entry.inputs, inputs.toList()),
            )
        } ?: TvBrowseProjectionPreparation(emptyProjection)
        produceState(initial, *inputs) {
            val currentInputs = inputs.toList()
            if (retained != null && !value.preparing && value.projection === retained.projection &&
                sameTvBrowseInputs(retained.inputs, currentInputs)
            ) {
                // Unchanged since it was last prepared: paint it as is.
                return@produceState
            }
            // Preserve usable cards during a refresh of the same account/filter. A different
            // account or filter gets an empty initial state through the keyed composition.
            value = value.copy(preparing = true)
            val onScreen = value.projection
            val projection = preparationMutex.withLock {
                withContext(Dispatchers.Default) { prepare(onScreen) }
            }
            // withContext checks cancellation before publishing an obsolete batch on Main.
            value = TvBrowseProjectionPreparation(projection, preparing = false)
            retainedProjections?.put(cacheKey, currentInputs, projection)
        }
    }
}

/** Keep remote input responsive while a catalog's titles and card metadata are prepared. */
@Composable
internal fun rememberPreparedTvBrowseShelves(
    resetKey: Any?,
    vararg inputs: Any?,
    prepare: suspend () -> List<TvBrowseShelf>,
): State<TvBrowseShelfPreparation> {
    val prepared = rememberPreparedTvBrowseProjection<List<TvBrowseShelf>>(resetKey, emptyList(), *inputs) { prepare() }
    return remember(prepared) {
        derivedStateOf {
            TvBrowseShelfPreparation(prepared.value.projection, prepared.value.preparing)
        }
    }
}
