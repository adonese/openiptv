package dev.mohamed.openiptv.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeFillerTest {
    @Test
    fun withTheSwitchOffNextIsAlwaysTheVeryNextEpisode() {
        val queue = listOf(
            episode(1, "CANON"), episode(2, "FILLER", skippable = true), episode(3, "RECAP", skippable = true),
            episode(4, "MIXED"), episode(5), episode(6, "FILLER", skippable = true),
        )
        queue.indices.forEach { index ->
            assertEquals((index + 1).takeIf { it < queue.size }, nextEpisodeIndex(queue, index, skipFiller = false))
        }
        assertNull(nextEpisodeIndex(queue, -1, skipFiller = false))
        assertNull(nextEpisodeIndex(emptyList(), 0, skipFiller = false))
    }

    @Test
    fun aRunOfFillerAndRecapsIsPassedOverInOneStep() {
        // One Piece 53 → 54-57 filler, a recap → 58.
        val queue = listOf(
            episode(53, "CANON"), episode(54, "FILLER", skippable = true), episode(55, "FILLER", skippable = true),
            episode(56, "FILLER", skippable = true), episode(57, "RECAP", skippable = true), episode(58, "CANON"),
        )
        assertEquals(5, nextEpisodeIndex(queue, 0, skipFiller = true))
        // Picked explicitly, a filler episode still leads on to the next canon one.
        assertEquals(5, nextEpisodeIndex(queue, 2, skipFiller = true))
        assertNull(nextEpisodeIndex(queue, 5, skipFiller = true))
    }

    @Test
    fun fillerAtTheEndOfTheQueueLeavesNoNextEpisode() {
        val queue = listOf(episode(1, "CANON"), episode(2, "FILLER", skippable = true), episode(3, "RECAP", skippable = true))
        assertNull(nextEpisodeIndex(queue, 0, skipFiller = true))
        assertEquals(1, nextEpisodeIndex(queue, 0, skipFiller = false))
    }

    @Test
    fun mixedUnlabelledAndUnagreedEpisodesAreNeverPassedOver() {
        val queue = listOf(
            episode(1, "CANON"),
            episode(2, "MIXED"),
            episode(3),
            // A filler kind the sources did not agree on is shown, never skipped.
            episode(4, "FILLER"),
            episode(5, "ANIME_CANON"),
            // A stray skippable flag on a kind that can never be skipped is ignored.
            episode(6, "MIXED", skippable = true),
            episode(7, "CANON"),
        )
        (0 until queue.lastIndex).forEach { index ->
            assertEquals(index + 1, nextEpisodeIndex(queue, index, skipFiller = true))
        }
        assertFalse(queue[5].fillerSkippable)
        assertTrue(episode(8, "RECAP", skippable = true).fillerSkippable)
    }

    @Test
    fun theLabelReadsBackFromEpisodeMetadata() {
        val labelled = episode(54, "FILLER", skippable = true).let {
            it.copy(metadata = it.metadata + (EpisodeFillerKeys.NUMBER to "54"))
        }
        assertEquals(EpisodeFillerKind.FILLER, labelled.fillerKind)
        assertEquals(54, labelled.fillerNumber)
        assertNull(episode(1).fillerKind)
        assertNull(episode(1, "SOMETHING_NEW").fillerKind)
        assertEquals("FILLER|true|54", episodeFillerSignature(labelled.metadata))
        assertEquals("", episodeFillerSignature(episode(1).metadata))
    }

    private fun episode(number: Int, kind: String? = null, skippable: Boolean = false) = Episode(
        id = "7:episode:$number",
        providerId = 7L,
        seriesRemoteId = "one-piece",
        seasonNumber = 1,
        episodeNumber = number,
        name = "Episode $number",
        streamUrl = "https://example.invalid/$number.mkv",
        metadata = buildMap {
            kind?.let { put(EpisodeFillerKeys.KIND, it) }
            if (skippable) put(EpisodeFillerKeys.SKIPPABLE, "true")
        },
    )
}
