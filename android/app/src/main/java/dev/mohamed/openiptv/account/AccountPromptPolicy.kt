package dev.mohamed.openiptv.account

/** Pure startup-gate policy kept separate from Android storage and lifecycle machinery. */
internal object AccountPromptPolicy {
    /**
     * A locally deferred initial sign-in must win even if token acceptance completed immediately
     * before the user's action reached the session lock. An established account is different:
     * continuing locally keeps its already synchronized providers and session intact.
     */
    fun shouldCancelInitialSignIn(
        hasActiveAccount: Boolean,
        hasTokens: Boolean,
        signInOperationActive: Boolean,
    ): Boolean = !hasActiveAccount && (!hasTokens || signInOperationActive)

    fun shouldPrompt(
        enabled: Boolean,
        secureStorageAvailable: Boolean,
        nowEpochSeconds: Long,
        remindAfterEpochSeconds: Long,
        state: AccountState,
    ): Boolean {
        if (!enabled || !secureStorageAvailable || nowEpochSeconds < remindAfterEpochSeconds) {
            return false
        }
        return when (state) {
            AccountState.Welcome,
            is AccountState.DeviceCode,
            is AccountState.NeedsProvider,
            -> true
            AccountState.Loading,
            is AccountState.Ready,
            -> false
            is AccountState.Error -> state.requiresSignIn
        }
    }
}
