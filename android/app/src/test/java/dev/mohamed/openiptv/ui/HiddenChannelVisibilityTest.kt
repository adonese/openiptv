package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class HiddenChannelVisibilityTest {
    @Test
    fun userHiddenChannelsAreOptInButProviderHiddenRowsRemainSuppressed() {
        val visible = channel("visible")
        val userHidden = channel("user-hidden").copy(userHidden = true)
        val providerHidden = channel("provider-hidden").copy(hidden = true)
        val providerDivider = channel("divider").copy(name = "####### NEWS #######")
        val channels = listOf(visible, userHidden, providerHidden, providerDivider)

        assertEquals(
            listOf(visible.id),
            channels.visibleItems(AppSettings(), parentalUnlocked = false).map(MediaEntry::id),
        )
        assertEquals(
            listOf(visible.id, userHidden.id),
            channels.visibleItems(
                settings = AppSettings(),
                parentalUnlocked = false,
                showUserHidden = true,
            ).map(MediaEntry::id),
        )
    }

    private fun channel(remoteId: String) = MediaEntry(
        id = "7:live:$remoteId",
        providerId = 7L,
        remoteId = remoteId,
        type = ContentType.LIVE,
        name = remoteId,
    )
}
