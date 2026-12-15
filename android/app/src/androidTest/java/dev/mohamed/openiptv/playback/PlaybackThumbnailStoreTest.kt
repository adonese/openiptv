package dev.mohamed.openiptv.playback

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.PersonalizationBoundary
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import java.io.File
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaybackThumbnailStoreTest {
    @Test fun retainsGoodFrameAcrossReopenAndRejectsBadFramesAndWrongIdentities() = runBlocking(Dispatchers.IO) {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "thumbnail-test-${System.nanoTime()}")
        var boundary = PersonalizationBoundary("account-a", 1)
        val initial = boundary
        val source = PlaybackProgressSourceSnapshot("e1", 1, "s1", ContentType.EPISODE, "Exact show", 2020, emptyMap(), 1, 1)
        val frame = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        Canvas(frame).apply { drawColor(Color.GREEN); drawRect(0f, 0f, 320f, 720f, Paint().apply { color = Color.BLUE }) }
        val blank = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        try {
            val store = PlaybackThumbnailStore(root, { boundary }, maxEntries = 2)
            assertTrue(store.save(boundary, source, 42_000, frame))
            val original = store.find(boundary, source)
            assertNotNull(original)
            assertFalse(store.save(boundary, source, 43_000, blank))
            assertEquals(original, store.find(boundary, source))
            assertEquals(original, PlaybackThumbnailStore(root, { boundary }).find(boundary, source))
            assertNull(store.find(boundary, source.copy(canonicalTitle = "Different show")))
            assertNull(store.find(boundary, source.copy(episodeNumber = 2)))
            assertNull(store.find(boundary, source.copy(providerId = 2)))
            boundary = PersonalizationBoundary("account-b", 2)
            assertNull(store.find(boundary, source))
            assertFalse(store.save(initial, source, 50_000, frame))
            boundary = initial.copy(epoch = 3)
            assertEquals(original, store.find(boundary, source))
            assertFalse(store.save(initial, source, 50_000, frame))
            assertTrue(store.save(boundary, source, 55_000, frame))
            val replacement = store.find(boundary, source)
            assertNotEquals(original, replacement)
            assertFalse(File(URI(original!!)).exists())
            assertTrue(store.save(boundary, source.copy(mediaId = "e2", episodeNumber = 2), 10_000, frame))
            assertTrue(store.save(boundary, source.copy(mediaId = "e3", episodeNumber = 3), 10_000, frame))
            assertEquals(2, root.listFiles()!!.count { it.extension == "jpg" })
        } finally { frame.recycle(); blank.recycle(); root.deleteRecursively() }
    }
}
