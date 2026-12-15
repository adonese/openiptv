package dev.mohamed.openiptv.account

import dev.mohamed.openiptv.BuildConfig
import java.io.File
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element

/** Guards the community package, local storage and mobile sign-in callback. */
class AccountUpgradeContractTest {
    @Test
    fun communityDebugUsesSeparatePackageAndDisablesHostedUpdates() {
        assertEquals("dev.mohamed.openiptv.community.debug", BuildConfig.APPLICATION_ID)
        assertTrue(BuildConfig.VERSION_CODE > 0)
        assertFalse(BuildConfig.UPDATE_CHECK_ENABLED)
        assertEquals("", BuildConfig.UPDATE_MANIFEST_URL)

        val buildScript = appFile("build.gradle.kts").readText()
        assertEquals(
            "dev.mohamed.openiptv.community",
            Regex("""applicationId\s*=\s*"([^"]+)"""")
                .find(buildScript)
                ?.groupValues
                ?.get(1),
        )
        assertEquals(
            ".debug",
            Regex("""applicationIdSuffix\s*=\s*"([^"]+)"""")
                .find(buildScript)
                ?.groupValues
                ?.get(1),
        )
    }

    @Test
    fun legacyPersistenceNamespacesRemainStableAndAccountStorageIsAdditive() {
        assertContains(
            "src/main/java/dev/mohamed/openiptv/data/IptvDatabase.kt",
            "SQLiteOpenHelper(context, \"open_iptv.db\"",
        )
        assertContains(
            "src/main/java/dev/mohamed/openiptv/data/SettingsStore.kt",
            "getSharedPreferences(\"app_settings\"",
        )
        assertContains(
            "src/main/java/dev/mohamed/openiptv/data/SecretVault.kt",
            "getSharedPreferences(\"provider_secrets\"",
            "KEY_ALIAS = \"open_iptv_provider_secrets_v1\"",
        )
        assertContains(
            "src/main/java/dev/mohamed/openiptv/data/PersonalizationIdentityStore.kt",
            "PREFERENCE_NAME = \"personalization_identity\"",
        )
        assertContains(
            "src/main/java/dev/mohamed/openiptv/account/EncryptedAccountStore.kt",
            "PREFERENCE_NAME = \"openiptv_account_secure_v1\"",
            "KEY_ALIAS_SUFFIX = \"openiptv.account.v1\"",
        )
        assertContains(
            "src/main/java/dev/mohamed/openiptv/account/AccountProviderOwnershipStore.kt",
            "PREFERENCE_NAME = \"openiptv_account_provider_ownership_v1\"",
            "OWNERSHIP_KEY = Regex(\"managed_[0-9a-f]{56}\")",
            "legacyStore.get(key)",
        )
    }

    @Test
    fun manifestKeepsBothLaunchersAndDeclaresOneExactOAuthCallback() {
        val manifest = xml("src/main/AndroidManifest.xml")
        val application = manifest.elements("application").single()
        assertEquals(".OpenIptvApplication", application.android("name"))
        assertEquals("false", application.android("allowBackup"))
        assertEquals("@xml/data_extraction_rules", application.android("dataExtractionRules"))
        assertEquals("@xml/backup_rules", application.android("fullBackupContent"))

        val main = manifest.activity(".MainActivity")
        assertEquals("true", main.android("exported"))
        assertEquals("singleTask", main.android("launchMode"))
        val mainCategories = main.children("intent-filter")
            .flatMap { it.children("category") }
            .map { it.android("name") }
            .toSet()
        assertTrue("handheld launcher missing", ANDROID_LAUNCHER in mainCategories)
        assertTrue("television launcher missing", ANDROID_LEANBACK_LAUNCHER in mainCategories)

        val onboarding = manifest.activity(".account.AccountOnboardingActivity")
        assertEquals("@bool/openiptv_account_enabled", onboarding.android("enabled"))
        assertEquals("true", onboarding.android("exported"))
        assertEquals("true", onboarding.android("excludeFromRecents"))
        assertEquals("singleTask", onboarding.android("launchMode"))
        val callbackFilters = onboarding.children("intent-filter").filter { filter ->
            filter.children("action").any { it.android("name") == ANDROID_VIEW }
        }
        assertEquals(1, callbackFilters.size)
        val callback = callbackFilters.single()
        val categories = callback.children("category").map { it.android("name") }.toSet()
        assertTrue(ANDROID_DEFAULT in categories)
        assertTrue(ANDROID_BROWSABLE in categories)
        val data = callback.children("data").single()
        assertEquals("openiptv-community", data.android("scheme"))
        assertEquals("oauth", data.android("host"))
        assertEquals("/callback", data.android("path"))
    }

    @Test
    fun accountResourcesDefaultToOfflineAndMatchManifestCallback() {
        val resources = xml("src/main/res/values/openiptv_account.xml")
        val values = resources.documentElement.children()
            .associate { it.getAttribute("name") to it.textContent.trim() }

        assertEquals(
            "https://identity.example.invalid/realms/openiptv",
            values["openiptv_account_oidc_issuer"],
        )
        assertEquals("https://catalog.example.invalid/account", values["openiptv_account_api_base_url"])
        assertEquals("https://catalog.example.invalid", values["openiptv_account_catalog_api_base_url"])
        assertEquals("openiptv-tv", values["openiptv_account_tv_client_id"])
        assertEquals("openiptv-mobile", values["openiptv_account_mobile_client_id"])
        assertEquals("openiptv-community://oauth/callback", values["openiptv_account_mobile_redirect_uri"])
        assertEquals("false", values["openiptv_account_enabled"])
        assertEquals("30", values["openiptv_account_reminder_days"])

        listOf(
            "openiptv_account_oidc_issuer",
            "openiptv_account_api_base_url",
            "openiptv_account_catalog_api_base_url",
        ).forEach { name ->
            val endpoint = URI(values.getValue(name))
            assertEquals("https", endpoint.scheme)
            assertFalse(endpoint.host.isNullOrBlank())
            assertEquals(null, endpoint.userInfo)
            assertEquals(null, endpoint.fragment)
        }
    }

    @Test
    fun phaseThreeConsentAndFailClosedAccountContractsRemainExplicit() {
        val session = appFile(
            "src/main/java/dev/mohamed/openiptv/account/AccountSession.kt",
        ).readText()
        val registry = appFile(
            "src/main/java/dev/mohamed/openiptv/account/ManagedProviderRegistry.kt",
        ).readText()

        assertFalse("account activation must never seed legacy state automatically", "seedFromLegacyIfNew = true" in session)
        val confirmation = session.substringAfter("fun confirmPersonalizationMigration(")
            .substringBefore("fun continueLocally(")
        val ownerCheckpoint = confirmation.indexOf("store.put(PERSONALIZATION_OWNER_RECORD")
        val durablePlan = confirmation.indexOf("personalizationMigrationRecordKey(namespace)")
        val firstMigration = confirmation.indexOf("migrateFirstAccountPersonalization(namespace")
        assertTrue(ownerCheckpoint >= 0)
        assertTrue(durablePlan > ownerCheckpoint)
        assertTrue(firstMigration > durablePlan)

        assertTrue("refresh credential revocation must publish a sign-in path", "title = \"Sign-in required\"" in session)
        val catalogExpiry = session.substringAfter("private fun expireCatalogAuthentication(")
            .substringBefore("private fun catalogSnapshotIsCurrent(")
        val tokenExpiry = session.substringAfter("private fun expireAuthentication(")
            .substringBefore("private fun readPendingSubject(")
        assertTrue(
            "catalog authentication expiry must retain account-owned personalization",
            "repository::suspendAccountPersonalization" in catalogExpiry,
        )
        assertFalse(
            "catalog authentication expiry must not select legacy personalization",
            "deactivateAccountPersonalization" in catalogExpiry || "restoreLegacyPersonalization" in catalogExpiry,
        )
        assertTrue(
            "bootstrap authentication expiry must retain account-owned personalization",
            "repository::suspendAccountPersonalization" in tokenExpiry,
        )
        assertFalse(
            "bootstrap authentication expiry must not select legacy personalization",
            "deactivateAccountPersonalization" in tokenExpiry || "restoreLegacyPersonalization" in tokenExpiry,
        )
        val signOut = session.substringAfter("fun signOut()")
            .substringBefore("/** Returns a browser URL")
        assertTrue(
            "explicit sign-out must still select local-only personalization",
            "repository::deactivateAccountPersonalization" in signOut,
        )
        assertTrue("adoption must use an exact persisted create revision", "adoptionRecoveryFence(" in session)
        assertTrue("ordinary reconciliation must require an explicit adopted binding", "explicit preview + confirmation" in registry)
        val initialization = session.substringAfter("fun initialize()")
            .substringBefore("fun shouldPrompt")
        assertTrue("cold-process callers must wait for account initialization", "initializationComplete.await()" in initialization)
        assertTrue("account initialization must release every waiter", "initializationComplete.countDown()" in initialization)
        assertTrue(
            "stored account ownership must survive a missing bearer on cold start",
            "namespace = loadedAccount?.let" in initialization,
        )
        assertTrue(
            "opaque database affinity must survive missing or unreadable credential records",
            "repository.durablePersonalizationNamespace()" in initialization &&
                "namespace = stored.namespace ?: durableNamespace" in initialization &&
                "repository.suspendAccountPersonalization(namespace)" in initialization,
        )
        assertTrue(
            "repository failures must not enable destructive secure-storage reset",
            "accountStorageResetEligible = false" in initialization &&
                "title = \"Account personalization could not be restored\"" in initialization,
        )
        assertEquals(
            "only encrypted-record failures may publish the storage-reset title",
            1,
            Regex("title = ACCOUNT_STORAGE_UNAVAILABLE_TITLE").findAll(initialization).count(),
        )
        val reset = session.substringAfter("fun resetUnavailableAccountStorage()")
            .substringBefore("/** Starts RFC 8628")
        assertTrue(
            "account reset must require an encrypted-record failure",
            "check(accountStorageResetEligible)" in reset,
        )
        assertTrue(
            "resetting unreadable credentials must retain account-owned personalization",
            "repository.durablePersonalizationNamespace()" in reset &&
                "repository.activateAccountPersonalization(" in reset &&
                "repository.suspendAccountPersonalization(durableNamespace)" in reset,
        )

        val synchronization = session.substringAfter(
            "private suspend fun synchronize(operationGeneration: Long, pollWhenEmpty: Boolean)",
        ).substringBefore("private fun startProviderPolling")
        assertTrue("account publication must be serialized against sign-out", "synchronized(accountTransitionLock)" in synchronization)
        assertTrue("work recovery must wait for capability publication", "recoverSchedules = false" in synchronization)
        assertTrue("stale synchronization must retain its cleanup journal", "intentionally retained" in synchronization)
        // Resource-server rejection must retain the refreshed credential. The request/recovery
        // and definitive-revocation behavior is exercised by AccountCatalogAccessTest and
        // KeycloakDeviceClientTest rather than requiring token deletion by source inspection.

        assertContains(
            "src/main/java/dev/mohamed/openiptv/sync/PersonalizationSyncWorker.kt",
            "container.accountSession.initialize()",
        )
        assertContains(
            "src/main/java/dev/mohamed/openiptv/sync/ProgressSyncWorker.kt",
            "container.accountSession.initialize()",
        )
    }

    private fun assertContains(relativePath: String, vararg fragments: String) {
        val source = appFile(relativePath).readText()
        fragments.forEach { fragment ->
            assertTrue("$relativePath no longer contains the upgrade contract '$fragment'", fragment in source)
        }
    }

    private fun xml(relativePath: String): Document =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }.newDocumentBuilder().parse(appFile(relativePath))

    private fun appFile(relativePath: String): File {
        val workingDirectory = requireNotNull(System.getProperty("user.dir"))
        var directory: File? = File(workingDirectory).canonicalFile
        while (directory != null) {
            listOf(File(directory, relativePath), File(directory, "app/$relativePath"))
                .firstOrNull(File::isFile)
                ?.let { return it }
            directory = directory.parentFile
        }
        error("Could not locate app/$relativePath from $workingDirectory")
    }

    private fun Document.activity(name: String): Element = elements("activity")
        .single { it.android("name") == name }

    private fun Document.elements(name: String): List<Element> =
        (0 until getElementsByTagName(name).length)
            .mapNotNull { getElementsByTagName(name).item(it) as? Element }

    private fun Element.children(name: String? = null): List<Element> =
        (0 until childNodes.length)
            .mapNotNull { childNodes.item(it) as? Element }
            .filter { name == null || it.tagName == name }

    private fun Element.android(name: String): String = getAttributeNS(ANDROID_NAMESPACE, name)

    private companion object {
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
        const val ANDROID_VIEW = "android.intent.action.VIEW"
        const val ANDROID_DEFAULT = "android.intent.category.DEFAULT"
        const val ANDROID_BROWSABLE = "android.intent.category.BROWSABLE"
        const val ANDROID_LAUNCHER = "android.intent.category.LAUNCHER"
        const val ANDROID_LEANBACK_LAUNCHER = "android.intent.category.LEANBACK_LAUNCHER"
    }
}
