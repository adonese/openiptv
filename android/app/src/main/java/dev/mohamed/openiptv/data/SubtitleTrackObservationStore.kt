package dev.mohamed.openiptv.data

import android.content.Context
import dev.mohamed.openiptv.domain.MediaEntry
import java.security.MessageDigest
import java.util.Locale

internal data class SubtitleTrackObservation(
    val mediaId: String,
    val streamFingerprint: String,
    val languages: Set<String>,
    val updatedAt: Long,
    val verificationScope: String,
)

internal interface SubtitleTrackObservationPersistence {
    fun read(): String?
    fun write(value: String): Boolean
}

private data class StoredSubtitleTrackObservation(
    val mediaKey: String,
    val streamFingerprint: String,
    val languages: Set<String>,
    val updatedAt: Long,
    val verificationScope: String,
)

private class SharedPreferencesSubtitleTrackObservationPersistence(context: Context) :
    SubtitleTrackObservationPersistence {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    override fun read(): String? = preferences.getString(OBSERVATIONS_PREFERENCE, null)

    override fun write(value: String): Boolean = preferences.edit()
        .putString(OBSERVATIONS_PREFERENCE, value)
        .commit()

    private companion object {
        const val PREFERENCES_NAME = "subtitle_track_observations"
        const val OBSERVATIONS_PREFERENCE = "observations_v1"
    }
}

/**
 * Small device-local cache of subtitle tracks Media3 has positively observed.
 *
 * Only hashes, timestamps, and normalized language tags are persisted. Stream URLs, provider
 * headers, and credentials never enter this store. An absent observation deliberately remains
 * unknown: it is not evidence that subtitles are burned into the video.
 */
internal class SubtitleTrackObservationStore internal constructor(
    private val persistence: SubtitleTrackObservationPersistence,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(SharedPreferencesSubtitleTrackObservationPersistence(context))

    private val observations = LinkedHashMap<String, StoredSubtitleTrackObservation>(maxEntries, 0.75f, true)

    init {
        require(maxEntries > 0) { "Subtitle observation capacity must be positive" }
        decodeObservations(persistence.read())
            .takeLast(maxEntries)
            .forEach { observation -> observations[observation.mediaKey] = observation }
    }

    @Synchronized
    fun recordSelectable(
        mediaId: String,
        streamUri: String,
        languages: Iterable<String?>,
        verificationScope: String = SUBTITLE_SCOPE_MEDIA,
    ): SubtitleTrackObservation? {
        val mediaKey = mediaObservationKey(mediaId) ?: return null
        val streamFingerprint = subtitleStreamFingerprint(streamUri) ?: return null
        val normalizedLanguages = languages.mapNotNull(::normalizeSubtitleTrackLanguage).toSortedSet()
        observations[mediaKey]?.takeIf { existing ->
            existing.streamFingerprint == streamFingerprint &&
                existing.languages == normalizedLanguages &&
                existing.verificationScope == verificationScope
        }?.let { existing -> return existing.toPublic(mediaId) }
        val stored = StoredSubtitleTrackObservation(
            mediaKey = mediaKey,
            streamFingerprint = streamFingerprint,
            languages = normalizedLanguages,
            updatedAt = now().coerceAtLeast(0L),
            verificationScope = verificationScope.takeIf(safeScopeRegex::matches) ?: SUBTITLE_SCOPE_MEDIA,
        )
        observations[mediaKey] = stored
        trimToCapacity()
        persist()
        return stored.toPublic(mediaId)
    }

    /**
     * Returns an observation for [mediaId]. When a current stream URI is known, a changed stream
     * invalidates the old result instead of carrying a verified claim to different media bytes.
     */
    @Synchronized
    fun observation(mediaId: String, streamUri: String? = null): SubtitleTrackObservation? {
        if (observations.isEmpty()) return null
        val mediaKey = mediaObservationKey(mediaId) ?: return null
        val stored = observations[mediaKey] ?: return null
        val ageMs = now() - stored.updatedAt
        if (
            stored.verificationScope == SUBTITLE_SCOPE_OBSERVED_EPISODE &&
            ageMs > OBSERVED_EPISODE_SUBTITLE_TTL_MS
        ) {
            observations.remove(mediaKey)
            persist()
            return null
        }
        val expectedFingerprint = streamUri
            ?.takeIf(String::isNotBlank)
            ?.let(::subtitleStreamFingerprint)
        if (expectedFingerprint != null && expectedFingerprint != stored.streamFingerprint) {
            observations.remove(mediaKey)
            persist()
            return null
        }
        return stored.toPublic(mediaId)
    }

    fun overlay(entry: MediaEntry): MediaEntry {
        val observation = observation(entry.id, entry.streamUrl.takeIf(String::isNotBlank)) ?: return entry
        return entry.withVerifiedSelectableSubtitleTracks(
            languages = observation.languages,
            verificationScope = observation.verificationScope,
        )
    }

    @Synchronized
    internal fun size(): Int = observations.size

    private fun StoredSubtitleTrackObservation.toPublic(mediaId: String) = SubtitleTrackObservation(
        mediaId = mediaId,
        streamFingerprint = streamFingerprint,
        languages = languages,
        updatedAt = updatedAt,
        verificationScope = verificationScope,
    )

    private fun trimToCapacity() {
        while (observations.size > maxEntries) {
            val oldestKey = observations.entries.firstOrNull()?.key ?: return
            observations.remove(oldestKey)
        }
    }

    private fun persist() {
        persistence.write(encodeObservations(observations.values))
    }

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 256
    }
}

