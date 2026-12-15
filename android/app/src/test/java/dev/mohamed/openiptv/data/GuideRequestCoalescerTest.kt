package dev.mohamed.openiptv.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GuideRequestCoalescerTest {
    @Test
    fun accountSwitchCannotReuseAnotherAccountsGuideRequest() = runTest {
        val cache = GuideRequestCoalescer<GuideRequestKey, String>(backgroundScope, 10_000L, 100L, 8)
        val key = GuideRequestKey(1L, 1L, "channel", GuideRequestWindow(0L, 30_000L))
        val accountA = key.copy(accountBoundary = PersonalizationBoundary("account-a", 1L))
        val accountB = key.copy(accountBoundary = PersonalizationBoundary("account-b", 2L))
        assertEquals("account-a", cache.load(accountA) { "account-a" })
        assertEquals("account-b", cache.load(accountB) { "account-b" })
        assertEquals("account-a", cache.load(accountA) { error("Expected only account A's cache") })
    }

    @Test
    fun equivalentConcurrentLoadsShareOneRequestAndSurviveOneCancelledWaiter() = runTest {
        val requestStarted = CompletableDeferred<Unit>()
        val releaseRequest = CompletableDeferred<Unit>()
        var loads = 0
        val cache = GuideRequestCoalescer<String, List<String>>(
            scope = backgroundScope,
            successTtlMs = 10_000L,
            orphanGraceMs = 100L,
            maxEntries = 8,
        )

        val first = async {
            cache.load("same") {
                loads += 1
                requestStarted.complete(Unit)
                releaseRequest.await()
                listOf("programme")
            }
        }
        requestStarted.await()
        val second = async {
            cache.load("same") {
                error("an equivalent request must not start a second loader")
            }
        }
        runCurrent()

        first.cancel()
        releaseRequest.complete(Unit)

        assertEquals(listOf("programme"), second.await())
        assertEquals(1, loads)
    }

    @Test
    fun rapidEquivalentRecompositionDoesNotMultiplyRemoteLoads() = runTest {
        val releaseRequest = CompletableDeferred<Unit>()
        var loads = 0
        val cache = GuideRequestCoalescer<String, Unit>(
            scope = backgroundScope,
            successTtlMs = 10_000L,
            orphanGraceMs = 350L,
            maxEntries = 8,
        )

        repeat(120) {
            val transientWaiter = async {
                cache.load("visible-channel") {
                    loads += 1
                    releaseRequest.await()
                }
            }
            runCurrent()
            transientWaiter.cancel()
            advanceTimeBy(2L)
            runCurrent()
        }
        val settledWaiter = async {
            cache.load("visible-channel") {
                error("rapid reattachment must keep the original request")
            }
        }
        runCurrent()
        releaseRequest.complete(Unit)

        settledWaiter.await()
        assertEquals(1, loads)
    }

    @Test
    fun orphanedLoadIsCancelledAfterGraceInsteadOfRunningOffScreen() = runTest {
        var cancelled = false
        val cache = GuideRequestCoalescer<String, Unit>(
            scope = backgroundScope,
            successTtlMs = 10_000L,
            orphanGraceMs = 100L,
            maxEntries = 8,
        )
        val waiter = async {
            cache.load("orphan") {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }
        runCurrent()

        waiter.cancel()
        advanceTimeBy(99L)
        runCurrent()
        assertFalse(cancelled)

        advanceTimeBy(1L)
        runCurrent()
        assertTrue(cancelled)
    }

    @Test
    fun successfulResultExpiresButFailuresAreImmediatelyRetryable() = runTest {
        var now = 1_000L
        var loads = 0
        val loaderScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val cache = GuideRequestCoalescer<String, Int>(
            scope = loaderScope,
            successTtlMs = 500L,
            orphanGraceMs = 100L,
            maxEntries = 8,
            nowMs = { now },
        )

        try {
            assertEquals(1, cache.load("success") { ++loads })
            assertEquals(1, cache.load("success") { ++loads })
            now += 501L
            assertEquals(2, cache.load("success") { ++loads })

            var failures = 0
            repeat(2) {
                runCatching {
                    cache.load("failure") {
                        failures += 1
                        error("retry me")
                    }
                }
            }
            assertEquals(2, failures)
        } finally {
            loaderScope.cancel()
        }
    }

    @Test
    fun nearbyWindowsExpandToOneSafeSuperset() {
        assertEquals(
            GuideRequestWindow(fromAt = 90_000L, toAt = 180_000L),
            coalescedGuideWindow(fromAt = 100_001L, toAt = 150_001L, bucketMs = 30_000L),
        )
        assertEquals(
            coalescedGuideWindow(100_001L, 150_001L),
            coalescedGuideWindow(100_999L, 150_999L),
        )
    }
}
