package dev.mohamed.openiptv.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderReadConcurrencyTest {
    @Test
    fun singleProviderTimeoutClosesWorkAndBecomesAnOrdinaryReadFailure() = runTest {
        var released = false
        val failure = runCatching {
            withProviderReadTimeout(100L) {
                try {
                    awaitCancellation()
                } finally {
                    released = true
                }
            }
        }.exceptionOrNull()

        assertEquals(100L, currentTime)
        assertTrue(released)
        assertTrue(failure is ProviderReadTimeoutException)
    }

    @Test
    fun cancellingSingleProviderReadIsNotReportedAsATimeout() = runTest {
        var observed: Throwable? = null
        val job = launch {
            try {
                withProviderReadTimeout(10_000L) { awaitCancellation() }
            } catch (error: Throwable) {
                observed = error
                throw error
            }
        }
        testScheduler.runCurrent()
        job.cancel()
        job.join()

        assertTrue(observed is CancellationException)
        assertEquals(0L, currentTime)
    }

    @Test
    fun hungAndHealthyProvidersCompleteWithinOneTimeoutAndRetainConfiguredOrder() = runTest {
        val batch = aggregateProviderReadsConcurrently(
            providers = listOf("hung", "first", "second"),
            timeoutMs = 100L,
            budget = ProviderReadConcurrencyBudget(maxConcurrentReads = 3),
        ) { provider ->
            when (provider) {
                "hung" -> awaitCancellation()
                "first" -> {
                    delay(70L)
                    listOf("first-result")
                }
                else -> {
                    delay(10L)
                    listOf("second-result")
                }
            }
        }

        assertEquals(100L, currentTime)
        assertEquals(listOf("first-result", "second-result"), batch.items)
        assertEquals(listOf("Timeout"), batch.failureTypes)
    }

    @Test
    fun ordinaryFailuresBecomePartialResultsButFatalErrorsPropagate() = runTest {
        val partial = aggregateProviderReadsConcurrently(
            providers = listOf("failed", "healthy"),
            timeoutMs = 1_000L,
            budget = ProviderReadConcurrencyBudget(maxConcurrentReads = 2),
        ) { provider ->
            if (provider == "failed") throw IllegalStateException("provider secret must not escape")
            listOf("healthy-result")
        }

        assertEquals(listOf("healthy-result"), partial.items)
        assertEquals(listOf("IllegalStateException"), partial.failureTypes)

        val fatal = AssertionError("fatal")
        var thrown: Throwable? = null
        try {
            aggregateProviderReadsConcurrently<String, String>(
                providers = listOf("fatal"),
                timeoutMs = 1_000L,
                budget = ProviderReadConcurrencyBudget(maxConcurrentReads = 1),
            ) { throw fatal }
        } catch (error: Throwable) {
            thrown = error
        }
        assertTrue(thrown is AssertionError)
        assertEquals("fatal", thrown?.message)
    }

    @Test
    fun aggregateCancellationIsNotConvertedIntoAProviderFailure() = runTest {
        var observed: Throwable? = null
        val job = launch {
            try {
                aggregateProviderReadsConcurrently<String, String>(
                    providers = listOf("hung"),
                    timeoutMs = 10_000L,
                    budget = ProviderReadConcurrencyBudget(maxConcurrentReads = 1),
                ) { awaitCancellation() }
            } catch (error: Throwable) {
                observed = error
                throw error
            }
        }
        testScheduler.runCurrent()

        job.cancel()
        testScheduler.runCurrent()

        assertTrue(job.isCancelled)
        assertTrue(observed is CancellationException)
    }

    @Test
    fun queuedReadTimesOutBeforeAcquiringTheSharedPermit() = runTest {
        val budget = ProviderReadConcurrencyBudget(maxConcurrentReads = 1)
        val permitHolder = launch {
            budget.withPermit { awaitCancellation() }
        }
        testScheduler.runCurrent()
        var readInvoked = false

        val batch = aggregateProviderReadsConcurrently(
            providers = listOf("queued"),
            timeoutMs = 100L,
            budget = budget,
        ) {
            readInvoked = true
            listOf("unexpected")
        }

        assertEquals(100L, currentTime)
        assertEquals(emptyList<String>(), batch.items)
        assertEquals(listOf("Timeout"), batch.failureTypes)
        assertTrue(!readInvoked)
        permitHolder.cancel()
    }

    @Test
    fun sharedBudgetBoundsConcurrentAggregatesAndEachRetainsConfiguredOrder() = runTest {
        val budget = ProviderReadConcurrencyBudget(maxConcurrentReads = 2)
        var activeReads = 0
        var peakActiveReads = 0

        suspend fun read(provider: String): List<String> {
            activeReads++
            peakActiveReads = maxOf(peakActiveReads, activeReads)
            return try {
                delay(if (provider.endsWith("slow")) 50L else 10L)
                listOf("$provider-result")
            } finally {
                activeReads--
            }
        }

        val first = async {
            aggregateProviderReadsConcurrently(
                providers = listOf("first-slow", "first-fast", "first-last"),
                timeoutMs = 1_000L,
                budget = budget,
                read = ::read,
            )
        }
        val second = async {
            aggregateProviderReadsConcurrently(
                providers = listOf("second-fast", "second-slow", "second-last"),
                timeoutMs = 1_000L,
                budget = budget,
                read = ::read,
            )
        }

        assertEquals(
            listOf("first-slow-result", "first-fast-result", "first-last-result"),
            first.await().items,
        )
        assertEquals(
            listOf("second-fast-result", "second-slow-result", "second-last-result"),
            second.await().items,
        )
        assertEquals(2, peakActiveReads)
    }

    @Test
    fun reducerKeepsRetainedResultsBoundedAcrossManyProviders() = runTest {
        val retainedSizes = mutableListOf<Int>()

        val batch = aggregateProviderReadsConcurrently(
            providers = (1..20).toList(),
            timeoutMs = 1_000L,
            budget = ProviderReadConcurrencyBudget(maxConcurrentReads = 3),
            reduceItems = { retained, incoming ->
                (retained + incoming).take(5).also { retainedSizes += it.size }
            },
        ) { provider ->
            List(100) { item -> "$provider:$item" }
        }

        assertEquals(listOf("1:0", "1:1", "1:2", "1:3", "1:4"), batch.items)
        assertTrue(retainedSizes.isNotEmpty())
        assertTrue(retainedSizes.all { it <= 5 })
    }
}
