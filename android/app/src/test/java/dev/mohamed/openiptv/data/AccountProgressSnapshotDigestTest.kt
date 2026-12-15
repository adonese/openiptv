package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.provider.AccountProgressPage
import dev.mohamed.openiptv.provider.RemoteWatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AccountProgressSnapshotDigestTest {
    private fun item(id: String, positionMs: Long = 60_000L, eventId: String = "e-$id") = RemoteWatchProgress(
        serverMediaId = "9:movie:$id",
        progress = WatchProgress(mediaId = "1:movie:$id", positionMs = positionMs, durationMs = 600_000L,
            completed = false, playedAt = 1_794_000_000_000L, eventId = eventId),
    )

    private val pages = listOf(
        AccountProgressPage(listOf(item("a"), item("b")), nextCursor = "c1"),
        AccountProgressPage(listOf(item("c")), nextCursor = ""),
    )

    @Test
    fun theSameSnapshotOnTheSameBasisDigestsEqually() {
        assertEquals(
            accountProgressSnapshotDigest("24:7:1794:1:main:viewer-a:1", pages),
            accountProgressSnapshotDigest("24:7:1794:1:main:viewer-a:1", pages.map { it.copy() }),
        )
    }

    @Test
    fun anyChangeToTheItemsOrTheLocalBasisNeedsAFullImport() {
        val base = accountProgressSnapshotDigest("basis", pages)
        val moved = listOf(pages[0].copy(items = listOf(item("a", positionMs = 61_000L), item("b"))), pages[1])
        assertNotEquals(base, accountProgressSnapshotDigest("basis", moved))
        assertNotEquals(base, accountProgressSnapshotDigest("basis", listOf(pages[0])))
        assertNotEquals(base, accountProgressSnapshotDigest("basis-after-catalog-sync", pages))
        // Page boundaries are cursors, not content: the same items split differently are the same snapshot.
        val resplit = listOf(AccountProgressPage(pages.flatMap { it.items }, nextCursor = ""))
        assertEquals(base, accountProgressSnapshotDigest("basis", resplit))
    }

    @Test
    fun aStoredImportCountsOnlyForTheSameDigestWithinADay() {
        val now = 1_794_100_000_000L
        assertEquals(true, accountProgressImportCurrent("abc@${now - 60_000L}", "abc", now))
        assertEquals(false, accountProgressImportCurrent("abc@${now - ACCOUNT_PROGRESS_FULL_IMPORT_MAX_AGE_MS}", "abc", now))
        assertEquals(false, accountProgressImportCurrent("abc@${now - 60_000L}", "abd", now))
        assertEquals(false, accountProgressImportCurrent("abc", "abc", now))
        assertEquals(false, accountProgressImportCurrent(null, "abc", now))
        assertEquals(false, accountProgressImportCurrent("abc@${now + 60_000L}", "abc", now))
    }
}
