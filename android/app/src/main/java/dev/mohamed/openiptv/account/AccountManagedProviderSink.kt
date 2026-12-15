package dev.mohamed.openiptv.account

import dev.mohamed.openiptv.data.IptvRepository
import dev.mohamed.openiptv.data.ProviderConfiguration
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets

/** Bridges account ownership reconciliation to the application's existing provider repository. */
internal class AccountManagedProviderSink(
    private val repository: IptvRepository,
) : ManagedProviderSink {
    private var ownerNamespace: String? = null
    private fun owner(): String = checkNotNull(ownerNamespace) { "Account provider owner is not selected" }

    override fun restoreTrustedOwnership(namespace: String, trustedEntries: List<ManagedProviderEntry>) {
        trustedEntries.forEach { entry ->
            repository.restoreManagedProviderOwnership(entry.localId, entry.localConfigurationRevision, namespace)
        }
    }

    override suspend fun selectOwner(namespace: String, trustedEntries: List<ManagedProviderEntry>) {
        ownerNamespace = namespace
        trustedEntries.forEach { entry ->
            repository.claimManagedProviderOwnership(entry.localId, entry.localConfigurationRevision, namespace)
        }
    }

    override suspend fun providerConfigurationForAdoption(localId: Long): ProviderConfiguration? =
        repository.managedProviderConfiguration(localId, owner())

    override suspend fun providersSnapshot(): List<ProviderProfile> = repository.managedProvidersSnapshot(owner())

    override suspend fun providerConfiguration(localId: Long): ProviderConfiguration? =
        repository.managedProviderConfiguration(localId, owner())

    override suspend fun saveProvider(
        profile: ProviderProfile,
        secrets: ProviderSecrets,
    ): ProviderConfiguration {
        val outcome = repository.saveManagedProvider(profile, secrets, owner())
        val committedRevision = if (profile.id > 0L) profile.configurationRevision + 1L else 1L
        val saved = try {
            repository.managedProviderConfiguration(outcome.providerId, owner())
        } catch (error: Exception) {
            committedSaveFailure(
                localId = outcome.providerId,
                expectedRevision = committedRevision,
                backgroundWorkPending = outcome.backgroundWorkSchedulingFailed,
                cause = error,
            )?.let { throw it }
            throw error
        }
        if (saved == null) {
            committedSaveFailure(
                localId = outcome.providerId,
                expectedRevision = committedRevision,
                backgroundWorkPending = outcome.backgroundWorkSchedulingFailed,
            )?.let { throw it }
            error("Saved account provider could not be reloaded")
        }
        if (saved.credentialsUnavailable || saved.secrets != secrets) {
            throw ManagedProviderSaveCommittedException(
                localId = saved.profile.id,
                localConfigurationRevision = committedRevision,
                backgroundWorkPending = outcome.backgroundWorkSchedulingFailed,
            )
        }
        if (outcome.backgroundWorkSchedulingFailed) {
            throw ManagedProviderSaveCommittedException(
                localId = saved.profile.id,
                localConfigurationRevision = committedRevision,
                backgroundWorkPending = true,
            )
        }
        return saved
    }

    private suspend fun committedSaveFailure(
        localId: Long,
        expectedRevision: Long,
        backgroundWorkPending: Boolean,
        cause: Exception? = null,
    ): ManagedProviderSaveCommittedException? = try {
        repository.managedProvidersSnapshot(owner())
            .firstOrNull { it.id == localId }
            ?.let { profile ->
                ManagedProviderSaveCommittedException(
                    localId = profile.id,
                    localConfigurationRevision = expectedRevision,
                    backgroundWorkPending = backgroundWorkPending,
                    cause = cause,
                )
            }
    } catch (_: Exception) {
        null
    }

    override suspend fun ensureBackgroundWork(localId: Long): Boolean =
        repository.managedProvidersSnapshot(owner()).any { it.id == localId } // Armed after account publication.

    override suspend fun deleteProvider(
        localId: Long,
        expectedConfigurationRevision: Long,
    ): Boolean = repository.deleteManagedProvider(
        localId,
        expectedConfigurationRevision,
        owner(),
    ).providerRemoved
}
