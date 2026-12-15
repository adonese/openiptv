package dev.mohamed.openiptv.domain

import java.util.Locale

/** A measured candidate, deliberately separate from the production Kotlin parser. */
internal object NativeTitleParser {
    val isAvailable: Boolean by lazy {
        try {
            System.loadLibrary("openiptv_titles")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun parseBatch(titles: List<String>): List<MediaPresentation> =
        if (isAvailable) parseBatchRequired(titles) else titles.map(::parseProviderTitle)

    fun parseBatchRequired(titles: List<String>): List<MediaPresentation> =
        parseBatchWithStatsRequired(titles).presentations

    /** Reports oracle fallbacks so a benchmark cannot silently claim unsupported work as native. */
    fun parseBatchWithStatsRequired(titles: List<String>): NativeTitleParseBatch {
        check(isAvailable) { "The native provider-title parser is unavailable on this runtime" }
        val result = ArrayList<MediaPresentation>(titles.size)
        var fallbacks = 0
        var start = 0
        while (start < titles.size) {
            val count = minOf(MAX_BATCH_SIZE, titles.size - start)
            val input = Array(count) { titles[start + it] }
            val fields = nativeParseBatch(input, recognizedCountries)
            check(fields.size == count * FIELDS_PER_TITLE) { "Invalid native title response size" }
            for (index in input.indices) {
                val offset = index * FIELDS_PER_TITLE
                val display = fields[offset]
                if (display == null) {
                    fallbacks++
                    result.add(parseProviderTitle(input[index]))
                } else {
                    result.add(materialize(input[index], display, fields, offset))
                }
            }
            start += count
        }
        return NativeTitleParseBatch(result, fallbacks)
    }

    private fun materialize(
        raw: String,
        display: String,
        fields: Array<String?>,
        offset: Int,
    ): MediaPresentation {
        val encodedTags = checkNotNull(fields[offset + 4]) { "Missing native title tags" }
        val tags = if (encodedTags.isEmpty()) emptyList() else buildList {
            var start = 0
            while (start < encodedTags.length) {
                val end = encodedTags.indexOf('|', start).let { if (it < 0) encodedTags.length else it }
                val kind = when (encodedTags[start]) {
                    '0' -> ProviderTitleTagKind.LANGUAGE
                    '1' -> ProviderTitleTagKind.QUALITY
                    '2' -> ProviderTitleTagKind.SERVICE
                    '3' -> ProviderTitleTagKind.SUBTITLE
                    '4' -> ProviderTitleTagKind.SOURCE
                    else -> error("Invalid native title tag kind")
                }
                check(end > start + 1) { "Empty native title tag" }
                add(ProviderTitleTag(encodedTags.substring(start + 1, end), kind))
                start = end + 1
            }
        }
        val languages = tags.filter { it.kind == ProviderTitleTagKind.LANGUAGE }
        val subtitleTokens = tags.filter { it.kind == ProviderTitleTagKind.SUBTITLE }
        val burnedIn = if (
            languages.isNotEmpty() && subtitleTokens.any {
                it.value == "SUBS" || it.value == "HARDSUB" || it.value == "HARDSUBS"
            }
        ) {
            listOf(
                MediaSubtitleCapability(
                    kind = MediaSubtitleCapabilityKind.BURNED_IN,
                    certainty = MediaSubtitleCapabilityCertainty.LIKELY,
                    languages = languages.map { it.value.lowercase(Locale.ROOT) }.distinct(),
                    confidence = if (subtitleTokens.any { it.value.startsWith("HARDSUB") }) 0.9 else 0.8,
                    provenance = "provider_title",
                ),
            )
        } else emptyList()
        return MediaPresentation(
            rawTitle = raw,
            displayTitle = display,
            canonicalTitle = display,
            prefix = fields[offset + 1],
            year = fields[offset + 2]?.toInt(),
            countryCode = fields[offset + 3],
            tags = tags,
            subtitleCapabilities = burnedIn,
            confidence = fields[offset + 5]?.toDouble(),
        )
    }

    // Null display marks a conservative Kotlin fallback. All other rows contain six fields:
    // display, nullable prefix, nullable year, nullable country, packed tags, nullable confidence.
    private external fun nativeParseBatch(titles: Array<String>, countries: String): Array<String?>

    // Use the runtime's ISO set, exactly as the Kotlin oracle does, rather than duplicating it in C++.
    private val recognizedCountries: String by lazy {
        (Locale.getISOCountries().toSet() + setOf("UK", "UAE", "QC"))
            .joinToString(separator = "|", prefix = "|", postfix = "|")
    }

    private const val MAX_BATCH_SIZE = 256
    private const val FIELDS_PER_TITLE = 6
}

internal data class NativeTitleParseBatch(
    val presentations: List<MediaPresentation>,
    val kotlinFallbackCount: Int,
)
