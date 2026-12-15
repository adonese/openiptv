package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.account.AccountState
import dev.mohamed.openiptv.data.AccountSynchronizationStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountSettingsStatusTest {
    @Test
    fun aHealthyAccountSaysWhoIsSignedInAndThatProvidersAreReady() {
        assertEquals(
            "Signed in as Sam. Your provider is ready to watch.",
            accountSettingsStatus(AccountState.Ready("Sam", providerCount = 1)),
        )
        assertEquals(
            "Signed in. 3 providers are ready to watch.",
            accountSettingsStatus(AccountState.Ready(null, providerCount = 3)),
        )
        assertFalse(accountSyncNeedsAction(AccountState.Ready("Sam", providerCount = 1)))
    }

    @Test
    fun pendingAndFailedSyncAreMentionedOnceAndOfferSyncNow() {
        val pending = AccountState.Ready("Sam", 1, synchronization = AccountSynchronizationStatus(queuedPersonalization = 1))
        assertEquals("Signed in as Sam. Your provider is ready to watch. Some changes are still syncing.", accountSettingsStatus(pending))
        assertTrue(accountSyncNeedsAction(pending))

        val failed = AccountState.Ready("Sam", 1, synchronization = AccountSynchronizationStatus(providerErrors = 1, queuedProgress = 2))
        assertEquals("Signed in as Sam. Your provider couldn't sync just now.", accountSettingsStatus(failed))
        assertTrue(accountSyncNeedsAction(failed))

        val needsProvider = AccountState.NeedsProvider(
            setupUrl = "https://example.test/setup",
            accountName = "Sam",
            localProviderCount = 1,
            synchronization = AccountSynchronizationStatus(quarantinedProgressFailures = 1),
        )
        assertEquals(
            "Signed in as Sam. Your provider saved on this device still works. Sync needs attention.",
            accountSettingsStatus(needsProvider),
        )
        assertTrue(accountSyncNeedsAction(needsProvider))
    }

    @Test
    fun signedOutAndUnavailableStatesNeverOfferSyncNow() {
        assertEquals("Not signed in. Providers saved on this device still work.", accountSettingsStatus(AccountState.Welcome))
        assertFalse(accountSyncNeedsAction(AccountState.Welcome))
        assertFalse(accountSyncNeedsAction(null))
        assertEquals(
            "Account setup is unavailable. Providers saved on this device still work.",
            accountSettingsStatus(AccountState.Error("Account setup is unavailable", "", retryable = false)),
        )
    }
}
