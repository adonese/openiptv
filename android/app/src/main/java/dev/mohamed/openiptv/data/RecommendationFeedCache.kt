package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PersonalizedFeed
import dev.mohamed.openiptv.domain.RecommendationAction as DomainRecommendationAction
import dev.mohamed.openiptv.domain.RecommendationReasonCode as DomainRecommendationReasonCode
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace

/**
 * Converts a complete server recommendation response into the URL-free durable representation.
 * Continue Watching remains owned by the progress cache and is deliberately never copied here.
 */
internal fun PersonalizedFeed.toCachedRecommendationSnapshotOrNull(
    providerId: Long,
): CachedRecommendationSnapshot? {
    require(providerId > 0L) { "Provider id must be positive" }
    require(
        profileId == DEFAULT_PERSONALIZATION_PROFILE_ID ||
            profileId == LEGACY_PERSONALIZATION_NAMESPACE ||
            profileId.isAccountPersonalizationNamespace()
    ) {
        "Personalization namespace is invalid"
    }
    val recommendationSections = sections
        .filterNot { it.id == CONTINUATION_SECTION_ID }
        .map { section ->
            // /me/home's synthetic row interleaves resume episodes with ranked picks.
            // Resume cards have no delivery/work identity and belong to the progress cache.
            section.copy(items = section.items.filter { item ->
                section.id != "personalized" || item.continuationType == FeedContinuationType.START
            })
        }
    val hasCompleteHeader = snapshotId.isNotBlank() &&
        feedRevision.isNotBlank() &&
        algorithmVersion.isNotBlank() &&
        expiresAt != null
    if (!hasCompleteHeader && recommendationSections.isEmpty()) return null
    require(hasCompleteHeader) { "Recommendation snapshot metadata is incomplete" }

    return CachedRecommendationSnapshot(
        scope = PersonalizationScope(providerId, profileId),
        snapshotId = snapshotId,
        feedRevision = feedRevision,
        algorithmVersion = algorithmVersion,
        generatedAt = generatedAt,
        expiresAt = requireNotNull(expiresAt),
        sections = recommendationSections.map { section ->
            CachedRecommendationSection(
                sectionId = section.id,
                title = section.title,
                nextCursor = section.nextCursor,
                semantic = section.semantic,
                items = section.items.mapIndexed { position, item ->
                    require(item.media.providerId == providerId) {
                        "Recommendation media belongs to another provider"
                    }
                    CachedRecommendationItem(
                        itemId = item.id,
                        deliveryId = item.deliveryId,
                        canonicalWorkId = item.canonicalWorkId,
                        offerId = item.offerId,
                        playableMediaId = item.media.id,
                        rank = item.rank ?: position,
                        reasonCode = item.reasonCode.toCachedReasonCode(),
                        reasonParameters = item.reasonParameters,
                        sourceSectionId = item.sectionId,
                        sourceRowIndex = item.rowIndex,
                        allowedActions = item.allowedActions.mapTo(linkedSetOf()) {
                            RecommendationAction.valueOf(it.name)
                        },
                    )
                },
            )
        },
    )
}

/** Rebuilds recommendation rows only from media that still exists in this provider's catalog. */
internal fun StoredRecommendationSnapshot.materializeRecommendationFeed(
    includeLocked: Boolean,
    limit: Int,
    resolveMedia: (String) -> MediaEntry?,
    isSuppressed: (String) -> Boolean,
): PersonalizedFeed {
    val safeLimit = limit.coerceAtLeast(0)
    val snapshot = snapshot
    // The same work may be projected into many semantic shelves; do not repeat database
    // lookups for each projection. Cache misses too, so removed media costs one read.
    val mediaById = mutableMapOf<String, MediaEntry?>()
    val suppressedByWork = mutableMapOf<String, Boolean>()
    val sections = if (safeLimit == 0) {
        emptyList()
    } else {
        snapshot.sections.mapIndexedNotNull { rowIndex, section ->
            val items = section.items.mapNotNull { cached ->
                if (suppressedByWork.getOrPut(cached.canonicalWorkId) {
                        isSuppressed(cached.canonicalWorkId)
                    }) return@mapNotNull null
                if (!mediaById.containsKey(cached.playableMediaId)) {
                    mediaById[cached.playableMediaId] = resolveMedia(cached.playableMediaId)
                }
                val media = mediaById[cached.playableMediaId]
                    ?.takeIf { it.providerId == snapshot.scope.providerId }
                    ?.takeUnless { it.hidden || it.userHidden }
                    ?.takeIf { includeLocked || !it.locked }
                    ?: return@mapNotNull null
                FeedItem(
                    id = cached.itemId,
                    continuationType = FeedContinuationType.START,
                    media = media,
                    canonicalWorkId = cached.canonicalWorkId,
                    offerId = cached.offerId,
                    deliveryId = cached.deliveryId,
                    snapshotId = snapshot.snapshotId,
                    feedRevision = snapshot.feedRevision,
                    algorithmVersion = snapshot.algorithmVersion,
                    sectionId = cached.sourceSectionId.ifBlank { section.sectionId },
                    rowIndex = cached.sourceRowIndex ?: rowIndex,
                    personalizationNamespace = snapshot.scope.profileId,
                    rank = cached.rank,
                    reasonCode = DomainRecommendationReasonCode.valueOf(cached.reasonCode.name),
                    reasonParameters = cached.reasonParameters,
                    allowedActions = cached.allowedActions.mapTo(linkedSetOf()) {
                        DomainRecommendationAction.valueOf(it.name)
                    },
                )
            }.take(safeLimit)
            FeedSection(
                section.sectionId, section.title, items,
                nextCursor = section.nextCursor,
                semantic = section.semantic,
            ).takeIf { items.isNotEmpty() || section.nextCursor != null }
        }
    }
    return PersonalizedFeed(
        generatedAt = snapshot.generatedAt,
        sections = sections,
        profileId = snapshot.scope.profileId,
        snapshotId = snapshot.snapshotId,
        feedRevision = snapshot.feedRevision,
        algorithmVersion = snapshot.algorithmVersion,
        expiresAt = snapshot.expiresAt,
        stale = stale,
    )
}

private fun DomainRecommendationReasonCode?.toCachedReasonCode(): RecommendationReasonCode =
    this?.let { RecommendationReasonCode.valueOf(it.name) } ?: RecommendationReasonCode.EXPLORE

internal const val CONTINUATION_SECTION_ID = "continue_watching"
