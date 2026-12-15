package dev.mohamed.openiptv.core

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_SIZE_BYTES
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_VIDEO_HEIGHT
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_VIDEO_WIDTH
import dev.mohamed.openiptv.domain.technicalInfoCompactLabel
import java.io.StringReader
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M3uParserTest {
    @Test
    fun normalizesOnlyExplicitTechnicalAttributes() {
        val playlist = """
            #EXTM3U
            #EXTINF:3600 type="movie" video-width="1920" video-height="1080" file-size-bytes="1500000000" group-title="Movies",Ordinary feature
            https://stream.example/movie/one.mp4
            #EXTINF:3600 type="movie" file-size="900 MB" filesize="900000000" size="900000000" group-title="Movies",4K-looking title only
            https://stream.example/movie/two.mp4
        """.trimIndent()

        val result = M3uParser().parse(providerId = 7, reader = StringReader(playlist))
        val declared = result.media[0]

        assertEquals("1920", declared.metadata[MEDIA_TECHNICAL_VIDEO_WIDTH])
        assertEquals("1080", declared.metadata[MEDIA_TECHNICAL_VIDEO_HEIGHT])
        assertEquals("1500000000", declared.metadata[MEDIA_TECHNICAL_SIZE_BYTES])
        assertEquals("FHD · 1.5 GB", declared.technicalInfoCompactLabel())
        assertNull(result.media[1].technicalInfoCompactLabel())
    }

    @Test
    fun streamingParseEmitsCategoriesBeforeTheirMediaWithoutCollectingCatalogRows() {
        val playlist = """
            #EXTM3U url-tvg="https://example.com/guide.xml"
            #EXTINF:-1 tvg-id="one" group-title="News",One
            https://stream.example/live/one.ts
            #EXTINF:-1 tvg-id="two" group-title="News",Two
            https://stream.example/live/two.ts
            #EXTINF:3600 group-title="Movies",Movie
            https://stream.example/movie/three.mp4
        """.trimIndent()
        val knownCategories = mutableSetOf<Pair<ContentType, String>>()
        val emittedNames = mutableListOf<String>()

        val summary = M3uParser().parseStreaming(
            providerId = 7L,
            reader = StringReader(playlist),
            onCategory = { category -> knownCategories += category.type to category.remoteId },
            onMedia = { entry ->
                assertTrue(knownCategories.contains(entry.type to entry.categoryRemoteId))
                emittedNames += entry.name
            },
        )

        assertEquals(2, summary.categoryCount)
        assertEquals(3, summary.mediaCount)
        assertEquals("https://example.com/guide.xml", summary.epgUrl)
        assertEquals(listOf("One", "Two", "Movie"), emittedNames)
    }

    @Test
    fun streamingParseStopsCooperativelyBeforeEmittingMoreRows() {
        val playlist = """
            #EXTM3U
            #EXTINF:-1 group-title="News",One
            https://stream.example/live/one.ts
            #EXTINF:-1 group-title="News",Two
            https://stream.example/live/two.ts
        """.trimIndent()
        val emittedNames = mutableListOf<String>()
        var checks = 0

        val result = runCatching {
            M3uParser().parseStreaming(
                providerId = 7L,
                reader = StringReader(playlist),
                onCategory = { },
                onMedia = { emittedNames += it.name },
                checkCancelled = {
                    checks++
                    if (checks == 5) throw CancellationException("cancel test")
                },
            )
        }

        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(listOf("One"), emittedNames)
    }

    @Test
    fun playableEntryScanFindsFirstStreamWithoutFullCatalogParsing() {
        val playlist = """
            #EXTM3U url-tvg="https://example.com/guide.xml"
            #EXTINF:-1 tvg-name="News",News
            https:\/\/stream.example\/live\/news.ts?token=one\u0026format=ts
            #EXTINF:-1 tvg-name="Later",Later
            https://stream.example/live/later.ts
        """.trimIndent()

        assertTrue(M3uParser().hasPlayableEntry(StringReader(playlist)))
    }

    @Test
    fun playableEntryScanRejectsCommentOnlyPlaylist() {
        val playlist = """
            #EXTM3U url-tvg="https://example.com/guide.xml"
            #EXTINF:-1 tvg-name="Missing Url",Missing Url
            #EXTGRP:News
        """.trimIndent()

        assertFalse(M3uParser().hasPlayableEntry(StringReader(playlist)))
    }

    @Test
    fun preservesHeadersAndAvoidsDuplicateIdsForSharedTvgIds() {
        val playlist = """
            #EXTM3U url-tvg="https:\/\/example.com\/guide.xml.gz?token=one\u0026fmt=gz"
            #EXTINF:-1 tvg-id="bbc" tvg-name="BBC One" group-title="News" tvg-logo="https://example.com/logo.png",BBC One
            #EXTVLCOPT:http-user-agent=VLC UA
            #EXTVLCOPT:http-referrer=https:\/\/vlc.example\/
            #KODIPROP:inputstream.adaptive.stream_headers=Referer=https%3A%2F%2Fref.example%2F&X-Test=1&X-Escaped=https:\/\/escaped.example\/one
            #EXTHTTP:{"Origin":"https:\/\/origin.example","X-Json":"https:\/\/json.example\/one?token=1\u0026two=2"}
            https:\/\/cdn.example\/live1.ts?token=one\u0026format=ts|User-Agent=Pipe%20UA&Referer=https:\/\/pipe.example\/
            #EXTINF:-1 tvg-id="bbc" tvg-name="BBC One HD" group-title="News",BBC One HD
            https://cdn.example/live2.ts
        """.trimIndent()

        val result = M3uParser().parse(
            providerId = 7,
            reader = StringReader(playlist),
            defaultHeaders = mapOf("User-Agent" to "Default UA"),
        )

        assertEquals("https://example.com/guide.xml.gz?token=one&fmt=gz", result.epgUrl)
        assertEquals(2, result.media.size)
        assertNotEquals(result.media[0].id, result.media[1].id)
        assertEquals("bbc", result.media[0].epgChannelId)
        assertEquals("bbc", result.media[1].epgChannelId)
        assertEquals("https://cdn.example/live1.ts?token=one&format=ts", result.media[0].streamUrl)
        assertEquals("Pipe UA", result.media[0].headers["User-Agent"])
        assertEquals("https://pipe.example/", result.media[0].headers["Referer"])
        assertEquals("1", result.media[0].headers["X-Test"])
        assertEquals("https://origin.example", result.media[0].headers["Origin"])
        assertEquals("https://json.example/one?token=1&two=2", result.media[0].headers["X-Json"])
        assertEquals("https://escaped.example/one", result.media[0].headers["X-Escaped"])
        assertTrue(
            result.media[0].metadata[M3U_ENTRY_HEADER_KEYS_METADATA]
                .orEmpty()
                .split(',')
                .containsAll(listOf("User-Agent", "Referer", "Origin", "X-Json", "X-Test", "X-Escaped")),
        )
    }

    @Test
    fun resolvesArtworkUrlsFromPlaylistBase() {
        val playlist = """
            #EXTM3U
            #EXTINF:-1 tvg-name="Relative Logo" group-title="News" tvg-logo="art/relative.png",Relative Logo
            https://stream.example/live/1.ts
            #EXTINF:-1 tvg-name="Protocol Logo" group-title="News" tvg-logo="//cdn.example/logo.png",Protocol Logo
            https://stream.example/live/2.ts
            #EXTINF:-1 tvg-name="Root Logo" group-title="News" tvg-logo="/logos/root.png",Root Logo
            https://stream.example/live/3.ts
            #EXTINF:-1 tvg-name="Space Logo" group-title="News" tvg-logo="logos/channel logo.png",Space Logo
            https://stream.example/live/4.ts
            #EXTINF:-1 tvg-name="Escaped Logo" group-title="News" tvg-logo="https://cdn.example/logo.png?token=one&amp;size=small",Escaped Logo
            https://stream.example/live/5.ts
            #EXTINF:-1 tvg-name="Json Escaped Logo" group-title="News" tvg-logo="https:\/\/cdn.example\/escaped logo.png?token=one\u0026size=small",Json Escaped Logo
            https://stream.example/live/6.ts
        """.trimIndent()

        val result = M3uParser().parse(
            providerId = 7,
            reader = StringReader(playlist),
            baseUrl = "https://lists.example/subscriptions/main.m3u",
        )

        assertEquals("https://lists.example/subscriptions/art/relative.png", result.media[0].logoUrl)
        assertEquals("https://cdn.example/logo.png", result.media[1].logoUrl)
        assertEquals("https://lists.example/logos/root.png", result.media[2].logoUrl)
        assertEquals("https://lists.example/subscriptions/logos/channel%20logo.png", result.media[3].logoUrl)
        assertEquals("https://cdn.example/logo.png?token=one&size=small", result.media[4].logoUrl)
        assertEquals("https://cdn.example/escaped%20logo.png?token=one&size=small", result.media[5].logoUrl)
    }

    @Test
    fun resolvesRelativeStreamUrlsFromPlaylistBase() {
        val playlist = """
            #EXTM3U
            #EXTINF:-1 tvg-name="Relative Child" group-title="News",Relative Child
            channel/one.m3u8
            #EXTINF:-1 tvg-name="Root Child" group-title="News",Root Child
            /live/two.ts
            #EXTINF:-1 tvg-name="Protocol Child" group-title="News",Protocol Child
            //cdn.example/live/three.ts
        """.trimIndent()

        val result = M3uParser().parse(
            providerId = 7,
            reader = StringReader(playlist),
            baseUrl = "http://lists.example/subscriptions/main.m3u",
        )

        assertEquals("http://lists.example/subscriptions/channel/one.m3u8", result.media[0].streamUrl)
        assertEquals("http://lists.example/live/two.ts", result.media[1].streamUrl)
        assertEquals("http://cdn.example/live/three.ts", result.media[2].streamUrl)
    }

    @Test
    fun resolvesCommonAlternateArtworkAttributes() {
        val playlist = """
            #EXTM3U
            #EXTINF:-1 tvg-name="Logo Attr" group-title="News" logo="logos/logo-attr.png",Logo Attr
            https://stream.example/live/1.ts
            #EXTINF:-1 tvg-name="Icon Attr" group-title="News" icon="/icons/icon-attr.png",Icon Attr
            https://stream.example/live/2.ts
            #EXTINF:-1 tvg-name="Poster Attr" group-title="Movies" type="movie" poster="https://cdn.example/posters/poster-attr.jpg",Poster Attr
            https://stream.example/movie/3.mp4
            #EXTINF:-1 tvg-name="Preferred Tvg Logo" group-title="News" tvg-logo="logos/tvg-logo.png" logo="logos/ignored-logo.png",Preferred Tvg Logo
            https://stream.example/live/4.ts
        """.trimIndent()

        val result = M3uParser().parse(
            providerId = 7,
            reader = StringReader(playlist),
            baseUrl = "https://lists.example/subscriptions/main.m3u",
        )

        assertEquals("https://lists.example/subscriptions/logos/logo-attr.png", result.media[0].logoUrl)
        assertEquals("https://lists.example/icons/icon-attr.png", result.media[1].logoUrl)
        assertEquals("https://cdn.example/posters/poster-attr.jpg", result.media[2].logoUrl)
        assertEquals("https://lists.example/subscriptions/logos/tvg-logo.png", result.media[3].logoUrl)
    }

    @Test
    fun protocolRelativeArtworkInheritsPlaylistSchemeAndRelativeArtworkNeedsBase() {
        val playlist = """
            #EXTM3U
            #EXTINF:-1 tvg-name="Protocol Logo" group-title="News" tvg-logo="//cdn.example/logo.png",Protocol Logo
            https://stream.example/live/1.ts
            #EXTINF:-1 tvg-name="Relative Logo" group-title="News" tvg-logo="logos/channel.png",Relative Logo
            https://stream.example/live/2.ts
        """.trimIndent()

        val httpResult = M3uParser().parse(
            providerId = 7,
            reader = StringReader(playlist),
            baseUrl = "http://lists.example/subscriptions/main.m3u",
        )
        val noBaseResult = M3uParser().parse(
            providerId = 7,
            reader = StringReader(playlist),
            baseUrl = "",
        )

        assertEquals("http://cdn.example/logo.png", httpResult.media[0].logoUrl)
        assertEquals("http://lists.example/subscriptions/logos/channel.png", httpResult.media[1].logoUrl)
        assertEquals("https://cdn.example/logo.png", noBaseResult.media[0].logoUrl)
        assertEquals("", noBaseResult.media[1].logoUrl)
    }

    @Test
    fun decodesEscapedDisplayMetadata() {
        val playlist = """
            #EXTM3U
            #EXTINF:-1 tvg-name="Rock &amp; Roll \u0026 News" group-title="Kids &amp; Family" tvg-genre="Music &amp; News",Ignored
            https://stream.example/live/1.ts
            #EXTINF:-1 group-title="Movies \u0026 Shows",Tom &amp; Jerry
            https://stream.example/movie/2.mp4
            #EXTINF:-1 tvg-name="Group Override",
            #EXTGRP:Sports &amp; Events
            https://stream.example/live/3.ts
        """.trimIndent()

        val result = M3uParser().parse(
            providerId = 7,
            reader = StringReader(playlist),
        )

        assertEquals("Rock & Roll & News", result.media[0].name)
        assertEquals("Music & News", result.media[0].genre)
        assertEquals("Rock & Roll & News", result.media[0].epgChannelId)
        assertEquals("Kids & Family", result.categories[0].name)
        assertEquals("Tom & Jerry", result.media[1].name)
        assertEquals(ContentType.MOVIE, result.media[1].type)
        assertEquals("Movies & Shows", result.categories[1].name)
        assertEquals("Sports & Events", result.categories[2].name)
    }

    @Test
    fun infersMovieAndSeriesFromStreamPathBeforeMixedGroupLabels() {
        val playlist = """
            #EXTM3U
            #EXTINF:-1 group-title="Movies & Shows",Movie Path Wins
            https://provider.example/movie/user/pass/77.mp4
            #EXTINF:-1 group-title="Movies & Shows",Series Path Wins
            https://provider.example/series/user/pass/88.mp4
            #EXTINF:3600 group-title="Movies & Shows",Duration Movie Fallback
            https://provider.example/play/99
            #EXTINF:-1 type="movie" group-title="Series",Explicit Type Wins
            https://provider.example/series/user/pass/100.mp4
        """.trimIndent()

        val result = M3uParser().parse(
            providerId = 7,
            reader = StringReader(playlist),
        )

        assertEquals(ContentType.MOVIE, result.media[0].type)
        assertEquals(ContentType.SERIES, result.media[1].type)
        assertEquals("true", result.media[1].metadata[M3U_DIRECT_PLAYBACK_METADATA])
        assertEquals(ContentType.MOVIE, result.media[2].type)
        assertEquals(ContentType.MOVIE, result.media[3].type)
    }

    @Test
    fun infersOpaqueVodInMixedGroupsFromProgressiveHints() {
        val playlist = """
            #EXTM3U
            #EXTINF:-1 group-title="Movies & Shows",Progressive Movie
            https://cdn.example/play/77.mp4
            #EXTINF:-1 group-title="Movies & Shows",Query Movie
            https://cdn.example/play/88?container_extension=mp4
            #EXTINF:-1 tvg-type="movie" group-title="Series",Attribute Movie
            https://cdn.example/play/99
            #EXTINF:-1 stream-type="series" group-title="Movies",Attribute Series
            https://cdn.example/play/100
            #EXTINF:-1 group-title="Movies & Shows",Opaque Live Fallback
            https://cdn.example/play/101
        """.trimIndent()

        val result = M3uParser().parse(
            providerId = 7,
            reader = StringReader(playlist),
        )

        assertEquals(ContentType.MOVIE, result.media[0].type)
        assertEquals(ContentType.MOVIE, result.media[1].type)
        assertEquals(ContentType.MOVIE, result.media[2].type)
        assertEquals(ContentType.SERIES, result.media[3].type)
        assertEquals(ContentType.LIVE, result.media[4].type)
    }

    @Test
    fun decodesEscapedQuoteDelimitersBeforeParsingAttributesAndHttpHeaders() {
        val playlist = """
            #EXTM3U
            #EXTINF:-1 tvg-name=\"Rock &amp; Roll\" group-title=\"Kids \u0026 Family\" tvg-genre=\"Music &amp; News\",Ignored
            #EXTHTTP:{\"User-Agent\":\"Json UA\",\"Referer\":\"https:\/\/json.example\/ref\"}
            https://stream.example/live/1.ts
        """.trimIndent()

        val result = M3uParser().parse(
            providerId = 7,
            reader = StringReader(playlist),
        )

        assertEquals("Rock & Roll", result.media[0].name)
        assertEquals("Music & News", result.media[0].genre)
        assertEquals("Kids & Family", result.categories[0].name)
        assertEquals("Json UA", result.media[0].headers["User-Agent"])
        assertEquals("https://json.example/ref", result.media[0].headers["Referer"])
    }
}
