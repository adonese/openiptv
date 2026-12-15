package main

import (
	"context"
	"encoding/json"
	"fmt"
	"testing"
	"time"
)

func TestContinuationReadCostAfterRewatchingEarlierCompletedEpisode(t *testing.T) {
	const offers, completedEpisodes = 10, 12
	series := make([]Media, offers)
	for i := range series {
		series[i] = versionMedia(fmt.Sprintf("rewatch-offer-%02d", i), "Rewatch fixture [HD]", 2022, nil)
	}
	store := newVersionFixture(t, series)
	duration := int64(600000)
	var originalEpisodes []Episode
	for _, offer := range series {
		stored, err := store.MediaByID(t.Context(), offer.ID)
		if err != nil || stored == nil {
			t.Fatalf("offer lookup: %v", err)
		}
		episodes := make([]Episode, completedEpisodes+1)
		for i := range episodes {
			number := i + 1
			episodes[i] = Episode{
				ID:         stableMediaID(offer.ProviderID, MediaTypeEpisode, fmt.Sprintf("%s-%02d", offer.RemoteID, number)),
				ProviderID: offer.ProviderID, SeriesRemoteID: offer.RemoteID,
				SeasonNumber: 1, EpisodeNumber: number, Name: fmt.Sprintf("Episode %d", number),
				StreamURL: fmt.Sprintf("https://read-cost.invalid/%s/%d", offer.RemoteID, number), DurationMS: &duration,
			}
		}
		if err := store.CacheEpisodes(t.Context(), *stored, episodes); err != nil {
			t.Fatal(err)
		}
		originalEpisodes = episodes
	}
	scope := versionScope(t, store, "rewatch-cost-owner")
	playedAt := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	for i := 0; i < completedEpisodes; i++ {
		if _, _, err := store.AccountPutProgress(t.Context(), scope, originalEpisodes[i].ID, ProgressMutationRequest{
			PositionMS: duration, DurationMS: duration, Completed: true,
			PlayedAt: playedAt.Add(time.Duration(i) * time.Second), EventID: fmt.Sprintf("completed-%02d", i),
		}); err != nil {
			t.Fatal(err)
		}
	}
	if _, _, err := store.AccountPutProgress(t.Context(), scope, originalEpisodes[0].ID, ProgressMutationRequest{
		PositionMS: duration, DurationMS: duration, Completed: true,
		PlayedAt: playedAt.Add(30 * time.Second), EventID: "rewatched-earlier-episode",
	}); err != nil {
		t.Fatal(err)
	}
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
	queries := &countedProgressReads{sqlQueryer: store.db}
	started := time.Now()
	items, err := buildContinuationFeed(ctx, queries, feedOptions{
		ContentType: ContentSeries, Limit: 30, IncludeLocked: true,
		ProfileID: scope.StorageProfileID, AccountScope: &scope,
	})
	if err != nil || len(items) != 1 {
		t.Fatalf("continuation items=%d err=%v", len(items), err)
	}
	item, next := items[0], originalEpisodes[completedEpisodes]
	if item.MediaID != next.ID || item.ContinuationType != ContinuationTypeNext {
		t.Fatalf("changed actual next target: got=%s/%s want=%s", items[0].MediaID, items[0].ContinuationType, originalEpisodes[completedEpisodes].ID)
	}
	if item.Episode == nil || item.Episode.StreamURL != next.StreamURL || item.Episode.SeasonNumber != next.SeasonNumber ||
		item.Episode.EpisodeNumber != next.EpisodeNumber || item.ParentSeries == nil || item.ParentSeries.ID != next.SeriesID || item.Progress != nil {
		t.Fatalf("changed NEXT source or coordinates: %+v", item)
	}
	assertSourceOrigin(t, item.SourceOrigin, originalEpisodes[0], "rewatched-earlier-episode", playedAt.Add(30*time.Second), true)
	if item.ExactWork == nil || item.ExactWork.Root.ID != next.SeriesID || len(item.ExactWork.RootIDs) != offers || len(item.ExactWork.Witnesses) != 1 {
		t.Fatalf("NEXT lost current target matching context: %+v", item.ExactWork)
	}
	// One viewing fanned out to ten editions used to resolve every edition
	// (554 statements); the played, active edition now settles the viewing.
	if queries.count > 150 {
		t.Fatalf("continuation repeated cohort reads: %d statements, want <=150", queries.count)
	}
	if progressIdentityReads(ctx) != nil {
		t.Fatal("continuation read cache escaped into the caller's mutation context")
	}
	t.Logf("%d offers x %d completed episodes: %d read statements in %s", offers, completedEpisodes, queries.count, time.Since(started))
	baselineItem := item
	baselineItem.ExactWork = nil
	parent := *item.ParentSeries
	parent.ExactWork = nil
	baselineItem.ParentSeries = &parent
	beforeHome, err := json.Marshal(FeedResponse{Sections: []FeedSection{{ID: FeedSectionContinuation, Items: []FeedItem{baselineItem}}}})
	if err != nil {
		t.Fatal(err)
	}
	afterHome, err := json.Marshal(FeedResponse{Sections: []FeedSection{{ID: FeedSectionContinuation, Items: items}}})
	if err != nil {
		t.Fatal(err)
	}
	progressReads := &countedProgressReads{sqlQueryer: store.db}
	states, err := queryPlaybackStates(ctx, progressReads, `SELECT media_id, media_type, parent_series_id,
		position_ms, duration_ms, completed, removed, played_at, event_id, updated_at, revision
		FROM account_playback_progress WHERE subject_id=? AND profile_id=? ORDER BY media_id`, scope.Subject, scope.ProfileID)
	if err != nil || len(states) != offers*completedEpisodes {
		t.Fatalf("progress rows=%d err=%v", len(states), err)
	}
	if err := attachPlaybackSourceOrigins(withProgressIdentityReads(ctx, &scope), progressReads, &scope, states); err != nil {
		t.Fatal(err)
	}
	if progressReads.count > 8 {
		t.Fatalf("120 projections caused per-row matching evidence reads: %d", progressReads.count)
	}
	baselineStates := append([]PlaybackState(nil), states...)
	for i := range baselineStates {
		baselineStates[i].ExactWork = nil
	}
	beforeProgress, err := json.Marshal(ListResponse[PlaybackState]{Items: baselineStates})
	if err != nil {
		t.Fatal(err)
	}
	afterProgress, err := json.Marshal(ListResponse[PlaybackState]{Items: states})
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("120 progress rows: %d read statements; bytes %d -> %d; one NEXT Home item bytes %d -> %d", progressReads.count,
		len(beforeProgress), len(afterProgress), len(beforeHome), len(afterHome))
}

