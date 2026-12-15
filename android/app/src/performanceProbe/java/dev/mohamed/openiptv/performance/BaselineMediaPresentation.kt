package dev.mohamed.openiptv.performance

import dev.mohamed.openiptv.domain.*
import java.util.Locale

/**
 * Frozen 4be867c presentation merge for same-APK comparisons; parser oracle is unchanged.
 *
 * Derives a stable, user-facing title while keeping [MediaEntry.name] untouched. Server-provided
 * presentation data wins when present; older servers and direct providers use the same conservative
 * local parser.
 */
internal fun MediaEntry.baselineMediaPresentation(): MediaPresentation {
    val parsed = parseProviderTitle(name)
    val backendDisplay = metadata.presentationValue(
        MEDIA_PRESENTATION_DISPLAY_TITLE,
        "presentation.display_title",
        "display_title",
    ).takeUnless { display ->
        display.equals(name.trim(), ignoreCase = true) &&
            !parsed.displayTitle.equals(name.trim(), ignoreCase = true)
    }.orEmpty()
    val backendCanonical = metadata.presentationValue(
        MEDIA_PRESENTATION_CANONICAL_TITLE,
        "presentation.canonical_title",
        "canonical_title",
    ).takeUnless { canonical ->
        canonical.equals(name.trim(), ignoreCase = true) &&
            !parsed.canonicalTitle.equals(name.trim(), ignoreCase = true)
    }.orEmpty()
    val backendTags = metadata.presentationValue(MEDIA_PRESENTATION_TAGS, "presentation.tags")
        .splitPresentationList()
        .flatMap(::parseStructuredTags)
    val backendYear = metadata.presentationValue(MEDIA_PRESENTATION_YEAR, "presentation.year")
        .toIntOrNull()
        ?.takeIf(::isPlausibleTitleYear)
    val backendCountry = metadata.presentationValue(MEDIA_PRESENTATION_COUNTRY, "presentation.country")
        .normalizedCountryCodeOrNull()
    val backendConfidence = metadata.presentationValue(MEDIA_PRESENTATION_CONFIDENCE, "presentation.confidence")
        .toDoubleOrNull()
        ?.takeIf { it in 0.0..1.0 }
    val backendProvenance = metadata.presentationValue(MEDIA_PRESENTATION_PROVENANCE, "presentation.provenance")
    val backendParserVersion = metadata.presentationValue(MEDIA_PRESENTATION_PARSER_VERSION, "presentation.parser_version")
    val backendSubtitleHint = backendBurnedInSubtitleHint()
    val verifiedCapabilities = verifiedSubtitleCapabilities()
    val localBurnedInHint = parsed.subtitleCapabilities.firstOrNull {
        it.kind == MediaSubtitleCapabilityKind.BURNED_IN
    }
    val effectiveBurnedInHint = backendSubtitleHint?.let { hint ->
        hint.copy(languages = hint.languages.ifEmpty { localBurnedInHint?.languages.orEmpty() })
    } ?: localBurnedInHint
    val resolvedDisplayTitle = backendDisplay.ifBlank { backendCanonical }.ifBlank { parsed.displayTitle }
    val resolvedCanonicalTitle = backendCanonical.ifBlank { backendDisplay }.ifBlank { parsed.canonicalTitle }

    return parsed.copy(
        // A server value may still be the raw provider label. Run the same conservative parser
        // once more so a structured response can never reintroduce a prefix/year/country string
        // that the local presentation had already cleaned.
        displayTitle = parseProviderTitle(resolvedDisplayTitle).displayTitle,
        canonicalTitle = parseProviderTitle(resolvedCanonicalTitle).canonicalTitle,
        prefix = metadata.presentationValue(MEDIA_PRESENTATION_PREFIX, "presentation.prefix")
            .ifBlank { parsed.prefix.orEmpty() }
            .takeIf(String::isNotBlank),
        tags = (backendTags.ifEmpty { parsed.tags }).distinctBy { it.kind to it.value },
        year = backendYear ?: year?.takeIf(::isPlausibleTitleYear) ?: parsed.year,
        countryCode = backendCountry ?: parsed.countryCode,
        subtitleCapabilities = (verifiedCapabilities + listOfNotNull(effectiveBurnedInHint) + parsed.subtitleCapabilities.filter {
            it.kind != MediaSubtitleCapabilityKind.BURNED_IN
        })
            .distinctBy { capability -> Triple(capability.kind, capability.languages, capability.scope) }
            .sortedByDescending { capability -> capability.certainty == MediaSubtitleCapabilityCertainty.VERIFIED },
        confidence = backendConfidence ?: parsed.confidence,
        provenance = backendProvenance.ifBlank { parsed.provenance },
        parserVersion = backendParserVersion.ifBlank { parsed.parserVersion },
    )
}

