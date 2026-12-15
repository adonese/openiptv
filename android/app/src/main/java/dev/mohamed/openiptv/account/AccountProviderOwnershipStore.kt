package dev.mohamed.openiptv.account

import android.content.Context

/**
 * Durable, non-secret mapping between server provider IDs and this installation's local rows.
 *
 * The mapping carries only opaque IDs, revisions, and ownership flags. Keeping it outside Android
 * Keystore prevents a credential-key reset from making an already materialized account provider
 * look new and creating a duplicate. Provider credentials remain in [EncryptedAccountStore] or
 * the separate provider vault.
 *
 * Reads migrate the previous encrypted registry lazily. A failure to read that legacy record is
 * propagated instead of being treated as an empty registry, because guessing "no ownership" can
 * create duplicates or grant unsafe deletion authority.
 */
internal class AccountProviderOwnershipStore internal constructor(
    context: Context,
    private val legacyStore: AccountStateStore,
    preferenceName: String = PREFERENCE_NAME,
) : AccountStateStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        preferenceName,
        Context.MODE_PRIVATE,
    )

    @Synchronized
    override fun get(key: String): String? {
        requireOwnershipKey(key)
        preferences.getString(key, null)?.let { return it }
        val legacy = legacyStore.get(key) ?: return null
        persist(key, legacy)
        // The durable copy is authoritative now. Failure to clean the legacy copy must not make a
        // successful migration appear to have failed.
        runCatching { legacyStore.remove(key) }
        return legacy
    }

    @Synchronized
    override fun put(key: String, value: String) {
        requireOwnershipKey(key)
        require(value.length <= MAX_VALUE_CHARS) { "Provider ownership record is too large" }
        persist(key, value)
        runCatching { legacyStore.remove(key) }
    }

    @Synchronized
    override fun remove(vararg keys: String) {
        if (keys.isEmpty()) return
        keys.forEach(::requireOwnershipKey)
        // Remove the migration source first. If deleting the durable copy then fails, a retry sees
        // the still-current durable record; the reverse order could resurrect a stale legacy map.
        legacyStore.remove(*keys)
        val editor = preferences.edit()
        keys.forEach(editor::remove)
        if (!editor.commit()) {
            throw AccountStorageException("Provider ownership state could not be updated")
        }
    }

    private fun persist(key: String, value: String) {
        require(value.length <= MAX_VALUE_CHARS) { "Provider ownership record is too large" }
        if (!preferences.edit().putString(key, value).commit()) {
            throw AccountStorageException("Provider ownership state could not be persisted")
        }
    }

    private fun requireOwnershipKey(key: String) {
        require(OWNERSHIP_KEY.matches(key)) { "Invalid provider ownership record name" }
    }

    private companion object {
        const val PREFERENCE_NAME = "openiptv_account_provider_ownership_v1"
        const val MAX_VALUE_CHARS = 256_000
        val OWNERSHIP_KEY = Regex("managed_[0-9a-f]{56}")
    }
}