internal const val SUBTITLE_SELECTABLE_METADATA = "subtitle:selectable"
internal const val SUBTITLE_LANGUAGES_METADATA = "subtitle:languages"
internal const val VERIFIED_SUBTITLE_VALUE = "VERIFIED"
internal const val SUBTITLE_VERIFICATION_SCOPE_METADATA = "subtitle:verification_scope"
internal const val SUBTITLE_SCOPE_MEDIA = "MEDIA"
internal const val SUBTITLE_SCOPE_OBSERVED_EPISODE = "OBSERVED_EPISODE"
internal const val OBSERVED_EPISODE_SUBTITLE_TTL_MS = 30L * 24L * 60L * 60L * 1_000L

internal fun MediaEntry.withVerifiedSelectableSubtitleTracks(
    languages: Iterable<String?>,
    verificationScope: String = SUBTITLE_SCOPE_MEDIA,
): MediaEntry {
    val existingLanguages = metadata[SUBTITLE_LANGUAGES_METADATA]
        .orEmpty()
        .split(',', '|', ';')
        .mapNotNull(::normalizeSubtitleTrackLanguage)
    val normalizedLanguages = (existingLanguages + languages.mapNotNull(::normalizeSubtitleTrackLanguage))
        .toSortedSet()
    return copy(
        metadata = metadata + buildMap {
            put(SUBTITLE_SELECTABLE_METADATA, VERIFIED_SUBTITLE_VALUE)
            put(
                SUBTITLE_VERIFICATION_SCOPE_METADATA,
                verificationScope.takeIf(safeScopeRegex::matches) ?: SUBTITLE_SCOPE_MEDIA,
            )
            if (normalizedLanguages.isNotEmpty()) {
                put(SUBTITLE_LANGUAGES_METADATA, normalizedLanguages.joinToString(","))
            }
        },
    )
}

internal fun subtitleStreamFingerprint(streamUri: String): String? = streamUri
    .trim()
    .takeIf(String::isNotBlank)
    ?.let { value -> trackObservationFingerprint(value.toByteArray(Charsets.UTF_8)) }

