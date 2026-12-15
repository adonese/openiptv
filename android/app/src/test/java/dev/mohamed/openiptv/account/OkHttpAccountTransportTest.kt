package dev.mohamed.openiptv.account

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OkHttpAccountTransportTest {
    @Test
    fun heldMetadataRequestsDoNotQueueInteractiveReadAtTheSharedAccountOrigin() = runBlocking {
        val entered = CountDownLatch(5)
        val release = CountDownLatch(1)
        val calls = accountCatalogOkHttpClient().newBuilder().addInterceptor { chain ->
            if (chain.request().url.queryParameter("held") != null) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            response(chain.request(), "{}".toResponseBody())
        }.build()
        val client = AccountHttpClient(OkHttpAccountTransport(calls))
        val pending = List(5) { index ->
            launch(start = CoroutineStart.UNDISPATCHED) { client.getCancellable("$TARGET?held=$index") }
        }
        try {
            assertTrue("Metadata calls must be held while testing the interactive request", entered.await(2, TimeUnit.SECONDS))
            assertEquals(200, withTimeout(2_000L) { client.getCancellable(TARGET) }.status)
            assertEquals("The interactive response must arrive before metadata is released", 1L, release.count)
        } finally {
            release.countDown()
            pending.forEach { it.cancel() }
            pending.forEach { it.join() }
            calls.dispatcher.executorService.shutdown()
            calls.connectionPool.evictAll()
        }
    }

    @Test
    fun cancelledCatalogBodyClosesCallAndReleasesInteractivePermit() = runBlocking {
        val source = StalledAccountSource()
        val body = object : ResponseBody() {
            private val buffered = source.buffer()
            override fun contentType() = null
            override fun contentLength() = -1L
            override fun source(): BufferedSource = buffered
        }
        lateinit var call: AccountFixtureCall
        val client = AccountHttpClient(OkHttpAccountTransport(object : Call.Factory {
            override fun newCall(request: Request): Call =
                AccountFixtureCall(request, { response(request, body) }, source::close).also { call = it }
        }))
        val permit = Semaphore(1)
        var returned = false
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            permit.withPermit {
                client.getCancellable(TARGET, "account-token")
                returned = true
            }
        }
        try {
            assertTrue("The response must be blocked in an actual body read", source.started.await(2, TimeUnit.SECONDS))
            withTimeout(2_000L) { request.cancelAndJoin() }
            assertTrue(call.isCanceled())
            assertFalse(returned)
            assertEquals(1, permit.availablePermits)
            assertTrue("The callback must drain after socket cancellation", call.finished.await(2, TimeUnit.SECONDS))
        } finally {
            source.close()
            request.cancelAndJoin()
        }
    }

    @Test
    fun accountTransportKeepsCatalogLimitsAndDoesNotFollowRedirects() {
        val client = accountCatalogOkHttpClient()
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertNull(client.cache)
        assertEquals(AccountHttpTimeouts.CATALOG.connectMillis, client.connectTimeoutMillis)
        assertEquals(AccountHttpTimeouts.CATALOG.readMillis, client.readTimeoutMillis)
        assertEquals(AccountHttpTimeouts.CATALOG.totalMillis, client.callTimeoutMillis)
    }

    @Test
    fun conditionalMetadataAndProviderBoundarySurviveCancellableRead() = runBlocking {
        var seen: Request? = null
        val client = fixture { request ->
            seen = request
            response(request, "".toResponseBody(), 304).newBuilder()
                .header("ETag", "\"home-3\"")
                .header("Set-Cookie", "not-exposed")
                .header("Content-Length", "999999999")
                .build()
        }
        val result = client.getCancellable(
            TARGET, "account-token",
            mapOf("If-None-Match" to "\"home-3\"", MANAGED_PROVIDER_HEADER to "owned-provider"),
        )
        assertEquals(304, result.status)
        assertEquals("", result.body)
        assertEquals(listOf("\"home-3\""), result.headers["etag"])
        assertFalse(result.headers.containsKey("set-cookie"))
        assertEquals("Bearer account-token", seen?.header("Authorization"))
        assertEquals("owned-provider", seen?.header(MANAGED_PROVIDER_HEADER))
        assertEquals("\"home-3\"", seen?.header("If-None-Match"))
        assertNull("OkHttp must negotiate compression itself", seen?.header("Accept-Encoding"))
    }

    @Test
    fun gzipResponseIsDecodedAndItsDecodedSizeIsBudgeted() {
        val json = "{\"rows\":\"" + "a".repeat(4_000) + "\"}"
        val gzipped = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(json.toByteArray(Charsets.UTF_8)) }
        }.toByteArray()
        val acceptEncoding = AtomicReference<String?>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange ->
            try {
                acceptEncoding.set(exchange.requestHeaders.getFirst("Accept-Encoding"))
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.responseHeaders.add("Content-Encoding", "gzip")
                exchange.sendResponseHeaders(200, gzipped.size.toLong())
                exchange.responseBody.write(gzipped)
            } finally {
                exchange.close()
            }
        }
        server.start()
        val calls = accountCatalogOkHttpClient()
        try {
            // The transport itself is scheme-agnostic; AccountHttpClient is what enforces HTTPS.
            val request = AccountHttpRequest("GET", "http://127.0.0.1:${server.address.port}/v1/me/home", null, null, null)
            assertEquals(json, OkHttpAccountTransport(calls).execute(request).body)
            assertEquals("gzip", acceptEncoding.get())
            // The compressed body fits this budget; the decoded body does not.
            val error = assertThrows(AccountHttpTransportException::class.java) {
                OkHttpAccountTransport(calls, maxResponseBytes = gzipped.size * 2).execute(request)
            }
            assertEquals(AccountHttpFailure.RESPONSE_TOO_LARGE, error.failure)
        } finally {
            server.stop(0)
            calls.dispatcher.executorService.shutdown()
            calls.connectionPool.evictAll()
        }
    }

    @Test
    fun incrementalDecoderCountsUtf8BytesWithUnknownLength() = runBlocking {
        val client = fixture(limit = 4) { request ->
            val bytes = "ééé".toByteArray(Charsets.UTF_8)
            val body = object : ResponseBody() {
                private val source = Buffer().write(bytes)
                override fun contentType() = null
                override fun contentLength() = -1L
                override fun source(): BufferedSource = source
            }
            response(request, body)
        }
        val error = try {
            client.getCancellable(TARGET)
            throw AssertionError("Oversized response was accepted")
        } catch (error: AccountHttpTransportException) { error }
        assertEquals(AccountHttpFailure.RESPONSE_TOO_LARGE, error.failure)
    }

    @Test
    fun malformedUtf8AndTransportFailuresRemainCredentialSafe() {
        val invalidUtf8 = fixture { request -> response(request, byteArrayOf(0xc3.toByte(), 0x28).toResponseBody()) }
        val malformed = assertThrows(AccountHttpTransportException::class.java) { invalidUtf8.get(TARGET) }
        assertEquals(AccountHttpFailure.REQUEST_FAILED, malformed.failure)
        val failing = fixture { throw IOException("https://secret.example.test/private?token=do-not-log") }
        val error = assertThrows(AccountHttpTransportException::class.java) { failing.get(TARGET) }
        assertFalse(error.toString().contains("do-not-log"))
        assertNull(error.cause)
    }

    @Test
    fun cancellableJsonRetainsTheValidatedMutationBody() = runBlocking {
        var seen: Request? = null
        val client = fixture { request ->
            seen = request
            response(request, "{\"results\":[]}".toResponseBody())
        }
        val body = "{\"progress\":[]}"
        client.sendJsonCancellable(TARGET, "POST", body, "account-token", mapOf(MANAGED_PROVIDER_HEADER to "provider"))
        assertEquals("POST", seen?.method)
        assertEquals("application/json; charset=utf-8", seen?.body?.contentType()?.toString())
        assertEquals(body, Buffer().also { seen?.body?.writeTo(it) }.readUtf8())
        assertEquals("provider", seen?.header(MANAGED_PROVIDER_HEADER))
    }

    private fun fixture(limit: Int = 1024, handler: (Request) -> Response): AccountHttpClient =
        AccountHttpClient(OkHttpAccountTransport(object : Call.Factory {
            override fun newCall(request: Request): Call = AccountFixtureCall(request, { handler(request) })
        }, limit))

    private fun response(request: Request, body: ResponseBody, status: Int = 200): Response = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture").body(body).build()

    private companion object {
        const val TARGET = "https://catalog.example.test/v1/me/home"
    }
}

