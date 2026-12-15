package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.SubtitleLanguage
import dev.mohamed.openiptv.playback.CapturedSubtitleTrack
import dev.mohamed.openiptv.subtitle.ParsedMedia3Subtitle
import dev.mohamed.openiptv.subtitle.SubtitleDownloadArtifact
import dev.mohamed.openiptv.subtitle.SubtitleFormat
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubtitleTranslationOfferTest {
    private val english = SubtitleDownloadArtifact(
        resultId = "2640373:2714667", fileId = 2714667L, language = "en", label = "en · Ozark.S01E03",
        format = SubtitleFormat.SRT, localFile = File("opensubtitles-2714667.srt"), text = "",
    )

    private fun state(
        artifact: SubtitleDownloadArtifact? = english,
        available: Boolean = true,
        translation: SubtitleTranslationUiState? = null,
    ) = OnlineSubtitleUiState(
        mediaId = "1:episode:89846",
        activeResultId = artifact?.resultId,
        activeArtifact = artifact,
        parsedSubtitle = artifact?.let { ParsedMedia3Subtitle(it.format, emptyList()) },
        translationAvailable = available,
        translation = translation,
    )

    @Test
    fun offersThePreferredLanguageForAnAppliedFileInAnotherLanguage() {
        assertEquals(SubtitleLanguage.ARABIC, state().translationOffer(SubtitleLanguage.ARABIC))
    }

    @Test
    fun hidesTheOfferWhenItCannotOrNeedNotTranslate() {
        assertNull(state().translationOffer(SubtitleLanguage.ENGLISH))
        assertNull(state(english.copy(language = "en-US")).translationOffer(SubtitleLanguage.ENGLISH))
        assertNull(state().translationOffer(SubtitleLanguage.ALL))
        assertNull(state(available = false).translationOffer(SubtitleLanguage.ARABIC))
        assertNull(state(artifact = null).translationOffer(SubtitleLanguage.ARABIC))
        assertNull(state(english.copy(format = SubtitleFormat.WEBVTT)).translationOffer(SubtitleLanguage.ARABIC))
        assertNull(state(english.copy(language = "")).translationOffer(SubtitleLanguage.ARABIC))
        // A finished Arabic translation is the applied file, so there is nothing left to offer.
        assertNull(
            state(english.copy(resultId = "translation:0123456789abcdef0123456789abcdef", language = "ar"))
                .translationOffer(SubtitleLanguage.ARABIC),
        )
    }

    @Test
    fun offersEveryPlayerLanguageExceptTheSubtitlesOwn() {
        val languages = listOf(SubtitleLanguage.ARABIC, SubtitleLanguage.ENGLISH, SubtitleLanguage.PERSIAN)
        val spanish = english.copy(language = "es")
        assertEquals(languages, state(spanish).translationTargets(languages))
        assertEquals(listOf(SubtitleLanguage.ARABIC, SubtitleLanguage.PERSIAN), state().translationTargets(languages))
        assertEquals(listOf(SubtitleLanguage.ENGLISH), state(english.copy(language = "ar")).translationTargets(languages - SubtitleLanguage.PERSIAN))
        // A finished translation is never translated again, into any language.
        assertEquals(
            emptyList<SubtitleLanguage>(),
            state(english.copy(resultId = "translation:0123456789abcdef0123456789abcdef", language = "ar"))
                .translationTargets(languages),
        )
    }

    @Test
    fun offersEveryPlayerLanguageForABuiltInTextTrack() {
        val track = CapturedSubtitleTrack("3", "en", "English", "application/x-quicktime-tx3g")
        val idle = OnlineSubtitleUiState(mediaId = "1:episode:89848", translationAvailable = true)
        val languages = listOf(SubtitleLanguage.ARABIC, SubtitleLanguage.ENGLISH)
        assertEquals(listOf(SubtitleLanguage.ARABIC), idle.embeddedTranslationTargets(languages, track))
        assertEquals(languages, idle.embeddedTranslationTargets(languages, track.copy(language = "es")))
        assertEquals(emptyList<SubtitleLanguage>(), idle.embeddedTranslationTargets(languages, track.copy(codecs = "application/pgs")))
    }

    @Test
    fun aRunningTranslationHoldsTheOtherLanguagesButtons() {
        val running = SubtitleTranslationUiState(SubtitleLanguage.ARABIC, sourceResultId = english.resultId)
        assertEquals(running to false, state(translation = running).translateActionState(SubtitleLanguage.ARABIC))
        assertEquals(null to true, state(translation = running).translateActionState(SubtitleLanguage.PERSIAN))
        assertEquals(null to false, state().translateActionState(SubtitleLanguage.ARABIC))
    }

    @Test
    fun progressBelongsOnlyToTheSubtitleThatIsBeingTranslated() {
        val running = SubtitleTranslationUiState(SubtitleLanguage.ARABIC, sourceResultId = english.resultId)
        assertEquals(running, state(translation = running).currentTranslation())
        assertNull(state(translation = running.copy(sourceResultId = "other")).currentTranslation())
    }

    @Test
    fun actionLabelFollowsTheTranslation() {
        val target = SubtitleLanguage.ARABIC
        val running = SubtitleTranslationUiState(target, sourceResultId = "a")
        assertEquals("Translate to Arabic", subtitleTranslationActionLabel(target, null))
        assertEquals("Translating to Arabic…", subtitleTranslationActionLabel(target, running))
        assertEquals(
            "Translating to Arabic… 3 of 15",
            subtitleTranslationActionLabel(target, running.copy(translatedBatches = 3, totalBatches = 15)),
        )
        assertEquals(
            "Try again: translate to Arabic",
            subtitleTranslationActionLabel(target, running.copy(running = false, error = "Translation didn't work.")),
        )
    }
}
