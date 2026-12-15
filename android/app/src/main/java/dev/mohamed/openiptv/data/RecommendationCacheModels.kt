package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.FeedSectionSemantic

const val DEFAULT_PERSONALIZATION_PROFILE_ID = "default"

data class PersonalizationScope(
    val providerId: Long,
    val profileId: String = DEFAULT_PERSONALIZATION_PROFILE_ID,
)

enum class RecommendationReasonCode {
    BECAUSE_YOU_WATCHED,
    BECAUSE_GENRE,
    SHARED_CAST,
    TOP_IN_GENRE,
    NEW_FOR_YOU,
    HIDDEN_GEM,
    EXPLORE,
    EDITORIAL,
    DIVERSE_POPULAR,
}

enum class RecommendationAction {
    PLAY,
    DETAILS,
    MORE_LIKE_THIS,
    NOT_INTERESTED,
    ALREADY_WATCHED,
}

data class CachedRecommendationItem(
    val itemId: String,
    val deliveryId: String,
    val canonicalWorkId: String,
    /** Stable server-side provider-offer identity; empty only for pre-v11 cache rows. */
    val offerId: String = "",
    /** Local, provider-namespaced playable media id. Never a stream URL. */
    val playableMediaId: String,
    val rank: Int,
    val reasonCode: RecommendationReasonCode,
    val reasonParameters: Map<String, String> = emptyMap(),
    val allowedActions: Set<RecommendationAction> = emptySet(),
    /** Original ranking row, not the semantic shelf which projects this item. */
    val sourceSectionId: String = "",
    val sourceRowIndex: Int? = null,
)

data class CachedRecommendationSection(
    val sectionId: String,
    val title: String,
    val items: List<CachedRecommendationItem>,
    val nextCursor: String? = null,
    val semantic: FeedSectionSemantic? = null,
)

data class CachedRecommendationSnapshot(
    val scope: PersonalizationScope,
    val snapshotId: String,
    val feedRevision: String,
    val algorithmVersion: String,
    val generatedAt: Long,
    val expiresAt: Long,
    val sections: List<CachedRecommendationSection>,
)

data class StoredRecommendationSnapshot(
    val snapshot: CachedRecommendationSnapshot,
    val storedAt: Long,
    val stale: Boolean,
)
