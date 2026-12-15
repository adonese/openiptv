package dev.mohamed.openiptv.playback

import androidx.media3.common.MediaItem
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.PlaybackSpec
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaybackMediaItemsDeviceTest {
    @Test
    fun mediaItemsCarryPlaybackHeadersOnAndroid() {
        val item = PlaybackSpec(
            mediaId = "live:1",
            title = "News",
            uri = "https://stream.example/live.ts",
            isLive = true,
            headers = mapOf(" User-Agent " to " IPTV Client ", "Referer" to "https://example.test/"),
        ).toMediaItem()

        assertEquals(
            mapOf("User-Agent" to "IPTV Client", "Referer" to "https://example.test/"),
            item.playbackRequestHeaders(),
        )
    }

    @Test
    fun tagStrippedMediaItemRecoversHeadersFromMatchingRuntimeSpec() {
        val spec = PlaybackSpec(
            mediaId = "live:headers",
            title = "Header Channel",
            uri = "https://example.invalid/live.ts",
            headers = mapOf("Authorization" to "Bearer secret", "Referer" to "https://example.invalid/"),
            isLive = true,
        )
        val strippedItem = MediaItem.Builder()
            .setMediaId(spec.mediaId)
            .setUri(spec.uri)
            .build()

        assertEquals(
            mapOf("Authorization" to "Bearer secret", "Referer" to "https://example.invalid/"),
            strippedItem.playbackRequestHeaders(spec),
        )
    }

    @Test
    fun tagStrippedMediaItemDoesNotUseRuntimeHeadersForDifferentStream() {
        val spec = PlaybackSpec(
            mediaId = "live:headers",
            title = "Header Channel",
            uri = "https://example.invalid/live.ts",
            headers = mapOf("Authorization" to "Bearer secret"),
            isLive = true,
        )
        val differentItem = MediaItem.Builder()
            .setMediaId(spec.mediaId)
            .setUri("https://example.invalid/other.ts")
            .build()

        assertEquals(emptyMap<String, String>(), differentItem.playbackRequestHeaders(spec))
    }

    @Test
    fun taggedMediaItemHeadersWinOverRuntimeFallback() {
        val runtimeSpec = PlaybackSpec(
            mediaId = "live:headers",
            title = "Header Channel",
            uri = "https://example.invalid/live.ts",
            headers = mapOf("Authorization" to "Bearer runtime"),
            isLive = true,
        )
        val taggedItem = runtimeSpec
            .copy(headers = mapOf("Authorization" to "Bearer tagged"))
            .toMediaItem()

        assertEquals(mapOf("Authorization" to "Bearer tagged"), taggedItem.playbackRequestHeaders(runtimeSpec))
    }
}
