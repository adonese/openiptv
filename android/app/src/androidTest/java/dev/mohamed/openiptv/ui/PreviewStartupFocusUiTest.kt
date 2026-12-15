@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.*
import dev.mohamed.openiptv.playback.PreviewEligibility
import dev.mohamed.openiptv.playback.PreviewSource
import dev.mohamed.openiptv.playback.discoveryPreviewEligibility
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real provider resolution, decoder startup and catalog publication in the production TV shell. */
@RunWith(AndroidJUnit4::class)
class PreviewStartupFocusUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun nonFirstMovieKeepsFocusThroughPreviewStartupAndQualityPublication() =
        verifyPreviewFocus(ContentType.MOVIE)

    @Test fun nonFirstLiveChannelKeepsFocusThroughPreviewStartupAndQualityPublication() =
        verifyPreviewFocus(ContentType.LIVE)

    @Test fun supportedSeriesPreviewKeepsFocusThroughRealStartup() =
        verifyPreviewFocus(ContentType.SERIES)

    private fun verifyPreviewFocus(type: ContentType) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        app.container.accountSession.initialize()
        val repository = app.container.repository
        val originalSettings = repository.settings.settings.value
        val remote = DeviceRemote.create()
        val fixture = GatedPreviewVideoServer(instrumentation.context.assets.open("saved-resume.mp4").use { it.readBytes() })
        val variant = InstrumentationRegistry.getArguments().getString("previewFocusVariant") ?: "run"
        val evidence = File(app.filesDir, "preview-startup-focus-${type.name.lowercase()}-$variant.txt")
        evidence.writeText("sdk=${Build.VERSION.SDK_INT}; model=${Build.MODEL}; type=$type; synthetic120s160x90VODasset\n")
        val showApp = mutableStateOf(true)
        val frames = AtomicInteger()
        var providerId: Long? = null
        var viewModel: AppViewModel? = null
        var store: ViewModelStore? = null
        var rootView: View? = null
        var targetId = "not-seeded"
        var targetTag = "not-seeded"

        fun previewView(): PlayerView? = rootView?.let { findPreview(it, "preview:$targetId") }
        fun focusedTags(): List<String> = compose.onAllNodes(isFocused(), useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.config.getOrNull(SemanticsProperties.TestTag) ?: it.config.toString() }
        fun record(phase: String) {
            val tags = runCatching { focusedTags() }.getOrElse { listOf("semantics unavailable: $it") }
            var native = "unavailable"
            instrumentation.runOnMainSync {
                val view = previewView()
                val focused = rootView?.findFocus()
                native = "view=${view?.javaClass?.simpleName}; attached=${view?.isAttachedToWindow}; " +
                    "alpha=${view?.alpha}; state=${view?.player?.playbackState}; playing=${view?.player?.isPlaying}; " +
                    "nativeFocus=${focused?.javaClass?.name}; nativeId=${focused?.id}"
            }
            val entry = viewModel?.state?.value?.library?.items?.firstOrNull { it.id == targetId }
            evidence.appendText("${SystemClock.uptimeMillis()} $phase; focus=$tags; frames=${frames.get()}; " +
                "requested=${fixture.targetRequested.get()}; $native; quality=${entry?.observedVideoWidth}x${entry?.observedVideoHeight}; " +
                "observedAt=${entry?.videoTrackObservedAt}; scope=${entry?.videoTrackVerificationScope}\n")
        }
        fun assertTargetFocus(phase: String) {
            val focused = compose.onAllNodesWithTag(targetTag).fetchSemanticsNodes()
                .singleOrNull()?.config?.getOrNull(SemanticsProperties.Focused) == true
            if (!focused) {
                record("FOCUS_LOST:$phase")
                fail("$type preview moved focus during $phase; expected $targetTag; actual ${focusedTags()}")
            }
        }
        fun awaitWithFocus(phase: String, timeout: Long = 20_000L, condition: () -> Boolean) {
            compose.waitUntil(timeoutMillis = timeout) {
                assertTargetFocus(phase)
                condition()
            }
            record(phase)
        }
        try {
            remote.useLandscape(compose)
            val entries = runBlocking {
                repository.settings.update { it.copy(previewMode = PreviewMode.ALWAYS, defaultSort = SortMode.NAME_ASC) }
                val id = repository.saveProvider(
                    ProviderProfile(name = "Preview startup focus $type", type = ProviderType.M3U),
                    ProviderSecrets(), syncImmediately = false,
                ).providerId.also { providerId = it }
                listOf("A Northern Road", "B Sea Breeze", "C Silent Harbor").mapIndexed { index, title ->
                    val path = if (index == 1) "target" else "neighbor-$index"
                    MediaEntry(
                        id = "$id:${type.name.lowercase()}:preview-$index", providerId = id,
                        remoteId = "preview-$index", type = type, name = title,
                        streamUrl = if (type == ContentType.SERIES) "" else fixture.uri(path),
                        containerExtension = "mp4", durationMs = null, resumePositionMs = 0,
                        // Series previews are supported only with a dedicated clip. Movies/live
                        // deliberately use normal provider resolution and its quality callback.
                        metadata = if (type == ContentType.SERIES) mapOf("preview_url" to fixture.uri(path)) else emptyMap(),
                    )
                }.also { repository.database.replaceCatalog(id, emptyList(), it) }
            }
            val target = entries[1]
            targetId = target.id
            targetTag = TvDiscoveryTestTags.card(target.id)
            val eligibility = discoveryPreviewEligibility(target) as PreviewEligibility.Eligible
            assertEquals(when (type) {
                ContentType.MOVIE -> PreviewSource.DISCOVERY_SAMPLE
                ContentType.LIVE -> PreviewSource.LIVE
                else -> PreviewSource.DEDICATED
            }, eligibility.descriptor.source)
            val model = AppViewModel(app).also { viewModel = it }
            store = ViewModelStore().apply { put("preview-startup-focus", model) }
            compose.setContent {
                rootView = LocalView.current.rootView
                KeepScreenOnForTest()
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                Box(Modifier.fillMaxSize().testTag(SHELL)) {
                    if (showApp.value) OpenIptvApp(
                        viewModel = model, inPictureInPicture = false, enterPictureInPicture = {},
                        deviceClassOverride = AppDeviceClass.Television,
                    )
                }
            }
            compose.waitUntil(20_000) { model.state.value.initialized }
            compose.runOnIdle {
                model.selectProvider(requireNotNull(providerId))
                model.navigateRoot(AppRoute.Library(type))
            }
            compose.waitUntil(20_000) {
                !model.state.value.library.loading && entries.all { entry -> model.state.value.library.items.any { it.id == entry.id } }
            }
            compose.waitUntil(20_000) { compose.onAllNodesWithTag(targetTag).fetchSemanticsNodes().isNotEmpty() }
            val tab = TelevisionNavigationTestTags.item(when (type) {
                ContentType.MOVIE -> "Movies"
                ContentType.LIVE -> "Live TV"
                else -> "Series"
            })
            // Establish the navigation starting point once. All card entry is native D-pad;
            // no focus request is made after preview startup begins.
            compose.onNodeWithTag(tab).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            compose.waitUntilFocused(tab)
            dispatchNativeKey(KeyEvent.KEYCODE_DPAD_DOWN)
            if (type == ContentType.LIVE) {
                compose.waitUntil(10_000) {
                    compose.onAllNodes(
                        isFocused() and (
                            hasTestTag(TvLibraryBrowseTestTags.CategorySelector) or
                                hasTestTag(LibraryCategoryPrefixTestTags.Selector) or
                                hasTestTag(TvLibraryBrowseTestTags.More)
                            ),
                    ).fetchSemanticsNodes().isNotEmpty()
                }
                dispatchNativeKey(KeyEvent.KEYCODE_DPAD_DOWN)
            }
            compose.waitUntilFocused(TvDiscoveryTestTags.card(entries.first().id), 10_000)
            dispatchNativeKey(KeyEvent.KEYCODE_DPAD_RIGHT)
            compose.waitUntilFocused(targetTag, 10_000)
            assertTargetFocus("dpad-entry")
            assertFalse("Target must still be in its dwell before provider loading", fixture.targetRequested.get())
            record("dpad-entered-dwell")
            // Observe the initial dwell without advancing or replacing the production clock.
            repeat(6) { SystemClock.sleep(50); assertTargetFocus("dwell") }
            awaitWithFocus("attached-loading-request-held") {
                var attached = false
                instrumentation.runOnMainSync {
                    val view = previewView()
                    attached = view?.isAttachedToWindow == true && view.player != null && view.alpha == 0f
                }
                fixture.targetRequested.get() && attached
            }
            instrumentation.runOnMainSync {
                val native = requireNotNull(previewView())
                val targetPlayer = requireNotNull(native.player)
                assertEquals(Player.STATE_BUFFERING, targetPlayer.playbackState)
                assertEquals("preview:$targetId", targetPlayer.currentMediaItem?.mediaId)
                assertEquals(0f, native.alpha)
                targetPlayer.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() { frames.incrementAndGet() }
                })
            }
            assertTargetFocus("before-byte-release")
            saveCapture("${type.name.lowercase()}-$variant-loading")
            assertTargetFocus("after-loading-capture")
            fixture.release()
            awaitWithFocus("decoded-first-frame-playing", 30_000) {
                var playing = false
                instrumentation.runOnMainSync {
                    val native = previewView()
                    playing = frames.get() > 0 && native?.alpha == 1f && native.player?.isPlaying == true
                }
                playing
            }
            if (type != ContentType.SERIES) {
                awaitWithFocus("catalog-quality-observed") {
                    model.state.value.library.items.firstOrNull { it.id == targetId }?.let {
                        it.observedVideoWidth == 160 && it.observedVideoHeight == 90 &&
                            (it.videoTrackObservedAt ?: 0L) > 0L && it.videoTrackVerificationScope.isNotBlank()
                    } == true
                }
                // The card description is derived from the newly prepared item. The
                // preview overlay badge alone would not prove shelf republication.
                val preparedCard = hasTestTag(targetTag) and hasContentDescription("SD", substring = true)
                awaitWithFocus("prepared-card-published-quality") {
                    compose.onAllNodes(preparedCard).fetchSemanticsNodes().size == 1
                }
                compose.onNode(preparedCard).assertIsFocused()
            }
            repeat(10) { SystemClock.sleep(50); assertTargetFocus("after-publication") }
            compose.onNodeWithTag(tab).assertIsSelected().assertIsNotFocused()
            assertEquals(AppRoute.Library(type), model.state.value.route)
            record("PASS")
            saveCapture("${type.name.lowercase()}-$variant-success")
        } catch (failure: Throwable) {
            record("FAIL:${failure.message}")
            evidence.appendText(failure.stackTraceToString())
            runCatching { evidence.appendText("\n" + compose.onNodeWithTag(SHELL).printToString(maxDepth = 12)) }
            runCatching { saveCapture("${type.name.lowercase()}-$variant-failure") }
            throw failure
        } finally {
            runCatching { compose.runOnUiThread { showApp.value = false }; compose.waitForIdle() }
            instrumentation.runOnMainSync { store?.clear() }
            runBlocking {
                try { providerId?.let { repository.deleteProvider(it) } }
                finally { repository.settings.update { originalSettings } }
            }
            fixture.close()
            remote.restoreNaturalOrientation(compose)
        }
    }

    private fun dispatchNativeKey(key: Int) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<ComponentActivity>().single()
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        }
    }

    private fun saveCapture(name: String) {
        val bitmap = compose.onNodeWithTag(SHELL).captureToImage().asAndroidBitmap()
        try {
            File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "preview-startup-focus-$name.png")
                .outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private fun findPreview(view: View, mediaId: String): PlayerView? {
        if (view is PlayerView && view.player?.currentMediaItem?.mediaId == mediaId) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            findPreview(view.getChildAt(index), mediaId)?.let { return it }
        }
        return null
    }

    private companion object { const val SHELL = "preview-startup-focus-shell" }
}

