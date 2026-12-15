package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class StreamRedirectCacheTest {
    private val original = "http://provider.example/movie/u/p/42.mkv"
    private val edge = "http://tok1.vod7.edge.example:80/live/play/abc/42"
    private val edge2 = "http://tok2.vod9.edge.example:80/live/play/def/42"

    private fun key(url: String) = StreamRedirectKey(url)

    private class FakeAttempt(
        private val failures: Map<String, IOException> = emptyMap(),
        private val redirects: Map<String, String> = emptyMap(),
    ) : RedirectOpenAttempt {
        val opened = mutableListOf<String>()
        var abandoned = 0
        private var last: String? = null

        override fun open(url: String): Long {
            opened += url
            failures[url]?.let { throw it }
            last = redirects[url] ?: url
            return 1_000L
        }

        override fun resolvedUrl(): String? = last

        override fun abandon() {
            abandoned++
        }
    }

    @Test
    fun firstOpenFollowsRedirectAndLaterOpensGoStraightToTheEdge() {
        val cache = StreamRedirectCache()
        val first = FakeAttempt(redirects = mapOf(original to edge))
        assertEquals(1_000L, cache.openWithRedirectReuse(key(original), first))
        assertEquals(listOf(original), first.opened)

        val seek = FakeAttempt()
        cache.openWithRedirectReuse(key(original), seek)
        assertEquals(listOf(edge), seek.opened)
        assertEquals(0, seek.abandoned)
    }

    @Test
    fun failedEdgeFallsBackToOriginalAndLearnsTheNewTarget() {
        val cache = StreamRedirectCache()
        cache.remember(key(original), edge)
        val attempt = FakeAttempt(
            failures = mapOf(edge to IOException("HTTP 403")),
            redirects = mapOf(original to edge2),
        )
        cache.openWithRedirectReuse(key(original), attempt)
        assertEquals(listOf(edge, original), attempt.opened)
        assertEquals(1, attempt.abandoned)
        assertEquals(edge2, cache.target(key(original)))
    }

    @Test
    fun failureOnOriginalAfterFallbackPropagates() {
        val cache = StreamRedirectCache()
        cache.remember(key(original), edge)
        val attempt = FakeAttempt(failures = mapOf(edge to IOException("410"), original to IOException("407")))
        try {
            cache.openWithRedirectReuse(key(original), attempt)
            fail("expected the provider error")
        } catch (error: IOException) {
            assertEquals("407", error.message)
        }
        assertNull(cache.target(key(original)))
    }

    @Test
    fun cancellationOfEdgeOpenDoesNotRetryOriginal() {
        val cache = StreamRedirectCache()
        cache.remember(key(original), edge)
        val attempt = FakeAttempt(failures = mapOf(edge to InterruptedIOException("cancelled")))
        try {
            cache.openWithRedirectReuse(key(original), attempt)
            fail("expected cancellation")
        } catch (_: InterruptedIOException) {
        }
        assertEquals(listOf(edge), attempt.opened)
        assertEquals(edge, cache.target(key(original)))
    }

    @Test
    fun timeoutOnEdgeIsAProviderFailureNotACancellation() {
        assertFalse(SocketTimeoutException("timeout").isPlaybackCancellation())
        assertTrue(InterruptedIOException("interrupted").isPlaybackCancellation())
        assertFalse(IOException("reset").isPlaybackCancellation())

        val cache = StreamRedirectCache()
        cache.remember(key(original), edge)
        val attempt = FakeAttempt(failures = mapOf(edge to SocketTimeoutException("slow edge")))
        cache.openWithRedirectReuse(key(original), attempt)
        assertEquals(listOf(edge, original), attempt.opened)
    }

    @Test
    fun directStreamsAndNonHttpSourcesAreNotRemembered() {
        val cache = StreamRedirectCache()
        cache.openWithRedirectReuse(key(original), FakeAttempt())
        assertNull(cache.target(key(original)))

        val local = "file:///sdcard/recording.ts"
        val attempt = FakeAttempt(redirects = mapOf(local to edge))
        cache.openWithRedirectReuse(key(local), attempt)
        assertNull(cache.target(key(local)))
        cache.remember(key(original), "rtmp://edge.example/live")
        assertNull(cache.target(key(original)))
    }

    @Test
    fun targetsExpireAndAreBounded() {
        var now = 1_000L
        val cache = StreamRedirectCache(ttlMs = 10_000L, maxEntries = 2, nowMs = { now })
        cache.remember(key(original), edge)
        now += 9_999L
        assertEquals(edge, cache.target(key(original)))
        now += 1L
        assertNull(cache.target(key(original)))

        cache.remember(key("http://p.example/a.ts"), "http://e.example/a")
        cache.remember(key("http://p.example/b.ts"), "http://e.example/b")
        cache.remember(key("http://p.example/c.ts"), "http://e.example/c")
        assertNull(cache.target(key("http://p.example/a.ts")))
        assertEquals("http://e.example/c", cache.target(key("http://p.example/c.ts")))
    }

    @Test
    fun forgetKeepsANewerTarget() {
        val cache = StreamRedirectCache()
        cache.remember(key(original), edge2)
        cache.forget(key(original), edge)
        assertEquals(edge2, cache.target(key(original)))
    }

    @Test
    fun speculativeResolutionOnlyForOriginsSeenRedirecting() {
        val cache = StreamRedirectCache()
        assertNull(cache.beginResolution(key(original)))

        cache.remember(key("http://provider.example/live/u/p/7.ts"), "http://tok.s11.edge.example/live/play/x/7")
        val resolution = requireNotNull(cache.beginResolution(key(original)))
        assertNull("one resolution at a time", cache.beginResolution(key(original)))
        cache.finishResolution(resolution, edge)
        assertEquals(edge, cache.target(key(original)))
        assertNull("already resolved", cache.beginResolution(key(original)))

        assertNull(cache.beginResolution(key("http://other.example/live/u/p/7.ts")))
        assertNull(cache.beginResolution(key("file:///sdcard/x.ts")))
    }

    @Test
    fun seededOriginsAllowTheFirstPrewarmAfterALaunch() {
        val cache = StreamRedirectCache()
        val url = "http://provider.example:8080/movie/u/p/1.mkv"
        assertNull(cache.beginResolution(key(url)))
        cache.seedRedirectingOrigins(listOf("http://provider.example:8080"))
        assertNotNull(cache.beginResolution(key(url)))
    }

    @Test
    fun learnedOriginsAreReportedOnceWithoutUserInfoOrPath() {
        val cache = StreamRedirectCache()
        val learned = mutableListOf<String>()
        cache.onRedirectingOriginLearned = { learned += it }
        cache.remember(key("http://user:secret@Provider.example/movie/u/p/1.mkv"), "http://edge.example/a")
        cache.remember(key("http://user:secret@provider.example/movie/u/p/2.mkv"), "http://edge.example/b")
        assertEquals(listOf("http://provider.example"), learned)
        assertEquals("https://host.example:8443", originOf("https://u:p@HOST.example:8443/x?y=1"))
    }

    @Test
    fun failedResolutionReleasesWaiters() {
        val cache = StreamRedirectCache()
        cache.remember(key("http://provider.example/live/u/p/7.ts"), "http://tok.edge.example/7")
        val resolution = requireNotNull(cache.beginResolution(key(original)))
        cache.finishResolution(resolution, null)
        assertNull(cache.awaitTarget(key(original)))
        assertNotNull(cache.beginResolution(key(original)))
    }

    @Test
    fun playerOpenJoinsAnInFlightResolution() {
        val cache = StreamRedirectCache()
        cache.remember(key("http://provider.example/live/u/p/7.ts"), "http://tok.edge.example/7")
        val resolution = requireNotNull(cache.beginResolution(key(original)))
        val waiting = CountDownLatch(1)
        val opened = mutableListOf<String>()
        val player = thread {
            waiting.countDown()
            val attempt = FakeAttempt()
            cache.openWithRedirectReuse(key(original), attempt)
            synchronized(opened) { opened += attempt.opened }
        }
        assertTrue(waiting.await(1, TimeUnit.SECONDS))
        Thread.sleep(50)
        cache.finishResolution(resolution, edge)
        player.join(2_000)
        assertEquals(listOf(edge), synchronized(opened) { opened.toList() })
    }

    @Test
    fun awaitWithoutResolutionReturnsImmediately() {
        val cache = StreamRedirectCache()
        val started = System.nanoTime()
        assertNull(cache.awaitTarget(key(original)))
        assertTrue(System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(500))
    }

    @Test
    fun sameUrlWithDifferentAuthorizationUsesItsOwnRedirect() {
        val cache = StreamRedirectCache()
        val first = streamRedirectKey(original, null, mapOf("Authorization" to "Bearer account-a"))
        val second = streamRedirectKey(original, null, mapOf("Authorization" to "Bearer account-b"))
        cache.openWithRedirectReuse(first, FakeAttempt(redirects = mapOf(original to edge)))
        val otherAccount = FakeAttempt(redirects = mapOf(original to edge2))
        cache.openWithRedirectReuse(second, otherAccount)
        assertEquals(listOf(original), otherAccount.opened)
        assertEquals(edge, cache.target(first))
        assertEquals(edge2, cache.target(second))
    }

    @Test
    fun headersUseEffectivePrecedenceAndCaseInsensitiveNames() {
        val layered = streamRedirectKey(original, null,
            mapOf("Authorization" to "old", "User-Agent" to "fixture"),
            mapOf("authorization" to "current"), mapOf("Referer" to "https://fixture.example/"))
        val flattened = streamRedirectKey(original, null,
            mapOf("AUTHORIZATION" to "current", "user-agent" to "fixture", "referer" to "https://fixture.example/"))
        assertEquals(flattened, layered)
        assertNotEquals(layered, streamRedirectKey(original, null, flattened.headers + ("referer" to "https://other.example/")))
    }

    @Test
    fun ownerEpochProviderAndConfigurationRevisionPartitionTargets() {
        val cache = StreamRedirectCache()
        val snapshot = PlaybackProgressSourceSnapshot(
            mediaId = "1:movie:42", providerId = 1L, rootMediaId = "1:movie:42",
            mediaType = ContentType.MOVIE, canonicalTitle = "Fixture", year = null,
            externalIds = emptyMap(), providerConfigurationRevision = 10L,
        )
        val spec = PlaybackSpec(mediaId = snapshot.mediaId, title = "Fixture", uri = original,
            progressAccountNamespace = "account-a", progressAccountEpoch = 7L,
            progressSourceSnapshot = snapshot)
        val baseline = streamRedirectKey(original, spec, spec.playbackRequestHeaders())
        cache.remember(baseline, edge)
        listOf(
            spec.copy(progressAccountNamespace = "account-b"),
            spec.copy(progressAccountEpoch = 8L),
            spec.copy(progressSourceSnapshot = snapshot.copy(providerId = 2L)),
            spec.copy(progressSourceSnapshot = snapshot.copy(providerConfigurationRevision = 11L)),
        ).forEach { changed ->
            assertNull(cache.target(streamRedirectKey(original, changed, changed.playbackRequestHeaders())))
        }
        // The compact MediaItem tag must preserve the same context used by prewarming.
        assertEquals(baseline, streamRedirectKey(original, spec.streamObservationSpec(), spec.playbackRequestHeaders()))
    }

    @Test
    fun incompletePreviewAndMultiviewAuthorityCannotReuseRedirects() {
        val snapshot = PlaybackProgressSourceSnapshot(
            mediaId = "1:movie:42", providerId = 1L, rootMediaId = "1:movie:42",
            mediaType = ContentType.MOVIE, canonicalTitle = "Fixture", year = null,
            externalIds = emptyMap(), providerConfigurationRevision = 10L,
        )
        val authorized = PlaybackSpec(mediaId = snapshot.mediaId, title = "Fixture", uri = original,
            progressAccountNamespace = "account-a", progressAccountEpoch = 7L,
            progressSourceSnapshot = snapshot)
        assertTrue(authorized.canReuseStreamRedirect())
        assertFalse((null as PlaybackSpec?).canReuseStreamRedirect())
        assertFalse(authorized.copy(progressAccountNamespace = "").canReuseStreamRedirect())
        assertFalse(authorized.copy(progressAccountEpoch = -1L).canReuseStreamRedirect())
        assertFalse(authorized.copy(progressSourceSnapshot = null).canReuseStreamRedirect())
        assertFalse(authorized.copy(progressSourceSnapshot = snapshot.copy(providerConfigurationRevision = null)).canReuseStreamRedirect())
    }

    @Test
    fun anotherAuthorizationDoesNotJoinOrReceiveAnOldResolution() {
        val cache = StreamRedirectCache()
        cache.seedRedirectingOrigins(listOf("http://provider.example"))
        val first = streamRedirectKey(original, null, mapOf("Authorization" to "a"))
        val second = streamRedirectKey(original, null, mapOf("Authorization" to "b"))
        val resolvingFirst = requireNotNull(cache.beginResolution(first))
        val started = System.nanoTime()
        assertNull(cache.awaitTarget(second))
        assertTrue(System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(500))
        cache.finishResolution(resolvingFirst, edge)
        assertNull(cache.target(second))
    }

    @Test
    fun lateResolutionCannotPublishOverOrFinishItsReplacement() {
        var now = 0L
        val cache = StreamRedirectCache(nowMs = { now })
        cache.seedRedirectingOrigins(listOf("http://provider.example"))
        val first = requireNotNull(cache.beginResolution(key(original)))
        now += StreamRedirectCache.MAX_RESOLUTION_WAIT_MS
        val replacement = requireNotNull(cache.beginResolution(key(original)))
        cache.finishResolution(first, edge)
        assertNull(cache.target(key(original)))
        assertNull("replacement must remain in flight", cache.beginResolution(key(original)))
        cache.finishResolution(replacement, edge2)
        assertEquals(edge2, cache.target(key(original)))
    }

    @Test
    fun normalSuccessfulOpenSupersedesAProbeThatFinishesLate() {
        val cache = StreamRedirectCache()
        cache.seedRedirectingOrigins(listOf("http://provider.example"))
        val pending = requireNotNull(cache.beginResolution(key(original)))
        cache.remember(key(original), edge2)
        cache.finishResolution(pending, edge)
        assertEquals(edge2, cache.target(key(original)))
    }

    @Test
    fun redirectLocationsResolveAgainstTheRequest() {
        assertEquals(edge, redirectTarget(original, " $edge "))
        assertEquals("http://provider.example/live/play/x/42", redirectTarget(original, "/live/play/x/42"))
        assertNull(redirectTarget(original, null))
        assertNull(redirectTarget(original, ""))
        assertNull(redirectTarget(original, "rtmp://edge.example/live"))
    }
}
