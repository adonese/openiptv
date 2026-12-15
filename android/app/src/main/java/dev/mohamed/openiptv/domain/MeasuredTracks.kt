package dev.mohamed.openiptv.domain

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/*
 * Measured track facts for one copy of a title: its picture size and the audio and selectable
 * subtitle tracks its container lists. They come from a header-only read of the copy (Media3
 * MetadataRetriever, no frames decoded) or from the catalog, which keeps what devices measured.
 * A null list is unknown; an empty list was measured to hold no tracks.
 */

/** The catalog's evidence label for a header-only read. */
internal const val MEDIA3_HEADER_READ_SOURCE = "MEDIA3_HEADER_READ"

/** The catalog returns at most this many tracks per list and rejects more. */
internal const val MAX_OBSERVED_TRACKS = 64

/** A copy measured within this window is not read again; the catalog expires the lists after it. */
internal const val MEASURED_TRACKS_TTL_MS = 30L * 24 * 60 * 60 * 1000

/** Flattened into [MediaEntry.metadata] so older local schemas keep the catalog's lists. */
internal const val METADATA_AUDIO_TRACKS = "openiptv:video_audio_tracks"
internal const val METADATA_SUBTITLE_TRACKS = "openiptv:video_subtitle_tracks"
internal const val METADATA_TRACKS_OBSERVED_AT = "openiptv:video_tracks_observed_at"

data class MeasuredAudioTrack(val language: String = "", val default: Boolean = false)

data class MeasuredSubtitleTrack(
    val language: String = "",
    val default: Boolean = false,
    val forced: Boolean = false,
)

data class MeasuredTracks(
    val width: Int? = null,
    val height: Int? = null,
    val audio: List<MeasuredAudioTrack>? = null,
    val subtitles: List<MeasuredSubtitleTrack>? = null,
)

/** One track as a container header lists it, independent of Media3 so the rules stay testable. */
internal data class ContainerTrack(
    val kind: Kind,
    val language: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val default: Boolean = false,
    val forced: Boolean = false,
) {
    enum class Kind { VIDEO, AUDIO, TEXT, OTHER }
}

/**
 * The widest video track gives the picture size; every audio and text track is listed in
 * container order. Languages are lower-case tags ("en", "pt-br"); "und" and labels that are not a
 * tag become unknown, as the catalog stores them. Lists are bounded like the catalog's.
 */
internal fun List<ContainerTrack>.measuredTracks(): MeasuredTracks {
    val video = filter { it.kind == ContainerTrack.Kind.VIDEO && it.width > 0 && it.height > 0 }
        .maxByOrNull { it.width.toLong() * it.height }
    return MeasuredTracks(
        width = video?.width,
        height = video?.height,
        audio = filter { it.kind == ContainerTrack.Kind.AUDIO }
            .map { MeasuredAudioTrack(normalizedTrackLanguage(it.language), it.default) }
            .take(MAX_OBSERVED_TRACKS),
        subtitles = filter { it.kind == ContainerTrack.Kind.TEXT }
            .map { MeasuredSubtitleTrack(normalizedTrackLanguage(it.language), it.default, it.forced) }
            .take(MAX_OBSERVED_TRACKS),
    )
}

/** The catalog's rule: trimmed, lower case, "_" as "-", at most 35 of a-z, 0-9 and "-"; "und" is unknown. */
internal fun normalizedTrackLanguage(raw: String?): String {
    val value = raw.orEmpty().trim().lowercase(Locale.ROOT).replace('_', '-')
    if (value.isEmpty() || value == "und" || value.length > 35) return ""
    return value.takeIf { tag -> tag.all { it in 'a'..'z' || it in '0'..'9' || it == '-' } }.orEmpty()
}

internal fun List<MeasuredAudioTrack>.audioTracksJson(): JSONArray = JSONArray().apply {
    forEach { track ->
        put(JSONObject().apply {
            if (track.language.isNotEmpty()) put("language", track.language)
            put("default", track.default)
        })
    }
}

internal fun List<MeasuredSubtitleTrack>.subtitleTracksJson(): JSONArray = JSONArray().apply {
    forEach { track ->
        put(JSONObject().apply {
            if (track.language.isNotEmpty()) put("language", track.language)
            put("default", track.default)
            put("forced", track.forced)
        })
    }
}

internal fun JSONArray.audioTracks(): List<MeasuredAudioTrack> = (0 until length()).mapNotNull { index ->
    optJSONObject(index)?.let { MeasuredAudioTrack(normalizedTrackLanguage(it.optString("language")), it.optBoolean("default")) }
}.take(MAX_OBSERVED_TRACKS)

internal fun JSONArray.subtitleTracks(): List<MeasuredSubtitleTrack> = (0 until length()).mapNotNull { index ->
    optJSONObject(index)?.let {
        MeasuredSubtitleTrack(normalizedTrackLanguage(it.optString("language")), it.optBoolean("default"), it.optBoolean("forced"))
    }
}.take(MAX_OBSERVED_TRACKS)

/** The catalog's measured lists for this copy, or null when it has none current. */
internal fun MediaEntry.catalogMeasuredTracks(): MeasuredTracks? {
    val audio = metadata[METADATA_AUDIO_TRACKS]?.let { runCatching { JSONArray(it).audioTracks() }.getOrNull() }
    val subtitles = metadata[METADATA_SUBTITLE_TRACKS]?.let { runCatching { JSONArray(it).subtitleTracks() }.getOrNull() }
    if (audio == null && subtitles == null) return null
    return MeasuredTracks(observedVideoWidth, observedVideoHeight, audio, subtitles)
}

/** A copy measured within 30 days needs no header read. */
internal fun MediaEntry.hasCurrentMeasuredTracks(nowMs: Long): Boolean {
    val observedAt = metadata[METADATA_TRACKS_OBSERVED_AT]?.toLongOrNull() ?: return false
    return catalogMeasuredTracks() != null && nowMs - observedAt in 0 until MEASURED_TRACKS_TTL_MS
}
