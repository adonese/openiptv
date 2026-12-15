package dev.mohamed.openiptv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteModalStateTest {
    @Test
    fun nestedModalsNotifyObserversOnlyAtVisibilityEdges() {
        val state = RouteModalState()
        val observed = mutableListOf<Boolean>()
        val stopObserving = state.observe(observed::add)

        state.onModalActiveChange(true)
        state.onModalActiveChange(true)
        state.onModalActiveChange(false)

        assertTrue(state.isActive)
        assertEquals(1, state.depth)
        assertEquals(listOf(false, true), observed)

        state.onModalActiveChange(false)

        assertFalse(state.isActive)
        assertEquals(0, state.depth)
        assertEquals(listOf(false, true, false), observed)

        stopObserving()
        state.onModalActiveChange(true)
        assertEquals(listOf(false, true, false), observed)
    }

    @Test
    fun aggregateContributionDeduplicatesCallbacksAndBalancesAlongsideRouteModal() {
        val state = RouteModalState()
        val topBar = RouteModalContribution(state)

        topBar.update(true)
        topBar.update(true)
        assertEquals(1, state.depth)

        state.onModalActiveChange(true)
        topBar.update(false)
        topBar.update(false)
        assertTrue(state.isActive)
        assertEquals(1, state.depth)

        state.onModalActiveChange(false)
        topBar.close()
        assertFalse(state.isActive)
        assertEquals(0, state.depth)
    }
}
