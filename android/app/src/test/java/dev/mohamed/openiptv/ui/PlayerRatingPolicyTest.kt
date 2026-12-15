package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.PlaybackSpec
import org.junit.Assert.*
import org.junit.Test

class PlayerRatingPolicyTest {
    private val movie = PlaybackSpec(
        mediaId = "movie", title = "Movie", uri = "file:///movie.mp4",
        progressAccountNamespace = "account", progressAccountEpoch = 7L,
        playbackAttempt = 99L,
        progressSourceSnapshot = PlaybackProgressSourceSnapshot(
            mediaId = "movie", providerId = 1L, rootMediaId = "movie",
            mediaType = ContentType.MOVIE, canonicalTitle = "Movie", year = 2020,
            externalIds = emptyMap(), providerConfigurationRevision = 2L,
        ),
    )

    @Test fun frozenIdentityIncludesAttemptAccountAndProviderSourceButNotEnrichedQueue() {
        val identity = movie.playerRatingIdentity()
        assertNotNull(identity)
        assertEquals(identity, movie.copy(episodeQueueComplete = true).playerRatingIdentity())
        assertNotEquals(identity, movie.copy(playbackAttempt = 100L).playerRatingIdentity())
        assertNotEquals(identity, movie.copy(progressAccountEpoch = 8L).playerRatingIdentity())
        assertNotEquals(identity, movie.copy(progressAccountNamespace = "other").playerRatingIdentity())
        assertNotEquals(identity, movie.copy(progressSourceSnapshot = movie.progressSourceSnapshot!!.copy(
            providerConfigurationRevision = 3L)).playerRatingIdentity())
    }

    @Test fun liveOneOffUnownedAndUnknownSourcesCannotOfferRatings() {
        listOf(movie.copy(isLive = true), movie.copy(isOneOff = true),
            movie.copy(durableProgressAllowed = false), movie.copy(progressAccountNamespace = ""),
            movie.copy(progressAccountEpoch = -1L), movie.copy(progressSourceSnapshot = null),
            movie.copy(progressSourceSnapshot = movie.progressSourceSnapshot!!.copy(providerConfigurationRevision = null)),
        ).forEach { assertNull(it.playerRatingIdentity()) }
    }

    @Test fun movieEndRequiresMeaningfulEngagementAndActualEndWithoutSeekToEnd() {
        fun end(spec: PlaybackSpec = movie, engaged: Long = 30_000L, position: Long = 90_000L,
            duration: Long = 90_000L, sought: Boolean = false, foreground: Boolean = true, pip: Boolean = false) =
            movieEndRatingEligible(spec.playerRatingIdentity(), foreground, pip, engaged, position, duration, sought)
        assertTrue(end())
        assertFalse(end(engaged = 29_999L))
        assertFalse(end(position = 40_000L))
        assertFalse(end(duration = 0L))
        assertFalse(end(sought = true))
        assertFalse(end(foreground = false))
        assertFalse(end(pip = true))
        assertFalse(end(spec = movie.copy(progressSourceSnapshot = movie.progressSourceSnapshot!!.copy(
            mediaType = ContentType.EPISODE, rootMediaId = "series"))))
    }

    @Test fun rowOwnsArrowsAndSelectButNeverDedicatedPlaybackOrBack() {
        listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER).forEach {
            assertTrue(playerRatingOwnsKey(true, it))
            assertFalse(playerRatingOwnsKey(false, it))
        }
        listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD).forEach {
            assertFalse(playerRatingOwnsKey(true, it))
        }
    }
}
