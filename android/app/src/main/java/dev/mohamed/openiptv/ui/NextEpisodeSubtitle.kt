package dev.mohamed.openiptv.ui

import androidx.media3.common.C
import androidx.media3.common.Tracks
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.nextEpisodeIndex
import dev.mohamed.openiptv.subtitle.SubtitleMediaIdentity
import dev.mohamed.openiptv.subtitle.SubtitleMediaType
import dev.mohamed.openiptv.subtitle.SubtitleTranslationErrorCode
import dev.mohamed.openiptv.subtitle.SubtitleTranslationException

internal data class NextEpisodeSubtitle(val mediaId: String, val identity: SubtitleMediaIdentity)

internal fun PlaybackSpec.nextEpisodeSubtitle(): NextEpisodeSubtitle? {
    if (isLive || isOneOff || parentSeriesMediaId == null) return null
    val identity = subtitleIdentity?.takeIf { it.type == SubtitleMediaType.EPISODE } ?: return null
    val index = episodeQueue.indexOfFirst { it.id == mediaId }.takeIf { it >= 0 } ?: return null
    val next = nextEpisodeIndex(episodeQueue, index, skipFillerEpisodes)?.let(episodeQueue::get) ?: return null
    if (next.id == mediaId || next.seasonNumber < 0 || next.episodeNumber < 0) return null
    return NextEpisodeSubtitle(
        next.id,
        identity.copy(
            seasonNumber = next.seasonNumber,
            episodeNumber = next.episodeNumber,
            runtimeMs = next.durationMs?.takeIf { it > 0L },
        ),
    )
}

/** One playback attempt the viewer has really watched, with the audio language the player reported. */
internal data class EpisodeSubtitleDemand(val mediaId: String, val playbackAttempt: Long, val audioLanguage: String?)

/** The account's daily translations are used up; preparing more would only be refused. */
internal fun Throwable.isSubtitleTranslationLimit(): Boolean =
    (this is AccountCatalogHttpException && statusCode == 429) ||
        (this is SubtitleTranslationException && code == SubtitleTranslationErrorCode.LIMIT)

/** The catalog's limit is a rolling 24 hours; a few hours' pause leaves what is left for the viewer. */
internal const val NEXT_EPISODE_TRANSLATION_LIMIT_PAUSE_MS = 6L * 60L * 60L * 1_000L

/** The language tag of the audio track the player is playing, or null when the stream names none. */
internal fun Tracks.selectedAudioLanguage(): String? = groups.firstNotNullOfOrNull { group ->
    if (group.type != C.TRACK_TYPE_AUDIO) null
    else (0 until group.length).firstOrNull(group::isTrackSelected)?.let { group.getTrackFormat(it).language }
}?.takeIf(String::isNotBlank)
