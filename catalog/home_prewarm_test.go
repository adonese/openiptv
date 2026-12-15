package main

import (
	"testing"
	"time"
)

// After a publish advanced the epoch, a viewer's first Home waited on a
// minute-long reconcile and read cold pages. The prewarm records the reconcile
// for recently active accounts before they ask.
func TestHomePrewarmReconcilesRecentlyActiveAccountsBeforeTheirNextRead(t *testing.T) {
	series := versionMedia("prewarm", "Prewarm Show", 2023, map[string]string{"tmdb": "9201"})
	store := newVersionFixture(t, []Media{series})
	service := NewService(Config{}, store)
	t.Cleanup(service.Close)
	episodes := cacheVersionEpisodes(t, store, series)
	active := versionScope(t, store, "active")
	idle := versionScope(t, store, "idle")
	if _, _, err := store.AccountPutProgress(t.Context(), active, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().Add(-time.Hour), EventID: "watch",
	}); err != nil {
		t.Fatal(err)
	}
	advanceEpoch := func() uint64 {
		t.Helper()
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
		return identityEpochForTest(t, store)
	}
	reconciled := func(scope AccountScope, revision uint64) bool {
		t.Helper()
		done, err := store.progressReconciledAt(t.Context(), accountProgressCursorScope(scope), revision)
		if err != nil {
			t.Fatal(err)
		}
		return done
	}
	prewarm := func(now time.Time, onlyStale bool) int {
		t.Helper()
		warmed, err := service.PrewarmAccountHomes(t.Context(), now, onlyStale)
		if err != nil {
			t.Fatal(err)
		}
		return warmed
	}

	browse := service.accountHomes.prewarmKeys(active, time.Now())[0]
	browse.Layout, browse.ContentType = feedLayoutBrowse, ContentSeries
	service.accountHomes.remember(browse, time.Now())
	revision := advanceEpoch()
	if reconciled(active, revision) {
		t.Fatal("fixture: the advanced epoch is already reconciled")
	}
	if warmed := prewarm(time.Now(), false); warmed != 1 {
		t.Fatalf("publish prewarm warmed %d accounts, want only the one with recent progress", warmed)
	}
	key := service.accountHomes.prewarmKeys(active, time.Now())[0]
	version, err := service.accountHomeVersion(t.Context(), key)
	if err != nil {
		t.Fatal(err)
	}
	if _, hit := service.accountHomes.get(key, version, time.Now()); !hit || !key.IncludeLocked {
		t.Fatal("prewarm did not retain the TV's include_locked Home response")
	}
	if _, hit := service.accountHomes.get(browse, version, time.Now()); !hit {
		t.Fatal("prewarm did not retain the recently requested browse layout")
	}
	// The prewarm waits for the whole reconcile, unlike a request.
	if !reconciled(active, revision) {
		t.Fatal("the prewarm returned before recording the reconcile")
	}
	if reconciled(idle, revision) {
		t.Fatal("an account with no recent progress was prewarmed")
	}

	if warmed := prewarm(time.Now(), true); warmed != 0 {
		t.Fatalf("the periodic check re-warmed %d already reconciled accounts", warmed)
	}
	revision = advanceEpoch()
	if warmed := prewarm(time.Now(), true); warmed != 1 || !reconciled(active, revision) {
		t.Fatalf("the periodic check warmed %d accounts after an epoch change, want 1", warmed)
	}
	if warmed := prewarm(time.Now().Add(homePrewarmActiveWindow+time.Hour), false); warmed != 0 {
		t.Fatalf("an account idle beyond the window was prewarmed (%d)", warmed)
	}
}
