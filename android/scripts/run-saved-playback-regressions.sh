#!/usr/bin/env bash
set -euo pipefail

project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
readonly project_root

# This suite is deliberately managed-device only. Never reinstall/instrument the
# signed-in emulator or physical Fire TV to run behavioral regression fixtures.
if (( $# )); then
    printf 'Usage: bash scripts/run-saved-playback-regressions.sh\n' >&2
    exit 2
fi
readonly -a gradle=(bash ./gradlew --no-daemon --console=plain --max-workers=2)
readonly -a unit_test_patterns=(
    "dev.mohamed.openiptv.ui.KnownSeriesResumeNavigationTest"
    "dev.mohamed.openiptv.ui.SavedSeriesEpisodeRecoveryTest"
    "dev.mohamed.openiptv.data.PlaybackStartPolicyTest"
    "dev.mohamed.openiptv.playback.PlaybackCheckpointPolicyTest"
    "dev.mohamed.openiptv.ui.StartupAttemptTest"
    "dev.mohamed.openiptv.playback.LiveStreamRecoveryTest"
    "dev.mohamed.openiptv.ui.PlaybackErrorUiTextTest"
    "dev.mohamed.openiptv.ui.ArtworkResolutionTest"
    "dev.mohamed.openiptv.playback.PlaybackThumbnailPolicyTest"
    "dev.mohamed.openiptv.playback.PlaybackMediaItemsTest"
    "dev.mohamed.openiptv.ui.ContinuationFeedStateTest.cachedAndRemoteContinuationPublishBeforeDelayedGenericRows"
    "dev.mohamed.openiptv.ui.ContinuationFeedStateTest.feedFailureRetainsPublishedContinuationAndGenericRows"
    "dev.mohamed.openiptv.ui.ContinuationFeedStateTest.localContinuationPublishesWhileRemoteRefreshRemainsInProgress"
)
readonly -a instrumentation_methods=(
    "dev.mohamed.openiptv.data.ExactVersionProgressPersistenceTest#coldAccountActivationReusesReconciledWatchHistory"
    "dev.mohamed.openiptv.data.ExactVersionProgressPersistenceTest#coldGuestActivationReusesReconciledWatchHistory"
    "dev.mohamed.openiptv.data.ExactVersionProgressPersistenceTest#legacyAccountMergeReconcilesOnlyChangedCheckpointsBeforeSameOwnerStartup"
    "dev.mohamed.openiptv.data.AccountReadResponsivenessTest"
    "dev.mohamed.openiptv.ui.SeriesMissingEpisodeResumeTest"
    "dev.mohamed.openiptv.ui.SeriesEpisodesPlaybackIndependenceTest"
    "dev.mohamed.openiptv.ui.KnownSeriesResumeWriterIndependenceTest"
    "dev.mohamed.openiptv.ui.SavedSeriesPlaybackJourneyTest"
    "dev.mohamed.openiptv.ui.LiveChannelPlaybackJourneyTest"
    "dev.mohamed.openiptv.playback.LiveStreamRecoveryDeviceTest"
    "dev.mohamed.openiptv.playback.LiveBufferDeadlockDeviceTest"
    "dev.mohamed.openiptv.playback.ResilientAc3ReaderTest"
    "dev.mohamed.openiptv.playback.TelevisionPlaybackBufferTest"
    "dev.mohamed.openiptv.ui.LivePreviewHandoffTest"
    "dev.mohamed.openiptv.playback.PlaybackThumbnailStoreTest"
    "dev.mohamed.openiptv.ui.ArtworkResolutionUiTest"
    "dev.mohamed.openiptv.ui.PlayerPlaybackOwnershipTest"
    "dev.mohamed.openiptv.ui.PlaybackSubtitleSurfaceTest"
    "dev.mohamed.openiptv.ui.DiscoveryPreviewQualityUiTest"
)

cd "$project_root"
unit_args=(":app:testDebugUnitTest")
for pattern in "${unit_test_patterns[@]}"; do
    unit_args+=(--tests "$pattern")
done
"${gradle[@]}" "${unit_args[@]}"

focused_tests=$(IFS=,; printf '%s' "${instrumentation_methods[*]}")
"${gradle[@]}" \
    "-Pandroid.testInstrumentationRunnerArguments.class=$focused_tests" \
    :app:managedPhoneApi36DebugAndroidTest
