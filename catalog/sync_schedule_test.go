package main

import (
	"testing"
	"time"
)

func TestScheduledSyncIsCountedFromTheLastCompletedSync(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(Config{SyncInterval: 4 * time.Hour}, store)
	setLastSync := func(at *time.Time) {
		t.Helper()
		var value any
		if at != nil {
			value = at.UnixMilli()
		}
		if _, err := store.db.Exec(`UPDATE providers SET last_sync_at=? WHERE id=?`, value, defaultProviderID); err != nil {
			t.Fatal(err)
		}
	}
	recent := time.Now().Add(-time.Hour)
	setLastSync(&recent)
	if wait := service.untilScheduledSync(t.Context()); wait < 2*time.Hour+50*time.Minute || wait > 3*time.Hour {
		t.Fatalf("a sync one hour ago with a 4h interval is due in %s, want ~3h", wait)
	}
	old := time.Now().Add(-5 * time.Hour)
	setLastSync(&old)
	if wait := service.untilScheduledSync(t.Context()); wait != 0 {
		t.Fatalf("an overdue sync must be due now, got %s", wait)
	}
	setLastSync(nil)
	if wait := service.untilScheduledSync(t.Context()); wait != 0 {
		t.Fatalf("a catalog that never synced must sync now, got %s", wait)
	}
}
