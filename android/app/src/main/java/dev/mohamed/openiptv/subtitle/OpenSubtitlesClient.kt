package dev.mohamed.openiptv.subtitle

import dev.mohamed.openiptv.core.doubleOrNull
import dev.mohamed.openiptv.core.intOrNull
import dev.mohamed.openiptv.core.longOrNull
import dev.mohamed.openiptv.core.objects
import dev.mohamed.openiptv.core.string
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.awaitCancellableResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal data class OpenSubtitlesDownloadPayload(
    val bytes: ByteArray,
    val fileName: String,
    val remainingDownloads: Int?,
)

internal class OpenSubtitlesClient(
    private val http: OkHttpClient,
    private val userAgent: String = DEFAULT_USER_AGENT,
) {
    constructor(http: HttpClient, userAgent: String = DEFAULT_USER_AGENT) : this(http.client, userAgent)

    private data class Session(
        val credentialMarker: String,
        val apiBase: String,
        val token: String,
    )

    private val loginMutex = Mutex()
    // OpenSubtitles canonicalizes search URLs with redirects. Follow these explicitly below so
    // the API key and account token can never leave the original HTTPS origin.
    private val apiHttpClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    @Volatile private var session: Session? = null
    @Volatile private var rejectedCredentialMarker: String? = null

    fun invalidateSession() {
        session = null
        rejectedCredentialMarker = null
    }

    suspend fun search(
        credentials: SubtitleCredentials,
        identity: SubtitleMediaIdentity,
        languages: List<String>,
    ): List<SubtitleSearchResult> {
        requireApiKey(credentials)
        val parameters = buildOpenSubtitlesSearchParameters(identity, languages)
        val root = withRefreshingSession(credentials) { activeSession ->
            val apiBase = activeSession?.apiBase ?: DEFAULT_API_BASE
            val url = apiBase.toHttpUrl().newBuilder().addPathSegment("subtitles")
                .encodedQuery(parameters.toSortedMap().entries.joinToString("&") { (name, value) ->
                    "$name=${URLEncoder.encode(value, "UTF-8")}"
                }).build()
            val request = Request.Builder()
                .url(url)
                .apiHeaders(credentials.apiKey, activeSession?.token)
                .get()
                .build()
            requestJson(request, Operation.SEARCH)
        }
        return SubtitleResultRanker.rank(parseSearchResponse(root), identity, languages)
    }

    suspend fun download(
        credentials: SubtitleCredentials,
        result: SubtitleSearchResult,
    ): OpenSubtitlesDownloadPayload {
        requireApiKey(credentials)
        require(result.fileId > 0L) { "OpenSubtitles returned an invalid subtitle file id" }
        val body = JSONObject()
            .put("file_id", result.fileId)
            // Force a format supported by both the built-in Media3 parser and the bounded fallback parser.
            .put("sub_format", "srt")
            .toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        val root = withRefreshingSession(credentials) { activeSession ->
            val apiBase = activeSession?.apiBase ?: DEFAULT_API_BASE
            val request = Request.Builder()
                .url(apiBase.toHttpUrl().newBuilder().addPathSegment("download").build())
                .apiHeaders(credentials.apiKey, activeSession?.token)
                .post(body)
                .build()
            requestJson(request, Operation.DOWNLOAD_LINK)
        }
        val link = root.string("link").takeIf(String::isNotBlank) ?: invalidResponse()
        val fileName = root.string("file_name").ifBlank { result.fileName.ifBlank { "subtitle.srt" } }
        val downloadUrl = link.toHttpUrlOrNull()?.takeIf { it.scheme == "https" && it.host.isOpenSubtitlesHost() }
            ?: throw SubtitleProviderException(
                SubtitleProviderErrorCode.INVALID_RESPONSE,
                "OpenSubtitles returned an unsafe download link",
            )
        val downloadRequest = Request.Builder()
            .url(downloadUrl)
            .header("User-Agent", normalizedUserAgent())
            .header("Accept", "application/octet-stream, application/zip, text/plain, */*")
            .get()
            .build()
        val bytes = requestBytes(
            request = downloadRequest,
            operation = Operation.DOWNLOAD_FILE,
            maximumBytes = SubtitlePayloadDecoder.MAX_DOWNLOAD_BYTES,
            requireOpenSubtitlesFinalHost = true,
        )
        return OpenSubtitlesDownloadPayload(
            bytes = bytes,
            fileName = fileName,
            remainingDownloads = root.intOrNull("remaining"),
        )
    }

    private suspend fun sessionFor(credentials: SubtitleCredentials): Session? {
        if (!credentials.hasAccount) return null
        val marker = credentialMarker(credentials)
        requireAcceptedCredentials(marker)
        session?.takeIf { it.credentialMarker == marker }?.let { return it }
        return loginMutex.withLock {
            requireAcceptedCredentials(marker)
            session?.takeIf { it.credentialMarker == marker } ?: login(credentials, marker).also { session = it }
        }
    }

    /**
     * A provider token can expire while the TV app stays alive for days. Retry an explicitly
     * unauthorized API operation once with a fresh session; do not replay network/quota failures
     * or a rejected password. Build the request again because login may also change the API host.
     */
    private suspend fun <T> withRefreshingSession(
        credentials: SubtitleCredentials,
        operation: suspend (Session?) -> T,
    ): T {
        val previous = sessionFor(credentials)
        try {
            return operation(previous)
        } catch (error: SubtitleProviderException) {
            if (previous == null || error.code != SubtitleProviderErrorCode.AUTHENTICATION) throw error
        }
        val expired = requireNotNull(previous)
        val refreshed = loginMutex.withLock {
            requireAcceptedCredentials(expired.credentialMarker)
            // Another request may already have refreshed the token that this request rejected.
            session?.takeIf { it.credentialMarker == expired.credentialMarker && it !== expired }
                ?: login(credentials, expired.credentialMarker).also { session = it }
        }
        return operation(refreshed)
    }

    private fun requireAcceptedCredentials(marker: String) {
        if (rejectedCredentialMarker == marker) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.AUTHENTICATION,
                "OpenSubtitles rejected the saved login. Update it in Settings before trying again.",
            )
        }
    }

    private suspend fun login(credentials: SubtitleCredentials, marker: String): Session {
        val body = JSONObject()
            .put("username", credentials.username)
            .put("password", credentials.password)
            .toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url(DEFAULT_API_BASE.toHttpUrl().newBuilder().addPathSegment("login").build())
            .apiHeaders(credentials.apiKey, token = null)
            .post(body)
            .build()
        val root = try {
            requestJson(request, Operation.LOGIN)
        } catch (error: SubtitleProviderException) {
            if (error.code == SubtitleProviderErrorCode.AUTHENTICATION) {
                rejectedCredentialMarker = marker
                if (session?.credentialMarker == marker) session = null
            }
            throw error
        }
        val token = root.string("token")
            .takeIf { it.length in 16..MAX_TOKEN_LENGTH && it.none(Char::isISOControl) }
            ?: invalidResponse()
        val host = root.string("base_url").ifBlank { DEFAULT_API_HOST }.apiHostOrNull()
            ?: throw SubtitleProviderException(
                SubtitleProviderErrorCode.INVALID_RESPONSE,
                "OpenSubtitles returned an unsafe API host",
            )
        return Session(marker, "https://$host/api/v1", token)
    }

    private suspend fun requestJson(request: Request, operation: Operation): JSONObject {
        val bytes = requestBytes(request, operation, MAX_JSON_RESPONSE_BYTES)
        return try {
            JSONObject(bytes.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            invalidResponse()
        }
    }

    private suspend fun requestBytes(
        request: Request,
        operation: Operation,
        maximumBytes: Int,
        requireOpenSubtitlesFinalHost: Boolean = false,
    ): ByteArray {
        return try {
            val authenticated = request.header("Api-Key") != null || request.header("Authorization") != null
            val client = if (authenticated) {
                apiHttpClient
            } else {
                http
            }
            var nextRequest = request
            var redirects = 0
            var payload: ByteArray? = null
            while (payload == null) {
                payload = client.newCall(nextRequest).awaitCancellableResponseBody { response ->
                    if (authenticated && response.code in setOf(301, 302, 303, 307, 308)) {
                        val target = response.header("Location")?.let(response.request.url::resolve)
                        if (request.method != "GET" || target == null ||
                            target.scheme != "https" || target.host != request.url.host ||
                            target.port != request.url.port || target.username.isNotEmpty() ||
                            target.password.isNotEmpty() || ++redirects > MAX_API_REDIRECTS
                        ) {
                            throw SubtitleProviderException(
                                SubtitleProviderErrorCode.INVALID_RESPONSE,
                                "OpenSubtitles returned an unsafe or repeated API redirect",
                            )
                        }
                        nextRequest = nextRequest.newBuilder().url(target).build()
                        return@awaitCancellableResponseBody null
                    }
                    if (!response.isSuccessful) throw responseFailure(response.code, operation)
                    if (requireOpenSubtitlesFinalHost && !response.request.url.host.isOpenSubtitlesHost()) {
                        throw SubtitleProviderException(
                            SubtitleProviderErrorCode.INVALID_RESPONSE,
                            "The subtitle download redirected to an unsafe host",
                        )
                    }
                    val body = response.body ?: invalidResponse()
                    val contentLength = body.contentLength()
                    if (contentLength > maximumBytes) {
                        throw SubtitleProviderException(
                            SubtitleProviderErrorCode.DOWNLOAD_TOO_LARGE,
                            "The subtitle-provider response is larger than OpenIPTV's safety limit",
                        )
                    }
                    readResponseBodyBounded(body.byteStream(), maximumBytes)
                }
            }
            payload
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SubtitleProviderException) {
            throw error
        } catch (_: IOException) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.NETWORK,
                "Unable to reach OpenSubtitles",
            )
        } catch (_: Exception) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.NETWORK,
                "OpenSubtitles request failed safely",
            )
        }
    }

    private fun Request.Builder.apiHeaders(apiKey: String, token: String?): Request.Builder = apply {
        header("Api-Key", apiKey)
        header("User-Agent", normalizedUserAgent())
        header("Accept", "application/json")
        if (!token.isNullOrBlank()) header("Authorization", "Bearer $token")
    }

    private fun normalizedUserAgent(): String = userAgent
        .replace(Regex("[\\r\\n\\p{Cntrl}]+"), " ")
        .trim()
        .take(MAX_USER_AGENT_LENGTH)
        .ifBlank { DEFAULT_USER_AGENT }

    private enum class Operation { LOGIN, SEARCH, DOWNLOAD_LINK, DOWNLOAD_FILE }

    private companion object {
        const val DEFAULT_API_HOST = "api.opensubtitles.com"
        const val DEFAULT_API_BASE = "https://$DEFAULT_API_HOST/api/v1"
        const val DEFAULT_USER_AGENT = "OpenIPTV v0.1.0"
        const val MAX_JSON_RESPONSE_BYTES = 2 * 1024 * 1024
        const val MAX_TOKEN_LENGTH = 16 * 1024
        const val MAX_USER_AGENT_LENGTH = 128
        const val MAX_SEARCH_RESULTS = 120
        const val MAX_API_REDIRECTS = 5
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun parseSearchResponse(root: JSONObject): List<SubtitleSearchResult> {
            val output = ArrayList<SubtitleSearchResult>()
            val data = root.optJSONArray("data") ?: JSONArray()
            data.objects().forEach { item ->
                if (output.size >= MAX_SEARCH_RESULTS) return@forEach
                val attributes = item.optJSONObject("attributes") ?: return@forEach
                val feature = attributes.optJSONObject("feature_details") ?: JSONObject()
                val resultId = item.string("id").ifBlank { attributes.string("subtitle_id") }
                val files = attributes.optJSONArray("files") ?: JSONArray()
                files.objects().forEach { file ->
                    if (output.size >= MAX_SEARCH_RESULTS) return@forEach
                    val fileId = file.longOrNull("file_id")?.takeIf { it > 0L } ?: return@forEach
                    val language = attributes.string("language").lowercase(Locale.ROOT)
                    output += SubtitleSearchResult(
                        id = "$resultId:$fileId",
                        fileId = fileId,
                        fileName = file.string("file_name"),
                        language = language,
                        releaseName = attributes.string("release"),
                        featureTitle = feature.string("title", "movie_name"),
                        parentTitle = feature.string("parent_title"),
                        featureYear = feature.intOrNull("year"),
                        seasonNumber = feature.intOrNull("season_number"),
                        episodeNumber = feature.intOrNull("episode_number"),
                        featureType = feature.string("feature_type").toSubtitleMediaType(),
                        imdbId = feature.string("imdb_id"),
                        tmdbId = feature.longOrNull("tmdb_id"),
                        downloadCount = attributes.longOrNull("download_count", "new_download_count") ?: 0L,
                        rating = attributes.doubleOrNull("ratings", "rating"),
                        hearingImpaired = attributes.optBoolean("hearing_impaired"),
                        trusted = attributes.optBoolean("from_trusted"),
                        machineTranslated = attributes.optBoolean("machine_translated"),
                        aiTranslated = attributes.optBoolean("ai_translated"),
                        movieHashMatch = attributes.optBoolean("moviehash_match"),
                        fps = attributes.doubleOrNull("fps"),
                    )
                }
            }
            return output
        }
    }
}

