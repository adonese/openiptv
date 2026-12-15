package dev.mohamed.openiptv.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SortMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/** Network-free visual and interaction coverage of the shared TV browser, with real artwork. */
@RunWith(AndroidJUnit4::class)
class TvBrowseGalleryUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun nativeRemoteKeepsEachSelectedPreviewAndClickWithItsTitle() {
        val rows = shelves(ContentType.SERIES)
        val focusedId = AtomicReference<String?>(null)
        val openedId = AtomicReference<String?>(null)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Surface(Modifier.fillMaxSize()) {
                        TvBrowseRenderer(
                            routeKey = "native-gallery", resetKey = "native-gallery", shelves = rows,
                            previewCoordinator = null,
                            onItemClick = { openedId.set(it.entry.id) },
                            onFocusedItemChange = { item, focused -> if (focused) focusedId.set(item.entry.id) },
                        )
                    }
                }
            }
        }
        val first = rows.first().items.first()
        compose.onNodeWithTag(first.testTag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        settle()
        val anchor = compose.onNodeWithTag(first.testTag).fetchSemanticsNode().boundsInRoot
        // Go through the Android input queue as a real remote does, including reversals after
        // previously selected cards have left the LazyRow. Compose key helpers synchronize
        // between input and layout and can conceal a competing scroll request.
        val selections = listOf(1, 2, 3, 4, 3, 2, 1, 2, 3, 2, 1, 0)
        var previous = 0
        for (index in selections) {
            instrumentation.sendKeyDownUpSync(
                if (index > previous) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT,
            )
            SystemClock.sleep(400)
            val item = rows.first().items[index]
            compose.waitUntilFocused(item.testTag)
            settle()
            val bounds = compose.onNodeWithTag(item.testTag).assertIsFocused().fetchSemanticsNode().boundsInRoot
            assertEquals("Selected artwork must remain fully visible for ${item.displayTitle}", anchor.left, bounds.left, 2f)
            assertEquals("Selected artwork must keep its complete frame", anchor.width, bounds.width, 2f)
            compose.onNodeWithTag(TvFocusCarouselTestTags.DominantTitle, true).assertTextEquals(item.displayTitle)
            assertEquals("Preview focus must belong to the selected title", item.entry.id, focusedId.get())
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.waitUntil { openedId.get() == item.entry.id }
            previous = index
        }
    }

    @Test
    fun seriesMoviesAndLiveUseTheSameFeaturedRowWithReadableDetails() {
        val selectedType = mutableStateOf(ContentType.SERIES)
        val fixtures = listOf(ContentType.SERIES, ContentType.MOVIE, ContentType.LIVE)
            .associateWith(::shelves)
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalTvShellContentTopInset provides TvBrowseNavigationOverlayHeight,
                ) {
                    KeepScreenOnForTest()
                    val type = selectedType.value
                    val navigation = remember { FocusRequester() }
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize()) {
                            key(type) {
                                TvBrowseRenderer(
                                    routeKey = "gallery-$type", resetKey = "gallery-$type",
                                    shelves = fixtures.getValue(type), previewCoordinator = null, onItemClick = {},
                                    header = if (type == ContentType.LIVE) {
                                        { _, firstCard ->
                                            TvLibraryBrowseChrome(
                                                type = type, itemCount = 24, loading = false, hasMore = false,
                                                sortMode = SortMode.NAME_ASC, categories = emptyList(),
                                                selectedCategoryRemoteId = null, selectedCategoryProviderId = null,
                                                onSortChange = {}, onSelectCategory = {}, firstCardFocusRequester = firstCard,
                                            )
                                        }
                                    } else null,
                                )
                            }
                            TelevisionTopNavigation(
                                state = AppUiState(initialized = true, route = AppRoute.Library(type)),
                                onNavigateRoot = {}, onSelectProvider = {}, onOpenProviderEditor = {},
                                navFocusRequester = navigation, onRequestContentFocus = {}, onModalActiveChange = {},
                                autoDim = false, revealSignal = 0, dimSignal = 0,
                            )
                        }
                    }
                }
            }
        }
        fixtures.forEach { (type, rows) ->
            compose.runOnIdle { selectedType.value = type }
            compose.waitForIdle()
            val firstTag = rows.first().items.first().testTag
            if (type != ContentType.LIVE) {
                // Measure the first painted viewport before focus can scroll it. The complete
                // selected-card details must leave a useful artwork cue for the next collection.
                val viewport = compose.onNodeWithTag(TvBrowseRendererTestTags.List)
                    .fetchSemanticsNode().boundsInRoot
                val firstArtwork = compose.onNodeWithTag(firstTag).assertIsDisplayed()
                    .fetchSemanticsNode().boundsInRoot
                val nextArtwork = compose.onNodeWithTag(rows[1].items.first().testTag).assertIsDisplayed()
                    .fetchSemanticsNode().boundsInRoot
                val nextArtworkVisibleHeight = (
                    minOf(viewport.bottom, nextArtwork.bottom) - maxOf(viewport.top, nextArtwork.top)
                ).coerceAtLeast(0f)
                assertTrue(
                    "The next collection must expose nearly half of its artwork before scrolling",
                    nextArtworkVisibleHeight >= firstArtwork.height * .45f,
                )
            }
            compose.onNodeWithTag(firstTag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            settle()
            val selected = compose.onNodeWithTag(firstTag).assertIsFocused().fetchSemanticsNode().boundsInRoot
            val poster = compose.onNodeWithTag(rows.first().items[1].testTag)
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(16f / 9f, selected.width / selected.height, .02f)
            assertEquals(2f / 3f, poster.width / poster.height, .02f)
            assertTrue(poster.left > selected.right)
            val details = compose.onNodeWithTag(TvFocusCarouselTestTags.DominantMetadata, useUnmergedTree = true)
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(details.top >= selected.bottom)
            compose.onNodeWithTag(TvFocusCarouselTestTags.Synopsis, useUnmergedTree = true)
                .assertIsDisplayed().assertTextEquals(rows.first().items.first().description!!)
            compose.onNodeWithTag(TvFocusCarouselTestTags.title(rows[1].key)).assertIsDisplayed()
            capture(type.name.lowercase())

            compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_RIGHT, compose)
            settle()
            val next = compose.onNodeWithTag(rows.first().items[1].testTag)
                .assertIsFocused().fetchSemanticsNode().boundsInRoot
            assertEquals(selected.left, next.left, 2f)
            assertEquals(selected.width, next.width, 2f)
            assertEquals(details.top, compose.onNodeWithTag(TvFocusCarouselTestTags.DominantMetadata, true)
                .fetchSemanticsNode().boundsInRoot.top, 2f)
            compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
            compose.waitUntilFocused(rows[1].items.first().testTag)
            compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_UP, compose)
            compose.waitUntilFocused(rows.first().items[1].testTag)
        }
    }

    private fun settle() {
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("galleryCapture") != "true") return
        SystemClock.sleep(500)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        File(instrumentation.targetContext.filesDir, "gallery-$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    private fun shelves(type: ContentType): List<TvBrowseShelf> {
        val names = if (type == ContentType.LIVE) {
            listOf("WORLD NEWS", "ARENA SPORT", "CINEMA", "DISCOVERY", "MUSIC", "HISTORY")
        } else listOf("The Last Horizon", "Night Shift", "Wild Islands", "Parallel Lives", "Northbound", "After Hours")
        val entries = names.mapIndexed { index, name ->
            MediaEntry(
                id = "$type-$index", providerId = 1, remoteId = "$index", type = type, name = name,
                logoUrl = artwork(name, index, portrait = true, live = type == ContentType.LIVE),
                backdropUrl = if (type == ContentType.LIVE) "" else artwork(name, index, portrait = false, live = false),
                plot = "A journey beyond familiar shores reveals extraordinary places and unexpected connections.",
                year = 2026, genre = "Adventure · Drama",
            )
        }
        return (0..2).map { row ->
            TvBrowseShelf(
                key = "$type-row-$row",
                title = when (row) {
                    0 -> if (type == ContentType.LIVE) "Favorite channels" else "Picked for you"
                    1 -> if (type == ContentType.LIVE) "News and entertainment" else "Watch it again"
                    else -> "Explore more"
                },
                compact = type == ContentType.LIVE,
                items = entries.mapIndexed { index, entry ->
                    val id = "$type-$row-$index"
                    TvBrowseItem(
                        key = id, entry = entry, displayTitle = entry.name,
                        metadata = if (entry.isLive) "Now · The Evening Report" else "2026 · Adventure · Drama",
                        supportingText = if (entry.isLive) "Next · World Tonight" else null,
                        progress = if (entry.isLive) .42f else null,
                        description = if (entry.isLive) "Today's stories and perspectives from around the world." else entry.plot,
                        testTag = id,
                    )
                },
            )
        }
    }

    private fun artwork(title: String, index: Int, portrait: Boolean, live: Boolean): String {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "gallery-${if (live) "logo" else "art"}-$index-$portrait.jpg")
        val width = if (portrait) 400 else 960
        val height = if (live) 400 else if (portrait) 600 else 540
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val palette = listOf(0xFF31576C, 0xFF543366, 0xFF235D52, 0xFF803E45, 0xFF4C5574, 0xFF875C2B)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(),
            palette[index % palette.size].toInt(), Color.rgb(8, 15, 28), Shader.TileMode.CLAMP)
        canvas.drawPaint(paint)
        paint.shader = null
        paint.color = Color.rgb(234, 206, 156)
        canvas.drawCircle(width * .73f, height * .26f, height * .11f, paint)
        if (!live) {
            paint.color = Color.rgb(19, 36, 44)
            canvas.drawPath(Path().apply {
                moveTo(0f, height * .75f); lineTo(width * .35f, height * .32f)
                lineTo(width * .64f, height * .70f); lineTo(width.toFloat(), height * .48f)
                lineTo(width.toFloat(), height.toFloat()); lineTo(0f, height.toFloat()); close()
            }, paint)
        }
        paint.color = Color.WHITE
        paint.typeface = android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD)
        paint.textSize = if (live) 46f else if (portrait) 48f else 62f
        title.uppercase().split(' ').forEachIndexed { line, word ->
            canvas.drawText(word, 28f, height * (if (live) .48f else .65f) + line * (paint.textSize + 5), paint)
        }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bitmap.recycle()
        return file.toURI().toString()
    }
}

