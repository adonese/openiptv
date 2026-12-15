package dev.mohamed.openiptv.network

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody

data class ProviderRequestScope(
    val providerId: Long,
    val operationId: String,
)

class HttpClient(context: Context, diagnosticsEnabled: () -> Boolean = { false }) {
    private val scopedCallsGuard = Any()
    private val activeScopedCalls = mutableMapOf<ProviderRequestScope, MutableSet<Call>>()
    private val cancelledScopes = mutableSetOf<ProviderRequestScope>()
    private val diagnosticsInterceptor = Interceptor { chain ->
        val request = chain.request()
        val label = safeRequestLabel(request)
        val startedAt = System.nanoTime()
        try {
            chain.proceed(request).also { response ->
                if (diagnosticsEnabled()) {
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                    Log.d(DIAGNOSTICS_TAG, "${response.code} $label (${elapsedMs}ms)")
                }
            }
        } catch (error: Exception) {
            if (diagnosticsEnabled()) {
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                Log.d(DIAGNOSTICS_TAG, "FAILED $label (${elapsedMs}ms; ${error.safeFailureType()})")
            }
            throw error
        }
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .cache(Cache(File(context.cacheDir, "http"), 128L * 1024 * 1024))
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.MINUTES)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .addInterceptor(diagnosticsInterceptor)
        .build()

    fun response(
        url: String,
        headers: Map<String, String> = emptyMap(),
        method: String = "GET",
        jsonBody: String? = null,
        requestScope: ProviderRequestScope? = null,
    ): Response {
        val request = buildRequest(url, headers, method, jsonBody, requestScope)
        val call = CredentialSafeCall(client.newCall(request))
        trackCall(requestScope, call)
        return try {
            val response = call.execute()
            if (!response.isSuccessful) {
                val failure = httpFailure(response)
                response.close()
                throw failure
            }
            response.trackBodyClose(
                requestLabel = safeRequestLabel(response.request),
                onClosed = { untrackCall(requestScope, call) },
            )
        } catch (error: Exception) {
            untrackCall(requestScope, call)
            throw error
        }
    }

    fun text(
        url: String,
        headers: Map<String, String> = emptyMap(),
        requestScope: ProviderRequestScope? = null,
    ): String = response(url, headers, requestScope = requestScope).use { response ->
        response.body?.string() ?: throw IllegalStateException("Empty response")
    }

