package dev.mohamed.openiptv.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver

private const val TV_BROWSE_SAVED_ROW_LIMIT = 32
private const val TV_BROWSE_SAVED_ROW_CHARACTERS = 32 * 1024
private const val TV_BROWSE_MAX_SAVED_ROW_POSITION = 1_000_000

internal data class TvBrowseRowViewport(
    val firstVisibleItemKey: String? = null,
    val firstVisibleItemIndex: Int = 0,
    val firstVisibleItemScrollOffset: Int = 0,
)

/** Horizontal state belongs to the route, outside LazyColumn's disposable item registries. */
internal class TvBrowseRowState internal constructor(
    initialSelectedItemKey: String? = null,
    private var selectedItemIndex: Int = 0,
    private var savedViewport: TvBrowseRowViewport = TvBrowseRowViewport(),
) {
    val selectedItemKey = mutableStateOf(initialSelectedItemKey)
    private var currentKeys: List<String>? = null
    private var attachedListState: LazyListState? = null

    fun select(itemKey: String, itemIndex: Int) {
        selectedItemIndex = itemIndex
        selectedItemKey.value = itemKey
    }

    fun reconcileItems(keys: List<String>) {
        if (currentKeys === keys) return
        currentKeys = keys
        if (keys.isEmpty()) {
            selectedItemIndex = 0
            selectedItemKey.value = null
            savedViewport = TvBrowseRowViewport()
            return
        }
        val currentIndex = selectedItemKey.value?.let(keys::indexOf)?.takeIf { it >= 0 }
            ?: selectedItemIndex.coerceIn(0, keys.lastIndex)
        selectedItemIndex = currentIndex
        selectedItemKey.value = keys[currentIndex]
    }

    fun recordViewport(viewport: TvBrowseRowViewport) {
        savedViewport = viewport
    }

    fun viewport(keys: List<String>): TvBrowseRowViewport {
        val viewport = captureViewport()
        if (keys.isEmpty()) return TvBrowseRowViewport()
        val currentIndex = viewport.firstVisibleItemKey?.let(keys::indexOf)?.takeIf { it >= 0 }
            ?: viewport.firstVisibleItemIndex.coerceIn(0, keys.lastIndex)
        return viewport.copy(firstVisibleItemKey = keys[currentIndex], firstVisibleItemIndex = currentIndex)
    }

    fun listState(
        keys: List<String>,
        createState: (firstVisibleItemIndex: Int, firstVisibleItemScrollOffset: Int) -> LazyListState,
    ): LazyListState {
        reconcileItems(keys)
        return attachedListState ?: viewport(keys).let { viewport ->
            // Keep this resolved snapshot until the new row really measures. Another route save
            // during preparation must not replace a restored viewport with an empty layout.
            savedViewport = viewport
            createState(viewport.firstVisibleItemIndex, viewport.firstVisibleItemScrollOffset)
                .also { attachedListState = it }
        }
    }

    private fun captureViewport(): TvBrowseRowViewport {
        attachedListState?.let { state ->
            val index = state.firstVisibleItemIndex
            // A padding-only predecessor can appear in visibleItemsInfo. Its key is not the
            // firstVisibleItemIndex anchor, and new source keys may precede the next remeasure.
            val measuredKey = state.layoutInfo.visibleItemsInfo
                .firstOrNull { it.index == index }?.key as? String
            if (measuredKey != null) {
                savedViewport = TvBrowseRowViewport(measuredKey, index, state.firstVisibleItemScrollOffset)
            }
        }
        return savedViewport
    }

    internal fun savedValues(shelfKey: String): List<String> {
        val viewport = captureViewport()
        return listOf(
            shelfKey,
            selectedItemKey.value.orEmpty(),
            selectedItemIndex.toString(),
            viewport.firstVisibleItemKey.orEmpty(),
            viewport.firstVisibleItemIndex.toString(),
            viewport.firstVisibleItemScrollOffset.toString(),
        )
    }
}

/**
 * Retains visited row state through root-tab unmounts and deferred first measurements.
 * Saving at most 32 rows prioritizes the selected shelf, then the most recently composed rows;
 * older horizontal history may restart at its first card. Only shelf/item identifiers and
 * positions are serialized.
 */
internal class TvBrowseRowStateRegistry {
    private val rows = linkedMapOf<String, TvBrowseRowState>()
    private var selectedShelfKey: String? = null