/** Uses the real frame clock: a Compose test clock can hide competing relocation timing. */
@RunWith(AndroidJUnit4::class)
class TvBrowseRuntimeGalleryUiTest {
    @Test
    fun nativeFramesKeepTheSecondTitleAndItsPreviewInsideTheViewport() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val focusedId = AtomicReference<String?>(null)
        val clickedId = AtomicReference<String?>(null)
        val items = (0..9).map { index ->
            val id = "runtime-title-$index"
            TvBrowseItem(
                key = id,
                entry = MediaEntry(id = id, providerId = 1, remoteId = id,
                    type = ContentType.SERIES, name = "Series $index"),
                displayTitle = "Series $index", metadata = "2026 · Drama", testTag = id,
            )
        }
        val activity = instrumentation.startActivitySync(
            Intent().setClassName(context.packageName, ComponentActivity::class.java.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ComponentActivity
        fun awaitFocus(id: String) {
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (focusedId.get() != id && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
            assertEquals("Native focus must reach $id", id, focusedId.get())
            SystemClock.sleep(600)
        }
        try {
            instrumentation.runOnMainSync {
                activity.setContent {
                    OpenIptvTheme(darkTheme = true, dynamic = false) {
                        CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                            KeepScreenOnForTest()
                            Surface(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                                TvBrowseRenderer(
                                    routeKey = "runtime-gallery", resetKey = "runtime-gallery",
                                    shelves = listOf(TvBrowseShelf("runtime", "Selected titles", items)),
                                    previewCoordinator = null, requestInitialCardFocus = true,
                                    onFocusedItemChange = { item, focused -> if (focused) focusedId.set(item.key) },
                                    onItemClick = { clickedId.set(it.key) },
                                )
                            }
                        }
                    }
                }
            }
            awaitFocus(items.first().key)
            val anchor = requireNotNull(device.findObject(By.res(items.first().testTag))).visibleBounds
            for (index in 1..4) {
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
                val item = items[index]
                awaitFocus(item.key)
                val bounds = requireNotNull(device.findObject(By.res(item.testTag))).visibleBounds
                assertEquals("Selected title must keep its leading edge", anchor.left, bounds.left)
                assertEquals("The preview must remain fully visible", anchor.width(), bounds.width())
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                instrumentation.waitForIdleSync()
                assertEquals("OK must open the title owning the preview", item.key, clickedId.get())
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