private fun MediaEntry.backendBurnedInSubtitleHint(): MediaSubtitleCapability? {
    val value = metadata.presentationValue(MEDIA_SUBTITLE_BURNED_IN, "presentation.subtitle_hint.burned_in")
        .uppercase(Locale.ROOT)
    val certainty = when (value) {
        "VERIFIED", "CONFIRMED" -> MediaSubtitleCapabilityCertainty.VERIFIED
        "LIKELY", "TRUE" -> MediaSubtitleCapabilityCertainty.LIKELY
        else -> return null
    }
    val languages = metadata.presentationValue(MEDIA_SUBTITLE_LANGUAGES, "presentation.subtitle_hint.languages")
        .splitPresentationList()
        .map(String::normalizedLanguageCode)
        .filter(String::isNotBlank)
        .distinct()
    val confidence = metadata.presentationValue(MEDIA_SUBTITLE_CONFIDENCE, "presentation.subtitle_hint.confidence")
        .toDoubleOrNull()
        ?.takeIf { it in 0.0..1.0 }
    return MediaSubtitleCapability(
        kind = MediaSubtitleCapabilityKind.BURNED_IN,
        certainty = certainty,
        languages = languages,
        confidence = confidence,
        provenance = metadata.presentationValue(MEDIA_SUBTITLE_PROVENANCE, "presentation.subtitle_hint.provenance")
            .ifBlank { LOCAL_TITLE_PROVENANCE },
    )
}

/** Selectable subtitles are surfaced only when metadata explicitly says that they were verified. */
private fun MediaEntry.verifiedSubtitleCapabilities(): List<MediaSubtitleCapability> = buildList {
    val languages = metadata.presentationValue(
        "subtitle:languages",
        "subtitle.languages",
        MEDIA_SUBTITLE_LANGUAGES,
    ).splitPresentationList()
        .map(String::normalizedLanguageCode)
        .filter(String::isNotBlank)
        .distinct()
    val selectableScope = when (
        metadata.presentationValue("subtitle:verification_scope", "subtitle.verification_scope")
            .uppercase(Locale.ROOT)
    ) {
        "OBSERVED_EPISODE" -> MediaSubtitleCapabilityScope.OBSERVED_EPISODE
        else -> MediaSubtitleCapabilityScope.MEDIA
    }
    if (
        metadata.presentationValue("subtitle:selectable", "subtitle.selectable", "subtitle:embedded_selectable")
            .equals("VERIFIED", ignoreCase = true)
    ) {
        add(
            MediaSubtitleCapability(
                kind = MediaSubtitleCapabilityKind.SELECTABLE,
                certainty = MediaSubtitleCapabilityCertainty.VERIFIED,
                languages = languages,
                confidence = 1.0,
                provenance = metadata.presentationValue("subtitle:provenance", "subtitle.provenance")
                    .ifBlank { "stream_probe" },
                scope = selectableScope,
            ),
        )
    }
    if (
        metadata.presentationValue("subtitle:external", "subtitle.external")
            .equals("VERIFIED", ignoreCase = true)
    ) {
        add(
            MediaSubtitleCapability(
                kind = MediaSubtitleCapabilityKind.EXTERNAL,
                certainty = MediaSubtitleCapabilityCertainty.VERIFIED,
                languages = languages,
                confidence = 1.0,
                provenance = metadata.presentationValue("subtitle:provenance", "subtitle.provenance")
                    .ifBlank { "subtitle_provider" },
            ),
        )
    }
}

private fun parseRecognizedPrefix(prefix: String): List<ProviderTitleTag> {
    val normalizedPrefix = prefix.trim().removeSurrounding("[", "]").trim()
    parseTag(normalizedPrefix)?.let { return listOf(it) }
    val tokens = normalizedPrefix
        .split(prefixTokenSeparatorRegex)
        .map { it.trim().removeSurrounding("[", "]").trim() }
        .filter(String::isNotBlank)
    if (tokens.isEmpty()) return emptyList()
    val parsed = tokens.map(::parseTag)
    return if (parsed.all { it != null }) parsed.filterNotNull() else emptyList()
}

