package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ExactMediaWorkIdentity
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.RecommendationPlaybackOrigin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoveryPreviewResolverTest {
    @Test
    fun aReusedSourceIdOrEpisodeCoordinateCannotReuseAnotherWorksPreviewUrl() = runTest {
        val cache = DiscoveryPreviewPlaybackCache()
        val old = DiscoveryPreviewPlaybackCacheKey("episode", 1L, 1L,
            mediaWorkIdentity = ExactMediaWorkIdentity(ContentType.SERIES, "lost", 2004),
            seasonNumber = 1, episodeNumber = 1)
        val replacement = old.copy(mediaWorkIdentity = ExactMediaWorkIdentity(ContentType.SERIES, "dark", 2017))
        val oldSpec = cache.resolve(old) { playback("episode").copy(uri = "https://example.invalid/lost.mp4") }
        val newSpec = cache.resolve(replacement) { playback("episode").copy(uri = "https://example.invalid/dark.mp4") }
        assertEquals("https://example.invalid/lost.mp4", oldSpec.uri)
        assertEquals("https://example.invalid/dark.mp4", newSpec.uri)
        val next = cache.resolve(replacement.copy(episodeNumber = 2)) {
            playback("episode").copy(uri = "https://example.invalid/dark-2.mp4")
        }
        assertEquals("https://example.invalid/dark-2.mp4", next.uri)
    }

    @Test
    fun episodePreviewDoesNotPublishDimensionsToItsSeries() = runTest {
        val descriptor = descriptor(media("episode"))
        val preview = descriptor.resolveDiscoveryPreview {
            playback(it).copy(parentSeriesMediaId = "series", videoObservationServerMediaId = "server-series")
        }
        assertEquals("", preview.videoObservationServerMediaId)
    }

    @Test
    fun rapidFocusBeforeDwellMakesNoResolverRequestsAndOnlyLatestDwellResolves() = runTest {
        var requests = 0
        val resolved = mutableListOf<String>()
        val session = DiscoveryPreviewResolutionSession(
            scope = this,
            resolveProviderPlayback = { mediaId ->
                requests += 1
                playback(mediaId)
            },
            onResolved = { _, descriptor, _ -> resolved += descriptor.mediaId },
            onFailed = { _, error -> throw AssertionError("Unexpected preview failure", error) },
        )
        val machine = machine()
        val first = descriptor(media("movie-a"))
        val second = descriptor(media("movie-b"))
        val firstWait = machine.focus(PreviewEligibility.Eligible(first))
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>()
            .single()
        session.cancel() // Executes the focus Reset command without starting any request.
        val secondWait = machine.focus(PreviewEligibility.Eligible(second))
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>()
            .single()
        session.cancel()

        runCurrent()
        assertEquals(0, requests)
        assertTrue(machine.dwellElapsed(firstWait.token).isEmpty())
        assertEquals(0, requests)

        val start = machine.dwellElapsed(secondWait.token)
            .filterIsInstance<PreviewMachineCommand.Start>()
            .single()
        session.start(start.token, start.descriptor)
        runCurrent()

        assertEquals(1, requests)
        assertEquals(listOf("movie-b"), resolved)
    }

    @Test
    fun cancelledStaleResolutionCannotReachPlayerStartWhileLatestResolutionCan() = runTest {
        val firstResult = CompletableDeferred<PlaybackSpec>()
        val secondResult = CompletableDeferred<PlaybackSpec>()
        val started = mutableListOf<String>()
        var requests = 0
        val session = DiscoveryPreviewResolutionSession(
            scope = this,
            resolveProviderPlayback = { mediaId ->
                requests += 1
                withContext(NonCancellable) {
                    when (mediaId) {
                        "movie-a" -> firstResult.await()
                        "movie-b" -> secondResult.await()
                        else -> error("Unexpected media id")
                    }
                }
            },
            onResolved = { _, descriptor, _ -> started += descriptor.mediaId },
            onFailed = { _, error -> throw AssertionError("Unexpected preview failure", error) },
        )

        session.start(token = 1L, descriptor = descriptor(media("movie-a")))
        runCurrent()
        session.start(token = 2L, descriptor = descriptor(media("movie-b")))
        runCurrent()
        assertEquals(2, requests)

        secondResult.complete(playback("movie-b"))
        runCurrent()
        firstResult.complete(playback("movie-a"))
        runCurrent()

        assertEquals(listOf("movie-b"), started)
    }

    @Test
    fun providerResolvedLivePreviewPreservesTransportButStripsDurableAndTelemetryContext() = runTest {
        val live = descriptor(media("live-1", ContentType.LIVE))
        val origin = RecommendationPlaybackOrigin(
            providerId = 7L,
            profileId = "profile",
            itemId = "item",
            localMediaId = "live-1",
            canonicalWorkId = "work",
            deliveryId = "delivery",
        )
        var requests = 0

        val preview = live.resolveDiscoveryPreview { mediaId ->
            requests += 1
            playback(mediaId).copy(
                uri = "https://signed.example/live.m3u8?token=credential",
                headers = mapOf("Authorization" to "Bearer credential"),
                isLive = true,
                favorite = true,
                favoriteSupported = true,
                resumeCheckpointMs = 90_000L,
                durableProgressAllowed = true,
                channelList = listOf(media("live-1", ContentType.LIVE)),
                selectedChannelIndex = 0,
                playbackAttempt = 4L,
                playbackAttemptStartedAt = 5L,
                recommendationOrigin = origin,
            )
        }

        assertEquals(1, requests)
        assertEquals("preview:live-1", preview.mediaId)
        assertEquals("https://signed.example/live.m3u8?token=credential", preview.uri)
        assertEquals("Bearer credential", preview.headers["Authorization"])
        assertTrue(preview.isLive)
        assertFalse(preview.durableProgressAllowed)
        assertFalse(preview.favorite)
        assertFalse(preview.favoriteSupported)
        assertEquals(0L, preview.resumeCheckpointMs)
        assertTrue(preview.channelList.isEmpty())
        assertEquals(-1, preview.selectedChannelIndex)
        assertEquals(0L, preview.playbackAttempt)
        assertEquals(0L, preview.playbackAttemptStartedAt)
        assertNull(preview.recommendationOrigin)
    }

    @Test
    fun dedicatedSeriesPreviewNeverGuessesAnEpisodeOrInvokesProviderResolution() = runTest {
        val series = descriptor(
            media("series-1", ContentType.SERIES).copy(
                metadata = mapOf(DISCOVERY_PREVIEW_URL_METADATA to "https://cdn.example/series-preview.mp4"),
                headers = mapOf("Referer" to "https://provider.example/"),
            ),
        )
        var requests = 0

        val preview = series.resolveDiscoveryPreview {
            requests += 1
            error("Dedicated series preview must not resolve a guessed episode")
        }

        assertEquals(0, requests)
        assertEquals("preview:series-1", preview.mediaId)
        assertEquals("https://cdn.example/series-preview.mp4", preview.uri)
        assertEquals("https://provider.example/", preview.headers["Referer"])
        assertFalse(preview.durableProgressAllowed)
    }

    @Test
    fun briefPlaybackCacheIsBoundToProviderAndConfigurationRevision() = runTest {
        var now = 1_000L
        var requests = 0
        val cache = DiscoveryPreviewPlaybackCache(
            ttlMs = 500L,
            maxEntries = 8,
            nowMs = { now },
        )
        val original = DiscoveryPreviewPlaybackCacheKey("movie-1", 7L, 11L)

        suspend fun resolve(key: DiscoveryPreviewPlaybackCacheKey): PlaybackSpec = cache.resolve(key) {
            requests += 1
            playback(key.mediaId).copy(uri = "https://signed.example/request-$requests.m3u8")
        }

        assertEquals("https://signed.example/request-1.m3u8", resolve(original).uri)
        assertEquals("https://signed.example/request-1.m3u8", resolve(original).uri)
        assertEquals(1, requests)

        assertEquals(2, resolve(original.copy(providerId = 8L)).uri.requestOrdinal())
        assertEquals(3, resolve(original.copy(providerConfigurationRevision = 12L)).uri.requestOrdinal())
        assertEquals(3, requests)

        now += 501L
        assertEquals(4, resolve(original).uri.requestOrdinal())
        assertEquals(4, requests)
    }

    @Test
    fun playbackCacheDoesNotReuseSignedUrlsAcrossAccountBoundaries() = runTest {
        val cache = DiscoveryPreviewPlaybackCache()
        var calls = 0
        val key = DiscoveryPreviewPlaybackCacheKey("movie-1", 7L, 11L)
        suspend fun resolve(epoch: Long): String = cache.resolve(
            key.copy(accountBoundary = dev.mohamed.openiptv.data.PersonalizationBoundary("account", epoch)),
        ) { playback("movie-1").copy(uri = "https://stream.example/${++calls}") }.uri
        assertEquals("https://stream.example/1", resolve(1L))
        assertEquals("https://stream.example/1", resolve(1L))
        assertEquals("https://stream.example/2", resolve(2L))
    }

    private fun machine() = DiscoveryPreviewStateMachine(
        PreviewGate(mode = dev.mohamed.openiptv.data.PreviewMode.ALWAYS, network = PreviewNetwork.WIFI, foreground = true),
    )

    private fun descriptor(entry: MediaEntry): PreviewDescriptor =
        (discoveryPreviewEligibility(entry) as PreviewEligibility.Eligible).descriptor

    private fun media(id: String, type: ContentType = ContentType.MOVIE) = MediaEntry(
        id = id,
        providerId = 7L,
        remoteId = id,
        type = type,
        name = "Preview target",
    )

    private fun playback(mediaId: String) = PlaybackSpec(
        mediaId = mediaId,
        title = "Resolved target",
        uri = "https://stream.example/$mediaId.m3u8",
    )

    private fun String.requestOrdinal(): Int = substringAfterLast("request-").substringBefore('.').toInt()
}
