package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProviderInteractiveCancellationTest {
    @Test
    fun cancellingXtreamEpisodeLookupClosesTheStalledResponse() =
        assertRequestCancels(ProviderType.XTREAM) { it.seriesDetails(series) }

    @Test
    fun cancellingJellyfinEpisodeLookupClosesTheStalledResponse() =
        assertRequestCancels(ProviderType.JELLYFIN) { it.seriesDetails(series) }

    @Test
    fun cancellingJellyfinLoginClosesTheStalledResponse() =
        assertRequestCancels(ProviderType.JELLYFIN, authenticated = false) { it.resolvePlayback(series) }

    @Test
    fun cancellingStalkerPlaybackLinkClosesTheStalledResponse() =
        assertRequestCancels(ProviderType.STALKER, passStalkerHandshake = true) {
            it.resolvePlayback(series.copy(type = ContentType.LIVE, metadata = mapOf("stalker:cmd" to "channel-id")))
        }

    @Test
    fun cancellingValidationPropagatesForEveryInteractiveProvider() {
        listOf(ProviderType.XTREAM, ProviderType.JELLYFIN, ProviderType.STALKER).forEach { type ->
            assertRequestCancels(type) { it.validate() }
        }
    }

    private fun assertRequestCancels(
        type: ProviderType,
        authenticated: Boolean = true,
        passStalkerHandshake: Boolean = false,
        request: suspend (ProviderClient) -> Unit,
    ) = runBlocking {
        StalledProviderServer(passStalkerHandshake).use { server ->
            val http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext)
            val profile = ProviderProfile(
                id = 42L,
                name = "Cancellation fixture",
                type = type,
                serverUrl = server.baseUrl,
                macAddress = "00:1A:79:00:00:01",
            )
            val secrets = ProviderSecrets(
                username = "fixture",
                password = "fixture",
                accessToken = if (authenticated) "fixture-token" else "",
                userId = if (authenticated) "fixture-user" else "",
            )
            val client = when (type) {
                ProviderType.XTREAM -> XtreamProviderClient(profile, secrets, http, 0)
                ProviderType.JELLYFIN -> JellyfinProviderClient(profile, secrets, http, 0)
                ProviderType.STALKER -> StalkerProviderClient(profile, secrets, http)
                else -> error("Unsupported fixture type")
            }
            val returnedAfterCancellation = AtomicBoolean(false)
            val task = launch(Dispatchers.IO) {
                request(client)
                returnedAfterCancellation.set(true)
            }
            try {
                assertTrue("$type should start a request", server.responseStarted.await(5, TimeUnit.SECONDS))
                task.cancel()
                withTimeout(2_000L) { task.join() }
                assertFalse("$type must propagate cancellation", returnedAfterCancellation.get())
                assertTrue("$type should close its cancelled connection", server.connectionClosed.await(2, TimeUnit.SECONDS))
            } finally {
                task.cancel()
            }
        }
    }

    private val series = MediaEntry(
        id = "42:series:fixture",
        providerId = 42L,
        remoteId = "fixture",
        type = ContentType.SERIES,
        name = "Fixture",
    )
}

/** Supplies headers and a partial body so cancellation has to interrupt an active body read. */
internal class StalledProviderServer(private val passStalkerHandshake: Boolean = false) : AutoCloseable {
    private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
    private val sockets = Collections.synchronizedList(mutableListOf<Socket>())
    val baseUrl = "http://127.0.0.1:${server.localPort}"
    val responseStarted = CountDownLatch(1)
    val connectionClosed = CountDownLatch(1)
    private val thread = Thread({
        try {
            while (!server.isClosed) {
                val socket = server.accept()
                sockets += socket
                socket.use { respond(it) }
            }
        } catch (_: SocketException) {
            // Closing the fixture interrupts accept() or a response read.
        }
    }, "provider-cancellation-fixture").apply { isDaemon = true; start() }

    private fun respond(socket: Socket) {
        val input = socket.getInputStream().bufferedReader()
        val requestLine = input.readLine().orEmpty()
        while (input.readLine()?.isNotBlank() == true) Unit
        val handshake = passStalkerHandshake && "action=handshake" in requestLine
        val body = if (handshake) """{"js":{"token":"fixture-token"}}""" else "{"
        val output = socket.getOutputStream()
        output.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${if (handshake) body.length else 100_000}\r\n" +
                "Connection: close\r\n\r\n$body").toByteArray(),
        )
        output.flush()
        if (handshake) return
        responseStarted.countDown()
        try {
            while (input.read() != -1) Unit
        } finally {
            connectionClosed.countDown()
        }
    }

    override fun close() {
        server.close()
        synchronized(sockets) { sockets.forEach(Socket::close) }
        thread.join(1_000L)
    }
}
