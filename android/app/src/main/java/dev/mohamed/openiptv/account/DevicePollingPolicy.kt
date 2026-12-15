package dev.mohamed.openiptv.account

import kotlin.math.max

/** Pure RFC 8628 timing state, separated from Android scheduling for deterministic tests. */
internal data class DevicePollingPolicy(
    val intervalSeconds: Long,
    val expiresAtEpochSeconds: Long,
    val nextPollAtElapsedMillis: Long,
) {
    init {
        require(intervalSeconds >= MIN_INTERVAL_SECONDS) { "Device polling interval is too short" }
        require(expiresAtEpochSeconds > 0) { "Device authorization expiry is invalid" }
        require(nextPollAtElapsedMillis >= 0) { "Device polling deadline is invalid" }
    }

    fun delayUntilPollMillis(nowElapsedMillis: Long): Long =
        (nextPollAtElapsedMillis - nowElapsedMillis).coerceAtLeast(0)

    fun mayPoll(nowElapsedMillis: Long): Boolean = nowElapsedMillis >= nextPollAtElapsedMillis

    fun afterPending(nowElapsedMillis: Long): DevicePollingPolicy =
        copy(nextPollAtElapsedMillis = nowElapsedMillis + intervalSeconds * MILLIS_PER_SECOND)

    fun afterRetryableFailure(nowElapsedMillis: Long): DevicePollingPolicy = afterPending(nowElapsedMillis)

    fun afterSlowDown(nowElapsedMillis: Long): DevicePollingPolicy {
        val slowedInterval = (intervalSeconds + SLOW_DOWN_SECONDS).coerceAtMost(MAX_INTERVAL_SECONDS)
        return copy(
            intervalSeconds = slowedInterval,
            nextPollAtElapsedMillis = nowElapsedMillis + slowedInterval * MILLIS_PER_SECOND,
        )
    }

    fun isExpired(nowEpochSeconds: Long): Boolean = nowEpochSeconds >= expiresAtEpochSeconds

    companion object {
        fun start(
            serverIntervalSeconds: Long,
            expiresAtEpochSeconds: Long,
            nowElapsedMillis: Long,
        ): DevicePollingPolicy {
            val interval = max(serverIntervalSeconds, MIN_INTERVAL_SECONDS)
                .coerceAtMost(MAX_INTERVAL_SECONDS)
            return DevicePollingPolicy(
                intervalSeconds = interval,
                expiresAtEpochSeconds = expiresAtEpochSeconds,
                nextPollAtElapsedMillis = nowElapsedMillis + interval * MILLIS_PER_SECOND,
            )
        }

        private const val MIN_INTERVAL_SECONDS = 1L
        private const val MAX_INTERVAL_SECONDS = 300L
        private const val SLOW_DOWN_SECONDS = 5L
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
