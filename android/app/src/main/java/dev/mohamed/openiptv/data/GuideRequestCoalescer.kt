package dev.mohamed.openiptv.data

import java.util.LinkedHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class GuideRequestWindow(
    val fromAt: Long,
    val toAt: Long,
)

internal data class GuideRequestKey(
    val providerId: Long,
    val configurationRevision: Long,
    val mediaId: String,
    val window: GuideRequestWindow,
    val accountBoundary: PersonalizationBoundary? = null,
)

/**
 * Expands nearly identical guide windows to a common boundary so route refreshes that differ only
 * by a few milliseconds can reuse the same remote response. Callers still filter the shared
 * response back to their exact requested window.
 */
internal fun coalescedGuideWindow(
    fromAt: Long,
    toAt: Long,
    bucketMs: Long = 30_000L,
): GuideRequestWindow {
    require(fromAt >= 0L && toAt > fromAt)
    require(bucketMs > 0L)
    val startRemainder = fromAt % bucketMs
    val normalizedFromAt = fromAt - startRemainder
    val endRemainder = toAt % bucketMs
    val normalizedToAt = if (endRemainder == 0L) {
        toAt
    } else {
        val increment = bucketMs - endRemainder
        if (Long.MAX_VALUE - toAt < increment) Long.MAX_VALUE else toAt + increment
    }
    return GuideRequestWindow(normalizedFromAt, normalizedToAt)
}

/**
 * A bounded, short-lived single-flight cache. A cancelled UI waiter does not immediately cancel a
 * request that an equivalent recomposition is about to reuse. If nobody reattaches within
 * [orphanGraceMs], the orphaned request is cancelled so rapid scrolling cannot build an unbounded
 * queue of off-screen guide work.
 */
internal class GuideRequestCoalescer<K : Any, V>(
    private val scope: CoroutineScope,
    private val successTtlMs: Long,
    private val orphanGraceMs: Long,
    private val maxEntries: Int,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    init {
        require(successTtlMs >= 0L)
        require(orphanGraceMs > 0L)
        require(maxEntries > 0)
    }

    private class Entry<V>(
        val deferred: Deferred<V>,
        var waiters: Int,
        var completedAtMs: Long? = null,
        var orphanCancellation: Job? = null,
    )

    private data class Lease<V>(
        val entry: Entry<V>,
        val start: Boolean,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<K, Entry<V>>(16, 0.75f, true)

    suspend fun load(key: K, loader: suspend () -> V): V {
        val lease = synchronized(lock) { acquireLocked(key, loader) }
        if (lease.start) lease.entry.deferred.start()
        return try {
            lease.entry.deferred.await()
        } finally {
            release(key, lease.entry)
        }
    }

    private fun acquireLocked(key: K, loader: suspend () -> V): Lease<V> {
        val now = nowMs()
        pruneExpiredLocked(now)
        entries[key]?.let { existing ->
            existing.waiters += 1
            existing.orphanCancellation?.cancel()
            existing.orphanCancellation = null
            return Lease(existing, start = false)
        }

        evictForCapacityLocked()
        lateinit var entry: Entry<V>
        val deferred = scope.async(start = CoroutineStart.LAZY) { loader() }
        entry = Entry(deferred = deferred, waiters = 1)
        deferred.invokeOnCompletion { failure -> complete(key, entry, failure) }
        entries[key] = entry
        return Lease(entry, start = true)
    }

    private fun complete(key: K, entry: Entry<V>, failure: Throwable?) {
        synchronized(lock) {
            if (entries[key] !== entry) return
            entry.orphanCancellation?.cancel()
            entry.orphanCancellation = null
            if (failure == null && (successTtlMs > 0L || entry.waiters > 0)) {
                entry.completedAtMs = nowMs()
            } else {
                entries.remove(key)
            }
        }
    }

    private fun release(key: K, entry: Entry<V>) {
        synchronized(lock) {
            if (entries[key] !== entry) return
            check(entry.waiters > 0)
            entry.waiters -= 1
            if (entry.waiters != 0) return
            if (successTtlMs == 0L && entry.deferred.isCompleted) {
                entries.remove(key)
                return
            }
            if (!entry.deferred.isActive) return
            entry.orphanCancellation = scope.launch {
                delay(orphanGraceMs)
                val cancel = synchronized(lock) {
                    if (entries[key] === entry && entry.waiters == 0 && entry.deferred.isActive) {
                        entries.remove(key)
                        true
                    } else {
                        false
                    }
                }
                if (cancel) {
                    entry.deferred.cancel(CancellationException("Guide request is no longer visible"))
                }
            }
        }
    }

    private fun pruneExpiredLocked(now: Long) {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val (_, entry) = iterator.next()
            val completedAt = entry.completedAtMs ?: continue
            if (entry.waiters == 0 && (successTtlMs == 0L || now - completedAt > successTtlMs)) {
                entry.orphanCancellation?.cancel()
                iterator.remove()
            }
        }
    }

    private fun evictForCapacityLocked() {
        while (entries.size >= maxEntries) {
            val candidate = entries.entries.firstOrNull { (_, entry) -> entry.waiters == 0 }
                ?: return
            entries.remove(candidate.key)
            candidate.value.orphanCancellation?.cancel()
            if (candidate.value.deferred.isActive) {
                candidate.value.deferred.cancel(CancellationException("Guide request cache is full"))
            }
        }
    }
}
