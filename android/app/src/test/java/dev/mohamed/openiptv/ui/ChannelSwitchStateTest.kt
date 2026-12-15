package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelSwitchStateTest {
    @Test
    fun channelSwitchTargetWrapsAroundTheLineup() {
        val spec = playbackSpec("two", selectedIndex = 1)

        val next = spec.channelSwitchTarget(direction = 1)
        val previous = spec.channelSwitchTarget(direction = -1)

        assertEquals("three", next?.entry?.remoteId)
        assertEquals(2, next?.index)
        assertEquals("one", previous?.entry?.remoteId)
        assertEquals(0, previous?.index)
    }

    @Test
    fun channelSwitchTargetFallsBackToCurrentMediaIdWhenSelectedIndexIsStale() {
        val spec = playbackSpec("two", selectedIndex = 99)

        val next = spec.channelSwitchTarget(direction = 1)

        assertEquals("three", next?.entry?.remoteId)
        assertEquals(2, next?.index)
    }

    @Test
    fun channelSwitchTargetIgnoresSingleChannelAndNonLivePlayback() {
        val single = PlaybackSpec(
            mediaId = channel("one").id,
            title = "One",
            uri = "https://example.invalid/one.ts",
            isLive = true,
            channelList = listOf(channel("one")),
            selectedChannelIndex = 0,
        )
        val movie = PlaybackSpec(
            mediaId = "movie:1",
            title = "Movie",
            uri = "https://example.invalid/movie.mp4",
            isLive = false,
            channelList = lineup(),
            selectedChannelIndex = 0,
        )

        assertNull(single.channelSwitchTarget(direction = 1))
        assertNull(movie.channelSwitchTarget(direction = 1))
    }

    @Test
    fun channelSwitchBaseUsesPendingTargetForRapidZaps() {
        val current = playbackSpec("one")
        val firstTarget = requireNotNull(current.channelSwitchTarget(direction = 1))
        val pending = current.withPendingChannelSwitchTarget(firstTarget)

        val secondTarget = channelSwitchBase(current, pending).channelSwitchTarget(direction = 1)

        assertEquals("three", secondTarget?.entry?.remoteId)
        assertEquals(2, secondTarget?.index)
    }

    @Test
    fun channelSwitchBaseIgnoresStalePendingTargets() {
        val current = playbackSpec("one")
        val stalePending = playbackSpec("two").copy(channelList = listOf(channel("two"), channel("three")))

        assertEquals(current, channelSwitchBase(current, stalePending))
    }

    @Test
    fun sparseLiveSpecCanBeEnrichedBeforeSwitching() {
        val current = playbackSpec("one").copy(channelList = listOf(channel("one")), selectedChannelIndex = 0)
        val enriched = current.withLiveLineup(channel("one"), lineup())

        val target = enriched.channelSwitchTarget(direction = 1)

        assertEquals("two", target?.entry?.remoteId)
        assertEquals(1, target?.index)
    }

    @Test
    fun channelSwitchRequestAppliesOnlyToThePlaybackItStartedFrom() {
        val request = ChannelSwitchRequest(id = 7L, fromMediaId = channel("one").id)

        assertTrue(AppUiState(currentPlayback = playbackSpec("one")).matchesChannelSwitch(request))
        assertFalse(AppUiState(currentPlayback = playbackSpec("two")).matchesChannelSwitch(request))
        assertFalse(AppUiState(currentPlayback = null).matchesChannelSwitch(request))
    }

    @Test
    fun unscopedLiveLineupUsesCurrentChannelProvider() {
        val entry = channel("one", providerId = 9L)

        assertEquals(9L, liveLineupProviderId(selectedProviderId = null, entry = entry))
    }

    @Test
    fun scopedLiveLineupUsesSelectedProvider() {
        val entry = channel("one", providerId = 9L)

        assertEquals(3L, liveLineupProviderId(selectedProviderId = 3L, entry = entry))
    }

    @Test
    fun contextualLiveLineupUsesLoadedLiveLibraryWhenCurrentChannelIsPresent() {
        val selected = channel("two")
        val library = LibraryState(
            type = ContentType.LIVE,
            filter = LibraryFilter(providerId = 1L),
            items = lineup(),
        )

        assertEquals(lineup(), library.contextualLiveLineup(selected, providerId = 1L))
    }

    @Test
    fun contextualLiveLineupIgnoresWrongProviderSearchAndMissingChannel() {
        val selected = channel("two")

        assertNull(
            LibraryState(
                type = ContentType.LIVE,
                filter = LibraryFilter(providerId = 2L),
                items = lineup(),
            ).contextualLiveLineup(selected, providerId = 1L),
        )
        assertNull(
            LibraryState(
                type = ContentType.LIVE,
                filter = LibraryFilter(providerId = 1L, query = "news"),
                items = lineup(),
            ).contextualLiveLineup(selected, providerId = 1L),
        )
        assertNull(
            LibraryState(
                type = ContentType.LIVE,
                filter = LibraryFilter(providerId = 1L),
                items = listOf(channel("one")),
            ).contextualLiveLineup(selected, providerId = 1L),
        )
    }

    @Test
    fun liveLineupEnrichmentUpdatesMatchingActivePlayback() {
        val selected = channel("two")
        val requested = playbackSpec("two")
            .copy(channelList = listOf(selected), selectedChannelIndex = 0, playbackAttempt = 42L)

        val enriched = requested.withEnrichedLiveLineup(requested, selected, lineup())

        requireNotNull(enriched)
        assertEquals(lineup(), enriched.channelList)
        assertEquals(1, enriched.selectedChannelIndex)
    }

    @Test
    fun liveLineupEnrichmentIgnoresStaleOrNonLivePlayback() {
        val selected = channel("two")
        val requested = playbackSpec("two")
            .copy(channelList = listOf(selected), selectedChannelIndex = 0, playbackAttempt = 42L)

        assertNull(requested.copy(playbackAttempt = 43L).withEnrichedLiveLineup(requested, selected, lineup()))
        assertNull(playbackSpec("one").copy(playbackAttempt = 42L).withEnrichedLiveLineup(requested, selected, lineup()))
        assertNull(
            PlaybackSpec(
                mediaId = "movie:1",
                title = "Movie",
                uri = "https://example.invalid/movie.mp4",
                isLive = false,
            ).withEnrichedLiveLineup(requested, selected, lineup()),
        )
    }

    @Test
    fun previousLiveChannelTracksTheLiveChannelBeingLeft() {
        val current = playbackSpec("one")
        val next = playbackSpec("two")

        assertEquals(channel("one"), previousLiveChannelFor(current, next, fallback = null))
    }

    @Test
    fun previousLiveChannelCanResolveFromNextLineupWhenCurrentLineupIsSparse() {
        val current = playbackSpec("one").copy(channelList = emptyList())
        val next = playbackSpec("two")

        assertEquals(channel("one"), previousLiveChannelFor(current, next, fallback = null))
    }

    @Test
    fun previousLiveChannelKeepsFallbackWhenOpeningNonLivePlayback() {
        val fallback = channel("one")
        val movie = PlaybackSpec(
            mediaId = "movie:1",
            title = "Movie",
            uri = "https://example.invalid/movie.mp4",
            isLive = false,
        )

        assertEquals(fallback, previousLiveChannelFor(playbackSpec("two"), movie, fallback))
    }

    @Test
    fun previousLiveChannelPreservesCurrentLiveWhenOpeningNonLivePlayback() {
        val movie = PlaybackSpec(
            mediaId = "movie:1",
            title = "Movie",
            uri = "https://example.invalid/movie.mp4",
            isLive = false,
        )

        assertEquals(channel("one"), previousLiveChannelFor(playbackSpec("one"), movie, fallback = null))
    }

    @Test
    fun previousLiveChannelNeverPointsAtCurrentLiveChannel() {
        val current = playbackSpec("one")
        val next = playbackSpec("one")

        assertNull(previousLiveChannelFor(current, next, fallback = channel("one")))
    }

    @Test
    fun livePlayerHardwareActionMapsChannelKeysOnlyForActiveLivePlayer() {
        val state = AppUiState(route = AppRoute.Player, currentPlayback = playbackSpec("one"))

        assertEquals(
            LivePlayerHardwareAction.ChannelUp,
            state.livePlayerHardwareActionFor(NativeKeyEvent.KEYCODE_CHANNEL_UP, NativeKeyEvent.ACTION_DOWN, repeatCount = 0),
        )
        assertEquals(
            LivePlayerHardwareAction.ChannelDown,
            state.livePlayerHardwareActionFor(NativeKeyEvent.KEYCODE_CHANNEL_DOWN, NativeKeyEvent.ACTION_DOWN, repeatCount = 0),
        )
        assertEquals(
            LivePlayerHardwareAction.PreviousChannel,
            state.livePlayerHardwareActionFor(NativeKeyEvent.KEYCODE_LAST_CHANNEL, NativeKeyEvent.ACTION_DOWN, repeatCount = 0),
        )
        assertNull(state.livePlayerHardwareActionFor(NativeKeyEvent.KEYCODE_MENU, NativeKeyEvent.ACTION_DOWN, repeatCount = 0))
    }

    @Test
    fun livePlayerHardwareActionIsBlockedByPlayerOrParentalModal() {
        val state = AppUiState(route = AppRoute.Player, currentPlayback = playbackSpec("one"))

        assertTrue(state.copy(playerModalVisible = true).livePlayerHardwareKeysBlocked)
        assertTrue(state.copy(parentalPromptVisible = true).livePlayerHardwareKeysBlocked)
        assertNull(
            state.copy(playerModalVisible = true)
                .livePlayerHardwareActionFor(NativeKeyEvent.KEYCODE_CHANNEL_UP, NativeKeyEvent.ACTION_DOWN, repeatCount = 0),
        )
        assertNull(
            state.copy(parentalPromptVisible = true)
                .livePlayerHardwareActionFor(NativeKeyEvent.KEYCODE_CHANNEL_UP, NativeKeyEvent.ACTION_DOWN, repeatCount = 0),
        )
    }

    @Test
    fun livePlayerHardwareActionIgnoresRepeatedUpNonPlayerAndNonLiveEvents() {
        val liveState = AppUiState(route = AppRoute.Player, currentPlayback = playbackSpec("one"))
        val movieState = AppUiState(
            route = AppRoute.Player,
            currentPlayback = PlaybackSpec(
                mediaId = "movie:1",
                title = "Movie",
                uri = "https://example.invalid/movie.mp4",
                isLive = false,
            ),
        )

        assertNull(liveState.livePlayerHardwareActionFor(NativeKeyEvent.KEYCODE_CHANNEL_UP, NativeKeyEvent.ACTION_UP, repeatCount = 0))
        assertNull(liveState.livePlayerHardwareActionFor(NativeKeyEvent.KEYCODE_CHANNEL_UP, NativeKeyEvent.ACTION_DOWN, repeatCount = 1))
        assertNull(AppUiState(route = AppRoute.Home, currentPlayback = playbackSpec("one")).livePlayerHardwareActionFor(NativeKeyEvent.KEYCODE_CHANNEL_UP, NativeKeyEvent.ACTION_DOWN, repeatCount = 0))
        assertNull(movieState.livePlayerHardwareActionFor(NativeKeyEvent.KEYCODE_CHANNEL_UP, NativeKeyEvent.ACTION_DOWN, repeatCount = 0))
    }

    @Test
    fun playerComposeChannelSwitchKeysIgnoreRepeatsOnlyForZappingActions() {
        assertFalse(shouldIgnoreRepeatedPlayerChannelSwitchKey(NativeKeyEvent.KEYCODE_CHANNEL_UP, repeatCount = 0))
        assertTrue(shouldIgnoreRepeatedPlayerChannelSwitchKey(NativeKeyEvent.KEYCODE_CHANNEL_UP, repeatCount = 1))
        assertTrue(shouldIgnoreRepeatedPlayerChannelSwitchKey(NativeKeyEvent.KEYCODE_CHANNEL_DOWN, repeatCount = 1))
        assertFalse(shouldIgnoreRepeatedPlayerChannelSwitchKey(NativeKeyEvent.KEYCODE_DPAD_UP, repeatCount = 1))
        assertFalse(shouldIgnoreRepeatedPlayerChannelSwitchKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, repeatCount = 1))
        assertTrue(shouldIgnoreRepeatedPlayerChannelSwitchKey(NativeKeyEvent.KEYCODE_LAST_CHANNEL, repeatCount = 1))
        assertTrue(shouldIgnoreRepeatedPlayerChannelSwitchKey(NativeKeyEvent.KEYCODE_MEDIA_PREVIOUS, repeatCount = 1))
        assertFalse(shouldIgnoreRepeatedPlayerChannelSwitchKey(NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, repeatCount = 1))
        assertFalse(shouldIgnoreRepeatedPlayerChannelSwitchKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, repeatCount = 1))
    }

    @Test
    fun visiblePlayerChromeOnlyOwnsDpadAfterControlNavigationIsActivated() {
        listOf(
            NativeKeyEvent.KEYCODE_DPAD_LEFT,
            NativeKeyEvent.KEYCODE_DPAD_RIGHT,
            NativeKeyEvent.KEYCODE_DPAD_UP,
            NativeKeyEvent.KEYCODE_DPAD_DOWN,
            NativeKeyEvent.KEYCODE_DPAD_CENTER,
            NativeKeyEvent.KEYCODE_ENTER,
            NativeKeyEvent.KEYCODE_NUMPAD_ENTER,
        ).forEach { keyCode ->
            assertFalse(
                playerDpadKeyBelongsToVisibleControls(
                    controlsVisible = true,
                    controlsNavigationActive = false,
                    keyCode = keyCode,
                ),
            )
            assertTrue(
                playerDpadKeyBelongsToVisibleControls(
                    controlsVisible = true,
                    controlsNavigationActive = true,
                    keyCode = keyCode,
                ),
            )
            assertFalse(
                playerDpadKeyBelongsToVisibleControls(
                    controlsVisible = false,
                    controlsNavigationActive = true,
                    keyCode = keyCode,
                ),
            )
        }

        assertFalse(playerDpadKeyBelongsToVisibleControls(true, true, NativeKeyEvent.KEYCODE_CHANNEL_UP))
        assertFalse(playerDpadKeyBelongsToVisibleControls(true, true, NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
    }

    @Test
    fun hiddenPlayerSelectKeysShowLiveControlsAndToggleOnDemandPlayback() {
        listOf(
            NativeKeyEvent.KEYCODE_DPAD_CENTER,
            NativeKeyEvent.KEYCODE_ENTER,
            NativeKeyEvent.KEYCODE_NUMPAD_ENTER,
        ).forEach { keyCode ->
            // OK never pauses a broadcast; it brings up the controls with focus on them.
            assertEquals(HiddenPlayerKeyAction.FocusControls, hiddenPlayerKeyAction(keyCode, isLive = true))
            assertEquals(HiddenPlayerKeyAction.TogglePlayback, hiddenPlayerKeyAction(keyCode, isLive = false))
        }
    }

    @Test
    fun hiddenPlayerMediaPlayPauseStillTogglesPlaybackDirectly() {
        assertEquals(
            HiddenPlayerKeyAction.TogglePlayback,
            hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, isLive = true),
        )
        assertEquals(
            HiddenPlayerKeyAction.TogglePlayback,
            hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, isLive = false),
        )
    }

    @Test
    fun hiddenPlayerKeyActionKeepsDiscretePlayPauseActions() {
        assertEquals(HiddenPlayerKeyAction.Play, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_MEDIA_PLAY, isLive = true))
        assertEquals(HiddenPlayerKeyAction.Play, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_MEDIA_PLAY, isLive = false))
        assertEquals(HiddenPlayerKeyAction.Pause, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_MEDIA_PAUSE, isLive = true))
        assertEquals(HiddenPlayerKeyAction.Pause, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_MEDIA_PAUSE, isLive = false))
    }

    @Test
    fun hiddenPlayerKeyActionSeeksVodButKeepsLiveDpadRightForChrome() {
        listOf(NativeKeyEvent.KEYCODE_DPAD_LEFT, NativeKeyEvent.KEYCODE_MEDIA_REWIND).forEach { keyCode ->
            assertEquals(HiddenPlayerKeyAction.ShowControls, hiddenPlayerKeyAction(keyCode, isLive = true))
            assertEquals(HiddenPlayerKeyAction.SeekBack, hiddenPlayerKeyAction(keyCode, isLive = false))
        }

        assertEquals(HiddenPlayerKeyAction.ShowControls, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_DPAD_RIGHT, isLive = true))
        assertEquals(HiddenPlayerKeyAction.GoLive, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_MEDIA_FAST_FORWARD, isLive = true))
        assertEquals(HiddenPlayerKeyAction.SeekForward, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_DPAD_RIGHT, isLive = false))
        assertEquals(HiddenPlayerKeyAction.SeekForward, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_MEDIA_FAST_FORWARD, isLive = false))
    }

    @Test
    fun hiddenPlayerKeyActionUsesRuntimeSeekabilityForDvrAndMislabeledStreams() {
        listOf(
            NativeKeyEvent.KEYCODE_DPAD_LEFT to HiddenPlayerKeyAction.SeekBack,
            NativeKeyEvent.KEYCODE_MEDIA_REWIND to HiddenPlayerKeyAction.SeekBack,
            NativeKeyEvent.KEYCODE_DPAD_RIGHT to HiddenPlayerKeyAction.SeekForward,
            NativeKeyEvent.KEYCODE_MEDIA_FAST_FORWARD to HiddenPlayerKeyAction.SeekForward,
        ).forEach { (keyCode, expected) ->
            assertEquals(
                expected,
                hiddenPlayerKeyAction(
                    keyCode = keyCode,
                    isLive = true,
                    canSeekWithinSession = true,
                ),
            )
        }

        assertEquals(
            HiddenPlayerKeyAction.ShowControls,
            hiddenPlayerKeyAction(
                keyCode = NativeKeyEvent.KEYCODE_DPAD_RIGHT,
                isLive = false,
                canSeekWithinSession = false,
            ),
        )
    }

    @Test
    fun hiddenPlayerKeyActionZapsLiveWithTheDpadAndKeepsItForOnDemandChrome() {
        // Up moves like the on-screen ⌃ chevron and a CH+ key; Down like ⌄ and CH-.
        assertEquals(HiddenPlayerKeyAction.ChannelUp, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_DPAD_UP, isLive = true))
        assertEquals(HiddenPlayerKeyAction.ChannelDown, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_DPAD_DOWN, isLive = true))
        listOf(NativeKeyEvent.KEYCODE_DPAD_UP, NativeKeyEvent.KEYCODE_DPAD_DOWN).forEach { keyCode ->
            assertEquals(HiddenPlayerKeyAction.ShowControls, hiddenPlayerKeyAction(keyCode, isLive = false))
        }

        assertEquals(HiddenPlayerKeyAction.ChannelDown, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_CHANNEL_DOWN, isLive = true))
        assertEquals(HiddenPlayerKeyAction.ChannelUp, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_CHANNEL_UP, isLive = true))
        assertEquals(HiddenPlayerKeyAction.ShowControls, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_CHANNEL_DOWN, isLive = false))
        assertEquals(HiddenPlayerKeyAction.ShowControls, hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_CHANNEL_UP, isLive = false))

        listOf(NativeKeyEvent.KEYCODE_LAST_CHANNEL, NativeKeyEvent.KEYCODE_MEDIA_PREVIOUS).forEach { keyCode ->
            assertEquals(HiddenPlayerKeyAction.PreviousChannel, hiddenPlayerKeyAction(keyCode, isLive = true))
            assertEquals(HiddenPlayerKeyAction.ShowControls, hiddenPlayerKeyAction(keyCode, isLive = false))
        }
    }

    @Test
    fun liveKeepsZappingKeysUntilTheViewerMovesIntoTheControls() {
        assertTrue(playerUsesUnfocusedKeys(controlsVisible = false, controlsNavigationActive = false, liveChannelActions = true))
        assertTrue(playerUsesUnfocusedKeys(controlsVisible = false, controlsNavigationActive = true, liveChannelActions = false))
        // A zap shows the controls without focus: the next Down still changes channel.
        assertTrue(playerUsesUnfocusedKeys(controlsVisible = true, controlsNavigationActive = false, liveChannelActions = true))
        assertFalse(playerUsesUnfocusedKeys(controlsVisible = true, controlsNavigationActive = true, liveChannelActions = true))
        // On-demand chrome on screen keeps today's keys (OK pauses, Up/Down enter the controls).
        assertFalse(playerUsesUnfocusedKeys(controlsVisible = true, controlsNavigationActive = false, liveChannelActions = false))
    }

    @Test
    fun menuKeyOpensPlayerOptions() {
        assertTrue(isPlayerOptionsKey(NativeKeyEvent.KEYCODE_MENU))
        assertFalse(isPlayerOptionsKey(NativeKeyEvent.KEYCODE_GUIDE))
        assertFalse(isPlayerOptionsKey(NativeKeyEvent.KEYCODE_DPAD_CENTER))
    }

    @Test
    fun hiddenPlayerKeyActionIgnoresUnmappedKeys() {
        assertNull(hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_MENU, isLive = true))
        assertNull(hiddenPlayerKeyAction(NativeKeyEvent.KEYCODE_MENU, isLive = false))
    }

    @Test
    fun multiViewOpenRequestsOnlyApplyWhileCurrent() {
        assertTrue(MultiViewOpenRequest(id = 3L).isCurrent(latestId = 3L))
        assertFalse(MultiViewOpenRequest(id = 2L).isCurrent(latestId = 3L))
    }

    @Test
    fun playerLaunchedMultiViewSeedsCurrentLiveChannel() {
        val currentLive = playbackSpec("two")
        val movie = PlaybackSpec(
            mediaId = "movie:1",
            title = "Movie",
            uri = "https://example.invalid/movie.mp4",
            isLive = false,
        )

        assertEquals(channel("two").id, multiViewSeedMediaId(seed = null, current = currentLive))
        assertEquals(channel("three").id, multiViewSeedMediaId(seed = channel("three"), current = currentLive))
        assertNull(multiViewSeedMediaId(seed = null, current = movie))
    }

    @Test
    fun multiViewCandidatesPrioritizeSeedAndDeduplicateLiveItems() {
        val library = listOf(channel("two"), channel("three"))
        val fallback = listOf(channel("one"), channel("two"), movie("movie"))

        assertEquals(
            listOf(channel("one"), channel("two"), channel("three")),
            multiViewCandidateChannels(
                libraryItems = library,
                seed = channel("one"),
                fallbackItems = fallback,
            ),
        )
        assertEquals(
            listOf(channel("two"), channel("three")),
            multiViewCandidateChannels(
                libraryItems = library,
                seed = movie("movie"),
                fallbackItems = fallback,
                limit = 2,
            ),
        )
    }

    private fun playbackSpec(remoteId: String, selectedIndex: Int = lineup().indexOfFirst { it.remoteId == remoteId }): PlaybackSpec =
        PlaybackSpec(
            mediaId = channel(remoteId).id,
            title = "Channel $remoteId",
            uri = "https://example.invalid/$remoteId.ts",
            isLive = true,
            channelList = lineup(),
            selectedChannelIndex = selectedIndex,
        )

    private fun lineup(): List<MediaEntry> = listOf(channel("one"), channel("two"), channel("three"))

    private fun channel(remoteId: String, providerId: Long = 1L): MediaEntry =
        MediaEntry(
            id = "$providerId:live:$remoteId",
            providerId = providerId,
            remoteId = remoteId,
            type = ContentType.LIVE,
            name = "Channel $remoteId",
        )

    private fun movie(remoteId: String): MediaEntry =
        MediaEntry(
            id = "1:movie:$remoteId",
            providerId = 1L,
            remoteId = remoteId,
            type = ContentType.MOVIE,
            name = "Movie $remoteId",
        )
}
