package dev.mohamed.openiptv.account

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.IptvDatabase
import dev.mohamed.openiptv.data.IptvRepository
import dev.mohamed.openiptv.data.PersonalizationScope
import dev.mohamed.openiptv.data.PreparedProviderSecret
import dev.mohamed.openiptv.data.ProviderSecretStore
import dev.mohamed.openiptv.data.SettingsStore
import dev.mohamed.openiptv.data.claimPersonalizationSyncSchedule
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.provider.ProviderFactory
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Restores the real encrypted account and SQLite boundary without an Activity or startup UI. */
@RunWith(AndroidJUnit4::class)
class AccountSessionStartupTest {
    private lateinit var context: IsolatedAccountContext
    private lateinit var database: IptvDatabase
    private lateinit var repository: IptvRepository
    private lateinit var store: EncryptedAccountStore
    private lateinit var session: AccountSession
    private lateinit var namespace: String
    private lateinit var config: AccountAuthConfig
    private val dispatcher = QueuedDispatcher()
    private val sessionJob = SupervisorJob()
    private val sessionScope = CoroutineScope(sessionJob + dispatcher)
    private var bootstrapRequests = 0
    private var providerId = 0L

    @Before
    fun setUp() {
        context = IsolatedAccountContext(InstrumentationRegistry.getInstrumentation().targetContext)
        database = IptvDatabase(context)
        config = AccountAuthConfig.from(context)
        namespace = accountPersonalizationNamespace(config.issuer, "startup-fixture-subject")
        database.switchPersonalizationUserState(namespace, seedFromLegacyIfNew = false)
        providerId = database.saveProvider(ProviderProfile(
            name = "Saved account provider",
            type = ProviderType.CATALOG_SERVER,
            serverUrl = config.catalogBaseUrl,
        ))
        claimSchedules()
        val settings = SettingsStore(context)
        val secrets = object : ProviderSecretStore {
            override fun prepare(value: ProviderSecrets): PreparedProviderSecret = error("Not used")
            override fun materialize(providerId: Long, prepared: PreparedProviderSecret) = error("Not used")
            override fun get(providerId: Long) = ProviderSecrets()
            override fun delete(providerId: Long) = Unit
        }
        repository = IptvRepository(
            context, database, secrets, settings,
            ProviderFactory(context, settings, HttpClient(context) { false }),
            accountCatalogAccess = { session },
        )
        store = EncryptedAccountStore(context)
        store.put("tokens", TokenBundle(
            // An isolated client also makes best-effort sign-out revocation a no-op. Every
            // bootstrap request uses the fake transport below; this fixture never contacts IDP.
            clientId = "startup-fixture-client",
            accessToken = "synthetic-startup-token",
            refreshToken = null,
            idToken = null,
            tokenType = "Bearer",
            scope = null,
            accessExpiresAtEpochSeconds = System.currentTimeMillis() / 1_000L + 3_600L,
            refreshExpiresAtEpochSeconds = null,
        ).toJson().toString())
        store.put("account", JSONObject()
            .put("schema", 1)
            .put("subject", "startup-fixture-subject")
            .put("name", "Saved account")
            .put("setup_url", "https://startup-fixture.invalid/providers")
            .put("managed_provider_count", 1)
            .put("local_provider_count", 0)
            .toString())
        session = AccountSession(
            context, repository,
            scope = sessionScope,
            accountHttp = AccountHttpClient(AccountHttpTransport {
                bootstrapRequests += 1
                HttpResult(503, "{}")
            }),
        )
    }

    @After
    fun tearDown() {
        sessionScope.cancel()
        dispatcher.runQueued()
        database.close()
        store.resetAccountState()
        context.deleteAll()
    }

    @Test
    fun restoredAccountIsReadyBeforeHeadlessScheduleRecoveryAndRemoteRefresh() {
        // Neither background task can execute until the explicit release below. The baseline
        // incorrectly calls schedule recovery before its capability latch opens and returns Error.
        session.initialize()
        assertRestoredAccountReady()
        assertEquals(0, bootstrapRequests)
        assertScheduleCounts(1L)
        assertTrue("Initialization must enqueue background recovery", dispatcher.hasTasks())

        // This models a WorkManager-only process: no Activity or first-content callback exists.
        dispatcher.runQueued()
        assertScheduleCounts(0L)
        assertEquals(1, bootstrapRequests)
        assertTrue(session.isActive(namespace))
        assertEquals(namespace, repository.personalizationBoundary.value.namespace)
        assertEquals(namespace, database.activePersonalizationUserStateNamespace())
        assertNotNull(store.get("tokens"))
        assertEquals("Account synchronization failed", (session.state.value as AccountState.Error).title)
    }

