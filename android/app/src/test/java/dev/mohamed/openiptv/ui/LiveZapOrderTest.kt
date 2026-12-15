package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.METADATA_LIVE_OFF_AIR_AT
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.isLiveOffAir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveZapOrderTest {
    private val sports = Category(providerId = 1L, remoteId = "ar-sports", name = "AR | SPORTS", type = ContentType.LIVE, sortOrder = 1, prefix = "AR")
    private val news = Category(providerId = 1L, remoteId = "ar-news", name = "AR | NEWS", type = ContentType.LIVE, sortOrder = 2, prefix = "AR")

    @Test
    fun zapOrderFollowsBrowseWithoutDividersEmptySlotsOrSecondCopies() {
        val library = library(
            channel("divider", "##### beIN SPORTS #####", sports),
            channel("bein1-sd", "AR: beIN SPORTS 1 SD", sports),
            channel("bein1-hd", "AR: beIN SPORTS 1 HD", sports),
            channel("noevent", "NO EVENT STREAMING", sports),
            channel("bein2", "AR: beIN SPORTS 2", sports),
            channel("bein1-raw", "AR: beIN SPORTS 1 RAW", sports),
            channel("jazeera", "AR: Al Jazeera", news),
        )

        val order = library.liveBrowseZapOrder(channel("bein2", "AR: beIN SPORTS 2", sports))

        // One beIN 1 (its best copy, at the first copy's place), then beIN 2, then the next row.
        assertEquals(listOf("bein1-raw", "bein2", "jazeera"), order?.map(MediaEntry::remoteId))
    }

    @Test
    fun thePlayingCopyStandsForItsChannelSoTheNextZapLeavesIt() {
        val sd = channel("bein1-sd", "AR: beIN SPORTS 1 SD", sports)
        val library = library(
            sd,
            channel("bein1-hd", "AR: beIN SPORTS 1 HD", sports),
            channel("bein2", "AR: beIN SPORTS 2", sports),
        )

        val order = requireNotNull(library.liveBrowseZapOrder(sd))
        assertEquals(listOf("bein1-sd", "bein2"), order.map(MediaEntry::remoteId))

        val spec = live(sd, order)
        assertEquals("bein2", spec.channelSwitchTarget(direction = 1)?.entry?.remoteId)
        assertEquals("bein2", spec.channelSwitchTarget(direction = -1)?.entry?.remoteId)
    }

    @Test
    fun copiesInDifferentCountriesStayApart() {
        val uk = Category(providerId = 1L, remoteId = "uk-sports", name = "UK | SPORTS", type = ContentType.LIVE, sortOrder = 3, prefix = "UK")
        val arabic = channel("ar-bein1", "beIN SPORTS 1", sports)
        val library = library(arabic, channel("uk-bein1", "beIN SPORTS 1", uk), categories = listOf(sports, uk))

        assertEquals(listOf("ar-bein1", "uk-bein1"), library.liveBrowseZapOrder(arabic)?.map(MediaEntry::remoteId))
    }

    @Test
    fun aChannelBrowseDoesNotShowHasNoBrowseOrder() {
        val library = library(channel("bein1", "AR: beIN SPORTS 1", sports), channel("bein2", "AR: beIN SPORTS 2", sports))

        // Opened from search or another country: the player zaps through its own category instead.
        assertNull(library.liveBrowseZapOrder(channel("cnn", "UK: CNN", news)))
        assertNull(library.copy(filter = library.filter.copy(query = "bein")).liveBrowseZapOrder(channel("bein1", "AR: beIN SPORTS 1", sports)))
        assertNull(library.copy(type = ContentType.MOVIE).liveBrowseZapOrder(channel("bein1", "AR: beIN SPORTS 1", sports)))
    }

    @Test
    fun aLibraryOverEveryProviderIsTheChannelsLineup() {
        val bein1 = channel("bein1", "AR: beIN SPORTS 1", sports)
        val library = library(bein1, channel("bein2", "AR: beIN SPORTS 2", sports))

        assertEquals(listOf("bein1", "bein2"), library.contextualLiveLineup(bein1, providerId = 1L)?.map(MediaEntry::remoteId))
        assertNull(library.copy(filter = library.filter.copy(providerId = 2L)).contextualLiveLineup(bein1, providerId = 1L))
    }

    @Test
    fun aCopyOfAShownChannelIsInTheBrowseOrder() {
        val library = library(channel("bein1-hd", "AR: beIN SPORTS 1 HD", sports), channel("bein2", "AR: beIN SPORTS 2", sports))
        val sd = channel("bein1-sd", "AR: beIN SPORTS 1 SD", sports)

        assertEquals(listOf("bein1-sd", "bein2"), library.liveBrowseZapOrder(sd)?.map(MediaEntry::remoteId))
    }

    @Test
    fun categoryFillsExtendTheirRowInTheOrder() {
        val library = library(channel("bein1", "AR: beIN SPORTS 1", sports), channel("jazeera", "AR: Al Jazeera", news)).let { state ->
            state.copy(
                categoryFills = LibraryCategoryFills(
                    request = state.loadedRequest,
                    entries = mapOf(TvLibraryCategoryKey(1L, sports.remoteId) to listOf(channel("bein3", "AR: beIN SPORTS 3", sports))),
                ),
            )
        }

        assertEquals(
            listOf("bein1", "bein3", "jazeera"),
            library.liveBrowseZapOrder(channel("bein1", "AR: beIN SPORTS 1", sports))?.map(MediaEntry::remoteId),
        )
    }

    @Test
    fun zapStepsOverChannelsKnownToBeOffAir() {
        val now = System.currentTimeMillis()
        val one = channel("one", "AR: One", sports)
        val offAir = channel("event", "AR: Event 4K", sports).copy(metadata = mapOf(METADATA_LIVE_OFF_AIR_AT to now.toString()))
        val three = channel("three", "AR: Three", sports)
        val spec = live(one, listOf(one, offAir, three))

        assertEquals("three", spec.channelSwitchTarget(direction = 1) { it.isLiveOffAir(now) }?.entry?.remoteId)
        assertEquals(2, spec.channelSwitchTarget(direction = 1) { it.isLiveOffAir(now) }?.index)
        // Nothing else on: no target rather than a dead channel.
        assertNull(live(one, listOf(one, offAir)).channelSwitchTarget(direction = 1) { it.isLiveOffAir(now) })
    }

    @Test
    fun nextZapIndexWrapsBothWays() {
        val order = listOf("a", "b", "c").map { channel(it, "AR: $it", sports) }

        assertEquals(1, nextLiveZapIndex(order, fromIndex = 0, direction = 1))
        assertEquals(2, nextLiveZapIndex(order, fromIndex = 0, direction = -1))
        assertEquals(0, nextLiveZapIndex(order, fromIndex = 2, direction = 1))
        assertNull(nextLiveZapIndex(order.take(1), fromIndex = 0, direction = 1))
    }

    @Test
    fun anotherCopyTakesThePlayingCopysPlace() {
        val order = listOf("a", "b", "c").map { channel(it, "AR: $it", sports) }
        val copy = channel("b-hd", "AR: b HD", sports)

        assertEquals(listOf("a", "b-hd", "c"), order.withCopyInPlaceOf(order[1].id, copy).map(MediaEntry::remoteId))
        assertEquals(order, order.withCopyInPlaceOf(order[1].id, order[2]))
    }

    @Test
    fun aLineupOutsideBrowseIsCleanedTheSameWay() {
        val current = channel("bein1-hd", "AR: beIN SPORTS 1 HD", sports)
        val order = liveZapOrder(
            listOf(
                channel("divider", "===== SPORTS =====", sports),
                channel("bein1-sd", "AR: beIN SPORTS 1 SD", sports),
                current,
                channel("ended", "ENDED | Match", sports),
                channel("bein2", "AR: beIN SPORTS 2", sports),
            ),
            current,
        ) { "" }

        assertEquals(listOf("bein1-hd", "bein2"), order.map(MediaEntry::remoteId))
    }

    private fun library(vararg entries: MediaEntry, categories: List<Category> = listOf(sports, news)): LibraryState {
        val filter = LibraryFilter(categoryPrefix = "AR")
        return LibraryState(
            type = ContentType.LIVE,
            filter = filter,
            categories = categories,
            items = entries.toList(),
            loadedRequest = LibraryLoadRequest(ContentType.LIVE, null, filter),
        )
    }

    private fun live(current: MediaEntry, order: List<MediaEntry>) = PlaybackSpec(
        mediaId = current.id,
        title = current.name,
        uri = "https://example.invalid/${current.remoteId}.ts",
        isLive = true,
        channelList = order,
        selectedChannelIndex = order.indexOfFirst { it.id == current.id },
    )

    private fun channel(remoteId: String, name: String, category: Category) = MediaEntry(
        id = "1:live:$remoteId",
        providerId = 1L,
        remoteId = remoteId,
        type = ContentType.LIVE,
        categoryRemoteId = category.remoteId,
        name = name,
    )
}
