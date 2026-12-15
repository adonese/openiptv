package dev.mohamed.openiptv.provider

import android.util.Base64
import android.util.Log
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.AccountReauthenticationRequired
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.core.doubleOrNull
import dev.mohamed.openiptv.core.intOrNull
import dev.mohamed.openiptv.core.objects
import dev.mohamed.openiptv.core.string
import dev.mohamed.openiptv.domain.MAX_OBSERVED_TRACKS
import dev.mohamed.openiptv.domain.MEDIA3_HEADER_READ_SOURCE
import dev.mohamed.openiptv.domain.METADATA_AUDIO_TRACKS
import dev.mohamed.openiptv.domain.METADATA_SUBTITLE_TRACKS
import dev.mohamed.openiptv.domain.METADATA_TRACKS_OBSERVED_AT
import dev.mohamed.openiptv.domain.MeasuredAudioTrack
import dev.mohamed.openiptv.domain.MeasuredSubtitleTrack
import dev.mohamed.openiptv.domain.SportsEvent
import dev.mohamed.openiptv.domain.audioTracks
import dev.mohamed.openiptv.domain.audioTracksJson
import dev.mohamed.openiptv.domain.subtitleTracks
import dev.mohamed.openiptv.domain.subtitleTracksJson
import dev.mohamed.openiptv.domain.CanonicalEpisodeTarget
import dev.mohamed.openiptv.domain.METADATA_LIVE_KIND
import dev.mohamed.openiptv.domain.METADATA_LIVE_OFF_AIR_AT
import dev.mohamed.openiptv.domain.knownConnectionLimit
import dev.mohamed.openiptv.domain.playbackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.CatalogBundle
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.CatalogExactWorkContext
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONTEXT
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONFIGURATION_REVISION
import dev.mohamed.openiptv.domain.catalogExactWorkContext
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.exactWorkIdentity
import dev.mohamed.openiptv.domain.compatibleExactMediaWorkSnapshot
import dev.mohamed.openiptv.data.PlaybackProgressSourceChangedException
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.FeedSectionSemantic
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.FootballMatchDetails
import dev.mohamed.openiptv.domain.FootballMatchEvent
import dev.mohamed.openiptv.domain.FootballMatchEventType
import dev.mohamed.openiptv.domain.FootballMatchPlayer
import dev.mohamed.openiptv.domain.FootballMatchStat
import dev.mohamed.openiptv.domain.FootballMatchTeam
import dev.mohamed.openiptv.domain.FootballScore
import dev.mohamed.openiptv.domain.FootballMatchStatus
import dev.mohamed.openiptv.domain.FootballFixtureChannel
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.LiveChannel
import dev.mohamed.openiptv.domain.LiveChannelPage
import dev.mohamed.openiptv.domain.LiveDirectory
import dev.mohamed.openiptv.domain.LiveGenre
import dev.mohamed.openiptv.domain.LiveRegion
import dev.mohamed.openiptv.domain.MEDIA_CLASSIFICATION_VIP
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_CANONICAL_TITLE
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_CONFIDENCE
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_COUNTRY
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_DISPLAY_TITLE
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_PARSER_VERSION
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_PREFIX
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_PROVENANCE
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_TAGS
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_YEAR
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_BURNED_IN
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_CONFIDENCE
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_LANGUAGES
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_PROVENANCE
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaGenre
import dev.mohamed.openiptv.domain.MediaSegment
import dev.mohamed.openiptv.domain.MediaSegmentType
import dev.mohamed.openiptv.domain.MediaTechnicalScope
import dev.mohamed.openiptv.domain.PersonalizedFeed
import dev.mohamed.openiptv.domain.PlaybackSourceOrigin
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderValidation
import dev.mohamed.openiptv.domain.RecommendationAction
import dev.mohamed.openiptv.domain.RecommendationReasonCode
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.SortMode
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.archiveCovers
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import dev.mohamed.openiptv.domain.stableMediaId
import dev.mohamed.openiptv.domain.withoutMediaTechnicalMetadata
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.HttpException
import dev.mohamed.openiptv.network.ProviderRequestScope
import dev.mohamed.openiptv.subtitle.SubtitleFormat
import dev.mohamed.openiptv.subtitle.SubtitlePreference
import dev.mohamed.openiptv.subtitle.SubtitlePreferenceKind
import dev.mohamed.openiptv.subtitle.SubtitleTrackDescriptor
import dev.mohamed.openiptv.subtitle.SubtitleCueTranslationRequest
import dev.mohamed.openiptv.subtitle.SubtitleCueTranslations
import dev.mohamed.openiptv.subtitle.SubtitleTranslation
import dev.mohamed.openiptv.subtitle.parseSubtitleCueTranslations
import dev.mohamed.openiptv.subtitle.toJson
import dev.mohamed.openiptv.subtitle.SubtitleTranslationRequest
import dev.mohamed.openiptv.subtitle.isValidSubtitleTranslationId
import dev.mohamed.openiptv.subtitle.parseSubtitleTranslationList
import dev.mohamed.openiptv.subtitle.parseSubtitleTranslationResponse
import dev.mohamed.openiptv.subtitle.isAccountSyncable
import dev.mohamed.openiptv.subtitle.toAccountSelectionJson
import java.net.URI
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

