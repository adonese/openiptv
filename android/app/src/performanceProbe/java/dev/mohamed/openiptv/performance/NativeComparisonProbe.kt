package dev.mohamed.openiptv.performance

import android.os.Debug
import android.os.SystemClock
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaPresentationCache
import dev.mohamed.openiptv.domain.NativeTitleParser
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.parseProviderTitle
import dev.mohamed.openiptv.ui.tvBrowseMediaItem
import org.json.JSONArray
import org.json.JSONObject

/** Same-process comparison with the 4be867c baseline preserved in this source set. */
internal class NativeComparisonProbe(
    private val warmups: Int,
    private val iterations: Int,
    private val casePrefix: String,
) {
    fun verifyParserParity(): JSONObject {
        check(NativeTitleParser.isAvailable) { "Required JNI title parser did not load" }
        val titles = titleParityCorpus()
        val expected = titles.map(::parseProviderTitle)
        val actual = NativeTitleParser.parseBatchWithStatsRequired(titles)
        verifyEqual("native title corpus", expected, actual.presentations)
        check(NativeTitleParser.parseBatchRequired(emptyList()).isEmpty())
        val presentationRows = verifyPresentationParity()
        return JSONObject().apply {
            put("native_available", true)
            put("title_corpus_rows", titles.size)
            put("kotlin_fallback_rows", actual.kotlinFallbackCount)
            put("structured_presentation_and_card_parity_rows", presentationRows)
            put("comparison", "complete MediaPresentation equality, including raw title, tags, hints and provenance")
        }
    }

    private fun verifyPresentationParity(): Int {
        val names = listOf("AR | NF | FHD | SUBS - Title (2025) (US)", "VIP: Title HD",
            "Title (2024) (2025)", "US: 1. Title", "", "  ", "Title", "ᴴᴰ - Title (2026) ●",
            "مسلسل تجريبي (2025)", "EN - HD - Title (US)")
        val metadata = listOf(emptyMap(),
            mapOf("presentation:display_title" to "EN - Different (2024)",
                "presentation:canonical_title" to "AR - Canonical (2023)"),
            mapOf("display_title" to "Title (2024) (2025)", "presentation:year" to "1869",
                "presentation:confidence" to "NaN", "presentation:country" to "XX"),
            mapOf("presentation:tags" to "LANGUAGE:FR,QUALITY:HD,EN,NF,NF",
                "presentation:prefix" to "Backend", "presentation:provenance" to "server",
                "presentation:parser_version" to "server-v2"),
            mapOf("subtitle:selectable" to "VERIFIED", "subtitle:external" to "VERIFIED",
                "subtitle:languages" to "fr,EN,en-US", "subtitle:verification_scope" to "OBSERVED_EPISODE"),
            mapOf("presentation:subtitle_hint:burned_in" to "VERIFIED",
                "presentation:subtitle_hint:confidence" to "0.5"),
            mapOf("presentation.display_title" to "Alias", "presentation.canonical_title" to "",
                "presentation.subtitle_hint.burned_in" to "LIKELY",
                "presentation.subtitle_hint.languages" to "invalid,EN,en_us"),
        )
        val entries = names.flatMap { name -> metadata.map { name to it } }
            .mapIndexed { index, (name, values) ->
                MediaEntry(id = "parity:$index", providerId = 1, remoteId = "$index",
                    type = ContentType.entries[index % ContentType.entries.size],
                    name = name, metadata = values,
                    year = listOf(null, 2022, 2201)[index % 3], releaseDate = "2001-01-01",
                    genre = if (index % 4 == 0) "" else "Drama", rating = 8.2, durationMs = 3_600_000,
                    hasCatchup = index % 2 == 0, catchupDays = 3,
                    userHidden = index % 7 == 0, resumePositionMs = if (index % 5 == 0) 120_000 else 0)
            }
        val programs = listOf(Program("program", 1, "channel", "Current", startAt = FIXTURE_TIME_MS - 1000,
            endAt = FIXTURE_TIME_MS + 1000), Program("next", 1, "channel", "Next",
            startAt = FIXTURE_TIME_MS + 1000, endAt = FIXTURE_TIME_MS + 2000))
        for (variant in listOf(Variant.KOTLIN, Variant.JNI)) {
            val cache = checkNotNull(cache(variant))
            for ((round, batch) in listOf(entries, entries.map { it.copy(favorite = true) },
                entries.map { it.copy(name = "VIP: Updated HD", metadata = it.metadata + ("presentation:year" to "2020")) })
                .withIndex()) {
                val actual = cache.presentations(batch)
                verifyEqual("${variant.label} presentation parity round $round",
                    batch.map { it.baselineMediaPresentation() }, actual)
                for (guide in listOf(emptyList(), programs)) {
                    verifyEqual("${variant.label} card parity round $round",
                        batch.map { baselineTvBrowseMediaItem("series", "parity", it, guide, FIXTURE_TIME_MS) },
                        batch.mapIndexed { index, entry -> tvBrowseMediaItem("series", "parity", entry, guide,
                            FIXTURE_TIME_MS, presentation = actual[index]) })
                }
            }
        }
        return entries.size
    }

    fun run(onStatus: (String) -> Unit, onResult: (JSONObject) -> Unit) {
        for (size in listOf(60, 500, 5_000)) {
            for (structured in listOf(false, true)) {
                val entries = metadataFixture(size, structured)
                val source = if (structured) "structured" else "raw"
                val rawNative = NativeTitleParser.parseBatchWithStatsRequired(entries.map { it.name })
                // Baseline results are materialized once for full-field equality checks outside timing.
                val expectedPresentation = entries.map { it.baselineMediaPresentation() }
                val expectedCards = entries.map {
                    baselineTvBrowseMediaItem("series", "synthetic", it, emptyList(), FIXTURE_TIME_MS)
                }
                for (cards in listOf(false, true)) {
                    val workload = if (cards) "tv_cards" else "presentation"
                    val expected: List<*> = if (cards) expectedCards else expectedPresentation
                    for (warm in listOf(false, true)) {
                        val state = if (warm) "warm" else "cold"
                        val group = "comparison.$workload.$source.$size.$state"
                        val variants = Variant.entries.filter { "$group.${it.label}".startsWith(casePrefix) }
                        if (variants.isEmpty()) continue
                        onStatus(group)
                        val caches = variants.associateWith { variant -> cache(variant) }
                        if (warm) caches.values.filterNotNull().forEach { it.presentations(entries) }
                        val samples = variants.associateWith { mutableListOf<JSONObject>() }
                        // Rotate order both during warmup and sampling to reduce fixed-order bias.
                        repeat(warmups) { round ->
                            rotated(variants, round).forEach { variant ->
                                val result = batch(entries, variant, cards, if (warm) caches[variant] else null)
                                verifyEqual("$group.${variant.label}", expected, result)
                            }
                        }
                        repeat(iterations) { round ->
                            rotated(variants, round).forEachIndexed { position, variant ->
                                // GC is equally outside every variant's timing; workload GC remains included.
                                Runtime.getRuntime().gc()
                                val before = counters()
                                val cpuStart = Debug.threadCpuTimeNanos()
                                val elapsedStart = SystemClock.elapsedRealtimeNanos()
                                val result = batch(entries, variant, cards, if (warm) caches[variant] else null)
                                outputSink = result
                                val elapsed = SystemClock.elapsedRealtimeNanos() - elapsedStart
                                val cpu = Debug.threadCpuTimeNanos() - cpuStart
                                val after = counters()
                                verifyEqual("$group.${variant.label}", expected, result)
                                samples.getValue(variant).add(JSONObject().apply {
                                    put("round", round)
                                    put("position_in_round", position)
                                    put("elapsed_ns", elapsed)
                                    put("thread_cpu_ns", cpu)
                                    put("rows", result.size)
                                    put("checksum", result.hashCode())
                                    COUNTERS.forEach { key ->
                                        put(key, before[key]?.let { start -> after[key]?.minus(start) } ?: JSONObject.NULL)
                                    }
                                })
                            }
                        }
                        variants.forEach { variant ->
                            val measured = samples.getValue(variant)
                            onResult(JSONObject().apply {
                                put("case", "$group.${variant.label}")
                                put("variant", variant.label)
                                put("cache_state", state)
                                put("input_rows", size)
                                put("expected_output_rows", size)
                                put("raw_title_kotlin_fallback_rows", rawNative.kotlinFallbackCount)
                                put("description", if (warm) {
                                    "Unchanged refresh: optimized caches primed outside timing; baseline recomputes; complete retained output batch"
                                } else {
                                    "Cold catalog batch: optimized cache construction, parsing, metadata merge and full retained output included"
                                })
                                put("validation", "all output fields equal frozen 4be867c baseline after every warmup and sample; comparison/checksum outside timing")
                                put("samples", JSONArray(measured))
                                put("elapsed_ms", summarize(measured.map { it.getLong("elapsed_ns") }))
                                put("thread_cpu_ms", summarize(measured.map { it.getLong("thread_cpu_ns") }))
                            })
                        }
                    }
                }
            }
        }
    }

    private fun cache(variant: Variant): MediaPresentationCache? = when (variant) {
        Variant.BASELINE -> null
        Variant.KOTLIN -> MediaPresentationCache()
        Variant.JNI -> MediaPresentationCache(parseBatch = NativeTitleParser::parseBatchRequired)
    }

    private fun batch(
        entries: List<MediaEntry>,
        variant: Variant,
        cards: Boolean,
        warmCache: MediaPresentationCache?,
    ): List<*> {
        if (variant == Variant.BASELINE) {
            return if (cards) entries.map {
                baselineTvBrowseMediaItem("series", "synthetic", it, emptyList(), FIXTURE_TIME_MS)
            } else entries.map { it.baselineMediaPresentation() }
        }
        val presentations = (warmCache ?: checkNotNull(cache(variant))).presentations(entries)
        return if (cards) entries.mapIndexed { index, entry ->
            tvBrowseMediaItem("series", "synthetic", entry, emptyList(), FIXTURE_TIME_MS,
                presentation = presentations[index])
        } else presentations
    }

    private fun verifyEqual(label: String, expected: List<*>, actual: List<*>) {
        check(expected.size == actual.size) { "$label: expected ${expected.size} rows, got ${actual.size}" }
        expected.indices.forEach { index ->
            check(expected[index] == actual[index]) {
                "$label at $index: expected=${expected[index]}, actual=${actual[index]}"
            }
        }
    }

    private fun <T> rotated(values: List<T>, round: Int): List<T> =
        values.indices.map { values[(it + round) % values.size] }

    private fun counters(): Map<String, Long?> = COUNTERS.associateWith { key ->
        runCatching { Debug.getRuntimeStat(key)?.toLongOrNull() }.getOrNull()
    }

    private fun summarize(values: List<Long>): JSONObject {
        val sorted = values.sorted()
        return JSONObject().apply {
            put("min", sorted.first() / 1_000_000.0)
            put("median", sorted[sorted.size / 2] / 1_000_000.0)
            put("p90", sorted[kotlin.math.ceil(sorted.size * 0.9).toInt() - 1] / 1_000_000.0)
            put("max", sorted.last() / 1_000_000.0)
        }
    }

    private enum class Variant(val label: String) { BASELINE("baseline"), KOTLIN("kotlin"), JNI("jni") }

    private companion object {
        const val FIXTURE_TIME_MS = 1_790_380_800_000L
        val COUNTERS = listOf("art.gc.bytes-allocated", "art.gc.gc-count", "art.gc.gc-time",
            "art.gc.blocking-gc-count", "art.gc.blocking-gc-time")
        @Volatile var outputSink: Any? = null
    }
}

