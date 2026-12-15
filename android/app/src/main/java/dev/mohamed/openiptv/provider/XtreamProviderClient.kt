package dev.mohamed.openiptv.provider

import android.util.JsonReader
import android.util.JsonToken
import dev.mohamed.openiptv.core.AdultClassifier
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.core.XmlTvParser
import dev.mohamed.openiptv.core.doubleOrNull
import dev.mohamed.openiptv.core.intOrNull
import dev.mohamed.openiptv.core.jsonArray
import dev.mohamed.openiptv.core.longOrNull
import dev.mohamed.openiptv.core.objects
import dev.mohamed.openiptv.core.string
import dev.mohamed.openiptv.domain.CatalogBundle
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaTechnicalScope
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderValidation
import dev.mohamed.openiptv.domain.SEARCH_CATEGORY_NAMES_METADATA
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import dev.mohamed.openiptv.domain.knownConnectionLimit
import dev.mohamed.openiptv.domain.stableMediaId
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.ProviderRequestScope
import java.io.BufferedInputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import kotlin.math.ceil
import org.json.JSONArray
import org.json.JSONObject

class XtreamProviderClient(
    private val profile: ProviderProfile,
    private val secrets: ProviderSecrets,
    private val http: HttpClient,
    private val epgOffsetMinutes: Int,
    private val requestScope: ProviderRequestScope? = null,
) : StreamingProviderClient {
    private val base = normalizeBase(profile.serverUrl.ifBlank { profile.playlistUrl })

    override suspend fun validate(): ProviderValidation = runCatching {
        require(base.isNotBlank()) { "Server URL is required" }
        require(secrets.username.isNotBlank() && secrets.password.isNotBlank()) { "Username and password are required" }
        val root = JSONObject(http.awaitText(apiUrl(), defaultHeaders(), requestScope))
        val user = root.optJSONObject("user_info") ?: error("Invalid Xtream response")
        val authenticated = user.optInt("auth", if (user.optString("auth") == "1") 1 else 0) == 1
        require(authenticated) { user.string("message").ifBlank { "Subscription authentication failed" } }
        val status = user.string("status").ifBlank { "Active" }
        val expiry = user.longOrNull("exp_date")?.let { Date(it * 1_000L) }
        val summary = buildList {
            add(status)
            expiry?.let { add("expires ${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(it)}") }
            user.intOrNull("active_cons")?.let { active ->
                user.intOrNull("max_connections")?.let { max -> add("$active/$max connections") }
            }
        }.joinToString(" · ")
        ProviderValidation(
            true,
            "Xtream account connected",
            summary,
            maxConnections = user.intOrNull("max_connections").knownConnectionLimit(),
        )
    }.getOrElse {
        if (it is kotlinx.coroutines.CancellationException) throw it
        ProviderValidation(false, it.message ?: "Xtream validation failed")
    }

    override suspend fun connectionLimit(): Int? =
        JSONObject(http.awaitText(apiUrl(), defaultHeaders(), requestScope))
            .optJSONObject("user_info")
            ?.intOrNull("max_connections")
            .knownConnectionLimit()

    override suspend fun fetchCatalog(progress: (String, Int, Int) -> Unit): CatalogBundle {
        val accountRoot = runCatching { JSONObject(apiText()) }.getOrNull()
        val timezone = accountRoot?.optJSONObject("server_info")?.string("timezone").orEmpty()
        progress("Loading categories", 0, 4)
        val liveCategories = categories("get_live_categories", ContentType.LIVE)
        val movieCategories = categories("get_vod_categories", ContentType.MOVIE)
        val seriesCategories = categories("get_series_categories", ContentType.SERIES)
        progress("Loading live channels", 1, 4)
        val live = liveStreams(liveCategories, timezone)
        progress("Loading movies", 2, 4)
        val movies = vodStreams(movieCategories)
        progress("Loading series", 3, 4)
        val series = seriesStreams(seriesCategories)
        ensureNonEmptyCatalog(live.size, movies.size, series.size)
        var epgProgramsAuthoritative = true
        val programs = try {
            fetchXmlTv()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            epgProgramsAuthoritative = false
            emptyList()
        }
        progress("Completed", 4, 4)
        return CatalogBundle(
            liveCategories + movieCategories + seriesCategories,
            live + movies + series,
            programs,
            epgProgramsAuthoritative = epgProgramsAuthoritative,
        )
    }

    override suspend fun syncCatalog(
        replaceCatalog: (writeCatalog: CatalogWriter) -> Unit,
        replacePrograms: (writeProgram: ((Program) -> Unit) -> Unit) -> Unit,
        progress: (phase: String, current: Int, total: Int) -> Unit,
    ) {
        val accountRoot = runCatching { JSONObject(apiText()) }.getOrNull()
        val timezone = accountRoot?.optJSONObject("server_info")?.string("timezone").orEmpty()
        progress("Loading categories", 0, 5)
        val liveCategories = categories("get_live_categories", ContentType.LIVE)
        val movieCategories = categories("get_vod_categories", ContentType.MOVIE)
        val seriesCategories = categories("get_series_categories", ContentType.SERIES)
        val allCategories = liveCategories + movieCategories + seriesCategories

        replaceCatalog { insertCategory, insertMedia ->
            allCategories.forEach(insertCategory)
            progress("Loading live channels", 1, 5)
            val liveCount = streamLiveStreams(liveCategories, timezone, insertMedia)
            progress("Loading movies", 2, 5)
            val movieCount = streamVodStreams(movieCategories, insertMedia)
            progress("Loading series", 3, 5)
            val seriesCount = streamSeriesStreams(seriesCategories, insertMedia)
            progress("Loaded $liveCount live, $movieCount movies, $seriesCount series", 4, 5)
            ensureNonEmptyCatalog(liveCount, movieCount, seriesCount)
        }

        try {
            progress("Loading guide", 4, 5)
            replacePrograms { insertProgram ->
                try {
                    fetchXmlTv { program ->
                        try {
                            insertProgram(program)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            throw XtreamGuideSinkException(error)
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    error.xtreamCauseOfType<kotlinx.coroutines.CancellationException>()?.let { throw it }
                    error.xtreamCauseOfType<XtreamGuideSinkException>()?.let { throw it.original }
                    throw XtreamGuideLoadException(error)
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: XtreamGuideLoadException) {
            val failure = error.cause ?: error
            progress("Guide skipped: ${failure.message ?: failure.javaClass.simpleName}", 4, 5)
        }
        progress("Completed", 5, 5)
    }

    override fun supportsProgramArchivePlayback(entry: MediaEntry, program: Program): Boolean =
        entry.isLive && entry.hasCatchup

    override suspend fun resolvePlayback(entry: MediaEntry, program: Program?): PlaybackSpec {
        if (program != null && !supportsProgramArchivePlayback(entry, program)) programArchiveUnavailable()
        val direct = entry.metadata["xtream:direct_source"].orEmpty()
        val uri = when {
            program != null -> catchupUrl(entry, program)
            direct.isNotBlank() -> direct
            entry.streamUrl.isNotBlank() -> entry.streamUrl
            entry.type == ContentType.LIVE -> "$base/live/${path(secrets.username)}/${path(secrets.password)}/${path(entry.remoteId)}.ts"
            entry.type == ContentType.MOVIE -> "$base/movie/${path(secrets.username)}/${path(secrets.password)}/${path(entry.remoteId)}.${entry.containerExtension.ifBlank { "mp4" }}"
            entry.type == ContentType.EPISODE -> "$base/series/${path(secrets.username)}/${path(secrets.password)}/${path(entry.remoteId)}.${entry.containerExtension.ifBlank { "mp4" }}"
            else -> error("Series must be opened through an episode")
        }
        return PlaybackSpec(
            mediaId = entry.id,
            title = entry.name,
            subtitle = program?.title.orEmpty(),
            uri = uri,
            artworkUri = entry.logoUrl,
            mimeType = UrlTools.playbackMimeType(uri, entry.containerExtension),
            headers = defaultHeaders(),
            isLive = program == null && entry.isLive,
            startOverAvailable = program == null && entry.isLive && entry.hasCatchup,
            startPositionMs = entry.resumePositionMs,
        )
    }

    override suspend fun seriesDetails(entry: MediaEntry): SeriesDetails {
        val root = JSONObject(
            http.awaitText(
                apiUrl("get_series_info", mapOf("series_id" to entry.remoteId)),
                defaultHeaders(),
                requestScope,
            ),
        )
        val episodesRoot = root.optJSONObject("episodes") ?: JSONObject()
        val seasons = linkedMapOf<Int, List<Episode>>()
        episodesRoot.keys().forEach { seasonKey ->
            val season = seasonKey.toIntOrNull() ?: 0
            val array = episodesRoot.optJSONArray(seasonKey) ?: JSONArray()
            seasons[season] = array.objects().mapIndexed { index, item ->
                val id = item.string("id", "episode_id")
                val extension = item.string("container_extension").ifBlank { "mp4" }
                val info = item.optJSONObject("info") ?: JSONObject()
                Episode(
                    id = "${entry.providerId}:episode:$id",
                    providerId = entry.providerId,
                    seriesRemoteId = entry.remoteId,
                    seasonNumber = item.intOrNull("season") ?: season,
                    episodeNumber = item.intOrNull("episode_num", "episode") ?: index + 1,
                    name = item.string("title").ifBlank { "Episode ${index + 1}" },
                    streamUrl = "",
                    containerExtension = extension,
                    plot = info.string("plot", "description"),
                    imageUrl = artworkUrl(info.string("movie_image", "cover_big", "cover", "image", "thumbnail", "thumb", "poster"), tmdbPath = true),
                    durationMs = parseDuration(info.string("duration"), info.longOrNull("duration_secs") ?: 0),
                    rating = info.doubleOrNull("rating"),
                    headers = defaultHeaders(),
                    metadata = item.xtreamEpisodeTechnicalMetadata(info),
                )
            }.toList()
        }
        return SeriesDetails(entry, seasons.toSortedMap())
    }

    private fun categories(action: String, type: ContentType): List<Category> = jsonArray(apiText(action)).objects().mapIndexed { index, item ->
        val id = item.string("category_id", "id").ifBlank { index.toString() }
        val name = item.string("category_name", "name").ifBlank { "Uncategorized" }
        Category(providerId = profile.id, remoteId = id, name = name, type = type, sortOrder = index, locked = AdultClassifier.isAdult(name))
    }.toList()

    private fun liveStreams(categories: List<Category>, timezone: String): List<MediaEntry> {
        val result = mutableListOf<MediaEntry>()
        streamLiveStreams(categories, timezone) { result += it }
        return result
    }

    private fun vodStreams(categories: List<Category>): List<MediaEntry> {
        val result = mutableListOf<MediaEntry>()
        streamVodStreams(categories) { result += it }
        return result
    }

    private fun seriesStreams(categories: List<Category>): List<MediaEntry> {
        val result = mutableListOf<MediaEntry>()
        streamSeriesStreams(categories) { result += it }
        return result
    }

    private fun ensureNonEmptyCatalog(liveCount: Int, movieCount: Int, seriesCount: Int) {
        if (liveCount + movieCount + seriesCount == 0) {
            throw ProviderException("Xtream provider returned no live channels, movies, or series")
        }
    }

    private fun fetchXmlTv(): List<Program> {
        val result = mutableListOf<Program>()
        fetchXmlTv { result += it }
        return result
    }

    private fun fetchXmlTv(onProgram: (Program) -> Unit): Int {
        val url = UrlTools.appendQuery("$base/xmltv.php", mapOf("username" to secrets.username, "password" to secrets.password))
        return http.response(url, defaultHeaders(), requestScope = requestScope).use { response ->
            val raw = BufferedInputStream(response.body?.byteStream() ?: error("Empty guide response"))
            raw.mark(2)
            val first = raw.read(); val second = raw.read(); raw.reset()
            val input = if (first == 0x1f && second == 0x8b) GZIPInputStream(raw) else raw
            XmlTvParser(profile.id, epgOffsetMinutes).parse(input, onProgram = onProgram)
        }
    }

    private fun streamLiveStreams(categories: List<Category>, timezone: String, onEntry: (MediaEntry) -> Unit): Int {
        val known = categories.associateBy(Category::remoteId)
        var count = 0
        streamObjects("get_live_streams") { item, index ->
            val id = item.text("stream_id", "id")
            val name = item.text("name").ifBlank { "Channel $id" }
            val categoryIds = item.texts("category_id")
            val categoryId = categoryIds.firstOrNull().orEmpty()
            val categoryNames = categoryIds.categoryNames(known)
            val extension = item.text("container_extension").ifBlank { "ts" }
            val direct = item.text("direct_source")
            onEntry(MediaEntry(
                id = stableMediaId(profile.id, ContentType.LIVE, id),
                providerId = profile.id,
                remoteId = id,
                type = ContentType.LIVE,
                categoryRemoteId = categoryId,
                name = name,
                streamUrl = direct,
                logoUrl = artworkUrl(item.text("stream_icon", "logo")),
                addedAt = epochMillis(item.text("added")),
                containerExtension = extension,
                epgChannelId = item.text("epg_channel_id", "tvg_id").ifBlank { name },
                channelNumber = item.intValue("num") ?: index + 1,
                hasCatchup = item.intValue("tv_archive") == 1,
                catchupDays = item.intValue("tv_archive_duration") ?: 0,
                headers = defaultHeaders(),
                metadata = xtreamMetadata("xtream:direct_source" to direct, "xtream:timezone" to timezone, SEARCH_CATEGORY_NAMES_METADATA to categoryNames) +
                    item.xtreamTechnicalMetadata(includeFileSize = false),
                locked = item.intValue("is_adult") == 1 || AdultClassifier.isAdult(name, categoryNames),
            ))
            count++
        }
        return count
    }

    private fun streamVodStreams(categories: List<Category>, onEntry: (MediaEntry) -> Unit): Int {
        val known = categories.associateBy(Category::remoteId)
        var count = 0
        streamObjects("get_vod_streams") { item, _ ->
            val id = item.text("stream_id", "id")
            val name = item.text("name").ifBlank { "Movie $id" }
            val categoryIds = item.texts("category_id")
            val categoryId = categoryIds.firstOrNull().orEmpty()
            val categoryNames = categoryIds.categoryNames(known)
            val extension = item.text("container_extension").ifBlank { "mp4" }
            val direct = item.text("direct_source")
            onEntry(MediaEntry(
                id = stableMediaId(profile.id, ContentType.MOVIE, id),
                providerId = profile.id,
                remoteId = id,
                type = ContentType.MOVIE,
                categoryRemoteId = categoryId,
                name = name,
                streamUrl = direct,
                logoUrl = artworkUrl(item.text("stream_icon", "movie_image", "cover_big", "cover", "poster", "image"), tmdbPath = true),
                backdropUrl = artworkUrl(item.text("backdrop_path", "backdrop", "background", "fanart"), tmdbPath = true),
                plot = item.text("plot"),
                cast = item.text("cast"),
                director = item.text("director"),
                genre = item.text("genre"),
                releaseDate = item.text("release_date"),
                year = item.intValue("year"),
                rating = item.doubleValue("rating", "rating_5based"),
                durationMs = parseDuration(item.text("duration"), item.longValue("duration_secs") ?: 0),
                addedAt = epochMillis(item.text("added")),
                containerExtension = extension,
                headers = defaultHeaders(),
                metadata = xtreamMetadata("xtream:direct_source" to direct, SEARCH_CATEGORY_NAMES_METADATA to categoryNames) +
                    item.xtreamTechnicalMetadata(includeFileSize = true),
                locked = item.intValue("is_adult") == 1 || AdultClassifier.isAdult(name, categoryNames),
            ))
            count++
        }
        return count
    }

    private fun streamSeriesStreams(categories: List<Category>, onEntry: (MediaEntry) -> Unit): Int {
        val known = categories.associateBy(Category::remoteId)
        var count = 0
        streamObjects("get_series") { item, _ ->
            val id = item.text("series_id", "id")
            val name = item.text("name", "title").ifBlank { "Series $id" }
            val categoryIds = item.texts("category_id")
            val categoryId = categoryIds.firstOrNull().orEmpty()
            val categoryNames = categoryIds.categoryNames(known)
            onEntry(MediaEntry(
                id = stableMediaId(profile.id, ContentType.SERIES, id),
                providerId = profile.id,
                remoteId = id,
                type = ContentType.SERIES,
                categoryRemoteId = categoryId,
                name = name,
                logoUrl = artworkUrl(item.text("cover", "stream_icon", "cover_big", "poster", "image"), tmdbPath = true),
                backdropUrl = artworkUrl(item.text("backdrop_path", "backdrop", "background", "fanart"), tmdbPath = true),
                plot = item.text("plot"),
                cast = item.text("cast"),
                director = item.text("director"),
                genre = item.text("genre"),
                releaseDate = item.text("releaseDate", "release_date"),
                year = item.text("releaseDate", "release_date").take(4).toIntOrNull(),
                rating = item.doubleValue("rating", "rating_5based"),
                addedAt = epochMillis(item.text("last_modified", "added")),
                headers = defaultHeaders(),
                metadata = xtreamMetadata(SEARCH_CATEGORY_NAMES_METADATA to categoryNames) +
                    item.xtreamTechnicalMetadata(
                        includeFileSize = false,
                        scope = MediaTechnicalScope.EPISODE_AGGREGATE,
                    ),
                locked = AdultClassifier.isAdult(name, categoryNames),
            ))
            count++
        }
        return count
    }

    private fun streamObjects(action: String, onObject: (Map<String, Any?>, Int) -> Unit): Int =
        http.response(apiUrl(action), defaultHeaders(), requestScope = requestScope).use { response ->
            val input = response.body?.byteStream() ?: error("Empty response")
            JsonReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                reader.isLenient = true
                when (reader.peek()) {
                    JsonToken.BEGIN_ARRAY -> readArrayObjects(reader, onObject)
                    JsonToken.BEGIN_OBJECT -> {
                        var count = 0
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "data", "items" -> count += readArrayObjects(reader) { item, index -> onObject(item, count + index) }
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                        count
                    }
                    JsonToken.BOOLEAN -> {
                        reader.nextBoolean()
                        0
                    }
                    JsonToken.NULL -> {
                        reader.nextNull()
                        0
                    }
                    else -> {
                        reader.skipValue()
                        0
                    }
                }
            }
        }

    private fun readArrayObjects(reader: JsonReader, onObject: (Map<String, Any?>, Int) -> Unit): Int {
        var count = 0
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                onObject(readObject(reader), count)
            } else {
                reader.skipValue()
            }
            count++
        }
        reader.endArray()
        return count
    }

    private fun readObject(reader: JsonReader): Map<String, Any?> = buildMap {
        reader.beginObject()
        while (reader.hasNext()) {
            put(reader.nextName(), readValue(reader))
        }
        reader.endObject()
    }

    private fun readValue(reader: JsonReader): Any? = when (reader.peek()) {
        JsonToken.STRING, JsonToken.NUMBER -> reader.nextString()
        JsonToken.BOOLEAN -> reader.nextBoolean()
        JsonToken.NULL -> {
            reader.nextNull()
            null
        }
        JsonToken.BEGIN_ARRAY -> readArray(reader)
        else -> {
            reader.skipValue()
            null
        }
    }

    private fun readArray(reader: JsonReader): List<String> = buildList {
        reader.beginArray()
        while (reader.hasNext()) {
            when (reader.peek()) {
                JsonToken.STRING, JsonToken.NUMBER -> add(reader.nextString())
                JsonToken.BOOLEAN -> add(reader.nextBoolean().toString())
                JsonToken.NULL -> reader.nextNull()
                else -> reader.skipValue()
            }
        }
        reader.endArray()
    }

    private fun catchupUrl(entry: MediaEntry, program: Program): String {
        val timezone = TimeZone.getTimeZone(entry.metadata["xtream:timezone"].orEmpty().ifBlank { "UTC" })
        val start = SimpleDateFormat("yyyy-MM-dd:HH-mm", Locale.US).apply { timeZone = timezone }.format(Date(program.startAt))
        val minutes = ceil((program.endAt - program.startAt).coerceAtLeast(60_000L) / 60_000.0).toInt()
        return "$base/timeshift/${path(secrets.username)}/${path(secrets.password)}/$minutes/$start/${path(entry.remoteId)}.ts"
    }

    private fun apiText(action: String? = null, extra: Map<String, String> = emptyMap()): String {
        return http.text(apiUrl(action, extra), defaultHeaders(), requestScope)
    }

    private fun apiUrl(action: String? = null, extra: Map<String, String> = emptyMap()): String {
        val params = linkedMapOf("username" to secrets.username, "password" to secrets.password)
        action?.let { params["action"] = it }
        params.putAll(extra)
        return UrlTools.appendQuery("$base/player_api.php", params)
    }

    private fun Map<String, Any?>.text(vararg keys: String): String {
        for (key in keys) {
            val value = this[key] ?: continue
            val text = when (value) {
                is List<*> -> value.firstNotNullOfOrNull { it?.toString()?.takeUnless(String::isBlank) }.orEmpty()
                else -> value.toString()
            }.takeUnless { it == "null" }
            if (!text.isNullOrBlank()) return text
        }
        return ""
    }

    private fun Map<String, Any?>.texts(vararg keys: String): List<String> {
        for (key in keys) {
            val value = this[key] ?: continue
            val values = when (value) {
                is List<*> -> value.mapNotNull { it?.toString()?.takeUnless(String::isBlank) }
                else -> listOf(value.toString())
            }.filter { it != "null" && it.isNotBlank() }
            if (values.isNotEmpty()) return values
        }
        return emptyList()
    }

    private fun List<String>.categoryNames(known: Map<String, Category>): String =
        distinct().mapNotNull { id -> known[id]?.name }.distinct().joinToString(" ")

    private fun xtreamMetadata(vararg pairs: Pair<String, String>): Map<String, String> =
        pairs.mapNotNull { (key, value) -> value.takeIf(String::isNotBlank)?.let { key to it } }.toMap()

    private fun Map<String, Any?>.xtreamTechnicalMetadata(
        includeFileSize: Boolean,
        scope: MediaTechnicalScope = MediaTechnicalScope.MEDIA,
    ): Map<String, String> =
        declaredMediaTechnicalMetadata(
            width = intValue("video_width", "width"),
            height = intValue("video_height", "height"),
            resolution = text("video_resolution", "resolution"),
            quality = text("stream_quality", "quality", "video_resolution", "resolution"),
            frameRateFPS = text(
                "frame_rate_fps",
                "video_frame_rate",
                "video_fps",
                "fps",
                "avg_frame_rate",
                "r_frame_rate",
            ).toXtreamFrameRateOrNull(),
            fileSizeBytes = if (includeFileSize) {
                text("size_bytes", "file_size_bytes").toLongOrNull()
            } else {
                null
            },
            source = "XTREAM_LISTING",
            scope = scope,
        )

    private fun JSONObject.xtreamEpisodeTechnicalMetadata(info: JSONObject): Map<String, String> {
        val video = info.optJSONObject("video") ?: optJSONObject("video")
        return declaredMediaTechnicalMetadata(
            width = video?.intOrNull("width") ?: info.intOrNull("video_width", "width")
                ?: intOrNull("video_width", "width"),
            height = video?.intOrNull("height") ?: info.intOrNull("video_height", "height")
                ?: intOrNull("video_height", "height"),
            resolution = info.string("video_resolution", "resolution")
                .ifBlank { string("video_resolution", "resolution") },
            quality = info.string("stream_quality", "quality", "video_resolution", "resolution")
                .ifBlank { string("stream_quality", "quality", "video_resolution", "resolution") },
            frameRateFPS = video?.xtreamFrameRateOrNull()
                ?: info.xtreamFrameRateOrNull()
                ?: xtreamFrameRateOrNull(),
            fileSizeBytes = info.longOrNull("size_bytes", "file_size_bytes")
                ?: longOrNull("size_bytes", "file_size_bytes"),
            source = "XTREAM_SERIES_INFO",
            scope = MediaTechnicalScope.EPISODE,
        )
    }

    private fun Map<String, Any?>.intValue(vararg keys: String): Int? =
        text(*keys).toIntOrNull() ?: text(*keys).toDoubleOrNull()?.toInt()

    private fun Map<String, Any?>.longValue(vararg keys: String): Long? =
        text(*keys).toLongOrNull() ?: text(*keys).toDoubleOrNull()?.toLong()

    private fun Map<String, Any?>.doubleValue(vararg keys: String): Double? =
        text(*keys).toDoubleOrNull()

    private fun defaultHeaders(): Map<String, String> = mapOf("User-Agent" to profile.userAgent.ifBlank { ProviderProfile.DEFAULT_USER_AGENT }) + secrets.customHeaders
    private fun normalizeBase(url: String): String = UrlTools.normalizeServerUrl(url).substringBefore("/player_api.php").substringBefore("/get.php").trimEnd('/')
    private fun path(value: String): String = UrlTools.encode(value).replace("+", "%20")
    private fun epochMillis(value: String): Long? = value.toLongOrNull()?.takeIf { it > 0 }?.times(1_000L)
    private fun artworkUrl(value: String, tmdbPath: Boolean = false): String = UrlTools.normalizeArtworkUrl("$base/", value, tmdbPath)

    private fun parseDuration(formatted: String, seconds: Long): Long? {
        if (seconds > 0) return seconds * 1_000L
        val parts = formatted.split(':').mapNotNull(String::toLongOrNull)
        return when (parts.size) {
            3 -> (parts[0] * 3_600 + parts[1] * 60 + parts[2]) * 1_000L
            2 -> (parts[0] * 60 + parts[1]) * 1_000L
            1 -> parts[0].takeIf { it > 0 }?.times(1_000L)
            else -> null
        }
    }
}

private class XtreamGuideLoadException(cause: Exception) : RuntimeException(cause)

private class XtreamGuideSinkException(val original: Exception) : RuntimeException(original)

private fun JSONObject.xtreamFrameRateOrNull(): Double? = string(
    "frame_rate_fps",
    "video_frame_rate",
    "video_fps",
    "fps",
    "avg_frame_rate",
    "r_frame_rate",
).toXtreamFrameRateOrNull()

private fun String.toXtreamFrameRateOrNull(): Double? {
    val value = trim()
    if (value.isEmpty()) return null
    value.toDoubleOrNull()?.let { return it }
    val parts = value.split('/')
    if (parts.size != 2) return null
    val numerator = parts[0].toDoubleOrNull() ?: return null
    val denominator = parts[1].toDoubleOrNull()?.takeUnless { it == 0.0 } ?: return null
    return numerator / denominator
}

private inline fun <reified T : Throwable> Throwable.xtreamCauseOfType(): T? {
    var current: Throwable? = this
    while (current != null) {
        if (current is T) return current
        current = current.cause
    }
    return null
}
