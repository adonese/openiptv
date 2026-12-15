package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryPreviewPolicyTest {
    @Test
    fun timingContractUsesTwoSecondStableDwellAndSixtySecondFirstFrameWindow() {
        assertEquals(2_000L, DISCOVERY_PREVIEW_DWELL_MS)
        assertEquals(60_000L, DISCOVERY_PREVIEW_WINDOW_MS)
    }

    @Test
    fun lockedEntriesStayBlockedWhileLiveEntriesCanUseDedicatedPreviews() {
        assertBlocked(
            entry(locked = true, metadata = mapOf(DISCOVERY_PREVIEW_URL_METADATA to "https://cdn.example/preview.mp4")),
            PreviewBlockReason.LOCKED,
        )
        val live = assertEligible(
            entry(type = ContentType.LIVE, metadata = mapOf(DISCOVERY_PREVIEW_URL_METADATA to "https://cdn.example/preview.mp4")),
        )

        assertEquals(PreviewSource.DEDICATED, live.source)
        assertTrue(live.isLive)
    }

    @Test
    fun liveEntriesWithoutDedicatedUrlsResolveThroughTheProviderAfterDwell() {
        val live = assertEligible(entry(type = ContentType.LIVE))

        assertEquals(PreviewSource.LIVE, live.source)
        assertTrue(live.isLive)
        assertEquals("", live.uri)
        assertEquals(0L, live.startPositionMs)
    }

    @Test
    fun dedicatedDirectPreviewSupportsUnseenMoviesAndSeries() {
        val movie = assertEligible(
            entry(metadata = mapOf(DISCOVERY_PREVIEW_URL_METADATA to "https://cdn.example/movie/preview.m3u8")),
        )
        val series = assertEligible(
            entry(
                type = ContentType.SERIES,
                metadata = mapOf(DISCOVERY_PREVIEW_URL_METADATA to "https://cdn.example/series/preview.mp4?token=secret"),
            ),
        )

        assertEquals(PreviewSource.DEDICATED, movie.source)
        assertEquals(0L, movie.startPositionMs)
        assertEquals(PreviewSource.DEDICATED, series.source)
        assertFalse(series.toString().contains("token=secret"))
    }

    @Test
    fun youtubePagesAndTrailerIdsAreNeverTreatedAsPlayablePreviews() {
        val movie = assertEligible(
            entry(
                streamUrl = "",
                metadata = mapOf(DISCOVERY_PREVIEW_URL_METADATA to "https://www.youtube.com/watch?v=abc"),
            ),
        )
        assertEquals(PreviewSource.DISCOVERY_SAMPLE, movie.source)
        assertEquals("", movie.uri)
        assertBlocked(
            entry(type = ContentType.SERIES, metadata = mapOf(DISCOVERY_PREVIEW_URL_METADATA to "abc123")),
            PreviewBlockReason.INVALID_PREVIEW_URL,
        )
    }

    @Test
    fun moviesAndEpisodesUseProviderResolutionForDiscoveryAndResume() {
        val movie = assertEligible(entry(resumePositionMs = 65_000L, durationMs = 7_200_000L))
        val episode = assertEligible(
            entry(type = ContentType.EPISODE, resumePositionMs = 3_000L, durationMs = 2_400_000L),
        )
        val unseen = assertEligible(entry(resumePositionMs = 0L, durationMs = 7_200_000L))

        assertEquals(PreviewSource.RESUME_SAMPLE, movie.source)
        assertEquals(60_000L, movie.startPositionMs)
        assertEquals(0L, episode.startPositionMs)
        assertEquals(PreviewSource.DISCOVERY_SAMPLE, unseen.source)
        assertEquals(864_000L, unseen.startPositionMs)
        val unknownDuration = assertEligible(entry(resumePositionMs = 1_000L, durationMs = null))
        assertEquals(PreviewSource.RESUME_SAMPLE, unknownDuration.source)
        assertEquals(0L, unknownDuration.startPositionMs)
        assertBlocked(entry(resumePositionMs = 7_200_000L, durationMs = 7_200_000L), PreviewBlockReason.NOT_IN_PROGRESS)
        assertBlocked(
            entry(type = ContentType.SERIES, resumePositionMs = 65_000L, durationMs = 7_200_000L),
            PreviewBlockReason.UNSUPPORTED_CONTENT,
        )
    }

    @Test
    fun discoverySampleStaysInsideShortAndLongMediaBounds() {
        assertEquals(0L, discoverySampleStartPosition(8_000L))
        assertEquals(30_000L, discoverySampleStartPosition(120_000L))
        assertEquals(864_000L, discoverySampleStartPosition(7_200_000L))
    }

    @Test
    fun nearFinishedResumeUsesARepresentativeSampleInsteadOfEndCredits() {
        val durationMs = 2_760_000L
        val descriptor = assertEligible(
            entry(
                resumePositionMs = durationMs - 60_000L,
                durationMs = durationMs,
            ),
        )

        assertEquals(PreviewSource.RESUME_SAMPLE, descriptor.source)
        assertEquals(discoverySampleStartPosition(durationMs), descriptor.startPositionMs)
    }

    @Test
    fun invalidDedicatedUrlFallsBackToProviderResolvedResumeSample() {
        val eligible = assertEligible(
            entry(
                resumePositionMs = 65_000L,
                durationMs = 7_200_000L,
                metadata = mapOf(DISCOVERY_PREVIEW_URL_METADATA to "https://youtu.be/abc"),
            ),
        )

        assertEquals(PreviewSource.RESUME_SAMPLE, eligible.source)
        assertEquals("", eligible.uri)
    }

    @Test
    fun previewModeRequiresTheConfiguredConnectedNetwork() {
        assertFalse(PreviewMode.OFF.allowsPreview(PreviewNetwork.WIFI))
        assertTrue(PreviewMode.WIFI_ONLY.allowsPreview(PreviewNetwork.WIFI))
        assertFalse(PreviewMode.WIFI_ONLY.allowsPreview(PreviewNetwork.OTHER))
        assertTrue(PreviewMode.ALWAYS.allowsPreview(PreviewNetwork.OTHER))
        assertFalse(PreviewMode.ALWAYS.allowsPreview(PreviewNetwork.OFFLINE))
    }

    @Test
    fun latestFocusTokenWinsAndStaleDwellIsIgnored() {
        val machine = machine()
        val first = assertEligible(entry(id = "movie-a", resumePositionMs = 65_000L, durationMs = 7_200_000L))
        val second = assertEligible(entry(id = "movie-b", resumePositionMs = 75_000L, durationMs = 7_200_000L))
        val firstWait = machine.focus(PreviewEligibility.Eligible(first)).filterIsInstance<PreviewMachineCommand.ScheduleDwell>().single()
        val secondWait = machine.focus(PreviewEligibility.Eligible(second)).filterIsInstance<PreviewMachineCommand.ScheduleDwell>().single()

        assertTrue(machine.dwellElapsed(firstWait.token).isEmpty())
        val start = machine.dwellElapsed(secondWait.token).single() as PreviewMachineCommand.Start
        assertEquals(second, start.descriptor)
        assertEquals(DiscoveryPreviewState.Loading(secondWait.token, second), machine.state)
    }

    @Test
    fun focusMoveBlurAndRouteCloseImmediatelyInvalidateTheAudibleToken() {
        val machine = machine()
        val first = assertEligible(entry(id = "movie-a", durationMs = 7_200_000L))
        val second = assertEligible(entry(id = "movie-b", durationMs = 7_200_000L))
        val firstWait = machine.focus(PreviewEligibility.Eligible(first))
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>()
            .single()
        machine.dwellElapsed(firstWait.token)
        machine.playerCreated(firstWait.token)
        machine.firstFrameRendered(firstWait.token)
        assertTrue(machine.state.isAudibleTarget(firstWait.token))

        val moved = machine.focus(PreviewEligibility.Eligible(second))
        val secondWait = moved.filterIsInstance<PreviewMachineCommand.ScheduleDwell>().single()
        assertEquals(PreviewMachineCommand.Reset, moved.first())
        assertFalse(machine.state.isAudibleTarget(firstWait.token))
        assertTrue(secondWait.token > firstWait.token)

        assertEquals(
            listOf(PreviewMachineCommand.Reset),
            machine.focus(PreviewEligibility.Blocked(null, PreviewBlockReason.NO_FOCUS)),
        )
        assertEquals(
            DiscoveryPreviewState.Blocked(null, PreviewBlockReason.NO_FOCUS),
            machine.state,
        )

        assertEquals(listOf(PreviewMachineCommand.Reset), machine.close())
        assertEquals(DiscoveryPreviewState.Idle, machine.state)
        assertTrue(machine.firstFrameRendered(firstWait.token).isEmpty())
    }

    @Test
    fun focusChangeAndBackgroundBothRequestImmediatePlayerReset() {
        val machine = machine()
        val descriptor = assertEligible(entry(resumePositionMs = 65_000L, durationMs = 7_200_000L))
        val wait = machine.focus(PreviewEligibility.Eligible(descriptor))
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>()
            .single()
        machine.dwellElapsed(wait.token)
        assertEquals(
            listOf(PreviewMachineCommand.ScheduleStartupTimeout(wait.token)),
            machine.playerCreated(wait.token),
        )
        assertFalse(machine.state.isAudibleTarget(wait.token))
        assertEquals(
            listOf(PreviewMachineCommand.ScheduleWindowStop(wait.token)),
            machine.firstFrameRendered(wait.token),
        )

        val commands = machine.updateGate(
            PreviewGate(mode = PreviewMode.WIFI_ONLY, network = PreviewNetwork.WIFI, foreground = false),
        )

        assertEquals(listOf(PreviewMachineCommand.Reset), commands)
        assertEquals(DiscoveryPreviewState.Blocked(descriptor.mediaId, PreviewBlockReason.BACKGROUND), machine.state)
    }

    @Test
    fun hiddenSurfaceStopsPlaybackAndReturningSurfaceRequiresFreshDwell() {
        val visibleGate = PreviewGate(PreviewMode.ALWAYS, PreviewNetwork.WIFI, foreground = true)
        val machine = DiscoveryPreviewStateMachine(visibleGate)
        val first = assertEligible(entry(id = "movie-a"))
        val second = assertEligible(entry(id = "movie-b"))
        val firstWait = machine.focus(PreviewEligibility.Eligible(first))
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>().single()
        machine.dwellElapsed(firstWait.token)
        machine.playerCreated(firstWait.token)
        machine.firstFrameRendered(firstWait.token)
        assertTrue(machine.state.isAudibleTarget(firstWait.token))

        assertEquals(
            listOf(PreviewMachineCommand.Reset),
            machine.updateGate(visibleGate.copy(surfaceVisible = false)),
        )
        assertEquals(DiscoveryPreviewState.Blocked(first.mediaId, PreviewBlockReason.SURFACE_HIDDEN), machine.state)
        assertFalse(machine.state.isAudibleTarget(firstWait.token))
        assertTrue(machine.firstFrameRendered(firstWait.token).isEmpty())
        assertFalse(machine.acceptsResolvedPlayback(firstWait.token))

        machine.focus(PreviewEligibility.Eligible(second))
        assertEquals(DiscoveryPreviewState.Blocked(second.mediaId, PreviewBlockReason.SURFACE_HIDDEN), machine.state)
        val returning = machine.updateGate(visibleGate)
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>().single()
        assertTrue(returning.token > firstWait.token)
        assertEquals(second, returning.descriptor)
        assertFalse(machine.state.isAudibleTarget(returning.token))
    }

    @Test
    fun visibleSurfaceCannotOverrideModalAndModalCloseCannotOverrideHiddenSurface() {
        val gate = PreviewGate(PreviewMode.ALWAYS, PreviewNetwork.WIFI, foreground = false, surfaceVisible = false)
        val machine = DiscoveryPreviewStateMachine(gate)
        val descriptor = assertEligible(entry())
        machine.focus(PreviewEligibility.Eligible(descriptor))

        assertEquals(
            listOf(PreviewMachineCommand.Reset),
            machine.updateGate(gate.copy(surfaceVisible = true)),
        )
        assertEquals(DiscoveryPreviewState.Blocked(descriptor.mediaId, PreviewBlockReason.BACKGROUND), machine.state)
        machine.updateGate(gate)
        assertEquals(
            listOf(PreviewMachineCommand.Reset),
            machine.updateGate(gate.copy(foreground = true)),
        )
        assertEquals(DiscoveryPreviewState.Blocked(descriptor.mediaId, PreviewBlockReason.SURFACE_HIDDEN), machine.state)
    }

    @Test
    fun modalCloseRequiresFreshDwellForLatestFocusAndRejectsStaleAudioCallbacks() {
        val machine = machine()
        val first = assertEligible(entry(id = "movie-a", resumePositionMs = 65_000L, durationMs = 7_200_000L))
        val second = assertEligible(entry(id = "movie-b", resumePositionMs = 75_000L, durationMs = 7_200_000L))
        val firstWait = machine.focus(PreviewEligibility.Eligible(first))
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>()
            .single()
        machine.dwellElapsed(firstWait.token)
        machine.playerCreated(firstWait.token)
        machine.firstFrameRendered(firstWait.token)
        assertTrue(machine.state.isAudibleTarget(firstWait.token))

        assertEquals(
            listOf(PreviewMachineCommand.Reset),
            machine.updateGate(
                PreviewGate(mode = PreviewMode.WIFI_ONLY, network = PreviewNetwork.WIFI, foreground = false),
            ),
        )
        assertFalse(machine.state.isAudibleTarget(firstWait.token))
        assertEquals(
            listOf(PreviewMachineCommand.Reset),
            machine.focus(PreviewEligibility.Eligible(second)),
        )

        val reopened = machine.updateContext(
            PreviewGate(mode = PreviewMode.WIFI_ONLY, network = PreviewNetwork.WIFI, foreground = true),
            PreviewEligibility.Eligible(second),
        )
        val secondWait = reopened.filterIsInstance<PreviewMachineCommand.ScheduleDwell>().single()

        assertEquals(PreviewMachineCommand.Reset, reopened.first())
        assertTrue(secondWait.token > firstWait.token)
        assertEquals(second, secondWait.descriptor)
        assertEquals(DiscoveryPreviewState.Dwelling(secondWait.token, second), machine.state)
        assertTrue(machine.firstFrameRendered(firstWait.token).isEmpty())
        assertFalse(machine.state.isAudibleTarget(firstWait.token))
    }

    @Test
    fun visiblePreviewWindowStartsAtFirstFrameAndFinishesWithoutRestartingTheSameFocus() {
        val machine = machine()
        val descriptor = assertEligible(entry(resumePositionMs = 65_000L, durationMs = 7_200_000L))
        val wait = machine.focus(PreviewEligibility.Eligible(descriptor))
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>()
            .single()
        machine.dwellElapsed(wait.token)
        assertEquals(
            listOf(PreviewMachineCommand.ScheduleStartupTimeout(wait.token)),
            machine.playerCreated(wait.token),
        )
        assertEquals(
            listOf(PreviewMachineCommand.ScheduleWindowStop(wait.token)),
            machine.firstFrameRendered(wait.token),
        )
        assertTrue(machine.state.isAudibleTarget(wait.token))

        assertEquals(listOf(PreviewMachineCommand.Reset), machine.windowElapsed(wait.token))
        assertEquals(DiscoveryPreviewState.Finished(descriptor), machine.state)
        assertTrue(machine.focus(PreviewEligibility.Eligible(descriptor)).isEmpty())
    }

    @Test
    fun startupTimeoutIsBoundedReportedAndNeverBecomesAudible() {
        val machine = machine()
        val descriptor = assertEligible(entry(resumePositionMs = 65_000L, durationMs = 7_200_000L))
        val wait = machine.focus(PreviewEligibility.Eligible(descriptor))
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>()
            .single()
        machine.dwellElapsed(wait.token)
        machine.playerCreated(wait.token)

        val commands = machine.startupTimedOut(wait.token)

        assertEquals(PreviewMachineCommand.Reset, commands.first())
        val report = commands.last() as PreviewMachineCommand.ReportFailure
        assertEquals(PreviewFailureKind.STARTUP_TIMEOUT, report.failure.kind)
        assertEquals(descriptor.key, report.failure.descriptorKey)
        assertFalse(machine.state.isAudibleTarget(wait.token))
    }

    @Test
    fun stalePlayerCallbacksCannotStartWindowOrAudioForLatestFocus() {
        val machine = machine()
        val first = assertEligible(entry(id = "movie-a", resumePositionMs = 65_000L, durationMs = 7_200_000L))
        val second = assertEligible(entry(id = "movie-b", resumePositionMs = 75_000L, durationMs = 7_200_000L))
        val firstWait = machine.focus(PreviewEligibility.Eligible(first))
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>()
            .single()
        machine.dwellElapsed(firstWait.token)
        machine.playerCreated(firstWait.token)
        val secondWait = machine.focus(PreviewEligibility.Eligible(second))
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>()
            .single()

        assertTrue(machine.firstFrameRendered(firstWait.token).isEmpty())
        assertTrue(machine.startupTimedOut(firstWait.token).isEmpty())
        assertFalse(machine.state.isAudibleTarget(firstWait.token))
        assertEquals(DiscoveryPreviewState.Dwelling(secondWait.token, second), machine.state)
    }

    @Test
    fun playbackFailureIsReportedOnceAndDoesNotRetryUntilFocusChanges() {
        val machine = machine()
        val descriptor = assertEligible(entry(resumePositionMs = 65_000L, durationMs = 7_200_000L))
        val wait = machine.focus(PreviewEligibility.Eligible(descriptor))
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>()
            .single()
        machine.dwellElapsed(wait.token)

        val commands = machine.failed(wait.token, PreviewFailureKind.PLAYBACK, IllegalStateException("no decoder"))

        assertEquals(PreviewMachineCommand.Reset, commands.first())
        val report = commands.last() as PreviewMachineCommand.ReportFailure
        assertEquals(descriptor.key, report.failure.descriptorKey)
        assertEquals(PreviewFailureKind.PLAYBACK, report.failure.kind)
        assertTrue(machine.focus(PreviewEligibility.Eligible(descriptor)).isEmpty())
    }

    @Test
    fun failureCacheExpiresAndEvictsOldestEntriesWithinItsRouteBound() {
        val cache = PreviewFailureCache(ttlMs = 300_000L, maxEntries = 2)
        cache.record("a", nowMs = 1_000L)
        cache.record("b", nowMs = 2_000L)

        assertTrue(cache.blocks("a", nowMs = 2_500L))
        cache.record("c", nowMs = 3_000L)
        assertFalse(cache.blocks("a", nowMs = 3_000L))
        assertTrue(cache.blocks("b", nowMs = 3_000L))
        assertTrue(cache.blocks("c", nowMs = 3_000L))
        assertFalse(cache.blocks("b", nowMs = 302_000L))
        assertTrue(cache.blocks("c", nowMs = 302_999L))
        assertFalse(cache.blocks("c", nowMs = 303_000L))
    }

    @Test
    fun explicitRestartAllowsAQuietManualRetryAfterFailure() {
        val machine = machine()
        val descriptor = assertEligible(entry(resumePositionMs = 65_000L, durationMs = 7_200_000L))
        val wait = machine.focus(PreviewEligibility.Eligible(descriptor))
            .filterIsInstance<PreviewMachineCommand.ScheduleDwell>()
            .single()
        machine.dwellElapsed(wait.token)
        machine.failed(wait.token, PreviewFailureKind.PLAYBACK, null)

        val retry = machine.restart(PreviewEligibility.Eligible(descriptor))

        assertEquals(PreviewMachineCommand.Reset, retry.first())
        assertTrue(retry.last() is PreviewMachineCommand.ScheduleDwell)
        assertTrue(machine.state is DiscoveryPreviewState.Dwelling)
    }

    private fun machine() = DiscoveryPreviewStateMachine(
        PreviewGate(mode = PreviewMode.WIFI_ONLY, network = PreviewNetwork.WIFI, foreground = true),
    )

    private fun assertEligible(entry: MediaEntry): PreviewDescriptor =
        (discoveryPreviewEligibility(entry) as PreviewEligibility.Eligible).descriptor

    private fun assertBlocked(entry: MediaEntry, reason: PreviewBlockReason) {
        assertEquals(PreviewEligibility.Blocked(entry.id, reason), discoveryPreviewEligibility(entry))
    }

    private fun entry(
        id: String = "movie-1",
        type: ContentType = ContentType.MOVIE,
        streamUrl: String = "https://stream.example/movie.mp4",
        durationMs: Long? = null,
        resumePositionMs: Long = 0L,
        locked: Boolean = false,
        metadata: Map<String, String> = emptyMap(),
    ) = MediaEntry(
        id = id,
        providerId = 1L,
        remoteId = id,
        type = type,
        name = "Preview candidate",
        streamUrl = streamUrl,
        durationMs = durationMs,
        resumePositionMs = resumePositionMs,
        locked = locked,
        metadata = metadata,
        headers = mapOf("Authorization" to "secret-token"),
    )
}
