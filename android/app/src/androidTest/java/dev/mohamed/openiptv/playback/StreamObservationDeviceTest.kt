@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.StreamObservationOutbox
import dev.mohamed.openiptv.data.QueuedStreamObservation
import dev.mohamed.openiptv.data.decodeStreamObservationAcknowledgement
import java.net.ServerSocket
import java.util.UUID
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StreamObservationDeviceTest {
    @Test fun capturesRedirectAndReadsWithoutChangingMediaBytes() {
        ServerSocket(0).use { server ->
            val url = "http://127.0.0.1:${server.localPort}"
            val worker = thread {
                repeat(2) { index -> server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.getInputStream().bufferedReader()
                    while (input.readLine().orEmpty().isNotEmpty()) { }
                    val response = if (index == 0) "HTTP/1.1 302 Found\r\nLocation: $url/final.ts\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        else "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello"
                    socket.getOutputStream().write(response.toByteArray())
                } }
            }
            val samples = mutableListOf<StreamTransferSample>()
            val source = ObservedHttpDataSource(DefaultHttpDataSource.Factory().createDataSource(), { samples.add(it); Unit })
            val bytes = ByteArray(20)
            try {
                assertEquals(5L, source.open(DataSpec(Uri.parse("$url/original.ts"))))
                assertEquals(5, source.read(bytes, 0, 20))
                assertEquals(C.RESULT_END_OF_INPUT, source.read(bytes, 5, 15))
            } finally { source.close() }
            worker.join(5000)
            assertEquals("hello", String(bytes, 0, 5))
            assertEquals(1, samples.size)
            val sample = samples.single()
            assertEquals("$url/original.ts", sample.requestUrl)
            assertEquals("$url/final.ts", sample.resolvedUrl)
            assertEquals(5L, sample.bytesRead)
            assertEquals(200, sample.httpStatus)
            assertEquals("completed", sample.outcome)
            assertNotNull(sample.ttfbMs)
        }
    }

    @Test fun outboxSurvivesReopenAndRequiresExactAccountAcknowledgement() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val databaseName = "stream-observation-test-${UUID.randomUUID()}.db"
        val event = UUID.randomUUID().toString()
        StreamObservationOutbox(context, databaseName).use { store ->
            store.enqueue(QueuedStreamObservation(event, "account-a", JSONObject().put("event_id", event).put("url", "https://example.invalid/private-token").toString()))
        }
        StreamObservationOutbox(context, databaseName).use { store ->
            assertTrue(store.batch("account-b").isEmpty())
            val pending = store.batch("account-a")
            assertEquals(event, pending.single().id)
            store.acknowledge("account-b", listOf(event))
            assertEquals(1, store.batch("account-a").size)
            val ack = decodeStreamObservationAcknowledgement("{\"schema_version\":1,\"accepted_event_ids\":[\"$event\"]}", listOf(event))
            store.acknowledge("account-a", ack)
            assertTrue(store.batch("account-a").isEmpty())
        }
        context.deleteDatabase(databaseName)
    }

    @Test fun encryptedQueueBoundsUploadBytesAndSkipsCorruptRecords() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val databaseName = "stream-observation-test-${UUID.randomUUID()}.db"
        try {
            StreamObservationOutbox(context, databaseName).use { store ->
                val ids = (0 until 10).map { UUID.randomUUID().toString() }
                ids.forEach { id ->
                    val payload = JSONObject().put("event_id", id).put("title", "secret-marker" + "x".repeat(60_000))
                    store.enqueue(QueuedStreamObservation(id, "account-a", payload.toString()))
                }
                store.readableDatabase.rawQuery("SELECT payload FROM outbox LIMIT 1", null).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertTrue(!String(cursor.getBlob(0), Charsets.UTF_8).contains("secret-marker"))
                }
                val pending = store.batch("account-a")
                assertTrue(pending.size in 1..9)
                assertTrue(pending.sumOf { it.payload.toByteArray(Charsets.UTF_8).size } <= 256 * 1024)
                store.writableDatabase.execSQL("UPDATE outbox SET payload=zeroblob(64) WHERE event_id=?", arrayOf(ids.first()))
                assertTrue(store.batch("account-a").none { it.id == ids.first() })
                store.acknowledge("account-a", ids)
                assertTrue(store.batch("account-a").isEmpty())
            }
        } finally { context.deleteDatabase(databaseName) }
    }

    @Test fun rejectsPartialDuplicateAndForeignAcknowledgements() {
        val ids = listOf("a", "b")
        for (raw in listOf(
            "{\"schema_version\":1,\"accepted_event_ids\":[\"a\"]}",
            "{\"schema_version\":1,\"accepted_event_ids\":[\"a\",\"a\"]}",
            "{\"schema_version\":1,\"accepted_event_ids\":[\"a\",\"foreign\"]}",
        )) assertTrue(runCatching { decodeStreamObservationAcknowledgement(raw, ids) }.isFailure)
    }
}
