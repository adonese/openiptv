package dev.mohamed.openiptv.recording

import dev.mohamed.openiptv.core.HlsParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordingAes128ReaderTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun fragmentedCiphertextProducesTheOriginalBytesWithBoundedWrites() = runBlocking {
        for (chunkSize in listOf(1, 17, 8_192, 32_768, 70_000)) {
            val plaintext = ByteArray(96_157) { it.toByte() }
            val ciphertext = encrypt(plaintext)
            val output = ByteArrayOutputStream()
            var maxOutputChunk = 0
            copyRecordingAes128Resource(
                key = KEY,
                ivText = IV_TEXT,
                sequence = 0L,
                temporaryDirectory = temporary.root,
                checkActive = {},
                readEncrypted = { consume ->
                    ciphertext.asList().chunked(chunkSize).forEach { chunk ->
                        val bytes = chunk.toByteArray()
                        consume(bytes, bytes.size)
                    }
                    assertEquals("The output must wait for final padding verification", 0, output.size())
                },
                consume = { bytes, count ->
                    maxOutputChunk = maxOf(maxOutputChunk, count)
                    output.write(bytes, 0, count)
                },
            )

            assertArrayEquals(plaintext, output.toByteArray())
            assertTrue(maxOutputChunk <= 32 * 1024)
            assertStagingRemoved()
        }
    }

    @Test
    fun encryptedRangeAndIgnoredRangeUseTheSameValidatedResourceReader() = runBlocking {
        val plaintext = ByteArray(50_000) { it.toByte() }
        val encrypted = encrypt(plaintext)
        val offset = 123L
        val range = HlsParser.ByteRange(offset, encrypted.size.toLong())
        for (status in listOf(200, 206)) {
            val responseBytes = if (status == 200) ByteArray(offset.toInt()) + encrypted + ByteArray(50_000) else encrypted
            val response = response(status, responseBytes, range)
            val output = ByteArrayOutputStream()

            copyRecordingAes128Resource(
                key = KEY,
                ivText = IV_TEXT,
                sequence = 0L,
                temporaryDirectory = temporary.root,
                checkActive = {},
                readEncrypted = { consume ->
                    response.use { copyRecordingByteRange(it, range, { true }, consume) }
                },
                consume = { bytes, count -> output.write(bytes, 0, count) },
            )

            assertArrayEquals(plaintext, output.toByteArray())
            assertStagingRemoved()
        }
    }

    @Test
    fun wholeEncryptedResponseIsStreamedAndMatchesTheOriginal() = runBlocking {
        val plaintext = ByteArray(80_003) { it.toByte() }
        val encrypted = encrypt(plaintext)
        val output = ByteArrayOutputStream()
        copyRecordingAes128Resource(
            key = KEY,
            ivText = IV_TEXT,
            sequence = 0L,
            temporaryDirectory = temporary.root,
            checkActive = {},
            readEncrypted = { consume ->
                response(200, encrypted).use { copyRecordingResponseBody(it, { true }, consume) }
            },
            consume = { bytes, count -> output.write(bytes, 0, count) },
        )

        assertArrayEquals(plaintext, output.toByteArray())
        assertStagingRemoved()
    }

    @Test
    fun invalidPaddingLeavesExistingDestinationUnchangedAndDeletesTheStagingFile() {
        val encrypted = encrypt(ByteArray(64) { it.toByte() })
        // The last plaintext block is a full padding block. Flip its last byte via CBC's
        // preceding ciphertext block, deterministically turning 0x10 padding into 0x11.
        encrypted[encrypted.size - 17] = (encrypted[encrypted.size - 17].toInt() xor 1).toByte()
        val output = existingDestination()

        assertThrows(BadPaddingException::class.java) {
            runBlocking { decryptTo(encrypted, output) }
        }

        assertArrayEquals(EXISTING_BYTES, output.toByteArray())
        assertStagingRemoved()
    }

    @Test
    fun truncatedCiphertextLeavesExistingDestinationUnchangedAndDeletesTheStagingFile() {
        val encrypted = encrypt(ByteArray(100_000))
        val output = existingDestination()
        assertThrows(IllegalBlockSizeException::class.java) {
            runBlocking { decryptTo(encrypted.copyOf(encrypted.size - 1), output) }
        }

        assertArrayEquals(EXISTING_BYTES, output.toByteArray())
        assertStagingRemoved()
    }

    @Test
    fun failedRangeValidationDoesNotCommitTheAlreadyDecryptedPrefix() {
        val encrypted = encrypt(ByteArray(100_000))
        val range = HlsParser.ByteRange(123L, encrypted.size.toLong())
        val response = response(206, encrypted.copyOf(encrypted.size - 1), range, declaredLength = -1L)
        val output = existingDestination()

        assertThrows(IOException::class.java) {
            runBlocking {
                copyRecordingAes128Resource(
                    key = KEY,
                    ivText = IV_TEXT,
                    sequence = 0L,
                    temporaryDirectory = temporary.root,
                    checkActive = {},
                    readEncrypted = { consume -> response.use { copyRecordingByteRange(it, range, { true }, consume) } },
                    consume = { bytes, count -> output.write(bytes, 0, count) },
                )
            }
        }

        assertArrayEquals(EXISTING_BYTES, output.toByteArray())
        assertStagingRemoved()
    }

    @Test
    fun cancellationWhileStagingLeavesDestinationUntouchedAndRemovesOnlyItsOwnedFile() {
        val unrelated = temporary.newFile("another-recording.part")
        unrelated.writeText("preserve")
        val output = existingDestination()
        var active = true

        assertThrows(CancellationException::class.java) {
            runBlocking {
                copyRecordingAes128Resource(
                    key = KEY,
                    ivText = IV_TEXT,
                    sequence = 0L,
                    temporaryDirectory = temporary.root,
                    checkActive = { if (!active) throw CancellationException("fixture cancelled") },
                    readEncrypted = { consume ->
                        val encrypted = encrypt(ByteArray(100_000))
                        consume(encrypted.copyOfRange(0, 32_768), 32_768)
                        active = false
                        consume(encrypted.copyOfRange(32_768, 65_536), 32_768)
                    },
                    consume = { bytes, count -> output.write(bytes, 0, count) },
                )
            }
        }

        assertArrayEquals(EXISTING_BYTES, output.toByteArray())
        assertEquals(listOf(unrelated.name), temporary.root.listFiles().orEmpty().map { it.name })
        assertEquals("preserve", unrelated.readText())
    }

    @Test
    fun elapsedCaptureDeadlineAfterDownloadPreventsAnyCommit() {
        val output = existingDestination()
        var deadlineElapsed = false
        assertThrows(FixtureDeadlineReached::class.java) {
            runBlocking {
                copyRecordingAes128Resource(
                    key = KEY,
                    ivText = IV_TEXT,
                    sequence = 0L,
                    temporaryDirectory = temporary.root,
                    checkActive = { if (deadlineElapsed) throw FixtureDeadlineReached() },
                    readEncrypted = { consume ->
                        val encrypted = encrypt(ByteArray(100_000))
                        consume(encrypted, encrypted.size)
                        deadlineElapsed = true
                    },
                    consume = { bytes, count -> output.write(bytes, 0, count) },
                )
            }
        }

        assertArrayEquals(EXISTING_BYTES, output.toByteArray())
        assertStagingRemoved()
    }

    @Test
    fun cancellationOrDeadlineDuringCommitStopsFurtherWritesAndRemovesStaging() {
        for (cancel in listOf(false, true)) {
            val plaintext = ByteArray(100_000) { it.toByte() }
            val output = ByteArrayOutputStream()
            val stop: () -> Unit = {
                if (output.size() > 0) {
                    if (cancel) throw CancellationException("fixture cancelled") else throw FixtureDeadlineReached()
                }
            }
            val expected = if (cancel) CancellationException::class.java else FixtureDeadlineReached::class.java
            assertThrows(expected) {
                runBlocking { decryptTo(encrypt(plaintext), output, stop) }
            }

            assertTrue(output.size() in 1..32_768)
            assertArrayEquals(plaintext.copyOf(output.size()), output.toByteArray())
            assertStagingRemoved()
        }
    }

    @Test
    fun emptyAndWrongKeyLengthInputsCannotPublishAnEmptyOrInvalidSegment() {
        val output = existingDestination()
        assertThrows(IOException::class.java) { runBlocking { decryptTo(byteArrayOf(), output) } }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                copyRecordingAes128Resource(
                    key = ByteArray(17),
                    ivText = IV_TEXT,
                    sequence = 0L,
                    temporaryDirectory = temporary.root,
                    checkActive = {},
                    readEncrypted = { throw AssertionError("An invalid key must fail before reading media") },
                    consume = { bytes, count -> output.write(bytes, 0, count) },
                )
            }
        }
        assertArrayEquals(EXISTING_BYTES, output.toByteArray())
        assertStagingRemoved()
    }

    @Test
    fun initializationVectorsSupportUppercasePrefixAndRejectSilentTruncation() {
        assertArrayEquals(IV, recordingAes128Iv(IV_TEXT.uppercase(), 999L))
        assertArrayEquals(ByteBuffer.allocate(16).putLong(0L).putLong(257L).array(), recordingAes128Iv("", 257L))
        assertArrayEquals(ByteArray(16).apply { this[15] = 15 }, recordingAes128Iv("0xF", 0L))
        for (invalid in listOf("0x", "0x-1", "0xnothex", "0x" + "a".repeat(33))) {
            assertThrows(IllegalArgumentException::class.java) { recordingAes128Iv(invalid, 0L) }
        }
    }

    private suspend fun decryptTo(
        encrypted: ByteArray,
        output: ByteArrayOutputStream,
        checkActive: () -> Unit = {},
    ) = copyRecordingAes128Resource(
        key = KEY,
        ivText = IV_TEXT,
        sequence = 0L,
        temporaryDirectory = temporary.root,
        checkActive = checkActive,
        readEncrypted = { it(encrypted, encrypted.size) },
        consume = { bytes, count -> output.write(bytes, 0, count) },
    )

    private fun existingDestination() = ByteArrayOutputStream().apply { write(EXISTING_BYTES) }

    private fun assertStagingRemoved() = assertEquals(emptyList<String>(), temporary.root.listFiles().orEmpty().map { it.name })

    private fun encrypt(plaintext: ByteArray): ByteArray = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(KEY, "AES"), IvParameterSpec(IV))
        doFinal(plaintext)
    }

    private fun response(
        status: Int,
        bytes: ByteArray,
        range: HlsParser.ByteRange? = null,
        declaredLength: Long = bytes.size.toLong(),
    ): Response = Response.Builder()
        .request(Request.Builder().url("https://example.com/encrypted-segment").build())
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("fixture")
        .body(object : ResponseBody() {
            private val content = Buffer().write(bytes)
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = declaredLength
            override fun source(): BufferedSource = content
        })
        .apply {
            if (status == 206 && range != null) header("Content-Range", "bytes ${range.offset}-${range.endExclusive - 1}/*")
        }
        .build()

    private class FixtureDeadlineReached : IOException("fixture recording window elapsed")

    companion object {
        private val KEY = ByteArray(16) { it.toByte() }
        private val IV = ByteArray(16) { (16 + it).toByte() }
        private const val IV_TEXT = "0x101112131415161718191a1b1c1d1e1f"
        private val EXISTING_BYTES = byteArrayOf(0x47, 1, 2, 3)
    }
}
