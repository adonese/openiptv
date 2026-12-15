package main

import (
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type reconcilePlanForTest struct {
	incremental   bool
	works, states int
}

func recordReconcilePlans(store *Store) func() []reconcilePlanForTest {
	var mu sync.Mutex
	var plans []reconcilePlanForTest
	store.progressReconcilePlanForTest = func(incremental bool, works, states int) {
		mu.Lock()
		plans = append(plans, reconcilePlanForTest{incremental, works, states})
		mu.Unlock()
	}
	return func() []reconcilePlanForTest {
		mu.Lock()
		defer mu.Unlock()
		taken := plans
		plans = nil
		return taken
	}
}

// Background technical refreshes cache thousands of series nobody watches.
// Each advanced the epoch and made the next progress read re-check every
// playback row (about a minute for a large account) while holding the epoch
// row lock. Only progress that shares a changed work key may change.
func TestIncrementalReconcileRechecksOnlyProgressSharingChangedKeys(t *testing.T) {
	watched := versionMedia("watched", "Watched Show", 2020, map[string]string{"tmdb": "9101"})
	other := versionMedia("other", "Unrelated Show", 2018, map[string]string{"tmdb": "9102"})
	copyOfWatched := versionMedia("watched-copy", "Watched Show", 2020, map[string]string{"tmdb": "9101"})
	store := newVersionFixture(t, []Media{watched, other, copyOfWatched})
	episodes := cacheVersionEpisodes(t, store, watched)
	scope := versionScope(t, store, "owner")
	if _, _, err := store.AccountPutProgress(t.Context(), scope, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().Add(-time.Hour), EventID: "watch",
	}); err != nil {
		t.Fatal(err)
	}
	read := func() []PlaybackState {
		t.Helper()
		states, _, err := store.AccountPlaybackStatesPage(t.Context(), scope, 100, accountProgressCursor{})
		if err != nil {
			t.Fatal(err)
		}
		return states
	}
	read() // the first reconcile has no mark and is full
	plans := recordReconcilePlans(store)

	cacheVersionEpisodes(t, store, other)
	read()
	if got := plans(); len(got) != 1 || !got[0].incremental || got[0].works != 0 || got[0].states != 0 {
		t.Fatalf("unrelated series plans=%+v, want one incremental reconcile with nothing to re-check", got)
	}

	copied := cacheVersionEpisodes(t, store, copyOfWatched)
	states := read()
	if got := plans(); len(got) != 1 || !got[0].incremental || got[0].works+got[0].states == 0 {
		t.Fatalf("new copy plans=%+v, want one incremental reconcile re-checking the watched work", got)
	}
	inherited := false
	for _, state := range states {
		inherited = inherited || state.MediaID == copied[0].ID && state.EventID == "watch"
	}
	if !inherited {
		t.Fatalf("new copy of the watched episode did not inherit its progress: %+v", states)
	}
}

func TestUnloggedEpochAdvanceReconcilesInFull(t *testing.T) {
	series := versionMedia("full", "Full Show", 2021, map[string]string{"tmdb": "9103"})
	store := newVersionFixture(t, []Media{series})
	episodes := cacheVersionEpisodes(t, store, series)
	scope := versionScope(t, store, "owner")
	if _, _, err := store.AccountPutProgress(t.Context(), scope, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().Add(-time.Hour), EventID: "watch",
	}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.AccountPlaybackStatesPage(t.Context(), scope, 100, accountProgressCursor{}); err != nil {
		t.Fatal(err)
	}
	plans := recordReconcilePlans(store)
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
	if _, _, err := store.AccountPlaybackStatesPage(t.Context(), scope, 100, accountProgressCursor{}); err != nil {
		t.Fatal(err)
	}
	if got := plans(); len(got) != 1 || got[0].incremental || got[0].states == 0 {
		t.Fatalf("plans=%+v, want one full reconcile", got)
	}
}

// A request that waited for a minute-long reconcile held its client (and the
// epoch row) the whole time. The read now serves stored rows after a short
// wait while the detached reconcile finishes and records its mark.
func TestSlowReconcileDoesNotHoldProgressReads(t *testing.T) {
	series := versionMedia("slow", "Slow Show", 2022, map[string]string{"tmdb": "9104"})
	store := newVersionFixture(t, []Media{series})
	episodes := cacheVersionEpisodes(t, store, series)
	scope := versionScope(t, store, "owner")
	if _, _, err := store.AccountPutProgress(t.Context(), scope, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().Add(-time.Hour), EventID: "watch",
	}); err != nil {
		t.Fatal(err)
	}
	previousWait := progressReconcileWait
	progressReconcileWait = 50 * time.Millisecond
	t.Cleanup(func() { progressReconcileWait = previousWait })

	var runs atomic.Int32
	release := make(chan struct{})
	store.progressReconcileStartedForTest = func() {
		runs.Add(1)
		<-release
	}
	for range 2 {
		started := time.Now()
		states, _, err := store.AccountPlaybackStatesPage(t.Context(), scope, 100, accountProgressCursor{})
		if err != nil {
			t.Fatal(err)
		}
		if elapsed := time.Since(started); elapsed > 2*time.Second {
			t.Fatalf("read waited %s for a held reconcile", elapsed)
		}
		if len(states) != 1 || states[0].MediaID != episodes[0].ID {
			t.Fatalf("stored progress was not served while reconciling: %+v", states)
		}
	}
	close(release)
	revision := identityEpochForTest(t, store)
	key := accountProgressCursorScope(scope)
	deadline := time.Now().Add(5 * time.Second)
	for {
		reconciled, err := store.progressReconciledAt(t.Context(), key, revision)
		if err != nil {
			t.Fatal(err)
		}
		if reconciled {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("detached reconcile did not record its mark")
		}
		time.Sleep(10 * time.Millisecond)
	}
	if got := runs.Load(); got != 1 {
		t.Fatalf("reads during one held reconcile started %d runs, want 1", got)
	}
}

func TestChangedMovieIdentityLogsItsWorkKeysBeforeAndAfter(t *testing.T) {
	fixture := newVODDetailFixture(t, "http://127.0.0.1:1")
	year := 1999
	start := time.Now().UTC().Add(-time.Hour)
	for index, tmdb := range []string{"603", "604"} {
		if _, err := fixture.store.PutVODDetails(t.Context(), fixture.media, VODDetails{
			Plot: "Plot", Year: &year, ExternalIDs: map[string]string{"tmdb": tmdb},
		}, start.Add(time.Duration(index)*time.Minute), time.Hour, 24*time.Hour); err != nil {
			t.Fatal(err)
		}
	}
	revision := identityEpochForTest(t, fixture.store)
	rows, err := fixture.store.db.QueryContext(t.Context(),
		`SELECT media_type, tmdb_id FROM content_identity_epoch_changes WHERE revision=? ORDER BY tmdb_id`, int64(revision))
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var logged []string
	for rows.Next() {
		var mediaType, tmdb string
		if err := rows.Scan(&mediaType, &tmdb); err != nil {
			t.Fatal(err)
		}
		logged = append(logged, mediaType+":"+tmdb)
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	if len(logged) != 2 || logged[0] != "MOVIE:603" || logged[1] != "MOVIE:604" {
		t.Fatalf("logged keys for the TMDB change=%v, want the old and new movie keys", logged)
	}
}