    fun row(shelfKey: String, initialSelectedItemKey: String? = null): TvBrowseRowState {
        val state = rows.remove(shelfKey) ?: TvBrowseRowState(initialSelectedItemKey)
        rows[shelfKey] = state
        pruneRows(shelfKey)
        return state
    }

    fun selectedItemKey(shelfKey: String): String? = rows[shelfKey]?.selectedItemKey?.value

    fun markSelectedShelf(shelfKey: String, state: TvBrowseRowState? = rows[shelfKey]) {
        selectedShelfKey = shelfKey
        if (state != null) {
            rows.remove(shelfKey)
            rows[shelfKey] = state
        }
        pruneRows(shelfKey)
    }

    fun reconcileShelves(currentShelfKeys: List<String>) {
        val current = currentShelfKeys.toSet()
        rows.keys.retainAll(current)
        if (selectedShelfKey !in current) selectedShelfKey = null
    }

    private fun pruneRows(retainShelfKey: String) {
        while (rows.size > TV_BROWSE_SAVED_ROW_LIMIT) {
            val oldest = rows.keys.firstOrNull { it != selectedShelfKey && it != retainShelfKey }
                ?: break
            rows.remove(oldest)
        }
    }

    private fun saveRows(): List<String> {
        val selected = selectedShelfKey?.let { key -> rows[key]?.let { key to it } }
        val priority = listOfNotNull(selected) + rows.entries.reversed()
            .filterNot { it.key == selectedShelfKey }.map { it.key to it.value }
        val saved = mutableListOf<String>()
        var savedCount = 0
        var savedSelectedShelf: String? = null
        for ((key, state) in priority) {
            if (savedCount == TV_BROWSE_SAVED_ROW_LIMIT) break
            val row = state.savedValues(key)
            val candidateSelected = if (key == selectedShelfKey) key else savedSelectedShelf
            val candidate = listOf("1", candidateSelected.orEmpty(), (savedCount + 1).toString()) + saved + row
            if (candidate.sumOf { it.length.toLong() } > TV_BROWSE_SAVED_ROW_CHARACTERS) continue
            saved.addAll(row)
            savedCount++
            savedSelectedShelf = candidateSelected
        }
        return listOf("1", savedSelectedShelf.orEmpty(), savedCount.toString()) + saved
    }

    companion object {
        val Saver = listSaver<TvBrowseRowStateRegistry, String>(
            save = { registry -> registry.saveRows() },
            restore = ::restoreRows,
        )

        private fun restoreRows(values: List<String>): TvBrowseRowStateRegistry? {
            if (values.size !in 3..3 + TV_BROWSE_SAVED_ROW_LIMIT * 6 || values[0] != "1" ||
                values.sumOf { it.length.toLong() } > TV_BROWSE_SAVED_ROW_CHARACTERS
            ) return null
            val count = values[2].toIntOrNull()?.takeIf { it in 0..TV_BROWSE_SAVED_ROW_LIMIT } ?: return null
            if (values.size != 3 + count * 6) return null
            val restored = linkedMapOf<String, TvBrowseRowState>()
            for (row in values.drop(3).chunked(6)) {
                val shelfKey = row[0].takeIf(String::isNotBlank) ?: return null
                if (shelfKey in restored) return null
                val selectedKey = row[1].takeIf(String::isNotEmpty)
                val selectedIndex = row[2].toIntOrNull() ?: return null
                val firstKey = row[3].takeIf(String::isNotEmpty)
                val firstIndex = row[4].toIntOrNull() ?: return null
                val offset = row[5].toIntOrNull() ?: return null
                if (selectedKey?.isBlank() == true || firstKey?.isBlank() == true ||
                    selectedIndex !in 0..TV_BROWSE_MAX_SAVED_ROW_POSITION ||
                    firstIndex !in 0..TV_BROWSE_MAX_SAVED_ROW_POSITION ||
                    offset !in 0..TV_BROWSE_MAX_SAVED_ROW_POSITION
                ) return null
                restored[shelfKey] = TvBrowseRowState(selectedKey, selectedIndex,
                    TvBrowseRowViewport(firstKey, firstIndex, offset))
            }
            val selectedShelf = values[1].takeIf(String::isNotEmpty)
            if (selectedShelf != null && selectedShelf !in restored) return null
            return TvBrowseRowStateRegistry().apply {
                // Restore least-recently used first, keeping the next bounded save deterministic.
                restored.entries.reversed().forEach { (key, state) -> rows[key] = state }
                selectedShelfKey = selectedShelf
            }
        }
    }
}
