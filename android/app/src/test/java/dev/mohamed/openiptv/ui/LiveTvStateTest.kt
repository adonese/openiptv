package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LiveChannel
import dev.mohamed.openiptv.domain.LiveDirectory
import dev.mohamed.openiptv.domain.LiveGenre
import dev.mohamed.openiptv.domain.LiveGenres
import dev.mohamed.openiptv.domain.LiveRegion
import dev.mohamed.openiptv.domain.METADATA_LIVE_OFF_AIR_AT
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTvStateTest {
    private val now = 1_800_000_000_000L
    private val directory = LiveDirectory(
        providerId = 1L,
        version = "v1",
        regions = listOf(
            LiveRegion("US", "United States", "🇺🇸", 5000, mapOf("news" to 120, "sports" to 300)),
            LiveRegion("UK", "United Kingdom", "🇬🇧", 1200, mapOf("news" to 43, "sports" to 179, "kids" to 45)),
            LiveRegion("AR", "Arabic", "", 2800, mapOf("sports" to 287)),
        ),
        genres = listOf(
            LiveGenre("sports", "Sports"),
            LiveGenre("news", "News"),
            LiveGenre("kids", "Kids"),
            LiveGenre("music", "Music"),
        ),
    )

    @Test
    fun liveOpensOnTheSavedCountryThenTheOneTheViewersChannelsComeFrom() {
        val personal = listOf(channel("a", region = "AR"), channel("b", region = "UK"), channel("c", region = "AR"))
        assertEquals("UK", liveTvDefaultRegion(directory, saved = "uk", personal = personal))
        assertEquals("AR", liveTvDefaultRegion(directory, saved = null, personal = personal))
        // An unknown saved country falls through; with nothing watched, the largest collection.
        assertEquals("US", liveTvDefaultRegion(directory, saved = "XX", personal = emptyList()))
    }

    @Test
    fun theRailListsTheViewersOwnListsThenEveryGenreTheCountryCarries() {
        val state = LiveTvState(directory = directory, region = "UK")
        val entries = liveTvRailEntries(state, kidsViewer = false)
        assertEquals(listOf(LIVE_TV_FOR_YOU, LIVE_TV_FAVORITES, "sports", "news", "kids"), entries.map { it.collection })
        assertEquals(listOf(null, null, 179, 43, 45), entries.map { it.count })
        // A kids viewer sees Kids only.
        assertEquals(listOf("kids"), liveTvRailEntries(state, kidsViewer = true).map { it.collection })
    }

    @Test
    fun forYouLeadsUnlessItLoadedEmpty() {
        val state = LiveTvState(directory = directory, region = "UK")
        assertEquals(LIVE_TV_FOR_YOU, liveTvDefaultCollection(state, kidsViewer = false))
        val empty = state.withList(state.keyFor(LIVE_TV_FOR_YOU)) { it.copy(loaded = true) }
        assertEquals("sports", liveTvDefaultCollection(empty, kidsViewer = false))
        assertEquals(LiveGenres.KIDS, liveTvDefaultCollection(state, kidsViewer = true))
    }

    @Test
    fun personalListsSpanCountriesWhileGenreListsBelongToOne() {
        val state = LiveTvState(region = "UK")
        assertNull(state.keyFor(LIVE_TV_FOR_YOU).region)
        assertNull(state.keyFor(LIVE_TV_FAVORITES).region)
        assertEquals(LiveTvListKey("UK", "news"), state.keyFor("news"))
    }

    @Test
    fun theViewersOwnCopyLeadsThenACopyThatMayBeOnAir() {
        val offAir = stream("off", metadata = mapOf(METADATA_LIVE_OFF_AIR_AT to (now - 60_000L).toString()))
        val failing = stream("fail", metadata = mapOf("openiptv:health_status" to "error"))
        val plain = stream("plain")
        val watched = stream("watched", lastPlayedAt = now - 3_600_000L)
        val channel = channel("c", streams = listOf(offAir, failing, plain, watched))
        assertEquals(listOf("watched", "plain", "fail", "off"), channel.withPreferredStreams(now).streams.map(MediaEntry::remoteId))
        val saved = channel.copy(streams = channel.streams + stream("saved", favorite = true))
        assertEquals("saved", saved.withPreferredStreams(now).best.remoteId)
    }

    @Test
    fun hiddenCopiesLeaveTheChannelAndAFullyHiddenChannelLeavesTheList() {
        val partly = channel("partly", streams = listOf(stream("p1", userHidden = true), stream("p2")))
        val fully = channel("fully", streams = listOf(stream("f1", userHidden = true)))
        val visible = listOf(partly, fully).visibleLiveChannels(showHidden = false, now = now)
        assertEquals(listOf("partly"), visible.map(LiveChannel::id))
        assertEquals(listOf("p2"), visible.single().streams.map(MediaEntry::remoteId))
        assertEquals(2, listOf(partly, fully).visibleLiveChannels(showHidden = true, now = now).size)
    }

    @Test
    fun savingACopyShowsTheChannelInMyListAndUnsavingRemovesIt() {
        val news = channel("bbc-news", streams = listOf(stream("n1"), stream("n2")))
        val favoritesKey = LiveTvListKey(null, LIVE_TV_FAVORITES)
        val newsKey = LiveTvListKey("UK", "news")
        val state = LiveTvState(region = "UK")
            .withList(newsKey) { it.copy(channels = listOf(news), loaded = true) }
            .withList(favoritesKey) { it.copy(loaded = true) }

        val saved = state.withStreamFavorite(news.streams[1].id, favorite = true)
        assertTrue(saved.lists.getValue(newsKey).channels.single().isFavorite())
        assertEquals(listOf("bbc-news"), saved.lists.getValue(favoritesKey).channels.map(LiveChannel::id))

        val unsaved = saved.withStreamFavorite(news.streams[1].id, favorite = false)
        assertFalse(unsaved.lists.getValue(newsKey).channels.single().isFavorite())
        assertTrue(unsaved.lists.getValue(favoritesKey).channels.isEmpty())
    }

    @Test
    fun hidingAChannelRemovesItFromEveryList() {
        val c = channel("c")
        val state = LiveTvState(region = "UK")
            .withList(LiveTvListKey("UK", "news")) { it.copy(channels = listOf(c, channel("d")), total = 2) }
            .withList(LiveTvListKey(null, LIVE_TV_FOR_YOU)) { it.copy(channels = listOf(c), total = 1) }
        val hidden = state.withoutChannel("c")
        assertEquals(listOf("d"), hidden.lists.getValue(LiveTvListKey("UK", "news")).channels.map(LiveChannel::id))
        assertEquals(1, hidden.lists.getValue(LiveTvListKey("UK", "news")).total)
        assertTrue(hidden.lists.getValue(LiveTvListKey(null, LIVE_TV_FOR_YOU)).channels.isEmpty())
    }

    @Test
    fun channelUpAndDownFollowTheListOneCopyPerChannel() {
        val one = channel("one", streams = listOf(stream("one-hd"), stream("one-sd")))
        val two = channel("two", streams = listOf(stream("two-hd")))
        val three = channel("three", streams = listOf(stream("three-hd")))
        val state = LiveTvState(region = "UK", collection = "news")
            .withList(LiveTvListKey("UK", "news")) { it.copy(channels = listOf(one, two, three)) }
        // Playing the SD copy keeps that copy in the lineup, in its channel's place.
        assertEquals(
            listOf("one-sd", "two-hd", "three-hd"),
            state.zapLineup(one.streams[1])?.map(MediaEntry::remoteId),
        )
        assertNull(state.zapLineup(stream("elsewhere")))
        assertEquals("one", state.channelOf(one.streams[1].id)?.id)
    }

    @Test
    fun remainingTimeReadsNaturally() {
        assertEquals("12 min left", liveTvRemainingLabel(now + 11 * 60_000L + 1, now))
        assertEquals("1 h left", liveTvRemainingLabel(now + 60 * 60_000L, now))
        assertEquals("1 h 5 min left", liveTvRemainingLabel(now + 65 * 60_000L, now))
        assertEquals("Ending", liveTvRemainingLabel(now - 1, now))
    }

    @Test
    fun channelsWithoutALogoShowTheirInitials() {
        assertEquals("BBC", liveTvMonogram("BBC News"))
        assertEquals("TNT", liveTvMonogram("TNT Sports 1"))
        assertEquals("AJ", liveTvMonogram("Al Jazeera English"))
        assertEquals("TV", liveTvMonogram(""))
    }

    @Test
    fun aSourceNamesItsPackageAndQuality() {
        val vip = stream("v", name = "VIP: SKY SPORTS MAIN EVENT ᴴᴰ")
        assertEquals("VIP", liveTvStreamPackage(vip))
        assertEquals("HD", liveTvStreamQuality(vip))
        assertEquals("4K", liveTvStreamQuality(stream("u", name = "UK: SKY SPORTS MAIN EVENTS ᵁᴴᴰ ³⁸⁴⁰ᴾ")))
        assertEquals("", liveTvStreamQuality(stream("x", name = "UK: SKY NEWS")))
        assertEquals("UK: SKY SPORTS MAIN EVENT HD", liveTvStreamName(stream("n", name = "UK: SKY SPORTS MAIN EVENT ᴴᴰ ◉")))
    }

    @Test
    fun nowAndNextComeFromTheChannelsProgrammes() {
        val current = program("now", now - 10 * 60_000L, now + 20 * 60_000L)
        val upcoming = program("next", now + 20 * 60_000L, now + 50 * 60_000L)
        val channel = channel("c").copy(programs = listOf(current, upcoming))
        assertEquals("now", channel.nowProgram(now)?.title)
        assertEquals("next", channel.nextProgram(now)?.title)
        // Once the programme ends, the next one is on.
        assertEquals("next", channel.nowProgram(now + 25 * 60_000L)?.title)
    }

    private fun program(title: String, start: Long, end: Long) =
        Program(id = title, providerId = 1L, channelId = "c", title = title, startAt = start, endAt = end)

    private fun stream(
        remoteId: String,
        name: String = "UK: $remoteId",
        favorite: Boolean = false,
        userHidden: Boolean = false,
        lastPlayedAt: Long? = null,
        metadata: Map<String, String> = emptyMap(),
    ) = MediaEntry(
        id = "1:live:$remoteId",
        providerId = 1L,
        remoteId = remoteId,
        type = ContentType.LIVE,
        name = name,
        favorite = favorite,
        userHidden = userHidden,
        lastPlayedAt = lastPlayedAt,
        metadata = metadata,
    )

    private fun channel(
        id: String,
        region: String = "UK",
        streams: List<MediaEntry> = listOf(stream("$id-1")),
    ) = LiveChannel(id = id, providerId = 1L, name = id, region = region, genre = "news", streams = streams)
}
