package dev.mohamed.openiptv.domain

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs real JNI on the device ABI; JVM-only tests cannot verify packaging or string marshalling. */
@RunWith(AndroidJUnit4::class)
class NativeTitleParserDifferentialTest {
    @Test
    fun batchedNativeParserMatchesCompleteKotlinOutput() {
        assertTrue("Native library must load on the tested ABI", NativeTitleParser.isAvailable)
        val titles = buildList {
            for (prefix in listOf("", "EN: 12. ", "AR | NF | FHD | SUBS - ", "VIP: ", "ᴴᴰ - ",
                "[FR] HARDSUBS - ", "Unknown - ", "US: ", "UAE: ", "D+ - ", "ſd - ")) {
                for (title in listOf("Title", "", "مسلسل تجريبي", "東京物語", "Café 🎬", "A - B", "İstanbul")) {
                    for (suffix in listOf("", " (2025) (US)", " (US) (2024)", " (1869)", " (2200)",
                        " (2201)", " (UAE)", " FHD HEVC", " (２０２５)", " ●")) add(prefix + title + suffix)
                }
            }
            for (space in listOf('\t', '\n', '\r', '\u00a0', '\u1680', '\u2003', '\u202f', '\u3000')) {
                add("${space}EN${space}-${space}Title${space}(2025)$space")
                add("VIP:${space}Title${space}HD")
            }
            add("Title\u0000Part")
            add("VIP: HD|sd - Example")
            add("HD|SD - Example")
            add("HD - 𝟙. Title")
            add("HD - 1𝟙. Title")
            add("EN: 𝟚) Film")
            add("HD - 🎬 Title")
            add("HD - \uD800Title")
            add("HD - \uDC00Title")
            add("\uD800")
            add("\uDC00")
            add("AR - " + "Long title ".repeat(1_000) + "(2025)")
        }
        val native = NativeTitleParser.parseBatchWithStatsRequired(titles)
        assertEquals(titles.size, native.presentations.size)
        titles.forEachIndexed { index, title ->
            assertEquals("index=$index title=$title", parseProviderTitle(title), native.presentations[index])
        }
        assertEquals(emptyList<MediaPresentation>(), NativeTitleParser.parseBatchRequired(emptyList()))
        assertEquals(titles.map(::parseProviderTitle), NativeTitleParser.parseBatchRequired(titles))
    }

    @Test
    fun cacheWithNativeBatchesPreservesStructuredMetadataAndInvalidation() {
        assertTrue(NativeTitleParser.isAvailable)
        val entries = List(90) { index ->
            MediaEntry(
                id = "fixture:$index", providerId = 1L, remoteId = "$index", type = ContentType.SERIES,
                name = "AR | NF | FHD | SUBS - Title $index (2025) (US)",
                metadata = when (index % 3) {
                    0 -> emptyMap()
                    1 -> mapOf("presentation:display_title" to "EN - Different $index (2024)",
                        "presentation:canonical_title" to "AR - Canonical $index (2023)",
                        "presentation:tags" to "LANGUAGE:FR,QUALITY:HD",
                        "subtitle:selectable" to "VERIFIED", "subtitle:languages" to "fr,en")
                    else -> mapOf("presentation:display_title" to "AR | NF | FHD | SUBS - Title $index (2025) (US)",
                        "presentation:subtitle_hint:burned_in" to "VERIFIED",
                        "presentation:subtitle_hint:languages" to "en",
                        "presentation:confidence" to "0.6")
                },
            )
        }
        val cache = MediaPresentationCache(parseBatch = NativeTitleParser::parseBatchRequired)
        assertEquals(entries.map { it.mediaPresentation() }, cache.presentations(entries))
        assertEquals(entries.map { it.mediaPresentation() }, cache.presentations(entries))
        val changed = entries.map { it.copy(name = "VIP: Updated ${it.remoteId} HD", year = 2022) }
        assertEquals(changed.map { it.mediaPresentation() }, cache.presentations(changed))
        cache.clear()
        assertEquals(entries.map { it.mediaPresentation() }, cache.presentations(entries))
    }
}
