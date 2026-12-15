package dev.mohamed.openiptv.ui

import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaCardArtworkSelectionTest {
    @Test
    fun liveCardsPreferBackdropBeforeLogo() {
        val channel = media(
            type = ContentType.LIVE,
            logoUrl = "https://cdn.example/channel-logo.png",
            backdropUrl = "https://cdn.example/channel-backdrop.jpg",
        )

        val artwork = channel.cardArtwork()

        assertEquals("https://cdn.example/channel-backdrop.jpg", artwork.model)
        assertEquals("https://cdn.example/channel-logo.png", artwork.backupModel)
    }

    @Test
    fun movieCardsPreferPosterLogoBeforeBackdrop() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "https://cdn.example/movie-poster.jpg",
            backdropUrl = "https://cdn.example/movie-backdrop.jpg",
        )

        val artwork = movie.cardArtwork()

        assertEquals("https://cdn.example/movie-poster.jpg", artwork.model)
        assertEquals("https://cdn.example/movie-backdrop.jpg", artwork.backupModel)
    }

    @Test
    fun seriesCardsPreferPosterLogoBeforeBackdrop() {
        val series = media(
            type = ContentType.SERIES,
            logoUrl = "https://cdn.example/series-poster.jpg",
            backdropUrl = "https://cdn.example/series-backdrop.jpg",
        )

        val artwork = series.cardArtwork()

        assertEquals("https://cdn.example/series-poster.jpg", artwork.model)
        assertEquals("https://cdn.example/series-backdrop.jpg", artwork.backupModel)
    }

    @Test
    fun nonLiveCardsFallBackToBackdropWhenPosterIsMissing() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "",
            backdropUrl = "https://cdn.example/movie-backdrop.jpg",
        )

        assertEquals("https://cdn.example/movie-backdrop.jpg", movie.cardArtworkUrl())
    }

    @Test
    fun nonLiveCardsFallBackToBackdropWhenPosterIsPlaceholder() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "N/A",
            backdropUrl = "https://cdn.example/movie-backdrop.jpg",
        )

        assertEquals("https://cdn.example/movie-backdrop.jpg", movie.cardArtworkUrl())
    }

    @Test
    fun nonLiveCardsPreferBackdropWhenLogoUrlLooksLikeLogoArtwork() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "https://cdn.example/art/clearlogo/movie-title.png",
            backdropUrl = "https://cdn.example/movie-backdrop.jpg",
        )

        val artwork = movie.cardArtwork()

        assertEquals("https://cdn.example/movie-backdrop.jpg", artwork.model)
        assertEquals("https://cdn.example/art/clearlogo/movie-title.png", artwork.backupModel)
        assertFalse(artwork.logoOnly)
        assertTrue(artwork.fitInFrame)
        assertEquals(16f / 9f, artwork.frameAspectRatio, 0.0001f)
    }

    @Test
    fun nonLiveCardsFitLogoArtworkWhenNoBackdropExists() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "https://cdn.example/art/logos/movie-title.png",
            backdropUrl = "",
        )

        val artwork = movie.cardArtwork()

        assertEquals("https://cdn.example/art/logos/movie-title.png", artwork.model)
        assertTrue(artwork.logoOnly)
        assertTrue(artwork.fitInFrame)
        assertEquals(16f / 9f, artwork.frameAspectRatio, 0.0001f)
    }

    @Test
    fun nonLiveCardsFitBackdropFallbackWhenLogoUrlLooksLandscape() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "https://cdn.example/landscape/movie.jpg",
            backdropUrl = "https://cdn.example/movie-poster-backup.jpg",
        )

        val artwork = movie.cardArtwork()

        assertEquals("https://cdn.example/movie-poster-backup.jpg", artwork.model)
        assertTrue(artwork.fitInFrame)
    }

    @Test
    fun nonLiveCardsKeepLogoWhenUrlLooksPoster() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "https://image.tmdb.org/t/p/w342/movie-poster.jpg",
            backdropUrl = "https://cdn.example/movie-backdrop.jpg",
        )

        assertEquals("https://image.tmdb.org/t/p/w342/movie-poster.jpg", movie.cardArtworkUrl())
    }

    @Test
    fun nonLiveCardsUseLandscapeFrameForBackdropFallbackArtwork() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "",
            backdropUrl = "https://cdn.example/backdrop/movie.jpg",
        )

        val artwork = movie.cardArtwork()

        assertEquals("https://cdn.example/backdrop/movie.jpg", artwork.model)
        assertTrue(artwork.fitInFrame)
        assertEquals(16f / 9f, artwork.frameAspectRatio, 0.0001f)
    }

    @Test
    fun nonLiveCardsUseLandscapeFrameForBackdropFieldEvenWhenUrlHasNoShapeHint() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "",
            backdropUrl = "https://image.tmdb.org/t/p/w780/abcdef.jpg",
        )

        val artwork = movie.cardArtwork()

        assertEquals("https://image.tmdb.org/t/p/w780/abcdef.jpg", artwork.model)
        assertTrue(artwork.fitInFrame)
        assertEquals(16f / 9f, artwork.frameAspectRatio, 0.0001f)
    }

    @Test
    fun nonLiveCardsCropPosterArtwork() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "https://cdn.example/poster/movie.jpg",
            backdropUrl = "https://cdn.example/backdrop/movie.jpg",
        )

        val artwork = movie.cardArtwork()

        assertEquals("https://cdn.example/poster/movie.jpg", artwork.model)
        assertFalse(artwork.fitInFrame)
    }

    @Test
    fun nonLiveCardsKeepUnknownLogoShapeForCompatibility() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "https://cdn.example/artwork/12345.jpg",
            backdropUrl = "https://cdn.example/movie-backdrop.jpg",
        )

        val artwork = movie.cardArtwork()

        assertEquals("https://cdn.example/artwork/12345.jpg", artwork.model)
        assertEquals("https://cdn.example/movie-backdrop.jpg", artwork.backupModel)
    }

    @Test
    fun artworkShapeHintsReadCommonPathSegments() {
        assertEquals(ArtworkShapeHint.Landscape, "https://cdn.example/fanart/movie.jpg".artworkShapeHint())
        assertEquals(ArtworkShapeHint.Landscape, "https://cdn.example/fan-art/movie.jpg".artworkShapeHint())
        assertEquals(ArtworkShapeHint.Poster, "https://cdn.example/covers/movie.jpg".artworkShapeHint())
        assertEquals(ArtworkShapeHint.Logo, "https://cdn.example/art/clearlogo/movie.png".artworkShapeHint())
        assertEquals(ArtworkShapeHint.Logo, "https://cdn.example/movie-logo.png".artworkShapeHint())
        assertEquals(ArtworkShapeHint.Logo, "https://cdn.example/thumbnail/movie-logo.png".artworkShapeHint())
        assertEquals(ArtworkShapeHint.Logo, "https://cdn.example/thumb/logos/movie.png".artworkShapeHint())
        assertEquals(ArtworkShapeHint.Landscape, "https://cdn.example/backdrop/movie-logo.jpg".artworkShapeHint())
        assertEquals(ArtworkShapeHint.Poster, "https://cdn.example/poster/movie-logo.jpg".artworkShapeHint())
        assertEquals(ArtworkShapeHint.Unknown, "https://image.tmdb.org/t/p/w780/movie.jpg".artworkShapeHint())
        assertEquals(ArtworkShapeHint.Unknown, "https://cdn.example/images/movie.jpg".artworkShapeHint())
        assertEquals(ArtworkShapeHint.Unknown, "https://cdn.example/images/the-lego-movie.jpg".artworkShapeHint())
    }

    @Test
    fun liveCardsFallBackToLogoWhenBackdropIsPlaceholder() {
        val channel = media(
            type = ContentType.LIVE,
            logoUrl = "https://cdn.example/channel-logo.png",
            backdropUrl = "none",
        )

        val artwork = channel.cardArtwork()

        assertEquals("https://cdn.example/channel-logo.png", artwork.model)
        assertTrue(artwork.logoOnly)
    }

    @Test
    fun detailBackdropsUseBackdropBeforeLogo() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "https://cdn.example/movie-logo.png",
            backdropUrl = "https://cdn.example/movie-backdrop.jpg",
        )

        val artwork = movie.backdropArtwork()

        assertEquals("https://cdn.example/movie-backdrop.jpg", artwork.model)
        assertFalse(artwork.logoOnly)
    }

    @Test
    fun detailBackdropsFallBackToFittedLogoWhenBackdropIsPlaceholder() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "https://cdn.example/movie-logo.png",
            backdropUrl = "https://",
        )

        val artwork = movie.backdropArtwork()

        assertEquals("https://cdn.example/movie-logo.png", artwork.model)
        assertTrue(artwork.logoOnly)
    }

    @Test
    fun browseBackdropsCropPosterFallbacksInsteadOfShrinkingThemLikeLogos() {
        val movie = media(
            type = ContentType.MOVIE,
            logoUrl = "https://cdn.example/poster/movie.jpg",
            backdropUrl = "",
        )

        val artwork = movie.backdropArtwork()

        assertEquals("https://cdn.example/poster/movie.jpg", artwork.model)
        assertFalse(artwork.logoOnly)
        assertFalse(artwork.fitInFrame)
        assertEquals(16f / 9f, artwork.frameAspectRatio, 0.0001f)
    }

    @Test
    fun episodeThumbnailsPreferEpisodeImage() {
        val artwork = episode(imageUrl = "https://cdn.example/episode.jpg")
            .thumbnailArtwork(series(backdropUrl = "https://cdn.example/series-backdrop.jpg"))

        assertEquals("https://cdn.example/episode.jpg", artwork.model)
        assertEquals("https://cdn.example/series-backdrop.jpg", artwork.backupModel)
        assertEquals(mapOf("User-Agent" to "Episode UA"), artwork.headers)
        assertEquals(mapOf("User-Agent" to "Series UA"), artwork.backupHeaders)
        assertFalse(artwork.logoOnly)
        assertFalse(artwork.fitInFrame)
        assertFalse(artwork.backupLogoOnly)
    }

    @Test
    fun episodeThumbnailsFitPosterShapedEpisodeImages() {
        val artwork = episode(imageUrl = "https://cdn.example/poster/episode.jpg")
            .thumbnailArtwork(series(backdropUrl = "https://cdn.example/series-backdrop.jpg"))

        assertEquals("https://cdn.example/poster/episode.jpg", artwork.model)
        assertEquals(mapOf("User-Agent" to "Episode UA"), artwork.headers)
        assertFalse(artwork.logoOnly)
        assertTrue(artwork.fitInFrame)
    }

    @Test
    fun episodeThumbnailsPreferSeriesBackdropWhenEpisodeImageLooksLikeLogo() {
        val artwork = episode(imageUrl = "https://cdn.example/clearlogo/episode-title.png")
            .thumbnailArtwork(series(backdropUrl = "https://cdn.example/series-backdrop.jpg"))

        assertEquals("https://cdn.example/series-backdrop.jpg", artwork.model)
        assertEquals("https://cdn.example/clearlogo/episode-title.png", artwork.backupModel)
        assertEquals(mapOf("User-Agent" to "Series UA"), artwork.headers)
        assertEquals(mapOf("User-Agent" to "Episode UA"), artwork.backupHeaders)
        assertFalse(artwork.logoOnly)
        assertFalse(artwork.fitInFrame)
        assertTrue(artwork.backupLogoOnly)
        assertTrue(artwork.backupFitInFrame)
    }

    @Test
    fun episodeThumbnailsFitLogoEpisodeImagesWhenNoSeriesBackdropExists() {
        val artwork = episode(imageUrl = "https://cdn.example/logos/episode-title.png")
            .thumbnailArtwork(series(logoUrl = "https://cdn.example/series-logo.png"))

        assertEquals("https://cdn.example/logos/episode-title.png", artwork.model)
        assertEquals("https://cdn.example/series-logo.png", artwork.backupModel)
        assertEquals(mapOf("User-Agent" to "Episode UA"), artwork.headers)
        assertEquals(mapOf("User-Agent" to "Series UA"), artwork.backupHeaders)
        assertTrue(artwork.logoOnly)
        assertTrue(artwork.fitInFrame)
        assertTrue(artwork.backupLogoOnly)
        assertTrue(artwork.backupFitInFrame)
    }

    @Test
    fun episodeThumbnailsUseSeriesLogoBackupWhenNoBackdropExists() {
        val artwork = episode(imageUrl = "https://cdn.example/episode.jpg")
            .thumbnailArtwork(series(logoUrl = "https://cdn.example/series-logo.png"))

        assertEquals("https://cdn.example/episode.jpg", artwork.model)
        assertEquals("https://cdn.example/series-logo.png", artwork.backupModel)
        assertFalse(artwork.logoOnly)
        assertTrue(artwork.backupLogoOnly)
        assertTrue(artwork.backupFitInFrame)
    }

    @Test
    fun episodeThumbnailsUseSeriesBackdropWhenEpisodeImageIsMissing() {
        val artwork = episode(imageUrl = "")
            .thumbnailArtwork(
                series(
                    logoUrl = "https://cdn.example/series-logo.png",
                    backdropUrl = "https://cdn.example/series-backdrop.jpg",
                ),
            )

        assertEquals("https://cdn.example/series-backdrop.jpg", artwork.model)
        assertEquals("https://cdn.example/series-logo.png", artwork.backupModel)
        assertEquals(mapOf("User-Agent" to "Series UA"), artwork.headers)
        assertEquals(mapOf("User-Agent" to "Series UA"), artwork.backupHeaders)
        assertFalse(artwork.logoOnly)
        assertTrue(artwork.backupLogoOnly)
        assertTrue(artwork.backupFitInFrame)
    }

    @Test
    fun episodeThumbnailsUseSeriesLogoWhenEpisodeImageIsPlaceholder() {
        val artwork = episode(imageUrl = "N/A")
            .thumbnailArtwork(series(logoUrl = "https://cdn.example/series-logo.png", backdropUrl = "none"))

        assertEquals("https://cdn.example/series-logo.png", artwork.model)
        assertEquals(mapOf("User-Agent" to "Series UA"), artwork.headers)
        assertTrue(artwork.logoOnly)
    }

    @Test
    fun liveFallbackLabelsUseTheChannelMonogramNotItsNumber() {
        val channel = media(
            type = ContentType.LIVE,
            name = "[FHD] BBC News",
            channelNumber = 42,
        )

        assertEquals("BBC", channel.artworkFallbackLabel())
        assertEquals("SS", channel.artworkFallbackLabel(displayTitle = "Sky Sports Main Event"))
    }

    @Test
    fun fallbackLabelsIgnoreQualityTagsAndPunctuation() {
        val movie = media(
            type = ContentType.MOVIE,
            name = "[4K UHD] S.H.I.E.L.D.",
        )

        assertEquals("SH", movie.artworkFallbackLabel())
    }

    @Test
    fun fallbackLabelsUseTwoCharactersForSingleWordTitles() {
        val movie = media(
            type = ContentType.MOVIE,
            name = "Dune",
        )

        assertEquals("DU", movie.artworkFallbackLabel())
    }

    @Test
    fun fallbackLabelsUseContentTypeDefaultWhenOnlyTagsRemain() {
        val movie = media(
            type = ContentType.MOVIE,
            name = "[4K UHD]",
        )

        assertEquals("MV", movie.artworkFallbackLabel())
    }

    @Test
    fun episodeFallbackLabelsAvoidUnknownEpisodeZero() {
        val label = episode(imageUrl = "", episodeNumber = 0, name = "[HD] Pilot").thumbnailFallbackLabel()

        assertEquals("PI", label)
    }

    @Test
    fun episodeRowTitlesAvoidUnknownEpisodeZero() {
        assertEquals("E4 · Pilot", episode(imageUrl = "", episodeNumber = 4, name = "Pilot").rowTitle())
        assertEquals("Pilot", episode(imageUrl = "", episodeNumber = 0, name = "Pilot").rowTitle())
    }

    @Test
    fun fallbackLayoutCompactsForDenseTileFrames() {
        val tiny = artworkFallbackLayout(maxWidth = 130.dp, maxHeight = 73.dp)
        val compact = artworkFallbackLayout(maxWidth = 170.dp, maxHeight = 120.dp)
        val regular = artworkFallbackLayout(maxWidth = 220.dp, maxHeight = 180.dp)

        assertTrue(tiny.tiny)
        assertEquals(20.dp, tiny.iconSize)
        assertFalse(compact.tiny)
        assertEquals(28.dp, compact.iconSize)
        assertEquals(36.dp, regular.iconSize)
    }

    @Test
    fun compactFallbackLayoutAdaptsToGuideLogoAndEpisodeThumbnailFrames() {
        val guideLogo = compactArtworkFallbackLayout(maxWidth = 52.dp, maxHeight = 52.dp)
        val episodeThumbnail = compactArtworkFallbackLayout(maxWidth = 130.dp, maxHeight = 72.dp)
        val regularLogo = compactArtworkFallbackLayout(maxWidth = 96.dp, maxHeight = 96.dp)

        assertTrue(guideLogo.tiny)
        assertEquals(14.dp, guideLogo.iconSize)
        assertTrue(episodeThumbnail.tiny)
        assertEquals(16.dp, episodeThumbnail.iconSize)
        assertFalse(regularLogo.tiny)
        assertEquals(18.dp, regularLogo.iconSize)
    }

    @Test
    fun logoArtworkPaddingAdaptsToTileFrameSize() {
        assertEquals(8.dp, artworkLogoPadding(maxWidth = 130.dp, maxHeight = 73.dp))
        assertEquals(12.dp, artworkLogoPadding(maxWidth = 160.dp, maxHeight = 100.dp))
        assertEquals(18.dp, artworkLogoPadding(maxWidth = 235.dp, maxHeight = 132.dp))
        assertEquals(24.dp, artworkLogoPadding(maxWidth = 205.dp, maxHeight = 307.dp))
    }

    @Test
    fun episodeCardsUseLandscapeArtworkRatio() {
        assertEquals(16f / 9f, media(type = ContentType.LIVE).cardArtworkAspectRatio(), 0.0001f)
        assertEquals(16f / 9f, media(type = ContentType.EPISODE).cardArtworkAspectRatio(), 0.0001f)
        assertEquals(2f / 3f, media(type = ContentType.MOVIE).cardArtworkAspectRatio(), 0.0001f)
        assertEquals(2f / 3f, media(type = ContentType.SERIES).cardArtworkAspectRatio(), 0.0001f)
        assertEquals(
            16f / 9f,
            media(type = ContentType.MOVIE, backdropUrl = "https://cdn.example/backdrop/movie.jpg").cardArtworkAspectRatio(),
            0.0001f,
        )
    }

    private fun media(
        type: ContentType,
        logoUrl: String = "",
        backdropUrl: String = "",
        name: String = "Artwork",
        channelNumber: Int? = null,
    ): MediaEntry =
        MediaEntry(
            id = "1:${type.name.lowercase()}:artwork",
            providerId = 1L,
            remoteId = "artwork",
            type = type,
            name = name,
            logoUrl = logoUrl,
            backdropUrl = backdropUrl,
            channelNumber = channelNumber,
        )

    private fun episode(imageUrl: String, episodeNumber: Int = 1, name: String = "Episode"): Episode =
        Episode(
            id = "episode:artwork",
            providerId = 1L,
            seriesRemoteId = "series:artwork",
            seasonNumber = 1,
            episodeNumber = episodeNumber,
            name = name,
            streamUrl = "https://stream.example/episode.mp4",
            imageUrl = imageUrl,
            headers = mapOf("User-Agent" to "Episode UA"),
        )

    private fun series(logoUrl: String = "", backdropUrl: String = ""): MediaEntry =
        MediaEntry(
            id = "series:artwork",
            providerId = 1L,
            remoteId = "series-artwork",
            type = ContentType.SERIES,
            name = "Series",
            logoUrl = logoUrl,
            backdropUrl = backdropUrl,
            headers = mapOf("User-Agent" to "Series UA"),
        )
}
