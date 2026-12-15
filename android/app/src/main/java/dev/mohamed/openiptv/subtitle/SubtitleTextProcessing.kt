package dev.mohamed.openiptv.subtitle

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

object SubtitleTextParser {
    fun parse(text: String, format: SubtitleFormat): List<SubtitleCue> {
        val normalized = normalizeSubtitleText(text)
        val cues = ArrayList<SubtitleCue>()
        normalized.split(subtitleBlockSeparator).forEach { rawBlock ->
            if (cues.size >= MAX_SUBTITLE_CUES) {
                throw SubtitleProviderException(
                    SubtitleProviderErrorCode.INVALID_RESPONSE,
                    "The subtitle contains too many cues",
                )
            }
            val lines = rawBlock.lines().dropWhile(String::isBlank)
            if (lines.isEmpty() || lines.isNonCueWebVttBlock(format)) return@forEach
            val timingIndex = lines.indexOfFirst { timingLineRegex.matches(it) }
            if (timingIndex < 0) return@forEach
            val timing = timingLineRegex.matchEntire(lines[timingIndex]) ?: return@forEach
            val start = parseSubtitleTimestamp(timing.groupValues[1]) ?: return@forEach
            val end = parseSubtitleTimestamp(timing.groupValues[2]) ?: return@forEach
            if (end <= start) return@forEach
            val cueText = lines.drop(timingIndex + 1).joinToString("\n").trimEnd()
            if (cueText.isBlank()) return@forEach
            cues += SubtitleCue(
                startTimeMs = start,
                endTimeMs = end,
                text = cueText,
                identifier = lines.getOrNull(timingIndex - 1)
                    ?.trim()
                    ?.takeIf { it.isNotBlank() && !it.all(Char::isDigit) },
                settings = timing.groupValues.getOrNull(3).orEmpty().trim(),
            )
        }
        return cues
    }
}

object SubtitleTimestampShifter {
    fun shift(text: String, format: SubtitleFormat, delayMs: Long): String {
        val normalizedDelay = normalizeSubtitleDelayMs(delayMs)
        if (normalizedDelay == 0L) return normalizeSubtitleText(text)
        return normalizeSubtitleText(text).lineSequence().joinToString("\n") { line ->
            val timing = timingLineRegex.matchEntire(line) ?: return@joinToString line
            val originalStart = parseSubtitleTimestamp(timing.groupValues[1]) ?: return@joinToString line
            val originalEnd = parseSubtitleTimestamp(timing.groupValues[2]) ?: return@joinToString line
            val shiftedStart = (originalStart + normalizedDelay).coerceAtLeast(0L)
            val shiftedEnd = (originalEnd + normalizedDelay)
                .coerceAtLeast(shiftedStart + MINIMUM_CUE_DURATION_MS)
            val settings = timing.groupValues.getOrNull(3).orEmpty().trim()
            buildString {
                append(formatSubtitleTimestamp(shiftedStart, format, timing.groupValues[1]))
                append(" --> ")
                append(formatSubtitleTimestamp(shiftedEnd, format, timing.groupValues[2]))
                if (settings.isNotBlank()) append(' ').append(settings)
            }
        }
    }
}

internal data class DecodedSubtitlePayload(
    val text: String,
    val format: SubtitleFormat,
    val sourceName: String,
)

internal object SubtitlePayloadDecoder {
    const val MAX_DOWNLOAD_BYTES: Int = 8 * 1024 * 1024
    const val MAX_NORMALIZED_BYTES: Int = 4 * 1024 * 1024

