package dev.mohamed.openiptv.domain

/** Immutable, credential-free intent captured before resolving or checkpointing a provider offer. */
data class PlaybackProgressSourceSnapshot(
    val mediaId: String,
    val providerId: Long,
    val rootMediaId: String,
    val mediaType: ContentType,
    val canonicalTitle: String,
    val year: Int?,
    val externalIds: Map<String, String>,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val providerConfigurationRevision: Long? = null,
)

fun MediaEntry.playbackProgressSourceSnapshot(
    episode: Episode? = null,
    providerConfigurationRevision: Long? = null,
): PlaybackProgressSourceSnapshot {
    require(episode == null || (episode.providerId == providerId && episode.seriesRemoteId == remoteId)) {
        "Playback intent crossed its original series/provider"
    }
    val episodeEntry = type == ContentType.EPISODE
    val workEntry = if (episodeEntry) copy(
        type = ContentType.SERIES,
        name = metadata["series_name"].orEmpty().ifBlank { name },
    ) else this
    val work = workEntry.exactMediaWorkIdentity()
    return PlaybackProgressSourceSnapshot(
        mediaId = episode?.id ?: id,
        providerId = providerId,
        rootMediaId = if (episodeEntry) metadata["series_id"].orEmpty().ifBlank { id } else id,
        mediaType = if (episode != null) ContentType.EPISODE else type,
        canonicalTitle = work.title,
        year = work.year,
        externalIds = work.externalIds,
        seasonNumber = episode?.seasonNumber ?: metadata["season_number"]?.toIntOrNull(),
        episodeNumber = episode?.episodeNumber ?: metadata["episode_number"]?.toIntOrNull(),
        providerConfigurationRevision = providerConfigurationRevision,
    )
}

internal fun PlaybackProgressSourceSnapshot.workIdentity() = ExactMediaWorkIdentity(
    type = if (mediaType == ContentType.EPISODE) ContentType.SERIES else mediaType,
    title = canonicalTitle,
    year = year,
    externalIds = externalIds,
)

internal fun compatiblePlaybackProgressSnapshots(
    expected: PlaybackProgressSourceSnapshot,
    current: PlaybackProgressSourceSnapshot,
): Boolean {
    if (expected.mediaId != current.mediaId || expected.providerId != current.providerId ||
        expected.rootMediaId != current.rootMediaId || expected.mediaType != current.mediaType) return false
    if (expected.providerConfigurationRevision != null && current.providerConfigurationRevision != null &&
        expected.providerConfigurationRevision != current.providerConfigurationRevision) return false
    if (expected.seasonNumber != null && expected.seasonNumber >= 0 &&
        current.seasonNumber != null && current.seasonNumber >= 0 &&
        expected.seasonNumber != current.seasonNumber) return false
    if (expected.episodeNumber != null && expected.episodeNumber > 0 &&
        current.episodeNumber != null && current.episodeNumber > 0 &&
        expected.episodeNumber != current.episodeNumber) return false
    return compatibleExactMediaWorkSnapshot(expected.workIdentity(), current.workIdentity())
}
