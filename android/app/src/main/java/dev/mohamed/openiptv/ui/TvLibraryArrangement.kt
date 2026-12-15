package dev.mohamed.openiptv.ui

import androidx.compose.runtime.saveable.listSaver

private const val TV_LIBRARY_SAVED_PREFIX_LIMIT = 256
private const val TV_LIBRARY_SAVED_ORDERING_CHARACTERS = 32 * 1024
private const val TV_LIBRARY_MAX_SAVED_ANCHOR_INDEX = 1_000_000

private data class TvLibraryArrangementAnchor(
    val shelfKey: String,
    val itemKey: String,
    val shelfIndex: Int,
    val itemIndex: Int,
    val precedingShelfKeys: List<String>,
    val precedingItemKeys: List<String>,
)

/** Reconcile refreshes around the viewer's position; explicit filter/sort changes reset this. */
internal class TvLibraryArrangement {
    var focusedItemKey: String? = null
    private var shelves: List<BrowseFocusShelf> = emptyList()
    private var restoredAnchor: TvLibraryArrangementAnchor? = null

    /**
     * [keepFirstPainted] keeps the first painted row first until the viewer focuses a card; when
     * false, rows keep their own order until then (the Series tab always opens on Continue
     * watching, even if My list painted a moment earlier).
     */
    fun update(incoming: List<TvBrowseShelf>, keepFirstPainted: Boolean = true): List<TvBrowseShelf> {
        restoredAnchor?.let { anchor ->
            restoredAnchor = null
            return rememberOrdering(restoreAnchor(anchor, incoming))
        }
        // Navigation may still own focus while the first cached row is already on screen.
        val anchor = focusedItemKey ?: shelves.firstOrNull()?.itemKeys?.firstOrNull()?.takeIf { keepFirstPainted }
        val anchorIndex = shelves.indexOfFirst { shelf -> anchor in shelf.itemKeys }
        val incomingByKey = incoming.associateBy(TvBrowseShelf::key)
        val anchorSurvives = incoming.any { shelf -> shelf.items.any { it.key == anchor } }
        val retained = if (anchorIndex >= 0 && anchorSurvives) {
            shelves.take(anchorIndex + 1).mapNotNull { old ->
                incomingByKey[old.key]?.let { fresh ->
                    val freshItems = fresh.items.associateBy(TvBrowseItem::key)
                    val oldKeys = old.itemKeys.toSet()
                    fresh.copy(items = old.itemKeys.mapNotNull(freshItems::get) +
                        fresh.items.filterNot { it.key in oldKeys })
                }
            }
        } else emptyList()
        val retainedKeys = retained.map(TvBrowseShelf::key).toSet()
        return rememberOrdering(retained + incoming.filterNot { it.key in retainedKeys })
    }

    private fun rememberOrdering(arranged: List<TvBrowseShelf>): List<TvBrowseShelf> {
        shelves = arranged.map { shelf -> BrowseFocusShelf(shelf.key, shelf.items.map(TvBrowseItem::key)) }
        return arranged
    }

    private fun restoreAnchor(
        anchor: TvLibraryArrangementAnchor,
        incoming: List<TvBrowseShelf>,
    ): List<TvBrowseShelf> {
        val incomingByKey = incoming.associateBy(TvBrowseShelf::key)
        val freshShelf = incomingByKey[anchor.shelfKey] ?: return incoming
        val freshItems = freshShelf.items.associateBy(TvBrowseItem::key)
        val selectedItem = freshItems[anchor.itemKey] ?: return incoming
        val precedingItems = anchor.precedingItemKeys.toSet()
        val arrangedItems = (anchor.precedingItemKeys.mapNotNull(freshItems::get) +
            freshShelf.items.filterNot { it.key in precedingItems || it.key == anchor.itemKey }).toMutableList()
        // Indices preserve the visible anchor even when a long ordering prefix exceeds the saved
        // state budget. Removed entries stay removed and every rendered card uses current data.
        arrangedItems.add(anchor.itemIndex.coerceIn(0, arrangedItems.size), selectedItem)
        val selectedShelf = freshShelf.copy(items = arrangedItems)
        val precedingShelves = anchor.precedingShelfKeys.toSet()
        val arrangedShelves = (anchor.precedingShelfKeys.mapNotNull(incomingByKey::get) +
            incoming.filterNot { it.key in precedingShelves || it.key == anchor.shelfKey }).toMutableList()
        arrangedShelves.add(anchor.shelfIndex.coerceIn(0, arrangedShelves.size), selectedShelf)
        return arrangedShelves
    }

