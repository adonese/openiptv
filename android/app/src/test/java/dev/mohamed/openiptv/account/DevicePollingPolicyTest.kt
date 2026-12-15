package dev.mohamed.openiptv.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DevicePollingPolicyTest {
    @Test
    fun initialPollCannotRunBeforeServerInterval() {
        val policy = DevicePollingPolicy.start(
            serverIntervalSeconds = 5,
            expiresAtEpochSeconds = 100,
            nowElapsedMillis = 10_000,
        )

        assertEquals(5_000, policy.delayUntilPollMillis(10_000))
        assertFalse(policy.mayPoll(14_999))
        assertTrue(policy.mayPoll(15_000))
    }

    @Test
    fun slowDownAddsFiveSecondsToEveryLaterPoll() {
        val policy = DevicePollingPolicy.start(5, 100, 10_000)
            .afterSlowDown(nowElapsedMillis = 15_000)

        assertEquals(10, policy.intervalSeconds)
        assertEquals(10_000, policy.delayUntilPollMillis(15_000))
        assertEquals(10, policy.afterPending(25_000).intervalSeconds)
    }

    @Test
    fun serverExpiryIsInclusive() {
        val policy = DevicePollingPolicy.start(5, 100, 0)

        assertFalse(policy.isExpired(99))
        assertTrue(policy.isExpired(100))
    }

    @Test
    fun unreasonableServerIntervalsAreBounded() {
        assertEquals(1, DevicePollingPolicy.start(0, 100, 0).intervalSeconds)
        assertEquals(300, DevicePollingPolicy.start(Long.MAX_VALUE, 100, 0).intervalSeconds)
    }

    @Test
    fun pendingAndSlowDownRemainScheduledUntilAuthorizationExpires() {
        var policy = DevicePollingPolicy.start(
            serverIntervalSeconds = 5,
            expiresAtEpochSeconds = 600,
            nowElapsedMillis = 0,
        )

        policy = policy.afterPending(nowElapsedMillis = 5_000)
        assertEquals(5_000, policy.delayUntilPollMillis(5_000))
        assertFalse(policy.isExpired(599))

        policy = policy.afterSlowDown(nowElapsedMillis = 10_000)
        assertEquals(10, policy.intervalSeconds)
        assertEquals(10_000, policy.delayUntilPollMillis(10_000))
        assertFalse(policy.isExpired(599))
        assertTrue(policy.isExpired(600))
    }
}
