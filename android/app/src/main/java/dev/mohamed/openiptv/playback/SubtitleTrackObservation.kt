@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import androidx.media3.common.C
import androidx.media3.common.Tracks
import dev.mohamed.openiptv.data.normalizeSubtitleTrackLanguage

internal data class SelectableSubtitleTrackSet(
    val trackCount: Int,
    val languages: Set<String>,
)

/** A null result means no supported text track was observed; it does not imply burned-in text. */
internal fun Tracks.selectableSubtitleTracks(): SelectableSubtitleTrackSet? =
    selectableSubtitleTracks(
        groups.asSequence()
            .filter { group -> group.type == C.TRACK_TYPE_TEXT }
            .flatMap { group ->
                (0 until group.length).asSequence().map { index ->
                    group.isTrackSupported(index) to group.getTrackFormat(index).language
                }
            }
            .toList(),
    )

internal fun selectableSubtitleTracks(
    tracks: Iterable<Pair<Boolean, String?>>,
): SelectableSubtitleTrackSet? {
    val supportedTracks = tracks.filter { (supported, _) -> supported }
    if (supportedTracks.isEmpty()) return null
    return SelectableSubtitleTrackSet(
        trackCount = supportedTracks.size,
        languages = supportedTracks.mapNotNull { (_, language) ->
            normalizeSubtitleTrackLanguage(language)
        }.toSortedSet(),
    )
}
