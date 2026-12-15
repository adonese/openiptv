package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeriesVersionsPresentationTest {
    private val series = MediaEntry("series:lost", 7L, "lost", ContentType.SERIES, name = "FHD - Lost")

    @Test
    fun upstreamProviderNameWinsOverSharedLocalCatalogProfile() {
        val labels = mapOf(7L to "My catalog")
        assertEquals("North library", seriesVersionProviderLabel(series.copy(metadata = mapOf(
            "openiptv:server_provider_name" to " North library ", "openiptv:server_provider_id" to "3",
        )), labels))
        assertEquals("My catalog · Source 3", seriesVersionProviderLabel(series.copy(metadata = mapOf(
            "openiptv:server_provider_name" to " ", "openiptv:server_provider_id" to "3",
        )), labels))
        assertEquals("My catalog", seriesVersionProviderLabel(series, labels))
        assertEquals("Provider", seriesVersionProviderLabel(series, emptyMap()))
    }

    @Test
    fun titleQualityDoesNotTurnIntoVideoEvidenceAndObservedResolutionWins() {
        assertEquals("Not reported", searchEditionQualityLabel(series))
        assertNull(seriesVersionQualityEvidence(series))
        val reported = series.copy(metadata = declaredMediaTechnicalMetadata(width = 1920, height = 1080, source = "XTREAM_SERIES_INFO"))
        assertTrue(searchEditionQualityLabel(reported).contains("1920 × 1080"))
        assertEquals("Provider reported", seriesVersionQualityEvidence(reported))
        val observed = reported.copy(observedVideoWidth = 1280, observedVideoHeight = 720,
            videoTrackVerificationScope = "MEDIA3_PLAYBACK", videoTrackObservedAt = 1L)
        assertTrue(searchEditionQualityLabel(observed).contains("1280 × 720"))
        assertFalse(searchEditionQualityLabel(observed).contains("1080"))
        assertEquals("Video observed", seriesVersionQualityEvidence(observed))
    }

    @Test
    fun versionRowsListOnlyReportedFacts() {
        assertTrue(reportedVersionFacts(series, seriesVersionQualityEvidence(series)).isEmpty())
        val reported = series.copy(metadata = declaredMediaTechnicalMetadata(width = 1920, height = 1080, source = "XTREAM_SERIES_INFO"))
        val facts = reportedVersionFacts(reported, seriesVersionQualityEvidence(reported))
        assertEquals(listOf("Quality"), facts.map(VersionFactUi::label))
        assertTrue(facts.single().value.contains("1920 × 1080"))
        assertEquals("Provider reported", facts.single().evidence)
        assertFalse(facts.any { it.value == "Not reported" })
    }

    @Test
    fun versionBackRestoreWaitsForVersionsIndependentlyOfEpisodes() {
        val key = seriesVersionFocusKey("series:other")
        assertFalse(shouldDiscardDetailsJourneyFocus(key, emptySet(), episodesLoading = false, versionsLoading = true))
        assertTrue(shouldDiscardDetailsJourneyFocus(key, emptySet(), episodesLoading = true, versionsLoading = false))
        assertFalse(shouldDiscardDetailsJourneyFocus(key, setOf(key), episodesLoading = false, versionsLoading = false))
        assertFalse(shouldDiscardDetailsJourneyFocus(null, emptySet(), episodesLoading = false, versionsLoading = false))
    }

    @Test
    fun episodeBackRestoreStillUsesItsOwnLoadingState() {
        val key = "episode:pilot"
        assertFalse(shouldDiscardDetailsJourneyFocus(key, emptySet(), episodesLoading = true, versionsLoading = false))
        assertTrue(shouldDiscardDetailsJourneyFocus(key, emptySet(), episodesLoading = false, versionsLoading = true))
        assertFalse(shouldDiscardDetailsJourneyFocus(key, setOf(key), episodesLoading = false, versionsLoading = false))
    }
}
