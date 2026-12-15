package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.domain.MEDIA3_MANIFEST_SOURCE
import dev.mohamed.openiptv.domain.MEDIA3_SINGLE_RENDITION_SOURCE
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.playerVideoQualityLabel
import java.util.Locale

/** Source quality learned through the existing preview connection, independent of playback selection. */
@ConsistentCopyVisibility
internal data class PreviewVideoQuality private constructor(
    val width: Int,
    val height: Int,
    val frameRate: Float?,
    val bitrate: Int?,
    val source: String,
) {
    val label: String
        get() = buildList {
            add(if (source == MEDIA3_MANIFEST_SOURCE) "Available up to" else "Stream")
            playerVideoQualityLabel(width, height)?.let(::add)
            frameRate?.let { add("${decimal(it.toDouble())} fps") }
            bitrate?.let { add("${decimal(it / 1_000_000.0)} Mbps") }
        }.joinToString(" · ")

    companion object {
        fun from(width: Int, height: Int, frameRate: Float = -1f, bitrate: Int = -1, source: String = MEDIA3_SINGLE_RENDITION_SOURCE): PreviewVideoQuality? {
            if (width !in 1..16_384 || height !in 1..16_384) return null
            return PreviewVideoQuality(
                width,
                height,
                frameRate.takeIf { it.isFinite() && it > 0f && it <= 240f },
                bitrate.takeIf { it > 0 },
                source,
            )
        }
    }
}

/** No observation may cross a focus token, a media item, or an unrendered/finished preview. */
internal fun DiscoveryPreviewState.acceptsQualityObservation(token: Long, playerMediaId: String?): Boolean =
    this is DiscoveryPreviewState.Playing && this.token == token &&
        playerMediaId == "preview:${descriptor.mediaId}"

/** A separate trailer cannot establish the quality of the movie, episode or channel it advertises. */
internal fun PreviewDescriptor.qualityObservationSpec(spec: PlaybackSpec): PlaybackSpec? =
    spec.takeIf { source != PreviewSource.DEDICATED && it.mediaId == "preview:$mediaId" }
        ?.copy(mediaId = mediaId)

private fun decimal(value: Double): String = String.format(Locale.US, "%.2f", value)
    .trimEnd('0').trimEnd('.')
