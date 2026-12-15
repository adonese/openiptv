package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONTEXT
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONFIGURATION_REVISION
import dev.mohamed.openiptv.domain.LOCAL_EXACT_WORK_ROOT_IDS
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_CANONICAL_TITLE
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_YEAR
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.VERSIONED_MEDIA_TYPES
import dev.mohamed.openiptv.data.CachedSeriesDetails
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaWatchHistory
import dev.mohamed.openiptv.domain.catalogExactWorkContext
import dev.mohamed.openiptv.domain.compatibleExactMediaWorkSnapshot
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.exactMediaWorkMatchContext
import dev.mohamed.openiptv.domain.exactMediaWorkVersions

/** Sync timestamps and labels do not change the ownership/configuration of a cached read. */
private fun AppUiState.providerConfigurations() = providers.associate {
    it.id to Triple(it.ownerNamespace, it.configurationRevision, it.enabled)
}

private fun AppUiState.hasCachedMediaRefreshBoundary(initial: AppUiState): Boolean =
    route == initial.route && accountBoundaryEpoch == initial.accountBoundaryEpoch &&
        selectedProviderId == initial.selectedProviderId &&
        settings.adultContentHidden == initial.settings.adultContentHidden &&
        parentalUnlocked == initial.parentalUnlocked &&
        providerConfigurations() == initial.providerConfigurations()

/**
 * A background authority correction replaces only the selected card and alternatives. Episode
 * loading, the queue, programs and focus remain independent; a checkpoint alone changes nothing.
 */
internal fun AppUiState.applyCachedDetailsAuthority(
    initial: AppUiState,
    currentEntry: MediaEntry,
    versions: List<MediaEntry>,
    versionsRequestId: Long,
): AppUiState? {
    val initialEntry = initial.details.entry ?: return null
    val selected = details.entry ?: return null
    if (initial.route != AppRoute.Details(initialEntry.id) || !hasCachedMediaRefreshBoundary(initial) ||
        selected.id != initialEntry.id || selected.providerId != initialEntry.providerId ||
        selected.remoteId != initialEntry.remoteId ||
        details.seriesVersionsRequestId != initial.details.seriesVersionsRequestId ||
        selected.exactMediaWorkMatchContext() != initialEntry.exactMediaWorkMatchContext() ||
        currentEntry.id != selected.id || currentEntry.providerId != selected.providerId ||
        !compatibleExactMediaWorkSnapshot(selected.exactMediaWorkIdentity(), currentEntry.exactMediaWorkIdentity())
    ) return null
    if (selected.exactMediaWorkMatchContext() == currentEntry.exactMediaWorkMatchContext()) return this
    return copy(details = details.copy(
        entry = currentEntry,
        seriesVersions = if (currentEntry.type in VERSIONED_MEDIA_TYPES)
            exactMediaWorkVersions(currentEntry, versions) else emptyList(),
        seriesVersionsLoading = false,
        seriesVersionsError = null,
        seriesVersionsRequestId = versionsRequestId,
    ))
}

private fun MediaEntry.hasSameProgress(other: MediaEntry): Boolean =
    resumePositionMs == other.resumePositionMs && lastPlayedAt == other.lastPlayedAt

private fun Episode.hasSameProgress(other: Episode): Boolean =
    resumePositionMs == other.resumePositionMs && lastPlayedAt == other.lastPlayedAt &&
        watchProgress == other.watchProgress

private fun Episode.hasSameQueueIdentity(other: Episode): Boolean =
    id == other.id && providerId == other.providerId && seriesRemoteId == other.seriesRemoteId &&
        seasonNumber == other.seasonNumber && episodeNumber == other.episodeNumber

private fun Episode.canAcceptCachedProgress(fresh: Episode): Boolean {
    val old = watchProgress ?: return true
    // This is a present, exact-bound row from the owned atomic snapshot; a cleared projection
    // is authoritative even when the show's matching context did not change.
    val incoming = fresh.watchProgress ?: return true
    if (incoming.mediaId != id) return false
    // The server can normalize this event's future clock downward in its canonical ACK.
    if (old.eventId.isNotBlank() && old.eventId == incoming.eventId) return true
    if (old.eventId.isBlank() || incoming.eventId.isBlank()) return incoming.playedAt >= old.playedAt
    return incoming.playedAt > old.playedAt ||
        (incoming.playedAt == old.playedAt && incoming.eventId >= old.eventId)
}

