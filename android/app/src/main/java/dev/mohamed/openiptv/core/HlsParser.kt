package dev.mohamed.openiptv.core

class HlsParser {
    data class Variant(val uri: String, val bandwidth: Long = 0, val resolution: String = "")
    data class Key(val method: String, val uri: String = "", val iv: String = "")
    data class ByteRange(val offset: Long, val length: Long) {
        init {
            require(offset >= 0L && length > 0L && offset <= Long.MAX_VALUE - length) {
                "Invalid HLS byte range"
            }
        }

        val endExclusive: Long get() = offset + length
    }
    data class InitMap(val uri: String, val byteRange: ByteRange? = null, val key: Key? = null)
    data class Segment(
        val uri: String,
        val durationSeconds: Double = 0.0,
        val key: Key? = null,
        val initMap: InitMap? = null,
        val byteRange: ByteRange? = null,
        val mediaSequence: Long = 0,
        val discontinuitySequence: Long = 0,
        val startsAfterDiscontinuity: Boolean = false,
    ) {
        val initMapUri: String get() = initMap?.uri.orEmpty()
    }
    data class Playlist(
        val variants: List<Variant> = emptyList(),
        val segments: List<Segment> = emptyList(),
        val mediaSequence: Long = 0,
        val targetDurationSeconds: Int = 0,
        val ended: Boolean = false,
        val hasDeltaUpdates: Boolean = false,
        val hasLowLatencyTags: Boolean = false,
        val hasDiscontinuities: Boolean = false,
        /** Separate audio must be muxed; concatenating only the video rendition would be corrupt. */
        val hasExternalAudioRenditions: Boolean = false,
    )

