package dev.mohamed.openiptv.ui

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerTrackMenuSummaryTest {
    @Test
    fun selectedLanguageFollowsSelectionAndUnsupportedAlternativesDoNotCount() {
        val english = format("audio/aac", "en")
        val french = format("audio/aac", "fr")
        val oneSelectable = tracks(C.TRACK_TYPE_AUDIO, listOf(english, french), 0, setOf(0))
        val first = playerTrackMenuSummary(oneSelectable)
        assertFalse(oneSelectable.hasAlternateAudioTracks())
        assertEquals("English", first.audio)
        val alternate = tracks(C.TRACK_TYPE_AUDIO, listOf(english, french), 1)
        val changed = playerTrackMenuSummary(alternate)
        assertTrue(alternate.hasAlternateAudioTracks())
        assertEquals("French", changed.audio)
        assertFalse(first.audio.substringBefore(" · ") == changed.audio)
        assertEquals(playerTrackMenuSummary(tracks(C.TRACK_TYPE_AUDIO, listOf(french), 0)).audio.substringBefore(" · "), changed.audio)
    }

    @Test
    fun unknownLanguageAndUnobservedTracksNeverBecomeDefaultOrLoadingClaims() {
        val unlabeled = playerTrackMenuSummary(tracks(C.TRACK_TYPE_AUDIO, listOf(format("audio/aac", "und")), 0))
        assertEquals("1 track", unlabeled.audio)
        val unavailable = playerTrackMenuSummary(null)
        val empty = playerTrackMenuSummary(Tracks.EMPTY)
        assertEquals("Not available", unavailable.audio)
        assertEquals("None", empty.audio)
        assertEquals("None", empty.subtitles)
        assertFalse(empty.subtitles.startsWith("Off"))
        for (summary in listOf(unavailable, empty, unlabeled)) {
            assertFalse(summary.audio.contains("Default"))
            assertFalse(summary.audio.contains("Checking"))
            assertFalse(summary.subtitles.contains("Loading"))
        }
    }

    @Test
    fun explicitOffOverridesStaleEmbeddedSelectionButActiveOnlineSelectionWins() {
        val embedded = tracks(C.TRACK_TYPE_TEXT, listOf(format("text/vtt", "fr")), 0)
        val selected = playerTrackMenuSummary(embedded)
        assertFalse(selected.subtitles.contains("Off"))
        assertEquals("Off", playerTrackMenuSummary(embedded, textDisabled = true).subtitles)
        val online = playerTrackMenuSummary(embedded, textDisabled = true, onlineSubtitlesActive = true, onlineSubtitleLanguage = "en")
        assertEquals("English · Online", online.subtitles)
        val unlabeled = playerTrackMenuSummary(tracks(C.TRACK_TYPE_TEXT, listOf(format("text/vtt", "und")), 0))
        assertEquals("On", unlabeled.subtitles)
        assertFalse(online.subtitles.contains("Off"))
        assertFalse(online.subtitles.substringBefore(" · ") == selected.subtitles)
    }

    @Test
    fun onlineSearchRemainsAvailableWithoutInventingEmbeddedTracksOrSelectedLanguage() {
        val empty = playerTrackMenuSummary(Tracks.EMPTY, onlineSearchAvailable = true)
        assertEquals("Online search available", empty.subtitles)
        val disabled = playerTrackMenuSummary(Tracks.EMPTY, textDisabled = true, onlineSearchAvailable = true)
        assertTrue(disabled.subtitles.startsWith("Off · "))
        assertTrue(disabled.subtitles.endsWith("Online search available"))
        val unselected = tracks(C.TRACK_TYPE_TEXT, listOf(format("text/vtt", "en")), -1)
        assertTrue(unselected.hasSubtitleTracks())
        assertEquals("Off", playerTrackMenuSummary(unselected).subtitles)
    }

    @Test
    fun trackLabelsNameLanguagesAndTellLookalikeTracksApart() {
        val audioTracks = listOf(
            audioFormat("en", 6, "audio/ac3"),
            audioFormat("en", 2, "audio/mp4a-latm"),
            audioFormat("en", 2, "audio/mp4a-latm", roleFlags = C.ROLE_FLAG_COMMENTARY),
            audioFormat("und", 2, "audio/mp4a-latm"),
            audioFormat("ar", 2, "audio/mp4a-latm"),
            audioFormat("ar", 2, "audio/eac3"),
        )
        assertEquals(
            listOf(
                "English · 5.1",
                "English · Stereo",
                "English · Commentary · Stereo",
                "Audio 4 · Stereo",
                "Arabic · Stereo · AAC",
                "Arabic · Stereo · Dolby Digital Plus",
            ),
            trackPickerLabels(C.TRACK_TYPE_AUDIO, audioTracks),
        )
        val textTracks = listOf(
            format("application/x-subrip", "en"),
            format("application/pgs", "en"),
            Format.Builder().setSampleMimeType("text/vtt").setLanguage("en").setLabel("English (SDH)")
                .setRoleFlags(C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND).build(),
            Format.Builder().setSampleMimeType("text/vtt").setLanguage("en")
                .setSelectionFlags(C.SELECTION_FLAG_FORCED).build(),
            format("text/vtt", null),
            format("text/vtt", "fr"),
            format("text/vtt", "fr"),
        )
        assertEquals(
            listOf(
                "English · SRT",
                "English · PGS",
                "English (SDH)",
                "English · Forced",
                "Subtitles 5",
                "French · Subtitles 6",
                "French · Subtitles 7",
            ),
            trackPickerLabels(C.TRACK_TYPE_TEXT, textTracks),
        )
    }

    private fun format(mime: String, language: String?) = Format.Builder()
        .setSampleMimeType(mime).setLanguage(language).build()

    private fun audioFormat(language: String, channels: Int, mime: String, roleFlags: Int = 0) = Format.Builder()
        .setSampleMimeType(mime).setLanguage(language).setChannelCount(channels).setRoleFlags(roleFlags).build()

    private fun tracks(type: Int, formats: List<Format>, selected: Int, supported: Set<Int> = formats.indices.toSet()): Tracks {
        val group = TrackGroup("summary-$type", *formats.toTypedArray())
        return Tracks(listOf(Tracks.Group(group, false,
            IntArray(formats.size) { if (it in supported) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE },
            BooleanArray(formats.size) { it == selected },
        )))
    }
}
