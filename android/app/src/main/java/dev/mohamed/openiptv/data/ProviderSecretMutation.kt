package dev.mohamed.openiptv.data

internal enum class ProviderSecretMutationOperation { SAVE, DELETE }

internal data class ProviderSecretMutation(
    val providerId: Long,
    val operation: ProviderSecretMutationOperation,
    val targetCiphertext: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

internal class ProviderConfigurationChangedException :
    IllegalStateException("This provider changed after the editor was opened. Reopen it and try again")

internal class ProviderSyncSupersededException :
    IllegalStateException("Provider settings changed while this operation was running. Try again")