/** Identical workload values to the 4be867c metadata fixture. */
private fun metadataFixture(size: Int, structured: Boolean): List<MediaEntry> = List(size) { index ->
    val title = "Synthetic Title $index"
    val decorated = when (index % 6) {
        0 -> "AR | NF | FHD | SUBS - $title (2025) (US)"
        1 -> "VIP: $title HD"
        2 -> "EN: ${index % 100}. $title 2160P (2024) (UK)"
        3 -> "ᴴᴰ - $title (2026) ●"
        4 -> "مسلسل تجريبي $index (2025)"
        else -> title
    }
    MediaEntry(
        id = "synthetic:$index", providerId = 1L, remoteId = "$index",
        type = if (index % 3 == 0) ContentType.LIVE else ContentType.SERIES,
        name = decorated, genre = "Drama, Mystery", rating = 8.2,
        metadata = if (structured) mapOf(
            "presentation:display_title" to title,
            "presentation:canonical_title" to title,
            "presentation:tags" to "LANGUAGE:EN,QUALITY:FHD,SERVICE:NF",
            "presentation:year" to "2025", "presentation:country" to "US",
            "presentation:confidence" to "0.99", "presentation:provenance" to "synthetic_backend",
            "presentation:parser_version" to "synthetic-v1",
        ) else emptyMap(),
    )
}

