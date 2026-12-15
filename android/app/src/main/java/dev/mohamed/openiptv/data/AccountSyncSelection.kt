package dev.mohamed.openiptv.data

/** Keeps unavailable events out of later batches in this drain; no durable row is removed. */
internal fun accountSyncExcludedEventsClause(eventIds: Set<String>): String {
    // Account drains inspect at most 200 entries of each kind. Keep all parameterized queries
    // below SQLite's conservative 999-variable limit even if a later caller changes that bound.
    require(eventIds.size <= 900) { "Too many account events were excluded from one query" }
    return if (eventIds.isEmpty()) "" else
        " AND event_id NOT IN (${eventIds.joinToString(",") { "?" }})"
}
