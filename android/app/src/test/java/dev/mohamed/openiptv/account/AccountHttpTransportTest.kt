package dev.mohamed.openiptv.account

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountHttpTransportTest {
    @Test
    fun catalogAcceptsProductionSizedUtf8WithDeclaredOrStreamedLength() {
        val body = "{\"plot\":\"${"قصة".repeat(500_000)}\"}"
        val bytes = body.toByteArray(Charsets.UTF_8)
        assertTrue(bytes.size > 2_618_789) // Measured maximum-page Home response on the Fire TV.
        for (declared in listOf(null, bytes.size.toLong())) {
            val connection = ResponseConnection(ByteArrayInputStream(bytes), declared)
            assertEquals(body, client(connection, MAX_ACCOUNT_CATALOG_RESPONSE_BYTES).get(TARGET).body)
            assertTrue(connection.disconnected)
            assertFalse(connection.instanceFollowRedirects)
        }
    }

    @Test
    fun identityRetainsItsSmallerByteBudget() {
        val exact = RepeatedInput(MAX_ACCOUNT_IDENTITY_RESPONSE_BYTES)
        assertEquals(MAX_ACCOUNT_IDENTITY_RESPONSE_BYTES,
            client(ResponseConnection(exact)).get(TARGET).body.length)
        val over = RepeatedInput(MAX_ACCOUNT_IDENTITY_RESPONSE_BYTES + 1)
        val failure = assertThrows(AccountHttpTransportException::class.java) {
            client(ResponseConnection(over)).get(TARGET)
        }
        assertEquals(AccountHttpFailure.RESPONSE_TOO_LARGE, failure.failure)
        assertTrue(over.closed)
    }

    @Test
    fun catalogAcceptsExactlyItsBudgetAndRejectsOneMoreByteWithoutDraining() {
        val exact = RepeatedInput(MAX_ACCOUNT_CATALOG_RESPONSE_BYTES)
        assertEquals(MAX_ACCOUNT_CATALOG_RESPONSE_BYTES,
            client(ResponseConnection(exact), MAX_ACCOUNT_CATALOG_RESPONSE_BYTES).get(TARGET).body.length)
        for (declared in listOf(null, 1L)) {
            val over = RepeatedInput(MAX_ACCOUNT_CATALOG_RESPONSE_BYTES + 100_000)
            val connection = ResponseConnection(over, declared)
            val failure = assertThrows(AccountHttpTransportException::class.java) {
                client(connection, MAX_ACCOUNT_CATALOG_RESPONSE_BYTES).get(TARGET)
            }
            assertEquals(AccountHttpFailure.RESPONSE_TOO_LARGE, failure.failure)
            assertEquals(MAX_ACCOUNT_CATALOG_RESPONSE_BYTES + 1, over.consumed)
            assertTrue(over.closed)
            assertTrue(connection.disconnected)
        }
    }

    @Test
    fun oversizedDeclaredBodyIsRejectedBeforeOpeningTheStream() {
        val connection = ResponseConnection(RepeatedInput(1), MAX_ACCOUNT_CATALOG_RESPONSE_BYTES + 1L)
        val failure = assertThrows(AccountHttpTransportException::class.java) {
            client(connection, MAX_ACCOUNT_CATALOG_RESPONSE_BYTES).get(TARGET)
        }
        assertEquals(AccountHttpFailure.RESPONSE_TOO_LARGE, failure.failure)
        assertEquals(0, connection.streamOpens)
        assertTrue(connection.disconnected)
        assertEquals(null, failure.cause)
    }

    @Test
    fun utf8BytesAreBoundedAndMalformedTextIsStillRejected() {
        val multibyte = "界".repeat(MAX_ACCOUNT_IDENTITY_RESPONSE_BYTES / 3 + 1).toByteArray(Charsets.UTF_8)
        val failure = assertThrows(AccountHttpTransportException::class.java) {
            client(ResponseConnection(ByteArrayInputStream(multibyte))).get(TARGET)
        }
        assertEquals(AccountHttpFailure.RESPONSE_TOO_LARGE, failure.failure)
        val malformed = byteArrayOf(0xc3.toByte(), 0x28)
        val invalid = assertThrows(AccountHttpTransportException::class.java) {
            client(ResponseConnection(ByteArrayInputStream(malformed))).get(TARGET)
        }
        assertEquals(AccountHttpFailure.REQUEST_FAILED, invalid.failure)
        assertEquals(null, invalid.cause)
    }

    @Test
    fun notModifiedPreservesValidatorWithoutReadingARepresentationBody() {
        val connection = ResponseConnection(RepeatedInput(1), MAX_ACCOUNT_CATALOG_RESPONSE_BYTES + 1L, 304)
        val response = client(connection).get(TARGET)
        assertEquals(304, response.status)
        assertEquals("", response.body)
        assertEquals(listOf("\"home\""), response.headers["etag"])
        assertEquals(0, connection.streamOpens)
        assertTrue(connection.disconnected)
    }

    @Test
    fun catalogHasItsOwnProviderWaitBudgetWhileIdentityKeepsShortTimeouts() {
        for (budget in AccountHttpTimeouts.entries) {
            var clock = 0L
            val connection = ResponseConnection(ByteArrayInputStream("{}".toByteArray())) {
                assertEquals(budget.readMillis, it.readTimeout)
                // Reproduce a cold provider response and socket timeout without sleeping.
                if (it.readTimeout < 25_000) throw java.net.SocketTimeoutException()
                clock += 25_000_000_000L
            }
            val client = AccountHttpClient(UrlConnectionAccountTransport(
                timeouts = budget,
                nanoTime = { clock },
                openConnection = { connection },
            ))
            if (budget == AccountHttpTimeouts.IDENTITY) {
                assertThrows(AccountHttpTransportException::class.java) { client.get(TARGET) }
            } else {
                assertEquals("{}", client.get(TARGET).body)
            }
            assertEquals(budget.connectMillis, connection.connectTimeout)
            assertEquals(budget.readMillis, connection.readTimeout)
            assertFalse(connection.instanceFollowRedirects)
            assertTrue(connection.disconnected)
        }
    }

    @Test
    fun expiredTotalBudgetRejectsEvenBodylessResponsesAndDisconnects() {
        for (budget in AccountHttpTimeouts.entries) {
            var clock = 0L
            val connection = ResponseConnection(RepeatedInput(1), status = 304) {
                clock = budget.totalMillis * 1_000_000L
            }
            val client = AccountHttpClient(UrlConnectionAccountTransport(
                timeouts = budget,
                nanoTime = { clock },
                openConnection = { connection },
            ))
            assertThrows(AccountHttpTransportException::class.java) { client.get(TARGET) }
            assertEquals(0, connection.streamOpens)
            assertTrue(connection.disconnected)
        }
    }

    @Test
    fun streamingCannotExtendCatalogTotalBudget() {
        var clock = 0L
        var closed = false
        val body = object : ByteArrayInputStream("{}".toByteArray()) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                clock = AccountHttpTimeouts.CATALOG.totalMillis * 1_000_000L
                return super.read(buffer, offset, length)
            }
            override fun close() { closed = true }
        }
        val connection = ResponseConnection(body)
        val client = AccountHttpClient(UrlConnectionAccountTransport(
            timeouts = AccountHttpTimeouts.CATALOG,
            nanoTime = { clock },
            openConnection = { connection },
        ))
        assertThrows(AccountHttpTransportException::class.java) { client.get(TARGET) }
        assertTrue(closed)
        assertTrue(connection.disconnected)
    }

    private fun client(connection: ResponseConnection, limit: Int = MAX_ACCOUNT_IDENTITY_RESPONSE_BYTES) =
        AccountHttpClient(UrlConnectionAccountTransport(limit) { connection })

    private class ResponseConnection(
        private val body: InputStream,
        private val declared: Long? = null,
        private val status: Int = 200,
        private val onResponse: (ResponseConnection) -> Unit = {},
    ) : HttpURLConnection(URL(TARGET)) {
        var disconnected = false
        var streamOpens = 0
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() { disconnected = true }
        override fun getResponseCode(): Int {
            onResponse(this)
            return status
        }
        override fun getInputStream(): InputStream = body.also { streamOpens++ }
        override fun getErrorStream(): InputStream = inputStream
        override fun getHeaderField(name: String): String? = when (name.lowercase()) {
            "content-length" -> declared?.toString()
            "etag" -> "\"home\""
            else -> null
        }
    }

    private class RepeatedInput(private val size: Int) : InputStream() {
        var consumed = 0
        var closed = false
        override fun read(): Int = if (consumed == size) -1 else 'x'.code.also { consumed++ }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (consumed == size) return -1
            val count = minOf(length, size - consumed)
            buffer.fill('x'.code.toByte(), offset, offset + count)
            consumed += count
            return count
        }
        override fun close() { closed = true }
    }

    private companion object {
        const val TARGET = "https://catalog.example.test/v1/me/home"
    }
}
