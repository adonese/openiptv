package dev.mohamed.openiptv.recording

import dev.mohamed.openiptv.core.HlsParser
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import okhttp3.Response

internal fun recordingByteRangeHeaders(
    headers: Map<String, String>,
    range: HlsParser.ByteRange,
): Map<String, String> = recordingIdentityHeaders(headers) +
    ("Range" to "bytes=${range.offset}-${range.endExclusive - 1L}")

internal fun recordingIdentityHeaders(headers: Map<String, String>): Map<String, String> =
    headers.filterKeys {
        !it.equals("Range", ignoreCase = true) &&
            !it.equals("If-Range", ignoreCase = true) &&
            !it.equals("Accept-Encoding", ignoreCase = true)
    } + ("Accept-Encoding" to "identity")

/**
 * Consumes only the requested HLS subresource. A 200 response starts at byte zero;
 * a 206 response must describe exactly the requested range (RFC 9110, 14.4/15.3.7).
 * Prefix bytes from an ignored Range request are discarded using the same fixed buffer.
 * The caller owns the response and must close it, including the unread tail of a 200.
 */
internal fun copyRecordingByteRange(
    response: Response,
    range: HlsParser.ByteRange,
    isActive: () -> Boolean,
    consume: (ByteArray, Int) -> Unit,
) {
    requireIdentityEncoding(response)
    val body = response.body ?: throw IOException("Empty HLS byte-range response")
    val bodyLength = body.contentLength()
    val prefixLength = when (response.code) {
        200 -> {
            if (bodyLength >= 0L && bodyLength < range.endExclusive) {
                throw IOException("HLS resource is shorter than its requested byte range")
            }
            range.offset
        }
        206 -> {
            requireMatchingContentRange(response, range)
            if (bodyLength >= 0L && bodyLength != range.length) {
                throw IOException("HLS byte-range response has an unexpected length")
            }
            0L
        }
        else -> throw IOException("Unexpected HTTP status for HLS byte range: ${response.code}")
    }
    val input = body.byteStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 4)
    readRecordingBytes(input, prefixLength, buffer, isActive) { _, _ -> Unit }
    readRecordingBytes(input, range.length, buffer, isActive, consume)
    if (response.code == 206) {
        ensureRecordingReadActive(isActive)
        if (input.read() != -1) throw IOException("HLS byte-range response has extra data")
    }
}

/** HLS identity AES-128 key files contain exactly 16 octets (RFC 8216, 5.1). */
internal fun readRecordingAes128Key(response: Response, isActive: () -> Boolean): ByteArray {
    requireIdentityEncoding(response)
    if (response.code != 200) throw IOException("Unexpected HTTP status for HLS key: ${response.code}")
    val body = response.body ?: throw IOException("Empty HLS AES-128 key response")
    val bodyLength = body.contentLength()
    if (bodyLength >= 0L && bodyLength != AES_128_KEY_BYTES.toLong()) {
        throw IOException("HLS AES-128 key must contain exactly 16 bytes")
    }
    val input = body.byteStream()
    val key = ByteArray(AES_128_KEY_BYTES)
    var offset = 0
    while (offset < key.size) {
        ensureRecordingReadActive(isActive)
        val count = input.read(key, offset, key.size - offset)
        if (count < 0) throw IOException("HLS AES-128 key must contain exactly 16 bytes")
        if (count > 0) offset += count
    }
    ensureRecordingReadActive(isActive)
    if (input.read() != -1) throw IOException("HLS AES-128 key must contain exactly 16 bytes")
    return key
}

internal fun copyRecordingResponseBody(
    response: Response,
    isActive: () -> Boolean,
    consume: (ByteArray, Int) -> Unit,
) {
    val input = response.body?.byteStream() ?: throw IOException("Empty HLS resource response")
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 4)
    while (true) {
        ensureRecordingReadActive(isActive)
        val count = input.read(buffer)
        if (count < 0) break
        if (count == 0) continue
        ensureRecordingReadActive(isActive)
        consume(buffer, count)
    }
}

private fun requireIdentityEncoding(response: Response) {
    val encodings = response.headers.values("Content-Encoding").flatMap { it.split(',') }
    if (encodings.any { !it.trim().equals("identity", ignoreCase = true) }) {
        throw IOException("Unexpected content encoding for HLS bytes")
    }
}

private fun requireMatchingContentRange(response: Response, requested: HlsParser.ByteRange) {
    val contentType = response.header("Content-Type").orEmpty().substringBefore(';').trim()
    if (contentType.equals("multipart/byteranges", ignoreCase = true) ||
        contentType.equals("multipart/x-byteranges", ignoreCase = true)
    ) {
        throw IOException("Multipart HLS byte-range responses are unsupported")
    }
    val value = response.headers.values("Content-Range").singleOrNull()
    val match = value?.trim()?.let(CONTENT_RANGE::matchEntire)
        ?: throw IOException("Invalid Content-Range for HLS resource")
    val first = match.groupValues[1].toLongOrNull()
    val last = match.groupValues[2].toLongOrNull()
    val rawLength = match.groupValues[3]
    val completeLength = rawLength.toLongOrNull()
    if (first == null || last == null || last < first ||
        (rawLength != "*" && (completeLength == null || completeLength <= last))
    ) {
        throw IOException("Invalid Content-Range for HLS resource")
    }
    if (first != requested.offset || last != requested.endExclusive - 1L) {
        throw IOException("HLS response does not match its requested byte range")
    }
}

private fun readRecordingBytes(
    input: InputStream,
    length: Long,
    buffer: ByteArray,
    isActive: () -> Boolean,
    consume: (ByteArray, Int) -> Unit,
) {
    var remaining = length
    while (remaining > 0L) {
        ensureRecordingReadActive(isActive)
        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
        if (count < 0) throw IOException("HLS byte-range response ended before the requested bytes")
        if (count == 0) continue
        ensureRecordingReadActive(isActive)
        consume(buffer, count)
        remaining -= count
    }
}

private fun ensureRecordingReadActive(isActive: () -> Boolean) {
    if (!isActive()) throw CancellationException("Recording worker stopped")
}

private const val AES_128_KEY_BYTES = 16
private val CONTENT_RANGE = Regex("bytes[ \\t]+([0-9]+)-([0-9]+)/(\\*|[0-9]+)", RegexOption.IGNORE_CASE)