/** Merge canonical cached checkpoints without replacing the selected offer or its playable queue. */
internal fun AppUiState.applyCachedDetailsProgress(
    initial: AppUiState,
    currentEntry: MediaEntry,
    cachedSeries: SeriesDetails? = null,
): AppUiState? {
    val captured = initial.details.entry ?: return null
    val selected = details.entry ?: return null
    if (initial.route != AppRoute.Details(captured.id) || !hasCachedMediaRefreshBoundary(initial) ||
        selected.id != captured.id || selected.providerId != captured.providerId || selected.type != captured.type ||
        selected.remoteId != captured.remoteId ||
        details.seriesVersionsRequestId != initial.details.seriesVersionsRequestId ||
        selected.exactMediaWorkMatchContext() != captured.exactMediaWorkMatchContext() ||
        currentEntry.id != selected.id || currentEntry.providerId != selected.providerId ||
        currentEntry.type != selected.type || currentEntry.remoteId != selected.remoteId ||
        !compatibleExactMediaWorkSnapshot(selected.exactMediaWorkIdentity(), currentEntry.exactMediaWorkIdentity()) ||
        !selected.hasSameProgress(captured)
    ) return null
    var updatedSeries = details.series
    if (cachedSeries != null && selected.type == ContentType.SERIES) {
        val rendered = details.series ?: return null
        val original = initial.details.series ?: return null
        if (rendered.series.id != selected.id || rendered.series.providerId != selected.providerId ||
            rendered.series.remoteId != selected.remoteId ||
            original.series.id != captured.id || original.series.providerId != captured.providerId ||
            original.series.remoteId != captured.remoteId ||
            !compatibleExactMediaWorkSnapshot(rendered.series.exactMediaWorkIdentity(), selected.exactMediaWorkIdentity()) ||
            !compatibleExactMediaWorkSnapshot(original.series.exactMediaWorkIdentity(), captured.exactMediaWorkIdentity()) ||
            cachedSeries.series.id != selected.id || cachedSeries.series.providerId != selected.providerId ||
            cachedSeries.series.remoteId != selected.remoteId ||
            cachedSeries.series.exactMediaWorkMatchContext() != currentEntry.exactMediaWorkMatchContext()
        ) return null
        // A late provider response or local action must not be overwritten by this earlier read.
        if (rendered.seasons.keys != original.seasons.keys || rendered.seasons.any { (season, rows) ->
                val previous = original.seasons[season] ?: return@any true
                rows.size != previous.size || rows.zip(previous).any { (now, old) ->
                    !now.hasSameQueueIdentity(old) || !now.hasSameProgress(old)
                }
            }) return null
        val cachedById = cachedSeries.seasons.values.flatten().associateBy(Episode::id)
        val seasons = rendered.seasons.mapValues { (_, rows) ->
            rows.map { row ->
                val fresh = cachedById[row.id] ?: return@map row
                if (!row.hasSameQueueIdentity(fresh) || fresh.watchProgress?.mediaId?.let { it != row.id } == true ||
                    !row.canAcceptCachedProgress(fresh)
                ) return@map row
                row.copy(resumePositionMs = fresh.resumePositionMs, lastPlayedAt = fresh.lastPlayedAt,
                    watchProgress = fresh.watchProgress)
            }
        }
        if (seasons != rendered.seasons) updatedSeries = rendered.copy(seasons = seasons)
    }
    val updatedEntry = selected.copy(
        resumePositionMs = currentEntry.resumePositionMs,
        lastPlayedAt = currentEntry.lastPlayedAt,
    )
    if (updatedEntry == selected && updatedSeries === details.series) return this
    return copy(details = details.copy(entry = updatedEntry, series = updatedSeries))
}

