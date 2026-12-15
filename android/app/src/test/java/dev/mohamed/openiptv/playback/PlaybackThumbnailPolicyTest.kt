package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import org.junit.Assert.*
import org.junit.Test

class PlaybackThumbnailPolicyTest {
    @Test fun preservesNativeDetailWithoutExceedingFullHdOrTheRenderSurface() {
        assertEquals(1920 to 1080, thumbnailDimensions(3840, 2160, 3840, 2160))
        assertEquals(1280 to 720, thumbnailDimensions(1280, 720, 1920, 1080))
        assertEquals(640 to 360, thumbnailDimensions(1920, 1080, 640, 360))
        assertEquals(608 to 1080, thumbnailDimensions(1080, 1920, 1080, 1920))
        assertEquals(720 to 576, thumbnailDimensions(720, 576, 1920, 1080, Float.NaN))
    }
    @Test fun cacheSeparatesAccountsProvidersAndEpisodesWithoutUsingStreamCredentials() {
        val source = PlaybackProgressSourceSnapshot("episode1", 1, "series1", ContentType.EPISODE, "Show", 2020, emptyMap(), 1, 1)
        val key = thumbnailCacheKey("account1", source)
        assertNotEquals(key, thumbnailCacheKey("account2", source))
        assertNotEquals(key, thumbnailCacheKey("account1", source.copy(providerId = 2)))
        assertNotEquals(key, thumbnailCacheKey("account1", source.copy(mediaId = "episode2")))
        assertTrue(key.matches(Regex("[a-f0-9]{64}")))
    }
}