private fun requireApiKey(credentials: SubtitleCredentials) {
    if (credentials.apiKey.isBlank()) {
        throw SubtitleProviderException(
            SubtitleProviderErrorCode.NOT_CONFIGURED,
            "Add an OpenSubtitles API key in Settings first",
        )
    }
}

private fun responseFailure(statusCode: Int, operation: Any): SubtitleProviderException {
    val code = when (statusCode) {
        401 -> SubtitleProviderErrorCode.AUTHENTICATION
        403, 406 -> SubtitleProviderErrorCode.QUOTA_EXCEEDED
        404 -> SubtitleProviderErrorCode.NOT_FOUND
        429 -> SubtitleProviderErrorCode.RATE_LIMITED
        else -> SubtitleProviderErrorCode.NETWORK
    }
    val message = when (code) {
        SubtitleProviderErrorCode.AUTHENTICATION -> "OpenSubtitles rejected the saved API key or account login"
        SubtitleProviderErrorCode.QUOTA_EXCEEDED -> "OpenSubtitles could not provide this download; the account quota may be exhausted"
        SubtitleProviderErrorCode.NOT_FOUND -> "That subtitle file is no longer available"
        SubtitleProviderErrorCode.RATE_LIMITED -> "OpenSubtitles is rate-limiting requests; try again shortly"
        else -> "OpenSubtitles returned HTTP $statusCode while handling ${operation.toString().lowercase()}"
    }
    return SubtitleProviderException(code, message)
}

