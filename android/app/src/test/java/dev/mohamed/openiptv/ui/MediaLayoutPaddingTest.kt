package dev.mohamed.openiptv.ui

import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaLayoutPaddingTest {
    @Test
    fun tvAppShellAndRouteSurfaceStayFullBleed() {
        assertEquals(0.dp, AppDeviceClass.Television.appShellHorizontalPadding)
        assertEquals(0.dp, AppDeviceClass.Television.appShellVerticalPadding)
        assertEquals(0.dp, AppDeviceClass.Television.contentHorizontalPadding)
        assertEquals(40.dp, AppDeviceClass.Television.topBarHorizontalPadding)
        assertEquals(0.dp, AppDeviceClass.Wide.appShellHorizontalPadding)
        assertEquals(0.dp, AppDeviceClass.Wide.appShellVerticalPadding)
        assertEquals(24.dp, AppDeviceClass.Wide.contentHorizontalPadding)
        assertEquals(24.dp, AppDeviceClass.Wide.topBarHorizontalPadding)
        assertEquals(0.dp, AppDeviceClass.Phone.appShellHorizontalPadding)
        assertEquals(0.dp, AppDeviceClass.Phone.appShellVerticalPadding)
        assertEquals(12.dp, AppDeviceClass.Phone.contentHorizontalPadding)
        assertEquals(12.dp, AppDeviceClass.Phone.topBarHorizontalPadding)
    }

    @Test
    fun tvMediaListsReserveRoomForFocusedCardScale() {
        val shelfPadding = mediaShelfPadding(AppDeviceClass.Television)
        val gridPadding = mediaGridPadding(AppDeviceClass.Television)
        val discoveryPadding = tvDiscoveryGridPadding(AppDeviceClass.Television)

        assertEquals(24.dp, shelfPadding.calculateLeftPadding(LayoutDirection.Ltr))
        assertEquals(22.dp, shelfPadding.calculateTopPadding())
        assertEquals(6.dp, mediaShelfItemPadding(AppDeviceClass.Television))
        assertEquals(TvScreenGutter, gridPadding.calculateLeftPadding(LayoutDirection.Ltr))
        assertEquals(10.dp, gridPadding.calculateTopPadding())
        assertEquals(72.dp, gridPadding.calculateBottomPadding())
        assertEquals(6.dp, mediaGridItemPadding(AppDeviceClass.Television))
        assertEquals(TvScreenGutter, discoveryPadding.calculateLeftPadding(LayoutDirection.Ltr))
        assertEquals(TvScreenGutter, discoveryPadding.calculateRightPadding(LayoutDirection.Ltr))
        assertEquals(8.dp, discoveryPadding.calculateTopPadding())
        assertEquals(2.dp, searchControlVerticalPadding(AppDeviceClass.Television))
        assertEquals(24.dp, utilityScreenHorizontalPadding(AppDeviceClass.Television))
        assertEquals(0.dp, utilityScreenHorizontalPadding(AppDeviceClass.Wide))
        assertEquals(0.dp, utilityScreenHorizontalPadding(AppDeviceClass.Phone))
        assertEquals(TvScreenGutter, sectionTitleHorizontalPadding(AppDeviceClass.Television))
        assertEquals(TELEVISION_FOCUS_SCALE, focusScaleFor(AppDeviceClass.Television), 0f)
        assertEquals(NON_TELEVISION_FOCUS_SCALE, focusScaleFor(AppDeviceClass.Phone), 0f)
    }

    @Test
    fun tvLibraryGridUsesDenseBreakpointsForVisibleTitles() {
        assertEquals(230.dp, libraryGridMinWidth(ContentType.LIVE, AppDeviceClass.Television))
        assertEquals(160.dp, libraryGridMinWidth(ContentType.MOVIE, AppDeviceClass.Television))
        assertEquals(160.dp, libraryGridMinWidth(ContentType.SERIES, AppDeviceClass.Television))
        assertEquals(170.dp, libraryGridMinWidth(ContentType.MOVIE, AppDeviceClass.Phone))
    }

    @Test
    fun phoneMediaListsStayCompact() {
        val shelfPadding = mediaShelfPadding(AppDeviceClass.Phone)
        val gridPadding = mediaGridPadding(AppDeviceClass.Phone)

        assertEquals(4.dp, shelfPadding.calculateLeftPadding(LayoutDirection.Ltr))
        assertEquals(8.dp, shelfPadding.calculateTopPadding())
        assertEquals(0.dp, mediaShelfItemPadding(AppDeviceClass.Phone))
        assertEquals(4.dp, gridPadding.calculateLeftPadding(LayoutDirection.Ltr))
        assertEquals(4.dp, gridPadding.calculateTopPadding())
        assertEquals(36.dp, gridPadding.calculateBottomPadding())
        assertEquals(0.dp, mediaGridItemPadding(AppDeviceClass.Phone))
    }

    @Test
    fun libraryCategoryChipLabelsUseBoundedWidths() {
        assertEquals(300.dp, libraryCategoryChipLabelMaxWidth(AppDeviceClass.Television))
        assertEquals(260.dp, libraryCategoryChipLabelMaxWidth(AppDeviceClass.Wide))
        assertEquals(220.dp, libraryCategoryChipLabelMaxWidth(AppDeviceClass.Phone))
    }

    @Test
    fun tvTextInputDialogAdaptsPaddingAndHeightForShortViewports() {
        assertEquals(48.dp, tvTextInputDialogHorizontalPadding(640.dp))
        assertEquals(24.dp, tvTextInputDialogHorizontalPadding(360.dp))
        assertEquals(42.dp, tvTextInputDialogVerticalPadding(540.dp))
        assertEquals(16.dp, tvTextInputDialogVerticalPadding(360.dp))
        assertEquals(456.dp, tvTextInputDialogSurfaceMaxHeight(540.dp))
        assertEquals(328.dp, tvTextInputDialogSurfaceMaxHeight(360.dp))
        assertEquals(240.dp, tvTextInputDialogSurfaceMaxHeight(220.dp))
    }

    @Test
    fun tvMediaListsKeepMoreLazyCacheAroundFocusThanPhone() {
        assertEquals(920.dp, mediaShelfCacheAhead(AppDeviceClass.Television))
        assertEquals(420.dp, mediaShelfCacheBehind(AppDeviceClass.Television))
        assertEquals(360.dp, mediaShelfCacheAhead(AppDeviceClass.Phone))
        assertEquals(140.dp, mediaShelfCacheBehind(AppDeviceClass.Phone))
        assertEquals(1_080.dp, mediaGridCacheAhead(AppDeviceClass.Television))
        assertEquals(540.dp, mediaGridCacheBehind(AppDeviceClass.Television))
        assertEquals(420.dp, mediaGridCacheAhead(AppDeviceClass.Phone))
        assertEquals(180.dp, mediaGridCacheBehind(AppDeviceClass.Phone))
    }

    @Test
    fun mediaShelvesUseLandscapeWidthForWideArtworkFallbacks() {
        val posterMovie = media(type = ContentType.MOVIE)
        val backdropMovie = media(type = ContentType.MOVIE, backdropUrl = "https://cdn.example/backdrop/movie.jpg")
        val live = media(type = ContentType.LIVE)

        assertEquals(205.dp, mediaShelfCardWidth(posterMovie, AppDeviceClass.Television))
        assertEquals(270.dp, mediaShelfCardWidth(backdropMovie, AppDeviceClass.Television))
        assertEquals(270.dp, mediaShelfCardWidth(live, AppDeviceClass.Television))
        assertEquals(185.dp, mediaShelfCardWidth(posterMovie, AppDeviceClass.Phone))
        assertEquals(235.dp, mediaShelfCardWidth(backdropMovie, AppDeviceClass.Phone))
    }

    @Test
    fun sharedMediaCaptionsStayCompactAndGrowForAccessibilityText() {
        assertEquals(56.dp, mediaCardDetailsHeight(AppDeviceClass.Phone, hasSupportingText = false))
        assertEquals(72.dp, mediaCardDetailsHeight(AppDeviceClass.Phone, hasSupportingText = true))
        assertEquals(80.dp, mediaCardDetailsHeight(AppDeviceClass.Television, hasSupportingText = false))
        assertEquals(96.dp, mediaCardDetailsHeight(AppDeviceClass.Television, hasSupportingText = true))
        assertEquals(
            79.dp,
            mediaCardDetailsHeight(
                AppDeviceClass.Phone,
                hasSupportingText = false,
                fontScale = 1.75f,
            ),
        )
        assertEquals(
            118.dp,
            mediaCardDetailsHeight(
                AppDeviceClass.Television,
                hasSupportingText = false,
                fontScale = 1.75f,
            ),
        )
    }

    @Test
    fun tvGuideRowsStartRightUnderTheTimeBar() {
        val listPadding = guideListPadding(AppDeviceClass.Television)
        val stripPadding = guideProgramStripPadding(AppDeviceClass.Television)

        // Guide cells never scale on focus, so five rows fit below the panel and the time bar.
        assertEquals(6.dp, listPadding.calculateTopPadding())
        assertEquals(32.dp, listPadding.calculateBottomPadding())
        assertEquals(TvScreenGutter, guideRowHorizontalPadding(AppDeviceClass.Television))
        assertEquals(12.dp, stripPadding.calculateLeftPadding(LayoutDirection.Ltr))
        assertEquals(18.dp, stripPadding.calculateRightPadding(LayoutDirection.Ltr))
        assertEquals(8.dp, stripPadding.calculateTopPadding())
        assertEquals(8.dp, stripPadding.calculateBottomPadding())
    }

    @Test
    fun tvGuideRowsKeepModestLazyCacheAroundFocus() {
        assertEquals(520.dp, guideChannelCacheAhead(AppDeviceClass.Television))
        assertEquals(208.dp, guideChannelCacheBehind(AppDeviceClass.Television))
        assertEquals(620.dp, guideProgramCacheAhead(AppDeviceClass.Television))
        assertEquals(300.dp, guideProgramCacheBehind(AppDeviceClass.Television))
    }

    @Test
    fun phoneGuideRowsKeepDenseSpacing() {
        val listPadding = guideListPadding(AppDeviceClass.Phone)
        val stripPadding = guideProgramStripPadding(AppDeviceClass.Phone)

        assertEquals(0.dp, listPadding.calculateTopPadding())
        assertEquals(36.dp, listPadding.calculateBottomPadding())
        assertEquals(0.dp, guideRowHorizontalPadding(AppDeviceClass.Phone))
        assertEquals(0.dp, stripPadding.calculateLeftPadding(LayoutDirection.Ltr))
        assertEquals(4.dp, stripPadding.calculateRightPadding(LayoutDirection.Ltr))
        assertEquals(0.dp, stripPadding.calculateTopPadding())
        assertEquals(2.dp, stripPadding.calculateBottomPadding())
    }

    @Test
    fun phoneGuideRowsKeepSmallerLazyCacheThanTv() {
        assertEquals(300.dp, guideChannelCacheAhead(AppDeviceClass.Phone))
        assertEquals(94.dp, guideChannelCacheBehind(AppDeviceClass.Phone))
        assertEquals(360.dp, guideProgramCacheAhead(AppDeviceClass.Phone))
        assertEquals(160.dp, guideProgramCacheBehind(AppDeviceClass.Phone))
    }

    @Test
    fun detailsFocusableRowsReserveTvEdgeSpaceOnly() {
        assertEquals(TvScreenGutter, detailsFocusRowHorizontalPadding(AppDeviceClass.Television))
        assertEquals(4.dp, detailsFocusRowHorizontalPadding(AppDeviceClass.Wide))
        assertEquals(0.dp, detailsFocusRowHorizontalPadding(AppDeviceClass.Phone))
    }

    private fun media(type: ContentType, backdropUrl: String = ""): MediaEntry =
        MediaEntry(
            id = "${type.name}:shelf-width",
            providerId = 1,
            remoteId = "shelf-width",
            type = type,
            name = "Shelf Width",
            backdropUrl = backdropUrl,
        )
}
