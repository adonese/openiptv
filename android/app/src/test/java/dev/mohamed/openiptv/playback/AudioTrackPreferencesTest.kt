package dev.mohamed.openiptv.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioTrackPreferencesTest {
    @Test
    fun englishIsTheDefaultAudioLanguage() {
        assertEquals("en", DEFAULT_AUDIO_LANGUAGE)
    }

    @Test
    fun episodesUseTheirSeriesPreference() {
        assertEquals(
            "series:wire",
            audioPreferenceMediaId(
                mediaId = "episode:one",
                parentSeriesMediaId = "series:wire",
            ),
        )
    }

    @Test
    fun standaloneMediaKeepsItsOwnPreference() {
        assertEquals("movie:one", audioPreferenceMediaId("movie:one", null))
    }

    @Test
    fun trackMetadataIsNormalizedForTheNextEpisode() {
        assertEquals(
            AudioTrackPreference(
                trackId = "english-main",
                language = "en-us",
                label = "English",
                mimeType = "audio/eac3",
                roleFlags = 4,
                channelCount = 6,
                ordinal = 1,
            ),
            AudioTrackPreference(
                trackId = " english-main ",
                language = " EN_US ",
                label = " English ",
                mimeType = " AUDIO/EAC3 ",
                roleFlags = 4,
                channelCount = 6,
                ordinal = 1,
            ).normalized(),
        )
    }

    @Test
    fun semanticChoiceSurvivesTrackReordering() {
        val selected = AudioTrackPreference(language = "ar", label = "Arabic", ordinal = 1)
        val nextEpisode = listOf(
            AudioTrackPreference(language = "ar", label = "Arabic", ordinal = 0),
            AudioTrackPreference(language = "en", label = "English", ordinal = 1),
        )

        assertEquals(0, bestAudioTrackIndex(selected, nextEpisode))
    }

    @Test
    fun channelCountDistinguishesTracksWithTheSameLanguage() {
        val selected = AudioTrackPreference(language = "en", channelCount = 6, ordinal = 1)
        val nextEpisode = listOf(
            AudioTrackPreference(language = "en", channelCount = 2, ordinal = 0),
            AudioTrackPreference(language = "en", channelCount = 6, ordinal = 1),
        )

        assertEquals(1, bestAudioTrackIndex(selected, nextEpisode))
    }

    @Test
    fun unnamedTracksFallBackToTheirListPosition() {
        val selected = AudioTrackPreference(ordinal = 1)
        val nextEpisode = listOf(
            AudioTrackPreference(mimeType = "audio/aac", ordinal = 0),
            AudioTrackPreference(mimeType = "audio/aac", ordinal = 1),
        )

        assertEquals(1, bestAudioTrackIndex(selected, nextEpisode))
    }

    @Test
    fun missingOverrideFallsBackToDefaultLanguageSelection() {
        val selected = AudioTrackPreference(language = "ar", ordinal = 1)
        val nextEpisode = listOf(
            AudioTrackPreference(language = "en", ordinal = 0),
            AudioTrackPreference(language = "fr", ordinal = 1),
        )

        assertNull(bestAudioTrackIndex(selected, nextEpisode))
    }

    @Test
    fun reusedTrackIdCannotOverrideAConflictingLanguage() {
        val selected = AudioTrackPreference(trackId = "audio-1", language = "ar", ordinal = 0)
        val nextEpisode = listOf(
            AudioTrackPreference(trackId = "audio-1", language = "fr", ordinal = 0),
            AudioTrackPreference(trackId = "audio-2", language = "en", ordinal = 1),
        )

        assertNull(bestAudioTrackIndex(selected, nextEpisode))
    }

    @Test
    fun commonRoleFlagCannotOverrideAConflictingLanguage() {
        val selected = AudioTrackPreference(language = "ar", roleFlags = 1, ordinal = 1)
        val nextEpisode = listOf(
            AudioTrackPreference(language = "en", roleFlags = 1, ordinal = 0),
            AudioTrackPreference(language = "fr", roleFlags = 1, ordinal = 1),
        )

        assertNull(bestAudioTrackIndex(selected, nextEpisode))
    }
}
