package dev.mohamed.openiptv.recording

/** Holds only the inspection prefix so transport fragmentation cannot admit an error document. */
internal class RecordingMediaPrefixWriter(
    private val label: String,
    private val checkActive: () -> Unit,
    private val consume: (bytes: ByteArray, offset: Int, count: Int) -> Unit,
) {
    private val prefix = ByteArray(RECORDING_MEDIA_PREFIX_BYTES)
    private var prefixSize = 0
    private var prefixAccepted = false

    fun write(bytes: ByteArray, count: Int) {
        require(count in 0..bytes.size)
        checkActive()
        if (count == 0) return
        if (prefixAccepted) {
            consume(bytes, 0, count)
            return
        }
        val held = minOf(count, prefix.size - prefixSize)
        bytes.copyInto(prefix, prefixSize, 0, held)
        prefixSize += held
        if (prefixSize == prefix.size) {
            acceptPrefix()
            if (held < count) {
                checkActive()
                consume(bytes, held, count - held)
            }
        }
    }

    /** Call only after the resource reader has completed successfully. */
    fun finish() {
        checkActive()
        if (!prefixAccepted) acceptPrefix()
    }

    private fun acceptPrefix() {
        check(prefixSize > 0) { "$label returned no data" }
        check(!recordingPrefixLooksLikeMarkupOrJson(prefix, prefixSize)) {
            "$label returned HTML or JSON instead of media"
        }
        checkActive()
        consume(prefix, 0, prefixSize)
        prefixAccepted = true
    }
}

internal fun recordingPrefixLooksLikeMarkupOrJson(prefix: ByteArray, length: Int = prefix.size): Boolean {
    val text = String(prefix, 0, minOf(length, RECORDING_MEDIA_PREFIX_BYTES), Charsets.UTF_8)
        .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        .lowercase()
    return text.startsWith("<!doctype") ||
        text.startsWith("<html") ||
        text.startsWith("<?xml") ||
        text.startsWith("{") ||
        text.startsWith("[")
}

private const val RECORDING_MEDIA_PREFIX_BYTES = 512
