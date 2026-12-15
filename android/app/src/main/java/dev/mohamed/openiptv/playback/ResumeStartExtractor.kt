@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SniffFailure
import android.net.Uri

/** Long enough for the player thread to prepare and move the load; it normally takes milliseconds. */
internal const val RESUME_SEEK_BACK_MAX_WAIT_MS = 1_000L

/**
 * For a play that starts at a saved position. Once a container's index is read (Matroska Cues or an
 * MP4 moov at the end of the file), the extractor seeks back to the first media data, and the
 * player's move to the saved position cancels that load right away. Opening the seek-back first
 * cost every resume one more provider round trip that never read a byte. Holding that first
 * seek-back lets Media3's cancel (it interrupts the loading thread) arrive before the open; if it
 * does not arrive in time, the seek-back goes ahead as before.
 */
internal class ResumeStartExtractor(
    private val delegate: Extractor,
    private val maxWaitMs: Long = RESUME_SEEK_BACK_MAX_WAIT_MS,
    private val sleep: (Long) -> Unit = Thread::sleep,
) : Extractor {
    @Volatile private var tracksEnded = false
    @Volatile private var seekable = false
    private var settled = false

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)
    override fun getSniffFailureDetails(): List<SniffFailure> = delegate.sniffFailureDetails

    override fun init(output: ExtractorOutput) {
        delegate.init(object : ExtractorOutput by output {
            override fun endTracks() {
                tracksEnded = true
                output.endTracks()
            }

            override fun seekMap(seekMap: SeekMap) {
                seekable = seekMap.isSeekable
                output.seekMap(seekMap)
            }
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val result = delegate.read(input, seekPosition)
        // Only the first seek once the player can prepare (tracks and a seekable index known).
        // DTS in Matroska ends its tracks only after reading media, so it never waits here.
        if (result == Extractor.RESULT_SEEK && !settled && tracksEnded && seekable) {
            settled = true
            try {
                sleep(maxWaitMs)
            } catch (_: InterruptedException) {
                // The load was cancelled; the loading loop now ends without opening the seek-back.
                Thread.currentThread().interrupt()
            }
        }
        return result
    }

    override fun seek(position: Long, timeUs: Long) {
        // Every load starts with a seek; one after the tracks are known means the player moved the
        // load (to the saved position or elsewhere), so later seeks never wait.
        if (tracksEnded) settled = true
        delegate.seek(position, timeUs)
    }

    override fun release() = delegate.release()
    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}

/** Wraps every extractor of [delegate]; configuration calls reach [delegate] unchanged. */
internal class ResumeStartExtractorsFactory(
    private val delegate: ExtractorsFactory,
) : ExtractorsFactory by delegate {
    override fun createExtractors(): Array<Extractor> =
        delegate.createExtractors().map(::ResumeStartExtractor).toTypedArray()

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        delegate.createExtractors(uri, responseHeaders).map(::ResumeStartExtractor).toTypedArray()
}
