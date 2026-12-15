package webapp

import (
	"math"
	"strconv"
	"testing"
)

func TestEpisodePageRejectsParsedIntegerBeyondAvailablePagesBeforeMultiplication(t *testing.T) {
	episodes := make([]Episode, 41)
	for index := range episodes {
		episodes[index] = Episode{ID: strconv.Itoa(index + 1), SeriesID: "series", SeasonNumber: 1, EpisodeNumber: index + 1}
	}
	views, _, _, previous, next := episodePageViews(episodes, "series", "1", strconv.FormatInt(math.MaxInt64, 10), func(Media) string { return "" })
	if len(views) != 40 || views[0].ID != "1" {
		t.Fatalf("oversized page did not safely restart at page one: len=%d, first=%#v", len(views), views[0])
	}
	if previous != "" || next == "" {
		t.Fatalf("page navigation = previous %q, next %q", previous, next)
	}
}
