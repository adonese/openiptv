package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaGridUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun mediaGridReturnsToFirstItemWhenResetKeyChanges() {
        val resetKey = mutableIntStateOf(1)
        val entries = mutableStateOf(mediaEntries("Old", 80))
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(360.dp).height(520.dp)) {
                        MediaGrid(
                            entries = entries.value,
                            programs = emptyMap(),
                            columnsMinWidth = 150.dp,
                            resetKey = resetKey.intValue,
                            onEntryClick = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(MediaGridTestTags.Grid)
            .performScrollToIndex(70)
        compose.onNodeWithText("Old 71").assertIsDisplayed()

        compose.runOnIdle {
            entries.value = mediaEntries("New", 80)
            resetKey.intValue++
        }
        compose.waitForIdle()

        compose.onNodeWithText("New 1").assertIsDisplayed()
    }

    @Test
    fun mediaGridHeaderScrollsWithItemsOnTv() {
        val entries = mediaEntries("Live", 60).map { it.copy(type = ContentType.LIVE) }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        MediaGrid(
                            entries = entries,
                            programs = emptyMap(),
                            columnsMinWidth = 250.dp,
                            resetKey = Unit,
                            header = {
                                item(
                                    key = "library-header",
                                    span = { GridItemSpan(maxLineSpan) },
                                    contentType = "library-header",
                                ) {
                                    Column(Modifier.fillMaxWidth().height(260.dp)) {
                                        Text("Library Controls")
                                    }
                                }
                            },
                            onEntryClick = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithText("Library Controls").assertIsDisplayed()
        compose.onNodeWithTag(MediaGridTestTags.Grid).performScrollToIndex(30)
        compose.waitForIdle()

        compose.onNodeWithText("Live 30").assertIsDisplayed()
    }

    @Test
    fun longLibraryCategoryNamesStayBoundedOnTv() {
        val selectedCategory = mutableStateOf<Category?>(null)
        val longCategory = Category(
            providerId = 1L,
            remoteId = "very-long",
            name = "International Sports Documentary Premium Ultra High Definition Around The Clock",
            type = ContentType.LIVE,
            locked = true,
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(420.dp)) {
                        LibraryCategoryRow(
                            categories = listOf(longCategory),
                            selectedCategoryRemoteId = selectedCategory.value?.remoteId,
                            onSelectCategory = { selectedCategory.value = it },
                        )
                    }
                }
            }
        }

        val chipWidth = compose.onNodeWithTag(LibraryCategoryRowTestTags.category(longCategory.providerId, "very-long"))
            .fetchSemanticsNode()
            .boundsInRoot
            .width
        val rowWidth = compose.onNodeWithTag(LibraryCategoryRowTestTags.Row)
            .fetchSemanticsNode()
            .boundsInRoot
            .width

        assertTrue("Long category chips should stay narrower than the row", chipWidth < rowWidth)

        compose.onNodeWithTag(LibraryCategoryRowTestTags.category(longCategory.providerId, "very-long")).performClick()
        compose.waitForIdle()

        assertEquals("very-long", selectedCategory.value?.remoteId)
    }

    @Test
    fun televisionCategoryRowShowsOverflowDirection() {
        val categories = (1..8).map { index ->
            Category(
                providerId = 1L,
                remoteId = "category-$index",
                name = "Category $index",
                type = ContentType.MOVIE,
            )
        }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(320.dp)) {
                        LibraryCategoryRow(
                            categories = categories,
                            selectedCategoryRemoteId = null,
                            onSelectCategory = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(LibraryCategoryRowTestTags.EndOverflow).assertIsDisplayed()
        compose.onNodeWithTag(LibraryCategoryRowTestTags.Row).performScrollToIndex(categories.size)
        compose.waitForIdle()
        compose.onNodeWithTag(LibraryCategoryRowTestTags.StartOverflow).assertIsDisplayed()
        compose.onNodeWithTag(LibraryCategoryRowTestTags.EndOverflow).assertDoesNotExist()
    }

    @Test
    fun categoryRowSelectionUsesProviderWhenRemoteIdsCollide() {
        val providerA = 1L
        val providerB = 2L
        val categories = listOf(
            Category(providerId = providerA, remoteId = "shared", name = "A Movies", type = ContentType.MOVIE),
            Category(providerId = providerB, remoteId = "shared", name = "B Movies", type = ContentType.MOVIE),
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                LibraryCategoryRow(
                    categories = categories,
                    selectedCategoryRemoteId = "shared",
                    selectedCategoryProviderId = providerB,
                    onSelectCategory = {},
                )
            }
        }

        compose.onNodeWithTag(LibraryCategoryRowTestTags.category(providerA, "shared")).assertIsNotSelected()
        compose.onNodeWithTag(LibraryCategoryRowTestTags.category(providerB, "shared")).assertIsSelected()
    }

    @Test
    fun liveCategoryPrefixSelectorKeepsOpaqueValuesAndUsesDescriptionLabels() {
        val ar = LibraryCategoryPrefix(providerId = 1L, value = "AR")
        val selectedPrefix = mutableStateOf<LibraryCategoryPrefix?>(null)
        val category = Category(
            providerId = 1L,
            remoteId = "news",
            name = "AR| NEWS",
            type = ContentType.LIVE,
            prefix = "AR",
            description = "NEWS",
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Column {
                    LibraryCategoryPrefixSelector(
                        options = listOf(LibraryCategoryPrefixOption(ar, "AR")),
                        selected = selectedPrefix.value,
                        onSelect = { selectedPrefix.value = it },
                    )
                    LibraryCategoryRow(
                        categories = listOf(category),
                        selectedCategoryRemoteId = null,
                        onSelectCategory = {},
                    )
                }
            }
        }

        compose.onNodeWithText("All prefixes").assertIsDisplayed().performClick()
        compose.onNodeWithTag(LibraryCategoryPrefixTestTags.option(ar)).assertIsDisplayed().performClick()
        compose.waitForIdle()

        assertEquals(ar, selectedPrefix.value)
        compose.onNodeWithText("Prefix: AR").assertIsDisplayed()
        compose.onNodeWithText("NEWS · AR").assertIsDisplayed()
        compose.onNodeWithText("AR| NEWS").assertDoesNotExist()
    }

    private fun mediaEntries(prefix: String, count: Int): List<MediaEntry> =
        (1..count).map { index ->
            MediaEntry(
                id = "$prefix:$index",
                providerId = 1L,
                remoteId = "$prefix:$index",
                type = ContentType.MOVIE,
                name = "$prefix $index",
            )
        }
}
