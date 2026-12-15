package dev.mohamed.openiptv.network

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HttpClientScopeTest {
    @Test
    fun cancellationClosesOnlyCallsInTheExactScope() = runBlocking {
        HangingHttpServer(expectedConnections = 2).use { server ->
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val http = HttpClient(context)
            val firstScope = ProviderRequestScope(41L, "first")
            val secondScope = ProviderRequestScope(41L, "second")
            val first = async(Dispatchers.IO) {
                runCatching { http.text(server.url, requestScope = firstScope) }.exceptionOrNull()
            }
            val second = async(Dispatchers.IO) {
                runCatching { http.text(server.url, requestScope = secondScope) }.exceptionOrNull()
            }
            try {
                assertTrue(server.connectionsAccepted.await(5, TimeUnit.SECONDS))

                http.cancelRequests(firstScope)

                assertTrue(withTimeout(5_000L) { first.await() } is HttpTransportException)
                assertTrue(
                    runCatching { http.text(server.url, requestScope = firstScope) }.exceptionOrNull()
                        is CancellationException,
                )
                delay(100L)
                assertFalse("A different sync generation must remain connected", second.isCompleted)

                http.cancelRequests(secondScope)
                assertTrue(withTimeout(5_000L) { second.await() } is HttpTransportException)
            } finally {
                http.cancelRequests(firstScope)
                http.cancelRequests(secondScope)
            }
        }
    }

    private class HangingHttpServer(expectedConnections: Int) : Closeable {
        private val server = ServerSocket(0, expectedConnections, InetAddress.getByName("127.0.0.1"))
        private val sockets = Collections.synchronizedList(mutableListOf<Socket>())
        val connectionsAccepted = CountDownLatch(expectedConnections)
        val url = "http://127.0.0.1:${server.localPort}/hang"
        private val acceptThread = Thread({
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    sockets += socket
                    socket.getOutputStream().apply {
                        write(
                            (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: text/plain\r\n" +
                                    "Content-Length: 100000\r\n" +
                                    "Connection: keep-alive\r\n\r\n" +
                                    "partial"
                                ).toByteArray(),
                        )
                        flush()
                    }
                    connectionsAccepted.countDown()
                }
            } catch (_: SocketException) {
                // Closing the fixture interrupts accept().
            }
        }, "http-client-scope-test").apply {
            isDaemon = true
            start()
        }

        override fun close() {
            server.close()
            synchronized(sockets) { sockets.forEach(Socket::close) }
            acceptThread.join(1_000L)
        }
    }
}
