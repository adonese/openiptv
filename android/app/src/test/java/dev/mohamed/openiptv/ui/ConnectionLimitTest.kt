package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.knownConnectionLimit
import dev.mohamed.openiptv.provider.providerAccountConnectionLimit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionLimitTest {
    @Test
    fun catalogStatusReportsTheProviderAccountLimit() {
        assertEquals(1, JSONObject("""{"provider_account":{"authenticated":true,"status":"Active","max_connections":1,"active_connections":0}}""").providerAccountConnectionLimit())
        assertEquals(3, JSONObject("""{"provider_account":{"max_connections":"3"}}""").providerAccountConnectionLimit())
        assertEquals(2, JSONObject("""{"subscription":{"max_connections":2}}""").providerAccountConnectionLimit())
        // Missing or zero: the provider did not say.
        assertNull(JSONObject("""{"provider_account":{"status":"Active"}}""").providerAccountConnectionLimit())
        assertNull(JSONObject("""{"provider_account":{"max_connections":0}}""").providerAccountConnectionLimit())
        assertNull(JSONObject("""{"counts":{}}""").providerAccountConnectionLimit())
        assertNull((-1).knownConnectionLimit())
    }

    @Test
    fun singleStreamAccountHidesMultiviewAndRecordUnknownKeepsThem() {
        assertFalse(AppUiState(providerConnectionLimits = mapOf(7L to 1)).allowsSecondStream(7L))
        assertTrue(AppUiState(providerConnectionLimits = mapOf(7L to 2)).allowsSecondStream(7L))
        assertTrue(AppUiState(providerConnectionLimits = mapOf(7L to 1)).allowsSecondStream(8L))
        assertTrue(AppUiState().allowsSecondStream(7L))
        assertTrue(AppUiState(providerConnectionLimits = mapOf(7L to 1)).allowsSecondStream(null))
    }

    @Test
    fun liveTvAndDetailsHideSecondStreamActionsOnlyWhenEveryAccountPlaysOne() {
        val single = ProviderProfile(id = 7L, name = "One stream", type = ProviderType.XTREAM)
        val other = ProviderProfile(id = 8L, name = "Other", type = ProviderType.XTREAM)
        val disabled = ProviderProfile(id = 9L, name = "Off", type = ProviderType.XTREAM, enabled = false)
        val state = AppUiState(providers = listOf(single, other, disabled), providerConnectionLimits = mapOf(7L to 1))

        // All providers: Live TV may stream from either enabled account, and the other one's
        // limit is unknown, so Multiview stays.
        assertEquals(listOf(7L, 8L), state.liveLibraryProviderIds())
        assertTrue(state.allowsSecondStreamOnAny(state.liveLibraryProviderIds()))
        // The one-stream account chosen, or every account known to play one: hidden.
        val chosen = state.copy(selectedProviderId = 7L)
        assertEquals(listOf(7L), chosen.liveLibraryProviderIds())
        assertFalse(chosen.allowsSecondStreamOnAny(chosen.liveLibraryProviderIds()))
        assertFalse(state.copy(providerConnectionLimits = mapOf(7L to 1, 8L to 1)).allowsSecondStreamOnAny(listOf(7L, 8L)))
        // No account in view keeps them, as an unknown limit does.
        assertTrue(AppUiState().allowsSecondStreamOnAny(AppUiState().liveLibraryProviderIds()))
        // Details asks about the channel's own account.
        assertFalse(state.allowsSecondStream(single.id))
        assertTrue(state.allowsSecondStream(other.id))
    }

    @Test
    fun liveChannelBelongsToItsEntrysProvider() {
        val entry = MediaEntry(id = "7:live:42", providerId = 7L, remoteId = "42", type = ContentType.LIVE, name = "News")
        val spec = PlaybackSpec(mediaId = entry.id, title = entry.name, uri = "https://example.invalid/42.ts", isLive = true, channelList = listOf(entry))

        assertEquals(7L, spec.liveProviderId())
        assertEquals(7L, spec.copy(channelList = emptyList()).liveProviderId())
    }
}
