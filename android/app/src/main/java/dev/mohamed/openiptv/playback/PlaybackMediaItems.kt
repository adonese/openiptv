@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.Util
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.util.Locale

internal data class PlaybackMediaItemTag(val headers: Map<String, String>, val spec: PlaybackSpec? = null)

internal data class PlaybackMediaRequestKey(
    val mediaId: String,
    val uri: String,
    val mimeType: String?,
    val requestHeaders: Map<String, String>,
    val title: String,
    val subtitle: String,
    val artworkUri: String,
    val vodStartPositionMs: Long,
    val durableProgressAllowed: Boolean,
    val playbackAttempt: Long,
)

internal fun PlaybackSpec.playbackMediaRequestKey(): PlaybackMediaRequestKey =
    PlaybackMediaRequestKey(
        mediaId = mediaId,
        uri = uri,
        mimeType = mimeType,
        requestHeaders = playbackRequestHeaders(),
        title = title,
        subtitle = subtitle,
        artworkUri = artworkUri,
        vodStartPositionMs = if (isLive) 0L else startPositionMs.coerceAtLeast(0L),
        durableProgressAllowed = durableProgressAllowed,
        playbackAttempt = playbackAttempt,
    )

internal fun PlaybackSpec.toMediaItem(bufferProfile: BufferProfile = BufferProfile.BALANCED): MediaItem =
    MediaItem.Builder()
        .setMediaId(mediaId)
        .setUri(uri)
        .setMimeType(mimeType)
        .setTag(PlaybackMediaItemTag(playbackRequestHeaders(), streamObservationSpec()))
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setArtworkUri(artworkUri.takeIf(String::isNotBlank)?.toUri())
                .build(),
        )
        .apply {
            if (isLive) {
                setLiveConfiguration(bufferProfile.toLiveConfiguration())
            }
        }
        .build()

internal fun MediaItem.playbackRequestHeaders(runtimeSpec: PlaybackSpec? = null): Map<String, String> {
    val taggedHeaders = (localConfiguration?.tag as? PlaybackMediaItemTag)?.headers.orEmpty()
    if (taggedHeaders.isNotEmpty()) return taggedHeaders
    return runtimeSpec
        ?.takeIf { it.matchesPlaybackMediaItem(this) }
        ?.playbackRequestHeaders()
        .orEmpty()
}

internal fun PlaybackSpec.matchesPlaybackMediaItem(item: MediaItem): Boolean =
    item.mediaId == mediaId && item.localConfiguration?.uri?.toString() == uri

/**
 * [PlayerFactory]'s own HLS branch. Media3 reads the second argument as an extension override, so
 * an item that carries a MIME type (as provider specs do) is left to DefaultMediaSourceFactory.
 */
internal fun MediaItem.takesIptvHlsBranch(): Boolean =
    localConfiguration?.let { Util.inferContentType(it.uri, it.mimeType) == C.CONTENT_TYPE_HLS } == true

/** Whether the player builds an HLS source for this item; anything else plays progressively. */
internal fun MediaItem.playsAsHls(): Boolean =
    takesIptvHlsBranch() ||
        localConfiguration?.let { Util.inferContentTypeForUriAndMimeType(it.uri, it.mimeType) == C.CONTENT_TYPE_HLS } == true

internal fun PlaybackSpec.playbackRequestHeaders(): Map<String, String> =
    headers.toPlaybackRequestHeaders()

internal fun Map<String, String>.toPlaybackRequestHeaders(): Map<String, String> =
    entries.mapNotNull { (name, value) ->
        val cleanName = name.trim()
        val cleanValue = value.trim()
        if (cleanName.isBlank() || cleanValue.isBlank() || cleanName.isBlockedPlaybackHeader()) null else cleanName to cleanValue
    }.toMap()

private fun String.isBlockedPlaybackHeader(): Boolean =
    lowercase(Locale.ROOT) in blockedPlaybackHeaders

private val blockedPlaybackHeaders = setOf(
    "host",
    "connection",
    "content-length",
    "accept-encoding",
    "range",
)

internal fun BufferProfile.toLiveConfiguration(): MediaItem.LiveConfiguration {
    val tuning = when (this) {
        BufferProfile.LOW_LATENCY -> LivePlaybackTuning(
            targetOffsetMs = 4_000L,
            minOffsetMs = 2_000L,
            maxOffsetMs = 10_000L,
            minPlaybackSpeed = 0.97f,
            maxPlaybackSpeed = 1.06f,
        )
        BufferProfile.BALANCED -> LivePlaybackTuning(
            targetOffsetMs = 15_000L,
            minOffsetMs = 8_000L,
            maxOffsetMs = 40_000L,
            minPlaybackSpeed = 0.98f,
            maxPlaybackSpeed = 1.04f,
        )
        BufferProfile.STABLE -> LivePlaybackTuning(
            targetOffsetMs = 30_000L,
            minOffsetMs = 15_000L,
            maxOffsetMs = 75_000L,
            minPlaybackSpeed = 0.99f,
            maxPlaybackSpeed = 1.02f,
        )
    }
    return MediaItem.LiveConfiguration.Builder()
        .setTargetOffsetMs(tuning.targetOffsetMs)
        .setMinOffsetMs(tuning.minOffsetMs)
        .setMaxOffsetMs(tuning.maxOffsetMs)
        .setMinPlaybackSpeed(tuning.minPlaybackSpeed)
        .setMaxPlaybackSpeed(tuning.maxPlaybackSpeed)
        .build()
}

private data class LivePlaybackTuning(
    val targetOffsetMs: Long,
    val minOffsetMs: Long,
    val maxOffsetMs: Long,
    val minPlaybackSpeed: Float,
    val maxPlaybackSpeed: Float,
)

/** Retain only observation identity, avoiding entire browse and episode queues in player tags. */
internal fun PlaybackSpec.streamObservationSpec(): PlaybackSpec = PlaybackSpec(
    mediaId = mediaId, title = title, uri = uri, isLive = isLive,
    progressAccountNamespace = progressAccountNamespace, progressAccountEpoch = progressAccountEpoch,
    selectedEpisodeIndex = selectedEpisodeIndex, parentSeriesMediaId = parentSeriesMediaId,
    progressSourceSnapshot = progressSourceSnapshot,
    playbackAttempt = playbackAttempt, playbackAttemptStartedAt = playbackAttemptStartedAt,
)