    private fun anchorToSave(): TvLibraryArrangementAnchor? {
        restoredAnchor?.let { return it }
        val anchorKey = focusedItemKey ?: shelves.firstOrNull()?.itemKeys?.firstOrNull()
        val shelfIndex = shelves.indexOfFirst { anchorKey in it.itemKeys }
        val shelf = shelves.getOrNull(shelfIndex) ?: return null
        val itemIndex = shelf.itemKeys.indexOf(anchorKey)
        return TvLibraryArrangementAnchor(
            shelfKey = shelf.key,
            itemKey = shelf.itemKeys[itemIndex],
            shelfIndex = shelfIndex,
            itemIndex = itemIndex,
            precedingShelfKeys = if (shelfIndex <= TV_LIBRARY_SAVED_PREFIX_LIMIT) {
                shelves.take(shelfIndex).map(BrowseFocusShelf::key)
            } else emptyList(),
            precedingItemKeys = if (itemIndex <= TV_LIBRARY_SAVED_PREFIX_LIMIT) {
                shelf.itemKeys.take(itemIndex)
            } else emptyList(),
        )
    }

    private fun saveOrdering(): List<String> {
        val anchor = anchorToSave()
        var shelfPrefix = anchor?.precedingShelfKeys.orEmpty()
        var itemPrefix = anchor?.precedingItemKeys.orEmpty()
        fun values(): List<String> = buildList {
            add("2")
            add(focusedItemKey.orEmpty())
            add(anchor?.shelfKey.orEmpty())
            add(anchor?.itemKey.orEmpty())
            add((anchor?.shelfIndex ?: -1).toString())
            add((anchor?.itemIndex ?: -1).toString())
            add(shelfPrefix.size.toString())
            add(itemPrefix.size.toString())
            addAll(shelfPrefix)
            addAll(itemPrefix)
        }
        // Save only the stabilized prefix around the current viewport, never the full catalog.
        // If identifiers are unusually long, keep the anchor identities/indices without prefixes.
        var saved = values()
        if (saved.sumOf { it.length.toLong() } > TV_LIBRARY_SAVED_ORDERING_CHARACTERS) {
            itemPrefix = emptyList()
            saved = values()
        }
        if (saved.sumOf { it.length.toLong() } > TV_LIBRARY_SAVED_ORDERING_CHARACTERS) {
            shelfPrefix = emptyList()
            saved = values()
        }
        return saved.takeIf { values ->
            values.sumOf { it.length.toLong() } <= TV_LIBRARY_SAVED_ORDERING_CHARACTERS
        }.orEmpty()
    }

    companion object {
        val Saver = listSaver<TvLibraryArrangement, String>(
            save = { arrangement -> arrangement.saveOrdering() },
            restore = ::restoreOrdering,
        )

        private fun restoreOrdering(values: List<String>): TvLibraryArrangement? {
            if (values.size < 8 || values.size > 8 + TV_LIBRARY_SAVED_PREFIX_LIMIT * 2 ||
                values[0] != "2" ||
                values.sumOf { it.length.toLong() } > TV_LIBRARY_SAVED_ORDERING_CHARACTERS
            ) return null
            val focusedKey = values[1].takeIf(String::isNotEmpty)
            val shelfKey = values[2]
            val itemKey = values[3]
            val shelfIndex = values[4].toIntOrNull() ?: return null
            val itemIndex = values[5].toIntOrNull() ?: return null
            val shelfCount = values[6].toIntOrNull() ?: return null
            val itemCount = values[7].toIntOrNull() ?: return null
            if (shelfCount !in 0..TV_LIBRARY_SAVED_PREFIX_LIMIT ||
                itemCount !in 0..TV_LIBRARY_SAVED_PREFIX_LIMIT ||
                values.size != 8 + shelfCount + itemCount
            ) return null
            val shelfPrefix = values.subList(8, 8 + shelfCount)
            val itemPrefix = values.drop(8 + shelfCount)
            val anchor = if (shelfKey.isEmpty() && itemKey.isEmpty()) {
                if (shelfIndex != -1 || itemIndex != -1 || shelfCount != 0 || itemCount != 0) return null
                null
            } else {
                if (shelfKey.isEmpty() || itemKey.isEmpty() ||
                    shelfIndex !in 0..TV_LIBRARY_MAX_SAVED_ANCHOR_INDEX ||
                    itemIndex !in 0..TV_LIBRARY_MAX_SAVED_ANCHOR_INDEX ||
                    shelfCount != 0 && shelfCount != shelfIndex ||
                    itemCount != 0 && itemCount != itemIndex ||
                    focusedKey != null && focusedKey != itemKey ||
                    shelfPrefix.any(String::isEmpty) || itemPrefix.any(String::isEmpty) ||
                    shelfPrefix.distinct().size != shelfCount || itemPrefix.distinct().size != itemCount ||
                    shelfKey in shelfPrefix || itemKey in itemPrefix
                ) return null
                TvLibraryArrangementAnchor(shelfKey, itemKey, shelfIndex, itemIndex, shelfPrefix, itemPrefix)
            }
            return TvLibraryArrangement().apply {
                focusedItemKey = focusedKey
                restoredAnchor = anchor
            }
        }
    }
}
