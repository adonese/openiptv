@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.hls.HlsManifest
import dev.mohamed.openiptv.domain.MEDIA3_MANIFEST_SOURCE

/** Reads only metadata the preview player already loaded. Never fetches or selects a variant. */
internal fun Player.previewStreamQuality(selectedFormat: Format?): PreviewVideoQuality? {
    val manifest = currentManifest
    val formats = when (manifest) {
        is HlsManifest -> manifest.multivariantPlaylist.variants.map { it.format }.filter(::isPreviewVideoVariant)
        is DashManifest -> if (manifest.periodCount > 0) {
            manifest.getPeriod(currentPeriodIndex.coerceIn(0, manifest.periodCount - 1))
                .adaptationSets.filter { it.type == C.TRACK_TYPE_VIDEO }
                .flatMap { it.representations }.map { it.format }
        } else emptyList()
        else -> emptyList()
    }.filter { it.roleFlags and C.ROLE_FLAG_TRICK_PLAY == 0 }
    if (formats.any { it.width > 0 && it.height > 0 }) {
        return advertisedPreviewQuality(formats)
    }
    // An adaptive manifest with unknown dimensions cannot establish the source's maximum.
    if (formats.size > 1 || manifest is DashManifest) return null
    val videoTracks = currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.sumOf { it.length }
    if (videoTracks > 1) return null
    return selectedFormat?.let {
        PreviewVideoQuality.from(it.width, it.height, it.frameRate, it.averageBitrate)
    }
}

internal fun advertisedPreviewQuality(formats: List<Format>): PreviewVideoQuality? {
    if (formats.isEmpty() || formats.any { it.width !in 1..16_384 || it.height !in 1..16_384 }) return null
    val highest = formats.maxWithOrNull(compareBy<Format> { it.width.toLong() * it.height }
        .thenBy { it.averageBitrate }) ?: return null
    return PreviewVideoQuality.from(highest.width, highest.height, highest.frameRate,
        highest.averageBitrate, MEDIA3_MANIFEST_SOURCE)
}

/** Keep unknown variants conservative, but exclude explicitly audio-only alternatives. */
internal fun isPreviewVideoVariant(format: Format): Boolean =
    format.width > 0 || format.height > 0 || MimeTypes.getVideoMediaMimeType(format.codecs) != null ||
        MimeTypes.getAudioMediaMimeType(format.codecs) == null
