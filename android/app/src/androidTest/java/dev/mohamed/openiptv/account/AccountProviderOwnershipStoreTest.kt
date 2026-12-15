package dev.mohamed.openiptv.account

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AccountProviderOwnershipStoreTest {
    @Test
    fun legacyRegistryMigratesAndSurvivesCredentialStoreReset() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferenceName = "provider-ownership-test-${UUID.randomUUID()}"
        val key = "managed_${"a".repeat(56)}"
        val payload = """{"schema":2,"entries":[]}"""
        val legacy = MemoryAccountStateStore().apply { put(key, payload) }
        try {
            val ownership = AccountProviderOwnershipStore(context, legacy, preferenceName)

            assertEquals(payload, ownership.get(key))
            assertNull(legacy.get(key))

            // Simulate resetting or losing every credential-backed record, then recreate the
            // ownership component as a cold process would.
            legacy.clear()
            val recreated = AccountProviderOwnershipStore(context, legacy, preferenceName)
            assertEquals(payload, recreated.get(key))

            recreated.remove(key)
            assertNull(recreated.get(key))
        } finally {
            context.deleteSharedPreferences(preferenceName)
        }
    }

    private class MemoryAccountStateStore : AccountStateStore {
        private val records = mutableMapOf<String, String>()

        override fun get(key: String): String? = records[key]

        override fun put(key: String, value: String) {
            records[key] = value
        }

        override fun remove(vararg keys: String) {
            keys.forEach(records::remove)
        }

        fun clear() = records.clear()
    }
}
