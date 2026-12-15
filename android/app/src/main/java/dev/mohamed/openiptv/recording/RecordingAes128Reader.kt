package dev.mohamed.openiptv.recording

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Decrypts with bounded buffers and commits only after the complete ciphertext and
 * padding have been validated. The destination may be a non-seekable MediaStore
 * stream, so an owned app-private temporary file stages the plaintext first.
 */
internal suspend fun copyRecordingAes128Resource(
    key: ByteArray,
    ivText: String,
    sequence: Long,
    temporaryDirectory: File,
    checkActive: () -> Unit,
    readEncrypted: suspend ((ByteArray, Int) -> Unit) -> Unit,
    consume: (ByteArray, Int) -> Unit,
) {
    require(key.size == 16) { "HLS AES-128 key must contain exactly 16 bytes" }
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(recordingAes128Iv(ivText, sequence)))
    checkActive()
    val temporaryFile = File.createTempFile("recording-hls-", ".part", temporaryDirectory)
    var failure: Throwable? = null
    try {
        RandomAccessFile(temporaryFile, "rw").use { staged ->
            val plaintext = ByteArray(RECORDING_AES_BUFFER_BYTES + cipher.blockSize)
            var encryptedBytes = 0L
            readEncrypted { bytes, count ->
                require(count in 0..bytes.size) { "Invalid HLS encrypted input length" }
                var offset = 0
                while (offset < count) {
                    checkActive()
                    val inputCount = minOf(RECORDING_AES_BUFFER_BYTES, count - offset)
                    val outputCount = cipher.update(bytes, offset, inputCount, plaintext, 0)
                    checkActive()
                    if (outputCount > 0) staged.write(plaintext, 0, outputCount)
                    encryptedBytes += inputCount
                    offset += inputCount
                }
            }
            checkActive()
            if (encryptedBytes == 0L) throw IOException("Encrypted HLS resource returned no data")
            // doFinal propagates invalid padding and partial-block failures. Until it succeeds,
            // no bytes from this resource have reached the recording destination.
            val finalCount = cipher.doFinal(plaintext, 0)
            checkActive()
            if (finalCount > 0) staged.write(plaintext, 0, finalCount)
            if (staged.length() == 0L) throw IOException("Decrypted HLS resource returned no data")
            staged.seek(0L)
            while (true) {
                checkActive()
                val count = staged.read(plaintext, 0, RECORDING_AES_BUFFER_BYTES)
                if (count < 0) break
                checkActive()
                consume(plaintext, count)
            }
            checkActive()
        }
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        if (temporaryFile.exists() && !temporaryFile.delete()) {
            val cleanupFailure = IOException("Unable to remove temporary HLS recording segment")
            if (failure != null) failure.addSuppressed(cleanupFailure) else throw cleanupFailure
        }
    }
}

internal fun recordingAes128Iv(rawIv: String, sequence: Long): ByteArray {
    if (rawIv.isBlank()) return ByteBuffer.allocate(16).putLong(0L).putLong(sequence).array()
    val value = rawIv.trim()
    val hex = if (value.startsWith("0x", ignoreCase = true)) value.substring(2) else value
    require(hex.length in 1..32 && hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
        "Invalid HLS AES-128 initialization vector"
    }
    val padded = hex.padStart(32, '0')
    return ByteArray(16) { index -> padded.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
}

private const val RECORDING_AES_BUFFER_BYTES = 32 * 1024
