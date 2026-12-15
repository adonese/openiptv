@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.view.Surface
import androidx.media3.common.Player
import androidx.test.filters.SdkSuppress
import java.io.File
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.PlaybackRuntime
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerControllerConnectionTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun failedConnectionOffersRetryAndRebuildsItsFuture() {
        val session = LocalSession()
        val requests = AtomicInteger()
        val attempt = mutableStateOf(1L)
        val visible = mutableStateOf(true)
        val latest = AtomicReference(PlayerControllerConnection())
        try {
            showConnection(attempt, mutableStateOf(0L), visible, latest) { _, listener ->
                if (requests.incrementAndGet() == 1) {
                    Futures.immediateFailedFuture<MediaController>(SecurityException("Fixture rejected connection"))
                } else {
                    session.connect(listener)
                }
            }
            compose.waitUntil(5_000L) { latest.get().error != null }
            compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).assertIsDisplayed().performClick()
            compose.waitUntil(5_000L) { latest.get().controller != null }
            assertEquals(2, requests.get())
            assertNull(latest.get().error)

            val connected = latest.get().controller
            // A normal next episode changes the playback attempt but keeps a healthy session.
            compose.runOnIdle { attempt.value++ }
            compose.waitForIdle()
            assertEquals(2, requests.get())
            assertSame(connected, latest.get().controller)
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            session.close()
        }
    }

    @Test
    fun disconnectedSessionCanBeReplacedByAnExplicitRetry() {
        val firstSession = LocalSession()
        val secondSession = LocalSession()
        val selectedSession = AtomicReference(firstSession)
        val requests = AtomicInteger()
        val visible = mutableStateOf(true)
        val latest = AtomicReference(PlayerControllerConnection())
        try {
            showConnection(mutableStateOf(1L), mutableStateOf(0L), visible, latest) { _, listener ->
                requests.incrementAndGet()
                selectedSession.get().connect(listener)
            }
            compose.waitUntil(5_000L) { latest.get().controller != null }
            val disconnectedController = latest.get().controller
            firstSession.close()
            compose.waitUntil(5_000L) { latest.get().error != null }
            assertNull(latest.get().controller)
            assertEquals(1, requests.get())

            selectedSession.set(secondSession)
            compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).performClick()
            compose.waitUntil(5_000L) { latest.get().controller != null }
            assertEquals(2, requests.get())
            assertNotSame(disconnectedController, latest.get().controller)
            assertNull(latest.get().error)
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            firstSession.close()
            secondSession.close()
        }
    }

    @Test
    fun accountBoundaryCancelsOldConnectionWithoutPublishingItsLaterFailure() {
        val session = LocalSession()
        val pending = SettableFuture.create<MediaController>()
        val requests = AtomicInteger()
        val accountEpoch = mutableStateOf(0L)
        val visible = mutableStateOf(true)
        val latest = AtomicReference(PlayerControllerConnection())
        try {
            showConnection(mutableStateOf(1L), accountEpoch, visible, latest) { _, listener ->
                if (requests.incrementAndGet() == 1) pending else session.connect(listener)
            }
            compose.waitForIdle()
            assertEquals(1, requests.get())
            assertNull(latest.get().controller)
            assertNull(latest.get().error)

            compose.runOnIdle { accountEpoch.value++ }
            compose.waitUntil(5_000L) { latest.get().controller != null }
            assertTrue(pending.isCancelled)
            assertFalse(pending.setException(IllegalStateException("Old account failed")))
            compose.waitForIdle()
            assertEquals(2, requests.get())
            assertNull(latest.get().error)
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            session.close()
        }
    }

    @Test
    fun backingOutWhileConnectingCancelsTheFutureAndDoesNotStartMedia() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val pending = SettableFuture.create<MediaController>()
        instrumentation.runOnMainSync {
            val owner = PlaybackControllerOwner(instrumentation.targetContext) { _, _ -> pending }
            val spec = PlaybackSpec(mediaId = "fixture:cancel", title = "Cancel", uri = "file:///unused.mp4")
            PlaybackRuntime.set(spec)
            owner.start(spec, BufferProfile.BALANCED)
            owner.cancelStart()
            owner.close()
            assertTrue(pending.isCancelled)
            assertNull(PlaybackRuntime.current.value)
            assertNull(owner.connection.value.error)
            assertNull(owner.connection.value.controller)
        }
    }

    @Test
    fun replacementWhileConnectingPreparesOnlyLatestRequestAndOldCloseCannotStopIt() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val session = LocalSession()
        val pending = SettableFuture.create<MediaController>()
        lateinit var owner: PlaybackControllerOwner
        var oldGeneration = 0L
        try {
            instrumentation.runOnMainSync {
                owner = PlaybackControllerOwner(instrumentation.targetContext) { _, _ -> pending }
                val first = PlaybackSpec(mediaId = "fixture:first", title = "First", uri = "file:///first.mp4")
                PlaybackRuntime.set(first)
                oldGeneration = PlaybackRuntime.currentGeneration()
                owner.start(first, BufferProfile.BALANCED)
                owner.cancelStart()
                val second = first.copy(mediaId = "fixture:second", uri = "file:///second.mp4", playbackAttempt = 2L)
                PlaybackRuntime.set(second)
                owner.start(second, BufferProfile.BALANCED)
                owner.closeIfCurrent(oldGeneration)
                pending.setFuture(session.connect(object : MediaController.Listener {}))
            }
            compose.waitUntil(5_000L) { owner.connection.value.controller != null }
            instrumentation.runOnMainSync {
                val controller = requireNotNull(owner.connection.value.controller)
                assertEquals("fixture:second", controller.currentMediaItem?.mediaId)
                assertEquals(1, controller.mediaItemCount)
                assertTrue(controller.playWhenReady)
            }
        } finally {
            instrumentation.runOnMainSync { owner.close() }
            session.close()
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 26)
    fun freshConnectionPreparesAfterPreviousScreenReleasedItsSurface() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val session = LocalSession()
        val video = File.createTempFile("connection-surface-", ".mp4", instrumentation.targetContext.cacheDir)
        lateinit var owner: PlaybackControllerOwner
        try {
            instrumentation.context.assets.open("saved-resume.mp4").use { input ->
                video.outputStream().use(input::copyTo)
            }
            instrumentation.runOnMainSync {
                session.leaveReleasedSurface()
                owner = PlaybackControllerOwner(instrumentation.targetContext) { _, listener -> session.connect(listener) }
                val spec = PlaybackSpec(mediaId = "fixture:released-surface", title = "Reopen", uri = Uri.fromFile(video).toString())
                PlaybackRuntime.set(spec)
                owner.start(spec, BufferProfile.BALANCED)
            }
            compose.waitUntil(30_000L) {
                var ready = false
                instrumentation.runOnMainSync {
                    owner.connection.value.controller?.let { controller ->
                        assertNull("A previous screen's surface must not break early decoder init", controller.playerError)
                        ready = controller.playbackState == Player.STATE_READY
                    }
                }
                ready
            }
        } finally {
            instrumentation.runOnMainSync { owner.close() }
            session.close()
            video.delete()
        }
    }

    private fun showConnection(
        attempt: MutableState<Long>,
        accountEpoch: MutableState<Long>,
        visible: MutableState<Boolean>,
        latest: AtomicReference<PlayerControllerConnection>,
        connect: (Context, MediaController.Listener) -> ListenableFuture<MediaController>,
    ) {
        compose.setContent {
            MaterialTheme {
                if (visible.value) {
                    val context = LocalContext.current
                    val owner = remember { PlaybackControllerOwner(context, connect) }
                    DisposableEffect(owner) { onDispose { owner.close() } }
                    LaunchedEffect(attempt.value, accountEpoch.value) {
                        val spec = PlaybackSpec(
                            mediaId = "fixture:connection", title = "Connection fixture",
                            uri = "file:///fixture-unused.mp4", playbackAttempt = attempt.value,
                            progressAccountEpoch = accountEpoch.value,
                        )
                        PlaybackRuntime.set(spec)
                        owner.start(spec, BufferProfile.BALANCED)
                    }
                    val connection by owner.connection.collectAsState()
                    SideEffect { latest.set(connection) }
                    connection.error?.let { error ->
                        PlaybackErrorDialog(
                            error = error,
                            // PlayerScreen obtains this new key from AppViewModel after retry
                            // source/account validation. This fixture exercises connection/UI
                            // lifecycle, not provider authorization or actual video decoding.
                            onRetry = { attempt.value++ },
                            onClose = { visible.value = false },
                        )
                    }
                }
            }
        }
    }

    private class LocalSession : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val context = instrumentation.targetContext
        private lateinit var player: ExoPlayer
        private lateinit var session: MediaSession
        private var closed = false

        init {
            instrumentation.runOnMainSync {
                player = ExoPlayer.Builder(context).build()
                session = MediaSession.Builder(context, player).setId(UUID.randomUUID().toString()).build()
            }
        }

        @androidx.annotation.RequiresApi(26)
        fun leaveReleasedSurface() {
            val texture = SurfaceTexture(false)
            val surface = Surface(texture)
            player.setVideoSurface(surface)
            surface.release()
            texture.release()
        }

        fun connect(listener: MediaController.Listener): ListenableFuture<MediaController> =
            MediaController.Builder(context, session.token).setListener(listener).buildAsync()

        override fun close() {
            instrumentation.runOnMainSync {
                if (!closed) {
                    closed = true
                    session.release()
                    player.release()
                }
            }
        }
    }
}
