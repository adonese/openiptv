package dev.mohamed.openiptv.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoQualityTest {
    @Test
    fun manifestQualityDescribesAvailableSourceQualityWithDistinctEvidence() {
        val entry = media("Channel", declaredMediaTechnicalMetadata(frameRateFPS = 25.0, source = "PROVIDER")).copy(
            observedVideoWidth = 3840, observedVideoHeight = 2160,
            videoTrackObservedAt = System.currentTimeMillis(), videoTrackVerificationScope = MEDIA3_MANIFEST_SOURCE,
        )
        assertEquals("4K", entry.videoQualityBadgeLabel())
        assertEquals("Up to 4K UHD", entry.videoQualityDetailLabel())
        assertEquals(VideoQualityEvidence.MANIFEST_ADVERTISED, entry.mediaTechnicalInfo()?.qualityEvidence)
        assertNull(entry.mediaTechnicalInfo()?.frameRateFPS)
    }

    @Test
    fun previewOverridesDeclaredResolutionWithoutMixingInDeclaredFrameRateAndExpires() {
        val entry = media("Channel", declaredMediaTechnicalMetadata(
            width = 3840, height = 2160, frameRateFPS = 60.0, source = "PROVIDER",
        )).copy(
            observedVideoWidth = 1280, observedVideoHeight = 720,
            videoTrackObservedAt = System.currentTimeMillis(),
            videoTrackVerificationScope = MEDIA3_PREVIEW_SOURCE,
        )
        assertEquals("HD", entry.videoQualityBadgeLabel())
        assertEquals("Preview: HD · 1280 × 720", entry.technicalInfoDetailLabel())
        assertNull(entry.mediaTechnicalInfo()?.frameRateFPS)
        val expired = entry.copy(videoTrackObservedAt = System.currentTimeMillis() - PREVIEW_VIDEO_OBSERVATION_TTL_MS - 1_000)
        assertEquals("4K", expired.videoQualityBadgeLabel())
        assertEquals(60.0, expired.mediaTechnicalInfo()?.frameRateFPS)
        assertNull(expired.copy(metadata = emptyMap()).videoQualityBadgeLabel())
    }

    @Test
    fun observedTrackDimensionsUseCompactBadgesAndReadableDetailLabels() {
        val fourK = media("Ordinary feature").copy(
            observedVideoWidth = 3_840,
            observedVideoHeight = 2_160,
            videoTrackObservedAt = 1L,
            videoTrackVerificationScope = "MEDIA3_SELECTED_TRACK",
        )
        val fullHd = media("Ordinary news").copy(
            observedVideoWidth = 1_920,
            observedVideoHeight = 1_080,
            videoTrackObservedAt = 1L,
            videoTrackVerificationScope = "MEDIA3_SELECTED_TRACK",
        )

        assertEquals("4K", fourK.videoQualityBadgeLabel())
        assertEquals("4K UHD", fourK.videoQualityDetailLabel())
        assertEquals("FHD", fullHd.videoQualityBadgeLabel())
        assertEquals("Full HD", fullHd.videoQualityDetailLabel())
    }

    @Test
    fun titlesAndProviderMetadataAreNeverPresentedAsQualityEvidence() {
        assertNull(media("Ordinary movie").videoQualityBadgeLabel())
        assertNull(media("4K UHD MAX - Feature").videoQualityBadgeLabel())
        assertNull(
            media(
                name = "Feature FHD",
                metadata = mapOf("presentation:tags" to "4K|AR", "video_height" to "2160"),
            ).videoQualityBadgeLabel(),
        )
    }

    @Test
    fun structuredDeclaredDimensionsAndBytesAreAvailableBeforePlayback() {
        val metadata = declaredMediaTechnicalMetadata(
            width = 3_840,
            height = 2_160,
            fileSizeBytes = 8_250_000_000L,
            source = "XTREAM_VOD_INFO",
        )
        val entry = media("Ordinary feature", metadata)

        assertEquals(VideoQualityEvidence.DECLARED_DIMENSIONS, entry.mediaTechnicalInfo()?.qualityEvidence)
        assertEquals("4K", entry.videoQualityBadgeLabel())
        assertEquals("4K · 8.25 GB", entry.technicalInfoCompactLabel())
        assertEquals("4K UHD · 3840 × 2160 · 8.25 GB", entry.technicalInfoDetailLabel())
        assertEquals("w=3840;h=2160;q=UHD_4K;b=8250000000", entry.technicalInfoIdentityKey())
    }

    @Test
    fun measuredFrameRateIsSurfacedOnCardsAndDetails() {
        val entry = media(
            "Ordinary episode",
            declaredMediaTechnicalMetadata(
                width = 1_920,
                height = 1_080,
                frameRateFPS = 24_000.0 / 1_001.0,
                fileSizeBytes = 1_500_000_000L,
                source = "FFPROBE",
                scope = MediaTechnicalScope.EPISODE,
            ),
        )

        assertEquals("FHD · 23.98 fps · 1.5 GB", entry.technicalInfoCompactLabel())
        assertEquals("Full HD · 1920 × 1080 · 23.98 fps · 1.5 GB", entry.technicalInfoDetailLabel())
        assertEquals(
            "w=1920;h=1080;q=FULL_HD;fps=23.976;b=1500000000",
            entry.technicalInfoIdentityKey(),
        )
    }

    @Test
    fun observedDimensionsOverrideEvenAHigherDeclaredTier() {
        val entry = media(
            "Ordinary feature",
            declaredMediaTechnicalMetadata(
                width = 3_840,
                height = 2_160,
                fileSizeBytes = 2_000_000_000L,
                source = "XTREAM_VOD_INFO",
            ),
        ).copy(
            observedVideoWidth = 1_280,
            observedVideoHeight = 720,
            videoTrackObservedAt = 1L,
            videoTrackVerificationScope = "MEDIA3_SELECTED_TRACK",
        )

        assertEquals(VideoQualityEvidence.MEDIA3_OBSERVED, entry.mediaTechnicalInfo()?.qualityEvidence)
        assertEquals("HD", entry.videoQualityBadgeLabel())
        assertEquals(2_000_000_000L, entry.mediaTechnicalInfo()?.fileSizeBytes)
    }

    @Test
    fun explicitStructuredQualityWorksWithoutInventingDimensions() {
        val entry = media(
            "Ordinary feature",
            declaredMediaTechnicalMetadata(quality = "1080p", source = "PROVIDER_API"),
        )

        assertEquals(VideoQualityEvidence.DECLARED_QUALITY, entry.mediaTechnicalInfo()?.qualityEvidence)
        assertEquals("FHD", entry.videoQualityBadgeLabel())
        assertNull(entry.mediaTechnicalInfo()?.resolutionLabel)
    }

    @Test
    fun episodeAggregateScopeIsCompactOnCardsAndQualifiedInDetails() {
        val entry = media(
            "Ordinary series",
            declaredMediaTechnicalMetadata(
                width = 3_840,
                height = 2_160,
                source = "XTREAM_SERIES_INFO",
                scope = MediaTechnicalScope.EPISODE_AGGREGATE,
            ),
        ).copy(type = ContentType.SERIES)

        assertEquals("4K", entry.videoQualityBadgeLabel())
        assertEquals("Up to 4K UHD", entry.videoQualityDetailLabel())
        assertEquals("4K", entry.technicalInfoCompactLabel())
    }

    @Test
    fun byteFormattingKeepsIntegerZerosAndRejectsImplausibleValues() {
        val hundredBytes = media(
            "Small sample",
            declaredMediaTechnicalMetadata(fileSizeBytes = 100L, source = "TEST"),
        )
        val hundredMegabytes = media(
            "100 MB sample",
            declaredMediaTechnicalMetadata(fileSizeBytes = 100_000_000L, source = "TEST"),
        )
        val hundredTwentyMegabytes = media(
            "120 MB sample",
            declaredMediaTechnicalMetadata(fileSizeBytes = 120_000_000L, source = "TEST"),
        )
        val oneGigabyte = media(
            "1 GB sample",
            declaredMediaTechnicalMetadata(fileSizeBytes = 1_000_000_000L, source = "TEST"),
        )
        val fractionalGigabytes = media(
            "1.25 GB sample",
            declaredMediaTechnicalMetadata(fileSizeBytes = 1_250_000_000L, source = "TEST"),
        )
        val tooLarge = media(
            "Impossible sample",
            declaredMediaTechnicalMetadata(
                fileSizeBytes = 1_125_899_906_842_625L,
                source = "TEST",
            ),
        )

        assertEquals("100 B", hundredBytes.technicalInfoCompactLabel())
        assertEquals("100 MB", hundredMegabytes.technicalInfoCompactLabel())
        assertEquals("120 MB", hundredTwentyMegabytes.technicalInfoCompactLabel())
        assertEquals("1 GB", oneGigabyte.technicalInfoCompactLabel())
        assertEquals("1.25 GB", fractionalGigabytes.technicalInfoCompactLabel())
        assertNull(tooLarge.mediaTechnicalInfo())
    }

    @Test
    fun selectedPlayerDimensionsUseExactResolutionLabels() {
        assertEquals(VideoQualityTier.UHD_4K, videoQualityTierForDimensions(3_840, 2_160))
        assertEquals("2160p · 4K", playerVideoQualityLabel(width = 3_840, height = 2_160))
        assertEquals("1080p", playerVideoQualityLabel(width = 1_920, height = 1_080))
        assertEquals("720p", playerVideoQualityLabel(width = 1_280, height = 720))
    }

    @Test
    fun seriesDetailsUseOnlyAnObservedEpisodeTrack() {
        val show = media("Ordinary series").copy(
            type = ContentType.SERIES,
            observedVideoWidth = 3_840,
            observedVideoHeight = 2_160,
            videoTrackObservedAt = 1L,
            videoTrackVerificationScope = "MEDIA3_EPISODE_SELECTED_TRACK",
        )
        val details = SeriesDetails(
            series = show,
            seasons = mapOf(
                1 to listOf(
                    Episode(
                        id = "episode:1",
                        providerId = 1,
                        seriesRemoteId = show.remoteId,
                        seasonNumber = 1,
                        episodeNumber = 1,
                        name = "4K-MAX - Pilot",
                        streamUrl = "",
                    ),
                ),
            ),
        )

        assertEquals("Up to 4K UHD", details.videoQualityDetailLabel())
    }

    @Test
    fun seriesSummaryUsesHighestKnownEpisodeQualityAndOnlyACompleteSizeRange() {
        val show = media("Ordinary series").copy(type = ContentType.SERIES)
        fun episode(number: Int, width: Int, height: Int, bytes: Long?) = Episode(
            id = "episode:$number",
            providerId = 1,
            seriesRemoteId = show.remoteId,
            seasonNumber = 1,
            episodeNumber = number,
            name = "Episode $number",
            streamUrl = "",
            metadata = declaredMediaTechnicalMetadata(
                width = width,
                height = height,
                fileSizeBytes = bytes,
                source = "XTREAM_SERIES_INFO",
            ),
        )
        val complete = SeriesDetails(
            series = show,
            seasons = mapOf(1 to listOf(
                episode(1, 1_920, 1_080, 1_000_000_000L),
                episode(2, 3_840, 2_160, 2_000_000_000L),
            )),
        )
        val incomplete = complete.copy(
            seasons = mapOf(1 to listOf(
                episode(1, 1_920, 1_080, 1_000_000_000L),
                episode(2, 3_840, 2_160, null),
            )),
        )

        assertEquals("Up to 4K UHD", complete.mediaTechnicalInfo()?.qualityDetailLabel)
        assertEquals("1 GB–2 GB / episode", complete.mediaTechnicalInfo()?.fileSizeLabel)
        assertNull(incomplete.mediaTechnicalInfo()?.fileSizeLabel)
        assertTrue(complete.technicalInfoDetailLabel().orEmpty().contains("Up to 4K UHD"))
    }

    @Test
    fun seriesSummaryRetainsMeasuredFrameRateWhenNativeEpisodesHaveTheSameResolution() {
        val measuredSeries = media(
            "Measured series",
            declaredMediaTechnicalMetadata(
                width = 1_920,
                height = 1_080,
                frameRateFPS = 30.0,
                source = "FFPROBE",
                scope = MediaTechnicalScope.EPISODE_AGGREGATE,
            ),
        ).copy(type = ContentType.SERIES)
        val nativeEpisode = Episode(
            id = "native-episode",
            providerId = 1,
            seriesRemoteId = measuredSeries.remoteId,
            seasonNumber = 1,
            episodeNumber = 1,
            name = "Native episode",
            streamUrl = "",
            metadata = declaredMediaTechnicalMetadata(
                width = 1_920,
                height = 1_080,
                source = "XTREAM_SERIES_INFO",
                scope = MediaTechnicalScope.EPISODE,
            ),
        )

        val details = SeriesDetails(
            series = measuredSeries,
            seasons = mapOf(1 to listOf(nativeEpisode)),
        )

        assertEquals(
            "Up to Full HD · 1920 × 1080 · 30 fps",
            details.technicalInfoDetailLabel(),
        )
    }

    @Test
    fun seriesSummaryDoesNotTreatAParentFileSizeAsAnEpisodeSize() {
        val show = media(
            "Ordinary series",
            declaredMediaTechnicalMetadata(
                fileSizeBytes = 9_000_000_000L,
                source = "PROVIDER_API",
                scope = MediaTechnicalScope.EPISODE_AGGREGATE,
            ),
        ).copy(type = ContentType.SERIES)

        assertNull(SeriesDetails(series = show, seasons = emptyMap()).mediaTechnicalInfo())
    }

    private fun media(name: String, metadata: Map<String, String> = emptyMap()) = MediaEntry(
        id = name,
        providerId = 1,
        remoteId = name,
        type = ContentType.MOVIE,
        name = name,
        metadata = metadata,
    )
}
