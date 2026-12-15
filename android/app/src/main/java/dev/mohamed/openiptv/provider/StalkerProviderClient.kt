package dev.mohamed.openiptv.provider

import dev.mohamed.openiptv.core.AdultClassifier
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.core.intOrNull
import dev.mohamed.openiptv.core.longOrNull
import dev.mohamed.openiptv.core.objects
import dev.mohamed.openiptv.core.string
import dev.mohamed.openiptv.domain.CatalogBundle
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderValidation
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import dev.mohamed.openiptv.domain.stableMediaId
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.ProviderRequestScope
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stalker/MAG portals differ substantially by deployment. This client covers the common portal.php
 * and server/load.php handshake/profile/channel/create_link APIs and fails with actionable errors
 * when a portal requires a vendor-specific device signature.
 */
class StalkerProviderClient(
    private val profile: ProviderProfile,
    private val secrets: ProviderSecrets,
    private val http: HttpClient,
    private val requestScope: ProviderRequestScope? = null,
) : ProviderClient {
    private val base = normalizePortal(profile.serverUrl)
    private var endpoint = "$base/portal.php"
    private var token = ""

    override suspend fun validate(): ProviderValidation = runCatching {
        require(profile.macAddress.isNotBlank()) { "MAC address is required for Stalker/MAG" }
        handshake()
        try {
            api("stb", "get_profile")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Older portals can complete the handshake without implementing get_profile.
        }
        ProviderValidation(true, "Portal handshake completed", profile.macAddress.uppercase())
    }.getOrElse {
        if (it is CancellationException) throw it
        ProviderValidation(false, it.message ?: "Stalker portal validation failed")
    }

    override suspend fun fetchCatalog(progress: (String, Int, Int) -> Unit): CatalogBundle {
        handshake()
        progress("Loading portal categories", 0, 4)
        val liveCategories = parseCategories(api("itv", "get_genres"), ContentType.LIVE)
        var preserveVod = false
        val vodCategories = try {
            parseCategories(api("vod", "get_categories"), ContentType.MOVIE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            preserveVod = true
            emptyList()
        }
        progress("Loading live channels", 1, 4)
        val live = parseChannels(api("itv", "get_all_channels"), liveCategories)
        progress("Loading video library", 2, 4)
        val vod = if (preserveVod) {
            emptyList()
        } else {
            try {
                loadVod(vodCategories)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                preserveVod = true
                emptyList()
            }
        }
        progress("Loading guide", 3, 4)
        var epgProgramsAuthoritative = true
        val programs = try {
            parseEpg(api("itv", "get_epg_info", mapOf("period" to "24")))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            epgProgramsAuthoritative = false
            emptyList()
        }
        progress("Completed", 4, 4)
        return CatalogBundle(
            liveCategories + vodCategories,
            live + vod,
            programs,
            epgProgramsAuthoritative = epgProgramsAuthoritative,
            preserveMediaTypes = if (preserveVod) setOf(ContentType.MOVIE) else emptySet(),
        )
    }

    override suspend fun resolvePlayback(entry: MediaEntry, program: Program?): PlaybackSpec {
        if (program != null) programArchiveUnavailable()
        handshake()
        val rawCommand = entry.metadata["stalker:cmd"].orEmpty().ifBlank { entry.streamUrl }
        val uri = if (isHttpCommand(rawCommand)) stripCommand(rawCommand) else {
            val type = entry.metadata["stalker:type"].orEmpty().ifBlank { if (entry.isLive) "itv" else "vod" }
            val root = api(type, "create_link", mapOf("cmd" to rawCommand, "series" to "0", "forced_storage" to "undefined", "disable_ad" to "0"))
            val js = root.optJSONObject("js") ?: root
            stripCommand(js.string("cmd", "url")).ifBlank { error("Portal did not return a playable link") }
        }
        return PlaybackSpec(
            mediaId = entry.id,
            title = entry.name,
            subtitle = "",
            uri = uri,
            artworkUri = entry.logoUrl,
            mimeType = UrlTools.playbackMimeType(uri, entry.containerExtension),
            headers = playbackHeaders(),
            isLive = entry.isLive,
            startPositionMs = entry.resumePositionMs,
        )
    }

    private suspend fun handshake() {
        if (token.isNotBlank()) return
        val endpoints = listOf("$base/portal.php", "$base/server/load.php")
        var lastError: Throwable? = null
        for (candidate in endpoints) {
            val result = runCatching {
                endpoint = candidate
                val root = apiRaw("stb", "handshake", mapOf("token" to ""), includeToken = false)
                root.optJSONObject("js")?.string("token") ?: root.string("token")
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val value = result.getOrNull().orEmpty()
            if (value.isNotBlank()) { token = value; return }
            lastError = result.exceptionOrNull()
        }
        throw ProviderException("Portal handshake failed${lastError?.message?.let { ": $it" }.orEmpty()}")
    }

    private suspend fun api(type: String, action: String, extra: Map<String, String> = emptyMap()): JSONObject {
        if (action != "handshake") handshake()
        return apiRaw(type, action, extra, includeToken = true)
    }

    private suspend fun apiRaw(type: String, action: String, extra: Map<String, String>, includeToken: Boolean): JSONObject {
        val params = linkedMapOf(
            "type" to type,
            "action" to action,
            "JsHttpRequest" to "1-xml",
        ).apply { putAll(extra) }
        val text = http.awaitText(
            UrlTools.appendQuery(endpoint, params),
            headers(if (includeToken) token else ""),
            requestScope,
        )
        return runCatching { JSONObject(text) }.getOrElse { throw ProviderException("Portal returned invalid JSON", it) }
    }

    private fun parseCategories(root: JSONObject, type: ContentType): List<Category> = dataArray(root).objects().mapIndexed { index, item ->
        val id = item.string("id", "genre_id").ifBlank { index.toString() }
        val name = item.string("title", "name").ifBlank { "Uncategorized" }
        Category(providerId = profile.id, remoteId = id, name = name, type = type, sortOrder = index, locked = AdultClassifier.isAdult(name))
    }.toList()

    private fun parseChannels(root: JSONObject, categories: List<Category>): List<MediaEntry> {
        val categoryMap = categories.associateBy(Category::remoteId)
        return dataArray(root).objects().mapIndexed { index, item ->
            val id = item.string("id", "ch_id").ifBlank { index.toString() }
            val name = item.string("name").ifBlank { "Channel $id" }
            val categoryId = item.string("tv_genre_id", "genre_id")
            val command = item.string("cmd")
            MediaEntry(
                id = stableMediaId(profile.id, ContentType.LIVE, id),
                providerId = profile.id,
                remoteId = id,
                type = ContentType.LIVE,
                categoryRemoteId = categoryId,
                name = name,
                streamUrl = stripCommand(command).takeIf { isHttpCommand(command) }.orEmpty(),
                logoUrl = absoluteImage(item.string("logo")),
                epgChannelId = item.string("xmltv_id").ifBlank { id },
                channelNumber = item.intOrNull("number") ?: index + 1,
                hasCatchup = item.intOrNull("use_http_tmp_link") == 1 || item.intOrNull("allow_archive") == 1,
                catchupDays = item.intOrNull("mc_cmd") ?: 0,
                headers = playbackHeaders(),
                metadata = mapOf("stalker:cmd" to command, "stalker:type" to "itv") +
                    item.stalkerTechnicalMetadata(includeFileSize = false),
                locked = item.intOrNull("censored") == 1 || AdultClassifier.isAdult(name, categoryMap[categoryId]?.name.orEmpty()),
            )
        }.toList()
    }

    private suspend fun loadVod(categories: List<Category>): List<MediaEntry> {
        val categoryMap = categories.associateBy(Category::remoteId)
        val output = mutableListOf<MediaEntry>()
        val seenIds = mutableSetOf<String>()
        var page = 1
        while (page <= MAX_STALKER_VOD_PAGES) {
            val root = api("vod", "get_ordered_list", mapOf("p" to page.toString(), "sortby" to "added", "not_ended" to "0"))
            val array = dataArray(root)
            if (array.length() == 0) break
            var addedOnPage = false
            array.objects().forEachIndexed { index, item ->
                val id = item.string("id", "video_id")
                if (!seenIds.add(id)) return@forEachIndexed
                addedOnPage = true
                val name = item.string("name", "title").ifBlank { "Video $id" }
                val categoryId = item.string("category_id", "genre_id")
                val command = item.string("cmd")
                output += MediaEntry(
                    id = stableMediaId(profile.id, ContentType.MOVIE, id),
                    providerId = profile.id,
                    remoteId = id,
                    type = ContentType.MOVIE,
                    categoryRemoteId = categoryId,
                    name = name,
                    streamUrl = stripCommand(command).takeIf { isHttpCommand(command) }.orEmpty(),
                    logoUrl = absoluteImage(item.string("screenshot_uri", "cover")),
                    plot = item.string("description"),
                    cast = item.string("actors"),
                    director = item.string("director"),
                    genre = item.string("genres_str"),
                    year = item.string("year").toIntOrNull(),
                    rating = item.string("rating_imdb", "rating_kinopoisk").toDoubleOrNull(),
                    durationMs = item.string("time", "duration").toLongOrNull()?.times(60_000L),
                    addedAt = item.string("added").toLongOrNull()?.times(1_000L),
                    headers = playbackHeaders(),
                    metadata = mapOf("stalker:cmd" to command, "stalker:type" to "vod") +
                        item.stalkerTechnicalMetadata(includeFileSize = true),
                    locked = item.intOrNull("censored") == 1 || AdultClassifier.isAdult(name, categoryMap[categoryId]?.name.orEmpty()),
                )
            }
            if (!addedOnPage) break
            val total = root.optJSONObject("js")?.optInt("total_items", -1) ?: -1
            if (total > 0 && output.size >= total) break
            page++
        }
        return output
    }

    private fun JSONObject.stalkerTechnicalMetadata(includeFileSize: Boolean): Map<String, String> =
        declaredMediaTechnicalMetadata(
            width = intOrNull("video_width", "width"),
            height = intOrNull("video_height", "height"),
            resolution = string("video_resolution", "resolution"),
            quality = string("stream_quality", "quality", "video_resolution", "resolution"),
            fileSizeBytes = if (includeFileSize) {
                longOrNull("size_bytes", "file_size_bytes")
            } else {
                null
            },
            source = "STALKER_CATALOG",
        )

    private fun parseEpg(root: JSONObject): List<Program> {
        val output = mutableListOf<Program>()
        val js = root.opt("js")
        val channelObjects = when (js) {
            is JSONArray -> js.objects().toList()
            is JSONObject -> js.keys().asSequence().mapNotNull { js.optJSONObject(it) }.toList()
            else -> emptyList()
        }
        channelObjects.forEach { channel ->
            val channelId = channel.string("ch_id", "id")
            val events = channel.optJSONArray("epg") ?: channel.optJSONArray("data") ?: JSONArray()
            events.objects().forEach { event ->
                val start = event.string("start_timestamp", "start").toLongOrNull()?.times(1_000L) ?: return@forEach
                val end = event.string("stop_timestamp", "end").toLongOrNull()?.times(1_000L) ?: return@forEach
                val title = event.string("name", "title").ifBlank { return@forEach }
                output += Program(
                    id = "${profile.id}:${UUID.nameUUIDFromBytes("$channelId|$start|$title".toByteArray())}",
                    providerId = profile.id,
                    channelId = channelId,
                    title = title,
                    description = event.string("descr", "description"),
                    startAt = start,
                    endAt = end,
                    category = event.string("category"),
                )
            }
        }
        return output
    }

    private fun dataArray(root: JSONObject): JSONArray {
        val js = root.opt("js")
        return when (js) {
            is JSONArray -> js
            is JSONObject -> js.optJSONArray("data") ?: js.optJSONArray("items") ?: JSONArray()
            else -> root.optJSONArray("data") ?: JSONArray()
        }
    }

    private fun headers(bearer: String, includeGeneratedAuthorization: Boolean = true): Map<String, String> = buildMap {
        put("User-Agent", profile.userAgent.ifBlank { "Mozilla/5.0 (QtEmbedded; U; Linux; C) MAG200 stbapp" })
        put("X-User-Agent", "Model: MAG254; Link: Ethernet")
        put("Cookie", "mac=${profile.macAddress.uppercase()}; stb_lang=en; timezone=UTC")
        put("Referer", "$base/c/")
        put("Accept", "*/*")
        if (includeGeneratedAuthorization && bearer.isNotBlank()) put("Authorization", "Bearer $bearer")
        putAll(secrets.customHeaders)
    }

    private fun playbackHeaders(): Map<String, String> = headers(token, includeGeneratedAuthorization = false)
    private fun stripCommand(value: String): String = value.trim().removePrefix("ffmpeg ").removePrefix("auto ").trim()
    private fun isHttpCommand(value: String): Boolean = stripCommand(value).startsWith("http", true)
    private fun absoluteImage(value: String): String = UrlTools.normalizeArtworkUrl("$base/", value)

    private fun normalizePortal(raw: String): String {
        var value = UrlTools.normalizeServerUrl(raw).trimEnd('/')
        value = value.removeSuffix("/c").removeSuffix("/portal.php").removeSuffix("/server/load.php")
        return value.trimEnd('/')
    }
}

private const val MAX_STALKER_VOD_PAGES = 500
