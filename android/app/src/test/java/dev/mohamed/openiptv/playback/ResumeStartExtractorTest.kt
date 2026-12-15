package dev.mohamed.openiptv.playback

import androidx.media3.common.C
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResumeStartExtractorTest {
    /** Plays back a script of read results; a step may publish the index and tracks first. */
    private class ScriptedExtractor(private val steps: List<Pair<Int, (ExtractorOutput) -> Unit>>) : Extractor {
        private lateinit var output: ExtractorOutput
        private var next = 0
        val seeks = mutableListOf<Long>()
        override fun sniff(input: ExtractorInput) = true
        override fun init(output: ExtractorOutput) { this.output = output }
        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            val (result, publish) = steps[next++]
            publish(output)
            return result
        }
        override fun seek(position: Long, timeUs: Long) { seeks += position }
        override fun release() = Unit
    }

    private val input = DefaultExtractorInput({ _, _, _ -> C.RESULT_END_OF_INPUT }, 0, C.LENGTH_UNSET.toLong())
    private val nothing: (ExtractorOutput) -> Unit = {}
    private val indexAndTracks: (ExtractorOutput) -> Unit = { output ->
        output.seekMap(SeekMap.Unseekable(60_000_000L, 0L).seekable())
        output.endTracks()
    }

    private fun SeekMap.seekable(): SeekMap = object : SeekMap by this {
        override fun isSeekable() = true
    }

    private fun wrap(delegate: Extractor, sleeps: MutableList<Long>, onSleep: () -> Unit = {}) =
        ResumeStartExtractor(delegate, maxWaitMs = 1_000L, sleep = { sleeps += it; onSleep() }).apply {
            init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = throw UnsupportedOperationException()
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) = Unit
            })
            // Media3 starts every load with a seek, before anything is known.
            seek(0L, 0L)
        }

    @Test
    fun theSeekBackAfterTheIndexWaitsForTheCancelOnce() {
        // Matroska with Cues at the end: seek to the Cues, read them, then seek back to the first cluster.
        val delegate = ScriptedExtractor(listOf(
            Extractor.RESULT_CONTINUE to nothing,
            Extractor.RESULT_SEEK to nothing,
            Extractor.RESULT_CONTINUE to nothing,
            Extractor.RESULT_SEEK to indexAndTracks,
            Extractor.RESULT_SEEK to nothing,
        ))
        val sleeps = mutableListOf<Long>()
        val extractor = wrap(delegate, sleeps)
        val position = PositionHolder()

        repeat(4) { extractor.read(input, position) }
        assertEquals("only the seek back after the index waits", listOf(1_000L), sleeps)
        assertEquals(Extractor.RESULT_SEEK, extractor.read(input, position))
        assertEquals(listOf(1_000L), sleeps)
    }

    @Test
    fun aCancelEndsTheWaitAndKeepsTheInterrupt() {
        val delegate = ScriptedExtractor(listOf(Extractor.RESULT_SEEK to indexAndTracks))
        val extractor = wrap(delegate, mutableListOf()) { throw InterruptedException() }

        try {
            assertEquals(Extractor.RESULT_SEEK, extractor.read(input, PositionHolder()))
            assertTrue("the loader clears the flag after the cancelled load", Thread.interrupted())
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun nothingWaitsOnceThePlayerHasMovedTheLoad() {
        // MP4 with moov first: the player moved the load before any seek; a later sample seek must not wait.
        val delegate = ScriptedExtractor(listOf(
            Extractor.RESULT_CONTINUE to indexAndTracks,
            Extractor.RESULT_SEEK to nothing,
        ))
        val sleeps = mutableListOf<Long>()
        val extractor = wrap(delegate, sleeps)
        extractor.read(input, PositionHolder())
        extractor.seek(4_000_000L, 600_000_000L)

        assertEquals(Extractor.RESULT_SEEK, extractor.read(input, PositionHolder()))
        assertEquals(emptyList<Long>(), sleeps)
        assertEquals(listOf(0L, 4_000_000L), delegate.seeks)
    }

    @Test
    fun anUnseekableStreamNeverWaits() {
        val delegate = ScriptedExtractor(listOf(
            Extractor.RESULT_SEEK to { output: ExtractorOutput ->
                output.seekMap(SeekMap.Unseekable(60_000_000L))
                output.endTracks()
            },
        ))
        val sleeps = mutableListOf<Long>()
        wrap(delegate, sleeps).read(input, PositionHolder())
        assertEquals(emptyList<Long>(), sleeps)
    }

    @Test
    fun tracksStillWaitingForMediaNeverWait() {
        // Matroska DTS: the index is known but the tracks end only after reading a sample.
        val delegate = ScriptedExtractor(listOf(
            Extractor.RESULT_SEEK to { output: ExtractorOutput -> output.seekMap(SeekMap.Unseekable(1L).seekable()) },
        ))
        val sleeps = mutableListOf<Long>()
        wrap(delegate, sleeps).read(input, PositionHolder())
        assertEquals(emptyList<Long>(), sleeps)
    }
}