    @Test
    fun signOutAfterReadinessSupersedesDeferredStartupWithoutRestoringOldOwner() {
        val executor = Executors.newSingleThreadExecutor()
        val readyToQueueRecovery = CountDownLatch(1)
        val releaseInitialization = CountDownLatch(1)
        dispatcher.beforeNextDispatch = {
            // Hold the initializing caller after its readiness latch opens but before it can
            // start bootstrap. A concurrent caller must see complete state and win thereafter.
            readyToQueueRecovery.countDown()
            check(releaseInitialization.await(10, TimeUnit.SECONDS))
        }
        val initialization = executor.submit { session.initialize() }
        try {
            assertTrue(readyToQueueRecovery.await(5, TimeUnit.SECONDS))
            assertRestoredAccountReady()
            val startupRecovery = sessionJob.children.single()
            session.signOut()
            val signOutJob = sessionJob.children.single { it !== startupRecovery }
            assertFalse(session.isActive(namespace))
            assertEquals(LEGACY_PERSONALIZATION_NAMESPACE, repository.personalizationBoundary.value.namespace)
            // A dormant owner's durable claim must not be touched by its stale startup job.
            claimSchedules()
            releaseInitialization.countDown()
            initialization.get(5, TimeUnit.SECONDS)
            dispatcher.runQueued()
            assertTrue("Stale recovery must finish without a delayed retry", startupRecovery.isCompleted)
            // Registry cleanup reads providers on Dispatchers.IO, outside this queued dispatcher.
            // Pump its return continuation until sign-out actually finishes before checking UI.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!signOutJob.isCompleted && System.nanoTime() < deadline) {
                Thread.sleep(10L)
                dispatcher.runQueued()
            }
            assertTrue("Account sign-out cleanup did not finish", signOutJob.isCompleted)
            dispatcher.runQueued()

            assertEquals(AccountState.Welcome, session.state.value)
            assertFalse(session.isActive(namespace))
            assertEquals(LEGACY_PERSONALIZATION_NAMESPACE, database.activePersonalizationUserStateNamespace())
            assertScheduleCounts(1L)
            assertEquals("Sign-out must supersede the deferred initial refresh", 0, bootstrapRequests)
            assertFalse("Stale recovery must finish without a delayed retry", sessionJob.children.any())
        } finally {
            releaseInitialization.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun transientScheduleFailureRetriesWithoutInvalidatingRestoredAccount() {
        database.writableDatabase.execSQL("""
            CREATE TRIGGER hold_startup_schedule_recovery BEFORE DELETE ON personalization_sync_schedule
            BEGIN SELECT RAISE(ABORT,'fixture holds schedule recovery'); END
        """.trimIndent())
        session.initialize()
        assertRestoredAccountReady()
        dispatcher.runQueued()
        assertEquals("The deferred recovery ran before the isolated bootstrap", 1, bootstrapRequests)
        assertScheduleCounts(1L)
        assertTrue(session.isActive(namespace))
        assertNotNull(store.get("tokens"))
        database.writableDatabase.execSQL("DROP TRIGGER hold_startup_schedule_recovery")

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!dispatcher.hasTasks() && System.nanoTime() < deadline) Thread.sleep(10L)
        assertTrue("A failed startup recovery must retry independently of UI/bootstrap", dispatcher.hasTasks())
        dispatcher.runQueued()
        assertScheduleCounts(0L)
        assertTrue(session.isActive(namespace))
        assertEquals(namespace, database.activePersonalizationUserStateNamespace())
        assertFalse(sessionJob.children.any())
    }

    private fun assertRestoredAccountReady() {
        assertEquals(AccountState.Ready("Saved account", 1), session.state.value)
        assertTrue(session.isActive(namespace))
        assertEquals(namespace, session.activeNamespace(config.catalogBaseUrl))
        assertEquals(namespace, repository.personalizationBoundary.value.namespace)
        assertEquals(namespace, database.activePersonalizationUserStateNamespace())
        assertEquals(listOf(providerId), runBlocking { repository.providersSnapshot().map { it.id } })
    }

    private fun claimSchedules() {
        assertTrue(database.claimPersonalizationSyncSchedule(PersonalizationScope(providerId, namespace)))
        assertTrue(database.claimProgressSyncSchedule(providerId, namespace))
    }

    private fun assertScheduleCounts(expected: Long) {
        listOf("personalization_sync_schedule", "progress_sync_schedule").forEach { table ->
            val count = database.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use {
                assertTrue(it.moveToFirst())
                it.getLong(0)
            }
            assertEquals("Durable claims in $table", expected, count)
        }
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val tasks = ConcurrentLinkedQueue<Runnable>()
        var beforeNextDispatch: (() -> Unit)? = null
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val beforeDispatch = synchronized(this) {
                beforeNextDispatch.also { beforeNextDispatch = null }
            }
            beforeDispatch?.invoke()
            tasks.add(block)
        }
        fun hasTasks(): Boolean = tasks.isNotEmpty()
        fun runQueued() {
            while (true) (tasks.poll() ?: return).run()
        }
    }

    /** Isolates database files, account ciphertext, preferences and the Android Keystore alias. */
    private class IsolatedAccountContext(base: Context) : ContextWrapper(base) {
        private val fixtureId = "account-startup-${UUID.randomUUID()}"
        private val root = File(base.filesDir, fixtureId).apply { mkdirs() }
        private val preferences = mutableSetOf<String>()
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "${baseContext.packageName}.$fixtureId"
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolated = "$fixtureId-$name"
            preferences.add(isolated)
            return baseContext.getSharedPreferences(isolated, mode)
        }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY, errorHandler)
        override fun deleteDatabase(name: String): Boolean = getDatabasePath(name).delete()
        fun deleteAll() {
            preferences.forEach { baseContext.getSharedPreferences(it, MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }
}
