package dev.mohamed.openiptv.provider

import dev.mohamed.openiptv.core.objects
import dev.mohamed.openiptv.core.string
import dev.mohamed.openiptv.domain.EpisodeExternalMetadataKeys
import dev.mohamed.openiptv.domain.EpisodeStillRendition
import java.net.URI
import java.util.Locale
import org.json.JSONObject

/**
 * Reads the catalog server's optional `external_title`, `air_date` and `external_metadata`
 * episode fields (see `Episode` in the catalog `openapi.yaml`) into [Episode.metadata] keys.
 * Every field is optional and validated on its own: a missing or malformed value is dropped,
 * never guessed, and the provider's own episode fields are left untouched.
 */
internal fun episodeExternalMetadata(json: JSONObject): Map<String, String> = buildMap {
    json.string("external_title").displayText(MAX_EXTERNAL_TITLE_LENGTH)
        ?.let { put(EpisodeExternalMetadataKeys.TITLE, it) }
    json.string("air_date").trim().takeIf(::isCalendarDate)
        ?.let { put(EpisodeExternalMetadataKeys.AIR_DATE, it) }
    val external = json.optJSONObject("external_metadata") ?: return@buildMap
    external.string("source").trim().lowercase(Locale.ROOT)
        .takeIf { it.isNotBlank() && it.length <= MAX_SOURCE_LENGTH && it.all { char -> char.isLetterOrDigit() || char == '_' } }
        ?.let { put(EpisodeExternalMetadataKeys.SOURCE, it) }
    val language = external.string("language").languageTag()
    language?.let { put(EpisodeExternalMetadataKeys.LANGUAGE, it) }
    val fields = buildList {
        external.optJSONArray("fields")?.objects()?.forEach { field ->
            val name = field.string("field").trim()
            if (name !in KNOWN_EXTERNAL_FIELDS) return@forEach
            add(name)
            // The top-level language describes the plot when it is external, else the title.
            val fieldLanguage = field.string("language").languageTag()
            when (name) {
                "plot" -> (fieldLanguage ?: language)
                    ?.let { put(EpisodeExternalMetadataKeys.PLOT_LANGUAGE, it) }
                "external_title" -> fieldLanguage
                    ?.let { put(EpisodeExternalMetadataKeys.TITLE_LANGUAGE, it) }
            }
        }
    }.distinct()
    if (fields.isNotEmpty()) put(EpisodeExternalMetadataKeys.FIELDS, fields.joinToString(","))
    if ("external_title" in fields && "plot" !in fields && EpisodeExternalMetadataKeys.TITLE_LANGUAGE !in this) {
        language?.let { put(EpisodeExternalMetadataKeys.TITLE_LANGUAGE, it) }
    }
    external.optJSONObject("match")?.let { match ->
        match.string("method").trim().uppercase(Locale.ROOT).takeIf { it in KNOWN_MATCH_METHODS }
            ?.let { put(EpisodeExternalMetadataKeys.MATCH_METHOD, it) }
        if (match.has("confidence") && !match.isNull("confidence")) {
            match.optDouble("confidence").takeIf { it.isFinite() && it in 0.0..1.0 }
                ?.let { put(EpisodeExternalMetadataKeys.MATCH_CONFIDENCE, it.toString()) }
        }
    }
    external.optJSONObject("still_urls")?.let { stills ->
        EpisodeStillRendition.entries.forEach { rendition ->
            stills.string(rendition.tmdbSize).trim().takeIf(::isHttpUrl)
                ?.let { put(rendition.metadataKey, it) }
        }
    }
}

private fun String.displayText(maxLength: Int): String? =
    replace(Regex("\\s+"), " ").trim().takeIf { it.isNotBlank() && it.length <= maxLength }

private fun String.languageTag(): String? = trim().takeIf { it.length <= MAX_LANGUAGE_TAG_LENGTH && LANGUAGE_TAG.matches(it) }

private fun isCalendarDate(value: String): Boolean {
    val match = CALENDAR_DATE.matchEntire(value) ?: return false
    val month = match.groupValues[2].toInt()
    val day = match.groupValues[3].toInt()
    return month in 1..12 && day in 1..31
}

private fun isHttpUrl(value: String): Boolean {
    if (value.isBlank() || value.length > MAX_URL_LENGTH) return false
    val uri = runCatching { URI(value) }.getOrNull() ?: return false
    return uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") && !uri.host.isNullOrBlank()
}

private val KNOWN_EXTERNAL_FIELDS = setOf("plot", "image_url", "duration_ms", "external_title", "air_date")
private val KNOWN_MATCH_METHODS = setOf("DIRECT", "ABSOLUTE", "YEAR_SEASON", "SPECIAL")
private val LANGUAGE_TAG = Regex("^[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*$")
private val CALENDAR_DATE = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$")
private const val MAX_EXTERNAL_TITLE_LENGTH = 300
private const val MAX_SOURCE_LENGTH = 32
private const val MAX_LANGUAGE_TAG_LENGTH = 35
private const val MAX_URL_LENGTH = 2_048
