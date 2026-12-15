package dev.mohamed.openiptv.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TvBrowseRowStateTest {
    @Test
    fun twoSavesBeforeAnyRowAttachesPreserveTheSelectedCardAndTheEarlierViewportAnchor() {
        val keys = cards(12)
        val registry = positionedRegistry(
            shelfKey = "category-3",
            selectedKey = keys[5],
            selectedIndex = 5,
            viewport = TvBrowseRowViewport(keys[4], 4, 263),
        )

        val once = restore(save(registry))
        // A route can unmount again while its asynchronous first projection is still held.
        // No LazyRow has attached or measured in either restored owner.
        val twice = restore(save(once))
        val row = twice.row("category-3")
        row.reconcileItems(keys)

        assertEquals(keys[5], twice.selectedItemKey("category-3"))
        assertEquals(TvBrowseRowViewport(keys[4], 4, 263), row.viewport(keys))
    }

    @Test
    fun anAttachedButUnmeasuredRowKeepsItsSnapshotAndReusesItsListState() {
        val keys = cards(12)
        val restored = restore(save(positionedRegistry(
            "category-2", keys[5], 5, TvBrowseRowViewport(keys[4], 4, 191),
        )))
        val row = restored.row("category-2")
        var creations = 0
        val attached = row.listState(keys) { index, offset ->
            creations += 1
            assertEquals(4, index)
            assertEquals(191, offset)
            LazyListState(firstVisibleItemIndex = index, firstVisibleItemScrollOffset = offset)
        }
        assertTrue("This case deliberately has no measured row to replace the saved anchor",
            attached.layoutInfo.visibleItemsInfo.isEmpty())

        val afterAnotherUnmount = restore(save(restored))
        val savedRow = afterAnotherUnmount.row("category-2")
        savedRow.reconcileItems(keys)
        assertEquals(keys[5], savedRow.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport(keys[4], 4, 191), savedRow.viewport(keys))

        val refreshedKeys = listOf("new-card") + keys
        assertSame("A same-route refresh must retain the live list state",
            attached, row.listState(refreshedKeys) { _, _ ->
                error("A live row must not create a replacement LazyListState")
            })
        assertEquals(1, creations)
        assertEquals(keys[5], row.selectedItemKey.value)
    }

    @Test
    fun currentKeyReorderingResolvesSelectionAndViewportIndependently() {
        val registry = positionedRegistry(
            "catalog", "d", 3, TvBrowseRowViewport("c", 2, 37),
        )
        val restored = restore(save(registry))
        val currentKeys = listOf("new", "d", "a", "c", "b", "e")
        val row = restored.row("catalog")

        row.reconcileItems(currentKeys)

        assertEquals("d", row.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport("c", 3, 37), row.viewport(currentKeys))
        assertEquals("Current source order must remain untouched",
            listOf("new", "d", "a", "c", "b", "e"), currentKeys)
    }

    @Test
    fun deletedSelectionAndViewportKeysUseSeparateCurrentSlotsAndClampOnShrink() {
        val saved = save(positionedRegistry(
            "catalog", "selected-deleted", 3,
            TvBrowseRowViewport("viewport-deleted", 1, 73),
        ))
        val currentKeys = listOf("a", "b", "c", "d", "e")
        val row = restore(saved).row("catalog")
        row.reconcileItems(currentKeys)

        assertEquals("d", row.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport("b", 1, 73), row.viewport(currentKeys))

        val shrunk = restore(saved).row("catalog")
        shrunk.reconcileItems(listOf("only-current-card"))
        assertEquals("only-current-card", shrunk.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport("only-current-card", 0, 73),
            shrunk.viewport(listOf("only-current-card")))
    }

    @Test
    fun savingAfterSelectionReconciliationRetainsItsCurrentNumericFallbackSlot() {
        val registry = restore(save(positionedRegistry(
            "catalog", "d", 3, TvBrowseRowViewport("b", 1, 29),
        )))
        val row = registry.row("catalog")
        row.reconcileItems(listOf("d", "a", "b", "c"))

        val remounted = restore(save(registry)).row("catalog")
        // The selected identity disappeared after it moved to slot zero on the prior refresh.
        remounted.reconcileItems(listOf("new-first", "a", "b", "c"))

        assertEquals("new-first", remounted.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport("b", 2, 29),
            remounted.viewport(listOf("new-first", "a", "b", "c")))
    }

    @Test
    fun aPublishedEmptyRowDiscardsItsPriorSelectionAndViewport() {
        val registry = positionedRegistry(
            "catalog", "card-5", 5, TvBrowseRowViewport("card-4", 4, 211),
        )
        registry.row("catalog").reconcileItems(emptyList())

        val remounted = restore(save(registry)).row("catalog")
        assertNull(remounted.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport(), remounted.viewport(emptyList()))
        val currentKeys = listOf("new-first", "card-4", "card-5")
        remounted.reconcileItems(currentKeys)
        assertEquals("new-first", remounted.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport("new-first", 0, 0), remounted.viewport(currentKeys))
    }

    @Test
    fun publishedShelfRemovalDropsItsHistoryWithoutResettingSurvivingRows() {
        val registry = positionedRegistry(
            "removed", "gone-card", 7, TvBrowseRowViewport("gone-viewport", 6, 101),
        )
        registry.row("retained").apply {
            select("kept-card", 2)
            recordViewport(TvBrowseRowViewport("kept-viewport", 1, 59))
        }

        registry.reconcileShelves(listOf("retained"))
        val saved = save(registry)
        val restored = restore(saved)

        assertNull(restored.selectedItemKey("removed"))
        assertFalse(savedShelfKeys(saved).contains("removed"))
        val retained = restored.row("retained")
        retained.reconcileItems(listOf("first", "kept-viewport", "kept-card"))
        assertEquals("kept-card", retained.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport("kept-viewport", 1, 59),
            retained.viewport(listOf("first", "kept-viewport", "kept-card")))

        val recreated = restored.row("removed")
        recreated.reconcileItems(listOf("fresh-card", "gone-card"))
        assertEquals("fresh-card", recreated.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport("fresh-card", 0, 0),
            recreated.viewport(listOf("fresh-card", "gone-card")))
    }

    @Test
    fun manyVisitedRowsKeepTheSelectedShelfWithinTheBoundedHistory() {
        val registry = positionedRegistry(
            "selected-early", "selected-card-1000", 1000,
            TvBrowseRowViewport("selected-card-998", 998, 157),
        )
        // The selected shelf becomes older than the retained composition history.
        repeat(100) { index ->
            val shelf = "recent-" + index
            val keys = cards(1200, shelf + "-card-")
            registry.row(shelf).apply {
                reconcileItems(keys)
                select(keys[1000], 1000)
                recordViewport(TvBrowseRowViewport(keys[998], 998, index + 1))
            }
        }

        val saved = save(registry)
        val savedKeys = savedShelfKeys(saved)
        assertTrue("Row history must remain bounded", savedKeys.size <= 32)
        assertTrue(savedKeys.contains("selected-early"))
        assertTrue(savedKeys.contains("recent-99"))
        assertFalse(savedKeys.contains("recent-0"))
        assertTrue(saved.size <= 3 + 32 * 6)

        val restored = restore(saved)
        val selectedKeys = cards(1200, "selected-card-")
        val selected = restored.row("selected-early")
        selected.reconcileItems(selectedKeys)
        assertEquals("selected-card-1000", selected.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport("selected-card-998", 998, 157),
            selected.viewport(selectedKeys))
        val newestKeys = cards(1200, "recent-99-card-")
        val newest = restored.row("recent-99")
        newest.reconcileItems(newestKeys)
        assertEquals(newestKeys[1000], newest.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport(newestKeys[998], 998, 100), newest.viewport(newestKeys))
    }

    @Test
    fun theCharacterBudgetPreservesTheSelectedShelfBeforeOlderHistory() {
        val selectedShelf = "selected-" + "s".repeat(800)
        val selectedKey = "selected-card-" + "k".repeat(1200)
        val viewportKey = "selected-viewport-" + "v".repeat(1200)
        val registry = positionedRegistry(
            selectedShelf, selectedKey, 5, TvBrowseRowViewport(viewportKey, 4, 317),
        )
        repeat(40) { index ->
            registry.row("row-" + index + "-" + "r".repeat(800)).apply {
                select("card-" + index + "-" + "c".repeat(1200), 7)
                recordViewport(TvBrowseRowViewport("viewport-" + index + "-" + "v".repeat(1200), 6, 11))
            }
        }

        val saved = save(registry)

        assertTrue(saved.sumOf { it.length.toLong() } <= 32 * 1024)
        assertTrue("This catalog must exercise character pruning as well as row pruning",
            savedShelfKeys(saved).size < 32)
        assertTrue(savedShelfKeys(saved).contains(selectedShelf))
        val restored = restore(save(restore(saved)))
        val row = restored.row(selectedShelf)
        val currentKeys = listOf("a", "b", "c", "d", viewportKey, selectedKey)
        row.reconcileItems(currentKeys)
        assertEquals(selectedKey, row.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport(viewportKey, 4, 317), row.viewport(currentKeys))
    }

    @Test
    fun anIdentityBeyondTheCharacterBudgetLeavesAValidBoundedFallback() {
        val hugeShelf = "oversized-" + "x".repeat(40_000)
        val registry = positionedRegistry(
            hugeShelf, "unsavable-selected", 9, TvBrowseRowViewport("unsavable-viewport", 8, 67),
        )
        registry.row("current-small-row").apply {
            select("current-card", 1)
            recordViewport(TvBrowseRowViewport("current-first", 0, 23))
        }

        val saved = save(registry)
        assertTrue(saved.sumOf { it.length.toLong() } <= 32 * 1024)
        assertFalse(savedShelfKeys(saved).contains(hugeShelf))
        val restored = restore(saved)
        assertNull(restored.selectedItemKey(hugeShelf))
        val kept = restored.row("current-small-row")
        assertEquals("current-card", kept.selectedItemKey.value)
        assertEquals(TvBrowseRowViewport("current-first", 0, 23),
            kept.viewport(listOf("current-first", "current-card")))
    }

    @Test
    fun malformedOrOverflowingSavedRowsAreRejected() {
        val valid = listOf("1", "catalog", "1", "catalog", "d", "3", "c", "2", "37")
        assertNotNull(TvBrowseRowStateRegistry.Saver.restore(valid))
        assertNotNull(TvBrowseRowStateRegistry.Saver.restore(listOf("1", "", "0")))
        fun altered(index: Int, value: String) = valid.toMutableList().apply { set(index, value) }.toList()
        val invalid = listOf(
            emptyList(),
            valid.take(2),
            altered(0, "unknown-version"),
            altered(1, "missing-selected-shelf"),
            altered(1, " "),
            altered(2, "-1"),
            altered(2, "33"),
            altered(2, "not-a-count"),
            altered(2, "9999999999999999999999"),
            valid.dropLast(1),
            valid + "unexpected-tail",
            altered(3, ""),
            altered(3, " "),
            altered(4, " "),
            altered(5, "-1"),
            altered(5, "1000001"),
            altered(5, "2147483648"),
            altered(5, "not-an-index"),
            altered(6, " "),
            altered(7, "-1"),
            altered(7, "1000001"),
            altered(7, "not-an-index"),
            altered(8, "-1"),
            altered(8, "1000001"),
            altered(8, "not-an-offset"),
            altered(3, "x".repeat(40_000)),
            listOf("1", "catalog", "2") + valid.drop(3) + valid.drop(3),
            listOf("1", "", "33") + List(33) { index ->
                listOf("row-" + index, "", "0", "", "0", "0")
            }.flatten(),
        )
        invalid.forEachIndexed { index, values ->
            assertNull("Malformed horizontal state variant " + index,
                TvBrowseRowStateRegistry.Saver.restore(values))
        }
    }

    private fun positionedRegistry(
        shelfKey: String,
        selectedKey: String,
        selectedIndex: Int,
        viewport: TvBrowseRowViewport,
    ) = TvBrowseRowStateRegistry().apply {
        row(shelfKey).apply {
            select(selectedKey, selectedIndex)
            recordViewport(viewport)
        }
        markSelectedShelf(shelfKey)
    }

    private fun cards(count: Int, prefix: String = "card-") = (0 until count).map { prefix + it }

    private fun save(registry: TvBrowseRowStateRegistry): List<String> {
        val saved = with(TvBrowseRowStateRegistry.Saver) {
            object : SaverScope {
                override fun canBeSaved(value: Any): Boolean = true
            }.save(registry)
        }
        return (checkNotNull(saved) as List<*>).map { it as String }
    }

    private fun restore(saved: Any) = checkNotNull(TvBrowseRowStateRegistry.Saver.restore(saved))

    private fun savedShelfKeys(saved: List<String>) = saved.drop(3).chunked(6).map { it.first() }
}
