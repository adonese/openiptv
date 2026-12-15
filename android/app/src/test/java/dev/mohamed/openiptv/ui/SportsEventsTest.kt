package dev.mohamed.openiptv.ui

import androidx.compose.ui.input.key.Key
import dev.mohamed.openiptv.data.decodeSportsReminders
import dev.mohamed.openiptv.data.encodeSportsReminders
import dev.mohamed.openiptv.data.withoutStaleSportsReminders
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FootballFixtureChannel
import dev.mohamed.openiptv.domain.SportsEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SportsEventsTest {
    private val now = 1_794_067_200_000L // 2026-11-07T14:00:00Z
    private val minute = 60_000L
    private val beinOne = FootballFixtureChannel(
        remoteId = "501", localMediaId = "7:live:501", name = "NM: beIN SP⚽RTS 1 ᴴᴰ",
        matchSource = "SPORTS_GUIDE", logoUrl = "https://logo.example/bein1.png",
    )
    private val skyMain = FootballFixtureChannel(
        remoteId = "401", localMediaId = "7:live:401", name = "UK: SKY SPORTS MAIN EVENT ᴴᴰ ◉", matchSource = "GUIDE",
    )

    private fun event(
        id: String,
        startOffsetMinutes: Long,
        lengthMinutes: Long = 120,
        importance: Int = 90,
        channels: List<FootballFixtureChannel> = listOf(beinOne),
        home: String = "",
        away: String = "",
    ) = SportsEvent(
        id = id, providerId = 7, title = if (home.isNotBlank()) "$home v $away" else "Event $id",
        competition = "English Premier League", sport = "football",
        startAt = now + startOffsetMinutes * minute, endAt = now + (startOffsetMinutes + lengthMinutes) * minute,
        importance = importance, major = importance >= 80, homeTeam = home, awayTeam = away, channels = channels,
    )

    @Test
    fun shelfLeadsWithLiveEventsThenMajorUpcomingOnes() {
        val events = listOf(
            event("later-major", 180),
            event("live-minor", -30, importance = 65),
            event("live-major", -10, importance = 95),
            event("live-filler", -5, importance = 40),
            event("upcoming-minor", 60, importance = 60),
            event("too-far", 15 * 60),
            event("ended", -200, lengthMinutes = 60),
        )

        val shelf = events.shelfEvents(now, reminders = emptySet()).map(SportsEvent::id)

        assertEquals(listOf("live-major", "live-minor", "later-major"), shelf)
        // A reminder keeps a minor event on the shelf.
        assertEquals(
            listOf("live-major", "live-minor", "upcoming-minor", "later-major"),
            events.shelfEvents(now, reminders = setOf("upcoming-minor")).map(SportsEvent::id),
        )
    }

    @Test
    fun aRemindedEventIsAnnouncedOnceEvenDuringPlayback() {
        val reminded = event("final", startOffsetMinutes = 1, importance = 60)
        val alert = nextSportsAlert(
            events = listOf(reminded),
            reminders = setOf("final"),
            alreadyShown = emptySet(),
            route = AppRoute.Player,
            playingMediaId = "7:live:999",
            now = now,
        )
        assertEquals(SportsAlertKind.REMINDER, alert?.kind)
        assertNull(
            nextSportsAlert(listOf(reminded), setOf("final"), setOf("final"), AppRoute.Player, null, now),
        )
        // Too early: nothing yet.
        assertNull(nextSportsAlert(listOf(event("final", 30)), setOf("final"), emptySet(), AppRoute.Home, null, now))
    }

    @Test
    fun aMajorEventIsAnnouncedOnlyWhileBrowsingAndNotWhenAlreadyWatched() {
        val major = event("derby", startOffsetMinutes = 3, importance = 95)
        val minor = event("minor", startOffsetMinutes = 2, importance = 85)
        val alert = nextSportsAlert(listOf(minor, major), emptySet(), emptySet(), AppRoute.Home, null, now)
        assertEquals("derby", alert?.event?.id)
        assertEquals(SportsAlertKind.MAJOR, alert?.kind)
        assertNull(nextSportsAlert(listOf(major), emptySet(), emptySet(), AppRoute.Player, null, now))
        assertNull(nextSportsAlert(listOf(major), emptySet(), emptySet(), AppRoute.Settings, null, now))
        assertNull(nextSportsAlert(listOf(major), emptySet(), emptySet(), AppRoute.Home, beinOne.localMediaId, now))
        assertNotNull(nextSportsAlert(listOf(major), emptySet(), emptySet(), AppRoute.Library(ContentType.MOVIE), null, now))
        // One unrequested prompt per half hour; a reminder is never held back.
        assertNull(nextSportsAlert(listOf(major), emptySet(), emptySet(), AppRoute.Home, null, now, lastMajorAlertAt = now - 10 * minute))
        val remindedSoon = event("derby", startOffsetMinutes = 1, importance = 95)
        assertNotNull(nextSportsAlert(listOf(remindedSoon), setOf("derby"), emptySet(), AppRoute.Home, null, now, lastMajorAlertAt = now - minute))
        assertNull("a major league below the top tier waits for a reminder", nextSportsAlert(listOf(minor), emptySet(), emptySet(), AppRoute.Home, null, now))
    }

    @Test
    fun bigMatchPromptsCanBeTurnedOffButRemindersStillPrompt() {
        val major = event("derby", startOffsetMinutes = 1, importance = 95)
        assertNull(nextSportsAlert(listOf(major), emptySet(), emptySet(), AppRoute.Home, null, now, majorAlertsEnabled = false))
        val reminder = nextSportsAlert(listOf(major), setOf("derby"), emptySet(), AppRoute.Home, null, now, majorAlertsEnabled = false)
        assertEquals(SportsAlertKind.REMINDER, reminder?.kind)
    }

    @Test
    fun anUnrequestedPromptLeavesOkToTheScreen() {
        val major = SportsAlert(event("derby", 3), SportsAlertKind.MAJOR, shownAt = now)
        assertFalse(major.acceptsKey(Key.DirectionCenter))
        assertFalse(major.acceptsKey(Key.Enter))
        assertTrue(major.acceptsKey(Key.MediaPlayPause))
        assertTrue(major.acceptsKey(Key.MediaPlay))

        val reminder = SportsAlert(event("derby", 1), SportsAlertKind.REMINDER, shownAt = now)
        assertTrue(reminder.acceptsKey(Key.DirectionCenter))
        assertFalse("Play/Pause keeps pausing the film under a reminder", reminder.acceptsKey(Key.MediaPlayPause))
    }

    @Test
    fun remindersSurviveASaveAndExpireAfterTheEvent() {
        val reminders = mapOf("derby" to now + 30 * minute, "old" to now - 7 * 60 * minute)
        assertEquals(reminders, decodeSportsReminders(encodeSportsReminders(reminders)))
        assertEquals(setOf("derby"), reminders.withoutStaleSportsReminders(now).keys)
        assertEquals(emptyMap<String, Long>(), decodeSportsReminders(setOf("broken", "	123", "x	not-a-time")))
    }

    @Test
    fun cardsPreviewTheBestChannelAndOpenItWhenTheEventIsOn() {
        val match = event("ars-che", startOffsetMinutes = -20, home = "Arsenal", away = "Chelsea", channels = listOf(beinOne, skyMain))
        val entry = match.previewEntry(now)
        assertEquals(beinOne.localMediaId, entry.id)
        assertEquals(ContentType.LIVE, entry.type)
        assertEquals("Arsenal", entry.metadata[FIXTURE_ARTWORK_HOME])
        assertEquals("true", entry.metadata[FIXTURE_ARTWORK_LIVE])
        assertTrue(match.watchableAt(now))
        // Ten minutes before the start the build-up is already on.
        assertTrue(event("soon", 10).watchableAt(now))
        assertFalse(event("later", 40).watchableAt(now))

        val projection = sportsEventBrowseProjection("home:all", listOf(match), emptySet(), now)
        val item = projection.shelf!!.items.single()
        assertEquals("Live sports", projection.shelf!!.title)
        assertEquals("Live now · beIN SPORTS 1", item.metadata)
        assertEquals(match, projection.eventByItemKey[item.key])
        assertNull("the scoreboard draws its own LIVE pill", item.artworkBadgeLabel)
    }

    @Test
    fun scheduleLabelsCountDownWithinTheHour() {
        assertEquals("Live now", event("a", -1).scheduleLabel(now))
        assertEquals("In 12 min", event("b", 12).scheduleLabel(now))
        assertEquals("Starting now", event("c", 0).copy(startAt = now + 20_000L).scheduleLabel(now))
    }

    @Test
    fun providerChannelNamesReadLikeTheChannel() {
        assertEquals("beIN SPORTS 1", prettySportsChannelName("NM: beIN SP⚽RTS 1 ᴴᴰ"))
        assertEquals("beIN Sports 3 XTRA", prettySportsChannelName("◉: beIN Sp⚽rts 3 XTRA HD"))
        assertEquals("SKY SPORTS MAIN EVENT", prettySportsChannelName("UK: SKY SPORTS MAIN EVENT ᴴᴰ ◉"))
        assertEquals("BEIN 4K", prettySportsChannelName("4K: BEIN 4K ᵁᴴᴰ ³⁸⁴⁰ᴾ (EVENT ONLY)"))
        assertEquals("AL KASS THREE", prettySportsChannelName("NM: AL KASS THREE ᴿᴬᵂ"))
    }
}
