package dev.mohamed.openiptv.account

import dev.mohamed.openiptv.data.AccountSynchronizationStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class ReadyProviderSummaryTest {
    @Test fun healthySyncSaysTheProvidersAreReady() {
        assertEquals("Your provider is ready to watch.", readyProviderSummary(1, AccountSynchronizationStatus()))
        assertEquals("3 providers are ready to watch.", readyProviderSummary(3, AccountSynchronizationStatus(queuedProgress = 4)))
    }

    @Test fun failedProviderSyncIsNotCalledReady() {
        assertEquals("Your provider couldn't sync just now.", readyProviderSummary(1, AccountSynchronizationStatus(providerErrors = 1)))
        assertEquals("Your providers couldn't sync just now.", readyProviderSummary(2, AccountSynchronizationStatus(providerErrors = 2)))
        assertEquals(
            "1 of 3 providers couldn't sync just now. The others are ready to watch.",
            readyProviderSummary(3, AccountSynchronizationStatus(providerErrors = 1)),
        )
    }

    @Test fun retainedProgressFailuresAreMentioned() {
        assertEquals(
            "Your provider is ready to watch. Some watch progress couldn't sync.",
            readyProviderSummary(1, AccountSynchronizationStatus(quarantinedProgressFailures = 2)),
        )
    }
}
