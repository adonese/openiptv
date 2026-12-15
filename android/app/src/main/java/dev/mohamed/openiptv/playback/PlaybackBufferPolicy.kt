package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.data.BufferProfile

internal data class BufferDurationsMs(
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val bufferForPlaybackMs: Int,
    val bufferForPlaybackAfterRebufferMs: Int,
)

internal data class LoadControlPolicy(
    val durations: BufferDurationsMs,
    val prioritizeTimeOverSizeThresholds: Boolean,
    val targetBufferBytes: Int? = null,
)

internal fun bufferDurationsMs(profile: BufferProfile, multiviewTile: Boolean = false): BufferDurationsMs {
    val durations = when (profile) {
        BufferProfile.LOW_LATENCY -> BufferDurationsMs(4_000, 18_000, 900, 1_800)
        // min == max keeps the buffer topped up instead of refilling only at 15 s, so a provider
        // slowdown meets a full buffer. On TV the byte target still caps memory (48 MiB ≈ 40 s at
        // 10 Mbit/s). Live loading is continuous anyway; its 15 s target offset is set separately.
        BufferProfile.BALANCED -> BufferDurationsMs(50_000, 50_000, 2_500, 5_000)
        BufferProfile.STABLE -> BufferDurationsMs(30_000, 120_000, 5_000, 10_000)
    }
    if (!multiviewTile) return durations
    val maxBufferMs = minOf(durations.maxBufferMs, 15_000)
    return durations.copy(
        minBufferMs = minOf(durations.minBufferMs, maxBufferMs),
        maxBufferMs = maxBufferMs,
        bufferForPlaybackMs = minOf(durations.bufferForPlaybackMs, maxBufferMs),
        bufferForPlaybackAfterRebufferMs = minOf(durations.bufferForPlaybackAfterRebufferMs, maxBufferMs),
    )
}

internal fun loadControlPolicy(
    profile: BufferProfile,
    multiviewTile: Boolean = false,
    constrainedStreaming: Boolean = false,
    maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
): LoadControlPolicy =
    LoadControlPolicy(
        durations = bufferDurationsMs(profile, multiviewTile),
        prioritizeTimeOverSizeThresholds = !multiviewTile && !constrainedStreaming,
        targetBufferBytes = streamingTargetBufferBytes(constrainedStreaming, multiviewTile, maxHeapBytes),
    )

internal fun streamingTargetBufferBytes(
    constrainedStreaming: Boolean,
    multiviewTile: Boolean = false,
    maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
): Int? =
    when {
        multiviewTile -> 3 * 1024 * 1024
        // Compressed samples share the Java heap with the rest of the app. A fixed 256 MiB
        // target exceeded the Firestick's entire 192 MiB heap and caused 4K playback OOMs.
        // Leave room for UI, extraction, and sample metadata; this is an allocator target,
        // not a hard limit on all player memory. Do not use the device's physical RAM here.
        // With the large heap (384 MiB on the Stick) a quarter is 96 MiB: about 36 s of a
        // 22 Mbit/s copy, which outlasts the provider's measured 16-32 s silences.
        constrainedStreaming -> (maxHeapBytes / 4).coerceIn(1L, 96L * 1024 * 1024).toInt()
        else -> null
    }
