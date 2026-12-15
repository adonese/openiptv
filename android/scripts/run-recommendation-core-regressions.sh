#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
KOTLINC=${KOTLINC:-$(command -v kotlinc)}
KOTLIN_HOME=${KOTLIN_HOME:-$(cd "$(dirname "$(readlink -f "$KOTLINC")")/.." && pwd)}
# Homebrew keeps the compiler distribution under libexec behind a bin wrapper.
if [[ ! -d "$KOTLIN_HOME/lib" && -d "$KOTLIN_HOME/libexec/lib" ]]; then
  KOTLIN_HOME="$KOTLIN_HOME/libexec"
fi
COROUTINES_JAR=${COROUTINES_JAR:-$KOTLIN_HOME/lib/kotlinx-coroutines-core-jvm.jar}
[[ -f "$COROUTINES_JAR" ]] || { echo "Set COROUTINES_JAR to kotlinx-coroutines-core-jvm.jar" >&2; exit 2; }
BUILD=$(mktemp -d)
trap 'rm -rf "$BUILD"' EXIT
SRC="$ROOT/app/src/main/java/dev/mohamed/openiptv"
"$KOTLINC" \
  "$SRC/domain/Models.kt" "$SRC/subtitle/SubtitleModels.kt" "$SRC/account/AccountCatalogAccess.kt" \
  "$SRC/data/RecommendationCacheModels.kt" "$SRC/data/RecommendationFeedCache.kt" \
  "$SRC/data/RecommendationRefreshPolicy.kt" "$SRC/data/RecommendationCursor.kt" \
  "$SRC/data/GuideRequestCoalescer.kt" "$SRC/data/BufferProfile.kt" \
  "$SRC/playback/PlaybackBufferPolicy.kt" "$SRC/ui/PersonalizedFeedPresentation.kt" \
  "$ROOT/app/src/test/java/dev/mohamed/openiptv/regression/RecommendationCoreAssertions.kt" \
  -cp "$COROUTINES_JAR" -include-runtime -d "$BUILD/regressions.jar"
java -cp "$BUILD/regressions.jar:$COROUTINES_JAR" dev.mohamed.openiptv.regression.RecommendationCoreAssertionsKt
