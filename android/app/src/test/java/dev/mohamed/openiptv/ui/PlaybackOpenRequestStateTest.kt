package dev.mohamed.openiptv.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackOpenRequestStateTest {
    @Test
    fun playbackOpenRequestMatchesOnlyLatestId() {
        val request = PlaybackOpenRequest(id = 3L, mediaId = "media:3")

        assertTrue(request.isCurrent(latestId = 3L))
        assertFalse(request.isCurrent(latestId = 4L))
    }
}
