package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.ui.AppRoute
import dev.mohamed.openiptv.ui.timingLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PlaybackTimingTest {
    @Test
    fun markersAreOffAndLazyWithoutTheDeviceLogProperty() {
        assertFalse(PlaybackTiming.enabled())
        var evaluated = false
        PlaybackTiming.mark {
            evaluated = true
            "unused"
        }
        assertFalse(evaluated)
    }

    @Test
    fun routeLabelsNeverIncludeMediaOrProviderIdentifiers() {
        assertEquals("Details", AppRoute.Details("provider-7:movie:secret-42").timingLabel())
        assertEquals("SearchEditions", AppRoute.SearchEditions("provider-7:movie:secret-42").timingLabel())
        assertEquals("ProviderEditor", AppRoute.ProviderEditor(7L).timingLabel())
        assertEquals("Library-MOVIE", AppRoute.Library(ContentType.MOVIE).timingLabel())
        assertEquals("Home", AppRoute.Home.timingLabel())
        assertEquals("Player", AppRoute.Player.timingLabel())
    }
}
