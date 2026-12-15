package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.PersonalizationBoundary
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.Episode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NextEpisodePlaybackRequestTest {
    private val boundary = PersonalizationBoundary("account:next-fixture", 7L)

    @Test
    fun delayedNextCannotReplaceANewerExplicitVersion() = runTest {
        val original = playback("provider-a:episode:1", attempt = 10L)
        val next = playback("provider-a:episode:2", attempt = 11L)
        val explicit = playback("provider-b:episode:1", attempt = 20L)
        var state = AppUiState(route = AppRoute.Player, currentPlayback = original)
        var latestOpenRequestId = 4L
        val request = request(original, latestOpenRequestId)
        val resolution = CompletableDeferred<PlaybackSpec>()
        var opened = false
        val pending = launch {
            openNextEpisodeIfCurrent(
                resolve = { resolution.await() },
                isCurrent = { state.matchesNextEpisodePlaybackRequest(request, latestOpenRequestId, boundary) },
                open = { state = state.copy(currentPlayback = it); opened = true },
            )
        }
        runCurrent()
        latestOpenRequestId++
        state = state.copy(currentPlayback = explicit)
        resolution.complete(next)
        pending.join()

        assertFalse(opened)
        assertEquals(explicit.mediaId, state.currentPlayback!!.mediaId)
        assertEquals(explicit.uri, state.currentPlayback!!.uri)
    }

    @Test
    fun aNewOpenIntentSuppressesNextBeforeItsPlaybackHasResolved() = runTest {
        val original = playback("provider-a:episode:1", attempt = 10L)
        val next = playback("provider-a:episode:2", attempt = 11L)
        val state = AppUiState(route = AppRoute.Player, currentPlayback = original)
        var latestOpenRequestId = 4L
        val request = request(original, latestOpenRequestId)
        val resolution = CompletableDeferred<PlaybackSpec>()
        var opened = false
        val pending = launch {
            openNextEpisodeIfCurrent(
                resolve = { resolution.await() },
                isCurrent = { state.matchesNextEpisodePlaybackRequest(request, latestOpenRequestId, boundary) },
                open = { opened = true },
            )
        }
        runCurrent()
        latestOpenRequestId++
        resolution.complete(next)
        pending.join()

        assertFalse(opened)
    }

    @Test
    fun retryOfTheSameEpisodeInvalidatesItsPriorNextRequest() {
        val original = playback("provider-a:episode:1", attempt = 10L)
        val request = request(original, openRequestId = 4L)
        val retry = original.copy(playbackAttempt = 20L)

        assertFalse(
            AppUiState(route = AppRoute.Player, currentPlayback = retry)
                .matchesNextEpisodePlaybackRequest(request, 4L, boundary),
        )
    }

    @Test
    fun delayedNextDoesNotReopenPlayerAfterLeavingTheRoute() = runTest {
        val original = playback("provider-a:episode:1", attempt = 10L)
        val request = request(original, openRequestId = 4L)
        var state = AppUiState(route = AppRoute.Player, currentPlayback = original)
        val resolution = CompletableDeferred<PlaybackSpec>()
        var opened = false
        val pending = launch {
            openNextEpisodeIfCurrent(
                resolve = { resolution.await() },
                isCurrent = { state.matchesNextEpisodePlaybackRequest(request, 4L, boundary) },
                open = { opened = true },
            )
        }
        runCurrent()
        state = state.copy(route = AppRoute.Home)
        resolution.complete(playback("provider-a:episode:2", attempt = 11L))
        pending.join()

        assertFalse(opened)
        assertEquals(AppRoute.Home, state.route)
    }

    @Test
    fun accountChangesInvalidateEvenIdenticalMediaAndAttemptIds() {
        val original = playback("provider-a:episode:1", attempt = 10L)
        val request = request(original, openRequestId = 4L)
        val state = AppUiState(route = AppRoute.Player, currentPlayback = original)

        assertFalse(state.matchesNextEpisodePlaybackRequest(request, 4L, boundary.copy(epoch = 8L)))
        assertFalse(state.matchesNextEpisodePlaybackRequest(request, 4L, boundary.copy(namespace = "account:other")))
        assertFalse(
            state.copy(currentPlayback = original.copy(progressAccountNamespace = "account:other"))
                .matchesNextEpisodePlaybackRequest(request, 4L, boundary),
        )
    }

    @Test
    fun unchangedSessionOpensNextFromItsChosenVersion() = runTest {
        val original = playback("chosen-hd:episode:1", attempt = 10L)
        val next = playback("chosen-hd:episode:2", attempt = 11L)
        var state = AppUiState(route = AppRoute.Player, currentPlayback = original)
        val request = request(original, openRequestId = 4L)
        val resolution = CompletableDeferred<PlaybackSpec>()
        var opened = false
        val pending = launch {
            opened = openNextEpisodeIfCurrent(
                resolve = { resolution.await() },
                isCurrent = { state.matchesNextEpisodePlaybackRequest(request, 4L, boundary) },
                open = { state = state.copy(currentPlayback = it) },
            )
        }
        runCurrent()
        resolution.complete(next)
        pending.join()

        assertTrue(opened)
        assertEquals(next.mediaId, state.currentPlayback!!.mediaId)
        assertEquals(next.uri, state.currentPlayback!!.uri)
    }

    @Test
    fun nextResumesTheFreshCheckpointInsteadOfResettingOrUsingItsStaleQueuePosition() = runTest {
        val prior = Episode("4:episode:1", 4, "series", 1, 1, "Prior", "https://next-fixture.invalid/1")
        val next = prior.copy(id = "4:episode:2", episodeNumber = 2, name = "Next",
            streamUrl = "https://next-fixture.invalid/2", resumePositionMs = 10_000L)
        val original = playback(prior.id, attempt = 10L).copy(
            episodeQueue = listOf(prior, next), selectedEpisodeIndex = 0, episodeQueueComplete = true,
            parentSeriesMediaId = "4:series:series",
        )
        val fresh = playback(next.id, attempt = 11L).copy(startPositionMs = 60_000L, resumeCheckpointMs = 70_000L)
        var state = AppUiState(route = AppRoute.Player, currentPlayback = original)
        val request = request(original, openRequestId = 4L)
        val resolution = CompletableDeferred<PlaybackSpec>()
        val pending = launch {
            openNextEpisodeIfCurrent(
                resolve = { resolution.await().withNextEpisodeContext(original, next, 1, "Chosen series") },
                isCurrent = { state.matchesNextEpisodePlaybackRequest(request, 4L, boundary) },
                open = { state = state.copy(currentPlayback = it) },
            )
        }
        runCurrent()
        resolution.complete(fresh)
        pending.join()

        val opened = requireNotNull(state.currentPlayback)
        assertEquals(next.id, opened.mediaId)
        assertEquals(fresh.uri, opened.uri)
        assertEquals(60_000L, opened.startPositionMs)
        assertEquals(70_000L, opened.resumeCheckpointMs)
        assertEquals(1, opened.selectedEpisodeIndex)
        assertEquals(original.episodeQueue, opened.episodeQueue)
        assertEquals("4:series:series", opened.parentSeriesMediaId)
    }

    private fun request(playback: PlaybackSpec, openRequestId: Long) = NextEpisodePlaybackRequest(
        mediaId = playback.mediaId,
        playbackAttempt = playback.playbackAttempt,
        playbackOpenRequestId = openRequestId,
        personalizationBoundary = boundary,
    )

    private fun playback(mediaId: String, attempt: Long) = PlaybackSpec(
        mediaId = mediaId,
        title = "Chosen series",
        uri = "https://next-fixture.invalid/$mediaId",
        playbackAttempt = attempt,
        progressAccountNamespace = boundary.namespace,
        progressAccountEpoch = boundary.epoch,
    )
}
