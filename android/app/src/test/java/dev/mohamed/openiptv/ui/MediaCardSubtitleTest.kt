package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaCardSubtitleTest {
    @Test
    fun subtitleUsesCurrentProgramTitleWhenAvailable() {
        val channel = media(type = ContentType.LIVE, genre = "News")
        val program = program(title = "Morning Headlines")

        assertEquals("Morning Headlines", channel.cardSubtitle(program))
    }

    @Test
    fun subtitleBuildsMovieMetadataWhenGenreIsSparse() {
        val movie = media(
            type = ContentType.MOVIE,
            genre = "Drama",
            year = 2024,
            rating = 8.25,
            durationMs = 125 * 60_000L,
        )

        // Provider ratings carry no vote counts, so cards leave them to About.
        assertEquals("2024 · Drama · 2h 5m", movie.cardSubtitle(program = null))
    }

    @Test
    fun subtitleShowsAtMostTwoGenresInOneStyle() {
        assertEquals("2021 · Comedy / Drama", media(type = ContentType.SERIES, genre = "Comedy, Drama", year = 2021).cardSubtitle(program = null))
        assertEquals(
            "Drama / Action & Adventure",
            media(type = ContentType.SERIES, genre = "Drama / Action & Adventure / Comedy / Mystery").cardSubtitle(program = null),
        )
        assertEquals("Crime / drama", displayGenres(" Crime |drama| Drama ; Thriller"))
        assertEquals("Sci-Fi & Fantasy", displayGenres("Sci-Fi & Fantasy"))
        assertEquals("", displayGenres("  "))
    }

    @Test
    fun collectionLabelsReadProviderSuperscriptsAsPlainText() {
        assertEquals("Apple+ Kids", "APPLE+ KIDS ⁴ᴷ ³⁸⁴⁰ᴾ ᴰᵒˡᵇʸ ⱽᶦˢᶦᵒⁿ".viewerCollectionLabel())
        assertEquals("Netflix Series", "NETFLIX SERIES ᴰᴼᴸᴮʸ ᴬᵁᴰᴵᴼ".viewerCollectionLabel())
        assertEquals("NETFLIX SERIES", "NETFLIX  SERIES".viewerCollectionLabel())
        assertEquals("مسلسلات عربية", "⁴ᴷ ³⁸⁴⁰ᴾ ᴰᴼᴸᴮʸ ᴬᵁᴰᴵᴼ مسلسلات عربية".viewerCollectionLabel())
        assertEquals("Germany Prime", "GERMANY PRIME ⁴ᴷ ³⁸⁴⁰ᴾ".viewerCollectionLabel())
        assertEquals("NEWS", "NEWS".viewerCollectionLabel())
    }

    @Test
    fun subtitleUsesReleaseDateYearWhenExplicitYearIsMissing() {
        val movie = media(
            type = ContentType.MOVIE,
            genre = "Thriller",
            releaseDate = "2023-11-03",
        )

        assertEquals("2023 · Thriller", movie.cardSubtitle(program = null))
        assertEquals("2023", movie.cardYearLabel())
    }

    @Test
    fun subtitlePrefersExplicitYearOverReleaseDateYear() {
        val movie = media(
            type = ContentType.MOVIE,
            genre = "Action",
            year = 2021,
            releaseDate = "2020-04-02",
        )

        assertEquals("2021 · Action", movie.cardSubtitle(program = null))
        assertEquals("2021", movie.cardYearLabel())
    }

    @Test
    fun subtitleIgnoresReleaseDatesWithoutPlausibleYear() {
        val movie = media(
            type = ContentType.MOVIE,
            genre = "Documentary",
            releaseDate = "soon",
        )

        assertEquals("Documentary", movie.cardSubtitle(program = null))
        assertEquals(null, movie.cardYearLabel())
    }

    @Test
    fun subtitleIncludesLiveCatchupAvailability() {
        val channel = media(
            type = ContentType.LIVE,
            genre = "Sports",
            hasCatchup = true,
            catchupDays = 3,
        )

        assertEquals("Sports · Catch-up 3 days", channel.cardSubtitle(program = null))
        assertEquals("Sports · Catch-up 1 day", channel.copy(catchupDays = 1).cardSubtitle(program = null))
    }

    @Test
    fun subtitleFallsBackToContentTypeWhenMetadataIsMissing() {
        val series = media(type = ContentType.SERIES)

        assertEquals("Series", series.cardSubtitle(program = null))
    }

    @Test
    fun subtitleIgnoresBlankProgramTitle() {
        val channel = media(type = ContentType.LIVE, genre = "Kids")
        val program = program(title = "   ")

        assertEquals("Kids", channel.cardSubtitle(program))
    }

    @Test
    fun resumeProgressUsesKnownDuration() {
        assertEquals(
            0.25f,
            media(type = ContentType.MOVIE, durationMs = 120_000L, resumePositionMs = 30_000L).resumeProgress(),
        )
    }

    @Test
    fun resumeProgressRequiresPositiveResumeAndDuration() {
        assertEquals(null, media(type = ContentType.MOVIE, durationMs = null, resumePositionMs = 30_000L).resumeProgress())
        assertEquals(null, media(type = ContentType.MOVIE, durationMs = 120_000L, resumePositionMs = 0L).resumeProgress())
        assertEquals(null, media(type = ContentType.MOVIE, durationMs = 0L, resumePositionMs = 30_000L).resumeProgress())
    }

    @Test
    fun knownNearCompleteResumeDoesNotShowCardProgress() {
        assertEquals(null, media(type = ContentType.MOVIE, durationMs = 100_000L, resumePositionMs = 92_000L).resumeProgress())
        assertEquals(null, media(type = ContentType.MOVIE, durationMs = 100_000L, resumePositionMs = 130_000L).resumeProgress())
        assertEquals(0.91f, media(type = ContentType.MOVIE, durationMs = 100_000L, resumePositionMs = 91_000L).resumeProgress())
    }

    @Test
    fun providerSubsDecorationIsLabeledAsLikelyBurnedIn() {
        val movie = media(
            type = ContentType.MOVIE,
            name = "AR-SUBS - Inception (2010)",
        )

        assertEquals("AR · likely burned-in", movie.subtitleCardBadgeLabel())
        assertEquals("AR · Likely burned-in subtitles", movie.subtitleDetailBadgeLabel())
    }

    @Test
    fun detailsHeaderChipNamesTheSubtitleLanguageInPlainWords() {
        val burnedIn = media(type = ContentType.SERIES, name = "AR-SUBS - Lost (2004) (US)")
        val selectable = media(
            type = ContentType.SERIES,
            metadata = mapOf("subtitle:selectable" to "VERIFIED", "subtitle:languages" to "en,ar"),
        )
        val noLanguage = media(type = ContentType.SERIES, metadata = mapOf("subtitle:selectable" to "VERIFIED"))

        assertEquals("AR subtitles", burnedIn.subtitleChipLabel())
        assertEquals("EN/AR subtitles", selectable.subtitleChipLabel())
        assertEquals("Subtitles", noLanguage.subtitleChipLabel())
        assertEquals(null, media(type = ContentType.SERIES, name = "EN - Lost").subtitleChipLabel())
    }

    @Test
    fun languageOnlyDecorationDoesNotCreateSubtitleBadge() {
        val movie = media(type = ContentType.MOVIE, name = "EN - Inception (2010)")

        assertEquals(null, movie.subtitleCardBadgeLabel())
        assertEquals(null, movie.subtitleDetailBadgeLabel())
    }

    @Test
    fun selectableBadgeRequiresVerifiedEvidence() {
        val unverified = media(
            type = ContentType.MOVIE,
            metadata = mapOf("subtitle:selectable" to "true", "subtitle:languages" to "en"),
        )
        val verified = media(
            type = ContentType.MOVIE,
            metadata = mapOf("subtitle:selectable" to "VERIFIED", "subtitle:languages" to "en,ar"),
        )

        assertEquals(null, unverified.subtitleCardBadgeLabel())
        assertEquals("CC EN/AR", verified.subtitleCardBadgeLabel())
        assertEquals("Selectable subtitles · EN/AR", verified.subtitleDetailBadgeLabel())
    }

    @Test
    fun seriesEpisodeSampleUsesExplicitlyLimitedSubtitleWording() {
        val series = media(
            type = ContentType.SERIES,
            metadata = mapOf(
                "subtitle:selectable" to "VERIFIED",
                "subtitle:languages" to "en",
                "subtitle:verification_scope" to "OBSERVED_EPISODE",
            ),
        )

        assertEquals("CC EN · episode", series.subtitleCardBadgeLabel())
        assertEquals(
            "Selectable subtitles observed in an episode · EN",
            series.subtitleDetailBadgeLabel(),
        )
    }

    @Test
    fun unknownSubtitleMetadataEmitsNoBadgeAndExternalDoesNotClaimCc() {
        val unknown = media(type = ContentType.MOVIE, metadata = mapOf("subtitle:external" to "unknown"))
        val external = media(
            type = ContentType.MOVIE,
            metadata = mapOf("subtitle:external" to "VERIFIED", "subtitle:languages" to "ar"),
        )

        assertEquals(null, unknown.subtitleCardBadgeLabel())
        assertEquals("Subs AR", external.subtitleCardBadgeLabel())
        assertEquals("Subtitles available · AR", external.subtitleDetailBadgeLabel())
    }

    private fun media(
        type: ContentType,
        genre: String = "",
        year: Int? = null,
        releaseDate: String = "",
        rating: Double? = null,
        durationMs: Long? = null,
        resumePositionMs: Long = 0L,
        hasCatchup: Boolean = false,
        catchupDays: Int = 0,
        name: String = "Subtitle Test",
        metadata: Map<String, String> = emptyMap(),
    ): MediaEntry =
        MediaEntry(
            id = "1:${type.name.lowercase()}:subtitle",
            providerId = 1L,
            remoteId = "subtitle",
            type = type,
            name = name,
            genre = genre,
            year = year,
            releaseDate = releaseDate,
            rating = rating,
            durationMs = durationMs,
            resumePositionMs = resumePositionMs,
            hasCatchup = hasCatchup,
            catchupDays = catchupDays,
            metadata = metadata,
        )

    private fun program(title: String): Program =
        Program(
            id = "program:subtitle",
            providerId = 1L,
            channelId = "channel:subtitle",
            title = title,
            startAt = 1_000L,
            endAt = 2_000L,
        )
}
