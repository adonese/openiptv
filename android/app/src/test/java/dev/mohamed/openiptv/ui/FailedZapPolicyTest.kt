package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FailedZapPolicyTest {
    private val news = channel("news")
    private val sport = channel("sport")
    private val dead = channel("dead")
    private val alsoDead = channel("also-dead")

    @Test
    fun aZapFromAPlayingChannelReturnsThere() {
        assertEquals(news, live(news).zapReturnChannelFor(target = dead, playedHere = true))
    }

    @Test
    fun aRunOfDeadChannelsKeepsTheLastChannelThatPlayed() {
        val deadAfterNews = live(dead, zapReturn = news)

        assertEquals(news, deadAfterNews.zapReturnChannelFor(target = alsoDead, playedHere = false))
        // A channel that played since is the new place to return to.
        assertEquals(dead, deadAfterNews.zapReturnChannelFor(target = alsoDead, playedHere = true))
    }

    @Test
    fun withNoChannelPlayedYetBackClosesThePlayer() {
        // Opened from browse and never played: nothing to return to, so Back leaves the player.
        assertNull(live(news).zapReturnChannelFor(target = sport, playedHere = false))
        // Every zap after it fails too (a provider refusing every stream): still nowhere to return.
        val deadAfterDead = live(dead, zapReturn = null)
        assertNull(deadAfterDead.zapReturnChannelFor(target = alsoDead, playedHere = false))
        assertEquals(
            PlayerBackAction.ClosePlayback,
            playerBackAction(
                controlsVisible = false,
                isTelevision = true,
                inPictureInPicture = false,
                chromeModalVisible = false,
                bufferingRetryVisible = true,
                returnsToZapOrigin = deadAfterDead.zapReturnChannel != null,
            ),
        )
    }

    @Test
    fun theErrorDialogNamesItsWayOutTheSameBeforeAndAfterARetry() {
        val spec = live(dead, zapReturn = null)
        val retried = spec.withRetryAttempt(attempt = 9L)

        assertEquals("Back", playbackErrorLeaveLabel(spec.isLive))
        assertEquals(playbackErrorLeaveLabel(spec.isLive), playbackErrorLeaveLabel(retried.isLive))
        assertEquals("Back", playbackErrorLeaveLabel(live(dead, zapReturn = news).isLive))
        assertEquals("Close", playbackErrorLeaveLabel(isLive = false))
    }

    @Test
    fun zappingBackOntoTheReturnChannelLeavesNothingToReturnTo() {
        assertNull(live(dead, zapReturn = news).zapReturnChannelFor(target = news, playedHere = false))
    }

    @Test
    fun backOnAStalledZappedChannelReturnsInsteadOfClosing() {
        assertEquals(
            PlayerBackAction.ReturnToPreviousChannel,
            playerBackAction(
                controlsVisible = true,
                isTelevision = true,
                inPictureInPicture = false,
                chromeModalVisible = false,
                bufferingRetryVisible = true,
                returnsToZapOrigin = true,
            ),
        )
        // Not reached by zapping: Back still closes, as before.
        assertEquals(
            PlayerBackAction.ClosePlayback,
            playerBackAction(
                controlsVisible = false,
                isTelevision = true,
                inPictureInPicture = false,
                chromeModalVisible = false,
                bufferingRetryVisible = true,
                returnsToZapOrigin = false,
            ),
        )
        // A dialog (the error dialog included) handles its own Back.
        assertEquals(
            PlayerBackAction.DeferToModal,
            playerBackAction(
                controlsVisible = true,
                isTelevision = true,
                inPictureInPicture = false,
                chromeModalVisible = true,
                bufferingRetryVisible = true,
                returnsToZapOrigin = true,
            ),
        )
        // Playing normally after a zap: Back hides the controls, then closes.
        assertEquals(
            PlayerBackAction.ClosePlayback,
            playerBackAction(
                controlsVisible = false,
                isTelevision = true,
                inPictureInPicture = false,
                chromeModalVisible = false,
                bufferingRetryVisible = false,
                returnsToZapOrigin = false,
            ),
        )
    }

    @Test
    fun channelKeysAndTheDpadKeepZappingOverAFailedZappedChannel() {
        assertEquals(HiddenPlayerKeyAction.ChannelUp, failedZapKeyAction(NativeKeyEvent.KEYCODE_DPAD_UP))
        assertEquals(HiddenPlayerKeyAction.ChannelDown, failedZapKeyAction(NativeKeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(HiddenPlayerKeyAction.ChannelUp, failedZapKeyAction(NativeKeyEvent.KEYCODE_CHANNEL_UP))
        assertEquals(HiddenPlayerKeyAction.ChannelDown, failedZapKeyAction(NativeKeyEvent.KEYCODE_CHANNEL_DOWN))
        assertEquals(HiddenPlayerKeyAction.PreviousChannel, failedZapKeyAction(NativeKeyEvent.KEYCODE_LAST_CHANNEL))
        // The dialog keeps OK, Left/Right, Back and media keys.
        listOf(
            NativeKeyEvent.KEYCODE_DPAD_CENTER,
            NativeKeyEvent.KEYCODE_DPAD_LEFT,
            NativeKeyEvent.KEYCODE_DPAD_RIGHT,
            NativeKeyEvent.KEYCODE_BACK,
            NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            NativeKeyEvent.KEYCODE_MENU,
        ).forEach { assertNull(failedZapKeyAction(it)) }
    }

    @Test
    fun aRetryKeepsWhereBackReturns() {
        val spec = live(dead, zapReturn = news)
        val refreshed = PlaybackSpec(mediaId = dead.id, title = dead.name, uri = "https://example.invalid/new.ts", isLive = true)

        assertEquals(news, spec.withRetryAttempt(attempt = 9L, refreshed = refreshed).zapReturnChannel)
        assertEquals(news, spec.withRetryAttempt(attempt = 9L).zapReturnChannel)
    }

    private fun live(current: MediaEntry, zapReturn: MediaEntry? = null) = PlaybackSpec(
        mediaId = current.id,
        title = current.name,
        uri = "https://example.invalid/${current.remoteId}.ts",
        isLive = true,
        channelList = listOf(news, sport, dead, alsoDead),
        selectedChannelIndex = listOf(news, sport, dead, alsoDead).indexOf(current),
        zapReturnChannel = zapReturn,
    )

    private fun channel(remoteId: String) = MediaEntry(
        id = "1:live:$remoteId",
        providerId = 1L,
        remoteId = remoteId,
        type = ContentType.LIVE,
        name = "Channel $remoteId",
    )
}
