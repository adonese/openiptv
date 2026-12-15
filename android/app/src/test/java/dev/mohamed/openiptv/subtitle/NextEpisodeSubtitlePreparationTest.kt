package dev.mohamed.openiptv.subtitle

import java.io.File
import java.util.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class NextEpisodeSubtitlePreparationTest {
    private val series = SubtitlePreference(
        namespace = "account-a", mediaId = "series:ozark", kind = SubtitlePreferenceKind.EMBEDDED,
        track = SubtitleTrackDescriptor(language = "ar"), changedAt = 10L, eventId = "arabic-choice",
    )
    private val nativePolicy = SeriesOnlineSubtitlePolicy(series.eventId, "ar", false)
    private val translatedPolicy = nativePolicy.copy(translated = true)

    // Ozark S01E03 as the provider lists it (EN and NF copies): 59:22.
    private val runtime = minutes(59, 22)
    private val identity = SubtitleMediaIdentity(
        "Ozark", seasonNumber = 1, episodeNumber = 3, type = SubtitleMediaType.EPISODE, imdbId = "tt5071412", runtimeMs = runtime,
    )
    private val translatedRequest = AutomaticEpisodeSubtitleRequest("episode:3", identity, series, translatedPolicy)
    private val nativeRequest = translatedRequest.copy(policy = nativePolicy)
    private val translatePlan = NextEpisodeSubtitlePlan("en", "ar", acceptProviderFile = false)
    private val nativePlan = translatePlan.copy(acceptProviderFile = true)
    private val english = SubtitleSearchResult(
        id = "2640373:2714667", fileId = 2_714_667L, fileName = "Ozark.S01E03.WEBRip.x264-RARBG.srt", language = "en",
        releaseName = "Ozark.S01E03.WEBRip.x264-RARBG", parentTitle = "Ozark", seasonNumber = 1, episodeNumber = 3,
        featureType = SubtitleMediaType.EPISODE, downloadCount = 40_000L,
    )
    private val arabic = english.copy(id = "arabic", fileId = 3_000_003L, language = "ar", releaseName = "Ozark.S01E03.WEB", fileName = "")

    // English S01E03 ends at 58:08; the only Arabic "S01E03" file is S01E02's and ends at 53:37.
    private val englishText = episodeSrt(seed = 3, cues = 844, lastEndMs = minutes(58, 8))
    private val matchingArabicText = episodeSrt(seed = 3, cues = 844, lastEndMs = minutes(58, 8), shiftMs = 800L, mergeEvery = 4)
    private val episodeTwoArabicText = episodeSrt(seed = 2, cues = 790, lastEndMs = minutes(53, 37))

    // Gating -------------------------------------------------------------------------------------

    @Test fun anArabicChoiceOnACleanEnglishCopyIsPrepared() {
        for (copy in listOf("Ozark (2017) (US)", "EN - Ozark (US)", "NF - Ozark (2017) (US)", "4K-NF - Ozark (2017)", "")) {
            assertEquals(copy, prepare(translatePlan), nextEpisodeSubtitleDecision(translatedRequest, listOf(copy), audioLanguage = "eng"))
            assertEquals(copy, prepare(nativePlan), nextEpisodeSubtitleDecision(nativeRequest, listOf(copy), audioLanguage = "eng"))
        }
        // A stream that does not name its audio language is not a reason to stop.
        for (audio in listOf(null, "", "und")) {
            assertEquals(prepare(translatePlan), nextEpisodeSubtitleDecision(translatedRequest, listOf("Ozark"), audio))
        }
    }

    @Test fun nothingIsPreparedInTheLanguageTheEpisodeAlreadySpeaksOrShows() {
        for (audio in listOf("ar", "ara", "ar-EG")) {
            assertSkip("audio_in_target_language", nextEpisodeSubtitleDecision(nativeRequest, listOf("Ozark"), audio))
        }
        for (copy in listOf("AR-SUBS - Ozark (2017) (US)", "4K-AR - Ozark (2017) (US)", "AR-DE - Ozark (2017) (US)", "AR - Ozark")) {
            assertSkip("copy_carries_target_language", nextEpisodeSubtitleDecision(translatedRequest, listOf(copy), "en"))
        }
        // The episode's own provider name counts as well as the series'.
        assertSkip(
            "copy_carries_target_language",
            nextEpisodeSubtitleDecision(nativeRequest, listOf("Ozark (2017)", "AR-SUBS - Ozark S01E03"), "en"),
        )
        // English subtitles on an English series need no preparation; the usual carry-over serves them.
        val english = nativeRequest.copy(policy = nativePolicy.copy(language = "en"))
        assertSkip("target_is_source_language", nextEpisodeSubtitleDecision(english, listOf("Ozark"), null))
        assertSkip("no_online_series_choice", nextEpisodeSubtitleDecision(nativeRequest.copy(embeddedFallback = true), listOf("Ozark"), "en"))
    }

    @Test fun marketSectionsAreReadAsTheirLanguage() {
        assertTrue(copyCarriesLanguage("GR - Ozark (2017) (US)", "el"))
        assertTrue(copyCarriesLanguage("TR - Ozark", "tr"))
        assertFalse(copyCarriesLanguage("TR - Ozark", "ar"))
        assertFalse(copyCarriesLanguage("Arrested Development (2003)", "ar"))
        assertFalse(copyCarriesLanguage("ARROW (2012) (US)", "ar"))
    }

    @Test fun demandNeedsRealWatchingNotAZap() {
        val hour = 60L * 60_000L
        assertFalse(nextEpisodeSubtitleDemandReached(playedMs = 0L, positionMs = 0L, durationMs = hour))
        assertFalse(nextEpisodeSubtitleDemandReached(playedMs = 4L * 60_000L, positionMs = 20L * 60_000L, durationMs = hour))
        assertTrue(nextEpisodeSubtitleDemandReached(playedMs = 5L * 60_000L, positionMs = 5L * 60_000L, durationMs = hour))
        // Resumed near the end to finish it: a shorter stretch counts, but not a skip to the credits.
        assertTrue(nextEpisodeSubtitleDemandReached(playedMs = 90_000L, positionMs = 52L * 60_000L, durationMs = hour))
        assertFalse(nextEpisodeSubtitleDemandReached(playedMs = 60_000L, positionMs = 58L * 60_000L, durationMs = hour))
        assertFalse(nextEpisodeSubtitleDemandReached(playedMs = 90_000L, positionMs = 30L * 60_000L, durationMs = hour))
        assertFalse(nextEpisodeSubtitleDemandReached(playedMs = 90_000L, positionMs = 50L * 60_000L, durationMs = 0L))
    }

    // Matching -----------------------------------------------------------------------------------

    @Test fun onlyFilesForExactlyThisEpisodeAreCandidates() {
        val wrong = listOf(
            english.copy(episodeNumber = 2), english.copy(seasonNumber = 2), english.copy(language = "ar"),
            english.copy(parentTitle = "Ozark Henry"), english.copy(featureType = SubtitleMediaType.MOVIE),
            english.copy(fileId = 0L), english.copy(machineTranslated = true), english.copy(aiTranslated = true),
            // Filed under S01E03 but named for S01E02: the Ozark case.
            english.copy(releaseName = "Ozark.S01E02.WEBRip.x264-RARBG", fileName = "Ozark.S01E02.srt"),
        ).mapIndexed { index, result -> result.copy(id = "wrong-$index", downloadCount = 1_000_000L, trusted = true) }
        assertEquals(listOf(english), strictEpisodeSubtitleCandidates(identity, wrong + english, "en"))
        assertTrue(strictEpisodeSubtitleCandidates(identity, wrong, "en").isEmpty())
        assertTrue(strictEpisodeSubtitleCandidates(identity.copy(episodeNumber = null), listOf(english), "en").isEmpty())
    }

    @Test fun plainDialogueAndPopularFilesComeFirst() {
        val sdh = english.copy(id = "sdh", fileId = 11L, hearingImpaired = true, downloadCount = 900_000L)
        val popular = english.copy(id = "popular", fileId = 12L, downloadCount = 90_000L)
        assertEquals(listOf(popular, english, sdh), strictEpisodeSubtitleCandidates(identity, listOf(sdh, english, popular), "en"))
        // A parent-id search may omit titles; the season and episode still have to match.
        val untitled = english.copy(parentTitle = "", featureTitle = "", language = "en-US")
        assertEquals(listOf(untitled), strictEpisodeSubtitleCandidates(identity, listOf(untitled), "eng"))
        // A regional choice is not replaced with another variant.
        val brazilian = english.copy(id = "br", language = "pt-br")
        val portugal = english.copy(id = "pt", language = "pt-pt", downloadCount = 1_000_000L)
        assertEquals(listOf(brazilian), strictEpisodeSubtitleCandidates(identity, listOf(portugal, brazilian), "pt_BR"))
    }

    @Test fun releaseNamesThatNameAnotherEpisodeAreRejected() {
        fun named(name: String) = english.copy(releaseName = name, fileName = "")
        assertTrue(namesAnotherEpisode(named("Ozark.S01E02.WEBRip.x264-RARBG"), 1, 3))
        assertTrue(namesAnotherEpisode(named("ozark_s02e03_720p"), 1, 3))
        assertTrue(namesAnotherEpisode(named("Lost.1x04.HDTV"), 1, 3))
        assertFalse(namesAnotherEpisode(named("Ozark.S01E03.WEBRip.x264-RARBG"), 1, 3))
        assertFalse(namesAnotherEpisode(named("Ozark S01 E03 1080p"), 1, 3))
        assertFalse(namesAnotherEpisode(named("Lost.1x03.HDTV"), 1, 3))
        assertFalse(namesAnotherEpisode(named("Ozark.S01E03E04.Double"), 1, 3))
        assertFalse(namesAnotherEpisode(named("Ozark Season 1 WEB 1920x1080 x264"), 1, 3))
        assertFalse(namesAnotherEpisode(named(""), 1, 3))
    }

    @Test fun theLastLineMustFallWhereThisEpisodesDialogueEnds() {
        assertTrue(subtitleFitsEpisodeRuntime(timeline(844, minutes(58, 8)), runtime))
        // S01E02's file, ending 5:45 before S01E03 does.
        assertFalse(subtitleFitsEpisodeRuntime(timeline(800, minutes(53, 37)), runtime))
        // ...but it fits S01E02 itself (56:30).
        assertTrue(subtitleFitsEpisodeRuntime(timeline(800, minutes(53, 37)), minutes(56, 30)))
        // Dialogue after the episode has ended belongs to a longer episode or another cut.
        assertFalse(subtitleFitsEpisodeRuntime(timeline(900, minutes(60, 40)), runtime))
        assertTrue(subtitleFitsEpisodeRuntime(timeline(900, minutes(60, 15)), runtime))
        // A forced-narrative file is not the dialogue.
        assertFalse(subtitleFitsEpisodeRuntime(timeline(60, minutes(58, 0)), runtime))
        // Without a runtime only the dialogue count is checked.
        assertTrue(subtitleFitsEpisodeRuntime(timeline(400, minutes(21, 0)), null))
        assertFalse(subtitleFitsEpisodeRuntime(timeline(20, minutes(21, 0)), null))
        assertTrue(subtitleFitsEpisodeRuntime(timeline(400, minutes(21, 0)), 60_000L))
    }

    @Test fun theOpenSubtitlesAdvertisementDoesNotCountAsDialogue() {
        val text = episodeSrt(seed = 1, cues = 3, lastEndMs = minutes(40, 0)) +
            "\n4\n01:10:00,000 --> 01:10:04,000\nSupport us and become VIP member at www.OpenSubtitles.org\n"
        val parsed = subtitleTimeline(text)
        assertEquals(3, parsed.cueCount)
        assertEquals(minutes(40, 0), parsed.lastCueEndMs)
        assertEquals(0, subtitleTimeline("not a subtitle").cueCount)
    }

    @Test fun aProviderFileIsTrustedOnlyWhenItsLinesStartWhereTheReferencesDo() {
        val reference = subtitleTimeline(englishText)
        val matching = subtitleTimeline(matchingArabicText)
        val episodeTwo = subtitleTimeline(episodeTwoArabicText)
        assertTrue(cueStartAgreement(matching.starts, reference.starts) > 0.9)
        assertTrue(cueStartAgreement(episodeTwo.starts, reference.starts) < 0.3)
        assertTrue(providerFileMatchesReference(matching, reference, runtime))
        assertFalse(providerFileMatchesReference(episodeTwo, reference, runtime))
        // Same length, other episode: the line starts give it away even when the end does not.
        val sameLengthOther = subtitleTimeline(episodeSrt(seed = 4, cues = 844, lastEndMs = minutes(58, 8)))
        assertFalse(providerFileMatchesReference(sameLengthOther, reference, runtime))
        // Lines drifting away (another frame rate) do not line up either.
        val drifting = subtitleTimeline(episodeSrt(seed = 3, cues = 844, lastEndMs = minutes(58, 8), stretch = 1.0427))
        assertFalse(providerFileMatchesReference(drifting, reference, null))
        assertEquals(0.0, cueStartAgreement(emptyList(), reference.starts), 0.0)
    }

    // Preparation --------------------------------------------------------------------------------

    @Test fun aTranslatedChoiceGetsTheVerifiedEnglishFileTranslatedOnce() = runTest {
        val fixture = Fixture()
        val outcome = fixture.downloader().prepareAhead(translatedRequest, translatePlan)
        assertEquals(PreparedEpisodeSubtitle.Ready(fixture.translation, reused = false), outcome)
        assertTrue((outcome as PreparedEpisodeSubtitle.Ready).translated)
        assertEquals(listOf(listOf("en")), fixture.searchedLanguages)
        assertEquals(identity, fixture.searchedIdentity)
        assertEquals(listOf(english.fileId), fixture.downloadedFileIds)
        assertEquals(listOf("ar"), fixture.translatedTargets)
        // The catalog gets the file's own timing, never a viewer offset.
        assertEquals(0L, fixture.translatedSources.single().delayMs)
        assertEquals(english.fileId, fixture.translatedSources.single().fileId)
        assertEquals(fixture.translation, fixture.saved[translatedRequest.namespace to translatedRequest.cacheId])

        // Opening the episode, now or after a restart, finds it with no further call.
        val downloader = fixture.downloader()
        assertEquals(fixture.translation, downloader.prepare(translatedRequest))
        assertEquals(PreparedEpisodeSubtitle.Ready(fixture.translation, reused = true), downloader.prepareAhead(translatedRequest, translatePlan))
        assertEquals(1, fixture.searchedLanguages.size)
        assertEquals(1, fixture.downloadedFileIds.size)
        assertEquals(1, fixture.translatedTargets.size)
    }

    @Test fun aProviderFileChoiceKeepsAFileThatLinesUpWithTheEnglish() = runTest {
        val fixture = Fixture()
        fixture.results = listOf(english, arabic)
        fixture.files[arabic.fileId] = matchingArabicText
        val outcome = fixture.downloader().prepareAhead(nativeRequest, nativePlan) as PreparedEpisodeSubtitle.Ready
        assertFalse(outcome.translated)
        assertEquals(arabic.fileId, outcome.artifact.fileId)
        assertEquals(listOf(listOf("en"), listOf("ar")), fixture.searchedLanguages)
        assertTrue(fixture.translatedTargets.isEmpty())
        assertEquals(arabic.fileId, fixture.saved[nativeRequest.namespace to nativeRequest.cacheId]?.fileId)
    }

    @Test fun aMislabelledProviderFileIsReplacedByATranslation() = runTest {
        val fixture = Fixture()
        fixture.results = listOf(english, arabic)
        fixture.files[arabic.fileId] = episodeTwoArabicText
        val outcome = fixture.downloader().prepareAhead(nativeRequest, nativePlan) as PreparedEpisodeSubtitle.Ready
        assertTrue(outcome.translated)
        assertEquals(listOf(english.fileId, arabic.fileId), fixture.downloadedFileIds)
        assertEquals(english.fileId, fixture.translatedSources.single().fileId)

        // No provider file in the language at all: the translation still comes.
        val none = Fixture()
        assertTrue((none.downloader().prepareAhead(nativeRequest, nativePlan) as PreparedEpisodeSubtitle.Ready).translated)

        // Without translation the unverified file is not prepared either.
        val offline = Fixture()
        offline.results = listOf(english, arabic)
        offline.files[arabic.fileId] = episodeTwoArabicText
        assertEquals(
            PreparedEpisodeSubtitle.Skipped("translation_unavailable"),
            offline.downloader().prepareAhead(nativeRequest, nativePlan.copy(translationAvailable = false)),
        )
        assertTrue(offline.saved.isEmpty())
    }

    @Test fun preparationLeavesTheLastDownloadsForTheViewer() = runTest {
        // A reserved quota spends no OpenSubtitles download at all.
        val reserved = Fixture()
        reserved.downloadsReserved = true
        assertEquals(
            PreparedEpisodeSubtitle.Skipped(DOWNLOADS_RESERVED),
            reserved.downloader().prepareAhead(nativeRequest, nativePlan),
        )
        assertTrue(reserved.downloadedFileIds.isEmpty())
        assertTrue(reserved.saved.isEmpty())

        // Reaching the reserve after the reference skips the Arabic file and translates instead.
        val runningLow = Fixture()
        runningLow.results = listOf(english, arabic)
        runningLow.files[arabic.fileId] = matchingArabicText
        runningLow.afterDownload = { runningLow.downloadsReserved = true }
        val outcome = runningLow.downloader().prepareAhead(nativeRequest, nativePlan) as PreparedEpisodeSubtitle.Ready
        assertTrue(outcome.translated)
        assertEquals(listOf(english.fileId), runningLow.downloadedFileIds)
    }

    @Test fun theQuotaReserveFollowsWhatOpenSubtitlesReports() {
        var now = 1_000L
        val quota = SubtitlePreparationQuota { now }
        assertFalse(quota.reserved())
        quota.record(null) // accounts that report no count reserve nothing
        assertFalse(quota.reserved())
        quota.record(PREPARATION_DOWNLOAD_RESERVE + 1)
        assertFalse(quota.reserved())
        quota.record(PREPARATION_DOWNLOAD_RESERVE)
        assertTrue(quota.reserved())
        now += PREPARATION_QUOTA_PAUSE_MS - 1
        assertTrue(quota.reserved())
        now += 1
        assertFalse(quota.reserved())
        quota.record(0) // an exhausted quota
        assertTrue(quota.reserved())
        quota.record(50) // a viewer download after the daily reset
        assertFalse(quota.reserved())
    }

    @Test fun aReferenceThatDoesNotFitTheRuntimeGetsOneAlternative() = runTest {
        val fixture = Fixture()
        val short = english.copy(id = "short", fileId = 50L, downloadCount = 900_000L)
        val third = english.copy(id = "third", fileId = 70L, downloadCount = 10L)
        fixture.results = listOf(short, english, third)
        fixture.files[short.fileId] = episodeTwoArabicText
        assertTrue(fixture.downloader().prepareAhead(translatedRequest, translatePlan) is PreparedEpisodeSubtitle.Ready)
        assertEquals(listOf(short.fileId, english.fileId), fixture.downloadedFileIds)
        assertEquals(english.fileId, fixture.translatedSources.single().fileId)
    }

    @Test fun withoutAConfidentReferenceNothingIsPrepared() = runTest {
        val noMatch = Fixture().apply { results = listOf(english.copy(episodeNumber = 2), arabic) }
        assertEquals(PreparedEpisodeSubtitle.Skipped("no_matching_source"), noMatch.downloader().prepareAhead(nativeRequest, nativePlan))
        assertTrue(noMatch.downloadedFileIds.isEmpty())

        val misfit = Fixture()
        misfit.results = listOf(english, english.copy(id = "b", fileId = 9L, downloadCount = 1L), arabic)
        misfit.files[english.fileId] = episodeSrt(seed = 3, cues = 800, lastEndMs = minutes(53, 0))
        misfit.files[9L] = episodeSrt(seed = 3, cues = 800, lastEndMs = minutes(70, 0))
        misfit.files[arabic.fileId] = matchingArabicText
        assertEquals(PreparedEpisodeSubtitle.Skipped("runtime_mismatch"), misfit.downloader().prepareAhead(nativeRequest, nativePlan))
        for (fixture in listOf(noMatch, misfit)) {
            assertTrue(fixture.translatedTargets.isEmpty())
            assertTrue(fixture.saved.isEmpty())
        }
    }

    @Test fun aChangedChoiceStopsBeforeAnyTranslationIsSpent() = runTest {
        val fixture = Fixture()
        fixture.afterDownload = { fixture.current = false }
        assertEquals(PreparedEpisodeSubtitle.Skipped("stale"), fixture.downloader().prepareAhead(translatedRequest, translatePlan))
        assertTrue(fixture.translatedTargets.isEmpty())

        val late = Fixture()
        late.afterTranslate = { late.current = false }
        assertEquals(PreparedEpisodeSubtitle.Skipped("stale"), late.downloader().prepareAhead(translatedRequest, translatePlan))
        assertTrue(late.saved.isEmpty())
    }

    @Test fun openingTheEpisodeWaitsForItsPreparedSubtitle() = runTest {
        val fixture = Fixture()
        val release = CompletableDeferred<Unit>()
        fixture.beforeTranslate = { release.await() }
        val downloader = fixture.downloader()
        val preparing = async { downloader.prepareAhead(translatedRequest, translatePlan) }
        runCurrent()
        val playback = async { downloader.prepare(translatedRequest) }
        runCurrent()
        assertFalse(playback.isCompleted)
        assertEquals(PreparedEpisodeSubtitle.Skipped("already_preparing"), downloader.prepareAhead(translatedRequest, translatePlan))
        release.complete(Unit)
        assertTrue(preparing.await() is PreparedEpisodeSubtitle.Ready)
        assertEquals(fixture.translation, playback.await())
        // Only the English reference search ran; no Arabic provider file was looked for.
        assertEquals(listOf(listOf("en")), fixture.searchedLanguages)
    }

    @Test fun aSlowTranslationDoesNotHoldTheEpisodesSubtitleForever() = runTest {
        val fixture = Fixture()
        fixture.beforeTranslate = { CompletableDeferred<Unit>().await() }
        fixture.results = listOf(english, arabic)
        val downloader = fixture.downloader(preparationWaitMs = 1_000L)
        val preparing = async { downloader.prepareAhead(translatedRequest, translatePlan) }
        runCurrent()
        // After the wait, the usual carry-over applies: the Arabic provider file for this episode.
        assertEquals(arabic.fileId, downloader.prepare(translatedRequest)?.fileId)
        preparing.cancel()
    }

    @Test fun aFailedTranslationIsNotSavedAndPlaybackKeepsTheUsualPath() = runTest {
        val fixture = Fixture()
        fixture.beforeTranslate = { throw SubtitleTranslationException(SubtitleTranslationErrorCode.LIMIT, "Limit") }
        val downloader = fixture.downloader()
        val failure = runCatching { downloader.prepareAhead(translatedRequest, translatePlan) }.exceptionOrNull()
        assertEquals(SubtitleTranslationErrorCode.LIMIT, (failure as SubtitleTranslationException).code)
        assertTrue(fixture.saved.isEmpty())
        fixture.results = listOf(arabic)
        assertEquals(arabic.fileId, downloader.prepare(translatedRequest)?.fileId)
    }

    @Test fun playbackOfATranslatedChoiceUsesTheCatalogsSavedTranslationFirst() = runTest {
        val fixture = Fixture()
        fixture.savedOnCatalog = fixture.translation.copy(delayMs = 700L)
        fixture.results = listOf(arabic)
        assertEquals(fixture.translation, fixture.downloader().prepare(translatedRequest))
        assertTrue(fixture.searchedLanguages.isEmpty())
        assertEquals(fixture.translation, fixture.saved[translatedRequest.namespace to translatedRequest.cacheId])

        // A provider-file choice never asks the catalog.
        val native = Fixture()
        native.savedOnCatalog = native.translation
        native.results = listOf(arabic)
        assertEquals(arabic.fileId, native.downloader().prepare(nativeRequest)?.fileId)
        assertEquals(0, native.savedLookups)
    }

    @Test fun theTranslatedFlagFollowsOnlyCatalogTranslations() {
        val translation = english.copy(id = "translation:0123456789abcdef0123456789abcdef", language = "ar")
        assertTrue(translation.isCatalogTranslation)
        assertFalse(english.isCatalogTranslation)
        assertFalse(english.copy(aiTranslated = true).isCatalogTranslation)
        assertNull(automaticEpisodeSubtitleRequest("episode:3", identity, null, series, translatedPolicy.copy(preferenceEventId = "old")))
        assertEquals(
            translatedRequest,
            automaticEpisodeSubtitleRequest("episode:3", identity, null, series, translatedPolicy),
        )
    }

    private fun prepare(plan: NextEpisodeSubtitlePlan) = NextEpisodeSubtitleDecision.Prepare(plan)

    private fun assertSkip(reason: String, decision: NextEpisodeSubtitleDecision) =
        assertEquals(NextEpisodeSubtitleDecision.Skip(reason), decision)

    private fun timeline(cues: Int, lastEndMs: Long) = SubtitleTimeline(List(cues) { it * 1_000L }, lastEndMs)

    private inner class Fixture {
        var current = true
        var results = listOf(english)
        val files = mutableMapOf(english.fileId to englishText)
        var savedOnCatalog: SubtitleDownloadArtifact? = null
        var savedLookups = 0
        val searchedLanguages = mutableListOf<List<String>>()
        var searchedIdentity: SubtitleMediaIdentity? = null
        val downloadedFileIds = mutableListOf<Long>()
        val translatedTargets = mutableListOf<String>()
        val translatedSources = mutableListOf<SubtitleDownloadArtifact>()
        var afterDownload: () -> Unit = {}
        var downloadsReserved = false
        var beforeTranslate: suspend () -> Unit = {}
        var afterTranslate: () -> Unit = {}
        val saved = mutableMapOf<Pair<String, String>, SubtitleDownloadArtifact>()
        val translation = SubtitleDownloadArtifact(
            "translation:0123456789abcdef0123456789abcdef", english.fileId, "ar", "ar · Translated from English",
            SubtitleFormat.SRT, File("translation.srt"), "1\n00:00:01,000 --> 00:00:02,000\nمرحبا\n",
        )

        fun downloader(preparationWaitMs: Long = PREPARED_SUBTITLE_WAIT_MS) = AutomaticEpisodeSubtitleDownloader(
            isCurrent = { current },
            cached = { saved[it.namespace to it.cacheId] },
            search = { identity, languages ->
                searchedLanguages += languages; searchedIdentity = identity
                results.filter { result -> languages.any { primarySubtitleLanguage(it) == primarySubtitleLanguage(result.language) } }
            },
            download = { result ->
                downloadedFileIds += result.fileId
                val text = files[result.fileId] ?: englishText
                SubtitleDownloadArtifact(
                    result.id, result.fileId, result.language, result.displayLabel, SubtitleFormat.SRT,
                    File("opensubtitles-${result.fileId}.srt"), text, delayMs = 2_000L,
                ).also { afterDownload() }
            },
            save = { request, artifact -> saved[request.namespace to request.cacheId] = artifact },
            translate = { _, source, target ->
                beforeTranslate()
                translatedTargets += target
                translatedSources += source
                translation.also { afterTranslate() }
            },
            savedTranslation = { savedLookups++; savedOnCatalog },
            preparationWaitMs = preparationWaitMs,
            downloadsReserved = { downloadsReserved },
        )
    }

    private companion object {
        fun minutes(minutes: Int, seconds: Int): Long = minutes * 60_000L + seconds * 1_000L

        /**
         * A plausible episode's dialogue: lines at irregular gaps from about a minute in to
         * [lastEndMs]. The same [seed] is the same episode; [shiftMs] retimes it by a constant,
         * [mergeEvery] joins every n-th line into the one before, [stretch] plays it at another rate.
         */
        fun episodeSrt(
            seed: Long,
            cues: Int,
            lastEndMs: Long,
            shiftMs: Long = 0L,
            mergeEvery: Int = 0,
            stretch: Double = 1.0,
        ): String {
            val random = Random(seed)
            val gaps = List(cues) { 1.0 + random.nextDouble() * 6.0 }
            val span = lastEndMs - 60_000L - 1_500L
            var at = 0.0
            val starts = gaps.map { gap -> at.also { at += gap } }.map { 60_000L + (it / at * span).toLong() }
            val lines = starts.indices.filterNot { mergeEvery > 0 && it % mergeEvery == mergeEvery - 1 }
            return lines.mapIndexed { number, index ->
                val start = (starts[index] * stretch).toLong() + shiftMs
                val end = if (index == starts.lastIndex) (lastEndMs * stretch).toLong() + shiftMs else start + 1_500L
                "${number + 1}\n${timestamp(start)} --> ${timestamp(end)}\nLine $index\n"
            }.joinToString("\n")
        }

        fun timestamp(ms: Long): String =
            "%02d:%02d:%02d,%03d".format(ms / 3_600_000L, ms / 60_000L % 60L, ms / 1_000L % 60L, ms % 1_000L)
    }
}
