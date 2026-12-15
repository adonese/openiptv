package dev.mohamed.openiptv.playback

internal class StreamTransferSample(
    val requestId: String,
    val requestUrl: String,
    val resolvedUrl: String,
    val observedAt: Long,
    val durationMs: Long,
    val ttfbMs: Long?,
    val bytesRead: Long,
    val readDurationUs: Long,
    val httpStatus: Int,
    val outcome: String,
    val errorCode: String = "",
)

/** Counts only time inside read(), excluding player buffer/consumer idle time. */
internal class StreamRequestMeasurement(
    private val startedNs: Long,
    private val startedAt: Long,
) {
    private var windowNs = startedNs
    private var bytes = 0L
    private var readNs = 0L
    private var firstByteMs: Long? = null
    private var firstByteObserved = false

    fun read(count: Int, beforeNs: Long, afterNs: Long) {
        readNs += (afterNs - beforeNs).coerceAtLeast(0L)
        if (count <= 0) return
        bytes += count
        if (!firstByteObserved) {
            firstByteObserved = true
            firstByteMs = ((afterNs - startedNs) / 1_000_000).coerceAtLeast(0L)
        }
    }

    fun windowDue(nowNs: Long): Boolean = bytes > 0 && nowNs - windowNs >= 30_000_000_000L

    fun sample(requestId: String, requestUrl: String, resolvedUrl: String, nowNs: Long,
               httpStatus: Int, outcome: String, errorCode: String = ""): StreamTransferSample {
        val result = StreamTransferSample(
            requestId, requestUrl, resolvedUrl,
            startedAt + (windowNs - startedNs) / 1_000_000,
            ((nowNs - windowNs) / 1_000_000).coerceAtLeast(0L),
            firstByteMs, bytes, readNs / 1_000, httpStatus, outcome, errorCode,
        )
        windowNs = nowNs
        bytes = 0L
        readNs = 0L
        firstByteMs = null // TTFB belongs to the request's first window only.
        return result
    }
}
