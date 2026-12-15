package dev.mohamed.openiptv.account

import dev.mohamed.openiptv.data.ProviderConfiguration
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import java.security.MessageDigest
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Minimal storage boundary used by account state components.
 *
 * Secret-bearing records must use an encrypted implementation. The provider ownership registry
 * uses a separate app-private non-secret implementation so losing a credential key cannot erase
 * server-to-local identity. Keys are deliberately opaque and do not contain the Keycloak subject.
 */
internal interface AccountStateStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(vararg keys: String)
}

/** Repository-shaped boundary that keeps provider reconciliation unit-testable on the JVM. */
internal interface ManagedProviderSink {
    /** Called under the registry mutex. Only exact trusted journal bindings may claim legacy rows. */
    fun restoreTrustedOwnership(namespace: String, trustedEntries: List<ManagedProviderEntry>)
    suspend fun selectOwner(namespace: String, trustedEntries: List<ManagedProviderEntry>)
    suspend fun providerConfigurationForAdoption(localId: Long): ProviderConfiguration?
    suspend fun providersSnapshot(): List<ProviderProfile>
    suspend fun providerConfiguration(localId: Long): ProviderConfiguration?
    suspend fun saveProvider(
        profile: ProviderProfile,
        secrets: ProviderSecrets,
    ): ProviderConfiguration

    suspend fun ensureBackgroundWork(localId: Long): Boolean

    suspend fun deleteProvider(localId: Long, expectedConfigurationRevision: Long): Boolean
}

internal enum class ManagedProviderOrigin {
    /** The local provider did not exist before account synchronization. */
    ACCOUNT_CREATED,

    /** An exact pre-existing local configuration was adopted without changing its identity. */
    LOCAL_ADOPTED,
}

internal data class ManagedProviderEntry(
    val remoteId: String,
    val localId: Long,
    val remoteRevision: Long,
    val localConfigurationRevision: Long,
    val origin: ManagedProviderOrigin,
    val backgroundWorkPending: Boolean = false,
)

internal data class ManagedProviderReconcileResult(
    val managedCount: Int = 0,
    val created: Int = 0,
    val adopted: Int = 0,
    val updated: Int = 0,
    val unchanged: Int = 0,
    val deleted: Int = 0,
    val detached: Int = 0,
    val deletionSkipped: Int = 0,
    val recoveredUntrustedRegistry: Boolean = false,
)

internal class UnsupportedAccountProviderException(kind: String) :
    IllegalArgumentException("Account provider kind '$kind' is not supported on this device")

internal class InvalidAccountProviderConfigurationException :
    IllegalArgumentException("Account provider configuration is invalid")

/** A repository save committed, but its credential/configuration reload could not be verified. */
internal class ManagedProviderSaveCommittedException(
    val localId: Long,
    val localConfigurationRevision: Long,
    val backgroundWorkPending: Boolean = false,
    cause: Exception? = null,
) : IllegalStateException("Saved account provider could not be verified", cause) {
    init {
        require(localId > 0L && localConfigurationRevision > 0L)
    }
}

internal class ManagedProviderBackgroundWorkException :
    IllegalStateException("Account provider background synchronization could not be scheduled")

internal class ManagedProviderBindingException(message: String) : IllegalStateException(message)

/**
 * Reconciles the fully parsed account bootstrap with the existing local provider repository.
 *
 * Ownership is scoped to a Keycloak subject. A locally adopted provider is never deleted by an
 * account response or sign-out. An account-created provider is deleted only while its local
 * configuration revision still matches the revision recorded after the last successful account
 * write. This makes corrupt, legacy, or locally modified ownership state fail safe.
 */