// Seven editions of one film viewing resolve only the played copy once it is
// current and visible; the others used to cost a media and a category read each.
func TestContinuationReadCostForAFilmCopiedToSevenEditions(t *testing.T) {
	store, scope, _, _ := sonInLawCopies(t)
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
	queries := &countedProgressReads{sqlQueryer: store.db}
	items, err := buildContinuationFeed(ctx, queries, feedOptions{
		ContentType: ContentMovie, Limit: 30, IncludeLocked: true,
		ProfileID: scope.StorageProfileID, AccountScope: &scope,
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(items) != 1 {
		t.Fatalf("items=%d, want 1", len(items))
	}
	t.Logf("7 editions of one viewing: %d read statements", queries.count)
	// 24 statements before the copy groups, 11 after.
	if queries.count > 14 {
		t.Fatalf("continuation resolved every edition: %d statements, want <=14", queries.count)
	}
}

func TestContinuationPreloadsPlayedEditionBeforeAlternates(t *testing.T) {
	store, scope, _, _ := sonInLawCopies(t)
	ctx := withProgressIdentityReads(t.Context(), &scope)
	states, err := queryPlaybackStates(ctx, store.db, `SELECT media_id,media_type,parent_series_id,position_ms,duration_ms,completed,removed,played_at,event_id,updated_at,revision
	FROM account_playback_progress WHERE subject_id=? AND profile_id=?`, scope.Subject, scope.ProfileID)
	if err != nil {
		t.Fatal(err)
	}
	groups, err := preloadContinuationGroups(ctx, store.db, &scope, states)
	if err != nil || len(groups) != 1 || !groups[0].originFirst || len(groups[0].states) != 7 {
		t.Fatalf("groups=%d error=%v", len(groups), err)
	}
	cache := progressIdentityReads(ctx)
	if len(cache.identities) != 1 || cache.identities[groups[0].states[0].MediaID] == nil {
		t.Fatalf("first batch loaded %d identities", len(cache.identities))
	}
	if err := groups[0].preloadFallback(ctx, store.db, 1); err != nil {
		t.Fatal(err)
	}
	if len(cache.identities) != 7 {
		t.Fatalf("fallback only loaded %d editions", len(cache.identities))
	}
}