    suspend fun awaitText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        requestScope: ProviderRequestScope? = null,
    ): String {
        val request = buildRequest(
            url,
            headers,
            method = "GET",
            jsonBody = null,
            requestScope = requestScope,
        )
        val requestLabel = safeRequestLabel(request)
        val call = CredentialSafeCall(client.newCall(request))
        trackCall(requestScope, call)
        return try {
            call.awaitCancellableResponseBody { response ->
                if (!response.isSuccessful) throw httpFailure(response)
                response.body?.string() ?: throw IllegalStateException("Empty response")
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: HttpException) {
            throw error
        } catch (error: HttpTransportException) {
            throw error
        } catch (error: Exception) {
            throw error.toCredentialSafeFailure(requestLabel)
        } finally {
            untrackCall(requestScope, call)
        }
    }

    suspend fun awaitJson(
        url: String,
        json: String,
        headers: Map<String, String> = emptyMap(),
        method: String = "POST",
        requestScope: ProviderRequestScope? = null,
    ): String {
        val request = buildRequest(url, headers, method, json, requestScope)
        val requestLabel = safeRequestLabel(request)
        val call = CredentialSafeCall(client.newCall(request))
        trackCall(requestScope, call)
        return try {
            call.awaitCancellableResponseBody { response ->
                if (!response.isSuccessful) throw httpFailure(response)
                response.body?.string().orEmpty()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: HttpException) {
            throw error
        } catch (error: HttpTransportException) {
            throw error
        } catch (error: Exception) {
            throw error.toCredentialSafeFailure(requestLabel)
        } finally {
            untrackCall(requestScope, call)
        }
    }

    fun postJson(
        url: String,
        json: String,
        headers: Map<String, String> = emptyMap(),
        requestScope: ProviderRequestScope? = null,
    ): String =
        response(
            url,
            headers,
            method = "POST",
            jsonBody = json,
            requestScope = requestScope,
        ).use { response ->
            response.body?.string() ?: throw IllegalStateException("Empty response")
        }

    fun bytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        requestScope: ProviderRequestScope? = null,
    ): ByteArray = response(url, headers, requestScope = requestScope).use { response ->
        response.body?.bytes() ?: throw IllegalStateException("Empty response")
    }

    fun stream(
        url: String,
        headers: Map<String, String> = emptyMap(),
        requestScope: ProviderRequestScope? = null,
        block: (InputStream) -> Unit,
    ) {
        response(url, headers, requestScope = requestScope).use { response ->
            block(response.body?.byteStream() ?: error("Empty response"))
        }
    }

    fun newCall(
        url: String,
        headers: Map<String, String> = emptyMap(),
        requestScope: ProviderRequestScope? = null,
    ): Call {
        val request = buildRequest(
            url,
            headers,
            method = "GET",
            jsonBody = null,
            requestScope = requestScope,
        )
        return CredentialSafeCall(client.newCall(request))
    }

    fun cancelRequests(scope: ProviderRequestScope) {
        val tracked = synchronized(scopedCallsGuard) {
            cancelledScopes += scope
            activeScopedCalls[scope].orEmpty().toList()
        }
        val dispatched = (client.dispatcher.queuedCalls() + client.dispatcher.runningCalls())
            .filter { it.request().tag(ProviderRequestScope::class.java) == scope }
        (tracked + dispatched).distinct().forEach(Call::cancel)
    }

    fun cancelProviderRequests(providerId: Long) {
        val scopes = synchronized(scopedCallsGuard) {
            activeScopedCalls.keys.filter { it.providerId == providerId }
        } + (client.dispatcher.queuedCalls() + client.dispatcher.runningCalls())
            .mapNotNull { it.request().tag(ProviderRequestScope::class.java) }
            .filter { it.providerId == providerId }
        scopes.distinct().forEach(::cancelRequests)
    }

    fun isScopeCancelled(scope: ProviderRequestScope): Boolean = synchronized(scopedCallsGuard) {
        scope in cancelledScopes
    }

    fun releaseScope(scope: ProviderRequestScope) {
        synchronized(scopedCallsGuard) {
            if (activeScopedCalls[scope].isNullOrEmpty()) {
                activeScopedCalls.remove(scope)
                cancelledScopes.remove(scope)
            }
        }
    }

    private fun buildRequest(
        url: String,
        headers: Map<String, String>,
        method: String,
        jsonBody: String?,
        requestScope: ProviderRequestScope?,
    ): Request {
        val normalizedMethod = method.uppercase(Locale.US)
        return try {
            val body = jsonBody?.toRequestBody("application/json; charset=utf-8".toMediaType())
            Request.Builder().url(url)
                .apply {
                    if (requestScope != null) tag(ProviderRequestScope::class.java, requestScope)
                    headers.forEach { (name, value) -> header(name, value) }
                    when (normalizedMethod) {
                        "GET" -> get()
                        "POST" -> post(body ?: ByteArray(0).toRequestBody(null))
                        "DELETE" -> delete(body)
                        else -> method(normalizedMethod, body)
                    }
                }
                .build()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw HttpRequestException(
                "Unable to create $normalizedMethod HTTP request (${error.safeFailureType()})",
            )
        }
    }

    private fun trackCall(scope: ProviderRequestScope?, call: Call) {
        if (scope == null) return
        synchronized(scopedCallsGuard) {
            if (scope in cancelledScopes) throw CancellationException("Provider request was cancelled")
            activeScopedCalls.getOrPut(scope) { mutableSetOf() } += call
        }
    }

    private fun untrackCall(scope: ProviderRequestScope?, call: Call) {
        if (scope == null) return
        synchronized(scopedCallsGuard) {
            activeScopedCalls[scope]?.let { calls ->
                calls -= call
                if (calls.isEmpty()) activeScopedCalls.remove(scope)
            }
        }
    }

    companion object {
        private const val DIAGNOSTICS_TAG = "OpenIPTV/HTTP"

        private val credentialQueryParam = Regex(
            "(?i)(username|user|password|pass|access_token|accessToken|api_key|apikey|token|auth|key|mac)=([^&\\s]+)",
        )
        private val queryParamValue = Regex("([?&][^=&#\\s]+)=([^&#\\s]*)")
        private val credentialHeader = Regex("(?i)(Authorization:|Cookie:|X-Emby-Token:|X-Emby-Authorization:)\\s*[^\\r\\n]+")
        private val credentialJsonField = Regex(
            "(?i)(\\\"(?:username|user|password|pass|access_token|accessToken|api_key|apikey|token|auth|key|mac)\\\"\\s*:\\s*\\\")([^\\\"]*)(\\\")",
        )

        fun redact(raw: String): String = raw
            .replace(Regex("(?i)//([^:/\\s]+):([^@/\\s]+)@"), "//<redacted>:<redacted>@")
            .replace(Regex("(?i)/(live|movie|series|timeshift)/([^/?#\\s]+)/([^/?#\\s]+)"), "/$1/<redacted>/<redacted>")
            .replace(credentialQueryParam, "$1=<redacted>")
            .replace(queryParamValue, "$1=<redacted>")
            .replace(credentialHeader, "$1 <redacted>")
            .replace(credentialJsonField, "$1<redacted>$3")

        internal fun safeRequestLabel(request: Request): String =
            "${request.method} ${safeOrigin(request.url)}"

        internal fun httpErrorMessage(statusCode: Int, request: Request): String =
            "HTTP $statusCode for ${safeRequestLabel(request)}"

        private fun safeOrigin(url: HttpUrl): String {
            val host = url.host.let { if (':' in it) "[$it]" else it }
            val defaultPort = (url.scheme == "http" && url.port == 80) ||
                (url.scheme == "https" && url.port == 443)
            return "${url.scheme}://$host${if (defaultPort) "" else ":${url.port}"}"
        }

    }
}

