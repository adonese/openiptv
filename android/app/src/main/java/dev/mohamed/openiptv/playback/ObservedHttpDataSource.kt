@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID

internal class ObservedHttpDataSource(
    private val upstream: HttpDataSource,
    private val sink: (StreamTransferSample) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
    private val wallTime: () -> Long = System::currentTimeMillis,
) : DataSource {
    private var measurement: StreamRequestMeasurement? = null
    private var requestUrl = ""
    private var requestId = ""
    private var remaining = C.LENGTH_UNSET.toLong()
    private var terminal = false
    private var completed = false

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)
    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun open(dataSpec: DataSpec): Long {
        requestUrl = dataSpec.uri.toString()
        requestId = UUID.randomUUID().toString()
        measurement = StreamRequestMeasurement(nanoTime(), wallTime())
        terminal = false
        completed = false
        return try {
            upstream.open(dataSpec).also { remaining = it }
        } catch (error: IOException) {
            fail(error)
            throw error
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val before = nanoTime()
        val count = try {
            upstream.read(buffer, offset, length)
        } catch (error: IOException) {
            measurement?.read(0, before, nanoTime())
            fail(error)
            throw error
        }
        val now = nanoTime()
        measurement?.read(count, before, now)
        if (count == C.RESULT_END_OF_INPUT) completed = true
        if (count > 0 && remaining != C.LENGTH_UNSET.toLong()) {
            remaining -= count
            if (remaining <= 0) completed = true
        }
        if (!terminal && !completed && measurement?.windowDue(now) == true) emit("partial", now)
        return count
    }

    override fun close() {
        try {
            // Read the redirect target before upstream.close() clears it.
            if (measurement != null && !terminal) emit(if (completed) "completed" else "cancelled", nanoTime())
        } finally {
            measurement = null
            upstream.close()
        }
    }

    private fun fail(error: IOException) {
        if (terminal) return
        val causes = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
        val http = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
        val timedOut = causes.any { it is SocketTimeoutException }
        val cancelled = !timedOut && (causes.any { it is InterruptedIOException } || Thread.currentThread().isInterrupted)
        val code = when {
            causes.any { it is LiveOffAirException } -> "OFF_AIR"
            cancelled -> ""
            http != null -> "HTTP"
            timedOut -> "TIMEOUT"
            causes.any { it is UnknownHostException } -> "DNS"
            causes.any { it is ConnectException } -> "CONNECTION"
            else -> "IO"
        }
        emit(if (cancelled) "cancelled" else "error", nanoTime(), code, http?.responseCode)
        terminal = true
    }

    private fun emit(outcome: String, now: Long, code: String = "", status: Int? = null) {
        val sample = measurement?.sample(
            requestId, requestUrl, upstream.uri?.toString().orEmpty(), now,
            status ?: upstream.responseCode.takeIf { it in 100..599 } ?: 0, outcome, code,
        ) ?: return
        // A telemetry failure must never change playback or expose a URL in an exception.
        runCatching { sink(sample) }
    }
}
