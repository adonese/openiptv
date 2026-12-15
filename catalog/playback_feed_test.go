package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"reflect"
	"strings"
	"testing"
	"time"
)

func newFeedFixture(t *testing.T) (*Store, Media, Media, []Episode) {
	t.Helper()
	store, err := openSQLiteTestStore(t.TempDir()+"/catalog.db", "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	cfg := Config{
		ListenAddr:       ":0",
		UpstreamBaseURL:  "http://example.invalid",
		UpstreamUsername: "user",
		UpstreamPassword: "pass",
		ProviderName:     "test",
		SyncInterval:     time.Hour,
	}
	provider, err := store.EnsureProvider(context.Background(), cfg)
	if err != nil {
		t.Fatal(err)
	}
	generation, err := store.NextGeneration(context.Background(), provider.ID)
	if err != nil {
		t.Fatal(err)
	}
	movieDuration := int64(6_000_000)
	series := Media{
		ID: stableMediaID(provider.ID, ContentSeries, "series-1"), ProviderID: provider.ID,
		RemoteID: "series-1", Type: ContentSeries, Name: "Space Detectives",
		CategoryRemoteID: "series-scifi", LogoURL: "https://images.invalid/series.jpg",
		Genre: "Sci-Fi", Rating: feedFloat(9.0),
	}
	movie := Media{
		ID: stableMediaID(provider.ID, ContentMovie, "movie-1"), ProviderID: provider.ID,
		RemoteID: "movie-1", Type: ContentMovie, Name: "Moon Mystery",
		CategoryRemoteID: "movies-scifi", DurationMS: &movieDuration, Rating: feedFloat(8.5),
	}
	recommendedMovie := Media{
		ID: stableMediaID(provider.ID, ContentMovie, "movie-2"), ProviderID: provider.ID,
		RemoteID: "movie-2", Type: ContentMovie, Name: "Mars Mystery",
		CategoryRemoteID: "movies-scifi", Rating: feedFloat(9.5),
	}
	errorMovie := Media{
		ID: stableMediaID(provider.ID, ContentMovie, "movie-error"), ProviderID: provider.ID,
		RemoteID: "movie-error", Type: ContentMovie, Name: "Broken Mystery",
		CategoryRemoteID: "movies-scifi", Rating: feedFloat(10),
	}
	lockedMovie := Media{
		ID: stableMediaID(provider.ID, ContentMovie, "movie-locked"), ProviderID: provider.ID,
		RemoteID: "movie-locked", Type: ContentMovie, Name: "Locked Mystery",
		CategoryRemoteID: "movies-scifi", Rating: feedFloat(9.9), Locked: true,
	}
	_, err = store.ReplaceCatalog(context.Background(), provider, generation, []Category{
		{ProviderID: provider.ID, RemoteID: "movies-scifi", Type: ContentMovie, Name: "Sci-Fi"},
		{ProviderID: provider.ID, RemoteID: "series-scifi", Type: ContentSeries, Name: "Sci-Fi"},
	}, func(writer *CatalogTx) error {
		for _, media := range []Media{movie, recommendedMovie, errorMovie, lockedMovie, series} {
			if err := writer.UpsertMedia(context.Background(), media); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := store.UpdateCheck(context.Background(), errorMovie.ID, Health{Status: "error"}); err != nil {
		t.Fatal(err)
	}
	episodeDuration := int64(2_400_000)
	episodes := []Episode{
		{ID: stableMediaID(provider.ID, MediaTypeEpisode, "episode-1"), ProviderID: provider.ID, SeriesRemoteID: series.RemoteID, SeasonNumber: 1, EpisodeNumber: 1, Name: "Arrival", StreamURL: "https://stream.invalid/1", DurationMS: &episodeDuration},
		{ID: stableMediaID(provider.ID, MediaTypeEpisode, "episode-2"), ProviderID: provider.ID, SeriesRemoteID: series.RemoteID, SeasonNumber: 1, EpisodeNumber: 2, Name: "Signal", StreamURL: "https://stream.invalid/2", DurationMS: &episodeDuration},
	}
	if err := store.CacheEpisodes(context.Background(), series, episodes); err != nil {
		t.Fatal(err)
	}
	return store, movie, series, episodes
}

func feedFloat(value float64) *float64 { return &value }

func publishFixtureRecommendationSnapshot(t *testing.T, store *Store, mediaIDs ...string) MaterializedRecommendationSnapshot {
	t.Helper()
	now := time.Now().UTC().Truncate(time.Millisecond)
	for index, mediaID := range mediaIDs {
		offer, err := store.IndexCatalogOffering(t.Context(), CatalogOfferingIndexInput{
			ProviderID: defaultProviderID,
			MediaID:    mediaID,
			Popularity: 1 - float64(index)/float64(max(1, len(mediaIDs)+1)),
			ObservedAt: now,
		})
		if err != nil {
			t.Fatal(err)
		}
		markSnapshotTestOfferingIndexed(t, store, offer)
	}
	snapshot, err := store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
		ProfileID: defaultProfileID, ModelVersion: "fixture-content-v1",
		BuildKey: "fixture-" + strings.Join(mediaIDs, "-"), GeneratedAt: now,
		ExpiresAt: now.Add(6 * time.Hour),
		Rows: []RecommendationSnapshotRowSpec{{
			Kind: RowDiversePopular, Title: "Diverse Popular Picks", Limit: 20,
		}},
		ProviderIDs: []int64{defaultProviderID},
	})
	if err != nil {
		t.Fatal(err)
	}
	return snapshot
}

func TestPlaybackProgressIsIdempotentAndOutOfOrderSafe(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	ctx := context.Background()
	newerAt := time.Date(2026, 8, 12, 10, 0, 0, 123_000_000, time.UTC)
	newer := ProgressMutationRequest{
		PositionMS: 120_000, DurationMS: 6_000_000, PlayedAt: newerAt, EventID: "event-newer",
	}
	state, applied, err := store.PutProgress(ctx, movie.ID, newer)
	if err != nil || !applied {
		t.Fatalf("new mutation = state %#v applied %t err %v", state, applied, err)
	}
	if state.Revision != 1 || state.PositionMS != newer.PositionMS || state.EventID != newer.EventID {
		t.Fatalf("new state = %#v", state)
	}
	duplicate, applied, err := store.PutProgress(ctx, movie.ID, newer)
	if err != nil || applied || !reflect.DeepEqual(duplicate, state) {
		t.Fatalf("duplicate = state %#v applied %t err %v", duplicate, applied, err)
	}
	older := ProgressMutationRequest{
		PositionMS: 30_000, DurationMS: 6_000_000, PlayedAt: newerAt.Add(-time.Minute), EventID: "event-older",
	}
	canonical, applied, err := store.PutProgress(ctx, movie.ID, older)
	if err != nil || applied || !reflect.DeepEqual(canonical, state) {
		t.Fatalf("older = state %#v applied %t err %v", canonical, applied, err)
	}
	conflicting := newer
	conflicting.PositionMS++
	if _, _, err := store.PutProgress(ctx, movie.ID, conflicting); !errors.Is(err, ErrProgressEventConflict) {
		t.Fatalf("event conflict err = %v", err)
	}
}

func TestRemoveTombstoneRejectsOlderOfflineProgress(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	ctx := context.Background()
	playedAt := time.Date(2026, 8, 12, 10, 0, 0, 0, time.UTC)
	if _, _, err := store.PutProgress(ctx, movie.ID, ProgressMutationRequest{
		PositionMS: 120_000, DurationMS: 6_000_000, PlayedAt: playedAt, EventID: "watch",
	}); err != nil {
		t.Fatal(err)
	}
	removed, applied, err := store.RemoveProgress(ctx, movie.ID, RemoveProgressRequest{
		PlayedAt: playedAt.Add(time.Minute), EventID: "remove",
	})
	if err != nil || !applied || !removed.Removed || removed.Revision != 2 {
		t.Fatalf("remove = %#v applied=%t err=%v", removed, applied, err)
	}
	canonical, applied, err := store.PutProgress(ctx, movie.ID, ProgressMutationRequest{
		PositionMS: 240_000, DurationMS: 6_000_000, PlayedAt: playedAt.Add(30 * time.Second), EventID: "offline-old",
	})
	if err != nil || applied || !canonical.Removed || canonical.EventID != "remove" {
		t.Fatalf("older resurrect = %#v applied=%t err=%v", canonical, applied, err)
	}
	restored, applied, err := store.PutProgress(ctx, movie.ID, ProgressMutationRequest{
		PositionMS: 300_000, DurationMS: 6_000_000, PlayedAt: playedAt.Add(2 * time.Minute), EventID: "intentional-replay",
	})
	if err != nil || !applied || restored.Removed || restored.Revision != 3 {
		t.Fatalf("restore = %#v applied=%t err=%v", restored, applied, err)
	}
}

func TestPlaybackCompletionMatchesTV(t *testing.T) {
	data, err := os.ReadFile("testdata/playback_completion.json")
	if err != nil {
		t.Fatal(err)
	}
	var cases []struct {
		Name       string
		PositionMS int64 `json:"position_ms"`
		DurationMS int64 `json:"duration_ms"`
		Finished   bool
	}
	if err := json.Unmarshal(data, &cases); err != nil {
		t.Fatal(err)
	}
	for _, tc := range cases {
		if got := finishedRuntime(tc.PositionMS, tc.DurationMS); got != tc.Finished {
			t.Errorf("%s: completed = %t, want %t", tc.Name, got, tc.Finished)
		}
	}
}

func TestEpisodeCreditsPromoteSuccessorBeforeRuntimeThreshold(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	ctx := t.Context()
	const credits = 1_950_000
	base := time.Now().Add(-time.Hour)
	// A checkpoint saved before the catalog acquired a credits marker.
	if state, _, err := store.PutProgress(ctx, episodes[0].ID, ProgressMutationRequest{
		PositionMS: credits, DurationMS: 2_400_000, PlayedAt: base.Add(-time.Minute), EventID: "old-checkpoint",
	}); err != nil || state.Completed {
		t.Fatalf("without marker: state = %#v, error = %v", state, err)
	}
	identity := mediaSegmentIdentity{MediaID: episodes[0].ID, MediaType: MediaTypeEpisode, ParentSeriesID: series.ID}
	if err := store.ReplaceMediaSegments(ctx, identity, MediaSegmentSourceSkipDB, []MediaSegment{
		{Type: MediaSegmentCredits, StartMS: credits, EndMS: 2_390_000},
	}, time.Now()); err != nil {
		t.Fatal(err)
	}
	feed, err := store.Feed(ctx, feedOptions{Limit: 10, ContentType: ContentSeries})
	if err != nil {
		t.Fatal(err)
	}
	if items := feed.Sections[0].Items; len(items) != 1 || items[0].MediaID != episodes[1].ID || items[0].ContinuationType != ContinuationTypeNext {
		t.Fatalf("legacy checkpoint at credits: %v", items)
	}
	for i, tc := range []struct {
		position int64
		kind     string
		episode  string
	}{
		{credits - 1, ContinuationTypeContinue, episodes[0].ID},
		{credits, ContinuationTypeNext, episodes[1].ID},
	} {
		state, _, err := store.PutProgress(ctx, episodes[0].ID, ProgressMutationRequest{
			PositionMS: tc.position, DurationMS: 2_400_000, PlayedAt: base.Add(time.Duration(i) * time.Minute), EventID: tc.kind,
		})
		if err != nil || state.Completed != (tc.kind == ContinuationTypeNext) {
			t.Fatalf("at %dms: state = %#v, error = %v", tc.position, state, err)
		}
		feed, err := store.Feed(ctx, feedOptions{Limit: 10, ContentType: ContentSeries})
		if err != nil {
			t.Fatal(err)
		}
		items := feed.Sections[0].Items
		if len(items) != 1 || items[0].ContinuationType != tc.kind || items[0].MediaID != tc.episode {
			t.Fatalf("at %dms: continuation = %#v", tc.position, items)
		}
	}
}

func TestEpisodeCompletionPromotesNextWhileSnapshotBuildIsPending(t *testing.T) {
	store, movie, series, episodes := newFeedFixture(t)
	ctx := context.Background()
	movieAt := time.Date(2026, 8, 12, 9, 0, 0, 0, time.UTC)
	if _, _, err := store.PutProgress(ctx, movie.ID, ProgressMutationRequest{
		PositionMS: 600_000, DurationMS: 6_000_000, PlayedAt: movieAt, EventID: "movie-progress",
	}); err != nil {
		t.Fatal(err)
	}
	episodeAt := movieAt.Add(time.Hour)
	if _, _, err := store.PutProgress(ctx, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 2_300_000, DurationMS: 2_400_000, PlayedAt: episodeAt, EventID: "episode-complete",
	}); err != nil {
		t.Fatal(err)
	}
	feed, err := store.Feed(ctx, feedOptions{Limit: 10, IncludeLocked: false})
	if err != nil {
		t.Fatal(err)
	}
	if feed.ProfileID != singleHouseholdProfileID || len(feed.Sections) != 1 {
		t.Fatalf("feed envelope = %#v", feed)
	}
	continuation := feed.Sections[0].Items
	if len(continuation) != 2 {
		t.Fatalf("continuation = %#v", continuation)
	}
	if continuation[0].ContinuationType != ContinuationTypeNext || continuation[0].Episode == nil ||
		continuation[0].Episode.ID != episodes[1].ID || continuation[0].ParentSeries == nil ||
		continuation[0].ParentSeries.ID != series.ID || continuation[0].Progress != nil {
		t.Fatalf("next episode item = %#v", continuation[0])
	}
	if continuation[1].Media == nil || continuation[1].Media.ID != movie.ID || continuation[1].Progress == nil {
		t.Fatalf("movie continue item = %#v", continuation[1])
	}
}

