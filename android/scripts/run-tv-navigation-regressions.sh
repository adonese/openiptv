#!/usr/bin/env bash
set -euo pipefail

project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
readonly project_root
readonly target="${OPENIPTV_NAVIGATION_TARGET:-managed}"
readonly -a unit_test_patterns=(
    "dev.mohamed.openiptv.playback.DiscoveryPreviewPolicyTest"
    "dev.mohamed.openiptv.ui.PlayerOverlayFocusPolicyTest"
    "dev.mohamed.openiptv.ui.TvDiscoveryFocusStateTest"
    "dev.mohamed.openiptv.ui.TvDiscoveryLayoutTest"
    "dev.mohamed.openiptv.ui.LibraryAndSearchLoadStateTest"
    "dev.mohamed.openiptv.ui.DetailsLoadStateTest"
    "dev.mohamed.openiptv.ui.TvLibraryArrangementTest"
    "dev.mohamed.openiptv.ui.TvBrowseRowStateTest"
    "dev.mohamed.openiptv.data.SeriesDetailsCacheTest"
)
readonly -a instrumentation_methods=(
    "dev.mohamed.openiptv.ui.TvBrowseSpotlightUiTest#liveControlsDownRestoresFirstChannelAfterFavoritesScrollSideways"
    "dev.mohamed.openiptv.ui.TvBrowseSpotlightUiTest#downFromNavigationRestoresLiveControlsAfterTheirHeaderLeavesComposition"
    "dev.mohamed.openiptv.ui.TvFocusCarouselUiTest#browseHeaderDownTargetsTheFirstRankedCardInsteadOfTheNearestCard"
    "dev.mohamed.openiptv.ui.SearchUiTest#tvSearchQualityMetadataDoesNotInterruptHorizontalDpadFocus"
    "dev.mohamed.openiptv.ui.DetailsScreenUiTest#televisionDpadMovesFromSeriesActionAcrossSeasonsAndIntoEpisodes"
    "dev.mohamed.openiptv.ui.TvEpisodeNavigationUiTest#downAndUpTraverseVirtualizedEpisodesAndReturnToSeasonAndPlay"
    "dev.mohamed.openiptv.ui.TvEpisodeNavigationUiTest#upFromFirstEpisodeRestoresTheSelectedSeasonOutsideHorizontalViewport"
    "dev.mohamed.openiptv.ui.TvEpisodeNavigationUiTest#aNewHorizontalMoveCancelsThePendingSectionFocus"
    "dev.mohamed.openiptv.ui.DetailsScreenUiTest#continuationEpisodePlaysWhileTheRemainingSeasonsLoadWithoutStealingFocus"
    "dev.mohamed.openiptv.ui.DetailsScreenUiTest#episodeProgressAndFocusKeepRowsTheSameSize"
    "dev.mohamed.openiptv.ui.PlayerUiTest#subtitleSelectionReturnsRemoteFocusToPlayPauseInsteadOfReopeningSubtitles"
    "dev.mohamed.openiptv.ui.TvLibraryLoadingStabilityUiTest#recommendationArrivalDoesNotMoveOrStealFocusFromCatalogTile"
    "dev.mohamed.openiptv.ui.TvLibraryLoadingStabilityUiTest#seriesContinuationArrivalDoesNotMoveOrStealFocusFromCatalogTile"
    "dev.mohamed.openiptv.ui.TvLibraryLoadingStabilityUiTest#seriesFavoritesLeadTheCatalogWhenAlreadyAvailable"
    "dev.mohamed.openiptv.ui.TvLibraryLoadingStabilityUiTest#lateSeriesHistoryAndFavoritesAreReachableBeforeTheRemainingCatalog"
    "dev.mohamed.openiptv.ui.TvLibraryLoadingStabilityUiTest#lateMovieHistoryAndFavoritesAreReachableBeforeTheRemainingCatalog"
    "dev.mohamed.openiptv.ui.TvLibraryLoadingStabilityUiTest#latePersonalShelvesPreserveTheThirdCatalogRowWhileBrowsing"
    "dev.mohamed.openiptv.ui.TvFocusCarouselUiTest#horizontalSelectionDoesNotRebindUnchangedCards"
    "dev.mohamed.openiptv.ui.TvFocusCarouselUiTest#focusedCardShowsItsDetailsWithin150Milliseconds"
    "dev.mohamed.openiptv.ui.TelevisionNavigationUiTest"
    "dev.mohamed.openiptv.ui.TvBrowseLoadingNavigationUiTest"
    "dev.mohamed.openiptv.ui.TvBrowsePreparationUiTest"
    "dev.mohamed.openiptv.ui.TvBrowseRouteRestorationUiTest"
    "dev.mohamed.openiptv.ui.TvLiveHeaderPreparationUiTest"
    "dev.mohamed.openiptv.ui.BrowseJourneyFocusUiTest#dpadEpisodePlayerBackRestoresTheFocusedEpisode"
)