/** Validate once against the current UI, then publish progress and a semantic correction atomically. */
internal fun AppUiState.applyCachedDetailsPersonalization(
    initial: AppUiState,
    currentEntry: MediaEntry,
    cachedSeries: SeriesDetails? = null,
    versions: List<MediaEntry> = emptyList(),
    versionsRequestId: Long = details.seriesVersionsRequestId,
): AppUiState? {
    val progress = applyCachedDetailsProgress(initial, currentEntry, cachedSeries) ?: return null
    val selected = details.entry ?: return null
    if (selected.exactMediaWorkMatchContext() == currentEntry.exactMediaWorkMatchContext()) return progress
    val captured = initial.details.entry ?: return null
    val safeEntry = currentEntry.copy(
        favorite = if (selected.favorite != captured.favorite) selected.favorite else currentEntry.favorite,
        userHidden = if (selected.userHidden != captured.userHidden) selected.userHidden else currentEntry.userHidden,
    )
    val authority = applyCachedDetailsAuthority(initial, safeEntry, versions, versionsRequestId) ?: return null
    return authority.copy(details = authority.details.copy(series = progress.details.series))
}

/** Keep the original picker anchor and order, while removing members no longer in its exact group. */
internal fun currentSearchEditions(
    initial: AppUiState,
    refreshed: List<MediaEntry>,
): List<MediaEntry>? {
    val route = initial.route as? AppRoute.SearchEditions ?: return null
    val previous = initial.searchEditions.associateBy(MediaEntry::id)
    if (refreshed.map(MediaEntry::id) != initial.searchEditions.map(MediaEntry::id)) return null
    val compatible = refreshed.filter { entry ->
        val old = previous[entry.id] ?: return@filter false
        entry.providerId == old.providerId &&
            compatibleExactMediaWorkSnapshot(old.exactMediaWorkIdentity(), entry.exactMediaWorkIdentity())
    }
    return groupSearchResults(compatible).firstOrNull { group ->
        group.editions.any { it.id == route.mediaId }
    }?.editions
}

internal fun AppUiState.applyCachedSearchEditions(
    initial: AppUiState,
    editions: List<MediaEntry>,
    history: Map<String, MediaWatchHistory>,
): AppUiState? {
    val route = initial.route as? AppRoute.SearchEditions ?: return null
    val previous = initial.searchEditions.associateBy(MediaEntry::id)
    if (!hasCachedMediaRefreshBoundary(initial) || searchEditions != initial.searchEditions ||
        editions.none { it.id == route.mediaId } || editions.any { entry ->
            val old = previous[entry.id] ?: return@any true
            entry.providerId != old.providerId ||
                !compatibleExactMediaWorkSnapshot(old.exactMediaWorkIdentity(), entry.exactMediaWorkIdentity())
        }) return null
    val ids = editions.map(MediaEntry::id).toSet()
    return copy(searchEditions = editions, searchEditionsWatchHistory = history.filterKeys { it in ids })
}


/** Recovery enriches work identity, retaining the chosen offer's other presentation metadata. */
private val recoveredWorkMetadataKeys = setOf(
    CATALOG_EXACT_WORK_CONTEXT, CATALOG_EXACT_WORK_CONFIGURATION_REVISION, LOCAL_EXACT_WORK_ROOT_IDS,
    MEDIA_PRESENTATION_CANONICAL_TITLE, MEDIA_PRESENTATION_YEAR, "openiptv:catalog_generation",
) + listOf("imdb", "tmdb", "tvdb").flatMap { namespace ->
    listOf(namespace + "_id", namespace, "external_ids:" + namespace, "external_ids." + namespace)
}

