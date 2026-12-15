package main

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func identityEpochForTest(t *testing.T, store *Store) uint64 {
	t.Helper()
	revision, err := contentIdentityEpoch(t.Context(), store.db)
	if err != nil {
		t.Fatal(err)
	}
	return revision
}

// Every epoch advance makes the next progress read reconcile all playback
// rows, so refreshing an unchanged episode collection must not advance it.
func TestCacheEpisodesAdvancesIdentityEpochOnlyWhenIdentitiesChange(t *testing.T) {
	series := versionMedia("epoch", "Epoch Show", 2020, map[string]string{"tmdb": "9001"})
	store := newVersionFixture(t, []Media{series})
	episodes := cacheVersionEpisodes(t, store, series)
	stored, err := store.MediaByID(t.Context(), series.ID)
	if err != nil || stored == nil {
		t.Fatalf("series lookup: %v %v", stored, err)
	}
	cache := func(list []Episode) {
		t.Helper()
		if err := store.CacheEpisodes(t.Context(), *stored, list); err != nil {
			t.Fatal(err)
		}
	}

	before := identityEpochForTest(t, store)
	unchanged := append([]Episode(nil), episodes...)
	unchanged[0].Name, unchanged[0].StreamURL = "Renamed by the provider", "https://fixture.invalid/moved/1"
	cache(unchanged)
	if after := identityEpochForTest(t, store); after != before {
		t.Fatalf("unchanged identities advanced the epoch %d -> %d", before, after)
	}

	added := append(append([]Episode(nil), episodes...), Episode{
		ID:         stableMediaID(series.ProviderID, MediaTypeEpisode, series.RemoteID+"-3"),
		ProviderID: series.ProviderID, SeriesRemoteID: series.RemoteID, SeasonNumber: 1, EpisodeNumber: 3,
		Name: "Episode 3", StreamURL: "https://fixture.invalid/epoch/3",
	})
	cache(added)
	afterAdd := identityEpochForTest(t, store)
	if afterAdd <= before {
		t.Fatalf("a new episode identity did not advance the epoch %d -> %d", before, afterAdd)
	}

	renumbered := append([]Episode(nil), added...)
	renumbered[2].EpisodeNumber = 4
	cache(renumbered)
	if after := identityEpochForTest(t, store); after <= afterAdd {
		t.Fatalf("changed episode coordinates did not advance the epoch %d -> %d", afterAdd, after)
	}
}

func TestPutContentIdentitiesCountsOnlyInsertedOrChangedRows(t *testing.T) {
	store := newVersionFixture(t, nil)
	put := func(identities []contentIdentity) int64 {
		t.Helper()
		tx, err := store.db.BeginTx(t.Context(), nil)
		if err != nil {
			t.Fatal(err)
		}
		defer tx.Rollback()
		changed, err := putContentIdentitiesCountingChanges(t.Context(), tx, identities)
		if err != nil {
			t.Fatal(err)
		}
		if err := tx.Commit(); err != nil {
			t.Fatal(err)
		}
		return changed
	}
	identities := []contentIdentity{
		{MediaID: "1:EPISODE:a", ProviderID: 1, MediaType: MediaTypeEpisode, ParentSeriesID: "1:series:s", TitleKey: "show", Season: 1, Episode: 1},
		{MediaID: "1:EPISODE:b", ProviderID: 1, MediaType: MediaTypeEpisode, ParentSeriesID: "1:series:s", TitleKey: "show", Season: 1, Episode: 2},
	}
	if changed := put(identities); changed != 2 {
		t.Fatalf("insert changed=%d, want 2", changed)
	}
	if changed := put(identities); changed != 0 {
		t.Fatalf("identical upsert changed=%d, want 0", changed)
	}
	identities[1].TMDBID = "1399"
	if changed := put(identities); changed != 1 {
		t.Fatalf("one changed identity changed=%d, want 1", changed)
	}
}

