package dev.mohamed.openiptv.account

import dev.mohamed.openiptv.data.ProviderConfiguration
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ManagedProviderRegistryTest {
    @Test
    fun subjectsHaveSeparateOwnedSourcesAndDoNotClaimUntrackedGuestRows() = runTest {
        val guest = ProviderConfiguration(ProviderProfile(id = 50, configurationRevision = 1,
            name = "Guest", type = ProviderType.XTREAM), ProviderSecrets(password = "guest-secret"))
        val sink = FakeManagedProviderSink(guest)
        val store = MemoryAccountStateStore()
        val registry = registry(store, sink)
        registry.reconcile("account-a", listOf(remote("same-remote-id")))
        val a = sink.providersSnapshot().single()
        registry.reconcile("account-b", listOf(remote("same-remote-id")))
        val b = sink.providersSnapshot().single()
        assertNotEquals(a.id, b.id)
        assertNotEquals(a.ownerNamespace, b.ownerNamespace)
        assertEquals(LEGACY_PERSONALIZATION_NAMESPACE, sink.records.getValue(50).profile.ownerNamespace)
        assertEquals(null, sink.providerConfiguration(a.id))
        registry.signOut("account-b")
        assertTrue(sink.records.containsKey(a.id))
        assertTrue(sink.records.containsKey(50))
        assertFalse(sink.records.containsKey(b.id))
        registry.restoreOwnership("account-a")
        assertEquals(a.ownerNamespace, sink.records.getValue(a.id).profile.ownerNamespace)
    }

    @Test
    fun explicitAdoptionCannotReadOrBindGuestOrAnotherAccountsCredentials() = runTest {
        val profile = ProviderProfile(id = 1L, configurationRevision = 1L, name = "Private",
            type = ProviderType.XTREAM, serverUrl = "https://provider.example.test/api")
        val guest = ProviderConfiguration(profile, ProviderSecrets(username = "viewer", password = "secret"))
        val foreign = guest.copy(profile = profile.copy(id = 2L,
            ownerNamespace = accountPersonalizationNamespace("https://identity.example.test", "other-account")))
        val store = MemoryAccountStateStore()
        val sink = FakeManagedProviderSink(guest, foreign)
        val registry = registry(store, sink)
        for (id in listOf(1L, 2L)) {
            try {
                registry.bindAdopted(SUBJECT, remote("remote-$id", displayName = "Private"), id, 1L)
                fail("Unowned source must not be adopted even with a guessed local ID")
            } catch (_: ManagedProviderBindingException) { }
            assertEquals(null, sink.providerConfigurationForAdoption(id))
        }
        assertTrue(sink.providersSnapshot().isEmpty())
        assertTrue(store.values.isEmpty())
        assertEquals(LEGACY_PERSONALIZATION_NAMESPACE, sink.records.getValue(1L).profile.ownerNamespace)
    }

    @Test
    fun managedXtreamCatalogKeepsLocalIdentityAndOmitsUpstreamCredentials() = runTest {
        val store = MemoryAccountStateStore()
        val sink = FakeManagedProviderSink()
        val registry = ManagedProviderRegistry(store, sink, accountIssuer = "https://identity.example.test", managedCatalogBaseUrl = "https://catalog.example.test")
        val source = remote(id = "provider-one")
        registry.reconcile(SUBJECT, listOf(source))
        val first = sink.records.values.single()
        assertEquals(ProviderType.CATALOG_SERVER, first.profile.type)
        assertEquals("https://catalog.example.test", first.profile.serverUrl)
        assertEquals(ProviderSecrets(customHeaders = mapOf(MANAGED_PROVIDER_HEADER to source.id, "X-OpenIPTV-Provider-Revision" to source.revision.toString())), first.secrets)
        registry.reconcile(SUBJECT, listOf(source.copy(revision = source.revision + 1L, password = "rotated")))
        assertEquals(first.profile.id, sink.records.values.single().profile.id)
        assertEquals((source.revision + 1L).toString(), sink.records.values.single().secrets.customHeaders["X-OpenIPTV-Provider-Revision"])
        assertEquals("", sink.records.values.single().secrets.password)
    }

    @Test
    fun explicitAdoptionBindingSurvivesRestartAndPinsSelectedDuplicateLocalId() = runTest {
        val first = ProviderConfiguration(
            ProviderProfile(
                ownerNamespace = accountPersonalizationNamespace("https://identity.example.test", SUBJECT),
                id = 10L,
                configurationRevision = 3L,
                name = "adopt me",
                type = ProviderType.XTREAM,
                serverUrl = "https://provider.example.test/api",
            ),
            ProviderSecrets(username = "viewer", password = "secret"),
        )
        val selected = first.copy(profile = first.profile.copy(id = 20L))
        val store = MemoryAccountStateStore()
        val sink = FakeManagedProviderSink(first, selected)
        val created = remote(
            id = "5cf3ee13-4812-4a38-b79a-44a523016c82",
            displayName = "adopt me",
        )

        registry(store, sink).bindAdopted(SUBJECT, created, localId = 20L, expectedLocalRevision = 3L)
        val restarted = registry(store, sink)
        val reconciled = restarted.reconcile(SUBJECT, listOf(created))

        assertEquals(1, reconciled.unchanged)
        assertEquals(setOf(20L), restarted.managedLocalIds(SUBJECT))
        assertEquals(setOf(10L, 20L), sink.records.keys)
        assertTrue(sink.saves.isEmpty())
        restarted.signOut(SUBJECT)
        assertEquals(setOf(10L, 20L), sink.records.keys)
    }

    @Test
    fun explicitAdoptionBindingRejectsPostUploadLocalRevisionChange() = runTest {
        val selected = ProviderConfiguration(
            ProviderProfile(
                ownerNamespace = accountPersonalizationNamespace("https://identity.example.test", SUBJECT),
                id = 20L,
                configurationRevision = 3L,
                name = "adopt me",
                type = ProviderType.XTREAM,
                serverUrl = "https://provider.example.test/api",
            ),
            ProviderSecrets(username = "viewer", password = "secret"),
        )
        val store = MemoryAccountStateStore()
        val sink = FakeManagedProviderSink(selected)
        sink.editLocally(20L) { it.copy(name = "changed locally") }

        try {
            registry(store, sink).bindAdopted(
                SUBJECT,
                remote(
                    id = "5cf3ee13-4812-4a38-b79a-44a523016c82",
                    displayName = "adopt me",
                ),
                localId = 20L,
                expectedLocalRevision = 3L,
            )
            fail("a changed local revision must not be bound")
        } catch (_: ManagedProviderBindingException) {
            // The session compensates the exact just-created remote revision and quarantines it
            // until that DELETE succeeds; the changed local entry remains untouched.
        }

        assertTrue(store.values.isEmpty())
        assertEquals("changed locally", sink.records.getValue(20L).profile.name)
    }

    @Test
    fun mapsEverySupportedProviderAndProviderSpecificExtra() = runTest {
        val sink = FakeManagedProviderSink()
        val registry = registry(sink = sink)
        val remotes = listOf(
            remote(id = "xtream", kind = "xtream"),
            remote(
                id = "m3u",
                kind = "m3u",
                extra = mapOf(
                    "epg_url" to "https://guide.example.test/epg.xml",
                    "user_agent" to "LivingRoom/1.0",
                    "header.X-Device" to "television",
                ),
            ),
            remote(id = "stalker", kind = "stalker", extra = mapOf("mac_address" to "00:11:22:33:44:55")),
            remote(
                id = "jellyfin",
                kind = "jellyfin",
                extra = mapOf("access_token" to "jelly-token", "user_id" to "jelly-user"),
            ),
            remote(id = "emby", kind = "emby"),
            remote(
                id = "catalog",
                kind = "catalog_server",
                extra = mapOf(
                    "access_token" to "catalog-token",
                    "header.X-Device" to "television",
                ),
            ),
        )

        val result = registry.reconcile(SUBJECT, remotes)

        assertEquals(6, result.created)
        val saved = sink.records.values.associateBy { it.profile.name }
        assertEquals(ProviderType.XTREAM, saved.getValue("xtream").profile.type)
        assertEquals("https://provider.example.test/api", saved.getValue("xtream").profile.serverUrl)
        assertEquals("", saved.getValue("xtream").profile.playlistUrl)
        assertEquals(ProviderType.M3U, saved.getValue("m3u").profile.type)
        assertEquals("https://provider.example.test/api", saved.getValue("m3u").profile.playlistUrl)
        assertEquals("https://guide.example.test/epg.xml", saved.getValue("m3u").profile.epgUrl)
        assertEquals("LivingRoom/1.0", saved.getValue("m3u").profile.userAgent)
        assertEquals(mapOf("X-Device" to "television"), saved.getValue("m3u").secrets.customHeaders)
        assertEquals("00:11:22:33:44:55", saved.getValue("stalker").profile.macAddress)
        assertEquals("jelly-token", saved.getValue("jellyfin").secrets.accessToken)
        assertEquals("jelly-user", saved.getValue("jellyfin").secrets.userId)
        assertEquals(ProviderType.JELLYFIN, saved.getValue("emby").profile.type)
        assertEquals(ProviderType.CATALOG_SERVER, saved.getValue("catalog").profile.type)
        assertEquals("catalog-token", saved.getValue("catalog").secrets.accessToken)
        assertEquals(mapOf("X-Device" to "television"), saved.getValue("catalog").secrets.customHeaders)
    }

    @Test
    fun matchingLocalConfigurationIsNotAdoptedWithoutExplicitConfirmation() = runTest {
        val original = ProviderConfiguration(
            profile = ProviderProfile(
                id = 42,
                configurationRevision = 7,
                name = "existing",
                type = ProviderType.XTREAM,
                serverUrl = "https://provider.example.test/api",
                enabled = false,
                syncIntervalHours = 24,
                lastSyncAt = 1234,
                createdAt = 99,
            ),
            secrets = ProviderSecrets(username = "viewer", password = "secret"),
        )
        val sink = FakeManagedProviderSink(original)
        val registry = registry(sink = sink)

        val created = registry.reconcile(SUBJECT, listOf(remote(id = "remote-one", displayName = "existing")))
        val accountCreatedId = sink.records.keys.single { it != 42L }
        val removed = registry.reconcile(SUBJECT, emptyList())

        assertEquals(0, created.adopted)
        assertEquals(1, created.created)
        assertEquals(1, removed.deleted)
        assertEquals(0, removed.detached)
        assertEquals(original, sink.records.getValue(42))
        assertFalse(sink.records.containsKey(accountCreatedId))

        val signedOut = registry.signOut(SUBJECT)
        assertEquals(0, signedOut.deleted)
        assertTrue(sink.records.containsKey(42))
    }

    @Test
    fun unchangedRemoteAndLocalRevisionsVerifyCredentialsButSkipWrites() = runTest {
        val sink = FakeManagedProviderSink()
        val registry = registry(sink = sink)
        val provider = remote(id = "remote-one")
        registry.reconcile(SUBJECT, listOf(provider))
        sink.resetObservations()

        val result = registry.reconcile(SUBJECT, listOf(provider))

        assertEquals(1, result.unchanged)
        assertEquals(1, sink.configurationReads)
        assertTrue(sink.saves.isEmpty())
        assertTrue(sink.deletes.isEmpty())
    }

    @Test
    fun newerRemoteRevisionWithIdenticalConfigurationAdvancesRegistryWithoutSaving() = runTest {
        val sink = FakeManagedProviderSink()
        val registry = registry(sink = sink)
        val provider = remote(id = "remote-one")
        registry.reconcile(SUBJECT, listOf(provider))
        sink.resetObservations()

        val advanced = registry.reconcile(SUBJECT, listOf(provider.copy(revision = 2)))
        assertEquals(1, advanced.unchanged)
        assertEquals(1, sink.configurationReads)
        assertTrue(sink.saves.isEmpty())

        sink.resetObservations()
        registry.reconcile(SUBJECT, listOf(provider.copy(revision = 2)))
        assertEquals(1, sink.configurationReads)
    }

    @Test
    fun unavailableCredentialRecordIsRewrittenInsteadOfReportedReady() = runTest {
        val sink = FakeManagedProviderSink()
        val registry = registry(sink = sink)
        val provider = remote(id = "remote-one")
        registry.reconcile(SUBJECT, listOf(provider))
        val localId = sink.records.keys.single()
        val saved = sink.records.getValue(localId)
        sink.records[localId] = saved.copy(
            secrets = ProviderSecrets(),
            credentialsUnavailable = true,
        )
        sink.resetObservations()

        val result = registry.reconcile(SUBJECT, listOf(provider))

        assertEquals(1, result.updated)
        assertEquals(listOf(localId), sink.saves)
        assertFalse(sink.records.getValue(localId).credentialsUnavailable)
        assertEquals("secret", sink.records.getValue(localId).secrets.password)
    }

    @Test
    fun staleAccountCreatedProviderIsDeleted() = runTest {
        val sink = FakeManagedProviderSink()
        val registry = registry(sink = sink)
        registry.reconcile(SUBJECT, listOf(remote(id = "remote-one")))
        val localId = sink.records.keys.single()
        sink.resetObservations()

        val result = registry.reconcile(SUBJECT, emptyList())

        assertEquals(1, result.deleted)
        assertEquals(listOf(localId), sink.deletes)
        assertTrue(sink.records.isEmpty())
    }

    @Test
    fun locallyChangedAccountCreatedProviderLosesDeletionAuthority() = runTest {
        val sink = FakeManagedProviderSink()
        val registry = registry(sink = sink)
        registry.reconcile(SUBJECT, listOf(remote(id = "remote-one")))
        val localId = sink.records.keys.single()
        sink.editLocally(localId) { profile -> profile.copy(name = "kept local") }
        sink.resetObservations()

        val result = registry.reconcile(SUBJECT, emptyList())

        assertEquals(1, result.deletionSkipped)
        assertTrue(sink.deletes.isEmpty())
        assertEquals("kept local", sink.records.getValue(localId).profile.name)
    }

    @Test
    fun editRacingTheFinalDeleteCheckWinsAndProviderSurvives() = runTest {
        val sink = FakeManagedProviderSink()
        val registry = registry(sink = sink)
        registry.reconcile(SUBJECT, listOf(remote(id = "remote-one")))
        val localId = sink.records.keys.single()
        sink.resetObservations()
        sink.editImmediatelyBeforeDelete = true

        val result = registry.reconcile(SUBJECT, emptyList())

        assertEquals(0, result.deleted)
        assertTrue(sink.records.containsKey(localId))
        assertEquals(listOf(localId), sink.deletes)
    }

    @Test
    fun unsupportedGenericProviderRejectsWholeBootstrapBeforeAnyMutation() = runTest {
        val store = MemoryAccountStateStore()
        val sink = FakeManagedProviderSink()
        val registry = registry(store, sink)
        registry.reconcile(SUBJECT, listOf(remote(id = "existing")))
        val stateBefore = store.values.toMap()
        val providersBefore = sink.records.toMap()
        sink.resetObservations()

        try {
            registry.reconcile(
                SUBJECT,
                listOf(remote(id = "valid"), remote(id = "unsupported", kind = "generic")),
            )
            fail("generic provider should have been rejected")
        } catch (_: UnsupportedAccountProviderException) {
            // Expected.
        }

        assertEquals(stateBefore, store.values)
        assertEquals(providersBefore, sink.records)
        assertTrue(sink.saves.isEmpty())
        assertTrue(sink.deletes.isEmpty())
        assertEquals(0, sink.snapshotReads)
    }

    @Test
    fun unknownRegistrySchemaNeverAuthorizesDeletion() = runTest {
        val store = MemoryAccountStateStore()
        val sink = FakeManagedProviderSink()
        val registry = registry(store, sink)
        registry.reconcile(SUBJECT, listOf(remote(id = "remote-one")))
        val localId = sink.records.keys.single()
        val registryKey = store.values.keys.single()
        store.values[registryKey] = """{"schema":999,"entries":[]}"""
        sink.resetObservations()

        val result = registry.reconcile(SUBJECT, emptyList())

        assertTrue(result.recoveredUntrustedRegistry)
        assertTrue(sink.records.containsKey(localId))
        assertTrue(sink.deletes.isEmpty())
    }

    @Test
    fun ownershipIsScopedToAnOpaqueSubjectKey() = runTest {
        val store = MemoryAccountStateStore()
        val sink = FakeManagedProviderSink()
        val registry = registry(store, sink)
        registry.reconcile(SUBJECT, listOf(remote(id = "remote-one")))
        val localId = sink.records.keys.single()
        val otherSubjectResult = registry.signOut("different-keycloak-subject")

        assertEquals(0, otherSubjectResult.deleted)
        assertTrue(sink.records.containsKey(localId))
        assertEquals(1, store.values.size)
        val key = store.values.keys.single()
        assertFalse(key.contains(SUBJECT))
        assertEquals(64, key.length)
        assertNotEquals(key, "managed_$SUBJECT")
    }

    @Test
    fun signOutDeletesAccountCreatedButDetachesAdoptedProviders() = runTest {
        val adopted = ProviderConfiguration(
            ProviderProfile(
                ownerNamespace = accountPersonalizationNamespace("https://identity.example.test", SUBJECT),
                id = 50,
                configurationRevision = 4,
                name = "adopted",
                type = ProviderType.XTREAM,
                serverUrl = "https://provider.example.test/api",
            ),
            ProviderSecrets(username = "viewer", password = "secret"),
        )
        val sink = FakeManagedProviderSink(adopted)
        val registry = registry(sink = sink)
        val adoptedRemote = remote(id = "adopted", displayName = "adopted")
        registry.bindAdopted(
            SUBJECT,
            adoptedRemote,
            localId = 50L,
            expectedLocalRevision = 4L,
        )
        registry.reconcile(SUBJECT, listOf(adoptedRemote))
        registry.reconcile(
            SUBJECT,
            listOf(
                remote(id = "adopted", displayName = "adopted"),
                remote(id = "created", endpoint = "https://second.example.test/api"),
            ),
        )
        val createdId = sink.records.keys.single { it != 50L }
        sink.resetObservations()

        val result = registry.signOut(SUBJECT)

        assertEquals(1, result.deleted)
        assertEquals(1, result.detached)
        assertEquals(listOf(createdId), sink.deletes)
        assertTrue(sink.records.containsKey(50))
        assertFalse(sink.records.containsKey(createdId))
    }

    @Test
    fun invalidCustomHeaderAlsoRejectsBootstrapBeforeMutation() = runTest {
        val sink = FakeManagedProviderSink()
        val registry = registry(sink = sink)

        try {
            registry.reconcile(
                SUBJECT,
                listOf(remote(id = "bad", extra = mapOf("header.Authorization" to "value\r\ninjected"))),
            )
            fail("invalid header should have been rejected")
        } catch (_: InvalidAccountProviderConfigurationException) {
            // Expected.
        }

        assertEquals(0, sink.snapshotReads)
        assertTrue(sink.records.isEmpty())
    }

    @Test
    fun nonHttpAccountEpgUrlIsRejectedBeforeMutation() = runTest {
        val sink = FakeManagedProviderSink()
        val registry = registry(sink = sink)

        try {
            registry.reconcile(
                SUBJECT,
                listOf(remote(id = "bad", kind = "m3u", extra = mapOf("epg_url" to "file:///private/guide.xml"))),
            )
            fail("non-HTTP account EPG should have been rejected")
        } catch (_: InvalidAccountProviderConfigurationException) {
            // Expected.
        }

        assertEquals(0, sink.snapshotReads)
        assertTrue(sink.records.isEmpty())
    }

    @Test
    fun failedUpsertCannotDeleteStaleProviderOrAdvanceOwnershipState() = runTest {
        val store = MemoryAccountStateStore()
        val sink = FakeManagedProviderSink()
        val registry = registry(store, sink)
        registry.reconcile(SUBJECT, listOf(remote(id = "stale")))
        val staleLocalId = sink.records.keys.single()
        val ownershipBefore = store.values.toMap()
        sink.resetObservations()
        sink.failSavingName = "replacement"

        try {
            registry.reconcile(SUBJECT, listOf(remote(id = "replacement")))
            fail("provider save should have failed")
        } catch (_: FakeProviderSaveException) {
            // Expected.
        }

        assertTrue(sink.records.containsKey(staleLocalId))
        assertTrue(sink.deletes.isEmpty())
        assertEquals(ownershipBefore, store.values)
    }

    @Test
    fun successfulCreateIsJournaledWhenSecondSaveFailsAndSignOutCleansEverything() = runTest {
        val store = MemoryAccountStateStore()
        val sink = FakeManagedProviderSink()
        val registry = registry(store, sink)
        registry.reconcile(SUBJECT, listOf(remote(id = "stale")))
        val staleLocalId = sink.records.keys.single()
        sink.failSavingName = "z-failure"

        try {
            registry.reconcile(
                SUBJECT,
                listOf(
                    remote(id = "a-created", endpoint = "https://new.example.test/api"),
                    remote(id = "z-failure", endpoint = "https://failure.example.test/api"),
                ),
            )
            fail("second provider save should have failed")
        } catch (_: FakeProviderSaveException) {
            // Expected. The first new provider and the prior stale mapping must both be journaled.
        }

        val createdLocalId = sink.records.keys.single { it != staleLocalId }
        sink.failSavingName = null
        sink.resetObservations()

        val signedOut = registry.signOut(SUBJECT)

        assertEquals(2, signedOut.deleted)
        assertEquals(listOf(staleLocalId, createdLocalId).sorted(), sink.deletes.sorted())
        assertTrue(sink.records.isEmpty())
        assertTrue(store.values.isEmpty())
    }

    @Test
    fun journalWriteFailureCompensatesByDeletingJustCreatedProvider() = runTest {
        val store = MemoryAccountStateStore().apply { failNextPut = true }
        val sink = FakeManagedProviderSink()
        val registry = registry(store, sink)

        try {
            registry.reconcile(SUBJECT, listOf(remote(id = "created")))
            fail("ownership journal write should have failed")
        } catch (_: FakeRegistryWriteException) {
            // Expected. A provider without durable ownership must not remain on the device.
        }

        assertEquals(1, sink.saves.size)
        assertEquals(sink.saves, sink.deletes)
        assertTrue(sink.records.isEmpty())
        assertTrue(store.values.isEmpty())
    }

    @Test
    fun postCommitVerificationFailureStillJournalsProviderForSignOut() = runTest {
        val store = MemoryAccountStateStore()
        val sink = FakeManagedProviderSink().apply { failVerifyingName = "created" }
        val registry = registry(store, sink)

        try {
            registry.reconcile(SUBJECT, listOf(remote(id = "created")))
            fail("post-commit verification should have failed")
        } catch (_: ManagedProviderSaveCommittedException) {
            // Expected. The committed provider still needs durable account ownership.
        }

        val createdLocalId = sink.records.keys.single()
        sink.failVerifyingName = null
        sink.resetObservations()

        val signedOut = registry.signOut(SUBJECT)

        assertEquals(1, signedOut.deleted)
        assertEquals(listOf(createdLocalId), sink.deletes)
        assertTrue(sink.records.isEmpty())
        assertTrue(store.values.isEmpty())
    }

    @Test
    fun pendingBackgroundSchedulingMustRecoverBeforeProviderIsReportedUnchanged() = runTest {
        val store = MemoryAccountStateStore()
        val sink = FakeManagedProviderSink().apply {
            failVerifyingName = "created"
            postCommitFailureHasPendingBackgroundWork = true
        }
        val registry = registry(store, sink)
        val provider = remote(id = "created")

        try {
            registry.reconcile(SUBJECT, listOf(provider))
            fail("post-commit scheduling failure should have failed reconciliation")
        } catch (_: ManagedProviderSaveCommittedException) {
            // Expected; ownership and the scheduling-retry bit are now durable.
        }

        sink.failVerifyingName = null
        sink.failEnsuringBackgroundWork = true
        try {
            registry.reconcile(SUBJECT, listOf(provider))
            fail("provider must not be reported ready while scheduling still fails")
        } catch (_: ManagedProviderBackgroundWorkException) {
            // Expected.
        }

        sink.failEnsuringBackgroundWork = false
        val recovered = registry.reconcile(SUBJECT, listOf(provider))

        assertEquals(1, recovered.unchanged)
        assertEquals(2, sink.backgroundWorkAttempts)
    }

    @Test
    fun corruptOwnershipStateCannotAuthorizeSignOutDeletion() = runTest {
        val store = MemoryAccountStateStore()
        val sink = FakeManagedProviderSink()
        val registry = registry(store, sink)
        registry.reconcile(SUBJECT, listOf(remote(id = "remote-one")))
        val localId = sink.records.keys.single()
        val registryKey = store.values.keys.single()
        store.values[registryKey] = """{"schema":2,"entries":[{"remote_id":"remote-one"}]}"""
        sink.resetObservations()

        val result = registry.signOut(SUBJECT)

        assertTrue(result.recoveredUntrustedRegistry)
        assertTrue(sink.records.containsKey(localId))
        assertTrue(sink.deletes.isEmpty())
        assertEquals(0, sink.snapshotReads)
        assertFalse(store.values.containsKey(registryKey))
    }

    private fun registry(
        store: MemoryAccountStateStore = MemoryAccountStateStore(),
        sink: FakeManagedProviderSink,
    ) = ManagedProviderRegistry(store, sink, accountIssuer = "https://identity.example.test", nowMillis = { 777L })

    private fun remote(
        id: String,
        kind: String = "xtream",
        displayName: String = id,
        endpoint: String = "https://provider.example.test/api",
        extra: Map<String, String> = emptyMap(),
    ) = RemoteProviderProfile(
        id = id,
        displayName = displayName,
        kind = kind,
        endpoint = endpoint,
        username = "viewer",
        password = "secret",
        extra = extra,
        revision = 1,
    )

    private class MemoryAccountStateStore : AccountStateStore {
        val values = linkedMapOf<String, String>()
        var failNextPut = false

        override fun get(key: String): String? = values[key]

        override fun put(key: String, value: String) {
            if (failNextPut) {
                failNextPut = false
                throw FakeRegistryWriteException()
            }
            values[key] = value
        }

        override fun remove(vararg keys: String) {
            keys.forEach(values::remove)
        }
    }

    private class FakeManagedProviderSink(
        vararg initial: ProviderConfiguration,
    ) : ManagedProviderSink {
        val records = initial.associateByTo(linkedMapOf()) { it.profile.id }
        val saves = mutableListOf<Long>()
        val deletes = mutableListOf<Long>()
        var snapshotReads = 0
        var configurationReads = 0
        var failSavingName: String? = null
        var failVerifyingName: String? = null
        var postCommitFailureHasPendingBackgroundWork = false
        var failEnsuringBackgroundWork = false
        var backgroundWorkAttempts = 0
        var editImmediatelyBeforeDelete = false
        private var nextId = (records.keys.maxOrNull() ?: 0L) + 1L

        private var selectedOwner: String? = null
        override fun restoreTrustedOwnership(namespace: String, trustedEntries: List<ManagedProviderEntry>) {
            trustedEntries.forEach { entry -> claim(entry.localId, entry.localConfigurationRevision, namespace) }
        }
        override suspend fun selectOwner(namespace: String, trustedEntries: List<ManagedProviderEntry>) {
            selectedOwner = namespace
            restoreTrustedOwnership(namespace, trustedEntries)
        }
        private fun claim(localId: Long, revision: Long, namespace: String): Boolean {
            val row = records[localId] ?: return false
            if (row.profile.configurationRevision != revision) return false
            if (row.profile.ownerNamespace != LEGACY_PERSONALIZATION_NAMESPACE && row.profile.ownerNamespace != namespace) return false
            records[localId] = row.copy(profile = row.profile.copy(ownerNamespace = namespace))
            return true
        }
        override suspend fun providerConfigurationForAdoption(localId: Long): ProviderConfiguration? =
            records[localId]?.takeIf { it.profile.ownerNamespace == selectedOwner }

        override suspend fun providersSnapshot(): List<ProviderProfile> {
            snapshotReads += 1
            return records.values.map(ProviderConfiguration::profile).filter { it.ownerNamespace == selectedOwner }
        }

        override suspend fun providerConfiguration(localId: Long): ProviderConfiguration? {
            configurationReads += 1
            return records[localId]?.takeIf { it.profile.ownerNamespace == selectedOwner }
        }

        override suspend fun saveProvider(
            profile: ProviderProfile,
            secrets: ProviderSecrets,
        ): ProviderConfiguration {
            if (profile.name == failSavingName) throw FakeProviderSaveException()
            val id = profile.id.takeIf { it > 0L } ?: nextId++
            val revision = if (profile.id > 0L) profile.configurationRevision + 1L else 1L
            val saved = ProviderConfiguration(
                profile = profile.copy(id = id, configurationRevision = revision, ownerNamespace = checkNotNull(selectedOwner)),
                secrets = secrets,
            ).also { saved ->
                records[id] = saved
                saves += id
            }
            if (profile.name == failVerifyingName) {
                throw ManagedProviderSaveCommittedException(
                    localId = id,
                    localConfigurationRevision = revision,
                    backgroundWorkPending = postCommitFailureHasPendingBackgroundWork,
                )
            }
            return saved
        }

        override suspend fun ensureBackgroundWork(localId: Long): Boolean {
            backgroundWorkAttempts += 1
            return !failEnsuringBackgroundWork && records.containsKey(localId)
        }

        override suspend fun deleteProvider(
            localId: Long,
            expectedConfigurationRevision: Long,
        ): Boolean {
            deletes += localId
            if (editImmediatelyBeforeDelete) {
                editImmediatelyBeforeDelete = false
                editLocally(localId) { it.copy(name = "racing local edit") }
            }
            val current = records[localId] ?: return false
            if (current.profile.configurationRevision != expectedConfigurationRevision) return false
            records.remove(localId)
            return true
        }

        fun editLocally(localId: Long, edit: (ProviderProfile) -> ProviderProfile) {
            val old = records.getValue(localId)
            records[localId] = old.copy(
                profile = edit(old.profile).copy(
                    id = localId,
                    configurationRevision = old.profile.configurationRevision + 1L,
                ),
            )
        }

        fun resetObservations() {
            saves.clear()
            deletes.clear()
            snapshotReads = 0
            configurationReads = 0
        }
    }

    private companion object {
        const val SUBJECT = "keycloak-subject-123"
    }
}

private class FakeProviderSaveException : IllegalStateException("simulated provider save failure")

private class FakeRegistryWriteException : IllegalStateException("simulated registry write failure")
