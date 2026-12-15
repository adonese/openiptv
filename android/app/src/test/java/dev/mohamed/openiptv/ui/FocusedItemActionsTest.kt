package dev.mohamed.openiptv.ui

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusedItemActionsTest {
    @After
    fun clear() = FocusedItemActions.clearForTest()

    @Test
    fun menuOpensTheFocusedCardsActionsOnly() {
        var opened = 0
        val card = Any()
        assertFalse("nothing focused: Menu keeps moving focus to the tabs", FocusedItemActions.open())

        FocusedItemActions.focused(card) { opened++ }
        assertTrue(FocusedItemActions.open())
        assertEquals(1, opened)

        FocusedItemActions.released(card)
        assertFalse(FocusedItemActions.open())
        assertEquals(1, opened)
    }

    @Test
    fun aLateReleaseFromThePreviousCardKeepsTheNewOne() {
        var opened = ""
        val previous = Any()
        val next = Any()
        FocusedItemActions.focused(previous) { opened = "previous" }
        // Focus moves: the next card can report focus before the previous one reports its loss.
        FocusedItemActions.focused(next) { opened = "next" }
        FocusedItemActions.released(previous)

        assertTrue(FocusedItemActions.open())
        assertEquals("next", opened)
    }
}
