package dev.mohamed.openiptv.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountTransitionJournalTest {
    @Test
    fun replacementTokenCanNeverRestartPairedWithPreviousAccountSummary() {
        val store = MemoryStore().apply {
            put(ACCOUNT_SUMMARY_RECORD, "account-a-summary")
            put("tokens", "account-a-token")
        }

        stageAccountTokenTransition(
            store = store,
            activeSubject = "subject-a",
            durableSubject = "subject-a",
            interruptedSubject = null,
        )
        // Model a crash immediately after the new token commit and before bootstrap.
        store.put("tokens", "account-b-token")

        assertNull(store.get(ACCOUNT_SUMMARY_RECORD))
        assertEquals("account-b-token", store.get("tokens"))
        assertEquals(setOf("subject-a"), readPendingAccountCleanupSubjects(store))

        appendPendingAccountCleanupSubjects(store, listOf("subject-b"))
        removePendingAccountCleanupSubjects(store, listOf("subject-a", "subject-b"))
        assertTrue(readPendingAccountCleanupSubjects(store).isEmpty())
    }

    @Test
    fun adoptionCheckpointKeyIsCompactForMaximumProviderIdAndIdentityBound() {
        val firstNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val secondNamespace = "acct-fedcba9876543210fedcba9876543210fedcba9876543210"
        val key = adoptionCheckpointRecordKey(firstNamespace, Long.MAX_VALUE)

        assertTrue(key.matches(Regex("[a-z][a-z0-9_]{0,63}")))
        assertTrue(key.length <= 64)
        assertFalse(key.contains(Long.MAX_VALUE.toString()))
        assertFalse(key == adoptionCheckpointRecordKey(secondNamespace, Long.MAX_VALUE))
        assertFalse(key == adoptionCheckpointRecordKey(firstNamespace, Long.MAX_VALUE - 1L))
    }

    private class MemoryStore : AccountStateStore {
        private val values = linkedMapOf<String, String>()

        override fun put(key: String, value: String) {
            values[key] = value
        }

        override fun get(key: String): String? = values[key]

        override fun remove(vararg keys: String) {
            keys.forEach(values::remove)
        }
    }
}
