package dev.mohamed.openiptv.provider

import dev.mohamed.openiptv.core.AdultClassifier
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.core.doubleOrNull
import dev.mohamed.openiptv.core.intOrNull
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
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import dev.mohamed.openiptv.domain.stableMediaId
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.ProviderRequestScope
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

class JellyfinProviderClient(
    private val profile: ProviderProfile,
    private val initialSecrets: ProviderSecrets,
    private val http: HttpClient,
    private val epgOffsetMinutes: Int,
    private val requestScope: ProviderRequestScope? = null,
) : StreamingProviderClient {
    private val base = UrlTools.normalizeServerUrl(profile.serverUrl).trimEnd('/')
    private var secrets = initialSecrets

    override val preferIncomingWatchState: Boolean = true

    override suspend fun validate(): ProviderValidation = runCatching {
        authenticateIfNeeded()
        val user = JSONObject(http.awaitText("$base/Users/Me", headers(), requestScope))
        ProviderValidation(true, "Jellyfin account connected", user.string("Name").ifBlank { secrets.userId })
    }.getOrElse {
        if (it is CancellationException) throw it
        ProviderValidation(false, it.message ?: "Jellyfin validation failed")
    }

    override suspend fun fetchCatalog(progress: (String, Int, Int) -> Unit): CatalogBundle {
        authenticateIfNeeded()
        progress("Loading live channels", 0, 4)
        val live = fetchLiveChannels()
        progress("Loading movies and series", 1, 4)
        val library = fetchLibrary()
        val media = live + library
        val categories = media.groupBy { it.type to it.categoryRemoteId }.entries.mapIndexed { index, (key, items) ->
            Category(
                providerId = profile.id,
                remoteId = key.second,
                name = items.firstOrNull()?.metadata?.get(JELLYFIN_CATEGORY).orEmpty().ifBlank { defaultCategory(key.first) },
                type = key.first,
                sortOrder = index,
                locked = items.any(MediaEntry::locked),
            )
        }
        progress("Loading guide", 2, 4)
        var epgProgramsAuthoritative = true
        val programs = try {
            fetchPrograms()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            epgProgramsAuthoritative = false
            emptyList()
        }
        progress("Completed", 4, 4)
        return CatalogBundle(
            categories,
            media,
            programs,
            epgProgramsAuthoritative = epgProgramsAuthoritative,
        )
    }

    override suspend fun syncCatalog(
        replaceCatalog: (writeCatalog: CatalogWriter) -> Unit,
        replacePrograms: (writeProgram: ((Program) -> Unit) -> Unit) -> Unit,
        progress: (phase: String, current: Int, total: Int) -> Unit,
    ) {
        val syncContext = currentCoroutineContext()
        fun ensureSyncActive() {
            syncContext.ensureActive()
            ensureRequestActive()
        }
        ensureSyncActive()
        try {
            authenticateIfNeeded()
        } catch (error: Exception) {
            ensureSyncActive()
            throw error
        }
        ensureSyncActive()
        var mediaCount = 0
        replaceCatalog { insertCategory, insertMedia ->
            val categories = linkedMapOf<Pair<ContentType, String>, Category>()
            fun stage(entry: MediaEntry) {
                val key = entry.type to entry.categoryRemoteId
                val existing = categories[key]
                when {
                    existing == null -> {
                        val category = Category(
                            providerId = profile.id,
                            remoteId = entry.categoryRemoteId,
                            name = entry.metadata[JELLYFIN_CATEGORY].orEmpty().ifBlank { defaultCategory(entry.type) },
                            type = entry.type,
                            sortOrder = categories.size,
                            locked = entry.locked,
                        )
                        categories[key] = category
                        insertCategory(category)
                    }

                    entry.locked && !existing.locked -> {
                        val lockedCategory = existing.copy(locked = true)
                        categories[key] = lockedCategory
                        insertCategory(lockedCategory)
                    }
                }
                insertMedia(entry)
                mediaCount++
            }

            progress("Loading live channels", 0, 4)
            forEachLiveChannel(::stage, ::ensureSyncActive)
            progress("Loading movies and series", 1, 4)
            forEachLibraryItem(::stage, ::ensureSyncActive)
            require(mediaCount > 0) { "Jellyfin returned no playable channels, movies, or series" }
        }
        ensureSyncActive()

        try {
            progress("Loading guide", 2, 4)
            replacePrograms { insert -> forEachProgram(insert, ::ensureSyncActive) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: JellyfinGuideSinkException) {
            throw error.original
        } catch (error: JellyfinGuideLoadException) {
            ensureSyncActive()
            val failure = error.cause ?: error
            progress("Guide skipped: ${failure.message ?: failure.javaClass.simpleName}", 2, 4)
        }
        ensureSyncActive()
        progress("Completed", 4, 4)
    }

    override suspend fun resolvePlayback(entry: MediaEntry, program: Program?): PlaybackSpec {
        if (program != null) programArchiveUnavailable()
        authenticateIfNeeded()
        val uri = UrlTools.appendQuery(
            "$base/Videos/${UrlTools.encode(entry.remoteId)}/stream",
            mapOf("Static" to "true", "api_key" to secrets.accessToken),
        )
        return PlaybackSpec(
            mediaId = entry.id,
            title = entry.name,
            subtitle = "",
            uri = uri,
            artworkUri = entry.logoUrl,
            headers = headers(),
            isLive = entry.isLive,
            startPositionMs = entry.resumePositionMs,
        )
    }

    override suspend fun seriesDetails(entry: MediaEntry): SeriesDetails {
        authenticateIfNeeded()
        val url = UrlTools.appendQuery(
            "$base/Shows/${UrlTools.encode(entry.remoteId)}/Episodes",
            mapOf("UserId" to secrets.userId, "Fields" to "Overview,PrimaryImageAspectRatio,MediaSources,RunTimeTicks"),
        )
        val items = JSONObject(http.awaitText(url, headers(), requestScope)).optJSONArray("Items") ?: JSONArray()
        val episodes = items.objects().map { item ->
            val id = item.string("Id")
            val season = item.intOrNull("ParentIndexNumber") ?: 0
            val episode = item.intOrNull("IndexNumber") ?: 0
            Episode(
                id = "${profile.id}:episode:$id",
                providerId = profile.id,
                seriesRemoteId = entry.remoteId,
                seasonNumber = season,
                episodeNumber = episode,
                name = item.string("Name").ifBlank { "Episode $episode" },
                streamUrl = "",
                plot = item.string("Overview"),
                imageUrl = imageUrl(id, "Primary"),
                durationMs = item.optLong("RunTimeTicks").takeIf { it > 0 }?.div(10_000L),
                headers = headers(),
                metadata = item.jellyfinTechnicalMetadata(MediaTechnicalScope.EPISODE),
            )
        }.toList()
        return SeriesDetails(entry, episodes.groupBy(Episode::seasonNumber).toSortedMap())
    }

    private fun fetchLiveChannels(): List<MediaEntry> = buildList {
        forEachLiveChannel(::add)
    }

    private fun fetchLibrary(): List<MediaEntry> = buildList {
        forEachLibraryItem(::add)
    }

    private fun fetchPrograms(): List<Program> = buildList {
        forEachProgram(::add)
    }

    private fun forEachLiveChannel(
        onEntry: (MediaEntry) -> Unit,
        ensureActive: () -> Unit = ::ensureRequestActive,
    ): Int = forEachItemPage(
        path = "/LiveTv/Channels",
        parameters = mapOf(
            "UserId" to secrets.userId,
            "Fields" to "Overview,Genres,MediaSources",
        ),
        ensureActive = ensureActive,
    ) { item, index -> onEntry(item.toLiveChannel(index)) }

    private fun forEachLibraryItem(
        onEntry: (MediaEntry) -> Unit,
        ensureActive: () -> Unit = ::ensureRequestActive,
    ): Int = forEachItemPage(
        path = "/Users/${UrlTools.encode(secrets.userId)}/Items",
        parameters = mapOf(
            "Recursive" to "true",
            "IncludeItemTypes" to "Movie,Series",
            "Fields" to "Overview,Genres,People,Studios,DateCreated,PremiereDate,ProductionYear,CommunityRating,RunTimeTicks,BackdropImageTags,UserData,MediaSources",
            "EnableImages" to "true",
        ),
        ensureActive = ensureActive,
    ) { item, _ -> onEntry(item.toLibraryEntry()) }

    private fun forEachProgram(
        onProgram: (Program) -> Unit,
        ensureActive: () -> Unit = ::ensureRequestActive,
    ): Int {
        val now = System.currentTimeMillis()
        var programCount = 0
        try {
            forEachItemPage(
                path = "/LiveTv/Programs",
                parameters = mapOf(
                    "UserId" to secrets.userId,
                    "MinStartDate" to formatDate(now - 2 * 3_600_000L),
                    "MaxStartDate" to formatDate(now + 48 * 3_600_000L),
                ),
                ensureActive = ensureActive,
            ) { item, _ ->
                item.toProgram()?.let { program ->
                    try {
                        onProgram(program)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        throw JellyfinGuideSinkException(error)
                    }
                    programCount++
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: JellyfinGuideSinkException) {
            throw error
        } catch (error: JellyfinGuideLoadException) {
            throw error
        } catch (error: Exception) {
            throw JellyfinGuideLoadException(error)
        }
        return programCount
    }

    private fun forEachItemPage(
        path: String,
        parameters: Map<String, String>,
        ensureActive: () -> Unit,
        onItem: (item: JSONObject, index: Int) -> Unit,
    ): Int {
        var startIndex = 0
        var emitted = 0
        var previousSignature: String? = null
        while (true) {
            ensureActive()
            val url = UrlTools.appendQuery(
                "$base$path",
                parameters + mapOf(
                    "StartIndex" to startIndex.toString(),
                    "Limit" to PAGE_SIZE.toString(),
                ),
            )
            val raw = try {
                http.text(url, headers(), requestScope)
            } catch (error: Exception) {
                ensureActive()
                throw error
            }
            ensureActive()
            val root = JSONObject(raw)
            val items = root.optJSONArray("Items") ?: JSONArray()
            val received = items.length()
            if (received == 0) break

            val signature = items.pageSignature()
            if (startIndex > 0 && signature == previousSignature) {
                throw ProviderException("Jellyfin pagination did not advance for $path")
            }
            previousSignature = signature

            for (index in 0 until received) {
                ensureActive()
                val item = items.optJSONObject(index) ?: continue
                onItem(item, emitted)
                emitted++
            }
            val nextIndex = startIndex + received
            val total = root.totalRecordCountOrNull()
            if (total != null && nextIndex.toLong() >= total) break
            if (total == null && received < PAGE_SIZE) break
            startIndex = nextIndex
        }
        return emitted
    }

    private fun ensureRequestActive() {
        val scope = requestScope ?: return
        if (http.isScopeCancelled(scope)) {
            throw CancellationException("Jellyfin synchronization was cancelled")
        }
    }

    private fun JSONObject.toLiveChannel(index: Int): MediaEntry {
        val id = string("Id")
        val name = string("Name").ifBlank { "Channel $id" }
        val category = optJSONArray("Genres")?.optString(0).orEmpty().ifBlank { "Live TV" }
        return MediaEntry(
            id = stableMediaId(profile.id, ContentType.LIVE, id),
            providerId = profile.id,
            remoteId = id,
            type = ContentType.LIVE,
            categoryRemoteId = categoryId(ContentType.LIVE, category),
            name = name,
            logoUrl = imageUrl(id, "Primary"),
            plot = string("Overview"),
            genre = category,
            epgChannelId = id,
            channelNumber = intOrNull("ChannelNumber") ?: index + 1,
            headers = headers(),
            metadata = mapOf(JELLYFIN_CATEGORY to category) + jellyfinTechnicalMetadata(),
            locked = AdultClassifier.isAdult(name, category),
        )
    }

    private fun JSONObject.toLibraryEntry(): MediaEntry {
        val type = if (string("Type").equals("Series", true)) ContentType.SERIES else ContentType.MOVIE
        val id = string("Id")
        val name = string("Name").ifBlank { id }
        val category = optJSONArray("Genres")?.optString(0).orEmpty().ifBlank { defaultCategory(type) }
        val people = optJSONArray("People")
        val userData = optJSONObject("UserData")
        val cast = buildList {
            if (people != null) for (index in 0 until people.length()) {
                val person = people.optJSONObject(index) ?: continue
                if (person.string("Type").equals("Actor", true)) add(person.string("Name"))
            }
        }.filter(String::isNotBlank).take(8).joinToString(", ")
        return MediaEntry(
            id = stableMediaId(profile.id, type, id),
            providerId = profile.id,
            remoteId = id,
            type = type,
            categoryRemoteId = categoryId(type, category),
            name = name,
            logoUrl = imageUrl(id, "Primary"),
            backdropUrl = imageUrl(id, "Backdrop"),
            plot = string("Overview"),
            cast = cast,
            genre = optJSONArray("Genres")?.let { genres ->
                (0 until genres.length()).map(genres::optString).joinToString(", ")
            }.orEmpty(),
            releaseDate = string("PremiereDate"),
            year = intOrNull("ProductionYear"),
            rating = doubleOrNull("CommunityRating"),
            durationMs = optLong("RunTimeTicks").takeIf { it > 0 }?.div(10_000L),
            addedAt = parseDate(string("DateCreated")),
            headers = headers(),
            metadata = mapOf(JELLYFIN_CATEGORY to category) + jellyfinTechnicalMetadata(
                scope = if (type == ContentType.SERIES) {
                    MediaTechnicalScope.EPISODE_AGGREGATE
                } else {
                    MediaTechnicalScope.MEDIA
                },
            ),
            locked = AdultClassifier.isAdult(name, category),
            resumePositionMs = userData?.optLong("PlaybackPositionTicks")
                ?.takeIf { it > 0L }
                ?.div(10_000L) ?: 0L,
            lastPlayedAt = parseDate(userData?.string("LastPlayedDate").orEmpty()),
        )
    }

    /** Uses one declared Jellyfin media source so dimensions and byte size describe the same file. */
    private fun JSONObject.jellyfinTechnicalMetadata(
        scope: MediaTechnicalScope = MediaTechnicalScope.MEDIA,
    ): Map<String, String> {
        val sources = optJSONArray("MediaSources") ?: return emptyMap()
        val selected = sources.objects().firstOrNull { source ->
            source.optJSONArray("MediaStreams")?.objects()?.any { stream ->
                stream.string("Type").equals("Video", ignoreCase = true)
            } == true
        } ?: return emptyMap()
        val video = selected.optJSONArray("MediaStreams")?.objects()?.firstOrNull { stream ->
            stream.string("Type").equals("Video", ignoreCase = true)
        }
        return declaredMediaTechnicalMetadata(
            width = video?.intOrNull("Width"),
            height = video?.intOrNull("Height"),
            fileSizeBytes = selected.longOrNull("Size")
                .takeUnless { scope == MediaTechnicalScope.EPISODE_AGGREGATE },
            source = "JELLYFIN_MEDIA_SOURCE",
            scope = scope,
        )
    }

    private fun JSONObject.toProgram(): Program? {
        val channel = string("ChannelId")
        val title = string("Name")
        val start = parseDate(string("StartDate")) ?: return null
        val end = parseDate(string("EndDate")) ?: return null
        if (channel.isBlank() || title.isBlank()) return null
        return Program(
            id = "${profile.id}:${UUID.nameUUIDFromBytes("$channel|$start|$title".toByteArray())}",
            providerId = profile.id,
            channelId = channel,
            title = title,
            description = string("Overview"),
            startAt = start + epgOffsetMinutes * 60_000L,
            endAt = end + epgOffsetMinutes * 60_000L,
            iconUrl = imageUrl(string("Id"), "Primary"),
            category = optJSONArray("Genres")?.optString(0).orEmpty(),
        )
    }

    private fun JSONArray.pageSignature(): String {
        val first = optJSONObject(0)
        val last = optJSONObject(length() - 1)
        return buildString {
            append(length())
            append('|')
            append(first?.string("Id"))
            append('|')
            append(first?.toString()?.hashCode())
            append('|')
            append(last?.string("Id"))
            append('|')
            append(last?.toString()?.hashCode())
        }
    }

    private fun JSONObject.totalRecordCountOrNull(): Long? {
        if (!has("TotalRecordCount") || isNull("TotalRecordCount")) return null
        return opt("TotalRecordCount")?.toString()?.toLongOrNull()?.coerceAtLeast(0L)
    }

    private suspend fun authenticateIfNeeded() {
        if (secrets.accessToken.isNotBlank() && secrets.userId.isNotBlank()) return
        require(secrets.username.isNotBlank() && secrets.password.isNotBlank()) { "Jellyfin username and password are required" }
        val body = JSONObject().put("Username", secrets.username).put("Pw", secrets.password).toString()
        val response = JSONObject(
            http.awaitJson(
                "$base/Users/AuthenticateByName",
                body,
                headers(includeToken = false),
                requestScope = requestScope,
            ),
        )
        val token = response.string("AccessToken")
        val userId = response.optJSONObject("User")?.string("Id").orEmpty()
        require(token.isNotBlank() && userId.isNotBlank()) { "Jellyfin authentication did not return a token" }
        secrets = secrets.copy(accessToken = token, userId = userId)
    }

    private fun headers(includeToken: Boolean = true): Map<String, String> {
        val authorization = buildString {
            append("MediaBrowser Client=\"Open IPTV\", Device=\"Android\", DeviceId=\"open-iptv-${profile.id}\", Version=\"0.1.0\"")
            if (includeToken && secrets.accessToken.isNotBlank()) append(", Token=\"${secrets.accessToken}\"")
        }
        return mapOf("X-Emby-Authorization" to authorization, "Accept" to "application/json") + secrets.customHeaders
    }

    private fun imageUrl(itemId: String, type: String): String = if (itemId.isBlank()) "" else UrlTools.appendQuery(
        "$base/Items/${UrlTools.encode(itemId)}/Images/$type",
        mapOf("maxWidth" to "1280", "quality" to "90", "api_key" to secrets.accessToken),
    )

    private fun categoryId(type: ContentType, value: String): String = "${type.name.lowercase()}:${UUID.nameUUIDFromBytes(value.toByteArray())}"
    private fun defaultCategory(type: ContentType): String = when (type) {
        ContentType.LIVE -> "Live TV"
        ContentType.MOVIE -> "Movies"
        ContentType.SERIES -> "Series"
        ContentType.EPISODE -> "Episodes"
    }

    private fun formatDate(value: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(java.util.Date(value))

    private fun parseDate(value: String): Long? {
        val patterns = listOf("yyyy-MM-dd'T'HH:mm:ss.SSSSSSS'Z'", "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")
        for (pattern in patterns) {
            val parsed = runCatching { SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(value)?.time }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private companion object {
        const val JELLYFIN_CATEGORY = "jellyfin:category"
        const val PAGE_SIZE = 250
    }
}

private class JellyfinGuideLoadException(cause: Exception) : RuntimeException(cause)

private class JellyfinGuideSinkException(val original: Exception) : RuntimeException(original)