func TestCacheEpisodesAdvancesIdentityEpochForMissingSeries(t *testing.T) {
	store := newVersionFixture(t, nil)
	if err := store.ensureContentIdentities(t.Context()); err != nil {
		t.Fatal(err)
	}
	before := identityEpochForTest(t, store)
	series := versionMedia("missing", "Missing Show", 2020, nil)
	if err := store.CacheEpisodes(t.Context(), series, nil); err != nil {
		t.Fatal(err)
	}
	if after := identityEpochForTest(t, store); after <= before {
		t.Fatalf("new series identity did not advance the epoch %d -> %d", before, after)
	}
}

func TestCacheEpisodesIdentityEpochReconcilesAfterDuplicateDisappears(t *testing.T) {
	a, b := versionMedia("a", "Lost", 2004, nil), versionMedia("b", "Lost", 2004, nil)
	store := newVersionFixture(t, []Media{a, b})
	ea, eb := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b)
	duplicate := eb[0]
	duplicate.ID = stableMediaID(1, MediaTypeEpisode, "duplicate")
	stored, err := store.MediaByID(t.Context(), b.ID)
	if err != nil || stored == nil {
		t.Fatalf("series lookup: %v %v", stored, err)
	}
	if err := store.CacheEpisodes(t.Context(), *stored, append(eb, duplicate)); err != nil {
		t.Fatal(err)
	}
	scope := versionScope(t, store, "owner")
	if _, _, err := store.AccountPutProgress(t.Context(), scope, ea[0].ID, ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().Add(-time.Hour), EventID: "watch",
	}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.AccountPlaybackStatesPage(t.Context(), scope, 100, accountProgressCursor{}); err != nil {
		t.Fatal(err)
	}
	if err := store.CacheEpisodes(t.Context(), *stored, eb); err != nil {
		t.Fatal(err)
	}
	states, _, err := store.AccountPlaybackStatesPage(t.Context(), scope, 100, accountProgressCursor{})
	if err != nil {
		t.Fatal(err)
	}
	found := false
	for _, state := range states {
		found = found || state.MediaID == eb[0].ID && state.EventID == "watch"
	}
	if !found {
		t.Fatal("resolved duplicate did not inherit progress after an availability-only refresh")
	}
	before := identityEpochForTest(t, store)
	if err := store.CacheEpisodes(t.Context(), *stored, append(eb, duplicate)); err != nil {
		t.Fatal(err)
	}
	if after := identityEpochForTest(t, store); after <= before {
		t.Fatalf("returning duplicate did not advance the epoch %d -> %d", before, after)
	}
}

// Concurrent progress reads after an epoch advance used to each run a full
// reconciliation, queued on the epoch row lock. One must do the work and the
// others must reuse it.
func TestConcurrentProgressReadsShareOneReconciliation(t *testing.T) {
	series := versionMedia("concurrent", "Concurrent Show", 2021, map[string]string{"tmdb": "9002"})
	store := newVersionFixture(t, []Media{series})
	episodes := cacheVersionEpisodes(t, store, series)
	scope := versionScope(t, store, "owner")
	at := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	if _, _, err := store.AccountPutProgress(t.Context(), scope, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000, PlayedAt: at, EventID: "watch",
	}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.AccountPlaybackStatesPage(t.Context(), scope, 100, accountProgressCursor{}); err != nil {
		t.Fatal(err)
	}
	tx, err := store.db.BeginTx(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := bumpContentIdentityEpoch(t.Context(), tx); err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}
	store.markContentIdentityChange()

	var runs atomic.Int32
	release := make(chan struct{})
	store.progressReconcileStartedForTest = func() {
		runs.Add(1)
		<-release // hold the first reconciliation until every reader is waiting
	}
	const readers = 6
	var wg sync.WaitGroup
	errs := make(chan error, readers)
	for range readers {
		wg.Add(1)
		go func() {
			defer wg.Done()
			states, _, err := store.AccountPlaybackStatesPage(t.Context(), scope, 100, accountProgressCursor{})
			if err == nil && (len(states) != 1 || states[0].MediaID != episodes[0].ID) {
				err = fmt.Errorf("states=%+v", states)
			}
			errs <- err
		}()
	}
	deadline := time.Now().Add(5 * time.Second)
	for runs.Load() == 0 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	time.Sleep(100 * time.Millisecond) // let the other readers queue on the gate
	close(release)
	wg.Wait()
	close(errs)
	for err := range errs {
		if err != nil {
			t.Fatal(err)
		}
	}
	if got := runs.Load(); got != 1 {
		t.Fatalf("concurrent readers ran %d reconciliations, want 1", got)
	}
}

