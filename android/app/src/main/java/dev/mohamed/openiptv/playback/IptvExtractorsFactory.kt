@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.net.Uri
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.BundledHlsMediaChunkExtractor
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import java.io.EOFException

private const val IPTV_TS_FLAGS = DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS or
    DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES

private class DolbyTsPayloadReaderFactory(
    private val delegate: DefaultTsPayloadReaderFactory,
) : TsPayloadReader.Factory by delegate {
    override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? =
        when (streamType) {
            TsExtractor.TS_STREAM_TYPE_AC3, TsExtractor.TS_STREAM_TYPE_E_AC3 ->
                PesReader(ResilientAc3Reader(esInfo.language, esInfo.roleFlags))
            else -> delegate.createPayloadReader(streamType, esInfo)
        }
}

/** Replace only the TS audio reader; preserve Media3's other container extractors. */
internal class IptvExtractorsFactory(
    private val delegate: ExtractorsFactory = DefaultExtractorsFactory().setTsExtractorFlags(IPTV_TS_FLAGS),
    /** Main playback only: record embedded text-track lines for live translation. */
    private val tapSubtitleCues: Boolean = false,
) : ExtractorsFactory by delegate {
    private var subtitles: SubtitleParser.Factory = DefaultSubtitleParserFactory()
    private var transcodeText = true

    override fun createExtractors(): Array<Extractor> = createExtractors(Uri.EMPTY, emptyMap())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val cueSink = if (tapSubtitleCues && transcodeText) {
            EmbeddedSubtitleCueStoreSink(EmbeddedSubtitleCues.generation())
        } else null
        return delegate.createExtractors(uri, responseHeaders).map { extractor ->
            val adjusted = if (extractor is TsExtractor) {
                TsExtractor(
                    TsExtractor.MODE_SINGLE_PMT,
                    if (transcodeText) 0 else TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                    subtitles, TimestampAdjuster(0),
                    DolbyTsPayloadReaderFactory(DefaultTsPayloadReaderFactory(IPTV_TS_FLAGS)),
                    TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES,
                )
            } else extractor
            if (cueSink != null) CueTapExtractor(adjusted, cueSink) else adjusted
        }.toTypedArray()
    }

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory = apply {
        subtitles = subtitleParserFactory
        delegate.setSubtitleParserFactory(subtitleParserFactory)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.ExperimentalApi::class)
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun experimentalSetTextTrackTranscodingEnabled(enabled: Boolean): ExtractorsFactory = apply {
        transcodeText = enabled
        delegate.experimentalSetTextTrackTranscodingEnabled(enabled)
    }
}

/** Apply the same reader to TS HLS segments, retaining the normal fallback for fMP4 and packed audio. */
internal class IptvHlsExtractorFactory(
    private val delegate: HlsExtractorFactory = DefaultHlsExtractorFactory(),
) : HlsExtractorFactory by delegate {
    private var subtitles: SubtitleParser.Factory = DefaultSubtitleParserFactory()
    private var transcodeText = false

    override fun createExtractor(
        uri: Uri, format: Format, muxedCaptionFormats: List<Format>?,
        timestampAdjuster: TimestampAdjuster, responseHeaders: Map<String, List<String>>,
        sniffingExtractorInput: ExtractorInput, playerId: PlayerId,
    ): HlsMediaChunkExtractor {
        // Preserve HLS video/caption defaults; only the Dolby payload reader changes.
        var flags = DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM
        if (muxedCaptionFormats != null) flags = flags or DefaultTsPayloadReaderFactory.FLAG_OVERRIDE_CAPTION_DESCRIPTORS
        val captions = muxedCaptionFormats ?: listOf(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_CEA608).build())
        format.codecs?.takeIf { it.isNotEmpty() }?.let { codecs ->
            if (!MimeTypes.containsCodecsCorrespondingToMimeType(codecs, MimeTypes.AUDIO_AAC)) {
                flags = flags or DefaultTsPayloadReaderFactory.FLAG_IGNORE_AAC_STREAM
            }
            if (!MimeTypes.containsCodecsCorrespondingToMimeType(codecs, MimeTypes.VIDEO_H264)) {
                flags = flags or DefaultTsPayloadReaderFactory.FLAG_IGNORE_H264_STREAM
            }
        }
        val extractor = TsExtractor(
            TsExtractor.MODE_HLS,
            if (transcodeText) 0 else TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
            if (transcodeText) subtitles else SubtitleParser.Factory.UNSUPPORTED,
            timestampAdjuster, DolbyTsPayloadReaderFactory(DefaultTsPayloadReaderFactory(flags, captions)),
            TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES,
        )
        val transportStream = try {
            sniffingExtractorInput.resetPeekPosition()
            extractor.sniff(sniffingExtractorInput)
        } catch (_: EOFException) {
            false
        } finally {
            sniffingExtractorInput.resetPeekPosition()
        }
        if (transportStream) {
            // TS extractors are reused across segments. Subtitle parsing is configured
            // on the TS extractor itself; this wrapper's packed-audio recreation is unused.
            return BundledHlsMediaChunkExtractor(extractor, format, timestampAdjuster)
        }
        return delegate.createExtractor(uri, format, muxedCaptionFormats, timestampAdjuster, responseHeaders, sniffingExtractorInput, playerId)
    }

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): HlsExtractorFactory = apply {
        subtitles = subtitleParserFactory
        delegate.setSubtitleParserFactory(subtitleParserFactory)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.ExperimentalApi::class)
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun experimentalParseSubtitlesDuringExtraction(enabled: Boolean): HlsExtractorFactory = apply {
        transcodeText = enabled
        delegate.experimentalParseSubtitlesDuringExtraction(enabled)
    }
}
