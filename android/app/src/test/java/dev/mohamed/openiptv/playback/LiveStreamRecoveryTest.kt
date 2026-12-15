package dev.mohamed.openiptv.playback

import androidx.media3.common.Player
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveStreamRecoveryTest {
    @Test
    fun stalledLiveBufferReconnectsWithoutWaitingForAnEndedEvent() = runTest {
        val fixture = Fixture(this)
        fixture.update(Player.STATE_READY)
        advanceTimeBy(1_000L)
        fixture.update(Player.STATE_BUFFERING)
        repeat(22) {
            advanceTimeBy(1_000L)
            fixture.recovery.onPlaybackChanged()
            runCurrent()
        }
        assertEquals("A live stream with no playable progress must reopen", listOf(1), fixture.reconnects)
    }

    @Test
    fun cleanLiveEofReconnectsWithoutAPlaybackError() = runTest {
        val fixture = Fixture(this)
        fixture.update(Player.STATE_READY)
        advanceTimeBy(60_000L)
        fixture.update(Player.STATE_ENDED)
        advanceTimeBy(499L)
        runCurrent()
        assertTrue(fixture.reconnects.isEmpty())
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(1), fixture.reconnects)
    }

    @Test
    fun duplicateEndedEventsScheduleOnlyOneConnection() = runTest {
        val fixture = Fixture(this)
        repeat(4) { fixture.update(Player.STATE_ENDED) }
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(listOf(1), fixture.reconnects)
    }

    @Test
    fun userPauseCancelsPendingRecoveryAndDoesNotResumePlayback() = runTest {
        val fixture = Fixture(this)
        fixture.update(Player.STATE_ENDED)
        advanceTimeBy(250L)
        fixture.update(Player.STATE_ENDED, playWhenReady = false)
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(fixture.reconnects.isEmpty())
    }

    @Test
    fun changedUserIntentIsCheckedAgainBeforeOpeningConnection() = runTest {
        val fixture = Fixture(this)
        fixture.update(Player.STATE_ENDED)
        fixture.current = fixture.current?.copy(playWhenReady = false)
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(fixture.reconnects.isEmpty())
    }

    @Test
    fun channelOrAccountChangeCannotReviveThePreviousStream() = runTest {
        val fixture = Fixture(this)
        fixture.update(Player.STATE_ENDED)
        fixture.current = fixture.current?.copy(sessionKey = "other-channel-or-account")
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(fixture.reconnects.isEmpty())
    }

    @Test
    fun stopOrManualRetryCancelsPendingRecovery() = runTest {
        for (state in listOf(Player.STATE_IDLE, Player.STATE_BUFFERING, Player.STATE_READY)) {
            val fixture = Fixture(this)
            fixture.update(Player.STATE_ENDED)
            fixture.update(state)
            advanceTimeBy(10_000L)
            runCurrent()
            assertTrue(fixture.reconnects.isEmpty())
        }
    }

    @Test
    fun moviesCatchupAndRuntimeConfirmedOnDemandItemsStayEnded() = runTest {
        for (snapshot in listOf(
            liveSnapshot().copy(catalogIsLive = false),
            liveSnapshot().copy(correctedLiveCatalogHint = true),
            liveSnapshot().copy(playWhenReady = false),
        )) {
            val fixture = Fixture(this)
            fixture.current = snapshot
            fixture.recovery.onPlaybackChanged()
            advanceTimeBy(10_000L)
            runCurrent()
            assertTrue(fixture.reconnects.isEmpty())
        }
    }

    @Test
    fun repeatedlyEmptyFeedsBackOffAndStopAfterFiveAttempts() = runTest {
        val fixture = Fixture(this)
        for (delayMs in listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L)) {
            fixture.update(Player.STATE_ENDED)
            val previousCount = fixture.reconnects.size
            advanceTimeBy(delayMs - 1L)
            runCurrent()
            assertEquals(previousCount, fixture.reconnects.size)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(previousCount + 1, fixture.reconnects.size)
        }
        fixture.update(Player.STATE_ENDED)
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(listOf(1, 2, 3, 4, 5), fixture.reconnects)
    }

    @Test
    fun sustainedPlaybackResetsRetryBudgetForLaterProviderDisconnects() = runTest {
        val fixture = Fixture(this)
        repeat(8) {
            fixture.update(Player.STATE_READY)
            advanceTimeBy(60_000L)
            fixture.update(Player.STATE_ENDED)
            advanceTimeBy(500L)
            runCurrent()
        }
        assertEquals(List(8) { 1 }, fixture.reconnects)
    }

    @Test
    fun bufferingAloneDoesNotResetTheRetryBudget() = runTest {
        val fixture = Fixture(this)
        fixture.update(Player.STATE_ENDED)
        advanceTimeBy(500L)
        runCurrent()
        advanceTimeBy(60_000L)
        fixture.update(Player.STATE_ENDED)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(listOf(1), fixture.reconnects)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(listOf(1, 2), fixture.reconnects)
    }

    @Test
    fun releasingOrReplacingThePlayerCancelsRecovery() = runTest {
        val fixture = Fixture(this)
        fixture.update(Player.STATE_ENDED)
        fixture.recovery.reset()
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(fixture.reconnects.isEmpty())
    }

    @Test
    fun readyBufferingOscillationWithoutProgressStillReconnects() = runTest {
        val fixture = Fixture(this, advances = false)
        repeat(23) { tick ->
            fixture.update(if (tick % 2 == 0) Player.STATE_READY else Player.STATE_BUFFERING)
            advanceTimeBy(1_000L)
            runCurrent()
        }
        assertEquals(listOf(1), fixture.reconnects)
    }

    @Test
    fun readyWithoutAdvancingDoesNotReplenishTheRetryBudget() = runTest {
        val fixture = Fixture(this, advances = false)
        repeat(5) { attempt ->
            fixture.update(Player.STATE_READY)
            advanceTimeBy(60_000L)
            fixture.update(Player.STATE_ENDED)
            advanceTimeBy(listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L)[attempt])
            runCurrent()
        }
        repeat(3) { fixture.update(Player.STATE_ENDED) }
        assertEquals(listOf(1, 2, 3, 4, 5), fixture.reconnects)
        assertEquals(1, fixture.exhausted)
    }

    @Test
    fun recoveredPositionCancelsStallRetryEvenWithoutAnotherPlayerEvent() = runTest {
        val fixture = Fixture(this, advances = false)
        fixture.update(Player.STATE_BUFFERING)
        advanceTimeBy(LiveStreamRecovery.STALLED_PLAYBACK_MS)
        fixture.recovery.onPlaybackChanged()
        fixture.current = fixture.current?.copy(positionMs = 1_000L)
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(fixture.reconnects.isEmpty())
    }

    @Test
    fun audioFocusSuppressionAndPlayerErrorsPreventStallRecovery() = runTest {
        for (snapshot in listOf(
            liveSnapshot().copy(playbackSuppressed = true),
            liveSnapshot().copy(hasPlayerError = true),
        )) {
            val fixture = Fixture(this, advances = false)
            fixture.current = snapshot.copy(playbackState = Player.STATE_BUFFERING)
            repeat(40) {
                fixture.recovery.onPlaybackChanged()
                advanceTimeBy(1_000L)
            }
            assertTrue(fixture.reconnects.isEmpty())
            assertEquals(0, fixture.exhausted)
        }
    }

    @Test
    fun manualRetryStartsAFreshBudgetAfterExhaustion() = runTest {
        val fixture = Fixture(this)
        for (delayMs in listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L)) {
            fixture.update(Player.STATE_ENDED)
            advanceTimeBy(delayMs)
            runCurrent()
        }
        fixture.update(Player.STATE_ENDED)
        assertEquals(1, fixture.exhausted)
        fixture.current = liveSnapshot().copy(sessionKey = "manual-retry-attempt:2")
        fixture.recovery.onPlaybackChanged()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(listOf(1, 2, 3, 4, 5, 1), fixture.reconnects)
    }

    @Test
    fun bufferingDeadlockErrorInIdleReconnectsWithinTheExistingBudget() = runTest {
        val fixture = Fixture(this)
        for ((attempt, delayMs) in listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L).withIndex()) {
            fixture.current = liveSnapshot().copy(
                playbackState = Player.STATE_IDLE, hasPlayerError = true, recoverableBufferStall = true,
            )
            fixture.recovery.onPlaybackChanged()
            advanceTimeBy(delayMs)
            runCurrent()
            assertEquals((1..attempt + 1).toList(), fixture.reconnects)
        }
        fixture.current = liveSnapshot().copy(
            playbackState = Player.STATE_IDLE, hasPlayerError = true, recoverableBufferStall = true,
        )
        fixture.recovery.onPlaybackChanged()
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(listOf(1, 2, 3, 4, 5), fixture.reconnects)
        assertEquals(1, fixture.exhausted)
    }

    @Test
    fun bufferingDeadlockNeverOverridesPauseVodOrAChangedSession() = runTest {
        for (change in listOf<(LiveStreamRecoverySnapshot) -> LiveStreamRecoverySnapshot>(
            { it.copy(playWhenReady = false) },
            { it.copy(catalogIsLive = false) },
            { it.copy(correctedLiveCatalogHint = true) },
            { it.copy(sessionKey = "replacement") },
            { it.copy(playbackSuppressed = true) },
            { it.copy(recoverableBufferStall = false) },
        )) {
            val fixture = Fixture(this)
            fixture.current = liveSnapshot().copy(
                playbackState = Player.STATE_IDLE, hasPlayerError = true, recoverableBufferStall = true,
            )
            fixture.recovery.onPlaybackChanged()
            fixture.current = change(requireNotNull(fixture.current))
            advanceTimeBy(500L)
            runCurrent()
            assertTrue(fixture.reconnects.isEmpty())
        }
    }

    private class Fixture(private val scope: TestScope, private val advances: Boolean = true) {
        var current: LiveStreamRecoverySnapshot? = liveSnapshot()
        val reconnects = mutableListOf<Int>()
        var exhausted = 0
        private var sampledAtMs = scope.testScheduler.currentTime
        val recovery = LiveStreamRecovery(
            scope = scope,
            snapshot = { sample() },
            reconnect = { attempt ->
                reconnects += attempt
                current = current?.copy(hasPlayerError = false, recoverableBufferStall = false)
                update(Player.STATE_BUFFERING)
            },
            nowMs = { scope.testScheduler.currentTime },
            onExhausted = { exhausted++ },
        )

        private fun sample(): LiveStreamRecoverySnapshot? {
            val now = scope.testScheduler.currentTime
            current = current?.let {
                if (advances && it.isPlaying) it.copy(positionMs = it.positionMs + now - sampledAtMs) else it
            }
            sampledAtMs = now
            return current
        }

        fun update(state: Int, playWhenReady: Boolean = true) {
            current = requireNotNull(sample()).copy(
                playbackState = state,
                playWhenReady = playWhenReady,
                isPlaying = state == Player.STATE_READY && playWhenReady,
            )
            recovery.onPlaybackChanged()
        }
    }

    private companion object {
        fun liveSnapshot() = LiveStreamRecoverySnapshot(
            sessionKey = "channel:1/attempt:1/account:1",
            catalogIsLive = true,
            correctedLiveCatalogHint = false,
            playbackState = Player.STATE_ENDED,
            playWhenReady = true,
            isPlaying = false,
        )
    }
}
