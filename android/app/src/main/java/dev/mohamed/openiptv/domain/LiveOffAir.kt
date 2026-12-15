package dev.mohamed.openiptv.domain

import java.net.URI

/**
 * When a live channel was last seen serving its provider's "nothing on" clip, in epoch ms. The
 * catalog sends it from any device's playback telemetry; this device's own observations overlay it.
 */
internal const val METADATA_LIVE_OFF_AIR_AT = "openiptv:off_air_at"

/** Event channels go live later, so a mark only describes about one programme slot. */
internal const val LIVE_OFF_AIR_TTL_MS = 30L * 60L * 1_000L

/** A catalog clock slightly ahead of the device must not make a fresh mark look expired. */
private const val LIVE_OFF_AIR_CLOCK_SKEW_MS = 5L * 60L * 1_000L

internal fun MediaEntry.liveOffAirAt(): Long? =
    metadata[METADATA_LIVE_OFF_AIR_AT]?.toLongOrNull()?.takeIf { it > 0L }

internal fun MediaEntry.isLiveOffAir(now: Long = System.currentTimeMillis()): Boolean =
    isLive && liveOffAirAt()?.let { at ->
        at <= now + LIVE_OFF_AIR_CLOCK_SKEW_MS && now - at < LIVE_OFF_AIR_TTL_MS
    } == true

/** Sets or clears the mark; returns the same instance when nothing changes. */
internal fun MediaEntry.withLiveOffAirAt(at: Long?): MediaEntry {
    val current = metadata[METADATA_LIVE_OFF_AIR_AT]
    return when {
        at == null -> if (current == null) this else copy(metadata = metadata - METADATA_LIVE_OFF_AIR_AT)
        current == at.toString() -> this
        else -> copy(metadata = metadata + (METADATA_LIVE_OFF_AIR_AT to at.toString()))
    }
}

/**
 * Providers answer a live channel that has nothing on by redirecting its address to a fixed clip,
 * e.g. `/live/user/pass/1697287.ts` to `http://other-host/video/black.ts`. Real live redirects keep
 * the stream's `/live/` path or its id. HLS is excluded: a playlist is always a finite file, so the
 * caller's finite-length check would mean nothing.
 */
internal fun isLiveOffAirRedirect(requestUrl: String, resolvedUrl: String?): Boolean {
    if (resolvedUrl.isNullOrBlank() || resolvedUrl == requestUrl) return false
    val request = runCatching { URI(requestUrl) }.getOrNull() ?: return false
    val resolved = runCatching { URI(resolvedUrl) }.getOrNull() ?: return false
    val requestPath = request.rawPath.orEmpty()
    val resolvedPath = resolved.rawPath.orEmpty()
    if (requestPath.endsWith(".m3u8", ignoreCase = true) || resolvedPath.endsWith(".m3u8", ignoreCase = true)) return false
    val streamId = requestPath.substringAfterLast('/').substringBefore('.').takeIf { it.length >= 2 } ?: return false
    val resolvedTarget = resolvedPath + "?" + resolved.rawQuery.orEmpty()
    return !resolvedTarget.contains("/live/", ignoreCase = true) && !resolvedTarget.contains(streamId)
}
