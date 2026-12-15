package dev.mohamed.openiptv.playback

import androidx.media3.common.Player
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerPlaybackControlTest {
    @Test
    fun pauseWhileBufferingCancelsPlaybackBeforeDataArrives() {
        val fixture = Fixture(Player.STATE_BUFFERING, playWhenReady = true)

        fixture.player.togglePlaybackIntent()

        assertEquals(listOf("pause"), fixture.commands)
        assertFalse(fixture.playWhenReady)
        assertTrue(showPausePlaybackAction(true, Player.STATE_BUFFERING))
    }

    @Test
    fun aSecondToggleDuringBufferingRestoresTheUsersPlayIntent() {
        val fixture = Fixture(Player.STATE_BUFFERING, playWhenReady = true)

        fixture.player.togglePlaybackIntent()
        fixture.player.togglePlaybackIntent()

        assertEquals(listOf("pause", "play"), fixture.commands)
        assertTrue(fixture.playWhenReady)
    }

    @Test
    fun audioFocusSuppressionDoesNotTurnPauseIntoAnotherPlayCommand() {
        // isPlaying is false during focus suppression although playbackState is READY.
        val fixture = Fixture(Player.STATE_READY, playWhenReady = true)

        fixture.player.togglePlaybackIntent()

        assertEquals(listOf("pause"), fixture.commands)
    }

    @Test
    fun replayAfterCompletionResetsTheCheckpointBeforeSeekingAndPlaying() {
        for (requested in listOf(false, true)) {
            val fixture = Fixture(Player.STATE_ENDED, playWhenReady = requested)

            fixture.player.togglePlaybackIntent { fixture.commands += "reset-checkpoint" }

            assertEquals(listOf("reset-checkpoint", "seek-default", "play"), fixture.commands)
            assertFalse(showPausePlaybackAction(requested, Player.STATE_ENDED))
        }
    }

    @Test
    fun dedicatedPlayKeyAlsoReplaysCompletedMedia() {
        val fixture = Fixture(Player.STATE_ENDED, playWhenReady = true)

        fixture.player.playOrReplay { fixture.commands += "reset-checkpoint" }

        assertEquals(listOf("reset-checkpoint", "seek-default", "play"), fixture.commands)
    }

    @Test
    fun resumingPausedMediaDoesNotSeekOrResetTheSavedPosition() {
        val fixture = Fixture(Player.STATE_READY, playWhenReady = false)

        fixture.player.playOrReplay { fixture.commands += "reset-checkpoint" }

        assertEquals(listOf("play"), fixture.commands)
    }

    @Test
    fun disposingAnOldScreenDoesNotStopTheReplacement() {
        val fixture = Fixture(Player.STATE_READY, playWhenReady = true)

        fixture.player.stopPlaybackIfOwned { false }

        assertTrue(fixture.commands.isEmpty())
    }

    @Test
    fun aNewRequestPublishedByStopCannotHaveItsMediaItemsCleared() {
        val fixture = Fixture(Player.STATE_READY, playWhenReady = true)
        var ownsPlayback = true
        fixture.onStop = { ownsPlayback = false }

        fixture.player.stopPlaybackIfOwned { ownsPlayback }

        assertEquals(listOf("stop"), fixture.commands)
    }

    @Test
    fun disposingTheCurrentScreenStopsAndClearsTheCurrentMedia() {
        val fixture = Fixture(Player.STATE_READY, playWhenReady = true)

        fixture.player.stopPlaybackIfOwned { true }

        assertEquals(listOf("stop", "clear-items"), fixture.commands)
    }

    /** Exercises the production Player extension without constructing an Android player. */
    private class Fixture(val state: Int, var playWhenReady: Boolean) {
        val commands = mutableListOf<String>()
        var onStop: () -> Unit = {}
        val player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getPlaybackState" -> state
                "getPlayWhenReady" -> playWhenReady
                "getIsPlaying", "isPlaying" -> false
                "pause" -> { commands += "pause"; playWhenReady = false; null }
                "play" -> { commands += "play"; playWhenReady = true; null }
                "seekToDefaultPosition" -> { commands += "seek-default"; null }
                "stop" -> { commands += "stop"; onStop(); null }
                "clearMediaItems" -> { commands += "clear-items"; null }
                else -> error("Unexpected player call: ${method.name}")
            }
        } as Player
    }
}