    fun parse(text: String, baseUrl: String): Playlist {
        val lines = text.lineSequence().map(String::trim).filter(String::isNotBlank).toList()
        val variants = mutableListOf<Variant>()
        val segments = mutableListOf<Segment>()
        var pendingVariant: Map<String, String>? = null
        var pendingDuration = 0.0
        var key: Key? = null
        var initMap: InitMap? = null
        var pendingByteRange: String? = null
        var lastRangeUri = ""
        var lastRangeEnd = 0L
        var lastMapRangeUri = ""
        var lastMapRangeEnd = 0L
        var sequence = 0L
        var nextMediaSequence = 0L
        var discontinuityBase = 0L
        var discontinuityCount = 0L
        var pendingDiscontinuity = false
        var target = 0
        var ended = false
        var hasDeltaUpdates = false
        var hasLowLatencyTags = false
        var hasDiscontinuities = false
        var hasExternalAudioRenditions = false

        lines.forEach { line ->
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> pendingVariant = attrs(line.substringAfter(':'))
                line.startsWith("#EXT-X-MEDIA:") -> {
                    val values = attrs(line.substringAfter(':'))
                    if (values["TYPE"].equals("AUDIO", ignoreCase = true) && values["URI"].orEmpty().trim('"').isNotBlank()) {
                        hasExternalAudioRenditions = true
                    }
                }
                line.startsWith("#EXTINF:") -> pendingDuration = line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    sequence = line.substringAfter(':').toLongOrNull() ?: 0
                    nextMediaSequence = sequence
                }
                line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:") -> {
                    discontinuityBase = line.substringAfter(':').toLongOrNull() ?: 0
                }
                line == "#EXT-X-DISCONTINUITY" -> {
                    hasDiscontinuities = true
                    pendingDiscontinuity = true
                    discontinuityCount++
                }
                line.startsWith("#EXT-X-SKIP:") -> hasDeltaUpdates = true
                line.startsWith("#EXT-X-PART:") || line.startsWith("#EXT-X-PRELOAD-HINT:") || line.startsWith("#EXT-X-SERVER-CONTROL:") -> {
                    hasLowLatencyTags = true
                }
                line.startsWith("#EXT-X-TARGETDURATION:") -> target = line.substringAfter(':').toIntOrNull() ?: 0
                line.startsWith("#EXT-X-BYTERANGE:") -> pendingByteRange = line.substringAfter(':').trim()
                line.startsWith("#EXT-X-KEY:") -> {
                    val values = attrs(line.substringAfter(':'))
                    key = Key(values["METHOD"].orEmpty(), values["URI"].orEmpty().trim('"'), values["IV"].orEmpty())
                        .takeUnless { it.method.equals("NONE", true) }
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val values = attrs(line.substringAfter(':'))
                    val uri = values["URI"].orEmpty().trim('"')
                    val resolvedUri = UrlTools.resolve(baseUrl, uri)
                    val range = parseByteRange(values["BYTERANGE"]?.trim('"'), resolvedUri, lastMapRangeUri, lastMapRangeEnd)
                    lastMapRangeUri = if (range != null) resolvedUri else ""
                    lastMapRangeEnd = range?.endExclusive ?: 0L
                    initMap = InitMap(resolvedUri, range, resolveKey(baseUrl, key))
                }
                line == "#EXT-X-ENDLIST" -> ended = true
                line.startsWith('#') -> Unit
                else -> {
                    val variant = pendingVariant
                    if (variant != null) {
                        variants += Variant(
                            UrlTools.resolve(baseUrl, line),
                            variant["BANDWIDTH"]?.toLongOrNull() ?: 0,
                            variant["RESOLUTION"].orEmpty(),
                        )
                        pendingVariant = null
                    } else {
                        val resolvedUri = UrlTools.resolve(baseUrl, line)
                        val range = parseByteRange(pendingByteRange, resolvedUri, lastRangeUri, lastRangeEnd)
                        // An omitted offset refers to the immediately preceding segment, not
                        // the last ranged segment seen earlier in the playlist.
                        lastRangeUri = if (range != null) resolvedUri else ""
                        lastRangeEnd = range?.endExclusive ?: 0L
                        segments += Segment(
                            uri = resolvedUri,
                            durationSeconds = pendingDuration,
                            key = resolveKey(baseUrl, key),
                            initMap = initMap,
                            byteRange = range,
                            mediaSequence = nextMediaSequence,
                            discontinuitySequence = discontinuityBase + discontinuityCount,
                            startsAfterDiscontinuity = pendingDiscontinuity,
                        )
                        nextMediaSequence++
                        pendingDuration = 0.0
                        pendingByteRange = null
                        pendingDiscontinuity = false
                    }
                }
            }
        }
        return Playlist(
            variants = variants,
            segments = segments,
            mediaSequence = sequence,
            targetDurationSeconds = target,
            ended = ended,
            hasDeltaUpdates = hasDeltaUpdates,
            hasLowLatencyTags = hasLowLatencyTags,
            hasDiscontinuities = hasDiscontinuities,
            hasExternalAudioRenditions = hasExternalAudioRenditions,
        )
    }

    private fun resolveKey(baseUrl: String, key: Key?): Key? = key
        ?.let { activeKey ->
            if (activeKey.uri.isBlank()) activeKey else activeKey.copy(uri = UrlTools.resolve(baseUrl, activeKey.uri))
        }

    private fun attrs(raw: String): Map<String, String> {
        val output = linkedMapOf<String, String>()
        var start = 0
        var quoted = false
        val tokens = mutableListOf<String>()
        raw.forEachIndexed { index, char ->
            if (char == '"') quoted = !quoted
            if (char == ',' && !quoted) {
                tokens += raw.substring(start, index)
                start = index + 1
            }
        }
        tokens += raw.substring(start)
        tokens.forEach { token ->
            val index = token.indexOf('=')
            if (index > 0) output[token.substring(0, index).trim().uppercase()] = token.substring(index + 1).trim()
        }
        return output
    }

    private fun parseByteRange(raw: String?, uri: String, previousUri: String, previousEnd: Long): ByteRange? {
        if (raw == null) return null
        val parts = raw.trim().split('@', limit = 2)
        fun decimalInteger(value: String): Long {
            require(value.isNotEmpty() && value.all { it in '0'..'9' }) { "Invalid HLS byte range" }
            return requireNotNull(value.toLongOrNull()) { "HLS byte range exceeds the supported offset" }
        }
        val length = decimalInteger(parts[0])
        // An explicitly invalid offset must not silently become an inferred offset.
        val offset = if (parts.size == 2) {
            decimalInteger(parts[1])
        } else {
            previousEnd.takeIf { previousUri == uri && it > 0L }
                ?: throw IllegalArgumentException(
                    "HLS byte range omits an offset without a previous range on the same resource",
                )
        }
        return ByteRange(offset, length)
    }
}
