package dev.mohamed.openiptv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TvDiscoveryFocusStateTest {
    @Test
    fun transientBlurRetainsPresentationButStopsOnlyTheBlurredPreview() {
        val focusedA = TvDiscoveryFocusState().focused("a")
        val blurredA = focusedA.blurred("a")

        assertEquals("a", blurredA.presentedEntryId)
        assertNull(blurredA.previewEntryId)

        val focusedB = blurredA.focused("b")
        assertEquals("b", focusedB.presentedEntryId)
        assertEquals("b", focusedB.previewEntryId)
        assertEquals(focusedB, focusedB.blurred("a"))
    }

    @Test
    fun reconciliationKeepsValidSelectionAndFallsBackWithoutPreviewingTheFallback() {
        val retained = TvDiscoveryFocusState("b", "b").reconcile(listOf("a", "b"))
        assertEquals("b", retained.presentedEntryId)
        assertEquals("b", retained.previewEntryId)

        val removed = retained.reconcile(listOf("a", "c"))
        assertEquals("a", removed.presentedEntryId)
        assertNull(removed.previewEntryId)

        assertEquals(TvDiscoveryFocusState(), removed.reconcile(emptyList()))
    }
}