private fun invalidResponse(): Nothing = throw SubtitleProviderException(
    SubtitleProviderErrorCode.INVALID_RESPONSE,
    "OpenSubtitles returned an invalid response",
)

private fun String.apiHostOrNull(): String? {
    val candidate = if (contains("://")) toHttpUrlOrNull() else "https://$this".toHttpUrlOrNull()
    return candidate
        ?.takeIf { it.scheme == "https" && it.host.endsWith("opensubtitles.com") && it.host.isOpenSubtitlesHost() }
        ?.host
}

private fun String.isOpenSubtitlesHost(): Boolean {
    val host = lowercase(Locale.ROOT).trimEnd('.')
    return allowedOpenSubtitlesDomains.any { host == it || host.endsWith(".$it") }
}

private fun String.toSubtitleMediaType(): SubtitleMediaType? = when (trim().lowercase(Locale.ROOT)) {
    "movie" -> SubtitleMediaType.MOVIE
    "episode", "tv episode" -> SubtitleMediaType.EPISODE
    else -> null
}

private fun credentialMarker(credentials: SubtitleCredentials): String = sha256Hex(
    "${credentials.apiKey}\u0000${credentials.username}\u0000${credentials.password}".toByteArray(Charsets.UTF_8),
)

private fun readResponseBodyBounded(input: java.io.InputStream, maximumBytes: Int): ByteArray = input.use {
    val output = ByteArrayOutputStream(minOf(maximumBytes, 32 * 1024))
    val buffer = ByteArray(8 * 1024)
    var total = 0
    while (true) {
        val read = it.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        total += read
        if (total > maximumBytes) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.DOWNLOAD_TOO_LARGE,
                "The subtitle-provider response is larger than OpenIPTV's safety limit",
            )
        }
        output.write(buffer, 0, read)
    }
    output.toByteArray()
}

private val allowedOpenSubtitlesDomains = setOf(
    "opensubtitles.com",
    "opensubtitles.org",
    "osdb.link",
)
