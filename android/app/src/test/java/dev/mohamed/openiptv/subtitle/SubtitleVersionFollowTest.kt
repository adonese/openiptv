package dev.mohamed.openiptv.subtitle

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The same episode listed twice (an English and a Persian section of one provider, as with the
 * viewer's two copies of The Durrells S01E01): subtitle work on one copy carries to the other.
 */
class SubtitleVersionFollowTest {
    @get:Rule val temporary = TemporaryFolder()

    private val account = "account-a"
    private val englishEpisode = "1:episode:185181"
    private val persianEpisode = "1:episode:2174377"
    private val englishSeries = "1:series:3044"
    private val persianSeries = "1:series:51005"
    private val versions = mapOf(
        englishEpisode to listOf(persianEpisode),
        persianEpisode to listOf(englishEpisode),
        englishSeries to listOf(persianSeries),
        persianSeries to listOf(englishSeries),
    )
    private val translationId = "ba0029f32bb8bdff2d929ad00628febc"

    @Test fun aVersionTheViewerHasNotSetUpUsesTheirTranslationAndTimingFromAnother() {
        val world = World()
        val translated = world.chooseTranslation(englishEpisode, sourceFileId = 3_267_379L, delayMs = 2_000L)

        val copy = requireNotNull(world.follower.follow(account, persianEpisode, persianSeries))

        assertTrue(copy.isVersionCopy())
        assertEquals(translated.resultId, copy.resultId)
        assertEquals(3_267_379L, copy.fileId)
        assertEquals("ar", copy.language)
        assertEquals(2_000L, copy.delayMs)
        assertEquals("A later choice from any device must still win", translated.changedAt, copy.changedAt)
        assertEquals(copy, world.preferences.preference(account, persianEpisode))
        assertNull("Following the same choice again writes nothing", world.follower.follow(account, persianEpisode, persianSeries))
        assertEquals(translated, world.preferences.preference(account, englishEpisode))
    }

    @Test fun aChoiceMadeOnThisVersionIsKept() {
        val world = World()
        world.chooseTranslation(englishEpisode, sourceFileId = 3_267_379L, delayMs = 2_000L)
        val own = world.chooseFile(persianEpisode, fileId = 3_267_425L, language = "en", delayMs = 29_130L)
        assertNull(world.follower.follow(account, persianEpisode, persianSeries))
        assertEquals(own, world.preferences.preference(account, persianEpisode))

        val off = world.preferences.selectOff(account, persianEpisode)
        assertNull(world.follower.follow(account, persianEpisode, persianSeries))
        assertEquals(off, world.preferences.preference(account, persianEpisode))
    }

    @Test fun aFollowedChoiceTracksTheOtherVersionUntilTheViewerChangesThisOne() {
        val world = World()
        world.chooseFile(englishEpisode, fileId = 11L, language = "en", delayMs = 1_000L)
        world.follower.follow(account, persianEpisode, null)

        val newer = world.chooseTranslation(englishEpisode, sourceFileId = 11L, delayMs = 1_200L)
        val followed = requireNotNull(world.follower.follow(account, persianEpisode, null))
        assertEquals(newer.resultId, followed.resultId)
        assertEquals(1_200L, followed.delayMs)

        // Timing set here makes the choice this version's own.
        val own = requireNotNull(world.preferences.updateOpenSubtitlesDelay(account, persianEpisode, 28_000L))
        assertFalse(own.isVersionCopy())
        world.chooseFile(englishEpisode, fileId = 12L, language = "en", delayMs = 0L)
        assertNull(world.follower.follow(account, persianEpisode, null))
        assertEquals(own, world.preferences.preference(account, persianEpisode))
    }

    @Test fun onlyTheViewersOwnChoicesAreFollowedAndTheNewestWins() {
        val older = preference(englishEpisode, fileId = 1L, changedAt = 10L, eventId = "a")
        val newer = preference("third", fileId = 2L, changedAt = 20L, eventId = "b")
        val copy = subtitleVersionCopy(preference("fourth", fileId = 3L, changedAt = 30L, eventId = "c"), "fourth")
        val accept = { it: SubtitlePreference -> it.kind == SubtitlePreferenceKind.OPEN_SUBTITLES }

        assertEquals(newer, subtitleVersionChoiceToFollow(null, listOf(older, newer, copy), accept))
        assertEquals(newer, subtitleVersionChoiceToFollow(copy, listOf(older, newer), accept))
        assertNull(subtitleVersionChoiceToFollow(older, listOf(newer), accept))
        assertEquals(subtitleVersionCopy(newer, persianEpisode), subtitleVersionCopy(newer, persianEpisode))
    }

    @Test fun theSeriesChoiceFollowsSoLaterEpisodesGetTheSameSubtitles() {
        val world = World()
        val series = world.preferences.selectEmbedded(account, englishSeries, SubtitleTrackDescriptor(language = "ar"))
        world.seriesPolicies.remember(series, SubtitleSearchResult("translation:$translationId", 3_267_379L, "e1.srt", "ar"))
        world.markers.remember(account, englishSeries, LiveTranslationMarker("en", "ar"))

        world.follower.follow(account, persianEpisode, persianSeries)

        val copy = requireNotNull(world.preferences.preference(account, persianSeries))
        assertTrue(copy.isVersionCopy())
        assertEquals("ar", copy.track?.language)
        val policy = requireNotNull(world.seriesPolicies.policy(account, persianSeries))
        assertEquals(copy.eventId, policy.preferenceEventId)
        assertTrue(policy.translated)
        assertEquals(LiveTranslationMarker("en", "ar"), world.markers.marker(account, persianSeries))
        val nextEpisode = SubtitleMediaIdentity("The Durrells", seasonNumber = 1, episodeNumber = 2, type = SubtitleMediaType.EPISODE)
        val request = requireNotNull(automaticEpisodeSubtitleRequest("1:episode:2174378", nextEpisode, null, copy, policy))
        assertEquals("ar", request.policy.language)
        assertTrue(request.policy.translated)

        // The other version's own series choice is never replaced.
        val ownSeries = world.preferences.selectEmbedded(account, persianSeries, SubtitleTrackDescriptor(language = "en"))
        world.follower.follow(account, persianEpisode, persianSeries)
        assertEquals(ownSeries, world.preferences.preference(account, persianSeries))
    }

    @Test fun aChoiceSavedMeanwhileIsNeverOverwritten() {
        val world = World()
        val stale = world.preferences.preference(account, persianEpisode)
        val manual = world.preferences.selectOff(account, persianEpisode)
        val source = world.chooseFile(englishEpisode, fileId = 5L, language = "en", delayMs = 0L)
        assertFalse(world.preferences.replaceIfUnchanged(stale, subtitleVersionCopy(source, persianEpisode)))
        assertEquals(manual, world.preferences.preference(account, persianEpisode))
    }

    @Test fun aChoiceForThisVersionFromAnotherDeviceReplacesAFollowedOne() {
        val world = World()
        world.chooseTranslation(englishEpisode, sourceFileId = 3_267_379L, delayMs = 2_000L)
        val copy = requireNotNull(world.follower.follow(account, persianEpisode, null))
        val remote = preference(persianEpisode, fileId = 3_267_425L, changedAt = copy.changedAt - 60_000L, eventId = "remote")

        assertEquals(remote, world.preferences.merge(remote))
        assertNull(world.follower.follow(account, persianEpisode, null))
        assertEquals(remote, world.preferences.preference(account, persianEpisode))
    }

    @Test fun aNewFileIsAlignedToTheTimingThisVersionAlreadyHas() {
        // The Persian copy plays 27.13 s later than the English one. On the English copy the
        // Arabic translation's source file needed +2.00 s; on the Persian copy the viewer timed a
        // different English file at +29.13 s. Both files follow the same dialogue.
        val speech = dialogue(Random(7))
        val arabicFile = speech.shifted(-2_000L, "سطر")
        val persianEnglishFile = speech.shifted(-2_000L, "Line", jitter = Random(8))

        val seed = seedSubtitleTiming(
            targetFileId = 3_267_379L,
            targetCues = { arabicFile },
            own = TimedSubtitleFile(3_267_425L, 29_130L, SubtitleTimingOrigin.THIS_VERSION) { persianEnglishFile },
            // The other copy's timing for this very file is 27 s off here; this copy's own timing wins.
            others = listOf(TimedSubtitleFile(3_267_379L, 2_000L, SubtitleTimingOrigin.OTHER_VERSION) { arabicFile }),
            anchorMs = 600_000L,
        )

        assertEquals(SubtitleTimingOrigin.THIS_VERSION, seed.origin)
        assertTrue("delay=${seed.delayMs}", abs(seed.delayMs - 29_130L) <= 100L)
    }

    @Test fun withoutTimingHereAnotherVersionsTimingIsUsedAndMarked() {
        val seed = seedSubtitleTiming(
            targetFileId = 3_267_379L,
            targetCues = { error("The same file needs no alignment") },
            own = TimedSubtitleFile(9L, 0L, SubtitleTimingOrigin.THIS_VERSION) { error("Zero is not timing") },
            others = listOf(TimedSubtitleFile(3_267_379L, 2_000L, SubtitleTimingOrigin.OTHER_VERSION) { null }),
        )
        assertEquals(SubtitleTimingSeed(2_000L, SubtitleTimingOrigin.OTHER_VERSION), seed)
        assertTrue(seed.fromOtherVersion)

        val same = seedSubtitleTiming(
            targetFileId = 9L,
            targetCues = { null },
            own = TimedSubtitleFile(9L, 1_500L, SubtitleTimingOrigin.THIS_VERSION) { null },
            others = emptyList(),
        )
        assertEquals(SubtitleTimingSeed(1_500L, SubtitleTimingOrigin.THIS_VERSION), same)
        assertFalse(same.fromOtherVersion)
        assertEquals(SubtitleTimingSeed.NONE, seedSubtitleTiming(1L, { null }, null, emptyList()))
    }

    @Test fun anotherFrameRateOrAnotherEpisodeIsNotGuessed() {
        val speech = dialogue(Random(11))
        val reference = speech.shifted(0L, "Line")
        val pal = speech.map { (start, end) -> (start * 24_000.0 / 1_001.0 / 25.0).toLong() to (end * 24_000.0 / 1_001.0 / 25.0).toLong() }
            .cues("Line")
        val unrelated = dialogue(Random(12)).shifted(0L, "Other")

        assertNull(alignedSubtitleDelayMs(reference, 5_000L, pal))
        assertNull(alignedSubtitleDelayMs(reference, 5_000L, unrelated))
        assertTrue(abs(requireNotNull(alignedSubtitleDelayMs(reference, 5_000L, reference)) - 5_000L) <= 40L)
    }

    @Test fun pickingAnotherVersionsTranslationHereIsTimedForThisVersion() {
        val world = World()
        val speech = dialogue(Random(21))
        world.chooseTranslation(englishEpisode, sourceFileId = 3_267_379L, delayMs = 2_000L,
            text = speech.shifted(-2_000L, "سطر").srt())
        world.chooseFile(persianEpisode, fileId = 3_267_425L, language = "en", delayMs = 29_130L,
            text = speech.shifted(-2_000L, "Line", jitter = Random(22)).srt())

        val choices = world.follower.otherVersionChoices(account, persianEpisode)
        assertEquals(listOf("translation:$translationId"), choices.map(SubtitlePreference::resultId))
        val translation = requireNotNull(world.cache.storedTranslation(translationId, 3_267_379L, "ar", "ar"))
        val seed = world.follower.seedTiming(account, persianEpisode, translation, anchorMs = 900_000L)

        assertEquals(SubtitleTimingOrigin.THIS_VERSION, seed.origin)
        assertTrue("delay=${seed.delayMs}", abs(seed.delayMs - 29_130L) <= 100L)

        // Without timing of its own, a copy starts from the other copy's, marked as such.
        world.preferences.selectOff(account, persianEpisode)
        val carried = world.follower.seedTiming(account, persianEpisode, translation)
        assertEquals(SubtitleTimingSeed(2_000L, SubtitleTimingOrigin.OTHER_VERSION), carried)
    }

    private inner class World {
        val context = MemoryContext(temporary.newFolder())
        val preferences = SubtitlePreferenceStore(context)
        val selections = SubtitleSelectionStore(context)
        val cache = SubtitleCache(context)
        val seriesPolicies = SeriesOnlineSubtitleStore(context)
        val markers = LiveTranslationMarkerStore(context)
        val follower = SubtitleVersionFollower(preferences, selections, cache, seriesPolicies, markers) {
            versions[it].orEmpty()
        }

        fun chooseFile(
            mediaId: String,
            fileId: Long,
            language: String,
            delayMs: Long,
            text: String = "1\n00:00:01,000 --> 00:00:02,000\nHello\n",
        ): SubtitlePreference {
            val result = SubtitleSearchResult("result:$fileId", fileId, "file-$fileId.srt", language)
            val artifact = cache.store(result, text.toByteArray(), "file-$fileId.srt")
            val selection = selections.select(mediaId, artifact, delayMs = delayMs, namespace = account)
            return preferences.selectOpenSubtitles(account, mediaId, selection)
        }

        fun chooseTranslation(
            mediaId: String,
            sourceFileId: Long,
            delayMs: Long,
            text: String = "1\n00:00:01,000 --> 00:00:02,000\nمرحبا\n",
        ): SubtitlePreference {
            val artifact = cache.storeTranslation(translationId, sourceFileId, "ar", "ar · Translated from English", text)
            val selection = selections.select(mediaId, artifact, delayMs = delayMs, namespace = account)
            return preferences.selectOpenSubtitles(account, mediaId, selection)
        }
    }

    private fun preference(mediaId: String, fileId: Long, changedAt: Long, eventId: String) = SubtitlePreference(
        namespace = account, mediaId = mediaId, kind = SubtitlePreferenceKind.OPEN_SUBTITLES,
        resultId = "result:$fileId", fileId = fileId, language = "en", format = SubtitleFormat.SRT,
        changedAt = changedAt, eventId = eventId,
    )

    /** About 45 minutes of dialogue at the pace of a drama episode, on the video's clock. */
    private fun dialogue(random: Random): List<Pair<Long, Long>> {
        val lines = ArrayList<Pair<Long, Long>>()
        var at = 40_000L
        while (at < 45L * 60_000L) {
            val length = 900L + random.nextLong(3_600L)
            lines += at to at + length
            at += length + 150L + random.nextLong(if (random.nextInt(12) == 0) 25_000L else 3_500L)
        }
        return lines
    }

    private fun List<Pair<Long, Long>>.shifted(byMs: Long, text: String, jitter: Random? = null): List<SubtitleCue> =
        mapNotNull { (start, end) ->
            val wobble = jitter?.nextLong(-60L, 61L) ?: 0L
            (start + byMs + wobble to end + byMs + wobble).takeIf { it.first >= 0L }
        }.cues(text)

    private fun List<Pair<Long, Long>>.cues(text: String): List<SubtitleCue> =
        mapIndexed { index, (start, end) -> SubtitleCue(start, end, "$text ${index + 1}") }

    private fun List<SubtitleCue>.srt(): String = mapIndexed { index, cue ->
        "${index + 1}\n${timestamp(cue.startTimeMs)} --> ${timestamp(cue.endTimeMs)}\n${cue.text}\n"
    }.joinToString("\n")

    private fun timestamp(ms: Long): String = String.format(
        Locale.ROOT, "%02d:%02d:%02d,%03d", ms / 3_600_000L, ms / 60_000L % 60L, ms / 1_000L % 60L, ms % 1_000L,
    )

    private class MemoryContext(private val directory: File) : ContextWrapper(null) {
        private val stores = mutableMapOf<String, SharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = directory
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            stores.getOrPut(name) { MemoryPreferences() }
    }

    private class MemoryPreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getAll(): Map<String, *> = values.toMap()
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String, value: String?) = apply { updates[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { updates[key] = values?.toSet() }
            override fun putInt(key: String, value: Int) = apply { updates[key] = value }
            override fun putLong(key: String, value: Long) = apply { updates[key] = value }
            override fun putFloat(key: String, value: Float) = apply { updates[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { updates[key] = value }
            override fun remove(key: String) = apply { updates[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) values.clear()
                updates.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
