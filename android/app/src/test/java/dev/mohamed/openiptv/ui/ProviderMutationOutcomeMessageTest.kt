package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.ProviderDeleteOutcome
import dev.mohamed.openiptv.data.ProviderSaveOutcome
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderMutationOutcomeMessageTest {
    @Test
    fun saveMessageReportsBothPendingCredentialAndSchedulingFailuresOnce() {
        val message = providerSaveMessage(
            ProviderSaveOutcome(
                providerId = 9L,
                credentialFinalizationPending = true,
                backgroundWorkSchedulingFailed = true,
            ),
            enabled = true,
        )

        assertEquals(
            "Provider saved. It will finish setting up in the background. Sync it from Providers to load its channels.",
            message,
        )
    }

    @Test
    fun normalSaveMessageDoesNotClaimThatSynchronizationAlreadyStarted() {
        assertEquals(
            "Provider saved. Its channels and titles will load shortly.",
            providerSaveMessage(
                ProviderSaveOutcome(9L, credentialFinalizationPending = false, backgroundWorkSchedulingFailed = false),
                enabled = true,
            ),
        )
    }

    @Test
    fun deleteMessageReportsDurableCleanupRetry() {
        assertEquals(
            "Provider removed. Encrypted credential cleanup will retry automatically.",
            providerDeleteMessage(ProviderDeleteOutcome(providerRemoved = true, credentialCleanupPending = true)),
        )
    }
}