private fun parseStructuredTags(raw: String): List<ProviderTitleTag> {
    if (':' !in raw) return parseRecognizedPrefix(raw)
    val value = raw.substringAfter(':', raw).trim()
    val declaredKind = raw.substringBefore(':', "").trim().uppercase(Locale.ROOT)
    val parsed = parseTag(value) ?: return emptyList()
    val kind = when (declaredKind) {
        "LANGUAGE" -> ProviderTitleTagKind.LANGUAGE
        "QUALITY" -> ProviderTitleTagKind.QUALITY
        "SERVICE" -> ProviderTitleTagKind.SERVICE
        "SUBTITLE" -> ProviderTitleTagKind.SUBTITLE
        "SOURCE" -> ProviderTitleTagKind.SOURCE
        else -> parsed.kind
    }
    return listOf(parsed.copy(kind = kind))
}

private fun parseTag(raw: String): ProviderTitleTag? {
    val normalized = raw.trim().uppercase(Locale.ROOT).replace(" ", "")
    val kind = when (normalized) {
        in recognizedLanguageTags -> ProviderTitleTagKind.LANGUAGE
        in recognizedQualityTags -> ProviderTitleTagKind.QUALITY
        in recognizedServiceTags -> ProviderTitleTagKind.SERVICE
        in recognizedSubtitleTags -> ProviderTitleTagKind.SUBTITLE
        in recognizedSourceTags -> ProviderTitleTagKind.SOURCE
        else -> return null
    }
    return ProviderTitleTag(normalized, kind)
}

private fun Map<String, String>.presentationValue(vararg keys: String): String =
    keys.firstNotNullOfOrNull { key -> get(key)?.trim()?.takeIf(String::isNotBlank) }.orEmpty()

private fun String.splitPresentationList(): List<String> =
    split(',', '|', ';').map(String::trim).filter(String::isNotBlank)

private fun String.normalizedLanguageCode(): String = trim().lowercase(Locale.ROOT)
    .replace('_', '-')
    .takeIf { languageCodeRegex.matches(it) }
    .orEmpty()

private fun String.normalizedCountryCodeOrNull(): String? {
    val code = trim().uppercase(Locale.ROOT)
    return code.takeIf { it in recognizedCountryCodes }
}

private fun isPlausibleTitleYear(value: Int): Boolean = value in 1870..2200

private const val LOCAL_TITLE_PROVENANCE = "provider_title"
private val prefixTokenSeparatorRegex = Regex("[-_/|·\\s]+")
private val languageCodeRegex = Regex("[a-z]{2,3}(?:-[a-z]{2})?")

private val recognizedLanguageTags = setOf(
    "AR", "EN", "DE", "FR", "ES", "IT", "PT", "NL", "TR", "RU", "PL", "EL", "GR",
    "HE", "FA", "IR", "HI", "UR", "ZH", "JA", "KO", "QC", "BG", "RO", "HU", "CS",
    "SK", "SV", "DA", "NO", "FI", "ID", "TH", "VI", "MS",
)
private val recognizedQualityTags = setOf("8K", "4K", "UHD", "FHD", "HD", "SD", "3840P", "2160P", "1080P", "720P")
private val recognizedServiceTags = setOf(
    "NETFLIX", "NF", "AMAZON", "AMZN", "PRIME", "D+", "DISNEY+", "DSNP", "HBO", "HMAX",
    "MAX", "APPLETV+", "ATVP", "A+", "OSN", "SHAHID", "VIP", "AMZ",
)
private val recognizedSubtitleTags = setOf("SUBS", "SUB", "SUBBED", "HARDSUB", "HARDSUBS", "CC", "SDH", "S")
private val recognizedSourceTags = setOf(
    "WEB", "WEBDL", "WEB-DL", "BLURAY", "BD", "REMUX", "TOP", "SC", "D", "DUB", "DUBBED", "DOC", "HEVC", "H265", "H264", "RAW",
)
private val recognizedCountryCodes = (Locale.getISOCountries().toSet() + setOf("UK", "UAE", "QC"))
