package dev.mohamed.openiptv.subtitle

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenSubtitlesClientTest {
    private val credentials = SubtitleCredentials(apiKey = "test-api-key")
    private val identity = SubtitleMediaIdentity(title = "Ready or Not 2", type = SubtitleMediaType.MOVIE)

    @Test
    fun searchSortsParametersAndEncodesSpacesAsPlus() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = client { request ->
            requests += request
            response(request, 200)
        }
        client.search(credentials, identity, listOf("en"))
        assertEquals("languages=en&query=Ready+or+Not+2&type=movie", requests.single().url.encodedQuery)
    }

    @Test
    fun searchFollowsCanonicalRedirectWithoutLosingApiHeaders() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = client { request ->
            requests += request
            if (requests.size == 1) response(request, 301, "/api/v1/subtitles?languages=en&query=ready+or+not+2&type=movie")
            else response(request, 200)
        }
        assertTrue(client.search(credentials, identity, listOf("en")).isEmpty())
        assertEquals(2, requests.size)
        assertEquals("ready or not 2", requests.last().url.queryParameter("query"))
        requests.forEach {
            assertEquals("test-api-key", it.header("Api-Key"))
            assertEquals("OpenIPTV v0.1.0", it.header("User-Agent"))
        }
    }

    @Test
    fun searchNeverSendsCredentialsToAnotherOriginOrAnInsecureUrl() {
        for (location in listOf(
            "https://other.example/api/v1/subtitles",
            "https://vip-api.opensubtitles.com/api/v1/subtitles",
            "http://api.opensubtitles.com/api/v1/subtitles",
            "https://api.opensubtitles.com:8443/api/v1/subtitles",
            "https://user:password@api.opensubtitles.com/api/v1/subtitles",
        )) {
            var requests = 0
            val client = client { request -> requests++; response(request, 301, location) }
            val error = assertThrows(SubtitleProviderException::class.java) {
                runBlocking { client.search(credentials, identity, listOf("en")) }
            }
            assertEquals(SubtitleProviderErrorCode.INVALID_RESPONSE, error.code)
            assertEquals(1, requests)
        }
    }

    @Test
    fun redirectLoopStopsAfterFiveHops() {
        var requests = 0
        val client = client { request -> requests++; response(request, 301, "/api/v1/subtitles?query=loop") }
        val error = assertThrows(SubtitleProviderException::class.java) {
            runBlocking { client.search(credentials, identity, emptyList()) }
        }
        assertEquals(SubtitleProviderErrorCode.INVALID_RESPONSE, error.code)
        assertEquals(6, requests)
    }

    @Test
    fun loginRedirectDoesNotReplayTheAccountPassword() {
        var requests = 0
        val client = client { request -> requests++; response(request, 307, "/api/v1/login/") }
        assertThrows(SubtitleProviderException::class.java) {
            runBlocking { client.search(credentials.copy(username = "test", password = "secret"), identity, emptyList()) }
        }
        assertEquals(1, requests)
    }

    @Test
    fun expiredSearchTokenRefreshesAndUsesTheNewTokenAndApiHost() = runBlocking {
        val requests = mutableListOf<Request>()
        var logins = 0
        var tokenExpired = false
        val client = client { request ->
            requests += request
            when {
                request.url.encodedPath.endsWith("/login") -> {
                    logins++
                    loginResponse(request, if (logins == 1) OLD_TOKEN else NEW_TOKEN,
                        if (logins == 1) "api.opensubtitles.com" else "vip-api.opensubtitles.com")
                }
                tokenExpired && request.header("Authorization") == "Bearer $OLD_TOKEN" -> response(request, 401)
                else -> response(request, 200)
            }
        }
        client.search(accountCredentials(), identity, listOf("en"))
        tokenExpired = true

        assertTrue(client.search(accountCredentials(), identity, listOf("en")).isEmpty())

        assertEquals(2, logins)
        assertEquals("vip-api.opensubtitles.com", requests.last().url.host)
        assertEquals("Bearer $NEW_TOKEN", requests.last().header("Authorization"))
        assertEquals("test-api-key", requests.last().header("Api-Key"))
    }

    @Test
    fun unauthorizedDownloadLinkRetriesOnlyThatRequestAndDownloadsTheFileOnce() = runBlocking {
        val requests = mutableListOf<Request>()
        var logins = 0
        val client = client { request ->
            requests += request
            when {
                request.url.encodedPath.endsWith("/login") -> {
                    logins++
                    loginResponse(request, if (logins == 1) OLD_TOKEN else NEW_TOKEN)
                }
                request.url.encodedPath.endsWith("/download") -> {
                    if (request.header("Authorization") == "Bearer $OLD_TOKEN") response(request, 401)
                    else response(request, 200, body = """{"link":"https://dl.opensubtitles.com/subtitle.srt","file_name":"subtitle.srt"}""")
                }
                else -> response(request, 200, body = "subtitle file")
            }
        }

        val payload = client.download(accountCredentials(), result())

        assertEquals("subtitle file", payload.bytes.toString(Charsets.UTF_8))
        assertEquals(2, logins)
        val links = requests.filter { it.url.encodedPath.endsWith("/download") }
        assertEquals(2, links.size)
        assertEquals("Bearer $NEW_TOKEN", links.last().header("Authorization"))
        links.forEach { request ->
            val body = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            assertEquals(42L, org.json.JSONObject(body).getLong("file_id"))
        }
        val files = requests.filter { it.url.host == "dl.opensubtitles.com" }
        assertEquals(1, files.size)
        assertEquals(null, files.single().header("Authorization"))
        assertEquals(null, files.single().header("Api-Key"))
    }

    @Test
    fun aSecondUnauthorizedResponseStopsInsteadOfLoopingLogins() {
        var logins = 0
        var searches = 0
        val client = client { request ->
            if (request.url.encodedPath.endsWith("/login")) {
                logins++
                loginResponse(request, if (logins == 1) OLD_TOKEN else NEW_TOKEN)
            } else {
                searches++
                response(request, 401)
            }
        }

        val error = assertThrows(SubtitleProviderException::class.java) {
            runBlocking { client.search(accountCredentials(), identity, emptyList()) }
        }

        assertEquals(SubtitleProviderErrorCode.AUTHENTICATION, error.code)
        assertEquals(2, logins)
        assertEquals(2, searches)
    }

    @Test
    fun aRejectedPasswordIsNotResentByLaterBackgroundSubtitleRequests() {
        var requests = 0
        val client = client { request -> requests++; response(request, 401) }
        repeat(2) {
            assertThrows(SubtitleProviderException::class.java) {
                runBlocking { client.search(accountCredentials(), identity, emptyList()) }
            }
        }
        assertEquals(1, requests)

        // Saving/replacing configuration is an explicit chance to try the credentials again.
        client.invalidateSession()
        assertThrows(SubtitleProviderException::class.java) {
            runBlocking { client.search(accountCredentials(), identity, emptyList()) }
        }
        assertEquals(2, requests)
    }

    @Test
    fun anonymousApiKeyFailuresDoNotInventAnAccountLogin() {
        var requests = 0
        val client = client { request -> requests++; response(request, 401) }

        assertThrows(SubtitleProviderException::class.java) {
            runBlocking { client.search(credentials, identity, emptyList()) }
        }

        assertEquals(1, requests)
    }

    @Test
    fun quotaRateLimitAndServerErrorsDoNotRefreshOrReplayTheDownload() {
        for (status in listOf(403, 406, 429, 500)) {
            var logins = 0
            var downloads = 0
            val client = client { request ->
                if (request.url.encodedPath.endsWith("/login")) {
                    logins++
                    loginResponse(request, OLD_TOKEN)
                } else {
                    downloads++
                    response(request, status)
                }
            }

            assertThrows(SubtitleProviderException::class.java) {
                runBlocking { client.download(accountCredentials(), result()) }
            }

            assertEquals("HTTP $status", 1, logins)
            assertEquals("HTTP $status", 1, downloads)
        }
    }

    @Test
    fun concurrentExpiredRequestsShareOneNewLogin() = runBlocking {
        val logins = AtomicInteger()
        val oldRequests = CountDownLatch(2)
        val requests = Collections.synchronizedList(mutableListOf<Request>())
        var expired = false
        val client = client { request ->
            requests += request
            when {
                request.url.encodedPath.endsWith("/login") ->
                    loginResponse(request, if (logins.incrementAndGet() == 1) OLD_TOKEN else NEW_TOKEN)
                expired && request.header("Authorization") == "Bearer $OLD_TOKEN" -> {
                    oldRequests.countDown()
                    check(oldRequests.await(5, TimeUnit.SECONDS)) { "Both calls must use the expired token" }
                    response(request, 401)
                }
                else -> response(request, 200)
            }
        }
        client.search(accountCredentials(), identity, emptyList())
        expired = true

        val first = async { client.search(accountCredentials(), identity, listOf("en")) }
        val second = async { client.search(accountCredentials(), identity, listOf("ar")) }
        assertTrue(first.await().isEmpty())
        assertTrue(second.await().isEmpty())

        assertEquals(2, logins.get())
        assertEquals(2, requests.count { it.header("Authorization") == "Bearer $NEW_TOKEN" })
    }

    private fun accountCredentials() = credentials.copy(username = "test", password = "secret")

    private fun result() = SubtitleSearchResult("result:42", 42L, "subtitle.srt", "en")

    private fun loginResponse(request: Request, token: String, host: String = "api.opensubtitles.com") =
        response(request, 200, body = """{"token":"$token","base_url":"$host"}""")

    private fun client(respond: (Request) -> Response) = OpenSubtitlesClient(
        OkHttpClient.Builder().addInterceptor { respond(it.request()) }.build(),
    )

    private fun response(request: Request, code: Int, location: String? = null, body: String = "{\"data\":[]}"): Response = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("Test")
        .body(body.toResponseBody())
        .apply { if (location != null) header("Location", location) }
        .build()

    private companion object {
        const val OLD_TOKEN = "old-provider-token-value"
        const val NEW_TOKEN = "new-provider-token-value"
    }
}