case "$target" in
    connected|managed|both) ;;
    *)
        printf 'OPENIPTV_NAVIGATION_TARGET must be connected, managed, or both (received %q).\n' "$target" >&2
        exit 2
        ;;
esac

assert_no_fire_tv_for_connected_gradle() {
    [[ "$target" == connected || "$target" == both ]] || return 0
    command -v adb >/dev/null 2>&1 || {
        printf 'adb is required for OPENIPTV_NAVIGATION_TARGET=%s.\n' "$target" >&2
        exit 3
    }

    # AGP's connected-device task can reinstall the target package and the suite may mutate
    # settings. Keep instrumentation on an emulator. Routine Fire TV updates use a direct,
    # same-signature `adb install -r` and never clear app data.
    local connected_serial state features
    while read -r connected_serial state _; do
        [[ "$state" == device ]] || continue
        features="$(adb -s "$connected_serial" shell pm list features 2>/dev/null | tr -d '\r')"
        if grep -Fq 'feature:amazon.hardware.fire_tv' <<< "$features"; then
            printf 'Refusing Gradle connectedDebugAndroidTest on Fire TV %s. Run instrumentation on an emulator; use adb install -r for Fire TV updates.\n' \
                "$connected_serial" >&2
            exit 4
        fi
    done < <(adb devices | tr -d '\r' | tail -n +2)
}

assert_no_fire_tv_for_connected_gradle

cd "$project_root"
readonly -a gradle=(bash ./gradlew --no-daemon --console=plain)

declare -a unit_args=(":app:testDebugUnitTest")
for pattern in "${unit_test_patterns[@]}"; do
    unit_args+=(--tests "$pattern")
done
"${gradle[@]}" "${unit_args[@]}"

focused_tests=$(IFS=,; printf '%s' "${instrumentation_methods[*]}")
readonly focused_tests
readonly instrumentation_property="-Pandroid.testInstrumentationRunnerArguments.class=$focused_tests"

animation_snapshot=""
restore_animations() {
    [[ -n "$animation_snapshot" ]] || return 0
    local key value
    while IFS='=' read -r key value; do
        [[ -n "$key" && -n "$value" ]] || continue
        adb shell settings put global "$key" "$value" >/dev/null 2>&1 || true
    done <<< "$animation_snapshot"
}

prepare_connected_device() {
    command -v adb >/dev/null 2>&1 || {
        printf 'adb is required for OPENIPTV_NAVIGATION_TARGET=%s.\n' "$target" >&2
        exit 3
    }
    adb get-state >/dev/null

    local key value
    for key in window_animation_scale transition_animation_scale animator_duration_scale; do
        value="$(adb shell settings get global "$key" | tr -d '\r')"
        animation_snapshot+="$key=$value"$'\n'
        adb shell settings put global "$key" 0
    done
    trap restore_animations EXIT
}

run_connected() {
    prepare_connected_device
    "${gradle[@]}" "$instrumentation_property" :app:connectedDebugAndroidTest
}

run_managed() {
    "${gradle[@]}" "$instrumentation_property" :app:managedPhoneApi36DebugAndroidTest
}

case "$target" in
    connected)
        run_connected
        ;;
    managed)
        run_managed
        ;;
    both)
        run_managed
        run_connected
        ;;
esac
