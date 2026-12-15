package dev.mohamed.openiptv.subtitle

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitlePreferencePolicyTest {
    @Test
    fun stableTrackIdSurvivesManifestReordering() {
        val preference = track(id = "subtitle-en", language = "en", label = "English")
        val reordered = listOf(
            track(id = "subtitle-ar", language = "ar", label = "Arabic"),
            track(id = "subtitle-en", language = "en", label = "English"),
        )

        assertEquals(1, bestSubtitleTrackIndex(preference, reordered))
    }

    @Test
    fun semanticLanguageLabelAndRoleRestoreWhenProviderChangesTrackIds() {
        val preference = track(
            id = "old-id",
            language = "EN-us",
            label = "English SDH",
            roleFlags = 1_088,
        )
        val candidates = listOf(
            track(id = "new-plain", language = "en-us", label = "English"),
            track(id = "new-sdh", language = "en-US", label = "english sdh", roleFlags = 1_088),
        )

        assertEquals(1, bestSubtitleTrackIndex(preference, candidates))
    }

    @Test
    fun ambiguousLanguageOnlyPreferenceFallsBackToMedia3AutomaticSelection() {
        val preference = track(language = "en")
        val candidates = listOf(
            track(id = "one", language = "en"),
            track(id = "two", language = "en"),
        )

        assertNull(bestSubtitleTrackIndex(preference, candidates))
    }

    @Test
    fun preferredEnglishMatchesRegionalAndThreeLetterLanguageTags() {
        val candidates = listOf(
            track(id = "arabic", language = "ar"),
            track(id = "english", language = "en-US"),
            track(id = "english-three-letter", language = "eng"),
        )

        assertEquals(1, preferredSubtitleTrackIndex("en", candidates))
        assertEquals(1, preferredSubtitleTrackIndex("EN_us", candidates))
    }

    @Test
    fun preferredLanguageSelectionIsDeterministicAcrossMultipleCandidates() {
        val candidates = listOf(
            track(id = "english-first", language = "en-US"),
            track(id = "english-default", language = "en-GB", selectionFlags = 1),
            track(id = "english-last", language = "en-AU"),
        )

        assertEquals(1, preferredSubtitleTrackIndex("en", candidates))
        assertEquals(0, preferredSubtitleTrackIndex("en-US", candidates))
    }

    @Test
    fun seriesPreferenceAppliesToTheNextEpisode() {
        val series = preference(
            mediaId = "series:wire",
            kind = SubtitlePreferenceKind.EMBEDDED,
            track = track(language = "en"),
            changedAt = 200L,
        )

        assertEquals(series, resolvedSubtitlePreference(exact = null, series = series))
    }

    @Test
    fun newerSeriesOverrideReplacesAnOlderExactEmbeddedChoice() {
        val exact = preference(
            mediaId = "episode:one",
            kind = SubtitlePreferenceKind.EMBEDDED,
            track = track(language = "ar"),
            changedAt = 100L,
        )
        val series = preference(
            mediaId = "series:wire",
            kind = SubtitlePreferenceKind.EMBEDDED,
            track = track(language = "en"),
            changedAt = 200L,
        )

        assertEquals(series, resolvedSubtitlePreference(exact, series))
    }

    @Test
    fun exactDownloadedSubtitleNeverLeaksOrLosesToASeriesPolicy() {
        val exact = SubtitlePreference(
            namespace = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            mediaId = "episode:one",
            kind = SubtitlePreferenceKind.OPEN_SUBTITLES,
            resultId = "wire-episode-one",
            fileId = 42L,
            language = "en",
            format = SubtitleFormat.SRT,
            changedAt = 100L,
            eventId = "episode-download",
        )
        val series = preference(
            mediaId = "series:wire",
            kind = SubtitlePreferenceKind.OFF,
            changedAt = 200L,
        )

        assertEquals(exact, resolvedSubtitlePreference(exact, series))
        assertNull(resolvedSubtitlePreference(exact = null, series = exact.copy(mediaId = "series:wire")))
    }

    @Test
    fun unrelatedTracksDoNotReceiveAManualOverride() {
        assertNull(
            bestSubtitleTrackIndex(
                track(language = "ja", label = "Japanese"),
                listOf(track(language = "en", label = "English")),
            ),
        )
    }

    @Test
    fun syncedOpenSubtitlesPreferenceRehydratesFromSemanticIdsOnly() {
        val preference = SubtitlePreference(
            namespace = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            mediaId = "1:episode:seven",
            kind = SubtitlePreferenceKind.OPEN_SUBTITLES,
            resultId = "subtitle-result",
            fileId = 7L,
            language = "en",
            label = "Episode seven",
            format = SubtitleFormat.SRT,
            changedAt = 100L,
            eventId = "preference-event",
        )

        val result = requireNotNull(preference.openSubtitlesRestoreResult())

        assertEquals("subtitle-result", result.id)
        assertEquals(7L, result.fileId)
        assertEquals("subtitle-7.srt", result.fileName)
        assertEquals("en", result.language)
        assertFalse(result.fileName.contains('/'))
        assertFalse(result.fileName.contains("http"))
        assertEquals(true, preference.isAccountSyncable())
        assertEquals(false, preference.copy(format = SubtitleFormat.WEBVTT).isAccountSyncable())
    }

    @Test
    fun legacySelectionMigrationKeepsTheRequestedAccountAndExactMediaBoundary() {
        val selection = selection(mediaId = "episode:legacy", resultId = "legacy-result", fileId = 17L)

        val migrated = selection.toOpenSubtitlesPreference(
            namespace = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            mediaId = selection.mediaId,
            changedAt = 123L,
            eventId = "legacy-migration",
        )

        assertEquals("acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", migrated.namespace)
        assertEquals("episode:legacy", migrated.mediaId)
        assertEquals("legacy-result", migrated.resultId)
        assertEquals(17L, migrated.fileId)
        assertEquals(123L, migrated.changedAt)
        assertEquals("legacy-migration", migrated.eventId)
        val migrationEvent = legacySubtitlePreferenceEventId(
            "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            selection.mediaId,
            selection,
        )
        assertTrue(migrationEvent.startsWith("legacy:"))
        assertNotEquals(
            migrationEvent,
            legacySubtitlePreferenceEventId(
                "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                selection.mediaId,
                selection,
            ),
        )
    }

    @Test
    fun remoteReplacementRejectsFileAAndAppliesPreferenceBMetadataAndDelay() {
        val selectionA = selection(mediaId = "movie:one", resultId = "result-a", fileId = 21L)
        val preferenceB = SubtitlePreference(
            namespace = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            mediaId = selectionA.mediaId,
            kind = SubtitlePreferenceKind.OPEN_SUBTITLES,
            resultId = "result-b",
            fileId = 22L,
            language = "fr",
            label = "Remote B",
            format = SubtitleFormat.SRT,
            delayMs = 4_500L,
            changedAt = 200L,
            eventId = "remote-b",
        )
        val downloadedB = SubtitleDownloadArtifact(
            resultId = "provider-result-b",
            fileId = 22L,
            language = "unknown",
            label = "Provider label",
            format = SubtitleFormat.SRT,
            localFile = File("subtitle-b.srt"),
            text = "",
        )

        assertFalse(selectionA.canReuseFileFor(preferenceB))
        assertEquals(
            downloadedB.copy(
                resultId = "result-b",
                language = "fr",
                label = "Remote B",
                delayMs = 4_500L,
            ),
            downloadedB.reconciledWith(preferenceB),
        )
    }

    private fun track(
        id: String = "",
        language: String = "",
        label: String = "",
        roleFlags: Int = 0,
        selectionFlags: Int = 0,
    ) = SubtitleTrackDescriptor(
        trackId = id,
        language = language,
        label = label,
        mimeType = "text/vtt",
        roleFlags = roleFlags,
        selectionFlags = selectionFlags,
    )

    private fun preference(
        mediaId: String,
        kind: SubtitlePreferenceKind,
        track: SubtitleTrackDescriptor? = null,
        changedAt: Long,
    ) = SubtitlePreference(
        namespace = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        mediaId = mediaId,
        kind = kind,
        track = track,
        changedAt = changedAt,
        eventId = "$mediaId:$changedAt",
    )

    private fun selection(mediaId: String, resultId: String, fileId: Long) = SubtitleSelection(
        mediaId = mediaId,
        resultId = resultId,
        fileId = fileId,
        language = "en",
        label = "English",
        format = SubtitleFormat.SRT,
        localFile = File("subtitle-$fileId.srt"),
        delayMs = 0L,
    )
}
