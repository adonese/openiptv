package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import dev.mohamed.openiptv.data.ContentRating
import dev.mohamed.openiptv.data.PersonalizationBoundary
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.PlaybackSpec

/** A frozen, credential-free identity. Queue enrichment cannot change the rating recipient. */
data class PlayerRatingIdentity(
    val mediaId: String,
    val attempt: Long,
    val source: PlaybackProgressSourceSnapshot,
    val boundary: PersonalizationBoundary,
)

data class PlayerRatingState(
    val identity: PlayerRatingIdentity? = null,
    val target: MediaEntry? = null,
    val rating: ContentRating? = null,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val status: String? = null,
    val error: Boolean = false,
)

internal fun PlaybackSpec.playerRatingIdentity(): PlayerRatingIdentity? {
    val source = progressSourceSnapshot ?: return null
    val namespace = progressAccountNamespace.takeIf { it.isNotBlank() } ?: return null
    val epoch = progressAccountEpoch.takeIf { it >= 0L } ?: return null
    if (isLive || isOneOff || !durableProgressAllowed ||
        source.mediaType !in setOf(ContentType.MOVIE, ContentType.EPISODE) ||
        source.mediaId != mediaId || source.providerConfigurationRevision == null) return null
    return PlayerRatingIdentity(mediaId, playbackAttempt, source, PersonalizationBoundary(namespace, epoch))
}

internal fun movieEndRatingEligible(
    identity: PlayerRatingIdentity?,
    foreground: Boolean,
    inPictureInPicture: Boolean,
    engagedMs: Long,
    positionMs: Long,
    durationMs: Long,
    explicitlySoughtToEnd: Boolean,
): Boolean = identity?.source?.mediaType == ContentType.MOVIE && foreground && !inPictureInPicture &&
    engagedMs >= 30_000L && durationMs > 0L && positionMs >= durationMs - 1_000L &&
    !explicitlySoughtToEnd

/** Rating navigation wins even when a previously queued seek has not committed yet. */
internal fun playerRatingOwnsKey(rowFocused: Boolean, keyCode: Int): Boolean =
    rowFocused && keyCode in setOf(
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
    )