/** A saved target can become playable before the independent full episode list returns. */
internal fun AppUiState.applyRecoveredSeriesEpisode(
    request: DetailsLoadRequest,
    initial: AppUiState,
    recovered: CachedSeriesDetails,
    versions: List<MediaEntry> = details.seriesVersions,
    versionsRequestId: Long = details.seriesVersionsRequestId + 1L,
): AppUiState? {
    val captured = initial.details.entry ?: return null
    val selected = details.entry ?: return null
    val root = recovered.details.series
    fun sameRoot(left: MediaEntry, right: MediaEntry): Boolean =
        left.type == ContentType.SERIES && right.type == ContentType.SERIES &&
            left.id == right.id && left.providerId == right.providerId && left.remoteId == right.remoteId &&
            compatibleExactMediaWorkSnapshot(left.exactMediaWorkIdentity(), right.exactMediaWorkIdentity())
    if (!isDetailsLoadActive(request) || !hasCachedMediaRefreshBoundary(initial) ||
        !sameRoot(captured, selected) || !sameRoot(selected, root) ||
        details.seriesQueueComplete || (!details.seriesLoading && details.seriesError == null)
    ) return null
    val selectedContext = selected.exactMediaWorkMatchContext()
    val returnedContext = root.exactMediaWorkMatchContext()
    val selectedProof = selected.catalogExactWorkContext()
    val returnedProof = root.catalogExactWorkContext()
    if (selectedProof != null && (returnedProof == null || returnedProof.revision < selectedProof.revision ||
            returnedProof.revision == selectedProof.revision && !returnedProof.sameFacts(selectedProof))) return null
    val authorityChanged = selectedContext != returnedContext
    if (authorityChanged) {
        // Only a verified current catalog proof can advance matching facts on this path.
        // A concurrently published correction remains authoritative over an older cache.
        if (returnedProof == null || versionsRequestId <= details.seriesVersionsRequestId) return null
        if (selectedContext != captured.exactMediaWorkMatchContext() &&
            (selectedProof == null || returnedProof.revision <= selectedProof.revision)) return null
    }
    // Enrich identity/proof metadata without replacing the selected offer's playable details
    // or a favorite, hidden preference or root checkpoint changed while the request ran.
    val publishedRoot = selected.copy(
        metadata = selected.metadata + root.metadata.filterKeys { it in recoveredWorkMetadataKeys },
        year = root.year ?: selected.year,
    )
    val rendered = details.series
    val original = initial.details.series
    if (rendered != null && !sameRoot(rendered.series, selected) ||
        original != null && !sameRoot(original.series, captured)
    ) return null
    val hint = recovered.details.savedResumeTarget ?: return null
    val cachedRows = recovered.details.seasons.values.flatten()
    val target = cachedRows.singleOrNull { it.id == hint.mediaId } ?: return null
    if (target.providerId != selected.providerId || target.seriesRemoteId != selected.remoteId ||
        target.seasonNumber < 0 || target.episodeNumber <= 0 || target.streamUrl.isBlank() ||
        target.watchProgress?.mediaId?.let { it != target.id } == true ||
        target.watchProgress?.removed == true
    ) return null
    val cachedById = cachedRows.associateBy(Episode::id)
    if (cachedById.size != cachedRows.size) return null
    val renderedRows = rendered?.seasons?.values?.flatten().orEmpty()
    if (renderedRows.any { row ->
            row.providerId != selected.providerId || row.seriesRemoteId != selected.remoteId ||
                cachedById[row.id]?.let { !row.hasSameQueueIdentity(it) } == true
        }) return null
    val originalById = original?.seasons?.values?.flatten()?.associateBy(Episode::id).orEmpty()
    val merged = renderedRows.map { row ->
        val fresh = cachedById[row.id]
        val before = originalById[row.id]
        // A concurrent player/reset action or a newly published row keeps its own playable
        // metadata and checkpoint. Its later personalization followup can reread the cache.
        if (fresh == null || before == null || !row.hasSameProgress(before) ||
            fresh.watchProgress?.mediaId?.let { it != row.id } == true || !row.canAcceptCachedProgress(fresh)
        ) row else row.copy(resumePositionMs = fresh.resumePositionMs, lastPlayedAt = fresh.lastPlayedAt,
            watchProgress = fresh.watchProgress)
    }.toMutableList()
    if (merged.none { it.id == target.id }) merged.add(target)
    val recoveredDetails = details.copy(
        entry = publishedRoot,
        series = SeriesDetails(publishedRoot, merged.groupBy(Episode::seasonNumber).toSortedMap(), savedResumeTarget = hint),
        // Keep a pending full request or its visible, retryable error independent of Resume.
        seriesQueueComplete = false,
    )
    return copy(details = if (authorityChanged) recoveredDetails.copy(
        seriesVersions = exactMediaWorkVersions(publishedRoot, versions),
        seriesVersionsLoading = false,
        seriesVersionsError = null,
        seriesVersionsRequestId = versionsRequestId,
    ) else recoveredDetails)
}
