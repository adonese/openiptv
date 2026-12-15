@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The redirect the prewarmer resolves must be the one the player opens: the player's requests
 * come from Media3's own progressive loader, with the headers it adds by itself.
 */
@RunWith(AndroidJUnit4::class)
class StreamRedirectPrewarmDeviceTest {
    @Test
    fun aPrewarmedPlayOpensTheProbesTargetFromItsFirstRequest() {
        // A target stored for the stream is found by the player's own requests. openPlayer no
        // longer probes an MKV; a stored target comes from the credits card or a recent reopen.
        assertPlayerOpensTheProbesTarget(prewarmed = episode(), played = episode())
    }

    @Test
    fun onlyAnHlsItemIsProbedWhenItsPlayStarts() {
        // Specs as the providers fill them: the MIME type comes from the URL or container extension.
        fun providerSpec(uri: String, extension: String = "") =
            episode().copy(uri = uri, mimeType = UrlTools.playbackMimeType(uri, extension))
        val cases = listOf(
            // spec to (PlayerFactory's own HLS branch, plays as HLS)
            providerSpec("$PROVIDER_ORIGIN/series/fixture/fixture/41.mkv") to (false to false),
            providerSpec("$PROVIDER_ORIGIN/movie/fixture/fixture/7.mp4").copy(mimeType = null) to (false to false),
            providerSpec("$PROVIDER_ORIGIN/live/fixture/fixture/9.ts") to (false to false),
            providerSpec("$PROVIDER_ORIGIN/fixture/fixture/9", extension = "ts") to (false to false),
            // A MIME type leaves HLS to DefaultMediaSourceFactory, which still builds HLS.
            providerSpec("$PROVIDER_ORIGIN/live/fixture/fixture/9.m3u8") to (false to true),
            providerSpec("$PROVIDER_ORIGIN/hls/index.m3u8").copy(mimeType = null) to (true to true),
        )
        cases.forEach { (spec, expected) ->
            val item = spec.toMediaItem()
            val (branch, hls) = expected
            assertEquals("${spec.uri} ${spec.mimeType}", branch, item.takesIptvHlsBranch())
            assertEquals("${spec.uri} ${spec.mimeType}", hls, item.playsAsHls())
            assertEquals("${spec.uri} ${spec.mimeType}", hls, prewarmsRedirectAtOpen(item.playsAsHls(), livePreviewPending = false))
        }
    }

    @Test
    fun theCreditsCardPrewarmServesTheNextEpisodeHandoff() {
        // prewarmNextEpisodeRedirect stamps only the account; openPlayer adds the attempt later.
        val next = episode()
        val handoff = next.copy(
            playbackAttempt = 9_001L,
            playbackAttemptStartedAt = 1_763_660_000_000L,
            requestedElapsedMs = 9_000L,
            nextEpisodeHandoff = true,
        )
        assertPlayerOpensTheProbesTarget(prewarmed = next, played = handoff)
    }

    private fun assertPlayerOpensTheProbesTarget(prewarmed: PlaybackSpec, played: PlaybackSpec) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // 120 s, Cues at the end, so one load reopens twice; see assets/README.md.
        val video = instrumentation.context.assets.open("saved-resume-cues-at-end.mkv").use { it.readBytes() }
        val cache = StreamRedirectCache().apply { seedRedirectingOrigins(listOf(PROVIDER_ORIGIN)) }

        val probed = CopyOnWriteArrayList<String>()
        val redirector = OkHttpClient.Builder().addInterceptor { chain ->
            probed += chain.request().url.toString()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302).message("Found")
                .header("Location", TARGET).body(ByteArray(0).toResponseBody()).build()
        }.build()
        StreamRedirectPrewarmer(
            StreamRedirectPrewarmer.redirectProbeClient(redirector), cache, Executor { it.run() }, resolveHost = {},
        ).prewarm(prewarmed)
        assertEquals(listOf(ORIGINAL), probed)

        // PlayerFactory's composition: the item's own headers and observation spec.
        val item = played.toMediaItem()
        val tag = item.localConfiguration?.tag as PlaybackMediaItemTag
        val opened = CopyOnWriteArrayList<DataSpec>()
        val source = ProgressiveMediaSource.Factory(DataSource.Factory {
            RedirectReusingHttpDataSource(RecordingHttpDataSource(video, opened), tag.headers, tag.spec, cache)
        }).createMediaSource(item)

        val ready = CountDownLatch(1)
        var player: ExoPlayer? = null
        try {
            instrumentation.runOnMainSync {
                player = ExoPlayer.Builder(instrumentation.targetContext).build().apply {
                    addListener(object : Player.Listener {
                        override fun onPlaybackStateChanged(state: Int) {
                            if (state == Player.STATE_READY) ready.countDown()
                        }
                    })
                    setMediaSource(source)
                    prepare()
                }
            }
            assertTrue("never ready; opened ${opened.map { it.uri }}", ready.await(30, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync { player?.release() }
        }

        val uris = opened.map { it.uri.toString() }
        // What Media3 itself puts on the requests, which the prewarmer cannot know.
        assertEquals("1", opened.first().httpRequestHeaders["Icy-MetaData"])
        assertTrue("no reopen within a load: $uris", opened.any { it.httpRequestHeaders["If-Range"] == ETAG })
        // Header, Cues and media all go to the probe's target; the redirector saw only the probe.
        assertEquals(TARGET, uris.first())
        assertTrue("the player went to the redirector: $uris", uris.all { it == TARGET })
    }

    private fun episode() = PlaybackSpec(
        mediaId = "7:episode:41", title = "Fixture", uri = ORIGINAL,
        progressAccountNamespace = "fixture-owner", progressAccountEpoch = 1L,
        selectedEpisodeIndex = 1, parentSeriesMediaId = "7:series:4",
        progressSourceSnapshot = PlaybackProgressSourceSnapshot(
            mediaId = "7:episode:41", providerId = 7L, rootMediaId = "7:series:4",
            mediaType = ContentType.EPISODE, canonicalTitle = "Fixture", year = null,
            externalIds = emptyMap(), seasonNumber = 1, episodeNumber = 2, providerConfigurationRevision = 3L,
        ),
    )

    private companion object {
        const val PROVIDER_ORIGIN = "http://provider.test"
        const val ORIGINAL = "$PROVIDER_ORIGIN/series/fixture/fixture/41.mkv"
        const val TARGET = "http://cdn.test/edge/41.mkv?token=fixture"
    }
}

private const val ETAG = "\"fixture-41\""

/** Serves one in-memory file for any URL, records each open, and answers with a strong ETag. */
private class RecordingHttpDataSource(
    private val video: ByteArray,
    private val opened: MutableList<DataSpec>,
) : HttpDataSource {
    private var uri: Uri? = null
    private var position = 0

    override fun open(dataSpec: DataSpec): Long {
        opened += dataSpec
        uri = dataSpec.uri
        position = dataSpec.position.toInt()
        return (video.size - position).toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (position >= video.size) return C.RESULT_END_OF_INPUT
        val count = minOf(length, video.size - position)
        System.arraycopy(video, position, buffer, offset, count)
        position += count
        return count
    }

    override fun getUri(): Uri? = uri

    override fun getResponseCode(): Int = if (uri == null) -1 else 206

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (uri == null) emptyMap() else mapOf("ETag" to listOf(ETAG))

    override fun close() {
        uri = null
    }

    override fun addTransferListener(transferListener: TransferListener) = Unit
    override fun setRequestProperty(name: String, value: String) = Unit
    override fun clearRequestProperty(name: String) = Unit
    override fun clearAllRequestProperties() = Unit
}
