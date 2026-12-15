package dev.mohamed.openiptv.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParentalLeasePolicyTest {
    @Test
    fun leaseUsesMonotonicBoundaryAndRejectsUnsetExpiry() {
        assertFalse(parentalLeaseActive(nowElapsedRealtime = 100L, expiresAtElapsedRealtime = 0L))
        assertTrue(parentalLeaseActive(nowElapsedRealtime = 999L, expiresAtElapsedRealtime = 1_000L))
        assertFalse(parentalLeaseActive(nowElapsedRealtime = 1_000L, expiresAtElapsedRealtime = 1_000L))
        assertFalse(parentalLeaseActive(nowElapsedRealtime = 1_001L, expiresAtElapsedRealtime = 1_000L))
    }
}
