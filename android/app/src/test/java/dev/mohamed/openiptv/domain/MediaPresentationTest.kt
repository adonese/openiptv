package dev.mohamed.openiptv.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPresentationTest {
    @Test
    fun arabicSubsLostKeepsRawNameAndDerivesCanonicalPresentation() {
        val media = media("AR-SUBS - Lost (2004) (US)")

        val presentation = media.mediaPresentation()

        assertEquals("AR-SUBS - Lost (2004) (US)", presentation.rawTitle)
        assertEquals("AR-SUBS - Lost (2004) (US)", media.name)
        assertEquals("Lost", presentation.displayTitle)
        assertEquals("Lost", presentation.canonicalTitle)
        assertEquals("AR-SUBS", presentation.prefix)
        assertEquals(2004, presentation.year)
        assertEquals("US", presentation.countryCode)
        assertEquals(
            listOf(ProviderTitleTagKind.LANGUAGE, ProviderTitleTagKind.SUBTITLE),
            presentation.tags.map(ProviderTitleTag::kind),
        )
        val capability = presentation.subtitleCapabilities.single()
        assertEquals(MediaSubtitleCapabilityKind.BURNED_IN, capability.kind)
        assertEquals(MediaSubtitleCapabilityCertainty.LIKELY, capability.certainty)
        assertEquals(listOf("ar"), capability.languages)
        assertEquals("provider_title", capability.provenance)
    }

    @Test
    fun arabicSubsInceptionProvidesBurnedInHintWithoutClaimingSelectable() {
        val capability = media("AR-SUBS - Inception (2010)")
            .mediaPresentation()
            .subtitleCapabilities
            .single()

        assertEquals(MediaSubtitleCapabilityKind.BURNED_IN, capability.kind)
        assertTrue(capability.kind != MediaSubtitleCapabilityKind.SELECTABLE)
        assertEquals(2010, media("AR-SUBS - Inception (2010)").mediaPresentation().year)
    }

    @Test
    fun languageOnlyPrefixDoesNotInventSubtitleOrAudioCapability() {
        val presentation = media("EN - Inception (2010)").mediaPresentation()

        assertEquals("Inception", presentation.displayTitle)
        assertEquals(listOf("EN"), presentation.tags.map(ProviderTitleTag::value))
        assertTrue(presentation.subtitleCapabilities.isEmpty())
    }

    @Test
    fun qualityLanguageAndStreamingPrefixesAreRecognizedConservatively() {
        val quality = media("4K-AR - Inception (2010)").mediaPresentation()
        val streaming = media("NETFLIX - Dark (2017) (DE)").mediaPresentation()
        val disney = media("D+ - Loki (2021) (US)").mediaPresentation()

        assertEquals("Inception", quality.displayTitle)
        assertEquals(listOf("4K", "AR"), quality.tags.map(ProviderTitleTag::value))
        assertTrue(quality.subtitleCapabilities.isEmpty())
        assertEquals("Dark", streaming.displayTitle)
        assertEquals(ProviderTitleTagKind.SERVICE, streaming.tags.single().kind)
        assertEquals("Loki", disney.displayTitle)
        assertEquals("D+", disney.prefix)
    }

    @Test
    fun catalogSourceMarkersAndOrdinalsStayOutOfDisplayTitles() {
        val ranked = media("EN-TOP - 31. Spirited Away (2001)").mediaPresentation()
        val apple = media("4K-A+ - Acapulco (2021)").mediaPresentation()
        val dubbed = media("AR-TR-D - Example (2024)").mediaPresentation()

        assertEquals("Spirited Away", ranked.displayTitle)
        assertEquals("EN-TOP", ranked.prefix)
        assertEquals("Acapulco", apple.displayTitle)
        assertEquals("Example", dubbed.displayTitle)
        assertEquals(
            "31. A Real Title",
            media("31. A Real Title (2020)").mediaPresentation().displayTitle,
        )
    }

    @Test
    fun providerSmallCapsAndStatusGlyphsBecomeReadablePlainText() {
        val quality = media("4K: V SPORT ᵁᴴᴰ ³⁸⁴⁰ᴾ").mediaPresentation()
        val raw = media("UK: BBC RADIO 1 ᴿᴬᵂ").mediaPresentation()
        val active = media("UK: BBC WORLD NEWS HD ◉").mediaPresentation()

        assertEquals("V SPORT", quality.displayTitle)
        assertEquals("BBC RADIO 1", raw.displayTitle)
        assertEquals("BBC WORLD NEWS", active.displayTitle)
        assertEquals("4K: V SPORT ᵁᴴᴰ ³⁸⁴⁰ᴾ", quality.rawTitle)
    }

    @Test
    fun vipLiveMarkerBecomesClassificationAndCleanPresentationOnlyForChannels() {
        val live = media("  VIP: TNT SPORT 1 ᴴᴰ  ", type = ContentType.LIVE)
        val backendClassified = media(
            "TNT SPORT 2",
            type = ContentType.LIVE,
            metadata = mapOf(MEDIA_CLASSIFICATION_VIP to "true"),
        )
        val movie = media("VIP: A Film", type = ContentType.MOVIE)

        assertEquals("  VIP: TNT SPORT 1 ᴴᴰ  ", live.name)
        assertEquals("TNT SPORT 1", live.mediaPresentation().displayTitle)
        assertEquals("VIP", live.mediaPresentation().prefix)
        assertEquals(
            ProviderTitleTag("VIP", ProviderTitleTagKind.SERVICE),
            live.mediaPresentation().tags.first(),
        )
        assertTrue(live.isVipChannel())
        assertTrue(backendClassified.isVipChannel())
        assertTrue(!movie.isVipChannel())
    }

    @Test
    fun realHyphenatedTitlesAreNotSplitAsProviderPrefixes() {
        val presentation = media("Spider-Man: Across the Spider-Verse (2023)").mediaPresentation()

        assertEquals("Spider-Man: Across the Spider-Verse", presentation.canonicalTitle)
        assertNull(presentation.prefix)
        assertEquals(2023, presentation.year)
    }

    @Test
    fun knownCatalogCodesBecomeSecondaryPresentationTags() {
        val movie = media("4K-AMZ - Killer Heat (2024)").mediaPresentation()
        val documentary = media("AR-DOC-S - Rafa (2026)").mediaPresentation()
        val channel = media("UK: BBC NEWS HEVC", ContentType.LIVE).mediaPresentation()

        assertEquals("Killer Heat", movie.displayTitle)
        assertEquals(2024, movie.year)
        assertEquals("4K-AMZ", movie.prefix)
        assertEquals("Rafa", documentary.displayTitle)
        assertEquals(listOf("AR", "DOC", "S"), documentary.tags.map(ProviderTitleTag::value))
        assertEquals("BBC NEWS", channel.displayTitle)
        assertEquals("UK", channel.countryCode)
        assertEquals("HEVC", channel.tags.last().value)
    }

    @Test
    fun unknownSpacedPrefixIsPreserved() {
        val presentation = media("Festival Cut - Lost (2004)").mediaPresentation()

        assertEquals("Festival Cut - Lost", presentation.displayTitle)
        assertEquals("Festival Cut - Lost", presentation.canonicalTitle)
        assertNull(presentation.prefix)
        assertTrue(presentation.tags.isEmpty())
    }

    @Test
    fun structuredServerPresentationAndExternalEvidenceTakePriority() {
        val presentation = media(
            name = "AR-SUBS - Le Voyage (2020) (FR)",
            metadata = mapOf(
                MEDIA_PRESENTATION_DISPLAY_TITLE to "The Journey",
                MEDIA_PRESENTATION_CANONICAL_TITLE to "The Journey",
                MEDIA_PRESENTATION_YEAR to "2021",
                MEDIA_PRESENTATION_COUNTRY to "CA",
                MEDIA_PRESENTATION_PREFIX to "AR-SUBS",
                MEDIA_PRESENTATION_TAGS to "LANGUAGE:AR|SUBTITLE:SUBS",
                MEDIA_SUBTITLE_BURNED_IN to "LIKELY",
                MEDIA_SUBTITLE_LANGUAGES to "ar",
                MEDIA_SUBTITLE_CONFIDENCE to "0.96",
                MEDIA_SUBTITLE_PROVENANCE to "provider_title",
            ),
        ).mediaPresentation()

        assertEquals("The Journey", presentation.displayTitle)
        assertEquals("The Journey", presentation.canonicalTitle)
        assertEquals(2021, presentation.year)
        assertEquals("CA", presentation.countryCode)
        assertEquals(0.96, presentation.subtitleCapabilities.first().confidence ?: 0.0, 0.0)
    }

    @Test
    fun unparsedServerTitleCannotOverrideCleanerLocalPresentation() {
        val raw = "AR-SUBS - Lost (2004) (US)"
        val presentation = media(
            name = raw,
            metadata = mapOf(
                MEDIA_PRESENTATION_DISPLAY_TITLE to raw,
                MEDIA_PRESENTATION_CANONICAL_TITLE to raw,
            ),
        ).mediaPresentation()

        assertEquals("Lost", presentation.displayTitle)
        assertEquals("Lost", presentation.canonicalTitle)
    }

    @Test
    fun selectableCapabilityRequiresExplicitVerifiedEvidence() {
        val unverified = media("Example", metadata = mapOf("subtitle:selectable" to "true"))
        val verified = media(
            "Example",
            metadata = mapOf(
                "subtitle:selectable" to "VERIFIED",
                "subtitle:languages" to "en,ar",
            ),
        )

        assertTrue(unverified.mediaPresentation().subtitleCapabilities.isEmpty())
        assertEquals(
            MediaSubtitleCapabilityKind.SELECTABLE,
            verified.mediaPresentation().subtitleCapabilities.single().kind,
        )
        assertEquals(
            MediaSubtitleCapabilityCertainty.VERIFIED,
            verified.mediaPresentation().subtitleCapabilities.single().certainty,
        )
    }

    @Test
    fun selectableCapabilityPreservesObservedEpisodeScope() {
        val capability = media(
            "Example",
            metadata = mapOf(
                "subtitle:selectable" to "VERIFIED",
                "subtitle:languages" to "en",
                "subtitle:verification_scope" to "OBSERVED_EPISODE",
            ),
        ).mediaPresentation().subtitleCapabilities.single()

        assertEquals(MediaSubtitleCapabilityScope.OBSERVED_EPISODE, capability.scope)
    }

    @Test
    fun displayTitleDropsCatalogCodesTheIdentityParserKeeps() {
        val anime = media("AR-ANM-S - A Hundred Scenes of Awajima (2026) (JP)", ContentType.SERIES).mediaPresentation()
        val india = media("IN -  Suhagan Chudail (2024) (IN)").mediaPresentation()
        val soccer = media("SOC - Arizona Diamondbacks at Los Angeles Dodgers 02.07.2024").mediaPresentation()
        val native = media("IR - All Is Lost (2013) دورافتاده - دوبله").mediaPresentation()
        val dubbed = media("AR-ANM-D - Dr. STONE (2019) (JP) د. ستون", ContentType.SERIES).mediaPresentation()

        assertEquals("A Hundred Scenes of Awajima", anime.displayTitle)
        assertEquals("Suhagan Chudail", india.displayTitle)
        assertEquals("Arizona Diamondbacks at Los Angeles Dodgers 02.07.2024", soccer.displayTitle)
        assertEquals("All Is Lost دورافتاده - دوبله", native.displayTitle)
        assertEquals("Dr. STONE د. ستون", dubbed.displayTitle)
        // Identity keeps the conservative parse.
        assertEquals("AR-ANM-S - A Hundred Scenes of Awajima", anime.canonicalTitle)
        assertEquals("IN - Suhagan Chudail", india.canonicalTitle)
        assertNull(anime.prefix)
    }

    @Test
    fun displayCleanupLeavesRealTitlesAndLiveChannelsAlone() {
        assertEquals("Festival Cut - Lost", providerDisplayTitle("Festival Cut - Lost"))
        assertEquals("NCIS - Los Angeles", providerDisplayTitle("NCIS - Los Angeles"))
        assertEquals("Spider-Man - Far From Home", providerDisplayTitle("Spider-Man - Far From Home"))
        assertEquals("Fast & Furious 6 (2013)", providerDisplayTitle("Fast & Furious 6 (2013)"))
        assertEquals("Ted Lasso (2020) (US) - S02E01 - Goodbye Earl", providerDisplayTitle("Ted Lasso (2020) (US) - S02E01 - Goodbye Earl"))
        assertEquals(
            parseProviderTitle("UK: LA LIGA - ALAVES").displayTitle,
            media("UK: LA LIGA - ALAVES", ContentType.LIVE).mediaPresentation().displayTitle,
        )
        assertEquals("LA - EVENT", media("LA - EVENT", ContentType.LIVE).mediaPresentation().displayTitle)
        assertEquals("The Interview", providerTitleForDisplay("EN - The Interview (2014)"))
        assertEquals("Zane rooz زن روز", providerTitleForDisplay("IR - Zane rooz (2025) (TR) زن روز"))
    }

    private fun media(
        name: String,
        type: ContentType = ContentType.MOVIE,
        metadata: Map<String, String> = emptyMap(),
    ): MediaEntry = MediaEntry(
        id = "1:movie:test",
        providerId = 1L,
        remoteId = "test",
        type = type,
        name = name,
        metadata = metadata,
    )
}