class CatalogServerProviderClient(
    private val profile: ProviderProfile,
    private val secrets: ProviderSecrets,
    private val http: HttpClient,
    private val epgOffsetMinutes: Int = 0,
    private val requestScope: ProviderRequestScope? = null,
    private val accountCatalogAccess: AccountCatalogAccess? = null,
) : StreamingProviderClient, RemoteCatalogProviderClient {
    private val base = normalizeBase(profile.serverUrl.ifBlank { profile.playlistUrl })
    private val trustedAccountCatalog = accountCatalogAccess?.isTrustedCatalogBase(base) == true
    // A client belongs to the account which created it, including multi-page sync operations.
    private val catalogNamespace = accountCatalogAccess?.activeNamespace(base)
    // Catalog rows are shared by every household viewer, so they carry the account-wide owner.
    private val catalogOwnerNamespace = catalogNamespace?.let { accountCatalogAccess?.activeOwnerNamespace(base) }

    override suspend fun validate(): ProviderValidation = try {
        require(base.isValidHttpBaseUrl()) { "Server URL is required" }
        require(hasAuth()) { "Read username/password or bearer token is required" }
        val status = status()
        val counts = status.counts
        val total = counts.values.sum()
        val serverProvider = status.providerName.ifBlank { "OpenIPTV server" }
        ProviderValidation(
            valid = true,
            message = "Server catalog connected",
            accountSummary = "$serverProvider - ${counts[ContentType.LIVE].orZero()} live, ${counts[ContentType.MOVIE].orZero()} movies, ${counts[ContentType.SERIES].orZero()} series ($total total)" +
                status.subscription.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty(),
            maxConnections = status.maxConnections,
        )
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        ProviderValidation(false, error.message ?: "Server catalog validation failed")
    }

    override suspend fun fetchCatalog(progress: (phase: String, current: Int, total: Int) -> Unit): CatalogBundle {
        val categories = remoteCategorySnapshot()
        val media = mutableListOf<MediaEntry>()
        val total = status().totalCount()
        progress("Loading server catalog", 0, total)
        forEachMediaPageCancellable(total, categories.catalogGeneration, progress) { media += it }
        progress("Completed", media.size, total)
        return CatalogBundle(categories.items, media)
    }

    override suspend fun syncCatalog(
        replaceCatalog: (writeCatalog: CatalogWriter) -> Unit,
        replacePrograms: (writeProgram: ((Program) -> Unit) -> Unit) -> Unit,
        progress: (phase: String, current: Int, total: Int) -> Unit,
    ) {
        val status = status()
        val total = status.totalCount()
        progress("Loading server categories", 0, total)
        val categories = remoteCategorySnapshot()
        val callerJob = currentCoroutineContext()[Job]
        var loaded = 0
        replaceCatalog { insertCategory, insertMedia ->
            // CatalogWriter is synchronous because its SQLite transaction belongs to this
            // thread. Inherit cancellation only: an IO dispatcher here could move inserts to
            // another thread while the transaction's owner waits for them.
            runBlocking(callerJob ?: EmptyCoroutineContext) {
                ensureActive()
                categories.items.forEach(insertCategory)
                forEachMediaPageCancellable(total, categories.catalogGeneration, progress) { entry ->
                    insertMedia(entry)
                    loaded++
                }
                ensureActive()
                require(loaded > 0) { "Server catalog returned no playable channels, movies, or series" }
            }
        }
        currentCoroutineContext().ensureActive()
        replacePrograms { }
        progress("Completed", loaded, total)
    }

    override suspend fun remoteCategorySnapshot(
        type: ContentType?,
        includeLocked: Boolean,
        includeStale: Boolean,
    ): RemoteCategorySnapshot {
        val params = linkedMapOf(
            "include_stale" to includeStale.toString(),
            "include_locked" to includeLocked.toString(),
        )
        type?.let { params["type"] = it.name }
        val root = JSONObject(cancellableText("/v1/categories", params))
        val items = parseCategories(root.optJSONArray("items"))
        return RemoteCategorySnapshot(items, root.longOrNull("catalog_generation"))
    }

    override suspend fun footballFixtures(fromAt: Long, toAt: Long): List<FootballFixture> {
        require(fromAt < toAt) { "Fixture window must have a positive duration" }
        val root = JSONObject(
            cancellableText(
                "/v1/football/fixtures",
                mapOf("from" to fromAt.isoInstant(), "to" to toAt.isoInstant()),
            ),
        )
        return root.optJSONArray("items").orEmptyArray().objects().mapNotNull { item ->
            val id = item.string("id")
            val kickoffAt = item.instantMillis("kickoff_at")
            val homeTeam = item.string("home_team")
            val awayTeam = item.string("away_team")
            if (id.isBlank() || kickoffAt == null || homeTeam.isBlank() || awayTeam.isBlank()) {
                return@mapNotNull null
            }
            val channels = buildList {
                item.optJSONArray("channels").orEmptyArray().objects().forEach { channel ->
                    channel.toFootballFixtureChannel()?.let(::add)
                }
                val legacyServerId = item.string("channel_id")
                val legacyRemoteId = item.string("channel_remote_id")
                    .ifBlank { legacyServerId.serverRemoteId(ContentType.LIVE) }
                if (legacyRemoteId.isNotBlank()) {
                    add(
                        FootballFixtureChannel(
                            serverMediaId = legacyServerId,
                            remoteId = legacyRemoteId,
                            localMediaId = stableMediaId(profile.id, ContentType.LIVE, legacyRemoteId),
                            name = item.string("channel_name"),
                            matchSource = "EXPLICIT",
                        ),
                    )
                }
            }.distinctBy(FootballFixtureChannel::localMediaId)
            FootballFixture(
                id = id,
                providerId = profile.id,
                leagueId = item.string("league_id"),
                league = item.string("league").ifBlank { "Football" },
                kickoffAt = kickoffAt,
                homeTeam = homeTeam,
                awayTeam = awayTeam,
                broadcaster = item.string("broadcaster"),
                channels = channels,
                status = FootballMatchStatus.entries.firstOrNull { it.name == item.string("status") }
                    ?: FootballMatchStatus.UNKNOWN,
                homeScore = item.string("home_score").toIntOrNull()?.takeIf { it in 0..99 },
                awayScore = item.string("away_score").toIntOrNull()?.takeIf { it in 0..99 },
                matchClock = item.string("match_clock").take(24),
                statusUpdatedAt = item.instantMillis("status_updated_at"),
            )
        }.toList()
    }

    private fun JSONObject.toFootballFixtureChannel(): FootballFixtureChannel? {
        val serverMediaId = string("channel_id")
        val remoteId = string("channel_remote_id")
            .ifBlank { serverMediaId.serverRemoteId(ContentType.LIVE) }
        if (remoteId.isBlank()) return null
        return FootballFixtureChannel(
            serverMediaId = serverMediaId,
            remoteId = remoteId,
            localMediaId = stableMediaId(profile.id, ContentType.LIVE, remoteId),
            name = string("name"),
            matchSource = string("match_source"),
            logoUrl = string("logo_url"),
        )
    }

    /** `GET /v1/sports/events`; an older catalog without the sports guide answers 404. */
    override suspend fun sportsEvents(): List<SportsEvent> {
        val body = try {
            cancellableText("/v1/sports/events")
        } catch (error: HttpException) {
            if (error.statusCode == 404) return emptyList()
            throw error
        }
        return parseSportsEvents(JSONObject(body))
    }

    internal fun parseSportsEvents(root: JSONObject): List<SportsEvent> =
        root.optJSONArray("items").orEmptyArray().objects().mapNotNull { item ->
            val id = item.string("id")
            val title = item.string("title").trim()
            val startAt = item.instantMillis("start_at")
            val endAt = item.instantMillis("end_at")
            if (id.isBlank() || title.isBlank() || startAt == null || endAt == null || endAt <= startAt) {
                return@mapNotNull null
            }
            val channels = item.optJSONArray("channels").orEmptyArray().objects()
                .mapNotNull { channel -> channel.toFootballFixtureChannel() }
                .distinctBy(FootballFixtureChannel::localMediaId)
                .toList()
            if (channels.isEmpty()) return@mapNotNull null
            SportsEvent(
                id = id,
                providerId = profile.id,
                title = title.take(200),
                subtitle = item.string("subtitle").take(240),
                competition = item.string("competition").take(120),
                sport = item.string("sport").ifBlank { "sports" },
                startAt = startAt,
                endAt = endAt,
                liveWhenRead = item.string("status") == "LIVE",
                importance = item.string("importance").toIntOrNull()?.coerceIn(0, 100) ?: 0,
                major = item.optBoolean("major", false),
                fixtureId = item.string("fixture_id"),
                homeTeam = item.string("home_team"),
                awayTeam = item.string("away_team"),
                homeScore = item.string("home_score").toIntOrNull()?.takeIf { it in 0..99 },
                awayScore = item.string("away_score").toIntOrNull()?.takeIf { it in 0..99 },
                matchClock = item.string("match_clock").take(24),
                channels = channels,
            )
        }.toList()

    /** `GET /v1/football/fixtures/{id}/match`; null when the catalog has no match centre for it. */
    override suspend fun footballMatch(fixtureId: String): FootballMatchDetails? {
        require(fixtureId.isNotBlank()) { "A fixture id is required" }
        val body = try {
            cancellableText("/v1/football/fixtures/${UrlTools.encodePathSegment(fixtureId)}/match")
        } catch (error: HttpException) {
            // 404: an unknown fixture, one no publisher details, or an older catalog without the route.
            if (error.statusCode == 404) return null
            throw error
        }
        return parseFootballMatch(JSONObject(body), fixtureId)
    }

    internal fun parseFootballMatch(root: JSONObject, fixtureId: String): FootballMatchDetails {
        fun JSONObject.team(): FootballMatchTeam = FootballMatchTeam(
            name = string("name").take(120),
            shortName = string("short_name").take(60),
            code = string("code").take(8),
            formation = string("formation").take(24),
            manager = string("manager").take(120),
            starters = optJSONArray("starters").orEmptyArray().footballPlayers(),
            substitutes = optJSONArray("substitutes").orEmptyArray().footballPlayers(),
        )
        val halfTime = root.optJSONObject("half_time")?.let { score ->
            val home = score.intOrNull("home")?.takeIf { it in 0..99 }
            val away = score.intOrNull("away")?.takeIf { it in 0..99 }
            if (home != null && away != null) FootballScore(home, away) else null
        }
        return FootballMatchDetails(
            fixtureId = fixtureId,
            status = FootballMatchStatus.entries.firstOrNull { it.name == root.string("status") }
                ?: FootballMatchStatus.UNKNOWN,
            matchClock = root.string("match_clock").take(24),
            homeScore = root.intOrNull("home_score")?.takeIf { it in 0..99 },
            awayScore = root.intOrNull("away_score")?.takeIf { it in 0..99 },
            halfTime = halfTime,
            home = (root.optJSONObject("home") ?: JSONObject()).team(),
            away = (root.optJSONObject("away") ?: JSONObject()).team(),
            events = root.optJSONArray("events").orEmptyArray().objects().mapNotNull { event ->
                val type = FootballMatchEventType.entries.firstOrNull { it.name == event.string("type") }
                    ?: return@mapNotNull null
                val player = event.string("player").take(120)
                if (player.isBlank()) return@mapNotNull null
                FootballMatchEvent(
                    type = type,
                    home = event.string("team") != "away",
                    timeLabel = event.string("time_label").take(12),
                    minute = event.intOrNull("minute")?.coerceIn(0, 200) ?: 0,
                    addedTime = event.intOrNull("added_time")?.coerceIn(0, 60) ?: 0,
                    player = player,
                    playerOff = event.string("player_off").take(120),
                )
            }.take(MAX_FOOTBALL_MATCH_EVENTS).toList(),
            stats = root.optJSONArray("stats").orEmptyArray().objects().mapNotNull { stat ->
                val key = stat.string("key")
                val label = stat.string("label").take(60)
                val home = stat.doubleOrNull("home")?.takeIf { it.isFinite() && it >= 0 }
                val away = stat.doubleOrNull("away")?.takeIf { it.isFinite() && it >= 0 }
                if (key.isBlank() || label.isBlank() || home == null || away == null) return@mapNotNull null
                FootballMatchStat(
                    key = key,
                    label = label,
                    home = home,
                    away = away,
                    unit = stat.string("unit").take(4),
                    decimals = stat.intOrNull("decimals")?.coerceIn(0, 3) ?: 0,
                )
            }.take(MAX_FOOTBALL_MATCH_STATS).toList(),
            referee = root.string("referee").take(120),
            source = root.string("source").take(60),
            updatedAt = root.instantMillis("updated_at"),
        )
    }

    private fun JSONArray.footballPlayers(): List<FootballMatchPlayer> = objects().mapNotNull { player ->
        val name = player.string("name").take(120)
        if (name.isBlank()) return@mapNotNull null
        FootballMatchPlayer(
            name = name,
            shirtNumber = player.intOrNull("shirt_number")?.takeIf { it in 0..999 },
            position = player.string("position").take(40),
            captain = player.optBoolean("captain", false),
            goals = player.intOrNull("goals")?.coerceIn(0, 20) ?: 0,
            yellowCards = player.intOrNull("yellow_cards")?.coerceIn(0, 2) ?: 0,
            redCard = player.optBoolean("red_card", false),
            subbedOff = player.string("subbed_off").take(12),
            subbedOn = player.string("subbed_on").take(12),
        )
    }.take(MAX_FOOTBALL_MATCH_PLAYERS).toList()

    override suspend fun remoteMediaSnapshot(
        type: ContentType,
        filter: LibraryFilter,
        limit: Int,
        includeLocked: Boolean,
        includeStale: Boolean,
    ): RemoteMediaSnapshot {
        if (limit <= 0 || filter.favoritesOnly) return RemoteMediaSnapshot(emptyList(), null)
        return mediaPages(
            type = type,
            categoryRemoteId = filter.categoryRemoteId.takeIf { filter.query.isBlank() },
            categoryPrefix = filter.categoryPrefix,
            guideOnly = filter.guideOnly,
            query = filter.query,
            limit = limit,
            includeLocked = includeLocked,
            includeStale = includeStale,
            sort = filter.sortMode,
        )
    }

    override suspend fun remoteMediaPage(
        type: ContentType,
        filter: LibraryFilter,
        cursor: String,
        pageSize: Int,
        includeLocked: Boolean,
        includeStale: Boolean,
    ): RemoteMediaPage {
        if (pageSize <= 0 || filter.favoritesOnly ||
            (filter.sortMode == SortMode.RECENTLY_WATCHED && filter.query.isBlank())
        ) {
            return RemoteMediaPage(emptyList(), "", null)
        }
        val page = cancellableMediaPage(
            type = type,
            cursor = cursor,
            categoryRemoteId = filter.categoryRemoteId.takeIf { filter.query.isBlank() },
            categoryPrefix = filter.categoryPrefix,
            guideOnly = filter.guideOnly,
            query = filter.query,
            pageSize = pageSize,
            includeLocked = includeLocked,
            includeStale = includeStale,
            sort = filter.sortMode,
        )
        return RemoteMediaPage(page.items, page.nextCursor, page.catalogGeneration)
    }

    override suspend fun remoteCatalogSnapshot(
        type: ContentType,
        filter: LibraryFilter,
        pageSize: Int,
        includeLocked: Boolean,
        includeStale: Boolean,
    ): RemoteCatalogSnapshot {
        if (pageSize <= 0 || filter.favoritesOnly ||
            (filter.sortMode == SortMode.RECENTLY_WATCHED && filter.query.isBlank())
        ) {
            return RemoteCatalogSnapshot(emptyList(), RemoteMediaPage(emptyList(), "", null), null)
        }
        val categoryRemoteId = filter.categoryRemoteId.takeIf { filter.query.isBlank() }
        val params = mediaPageQuery(
            type = type,
            cursor = "",
            categoryRemoteId = categoryRemoteId,
            categoryPrefix = filter.categoryPrefix,
            guideOnly = filter.guideOnly,
            query = filter.query,
            pageSize = pageSize,
            includeLocked = includeLocked,
            includeStale = includeStale,
            sort = filter.sortMode,
        ).apply {
            // A Live TV collection opens on the first channels of every one of its categories;
            // each shelf then fills from its own category as it comes into view.
            if (type == ContentType.LIVE && containsKey("category_prefix")) {
                this["per_category"] = LIVE_COLLECTION_SAMPLE_PER_CATEGORY.toString()
            }
        }
        val startedAt = System.nanoTime()
        val root = JSONObject(cancellableText("/v1/catalog", params))
        val generation = root.longOrNull("catalog_generation")
            ?: throw ProviderException("Server catalog snapshot omitted its generation")
        val media = parseMediaPage(
            root.optJSONObject("media")?.toString()
                ?: throw ProviderException("Server catalog snapshot omitted its media page"),
        )
        if (media.catalogGeneration != null && media.catalogGeneration != generation) {
            throw ProviderException("Server catalog snapshot contained mixed generations")
        }
        val snapshot = RemoteCatalogSnapshot(
            categories = parseCategories(root.optJSONArray("categories")),
            media = RemoteMediaPage(media.items, media.nextCursor, generation),
            catalogGeneration = generation,
        )
        Log.d(
            API_LOG_TAG,
            "route=catalog_bootstrap provider=${profile.id} generation=$generation categories=${snapshot.categories.size} " +
                "items=${snapshot.media.items.size} duration_ms=${(System.nanoTime() - startedAt) / 1_000_000}",
        )
        return snapshot
    }

    override suspend fun remoteSearch(
        query: String,
        limit: Int,
        includeLocked: Boolean,
        includeStale: Boolean,
    ): List<MediaEntry> {
        if (query.isBlank() || limit <= 0) return emptyList()
        return mediaPages(
            type = null,
            categoryRemoteId = null,
            query = query,
            limit = limit,
            includeLocked = includeLocked,
            includeStale = includeStale,
        ).items
    }

    override suspend fun remoteSearchPage(
        query: String,
        cursor: String,
        pageSize: Int,
        includeLocked: Boolean,
        includeStale: Boolean,
    ): RemoteMediaPage {
        if (query.isBlank() || pageSize <= 0) return RemoteMediaPage(emptyList(), "", null)
        val page = cancellableMediaPage(
            type = null,
            cursor = cursor,
            query = query,
            pageSize = pageSize,
            includeLocked = includeLocked,
            includeStale = includeStale,
        )
        return RemoteMediaPage(page.items, page.nextCursor, page.catalogGeneration)
    }

    override suspend fun remoteSeriesVersions(entry: MediaEntry, includeLocked: Boolean): List<MediaEntry> =
        remoteSeriesVersionsSnapshot(entry, includeLocked).items

    /**
     * Movies use the same endpoint as series. Their copies arrive best first (no burned-in
     * subtitles, then the largest picture), so the response order is kept as it is.
     */
    override suspend fun remoteSeriesVersionsSnapshot(entry: MediaEntry, includeLocked: Boolean): RemoteSeriesVersionsSnapshot {
        require(entry.providerId == profile.id && entry.type in setOf(ContentType.SERIES, ContentType.MOVIE))
        val serverId = serverMediaId(entry)
        val root = JSONObject(cancellableText(
            "/v1/media/" + UrlTools.encodePathSegment(serverId) + "/versions",
            mapOf("include_locked" to includeLocked.toString()),
        ))
        val items = root.optJSONArray("items")
            ?: throw ProviderException("Versions response omitted items")
        val selectedProvider = entry.metadata[METADATA_SERVER_PROVIDER_ID]?.toLongOrNull()
            ?: serverId.substringBefore(':').toLongOrNull()
        val versions = items.objects()
            .filter { selectedProvider == null || it.longOrNull("provider_id") == selectedProvider }
            .mapNotNull { it.toMediaEntry() }
            .filter { it.type == entry.type && it.id != entry.id && !it.hidden && (includeLocked || !it.locked) }
            .distinctBy(MediaEntry::id).toList()
        val anchor = root.optJSONObject("exact_work")?.toExactWorkRoot(serverId)
            ?.also { if (it.id != entry.id) throw ProviderException("Versions crossed their selected root") }
        return RemoteSeriesVersionsSnapshot(versions, anchor)
    }

    override suspend fun remoteSeriesEpisode(series: MediaEntry, localEpisodeId: String): Episode? {
        require(series.providerId == profile.id && series.type == ContentType.SERIES)
        val local = LocalMediaId.parse(localEpisodeId)
            ?.takeIf { it.serverProviderId == profile.id && it.type == ContentType.EPISODE && it.remoteId.isNotBlank() }
            ?: throw ProviderException("Saved episode belongs to another provider")
        val rootId = serverMediaId(series)
        val root = LocalMediaId.parse(rootId)?.takeIf {
            it.type == ContentType.SERIES && it.remoteId == series.remoteId
        } ?: throw ProviderException("Saved series has no bound server identity")
        val declaredProvider = series.metadata[METADATA_SERVER_PROVIDER_ID]?.toLongOrNull()
        if (declaredProvider != null && declaredProvider != root.serverProviderId) {
            throw ProviderException("Saved series crossed its server provider")
        }
        val episodeId = stableMediaId(root.serverProviderId, ContentType.EPISODE, local.remoteId)
        val body = try {
            cancellableText("/v1/media/" + UrlTools.encodePathSegment(rootId) +
                "/episodes/" + UrlTools.encodePathSegment(episodeId))
        } catch (error: HttpException) {
            if (error.statusCode == 404) return null
            throw error
        }
        val episode = JSONObject(body)
        val season = episode.intOrNull("season_number")
        val number = episode.intOrNull("episode_number")
        if (episode.string("id") != episodeId ||
            episode.longOrNull("provider_id") != root.serverProviderId ||
            episode.string("series_id") != rootId ||
            episode.string("series_remote_id") != series.remoteId ||
            season == null || season < 0 || number == null || number <= 0 ||
            episode.string("stream_url").isBlank()) {
            throw ProviderException("Saved episode response crossed its bound target")
        }
        // Unlike the full-list parser, no identity or coordinate default is acceptable here.
        val currentRoot = verifiedEpisodeRoot(episode, series, rootId)
        val parsed = episode.toEpisode(currentRoot, 0)
        return parsed.copy(
            currentSeriesRoot = currentRoot,
            id = localEpisodeId, seriesRemoteId = series.remoteId,
            seasonNumber = season, episodeNumber = number,
            metadata = parsed.metadata +
                (METADATA_PARENT_SERVER_ID to rootId),
        )
    }

    override suspend fun remoteMediaById(localMediaId: String, cachedEntry: MediaEntry?): MediaEntry? {
        val localId = LocalMediaId.parse(localMediaId) ?: return null
        if (localId.type == ContentType.EPISODE) return null
        val cachedServerId = cachedEntry
            ?.takeIf { it.providerId == profile.id && it.type == localId.type && it.remoteId == localId.remoteId }
            ?.metadata
            ?.get(METADATA_SERVER_ID)
        val serverId = cachedServerId ?: stableMediaId(
            status().providerId ?: throw ProviderException("Server status has no catalog provider"),
            localId.type,
            localId.remoteId,
        )
        return fetchServerMedia(serverId)
    }

    override suspend fun personalizedFeed(includeLocked: Boolean, limit: Int): PersonalizedFeed =
        personalizedFeedSnapshot(includeLocked, limit).feed

    override suspend fun personalizedFeedSnapshot(
        includeLocked: Boolean,
        limit: Int,
        cursor: String?,
        cached: PersonalizedFeedHttpCache?,
    ): RemotePersonalizedFeedSnapshot {
        if (limit <= 0) return PersonalizedFeed(System.currentTimeMillis(), emptyList())
            .let(::RemotePersonalizedFeedSnapshot)
        if (trustedAccountCatalog) requireCatalogAccountCurrent(checkNotNull(accountCatalogAccess))
        val accountNamespace = catalogNamespace
        val query = buildMap {
            put("include_locked", includeLocked.toString())
            put("limit", limit.coerceIn(1, MAX_FEED_LIMIT).toString())
            cursor?.takeIf(String::isNotBlank)?.let { put("cursor", it) }
        }
        if (accountNamespace != null) {
            val access = checkNotNull(accountCatalogAccess)
            val route = if (cursor == null) "/v1/me/home" else "/v1/me/recommendations"
            val url = UrlTools.appendQuery("$base$route", query)
            var response = access.get(
                url = url,
                expectedNamespace = accountNamespace,
                headers = cached?.etag?.takeIf { cursor == null }
                    ?.let { mapOf("If-None-Match" to it) }
                    .orEmpty(),
            ) ?: throw ProviderException("Signed-in Home feed is unavailable")
            if (response.statusCode == 304 && cached == null) {
                response = access.get(url, accountNamespace)
                    ?: throw ProviderException("Signed-in Home feed is unavailable")
            }
            if (response.namespace != accountNamespace || !access.isActive(accountNamespace)) {
                throw ProviderException("Account changed while personalization was loading")
            }
            Log.d(
                API_LOG_TAG,
                "route=${if (cursor == null) "account_home" else "account_recommendations"} " +
                    "provider=${profile.id} status=${response.statusCode} " +
                    "cache=${if (response.statusCode == 304) "validated" else "updated"} " +
                    "server_timing=${response.headers.headerValue("server-timing").orEmpty()} " +
                    "request_id=${response.headers.headerValue("x-request-id").orEmpty()}",
            )
            val raw = if (response.statusCode == 304) {
                checkNotNull(cached).responseBody
            } else {
                response.body
            }
            val feed = parsePersonalizedFeed(
                raw,
                accountNamespace,
                authenticated = true,
            )
            val etag = if (cursor == null) {
                response.headers.headerValue("etag")
                    ?: cached?.etag.takeIf { response.statusCode == 304 }
            } else {
                null
            }
            return RemotePersonalizedFeedSnapshot(
                feed = feed,
                notModified = response.statusCode == 304,
                httpCache = etag?.takeIf(::isSafeEntityTag)?.let {
                    PersonalizedFeedHttpCache(it, raw)
                },
            )
        } else {
            return RemotePersonalizedFeedSnapshot(
                parsePersonalizedFeed(
                    cancellableText("/v1/feed", query + ("profile_id" to DEFAULT_PROFILE_ID)),
                    LEGACY_PERSONALIZATION_NAMESPACE,
                    authenticated = false,
                ),
            )
        }
    }

    override suspend fun browseFeedSnapshot(
        contentType: ContentType,
        includeLocked: Boolean,
        limit: Int,
        cached: PersonalizedFeedHttpCache?,
    ): RemotePersonalizedFeedSnapshot? {
        if (contentType != ContentType.SERIES && contentType != ContentType.MOVIE) return null
        // The browse layout is account-scoped; the legacy profile feed has no such rows.
        val accountNamespace = catalogNamespace ?: return null
        if (trustedAccountCatalog) requireCatalogAccountCurrent(checkNotNull(accountCatalogAccess))
        val access = checkNotNull(accountCatalogAccess)
        val url = UrlTools.appendQuery(
            "$base/v1/me/home",
            mapOf(
                "include_locked" to includeLocked.toString(),
                "limit" to limit.coerceIn(1, MAX_FEED_LIMIT).toString(),
                "content_type" to contentType.name,
                "layout" to BROWSE_LAYOUT,
            ),
        )
        var response = access.get(
            url = url,
            expectedNamespace = accountNamespace,
            headers = cached?.etag?.let { mapOf("If-None-Match" to it) }.orEmpty(),
        ) ?: throw ProviderException("Signed-in browse feed is unavailable")
        if (response.statusCode == 304 && cached == null) {
            response = access.get(url, accountNamespace)
                ?: throw ProviderException("Signed-in browse feed is unavailable")
        }
        if (response.namespace != accountNamespace || !access.isActive(accountNamespace)) {
            throw ProviderException("Account changed while personalization was loading")
        }
        Log.d(
            API_LOG_TAG,
            "route=account_browse type=${contentType.name.lowercase(Locale.US)} provider=${profile.id} " +
                "status=${response.statusCode} " +
                "cache=${if (response.statusCode == 304) "validated" else "updated"} " +
                "server_timing=${response.headers.headerValue("server-timing").orEmpty()} " +
                "request_id=${response.headers.headerValue("x-request-id").orEmpty()}",
        )
        val raw = if (response.statusCode == 304) checkNotNull(cached).responseBody else response.body
        val root = JSONObject(raw)
        // An older server ignores the layout and answers with the shared Home shape.
        if (root.optString("layout") != BROWSE_LAYOUT) return null
        val feed = parsePersonalizedFeed(root, accountNamespace, authenticated = true)
        val etag = response.headers.headerValue("etag") ?: cached?.etag.takeIf { response.statusCode == 304 }
        return RemotePersonalizedFeedSnapshot(
            feed = feed,
            notModified = response.statusCode == 304,
            httpCache = etag?.takeIf(::isSafeEntityTag)?.let { PersonalizedFeedHttpCache(it, raw) },
        )
    }

    override fun parseStoredBrowseFeed(raw: String): PersonalizedFeed? {
        val accountNamespace = catalogNamespace ?: return null
        return runCatching {
            val root = JSONObject(raw)
            if (root.optString("layout") != BROWSE_LAYOUT) return null
            parsePersonalizedFeed(root, accountNamespace, authenticated = true)
        }.getOrNull()
    }

    private fun parsePersonalizedFeed(
        raw: String,
        profileId: String,
        authenticated: Boolean,
    ): PersonalizedFeed = parsePersonalizedFeed(JSONObject(raw), profileId, authenticated)

    private fun parsePersonalizedFeed(
        root: JSONObject,
        profileId: String,
        authenticated: Boolean,
    ): PersonalizedFeed {
        if (authenticated && root.has("profile_id")) {
            throw ProviderException("Signed-in personalization returned a legacy profile field")
        }
        val generatedAt = root.instantMillis("generated_at") ?: System.currentTimeMillis()
        val snapshotId = root.string("snapshot_id")
        val feedRevision = root.string("feed_revision")
        val algorithmVersion = root.string("algorithm_version").ifBlank { root.string("model_version") }
        val expiresAt = root.instantMillis("expires_at")
        val stale = root.optBoolean("stale", expiresAt?.let { System.currentTimeMillis() >= it } ?: false)
        var skippedRecommendations = 0
        val sections = root.optJSONArray("sections").orEmptyArray().objects().mapIndexed { sectionIndex, section ->
            val sectionId = section.string("id").ifBlank { "section-$sectionIndex" }.semanticFeedSectionId()
            FeedSection(
                id = sectionId,
                title = section.string("title").ifBlank { "For you" },
                items = section.optJSONArray("items").orEmptyArray().objects().mapIndexedNotNull { itemIndex, item ->
                    fun parse() = item.toFeedItem(
                        sectionId,
                        itemIndex,
                        snapshotId,
                        feedRevision,
                        algorithmVersion,
                        profileId,
                    )
                    // Continue watching stays strict: a dropped card could read as a removal and
                    // retire local progress. A recommendation whose identity proof contradicts its
                    // media is left out instead of rejecting every other row with it.
                    if (sectionId == "continue_watching") {
                        parse()
                    } else {
                        try {
                            parse()
                        } catch (_: ProviderException) {
                            skippedRecommendations++
                            null
                        }
                    }
                }.toList(),
                nextCursor = section.string("next_cursor").takeIf(String::isNotBlank),
                semantic = section.optJSONObject("semantic")?.let { semantic ->
                    val dimension = semantic.string("dimension")
                    val value = semantic.string("value")
                    val contentType = when (semantic.string("content_type").uppercase(Locale.US)) {
                        "MOVIE" -> ContentType.MOVIE
                        "SERIES" -> ContentType.SERIES
                        else -> null
                    }
                    if (dimension.isBlank() || value.isBlank() || contentType == null) {
                        null
                    } else {
                        FeedSectionSemantic(dimension, value, contentType)
                    }
                },
            )
        }.toList()
        if (skippedRecommendations > 0) {
            Log.w(API_LOG_TAG, "route=feed skipped_recommendations=$skippedRecommendations reason=identity_context")
        }
        return PersonalizedFeed(
            generatedAt = generatedAt,
            sections = sections,
            profileId = profileId,
            snapshotId = snapshotId,
            feedRevision = feedRevision,
            algorithmVersion = algorithmVersion,
            expiresAt = expiresAt,
            stale = stale,
        )
    }

    override suspend fun pushProgress(
        serverMediaId: String,
        progress: WatchProgress,
        expectedNamespace: String,
    ): WatchProgress {
        val body = JSONObject()
            .put("position_ms", progress.positionMs.coerceAtLeast(0L))
            .put("duration_ms", progress.durationMs.coerceAtLeast(0L))
            .put("completed", progress.completed)
            .put("played_at", progress.playedAt.isoInstant())
            .put("event_id", progress.eventId)
        val raw = personalizedJson(
            legacyPath = "/v1/progress/${UrlTools.encodePathSegment(serverMediaId)}",
            accountPath = "/v1/me/progress/${UrlTools.encodePathSegment(serverMediaId)}",
            method = "PUT",
            body = body,
            expectedNamespace = expectedNamespace,
        )
        return parseProgressResponse(raw, progress, serverMediaId)
    }

    override suspend fun removeProgress(
        serverMediaId: String,
        progress: WatchProgress,
        expectedNamespace: String,
    ): WatchProgress {
        val body = JSONObject()
            .put("played_at", progress.playedAt.isoInstant())
            .put("event_id", progress.eventId)
        val raw = personalizedJson(
            legacyPath = "/v1/progress/${UrlTools.encodePathSegment(serverMediaId)}",
            accountPath = "/v1/me/progress/${UrlTools.encodePathSegment(serverMediaId)}",
            method = "DELETE",
            body = body,
            expectedNamespace = expectedNamespace,
        )
        return parseProgressResponse(raw, progress.copy(removed = true), serverMediaId)
    }

    override suspend fun pushAccountFavorite(
        serverMediaId: String,
        write: AccountFavoriteWrite,
        expectedNamespace: String,
    ): AccountFavoriteWriteResult {
        require(serverMediaId.isNotBlank() && '/' !in serverMediaId && '\\' !in serverMediaId) {
            "Favorite media id must be one path segment"
        }
        require(write.eventAt >= 0L)
        val access = accountCatalogAccess
            ?: throw ProviderException("Signed-in favorites require account authorization")
        if (
            !expectedNamespace.isAccountPersonalizationNamespace() ||
            !accountCapabilityMatches(access, expectedNamespace)
        ) {
            throw StaleAccountGenerationException()
        }
        val body = JSONObject()
            .put("event_id", write.eventId)
            .put("installation_id", write.installationId)
            .put("session_id", write.sessionId)
            .put("event_at", write.eventAt.isoInstant())
            .toString()
        val response = access.sendJson(
            url = "$base/v1/me/favorites/${UrlTools.encodePathSegment(serverMediaId)}",
            method = if (write.favorite) "PUT" else "DELETE",
            body = body,
            expectedNamespace = expectedNamespace,
        ) ?: throw ProviderException("Signed-in favorites target is not trusted")
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        val root = JSONObject(response.body)
        if (root.has("profile_id") || !root.has("applied")) {
            throw ProviderException("Signed-in favorite response violated the account contract")
        }
        return AccountFavoriteWriteResult(applied = root.getBoolean("applied"))
    }

    override suspend fun accountFavorites(
        expectedNamespace: String,
        limit: Int,
    ): AccountFavoriteSnapshot {
        val boundedLimit = limit.coerceIn(1, MAX_ACCOUNT_FAVORITES)
        val access = accountCatalogAccess
            ?: throw ProviderException("Signed-in favorites require account authorization")
        if (
            !expectedNamespace.isAccountPersonalizationNamespace() ||
            !accountCapabilityMatches(access, expectedNamespace)
        ) {
            throw StaleAccountGenerationException()
        }
        val response = access.get(
            UrlTools.appendQuery("$base/v1/me/favorites", mapOf("limit" to boundedLimit.toString())),
            expectedNamespace = expectedNamespace,
        ) ?: throw ProviderException("Signed-in favorites target is not trusted")
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        val root = JSONObject(response.body)
        if (root.has("profile_id")) {
            throw ProviderException("Signed-in favorites returned a legacy profile field")
        }
        val items = root.optJSONArray("items")
            ?: throw ProviderException("Signed-in favorites response omitted items")
        if (items.length() > boundedLimit) {
            throw ProviderException("Signed-in favorites response exceeded its requested limit")
        }
        val ids = linkedSetOf<String>()
        val media = mutableListOf<MediaEntry>()
        repeat(items.length()) { index ->
            val item = items.optJSONObject(index)
            val mediaId = item?.string("media_id").orEmpty()
            if (mediaId.isBlank() || '/' in mediaId || '\\' in mediaId || !ids.add(mediaId)) {
                throw ProviderException("Signed-in favorites response contains an invalid media id")
            }
            item?.optJSONObject("media")?.let { entry ->
                if (entry.string("id") != mediaId) {
                    throw ProviderException("Signed-in favorite metadata does not match its media id")
                }
                entry.toMediaEntry()?.let(media::add)
            }
        }
        return AccountFavoriteSnapshot(
            serverMediaIds = ids,
            complete = items.length() < boundedLimit,
            media = media,
        )
    }

    override suspend fun accountProgress(
        expectedNamespace: String,
        cursor: String,
        limit: Int,
        knownRevision: String?,
    ): AccountProgressPage {
        val boundedLimit = limit.coerceIn(1, MAX_ACCOUNT_PROGRESS_PAGE_SIZE)
        val access = accountCatalogAccess
            ?: throw ProviderException("Signed-in progress requires account authorization")
        if (
            !expectedNamespace.isAccountPersonalizationNamespace() ||
            !accountCapabilityMatches(access, expectedNamespace)
        ) {
            throw StaleAccountGenerationException()
        }
        val query = buildMap {
            put("snapshot", "1")
            if (cursor.isEmpty() && knownRevision != null) put("known_revision", knownRevision)
            put("limit", boundedLimit.toString())
            cursor.takeIf(String::isNotBlank)?.let { put("cursor", it) }
        }
        val response = access.get(
            UrlTools.appendQuery("$base/v1/me/progress", query),
            expectedNamespace = expectedNamespace,
        ) ?: throw ProviderException("Signed-in progress target is not trusted")
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        val root = JSONObject(response.body)
        if (root.has("profile_id")) {
            throw ProviderException("Signed-in progress returned a legacy profile field")
        }
        val revision = root.string("snapshot_revision").takeIf { it.matches(Regex("[a-f0-9]{64}")) }
        if (root.optBoolean("unchanged", false)) {
            if (cursor.isNotEmpty() || revision == null || revision != knownRevision) {
                throw ProviderException("Invalid unchanged progress snapshot")
            }
            return AccountProgressPage(emptyList(), "", revision, unchanged = true)
        }
        val items = root.optJSONArray("items")
            ?: throw ProviderException("Signed-in progress response omitted items")
        if (items.length() > boundedLimit) {
            throw ProviderException("Signed-in progress response exceeded its requested limit")
        }
        val seenMediaIds = hashSetOf<String>()
        val seenLocalMediaIds = hashSetOf<String>()
        val parsed = buildList {
            repeat(items.length()) { index ->
                val item = items.optJSONObject(index)
                    ?: throw ProviderException("Signed-in progress contains a malformed item")
                val serverMediaId = item.string("media_id")
                if (!serverMediaId.isSafeAccountMediaId() || !seenMediaIds.add(serverMediaId)) {
                    throw ProviderException("Signed-in progress contains an invalid media id")
                }
                val identity = LocalMediaId.parse(serverMediaId)
                    ?.takeIf {
                        it.remoteId.isNotBlank() &&
                            (
                                it.type == ContentType.MOVIE ||
                                    it.type == ContentType.EPISODE ||
                                    it.type == ContentType.SERIES
                                )
                    }
                    ?: throw ProviderException("Signed-in progress contains an unsupported media id")
                item.string("media_type").takeIf(String::isNotBlank)?.let { declaredType ->
                    if (!declaredType.equals(identity.type.name, ignoreCase = true)) {
                        throw ProviderException("Signed-in progress media type does not match its id")
                    }
                }
                val localMediaId = stableMediaId(profile.id, identity.type, identity.remoteId)
                if (!seenLocalMediaIds.add(localMediaId)) {
                    throw ProviderException("Signed-in progress contains colliding media ids")
                }
                val progress = item.toProgress(localMediaId)
                    ?: throw ProviderException("Signed-in progress contains an invalid timestamp")
                if (progress.eventId.isBlank()) {
                    throw ProviderException("Signed-in progress contains an invalid event id")
                }
                add(RemoteWatchProgress(serverMediaId, progress))
            }
        }
        val nextCursor = root.string("next_cursor")
        if (nextCursor.length > MAX_ACCOUNT_PROGRESS_CURSOR_LENGTH) {
            throw ProviderException("Signed-in progress cursor is invalid")
        }
        return AccountProgressPage(parsed, nextCursor, revision)
    }

    override suspend fun pushSubtitlePreference(
        serverMediaId: String,
        preference: SubtitlePreference,
        expectedNamespace: String,
    ): RemoteSubtitlePreference {
        require(serverMediaId.isSafeAccountMediaId())
        require(preference.namespace == expectedNamespace)
        require(preference.isAccountSyncable()) { "Subtitle preference cannot be synchronized safely" }
        val access = accountAccessForSubtitlePreferences(expectedNamespace)
        val response = access.sendJson(
            url = "$base/v1/me/subtitle-preferences/${UrlTools.encodePathSegment(serverMediaId)}",
            method = "PUT",
            body = preference.toAccountSubtitlePreferenceJson().toString(),
            expectedNamespace = expectedNamespace,
        ) ?: throw ProviderException("Signed-in subtitle preferences target is not trusted")
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        return parseAccountSubtitlePreference(
            root = JSONObject(response.body).optJSONObject("preference") ?: JSONObject(response.body),
            expectedNamespace = expectedNamespace,
            fallbackServerMediaId = serverMediaId,
        )
    }

    override suspend fun subtitlePreferences(
        expectedNamespace: String,
        limit: Int,
    ): List<RemoteSubtitlePreference> {
        val boundedLimit = limit.coerceIn(1, MAX_ACCOUNT_SUBTITLE_PREFERENCES)
        val access = accountAccessForSubtitlePreferences(expectedNamespace)
        val response = access.get(
            UrlTools.appendQuery(
                "$base/v1/me/subtitle-preferences",
                mapOf("limit" to boundedLimit.toString()),
            ),
            expectedNamespace,
        ) ?: throw ProviderException("Signed-in subtitle preferences target is not trusted")
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        val root = JSONObject(response.body)
        if (root.has("profile_id")) {
            throw ProviderException("Signed-in subtitle preferences returned a legacy profile field")
        }
        val items = root.optJSONArray("items")
            ?: throw ProviderException("Signed-in subtitle preferences response omitted items")
        if (items.length() > boundedLimit) {
            throw ProviderException("Signed-in subtitle preferences exceeded their requested limit")
        }
        return buildList {
            repeat(items.length()) { index ->
                val item = items.optJSONObject(index)
                    ?: throw ProviderException("Signed-in subtitle preferences contain a malformed item")
                if (!item.optBoolean("removed")) {
                    add(parseAccountSubtitlePreference(item, expectedNamespace))
                }
            }
        }
    }

    override suspend fun startSubtitleTranslation(
        request: SubtitleTranslationRequest,
        expectedNamespace: String,
    ): SubtitleTranslation {
        require(request.serverMediaId.isSafeAccountMediaId())
        val access = accountAccessForSubtitlePreferences(expectedNamespace)
        val response = access.sendJson(
            url = "$base/v1/me/subtitle-translations",
            method = "POST",
            body = request.toJson().toString(),
            expectedNamespace = expectedNamespace,
        ) ?: throw ProviderException("Signed-in subtitle translation target is not trusted")
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        return parseSubtitleTranslationResponse(response.body)
    }

    override suspend fun subtitleTranslation(id: String, expectedNamespace: String): SubtitleTranslation {
        require(isValidSubtitleTranslationId(id))
        val access = accountAccessForSubtitlePreferences(expectedNamespace)
        val response = access.get("$base/v1/me/subtitle-translations/$id", expectedNamespace)
            ?: throw ProviderException("Signed-in subtitle translation target is not trusted")
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        return parseSubtitleTranslationResponse(response.body).also {
            if (it.id != id) throw ProviderException("Subtitle translation response named another translation")
        }
    }

    override suspend fun subtitleTranslationContent(id: String, expectedNamespace: String): String {
        require(isValidSubtitleTranslationId(id))
        val access = accountAccessForSubtitlePreferences(expectedNamespace)
        val response = access.get("$base/v1/me/subtitle-translations/$id/content", expectedNamespace)
            ?: throw ProviderException("Signed-in subtitle translation target is not trusted")
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        return response.body
    }

    override suspend fun savedSubtitleTranslations(
        serverMediaId: String,
        targetLanguage: String,
        expectedNamespace: String,
    ): List<SubtitleTranslation> {
        require(serverMediaId.isSafeAccountMediaId())
        val access = accountAccessForSubtitlePreferences(expectedNamespace)
        val query = buildMap {
            put("media_id", serverMediaId)
            targetLanguage.takeIf(String::isNotBlank)?.let { put("target_language", it) }
        }
        val response = access.get(UrlTools.appendQuery("$base/v1/me/subtitle-translations", query), expectedNamespace)
            ?: throw ProviderException("Signed-in subtitle translation target is not trusted")
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        return parseSubtitleTranslationList(response.body)
    }

    override suspend fun translateSubtitleCues(
        request: SubtitleCueTranslationRequest,
        expectedNamespace: String,
    ): SubtitleCueTranslations {
        require(request.serverMediaId.isSafeAccountMediaId())
        val access = accountAccessForSubtitlePreferences(expectedNamespace)
        val response = access.sendJson(
            url = "$base/v1/me/subtitle-translations/cues",
            method = "POST",
            body = request.toJson().toString(),
            expectedNamespace = expectedNamespace,
        ) ?: throw ProviderException("Signed-in subtitle translation target is not trusted")
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        return parseSubtitleCueTranslations(response.body)
    }

    override suspend fun savedSubtitleCueTranslations(
        serverMediaId: String,
        trackKey: String,
        targetLanguage: String,
        expectedNamespace: String,
    ): SubtitleCueTranslations {
        require(serverMediaId.isSafeAccountMediaId())
        val access = accountAccessForSubtitlePreferences(expectedNamespace)
        val query = mapOf("media_id" to serverMediaId, "track_key" to trackKey, "target_language" to targetLanguage)
        val response = access.get(UrlTools.appendQuery("$base/v1/me/subtitle-translations/cues", query), expectedNamespace)
            ?: throw ProviderException("Signed-in subtitle translation target is not trusted")
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        return parseSubtitleCueTranslations(response.body)
    }

    override suspend fun hiddenChannelPreferences(
        expectedNamespace: String,
        cursor: String,
        limit: Int,
    ): AccountHiddenChannelPage {
        val boundedLimit = limit.coerceIn(1, MAX_ACCOUNT_HIDDEN_CHANNELS)
        require(cursor.length <= MAX_ACCOUNT_HIDDEN_CHANNEL_CURSOR_LENGTH) {
            "Hidden-channel cursor is invalid"
        }
        val access = accountCatalogAccess
            ?: throw ProviderException("Signed-in hidden channels require account authorization")
        if (
            !expectedNamespace.isAccountPersonalizationNamespace() ||
            !accountCapabilityMatches(access, expectedNamespace)
        ) {
            throw StaleAccountGenerationException()
        }
        val query = buildMap {
            put("limit", boundedLimit.toString())
            cursor.takeIf(String::isNotBlank)?.let { put("cursor", it) }
        }
        val response = access.get(
            UrlTools.appendQuery(
                "$base/v1/me/hidden-channels",
                query,
            ),
            expectedNamespace,
        ) ?: throw ProviderException("Signed-in hidden-channel target is not trusted")
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        val root = JSONObject(response.body)
        if (root.has("profile_id")) {
            throw ProviderException("Signed-in hidden channels returned a legacy profile field")
        }
        val items = root.optJSONArray("items")
            ?: throw ProviderException("Signed-in hidden-channel response omitted items")
        if (items.length() > boundedLimit) {
            throw ProviderException("Signed-in hidden channels exceeded their requested limit")
        }
        val seenMediaIds = hashSetOf<String>()
        val parsed = buildList(items.length()) {
            repeat(items.length()) { index ->
                val item = items.optJSONObject(index)
                    ?: throw ProviderException("Signed-in hidden channels contain a malformed item")
                val serverMediaId = item.string("media_id")
                if (!serverMediaId.isSafeAccountMediaId() || !seenMediaIds.add(serverMediaId)) {
                    throw ProviderException("Signed-in hidden channels contain an invalid media id")
                }
                val changedAt = item.instantMillis("changed_at")
                    ?: throw ProviderException("Signed-in hidden channel omitted changed_at")
                val eventId = item.string("event_id")
                if (!eventId.isSafeAccountEventId()) {
                    throw ProviderException("Signed-in hidden channel contains an invalid event id")
                }
                if (!item.has("hidden")) {
                    throw ProviderException("Signed-in hidden channel omitted hidden")
                }
                add(
                    RemoteHiddenChannelPreference(
                        serverMediaId = serverMediaId,
                        hidden = item.getBoolean("hidden"),
                        changedAt = changedAt,
                        eventId = eventId,
                    ),
                )
            }
        }
        val nextCursor = root.string("next_cursor")
        if (nextCursor.length > MAX_ACCOUNT_HIDDEN_CHANNEL_CURSOR_LENGTH) {
            throw ProviderException("Signed-in hidden-channel cursor is invalid")
        }
        return AccountHiddenChannelPage(parsed, nextCursor)
    }

    override suspend fun pushVideoTrackObservation(
        serverMediaId: String,
        width: Int,
        height: Int,
        expectedNamespace: String,
        source: String,
        audio: List<MeasuredAudioTrack>?,
        subtitles: List<MeasuredSubtitleTrack>?,
    ) {
        require(serverMediaId.isSafeAccountMediaId())
        require(width in 1..MAX_VIDEO_DIMENSION && height in 1..MAX_VIDEO_DIMENSION)
        require(source.isEmpty() || source in setOf("MEDIA3_MANIFEST", "MEDIA3_SINGLE_RENDITION", MEDIA3_HEADER_READ_SOURCE))
        val body = JSONObject().put("width", width).put("height", height)
        if (source.isNotEmpty()) body.put("source", source)
        // Omitted lists are unknown and keep what the catalog stored; [] was measured as none.
        audio?.let { body.put("audio", it.take(MAX_OBSERVED_TRACKS).audioTracksJson()) }
        subtitles?.let { body.put("subtitles", it.take(MAX_OBSERVED_TRACKS).subtitleTracksJson()) }
        val root = if (expectedNamespace == LEGACY_PERSONALIZATION_NAMESPACE) {
            JSONObject(
                cancellableJson(
                    path = "/v1/video-observations/${UrlTools.encodePathSegment(serverMediaId)}",
                    method = "PUT",
                    body = body,
                ),
            )
        } else {
            val access = accountAccessForVideoObservations(expectedNamespace)
            val response = access.sendJson(
                url = "$base/v1/me/video-observations/${UrlTools.encodePathSegment(serverMediaId)}",
                method = "PUT",
                body = body.toString(),
                expectedNamespace = expectedNamespace,
            ) ?: throw ProviderException("Signed-in video observation target is not trusted")
            if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
                throw StaleAccountGenerationException()
            }
            JSONObject(response.body)
        }
        val metadata = root.optJSONObject("video_metadata")
            ?: throw ProviderException("Signed-in video observation response omitted metadata")
        if (
            root.string("media_id") != serverMediaId ||
            metadata.intOrNull("width") !in 1..MAX_VIDEO_DIMENSION ||
            metadata.intOrNull("height") !in 1..MAX_VIDEO_DIMENSION ||
            (metadata.string("source") != "MEDIA3_MANIFEST" &&
                (metadata.intOrNull("width") != width || metadata.intOrNull("height") != height)) ||
            metadata.string("source") !in TRUSTED_VIDEO_OBSERVATION_SOURCES
        ) {
            throw ProviderException("Signed-in video observation response violated the account contract")
        }
    }

    private fun accountAccessForSubtitlePreferences(expectedNamespace: String): AccountCatalogAccess {
        val access = accountCatalogAccess
            ?: throw ProviderException("Signed-in subtitle preferences require account authorization")
        if (
            !expectedNamespace.isAccountPersonalizationNamespace() ||
            !accountCapabilityMatches(access, expectedNamespace)
        ) {
            throw StaleAccountGenerationException()
        }
        return access
    }

    private fun accountAccessForVideoObservations(expectedNamespace: String): AccountCatalogAccess {
        val access = accountCatalogAccess
            ?: throw ProviderException("Video observations require account authorization")
        if (
            !expectedNamespace.isAccountPersonalizationNamespace() ||
            !accountCapabilityMatches(access, expectedNamespace)
        ) {
            throw StaleAccountGenerationException()
        }
        return access
    }

    private fun parseAccountSubtitlePreference(
        root: JSONObject,
        expectedNamespace: String,
        fallbackServerMediaId: String = "",
    ): RemoteSubtitlePreference {
        if (root.has("profile_id")) {
            throw ProviderException("Signed-in subtitle preference returned a legacy profile field")
        }
        val serverMediaId = root.string("media_id").ifBlank { fallbackServerMediaId }
        if (!serverMediaId.isSafeAccountMediaId()) {
            throw ProviderException("Signed-in subtitle preference contains an invalid media id")
        }
        val selection = root.optJSONObject("selection")
            ?: throw ProviderException("Signed-in subtitle preference omitted selection")
        val kind = runCatching {
            SubtitlePreferenceKind.valueOf(selection.string("kind").uppercase(Locale.ROOT))
        }.getOrElse { throw ProviderException("Signed-in subtitle preference contains an invalid kind") }
        val selector = selection.optJSONObject("embedded")
        val openSubtitles = selection.optJSONObject("open_subtitles")
        val track = if (kind == SubtitlePreferenceKind.EMBEDDED) {
            selector?.let {
                SubtitleTrackDescriptor(
                    trackId = it.string("track_id"),
                    language = it.string("language"),
                    label = it.string("label"),
                    mimeType = it.string("mime_type"),
                    roleFlags = it.optInt("role_flags"),
                    selectionFlags = it.optInt("selection_flags"),
                    accessibilityChannel = it.optInt("accessibility_channel", -1),
                )
            } ?: throw ProviderException("Embedded subtitle preference omitted its selector")
        } else {
            null
        }
        val changedAt = root.instantMillis("changed_at")
            ?: throw ProviderException("Signed-in subtitle preference omitted changed_at")
        val eventId = root.string("event_id")
        if (eventId.isBlank()) throw ProviderException("Signed-in subtitle preference omitted event_id")
        val external = openSubtitles ?: JSONObject()
        val remote = RemoteSubtitlePreference(
            serverMediaId = serverMediaId,
            preference = SubtitlePreference(
                namespace = expectedNamespace,
                mediaId = serverMediaId,
                kind = kind,
                track = track,
                resultId = external.string("subtitle_id"),
                fileId = external.optLong("file_id"),
                language = external.string("language"),
                label = external.string("label"),
                format = external.string("format").takeIf(String::isNotBlank)?.let {
                    runCatching { SubtitleFormat.valueOf(it.uppercase(Locale.ROOT)) }.getOrNull()
                },
                delayMs = root.optLong("delay_ms"),
                changedAt = changedAt,
                eventId = eventId,
            ),
        )
        if (!remote.preference.isAccountSyncable()) {
            throw ProviderException("Signed-in subtitle preference contains an unsupported selector")
        }
        return remote
    }

    private fun SubtitlePreference.toAccountSubtitlePreferenceJson(): JSONObject = JSONObject()
        .put(
            "selection",
            toAccountSelectionJson(),
        )
        .put("delay_ms", delayMs)
        .put("changed_at", changedAt.isoInstant())
        .put("event_id", eventId)

    override suspend fun resolvePlayback(entry: MediaEntry, program: Program?): PlaybackSpec {
        if (trustedAccountCatalog) {
            requireCatalogAccountCurrent(checkNotNull(accountCatalogAccess))
            val owner = entry.metadata[METADATA_ACCOUNT_NAMESPACE]
            if (catalogNamespace != null && owner != catalogOwnerNamespace) throw StaleAccountGenerationException()
            if (owner != null && owner != (catalogOwnerNamespace ?: LEGACY_PERSONALIZATION_NAMESPACE)) {
                throw StaleAccountGenerationException()
            }
        }
        if (program != null) return resolveArchivePlayback(entry, program)
        val playable = if (entry.type == ContentType.MOVIE && entry.streamUrl.isBlank() &&
            entry.catalogExactWorkContext() != null) {
            val fresh = fetchServerMedia(serverMediaId(entry)) ?: error("Media item is no longer available")
            if (!compatibleExactMediaWorkSnapshot(entry.exactMediaWorkIdentity(), fresh.exactMediaWorkIdentity())) {
                throw PlaybackProgressSourceChangedException()
            }
            fresh
        } else entry
        val uri = playable.streamUrl.ifBlank {
            if (playable.type == ContentType.SERIES) error("Series must be opened through an episode")
            else error("Media item has no playback URL")
        }
        return PlaybackSpec(
            mediaId = playable.id,
            title = playable.name,
            subtitle = "",
            uri = uri,
            artworkUri = playable.logoUrl,
            mimeType = UrlTools.playbackMimeType(uri, playable.containerExtension),
            headers = playable.headers,
            isLive = playable.isLive,
            startPositionMs = entry.resumePositionMs,
            startOverAvailable = playable.isLive && playable.hasCatchup &&
                playable.metadata[METADATA_SERVER_HAS_CATCHUP] == true.toString(),
        )
    }

    override fun supportsProgramArchivePlayback(entry: MediaEntry, program: Program): Boolean =
        entry.metadata[METADATA_SERVER_HAS_CATCHUP] == true.toString() && entry.archiveCovers(program)

    /**
     * The catalog builds the provider timeshift URL: it knows the provider timezone and validates
     * the archive window. A programme still on air plays from its start towards the live edge.
     */
    private suspend fun resolveArchivePlayback(entry: MediaEntry, program: Program): PlaybackSpec {
        if (!supportsProgramArchivePlayback(entry, program)) programArchiveUnavailable()
        // Guide times carry the device EPG offset; the archive is addressed in provider time.
        val offsetMs = epgOffsetMinutes * 60_000L
        val root = try {
            JSONObject(
                cancellableText(
                    "/v1/media/${UrlTools.encode(serverMediaId(entry))}/catchup",
                    mapOf(
                        "start" to (program.startAt - offsetMs).toString(),
                        "end" to (program.endAt - offsetMs).toString(),
                    ),
                ),
            )
        } catch (error: HttpException) {
            when (error.statusCode) {
                404, 409 -> programArchiveUnavailable()
                503 -> throw ProviderException("Catch-up is briefly unavailable. Try again in a minute.")
                else -> throw error
            }
        }
        val uri = root.string("stream_url").ifBlank { throw ProviderException("The catalog returned no catch-up stream") }
        return PlaybackSpec(
            mediaId = entry.id,
            title = entry.name,
            subtitle = program.title,
            uri = uri,
            artworkUri = entry.logoUrl,
            mimeType = UrlTools.playbackMimeType(uri, root.string("container_extension").ifBlank { "ts" }),
            headers = entry.headers + root.stringMap("headers"),
            isLive = false,
        )
    }

    override suspend fun seriesDetails(entry: MediaEntry): SeriesDetails = fetchSeriesDetails(entry, false)

    override suspend fun refreshSeriesDetails(entry: MediaEntry): SeriesDetails = fetchSeriesDetails(entry, true)

    private suspend fun fetchSeriesDetails(entry: MediaEntry, refresh: Boolean): SeriesDetails {
        val serverId = serverMediaId(entry)
        val root = JSONObject(cancellableText("/v1/media/${UrlTools.encode(serverId)}/episodes",
            if (refresh) mapOf("refresh" to "true") else emptyMap()))
        val currentRoot = verifiedEpisodeRoot(root, entry, serverId)
        val episodes = root.optJSONArray("items").orEmptyArray().objects().mapIndexed { index, item ->
            item.toEpisode(currentRoot, index)
        }.toList()
        return SeriesDetails(currentRoot, episodes.groupBy(Episode::seasonNumber).toSortedMap())
    }

    /** Modern responses bind URLs to their same-read root; old servers get one bounded root read. */
    private suspend fun verifiedEpisodeRoot(response: JSONObject, selected: MediaEntry, serverId: String): MediaEntry {
        val context = response.optJSONObject("exact_work")
        if (response.has("exact_work") && !response.isNull("exact_work") && context == null) {
            throw ProviderException("Episode response has malformed current-series evidence")
        }
        val current = context?.toExactWorkRoot(serverId)
            ?: fetchServerMedia(serverId)
            ?: throw ProviderException("Series is no longer available")
        val expectedRevision = selected.catalogExactWorkContext()?.revision
        val currentRevision = current.catalogExactWorkContext()?.revision
        if (current.id != selected.id || current.providerId != selected.providerId ||
            current.type != ContentType.SERIES || current.remoteId != selected.remoteId ||
            current.metadata[METADATA_SERVER_ID] != serverId ||
            current.metadata[METADATA_SERVER_PROVIDER_ID] != serverId.substringBefore(':') ||
            selected.metadata[METADATA_SERVER_PROVIDER_ID]?.toLongOrNull()
                ?.let { it != serverId.substringBefore(':').toLongOrNull() } == true ||
            !compatibleExactMediaWorkSnapshot(selected.exactMediaWorkIdentity(), current.exactMediaWorkIdentity()) ||
            (expectedRevision != null && currentRevision != null && currentRevision < expectedRevision)) {
            throw ProviderException("Episode response changed its selected series")
        }
        // The evidence DTO has no playback/display fields. Keep the selected offer's own fields.
        return selected.copy(year = current.year ?: selected.year, locked = current.locked,
            metadata = selected.metadata + current.metadata)
    }

    override suspend fun mediaSegments(entry: MediaEntry): List<MediaSegment> {
        if (entry.type != ContentType.EPISODE) return emptyList()
        val serverId = serverMediaId(entry)
        val root = JSONObject(cancellableText("/v1/media/${UrlTools.encode(serverId)}/segments"))
        return root.optJSONArray("items").toMediaSegments()
    }

    override suspend fun programs(entry: MediaEntry, fromAt: Long, toAt: Long): List<Program> {
        if (!entry.isLive) return emptyList()
        val serverId = serverMediaId(entry)
        val root = JSONObject(
            cancellableText(
                "/v1/media/${UrlTools.encode(serverId)}/programs",
                mapOf("limit" to PROGRAM_LIMIT.toString(), "source" to PROGRAM_SOURCE),
            ),
        )
        return root.optJSONArray("items")
            .orEmptyArray()
            .objects()
            .mapIndexedNotNull { index, item -> item.toProgram(entry, index, fromAt, toAt) }
            .sortedBy(Program::startAt)
            .toList()
    }

    /**
     * What is on now and next on many live channels, read from the catalog's imported guide in one
     * request per batch of up to [NOW_NEXT_BATCH_SIZE] channels that keeps the URL short. An older catalog answers 404 and one without a
     * current guide 503; callers then read [programs] per channel.
     */
    override suspend fun nowNextPrograms(entries: List<MediaEntry>): Map<String, List<Program>> {
        val byServerId = LinkedHashMap<String, MediaEntry>()
        entries.filter(MediaEntry::isLive).distinctBy(MediaEntry::id).forEach { entry ->
            byServerId.putIfAbsent(serverMediaId(entry), entry)
        }
        val out = HashMap<String, List<Program>>()
        nowNextBatches(byServerId.keys.toList(), UrlTools::encode).forEach { ids ->
            val raw = cancellableText("/v1/media/now-next", mapOf("ids" to ids.joinToString(",")))
            parseNowNextResponse(raw) { program, serverId, index ->
                byServerId[serverId]?.let { entry -> program.toProgram(entry, index, Long.MIN_VALUE, Long.MAX_VALUE) }
            }.forEach { (serverId, programs) ->
                byServerId[serverId]?.let { entry -> out[entry.id] = programs }
            }
        }
        return out
    }

    override suspend fun liveDirectory(includeLocked: Boolean): LiveDirectory? {
        val raw = liveDirectoryText("/v1/live/directory", mapOf("include_locked" to includeLocked.toString()))
            ?: return null
        val root = JSONObject(raw)
        val regions = root.optJSONArray("regions").orEmptyArray().objects().mapNotNull { region ->
            val id = region.string("id").trim()
            if (id.isEmpty()) return@mapNotNull null
            val genres = region.optJSONObject("genres")?.let { counts ->
                buildMap { counts.keys().forEach { key -> put(key, counts.optInt(key).coerceAtLeast(0)) } }
            }.orEmpty()
            LiveRegion(
                id = id,
                name = region.string("name").ifBlank { id },
                flag = region.string("flag"),
                channels = region.optInt("channels").coerceAtLeast(0),
                genres = genres,
            )
        }.toList()
        val genres = root.optJSONArray("genres").orEmptyArray().objects().mapNotNull { genre ->
            val id = genre.string("id").trim()
            if (id.isEmpty()) null else LiveGenre(id, genre.string("name").ifBlank { id })
        }.toList()
        return LiveDirectory(profile.id, root.string("version"), regions, genres)
    }

    override suspend fun liveChannels(
        region: String,
        genre: String?,
        cursor: String?,
        limit: Int,
        includeLocked: Boolean,
    ): LiveChannelPage? {
        val query = linkedMapOf(
            "region" to region,
            "limit" to limit.coerceIn(1, LIVE_CHANNEL_PAGE_LIMIT).toString(),
            "include_locked" to includeLocked.toString(),
        )
        genre?.takeIf(String::isNotBlank)?.let { query["genre"] = it }
        cursor?.takeIf(String::isNotBlank)?.let { query["cursor"] = it }
        val raw = liveDirectoryText("/v1/live/channels", query) ?: return null
        val root = JSONObject(raw)
        val items = root.optJSONArray("items").orEmptyArray().objects().mapNotNull { it.toLiveChannel() }.toList()
        return LiveChannelPage(
            providerId = profile.id,
            version = root.string("version"),
            items = items,
            nextCursor = root.string("next_cursor").takeIf(String::isNotBlank),
            total = root.optInt("total", items.size).coerceAtLeast(items.size),
        )
    }

    override suspend fun liveChannelsForMedia(entries: List<MediaEntry>, includeLocked: Boolean): List<LiveChannel>? {
        val byServerId = LinkedHashMap<String, MediaEntry>()
        entries.filter { it.isLive && it.providerId == profile.id }.forEach { entry ->
            byServerId.putIfAbsent(serverMediaId(entry), entry)
        }
        if (byServerId.isEmpty()) return emptyList()
        val out = ArrayList<LiveChannel>()
        val seen = HashSet<String>()
        for (batch in byServerId.keys.chunked(LIVE_CHANNEL_LOOKUP_LIMIT)) {
            val raw = liveDirectoryText(
                "/v1/live/channels",
                mapOf("media_ids" to batch.joinToString(","), "include_locked" to includeLocked.toString()),
            ) ?: return null
            JSONObject(raw).optJSONArray("items").orEmptyArray().objects().forEach { item ->
                val channel = item.toLiveChannel(byServerId) ?: return@forEach
                if (seen.add(channel.id)) out += channel
            }
        }
        return out
    }

    override suspend fun liveChannel(id: String): LiveChannel? {
        val raw = try {
            liveDirectoryText("/v1/live/channels/" + UrlTools.encodePathSegment(id), emptyMap())
        } catch (error: HttpException) {
            if (error.statusCode == 404) return null
            throw error
        } ?: return null
        return JSONObject(raw).toLiveChannel()
    }

    /** `GET /v1/genres`; null when this catalog predates genre browsing. */
    override suspend fun mediaGenres(type: ContentType, includeLocked: Boolean): List<MediaGenre>? {
        if (type != ContentType.MOVIE && type != ContentType.SERIES) return emptyList()
        val raw = try {
            cancellableText("/v1/genres", mapOf("type" to type.name, "include_locked" to includeLocked.toString()))
        } catch (error: HttpException) {
            if (error.statusCode in LIVE_DIRECTORY_ABSENT_STATUSES && error.errorCode == null) return null
            throw error
        }
        return parseCatalogGenres(JSONObject(raw))
    }

    /** `GET /v1/media?genre=`: the catalog lists each title once, as its best copy. */
    override suspend fun genreMediaPage(
        type: ContentType,
        genre: String,
        cursor: String,
        pageSize: Int,
        includeLocked: Boolean,
        sort: SortMode,
    ): RemoteMediaPage {
        if (genre.isBlank() || pageSize <= 0) return RemoteMediaPage(emptyList(), "", null)
        val params = mediaPageQuery(
            type = type,
            cursor = cursor,
            categoryRemoteId = null,
            query = "",
            pageSize = pageSize,
            includeLocked = includeLocked,
            includeStale = false,
            sort = sort,
        )
        params["genre"] = genre
        val page = parseMediaPage(cancellableText("/v1/media", params))
        return RemoteMediaPage(page.items, page.nextCursor, page.catalogGeneration)
    }

    /** Null when this catalog predates the live directory; other failures propagate. */
    private suspend fun liveDirectoryText(path: String, query: Map<String, String>): String? = try {
        cancellableText(path, query)
    } catch (error: HttpException) {
        if (error.statusCode in LIVE_DIRECTORY_ABSENT_STATUSES && error.errorCode == null) null else throw error
    }

    private fun JSONObject.toLiveChannel(matchedByServerId: Map<String, MediaEntry> = emptyMap()): LiveChannel? {
        val id = string("id").trim()
        if (id.isEmpty()) return null
        val streams = optJSONArray("streams").orEmptyArray().objects()
            .mapNotNull { it.toMediaEntry() }
            .filter(MediaEntry::isLive)
            .distinctBy(MediaEntry::id)
            .toList()
        val guideEntry = streams.firstOrNull() ?: return null
        val programs = listOfNotNull(optJSONObject("now"), optJSONObject("next"))
            .mapIndexedNotNull { index, program -> program.toProgram(guideEntry, index, Long.MIN_VALUE, Long.MAX_VALUE) }
            .distinctBy { it.startAt }
            .sortedBy(Program::startAt)
        val matchedServerId = string("matched_media_id")
        val matched = matchedServerId.takeIf(String::isNotBlank)?.let { serverId ->
            matchedByServerId[serverId]?.id
                ?: streams.firstOrNull { it.metadata[METADATA_SERVER_ID] == serverId }?.id
        }
        return LiveChannel(
            id = id,
            providerId = profile.id,
            name = string("name").ifBlank { guideEntry.name },
            region = string("region"),
            genre = string("genre"),
            kind = string("kind"),
            timeshift = optBoolean("timeshift"),
            logoUrl = string("logo_url"),
            streams = streams,
            streamCount = optInt("stream_count", streams.size).coerceAtLeast(streams.size),
            matchedMediaId = matched,
            programs = programs,
        )
    }

    private suspend fun forEachMediaPageCancellable(
        total: Int,
        initialGeneration: Long?,
        progress: (phase: String, current: Int, total: Int) -> Unit,
        onEntry: (MediaEntry) -> Unit,
    ) {
        var loaded = 0
        var generation = initialGeneration
        for (type in listOf(ContentType.LIVE, ContentType.MOVIE, ContentType.SERIES)) {
            val paging = CatalogPageTraversal(generation)
            var cursor = ""
            do {
                currentCoroutineContext().ensureActive()
                val page = cancellableMediaPage(type = type, cursor = cursor)
                paging.accept(page.nextCursor, page.catalogGeneration, page.items.size)
                page.items.forEach { entry ->
                    currentCoroutineContext().ensureActive()
                    onEntry(entry)
                    loaded++
                }
                progress("Loading ${type.serverLabel()} from server", loaded, total)
                cursor = page.nextCursor
            } while (cursor.isNotBlank())
            generation = paging.catalogGeneration
        }
    }

    private suspend fun status(): ServerStatus {
        val root = JSONObject(cancellableText("/v1/status"))
        val provider = root.optJSONObject("provider")
        val countsJson = root.optJSONObject("counts") ?: JSONObject()
        val counts = ContentType.entries
            .filter { it != ContentType.EPISODE }
            .associateWith { type -> countsJson.optLong(type.name).coerceAtLeast(0L) }
        return ServerStatus(
            providerId = provider?.longOrNull("id"),
            providerName = provider?.string("name").orEmpty(),
            counts = counts,
            subscription = (root.optJSONObject("subscription") ?: root.optJSONObject("provider_account"))
                ?.let { account -> account.subscriptionSummary(expiresAt = account.instantMillis("expires_at")) }
                .orEmpty(),
            maxConnections = root.providerAccountConnectionLimit(),
        )
    }

    override suspend fun connectionLimit(): Int? = status().maxConnections

    private suspend fun mediaPages(
        type: ContentType?,
        categoryRemoteId: String?,
        categoryPrefix: String? = null,
        guideOnly: Boolean = false,
        query: String,
        limit: Int,
        includeLocked: Boolean,
        includeStale: Boolean,
        sort: SortMode = SortMode.PROVIDER_ORDER,
    ): RemoteMediaSnapshot {
        var staleCursorRestarts = 0
        while (true) {
            try {
                val output = mutableListOf<MediaEntry>()
                var cursor = ""
                val paging = CatalogPageTraversal()
                do {
                    currentCoroutineContext().ensureActive()
                    val page = cancellableMediaPage(
                        type = type,
                        cursor = cursor,
                        categoryRemoteId = categoryRemoteId,
                        categoryPrefix = categoryPrefix,
                        guideOnly = guideOnly,
                        query = query,
                        pageSize = (limit - output.size).coerceIn(1, PAGE_SIZE),
                        includeLocked = includeLocked,
                        includeStale = includeStale,
                        sort = sort,
                    )
                    paging.accept(page.nextCursor, page.catalogGeneration, page.items.size)
                    output += page.items
                    cursor = page.nextCursor
                } while (cursor.isNotBlank() && output.size < limit)
                return RemoteMediaSnapshot(output.take(limit), paging.catalogGeneration)
            } catch (error: HttpException) {
                val snapshotChanged = error.statusCode == 409 && error.errorCode == STALE_CURSOR_ERROR_CODE
                if (!snapshotChanged || staleCursorRestarts >= MAX_STALE_CURSOR_RESTARTS) throw error
                staleCursorRestarts++
            }
        }
    }

    private suspend fun cancellableMediaPage(
        type: ContentType?,
        cursor: String,
        categoryRemoteId: String? = null,
        categoryPrefix: String? = null,
        guideOnly: Boolean = false,
        query: String = "",
        pageSize: Int = PAGE_SIZE,
        includeLocked: Boolean = true,
        includeStale: Boolean = false,
        sort: SortMode = SortMode.PROVIDER_ORDER,
    ): Page<MediaEntry> {
        val params = mediaPageQuery(
            type = type,
            cursor = cursor,
            categoryRemoteId = categoryRemoteId,
            categoryPrefix = categoryPrefix,
            guideOnly = guideOnly,
            query = query,
            pageSize = pageSize,
            includeLocked = includeLocked,
            includeStale = includeStale,
            sort = sort,
        )
        return parseMediaPage(cancellableText("/v1/media", params))
    }

    private fun mediaPageQuery(
        type: ContentType?,
        cursor: String,
        categoryRemoteId: String?,
        categoryPrefix: String? = null,
        guideOnly: Boolean = false,
        query: String,
        pageSize: Int,
        includeLocked: Boolean,
        includeStale: Boolean,
        sort: SortMode,
    ): MutableMap<String, String> = linkedMapOf(
        "limit" to pageSize.coerceIn(1, PAGE_SIZE).toString(),
        "include_stale" to includeStale.toString(),
        "include_locked" to includeLocked.toString(),
    ).apply {
        type?.let { this["type"] = it.name }
        categoryRemoteId?.takeIf(String::isNotBlank)?.let { this["category_id"] = it }
        // A collection narrows browsing only; a category page or a search is never restricted by it.
        categoryPrefix?.trim()?.takeIf {
            it.isNotEmpty() && type != null && categoryRemoteId.isNullOrBlank() && query.isBlank()
        }?.let { this["category_prefix"] = it }
        query.takeIf(String::isNotBlank)?.let { this["q"] = it }
        // Only channels the catalog's imported guide lists; an older catalog ignores it.
        if (guideOnly && type == ContentType.LIVE) this["guide"] = "true"
        this["sort"] = sort.serverValue()
        if (cursor.isNotBlank()) this["cursor"] = cursor
    }

    private fun parseMediaPage(raw: String): Page<MediaEntry> {
        val root = JSONObject(raw)
        val items = root.optJSONArray("items").orEmptyArray().objects().mapNotNull { item ->
            item.toMediaEntry()
        }.toList()
        return Page(
            items = items,
            nextCursor = root.string("next_cursor"),
            catalogGeneration = root.longOrNull("catalog_generation"),
        )
    }

    private fun parseCategories(raw: JSONArray?): List<Category> =
        raw.orEmptyArray().objects().mapIndexedNotNull { index, item ->
            val contentType = item.contentTypeOrNull() ?: return@mapIndexedNotNull null
            Category(
                providerId = profile.id,
                remoteId = item.string("remote_id").ifBlank { item.string("id") },
                name = item.string("name"),
                type = contentType,
                sortOrder = item.intOrNull("sort_order") ?: index,
                hidden = item.optBoolean("hidden"),
                locked = item.optBoolean("locked"),
                groupId = item.string("group_id"),
                groupName = item.string("group_name"),
                groupSortOrder = item.intOrNull("group_sort_order"),
                prefix = item.string("prefix"),
                description = item.string("description"),
                synthetic = item.optBoolean("synthetic"),
            )
        }.toList()

    private suspend fun fetchServerMedia(serverId: String): MediaEntry? = try {
        val raw = JSONObject(cancellableText("/v1/media/${UrlTools.encode(serverId)}"))
        if (raw.has("active") && !raw.optBoolean("active")) null
        else raw.toMediaEntry() ?: throw ProviderException("Server returned an invalid media item")
    } catch (error: CancellationException) {
        throw error
    } catch (error: HttpException) {
        if (error.statusCode != 404) throw error
        null
    }

    private fun JSONObject.toMediaEntry(): MediaEntry? {
        val type = contentTypeOrNull() ?: return null
        val serverId = string("id")
        val serverProviderId = longOrNull("provider_id") ?: return null
        val remoteId = string("remote_id").ifBlank { serverId.substringAfterLast(':') }
        val health = optJSONObject("health")
        val videoObservation = trustedVideoObservation()
        val serverHasCatchup = optBoolean("has_catchup")
        val metadata = stringMap("metadata") + presentationMetadata() + externalIdMetadata() + measuredTrackMetadata() +
            technicalInfoMetadata(
                defaultScope = if (type == ContentType.SERIES) {
                    MediaTechnicalScope.EPISODE_AGGREGATE
                } else {
                    MediaTechnicalScope.MEDIA
                },
            ) + buildMap {
            if (serverId.isNotBlank()) put(METADATA_SERVER_ID, serverId)
            if (trustedAccountCatalog) {
                put(METADATA_ACCOUNT_NAMESPACE, catalogOwnerNamespace ?: LEGACY_PERSONALIZATION_NAMESPACE)
            }
            put(METADATA_SERVER_PROVIDER_ID, serverProviderId.toString())
            if (optBoolean("is_vip")) put(MEDIA_CLASSIFICATION_VIP, true.toString())
            if (serverHasCatchup) put(METADATA_SERVER_HAS_CATCHUP, true.toString())
            health?.string("status")?.takeIf(String::isNotBlank)?.let { put(METADATA_HEALTH_STATUS, it) }
            if (type == ContentType.LIVE) {
                health?.instantMillis("off_air_at")?.let { put(METADATA_LIVE_OFF_AIR_AT, it.toString()) }
                string("live_kind").takeIf(String::isNotBlank)?.let { put(METADATA_LIVE_KIND, it) }
            }
        }
        val entry = MediaEntry(
            id = stableMediaId(profile.id, type, remoteId),
            providerId = profile.id,
            remoteId = remoteId,
            type = type,
            categoryRemoteId = string("category_remote_id"),
            name = string("name").ifBlank { "${type.serverLabel()} $remoteId" },
            streamUrl = string("stream_url"),
            logoUrl = string("logo_url"),
            backdropUrl = string("backdrop_url"),
            plot = string("plot"),
            cast = string("cast"),
            director = string("director"),
            genre = string("genre"),
            releaseDate = string("release_date"),
            year = intOrNull("year"),
            rating = doubleOrNull("rating"),
            durationMs = longOrNull("duration_ms"),
            addedAt = instantMillis("added_at"),
            containerExtension = string("container_extension"),
            epgChannelId = string("epg_channel_id"),
            channelNumber = intOrNull("channel_number"),
            // The catalog resolves archive URLs through /v1/media/{id}/catchup.
            hasCatchup = serverHasCatchup && (intOrNull("catchup_days") ?: 0) > 0,
            catchupSource = string("catchup_source"),
            catchupDays = intOrNull("catchup_days") ?: 0,
            headers = stringMap("headers"),
            metadata = metadata,
            hidden = optBoolean("hidden") || (has("active") && !optBoolean("active")),
            locked = optBoolean("locked"),
            observedVideoWidth = videoObservation?.width,
            observedVideoHeight = videoObservation?.height,
            videoTrackObservedAt = videoObservation?.observedAt,
            videoTrackVerificationScope = videoObservation?.source.orEmpty(),
        )
        val exactRoot = optJSONObject("exact_work")?.toExactWorkRoot(serverId) ?: return entry
        if (exactRoot.id != entry.id || exactRoot.type != entry.type) {
            throw ProviderException("Catalog identity context crossed its root")
        }
        val result = entry.copy(metadata = entry.metadata +
            (CATALOG_EXACT_WORK_CONTEXT to exactRoot.metadata.getValue(CATALOG_EXACT_WORK_CONTEXT)))
        if (result.catalogExactWorkContext() == null) throw ProviderException("Catalog identity context contradicts its root")
        return result
    }

    private fun JSONObject.toEpisode(series: MediaEntry, index: Int, serverIdFallback: String = ""): Episode {
        val serverId = string("id").ifBlank { serverIdFallback }
        val remoteId = serverId.substringAfterLast(':').ifBlank { "$index" }
        val videoObservation = trustedVideoObservation()
        return Episode(
            id = stableMediaId(profile.id, ContentType.EPISODE, remoteId),
            providerId = profile.id,
            seriesRemoteId = string("series_remote_id").ifBlank { series.remoteId },
            seasonNumber = intOrNull("season_number") ?: 0,
            episodeNumber = intOrNull("episode_number") ?: index + 1,
            name = string("name").ifBlank { "Episode ${index + 1}" },
            streamUrl = string("stream_url"),
            containerExtension = string("container_extension"),
            plot = string("plot"),
            imageUrl = string("image_url"),
            durationMs = longOrNull("duration_ms"),
            rating = doubleOrNull("rating"),
            headers = stringMap("headers"),
            segments = optJSONArray("segments").toMediaSegments(),
            metadata = stringMap("metadata") +
                technicalInfoMetadata(defaultScope = MediaTechnicalScope.EPISODE) +
                // Optional TMDB-resolved title, air date and still sizes; absent for older servers.
                episodeExternalMetadata(this) +
                // Optional anime filler label; absent when the server has no trustworthy one.
                episodeFillerMetadata(this) + buildMap {
                if (serverId.isNotBlank()) put(METADATA_SERVER_ID, serverId)
                if (trustedAccountCatalog) {
                    put(METADATA_ACCOUNT_NAMESPACE, catalogOwnerNamespace ?: LEGACY_PERSONALIZATION_NAMESPACE)
                }
                series.metadata[METADATA_SERVER_ID]?.let { put(METADATA_PARENT_SERVER_ID, it) }
            },
            observedVideoWidth = videoObservation?.width,
            observedVideoHeight = videoObservation?.height,
            videoTrackObservedAt = videoObservation?.observedAt,
            videoTrackVerificationScope = videoObservation?.source.orEmpty(),
        )
    }

    private fun JSONObject.toFeedItem(
        sectionId: String,
        index: Int,
        feedSnapshotId: String,
        feedRevision: String,
        feedAlgorithmVersion: String,
        personalizationNamespace: String,
    ): FeedItem? {
        val episodeJson = optJSONObject("episode")
        val parentJson = optJSONObject("parent_series")
        var parent = parentJson?.toMediaEntry()
        val playable = optJSONObject("media")?.toMediaEntry()
        val episode = episodeJson?.let { episodeObject ->
            val episodeParent = parent ?: return@let null
            episodeObject.toEpisode(episodeParent, index, serverIdFallback = string("media_id"))
        }
        var media = episode?.toFeedMedia(parent ?: return null) ?: playable ?: return null
        val targetServerId = string("media_id").ifBlank { media.metadata[METADATA_SERVER_ID].orEmpty() }
        val progress = optJSONObject("progress")?.toProgress(media.id, targetServerId)
        val exactRoot = optJSONObject("exact_work")?.toExactWorkRoot(targetServerId) ?: progress?.exactWorkRoot
        if (exactRoot != null) {
            val targetRoot = parent ?: media
            if (exactRoot.id != targetRoot.id || !compatibleExactMediaWorkSnapshot(
                    exactRoot.exactMediaWorkIdentity(), targetRoot.exactMediaWorkIdentity())) {
                throw ProviderException("Continuation identity context crossed its target root")
            }
            val annotated = targetRoot.copy(metadata = targetRoot.metadata +
                (CATALOG_EXACT_WORK_CONTEXT to exactRoot.metadata.getValue(CATALOG_EXACT_WORK_CONTEXT)))
            if (parent != null) parent = annotated else media = annotated
        }
        val sourceOrigin = optJSONObject("source_origin")?.toPlaybackSourceOrigin(targetServerId)
            ?: progress?.sourceOrigin
        val continuation = runCatching {
            FeedContinuationType.valueOf(string("continuation_type").uppercase(Locale.US))
        }.getOrDefault(
            if ((progress?.positionMs ?: 0L) > 0L) FeedContinuationType.CONTINUE else FeedContinuationType.START,
        )
        val rawId = string("id").ifBlank { "$sectionId:$index:${media.id}" }
        return FeedItem(
            id = "${profile.id}:$rawId",
            continuationType = continuation,
            media = media,
            episode = episode,
            parentSeries = parent,
            progress = progress,
            reason = string("reason"),
            episodeQueue = episode?.let(::listOf).orEmpty(),
            canonicalWorkId = string("canonical_work_id"),
            offerId = string("offer_id"),
            deliveryId = string("delivery_id"),
            snapshotId = string("snapshot_id").ifBlank { feedSnapshotId },
            feedRevision = feedRevision,
            algorithmVersion = string("algorithm_version").ifBlank {
                string("model_version").ifBlank { feedAlgorithmVersion }
            },
            sectionId = string("source_section_id").ifBlank { sectionId },
            rowIndex = intOrNull("row_index")?.takeIf { it in 0..MAX_INTERACTION_POSITION },
            rank = intOrNull("rank"),
            reasonCode = enumValueOrNull<RecommendationReasonCode>(string("reason_code")),
            reasonParameters = stringMap("reason_parameters"),
            allowedActions = (optJSONArray("allowed_actions") ?: optJSONArray("allowed_feedback_actions"))
                .enumValues<RecommendationAction>(),
            personalizationNamespace = personalizationNamespace,
            sourceOrigin = sourceOrigin,
        )
    }

    private fun Episode.toFeedMedia(parent: MediaEntry): MediaEntry = MediaEntry(
        id = id,
        providerId = providerId,
        remoteId = id.substringAfter("${providerId}:episode:", id),
        type = ContentType.EPISODE,
        categoryRemoteId = parent.categoryRemoteId,
        name = name,
        streamUrl = streamUrl,
        logoUrl = imageUrl.ifBlank { parent.logoUrl },
        backdropUrl = parent.backdropUrl,
        plot = plot,
        genre = parent.genre,
        releaseDate = parent.releaseDate,
        year = parent.year,
        rating = rating,
        durationMs = durationMs,
        addedAt = parent.addedAt,
        containerExtension = containerExtension,
        headers = headers,
        metadata = parent.metadata.withoutMediaTechnicalMetadata() + mapOf(
            "series_id" to parent.id,
            "series_name" to parent.name,
            "series_remote_id" to seriesRemoteId,
            "season_number" to seasonNumber.toString(),
            "episode_number" to episodeNumber.toString(),
        ) + metadata,
        locked = parent.locked,
        resumePositionMs = resumePositionMs,
        lastPlayedAt = lastPlayedAt,
        observedVideoWidth = observedVideoWidth,
        observedVideoHeight = observedVideoHeight,
        videoTrackObservedAt = videoTrackObservedAt,
        videoTrackVerificationScope = videoTrackVerificationScope,
    )

    private fun MediaEntry.toEpisodeFromMedia(parent: MediaEntry?): Episode = Episode(
        id = id,
        providerId = providerId,
        seriesRemoteId = metadata["series_remote_id"].orEmpty(),
        seasonNumber = metadata["season_number"]?.toIntOrNull() ?: 0,
        episodeNumber = metadata["episode_number"]?.toIntOrNull() ?: 0,
        name = name,
        streamUrl = streamUrl,
        containerExtension = containerExtension,
        plot = plot,
        imageUrl = logoUrl.ifBlank { parent?.logoUrl.orEmpty() },
        durationMs = durationMs,
        rating = rating,
        headers = headers,
        metadata = metadata,
        resumePositionMs = resumePositionMs,
        lastPlayedAt = lastPlayedAt,
        observedVideoWidth = observedVideoWidth,
        observedVideoHeight = observedVideoHeight,
        videoTrackObservedAt = videoTrackObservedAt,
        videoTrackVerificationScope = videoTrackVerificationScope,
    )

    private fun JSONObject.toProgress(localMediaId: String, serverMediaId: String = string("media_id")): WatchProgress? {
        val playedAt = instantMillis("played_at") ?: return null
        val wireType = LocalMediaId.parse(serverMediaId)?.type
        if ((string("media_id").isNotBlank() && string("media_id") != serverMediaId) ||
            (string("media_type").isNotBlank() && !string("media_type").equals(wireType?.name, true))) {
            throw ProviderException("Canonical checkpoint changed its target type or id")
        }
        val rawContext = optJSONObject("exact_work")
        if (has("exact_work") && !isNull("exact_work") && rawContext == null) {
            throw ProviderException("Canonical checkpoint has malformed current-root evidence")
        }
        val root = rawContext?.toExactWorkRoot(serverMediaId)
        return WatchProgress(
            mediaId = localMediaId,
            positionMs = longOrNull("position_ms")?.coerceAtLeast(0L) ?: 0L,
            durationMs = longOrNull("duration_ms")?.coerceAtLeast(0L) ?: 0L,
            completed = optBoolean("completed"),
            playedAt = playedAt,
            eventId = string("event_id"),
            removed = optBoolean("removed"),
            sourceOrigin = optJSONObject("source_origin")?.toPlaybackSourceOrigin(serverMediaId),
            exactWorkRoot = root,
            episodeTarget = root?.let { toCanonicalEpisodeTarget(localMediaId, serverMediaId, it) },
        )
    }

    private fun JSONObject.toCanonicalEpisodeTarget(
        localMediaId: String,
        serverMediaId: String,
        root: MediaEntry,
    ): CanonicalEpisodeTarget? {
        val target = LocalMediaId.parse(serverMediaId) ?: return null
        if (target.type != ContentType.EPISODE) return null
        val parent = string("parent_series_id")
        if ((parent.isNotBlank() && parent != root.metadata[METADATA_SERVER_ID]) ||
            !serverMediaId.isSafeAccountMediaId() ||
            root.metadata[METADATA_SERVER_PROVIDER_ID]?.toLongOrNull() != target.serverProviderId ||
            localMediaId != stableMediaId(profile.id, ContentType.EPISODE, target.remoteId)) {
            throw ProviderException("Canonical episode checkpoint crossed its target parent")
        }
        // Older progress wire has no target coordinates. Its checkpoint remains usable,
        // but it cannot create cold child facts or borrow coordinates from source_origin.
        if (parent.isBlank() || !has("season_number") || isNull("season_number") ||
            !has("episode_number") || isNull("episode_number")) return null
        val season = intOrNull("season_number")
        val number = intOrNull("episode_number")
        if (season == null || season < 0 || number == null || number <= 0) {
            throw ProviderException("Canonical episode checkpoint has invalid target coordinates")
        }
        return CanonicalEpisodeTarget(
            snapshot = root.playbackProgressSourceSnapshot(providerConfigurationRevision = profile.configurationRevision)
                .copy(mediaId = localMediaId, mediaType = ContentType.EPISODE,
                    seasonNumber = season, episodeNumber = number),
            serverMediaId = serverMediaId, serverSeriesId = parent,
            serverProviderId = target.serverProviderId,
            exactWorkRevision = root.catalogExactWorkContext()?.revision ?: return null,
            accountNamespace = catalogNamespace ?: LEGACY_PERSONALIZATION_NAMESPACE,
        )
    }

    /** A root snapshot is real current metadata; the other identity witnesses are never media. */
    private fun JSONObject.toExactWorkRoot(targetServerId: String): MediaEntry {
        fun invalid(): Nothing = throw ProviderException("Catalog exact-work evidence is invalid")
        val target = LocalMediaId.parse(targetServerId) ?: invalid()
        val revision = longOrNull("revision")?.takeIf { it > 0L } ?: invalid()
        val rawRoot = optJSONObject("root") ?: invalid()
        val serverRootId = rawRoot.string("id")
        if (!serverRootId.isSafeAccountMediaId()) invalid()
        val root = LocalMediaId.parse(serverRootId) ?: invalid()
        val kind = if (target.type == ContentType.MOVIE) ContentType.MOVIE else ContentType.SERIES
        if (target.type !in setOf(ContentType.MOVIE, ContentType.SERIES, ContentType.EPISODE) ||
            root.type != kind || root.serverProviderId != target.serverProviderId ||
            rawRoot.longOrNull("provider_id") != root.serverProviderId ||
            !rawRoot.string("media_type").equals(kind.name, ignoreCase = true) ||
            rawRoot.string("remote_id") != root.remoteId ||
            (target.type != ContentType.EPISODE && serverRootId != targetServerId)) invalid()
        val generation = rawRoot.longOrNull("current_generation")?.takeIf { it >= 0L } ?: invalid()
        val work = rawRoot.exactWorkIdentity()?.takeIf { it.type == kind } ?: invalid()
        val rawIds = optJSONArray("root_ids") ?: invalid()
        val ids = buildSet {
            repeat(rawIds.length()) { index ->
                val raw = rawIds.optString(index)
                if (!raw.isSafeAccountMediaId()) invalid()
                val id = LocalMediaId.parse(raw) ?: invalid()
                if (id.type != kind || id.serverProviderId != root.serverProviderId) invalid()
                add(stableMediaId(profile.id, kind, id.remoteId))
            }
        }
        val rootId = stableMediaId(profile.id, kind, root.remoteId)
        if (rootId !in ids) invalid()
        val rawWitnesses = optJSONArray("witnesses") ?: invalid()
        val witnesses = buildSet {
            repeat(rawWitnesses.length()) { index ->
                val witness = rawWitnesses.optJSONObject(index)?.exactWorkIdentity() ?: invalid()
                if (witness.type != kind) invalid()
                add(witness)
            }
        }
        if (work !in witnesses) invalid()
        val context = CatalogExactWorkContext(revision, rootId, profile.id, work, ids, witnesses)
        val metadata = buildMap {
            put(METADATA_SERVER_ID, serverRootId)
            put(METADATA_SERVER_PROVIDER_ID, root.serverProviderId.toString())
            if (trustedAccountCatalog) put(METADATA_ACCOUNT_NAMESPACE, catalogOwnerNamespace ?: LEGACY_PERSONALIZATION_NAMESPACE)
            put(MEDIA_PRESENTATION_CANONICAL_TITLE, work.title)
            work.year?.let { put(MEDIA_PRESENTATION_YEAR, it.toString()) }
            work.externalIds.forEach { (namespace, id) -> put(namespace + "_id", id) }
            put(CATALOG_EXACT_WORK_CONTEXT, context.metadataJson())
            put(CATALOG_EXACT_WORK_CONFIGURATION_REVISION, profile.configurationRevision.toString())
            put("openiptv:catalog_generation", generation.toString())
        }
        return MediaEntry(
            id = rootId, providerId = profile.id, remoteId = root.remoteId, type = kind,
            categoryRemoteId = "", name = rawRoot.string("name").takeIf(String::isNotBlank) ?: invalid(),
            streamUrl = "", year = work.year, locked = rawRoot.optBoolean("locked"), metadata = metadata,
        )
    }

    /** Origin ids are meaningful only inside this authorized catalog profile/deployment. */
    private fun JSONObject.toPlaybackSourceOrigin(targetServerId: String): PlaybackSourceOrigin? {
        val target = LocalMediaId.parse(targetServerId) ?: return null
        val sourceId = string("media_id")
        if (!sourceId.isSafeAccountMediaId()) return null
        val source = LocalMediaId.parse(sourceId) ?: return null
        if (source.type !in setOf(ContentType.MOVIE, ContentType.EPISODE) ||
            !string("media_type").equals(source.type.name, ignoreCase = true)) return null
        val sourceProvider = longOrNull("provider_id") ?: return null
        if (sourceProvider != source.serverProviderId || sourceProvider != target.serverProviderId) return null
        val rawParent = string("parent_series_id")
        val parent = rawParent.takeIf(String::isNotBlank)?.let(LocalMediaId::parse)
        if (source.type == ContentType.EPISODE) {
            if (!rawParent.isSafeAccountMediaId() || parent?.type != ContentType.SERIES ||
                parent.serverProviderId != sourceProvider) return null
        } else if (rawParent.isNotBlank()) return null
        val eventId = string("event_id").takeIf { it.isNotBlank() && it.length <= 128 } ?: return null
        val playedAt = instantMillis("played_at")?.takeIf { it > 0L } ?: return null
        return PlaybackSourceOrigin(
            mediaId = stableMediaId(profile.id, source.type, source.remoteId),
            parentSeriesMediaId = parent?.let { stableMediaId(profile.id, ContentType.SERIES, it.remoteId) },
            providerId = profile.id,
            eventId = eventId,
            playedAt = playedAt,
            available = optBoolean("available", true),
        )
    }

    private fun parseProgressResponse(raw: String, fallback: WatchProgress, serverMediaId: String): WatchProgress {
        if (raw.isBlank()) return fallback
        val root = JSONObject(raw)
        val state = root.optJSONObject("state") ?: root
        return state.toProgress(fallback.mediaId, serverMediaId) ?: fallback
    }

    private fun JSONObject.toProgram(entry: MediaEntry, index: Int, fromAt: Long, toAt: Long): Program? {
        val offsetMs = epgOffsetMinutes * 60_000L
        val start = (programMillis("start_at", "start") ?: return null) + offsetMs
        val end = (programMillis("end_at", "end") ?: return null) + offsetMs
        if (end <= start || end <= fromAt || start >= toAt) return null
        val remoteProgramId = string("id").ifBlank { "${entry.remoteId}:$start:$end:$index" }
        return Program(
            id = "${profile.id}:program:${entry.remoteId}:$remoteProgramId",
            providerId = profile.id,
            channelId = entry.epgChannelId.ifBlank { entry.remoteId },
            title = string("title").ifBlank { "Program" },
            description = string("description"),
            startAt = start,
            endAt = end,
            category = string("category"),
            hasArchive = if (has("has_archive")) optBoolean("has_archive") else null,
        )
    }

    private suspend fun serverMediaId(entry: MediaEntry): String {
        entry.metadata[METADATA_SERVER_ID]?.let { return it }
        val serverProviderId = entry.metadata[METADATA_SERVER_PROVIDER_ID]?.toLongOrNull()
            ?: status().providerId
            ?: throw ProviderException("Server status has no catalog provider")
        return stableMediaId(serverProviderId, entry.type, entry.remoteId)
    }

    private suspend fun cancellableText(path: String, query: Map<String, String> = emptyMap()): String {
        require(base.isValidHttpBaseUrl()) { "Server URL is required" }
        val url = UrlTools.appendQuery("$base$path", query)
        if (trustedAccountCatalog) {
            val access = checkNotNull(accountCatalogAccess)
            requireCatalogAccountCurrent(access)
            if (catalogNamespace != null) {
                val response = try {
                    access.get(url, expectedNamespace = catalogNamespace)
                } catch (failure: AccountCatalogHttpException) {
                    // Preserve browse pagination and not-found semantics across auth transports.
                    throw HttpException(failure.statusCode, failure.message.orEmpty(), failure.errorCode)
                } ?: throw ProviderException("Signed-in catalog target is not trusted")
                requireCatalogAccountCurrent(access)
                if (response.namespace != catalogNamespace) throw StaleAccountGenerationException()
                return response.body
            }
        }
        val response = http.awaitText(url, requestHeaders(), requestScope)
        if (trustedAccountCatalog) requireCatalogAccountCurrent(checkNotNull(accountCatalogAccess))
        return response
    }

    private fun requireCatalogAccountCurrent(access: AccountCatalogAccess) {
        if (access.activeNamespace(base) == null && profile.ownerNamespace.isAccountPersonalizationNamespace()) {
            throw AccountReauthenticationRequired()
        }
        val expected = catalogNamespace ?: LEGACY_PERSONALIZATION_NAMESPACE
        val expectedOwner = catalogOwnerNamespace ?: LEGACY_PERSONALIZATION_NAMESPACE
        if (profile.ownerNamespace != expectedOwner || access.activeNamespace(base) != catalogNamespace ||
            access.activeOwnerNamespace(base) != catalogOwnerNamespace || !access.isActive(expected)) {
            throw StaleAccountGenerationException()
        }
    }

    private fun accountCapabilityMatches(access: AccountCatalogAccess, namespace: String): Boolean =
        trustedAccountCatalog && catalogOwnerNamespace != null && profile.ownerNamespace == catalogOwnerNamespace &&
            catalogNamespace == namespace &&
            access.activeNamespace(base) == namespace && access.isActive(namespace)

    private suspend fun cancellableJson(path: String, method: String, body: JSONObject): String {
        require(base.isValidHttpBaseUrl()) { "Server URL is required" }
        if (trustedAccountCatalog) {
            requireCatalogAccountCurrent(checkNotNull(accountCatalogAccess))
            if (catalogNamespace != null) throw StaleAccountGenerationException()
        }
        val response = http.awaitJson(
            url = "$base$path",
            json = body.toString(),
            headers = requestHeaders(),
            method = method,
            requestScope = requestScope,
        )
        if (trustedAccountCatalog) requireCatalogAccountCurrent(checkNotNull(accountCatalogAccess))
        return response
    }

    private suspend fun personalizedJson(
        legacyPath: String,
        accountPath: String,
        method: String,
        body: JSONObject,
        expectedNamespace: String,
    ): String {
        val access = accountCatalogAccess
        if (expectedNamespace.isAccountPersonalizationNamespace()) {
            if (access == null || !accountCapabilityMatches(access, expectedNamespace)) {
                throw StaleAccountGenerationException()
            }
            val response = access.sendJson(
                url = "$base$accountPath",
                method = method,
                body = body.toString(),
                expectedNamespace = expectedNamespace,
            ) ?: throw ProviderException("Signed-in personalization is unavailable")
            if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
                throw StaleAccountGenerationException()
            }
            return response.body
        }
        if (expectedNamespace != LEGACY_PERSONALIZATION_NAMESPACE) {
            throw IllegalArgumentException("Unsupported personalization namespace")
        }
        if (access != null && !access.isActive(LEGACY_PERSONALIZATION_NAMESPACE)) {
            throw StaleAccountGenerationException()
        }
        val response = cancellableJson(legacyPath, method, body)
        if (access != null && !access.isActive(LEGACY_PERSONALIZATION_NAMESPACE)) {
            throw StaleAccountGenerationException()
        }
        return response
    }

    private fun requestHeaders(): Map<String, String> = buildMap {
        if (profile.userAgent.isNotBlank()) put("User-Agent", profile.userAgent)
        putAll(secrets.customHeaders)
        if (keys.none { it.equals("Authorization", ignoreCase = true) }) {
            when {
                secrets.accessToken.isNotBlank() -> put("Authorization", "Bearer ${secrets.accessToken.trim()}")
                secrets.username.isNotBlank() || secrets.password.isNotBlank() -> {
                    val raw = "${secrets.username}:${secrets.password}"
                    put("Authorization", "Basic ${Base64.encodeToString(raw.toByteArray(), Base64.NO_WRAP)}")
                }
            }
        }
    }

    private fun hasAuth(): Boolean =
        catalogNamespace != null || secrets.accessToken.isNotBlank() ||
            (secrets.username.isNotBlank() && secrets.password.isNotBlank()) ||
            secrets.customHeaders.keys.any { it.equals("Authorization", ignoreCase = true) }

    private fun normalizeBase(raw: String): String {
        val normalized = UrlTools.normalizeServerUrl(raw).trimEnd('/')
        return normalized
            .substringBefore("/openapi.yaml")
            .substringBefore("/v1/")
            .removeSuffix("/v1")
            .trimEnd('/')
    }

    private fun String.isValidHttpBaseUrl(): Boolean {
        if (isBlank()) return false
        val uri = runCatching { URI(this) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US)
        return scheme in setOf("http", "https") && !uri.host.isNullOrBlank()
    }

    private fun JSONObject.contentTypeOrNull(): ContentType? =
        runCatching { ContentType.valueOf(string("type").uppercase(Locale.US)) }.getOrNull()

    private fun JSONObject.longOrNull(name: String): Long? =
        if (!has(name) || isNull(name)) null else optString(name).toLongOrNull() ?: optLong(name).takeUnless { it == 0L }

    private fun JSONObject.instantMillis(name: String): Long? {
        val value = string(name)
        return dateTimeMillis(value)
    }

    private fun JSONObject.programMillis(primaryKey: String, rawKey: String): Long? =
        dateTimeMillis(string(primaryKey)) ?: dateTimeMillis(string(rawKey))

    private fun dateTimeMillis(value: String): Long? {
        if (value.isBlank()) return null
        epochMillis(value)?.let { return it }
        val normalizedValue = value.normalizeFractionalSeconds()
        ISO_FORMATS.forEach { pattern ->
            val format = SimpleDateFormat(pattern, Locale.US).apply { timeZone = UTC }
            val position = ParsePosition(0)
            val parsed = format.parse(normalizedValue, position)
            if (parsed != null && position.index == normalizedValue.length) return parsed.time
        }
        return null
    }

    private fun String.normalizeFractionalSeconds(): String {
        val dot = indexOf('.')
        if (dot < 0) return this
        var end = dot + 1
        while (end < length && this[end].isDigit()) end++
        val fraction = substring(dot + 1, end)
        if (fraction.isEmpty()) return this
        return substring(0, dot + 1) + fraction.take(3).padEnd(3, '0') + substring(end)
    }

    private fun Long.isoInstant(): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = UTC }
        return format.format(this)
    }

    private fun String.serverRemoteId(expectedType: ContentType): String {
        val firstSeparator = indexOf(':')
        if (firstSeparator < 0) return ""
        val secondSeparator = indexOf(':', firstSeparator + 1)
        if (secondSeparator < 0) return ""
        if (!substring(firstSeparator + 1, secondSeparator).equals(expectedType.name, ignoreCase = true)) return ""
        return substring(secondSeparator + 1)
    }

    private fun epochMillis(value: String): Long? {
        val trimmed = value.trim()
        if (!trimmed.all(Char::isDigit)) return null
        val number = trimmed.toLongOrNull() ?: return null
        return when (trimmed.length) {
            in 10..11 -> number * 1_000L
            in 12..13 -> number
            else -> null
        }
    }

    private fun JSONObject.stringMap(name: String): Map<String, String> {
        val json = optJSONObject(name) ?: return emptyMap()
        return buildMap {
            json.keys().forEach { key ->
                json.optString(key).takeIf(String::isNotBlank)?.let { put(key, it) }
            }
        }
    }

    /** Structured pre-playback facts remain separate from trusted Media3 observations. */
    private fun JSONObject.technicalInfoMetadata(
        defaultScope: MediaTechnicalScope = MediaTechnicalScope.MEDIA,
    ): Map<String, String> {
        val technical = optJSONObject("technical_info") ?: return emptyMap()
        return declaredMediaTechnicalMetadata(
            width = technical.intOrNull("width"),
            height = technical.intOrNull("height"),
            resolution = technical.string("resolution"),
            quality = technical.string("quality"),
            frameRateFPS = technical.doubleOrNull("frame_rate_fps")
                ?: technical.doubleOrNull("fps"),
            fileSizeBytes = technical.longOrNull("size_bytes")
                ?: technical.longOrNull("file_size_bytes"),
            source = technical.string("source").ifBlank { "CATALOG_DECLARED" },
            scope = runCatching {
                MediaTechnicalScope.valueOf(technical.string("scope").uppercase(Locale.US))
            }.getOrDefault(defaultScope),
            declaredAtMillis = technical.instantMillis("observed_at")
                ?: technical.instantMillis("fetched_at"),
        )
    }

    /**
     * The catalog's measured track lists ride inside a current video observation. A missing list
     * is unknown and stays absent; an empty one was measured to hold none.
     */
    private fun JSONObject.measuredTrackMetadata(): Map<String, String> {
        trustedVideoObservation() ?: return emptyMap()
        val video = optJSONObject("video_metadata") ?: return emptyMap()
        val observedAt = video.instantMillis("tracks_observed_at") ?: return emptyMap()
        val audio = video.optJSONArray("audio_tracks")?.audioTracks()
        val subtitles = video.optJSONArray("subtitle_tracks")?.subtitleTracks()
        if (audio == null && subtitles == null) return emptyMap()
        return buildMap {
            audio?.let { put(METADATA_AUDIO_TRACKS, it.audioTracksJson().toString()) }
            subtitles?.let { put(METADATA_SUBTITLE_TRACKS, it.subtitleTracksJson().toString()) }
            put(METADATA_TRACKS_OBSERVED_AT, observedAt.toString())
        }
    }

    private fun JSONObject.trustedVideoObservation(): TrustedVideoObservation? {
        val video = optJSONObject("video_metadata") ?: return null
        val width = video.intOrNull("width")?.takeIf { it in 1..MAX_VIDEO_DIMENSION } ?: return null
        val height = video.intOrNull("height")?.takeIf { it in 1..MAX_VIDEO_DIMENSION } ?: return null
        val observedAt = video.instantMillis("observed_at") ?: return null
        val source = video.string("source").takeIf(TRUSTED_VIDEO_OBSERVATION_SOURCES::contains) ?: return null
        return TrustedVideoObservation(width, height, observedAt, source)
    }

    /**
     * New catalog-server presentation data is additive. Flatten it into the durable metadata map so
     * older local database schemas retain it without changing the raw provider title.
     */
    private fun JSONObject.presentationMetadata(): Map<String, String> {
        val presentation = optJSONObject("presentation") ?: return emptyMap()
        return buildMap {
            presentation.string("display_title").takeIf(String::isNotBlank)?.let {
                put(MEDIA_PRESENTATION_DISPLAY_TITLE, it)
            }
            presentation.string("canonical_title").takeIf(String::isNotBlank)?.let {
                put(MEDIA_PRESENTATION_CANONICAL_TITLE, it)
            }
            presentation.string("prefix").takeIf(String::isNotBlank)?.let {
                put(MEDIA_PRESENTATION_PREFIX, it)
            }
            presentation.optJSONArray("tags").stringValues().takeIf(List<String>::isNotEmpty)?.let {
                put(MEDIA_PRESENTATION_TAGS, it.joinToString("|"))
            }
            presentation.intOrNull("year")?.let { put(MEDIA_PRESENTATION_YEAR, it.toString()) }
            presentation.string("country").takeIf(String::isNotBlank)?.let {
                put(MEDIA_PRESENTATION_COUNTRY, it)
            }
            presentation.doubleOrNull("confidence")?.let {
                put(MEDIA_PRESENTATION_CONFIDENCE, it.toString())
            }
            presentation.string("provenance").takeIf(String::isNotBlank)?.let {
                put(MEDIA_PRESENTATION_PROVENANCE, it)
            }
            presentation.string("parser_version").takeIf(String::isNotBlank)?.let {
                put(MEDIA_PRESENTATION_PARSER_VERSION, it)
            }
            presentation.optJSONObject("subtitle_hint")?.let { subtitleHint ->
                subtitleHint.string("burned_in").takeIf(String::isNotBlank)?.let {
                    put(MEDIA_SUBTITLE_BURNED_IN, it)
                }
                subtitleHint.optJSONArray("languages").stringValues().takeIf(List<String>::isNotEmpty)?.let {
                    put(MEDIA_SUBTITLE_LANGUAGES, it.joinToString(","))
                }
                subtitleHint.doubleOrNull("confidence")?.let {
                    put(MEDIA_SUBTITLE_CONFIDENCE, it.toString())
                }
                subtitleHint.string("provenance").takeIf(String::isNotBlank)?.let {
                    put(MEDIA_SUBTITLE_PROVENANCE, it)
                }
            }
        }
    }

    private fun JSONObject.externalIdMetadata(): Map<String, String> {
        val externalIds = optJSONObject("external_ids") ?: return emptyMap()
        return buildMap {
            externalIds.scalarString("tmdb")?.let { put("tmdb_id", it) }
            externalIds.scalarString("imdb")?.let { put("imdb_id", it) }
            externalIds.scalarString("tvdb")?.let { put("tvdb_id", it) }
        }
    }

    private fun JSONObject.scalarString(name: String): String? = opt(name)
        ?.takeUnless { it == JSONObject.NULL }
        ?.toString()
        ?.trim()
        ?.takeIf(String::isNotBlank)

    private fun JSONArray?.stringValues(): List<String> {
        val array = this ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                array.opt(index)
                    ?.takeUnless { it == JSONObject.NULL }
                    ?.toString()
                    ?.trim()
                    ?.takeIf(String::isNotBlank)
                    ?.let(::add)
            }
        }
    }

    private inline fun <reified T : Enum<T>> enumValueOrNull(value: String): T? =
        runCatching { enumValueOf<T>(value.trim().uppercase(Locale.US)) }.getOrNull()

    private inline fun <reified T : Enum<T>> JSONArray?.enumValues(): Set<T> {
        val values = linkedSetOf<T>()
        val array = this ?: return values
        for (index in 0 until array.length()) {
            enumValueOrNull<T>(array.optString(index))?.let(values::add)
        }
        return values
    }

    private fun JSONArray?.toMediaSegments(): List<MediaSegment> {
        val array = this ?: return emptyList()
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val type = enumValueOrNull<MediaSegmentType>(item.string("type")) ?: continue
                val startMs = item.longOrNull("start_ms") ?: continue
                val endMs = item.longOrNull("end_ms") ?: continue
                if (startMs < 0L || endMs <= startMs) continue
                add(
                    MediaSegment(
                        type = type,
                        startMs = startMs,
                        endMs = endMs,
                        source = item.string("source"),
                        confidence = item.doubleOrNull("confidence")?.takeIf { it in 0.0..1.0 },
                    ),
                )
            }
        }.sortedWith(compareBy(MediaSegment::startMs, MediaSegment::endMs))
    }

    private fun JSONArray?.orEmptyArray(): JSONArray = this ?: JSONArray()
    private fun Long?.orZero(): Long = this ?: 0L
    private fun ServerStatus.totalCount(): Int = counts.values.sum().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    private fun ContentType.serverLabel(): String = name.lowercase(Locale.US)

    private fun SortMode.serverValue(): String = when (this) {
        SortMode.PROVIDER_ORDER -> "provider_order"
        SortMode.NAME_ASC -> "name_asc"
        SortMode.NAME_DESC -> "name_desc"
        SortMode.NEWEST -> "newest"
        SortMode.RATING -> "rating"
        SortMode.RECENTLY_WATCHED -> "provider_order"
    }

    private fun String.semanticFeedSectionId(): String = when (uppercase(Locale.US)) {
        "CONTINUATION", "CONTINUE_WATCHING" -> "continue_watching"
        "RECOMMENDED_FOR_YOU", "RECOMMENDATIONS" -> "recommended_for_you"
        else -> lowercase(Locale.US)
    }

    private fun String.isSafeAccountMediaId(): Boolean =
        isNotBlank() && length <= 512 && '/' !in this && '\\' !in this

    private fun String.isSafeAccountEventId(): Boolean =
        length in 1..128 && first().isLetterOrDigit() && all { character ->
            character.isLetterOrDigit() || character in "._:~-"
        }

    private fun Map<String, List<String>>.headerValue(name: String): String? =
        entries.firstOrNull { (key, _) -> key.equals(name, ignoreCase = true) }
            ?.value
            ?.singleOrNull()
            ?.trim()
            ?.takeIf(String::isNotEmpty)

    private fun isSafeEntityTag(value: String): Boolean =
        value.length in 3..256 &&
            value.first() == '"' &&
            value.last() == '"' &&
            value.drop(1).dropLast(1).all { it.code in 0x21..0x7e && it != '"' }

    private data class Page<T>(
        val items: List<T>,
        val nextCursor: String,
        val catalogGeneration: Long?,
    )
    private data class ServerStatus(
        val providerId: Long?,
        val providerName: String,
        val counts: Map<ContentType, Long>,
        val subscription: String = "",
        val maxConnections: Int? = null,
    )
    private data class TrustedVideoObservation(
        val width: Int,
        val height: Int,
        val observedAt: Long,
        val source: String,
    )
    private data class LocalMediaId(
        val serverProviderId: Long,
        val type: ContentType,
        val remoteId: String,
    ) {
        companion object {
            fun parse(id: String): LocalMediaId? {
                val parts = id.split(':', limit = 3)
                if (parts.size != 3) return null
                val serverProviderId = parts[0].toLongOrNull()?.takeIf { it > 0L } ?: return null
                val type = runCatching { ContentType.valueOf(parts[1].uppercase(Locale.US)) }.getOrNull() ?: return null
                return LocalMediaId(serverProviderId, type, parts[2])
            }
        }
    }

    companion object {
        const val METADATA_ACCOUNT_NAMESPACE = "openiptv:account_namespace"
        const val METADATA_SERVER_ID = "openiptv:server_id"
        const val METADATA_SERVER_PROVIDER_ID = "openiptv:server_provider_id"
        const val METADATA_SERVER_PROVIDER_NAME = "openiptv:server_provider_name"
        const val METADATA_SERVER_HAS_CATCHUP = "openiptv:server_has_catchup"
        const val METADATA_PARENT_SERVER_ID = "openiptv:parent_server_id"
        const val METADATA_HEALTH_STATUS = "openiptv:health_status"
        private const val PAGE_SIZE = 500
        private const val LIVE_COLLECTION_SAMPLE_PER_CATEGORY = 8
        private const val LIVE_CHANNEL_PAGE_LIMIT = 200
        private const val LIVE_CHANNEL_LOOKUP_LIMIT = 100
        /** A catalog without the live directory answers these for its paths. */
        private val LIVE_DIRECTORY_ABSENT_STATUSES = setOf(404, 405, 501)
        private const val MAX_ACCOUNT_FAVORITES = 500
        private const val MAX_ACCOUNT_PROGRESS_PAGE_SIZE = 500
        private const val MAX_ACCOUNT_PROGRESS_CURSOR_LENGTH = 4_096
        private const val MAX_ACCOUNT_SUBTITLE_PREFERENCES = 500
        private const val MAX_ACCOUNT_HIDDEN_CHANNELS = 500
        private const val MAX_ACCOUNT_HIDDEN_CHANNEL_CURSOR_LENGTH = 2_048
        private const val MAX_VIDEO_DIMENSION = 16_384
        private const val PROGRAM_LIMIT = 500
        private const val PROGRAM_SOURCE = "simple"
        private const val STALE_CURSOR_ERROR_CODE = "stale_cursor"
        private const val MAX_STALE_CURSOR_RESTARTS = 1
        private const val MAX_FEED_LIMIT = 50
        private const val BROWSE_LAYOUT = "browse"
        private const val MAX_INTERACTION_POSITION = 1_000
        private const val DEFAULT_PROFILE_ID = "default"
        private const val API_LOG_TAG = "OpenIPTV/API"
        private val UTC = TimeZone.getTimeZone("UTC")
        private val TRUSTED_VIDEO_OBSERVATION_SOURCES = setOf(
            "MEDIA3_SELECTED_TRACK",
            "MEDIA3_EPISODE_SELECTED_TRACK",
            "MEDIA3_MANIFEST",
            "MEDIA3_SINGLE_RENDITION",
            MEDIA3_HEADER_READ_SOURCE,
        )
        private val ISO_FORMATS = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSSX",
            "yyyy-MM-dd'T'HH:mm:ssX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd HH:mm",
        )
    }
}