private fun Response.trackBodyClose(requestLabel: String, onClosed: () -> Unit): Response {
    val originalBody = body
    if (originalBody == null) {
        onClosed()
        return this
    }
    val completed = AtomicBoolean(false)
    fun complete() {
        if (completed.compareAndSet(false, true)) onClosed()
    }
    val trackingSource = object : ForwardingSource(originalBody.source()) {
        override fun read(sink: Buffer, byteCount: Long): Long =
            try {
                super.read(sink, byteCount).also { if (it == -1L) complete() }
            } catch (error: Exception) {
                complete()
                throw error.credentialSafeBodyFailure(requestLabel)
            }

        override fun close() {
            try {
                super.close()
            } catch (error: Exception) {
                throw error.credentialSafeBodyFailure(requestLabel)
            } finally {
                complete()
            }
        }
    }
    val trackingBody = object : ResponseBody() {
        private val bufferedSource by lazy(trackingSource::buffer)
        override fun contentType() = originalBody.contentType()
        override fun contentLength() = originalBody.contentLength()
        override fun source(): BufferedSource = bufferedSource
    }
    return newBuilder().body(trackingBody).build()
}

private fun Exception.credentialSafeBodyFailure(requestLabel: String): Exception =
    if (this is HttpTransportException) this else toCredentialSafeFailure(requestLabel)

class HttpException(
    val statusCode: Int,
    override val message: String,
    val errorCode: String? = null,
) : RuntimeException(message)

class HttpRequestException(override val message: String) : IllegalArgumentException(message)

class HttpTransportException internal constructor(
    val failureType: String,
    override val message: String,
) : IOException(message)

private class CredentialSafeCall(private val delegate: Call) : Call by delegate {
    private val requestLabel = HttpClient.safeRequestLabel(delegate.request())

    override fun execute(): Response = try {
        delegate.execute()
    } catch (error: Exception) {
        throw error.toCredentialSafeFailure(requestLabel)
    }

    override fun enqueue(responseCallback: Callback) {
        delegate.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                responseCallback.onFailure(this@CredentialSafeCall, e.toCredentialSafeFailure(requestLabel))
            }

            override fun onResponse(call: Call, response: Response) {
                responseCallback.onResponse(this@CredentialSafeCall, response)
            }
        })
    }

    override fun clone(): Call = CredentialSafeCall(delegate.clone())
}

private fun Throwable.toCredentialSafeFailure(requestLabel: String): HttpTransportException {
    return credentialSafeFailure(this, requestLabel)
}

internal fun credentialSafeFailure(error: Throwable, requestLabel: String): HttpTransportException {
    val failureType = error.safeFailureType()
    return HttpTransportException(
        failureType = failureType,
        message = "$requestLabel failed ($failureType)",
    )
}

internal fun httpFailure(response: Response): HttpException {
    val failure = HttpException(
        statusCode = response.code,
        message = HttpClient.httpErrorMessage(response.code, response.request),
        errorCode = response.safeErrorCode(),
    )
    response.close()
    return failure
}

private val errorCodeField = Regex("\\\"code\\\"\\s*:\\s*\\\"([a-z0-9_]{1,64})\\\"")
private val retainedErrorCodes = setOf("stale_cursor")

private fun Response.safeErrorCode(): String? = runCatching {
    errorCodeField.find(peekBody(4_096L).string())
        ?.groupValues
        ?.getOrNull(1)
        ?.takeIf(retainedErrorCodes::contains)
}.getOrNull()

private fun Throwable.safeFailureType(): String =
    javaClass.simpleName.takeIf(String::isNotBlank) ?: "TransportError"
