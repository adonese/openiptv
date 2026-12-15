package dev.mohamed.openiptv.ui

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import java.util.Locale

internal data class PlayerTrackMenuSummary(
    val audio: String = TRACK_MENU_NOT_AVAILABLE,
    val subtitles: String = TRACK_MENU_NOT_AVAILABLE,
)

private const val TRACK_MENU_NOT_AVAILABLE = "Not available"

/** Observed tracks are a snapshot, not a promise about provider support or discovery completion. */
internal fun playerTrackMenuSummary(
    tracks: Tracks?,
    textDisabled: Boolean = false,
    onlineSubtitlesActive: Boolean = false,
    onlineSubtitleLanguage: String? = null,
    onlineSearchAvailable: Boolean = false,
): PlayerTrackMenuSummary {
    fun selected(type: Int): Format? = tracks?.groups?.firstNotNullOfOrNull { group ->
        if (group.type != type) null else (0 until group.length)
            .firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat)
    }
    fun count(type: Int): Int = tracks?.groups?.sumOf { group ->
        if (group.type == type) (0 until group.length).count(group::isTrackSupported) else 0
    } ?: 0
    val audioCount = count(C.TRACK_TYPE_AUDIO)
    val audio = when {
        tracks == null -> TRACK_MENU_NOT_AVAILABLE
        audioCount == 0 -> "None"
        else -> selected(C.TRACK_TYPE_AUDIO)?.let { trackMenuLanguage(it.language) } ?: countLabel(audioCount, "track")
    }
    val subtitleState = when {
        onlineSubtitlesActive -> listOfNotNull(trackMenuLanguage(onlineSubtitleLanguage), "Online").joinToString(" · ")
        tracks == null -> null
        textDisabled -> "Off"
        selected(C.TRACK_TYPE_TEXT) != null -> trackMenuLanguage(selected(C.TRACK_TYPE_TEXT)?.language) ?: "On"
        !tracks.isEmpty -> "Off"
        else -> null
    }
    val subtitleAvailability = when {
        tracks == null -> TRACK_MENU_NOT_AVAILABLE
        count(C.TRACK_TYPE_TEXT) > 0 || onlineSubtitlesActive -> null
        onlineSearchAvailable -> "Online search available"
        subtitleState == null -> "None"
        else -> null
    }
    return PlayerTrackMenuSummary(
        audio = audio,
        subtitles = listOfNotNull(subtitleState, subtitleAvailability).joinToString(" · "),
    )
}

/** The language a track names, in the viewer's language ("English", "Portuguese (Brazil)"); null for none or "und". */
internal fun trackMenuLanguage(language: String?): String? {
    val tag = language?.trim()?.takeIf { it.isNotEmpty() && it.lowercase(Locale.ROOT) !in setOf("und", "zxx") }
        ?: return null
    // An unknown code comes back as itself, lower-cased; the tag as given reads no worse.
    return Locale.forLanguageTag(tag.replace('_', '-')).getDisplayName(Locale.getDefault())
        .takeIf { it.isNotBlank() && !it.equals(tag, ignoreCase = true) } ?: tag
}