func TestFeedContentTypeScopesContinuation(t *testing.T) {
	store, movie, _, episodes := newFeedFixture(t)
	now := time.Date(2026, 8, 15, 12, 0, 0, 0, time.UTC)
	if _, _, err := store.PutProgress(t.Context(), movie.ID, ProgressMutationRequest{
		PositionMS: 600_000, DurationMS: 6_000_000, PlayedAt: now,
		EventID: "scoped-movie-progress",
	}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.PutProgress(t.Context(), episodes[0].ID, ProgressMutationRequest{
		PositionMS: 120_000, DurationMS: 2_400_000, PlayedAt: now.Add(time.Minute),
		EventID: "scoped-episode-progress",
	}); err != nil {
		t.Fatal(err)
	}

	tests := []struct {
		name        string
		contentType string
		wantID      string
		wantKind    string
	}{
		{name: "movie", contentType: "movie", wantID: movie.ID, wantKind: ContentMovie},
		{name: "series", contentType: ContentSeries, wantID: episodes[0].ID, wantKind: MediaTypeEpisode},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			feed, err := store.Feed(t.Context(), feedOptions{
				ProfileID:   defaultProfileID,
				Limit:       10,
				ContentType: test.contentType,
			})
			if err != nil {
				t.Fatal(err)
			}
			if len(feed.Sections) != 1 || len(feed.Sections[0].Items) != 1 {
				t.Fatalf("scoped feed = %#v", feed.Sections)
			}
			item := feed.Sections[0].Items[0]
			if item.MediaID != test.wantID || item.Kind != test.wantKind {
				t.Fatalf("scoped item = %#v, want id=%s kind=%s", item, test.wantID, test.wantKind)
			}
		})
	}

	_, err := store.Feed(t.Context(), feedOptions{
		ProfileID:   defaultProfileID,
		Limit:       10,
		ContentType: ContentLive,
	})
	if !errors.Is(err, ErrUnsupportedFeedType) {
		t.Fatalf("invalid content type error = %v", err)
	}
}

