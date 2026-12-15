package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import dev.mohamed.openiptv.domain.CatchupContext
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.parseProviderTitle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatchupPlayerTest {
    private val minute = 60_000L
    private val dubai = TimeZone.getTimeZone("Asia/Dubai")
    private val now = 1_795_410_000_000L // 2026-11-23 05:00 UTC, 09:00 in Dubai
    private val start = 1_795_325_400_000L // 2026-11-22 05:30 UTC, 09:30 in Dubai
    private val time: (Long) -> String = { at ->
        SimpleDateFormat("HH:mm", Locale.UK).apply { timeZone = dubai }.format(Date(at))
    }
    private val channel = MediaEntry(
        id = "1:live:1569",
        providerId = 1L,
        remoteId = "1569",
        type = ContentType.LIVE,
        name = "BBC One London",
        hasCatchup = true,
        catchupDays = 3,
    )
    private val replayed = program("graham-norton", "The Graham Norton Show", start, start + 50 * minute)
    private val following = program("news", "BBC News", start + 50 * minute, start + 105 * minute)

    @Test
    fun theTopBarNamesTheChannelThenTheProgrammeAndWhenItAired() {
        val context = catchup(replayed)

        assertEquals("Yesterday 09:30–10:20", catchupAiredLabel(replayed, now, dubai, Locale.UK, time))
        val heading = context.catchupPlayerHeading(now, dubai, Locale.UK, time)
        assertEquals(parseProviderTitle(channel.name).displayTitle, heading.title)
        assertEquals("The Graham Norton Show · Yesterday 09:30–10:20", heading.subtitle)
    }

    @Test
    fun theNextProgrammeIsTheFirstToStartAfterIt() {
        val earlier = program("breakfast", "Breakfast", start - 60 * minute, start)
        val inside = program("inside", "Weather", start + 10 * minute, start + 20 * minute)
        // Some guides overlap their neighbours by a minute.
        val overlapping = following.copy(startAt = replayed.endAt - minute)
        val later = program("film", "Film", start + 105 * minute, start + 200 * minute)

        assertEquals(overlapping, nextCatchupProgram(replayed, listOf(later, earlier, inside, replayed, overlapping)))
        // A gap in the guide still leads to what comes next.
        assertEquals(later, nextCatchupProgram(replayed, listOf(earlier, replayed, later)))
        assertNull(nextCatchupProgram(replayed, listOf(earlier, replayed, inside)))
        assertNull(nextCatchupProgram(replayed, emptyList()))
    }

    @Test
    fun anArchivedNextProgrammePlaysNextAfterACountdown() {
        val content = catchupUpNextContent(catchup(replayed, following), channel, now, dubai, Locale.UK, time)

        assertEquals(following, content.program)
        assertEquals("UP NEXT", content.label)
        assertEquals("BBC News", content.title)
        assertEquals("Yesterday 10:20–11:15", content.meta)
        assertEquals(CatchupUpNextAction.Play, content.primary)
        assertEquals("Play next", content.playLabel)
        assertTrue(content.countdown)

        // Without the channel at hand, the catalog's own archive flag decides.
        assertEquals(CatchupUpNextAction.Play, catchupUpNextContent(catchup(replayed, following), null, now).primary)
        assertEquals(
            CatchupUpNextAction.GoLive,
            catchupUpNextContent(catchup(replayed, following.copy(hasArchive = false)), null, now).primary,
        )
    }

    @Test
    fun aNextProgrammeOnAirGoesLiveWithStartOverBesideIt() {
        val ended = program("earlier", "Earlier", now - 50 * minute, now - 10 * minute)
        val onAir = program("on-air", "Match of the Day", now - 10 * minute, now + 40 * minute)

        val content = catchupUpNextContent(catchup(ended, onAir), channel, now, dubai, Locale.UK, time)
        assertEquals(CatchupUpNextAction.GoLive, content.primary)
        assertEquals("On now · 08:50–09:40", content.meta)
        assertEquals("Start over", content.playLabel)
        assertFalse(content.countdown)

        // A channel whose archive cannot restart it offers only Go live.
        val noArchive = catchupUpNextContent(catchup(ended, onAir), channel.copy(hasCatchup = false), now)
        assertEquals(CatchupUpNextAction.GoLive, noArchive.primary)
        assertNull(noArchive.playLabel)
    }

    @Test
    fun withNothingToReplayNextTheCardGoesLive() {
        val missed = catchupUpNextContent(catchup(replayed, following.copy(hasArchive = false)), channel, now, dubai, Locale.UK, time)
        assertEquals(CatchupUpNextAction.GoLive, missed.primary)
        assertNull(missed.playLabel)
        assertFalse(missed.countdown)

        val ended = program("earlier", "Earlier", now - 50 * minute, now - 10 * minute)
        val upcoming = program("later", "Later", now + 20 * minute, now + 80 * minute)
        assertEquals(CatchupUpNextAction.GoLive, catchupUpNextContent(catchup(ended, upcoming), channel, now).primary)

        val unknown = catchupUpNextContent(catchup(replayed), channel, now)
        assertNull(unknown.program)
        assertEquals(CatchupUpNextAction.GoLive, unknown.primary)
        assertEquals(parseProviderTitle(channel.name).displayTitle, unknown.title)
        assertFalse(unknown.countdown)
    }

    @Test
    fun aStartOverThatReachedTheBroadcastGoesLive() {
        val onAir = program("on-air", "Match of the Day", now - 30 * minute, now + 20 * minute)

        val content = catchupUpNextContent(catchup(onAir, following), channel, now, dubai, Locale.UK, time)

        assertEquals("CAUGHT UP", content.label)
        assertEquals(onAir, content.program)
        assertEquals(CatchupUpNextAction.GoLive, content.primary)
        assertNull(content.playLabel)
        assertFalse(content.countdown)
    }

    @Test
    fun theNextProgrammeIsKeptOnlyForTheAttemptItWasLearnedFor() {
        val spec = PlaybackSpec(
            mediaId = channel.id,
            title = channel.name,
            uri = "https://example.invalid/timeshift/bbc.ts",
            channelList = listOf(channel),
            selectedChannelIndex = 0,
            playbackAttempt = 7L,
            catchup = catchup(replayed),
        )

        assertEquals(channel, spec.catchupChannel())
        assertEquals(following, spec.withCatchupNextProgram(spec, following)?.catchup?.nextProgram)
        assertNull(spec.withCatchupNextProgram(spec.copy(playbackAttempt = 8L), following))
        assertNull(spec.copy(catchup = catchup(replayed, following)).withCatchupNextProgram(spec, following))
        assertNull(spec.copy(catchup = null).withCatchupNextProgram(spec, following))
    }

    @Test
    fun theScheduleComesFromEveryLoadedScreen() {
        val later = program("film", "Film", start + 105 * minute, start + 200 * minute)
        val state = AppUiState(
            livePlayerPrograms = mapOf(channel.id to listOf(replayed)),
            guide = GuideState(programs = mapOf(channel.id to listOf(replayed, following))),
            details = DetailsState(entry = channel, programs = listOf(later)),
        )

        assertEquals(setOf(replayed, following, later), state.knownProgramsFor(channel.id).toSet())
        assertEquals(3, state.knownProgramsFor(channel.id).size)
        assertTrue(state.knownProgramsFor("1:live:other").isEmpty())
    }

    @Test
    fun theCardTakesTheDpadButNotBackOrMediaKeys() {
        assertTrue(catchupUpNextOwnsKey(KeyEvent.KEYCODE_DPAD_CENTER))
        assertTrue(catchupUpNextOwnsKey(KeyEvent.KEYCODE_DPAD_LEFT))
        assertTrue(catchupUpNextOwnsKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertFalse(catchupUpNextOwnsKey(KeyEvent.KEYCODE_BACK))
        assertFalse(catchupUpNextOwnsKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
    }

    private fun catchup(program: Program, next: Program? = null) = CatchupContext(
        channelId = channel.id,
        channelName = channel.name,
        program = program,
        nextProgram = next,
    )

    private fun program(id: String, title: String, startAt: Long, endAt: Long) = Program(
        id = id,
        providerId = 1L,
        channelId = "bbc1.uk",
        title = title,
        startAt = startAt,
        endAt = endAt,
    )
}
