package dev.mohamed.openiptv.subtitle

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AutomaticEpisodeSubtitlesTest {
    private val series = SubtitlePreference(
        namespace = "account-a", mediaId = "series:detective", kind = SubtitlePreferenceKind.EMBEDDED,
        track = SubtitleTrackDescriptor(language = "en"), changedAt = 10L, eventId = "selected-english",
    )
    private val policy = SeriesOnlineSubtitlePolicy(series.eventId, "en", false)
    private val identity = SubtitleMediaIdentity("True Detective", seasonNumber = 1, episodeNumber = 2, type = SubtitleMediaType.EPISODE)
    private val request = AutomaticEpisodeSubtitleRequest("episode:2", identity, series, policy)
    private val english = SubtitleSearchResult(
        id = "english-episode-2", fileId = 2L, fileName = "True.Detective.S01E02.srt", language = "en",
        parentTitle = "True Detective", seasonNumber = 1, episodeNumber = 2, featureType = SubtitleMediaType.EPISODE,
    )
    private val artifact = SubtitleDownloadArtifact(
        english.id, english.fileId, "en", "English", SubtitleFormat.SRT, File("episode-2.srt"),
        "1\n00:00:01,000 --> 00:00:03,000\nEpisode two\n",
    )

    @Test fun selectedOnlineLanguageEnablesAnUnselectedEpisode() {
        assertEquals(request, automaticEpisodeSubtitleRequest(request.mediaId, identity, null, series, policy))
    }

    @Test fun ordinaryEmbeddedLanguagePreferenceDoesNotDownload() {
        assertNull(automaticEpisodeSubtitleRequest(request.mediaId, identity, null, series, null))
    }

    @Test fun embeddedLanguageCanDownloadOnlyThroughTheLazyPlaybackPath() {
        val lazy = automaticEpisodeSubtitleRequest(request.mediaId, identity, null, series, null, allowEmbeddedFallback = true)
        assertTrue(requireNotNull(lazy).embeddedFallback)
        assertEquals("en", lazy.policy.language)
        assertNull(automaticEpisodeSubtitleRequest(request.mediaId, identity, null, series, null))
    }

    @Test fun switchingFromDownloadedToEmbeddedLanguageKeepsFallbackLazy() {
        val embeddedChoice = series.copy(eventId = "new-embedded-choice")
        assertNull(automaticEpisodeSubtitleRequest(request.mediaId, identity, null, embeddedChoice, policy))
        val lazy = automaticEpisodeSubtitleRequest(request.mediaId, identity, null, embeddedChoice, policy, allowEmbeddedFallback = true)
        assertTrue(requireNotNull(lazy).embeddedFallback)
        assertEquals(embeddedChoice.eventId, lazy.policy.preferenceEventId)
    }

    @Test fun existingDownloadOptInKeepsItsPrefetchBehavior() {
        val online = automaticEpisodeSubtitleRequest(request.mediaId, identity, null, series, policy, allowEmbeddedFallback = true)
        assertEquals(request, online)
        assertFalse(needsEmbeddedSubtitleFallback(online, true, emptyList()))
    }

    @Test fun loadingTracksNeverTriggerTheFallback() {
        val lazy = request.copy(embeddedFallback = true)
        assertFalse(needsEmbeddedSubtitleFallback(lazy, false, emptyList()))
        assertFalse(needsEmbeddedSubtitleFallback(lazy, false, listOf(SubtitleTrackDescriptor(language = "fr"))))
    }

    @Test fun availableEnglishAndLanguageAliasesNeverTriggerADownload() {
        val lazy = request.copy(embeddedFallback = true)
        for (track in listOf(
            SubtitleTrackDescriptor(language = "en"),
            SubtitleTrackDescriptor(language = "eng"),
            SubtitleTrackDescriptor(language = "en-US"),
            SubtitleTrackDescriptor(label = "English (SDH)"),
        )) assertFalse(needsEmbeddedSubtitleFallback(lazy, true, listOf(track)))
    }

    @Test fun readyTracksWithoutEnglishTriggerLazyFallback() {
        val lazy = request.copy(embeddedFallback = true)
        assertTrue(needsEmbeddedSubtitleFallback(lazy, true, emptyList()))
        assertTrue(needsEmbeddedSubtitleFallback(lazy, true, listOf(SubtitleTrackDescriptor(language = "fr"))))
        assertFalse(needsEmbeddedSubtitleFallback(null, true, emptyList()))
    }

    @Test fun lazyFallbackStillHonorsOffAndExistingEpisodeSelections() {
        val off = series.copy(kind = SubtitlePreferenceKind.OFF, track = null)
        assertNull(automaticEpisodeSubtitleRequest(request.mediaId, identity, null, off, null, allowEmbeddedFallback = true))
        val choices = listOf(
            off.copy(mediaId = request.mediaId), series.copy(mediaId = request.mediaId),
            series.copy(mediaId = request.mediaId, kind = SubtitlePreferenceKind.OPEN_SUBTITLES, track = null, fileId = 2L),
        )
        choices.forEach {
            assertNull(automaticEpisodeSubtitleRequest(request.mediaId, identity, it, series, null, allowEmbeddedFallback = true))
        }
    }

    @Test fun inheritedTrackIdsCannotSelectAnotherEpisodesWrongLanguage() {
        val wanted = SubtitleTrackDescriptor(trackId = "track-1", language = "en", label = "Subtitles")
        val spanish = wanted.copy(language = "es")
        val english = wanted.copy(trackId = "track-2")
        assertEquals(1, inheritedSubtitleTrackIndex(wanted, listOf(spanish, english)))
        assertNull(inheritedSubtitleTrackIndex(wanted, listOf(spanish)))
    }

    @Test fun inheritedEnglishCanMatchAnUnlabelledLanguageCodeUsingItsLabel() {
        assertEquals(0, inheritedSubtitleTrackIndex(
            SubtitleTrackDescriptor(language = "eng"), listOf(SubtitleTrackDescriptor(label = "English")),
        ))
    }

    @Test fun everyExactEpisodeChoiceTakesPrecedence() {
        val choices = listOf(
            series.copy(mediaId = request.mediaId),
            series.copy(mediaId = request.mediaId, kind = SubtitlePreferenceKind.OFF, track = null),
            series.copy(mediaId = request.mediaId, kind = SubtitlePreferenceKind.OPEN_SUBTITLES, track = null, fileId = 77L),
        )
        choices.forEach { assertNull(automaticEpisodeSubtitleRequest(request.mediaId, identity, it, series, policy)) }
    }

    @Test fun seriesOffOrAnyNewerChoiceDisablesTheOldPolicy() {
        val choices = listOf(
            series.copy(kind = SubtitlePreferenceKind.OFF, track = null),
            series.copy(eventId = "new-manual-track"),
            series.copy(track = SubtitleTrackDescriptor(language = "fr")),
        )
        choices.forEach { assertNull(automaticEpisodeSubtitleRequest(request.mediaId, identity, null, it, policy)) }
    }

    @Test fun moviesAndIncompleteEpisodeMetadataNeverTriggerDownloads() {
        listOf(null, identity.copy(type = SubtitleMediaType.MOVIE), identity.copy(seasonNumber = null), identity.copy(episodeNumber = null))
            .forEach { assertNull(automaticEpisodeSubtitleRequest(request.mediaId, it, null, series, policy)) }
    }

    @Test fun wrongEpisodeSeasonLanguageAndSeriesAreRejectedDespitePopularity() {
        val wrong = listOf(
            english.copy(episodeNumber = 1), english.copy(seasonNumber = 2), english.copy(language = "fr"),
            english.copy(parentTitle = "Another Detective"), english.copy(featureType = SubtitleMediaType.MOVIE),
            english.copy(episodeNumber = null), english.copy(fileId = 0L), english.copy(parentTitle = ""),
        ).map { it.copy(id = "wrong", downloadCount = 1_000_000L, trusted = true, rating = 10.0) }
        assertEquals(english, bestAutomaticEpisodeSubtitle(request, wrong + english))
        assertNull(bestAutomaticEpisodeSubtitle(request, wrong))
    }

    @Test fun languageAliasesAndParentIdScopedResponsesAreAccepted() {
        val aliased = english.copy(language = "eng", parentTitle = "")
        assertEquals(aliased, bestAutomaticEpisodeSubtitle(request.copy(identity = identity.copy(imdbId = "tt2356777")), listOf(aliased)))
    }

    @Test fun hearingImpairedPreferenceAndDeterministicRankingArePreserved() {
        val sdh = english.copy(id = "sdh", fileId = 10L, hearingImpaired = true)
        val wanted = request.copy(policy = policy.copy(hearingImpaired = true))
        assertEquals(sdh, bestAutomaticEpisodeSubtitle(wanted, listOf(english, sdh)))
        val same = english.copy(id = "other", fileId = 3L)
        assertEquals(english, bestAutomaticEpisodeSubtitle(request, listOf(same, english)))
    }

    @Test fun regionalLanguagesAreNotSilentlyReplacedWithAnotherVariant() = runTest {
        val wanted = request.copy(policy = policy.copy(language = "pt_BR"))
        val brazilian = english.copy(language = "pt-br")
        val other = english.copy(language = "pt-pt", downloadCount = 1_000_000L)
        assertEquals(brazilian, bestAutomaticEpisodeSubtitle(wanted, listOf(other, brazilian)))
        val fixture = Fixture()
        fixture.results = listOf(brazilian)
        fixture.downloader().prepare(wanted)
        assertEquals(listOf("pt-br"), fixture.languages)
    }

    @Test fun invalidLanguageCannotCreateAnUnfilteredAutomaticSearch() {
        assertNull(automaticEpisodeSubtitleRequest(request.mediaId, identity, null, series, policy.copy(language = "")))
        assertNull(automaticEpisodeSubtitleRequest(request.mediaId, identity, null, series, policy.copy(language = "English")))
    }

    @Test fun prefetchThenPlaybackAndRestartReuseTheSavedFile() = runTest {
        val fixture = Fixture()
        assertEquals(artifact, fixture.downloader().prepare(request))
        assertEquals(artifact, fixture.downloader().prepare(request))
        assertEquals(1, fixture.searches)
        assertEquals(1, fixture.downloads)
        assertEquals(listOf("en"), fixture.languages)
        assertEquals(identity, fixture.searchedIdentity)
    }

    @Test fun simultaneousPrefetchAndPlaybackOnlyDownloadOnce() = runTest {
        val fixture = Fixture()
        val release = CompletableDeferred<Unit>()
        fixture.beforeDownload = { release.await() }
        val downloader = fixture.downloader()
        val prefetch = async { downloader.prepare(request) }
        runCurrent()
        val playback = async { downloader.prepare(request) }
        runCurrent()
        assertEquals(1, fixture.searches)
        release.complete(Unit)
        assertEquals(artifact, prefetch.await())
        assertEquals(artifact, playback.await())
        assertEquals(1, fixture.downloads)
    }

    @Test fun accountOrPreferenceChangesDiscardInFlightDownloads() = runTest {
        val fixture = Fixture()
        fixture.beforeDownload = { fixture.current = false }
        assertNull(fixture.downloader().prepare(request))
        assertTrue(fixture.saved.isEmpty())
    }

    @Test fun manualChoiceDuringSearchPreventsTheDownloadEntirely() = runTest {
        val fixture = Fixture()
        fixture.afterSearch = { fixture.current = false }
        assertNull(fixture.downloader().prepare(request))
        assertEquals(0, fixture.downloads)
    }

    @Test fun staleRequestDoesNotEvenReadTheCacheOrSearch() = runTest {
        val fixture = Fixture()
        fixture.current = false
        assertNull(fixture.downloader().prepare(request))
        assertEquals(0, fixture.cacheReads)
        assertEquals(0, fixture.searches)
    }

    @Test fun noExactMatchLeavesSelectionAloneAndDoesNotSpendAQuota() = runTest {
        val fixture = Fixture()
        fixture.results = listOf(english.copy(episodeNumber = 1))
        assertNull(fixture.downloader().prepare(request))
        assertEquals(0, fixture.downloads)
        assertTrue(fixture.saved.isEmpty())
    }

    @Test fun cancellationReleasesTheLockWithoutSavingAndAllowsRetry() = runTest {
        val fixture = Fixture()
        fixture.beforeDownload = { CompletableDeferred<Unit>().await() }
        val downloader = fixture.downloader()
        val job = launch { downloader.prepare(request) }
        runCurrent()
        job.cancelAndJoin()
        assertTrue(fixture.saved.isEmpty())
        fixture.beforeDownload = {}
        assertEquals(artifact, downloader.prepare(request))
    }

    @Test fun failuresDoNotBecomeCachedSelectionsAndCanRetry() = runTest {
        val fixture = Fixture()
        fixture.beforeDownload = { throw SubtitleProviderException(SubtitleProviderErrorCode.QUOTA_EXCEEDED, "Quota") }
        val downloader = fixture.downloader()
        try { downloader.prepare(request); fail("Expected quota error") } catch (error: SubtitleProviderException) {
            assertEquals(SubtitleProviderErrorCode.QUOTA_EXCEEDED, error.code)
        }
        assertTrue(fixture.saved.isEmpty())
        fixture.beforeDownload = {}
        assertEquals(artifact, downloader.prepare(request))
    }

    @Test fun timingOffsetsAreNotInheritedAcrossEpisodes() = runTest {
        val fixture = Fixture()
        fixture.downloaded = artifact.copy(delayMs = 4_500L)
        assertEquals(0L, fixture.downloader().prepare(request)?.delayMs)
    }

    @Test fun cacheSeparatesAccountsEpisodesSeriesAndPreferenceEvents() = runTest {
        val fixture = Fixture()
        val downloader = fixture.downloader()
        val requests = listOf(
            request, request.copy(mediaId = "provider-b:episode:2"),
            request.copy(seriesPreference = series.copy(namespace = "account-b")),
            request.copy(seriesPreference = series.copy(mediaId = "series:other")),
            request.copy(policy = policy.copy(preferenceEventId = "new-language")),
        )
        requests.forEach { downloader.prepare(it) }
        assertEquals(requests.size, fixture.downloads)
    }

    private inner class Fixture {
        var current = true
        var searches = 0
        var downloads = 0
        var cacheReads = 0
        var results = listOf(english)
        var downloaded = artifact
        var languages = emptyList<String>()
        var searchedIdentity: SubtitleMediaIdentity? = null
        var beforeDownload: suspend () -> Unit = {}
        var afterSearch: () -> Unit = {}
        val saved = mutableMapOf<Pair<String, String>, SubtitleDownloadArtifact>()

        fun downloader() = AutomaticEpisodeSubtitleDownloader(
            isCurrent = { current },
            cached = { cacheReads++; saved[it.namespace to it.cacheId] },
            search = { identity, requestedLanguages ->
                searches++; searchedIdentity = identity; languages = requestedLanguages
                afterSearch(); results
            },
            download = { downloads++; beforeDownload(); downloaded },
            save = { request, artifact -> saved[request.namespace to request.cacheId] = artifact },
        )
    }
}