internal fun normalizeSubtitleTrackLanguage(rawLanguage: String?): String? {
    val raw = rawLanguage
        ?.trim()
        ?.replace('_', '-')
        ?.takeIf(String::isNotBlank)
        ?: return null
    val primary = raw.substringBefore('-').lowercase(Locale.ROOT)
    if (primary in unknownLanguageCodes || !primary.matches(languageCodeRegex)) return null
    return if (primary.length == 3) iso3ToIso2[primary] ?: primary else primary
}

private fun mediaObservationKey(mediaId: String): String? = mediaId
    .trim()
    .takeIf { it.isNotBlank() && it.length <= MAX_MEDIA_ID_LENGTH }
    ?.let { value -> trackObservationFingerprint(value.toByteArray(Charsets.UTF_8)) }

internal fun trackObservationFingerprint(bytes: ByteArray): String = buildString(64) {
    MessageDigest.getInstance("SHA-256").digest(bytes).forEach { byte ->
        val value = byte.toInt() and 0xff
        append(OBSERVATION_HEX_DIGITS[value ushr 4])
        append(OBSERVATION_HEX_DIGITS[value and 0x0f])
    }
}

private fun encodeObservations(observations: Collection<StoredSubtitleTrackObservation>): String =
    buildString {
        append(STORAGE_VERSION)
        observations.forEach { observation ->
            append('\n')
            append(observation.mediaKey)
            append('|')
            append(observation.streamFingerprint)
            append('|')
            append(observation.updatedAt)
            append('|')
            append(observation.languages.joinToString(","))
            append('|')
            append(observation.verificationScope)
        }
    }

private fun decodeObservations(raw: String?): List<StoredSubtitleTrackObservation> {
    if (raw.isNullOrBlank() || raw.length > MAX_PERSISTED_LENGTH) return emptyList()
    val lines = raw.lineSequence().toList()
    if (lines.firstOrNull() != STORAGE_VERSION) return emptyList()
    return lines.drop(1).take(MAX_DECODED_ENTRIES).mapNotNull { line ->
        val values = line.split('|', limit = 5)
        if (values.size !in 4..5) return@mapNotNull null
        val mediaKey = values[0].takeIf(hexFingerprintRegex::matches) ?: return@mapNotNull null
        val streamFingerprint = values[1].takeIf(hexFingerprintRegex::matches) ?: return@mapNotNull null
        val updatedAt = values[2].toLongOrNull()?.takeIf { it >= 0L } ?: return@mapNotNull null
        val languages = values[3]
            .split(',')
            .mapNotNull(::normalizeSubtitleTrackLanguage)
            .take(MAX_LANGUAGES_PER_OBSERVATION)
            .toSortedSet()
        val verificationScope = values.getOrNull(4)
            ?.takeIf(safeScopeRegex::matches)
            ?: SUBTITLE_SCOPE_MEDIA
        StoredSubtitleTrackObservation(
            mediaKey = mediaKey,
            streamFingerprint = streamFingerprint,
            languages = languages,
            updatedAt = updatedAt,
            verificationScope = verificationScope,
        )
    }
}

private const val STORAGE_VERSION = "v1"
private const val OBSERVATION_HEX_DIGITS = "0123456789abcdef"
private const val MAX_MEDIA_ID_LENGTH = 1_024
private const val MAX_PERSISTED_LENGTH = 256 * 1_024
private const val MAX_DECODED_ENTRIES = 1_024
private const val MAX_LANGUAGES_PER_OBSERVATION = 32
private val languageCodeRegex = Regex("^[a-z]{2,3}$")
private val hexFingerprintRegex = Regex("^[a-f0-9]{64}$")
private val safeScopeRegex = Regex("^[A-Z_]{1,32}$")
private val unknownLanguageCodes = setOf("mis", "mul", "und", "zxx")
private val iso3ToIso2: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
    Locale.getAvailableLocales().mapNotNull { locale ->
        val language = locale.language.lowercase(Locale.ROOT).takeIf { it.length == 2 } ?: return@mapNotNull null
        runCatching { locale.isO3Language.lowercase(Locale.ROOT) to language }.getOrNull()
    }.toMap()
}
