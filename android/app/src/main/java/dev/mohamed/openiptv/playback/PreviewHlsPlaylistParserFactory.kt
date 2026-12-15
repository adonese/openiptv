@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.content.Context
import androidx.media3.common.ParserException
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.ParsingLoadable

/** HLS preparation uses the first variant before the track selector is consulted. */
internal class PreviewHlsPlaylistParserFactory(private val context: Context) : HlsPlaylistParserFactory {
    private val delegate = DefaultHlsPlaylistParserFactory()
    @Volatile private var initialMasterAccepted = false

    override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> =
        lowestFirst(delegate.createPlaylistParser())

    override fun createPlaylistParser(
        multivariantPlaylist: HlsMultivariantPlaylist,
        previousMediaPlaylist: HlsMediaPlaylist?,
    ): ParsingLoadable.Parser<HlsPlaylist> =
        lowestFirst(delegate.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist))

    private fun lowestFirst(parser: ParsingLoadable.Parser<HlsPlaylist>) =
        ParsingLoadable.Parser<HlsPlaylist> { uri, input ->
            val playlist = parser.parse(uri, input)
            if (playlist is HlsMultivariantPlaylist) {
                // HLS opens a variant before track selection. Reject an expensive-only master
                // here, so it cannot download UHD segments or run muted software video for 15s.
                val (affordable, expensive) = playlist.variants.partition { variant ->
                    !isPreviewVideoVariant(variant.format) || !previewVideoExceedsDeviceBudget(context, variant.format)
                }
                if (!initialMasterAccepted && expensive.isNotEmpty() && affordable.none { isPreviewVideoVariant(it.format) }) {
                    throw ParserException.createForUnsupportedContainerFeature("Preview video exceeds device budget")
                }
                // Later master updates may belong to a live player promoted to full playback.
                // The coordinator guards changed formats only while it still owns the preview.
                initialMasterAccepted = true
                val order: Comparator<HlsMultivariantPlaylist.Variant> = compareBy(previewHlsFormatOrder) { it.format }
                // Keep every rendition in the manifest for quality observation and live promotion.
                val variants = affordable.sortedWith(order) + expensive.sortedWith(order)
                HlsMultivariantPlaylist(
                    playlist.baseUri, playlist.tags, variants, playlist.videos, playlist.audios,
                    playlist.subtitles, playlist.closedCaptions, playlist.muxedAudioFormat,
                    playlist.muxedCaptionFormats, playlist.hasIndependentSegments,
                    playlist.variableDefinitions, playlist.sessionKeyDrmInitData,
                )
            } else playlist
        }
}

internal val previewHlsFormatOrder: Comparator<Format> =
    compareBy<Format> { !isPreviewVideoVariant(it) }
        .thenBy { it.roleFlags and C.ROLE_FLAG_TRICK_PLAY != 0 }
        .thenBy { it.bitrate.takeIf { value -> value > 0 } ?: Int.MAX_VALUE }
        .thenBy { it.width.toLong() * it.height }
