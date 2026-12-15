package dev.mohamed.openiptv.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.ProviderSecrets
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SecretVaultTest {
    @Test
    fun pendingMutationIsAuthoritativeUntilRawMaterializationCompletes() {
        val context = IsolatedPreferencesContext(
            InstrumentationRegistry.getInstrumentation().targetContext,
        )
        try {
            val providerId = 73L
            var pending: ProviderSecretMutation? = null
            val vault = SecretVault(context) { id -> pending?.takeIf { it.providerId == id } }
            val target = ProviderSecrets(
                username = "new-user",
                password = "new-password",
                customHeaders = mapOf("X-Generation" to "new"),
            )
            val prepared = vault.prepare(target)
            pending = ProviderSecretMutation(
                providerId = providerId,
                operation = ProviderSecretMutationOperation.SAVE,
                targetCiphertext = prepared.ciphertext,
            )

            assertEquals(target, vault.get(providerId))

            vault.materialize(providerId, prepared)
            pending = null
            assertEquals(target, vault.get(providerId))

            pending = ProviderSecretMutation(
                providerId = providerId,
                operation = ProviderSecretMutationOperation.DELETE,
            )
            assertThrows(StoredProviderCredentialsUnavailableException::class.java) { vault.get(providerId) }

            vault.delete(providerId)
            pending = null
            assertEquals(ProviderSecrets(), vault.get(providerId))
        } finally {
            context.deleteAll()
        }
    }

    @Test
    fun corruptStoredCredentialsFailClearlyWithoutDeletingTheRecoverableRecord() {
        val context = IsolatedPreferencesContext(
            InstrumentationRegistry.getInstrumentation().targetContext,
        )
        try {
            val providerId = 42L
            val vault = SecretVault(context)
            val expected = ProviderSecrets(
                username = "reader",
                password = "secret",
                customHeaders = mapOf("X-Test" to "present"),
            )
            vault.put(providerId, expected)
            assertEquals(expected, vault.get(providerId))

            val preferences = context.getSharedPreferences("provider_secrets", Context.MODE_PRIVATE)
            assertTrue(preferences.edit().putString(providerId.toString(), "not-valid-base64").commit())

            val failure = runCatching { vault.get(providerId) }.exceptionOrNull()

            assertTrue(failure is StoredProviderCredentialsUnavailableException)
            assertEquals(
                "Stored provider credentials are unavailable; edit and save this provider to replace them",
                failure?.message,
            )
            assertEquals("not-valid-base64", preferences.getString(providerId.toString(), null))
        } finally {
            context.deleteAll()
        }
    }

    private class IsolatedPreferencesContext(base: Context) : ContextWrapper(base) {
        private val suffix = UUID.randomUUID().toString()
        private val names = mutableSetOf<String>()

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolatedName = "$name-$suffix"
            names += isolatedName
            return super.getSharedPreferences(isolatedName, mode)
        }

        fun deleteAll() {
            names.forEach(::deleteSharedPreferences)
        }
    }
}
