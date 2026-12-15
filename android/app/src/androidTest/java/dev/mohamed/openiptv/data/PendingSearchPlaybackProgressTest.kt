package dev.mohamed.openiptv.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PendingSearchPlaybackProgressTest {
    private lateinit var context: TempDatabaseContext
    private lateinit var database: IptvDatabase
    private lateinit var saved: MediaEntry

    @Before fun setUp() {
        context = TempDatabaseContext(InstrumentationRegistry.getInstrumentation().targetContext)
        database = IptvDatabase(context)
        val provider = database.saveProvider(ProviderProfile(name = "Pending search checkpoint",
            type = ProviderType.CATALOG_SERVER, serverUrl = "https://pending-search.invalid"))
        saved = MediaEntry("$provider:movie:saved", provider, "saved", ContentType.MOVIE,
            name = "Search checkpoint movie", year = 2026, streamUrl = "https://pending-search.invalid/saved.mp4",
            durationMs = 120_000L, metadata = mapOf("tmdb_id" to "910048"))
        database.replaceCatalog(provider, emptyList(), listOf(saved))
        assertNotNull(database.updateHistory(saved.id, 55_000L, 120_000L, false, playedAt = 1_000L))
    }

    @After fun tearDown() {
        database.close()
        context.deleteAll()
    }

    @Test fun newEditionReadsCompatibleCheckpointBeforeItsSnapshotCanBeWritten() {
        val incoming = saved.copy(id = "${saved.providerId}:movie:new", remoteId = "new")
        withWriterHeld {
            val selected = database.withCurrentRemoteMediaState(listOf(incoming)).single()
            assertEquals(0L, selected.resumePositionMs)
            val playable = database.withPendingSearchPlaybackState(selected, listOf(selected))
            assertEquals(55_000L, playable.resumePositionMs)
            assertEquals(1_000L, playable.lastPlayedAt)
            assertNull("Checkpoint projection must remain read-only", database.mediaById(incoming.id))
        }
    }

    @Test fun reusedMovieIdCannotCarryThePreviousWorkCheckpointIntoNewPlayback() {
        val reused = saved.copy(name = "An entirely different movie", year = 2025,
            metadata = mapOf("tmdb_id" to "910049"))
        withWriterHeld {
            val selected = database.withCurrentRemoteMediaState(listOf(reused)).single()
            assertEquals("The ordinary exact-id overlay exposes the regression", 55_000L, selected.resumePositionMs)
            val playable = database.withPendingSearchPlaybackState(selected, listOf(selected))
            assertEquals(0L, playable.resumePositionMs)
            assertNull(playable.lastPlayedAt)
            assertEquals("Read-only rejection must preserve the saved old work", 55_000L,
                database.mediaById(saved.id)?.resumePositionMs)
        }
    }

    @Test fun conflictingPendingEditionPreventsAnUnidentifiedTitleInheritingCheckpoint() {
        val unidentified = saved.copy(id = "${saved.providerId}:movie:unknown", remoteId = "unknown", metadata = emptyMap())
        val conflict = saved.copy(id = "${saved.providerId}:movie:conflict", remoteId = "conflict",
            metadata = mapOf("tmdb_id" to "910049"))
        withWriterHeld {
            val playable = database.withPendingSearchPlaybackState(unidentified, listOf(unidentified, conflict))
            assertEquals(0L, playable.resumePositionMs)
            assertNull(playable.lastPlayedAt)
        }
    }

    private fun withWriterHeld(read: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor()
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            executor.submit(read).get(5, TimeUnit.SECONDS)
            assertTrue("The read must finish before the held writer is released", db.inTransaction())
        } finally {
            db.endTransaction()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private class TempDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.filesDir, "pending-search-progress-${UUID.randomUUID()}").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY, errorHandler)
        override fun deleteDatabase(name: String): Boolean = getDatabasePath(name).delete()
        fun deleteAll() = root.deleteRecursively()
    }
}
