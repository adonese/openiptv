package dev.mohamed.openiptv.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry.getInstrumentation
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.provider.ProviderFactory
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProviderConfigurationConsistencyTest {
    @Test
    fun failedMaterializationKeepsNewConfigurationUsableAndRetriesAfterRepositoryReopen() = runBlocking {
        val fixture = fixture()
        val originalSecrets = ProviderSecrets(username = "original", password = "first")
        val id = fixture.repository.saveProvider(
            disabledProvider("Original ${UUID.randomUUID()}"),
            originalSecrets,
            syncImmediately = false,
        ).providerId
        try {
            val targetSecrets = ProviderSecrets(username = "replacement", password = "second")
            val targetProfile = fixture.database.provider(id)!!.copy(name = "Updated atomically")
            fixture.secrets.failNextMaterializeAfterMutation = true

            val outcome = fixture.repository.saveProvider(targetProfile, targetSecrets, syncImmediately = false)

            assertTrue(outcome.credentialFinalizationPending)
            assertEquals(targetProfile.name, fixture.database.provider(id)?.name)
            assertEquals(targetSecrets, fixture.secrets.get(id))
            assertEquals(ProviderSecretMutationOperation.SAVE, fixture.database.providerSecretMutation(id)?.operation)

            fixture.reopenedRepository().initialize()

            assertNull(fixture.database.providerSecretMutation(id))
            assertEquals(targetSecrets, fixture.secrets.get(id))
        } finally {
            runCatching { fixture.repository.deleteProvider(id) }
        }
    }

    @Test
    fun staleEditorCannotOverwriteNewerConfigurationOrStageCredentials() = runBlocking {
        val fixture = fixture()
        val id = fixture.repository.saveProvider(
            disabledProvider("CAS ${UUID.randomUUID()}"),
            ProviderSecrets(username = "initial"),
            syncImmediately = false,
        ).providerId
        try {
            val stale = fixture.database.provider(id)!!
            fixture.repository.saveProvider(
                stale.copy(name = "First editor"),
                ProviderSecrets(username = "winner"),
                syncImmediately = false,
            )
            val materializeCallsBeforeStaleSave = fixture.secrets.materializeCalls

            assertThrows(ProviderConfigurationChangedException::class.java) {
                runBlocking {
                    fixture.repository.saveProvider(
                        stale.copy(name = "Stale editor"),
                        ProviderSecrets(username = "must-not-be-written"),
                        syncImmediately = false,
                    )
                }
            }

            assertEquals("First editor", fixture.database.provider(id)?.name)
            assertEquals(ProviderSecrets(username = "winner"), fixture.secrets.get(id))
            assertEquals(materializeCallsBeforeStaleSave, fixture.secrets.materializeCalls)
            assertNull(fixture.database.providerSecretMutation(id))
        } finally {
            runCatching { fixture.repository.deleteProvider(id) }
        }
    }

    @Test
    fun editingConfigurationPreservesSyncStateAndRejectsStaleSyncCompletion() = runBlocking {
        val fixture = fixture()
        val id = fixture.repository.saveProvider(
            disabledProvider("Operational fields ${UUID.randomUUID()}"),
            ProviderSecrets(username = "reader"),
            syncImmediately = false,
        ).providerId
        try {
            val beforeSync = fixture.database.provider(id)!!
            val syncedAt = System.currentTimeMillis() - 1_000
            assertTrue(fixture.database.updateProviderSync(id, beforeSync.configurationRevision, syncedAt, "temporary"))
            val editorProfile = fixture.database.provider(id)!!

            fixture.repository.saveProvider(
                editorProfile.copy(name = "Renamed", lastSyncAt = null, lastSyncError = null),
                ProviderSecrets(username = "reader"),
                syncImmediately = false,
            )

            val saved = fixture.database.provider(id)!!
            assertEquals(syncedAt, saved.lastSyncAt)
            assertEquals("temporary", saved.lastSyncError)
            assertFalse(fixture.database.updateProviderSync(id, editorProfile.configurationRevision, 1L, null))
            assertEquals(syncedAt, fixture.database.provider(id)?.lastSyncAt)
        } finally {
            runCatching { fixture.repository.deleteProvider(id) }
        }
    }

    @Test
    fun failedLastProviderCredentialDeleteLeavesExactRetryableTombstone() = runBlocking {
        val fixture = fixture()
        val id = fixture.repository.saveProvider(
            disabledProvider("Last delete ${UUID.randomUUID()}"),
            ProviderSecrets(username = "remove-me"),
            syncImmediately = false,
        ).providerId
        fixture.secrets.failNextDeleteAfterMutation = true

        val outcome = fixture.repository.deleteProvider(id)

        assertTrue(outcome.providerRemoved)
        assertTrue(outcome.credentialCleanupPending)
        assertNull(fixture.database.provider(id))
        assertEquals(ProviderSecretMutationOperation.DELETE, fixture.database.providerSecretMutation(id)?.operation)
        assertThrows(StoredProviderCredentialsUnavailableException::class.java) { fixture.secrets.get(id) }

        fixture.reopenedRepository().initialize()

        assertNull(fixture.database.providerSecretMutation(id))
        assertFalse(fixture.secrets.hasMaterializedValue(id))
    }

    @Test
    fun combinedReaderWaitsForSaveAndObservesOneConfigurationGeneration() = runBlocking {
        val fixture = fixture()
        val originalSecrets = ProviderSecrets(username = "old")
        val id = fixture.repository.saveProvider(
            disabledProvider("Concurrent ${UUID.randomUUID()}"),
            originalSecrets,
            syncImmediately = false,
        ).providerId
        try {
            val targetSecrets = ProviderSecrets(username = "new")
            val targetProfile = fixture.database.provider(id)!!.copy(name = "New generation")
            fixture.secrets.blockNextMaterialize = true
            val writer = async(Dispatchers.IO) {
                fixture.repository.saveProvider(targetProfile, targetSecrets, syncImmediately = false)
            }
            assertTrue(fixture.secrets.materializeEntered.await(5, TimeUnit.SECONDS))
            val reader = async(Dispatchers.IO) { fixture.repository.providerConfiguration(id) }
            delay(100)

            assertFalse(reader.isCompleted)

            fixture.secrets.releaseMaterialize.countDown()
            writer.await()
            val observed = reader.await()!!
            assertEquals("New generation", observed.profile.name)
            assertEquals(targetSecrets, observed.secrets)
        } finally {
            fixture.secrets.releaseMaterialize.countDown()
            runCatching { fixture.repository.deleteProvider(id) }
        }
    }

    @Test
    fun identityEditClearsMixedGenerationCatalogButPreservesUserState() = runBlocking {
        val fixture = fixture()
        val secrets = ProviderSecrets(username = "account-a", password = "secret-a")
        val id = fixture.repository.saveProvider(
            disabledProvider("Identity ${UUID.randomUUID()}"),
            secrets,
            syncImmediately = false,
        ).providerId
        val mediaId = "$id:live:news"
        try {
            fixture.database.replaceCatalog(
                providerId = id,
                categories = emptyList(),
                media = listOf(
                    MediaEntry(
                        id = mediaId,
                        providerId = id,
                        remoteId = "news",
                        type = ContentType.LIVE,
                        name = "News",
                        favorite = true,
                    ),
                ),
            )
            fixture.database.replacePrograms(
                providerId = id,
                programs = listOf(
                    Program(
                        id = "$id:program:news",
                        providerId = id,
                        channelId = "news",
                        title = "Headlines",
                        startAt = 1_000L,
                        endAt = 2_000L,
                    ),
                ),
            )

            val beforeRename = fixture.database.provider(id)!!
            fixture.repository.saveProvider(
                beforeRename.copy(name = "Display-only rename"),
                secrets,
                syncImmediately = false,
            )
            assertEquals("News", fixture.database.mediaById(mediaId)?.name)
            assertEquals(1, fixture.database.programsForChannel(id, "news", 0L, 3_000L).size)

            val beforeIdentityEdit = fixture.database.provider(id)!!
            fixture.repository.saveProvider(
                beforeIdentityEdit.copy(serverUrl = "https://replacement.invalid"),
                secrets.copy(username = "account-b"),
                syncImmediately = false,
            )
            assertNull(fixture.database.mediaById(mediaId))
            assertTrue(fixture.database.programsForChannel(id, "news", 0L, 3_000L).isEmpty())

            fixture.database.replaceCatalog(
                providerId = id,
                categories = emptyList(),
                media = listOf(
                    MediaEntry(
                        id = mediaId,
                        providerId = id,
                        remoteId = "news",
                        type = ContentType.LIVE,
                        name = "News from replacement",
                    ),
                ),
            )
            assertTrue(fixture.database.mediaById(mediaId)?.favorite == true)
        } finally {
            runCatching { fixture.repository.deleteProvider(id) }
        }
    }

    @Test
    fun guideIdentityEditPreservesCatalogAndClearsOnlyGuide() = runBlocking {
        val fixture = fixture()
        val secrets = ProviderSecrets(username = "reader")
        val id = fixture.repository.saveProvider(
            disabledProvider("Guide ${UUID.randomUUID()}"),
            secrets,
            syncImmediately = false,
        ).providerId
        val mediaId = "$id:live:news"
        try {
            fixture.database.replaceCatalog(
                providerId = id,
                categories = emptyList(),
                media = listOf(MediaEntry(mediaId, id, "news", ContentType.LIVE, name = "News")),
            )
            fixture.database.replacePrograms(
                providerId = id,
                programs = listOf(Program("guide", id, "news", "Headlines", startAt = 1_000L, endAt = 2_000L)),
            )

            fixture.repository.saveProvider(
                fixture.database.provider(id)!!.copy(epgUrl = "https://guide.invalid/epg.xml"),
                secrets,
                syncImmediately = false,
            )

            assertEquals("News", fixture.database.mediaById(mediaId)?.name)
            assertTrue(fixture.database.programsForChannel(id, "news", 0L, 3_000L).isEmpty())
        } finally {
            runCatching { fixture.repository.deleteProvider(id) }
        }
    }

    @Test
    fun editorCanReplaceUnavailableStoredCredentials() = runBlocking {
        val fixture = fixture()
        val id = fixture.repository.saveProvider(
            disabledProvider("Recovery ${UUID.randomUUID()}"),
            ProviderSecrets(username = "unreadable"),
            syncImmediately = false,
        ).providerId
        try {
            fixture.secrets.credentialsUnavailable = true

            val configuration = fixture.repository.providerConfiguration(id)!!

            assertTrue(configuration.credentialsUnavailable)
            assertEquals(ProviderSecrets(), configuration.secrets)
            assertEquals(id, configuration.profile.id)
        } finally {
            fixture.secrets.credentialsUnavailable = false
            runCatching { fixture.repository.deleteProvider(id) }
        }
    }

    private fun fixture(): Fixture {
        val context = getInstrumentation().targetContext.applicationContext
        val database = IptvDatabase(context)
        val settings = SettingsStore(context)
        val secrets = FailingSecretStore(database::providerSecretMutation)
        fun repository() = IptvRepository(
            context = context,
            database = database,
            vault = secrets,
            settings = settings,
            providerFactory = ProviderFactory(context, settings, HttpClient(context) { false }),
        )
        return Fixture(database, secrets, repository(), ::repository)
    }

    private fun disabledProvider(name: String) = ProviderProfile(
        name = name,
        type = ProviderType.XTREAM,
        serverUrl = "https://example.invalid",
        enabled = false,
        createdAt = System.currentTimeMillis(),
    )

    private data class Fixture(
        val database: IptvDatabase,
        val secrets: FailingSecretStore,
        val repository: IptvRepository,
        val reopenedRepository: () -> IptvRepository,
    )

    private class FailingSecretStore(
        private val pendingMutation: (Long) -> ProviderSecretMutation?,
    ) : ProviderSecretStore {
        private val values = mutableMapOf<Long, ProviderSecrets>()
        var failNextMaterializeAfterMutation = false
        var failNextDeleteAfterMutation = false
        var blockNextMaterialize = false
        var materializeCalls = 0
        var credentialsUnavailable = false
        val materializeEntered = CountDownLatch(1)
        val releaseMaterialize = CountDownLatch(1)

        override fun prepare(value: ProviderSecrets): PreparedProviderSecret = PreparedProviderSecret(encode(value))

        override fun materialize(providerId: Long, prepared: PreparedProviderSecret) {
            materializeCalls++
            values[providerId] = decode(prepared.ciphertext)
            if (blockNextMaterialize) {
                blockNextMaterialize = false
                materializeEntered.countDown()
                check(releaseMaterialize.await(5, TimeUnit.SECONDS)) { "materialization test timed out" }
            }
            if (failNextMaterializeAfterMutation) {
                failNextMaterializeAfterMutation = false
                throw IllegalStateException("injected credential-store failure")
            }
        }

        override fun get(providerId: Long): ProviderSecrets {
            if (credentialsUnavailable) throw StoredProviderCredentialsUnavailableException()
            val mutation = pendingMutation(providerId)
            if (mutation?.operation == ProviderSecretMutationOperation.DELETE) {
                throw StoredProviderCredentialsUnavailableException()
            }
            return mutation?.targetCiphertext?.let(::decode) ?: values[providerId] ?: ProviderSecrets()
        }

        override fun delete(providerId: Long) {
            values.remove(providerId)
            if (failNextDeleteAfterMutation) {
                failNextDeleteAfterMutation = false
                throw IllegalStateException("injected credential-delete failure")
            }
        }

        fun hasMaterializedValue(providerId: Long): Boolean = values.containsKey(providerId)

        private fun encode(value: ProviderSecrets): String = JSONObject()
            .put("username", value.username)
            .put("password", value.password)
            .put("accessToken", value.accessToken)
            .put("userId", value.userId)
            .put("customHeaders", JSONObject(value.customHeaders))
            .toString()

        private fun decode(value: String): ProviderSecrets = JSONObject(value).let { json ->
            val headers = json.optJSONObject("customHeaders")
            ProviderSecrets(
                username = json.optString("username"),
                password = json.optString("password"),
                accessToken = json.optString("accessToken"),
                userId = json.optString("userId"),
                customHeaders = buildMap {
                    headers?.keys()?.forEach { key -> put(key, headers.optString(key)) }
                },
            )
        }
    }
}
