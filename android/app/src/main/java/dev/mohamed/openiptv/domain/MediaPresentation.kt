package dev.mohamed.openiptv.domain

import java.util.Locale

internal const val MEDIA_PRESENTATION_DISPLAY_TITLE = "presentation:display_title"
internal const val MEDIA_PRESENTATION_CANONICAL_TITLE = "presentation:canonical_title"
internal const val MEDIA_PRESENTATION_PREFIX = "presentation:prefix"
internal const val MEDIA_PRESENTATION_TAGS = "presentation:tags"
internal const val MEDIA_PRESENTATION_YEAR = "presentation:year"
internal const val MEDIA_PRESENTATION_COUNTRY = "presentation:country"
internal const val MEDIA_PRESENTATION_CONFIDENCE = "presentation:confidence"
internal const val MEDIA_PRESENTATION_PROVENANCE = "presentation:provenance"
internal const val MEDIA_PRESENTATION_PARSER_VERSION = "presentation:parser_version"
internal const val MEDIA_CLASSIFICATION_VIP = "classification:vip"
internal const val MEDIA_SUBTITLE_BURNED_IN = "presentation:subtitle_hint:burned_in"
internal const val MEDIA_SUBTITLE_LANGUAGES = "presentation:subtitle_hint:languages"
internal const val MEDIA_SUBTITLE_CONFIDENCE = "presentation:subtitle_hint:confidence"
internal const val MEDIA_SUBTITLE_PROVENANCE = "presentation:subtitle_hint:provenance"

internal enum class ProviderTitleTagKind {
    LANGUAGE,
    QUALITY,
    SERVICE,
    SUBTITLE,
    SOURCE,
}

internal data class ProviderTitleTag(
    val value: String,
    val kind: ProviderTitleTagKind,
)

internal enum class MediaSubtitleCapabilityKind {
    BURNED_IN,
    SELECTABLE,
    EXTERNAL,
}

internal enum class MediaSubtitleCapabilityCertainty {
    LIKELY,
    VERIFIED,
}

internal enum class MediaSubtitleCapabilityScope {
    MEDIA,
    OBSERVED_EPISODE,
}

/**
 * A positive subtitle signal with its evidence attached. Unknown capability is represented by the
 * absence of a value, so presentation code cannot accidentally turn missing data into a promise.
 */
internal data class MediaSubtitleCapability(
    val kind: MediaSubtitleCapabilityKind,
    val certainty: MediaSubtitleCapabilityCertainty,
    val languages: List<String> = emptyList(),
    val confidence: Double? = null,
    val provenance: String,
    val scope: MediaSubtitleCapabilityScope = MediaSubtitleCapabilityScope.MEDIA,
)

internal data class MediaPresentation(
    /** The provider value is retained verbatim for diagnostics and edition selection. */
    val rawTitle: String,
    val displayTitle: String,
    val canonicalTitle: String,
    val prefix: String? = null,
    val tags: List<ProviderTitleTag> = emptyList(),
    val year: Int? = null,
    val countryCode: String? = null,
    val subtitleCapabilities: List<MediaSubtitleCapability> = emptyList(),
    val confidence: Double? = null,
    val provenance: String = LOCAL_TITLE_PROVENANCE,
    val parserVersion: String = LOCAL_TITLE_PARSER_VERSION,
)

/**
 * Derives a stable, user-facing title while keeping [MediaEntry.name] untouched. Server-provided
 * presentation data wins when present; older servers and direct providers use the same conservative
 * local parser.
 */