internal class ManagedProviderRegistry(
    private val store: AccountStateStore,
    private val sink: ManagedProviderSink,
    private val accountIssuer: String,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val managedCatalogBaseUrl: String? = null,
) {
    private val mutex = Mutex()

    /** Startup recovery only uses the existing subject-bound trusted journal, never provider matching. */
    fun restoreOwnership(subject: String) {
        requireSubject(subject)
        val stored = readRegistry(subject)
        if (stored.trusted) sink.restoreTrustedOwnership(accountPersonalizationNamespace(accountIssuer, subject), stored.entries)
    }

    suspend fun reconcile(
        subject: String,
        remoteProviders: List<RemoteProviderProfile>,
    ): ManagedProviderReconcileResult = mutex.withLock {
        requireSubject(subject)

        // Complete this preflight before reading or mutating the provider repository. In
        // particular, one unsupported "generic" provider cannot cause stale managed providers
        // to be removed as a side effect of an otherwise valid bootstrap.
        val mappedProviders = validateAndMap(remoteProviders)
        val stored = readRegistry(subject)
        sink.selectOwner(accountPersonalizationNamespace(accountIssuer, subject), if (stored.trusted) stored.entries else emptyList())
        val oldEntries = stored.entries.associateBy(ManagedProviderEntry::remoteId)
        val profiles = sink.providersSnapshot().sortedBy(ProviderProfile::id)
        val profilesById = profiles.associateBy(ProviderProfile::id)
        val usedLocalIds = mutableSetOf<Long>()
        val configurationCache = mutableMapOf<Long, ProviderConfiguration?>()
        val nextEntries = mutableListOf<ManagedProviderEntry>()
        // This journal deliberately starts with every previously trusted entry, including stale
        // entries. A failed later save must not erase either existing deletion authority or the
        // ownership of an account-created provider that was already committed locally.
        val durableEntries = oldEntries.toMutableMap()

        suspend fun configuration(localId: Long): ProviderConfiguration? =
            if (configurationCache.containsKey(localId)) {
                configurationCache[localId]
            } else {
                sink.providerConfiguration(localId).also { configurationCache[localId] = it }
            }

        var created = 0
        var adopted = 0
        var updated = 0
        var unchanged = 0

        // Create and update the complete remote set before considering any stale deletion. A
        // failed upsert therefore cannot turn a partial response into permission to erase data.
        for (mapped in mappedProviders) {
            val oldEntry = oldEntries[mapped.remote.id]
            val mappedProfile = oldEntry?.localId?.let(profilesById::get)
            if (oldEntry != null && mappedProfile != null) {
                usedLocalIds += oldEntry.localId
                val current = configuration(oldEntry.localId)
                if (current != null && mapped.matchesManagedConfiguration(current)) {
                    if (
                        oldEntry.backgroundWorkPending &&
                        !sink.ensureBackgroundWork(oldEntry.localId)
                    ) {
                        throw ManagedProviderBackgroundWorkException()
                    }
                    val unchangedEntry = oldEntry.copy(
                        remoteRevision = mapped.remote.revision,
                        localConfigurationRevision = current.profile.configurationRevision,
                        backgroundWorkPending = false,
                    )
                    durableEntries[mapped.remote.id] = unchangedEntry
                    nextEntries += unchangedEntry
                    unchanged += 1
                    continue
                }

                val saved = try {
                    sink.saveProvider(
                        profile = mapped.profileFor(mappedProfile, nowMillis()),
                        secrets = mapped.secrets,
                    )
                } catch (failure: ManagedProviderSaveCommittedException) {
                    if (
                        oldEntry.origin == ManagedProviderOrigin.ACCOUNT_CREATED &&
                        failure.localId == oldEntry.localId
                    ) {
                        journalOwnership(
                            subject = subject,
                            durableEntries = durableEntries,
                            entry = oldEntry.copy(
                                remoteRevision = mapped.remote.revision,
                                localConfigurationRevision = failure.localConfigurationRevision,
                                backgroundWorkPending = failure.backgroundWorkPending,
                            ),
                            compensateCreatedOnFailure = false,
                        )
                    }
                    throw failure
                }
                check(saved.profile.id == oldEntry.localId) {
                    "Updating an account provider changed its local identity"
                }
                val updatedEntry = ManagedProviderEntry(
                    remoteId = mapped.remote.id,
                    localId = saved.profile.id,
                    remoteRevision = mapped.remote.revision,
                    localConfigurationRevision = saved.profile.configurationRevision,
                    origin = oldEntry.origin,
                )
                if (updatedEntry.origin == ManagedProviderOrigin.ACCOUNT_CREATED) {
                    journalOwnership(
                        subject = subject,
                        durableEntries = durableEntries,
                        entry = updatedEntry,
                        compensateCreatedOnFailure = false,
                    )
                }
                configurationCache[saved.profile.id] = saved
                nextEntries += updatedEntry
                updated += 1
                continue
            }

            // Unknown remote providers are materialized separately. Reusing/decrypting a local
            // provider is allowed only after AccountSession's explicit preview + confirmation
            // flow has durably installed a LOCAL_ADOPTED binding for that exact local id.
                val saved = try {
                    sink.saveProvider(
                        profile = mapped.profileFor(existing = null, createdAt = nowMillis()),
                        secrets = mapped.secrets,
                    )
                } catch (failure: ManagedProviderSaveCommittedException) {
                    val committedEntry = ManagedProviderEntry(
                        remoteId = mapped.remote.id,
                        localId = failure.localId,
                        remoteRevision = mapped.remote.revision,
                        localConfigurationRevision = failure.localConfigurationRevision,
                        origin = ManagedProviderOrigin.ACCOUNT_CREATED,
                        backgroundWorkPending = failure.backgroundWorkPending,
                    )
                    try {
                        journalOwnership(
                            subject = subject,
                            durableEntries = durableEntries,
                            entry = committedEntry,
                            compensateCreatedOnFailure = true,
                        )
                    } catch (journalFailure: Exception) {
                        journalFailure.addSuppressed(failure)
                        throw journalFailure
                    }
                    throw failure
                }
                check(saved.profile.id > 0L && saved.profile.id !in usedLocalIds) {
                    "Creating an account provider returned an invalid local identity"
                }
                val createdEntry = ManagedProviderEntry(
                    remoteId = mapped.remote.id,
                    localId = saved.profile.id,
                    remoteRevision = mapped.remote.revision,
                    localConfigurationRevision = saved.profile.configurationRevision,
                    origin = ManagedProviderOrigin.ACCOUNT_CREATED,
                )
                journalOwnership(
                    subject = subject,
                    durableEntries = durableEntries,
                    entry = createdEntry,
                    compensateCreatedOnFailure = true,
                )
                configurationCache[saved.profile.id] = saved
                usedLocalIds += saved.profile.id
                nextEntries += createdEntry
                created += 1
        }

        var deleted = 0
        var detached = 0
        var deletionSkipped = 0
        val remoteIds = mappedProviders.mapTo(hashSetOf()) { it.remote.id }
        for (entry in oldEntries.values.sortedBy(ManagedProviderEntry::remoteId)) {
            if (entry.remoteId in remoteIds) continue
            if (entry.origin == ManagedProviderOrigin.LOCAL_ADOPTED) {
                detached += 1
                continue
            }
            val local = if (profilesById.containsKey(entry.localId)) {
                sink.providerConfiguration(entry.localId)?.profile
            } else {
                null
            }
            if (local == null) {
                detached += 1
            } else if (local.configurationRevision != entry.localConfigurationRevision) {
                // A local edit revokes deletion authority. Detach it rather than guessing which
                // copy is newer or deleting credentials the user may have changed locally.
                deletionSkipped += 1
            } else if (
                sink.deleteProvider(entry.localId, entry.localConfigurationRevision)
            ) {
                deleted += 1
            } else {
                detached += 1
            }
        }

        writeRegistry(subject, nextEntries)
        ManagedProviderReconcileResult(
            managedCount = nextEntries.size,
            created = created,
            adopted = adopted,
            updated = updated,
            unchanged = unchanged,
            deleted = deleted,
            detached = detached,
            deletionSkipped = deletionSkipped,
            recoveredUntrustedRegistry = !stored.trusted,
        )
    }

    /** Applies the same ownership rules when the authenticated subject signs out. */
    suspend fun signOut(subject: String): ManagedProviderReconcileResult = mutex.withLock {
        requireSubject(subject)
        val stored = readRegistry(subject)
        if (!stored.trusted) {
            // Unknown entries have no deletion authority. Removing only this subject-scoped
            // ownership record safely orphans any legacy local provider.
            store.remove(registryKey(subject))
            return@withLock ManagedProviderReconcileResult(recoveredUntrustedRegistry = true)
        }

        sink.selectOwner(accountPersonalizationNamespace(accountIssuer, subject), stored.entries)
        val profiles = sink.providersSnapshot().associateBy(ProviderProfile::id)
        var deleted = 0
        var detached = 0
        var deletionSkipped = 0
        for (entry in stored.entries.sortedBy(ManagedProviderEntry::remoteId)) {
            if (entry.origin == ManagedProviderOrigin.LOCAL_ADOPTED) {
                detached += 1
                continue
            }
            val local = if (profiles.containsKey(entry.localId)) {
                sink.providerConfiguration(entry.localId)?.profile
            } else {
                null
            }
            if (local == null) {
                detached += 1
            } else if (local.configurationRevision != entry.localConfigurationRevision) {
                deletionSkipped += 1
            } else if (
                sink.deleteProvider(entry.localId, entry.localConfigurationRevision)
            ) {
                deleted += 1
            } else {
                detached += 1
            }
        }
        store.remove(registryKey(subject))
        ManagedProviderReconcileResult(
            deleted = deleted,
            detached = detached,
            deletionSkipped = deletionSkipped,
        )
    }

    suspend fun detachSubject(subject: String): ManagedProviderReconcileResult = signOut(subject)

    suspend fun clearManaged(subject: String): ManagedProviderReconcileResult = signOut(subject)

    /** Counts providers owned by the subject selected during reconciliation. */
    suspend fun localProviderCount(): Int = mutex.withLock { sink.providersSnapshot().size }

    suspend fun managedLocalIds(subject: String): Set<Long> = mutex.withLock {
        requireSubject(subject)
        val stored = readRegistry(subject)
        if (stored.trusted) stored.entries.mapTo(linkedSetOf(), ManagedProviderEntry::localId)
        else emptySet()
    }

    /**
     * Pins an explicitly confirmed remote adoption to the exact local identity the user chose.
     * This journal write happens before ordinary reconciliation can materialize the remote row.
     */
    suspend fun bindAdopted(
        subject: String,
        remote: RemoteProviderProfile,
        localId: Long,
        expectedLocalRevision: Long,
    ): ManagedProviderEntry = mutex.withLock {
        requireSubject(subject)
        require(localId > 0L && expectedLocalRevision > 0L)
        // Adoption compares the original upstream configuration the user actually confirmed.
        val mapped = mapRemoteProvider(remote)
        val stored = readRegistry(subject)
        if (!stored.trusted) {
            throw ManagedProviderBindingException("Provider ownership state is unavailable")
        }
        sink.selectOwner(accountPersonalizationNamespace(accountIssuer, subject), stored.entries)
        val local = sink.providerConfigurationForAdoption(localId)
            ?: throw ManagedProviderBindingException("The selected local provider no longer exists")
        if (
            local.profile.configurationRevision != expectedLocalRevision ||
            local.credentialsUnavailable ||
            !mapped.matchesAdoptionIdentity(local)
        ) {
            throw ManagedProviderBindingException("The selected local provider changed before binding")
        }
        val entries = stored.entries.associateBy(ManagedProviderEntry::remoteId).toMutableMap()
        entries[remote.id]?.let { existing ->
            if (existing.localId != localId || existing.origin != ManagedProviderOrigin.LOCAL_ADOPTED) {
                throw ManagedProviderBindingException("The account provider is already bound elsewhere")
            }
        }
        if (entries.values.any { it.remoteId != remote.id && it.localId == localId }) {
            throw ManagedProviderBindingException("The selected local provider is already account-managed")
        }
        val bound = ManagedProviderEntry(
            remoteId = remote.id,
            localId = localId,
            remoteRevision = remote.revision,
            localConfigurationRevision = expectedLocalRevision,
            origin = ManagedProviderOrigin.LOCAL_ADOPTED,
        )
        entries[remote.id] = bound
        writeRegistry(subject, entries.values.toList())
        bound
    }

    suspend fun boundRemoteIds(subject: String): Set<String> = mutex.withLock {
        requireSubject(subject)
        val stored = readRegistry(subject)
        if (stored.trusted) stored.entries.mapTo(linkedSetOf(), ManagedProviderEntry::remoteId)
        else emptySet()
    }

    private fun validateAndMap(remoteProviders: List<RemoteProviderProfile>): List<MappedProvider> {
        if (remoteProviders.map(RemoteProviderProfile::id).toSet().size != remoteProviders.size) {
            throw InvalidAccountProviderConfigurationException()
        }
        return remoteProviders
            .sortedBy(RemoteProviderProfile::id)
            .map { remote -> mapRemoteProvider(managedCatalogBaseUrl?.let(remote::forManagedCatalog) ?: remote) }
    }

    private fun readRegistry(subject: String): StoredRegistry {
        val raw = store.get(registryKey(subject)) ?: return StoredRegistry(emptyList(), trusted = true)
        return decodeRegistry(raw)?.let { StoredRegistry(it, trusted = true) }
            ?: StoredRegistry(emptyList(), trusted = false)
    }

    private fun writeRegistry(subject: String, entries: List<ManagedProviderEntry>) {
        require(entries.size <= MAX_JOURNALED_PROVIDERS) {
            "Account provider ownership journal is too large"
        }
        val encoded = JSONObject()
            .put("schema", REGISTRY_SCHEMA)
            .put(
                "entries",
                JSONArray().also { array ->
                    entries.sortedBy(ManagedProviderEntry::remoteId).forEach { entry ->
                        array.put(
                            JSONObject()
                                .put("remote_id", entry.remoteId)
                                .put("local_id", entry.localId)
                                .put("remote_revision", entry.remoteRevision)
                                .put("local_configuration_revision", entry.localConfigurationRevision)
                                .put("origin", entry.origin.name)
                                .put("background_work_pending", entry.backgroundWorkPending),
                        )
                    }
                },
            )
            .toString()
        store.put(registryKey(subject), encoded)
    }

    /**
     * Makes ownership durable before reconciliation can perform another fallible provider write.
     *
     * The provider repository and encrypted account store cannot share one transaction. If the
     * journal commit itself fails, a revision-guarded compensating delete closes that failure path
     * without risking a provider that was edited concurrently.
     */
    private suspend fun journalOwnership(
        subject: String,
        durableEntries: MutableMap<String, ManagedProviderEntry>,
        entry: ManagedProviderEntry,
        compensateCreatedOnFailure: Boolean,
    ) {
        check(entry.origin == ManagedProviderOrigin.ACCOUNT_CREATED)
        val previous = durableEntries.put(entry.remoteId, entry)
        try {
            writeRegistry(subject, durableEntries.values.toList())
        } catch (failure: Exception) {
            if (previous == null) {
                durableEntries.remove(entry.remoteId)
            } else {
                durableEntries[entry.remoteId] = previous
            }
            if (compensateCreatedOnFailure) {
                val cleanup = runCatching {
                    withContext(NonCancellable) {
                        sink.deleteProvider(
                            entry.localId,
                            entry.localConfigurationRevision,
                        )
                    }
                }
                cleanup.exceptionOrNull()?.let(failure::addSuppressed)
                if (cleanup.getOrNull() == false) {
                    failure.addSuppressed(
                        IllegalStateException(
                            "Unjournaled account provider changed before compensating cleanup",
                        ),
                    )
                }
            }
            throw failure
        }
    }

    private fun decodeRegistry(raw: String): List<ManagedProviderEntry>? = runCatching {
        val root = JSONObject(raw)
        if (root.strictLong("schema") != REGISTRY_SCHEMA.toLong()) return@runCatching null
        val array = root.opt("entries") as? JSONArray ?: return@runCatching null
        if (array.length() > MAX_JOURNALED_PROVIDERS) return@runCatching null
        val entries = buildList(array.length()) {
            repeat(array.length()) { index ->
                val json = array.opt(index) as? JSONObject ?: return@runCatching null
                val remoteId = json.opt("remote_id") as? String ?: return@runCatching null
                if (remoteId.isBlank() || remoteId.length > MAX_REMOTE_ID_CHARS) {
                    return@runCatching null
                }
                val localId = json.strictLong("local_id") ?: return@runCatching null
                val remoteRevision = json.strictLong("remote_revision") ?: return@runCatching null
                val localRevision = json.strictLong("local_configuration_revision")
                    ?: return@runCatching null
                if (localId <= 0L || remoteRevision <= 0L || localRevision <= 0L) {
                    return@runCatching null
                }
                val originName = json.opt("origin") as? String ?: return@runCatching null
                val origin = ManagedProviderOrigin.entries.firstOrNull { it.name == originName }
                    ?: return@runCatching null
                val backgroundWorkPending = when (val value = json.opt("background_work_pending")) {
                    null -> false
                    is Boolean -> value
                    else -> return@runCatching null
                }
                add(
                    ManagedProviderEntry(
                        remoteId = remoteId,
                        localId = localId,
                        remoteRevision = remoteRevision,
                        localConfigurationRevision = localRevision,
                        origin = origin,
                        backgroundWorkPending = backgroundWorkPending,
                    ),
                )
            }
        }
        if (
            entries.map(ManagedProviderEntry::remoteId).toSet().size != entries.size ||
            entries.map(ManagedProviderEntry::localId).toSet().size != entries.size
        ) {
            return@runCatching null
        }
        entries
    }.getOrNull()

    private fun registryKey(subject: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(subject.toByteArray(Charsets.UTF_8))
        val opaqueSubject = digest.take(SUBJECT_DIGEST_BYTES).joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }
        return "managed_$opaqueSubject"
    }

    private fun requireSubject(subject: String) {
        require(subject.isNotBlank() && subject.length <= MAX_SUBJECT_CHARS) {
            "Account subject is invalid"
        }
    }

    private data class StoredRegistry(
        val entries: List<ManagedProviderEntry>,
        val trusted: Boolean,
    )

    companion object {
        private const val REGISTRY_SCHEMA = 2
        private const val MAX_MANAGED_PROVIDERS = 100
        // An interrupted full replacement can temporarily contain the previous 100 trusted
        // entries plus the next 100 entries. Successful reconciliation compacts this back to 100.
        private const val MAX_JOURNALED_PROVIDERS = MAX_MANAGED_PROVIDERS * 2
        private const val MAX_REMOTE_ID_CHARS = 128
        private const val MAX_SUBJECT_CHARS = 1024
        private const val SUBJECT_DIGEST_BYTES = 28
    }
}

