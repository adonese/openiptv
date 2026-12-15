package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContainerTrack
import dev.mohamed.openiptv.domain.ContainerTrack.Kind
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_BURNED_IN
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_LANGUAGES
import dev.mohamed.openiptv.domain.METADATA_AUDIO_TRACKS
import dev.mohamed.openiptv.domain.METADATA_SUBTITLE_TRACKS
import dev.mohamed.openiptv.domain.METADATA_TRACKS_OBSERVED_AT
import dev.mohamed.openiptv.domain.MeasuredAudioTrack
import dev.mohamed.openiptv.domain.MeasuredSubtitleTrack
import dev.mohamed.openiptv.domain.MeasuredTracks
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.audioTracks
import dev.mohamed.openiptv.domain.audioTracksJson
import dev.mohamed.openiptv.domain.catalogMeasuredTracks
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import dev.mohamed.openiptv.domain.hasCurrentMeasuredTracks
import dev.mohamed.openiptv.domain.measuredTracks
import dev.mohamed.openiptv.domain.normalizedTrackLanguage
import dev.mohamed.openiptv.domain.subtitleTracks
import dev.mohamed.openiptv.domain.subtitleTracksJson
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Task 1b: a copy's measured picture width, subtitle tracks and audio tracks on its versions row. */
class MovieVersionTracksTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 1_800_000_000_000L
    private val copy = MediaEntry("7:movie:nf", 7L, "nf", ContentType.MOVIE, name = "NF - Back to the Future (1985)")

    /** "NF - Back to the Future": 34 SubRip tracks, Arabic flagged default, Greek just before English. */
    private val backToTheFuture = listOf(ContainerTrack(Kind.VIDEO, width = 1920, height = 800),
        ContainerTrack(Kind.AUDIO, language = "en", default = true)) +
        listOf("ar", "bg", "hbs-bos", "cs", "hbs-srp", "da", "hbs-hrv", "de", "el", "en", "es", "et", "eu", "fa",
            "fi", "fr", "he", "hu", "ms-ind", "it", "ja", "ko", "mk", "ms", "nl", "no", "pt", "pl", "pt", "ro", "ru",
            "sl", "tr", "zh").mapIndexed { index, language -> ContainerTrack(Kind.TEXT, language, default = index == 0) }

    @Test
    fun aHeaderReadKeepsTheWidestPictureAndEveryAudioAndTextTrack() {
        val measured = backToTheFuture.measuredTracks()
        assertEquals(1920, measured.width)
        assertEquals(800, measured.height)
        assertEquals(listOf(MeasuredAudioTrack("en", default = true)), measured.audio)
        assertEquals(34, measured.subtitles!!.size)
        assertEquals(MeasuredSubtitleTrack("ar", default = true), measured.subtitles!!.first())
        assertEquals("el", measured.subtitles!![8].language)
        // A container that lists none was measured to hold none: the lists are empty, not unknown.
        val bare = listOf(ContainerTrack(Kind.VIDEO, width = 1280, height = 720), ContainerTrack(Kind.OTHER)).measuredTracks()
        assertEquals(emptyList<MeasuredSubtitleTrack>(), bare.subtitles)
        assertEquals(emptyList<MeasuredAudioTrack>(), bare.audio)
        assertNull(listOf(ContainerTrack(Kind.AUDIO, "en")).measuredTracks().width)
        // Renditions: the widest picture is the copy's quality.
        assertEquals(3840, listOf(ContainerTrack(Kind.VIDEO, width = 1920, height = 1080),
            ContainerTrack(Kind.VIDEO, width = 3840, height = 1600)).measuredTracks().width)
        // Bounded like the catalog's lists.
        assertEquals(64, List(80) { ContainerTrack(Kind.TEXT, "en") }.measuredTracks().subtitles!!.size)
    }

    @Test
    fun languagesFollowTheCatalogsRule() {
        assertEquals("en", normalizedTrackLanguage(" EN "))
        assertEquals("pt-br", normalizedTrackLanguage("pt_BR"))
        assertEquals("", normalizedTrackLanguage("und"))
        assertEquals("", normalizedTrackLanguage(null))
        assertEquals("", normalizedTrackLanguage("English (SDH)"))
        assertEquals("", normalizedTrackLanguage("x".repeat(36)))
    }

    @Test
    fun theWireFormatHasOnlyTheCatalogsKeysAndOmitsUnknownLanguages() {
        val audio = listOf(MeasuredAudioTrack("en", true), MeasuredAudioTrack("", false)).audioTracksJson()
        assertEquals(setOf("language", "default"), audio.getJSONObject(0).keyNames())
        assertEquals("en", audio.getJSONObject(0).getString("language"))
        assertTrue(audio.getJSONObject(0).getBoolean("default"))
        // No "und": an unknown language is left out, and audio never carries "forced".
        assertEquals(setOf("default"), audio.getJSONObject(1).keyNames())
        val subtitles = listOf(MeasuredSubtitleTrack("ar", default = true, forced = false)).subtitleTracksJson()
        assertEquals(setOf("language", "default", "forced"), subtitles.getJSONObject(0).keyNames())
        assertFalse(subtitles.getJSONObject(0).getBoolean("forced"))
        assertEquals(listOf(MeasuredAudioTrack("en", true), MeasuredAudioTrack("", false)), audio.audioTracks())
        assertEquals(listOf(MeasuredSubtitleTrack("ar", true, false)), subtitles.subtitleTracks())
    }

    @Test
    fun theCatalogsListsAreReadFromTheCopyAndExpireAfterThirtyDays() {
        val measured = copy.copy(observedVideoWidth = 3840, observedVideoHeight = 1600, metadata = mapOf(
            METADATA_AUDIO_TRACKS to JSONArray("""[{"language":"en","default":true}]""").toString(),
            METADATA_SUBTITLE_TRACKS to "[]",
            METADATA_TRACKS_OBSERVED_AT to (now - 10 * day).toString(),
        ))
        assertEquals(MeasuredTracks(3840, 1600, listOf(MeasuredAudioTrack("en", true)), emptyList()),
            measured.catalogMeasuredTracks())
        assertNull(copy.catalogMeasuredTracks())
        assertTrue(measured.hasCurrentMeasuredTracks(now))
        assertFalse(measured.hasCurrentMeasuredTracks(now + 21 * day))
        assertFalse(copy.hasCurrentMeasuredTracks(now))
    }

    @Test
    fun copiesAreReadOncePerSessionAndOnlyWhenTheCatalogHasNoCurrentTracks() {
        assertTrue(shouldReadVersionHeader(copy, emptyMap(), emptySet(), now))
        assertFalse(shouldReadVersionHeader(copy, mapOf(copy.id to MeasuredTracks()), emptySet(), now))
        assertFalse(shouldReadVersionHeader(copy, emptyMap(), setOf(copy.id), now))
        assertFalse(shouldReadVersionHeader(copy.copy(type = ContentType.SERIES), emptyMap(), emptySet(), now))
        val recent = copy.copy(metadata = mapOf(METADATA_SUBTITLE_TRACKS to "[]",
            METADATA_TRACKS_OBSERVED_AT to (now - 29 * day).toString()))
        assertFalse(shouldReadVersionHeader(recent, emptyMap(), emptySet(), now))
        val stale = recent.copy(metadata = recent.metadata + (METADATA_TRACKS_OBSERVED_AT to (now - 31 * day).toString()))
        assertTrue(shouldReadVersionHeader(stale, emptyMap(), emptySet(), now))
    }

    @Test
    fun theMeasuredWidthNamesThePictureClassEvenForWideFilms() {
        assertEquals("4K", measuredQualityClass(3840))
        assertEquals("4K", measuredQualityClass(3800))
        assertEquals("1080p", measuredQualityClass(1920))
        assertEquals("1080p", measuredQualityClass(1900))
        assertEquals("720p", measuredQualityClass(1280))
        assertEquals("720p", measuredQualityClass(1270))
        assertEquals("SD", measuredQualityClass(720))
        // 3840 × 1600 is a wide 4K film, never "1440p" from its height.
        assertEquals("4K", copy.movieVersionFacts(MeasuredTracks(width = 3840, height = 1600)).quality)
        // A playback observation the catalog kept counts as measured too.
        assertEquals("1080p", copy.copy(observedVideoWidth = 1920, observedVideoHeight = 800).movieVersionFacts().quality)
        // Without a measurement the provider's declared width gives the same short class.
        assertEquals("1080p", copy.copy(metadata = declaredMediaTechnicalMetadata(width = 1920, height = 1080, source = "XTREAM_VOD_INFO"))
            .movieVersionFacts().quality)
    }

    @Test
    fun subtitleAndAudioLinesLeadWithTheViewersLanguage() {
        val measured = backToTheFuture.measuredTracks()
        // 33 distinct languages: English (the setting), Arabic (the default), then 31 more.
        assertEquals("Subtitles EN, AR +31", subtitleTracksLabel(measured.subtitles!!, "en"))
        assertEquals("Subtitles AR, BG +31", subtitleTracksLabel(measured.subtitles!!, ""))
        assertEquals("No subtitle tracks", subtitleTracksLabel(emptyList(), "en"))
        assertEquals("Subtitles", subtitleTracksLabel(listOf(MeasuredSubtitleTrack()), "en"))
        assertEquals("Subtitles EN", subtitleTracksLabel(listOf(MeasuredSubtitleTrack("en"), MeasuredSubtitleTrack("en")), "en"))
        assertEquals("Audio EN, DE", audioTracksLabel(listOf(MeasuredAudioTrack("de"), MeasuredAudioTrack("en", true)), "en"))
        assertEquals("Audio EN, DE, FR +1", audioTracksLabel(listOf("en", "de", "fr", "it").map { MeasuredAudioTrack(it) }, ""))
        assertNull(audioTracksLabel(listOf(MeasuredAudioTrack()), "en"))
        assertEquals("BOS", displayTrackLanguage("hbs-bos"))
        assertEquals("PT", displayTrackLanguage("pt-br"))
        assertEquals("", displayTrackLanguage("und"))
    }

    @Test
    fun aRowShowsMeasuredTracksBesideBurnedInText() {
        val greek = copy.copy(name = "GR - Back to the Future (1985)",
            metadata = mapOf(MEDIA_SUBTITLE_BURNED_IN to "LIKELY", MEDIA_SUBTITLE_LANGUAGES to "el"))
        val facts = greek.movieVersionFacts(MeasuredTracks(1920, 800, listOf(MeasuredAudioTrack("en", true)), emptyList()), "en")
        assertEquals("1080p", facts.quality)
        assertEquals("Likely Greek subtitles burned in", facts.subtitles)
        assertTrue(facts.burnedIn)
        assertEquals("No subtitle tracks", facts.subtitleTracks)
        assertEquals("Audio EN", facts.audio)
        // One grey line of facts; the burned-in warning keeps its own line.
        assertEquals("1080p · No subtitle tracks · Audio EN", facts.details)
        val clean = copy.movieVersionFacts(MeasuredTracks(3840, 1600, listOf(MeasuredAudioTrack("en", true)),
            listOf(MeasuredSubtitleTrack("ar", default = true), MeasuredSubtitleTrack("en"))), "en")
        assertEquals("4K · Subtitles EN, AR · Audio EN", clean.details)
        assertNull(copy.movieVersionFacts().details)
        // Facts this session read win over the catalog's.
        val catalog = copy.copy(metadata = mapOf(METADATA_SUBTITLE_TRACKS to "[]",
            METADATA_TRACKS_OBSERVED_AT to now.toString()))
        assertEquals("No subtitle tracks", catalog.movieVersionFacts().subtitleTracks)
        assertEquals("Subtitles EN", catalog.movieVersionFacts(MeasuredTracks(subtitles = listOf(MeasuredSubtitleTrack("en")))).subtitleTracks)
        // Nothing measured: no track lines at all.
        assertNull(copy.movieVersionFacts().subtitleTracks)
        assertNull(copy.movieVersionFacts().audio)
    }
}

private fun org.json.JSONObject.keyNames(): Set<String> = keys().asSequence().toSet()
