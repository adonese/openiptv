package dev.mohamed.openiptv.ui

import androidx.compose.runtime.saveable.SaverScope
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLibraryArrangementTest {
    @Test
    fun firstPaintStaysStableBeforeTheViewerMovesDownFromNavigation() {
        val layout = TvLibraryArrangement()
        layout.update(listOf(shelf("catalog", "a", "b")))
        val updated = layout.update(listOf(shelf("continue", "resume"), shelf("catalog", "new", "b", "a")))
        assertEquals(listOf("catalog", "continue"), updated.map { it.key })
        assertEquals(listOf("a", "b", "new"), updated.first().items.map { it.key })
    }

    @Test
    fun latePersonalRowsAndNewTitlesDoNotMoveTheViewersCurrentPosition() {
        val layout = TvLibraryArrangement()
        layout.update(listOf(shelf("first", "a"), shelf("second", "b", "c"), shelf("third", "d")))
        layout.focusedItemKey = "c"
        val updated = layout.update(listOf(
            shelf("first", "a"), shelf("continue", "resume"), shelf("favorites", "saved"),
            shelf("second", "new", "c", "b"), shelf("third", "d"),
        ))
        assertEquals(listOf("first", "second", "continue", "favorites", "third"), updated.map { it.key })
        assertEquals(listOf("b", "c", "new"), updated[1].items.map { it.key })
        layout.focusedItemKey = "resume"
        assertEquals(updated, layout.update(updated))
    }

    @Test
    fun removedTitlesDisappearAndANewFilterUsesItsOwnOrdering() {
        val layout = TvLibraryArrangement()
        layout.update(listOf(shelf("catalog", "a", "b")))
        layout.focusedItemKey = "b"
        val incoming = listOf(shelf("catalog", "new", "a"))
        assertEquals(incoming, layout.update(incoming))
        assertEquals(incoming, TvLibraryArrangement().update(incoming))
    }

    @Test
    fun savedLatePersonalRowsPreserveTheFocusedShelfAndResolveFreshCards() {
        val layout = TvLibraryArrangement()
        layout.update(listOf(shelf("first", "a"), shelf("second", "b", "c"), shelf("third", "d")))
        layout.focusedItemKey = "c"
        layout.update(listOf(
            shelf("first", "a"), shelf("continue", "resume"), shelf("favorites", "saved"),
            shelf("second", "new", "c", "b"), shelf("third", "d"),
        ))
        val restored = restore(save(layout))
        val current = listOf(
            freshShelf("first", "a"), freshShelf("continue", "resume"), freshShelf("favorites", "saved"),
            freshShelf("second", "newer", "new", "c", "b"), freshShelf("third", "d"),
        )

        val arranged = restored.update(current)

        assertEquals(listOf("first", "second", "continue", "favorites", "third"), arranged.map { it.key })
        assertEquals(listOf("b", "c", "newer", "new"), arranged[1].items.map { it.key })
        assertEquals("c", restored.focusedItemKey)
        val currentCard = current[3].items.single { it.key == "c" }
        val restoredCard = arranged[1].items[1]
        assertSame("Restoration must resolve the current card, including its action identity",
            currentCard, restoredCard)
        assertEquals("Fresh title c", restoredCard.displayTitle)
        assertEquals("https://example.invalid/current/c", restoredCard.entry.streamUrl)
        assertEquals("current-action:c", restoredCard.entry.metadata["action"])
    }

    @Test
    fun savingAgainBeforeTheFirstProjectionPublishesKeepsThePendingOrdering() {
        val layout = TvLibraryArrangement()
        layout.update(listOf(shelf("first", "a"), shelf("second", "b", "c"), shelf("third", "d")))
        layout.focusedItemKey = "c"
        val once = restore(save(layout))
        // A root route may unmount again while its initial asynchronous projection is held.
        // The renderer barrier has not published a terminal empty layout into this owner.
        val twice = restore(save(once))
        val current = listOf(
            freshShelf("continue", "resume"), freshShelf("first", "a"),
            freshShelf("second", "new", "c", "b"), freshShelf("third", "d"),
        )

        val arranged = twice.update(current)

        assertEquals(listOf("first", "second", "continue", "third"), arranged.map { it.key })
        assertEquals(listOf("b", "c", "new"), arranged[1].items.map { it.key })
    }

    @Test
    fun removedKeysDoNotResurrectCardsAndADeletedAnchorUsesCurrentOrdering() {
        val layout = TvLibraryArrangement()
        layout.update(listOf(shelf("removed-row", "gone"), shelf("catalog", "b", "c")))
        layout.focusedItemKey = "c"
        val saved = save(layout)
        val current = listOf(freshShelf("favorites", "saved"), freshShelf("catalog", "new", "c"))

        val arranged = restore(saved).update(current)

        assertEquals(listOf("favorites", "catalog"), arranged.map { it.key })
        assertEquals(listOf("new", "c"), arranged[1].items.map { it.key })
        assertTrue(arranged.flatMap { it.items }.none { it.key == "gone" || it.key == "b" })
        val withoutAnchor = listOf(freshShelf("favorites", "saved"), freshShelf("catalog", "new", "b"))
        assertEquals(withoutAnchor, restore(saved).update(withoutAnchor))
    }

    @Test
    fun aCompletedEmptyProjectionDiscardsSavedOrderingBeforeContentReturns() {
        val layout = TvLibraryArrangement()
        layout.update(listOf(shelf("first", "a"), shelf("second", "b", "c")))
        layout.focusedItemKey = "c"
        assertTrue(layout.update(emptyList()).isEmpty())
        val current = listOf(freshShelf("second", "c", "b"), freshShelf("first", "a"))

        assertEquals(current, restore(save(layout)).update(current))
    }

    @Test
    fun aLargeCatalogSavesOnlyTheViewportPrefixAndRestoresItsHorizontalPosition() {
        val catalog = (0 until 120).map { row ->
            val key = "row-" + row
            TvBrowseShelf(key, "Provider supplied category " + row, (0 until 250).map { column ->
                val id = key + "-card-" + column
                TvBrowseItem(
                    id, MediaEntry(id, 1L, id, ContentType.SERIES, name = "Provider supplied title " + id),
                    "Provider supplied title " + id, "Private fixture metadata " + id,
                )
            })
        }
        val layout = TvLibraryArrangement()
        layout.update(catalog)
        layout.focusedItemKey = "row-73-card-187"
        val saved = save(layout)
        val strings = (saved as List<*>).map { it as String }
        assertTrue("Thirty thousand loaded cards must not inflate route saved state", strings.size < 500)
        assertTrue("Saved keys should stay well below Android's shared state bundle budget",
            strings.sumOf { it.length * 2 + 8 } < 32_768)
        assertTrue("Only identity/order keys belong in the saved payload",
            strings.none { it.contains("Provider supplied") || it.contains("Private fixture") })
        val fresh = catalog.reversed().map { row ->
            row.copy(items = row.items.reversed().map { card ->
                card.copy(displayTitle = "Updated " + card.key, metadata = "Current details")
            })
        }

        val arranged = restore(saved).update(fresh)

        assertEquals("row-73", arranged[73].key)
        assertEquals("row-73-card-187", arranged[73].items[187].key)
        assertEquals("Updated row-73-card-187", arranged[73].items[187].displayTitle)
    }

    @Test
    fun anOversizedFocusedRowKeepsItsNumericAndKeyAnchorUsingOnlyCurrentCards() {
        val row = shelf("catalog", *(0 until 20_000).map { "card-" + it }.toTypedArray())
        val layout = TvLibraryArrangement()
        layout.update(listOf(row))
        layout.focusedItemKey = "card-19999"
        val saved = save(layout)
        assertTrue("A deep horizontal prefix must have a bounded saved payload", (saved as List<*>).size <= 16)
        val current = freshShelf("catalog",
            *(listOf("new-card") + row.items.map { it.key }.reversed()).toTypedArray())

        val arranged = restore(saved).update(listOf(current)).single()

        assertEquals("The selected card must stay at its saved index instead of rebasing to zero",
            "card-19999", arranged.items[19_999].key)
        assertSame(current.items.single { it.key == "card-19999" }, arranged.items[19_999])
        assertEquals(current.items.size, arranged.items.size)
        assertEquals(current.items.map { it.key }.toSet(), arranged.items.map { it.key }.toSet())
        assertEquals("Fresh title card-19999", arranged.items[19_999].displayTitle)
    }

    @Test
    fun anOversizedShelfPrefixPreservesItsAnchorAndClampsOnlyWhenCurrentRowsDisappear() {
        val catalog = (0 until 400).map { shelf("row-" + it, "card-" + it) }
        val layout = TvLibraryArrangement()
        layout.update(catalog)
        layout.focusedItemKey = "card-399"
        val saved = save(layout)
        assertTrue((saved as List<*>).size <= 16)
        val current = catalog.reversed().map { freshShelf(it.key, it.items.single().key) }

        val arranged = restore(saved).update(current)

        assertEquals("row-399", arranged[399].key)
        assertEquals("card-399", arranged[399].items.single().key)
        val remaining = current.filter { it.key == "row-399" || it.key == "row-398" }
        val shrunk = restore(saved).update(remaining)
        assertEquals("A removed prefix cannot create placeholder rows", 2, shrunk.size)
        assertEquals("row-399", shrunk.last().key)
        assertEquals(remaining.flatMap { it.items }.map { it.key }.toSet(),
            shrunk.flatMap { it.items }.map { it.key }.toSet())
    }

    @Test
    fun anIdentifierBeyondTheSavedStateBudgetLeavesNoRestorablePayload() {
        val hugeKey = "provider-title-id-" + "x".repeat(40_000)
        val layout = TvLibraryArrangement()
        layout.update(listOf(shelf("catalog", hugeKey)))
        layout.focusedItemKey = hugeKey

        assertNull("An unsavable identity must safely fall back to current data", saveOrNull(layout))
    }

    @Test
    fun malformedOrOverflowingSavedMetadataFallsBackInsteadOfRestoringAnInvalidAnchor() {
        val valid = listOf("2", "c", "catalog", "c", "1", "1", "1", "1", "first", "b")
        fun altered(index: Int, value: String) = valid.toMutableList().apply { set(index, value) }.toList()
        val invalid = listOf(
            emptyList(),
            valid.take(7),
            altered(0, "unknown-version"),
            altered(4, "not-an-index"),
            altered(4, "-1"),
            altered(5, "999999999999999999999999"),
            altered(4, "2147483647"),
            altered(6, "-1"),
            altered(6, "257"),
            altered(7, "not-a-count"),
            valid.dropLast(1),
            valid + "unexpected-tail",
            altered(1, "another-focused-owner"),
            altered(2, ""),
            altered(3, ""),
            altered(8, ""),
            altered(9, ""),
            altered(8, "catalog"),
            altered(9, "c"),
            altered(4, "2"),
            listOf("2", "c", "catalog", "c", "2", "0", "2", "0", "first", "first"),
            listOf("2", "c", "catalog", "c", "0", "2", "0", "2", "b", "b"),
            listOf("2", "", "", "", "0", "-1", "0", "0"),
            listOf("2", "c", "catalog", "c", "0", "0", "0", "0") + List(513) { "extra-" + it },
            listOf("2", "x".repeat(40_000), "catalog", "x".repeat(40_000), "0", "0", "0", "0"),
        )
        invalid.forEach { values ->
            assertNull("Malformed metadata must reset its route ordering: " + values.take(10),
                TvLibraryArrangement.Saver.restore(values))
        }
    }

    private fun save(layout: TvLibraryArrangement): Any = checkNotNull(saveOrNull(layout))

    private fun saveOrNull(layout: TvLibraryArrangement): Any? = with(TvLibraryArrangement.Saver) {
        object : SaverScope {
            override fun canBeSaved(value: Any): Boolean = true
        }.save(layout)
    }

    private fun restore(saved: Any) = checkNotNull(TvLibraryArrangement.Saver.restore(saved))

    private fun freshShelf(key: String, vararg ids: String) = TvBrowseShelf(key, "Fresh shelf " + key, ids.map {
        TvBrowseItem(
            it,
            MediaEntry(
                it, 1L, it, ContentType.SERIES, name = "Fresh title " + it,
                streamUrl = "https://example.invalid/current/" + it,
                metadata = mapOf("action" to "current-action:" + it),
            ),
            "Fresh title " + it, "Current metadata " + it,
        )
    })

    private fun shelf(key: String, vararg ids: String) = TvBrowseShelf(key, key, ids.map {
        TvBrowseItem(it, MediaEntry(it, 1L, it, ContentType.SERIES, name = it), it, "")
    })
}
