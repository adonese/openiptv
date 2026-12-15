package dev.mohamed.openiptv.provider

import org.junit.Assert.assertEquals
import org.junit.Test

class M3uProviderClientTest {
    @Test
    fun playbackHeadersMergeCurrentProviderHeadersWithEntryOverrides() {
        val providerHeaders = mapOf(
            "User-Agent" to "Provider UA",
            "Authorization" to "Basic provider",
            "X-Provider" to "1",
        )
        val entryHeaders = mapOf(
            "User-Agent" to "Entry UA",
            "Referer" to "https://entry.example/",
        )

        assertEquals(
            mapOf(
                "User-Agent" to "Entry UA",
                "Authorization" to "Basic provider",
                "X-Provider" to "1",
                "Referer" to "https://entry.example/",
            ),
            m3uPlaybackHeaders(providerHeaders, entryHeaders, entrySpecificHeaderKeys = setOf("User-Agent", "Referer")),
        )
    }

    @Test
    fun playbackHeadersPreferCurrentProviderHeadersOverStaleImportedDefaults() {
        val providerHeaders = mapOf(
            "User-Agent" to "New Provider UA",
            "Authorization" to "Basic new",
        )
        val staleEntryHeaders = mapOf(
            "User-Agent" to "Old Provider UA",
            "Authorization" to "Basic old",
            "Referer" to "https://entry.example/",
        )

        assertEquals(
            mapOf(
                "User-Agent" to "New Provider UA",
                "Authorization" to "Basic new",
                "Referer" to "https://entry.example/",
            ),
            m3uPlaybackHeaders(providerHeaders, staleEntryHeaders, entrySpecificHeaderKeys = emptySet()),
        )
    }

    @Test
    fun playbackHeadersKeepMarkedPlaylistHeadersOverProviderDefaults() {
        val providerHeaders = mapOf(
            "User-Agent" to "Provider UA",
            "Referer" to "https://provider.example/",
        )
        val entryHeaders = mapOf(
            "User-Agent" to "Pipe UA",
            "Referer" to "https://pipe.example/",
            "X-Stream" to "1",
        )

        assertEquals(
            mapOf(
                "User-Agent" to "Pipe UA",
                "Referer" to "https://pipe.example/",
                "X-Stream" to "1",
            ),
            m3uPlaybackHeaders(providerHeaders, entryHeaders, entrySpecificHeaderKeys = setOf("User-Agent", "Referer", "X-Stream")),
        )
    }

    @Test
    fun playbackHeadersCompareNamesCaseInsensitivelyForStaleProviderDefaults() {
        val providerHeaders = mapOf(
            "User-Agent" to "New Provider UA",
            "Authorization" to "Basic new",
        )
        val staleEntryHeaders = mapOf(
            "user-agent" to "Old Provider UA",
            "authorization" to "Basic old",
            "referer" to "https://entry.example/",
        )

        assertEquals(
            mapOf(
                "User-Agent" to "New Provider UA",
                "Authorization" to "Basic new",
                "referer" to "https://entry.example/",
            ),
            m3uPlaybackHeaders(providerHeaders, staleEntryHeaders, entrySpecificHeaderKeys = emptySet()),
        )
    }

    @Test
    fun playbackHeadersCompareNamesCaseInsensitivelyForMarkedEntryOverrides() {
        val providerHeaders = mapOf(
            "User-Agent" to "Provider UA",
            "Referer" to "https://provider.example/",
        )
        val entryHeaders = mapOf(
            "user-agent" to "Pipe UA",
            "referer" to "https://pipe.example/",
        )

        assertEquals(
            mapOf(
                "User-Agent" to "Pipe UA",
                "Referer" to "https://pipe.example/",
            ),
            m3uPlaybackHeaders(providerHeaders, entryHeaders, entrySpecificHeaderKeys = setOf("user-agent", "referer")),
        )
    }
}
