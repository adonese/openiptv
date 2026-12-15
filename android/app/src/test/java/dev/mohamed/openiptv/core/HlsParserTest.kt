package dev.mohamed.openiptv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class HlsParserTest {
    @Test
    fun parsesByteRangesAndInitMapRanges() {
        val playlist = """
            #EXTM3U
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-TARGETDURATION:4
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="720@0"
            #EXTINF:4,
            #EXT-X-BYTERANGE:1000@720
            media.m4s
            #EXTINF:4,
            #EXT-X-BYTERANGE:1000
            media.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = HlsParser().parse(playlist, "https://example.com/live/index.m3u8")

        assertEquals(42L, result.mediaSequence)
        assertEquals(2, result.segments.size)
        assertEquals("https://example.com/live/init.mp4", result.segments[0].initMap?.uri)
        assertEquals(HlsParser.ByteRange(offset = 0, length = 720), result.segments[0].initMap?.byteRange)
        assertEquals(HlsParser.ByteRange(offset = 720, length = 1000), result.segments[0].byteRange)
        assertEquals(HlsParser.ByteRange(offset = 1720, length = 1000), result.segments[1].byteRange)
        assertEquals(true, result.ended)
    }

    @Test
    fun aesKeyWithoutUriIsPreservedButNotResolvedToPlaylist() {
        val playlist = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128
            #EXTINF:4,
            media.ts
        """.trimIndent()

        val result = HlsParser().parse(playlist, "https://example.com/live/index.m3u8")

        assertEquals("AES-128", result.segments.single().key?.method)
        assertEquals("", result.segments.single().key?.uri)
    }

    @Test
    fun byteRangeWithoutPriorRangeOnSameResourceFails() {
        val playlist = """
            #EXTM3U
            #EXTINF:4,
            #EXT-X-BYTERANGE:1000
            media.m4s
        """.trimIndent()

        val error = assertThrows(IllegalArgumentException::class.java) {
            HlsParser().parse(playlist, "https://example.com/live/index.m3u8")
        }

        assertEquals(true, error.message?.contains("omits an offset") == true)
    }

    @Test
    fun malformedExplicitByteRangesCannotTurnIntoWholeResourcesOrInferredOffsets() {
        for (raw in listOf("", "0@0", "-4@0", "+4@0", "4@-1", "4@bad", "4@", "4@@0", "bad@0", "4 @0")) {
            val playlist = """
                #EXTM3U
                #EXTINF:4,
                #EXT-X-BYTERANGE:4@0
                media.ts
                #EXTINF:4,
                #EXT-X-BYTERANGE:$raw
                media.ts
            """.trimIndent()

            assertThrows("Invalid range must fail: $raw", IllegalArgumentException::class.java) {
                HlsParser().parse(playlist, "https://example.com/live/index.m3u8")
            }
        }
    }

    @Test
    fun overflowingByteRangeDoesNotWrapTheNextOffset() {
        for (raw in listOf("2@9223372036854775806", "9223372036854775808@0", "1@9223372036854775807")) {
            assertThrows(IllegalArgumentException::class.java) {
                HlsParser().parse(
                    "#EXTM3U\n#EXTINF:4,\n#EXT-X-BYTERANGE:$raw\nmedia.ts",
                    "https://example.com/live/index.m3u8",
                )
            }
        }
        assertEquals(Long.MAX_VALUE, HlsParser.ByteRange(1L, Long.MAX_VALUE - 1L).endExclusive)
    }

    @Test
    fun implicitOffsetCannotReferBackPastANonRangedMediaSegment() {
        for (interveningUri in listOf("media.ts", "other.ts")) {
            assertThrows(IllegalArgumentException::class.java) {
                HlsParser().parse(
                    """
                        #EXTM3U
                        #EXTINF:4,
                        #EXT-X-BYTERANGE:4@0
                        media.ts
                        #EXTINF:4,
                        $interveningUri
                        #EXTINF:4,
                        #EXT-X-BYTERANGE:4
                        media.ts
                    """.trimIndent(),
                    "https://example.com/live/index.m3u8",
                )
            }
        }
    }

    @Test
    fun malformedMapRangeFailsButAnAbsentMapRangeMeansTheEntireResource() {
        for (raw in listOf("", "0@0", "4@-1", "4@oops", "9223372036854775807@1")) {
            assertThrows(IllegalArgumentException::class.java) {
                HlsParser().parse(
                    "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"$raw\"\n#EXTINF:4,\nmedia.m4s",
                    "https://example.com/live/index.m3u8",
                )
            }
        }
        val playlist = HlsParser().parse(
            "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\nmedia.m4s",
            "https://example.com/live/index.m3u8",
        )
        assertEquals(null, playlist.segments.single().initMap?.byteRange)
    }

    @Test
    fun byteRangeErrorsDoNotIncludeCredentialBearingResourceUris() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            HlsParser().parse(
                "#EXTM3U\n#EXTINF:4,\n#EXT-X-BYTERANGE:4\nhttps://example.com/live/user/secret/file.ts?token=private",
                "https://example.com/live/index.m3u8",
            )
        }
        assertEquals("HLS byte range omits an offset without a previous range on the same resource", error.message)
    }

    @Test
    fun initMapCarriesActiveAesKeyAndPlaylistFlags() {
        val playlist = """
            #EXTM3U
            #EXT-X-MEDIA-SEQUENCE:7
            #EXT-X-DISCONTINUITY-SEQUENCE:3
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x00000000000000000000000000000007
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="128@0"
            #EXT-X-DISCONTINUITY
            #EXT-X-SKIP:SKIPPED-SEGMENTS=2
            #EXT-X-PART:DURATION=0.333,URI="part.m4s"
            #EXTINF:4,
            media.m4s
        """.trimIndent()

        val result = HlsParser().parse(playlist, "https://example.com/live/index.m3u8")

        assertEquals("https://example.com/live/key.bin", result.segments.single().initMap?.key?.uri)
        assertEquals(7L, result.segments.single().mediaSequence)
        assertEquals(4L, result.segments.single().discontinuitySequence)
        assertEquals(true, result.segments.single().startsAfterDiscontinuity)
        assertEquals(true, result.hasDeltaUpdates)
        assertEquals(true, result.hasLowLatencyTags)
        assertEquals(true, result.hasDiscontinuities)
    }

    @Test
    fun flagsOnlyAudioRenditionsWithTheirOwnUri() {
        val external = HlsParser().parse(
            "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"audio.m3u8\"",
            "https://example.com/master.m3u8",
        )
        val muxed = HlsParser().parse(
            "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\"",
            "https://example.com/master.m3u8",
        )

        assertEquals(true, external.hasExternalAudioRenditions)
        assertEquals(false, muxed.hasExternalAudioRenditions)
    }
}