    fun decode(payload: ByteArray, fileName: String): DecodedSubtitlePayload {
        if (payload.size > MAX_DOWNLOAD_BYTES) tooLarge()
        val normalizedName = fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "subtitle.srt" }
        return when {
            payload.hasPrefix(ZIP_SIGNATURE) -> decodeZip(payload)
            payload.hasPrefix(GZIP_SIGNATURE) -> {
                val uncompressed = GZIPInputStream(ByteArrayInputStream(payload)).use {
                    readBounded(it, MAX_NORMALIZED_BYTES)
                }
                decodeTextFile(uncompressed, normalizedName.removeSuffix(".gz"))
            }
            else -> decodeTextFile(payload, normalizedName)
        }
    }

    private fun decodeZip(payload: ByteArray): DecodedSubtitlePayload {
        var entries = 0
        var remainingExpandedBytes = MAX_NORMALIZED_BYTES
        var firstWebVtt: Pair<ByteArray, String>? = null
        ZipInputStream(ByteArrayInputStream(payload)).use { archive ->
            while (true) {
                val entry = archive.nextEntry ?: break
                entries++
                if (entries > MAX_ARCHIVE_ENTRIES) unsupportedArchive()
                val name = entry.name.orEmpty()
                if (!name.isSafeArchiveEntryName()) unsupportedArchive()
                // Consume every entry through the same aggregate bound. Calling closeEntry() on an
                // ignored entry can otherwise inflate an arbitrarily large zip bomb while draining it.
                val bytes = readBounded(archive, remainingExpandedBytes)
                remainingExpandedBytes -= bytes.size
                archive.closeEntry()
                if (entry.isDirectory) continue
                when (formatFromFileName(name)) {
                    SubtitleFormat.SRT -> {
                        return decodeTextFile(bytes, name)
                    }
                    SubtitleFormat.WEBVTT -> {
                        if (firstWebVtt == null) {
                            firstWebVtt = bytes to name
                        }
                    }
                    null -> Unit
                }
            }
        }
        return firstWebVtt?.let { (bytes, name) -> decodeTextFile(bytes, name) } ?: unsupportedArchive()
    }

    private fun decodeTextFile(bytes: ByteArray, fileName: String): DecodedSubtitlePayload {
        if (bytes.size > MAX_NORMALIZED_BYTES) tooLarge()
        val text = decodeSubtitleCharset(bytes)
        val normalized = normalizeSubtitleText(text)
        if ('\u0000' in normalized || normalized.toByteArray(StandardCharsets.UTF_8).size > MAX_NORMALIZED_BYTES) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.INVALID_RESPONSE,
                "The downloaded subtitle is not a valid text file",
            )
        }
        val format = formatFromFileName(fileName) ?: detectSubtitleFormat(normalized)
        return DecodedSubtitlePayload(normalized, format, fileName.substringAfterLast('/'))
    }
}

internal fun readBounded(input: InputStream, maximumBytes: Int): ByteArray {
    val output = ByteArrayOutputStream(minOf(maximumBytes, DEFAULT_INITIAL_BUFFER_BYTES))
    val buffer = ByteArray(COPY_BUFFER_BYTES)
    var total = 0
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        total += read
        if (total > maximumBytes) tooLarge()
        output.write(buffer, 0, read)
    }
    return output.toByteArray()
}

private fun List<String>.isNonCueWebVttBlock(format: SubtitleFormat): Boolean {
    if (format != SubtitleFormat.WEBVTT) return false
    val first = firstOrNull()?.trim().orEmpty().uppercase(Locale.ROOT)
    return first.startsWith("NOTE") || first == "STYLE" || first == "REGION"
}

private fun parseSubtitleTimestamp(raw: String): Long? {
    val clean = raw.trim().replace(',', '.')
    val decimal = clean.lastIndexOf('.')
    if (decimal <= 0) return null
    val milliseconds = clean.substring(decimal + 1).toIntOrNull()?.takeIf { it in 0..999 } ?: return null
    val components = clean.substring(0, decimal).split(':').map { it.toLongOrNull() ?: return null }
    val (hours, minutes, seconds) = when (components.size) {
        2 -> Triple(0L, components[0], components[1])
        3 -> Triple(components[0], components[1], components[2])
        else -> return null
    }
    if (hours < 0L || minutes !in 0L..59L || seconds !in 0L..59L) return null
    return hours * 3_600_000L + minutes * 60_000L + seconds * 1_000L + milliseconds
}

private fun formatSubtitleTimestamp(
    timeMs: Long,
    format: SubtitleFormat,
    original: String,
): String {
    val value = timeMs.coerceAtLeast(0L)
    val hours = value / 3_600_000L
    val minutes = value % 3_600_000L / 60_000L
    val seconds = value % 60_000L / 1_000L
    val milliseconds = value % 1_000L
    val separator = if (format == SubtitleFormat.SRT) ',' else '.'
    val originalHasHours = original.substringBeforeLast('.', original.substringBeforeLast(',')).count { it == ':' } == 2
    return if (format == SubtitleFormat.WEBVTT && !originalHasHours && hours == 0L) {
        "%02d:%02d%c%03d".format(Locale.ROOT, minutes, seconds, separator, milliseconds)
    } else {
        "%02d:%02d:%02d%c%03d".format(Locale.ROOT, hours, minutes, seconds, separator, milliseconds)
    }
}

