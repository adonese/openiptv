package dev.mohamed.openiptv.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TvSignInFailurePolicyTest {
    @Test
    fun successfulDeviceGrantWithRejectedBootstrapIsReportedAsAccountFailure() {
        val firstUnauthorizedBootstrap = accountPublicError(AccountUnauthorized())
        val unauthorizedAfterRefresh = accountPublicError(AccountReauthenticationRequired())

        assertEquals(
            "Account synchronization failed",
            TvSignInStage.SYNCHRONIZING_ACCOUNT.failureTitle,
        )
        assertNotEquals(
            TvSignInStage.REQUESTING_CODE.failureTitle,
            TvSignInStage.SYNCHRONIZING_ACCOUNT.failureTitle,
        )
        assertEquals("Sign in again to synchronize your account.", firstUnauthorizedBootstrap.message)
        assertEquals(firstUnauthorizedBootstrap, unauthorizedAfterRefresh)
        assertTrue(unauthorizedAfterRefresh.retryable)
    }

    @Test
    fun requestAndPollFailuresHavePhaseSpecificTitlesWithoutCredentials() {
        val privateDeviceCode = "private-device-code"
        val privateToken = "private-access-token"
        val titles = TvSignInStage.entries.map(TvSignInStage::failureTitle)

        assertEquals("Could not create a sign-in code", titles[0])
        assertEquals("Sign-in could not be completed", titles[1])
        titles.forEach { title ->
            assertFalse(title.contains(privateDeviceCode))
            assertFalse(title.contains(privateToken))
        }
    }
}
