@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil

/** A small preview may use a single hardware HD track, but must not decode UHD or software HD. */
internal fun previewVideoExceedsBudget(format: Format, hardwareAccelerated: Boolean?): Boolean {
    val longEdge = maxOf(format.width, format.height)
    val shortEdge = minOf(format.width, format.height)
    return longEdge > 1920 || shortEdge > 1080 ||
        (hardwareAccelerated == false && (longEdge > 1280 || shortEdge > 720))
}

/** Unknown codec metadata stays eligible until the selected input format/decoder is available. */
internal fun previewVideoHardwareAcceleration(
    context: Context,
    format: Format,
    decoderName: String? = null,
): Boolean? {
    val mime = format.sampleMimeType ?: MimeTypes.getVideoMediaMimeType(format.codecs) ?: return null
    return runCatching {
        val videoFormat = format.buildUpon()
            .setSampleMimeType(mime)
            .setCodecs(Util.getCodecsOfType(format.codecs, C.TRACK_TYPE_VIDEO))
            .build()
        val decoders = MediaCodecUtil.getDecoderInfosSoftMatch(MediaCodecSelector.DEFAULT, videoFormat, false, false)
        if (decoderName != null) {
            decoders.firstOrNull { it.name == decoderName }?.hardwareAccelerated
        } else {
            decoders.any { it.hardwareAccelerated && it.isFormatSupported(context, videoFormat) }
        }
    }.getOrNull()
}

internal fun previewVideoExceedsDeviceBudget(context: Context, format: Format, decoderName: String? = null): Boolean {
    if (previewVideoExceedsBudget(format, hardwareAccelerated = null)) return true
    if (!previewVideoExceedsBudget(format, hardwareAccelerated = false)) return false
    return previewVideoExceedsBudget(format, previewVideoHardwareAcceleration(context, format, decoderName))
}
