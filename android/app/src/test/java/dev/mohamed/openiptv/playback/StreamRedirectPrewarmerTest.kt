package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamRedirectPrewarmerTest {
    private fun spec(id: Int) = PlaybackSpec(
        mediaId = "1:movie:$id", title = "Fixture", uri = "http://provider.example/movie/$id",
        progressAccountNamespace = "fixture-owner", progressAccountEpoch = 1L,
        headers = mapOf("Authorization" to "Bearer fixture"),
        progressSourceSnapshot = PlaybackProgressSourceSnapshot(
            mediaId = "1:movie:$id", providerId = 1L, rootMediaId = "1:movie:$id",
            mediaType = ContentType.MOVIE, canonicalTitle = "Fixture", year = null,
            externalIds = emptyMap(), providerConfigurationRevision = 1L,
        ),
    )

    private fun key(spec: PlaybackSpec) = streamRedirectKey(spec.uri, spec, spec.playbackRequestHeaders())
    private fun cache() = StreamRedirectCache().apply { seedRedirectingOrigins(listOf("http://provider.example")) }
    private fun target(request: Request) = "http://edge.example${request.url.encodedPath}"

    @Test
    fun manySelectionsKeepOneWorkerAndOnlyTheLatestPendingRequest() {
        val executor = QueuedExecutor()
        val cache = cache()
        val opened = mutableListOf<String>()
        val prewarmer = StreamRedirectPrewarmer(Call.Factory { request ->
            FixtureCall(request) { opened += request.url.toString(); redirect(request) }
        }, cache, executor, resolveHost = {})
        repeat(100) { prewarmer.prewarm(spec(it)) }
        assertEquals(1, executor.tasks.size)
        assertDoesNotWait(cache, key(spec(99)))
        executor.runNext()
        assertEquals(listOf(spec(99).uri), opened)
        assertEquals("http://edge.example/movie/99", cache.target(key(spec(99))))
    }

    @Test
    fun latestSelectionNeverJoinsBehindACancelledButStillUnwindingCall() {
        val executor = QueuedExecutor()
        val cache = cache()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val opened = mutableListOf<String>()
        lateinit var firstCall: FixtureCall
        val prewarmer = StreamRedirectPrewarmer(Call.Factory { request ->
            FixtureCall(request) {
                opened += request.url.toString()
                if (request.url.toString() == spec(1).uri) {
                    firstStarted.countDown()
                    check(releaseFirst.await(5, TimeUnit.SECONDS))
                }
                redirect(request)
            }.also { if (request.url.toString() == spec(1).uri) firstCall = it }
        }, cache, executor, resolveHost = {})
        prewarmer.prewarm(spec(1))
        val worker = thread(isDaemon = true) { executor.runNext() }
        try {
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
            prewarmer.prewarm(spec(2))
            assertTrue(firstCall.isCanceled())
            assertDoesNotWait(cache, key(spec(2)))
            releaseFirst.countDown()
            worker.join(2_000L)
            assertFalse(worker.isAlive)
            assertEquals(listOf(spec(1).uri, spec(2).uri), opened)
            assertNull("late cancelled response must not publish", cache.target(key(spec(1))))
            assertEquals("http://edge.example/movie/2", cache.target(key(spec(2))))
        } finally {
            prewarmer.cancel()
            releaseFirst.countDown()
            worker.join(2_000L)
        }
    }

    @Test
    fun cancelReleasesActiveWaitersAndDropsPendingWorkEvenIfResponseArrivesLate() {
        val executor = QueuedExecutor()
        val cache = cache()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val opened = mutableListOf<String>()
        lateinit var activeCall: FixtureCall
        val prewarmer = StreamRedirectPrewarmer(Call.Factory { request ->
            FixtureCall(request) {
                opened += request.url.toString()
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                redirect(request)
            }.also { activeCall = it }
        }, cache, executor, resolveHost = {})
        prewarmer.prewarm(spec(1))
        val worker = thread(isDaemon = true) { executor.runNext() }
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            prewarmer.prewarm(spec(2))
            prewarmer.cancel()
            assertTrue(activeCall.isCanceled())
            assertDoesNotWait(cache, key(spec(1)))
            assertDoesNotWait(cache, key(spec(2)))
            release.countDown()
            worker.join(2_000L)
            assertFalse(worker.isAlive)
            assertEquals(listOf(spec(1).uri), opened)
            assertNull(cache.target(key(spec(1))))
            assertNull(cache.target(key(spec(2))))
        } finally {
            prewarmer.cancel()
            release.countDown()
            worker.join(2_000L)
        }
    }

    @Test
    fun cancelBeforeWorkerRunsDoesNotSendAnyRequest() {
        val executor = QueuedExecutor()
        var requests = 0
        var dnsLookups = 0
        val prewarmer = StreamRedirectPrewarmer(Call.Factory { request ->
            requests++
            FixtureCall(request) { redirect(request) }
        }, cache(), executor, resolveHost = { dnsLookups++ })
        prewarmer.prewarm(spec(1))
        prewarmer.cancel()
        executor.runNext()
        assertEquals(0, requests)
        assertEquals(0, dnsLookups)
    }

    @Test
    fun queuedProbeRechecksTargetAlreadyLearnedByNormalPlayback() {
        val executor = QueuedExecutor()
        val cache = cache()
        var requests = 0
        val prewarmer = StreamRedirectPrewarmer(Call.Factory { request ->
            requests++
            FixtureCall(request) { redirect(request) }
        }, cache, executor, resolveHost = {})
        prewarmer.prewarm(spec(1))
        cache.remember(key(spec(1)), "http://edge.example/normal-playback")
        executor.runNext()
        assertEquals("http://edge.example/normal-playback", cache.target(key(spec(1))))
        assertEquals(0, requests)
    }

    @Test
    fun rejectedWorkerLeavesNoJoinableResolutionAndCanBeRetried() {
        val executor = QueuedExecutor()
        var reject = true
        val cache = cache()
        val prewarmer = StreamRedirectPrewarmer(Call.Factory { request -> FixtureCall(request) { redirect(request) } },
            cache, Executor { task -> if (reject) throw java.util.concurrent.RejectedExecutionException() else executor.execute(task) },
            resolveHost = {})
        prewarmer.prewarm(spec(1))
        assertDoesNotWait(cache, key(spec(1)))
        reject = false
        prewarmer.prewarm(spec(2))
        executor.runNext()
        assertEquals("http://edge.example/movie/2", cache.target(key(spec(2))))
    }

    @Test
    fun onlyAnHlsPlayIsProbedWhenItOpens() {
        // A progressive first open would wait for a probe barely ahead of it; HLS keeps its probe.
        assertTrue(prewarmsRedirectAtOpen(playsAsHls = true, livePreviewPending = false))
        assertFalse(prewarmsRedirectAtOpen(playsAsHls = false, livePreviewPending = false))
        assertFalse(prewarmsRedirectAtOpen(playsAsHls = true, livePreviewPending = true))
        assertFalse(prewarmsRedirectAtOpen(playsAsHls = false, livePreviewPending = true))
    }

    private fun assertDoesNotWait(cache: StreamRedirectCache, key: StreamRedirectKey) {
        val started = System.nanoTime()
        assertNull(cache.awaitTarget(key))
        assertTrue("Queued/cancelled probes must not impose the two-second join timeout",
            System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(500))
    }

    private fun redirect(request: Request): Response = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(302).message("Found")
        .header("Location", target(request)).body("".toResponseBody()).build()

    private class QueuedExecutor : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun runNext() { tasks.removeFirst().run() }
    }

    private class FixtureCall(private val request: Request, private val response: () -> Response) : Call {
        @Volatile private var cancelled = false
        @Volatile private var executed = false
        override fun request() = request
        override fun execute(): Response { executed = true; return response() }
        override fun enqueue(responseCallback: Callback) = error("Fixture uses synchronous calls")
        override fun cancel() { cancelled = true }
        override fun isExecuted() = executed
        override fun isCanceled() = cancelled
        override fun timeout(): Timeout = Timeout.NONE
        override fun clone(): Call = FixtureCall(request, response)
    }
}
