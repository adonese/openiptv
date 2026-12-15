package dev.mohamed.openiptv.data

import android.content.Context
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MEDIA3_MANIFEST_SOURCE
import dev.mohamed.openiptv.domain.MEDIA3_SINGLE_RENDITION_SOURCE
import dev.mohamed.openiptv.domain.MEDIA3_PREVIEW_SOURCE
import dev.mohamed.openiptv.domain.PREVIEW_VIDEO_OBSERVATION_TTL_MS

internal data class VideoTrackObservation(
    val mediaId: String,
    val streamFingerprint: String,
    val width: Int,
    val height: Int,
    val updatedAt: Long,
    val verificationScope: String,
)

internal interface VideoTrackObservationPersistence {
    fun read(): String?
    fun write(value: String): Boolean
}

private data class StoredVideoTrackObservation(
    val mediaKey: String,
    val streamFingerprint: String,
    val width: Int,
    val height: Int,
    val updatedAt: Long,
    val verificationScope: String,
)

private class SharedPreferencesVideoTrackObservationPersistence(context: Context) :
    VideoTrackObservationPersistence {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    override fun read(): String? = preferences.getString(OBSERVATIONS_PREFERENCE, null)

    override fun write(value: String): Boolean = preferences.edit()
        .putString(OBSERVATIONS_PREFERENCE, value)
        .commit()

    private companion object {
        const val PREFERENCES_NAME = "video_track_observations"
        const val OBSERVATIONS_PREFERENCE = "observations_v1"
    }
}

/**
 * Device-local cache of video dimensions learned by Media3, with explicit evidence scope.
 *
 * Stream URLs (which can contain provider credentials) are represented only by SHA-256 hashes.
 * Observations expire instead of becoming permanent quality claims about changeable streams.
 */
