package dev.mohamed.openiptv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArtworkHeadersTest {
    @Test
    fun dropsBlankArtworkHeaders() {
        val headers = mapOf("" to "value", "Referer" to "", "User-Agent" to "IPTV UA")

        val networkHeaders = headers.toArtworkNetworkHeaders()

        requireNotNull(networkHeaders)
        assertEquals("IPTV UA", networkHeaders["User-Agent"])
        assertNull(networkHeaders["Referer"])
    }

    @Test
    fun returnsNullWhenArtworkHeadersAreEmpty() {
        assertNull(emptyMap<String, String>().toArtworkNetworkHeaders())
        assertNull(mapOf("Referer" to "", "" to "value").toArtworkNetworkHeaders())
    }

    @Test
    fun artworkHeadersKeepProviderAuthForSameOriginArtwork() {
        val headers = mapOf(
            "User-Agent" to "IPTV UA",
            "Authorization" to "Bearer secret",
            "Referer" to "https://provider.example/app",
            "X-Emby-Authorization" to "MediaBrowser Token=secret",
        )

        assertEquals(
            headers,
            artworkHeadersForRequest(
                model = "https://provider.example/images/logo.png",
                headers = headers,
                sourceUrl = "https://provider.example/live/user/pass/1.ts",
            ),
        )
    }

    @Test
    fun artworkHeadersDropSensitiveValuesForCrossOriginArtwork() {
        val headers = mapOf(
            "User-Agent" to "IPTV UA",
            "Authorization" to "Bearer secret",
            "Cookie" to "session=secret",
            "Origin" to "https://provider.example",
            "Referer" to "https://provider.example/app",
            "X-Emby-Token" to "secret",
            "X-Test" to "keep",
        )

        assertEquals(
            mapOf("User-Agent" to "IPTV UA", "X-Test" to "keep"),
            artworkHeadersForRequest(
                model = "https://cdn.example/logo.png",
                headers = headers,
                sourceUrl = "https://provider.example/live/user/pass/1.ts",
            ),
        )
    }

    @Test
    fun artworkHeadersDropSensitiveValuesWhenOriginIsUnknown() {
        val headers = mapOf("Authorization" to "Bearer secret", "User-Agent" to "IPTV UA")

        assertEquals(
            mapOf("User-Agent" to "IPTV UA"),
            artworkHeadersForRequest(model = "content://provider/logo.png", headers = headers, sourceUrl = ""),
        )
        assertEquals(
            emptyMap<String, String>(),
            artworkHeadersForRequest(model = "", headers = headers, sourceUrl = "https://provider.example/live/1.ts"),
        )
    }

    @Test
    fun requestKeyChangesWhenArtworkHeadersChange() {
        val first = artworkRequestKey("https://cdn.example/logo.png", mapOf("User-Agent" to "First UA"))
        val second = artworkRequestKey("https://cdn.example/logo.png", mapOf("User-Agent" to "Second UA"))

        assertEquals("https://cdn.example/logo.png", first.model)
        assertEquals("First UA", first.headers["User-Agent"])
        assertEquals("Second UA", second.headers["User-Agent"])
        assertNotEquals(first, second)
        assertNotEquals(first.cacheKey, second.cacheKey)
    }

    @Test
    fun requestKeyIgnoresBlankArtworkHeaders() {
        val clean = artworkRequestKey("https://cdn.example/logo.png", mapOf("User-Agent" to "IPTV UA"))
        val withBlankHeaders = artworkRequestKey(
            "https://cdn.example/logo.png",
            mapOf("User-Agent" to "IPTV UA", "Referer" to "", "" to "ignored"),
        )

        assertEquals(clean, withBlankHeaders)
    }

    @Test
    fun artworkCacheKeyIsStableAndHeaderAware() {
        val first = artworkRequestKey(
            "https://cdn.example/logo.png",
            mapOf("User-Agent" to "IPTV UA", "Referer" to "https://provider.example/"),
        )
        val reordered = artworkRequestKey(
            "https://cdn.example/logo.png",
            mapOf("Referer" to "https://provider.example/", "User-Agent" to "IPTV UA"),
        )
        val differentHeaders = artworkRequestKey(
            "https://cdn.example/logo.png",
            mapOf("User-Agent" to "Other UA", "Referer" to "https://provider.example/"),
        )

        assertEquals(first.cacheKey, reordered.cacheKey)
        assertNotEquals(first.cacheKey, differentHeaders.cacheKey)
        assertNotEquals("https://cdn.example/logo.png", artworkRequestKey("https://cdn.example/logo.png", emptyMap()).cacheKey)
        assertEquals("", artworkRequestKey("", mapOf("User-Agent" to "IPTV UA")).cacheKey)
    }

    @Test
    fun artworkCacheKeyDoesNotEmbedHeaderValuesOrUrlSecrets() {
        val key = artworkRequestKey(
            "https://provider.example/logo.png?token=url-secret&password=hidden",
            mapOf(
                "Authorization" to "Bearer secret-token",
                "Cookie" to "session=secret-cookie",
                "Referer" to "https://provider.example/app",
                "X-Jellyfin-Token" to "jellyfin-secret",
            ),
        ).cacheKey

        assertFalse(key.contains("Bearer"))
        assertFalse(key.contains("secret-token"))
        assertFalse(key.contains("secret-cookie"))
        assertFalse(key.contains("provider.example"))
        assertFalse(key.contains("jellyfin-secret"))
        assertFalse(key.contains("url-secret"))
        assertFalse(key.contains("hidden"))
    }

    @Test
    fun artworkCacheKeyIsOpaqueEvenWithoutHeaders() {
        val key = artworkRequestKey("https://cdn.example/logo.png?token=url-secret", emptyMap()).cacheKey

        assertFalse(key.contains("cdn.example"))
        assertFalse(key.contains("url-secret"))
        assertFalse(key.contains("logo.png"))
    }

    @Test
    fun requestKeyDropsPlaceholderArtworkUrls() {
        assertEquals("", artworkRequestKey("N/A", emptyMap()).model)
        assertEquals("", artworkRequestKey("https://", emptyMap()).model)
        assertEquals("", artworkRequestKey("logo.png", emptyMap()).model)
        assertEquals("", artworkRequestKey("ftp://cdn.example/logo.png", emptyMap()).model)
        assertEquals("https://cdn.example/logo.png", artworkRequestKey(" 'https://cdn.example/logo.png' ", emptyMap()).model)
        assertEquals("https://cdn.example/logo.png", artworkRequestKey("//cdn.example/logo.png", emptyMap()).model)
        assertEquals("https://cdn.example/channel%20logo.png", artworkRequestKey("https://cdn.example/channel logo.png", emptyMap()).model)
        assertEquals(
            "https://cdn.example/logo.png?token=one&size=small",
            artworkRequestKey("&lt;https://cdn.example/logo.png?token=one&amp;size=small&gt;", emptyMap()).model,
        )
        assertEquals(
            "https://cdn.example/logo.png?token=one&size=small",
            artworkRequestKey(""""https:\/\/cdn.example\/logo.png?token=one\u0026size=small"""", emptyMap()).model,
        )
    }
}
