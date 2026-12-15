package dev.mohamed.openiptv.playback

import androidx.media3.common.PlaybackException
import dev.mohamed.openiptv.provider.ProviderException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationPlaybackTelemetryTest {
    @Test
    fun watchCheckpointsExcludePausesAndSeekingAndFlushOnceAtExit() {
        val signals = mutableListOf<RecommendationPlaybackSignal>()
        val telemetry = RecommendationPlaybackTelemetry(signals::add)
        telemetry.onPlayingChanged(true, 0L)
        telemetry.observe(600_000L, 3_600_000L, 60_000L)
        telemetry.onPlayingChanged(false, 70_000L)
        telemetry.observe(2_000_000L, 3_600_000L, 200_000L)
        telemetry.onPlayingChanged(true, 200_000L)
        telemetry.close(2_010_000L, 3_600_000L, 210_000L)
        telemetry.close(2_010_000L, 3_600_000L, 220_000L)
        assertEquals(listOf(60_000L, 80_000L), signals.filterIsInstance<RecommendationPlaybackSignal.Engagement>().map { it.engagedMs })
        assertEquals(80_000L, telemetry.engagedForTest())
        assertTrue(signals.filterIsInstance<RecommendationPlaybackSignal.Completion>().isEmpty())
    }

    @Test
    fun handingOffToTheNextEpisodeAtTheCreditsCompletesTheEpisodeOnce() {
        val signals = mutableListOf<RecommendationPlaybackSignal>()
        val telemetry = RecommendationPlaybackTelemetry(signals::add)
        telemetry.onPlayingChanged(true, 0L)
        telemetry.observe(1_250_000L, 1_350_000L, 1_200_000L)

        telemetry.onFinishedByNextEpisode(positionMs = 1_350_000L, durationMs = 1_350_000L, elapsedRealtimeMs = 1_210_000L)
        telemetry.close(1_300_000L, 1_350_000L, 1_220_000L)

        val completions = signals.filterIsInstance<RecommendationPlaybackSignal.Completion>()
        assertEquals(1, completions.size)
        assertEquals(1_350_000L, completions.single().positionMs)
        assertEquals(1_210_000L, completions.single().engagedMs)
    }

    @Test
    fun engagementAccruesOnlyWhileActuallyPlayingAndSeekDoesNotQualify() {
        val signals = mutableListOf<RecommendationPlaybackSignal>()
        val telemetry = RecommendationPlaybackTelemetry(emit = signals::add)

        telemetry.observe(positionMs = 90_000L, durationMs = 100_000L, elapsedRealtimeMs = 1_000L)
        telemetry.onPlayingChanged(true, elapsedRealtimeMs = 2_000L)
        telemetry.onPlayingChanged(false, elapsedRealtimeMs = 12_000L)
        telemetry.observe(positionMs = 95_000L, durationMs = 100_000L, elapsedRealtimeMs = 90_000L)

        assertEquals(10_000L, telemetry.engagedForTest())
        assertTrue(signals.isEmpty())

        telemetry.onPlayingChanged(true, elapsedRealtimeMs = 100_000L)
        telemetry.observe(positionMs = 96_000L, durationMs = 100_000L, elapsedRealtimeMs = 120_000L)

        assertEquals(30_000L, telemetry.engagedForTest())
        assertEquals(1, signals.filterIsInstance<RecommendationPlaybackSignal.QualifiedPlay>().size)
        assertEquals(
            listOf(90),
            signals.filterIsInstance<RecommendationPlaybackSignal.Progress>().map { it.milestonePercent },
        )
    }

    @Test
    fun progressMilestonesAndTerminalSignalsAreBoundedAcrossRepeatedCallbacksAndClose() {
        val signals = mutableListOf<RecommendationPlaybackSignal>()
        val telemetry = RecommendationPlaybackTelemetry(emit = signals::add)
        telemetry.onPlayingChanged(true, 0L)

        telemetry.observe(25_000L, 100_000L, 30_000L)
        telemetry.observe(25_000L, 100_000L, 31_000L)
        telemetry.observe(51_000L, 100_000L, 32_000L)
        telemetry.observe(95_000L, 100_000L, 33_000L)
        telemetry.observe(75_000L, 100_000L, 34_000L)
        telemetry.onEnded(100_000L, 100_000L, 35_000L, isVod = true)
        telemetry.onEnded(100_000L, 100_000L, 36_000L, isVod = true)
        telemetry.close(100_000L, 100_000L, 37_000L)
        telemetry.close(100_000L, 100_000L, 38_000L)

        assertEquals(1, signals.filterIsInstance<RecommendationPlaybackSignal.QualifiedPlay>().size)
        assertEquals(
            listOf(25, 50, 90),
            signals.filterIsInstance<RecommendationPlaybackSignal.Progress>().map { it.milestonePercent },
        )
        assertEquals(1, signals.filterIsInstance<RecommendationPlaybackSignal.Completion>().size)
        assertEquals(0, signals.filterIsInstance<RecommendationPlaybackSignal.Failure>().size)
    }

    @Test
    fun terminalFailureEmitsOnceAndExternalHandoffEmitsNoOutcome() {
        val failedSignals = mutableListOf<RecommendationPlaybackSignal>()
        val failed = RecommendationPlaybackTelemetry(emit = failedSignals::add)
        failed.onTerminalFailure(SafePlaybackFailure("network", "io_unspecified"), 10L)
        failed.onTerminalFailure(SafePlaybackFailure("decoder", "decoding_failed"), 20L)
        failed.onEnded(100L, 100L, 30L, isVod = true)

        assertEquals(1, failedSignals.filterIsInstance<RecommendationPlaybackSignal.Failure>().size)

        val externalSignals = mutableListOf<RecommendationPlaybackSignal>()
        val external = RecommendationPlaybackTelemetry(emit = externalSignals::add)
        external.onPlayingChanged(true, 0L)
        external.onExternalHandoff(40_000L)
        external.onEnded(100L, 100L, 41_000L, isVod = true)
        external.onTerminalFailure(SafePlaybackFailure("network", "io_unspecified"), 42_000L)

        assertTrue(externalSignals.isEmpty())
    }

    @Test
    fun completionRequiresStaticVodAndPositiveDuration() {
        fun completionCount(isVod: Boolean, durationMs: Long): Int {
            val signals = mutableListOf<RecommendationPlaybackSignal>()
            RecommendationPlaybackTelemetry(emit = signals::add).apply {
                onPlayingChanged(true, 0L)
                onEnded(10_000L, durationMs, 10_000L, isVod = isVod)
            }
            return signals.filterIsInstance<RecommendationPlaybackSignal.Completion>().size
        }

        assertEquals(1, completionCount(isVod = true, durationMs = 10_000L))
        assertEquals(0, completionCount(isVod = true, durationMs = 0L))
        assertEquals(0, completionCount(isVod = false, durationMs = 10_000L))
    }

    @Test
    fun terminalFailureCarriesMonotonicOffsetAfterQualifiedPlayWithoutEngagementPayload() {
        val signals = mutableListOf<RecommendationPlaybackSignal>()
        val telemetry = RecommendationPlaybackTelemetry(
            emit = signals::add,
            attemptStartedElapsedRealtimeMs = 1_000L,
        )
        telemetry.onPlayingChanged(true, 1_000L)
        telemetry.observe(30_000L, 100_000L, 31_000L)
        telemetry.onTerminalFailure(
            SafePlaybackFailure("network", "io_unspecified"),
            elapsedRealtimeMs = 41_000L,
        )

        assertEquals(30_000L, signals.filterIsInstance<RecommendationPlaybackSignal.QualifiedPlay>().single().engagedMs)
        assertEquals(
            40_000L,
            signals.filterIsInstance<RecommendationPlaybackSignal.Failure>().single().occurredAfterAttemptMs,
        )
    }

    @Test
    fun failureClassificationNeverUsesMessagesUrlsOrHeaders() {
        val playerFailure = classifyPlaybackFailure(
            errorCode = PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            errorCodeName = "ERROR_CODE_IO_UNSPECIFIED",
        )
        val serialized = listOfNotNull(
            playerFailure.category,
            playerFailure.code,
            playerFailure.httpStatus?.toString(),
        ).joinToString(" ").lowercase()
        assertFalse("https" in serialized)
        assertFalse("password" in serialized)
        assertFalse("bearer" in serialized)
        assertFalse("secret" in serialized)
        assertTrue(Regex("^[a-z0-9._:~-]+$").matches(playerFailure.category))
        assertTrue(Regex("^[a-z0-9._:~-]+$").matches(playerFailure.code))

        assertEquals(
            SafePlaybackFailure("provider", "resolution_failed"),
            classifyPlaybackResolutionFailure(ProviderException("https://secret.invalid?token=bad")),
        )
        assertNull(classifyPlaybackResolutionFailure(AssertionError("https://secret.invalid")))
    }
}