/** `GET /v1/genres` items in the catalog's order, each genre once, without empty ones. */
internal fun parseCatalogGenres(root: JSONObject): List<MediaGenre> {
    val seen = HashSet<String>()
    return root.optJSONArray("items")?.objects()?.mapNotNull { item ->
        val id = item.string("id").trim()
        val count = item.optInt("count")
        if (id.isEmpty() || count <= 0 || !seen.add(id)) null
        else MediaGenre(id = id, name = item.string("name").trim().ifBlank { id }, count = count)
    }?.toList().orEmpty()
}

internal fun accountHomeQueryKey(includeLocked: Boolean, limit: Int): String =
    "home-v1?include_locked=$includeLocked&limit=${limit.coerceIn(1, 50)}"

/** `/v1/status` reports the upstream account's `provider_account.max_connections`. */
internal fun JSONObject.providerAccountConnectionLimit(): Int? =
    listOfNotNull(optJSONObject("provider_account"), optJSONObject("subscription"))
        .firstNotNullOfOrNull { account -> account.intOrNull("max_connections").knownConnectionLimit() }

/**
 * "Subscription active until 21 Jun 2027", or why the subscription is not usable. [expiresAt] is
 * the parsed `expires_at`; the caller parses it so this stays usable below API 26.
 */
internal fun JSONObject.subscriptionSummary(expiresAt: Long?, now: Long = System.currentTimeMillis()): String {
    val status = optString("status").trim()
    val authenticated = if (has("authenticated")) optBoolean("authenticated") else true
    val usable = if (has("usable")) {
        optBoolean("usable")
    } else {
        authenticated && (status.isEmpty() || status.equals("Active", ignoreCase = true)) &&
            (expiresAt == null || expiresAt > now)
    }
    if (!usable) {
        val reason = when {
            expiresAt != null && expiresAt <= now -> "expired"
            !authenticated -> "not authorized"
            status.isNotEmpty() && !status.equals("Active", ignoreCase = true) -> status.lowercase(java.util.Locale.ROOT)
            else -> "unavailable"
        }
        return "Subscription $reason"
    }
    if (expiresAt == null) return "Subscription active"
    val date = java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.getDefault()).format(java.util.Date(expiresAt))
    return "Subscription active until $date"
}

private const val MAX_FOOTBALL_MATCH_EVENTS = 80
private const val MAX_FOOTBALL_MATCH_STATS = 24
private const val MAX_FOOTBALL_MATCH_PLAYERS = 40
