package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MEDIA3_HEADER_READ_SOURCE
import dev.mohamed.openiptv.domain.MeasuredAudioTrack
import dev.mohamed.openiptv.domain.MeasuredSubtitleTrack
import dev.mohamed.openiptv.domain.MeasuredTracks
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.catalogMeasuredTracks
import dev.mohamed.openiptv.network.HttpClient
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Task 1b wire contract with catalog 5b61f7f: a header read is reported as MEDIA3_HEADER_READ with
 * the copy's track lists, and the catalog returns them on each Media's video_metadata.
 */
@RunWith(AndroidJUnit4::class)
class CatalogMeasuredTracksTransportTest {
    @Test
    fun aHeaderReadIsReportedWithOnlyTheKeysTheCatalogAccepts() = runBlocking {
        val access = Access(response = """{"media_id":"1:movie:sil-4k","video_metadata":{"width":3840,"height":1600,
            "observed_at":"2026-11-06T09:00:00Z","source":"MEDIA3_HEADER_READ",
            "audio_tracks":[{"language":"en","default":true}],"subtitle_tracks":[],
            "tracks_observed_at":"2026-11-06T09:00:00Z"}}""")
        client(access).pushVideoTrackObservation("1:movie:sil-4k", 3_840, 1_600, ACCOUNT, MEDIA3_HEADER_READ_SOURCE,
            audio = listOf(MeasuredAudioTrack("en", true), MeasuredAudioTrack("", false)),
            subtitles = listOf(MeasuredSubtitleTrack("ar", default = true, forced = false)))

        assertTrue(access.urls.single().endsWith("/v1/me/video-observations/1%3Amovie%3Asil-4k"))
        val body = JSONObject(access.bodies.single())
        assertEquals(setOf("width", "height", "source", "audio", "subtitles"), body.keyNames())
        assertEquals(MEDIA3_HEADER_READ_SOURCE, body.getString("source"))
        val audio = body.getJSONArray("audio")
        assertEquals(setOf("language", "default"), audio.getJSONObject(0).keyNames())
        assertEquals(setOf("default"), audio.getJSONObject(1).keyNames())
        assertEquals(setOf("language", "default", "forced"), body.getJSONArray("subtitles").getJSONObject(0).keyNames())
    }

    @Test
    fun unknownListsAreLeftOutAndAPlaybackObservationKeepsItsShape() = runBlocking {
        val access = Access(response = """{"media_id":"1:movie:sil-4k","video_metadata":{"width":1920,"height":800,
            "observed_at":"2026-11-06T09:00:00Z","source":"MEDIA3_SELECTED_TRACK"}}""")
        client(access).pushVideoTrackObservation("1:movie:sil-4k", 1_920, 800, ACCOUNT)
        assertEquals(setOf("width", "height"), JSONObject(access.bodies.single()).keyNames())
        client(access).pushVideoTrackObservation("1:movie:sil-4k", 1_920, 800, ACCOUNT, subtitles = emptyList())
        val measuredNone = JSONObject(access.bodies.last())
        assertEquals(setOf("width", "height", "subtitles"), measuredNone.keyNames())
        assertEquals(0, measuredNone.getJSONArray("subtitles").length())
    }

    @Test
    fun aCopysMeasuredListsArriveWithItsVideoMetadata() = runBlocking {
        val access = Access(response = """{"items":[
          {"id":"1:movie:sil-4k","provider_id":1,"remote_id":"sil-4k","type":"MOVIE","name":"4K-NF - Son-in-Law (2026)",
           "video_metadata":{"width":3840,"height":1600,"observed_at":"2026-11-06T09:00:00Z","source":"MEDIA3_HEADER_READ",
             "audio_tracks":[{"language":"en","default":true},{"default":false}],
             "subtitle_tracks":[{"language":"en","default":false,"forced":false}],
             "tracks_observed_at":"2026-11-06T09:00:00Z"}},
          {"id":"1:movie:sil-pt","provider_id":1,"remote_id":"sil-pt","type":"MOVIE","name":"PT - O Genro 2026",
           "video_metadata":{"width":1920,"height":800,"observed_at":"2026-11-06T09:00:00Z","source":"MEDIA3_SELECTED_TRACK"}}
        ]}""")
        val versions = client(access).remoteSeriesVersions(MediaEntry("42:movie:sil-gr", 42L, "sil-gr", ContentType.MOVIE,
            name = "GR - Son-In-Law (2026)", metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "1:movie:sil-gr")))

        val fourK = versions.first()
        assertEquals(3840, fourK.observedVideoWidth)
        assertEquals(MEDIA3_HEADER_READ_SOURCE, fourK.videoTrackVerificationScope)
        assertEquals(MeasuredTracks(3840, 1600,
            listOf(MeasuredAudioTrack("en", true), MeasuredAudioTrack("", false)),
            listOf(MeasuredSubtitleTrack("en", default = false, forced = false))), fourK.catalogMeasuredTracks())
        // Without lists the copy's tracks stay unknown.
        assertNull(versions.last().catalogMeasuredTracks())
        assertFalse(versions.last().metadata.keys.any { it.startsWith("openiptv:video_") })
    }

    private fun client(access: Access) = CatalogServerProviderClient(
        profile = ProviderProfile(id = 42L, ownerNamespace = ACCOUNT, name = "Catalog", type = ProviderType.CATALOG_SERVER,
            serverUrl = "https://catalog.example.test"),
        secrets = ProviderSecrets(),
        http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
        accountCatalogAccess = access,
    )

    private class Access(private val response: String) : AccountCatalogAccess {
        val urls = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        override fun isTrustedCatalogBase(catalogBaseUrl: String) = catalogBaseUrl == "https://catalog.example.test"
        override fun activeNamespace(catalogBaseUrl: String): String = ACCOUNT
        override fun isActive(namespace: String) = namespace == ACCOUNT
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
            urls += URI(url).path
            return AccountCatalogResponse(ACCOUNT, response)
        }
        override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse {
            assertEquals("PUT", method)
            urls += url
            bodies += body
            return AccountCatalogResponse(ACCOUNT, response)
        }
    }

    companion object {
        private const val ACCOUNT = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}

private fun org.json.JSONObject.keyNames(): Set<String> = keys().asSequence().toSet()