internal class VideoTrackObservationStore internal constructor(
    private val persistence: VideoTrackObservationPersistence,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(SharedPreferencesVideoTrackObservationPersistence(context))

    private val observations = LinkedHashMap<String, StoredVideoTrackObservation>(maxEntries, 0.75f, true)

    init {
        require(maxEntries > 0) { "Video observation capacity must be positive" }
        decodeObservations(persistence.read())
            .takeLast(maxEntries)
            .forEach { observation -> observations[observation.mediaKey] = observation }
    }

    @Synchronized
    fun recordSelectedTrack(
        mediaId: String,
        streamUri: String,
        width: Int,
        height: Int,
        verificationScope: String = VIDEO_TRACK_SCOPE_MEDIA,
    ): VideoTrackObservation? {
        val mediaKey = videoMediaObservationKey(mediaId) ?: return null
        val streamFingerprint = subtitleStreamFingerprint(streamUri) ?: return null
        if (width !in 1..MAX_VIDEO_DIMENSION || height !in 1..MAX_VIDEO_DIMENSION) return null
        val safeScope = verificationScope.takeIf(SAFE_VIDEO_SCOPE::matches) ?: VIDEO_TRACK_SCOPE_MEDIA
        observations[mediaKey]?.takeIf { existing ->
            (existing.streamFingerprint == streamFingerprint || existing.streamFingerprint == TRUSTED_CATALOG_FINGERPRINT) &&
                existing.verificationScope == MEDIA3_MANIFEST_SOURCE && safeScope != MEDIA3_MANIFEST_SOURCE &&
                now() - existing.updatedAt <= VIDEO_TRACK_OBSERVATION_TTL_MS
        }?.let { return it.toPublic(mediaId) }
        observations[mediaKey]?.takeIf { existing ->
            existing.streamFingerprint == streamFingerprint &&
                existing.width == width &&
                existing.height == height &&
                existing.verificationScope == safeScope &&
                now() - existing.updatedAt < VIDEO_OBSERVATION_REFRESH_INTERVAL_MS
        }?.let { existing -> return existing.toPublic(mediaId) }
        val stored = StoredVideoTrackObservation(
            mediaKey = mediaKey,
            streamFingerprint = streamFingerprint,
            width = width,
            height = height,
            updatedAt = now().coerceAtLeast(0L),
            verificationScope = safeScope,
        )
        observations[mediaKey] = stored
        trimToCapacity()
        persist()
        return stored.toPublic(mediaId)
    }

    /**
     * Remembers a catalog observation whose timestamp and provenance were supplied by the
     * authenticated OpenIPTV catalog. Accepted sources distinguish decoded dimensions from
     * advertised manifest dimensions; provider titles never enter this path.
     */
    @Synchronized
    fun recordTrustedCatalogObservation(entry: MediaEntry): VideoTrackObservation? =
        recordTrustedCatalogObservation(
            mediaId = entry.id,
            width = entry.observedVideoWidth,
            height = entry.observedVideoHeight,
            observedAt = entry.videoTrackObservedAt,
            scope = entry.videoTrackVerificationScope,
        )

    @Synchronized
    fun recordTrustedCatalogObservation(episode: Episode): VideoTrackObservation? =
        recordTrustedCatalogObservation(
            mediaId = episode.id,
            width = episode.observedVideoWidth,
            height = episode.observedVideoHeight,
            observedAt = episode.videoTrackObservedAt,
            scope = episode.videoTrackVerificationScope,
        )

    @Synchronized
    fun recordTrustedCatalogObservations(episodes: Iterable<Episode>): List<VideoTrackObservation> {
        var changed = false
        val accepted = episodes.mapNotNull { episode ->
            recordTrustedCatalogObservation(
                mediaId = episode.id,
                width = episode.observedVideoWidth,
                height = episode.observedVideoHeight,
                observedAt = episode.videoTrackObservedAt,
                scope = episode.videoTrackVerificationScope,
                onChanged = { changed = true },
            )
        }
        if (changed) persist()
        return accepted
    }

    /** A catalog page is one cache update, including when it contains hundreds of observations. */
    @Synchronized
    fun recordTrustedCatalogMediaObservations(entries: Iterable<MediaEntry>): List<VideoTrackObservation> {
        var changed = false
        val accepted = entries.mapNotNull { entry ->
            recordTrustedCatalogObservation(
                mediaId = entry.id,
                width = entry.observedVideoWidth,
                height = entry.observedVideoHeight,
                observedAt = entry.videoTrackObservedAt,
                scope = entry.videoTrackVerificationScope,
                onChanged = { changed = true },
            )
        }
        if (changed) persist()
        return accepted
    }

    private fun recordTrustedCatalogObservation(
        mediaId: String,
        width: Int?,
        height: Int?,
        observedAt: Long?,
        scope: String,
        onChanged: () -> Unit = ::persist,
    ): VideoTrackObservation? {
        val safeWidth = width?.takeIf { it in 1..MAX_VIDEO_DIMENSION } ?: return null
        val safeHeight = height?.takeIf { it in 1..MAX_VIDEO_DIMENSION } ?: return null
        val safeObservedAt = observedAt?.takeIf { it >= 0L } ?: return null
        if (now() - safeObservedAt > VIDEO_TRACK_OBSERVATION_TTL_MS) return null
        val safeScope = scope.takeIf(TRUSTED_CATALOG_VIDEO_SCOPES::contains) ?: return null
        val mediaKey = videoMediaObservationKey(mediaId) ?: return null
        observations[mediaKey]
            ?.takeIf { existing ->
                existing.updatedAt >= safeObservedAt ||
                    (existing.verificationScope == MEDIA3_MANIFEST_SOURCE && safeScope != MEDIA3_MANIFEST_SOURCE &&
                        now() - existing.updatedAt <= VIDEO_TRACK_OBSERVATION_TTL_MS)
            }
            ?.let { existing -> return existing.toPublic(mediaId) }
        val stored = StoredVideoTrackObservation(
            mediaKey = mediaKey,
            streamFingerprint = TRUSTED_CATALOG_FINGERPRINT,
            width = safeWidth,
            height = safeHeight,
            updatedAt = safeObservedAt,
            verificationScope = safeScope,
        )
        observations[mediaKey] = stored
        trimToCapacity()
        onChanged()
        return stored.toPublic(mediaId)
    }

    @Synchronized
    fun observation(mediaId: String, streamUri: String? = null): VideoTrackObservation? {
        if (observations.isEmpty()) return null
        val mediaKey = videoMediaObservationKey(mediaId) ?: return null
        val stored = observations[mediaKey] ?: return null
        val ttl = if (stored.verificationScope == MEDIA3_PREVIEW_SOURCE) {
            PREVIEW_VIDEO_OBSERVATION_TTL_MS
        } else VIDEO_TRACK_OBSERVATION_TTL_MS
        if (now() - stored.updatedAt > ttl) {
            observations.remove(mediaKey)
            persist()
            return null
        }
        val expectedFingerprint = streamUri
            ?.takeIf(String::isNotBlank)
            ?.let(::subtitleStreamFingerprint)
        if (
            stored.streamFingerprint != TRUSTED_CATALOG_FINGERPRINT &&
            expectedFingerprint != null && expectedFingerprint != stored.streamFingerprint
        ) {
            observations.remove(mediaKey)
            persist()
            return null
        }
        return stored.toPublic(mediaId)
    }

    fun overlay(entry: MediaEntry): MediaEntry {
        val observation = observation(entry.id, entry.streamUrl.takeIf(String::isNotBlank)) ?: return entry
        return entry.withObservedVideoTrack(observation)
    }

    fun overlay(episode: Episode): Episode {
        val observation = observation(episode.id, episode.streamUrl.takeIf(String::isNotBlank)) ?: return episode
        return episode.withObservedVideoTrack(observation)
    }

    @Synchronized
    internal fun size(): Int = observations.size

    private fun StoredVideoTrackObservation.toPublic(mediaId: String) = VideoTrackObservation(
        mediaId = mediaId,
        streamFingerprint = streamFingerprint,
        width = width,
        height = height,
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

internal const val VIDEO_TRACK_SCOPE_MEDIA = "MEDIA"
internal const val VIDEO_TRACK_SCOPE_OBSERVED_EPISODE = "OBSERVED_EPISODE"
internal const val VIDEO_TRACK_SCOPE_CATALOG_MEDIA3 = "MEDIA3_SELECTED_TRACK"
internal const val VIDEO_TRACK_SCOPE_CATALOG_MEDIA3_EPISODE = "MEDIA3_EPISODE_SELECTED_TRACK"
internal const val VIDEO_TRACK_OBSERVATION_TTL_MS = 30L * 24L * 60L * 60L * 1_000L

internal fun MediaEntry.withObservedVideoTrack(observation: VideoTrackObservation): MediaEntry = copy(
    observedVideoWidth = observation.width,
    observedVideoHeight = observation.height,
    videoTrackObservedAt = observation.updatedAt,
    videoTrackVerificationScope = observation.verificationScope,
)

internal fun Episode.withObservedVideoTrack(observation: VideoTrackObservation): Episode = copy(
    observedVideoWidth = observation.width,
    observedVideoHeight = observation.height,
    videoTrackObservedAt = observation.updatedAt,
    videoTrackVerificationScope = observation.verificationScope,
)

/**
 * Applies a live report only when it changes what the entry shows. A preview reports again on
 * every bitrate-only or adaptive switch and on each revisit; rewriting identical dimensions made
 * every browse surface re-prepare its cards while the preview started. A preview sample expires
 * after [PREVIEW_VIDEO_OBSERVATION_TTL_MS], so its timestamp is still refreshed well before then.
 */
internal fun MediaEntry.withChangedObservedVideoTrack(observation: VideoTrackObservation): MediaEntry =
    if (carriesObservedVideoTrack(observedVideoWidth, observedVideoHeight, videoTrackObservedAt,
            videoTrackVerificationScope, observation)
    ) this else withObservedVideoTrack(observation)

internal fun Episode.withChangedObservedVideoTrack(observation: VideoTrackObservation): Episode =
    if (carriesObservedVideoTrack(observedVideoWidth, observedVideoHeight, videoTrackObservedAt,
            videoTrackVerificationScope, observation)
    ) this else withObservedVideoTrack(observation)

private fun carriesObservedVideoTrack(
    width: Int?,
    height: Int?,
    observedAt: Long?,
    scope: String,
    observation: VideoTrackObservation,
): Boolean = width == observation.width && height == observation.height &&
    scope == observation.verificationScope &&
    (scope != MEDIA3_PREVIEW_SOURCE || observedAt != null &&
        observation.updatedAt - observedAt in 0L until PREVIEW_VIDEO_OBSERVATION_TTL_MS / 3)

private fun videoMediaObservationKey(mediaId: String): String? = mediaId
    .trim()
    .takeIf { it.isNotBlank() && it.length <= MAX_MEDIA_ID_LENGTH }
    ?.let { value -> trackObservationFingerprint(value.toByteArray(Charsets.UTF_8)) }

private fun encodeObservations(observations: Collection<StoredVideoTrackObservation>): String =
    buildString {
        append(VIDEO_STORAGE_VERSION)
        observations.forEach { observation ->
            append('\n')
            append(observation.mediaKey)
            append('|')
            append(observation.streamFingerprint)
            append('|')
            append(observation.updatedAt)
            append('|')
            append(observation.width)
            append('|')
            append(observation.height)
            append('|')
            append(observation.verificationScope)
        }
    }

private fun decodeObservations(raw: String?): List<StoredVideoTrackObservation> {
    if (raw.isNullOrBlank() || raw.length > MAX_VIDEO_PERSISTED_LENGTH) return emptyList()
    val lines = raw.lineSequence().toList()
    if (lines.firstOrNull() != VIDEO_STORAGE_VERSION) return emptyList()
    return lines.drop(1).take(MAX_VIDEO_DECODED_ENTRIES).mapNotNull { line ->
        val fields = line.split('|')
        if (fields.size != 6) return@mapNotNull null
        val mediaKey = fields[0].takeIf(SHA_256_REGEX::matches) ?: return@mapNotNull null
        val fingerprint = fields[1].takeIf(SHA_256_REGEX::matches) ?: return@mapNotNull null
        val updatedAt = fields[2].toLongOrNull()?.takeIf { it >= 0L } ?: return@mapNotNull null
        val width = fields[3].toIntOrNull()?.takeIf { it in 1..MAX_VIDEO_DIMENSION } ?: return@mapNotNull null
        val height = fields[4].toIntOrNull()?.takeIf { it in 1..MAX_VIDEO_DIMENSION } ?: return@mapNotNull null
        val scope = fields[5].takeIf(SAFE_VIDEO_SCOPE::matches) ?: return@mapNotNull null
        StoredVideoTrackObservation(mediaKey, fingerprint, width, height, updatedAt, scope)
    }
}

private const val VIDEO_STORAGE_VERSION = "OPENIPTV_VIDEO_TRACK_OBSERVATIONS_V1"
private const val VIDEO_OBSERVATION_REFRESH_INTERVAL_MS = 60_000L
private const val MAX_MEDIA_ID_LENGTH = 512
private const val MAX_VIDEO_DIMENSION = 16_384
private const val MAX_VIDEO_PERSISTED_LENGTH = 128 * 1_024
private const val MAX_VIDEO_DECODED_ENTRIES = 1_024
private const val TRUSTED_CATALOG_FINGERPRINT = "0000000000000000000000000000000000000000000000000000000000000000"
private val SAFE_VIDEO_SCOPE = Regex("^[A-Z0-9_]{1,32}$")
private val SHA_256_REGEX = Regex("^[a-f0-9]{64}$")
private val TRUSTED_CATALOG_VIDEO_SCOPES = setOf(
    VIDEO_TRACK_SCOPE_CATALOG_MEDIA3,
    VIDEO_TRACK_SCOPE_CATALOG_MEDIA3_EPISODE,
    MEDIA3_MANIFEST_SOURCE,
    MEDIA3_SINGLE_RENDITION_SOURCE,
)