private class AccountFixtureCall(
    private val request: Request,
    private val response: () -> Response,
    private val cancelBody: () -> Unit = {},
) : Call {
    private val executed = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    val finished = CountDownLatch(1)
    override fun request(): Request = request
    override fun execute(): Response { executed.set(true); return response() }
    override fun enqueue(responseCallback: Callback) {
        check(executed.compareAndSet(false, true))
        Thread({
            try {
                responseCallback.onResponse(this, response())
            } catch (error: IOException) {
                responseCallback.onFailure(this, error)
            } finally { finished.countDown() }
        }, "account-http-fixture").apply { isDaemon = true; start() }
    }
    override fun cancel() { cancelled.set(true); cancelBody() }
    override fun isExecuted() = executed.get()
    override fun isCanceled() = cancelled.get()
    override fun timeout(): Timeout = Timeout.NONE
    override fun clone(): Call = AccountFixtureCall(request, response, cancelBody)
}

private class StalledAccountSource : Source {
    val started = CountDownLatch(1)
    private val closed = CountDownLatch(1)
    override fun read(sink: Buffer, byteCount: Long): Long {
        started.countDown()
        closed.await(5, TimeUnit.SECONDS)
        throw IOException("cancelled fixture socket")
    }
    override fun timeout(): Timeout = Timeout.NONE
    override fun close() { closed.countDown() }
}