internal fun MediaEntry.mediaPresentation(
    parseTitle: (String) -> MediaPresentation = ::parseProviderTitle,
): MediaPresentation {
    val parsed = parseTitle(name)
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
    val cleanDisplay = parseTitle(resolvedDisplayTitle)
    val cleanCanonical = if (resolvedCanonicalTitle == resolvedDisplayTitle) cleanDisplay else parseTitle(resolvedCanonicalTitle)

    return parsed.copy(
        // A server value may still be the raw provider label. Run the same conservative parser
        // once more so a structured response can never reintroduce a prefix/year/country string
        // that the local presentation had already cleaned.
        displayTitle = if (type == ContentType.LIVE) cleanDisplay.displayTitle
        else providerDisplayTitle(cleanDisplay.displayTitle),
        canonicalTitle = cleanCanonical.canonicalTitle,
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

/** Backend classification wins; the anchored provider marker keeps direct/older sources useful. */
internal fun MediaEntry.isVipChannel(): Boolean = type == ContentType.LIVE && (
    metadata[MEDIA_CLASSIFICATION_VIP].equals("true", ignoreCase = true) ||
        name.vipTitleRemainderOrNull() != null
    )

/**
 * Parses only a fully recognized prefix before a spaced ` - ` delimiter. This intentionally leaves
 * unknown prefixes and real in-title hyphens alone.
 */
internal fun parseProviderTitle(rawTitle: String): MediaPresentation {
    val raw = rawTitle
        .normalizeProviderTypography()
        .trim()
        .replace(trailingProviderStatusGlyphRegex, "")
        .trimEnd()
        .replace(repeatedWhitespaceRegex, " ")
    if (raw.isBlank()) {
        return MediaPresentation(rawTitle = rawTitle, displayTitle = rawTitle, canonicalTitle = rawTitle)
    }


    val vipRemainder = raw.vipTitleRemainderOrNull()
    val classifiedTitle = vipRemainder ?: raw
    val delimiterIndex = classifiedTitle.indexOf(SPACED_TITLE_DELIMITER)
    val colonPrefix = leadingCatalogColonRegex.find(classifiedTitle)
    val prefix = when {
        delimiterIndex > 0 -> classifiedTitle.substring(0, delimiterIndex).trim()
        colonPrefix != null -> colonPrefix.groupValues[1]
        else -> null
    }
    val prefixTags = prefix?.let(::parseRecognizedPrefix).orEmpty()
    val prefixCountry = prefix?.normalizedCountryCodeOrNull()
    val prefixRecognized = prefix != null && (prefixTags.isNotEmpty() || colonPrefix != null && prefixCountry != null)
    var title = if (prefixRecognized) {
        if (colonPrefix != null && delimiterIndex < 0) {
            classifiedTitle.removeRange(colonPrefix.range).trim()
        } else {
            classifiedTitle.substring(delimiterIndex + SPACED_TITLE_DELIMITER.length).trim()
        }
    } else {
        classifiedTitle
    }
    if (prefixRecognized) {
        title = title.replaceFirst(leadingCatalogOrdinalRegex, "")
    }

    var parsedYear: Int? = null
    var parsedCountry: String? = prefixCountry.takeIf { colonPrefix != null }
    var changed: Boolean
    do {
        changed = false
        if (parsedCountry == null) {
            val countryMatch = trailingParenthesizedTokenRegex.find(title)
            val country = countryMatch?.groupValues?.getOrNull(1)?.normalizedCountryCodeOrNull()
            if (countryMatch != null && country != null) {
                parsedCountry = country
                title = title.removeRange(countryMatch.range).trimEnd()
                changed = true
                continue
            }
        }
        if (parsedYear == null) {
            val yearMatch = trailingYearRegex.find(title)
            val candidate = yearMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (yearMatch != null && candidate != null && isPlausibleTitleYear(candidate)) {
                parsedYear = candidate
                title = title.removeRange(yearMatch.range).trimEnd()
                changed = true
            }
        }
    } while (changed)

    val trailingTechnicalTags = if (prefixRecognized || vipRemainder != null) {
        trailingCatalogTechnicalRegex.find(title)?.value
            ?.trim()
            ?.split(repeatedWhitespaceRegex)
            ?.mapNotNull(::parseTag)
            .orEmpty()
    } else emptyList()
    if (trailingTechnicalTags.isNotEmpty()) {
        title = title.replace(trailingCatalogTechnicalRegex, "").trimEnd()
    }
    val cleanTitle = title.ifBlank { raw }
    val presentationTags = buildList {
        if (vipRemainder != null) add(ProviderTitleTag("VIP", ProviderTitleTagKind.SERVICE))
        addAll(prefixTags)
        addAll(trailingTechnicalTags)
    }.distinctBy { it.kind to it.value }
    val languageTags = presentationTags.filter { it.kind == ProviderTitleTagKind.LANGUAGE }
    val subtitleTokens = presentationTags
        .filter { it.kind == ProviderTitleTagKind.SUBTITLE }
        .map { it.value }
    val burnedInHint = if (
        languageTags.isNotEmpty() && subtitleTokens.any { it == "SUBS" || it == "HARDSUB" || it == "HARDSUBS" }
    ) {
        MediaSubtitleCapability(
            kind = MediaSubtitleCapabilityKind.BURNED_IN,
            certainty = MediaSubtitleCapabilityCertainty.LIKELY,
            languages = languageTags.map { it.value.lowercase(Locale.ROOT) }.distinct(),
            confidence = if (subtitleTokens.any { it.startsWith("HARDSUB") }) 0.9 else 0.8,
            provenance = LOCAL_TITLE_PROVENANCE,
        )
    } else {
        null
    }

    return MediaPresentation(
        rawTitle = rawTitle,
        displayTitle = cleanTitle,
        canonicalTitle = cleanTitle,
        prefix = prefix.takeIf { prefixRecognized } ?: "VIP".takeIf { vipRemainder != null },
        tags = presentationTags,
        year = parsedYear,
        countryCode = parsedCountry,
        subtitleCapabilities = listOfNotNull(burnedInHint),
        confidence = when {
            prefixRecognized && (parsedYear != null || parsedCountry != null) -> 0.9
            prefixRecognized -> 0.82
            vipRemainder != null -> 0.99
            parsedYear != null || parsedCountry != null -> 0.72
            else -> null
        },
    )
}

/** A raw provider title as it should read on screen. Display only; never an identity or search key. */
internal fun providerTitleForDisplay(rawTitle: String): String =
    providerDisplayTitle(parseProviderTitle(rawTitle).displayTitle)

/**
 * Display-only cleanup on top of [parseProviderTitle]. The parser keeps a prefix unless every one
 * of its tokens is a known tag, because its result also feeds work identity. On screen, a short
 * all-caps code such as "AR-ANM-S", "IN" or "SOC" before " - " is still catalog noise when at
 * least one token is a known tag, country or catalog code. A "(year) (country)" pair between the
 * title and a native-script title goes too. Mixed-case prefixes ("Festival Cut - Lost") and live
 * channel names are left alone by callers. Never use the result for identity, grouping or search.
 */
internal fun providerDisplayTitle(title: String): String {
    var display = title.trim()
    val delimiter = display.indexOf(SPACED_TITLE_DELIMITER)
    if (delimiter in 1..MAX_DISPLAY_CODE_PREFIX_LENGTH) {
        val remainder = display.substring(delimiter + SPACED_TITLE_DELIMITER.length).trim()
        if (remainder.any(Char::isLetterOrDigit) && display.substring(0, delimiter).isDisplayCodePrefix()) {
            display = remainder
        }
    }
    yearBeforeNativeTitleRegex.matchEntire(display)
        ?.takeIf { match -> match.groupValues[2].any(Char::isLetter) }
        ?.let { match -> display = "${match.groupValues[1]} ${match.groupValues[2].trim()}" }
    return display
}

private fun String.isDisplayCodePrefix(): Boolean {
    val tokens = split('-')
    if (tokens.size > 4 || tokens.any { token -> !displayCodeTokenRegex.matches(token) }) return false
    return tokens.any { token ->
        parseTag(token) != null || token in recognizedCountryCodes || token in displayOnlyCatalogCodes
    }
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

private fun String.vipTitleRemainderOrNull(): String? {
    val title = trim()
    if (!title.startsWith("VIP:", ignoreCase = true)) return null
    return title.substring("VIP:".length).trim().takeIf(String::isNotBlank)
}

private fun isPlausibleTitleYear(value: Int): Boolean = value in 1870..2200

/** Provider playlists sometimes use modifier glyphs as faux small caps, which render poorly on TV. */
private fun String.normalizeProviderTypography(): String {
    if (none { character -> character.providerTypographyReplacement() != null }) return this
    return buildString(length) {
        for (character in this@normalizeProviderTypography) {
            append(character.providerTypographyReplacement() ?: character)
        }
    }
}

private fun Char.providerTypographyReplacement(): Char? = when (this) {
    'ᴬ' -> 'A'
    'ᴮ' -> 'B'
    'ᶜ' -> 'C'
    'ᴰ' -> 'D'
    'ᴱ' -> 'E'
    'ᶠ' -> 'F'
    'ᴳ' -> 'G'
    'ᴴ' -> 'H'
    'ᴵ' -> 'I'
    'ᴶ' -> 'J'
    'ᴷ' -> 'K'
    'ᴸ' -> 'L'
    'ᴹ' -> 'M'
    'ᴺ' -> 'N'
    'ᴼ' -> 'O'
    'ᴾ' -> 'P'
    'ᴿ' -> 'R'
    'ᵀ' -> 'T'
    'ᵁ' -> 'U'
    'ⱽ' -> 'V'
    'ᵂ' -> 'W'
    '⁰' -> '0'
    '¹' -> '1'
    '²' -> '2'
    '³' -> '3'
    '⁴' -> '4'
    '⁵' -> '5'
    '⁶' -> '6'
    '⁷' -> '7'
    '⁸' -> '8'
    '⁹' -> '9'
    else -> null
}

private const val SPACED_TITLE_DELIMITER = " - "
private const val LOCAL_TITLE_PROVENANCE = "provider_title"
private const val LOCAL_TITLE_PARSER_VERSION = "provider-title-android-v3"

private val repeatedWhitespaceRegex = Regex("\\s+")
private val trailingProviderStatusGlyphRegex = Regex("\\s*[◉●]\\s*$")
private val prefixTokenSeparatorRegex = Regex("[-_/|·\\s]+")
private val trailingParenthesizedTokenRegex = Regex("\\s*\\(([A-Za-z]{2,3})\\)\\s*$")
private val trailingYearRegex = Regex("\\s*\\((\\d{4})\\)\\s*$")
private val leadingCatalogOrdinalRegex = Regex("^\\d{1,4}[.)]\\s+")
private val leadingCatalogColonRegex = Regex("^([A-Za-z0-9+]{2,4}):\\s+")
private val trailingCatalogTechnicalRegex = Regex("(?:\\s+(?:8K|4K|UHD|FHD|HD|SD|3840P|2160P|1080P|720P|HEVC|H265|H264|RAW))+$", RegexOption.IGNORE_CASE)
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

private const val MAX_DISPLAY_CODE_PREFIX_LENGTH = 14
private val displayCodeTokenRegex = Regex("[A-Z0-9+]{1,8}")
private val yearBeforeNativeTitleRegex = Regex("^(.*\\S)\\s+\\(\\d{4}\\)(?:\\s*\\([A-Z]{2,3}\\))?\\s+([^A-Za-z]+)$")
// Catalog codes seen in provider prefixes that are not tags the identity parser may rely on.
private val displayOnlyCatalogCodes = setOf("SOC", "KU", "3D", "ANM", "HDR", "DV", "P+", "PCOK", "SKY", "OSN+")