func TestProgressReconcileGateHonoursContext(t *testing.T) {
	store := newVersionFixture(t, nil)
	release, err := store.acquireProgressReconcile(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	defer release()
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Millisecond)
	defer cancel()
	if _, err := store.acquireProgressReconcile(ctx); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("waiting for a held gate err=%v, want deadline exceeded", err)
	}
}

// A newer movie detail fetch always replaces the cache row, but only a
// changed effective identity may advance the epoch.
func TestPutVODDetailsAdvancesIdentityEpochOnlyWhenIdentityChanges(t *testing.T) {
	fixture := newVODDetailFixture(t, "http://127.0.0.1:1")
	put := func(details VODDetails, fetchedAt time.Time) {
		t.Helper()
		if _, err := fixture.store.PutVODDetails(t.Context(), fixture.media, details,
			fetchedAt, time.Hour, 24*time.Hour); err != nil {
			t.Fatal(err)
		}
	}
	year := 1999
	start := time.Now().UTC().Add(-time.Hour)
	put(VODDetails{Plot: "First", Year: &year, ExternalIDs: map[string]string{"tmdb": "603"}}, start)
	before := identityEpochForTest(t, fixture.store)
	put(VODDetails{Plot: "Reworded", Year: &year, ExternalIDs: map[string]string{"tmdb": "603"}}, start.Add(time.Minute))
	if after := identityEpochForTest(t, fixture.store); after != before {
		t.Fatalf("unchanged identity advanced the epoch %d -> %d", before, after)
	}
	put(VODDetails{Plot: "Reworded", Year: &year, ExternalIDs: map[string]string{"tmdb": "604"}}, start.Add(2*time.Minute))
	if after := identityEpochForTest(t, fixture.store); after <= before {
		t.Fatalf("changed TMDB id did not advance the epoch %d -> %d", before, after)
	}
}

// A restart used to cost a full reconcile on the first progress read even when
// the epoch was unchanged. The reconciled epoch is now durable per account.
func TestProgressReconcileSurvivesRestartUntilEpochAdvances(t *testing.T) {
	series := versionMedia("restart", "Restart Show", 2022, map[string]string{"tmdb": "9003"})
	store := newVersionFixture(t, []Media{series})
	episodes := cacheVersionEpisodes(t, store, series)
	scope := versionScope(t, store, "owner")
	if _, _, err := store.AccountPutProgress(t.Context(), scope, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().Add(-time.Hour), EventID: "watch",
	}); err != nil {
		t.Fatal(err)
	}
	var runs atomic.Int32
	store.progressReconcileStartedForTest = func() { runs.Add(1) }
	restartAndRead := func() int32 {
		t.Helper()
		store.contentIdentityMu.Lock()
		store.progressReconciled = nil // what a new process starts with
		store.contentIdentityMu.Unlock()
		runs.Store(0)
		if _, _, err := store.AccountPlaybackStatesPage(t.Context(), scope, 100, accountProgressCursor{}); err != nil {
			t.Fatal(err)
		}
		return runs.Load()
	}
	restartAndRead()
	if ran := restartAndRead(); ran != 0 {
		t.Fatalf("restart re-ran the reconcile at an unchanged epoch (%d runs)", ran)
	}
	tx, err := store.db.BeginTx(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := bumpContentIdentityEpoch(t.Context(), tx); err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}
	if ran := restartAndRead(); ran != 1 {
		t.Fatalf("an advanced epoch ran %d reconciles after restart, want 1", ran)
	}
	if ran := restartAndRead(); ran != 0 {
		t.Fatalf("restart re-ran the reconcile after it caught up (%d runs)", ran)
	}
}
