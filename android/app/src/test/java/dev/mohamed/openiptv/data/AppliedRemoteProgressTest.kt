package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.CanonicalEpisodeTarget
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.PlaybackOriginEvidence
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.PlaybackSourceOrigin
import dev.mohamed.openiptv.domain.WatchProgress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppliedRemoteProgressTest {
    private val playedAt = 1_794_000_000_000L
    private val remote = WatchProgress(
        mediaId = "1:episode:e1", positionMs = 600_000L, durationMs = 2_400_000L,
        completed = false, playedAt = playedAt, eventId = "event-1",
    )
    private val held = AppliedProgressEvidence(eventId = "event-1", playedAt = playedAt)

    private val origin = PlaybackSourceOrigin(
        mediaId = "1:episode:e1", parentSeriesMediaId = "1:series:s1", providerId = 1L,
        eventId = "event-1", playedAt = playedAt, available = true,
    )
    private val heldSource = held.copy(
        sourceEventId = "event-1", sourceKind = PlaybackOriginEvidence.REMOTE.name,
        sourceMediaId = "1:episode:e1", sourcePlayedAt = playedAt, sourceAvailable = true,
    )

    private val target = CanonicalEpisodeTarget(
        snapshot = PlaybackProgressSourceSnapshot(
            mediaId = "1:episode:e1", providerId = 1L, rootMediaId = "1:series:s1",
            mediaType = ContentType.EPISODE, canonicalTitle = "Show", year = 2020,
            externalIds = emptyMap(), seasonNumber = 2, episodeNumber = 5,
        ),
        serverMediaId = "9:episode:e1", serverSeriesId = "9:series:s1", serverProviderId = 9L,
        exactWorkRevision = 3L, accountNamespace = "acct-a",
    )

    @Test
    fun theSameHeldEventIsAlreadyApplied() {
        assertTrue(remoteProgressAlreadyApplied(remote, held))
    }

    @Test
    fun aMissingNewerOrDifferentlyTimedEventIsImported() {
        assertFalse(remoteProgressAlreadyApplied(remote, null))
        assertFalse(remoteProgressAlreadyApplied(remote.copy(eventId = "event-2", playedAt = playedAt + 1L), held))
        assertFalse(remoteProgressAlreadyApplied(remote.copy(playedAt = playedAt + 1L), held))
        // A tombstone or a completion is a new event on the server.
        assertFalse(remoteProgressAlreadyApplied(remote.copy(eventId = "event-2", removed = true), held))
        assertFalse(remoteProgressAlreadyApplied(remote.copy(eventId = "event-2", completed = true), held))
    }

    @Test
    fun aSourceOriginNeedsItsProofForTheSameEvent() {
        val withOrigin = remote.copy(sourceOrigin = origin)
        assertTrue(remoteProgressAlreadyApplied(withOrigin, heldSource))
        assertFalse("No proof yet", remoteProgressAlreadyApplied(withOrigin, held))
        assertFalse(remoteProgressAlreadyApplied(withOrigin, heldSource.copy(sourceEventId = "event-0")))
        assertFalse("Availability changed", remoteProgressAlreadyApplied(withOrigin.copy(
            sourceOrigin = origin.copy(available = false)), heldSource))
        assertFalse("Another offer", remoteProgressAlreadyApplied(withOrigin, heldSource.copy(sourceMediaId = "1:episode:e9")))
        assertFalse("Inferred proof can still become remote evidence", remoteProgressAlreadyApplied(
            withOrigin, heldSource.copy(sourceKind = PlaybackOriginEvidence.INFERRED.name)))
    }

    @Test
    fun thisDevicesOwnProofWinsExceptForTheSameOffersAvailability() {
        val local = heldSource.copy(sourceKind = PlaybackOriginEvidence.LOCAL.name)
        val withOrigin = remote.copy(sourceOrigin = origin)
        assertTrue(remoteProgressAlreadyApplied(withOrigin, local))
        assertTrue(remoteProgressAlreadyApplied(withOrigin, local.copy(sourceMediaId = "1:episode:alias")))
        assertFalse(remoteProgressAlreadyApplied(withOrigin, local.copy(sourceAvailable = false)))
    }

    @Test
    fun anEpisodeTargetNeedsItsCoordinatesUnlessItIsATombstoneOrReset() {
        val withTarget = remote.copy(episodeTarget = target)
        assertFalse(remoteProgressAlreadyApplied(withTarget, held))
        assertFalse(remoteProgressAlreadyApplied(withTarget, held.copy(seasonNumber = 2, episodeNumber = 4)))
        assertTrue(remoteProgressAlreadyApplied(withTarget, held.copy(seasonNumber = 2, episodeNumber = 5)))
        assertTrue(remoteProgressAlreadyApplied(withTarget.copy(removed = true), held))
        assertTrue(remoteProgressAlreadyApplied(withTarget.copy(positionMs = 0L), held))
    }
}
