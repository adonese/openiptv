package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvSearchKeyboardTest {
    @Test
    fun typingAppendsLowercaseLettersAndNeverLeadsOrRepeatsASpace() {
        assertEquals("t", tvSearchTyped("", "T"))
        assertEquals("the", tvSearchTyped("th", "e"))
        assertEquals("", tvSearchTyped("", " "))
        assertEquals("the ", tvSearchTyped("the", " "))
        assertEquals("the ", tvSearchTyped("the ", " "))
        assertEquals("the e", tvSearchTyped("the ", "e"))
        assertEquals("مسلسل", tvSearchTyped("مسلس", "ل"))
    }

    @Test
    fun typingStopsAtTheQueryLimit() {
        val full = "a".repeat(TV_SEARCH_MAX_QUERY_LENGTH)
        assertEquals(full, tvSearchTyped(full, "b"))
    }

    @Test
    fun eraseRemovesOneCharacterIncludingASurrogatePair() {
        assertEquals("th", tvSearchErased("the"))
        assertEquals("", tvSearchErased(""))
        assertEquals("a", tvSearchErased("a🎬"))
    }

    @Test
    fun hardwareKeysTypeLettersAndFireTvMediaKeysEditTheQuery() {
        assertEquals(TvSearchKeyInput.Type("x"), tvSearchHardwareInput(KeyEvent.KEYCODE_X, 'x'.code))
        assertEquals(TvSearchKeyInput.Type("7"), tvSearchHardwareInput(KeyEvent.KEYCODE_7, '7'.code))
        assertEquals(TvSearchKeyInput.Type("ب"), tvSearchHardwareInput(KeyEvent.KEYCODE_UNKNOWN, 'ب'.code))
        assertEquals(TvSearchKeyInput.Erase, tvSearchHardwareInput(KeyEvent.KEYCODE_DEL, 0))
        assertEquals(TvSearchKeyInput.Erase, tvSearchHardwareInput(KeyEvent.KEYCODE_MEDIA_REWIND, 0))
        assertEquals(TvSearchKeyInput.Type(" "), tvSearchHardwareInput(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, 0))
        assertEquals(TvSearchKeyInput.Type(" "), tvSearchHardwareInput(KeyEvent.KEYCODE_SPACE, ' '.code))
        // Navigation, activation and Back keep their usual meaning.
        listOf(
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        ).forEach { keyCode -> assertNull(tvSearchHardwareInput(keyCode, 0)) }
        assertNull(tvSearchHardwareInput(KeyEvent.KEYCODE_ENTER, '\n'.code))
    }

    @Test
    fun bothKeyboardLayoutsFillTheGridExactly() {
        TvSearchKeyboardLayout.entries.forEach { layout ->
            assertEquals(36, layout.keys.size)
            assertEquals(layout.keys.size, layout.keys.distinct().size)
            assertTrue(layout.keys.all { it.length == 1 })
        }
        assertEquals("a", TvSearchKeyboardLayout.Latin.keys.first())
        assertEquals("ا", TvSearchKeyboardLayout.Arabic.keys.first())
    }

    @Test
    fun cardCaptionNamesYearAndVersionsOrWhatAChannelShowsNow() {
        val film = MediaEntry("1:film", 1L, "film", ContentType.MOVIE, name = "A Film")
        val filmItem = tvBrowseMediaItem("search:all", "shelf", film, emptyList())
        assertEquals("2015 · 3 versions", tvSearchCardCaption(filmItem, editionCount = 3, year = "2015"))
        assertEquals("2015", tvSearchCardCaption(filmItem, editionCount = 1, year = "2015"))
        assertEquals("", tvSearchCardCaption(filmItem, editionCount = 1, year = null))

        val channel = MediaEntry("1:news", 1L, "news", ContentType.LIVE, name = "News")
        val channelItem = tvBrowseMediaItem("search:all", "shelf", channel, emptyList()).copy(metadata = "Now · Headlines")
        assertEquals("Now · Headlines", tvSearchCardCaption(channelItem, editionCount = 1, year = "2015"))
    }

    @Test
    fun cardCaptionSaysTimeLeftOnceATitleHasReallyBeenStarted() {
        val film = MediaEntry("1:film", 1L, "film", ContentType.MOVIE, name = "A Film", durationMs = 100 * 60_000L)
        fun caption(watchedMs: Long) = tvSearchCardCaption(
            tvBrowseMediaItem("search:all", "shelf", film.copy(resumePositionMs = watchedMs), emptyList()),
            editionCount = 1,
            year = "2015",
        )
        assertEquals("2015 · 35 min left", caption(65 * 60_000L))
        // A minute's sampling is not worth a reminder.
        assertEquals("2015", caption(60_000L))
    }
}
