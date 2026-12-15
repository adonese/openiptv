package dev.mohamed.openiptv.recording

import dev.mohamed.openiptv.core.HlsParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingResponseReaderTest {
    @Test
    fun matchingPartialResponseReturnsExactlyTheDeclaredRange() {
        for (completeLength in listOf("256", "*")) {
            val body = testBody(byteArrayOf(10, 11, 12, 13))
            response(206, body, "bytes 100-103/$completeLength").use {
                assertArrayEquals(byteArrayOf(10, 11, 12, 13), readRange(it, range(100, 4)))
            }
        }
    }

    @Test
    fun aWholeResponseWithTheSameLengthAsTheRangeStillStartsAtByteZero() {
        response(200, testBody(byteArrayOf(10, 11, 12, 13))).use {
            assertThrows(IOException::class.java) { readRange(it, range(100, 4)) }
        }
    }

    @Test
    fun ignoredRangeOnAnUnknownHugeResourceReadsOnlyTheNecessaryPrefixAndRange() {
        val source = GeneratedSource(totalBytes = 12L * 1024 * 1024 * 1024)
        response(200, TestBody(source.buffer(), declaredLength = -1L)).use {
            val selected = readRange(it, range(100_000, 4))

            assertArrayEquals(ByteArray(4) { offset -> (100_000L + offset).toByte() }, selected)
            assertTrue("Only the selected range and a bounded read-ahead may be read", source.bytesRead <= 100_004L + 8_192L)
            assertFalse("The ignored-range response must not be drained", source.reachedEnd)
        }
    }

    @Test
    fun unknownLengthWholeResponseMustReachTheRequestedOffsetAndLength() {
        for (size in listOf(6, 101, 103)) {
            response(200, testBody(ByteArray(size), declaredLength = -1L)).use {
                assertThrows(IOException::class.java) { readRange(it, range(100, 4)) }
            }
        }
    }

    @Test
    fun wrongMissingAndMalformedContentRangesAreRejectedBeforeWriting() {
        for (header in listOf(
            null,
            "bytes 0-3/104",
            "bytes 100-102/104",
            "bytes 100-104/105",
            "bytes 103-100/104",
            "bytes 100-103/103",
            "bytes 100-103/-1",
            "bytes 100-103/999999999999999999999",
            "bytes 999999999999999999999-103/*",
            "bytes */104",
            "items 100-103/104",
        )) {
            val output = ByteArrayOutputStream()
            response(206, testBody(ByteArray(4)), header).use {
                assertThrows(IOException::class.java) {
                    copyRecordingByteRange(it, range(100, 4), { true }) { bytes, count -> output.write(bytes, 0, count) }
                }
            }
            assertEquals("Rejected header: $header", 0, output.size())
        }
    }

    @Test
    fun multipartAndDuplicateContentRangesAreRejected() {
        val base = response(206, testBody(ByteArray(4)), "bytes 100-103/104")
        base.newBuilder().header("Content-Type", "multipart/byteranges; boundary=example").build().use {
            assertThrows(IOException::class.java) { readRange(it, range(100, 4)) }
        }
        response(206, testBody(ByteArray(4)), "bytes 100-103/104")
            .newBuilder().addHeader("Content-Range", "bytes 100-103/104").build().use {
                assertThrows(IOException::class.java) { readRange(it, range(100, 4)) }
            }
    }

    @Test
    fun partialResponseLengthMustBeExactEvenWithoutContentLength() {
        for (declaredLength in listOf(-1L, 3L, 5L)) {
            val actualLength = if (declaredLength == -1L) 3 else declaredLength.toInt()
            response(206, testBody(ByteArray(actualLength), declaredLength), "bytes 100-103/104").use {
                assertThrows(IOException::class.java) { readRange(it, range(100, 4)) }
            }
        }
        response(206, testBody(ByteArray(5), declaredLength = -1L), "bytes 100-103/104").use {
            assertThrows(IOException::class.java) { readRange(it, range(100, 4)) }
        }
    }

    @Test
    fun compressedAndUnexpectedSuccessfulStatusesDoNotBecomeRangeBytes() {
        response(206, testBody(ByteArray(4)), "bytes 100-103/104")
            .newBuilder().header("Content-Encoding", "gzip").build().use {
                assertThrows(IOException::class.java) { readRange(it, range(100, 4)) }
            }
        for (status in listOf(201, 203, 204)) {
            response(status, testBody(ByteArray(4))).use {
                assertThrows(IOException::class.java) { readRange(it, range(0, 4)) }
            }
        }
    }

    @Test
    fun cancellationStopsBothDiscardingThePrefixAndWritingTheRange() {
        val source = GeneratedSource(totalBytes = 1_000_000L)
        response(200, TestBody(source.buffer(), -1L)).use {
            assertThrows(CancellationException::class.java) {
                copyRecordingByteRange(it, range(900_000, 4), { source.bytesRead < 8_192L }) { _, _ ->
                    throw AssertionError("The requested range must not be written after cancellation")
                }
            }
            assertTrue(source.bytesRead <= 8_192L)
        }

        val output = ByteArrayOutputStream()
        var active = true
        response(206, testBody(ByteArray(70_000)), "bytes 100-70099/70100").use {
            assertThrows(CancellationException::class.java) {
                copyRecordingByteRange(it, range(100, 70_000), { active }) { bytes, count ->
                    output.write(bytes, 0, count)
                    active = false
                }
            }
        }
        assertTrue(output.size() in 1 until 70_000)
    }

    @Test
    fun aesKeyMustContainExactlySixteenBytesWithKnownOrUnknownLength() {
        val key = ByteArray(16) { it.toByte() }
        for (declaredLength in listOf(16L, -1L)) {
            response(200, testBody(key, declaredLength)).use {
                assertArrayEquals(key, readRecordingAes128Key(it) { true })
            }
        }
        for (size in listOf(0, 15, 17)) {
            for (declaredLength in listOf(size.toLong(), -1L)) {
                response(200, testBody(ByteArray(size), declaredLength)).use {
                    assertThrows(IOException::class.java) { readRecordingAes128Key(it) { true } }
                }
            }
        }
    }

    @Test
    fun oversizedKeyIsRejectedWithoutAllocatingOrDrainingItsResponse() {
        for (declaredLength in listOf(Long.MAX_VALUE, -1L)) {
            val source = GeneratedSource(totalBytes = Long.MAX_VALUE)
            response(200, TestBody(source.buffer(), declaredLength)).use {
                assertThrows(IOException::class.java) { readRecordingAes128Key(it) { true } }
                assertTrue(source.bytesRead <= 8_192L)
                if (declaredLength >= 0L) assertEquals(0L, source.bytesRead)
                assertFalse(source.reachedEnd)
            }
        }
    }

    @Test
    fun keyCancellationAndPartialKeyResponsesAreNotAccepted() {
        response(200, testBody(ByteArray(16))).use {
            assertThrows(CancellationException::class.java) { readRecordingAes128Key(it) { false } }
        }
        response(206, testBody(ByteArray(16)), "bytes 0-15/16").use {
            assertThrows(IOException::class.java) { readRecordingAes128Key(it) { true } }
        }
    }

    @Test
    fun requestHeadersReplaceInheritedRangeAndCompressionWithoutLosingAuthentication() {
        val original = mapOf("range" to "bytes=0-", "IF-RANGE" to "old", "Accept-encoding" to "gzip", "Authorization" to "fixture")
        val ranged = recordingByteRangeHeaders(original, range(100, 4))
        assertEquals(mapOf("Authorization" to "fixture", "Accept-Encoding" to "identity", "Range" to "bytes=100-103"), ranged)
        assertEquals(mapOf("Authorization" to "fixture", "Accept-Encoding" to "identity"), recordingIdentityHeaders(original))
    }

    @Test
    fun fragmentedMarkupNeverReachesTheDestinationAfterAnEarlierValidResource() {
        val earlierMedia = ByteArray(188 * 8) { if (it % 188 == 0) 0x47.toByte() else 12.toByte() }
        val prefixes = listOf("<html>", "<?xml version=\"1.0\"?>", " \r\n{", "\uFEFF <!DOCTYPE html>", "\uFEFF [")
        for (prefix in prefixes) {
            for (padding in listOf("", "x".repeat(2_000))) {
                val errorBody = (prefix + padding).toByteArray(Charsets.UTF_8)
                // Exercise whole resources, exact 206 ranges, and servers that ignore Range.
                for (mode in listOf("whole", "partial", "ignored")) {
                    val offset = if (mode == "ignored") 100L else 0L
                    val body = ByteArray(offset.toInt()) + errorBody
                    val input = FragmentedSource(body, maximumChunk = 1)
                    val output = ByteArrayOutputStream().apply { write(earlierMedia) }
                    val writer = RecordingMediaPrefixWriter("segment", {}) { bytes, start, count ->
                        output.write(bytes, start, count)
                    }
                    val status = if (mode == "partial") 206 else 200
                    val contentRange = if (mode == "partial") "bytes 0-${errorBody.size - 1}/${errorBody.size}" else null
                    assertThrows("$mode $prefix", IllegalStateException::class.java) {
                        response(status, TestBody(input.buffer(), body.size.toLong()), contentRange).use {
                            if (mode == "whole") {
                                copyRecordingResponseBody(it, { true }, writer::write)
                            } else {
                                copyRecordingByteRange(it, range(offset, errorBody.size.toLong()), { true }, writer::write)
                            }
                            writer.finish()
                        }
                    }
                    assertArrayEquals("An error resource must not corrupt prior media", earlierMedia, output.toByteArray())
                }
            }
        }
    }

    @Test
    fun fragmentedValidMediaKeepsEveryByteWithoutBufferingTheWholeResource() {
        for (size in listOf(188, 100_000)) {
            val media = ByteArray(size) { if (it % 188 == 0) 0x47.toByte() else 12.toByte() }
            val input = FragmentedSource(media, maximumChunk = 3)
            val output = ByteArrayOutputStream()
            var largestWrite = 0
            var firstWriteReadPosition = -1
            val writer = RecordingMediaPrefixWriter("segment", {}) { bytes, start, count ->
                if (firstWriteReadPosition < 0) firstWriteReadPosition = input.position
                largestWrite = maxOf(largestWrite, count)
                output.write(bytes, start, count)
            }
            response(206, TestBody(input.buffer(), media.size.toLong()), "bytes 0-${size - 1}/$size").use {
                copyRecordingByteRange(it, range(0, size.toLong()), { true }, writer::write)
                writer.finish()
            }
            assertArrayEquals(media, output.toByteArray())
            assertTrue("Only a bounded prefix may wait before streaming", firstWriteReadPosition <= 512 + 3)
            assertTrue("Writes must stay bounded", largestWrite <= 32 * 1024)
        }
    }

    @Test
    fun cancellationAndEmptyResourcesCannotFlushAnUnvalidatedPrefix() {
        var active = true
        val output = ByteArrayOutputStream()
        val writer = RecordingMediaPrefixWriter(
            "segment",
            { if (!active) throw CancellationException("fixture cancelled") },
        ) { bytes, start, count -> output.write(bytes, start, count) }
        writer.write(ByteArray(100) { 0x47.toByte() }, 100)
        assertEquals(0, output.size())
        active = false
        assertThrows(CancellationException::class.java) { writer.finish() }
        assertEquals(0, output.size())
        val empty = RecordingMediaPrefixWriter("segment", {}) { bytes, start, count -> output.write(bytes, start, count) }
        assertThrows(IllegalStateException::class.java) { empty.finish() }
        assertEquals(0, output.size())
    }

    private fun readRange(response: Response, range: HlsParser.ByteRange): ByteArray =
        ByteArrayOutputStream().also { output ->
            copyRecordingByteRange(response, range, { true }) { bytes, count -> output.write(bytes, 0, count) }
        }.toByteArray()

    private fun range(offset: Long, length: Long) = HlsParser.ByteRange(offset, length)

    private fun testBody(bytes: ByteArray, declaredLength: Long = bytes.size.toLong()): ResponseBody =
        TestBody(Buffer().write(bytes), declaredLength)

    private fun response(status: Int, body: ResponseBody, contentRange: String? = null): Response = Response.Builder()
        .request(Request.Builder().url("https://example.com/recording-resource").build())
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("fixture")
        .body(body)
        .apply { if (contentRange != null) header("Content-Range", contentRange) }
        .build()

    private class TestBody(private val input: BufferedSource, private val declaredLength: Long) : ResponseBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = declaredLength
        override fun source(): BufferedSource = input
    }

    private class FragmentedSource(private val bytes: ByteArray, private val maximumChunk: Int) : Source {
        var position = 0
            private set

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (position == bytes.size) return -1L
            val count = minOf(byteCount, maximumChunk.toLong(), (bytes.size - position).toLong()).toInt()
            sink.write(bytes, position, count)
            position += count
            return count.toLong()
        }

        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }

    private class GeneratedSource(private val totalBytes: Long) : Source {
        var bytesRead = 0L
            private set
        var reachedEnd = false
            private set

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (bytesRead == totalBytes) {
                reachedEnd = true
                return -1L
            }
            val count = minOf(byteCount, totalBytes - bytesRead).toInt()
            repeat(count) { sink.writeByte((bytesRead + it).toInt()) }
            bytesRead += count
            return count.toLong()
        }

        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }
}