func TestFeedParentalFilterAppliesToContinuationAndRecommendation(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	ctx := context.Background()
	if _, err := store.db.ExecContext(ctx, `UPDATE media SET locked=1 WHERE id=?`, series.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(ctx, `UPDATE episodes SET series_locked=1 WHERE series_id=?`, series.ID); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.PutProgress(ctx, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 100_000, DurationMS: 2_400_000, PlayedAt: time.Now(), EventID: "locked-progress",
	}); err != nil {
		t.Fatal(err)
	}
	filtered, err := store.Feed(ctx, feedOptions{Limit: 10})
	if err != nil {
		t.Fatal(err)
	}
	if len(filtered.Sections[0].Items) != 0 {
		t.Fatalf("locked continuation leaked = %#v", filtered.Sections[0].Items)
	}
	unfiltered, err := store.Feed(ctx, feedOptions{Limit: 10, IncludeLocked: true})
	if err != nil {
		t.Fatal(err)
	}
	if len(unfiltered.Sections[0].Items) != 1 || unfiltered.Sections[0].Items[0].ParentSeries == nil || !unfiltered.Sections[0].Items[0].ParentSeries.Locked {
		t.Fatalf("locked continuation absent = %#v", unfiltered.Sections[0].Items)
	}
}

func TestContinuationRespectsCurrentCategoryVisibilityIncludingCachedSeries(t *testing.T) {
	store, movie, series, episodes := newFeedFixture(t)
	now := time.Now().UTC().Truncate(time.Millisecond)
	if _, _, err := store.PutProgress(t.Context(), movie.ID, ProgressMutationRequest{
		PositionMS: 60_000, DurationMS: 6_000_000, PlayedAt: now,
		EventID: "category-visibility-movie",
	}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.PutProgress(t.Context(), episodes[0].ID, ProgressMutationRequest{
		PositionMS: 60_000, DurationMS: 2_400_000, PlayedAt: now.Add(time.Second),
		EventID: "category-visibility-episode",
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(t.Context(), `
		UPDATE categories SET locked=1
		WHERE provider_id=? AND type=? AND remote_id=?
	`, movie.ProviderID, ContentMovie, movie.CategoryRemoteID); err != nil {
		t.Fatal(err)
	}
	feed, err := store.Feed(t.Context(), feedOptions{ProfileID: defaultProfileID, Limit: 10})
	if err != nil {
		t.Fatal(err)
	}
	for _, item := range feed.Sections[0].Items {
		if item.MediaID == movie.ID {
			t.Fatalf("category-locked movie leaked into continuation: %#v", item)
		}
	}

	// Remove the current parent so the continuation uses its durable cached
	// series snapshot, then lock the still-current category independently.
	if _, err := store.db.ExecContext(t.Context(), `DELETE FROM media WHERE id=?`, series.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(t.Context(), `
		UPDATE categories SET locked=1
		WHERE provider_id=? AND type=? AND remote_id=?
	`, series.ProviderID, ContentSeries, series.CategoryRemoteID); err != nil {
		t.Fatal(err)
	}
	feed, err = store.Feed(t.Context(), feedOptions{ProfileID: defaultProfileID, Limit: 10})
	if err != nil {
		t.Fatal(err)
	}
	if len(feed.Sections[0].Items) != 0 {
		t.Fatalf("category-locked cached series leaked into continuation: %#v", feed.Sections[0].Items)
	}

	feed, err = store.Feed(t.Context(), feedOptions{
		ProfileID: defaultProfileID, Limit: 10, IncludeLocked: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(feed.Sections[0].Items) != 2 {
		t.Fatalf("include_locked did not restore category-locked continuations: %#v", feed.Sections[0].Items)
	}
}

func TestCachedEpisodesSurviveCatalogReplacement(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	ctx := context.Background()
	if _, _, err := store.PutProgress(ctx, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 120_000, DurationMS: 2_400_000,
		PlayedAt: time.Date(2026, 8, 12, 10, 0, 0, 0, time.UTC), EventID: "survive-refresh",
	}); err != nil {
		t.Fatal(err)
	}
	provider, err := store.Provider(ctx)
	if err != nil {
		t.Fatal(err)
	}
	nextGeneration, err := store.NextGeneration(ctx, provider.ID)
	if err != nil {
		t.Fatal(err)
	}
	replacementSeries := Media{
		ID: stableMediaID(provider.ID, ContentSeries, "series-replacement"), ProviderID: provider.ID,
		RemoteID: "series-replacement", Type: ContentSeries, Name: "Replacement Series",
		CategoryRemoteID: "series-new",
	}
	replacementMovie := Media{
		ID: stableMediaID(provider.ID, ContentMovie, "movie-replacement"), ProviderID: provider.ID,
		RemoteID: "movie-replacement", Type: ContentMovie, Name: "Replacement Movie",
		CategoryRemoteID: "movies-new",
	}
	if _, err := store.ReplaceCatalog(ctx, *provider, nextGeneration, []Category{
		{ProviderID: provider.ID, RemoteID: "series-new", Type: ContentSeries, Name: "New Series"},
		{ProviderID: provider.ID, RemoteID: "movies-new", Type: ContentMovie, Name: "New Movies"},
	}, func(writer *CatalogTx) error {
		if err := writer.UpsertMedia(ctx, replacementSeries); err != nil {
			return err
		}
		return writer.UpsertMedia(ctx, replacementMovie)
	}); err != nil {
		t.Fatal(err)
	}
	removedSeries, err := store.MediaByID(ctx, series.ID)
	if err != nil || removedSeries != nil {
		t.Fatalf("old series survived replacement = %#v err=%v", removedSeries, err)
	}
	cached, err := store.EpisodesForSeries(ctx, series.ID)
	if err != nil || len(cached) != len(episodes) || cached[1].ID != episodes[1].ID {
		t.Fatalf("cached episodes = %#v err=%v", cached, err)
	}
	feed, err := store.Feed(ctx, feedOptions{Limit: 10})
	if err != nil {
		t.Fatal(err)
	}
	if len(feed.Sections[0].Items) != 1 || feed.Sections[0].Items[0].Episode == nil ||
		feed.Sections[0].Items[0].Episode.ID != episodes[0].ID ||
		feed.Sections[0].Items[0].ParentSeries == nil ||
		feed.Sections[0].Items[0].ParentSeries.ID != series.ID || feed.Sections[0].Items[0].ParentSeries.Active {
		t.Fatalf("episode continuation after refresh = %#v", feed.Sections[0].Items)
	}
}

func TestPlaybackEventPruningPreservesCanonicalStateAndIdempotency(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	ctx := context.Background()
	now := time.Date(2026, 8, 12, 10, 0, 0, 0, time.UTC)
	older := ProgressMutationRequest{
		PositionMS: 100_000, DurationMS: 6_000_000,
		PlayedAt: now.Add(-time.Hour), EventID: "prune-old-noncanonical",
	}
	canonicalRequest := ProgressMutationRequest{
		PositionMS: 200_000, DurationMS: 6_000_000,
		PlayedAt: now, EventID: "prune-old-canonical",
	}
	if _, _, err := store.PutProgress(ctx, movie.ID, older); err != nil {
		t.Fatal(err)
	}
	wantState, _, err := store.PutProgress(ctx, movie.ID, canonicalRequest)
	if err != nil {
		t.Fatal(err)
	}
	oldReceivedAt := now.Add(-playbackEventRetention - time.Hour).UnixMilli()
	if _, err := store.db.ExecContext(ctx, `UPDATE playback_events SET received_at=? WHERE media_id=?`, oldReceivedAt, movie.ID); err != nil {
		t.Fatal(err)
	}
	pruned, err := store.PrunePlaybackEvents(ctx, now)
	if err != nil {
		t.Fatal(err)
	}
	if pruned != 1 {
		t.Fatalf("pruned = %d, want 1", pruned)
	}
	gotState, err := store.PlaybackState(ctx, movie.ID)
	if err != nil || !reflect.DeepEqual(gotState, wantState) {
		t.Fatalf("canonical state changed = %#v, want %#v, err=%v", gotState, wantState, err)
	}
	var canonicalEvents int
	if err := store.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM playback_events WHERE event_id=?`, canonicalRequest.EventID).Scan(&canonicalEvents); err != nil {
		t.Fatal(err)
	}
	if canonicalEvents != 1 {
		t.Fatalf("canonical events = %d", canonicalEvents)
	}
	replayed, applied, err := store.PutProgress(ctx, movie.ID, canonicalRequest)
	if err != nil || applied || !reflect.DeepEqual(replayed, wantState) {
		t.Fatalf("canonical replay = %#v applied=%t err=%v", replayed, applied, err)
	}
	replayedOlder, applied, err := store.PutProgress(ctx, movie.ID, older)
	if err != nil || applied || !reflect.DeepEqual(replayedOlder, wantState) {
		t.Fatalf("pruned older replay = %#v applied=%t err=%v", replayedOlder, applied, err)
	}
}

func TestFutureClockIsClampedAndCannotDominateLaterProgress(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	ctx := context.Background()
	before := time.Now().UTC().Truncate(time.Millisecond)
	futureRequest := ProgressMutationRequest{
		PositionMS: 100_000, DurationMS: 6_000_000,
		PlayedAt: time.Date(2099, 1, 1, 0, 0, 0, 0, time.UTC), EventID: "future-clock",
	}
	clamped, applied, err := store.PutProgress(ctx, movie.ID, futureRequest)
	after := time.Now().UTC().Truncate(time.Millisecond)
	if err != nil || !applied {
		t.Fatalf("future progress = %#v applied=%t err=%v", clamped, applied, err)
	}
	if clamped.PlayedAt.Before(before) || clamped.PlayedAt.After(after) || clamped.PlayedAt.Equal(futureRequest.PlayedAt) {
		t.Fatalf("played_at was not clamped to server receive window: before=%s state=%s after=%s", before, clamped.PlayedAt, after)
	}
	retry, applied, err := store.PutProgress(ctx, movie.ID, futureRequest)
	if err != nil || applied || !reflect.DeepEqual(retry, clamped) {
		t.Fatalf("future retry = %#v applied=%t err=%v", retry, applied, err)
	}
	laterRequest := ProgressMutationRequest{
		PositionMS: 200_000, DurationMS: 6_000_000,
		PlayedAt: clamped.PlayedAt.Add(time.Minute), EventID: "legitimate-later",
	}
	later, applied, err := store.PutProgress(ctx, movie.ID, laterRequest)
	if err != nil || !applied || later.EventID != laterRequest.EventID || later.PositionMS != laterRequest.PositionMS {
		t.Fatalf("legitimate later = %#v applied=%t err=%v", later, applied, err)
	}
}

func TestPruningRetainsClampedEventSoLateRetryCannotAcquireNewerTimestamp(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	ctx := context.Background()
	futureRequest := ProgressMutationRequest{
		PositionMS: 100_000, DurationMS: 6_000_000,
		PlayedAt: time.Date(2099, 1, 1, 0, 0, 0, 0, time.UTC), EventID: "future-retained",
	}
	clamped, applied, err := store.PutProgress(ctx, movie.ID, futureRequest)
	if err != nil || !applied {
		t.Fatalf("future event = %#v applied=%t err=%v", clamped, applied, err)
	}
	newerRequest := ProgressMutationRequest{
		PositionMS: 200_000, DurationMS: 6_000_000,
		PlayedAt: clamped.PlayedAt.Add(time.Minute), EventID: "after-future",
	}
	want, applied, err := store.PutProgress(ctx, movie.ID, newerRequest)
	if err != nil || !applied {
		t.Fatalf("newer event = %#v applied=%t err=%v", want, applied, err)
	}
	oldReceivedAt := time.Now().UTC().Add(-playbackEventRetention - time.Hour).UnixMilli()
	if _, err := store.db.ExecContext(ctx, `UPDATE playback_events SET received_at=? WHERE event_id=?`, oldReceivedAt, futureRequest.EventID); err != nil {
		t.Fatal(err)
	}
	pruned, err := store.PrunePlaybackEvents(ctx, time.Now().UTC())
	if err != nil {
		t.Fatal(err)
	}
	if pruned != 0 {
		t.Fatalf("pruned clamped events = %d, want 0", pruned)
	}
	retry, applied, err := store.PutProgress(ctx, movie.ID, futureRequest)
	if err != nil || applied || !reflect.DeepEqual(retry, want) {
		t.Fatalf("late future retry = %#v applied=%t err=%v, want %#v", retry, applied, err, want)
	}
}

func TestPlayedAtWithinFutureSkewIsNotClamped(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	playedAt := time.Now().UTC().Add(maximumFuturePlayedAtSkew / 2).Truncate(time.Millisecond)
	state, applied, err := store.PutProgress(t.Context(), movie.ID, ProgressMutationRequest{
		PositionMS: 100_000, DurationMS: 6_000_000, PlayedAt: playedAt, EventID: "reasonable-skew",
	})
	if err != nil || !applied || !state.PlayedAt.Equal(playedAt) {
		t.Fatalf("reasonable skew = %#v applied=%t err=%v", state, applied, err)
	}
}

func TestIdenticalRetryIgnoresLaterMetadataDurationChange(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	request := ProgressMutationRequest{
		PositionMS: 5_600_000,
		DurationMS: 0,
		PlayedAt:   time.Date(2026, 8, 12, 10, 0, 0, 0, time.UTC),
		EventID:    "metadata-duration-retry",
	}
	first, applied, err := store.PutProgress(t.Context(), movie.ID, request)
	if err != nil || !applied || first.DurationMS != 6_000_000 || !first.Completed {
		t.Fatalf("first = %#v applied=%t err=%v", first, applied, err)
	}
	if _, err := store.db.ExecContext(t.Context(), `UPDATE media SET duration_ms=? WHERE id=?`, 8_000_000, movie.ID); err != nil {
		t.Fatal(err)
	}
	retry, applied, err := store.PutProgress(t.Context(), movie.ID, request)
	if err != nil || applied || !reflect.DeepEqual(retry, first) {
		t.Fatalf("retry after metadata change = %#v applied=%t err=%v", retry, applied, err)
	}
}