private fun decodeSubtitleCharset(bytes: ByteArray): String = when {
    bytes.hasPrefix(UTF8_BOM) -> decodeStrict(bytes.copyOfRange(UTF8_BOM.size, bytes.size), StandardCharsets.UTF_8)
    bytes.hasPrefix(UTF16_BE_BOM) -> decodeStrict(bytes.copyOfRange(2, bytes.size), StandardCharsets.UTF_16BE)
    bytes.hasPrefix(UTF16_LE_BOM) -> decodeStrict(bytes.copyOfRange(2, bytes.size), StandardCharsets.UTF_16LE)
    else -> runCatching { decodeStrict(bytes, StandardCharsets.UTF_8) }
        .getOrElse { String(bytes, charset("windows-1252")) }
}

private fun decodeStrict(bytes: ByteArray, charset: java.nio.charset.Charset): String = charset.newDecoder()
    .onMalformedInput(CodingErrorAction.REPORT)
    .onUnmappableCharacter(CodingErrorAction.REPORT)
    .decode(ByteBuffer.wrap(bytes))
    .toString()

private fun normalizeSubtitleText(text: String): String = text
    .removePrefix("\uFEFF")
    .replace("\r\n", "\n")
    .replace('\r', '\n')

private fun detectSubtitleFormat(text: String): SubtitleFormat = when {
    text.trimStart().startsWith("WEBVTT", ignoreCase = true) -> SubtitleFormat.WEBVTT
    srtTimingHint.containsMatchIn(text) -> SubtitleFormat.SRT
    webVttTimingHint.containsMatchIn(text) -> SubtitleFormat.WEBVTT
    else -> throw SubtitleProviderException(
        SubtitleProviderErrorCode.UNSUPPORTED_FORMAT,
        "OpenIPTV supports downloaded SRT and WebVTT subtitles",
    )
}

private fun formatFromFileName(fileName: String): SubtitleFormat? = when (
    fileName.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.ROOT)
) {
    "srt" -> SubtitleFormat.SRT
    "vtt", "webvtt" -> SubtitleFormat.WEBVTT
    else -> null
}

private fun String.isSafeArchiveEntryName(): Boolean {
    val normalized = replace('\\', '/')
    if (normalized.isBlank() || normalized.startsWith('/') || archiveDrivePrefix.matches(normalized)) return false
    return normalized.split('/').none { it == ".." }
}

private fun ByteArray.hasPrefix(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

private fun tooLarge(): Nothing = throw SubtitleProviderException(
    SubtitleProviderErrorCode.DOWNLOAD_TOO_LARGE,
    "The subtitle download is larger than OpenIPTV's safety limit",
)

private fun unsupportedArchive(): Nothing = throw SubtitleProviderException(
    SubtitleProviderErrorCode.UNSUPPORTED_FORMAT,
    "The subtitle archive does not contain a safe SRT or WebVTT file",
)

private const val MAX_SUBTITLE_CUES = 25_000
private const val MAX_ARCHIVE_ENTRIES = 64
private const val MINIMUM_CUE_DURATION_MS = 1L
private const val COPY_BUFFER_BYTES = 8 * 1024
private const val DEFAULT_INITIAL_BUFFER_BYTES = 32 * 1024
private val subtitleBlockSeparator = Regex("\\n[ \\t]*\\n+")
private val timingLineRegex = Regex(
    "^\\s*((?:\\d{1,3}:)?\\d{2}:\\d{2}[,.]\\d{3})\\s*-->\\s*" +
        "((?:\\d{1,3}:)?\\d{2}:\\d{2}[,.]\\d{3})(?:\\s+(.*))?\\s*$",
)
private val srtTimingHint = Regex("(?m)\\d{2}:\\d{2}:\\d{2},\\d{3}\\s*-->")
private val webVttTimingHint = Regex("(?m)(?:\\d{2}:)?\\d{2}:\\d{2}\\.\\d{3}\\s*-->")
private val archiveDrivePrefix = Regex("^[A-Za-z]:/")
private val ZIP_SIGNATURE = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
private val GZIP_SIGNATURE = byteArrayOf(0x1F, 0x8B.toByte())
private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
private val UTF16_BE_BOM = byteArrayOf(0xFE.toByte(), 0xFF.toByte())
private val UTF16_LE_BOM = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
