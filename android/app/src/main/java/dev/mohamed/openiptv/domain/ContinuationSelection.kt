package dev.mohamed.openiptv.domain

private data class ContinuationActivity(val playedAt: Long, val eventId: String)

private fun FeedItem.validProgressOrigin(): PlaybackSourceOrigin? = progress?.let { checkpoint ->
    checkpoint.sourceOrigin?.takeIf { it.eventId == checkpoint.eventId && it.playedAt == checkpoint.playedAt }
}

private fun FeedItem.continuationActivity(): ContinuationActivity {
    val origin = sourceOrigin ?: validProgressOrigin()
    val progressTime = progress?.playedAt ?: media.lastPlayedAt ?: 0L
    val progressEvent = progress?.eventId.orEmpty()
    return if (origin != null && (origin.playedAt > progressTime ||
        (origin.playedAt == progressTime && origin.eventId >= progressEvent))) {
        ContinuationActivity(origin.playedAt, origin.eventId)
    } else {
        ContinuationActivity(progress?.playedAt ?: media.lastPlayedAt ?: 0L, progress?.eventId.orEmpty())
    }
}

private fun FeedItem.continuationRoot(): MediaEntry = parentSeries ?: media

private fun FeedItem.targets(origin: PlaybackSourceOrigin): Boolean {
    val root = continuationRoot()
    if (media.providerId != origin.providerId ||
        root.id != (origin.parentSeriesMediaId ?: origin.mediaId)) return false
    // NEXT plays an available target on the watched offer; its previous episode may be retired.
    return if (parentSeries != null &&
        (continuationType == FeedContinuationType.NEXT || progress?.eventId != origin.eventId)) true
        else origin.available && media.id == origin.mediaId
}

