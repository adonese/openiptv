package main

import (
	"context"
	"fmt"
	"testing"
	"time"
)

// Rewatching an early episode of a long series used to look at only the next
// 100 episodes. With all of them completed, Continue Watching dropped the
// series although a later unwatched episode existed.
func TestNextEpisodeLooksPastAHundredCompletedSuccessors(t *testing.T) {
	series := versionMedia("long-running", "Long Running Show", 2010, nil)
	store := newVersionFixture(t, []Media{series})
	stored, err := store.MediaByID(t.Context(), series.ID)
	if err != nil || stored == nil {
		t.Fatalf("series lookup: %v %v", stored, err)
	}
	duration := int64(600000)
	const total = nextEpisodeCandidatePage + 3
	episodes := make([]Episode, total)
	for i := range episodes {
		episodes[i] = Episode{
			ID:         stableMediaID(series.ProviderID, MediaTypeEpisode, fmt.Sprintf("%s-%03d", series.RemoteID, i+1)),
			ProviderID: series.ProviderID, SeriesRemoteID: series.RemoteID, SeasonNumber: 1, EpisodeNumber: i + 1,
			Name: fmt.Sprintf("Episode %d", i+1), StreamURL: fmt.Sprintf("https://fixture.invalid/long/%d", i+1),
			DurationMS: &duration,
		}
	}
	if err := store.CacheEpisodes(t.Context(), *stored, episodes); err != nil {
		t.Fatal(err)
	}
	scope := versionScope(t, store, "long-running-owner")
	playedAt := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	// Episodes 2..102 are completed; the last episode is still unwatched.
	for i := 1; i < total-1; i++ {
		if _, _, err := store.AccountPutProgress(t.Context(), scope, episodes[i].ID, ProgressMutationRequest{
			PositionMS: duration, DurationMS: duration, Completed: true,
			PlayedAt: playedAt.Add(time.Duration(i) * time.Second), EventID: fmt.Sprintf("completed-%03d", i),
		}); err != nil {
			t.Fatal(err)
		}
	}
	if _, _, err := store.AccountPutProgress(t.Context(), scope, episodes[0].ID, ProgressMutationRequest{
		PositionMS: duration, DurationMS: duration, Completed: true,
		PlayedAt: playedAt.Add(10 * time.Minute), EventID: "rewatched-first-episode",
	}); err != nil {
		t.Fatal(err)
	}
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
	items, err := buildContinuationFeed(ctx, store.db, feedOptions{
		ContentType: ContentSeries, Limit: 30, IncludeLocked: true,
		ProfileID: scope.StorageProfileID, AccountScope: &scope,
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(items) != 1 || items[0].MediaID != episodes[total-1].ID || items[0].ContinuationType != ContinuationTypeNext {
		t.Fatalf("continuation=%+v, want next episode %s", items, episodes[total-1].ID)
	}
}
