package dev.mohamed.openiptv.account

import dev.mohamed.openiptv.network.awaitCancellableResponseBody
import java.io.FilterInputStream
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Dedicated first-party catalog transport. Cancelling a browse/guide coroutine cancels its
 * socket, including a stalled response body, before returning the repository's read permit.
 * It shares no provider cache, cookies, interceptors or redirect policy with general IPTV HTTP.
 */
internal class OkHttpAccountTransport(
    private val calls: Call.Factory = accountCatalogOkHttpClient(),
    private val maxResponseBytes: Int = MAX_ACCOUNT_CATALOG_RESPONSE_BYTES,
) : AccountHttpTransport {
    init {
        require(maxResponseBytes in 1..MAX_ACCOUNT_CATALOG_RESPONSE_BYTES)
    }

    override fun execute(request: AccountHttpRequest): HttpResult =
        calls.newCall(request.toOkHttpRequest()).execute().use(::readResult)

    override suspend fun executeCancellable(request: AccountHttpRequest): HttpResult =
        calls.newCall(request.toOkHttpRequest()).awaitCancellableResponseBody(::readResult)

    private fun AccountHttpRequest.toOkHttpRequest(): Request = Request.Builder()
        .url(url)
        .header("Accept", "application/json")
        // No Accept-Encoding: OkHttp then asks for gzip and decodes it transparently, so the
        // byte budget below counts decoded bytes and Content-Length (dropped when it decodes)
        // only rejects an identity body that is declared too large.
        .header("User-Agent", "OpenIPTV-Android/Account")
        .apply {
            bearer?.let { header("Authorization", "Bearer $it") }
            headers.forEach { (name, value) -> header(name, value) }
        }
        .method(method, body?.toRequestBody(contentType?.toMediaType()))
        .build()

    private fun readResult(response: Response): HttpResult {
        val hasBody = response.code != 304 && response.code != 204
        val body = response.body
        val declaredLength = response.header("Content-Length")?.toLongOrNull() ?: -1L
        if (hasBody && (declaredLength > maxResponseBytes || (body?.contentLength() ?: -1L) > maxResponseBytes)) {
            throw AccountHttpTransportException(AccountHttpFailure.RESPONSE_TOO_LARGE)
        }
        val text = if (!hasBody || body == null) "" else {
            val bounded = object : FilterInputStream(body.byteStream()) {
                private var total = 0

                override fun read(): Int {
                    val single = ByteArray(1)
                    return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    // Inspect one byte beyond the byte budget, even without Content-Length.
                    val count = `in`.read(buffer, offset, minOf(length, maxResponseBytes - total + 1))
                    if (count > 0) total += count
                    if (total > maxResponseBytes) {
                        throw AccountHttpTransportException(AccountHttpFailure.RESPONSE_TOO_LARGE)
                    }
                    return count
                }
            }
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            InputStreamReader(bounded, decoder).use { it.readText() }
        }
        return HttpResult(
            status = response.code,
            body = text,
            headers = SAFE_RESPONSE_HEADERS.mapNotNull { name ->
                response.header(name)?.take(1024)?.let { name.lowercase(Locale.US) to listOf(it) }
            }.toMap(),
        )
    }

    private companion object {
        val SAFE_RESPONSE_HEADERS = listOf(
            "Cache-Control", "Content-Type", "Retry-After", "ETag", "Location", "Server-Timing", "X-Request-ID",
        )
    }
}

internal fun accountCatalogOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .dispatcher(Dispatcher().apply {
        // Every signed-in provider shares this origin. Keep the global bound, but do not
        // place guide, recommendation and interactive reads behind a five-call host queue;
        // the repository already owns the separate four-permit background read budgets.
        maxRequestsPerHost = maxRequests
    })
    .connectTimeout(AccountHttpTimeouts.CATALOG.connectMillis.toLong(), TimeUnit.MILLISECONDS)
    .readTimeout(AccountHttpTimeouts.CATALOG.readMillis.toLong(), TimeUnit.MILLISECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .callTimeout(AccountHttpTimeouts.CATALOG.totalMillis.toLong(), TimeUnit.MILLISECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()