/** Real seekable video, held before headers/body so Loading and first-frame checks cannot race. */
private class GatedPreviewVideoServer(private val video: ByteArray) : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val gate = CountDownLatch(1)
    private val clients = CopyOnWriteArrayList<Thread>()
    val targetRequested = AtomicBoolean()
    fun uri(path: String) = "http://127.0.0.1:${server.localPort}/$path.mp4"
    private val worker = thread(isDaemon = true, name = "preview-startup-server") {
        while (!server.isClosed) {
            try {
                val socket = server.accept()
                clients += thread(isDaemon = true, name = "preview-startup-client") {
                    try {
                        socket.use {
                            it.soTimeout = 5_000
                            val reader = it.getInputStream().bufferedReader()
                            val request = reader.readLine() ?: return@use
                            val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                            val range = headers.firstOrNull { header -> header.startsWith("Range:", true) }
                                ?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull()
                            val start = range ?: 0
                            require(start in video.indices)
                            if (request.contains("/target.mp4")) targetRequested.set(true)
                            check(gate.await(45, TimeUnit.SECONDS)) { "Fixture startup was not released" }
                            val response = buildString {
                                append(if (range == null) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 206 Partial Content\r\n")
                                append("Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\n")
                                if (range != null) append("Content-Range: bytes $start-${video.lastIndex}/${video.size}\r\n")
                                append("Content-Length: ${video.size - start}\r\nConnection: close\r\n\r\n")
                            }
                            it.getOutputStream().apply {
                                write(response.toByteArray())
                                if (!request.startsWith("HEAD ")) write(video, start, video.size - start)
                                flush()
                            }
                        }
                    } catch (_: java.io.IOException) { /* Route/focus cancellation closes requests. */ }
                }
            } catch (_: java.io.IOException) { /* Closing the server ends accept. */ }
        }
    }
    fun release() = gate.countDown()
    override fun close() { release(); server.close(); worker.join(5_000); clients.forEach { it.join(1_000) } }
}
