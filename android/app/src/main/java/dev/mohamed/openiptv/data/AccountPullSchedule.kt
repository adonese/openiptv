package dev.mohamed.openiptv.data

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Minimum age of the last successful full account pull before an outbox drain repeats it. */
internal const val ACCOUNT_PULL_INTERVAL_MS = 15 * 60_000L

/**
 * Rate-limits the full account pulls (favorites, hidden channels, progress and subtitle
 * preferences) that follow an account outbox drain. Uploads never wait for this schedule.
 *
 * A pull is due when this process has no successful pull for the scope and provider
 * configuration revision, when the last one started at least [intervalMs] ago, or after [force].
 * State is in memory, so every process starts due. Callers serialize [pullIfDue] per scope.
 */
internal class AccountPullSchedule(
    private val elapsedRealtimeMs: () -> Long,
    private val intervalMs: Long = ACCOUNT_PULL_INTERVAL_MS,
) {
    private class Success(val configurationRevision: Long, val startedAtMs: Long)

    private val successes = ConcurrentHashMap<PersonalizationScope, Success>()
    private val forced: MutableSet<PersonalizationScope> = Collections.newSetFromMap(ConcurrentHashMap<PersonalizationScope, Boolean>())

    /** Makes the next [pullIfDue] for [scope] pull regardless of the interval. */
    fun force(scope: PersonalizationScope) {
        forced += scope
    }

    /** Whether [pullIfDue] would pull [scope] now. Unlike [pullIfDue], it keeps a pending [force]. */
    fun isDue(scope: PersonalizationScope, configurationRevision: Long): Boolean =
        scope in forced || dueWithoutForce(scope, configurationRevision, elapsedRealtimeMs())

    /**
     * Runs [pull] when it is due and returns whether it ran. Success is recorded only after
     * [pull] returns normally; a failed pull leaves the scope due. A [force] that arrives while
     * [pull] runs stays pending for the next call.
     */
    suspend fun pullIfDue(
        scope: PersonalizationScope,
        configurationRevision: Long,
        pull: suspend () -> Unit,
    ): Boolean {
        val wasForced = forced.remove(scope)
        val now = elapsedRealtimeMs()
        if (!wasForced && !dueWithoutForce(scope, configurationRevision, now)) return false
        successes.remove(scope)
        pull()
        successes[scope] = Success(configurationRevision, now)
        return true
    }

    private fun dueWithoutForce(scope: PersonalizationScope, configurationRevision: Long, now: Long): Boolean {
        val last = successes[scope]
        return last == null ||
            last.configurationRevision != configurationRevision ||
            now - last.startedAtMs >= intervalMs
    }
}
