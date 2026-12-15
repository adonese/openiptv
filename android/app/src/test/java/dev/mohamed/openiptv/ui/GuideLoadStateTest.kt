package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideLoadStateTest {
    @Test
    fun visibleChannelProgramsLoadIncrementallyAfterTheChannelList() {
        val channel = liveChannel("news")
        val initial = GuideState(
            channels = listOf(channel),
            windowStartAt = 1_000L,
            windowHours = 24,
        )
        val request = GuideProgramLoadRequest(
            providerId = 10L,
            mediaId = channel.id,
            windowStartAt = 1_000L,
            windowHours = 24,
        )

        val loading = initial.beginProgramLoad(request)

        requireNotNull(loading)
        assertTrue(channel.id in loading.loadingProgramChannelIds)
        assertNull(loading.beginProgramLoad(request))

        val programme = program("news", startAt = 1_000L, endAt = 2_000L)
        val loaded = loading.applyProgramLoadResult(request, currentProviderId = 10L, channelPrograms = listOf(programme))

        requireNotNull(loaded)
        assertFalse(channel.id in loaded.loadingProgramChannelIds)
        assertTrue(channel.id in loaded.loadedProgramChannelIds)
        assertEquals(listOf(programme), loaded.programs[channel.id])
    }

    @Test
    fun incrementalProgramResultIsIgnoredAfterGuideWindowChanges() {
        val channel = liveChannel("news")
        val initial = GuideState(
            channels = listOf(channel),
            windowStartAt = 1_000L,
            windowHours = 24,
        )
        val request = GuideProgramLoadRequest(10L, channel.id, 1_000L, 24)
        val shifted = initial.copy(windowStartAt = 7_000L)

        assertNull(shifted.applyProgramLoadResult(request, 10L, emptyList()))
    }

    @Test
    fun programFailureCanBeRetriedWithoutTreatingItAsAnEmptySchedule() {
        val channel = liveChannel("news")
        val request = GuideProgramLoadRequest(10L, channel.id, 1_000L, 24)
        val loading = requireNotNull(
            GuideState(
                channels = listOf(channel),
                windowStartAt = 1_000L,
                windowHours = 24,
            ).beginProgramLoad(request),
        )

        val failed = loading.applyProgramLoadFailure(request, 10L, "EPG request timed out")

        requireNotNull(failed)
        assertFalse(channel.id in failed.loadingProgramChannelIds)
        assertFalse(channel.id in failed.loadedProgramChannelIds)
        assertEquals("EPG request timed out", failed.programLoadErrors[channel.id])

        val bulkRetry = failed.retryFailedPrograms()
        assertEquals(emptyMap<String, String>(), bulkRetry.programLoadErrors)
        assertEquals(failed.programRetryGeneration + 1, bulkRetry.programRetryGeneration)
        assertEquals(failed.channels, bulkRetry.channels)

        val retrying = failed.beginProgramLoad(request)
        requireNotNull(retrying)
        assertTrue(channel.id in retrying.loadingProgramChannelIds)
        assertNull(retrying.programLoadErrors[channel.id])
    }

    @Test
    fun canceledOffscreenProgramLoadCanRestartWhenTheChannelReturns() {
        val channel = liveChannel("news")
        val request = GuideProgramLoadRequest(10L, channel.id, 1_000L, 24)
        val loading = requireNotNull(
            GuideState(
                channels = listOf(channel),
                windowStartAt = 1_000L,
                windowHours = 24,
            ).beginProgramLoad(request),
        )

        val canceled = loading.applyProgramLoadCancellation(request, currentProviderId = 10L)

        requireNotNull(canceled)
        assertFalse(channel.id in canceled.loadingProgramChannelIds)
        assertFalse(channel.id in canceled.loadedProgramChannelIds)
        assertNull(canceled.programLoadErrors[channel.id])
        assertTrue(requireNotNull(canceled.beginProgramLoad(request)).loadingProgramChannelIds.contains(channel.id))
    }

    @Test
    fun staleProgramCancellationDoesNotClearTheCurrentWindow() {
        val channel = liveChannel("news")
        val staleRequest = GuideProgramLoadRequest(10L, channel.id, 1_000L, 24)
        val current = GuideState(
            channels = listOf(channel),
            loadingProgramChannelIds = setOf(channel.id),
            windowStartAt = 7_000L,
            windowHours = 24,
        )

        assertNull(current.applyProgramLoadCancellation(staleRequest, currentProviderId = 10L))
        assertTrue(channel.id in current.loadingProgramChannelIds)
    }

    @Test
    fun loadResultAppliesOnlyToTheRequestedWindow() {
        val initial = GuideState(windowStartAt = 1_000L, windowHours = 24, loading = true)
        val request = initial.loadRequest(providerId = 10L)
        val channel = liveChannel("news")
        val program = program("news", startAt = 1_000L, endAt = 2_000L)

        val loaded = initial.applyLoadResult(
            request = request,
            currentProviderId = 10L,
            channels = listOf(channel),
            programs = mapOf(channel.id to listOf(program)),
        )

        requireNotNull(loaded)
        assertFalse(loaded.loading)
        assertEquals(listOf(channel), loaded.channels)
        assertEquals(listOf(program), loaded.programs[channel.id])
    }

    @Test
    fun staleLoadResultIsIgnoredAfterWindowChanges() {
        val initial = GuideState(windowStartAt = 1_000L, windowHours = 24, loading = true)
        val staleRequest = initial.loadRequest(providerId = 10L)
        val shifted = initial.copy(windowStartAt = 7_000L)

        assertNull(shifted.applyLoadResult(staleRequest, currentProviderId = 10L, channels = listOf(liveChannel("old")), programs = emptyMap()))
    }

    @Test
    fun staleLoadResultIsIgnoredAfterWindowSizeChanges() {
        val initial = GuideState(windowStartAt = 1_000L, windowHours = 24, loading = true)
        val staleRequest = initial.loadRequest(providerId = 10L)
        val resized = initial.copy(windowHours = 12)

        assertNull(resized.applyLoadResult(staleRequest, currentProviderId = 10L, channels = listOf(liveChannel("old")), programs = emptyMap()))
    }

    @Test
    fun staleLoadResultIsIgnoredAfterProviderChanges() {
        val initial = GuideState(windowStartAt = 1_000L, windowHours = 24, loading = true)
        val staleRequest = initial.loadRequest(providerId = 10L)

        assertNull(initial.applyLoadResult(staleRequest, currentProviderId = 20L, channels = listOf(liveChannel("old")), programs = emptyMap()))
    }

    @Test
    fun loadFailureAppliesOnlyToTheRequestedWindow() {
        val initial = GuideState(windowStartAt = 1_000L, windowHours = 24, loading = true)
        val request = initial.loadRequest(providerId = 10L)

        val failed = initial.applyLoadFailure(request, currentProviderId = 10L, message = "Guide unavailable")

        requireNotNull(failed)
        assertFalse(failed.loading)
        assertEquals("Guide unavailable", failed.error)
        assertEquals(emptyList<MediaEntry>(), failed.channels)
        assertEquals(emptyMap<String, List<Program>>(), failed.programs)
    }

    @Test
    fun appGuideLoadFailureIsIgnoredAfterRouteChanges() {
        val guide = GuideState(windowStartAt = 1_000L, windowHours = 24, loading = true)
        val request = guide.loadRequest(providerId = 10L)
        val state = AppUiState(route = AppRoute.Home, selectedProviderId = 10L, guide = guide)

        assertNull(state.applyGuideLoadFailure(request, "Guide unavailable"))
    }

    @Test
    fun appGuideLoadResultIsIgnoredAfterRouteChanges() {
        val guide = GuideState(windowStartAt = 1_000L, windowHours = 24, loading = true)
        val request = guide.loadRequest(providerId = 10L)
        val state = AppUiState(route = AppRoute.Home, selectedProviderId = 10L, guide = guide)

        assertNull(state.applyGuideLoadResult(request, listOf(liveChannel("old")), emptyMap()))
    }

    @Test
    fun staleLoadFailureIsIgnoredAfterWindowChanges() {
        val initial = GuideState(windowStartAt = 1_000L, windowHours = 24, loading = true)
        val staleRequest = initial.loadRequest(providerId = 10L)
        val shifted = initial.copy(windowStartAt = 7_000L)

        assertNull(shifted.applyLoadFailure(staleRequest, currentProviderId = 10L, message = "Guide unavailable"))
    }

    @Test
    fun staleLoadFailureIsIgnoredAfterProviderChanges() {
        val initial = GuideState(windowStartAt = 1_000L, windowHours = 24, loading = true)
        val staleRequest = initial.loadRequest(providerId = 10L)

        assertNull(initial.applyLoadFailure(staleRequest, currentProviderId = 20L, message = "Guide unavailable"))
    }

    private fun liveChannel(remoteId: String): MediaEntry =
        MediaEntry(
            id = "1:live:$remoteId",
            providerId = 1,
            remoteId = remoteId,
            type = ContentType.LIVE,
            name = "Channel $remoteId",
        )

    private fun program(channelId: String, startAt: Long, endAt: Long): Program =
        Program(
            id = "1:$channelId:$startAt",
            providerId = 1,
            channelId = channelId,
            title = "Programme",
            startAt = startAt,
            endAt = endAt,
        )
}
