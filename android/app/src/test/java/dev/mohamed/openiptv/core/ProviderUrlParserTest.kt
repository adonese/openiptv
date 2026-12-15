package dev.mohamed.openiptv.core

import dev.mohamed.openiptv.domain.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProviderUrlParserTest {
    @Test
    fun parsesXtreamGetPhpUrlIntoServerAndCredentials() {
        val hint = ProviderUrlParser.parse(
            "https://iptv.example.test:8443/get.php?username=demo-user&password=demo-pass&type=m3u_plus&output=ts",
        )

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("https://iptv.example.test:8443", hint.serverUrl)
        assertEquals(
            "https://iptv.example.test:8443/get.php?username=demo-user&password=demo-pass&type=m3u_plus&output=ts",
            hint.playlistUrl,
        )
        assertEquals("demo-user", hint.username)
        assertEquals("demo-pass", hint.password)
        assertEquals("https://iptv.example.test:8443/xmltv.php?username=demo-user&password=demo-pass", hint.epgUrl)
    }

    @Test
    fun parsesXtreamNestedPlayerApiUrlIntoNestedServerRoot() {
        val hint = ProviderUrlParser.parse(
            "http://provider.example.test/panel/player_api.php?username=user%20one&password=pass%2Btwo",
        )

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("http://provider.example.test/panel", hint.serverUrl)
        assertEquals("", hint.playlistUrl)
        assertEquals("user one", hint.username)
        assertEquals("pass+two", hint.password)
    }

    @Test
    fun preservesLiteralPlusSignsInXtreamQueryCredentials() {
        val hint = ProviderUrlParser.parse(
            "http://provider.example.test/player_api.php?username=user+one&password=pass+two",
        )

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("user+one", hint.username)
        assertEquals("pass+two", hint.password)
        assertEquals("http://provider.example.test/xmltv.php?username=user%2Bone&password=pass%2Btwo", hint.epgUrl)
    }

    @Test
    fun parsesPlainM3uPlaylistUrl() {
        val hint = ProviderUrlParser.parse("https://lists.example.test/subscription/live.m3u8")

        requireNotNull(hint)
        assertEquals(ProviderType.M3U, hint.type)
        assertEquals("https://lists.example.test/subscription/live.m3u8", hint.playlistUrl)
    }

    @Test
    fun parsesXtreamGetPhpUrlWithoutScheme() {
        val hint = ProviderUrlParser.parse(
            "iptv.example.test:8080/get.php?username=demo&password=secret&type=m3u_plus",
        )

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("http://iptv.example.test:8080", hint.serverUrl)
        assertEquals("http://iptv.example.test:8080/get.php?username=demo&password=secret&type=m3u_plus", hint.playlistUrl)
        assertEquals("demo", hint.username)
        assertEquals("secret", hint.password)
        assertEquals("http://iptv.example.test:8080/xmltv.php?username=demo&password=secret", hint.epgUrl)
    }

    @Test
    fun parsesSchemelessXtreamGetPhpUrlEmbeddedInChatText() {
        val hint = ProviderUrlParser.parse(
            "Portal: iptv.example.test:8080/get.php?username=demo&password=secret&type=m3u_plus",
        )

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("http://iptv.example.test:8080", hint.serverUrl)
        assertEquals(
            "http://iptv.example.test:8080/get.php?username=demo&password=secret&type=m3u_plus",
            hint.playlistUrl,
        )
        assertEquals("demo", hint.username)
        assertEquals("secret", hint.password)
    }

    @Test
    fun parsesXtreamGetPhpUrlEmbeddedInChatText() {
        val hint = ProviderUrlParser.parse(
            "[22:40, 21/06/2026] Demo User: http://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts",
        )

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("http://iptv.example.test", hint.serverUrl)
        assertEquals(
            "http://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts",
            hint.playlistUrl,
        )
        assertEquals("demo", hint.username)
        assertEquals("secret", hint.password)
    }

    @Test
    fun stopsEmbeddedXtreamUrlBeforeAdjacentChatTimestamp() {
        val hint = ProviderUrlParser.parse(
            "[22:40, 21/06/2026] Demo User: http://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts[22:41, 21/06/2026] Demo User: secret",
        )

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals(
            "http://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts",
            hint.playlistUrl,
        )
        assertEquals("demo", hint.username)
        assertEquals("secret", hint.password)
    }

    @Test
    fun parsesXtreamGetPhpUrlFromMultiLineChatExport() {
        val hint = ProviderUrlParser.parse(
            """
            [22:40, 21/06/2026] Demo User: http://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts
            [22:40, 21/06/2026] Demo User: secret
            [22:40, 21/06/2026] Demo User: http://iptv.example.test/
            """.trimIndent(),
        )

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("http://iptv.example.test", hint.serverUrl)
        assertEquals(
            "http://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts",
            hint.playlistUrl,
        )
        assertEquals("demo", hint.username)
        assertEquals("secret", hint.password)
    }

    @Test
    fun skipsNonProviderUrlsBeforeValidProviderUrlInChatExport() {
        val hint = ProviderUrlParser.parse(
            """
            [22:39, 21/06/2026] Demo User: https://support.example.test/help
            [22:40, 21/06/2026] Demo User: http://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts
            """.trimIndent(),
        )

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("http://iptv.example.test", hint.serverUrl)
        assertEquals(
            "http://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts",
            hint.playlistUrl,
        )
        assertEquals("demo", hint.username)
        assertEquals("secret", hint.password)
    }

    @Test
    fun parsesHtmlEscapedXtreamGetPhpUrl() {
        val hint = ProviderUrlParser.parse(
            "https://iptv.example.test/get.php?username=demo&amp;password=secret&amp;type=m3u_plus&amp;output=ts",
        )

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("https://iptv.example.test", hint.serverUrl)
        assertEquals(
            "https://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts",
            hint.playlistUrl,
        )
        assertEquals("demo", hint.username)
        assertEquals("secret", hint.password)
        assertEquals("https://iptv.example.test/xmltv.php?username=demo&password=secret", hint.epgUrl)
    }

    @Test
    fun parsesJsonEscapedXtreamGetPhpUrl() {
        val hint = ProviderUrlParser.parse(
            """{"url":"http:\/\/iptv.example.test\/get.php?username=demo\u0026password=secret\u0026type=m3u_plus\u0026output=ts","label":"Demo"}""",
        )

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("http://iptv.example.test", hint.serverUrl)
        assertEquals(
            "http://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts",
            hint.playlistUrl,
        )
        assertEquals("demo", hint.username)
        assertEquals("secret", hint.password)
        assertEquals("http://iptv.example.test/xmltv.php?username=demo&password=secret", hint.epgUrl)
    }

    @Test
    fun trimsTrailingPunctuationFromPastedPlaylistUrls() {
        val hint = ProviderUrlParser.parse("Playlist: https://lists.example.test/subscription/live.m3u8,")

        requireNotNull(hint)
        assertEquals(ProviderType.M3U, hint.type)
        assertEquals("https://lists.example.test/subscription/live.m3u8", hint.playlistUrl)
    }

    @Test
    fun parsesSchemelessM3uPlaylistUrlEmbeddedInChatText() {
        val hint = ProviderUrlParser.parse("Playlist: lists.example.test/subscription/live.m3u8")

        requireNotNull(hint)
        assertEquals(ProviderType.M3U, hint.type)
        assertEquals("http://lists.example.test/subscription/live.m3u8", hint.playlistUrl)
    }

    @Test
    fun stopsEmbeddedPlaylistUrlBeforeAdjacentChatTimestamp() {
        val hint = ProviderUrlParser.parse(
            "Playlist: https://lists.example.test/subscription/live.m3u8[22:41, 21/06/2026] Demo User: extra",
        )

        requireNotNull(hint)
        assertEquals(ProviderType.M3U, hint.type)
        assertEquals("https://lists.example.test/subscription/live.m3u8", hint.playlistUrl)
    }

    @Test
    fun parsesXtreamLiveStreamUrlIntoServerAndCredentials() {
        val hint = ProviderUrlParser.parse("http://iptv.example.test/live/demo-user/demo-pass/123.ts")

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("http://iptv.example.test", hint.serverUrl)
        assertEquals("", hint.playlistUrl)
        assertEquals("demo-user", hint.username)
        assertEquals("demo-pass", hint.password)
        assertEquals("http://iptv.example.test/xmltv.php?username=demo-user&password=demo-pass", hint.epgUrl)
    }

    @Test
    fun parsesNestedXtreamStreamUrlWithEncodedCredentials() {
        val hint = ProviderUrlParser.parse("https://provider.example.test/panel/live/user%20one/pass%2Btwo/123.ts")

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("https://provider.example.test/panel", hint.serverUrl)
        assertEquals("", hint.playlistUrl)
        assertEquals("user one", hint.username)
        assertEquals("pass+two", hint.password)
        assertEquals(
            "https://provider.example.test/panel/xmltv.php?username=user+one&password=pass%2Btwo",
            hint.epgUrl,
        )
    }

    @Test
    fun preservesLiteralPlusSignsInXtreamPathCredentials() {
        val hint = ProviderUrlParser.parse("https://provider.example.test/panel/live/user+one/pass+two/123.ts")

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("https://provider.example.test/panel", hint.serverUrl)
        assertEquals("user+one", hint.username)
        assertEquals("pass+two", hint.password)
        assertEquals(
            "https://provider.example.test/panel/xmltv.php?username=user%2Bone&password=pass%2Btwo",
            hint.epgUrl,
        )
    }

    @Test
    fun parsesSchemelessXtreamMovieStreamUrlWithPort() {
        val hint = ProviderUrlParser.parse("iptv.example.test:8080/movie/demo/secret/77.mp4")

        requireNotNull(hint)
        assertEquals(ProviderType.XTREAM, hint.type)
        assertEquals("http://iptv.example.test:8080", hint.serverUrl)
        assertEquals("", hint.playlistUrl)
        assertEquals("demo", hint.username)
        assertEquals("secret", hint.password)
        assertEquals("http://iptv.example.test:8080/xmltv.php?username=demo&password=secret", hint.epgUrl)
    }

    @Test
    fun parsesPlainM3uPlaylistUrlWithoutScheme() {
        val hint = ProviderUrlParser.parse("lists.example.test/subscription/live.m3u8")

        requireNotNull(hint)
        assertEquals(ProviderType.M3U, hint.type)
        assertEquals("http://lists.example.test/subscription/live.m3u8", hint.playlistUrl)
    }

    @Test
    fun ignoresUnsupportedUriSchemes() {
        assertNull(ProviderUrlParser.parse("content://playlist/live.m3u8"))
        assertNull(ProviderUrlParser.parse("file:///sdcard/live.m3u8"))
    }

    @Test
    fun ignoresHttpUrlsWithoutProviderShape() {
        assertNull(ProviderUrlParser.parse("https://example.test/help"))
    }
}
