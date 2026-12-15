package dev.mohamed.openiptv.playback

import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job

/**
 * Process-wide signal that playback, or the preparation of playback, is running. Low-priority
 * background work checks it between requests and waits instead of competing with the player.
 */
internal object PlaybackActivity {
    private val preparations = AtomicInteger(0)
    private val probes = CopyOnWriteArraySet<() -> Boolean>()

    /** Counts [job] as playback preparation until it completes or is cancelled. */
    fun trackPreparation(job: Job) {
        preparations.incrementAndGet()
        job.invokeOnCompletion { preparations.decrementAndGet() }
    }

    /** Registers a screen-level check, such as an open player route; returns its removal. */
    fun registerProbe(probe: () -> Boolean): () -> Unit {
        probes += probe
        return { probes -= probe }
    }

    val preparing: Boolean get() = preparations.get() > 0

    val active: Boolean
        get() = preparing || PlaybackRuntime.current.value != null || probes.any { it() }
}
