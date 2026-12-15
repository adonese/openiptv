package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import org.junit.Assert.*
import org.junit.Test

class StreamObservationProtocolTest {
    @Test fun validatesUrlByteAndPortLimitsBeforeQueueing() {
        assertTrue(validStreamObservationUrl("https://example.invalid/media?token=synthetic"))
        assertTrue(validStreamObservationUrl("http://[::1]:8080/stream"))
        for (url in listOf("file:///private", "https://example.invalid:0/a", "https://example.invalid:65536/a",
            "https://example.invalid/a#fragment", "https://example.invalid/\n", "https://example.invalid/" + "ق".repeat(4096))) {
            assertFalse(validStreamObservationUrl(url))
        }
    }

    @Test fun providerIdentityDoesNotMergeSameLocalIdsAcrossInstallations() {
        val provider = ProviderProfile(id = 1, name = "Provider", type = ProviderType.XTREAM)
        val a = streamObservationProviderId(null, provider, "install-a")
        val b = streamObservationProviderId(null, provider, "install-b")
        assertNotEquals(a, b)
        assertEquals(a, streamObservationProviderId(null, provider.copy(name = "Renamed"), "install-a"))
        assertFalse(a.contains("install-a"))
    }

    @Test fun catalogProviderIdentityIsSharedAcrossDevicesAndSeparatesCatalogs() {
        val provider = ProviderProfile(id = 1, name = "Catalog", type = ProviderType.CATALOG_SERVER, serverUrl = "https://catalog.example")
        val media = MediaEntry(id = "local", providerId = 1, remoteId = "one", type = ContentType.MOVIE, name = "Movie",
            metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to "7"))
        val first = streamObservationProviderId(media, provider, "install-a")
        assertEquals(first, streamObservationProviderId(media, provider.copy(id = 18), "install-b"))
        assertNotEquals(first, streamObservationProviderId(media, provider.copy(serverUrl = "https://other.example"), "install-a"))
        val managed = streamObservationProviderId(media, provider, "install-a", "source-a")
        assertNotEquals(managed, streamObservationProviderId(media, provider, "install-a", "source-b"))
        assertEquals(managed, streamObservationProviderId(media, provider.copy(id = 2), "install-b", "source-a"))
    }
}
