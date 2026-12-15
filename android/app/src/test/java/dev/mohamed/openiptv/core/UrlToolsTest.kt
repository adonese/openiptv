package dev.mohamed.openiptv.core

import org.junit.Assert.assertEquals
import org.junit.Test

class UrlToolsTest {
    @Test
    fun extensionUsesOnlyTheFinalUriPathSegment() {
        assertEquals("", UrlTools.extension("https://edge.example/live/123"))
        assertEquals("m3u8", UrlTools.extension("https://edge.example/live/123.M3U8?token=secret#part"))
        assertEquals("mp4", UrlTools.extension("/movie/provider/77.mp4#fragment"))
        assertEquals("", UrlTools.extension("https://edge.example/live/channel.unsupported"))
        assertEquals("", UrlTools.extension("https://edge.example"))
    }

    @Test
    fun cleanArtworkUrlDropsPlaceholderValues() {
        assertEquals("", UrlTools.cleanArtworkUrl("N/A"))
        assertEquals("", UrlTools.cleanArtworkUrl("\"none\""))
        assertEquals("", UrlTools.cleanArtworkUrl("https://"))
        assertEquals("https://cdn.example/logo.png", UrlTools.cleanArtworkUrl(" 'https://cdn.example/logo.png' "))
        assertEquals("//cdn.example/logo.png", UrlTools.cleanArtworkUrl("//cdn.example/logo.png"))
        assertEquals("https://cdn.example/channel%20logo.png", UrlTools.cleanArtworkUrl("https://cdn.example/channel logo.png"))
        assertEquals("https://cdn.example/channel%20logo.png", UrlTools.cleanArtworkUrl("https://cdn.example/channel%20logo.png"))
        assertEquals("https://cdn.example/channel%20logo.png", UrlTools.cleanArtworkUrl("""https:\/\/cdn.example\/channel logo.png"""))
        assertEquals(
            "//cdn.example/channel%20logo.png?token=one&size=small",
            UrlTools.cleanArtworkUrl("&quot;//cdn.example/channel logo.png?token=one&amp;size=small&quot;"),
        )
    }

    @Test
    fun loadableArtworkUrlAllowsOnlyFetchableArtworkSources() {
        assertEquals("https://cdn.example/logo.png", UrlTools.loadableArtworkUrl("//cdn.example/logo.png"))
        assertEquals("https://cdn.example/logo.png", UrlTools.loadableArtworkUrl("https://cdn.example/logo.png"))
        assertEquals("content://media/logo.png", UrlTools.loadableArtworkUrl("content://media/logo.png"))
        assertEquals("file:///sdcard/logo.png", UrlTools.loadableArtworkUrl("file:///sdcard/logo.png"))
        assertEquals("android.resource://dev.mohamed.openiptv/drawable/logo", UrlTools.loadableArtworkUrl("android.resource://dev.mohamed.openiptv/drawable/logo"))
        assertEquals("", UrlTools.loadableArtworkUrl("logo.png"))
        assertEquals("", UrlTools.loadableArtworkUrl("ftp://cdn.example/logo.png"))
        assertEquals("", UrlTools.loadableArtworkUrl("https:/cdn.example/logo.png"))
        assertEquals("", UrlTools.loadableArtworkUrl("data:image/png;base64,AAAA"))
    }

    @Test
    fun normalizeArtworkUrlDropsPlaceholderValues() {
        listOf(
            "",
            " ",
            "null",
            "N/A",
            "none",
            "0",
            "-",
            "no_image",
            "placeholder",
            "http://",
            "https://",
            "\"none\"",
            "'N/A'",
        ).forEach { value ->
            assertEquals("", UrlTools.normalizeArtworkUrl("https://provider.example/base/", value))
        }
    }

    @Test
    fun normalizeArtworkUrlKeepsRealArtworkValues() {
        assertEquals(
            "https://provider.example/base/logo.png",
            UrlTools.normalizeArtworkUrl("https://provider.example/base/list.m3u", "logo.png"),
        )
        assertEquals(
            "https://cdn.example/logo.png",
            UrlTools.normalizeArtworkUrl("https://provider.example/base/", "//cdn.example/logo.png"),
        )
        assertEquals(
            "http://cdn.example/logo.png",
            UrlTools.normalizeArtworkUrl("http://provider.example/base/", "//cdn.example/logo.png"),
        )
        assertEquals(
            "https://provider.example/base/channel%20logo.png",
            UrlTools.normalizeArtworkUrl("https://provider.example/base/list.m3u", "channel logo.png"),
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w780/poster.jpg",
            UrlTools.normalizeArtworkUrl("https://provider.example/base/", "/poster.jpg", tmdbPath = true),
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w500/poster.jpg",
            UrlTools.normalizeArtworkUrl("https://provider.example/base/", "/t/p/w500/poster.jpg", tmdbPath = true),
        )
        assertEquals(
            "",
            UrlTools.normalizeArtworkUrl("", "logo.png"),
        )
    }

    @Test
    fun mimeTypeUsesKnownQueryFormatHintsWhenPathExtensionIsMissingOrGeneric() {
        assertEquals(
            "video/mp2t",
            UrlTools.mimeType("https://provider.example/get.php?username=user&password=secret&type=m3u_plus&output=ts"),
        )
        assertEquals(
            "application/x-mpegURL",
            UrlTools.mimeType("https://provider.example/live/user/pass/123?format=hls"),
        )
        assertEquals(
            "video/mp4",
            UrlTools.mimeType("https://provider.example/movie/user/pass/77?container_extension=mp4"),
        )
    }

    @Test
    fun mimeTypeKeepsKnownPathOrExplicitExtensionAheadOfQueryHints() {
        assertEquals(
            "application/x-mpegURL",
            UrlTools.mimeType("https://provider.example/live/user/pass/123.m3u8?output=ts"),
        )
        assertEquals(
            "video/x-matroska",
            UrlTools.mimeType("https://provider.example/movie/user/pass/77?output=ts", extension = "mkv"),
        )
    }

    @Test
    fun mimeTypeRecognizesAudioWav() {
        assertEquals(
            "audio/wav",
            UrlTools.mimeType("https://provider.example/movie/user/pass/playable.wav"),
        )
    }

    @Test
    fun playbackMimeTypePrefersActualUrlBeforeProviderExtensionFallback() {
        assertEquals(
            "application/x-mpegURL",
            UrlTools.playbackMimeType("https://edge.example/live/channel.m3u8", fallbackExtension = "ts"),
        )
        assertEquals(
            "application/x-mpegURL",
            UrlTools.playbackMimeType("https://edge.example/live/channel?format=hls", fallbackExtension = "ts"),
        )
        assertEquals(
            "video/mp2t",
            UrlTools.playbackMimeType("https://edge.example/live/channel", fallbackExtension = "ts"),
        )
    }
}