private data class MappedProvider(
    val remote: RemoteProviderProfile,
    val type: ProviderType,
    val serverUrl: String,
    val playlistUrl: String,
    val epgUrl: String,
    val userAgent: String,
    val macAddress: String,
    val secrets: ProviderSecrets,
) {
    fun profileFor(existing: ProviderProfile?, createdAt: Long): ProviderProfile =
        if (existing == null) {
            ProviderProfile(
                name = remote.displayName,
                type = type,
                serverUrl = serverUrl,
                playlistUrl = playlistUrl,
                epgUrl = epgUrl,
                userAgent = userAgent,
                macAddress = macAddress,
                createdAt = createdAt,
            )
        } else {
            // Preserve local playback/sync preferences and catalog history fields while applying
            // only the account-owned provider configuration.
            existing.copy(
                name = remote.displayName,
                type = type,
                serverUrl = serverUrl,
                playlistUrl = playlistUrl,
                epgUrl = epgUrl,
                userAgent = userAgent,
                macAddress = macAddress,
            )
        }

    fun matchesManagedConfiguration(local: ProviderConfiguration): Boolean =
        local.profile == profileFor(local.profile, local.profile.createdAt) &&
            !local.credentialsUnavailable &&
            local.secrets == secrets

    fun matchesAdoptionIdentity(local: ProviderConfiguration): Boolean =
        local.profile.type == type &&
            local.profile.serverUrl == serverUrl &&
            local.profile.playlistUrl == playlistUrl &&
            local.profile.epgUrl == epgUrl &&
            local.profile.userAgent == userAgent &&
            local.profile.macAddress == macAddress &&
            local.secrets == secrets
}

