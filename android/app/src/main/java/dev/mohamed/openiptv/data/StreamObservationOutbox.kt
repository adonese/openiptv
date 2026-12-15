package dev.mohamed.openiptv.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class QueuedStreamObservation(val id: String, val namespace: String, val payload: String)

/** Private, encrypted, bounded queue independent of catalog refreshes and account user-state swaps. */
internal class StreamObservationOutbox(context: Context, databaseName: String = "stream_observations.db") : SQLiteOpenHelper(context, databaseName, null, 1) {
    private val keyAlias = "${context.packageName}.stream_observations_v1"
    private val keyStore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE outbox(sequence INTEGER PRIMARY KEY AUTOINCREMENT, event_id TEXT NOT NULL UNIQUE, namespace TEXT NOT NULL, created_at INTEGER NOT NULL, payload BLOB NOT NULL)")
        db.execSQL("CREATE INDEX outbox_namespace ON outbox(namespace, sequence)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized
    fun enqueue(value: QueuedStreamObservation, now: Long = System.currentTimeMillis()) {
        val encrypted = encrypt(value)
        require(encrypted.size <= 64 * 1024)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertOrThrow("outbox", null, ContentValues().apply {
                put("event_id", value.id); put("namespace", value.namespace); put("created_at", now); put("payload", encrypted)
            })
            prune(db, now)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized
    fun batch(namespace: String, now: Long = System.currentTimeMillis()): List<QueuedStreamObservation> {
        val db = writableDatabase
        prune(db, now)
        return db.rawQuery("SELECT event_id, payload FROM outbox WHERE namespace=? ORDER BY sequence LIMIT 10", arrayOf(namespace)).use { cursor ->
            buildList {
                var bytes = 0
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val payload = try {
                        decrypt(id, namespace, cursor.getBlob(1))
                    } catch (_: javax.crypto.AEADBadTagException) {
                        // A corrupt row must not block every later sample in the partition.
                        db.delete("outbox", "namespace=? AND event_id=?", arrayOf(namespace, id))
                        continue
                    }
                    bytes += payload.toByteArray(Charsets.UTF_8).size
                    // Leave ample room for JSON framing within the account transport's 512 KiB limit.
                    if (bytes > 256 * 1024) break
                    add(QueuedStreamObservation(id, namespace, payload))
                }
            }
        }
    }

    @Synchronized
    fun namespaces(): List<String> =
        readableDatabase.rawQuery("SELECT DISTINCT namespace FROM outbox", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    @Synchronized
    fun acknowledge(namespace: String, ids: List<String>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ids.forEach { db.delete("outbox", "namespace=? AND event_id=?", arrayOf(namespace, it)) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun prune(db: SQLiteDatabase, now: Long) {
        db.delete("outbox", "created_at<?", arrayOf((now - 7 * 24 * 60 * 60 * 1000L).toString()))
        var bytes = 0L
        var count = 0
        var cutoff: Long? = null
        db.rawQuery("SELECT sequence, length(payload) FROM outbox ORDER BY sequence DESC", null).use { cursor ->
            while (cursor.moveToNext()) {
                bytes += cursor.getLong(1)
                if (++count > 2000 || bytes > 4 * 1024 * 1024L) { cutoff = cursor.getLong(0); break }
            }
        }
        cutoff?.let { db.delete("outbox", "sequence<=?", arrayOf(it.toString())) }
    }

    private fun encrypt(value: QueuedStreamObservation): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD("${value.namespace}:${value.id}".toByteArray(Charsets.UTF_8))
        return cipher.iv + cipher.doFinal(value.payload.toByteArray(Charsets.UTF_8))
    }

    private fun decrypt(id: String, namespace: String, encrypted: ByteArray): String {
        require(encrypted.size > 28) { "Invalid telemetry record" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
        cipher.updateAAD("$namespace:$id".toByteArray(Charsets.UTF_8))
        return cipher.doFinal(encrypted.copyOfRange(12, encrypted.size)).toString(Charsets.UTF_8)
    }

    private fun key(): SecretKey {
        (keyStore.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }
}
