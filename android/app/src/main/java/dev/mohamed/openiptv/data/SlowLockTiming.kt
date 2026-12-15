package dev.mohamed.openiptv.data

import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.util.Log

/** Time the existing monitor; log after releasing it, including on early return or failure. */
internal inline fun <T> timedSynchronized(lock: Any, name: String, block: () -> T): T {
    val requestedAt = SystemClock.elapsedRealtime()
    var acquiredAt = requestedAt
    var heldMs = 0L
    return try {
        synchronized(lock) {
            acquiredAt = SystemClock.elapsedRealtime()
            try {
                block()
            } finally {
                heldMs = SystemClock.elapsedRealtime() - acquiredAt
            }
        }
    } finally {
        logSlowLock(name, heldMs, acquiredAt - requestedAt)
    }
}

/** Same transaction semantics as IptvDatabase.transaction; hold includes commit/rollback. */
internal inline fun <T> SQLiteDatabase.timedTransaction(name: String, block: () -> T): T {
    val requestedAt = SystemClock.elapsedRealtime()
    beginTransaction()
    val acquiredAt = SystemClock.elapsedRealtime()
    return try {
        val result = block()
        setTransactionSuccessful()
        result
    } finally {
        try {
            endTransaction()
        } finally {
            logSlowLock(name, SystemClock.elapsedRealtime() - acquiredAt, acquiredAt - requestedAt)
        }
    }
}

/** Callers supply fixed source-code site names only, never identifiers or other user data. */
internal fun logSlowLock(name: String, heldMs: Long, waitMs: Long) {
    if (heldMs >= 250L || waitMs >= 250L) {
        Log.w("OpenIPTV/Locks", "event=slow_lock name=$name held_ms=$heldMs wait_ms=$waitMs")
    }
}
