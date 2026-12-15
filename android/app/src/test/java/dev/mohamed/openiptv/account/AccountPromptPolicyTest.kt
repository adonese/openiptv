package dev.mohamed.openiptv.account

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountPromptPolicyTest {
    @Test
    fun promptsOnlyForActionableStartupStates() {
        val actionable = listOf<AccountState>(
            AccountState.Welcome,
            AccountState.Error("Sign-in required", "Sign in again.", true, requiresSignIn = true),
            AccountState.DeviceCode(
                auth = DeviceAuthorization(
                    deviceCode = "private-device-code",
                    userCode = "ABCD-EFGH",
                    verificationUri = "https://identity.example.test/activate",
                    verificationUriComplete = "https://identity.example.test/activate?user_code=ABCD-EFGH",
                    expiresInSeconds = 600,
                    intervalSeconds = 5,
                    issuedAtEpochSeconds = 1_400,
                ),
                secondsRemaining = 600,
                status = "Waiting for approval",
            ),
            AccountState.NeedsProvider(
                setupUrl = "https://account.example.test/providers",
                accountName = "Viewer",
                localProviderCount = 1,
            ),
        )
        val nonBlocking = listOf<AccountState>(
            AccountState.Loading,
            AccountState.Ready(accountName = "Viewer", providerCount = 1),
            AccountState.Error("Storage unavailable", "Local playback remains available.", false),
        )

        actionable.forEach { state -> assertTrue(shouldPrompt(state = state)) }
        nonBlocking.forEach { state -> assertFalse(shouldPrompt(state = state)) }
    }

    @Test
    fun reminderSuppressesPromptUntilItsExactDeadline() {
        assertFalse(shouldPrompt(now = 1_999, reminder = 2_000))
        assertTrue(shouldPrompt(now = 2_000, reminder = 2_000))
        assertFalse(shouldPrompt(
            state = AccountState.Error("Sign-in required", "Sign in again.", true, requiresSignIn = true),
            now = 1_999, reminder = 2_000,
        ))
    }

    @Test
    fun disabledFeatureOrUnavailableSecureStorageAlwaysFailsOpen() {
        assertFalse(shouldPrompt(enabled = false))
        assertFalse(shouldPrompt(secureStorageAvailable = false))
    }

    @Test
    fun locallyDeferringAnInitialSignInWinsTheTokenAcceptanceRace() {
        assertTrue(
            AccountPromptPolicy.shouldCancelInitialSignIn(
                hasActiveAccount = false,
                hasTokens = true,
                signInOperationActive = true,
            ),
        )
        assertTrue(
            AccountPromptPolicy.shouldCancelInitialSignIn(
                hasActiveAccount = false,
                hasTokens = false,
                signInOperationActive = false,
            ),
        )
        assertFalse(
            AccountPromptPolicy.shouldCancelInitialSignIn(
                hasActiveAccount = true,
                hasTokens = true,
                signInOperationActive = false,
            ),
        )
    }

    private fun shouldPrompt(
        state: AccountState = AccountState.Welcome,
        enabled: Boolean = true,
        secureStorageAvailable: Boolean = true,
        now: Long = 2_000,
        reminder: Long = 0,
    ): Boolean = AccountPromptPolicy.shouldPrompt(
        enabled = enabled,
        secureStorageAvailable = secureStorageAvailable,
        nowEpochSeconds = now,
        remindAfterEpochSeconds = reminder,
        state = state,
    )
}
