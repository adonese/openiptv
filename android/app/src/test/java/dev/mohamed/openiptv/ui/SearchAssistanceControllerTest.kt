package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.account.RecentSearch
import dev.mohamed.openiptv.account.SearchAssistance
import dev.mohamed.openiptv.account.SearchSuggestion
import dev.mohamed.openiptv.domain.ContentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SearchAssistanceControllerTest {
    private fun result(query: String) = SearchAssistance(suggestions = listOf(SearchSuggestion(query, query, query, ContentType.LIVE)))

    @Test fun debounceAndNonCooperativeOldResponseCannotReplaceLatestQuery() = runTest {
        val calls = mutableListOf<String>()
        val controller = SearchAssistanceController(backgroundScope, 1,
            fetch = { query, _, _ ->
                calls += query
                if (query == "old") withContext(NonCancellable) { delay(1000) }
                result(query)
            }, record = { _, _, _ -> fail("Typing must never record history") }, remove = { _, _ -> })
        controller.request("o", null)
        advanceTimeBy(100)
        controller.request("old", null)
        advanceTimeBy(250); runCurrent()
        controller.request("new", null)
        advanceTimeBy(250); runCurrent()
        assertEquals("new", controller.state.value.suggestions.single().query)
        advanceTimeBy(1500); runCurrent()
        assertEquals(listOf("old", "new"), calls)
        assertEquals("new", controller.state.value.suggestions.single().query)
    }

    @Test fun accountSwitchClearsStateAndRejectsOldReadEvenWhenCancellationIsIgnored() = runTest {
        val controller = SearchAssistanceController(backgroundScope, 1,
            fetch = { query, _, owner -> withContext(NonCancellable) { delay(if (owner == 1) 1000 else 10) }; result(query) },
            record = { _, _, _ -> }, remove = { _, _ -> })
        controller.request("private old account", null, immediate = true); runCurrent()
        controller.changeOwner(2)
        assertEquals(SearchAssistance(), controller.state.value)
        controller.request("new account", null, immediate = true)
        advanceTimeBy(1100); runCurrent()
        assertEquals("new account", controller.state.value.suggestions.single().query)
    }

    @Test fun explicitWritesAreOrderedAndQueuedOldAccountMutationsAreDiscarded() = runTest {
        val release = CompletableDeferred<Unit>()
        val actions = mutableListOf<String>()
        val controller = SearchAssistanceController(backgroundScope, 1,
            fetch = { _, _, _ -> SearchAssistance() },
            record = { query, _, owner -> actions += "$owner:save:$query"; if (query == "first") release.await() },
            remove = { recent, owner -> actions += "$owner:remove:${recent?.query ?: "all"}" })
        controller.request("typed", ContentType.LIVE)
        advanceTimeBy(300); runCurrent()
        assertTrue(actions.isEmpty())
        controller.submit("first"); runCurrent()
        controller.delete(RecentSearch("first", ContentType.LIVE, "")); runCurrent()
        assertEquals(listOf("1:save:first"), actions)
        release.complete(Unit); runCurrent()
        assertEquals(listOf("1:save:first", "1:remove:first"), actions)
        controller.submit("old queued")
        controller.changeOwner(2)
        controller.submit("new explicit"); runCurrent()
        assertEquals("2:save:new explicit", actions.last())
        assertFalse(actions.any { "old queued" in it })
    }

    @Test fun unavailableSuggestionsLeaveAnEmptyOptionalSurface() = runTest {
        val controller = SearchAssistanceController(backgroundScope, 1,
            fetch = { _, _, _ -> error("Offline") }, record = { _, _, _ -> }, remove = { _, _ -> })
        controller.request("still searchable", null)
        advanceTimeBy(300); runCurrent()
        assertEquals(SearchAssistance(), controller.state.value)
    }
    @Test fun deletingImmediatelyInvalidatesHeldGetAndSameContextRefreshKeepsKnownButtons() = runTest {
        val recent = RecentSearch("old", ContentType.LIVE, "")
        val known = result("catalog").copy(recentSearches = listOf(recent))
        val heldGet = CompletableDeferred<Unit>()
        val heldDelete = CompletableDeferred<Unit>()
        var reads = 0
        val controller = SearchAssistanceController(backgroundScope, 1,
            fetch = { _, _, _ ->
                reads++
                if (reads == 2) withContext(NonCancellable) { heldGet.await() }
                if (reads < 3) known else result("catalog")
            }, record = { _, _, _ -> }, remove = { _, _ -> heldDelete.await() })
        controller.request("", ContentType.LIVE, immediate = true); runCurrent()
        controller.request("", ContentType.LIVE, immediate = true); runCurrent()
        assertEquals(known, controller.state.value)
        controller.delete(recent); runCurrent()
        assertTrue(controller.state.value.recentSearches.isEmpty())
        assertEquals(known.suggestions, controller.state.value.suggestions)
        heldGet.complete(Unit); runCurrent()
        assertTrue(controller.state.value.recentSearches.isEmpty())
        // A new refresh during queued deletion must not resurrect the server's old history.
        controller.request("", ContentType.LIVE, immediate = true); runCurrent()
        assertEquals(2, reads)
        heldDelete.complete(Unit); runCurrent()
        assertEquals(result("catalog"), controller.state.value)
    }

    @Test fun sameContextFailureRetainsDataButProviderScopeChangeClearsAndRejectsOldRead() = runTest {
        val held = CompletableDeferred<Unit>()
        var reads = 0
        val controller = SearchAssistanceController(backgroundScope, 1,
            fetch = { _, _, _ ->
                reads++
                if (reads == 2) error("Offline refresh")
                if (reads == 3) withContext(NonCancellable) { held.await() }
                result("all-provider title")
            }, record = { _, _, _ -> }, remove = { _, _ -> })
        controller.request("same", null, immediate = true); runCurrent()
        controller.request("same", null, immediate = true); runCurrent()
        assertEquals(result("all-provider title"), controller.state.value)
        controller.request("same", null, immediate = true); runCurrent()
        controller.request("same", null, immediate = true, providerId = 42L); runCurrent()
        assertEquals(SearchAssistance(), controller.state.value)
        held.complete(Unit); runCurrent()
        assertEquals(SearchAssistance(), controller.state.value)
        assertEquals(3, reads)
        controller.request("same", null, immediate = true, providerId = 43L); runCurrent()
        assertEquals(3, reads)
    }

    @Test fun replayedRecentSearchIsSavedUnderItsOwnType() = runTest {
        val saved = mutableListOf<Pair<String, ContentType?>>()
        val controller = SearchAssistanceController(backgroundScope, 1,
            fetch = { _, _, _ -> SearchAssistance() }, record = { query, type, _ -> saved += query to type }, remove = { _, _ -> })
        controller.request("", null, immediate = true); runCurrent()
        // Replaying "Friends" (Series) from the unfiltered blank screen.
        controller.useFilter(ContentType.SERIES)
        controller.submit("Friends"); runCurrent()
        assertEquals(listOf("Friends" to ContentType.SERIES), saved)
    }

    @Test fun refusedRemovalShowsTheHistoryAgainAndSaysSo() = runTest {
        val first = RecentSearch("first", ContentType.MOVIE, "")
        val second = RecentSearch("second", null, "")
        val history = SearchAssistance(recentSearches = listOf(first, second))
        val failures = mutableListOf<RecentSearch?>()
        var reads = 0
        val controller = SearchAssistanceController(backgroundScope, 1,
            fetch = { _, _, _ -> reads++; if (reads > 1) error("Offline") else history },
            record = { _, _, _ -> }, remove = { _, _ -> error("HTTP 500") }, onRemoveFailed = { failures += it })
        controller.request("", null, immediate = true); runCurrent()
        controller.delete(first)
        assertEquals(listOf(second), controller.state.value.recentSearches)
        runCurrent()
        assertEquals(listOf<RecentSearch?>(first), failures)
        assertEquals(listOf(first, second), controller.state.value.recentSearches)
        // The refresh after a refused removal asks the server again.
        assertEquals(2, reads)
        controller.delete(null); runCurrent()
        assertEquals(listOf(first, null), failures)
        assertEquals(listOf(first, second), controller.state.value.recentSearches)
    }

}