/** Deliberately includes cases requiring the conservative Kotlin fallback. */
private fun titleParityCorpus(): List<String> = buildList {
    val prefixes = listOf("", "AR | NF | FHD | SUBS - ", "EN: 001. ", "VIP: ", "vip:",
        "ᴴᴰ - ", "Unknown - ", "[FR] / HARDSUBS - ", "US: ", "UAE: ", "AR AR SUBS - ",
        "WEB-DL - ", "D+ - ", "NF: ", "EN:\t", "NF\u00a0HD - ", "nf - ", "ſd - ")
    val bodies = listOf("Title", "", " ", "مسلسل تجريبي", "東京物語", "Café 🎬", "A - B",
        "12. The Title", "VIP: Another", "Title\u0000Part", "A\u2003B", "A\nB", "İstanbul",
        "ᴬᴮᶜᴰᴱᶠᴳᴴᴵᴶᴷᴸᴹᴺᴼᴾᴿᵀᵁⱽᵂ ⁰¹²³⁴⁵⁶⁷⁸⁹")
    val endings = listOf("", " (2025)", " (US)", " (1870) (UAE)", " (1869) (XX)", " (2200)",
        " (2201)", " (US) (2024)", " (2024) (2025)", " FHD HEVC", " (2025) ●",
        " (２０２５)", "\u00a0", " ◉ ●")
    for (prefix in prefixes) for (body in bodies) for (ending in endings) add(prefix + body + ending)
    // Char trimming and regex whitespace use different Unicode semantics; exercise both.
    val whitespace = listOf('\u0009', '\u000a', '\u000b', '\u000c', '\u000d', '\u001c', '\u0020',
        '\u0085', '\u00a0', '\u1680', '\u180e', '\u2000', '\u2003', '\u2007', '\u2028', '\u2029',
        '\u202f', '\u205f', '\u3000')
    for (space in whitespace) {
        add("${space}EN${space}-${space}Title${space}(2025)${space}(US)$space")
        add("VIP:${space}Title${space}HD")
        add("${space}Title$space")
    }
    add("VIP: HD|sd - Example")
    add("HD|SD - Example")
    add("HD - 𝟙. Title")
    add("HD - 1𝟙. Title")
    add("EN: 𝟚) Film")
    add("HD - 🎬 Title")
    add("HD - \uD800Title")
    add("HD - \uDC00Title")
    add("\uD800") // Preserve malformed UTF-16 as Java strings do.
    add("\uDC00")
    add("AR - " + "Long title ".repeat(1_000) + "(2025)")
}