/** All continuation surfaces share one exact-work and actual-offer selection policy. */
internal fun selectContinuationItems(items: List<FeedItem>, limit: Int = Int.MAX_VALUE): List<FeedItem> {
    if (limit <= 0 || items.isEmpty()) return emptyList()
    val selected = mutableListOf<FeedItem>()
    items.groupBy(FeedItem::personalizationNamespace).values.forEach { scoped ->
        // The indexed matcher normalizes each root once and rejects partial remake/id bridges.
        val byRoot = scoped.groupBy { it.continuationRoot().id }
        // A newer null-proof duplicate must retain current root-level denial evidence when chosen.
        val authority = byRoot.mapNotNull { (rootId, copies) ->
            val supplied = copies.flatMap { listOfNotNull(it.exactWorkRootIds, it.continuationRoot().exactWorkRootIds()) }
            if (supplied.isEmpty()) null else rootId to supplied.reduce { a, b -> a.intersect(b) }
        }.toMap()
        val observedRoots = byRoot.values.map { copies ->
            copies.map(FeedItem::continuationRoot).maxBy { it.catalogExactWorkContext()?.revision ?: 0L }
        }
        val rootIdentities = observedRoots.associate { it.id to it.exactMediaWorkIdentity() }
        val contexts = effectiveCatalogExactWorkContexts(rootIdentities,
            observedRoots.associate { it.id to it.catalogExactWorkContext(rootIdentities.getValue(it.id)) })
        val roots = observedRoots.map { root ->
            contexts[root.id]?.let { root.copy(metadata = root.metadata +
                (CATALOG_EXACT_WORK_CONTEXT to it.metadataJson())) } ?: root
        }
        val rootsById = roots.associateBy(MediaEntry::id)
        val rootGroups = groupedExactMediaCandidates(roots, { it.mediaPresentation() }, authority)
        val groupByRoot = buildMap {
            rootGroups.forEachIndexed { group, entries -> entries.forEach { put(it.id, group) } }
        }
        scoped.groupBy { groupByRoot.getValue(it.continuationRoot().id) }.values.forEach { candidates ->
            // Hashing a FeedItem also hashes its complete episode queue. Activity is tiny and
            // independent of that queue, so comparisons never use a FeedItem-keyed map.
            val latest = candidates.map(FeedItem::continuationActivity)
                .maxWithOrNull(compareBy<ContinuationActivity> { it.playedAt }.thenBy { it.eventId })!!
            val sameEvent = candidates.filter {
                val current = it.continuationActivity()
                if (latest.eventId.isNotBlank()) current.eventId == latest.eventId
                else current.playedAt == latest.playedAt
            }
            val proofs = sameEvent.flatMap { listOfNotNull(it.sourceOrigin, it.validProgressOrigin()) }
            val origin = proofs
                .filter { it.evidence != PlaybackOriginEvidence.INFERRED &&
                    it.providerId > 0L && it.mediaId.isNotBlank() && it.eventId.isNotBlank() &&
                    it.eventId == latest.eventId }
                .maxWithOrNull(compareBy<PlaybackSourceOrigin> { it.evidence.ordinal }.thenBy { it.playedAt })
                ?.let { source ->
                    // A same-source server retirement must not be hidden by a retained LOCAL proof.
                    val retired = proofs.any { it.evidence == PlaybackOriginEvidence.REMOTE &&
                        it.eventId == source.eventId && it.providerId == source.providerId &&
                        it.mediaId == source.mediaId && !it.available }
                    source.copy(available = source.available && !retired)
                }
            val eligible = sameEvent.filter { candidate ->
                candidate.continuationType == FeedContinuationType.NEXT ||
                    origin == null || origin.available || candidate.media.id != origin.mediaId
            }
            if (eligible.isEmpty()) return@forEach
            val actualTargets = origin?.let { source -> eligible.filter { it.targets(source) } }.orEmpty()
            val preferred = actualTargets.ifEmpty {
                // An old server's selected card is safer than an inferred first projection.
                eligible.filter { (it.sourceOrigin ?: it.progress?.sourceOrigin)?.evidence != PlaybackOriginEvidence.INFERRED }
                    .ifEmpty { eligible }
            }
            val chosen = preferred.maxWithOrNull(compareBy<FeedItem> {
                if (it.continuationType == FeedContinuationType.NEXT) 1 else 0
            }.thenBy { it.continuationActivity().playedAt }.thenBy { it.continuationActivity().eventId })!!
            fun PlaybackSourceOrigin.isLatestEvent(): Boolean =
                if (latest.eventId.isNotBlank()) eventId == latest.eventId
                else eventId.isBlank() && playedAt == latest.playedAt
            val selectedOrigin = origin ?: (chosen.sourceOrigin ?: chosen.progress?.sourceOrigin)
                ?.takeIf { it.isLatestEvent() }
            val root = chosen.continuationRoot()
            val currentContext = rootsById.getValue(root.id).catalogExactWorkContext()
                ?.takeIf { compatibleExactMediaWorkSnapshot(it.work, root.exactMediaWorkIdentity()) }
            val annotatedRoot = if (currentContext == null) root else root.copy(
                metadata = root.metadata + (CATALOG_EXACT_WORK_CONTEXT to currentContext.metadataJson()))
            selected += chosen.copy(
                media = if (chosen.parentSeries == null) annotatedRoot else chosen.media,
                parentSeries = chosen.parentSeries?.let { annotatedRoot },
                exactWorkRootIds = authority[root.id] ?: chosen.exactWorkRootIds,
                sourceOrigin = selectedOrigin,
                progress = chosen.progress?.let { progress ->
                    // The target episode can have an older checkpoint than the show's latest
                    // activity. Its valid nested proof belongs to that checkpoint, not the top one.
                    progress.copy(sourceOrigin = chosen.validProgressOrigin())
                },
            )
        }
    }
    return selected.sortedWith(compareByDescending<FeedItem> { it.continuationActivity().playedAt }
        .thenByDescending { it.continuationActivity().eventId }.thenBy(FeedItem::id)).take(limit)
}
