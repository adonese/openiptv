package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.network.HttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressPersistenceTest {
    @Test
    fun accountAndLegacyProgressResponsesSharePoisonEventDisposition() {
        val accountMissing = AccountCatalogHttpException(404, retryable = false)
        val legacyInvalid = HttpException(422, "invalid progress")

        assertEquals(404, accountMissing.progressHttpStatus())
        assertTrue(accountMissing.isPermanentProgressRejection())
        assertEquals(422, legacyInvalid.progressHttpStatus())
        assertTrue(legacyInvalid.isPermanentProgressRejection())
        assertFalse(AccountCatalogHttpException(401, retryable = true).isPermanentProgressRejection())
        assertFalse(AccountCatalogHttpException(429, retryable = true).isPermanentProgressRejection())
        assertFalse(AccountCatalogHttpException(503, retryable = true).isPermanentProgressRejection())
    }
}