private fun mapRemoteProvider(remote: RemoteProviderProfile): MappedProvider {
    val type = when (remote.kind.lowercase()) {
        "xtream" -> ProviderType.XTREAM
        "m3u" -> ProviderType.M3U
        "stalker" -> ProviderType.STALKER
        "jellyfin", "emby" -> ProviderType.JELLYFIN
        "catalog_server" -> ProviderType.CATALOG_SERVER
        else -> throw UnsupportedAccountProviderException(remote.kind)
    }

    val headers = linkedMapOf<String, String>()
    remote.extra["managed_provider_id"]?.let { id ->
        if (id != remote.id || !id.matches(Regex("[A-Za-z0-9._-]{1,128}"))) {
            throw InvalidAccountProviderConfigurationException()
        }
        headers[MANAGED_PROVIDER_HEADER] = id
        // A source revision may change upstream credentials/URLs without changing the catalog
        // origin. Retain a non-secret revision marker so repository cache invalidation still runs.
        headers["X-OpenIPTV-Provider-Revision"] = remote.revision.toString()
    }
    val seenHeaderNames = mutableSetOf<String>()
    remote.extra.entries
        .asSequence()
        .filter { (key, _) -> key.startsWith(HEADER_PREFIX) }
        .sortedBy { (key, _) -> key.lowercase() }
        .forEach { (key, value) ->
            val name = key.removePrefix(HEADER_PREFIX)
            if (
                !name.matches(HTTP_HEADER_NAME) ||
                '\r' in value ||
                '\n' in value ||
                !seenHeaderNames.add(name.lowercase())
            ) {
                throw InvalidAccountProviderConfigurationException()
            }
            headers[name] = value
        }

    val epgUrl = remote.extra["epg_url"].orEmpty()
    if (epgUrl.isNotEmpty() && !isAccountHttpUrl(epgUrl)) {
        throw InvalidAccountProviderConfigurationException()
    }
    val userAgent = remote.extra["user_agent"]
        ?.takeIf(String::isNotBlank)
        ?: ProviderProfile.DEFAULT_USER_AGENT
    val macAddress = remote.extra["mac_address"].orEmpty()
    if ('\r' in userAgent || '\n' in userAgent || '\r' in macAddress || '\n' in macAddress) {
        throw InvalidAccountProviderConfigurationException()
    }

    return MappedProvider(
        remote = remote,
        type = type,
        serverUrl = if (type == ProviderType.M3U) "" else remote.endpoint,
        playlistUrl = if (type == ProviderType.M3U) remote.endpoint else "",
        epgUrl = epgUrl,
        userAgent = userAgent,
        macAddress = macAddress,
        secrets = ProviderSecrets(
            username = remote.username,
            password = remote.password,
            accessToken = remote.extra["access_token"].orEmpty(),
            userId = remote.extra["user_id"].orEmpty(),
            customHeaders = headers,
        ),
    )
}

/** The catalog ingests an owned Xtream source; playback URLs still point directly upstream. */
internal fun RemoteProviderProfile.forManagedCatalog(catalogBaseUrl: String): RemoteProviderProfile =
    if (kind == "xtream" || kind == "catalog_server" && endpoint.trimEnd('/') == catalogBaseUrl) {
        copy(
            kind = "catalog_server",
            endpoint = catalogBaseUrl,
            username = "",
            password = "",
            extra = mapOf("managed_provider_id" to id),
        )
    } else this

private fun JSONObject.strictLong(name: String): Long? = when (val value = opt(name)) {
    is Byte -> value.toLong()
    is Short -> value.toLong()
    is Int -> value.toLong()
    is Long -> value
    else -> null
}

private const val HEADER_PREFIX = "header."
private val HTTP_HEADER_NAME = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")

private fun isAccountHttpUrl(value: String): Boolean {
    if (value.length !in 8..4096 || value != value.trim() || '\\' in value) return false
    val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
    return uri.scheme in setOf("http", "https") &&
        !uri.host.isNullOrBlank() &&
        uri.rawUserInfo == null &&
        uri.rawFragment == null
}
