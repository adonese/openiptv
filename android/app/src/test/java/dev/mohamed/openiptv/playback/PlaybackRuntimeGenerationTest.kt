package dev.mohamed.openiptv.playback

import androidx.media3.common.Player
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRuntimeGenerationTest {
    @Test
    fun playerCallbacksCannotEraseANewRequestDuringTeardown() {
        for (reopenOn in listOf("stop", "clearMediaItems")) {
            val calls = mutableListOf<String>()
            val nextSpec = PlaybackSpec(mediaId = "movie:2", title = "Next", uri = "https://example.test/next.mp4")
            val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
                when (method.name) {
                    "stop", "clearMediaItems" -> {
                        calls += method.name
                        if (method.name == reopenOn) PlaybackRuntime.set(nextSpec)
                        null
                    }
                    else -> null
                }
            } as Player
            PlaybackRuntime.clear()
            PlaybackRuntime.bind(player)
            try {
                PlaybackRuntime.set(PlaybackSpec(mediaId = "movie:1", title = "Movie", uri = "https://example.test/movie.mp4"))
                assertFalse(PlaybackRuntime.stopAndClearIfCurrent(PlaybackRuntime.currentGeneration()))
                assertEquals(nextSpec, PlaybackRuntime.current.value)
                assertEquals(if (reopenOn == "stop") listOf("stop") else listOf("stop", "clearMediaItems"), calls)
            } finally { PlaybackRuntime.clear() }
        }
    }

    @Test
    fun postedTeardownCannotStopAReopenedIdenticalPlaybackSpec() {
        val calls = mutableListOf<String>()
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            when (method.name) {
                "stop", "clearMediaItems" -> { calls += method.name; null }
                else -> null
            }
        } as Player
        val spec = PlaybackSpec(mediaId = "movie:1", title = "Movie", uri = "https://example.test/movie.mp4")
        PlaybackRuntime.clear()
        PlaybackRuntime.bind(player)
        try {
            PlaybackRuntime.set(spec)
            val closingGeneration = PlaybackRuntime.currentGeneration()
            PlaybackRuntime.set(spec)
            assertFalse(PlaybackRuntime.stopAndClearIfCurrent(closingGeneration))
            assertTrue(calls.isEmpty())
            assertEquals(spec, PlaybackRuntime.current.value)
            assertTrue(PlaybackRuntime.stopAndClearIfCurrent(PlaybackRuntime.currentGeneration()))
            assertEquals(listOf("stop", "clearMediaItems"), calls)
            assertNull(PlaybackRuntime.current.value)
        } finally { PlaybackRuntime.clear() }
    }

    @Test
    fun aPreparedAttemptOutlivesTheNextOneAndEachSessionReportsOnce() {
        val attempt = 7_001L
        val next = 7_002L
        PlaybackRuntime.markPrepared(attempt, 1_000L)
        PlaybackRuntime.markPrepared(next, 5_000L)
        PlaybackRuntime.markPrepared(attempt, 9_000L)
        assertEquals(1_000L, PlaybackRuntime.preparedElapsedMs(attempt))
        assertEquals(5_000L, PlaybackRuntime.preparedElapsedMs(next))
        assertNull(PlaybackRuntime.preparedElapsedMs(0L))

        assertTrue(PlaybackRuntime.claimSessionReport(attempt))
        assertFalse(PlaybackRuntime.claimSessionReport(attempt))
        assertFalse(PlaybackRuntime.claimSessionReport(0L))
    }
}
