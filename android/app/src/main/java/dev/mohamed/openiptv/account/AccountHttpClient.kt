package dev.mohamed.openiptv.account

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.CodingErrorAction
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

internal class HttpResult(
    val status: Int,
    val body: String,
    val headers: Map<String, List<String>> = emptyMap(),
) {
    override fun toString(): String = "HttpResult(status=$status, body=<redacted>)"
}

internal class AccountHttpRequest(
    val method: String,
    val url: String,
    val contentType: String?,
    val body: String?,
    val bearer: String?,
    val headers: Map<String, String> = emptyMap(),
) {
    override fun toString(): String =
        "AccountHttpRequest(method=$method, origin=${safeOrigin(url)}, body=<redacted>, bearer=<redacted>)"
}

internal fun interface AccountHttpTransport {
    @Throws(IOException::class)
    fun execute(request: AccountHttpRequest): HttpResult

    suspend fun executeCancellable(request: AccountHttpRequest): HttpResult =
        runInterruptible(Dispatchers.IO) { execute(request) }
}

/** Bounded account HTTP with separate identity/catalog budgets; it never follows redirects. */
internal class AccountHttpClient(
    private val transport: AccountHttpTransport = UrlConnectionAccountTransport(),
) {
    fun get(
        url: String,
        bearer: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult = execute(getRequest(url, bearer, headers))

    suspend fun getCancellable(
        url: String,
        bearer: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult = executeCancellable(getRequest(url, bearer, headers))

    private fun getRequest(url: String, bearer: String?, headers: Map<String, String>): AccountHttpRequest =
        AccountHttpRequest(
            method = "GET",
            url = validateHttpsUrl(url, allowQuery = true),
            contentType = null,
            body = null,
            bearer = bearer?.also(::validateBearer),
            headers = validateHeaders(headers),
        )

    fun postForm(url: String, values: Map<String, String>): HttpResult {
        require(values.isNotEmpty() && values.size <= MAX_FORM_FIELDS) {
            "Authentication form has an invalid number of fields"
        }
        val body = values.entries.joinToString("&") { (key, value) ->
            require(FORM_KEY.matches(key)) { "Authentication form contains an invalid field" }
            require(value.length <= MAX_FORM_VALUE_CHARS && value.none { it == '\r' || it == '\n' }) {
                "Authentication form value is invalid"
            }
            "${encode(key)}=${encode(value)}"
        }
        require(body.toByteArray(Charsets.UTF_8).size <= MAX_REQUEST_BYTES) {
            "Authentication request is too large"
        }
        return execute(
            AccountHttpRequest(
                method = "POST",
                url = validateHttpsUrl(url, allowQuery = false),
                contentType = FORM_CONTENT_TYPE,
                body = body,
                bearer = null,
            ),
        )
    }

    fun sendJson(
        url: String,
        method: String,
        body: String,
        bearer: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult = execute(jsonRequest(url, method, body, bearer, headers))

    suspend fun sendJsonCancellable(
        url: String,
        method: String,
        body: String,
        bearer: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult = executeCancellable(jsonRequest(url, method, body, bearer, headers))

    private fun jsonRequest(
        url: String,
        method: String,
        body: String,
        bearer: String,
        headers: Map<String, String>,
    ): AccountHttpRequest {
        val normalizedMethod = method.uppercase(Locale.US)
        require(normalizedMethod in JSON_METHODS) { "Account JSON method is invalid" }
        require(body.toByteArray(Charsets.UTF_8).size <= MAX_REQUEST_BYTES) {
            "Account JSON request is too large"
        }
        validateBearer(bearer)
        val safeHeaders = validateHeaders(headers)
        return AccountHttpRequest(
            method = normalizedMethod,
            url = validateHttpsUrl(url, allowQuery = true),
            contentType = JSON_CONTENT_TYPE,
            body = body,
            bearer = bearer,
            headers = safeHeaders,
        )
    }

    private fun validateHeaders(headers: Map<String, String>): Map<String, String> =
        headers.mapKeys { (name, _) ->
            require(HEADER_NAME.matches(name) && name.lowercase(Locale.US) in ALLOWED_REQUEST_HEADERS) {
                "Account request header is invalid"
            }
            name
        }.onEach { (_, value) ->
            require(value.length <= MAX_HEADER_VALUE_CHARS && value.all { it.code in 0x20..0x7e }) {
                "Account request header value is invalid"
            }
        }

    private fun execute(request: AccountHttpRequest): HttpResult = try {
        transport.execute(request)
    } catch (error: AccountHttpTransportException) {
        throw error
    } catch (_: IOException) {
        throw AccountHttpTransportException()
    }

    private suspend fun executeCancellable(request: AccountHttpRequest): HttpResult = try {
        transport.executeCancellable(request)
    } catch (error: AccountHttpTransportException) {
        throw error
    } catch (_: IOException) {
        throw AccountHttpTransportException()
    }

    private fun validateBearer(value: String) {
        require(
            value.isNotBlank() &&
                value.length <= MAX_BEARER_CHARS &&
                value.all { it.code in 0x21..0x7e },
        ) { "Bearer credential is invalid" }
    }

    private fun validateHttpsUrl(value: String, allowQuery: Boolean): String {
        require(value.length in 12..MAX_URL_CHARS && value == value.trim() && '\\' !in value) {
            "Account request URL is invalid"
        }
        val uri = runCatching { URI(value) }.getOrNull()
        require(
            uri != null &&
                uri.scheme == "https" &&
                !uri.host.isNullOrBlank() &&
                uri.rawUserInfo == null &&
                (allowQuery || uri.rawQuery == null) &&
                uri.rawFragment == null &&
                value.all { it.code in 0x21..0x7e },
        ) { "Account requests require a credential-free HTTPS URL" }
        return value
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    companion object {
        fun catalog(): AccountHttpClient = AccountHttpClient(
            OkHttpAccountTransport(),
        )

        private const val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded; charset=utf-8"
        private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
        private const val MAX_FORM_FIELDS = 16
        private const val MAX_FORM_VALUE_CHARS = 65_536
        private const val MAX_REQUEST_BYTES = 512 * 1024
        private const val MAX_BEARER_CHARS = 65_536
        private const val MAX_URL_CHARS = 4096
        private const val MAX_HEADER_VALUE_CHARS = 512
        private val FORM_KEY = Regex("[A-Za-z][A-Za-z0-9_.-]{0,63}")
        private val HEADER_NAME = Regex("[A-Za-z][A-Za-z0-9-]{0,63}")
        private val JSON_METHODS = setOf("POST", "PUT", "PATCH", "DELETE")
        private val ALLOWED_REQUEST_HEADERS = setOf(
            "idempotency-key", "if-match", "if-none-match", "x-request-id", "x-openiptv-provider-id",
            "x-openiptv-profile-id",
        )
    }
}

internal enum class AccountHttpFailure {
    REQUEST_FAILED,
    RESPONSE_TOO_LARGE,
}

internal class AccountHttpTransportException(
    val failure: AccountHttpFailure = AccountHttpFailure.REQUEST_FAILED,
) : IOException(
    when (failure) {
        AccountHttpFailure.REQUEST_FAILED -> "Account service request failed"
        AccountHttpFailure.RESPONSE_TOO_LARGE -> "Account service response exceeded its size budget"
    },
)

// Identity documents are small. Catalog pages include full media metadata across many shelves;
// the default Home response is already ~1.8 MiB. Match the catalog web client's 16 MiB ceiling.
internal const val MAX_ACCOUNT_IDENTITY_RESPONSE_BYTES = 1024 * 1024
internal const val MAX_ACCOUNT_CATALOG_RESPONSE_BYTES = 16 * 1024 * 1024

// Catalog episode/guide requests can wait on the provider. Preserve the existing catalog
// socket budget without giving identity/token endpoints that longer timeout.
internal enum class AccountHttpTimeouts(
    val connectMillis: Int,
    val readMillis: Int,
    val totalMillis: Int,
) {
    IDENTITY(10_000, 15_000, 30_000),
    CATALOG(20_000, 120_000, 150_000),
}

internal class UrlConnectionAccountTransport(
    private val maxResponseBytes: Int = MAX_ACCOUNT_IDENTITY_RESPONSE_BYTES,
    private val timeouts: AccountHttpTimeouts = AccountHttpTimeouts.IDENTITY,
    private val nanoTime: () -> Long = System::nanoTime,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) : AccountHttpTransport {
    init {
        require(maxResponseBytes in 1..MAX_ACCOUNT_CATALOG_RESPONSE_BYTES)
    }

    override fun execute(request: AccountHttpRequest): HttpResult {
        val connection = try {
            openConnection(URL(request.url)).apply {
                requestMethod = request.method
                connectTimeout = timeouts.connectMillis
                readTimeout = timeouts.readMillis
                instanceFollowRedirects = false
                useCaches = false
                defaultUseCaches = false
                setRequestProperty("Accept", "application/json")
                // Android's HttpURLConnection then requests gzip and decodes it transparently
                // (clearing Content-Length), so the budget in readBounded counts decoded bytes.
                setRequestProperty("User-Agent", "OpenIPTV-Android/Account")
                request.bearer?.let { setRequestProperty("Authorization", "Bearer $it") }
                request.contentType?.let { setRequestProperty("Content-Type", it) }
                request.headers.forEach { (name, value) -> setRequestProperty(name, value) }
            }
        } catch (_: IOException) {
            throw AccountHttpTransportException()
        }

        return try {
            val deadlineNanos = nanoTime() + timeouts.totalMillis * 1_000_000L
            request.body?.let { body ->
                val encoded = body.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(encoded.size)
                connection.outputStream.use { it.write(encoded) }
            }
            connection.readTimeout = remainingReadTimeout(deadlineNanos)
            val status = connection.responseCode
            remainingReadTimeout(deadlineNanos)
            val hasBody = status != HttpURLConnection.HTTP_NOT_MODIFIED && status != HttpURLConnection.HTTP_NO_CONTENT
            val declaredLength = connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            if (hasBody && declaredLength > maxResponseBytes) {
                throw AccountHttpTransportException(AccountHttpFailure.RESPONSE_TOO_LARGE)
            }
            val stream = when {
                !hasBody -> null
                status >= 400 -> connection.errorStream
                else -> connection.inputStream
            }
            val body = stream?.use { readBounded(it, connection, deadlineNanos) }.orEmpty()
            HttpResult(
                status = status,
                body = body,
                headers = SAFE_RESPONSE_HEADERS.mapNotNull { name ->
                    connection.getHeaderField(name)
                        ?.take(MAX_HEADER_VALUE_CHARS)
                        ?.let { name.lowercase() to listOf(it) }
                }.toMap(),
            )
        } catch (error: AccountHttpTransportException) {
            throw error
        } catch (_: IOException) {
            throw AccountHttpTransportException()
        } catch (_: RuntimeException) {
            throw AccountHttpTransportException()
        } finally {
            connection.disconnect()
        }
    }

    private fun remainingReadTimeout(deadlineNanos: Long): Int {
        val remainingNanos = deadlineNanos - nanoTime()
        if (remainingNanos <= 0) throw AccountHttpTransportException()
        return minOf(timeouts.readMillis.toLong(), (remainingNanos + 999_999L) / 1_000_000L).toInt()
    }

    private fun readBounded(input: InputStream, connection: HttpURLConnection, deadlineNanos: Long): String {
        val bounded = object : FilterInputStream(input) {
            private var total = 0

            override fun read(): Int {
                val byte = ByteArray(1)
                return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 0xff
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                connection.readTimeout = remainingReadTimeout(deadlineNanos)
                // Read at most one byte beyond the budget, including when Content-Length is absent
                // or incorrect. Count UTF-8 bytes before decoding, rather than Java characters.
                val count = input.read(buffer, offset, minOf(length, maxResponseBytes - total + 1))
                remainingReadTimeout(deadlineNanos)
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
        // Decode incrementally: do not retain a growing full-body byte buffer, its copied array,
        // and a full decoded CharBuffer alongside the final String on memory-constrained TVs.
        return InputStreamReader(bounded, decoder).use { it.readText() }
    }

    private companion object {
        const val MAX_HEADER_VALUE_CHARS = 1024
        val SAFE_RESPONSE_HEADERS = listOf(
            "Cache-Control",
            "Content-Type",
            "Retry-After",
            "ETag",
            "Location",
            "Server-Timing",
            "X-Request-ID",
        )
    }
}

private fun safeOrigin(value: String): String = runCatching {
    val uri = URI(value)
    "${uri.scheme}://${uri.host}${if (uri.port >= 0) ":${uri.port}" else ""}"
}.getOrDefault("<invalid>")
