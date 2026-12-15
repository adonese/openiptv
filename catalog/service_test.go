package main

import (
	"context"
	"path/filepath"
	"testing"
)

func TestSyncFinishesRunWhenGenerationAllocationFails(t *testing.T) {
	dir := t.TempDir()
	store, err := openSQLiteTestStore(
		filepath.Join(dir, "catalog.db"),
		filepath.Join(dir, "catalog.archive.db"),
	)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()

	if _, err := store.db.ExecContext(context.Background(), `DROP TABLE categories`); err != nil {
		t.Fatal(err)
	}

	service := NewService(Config{
		ProviderName:     "test",
		UpstreamBaseURL:  "http://example.invalid",
		UpstreamUsername: "user",
		UpstreamPassword: "pass",
		UserAgent:        "test-agent",
	}, store)
	if err := service.Sync(context.Background(), "test"); err == nil {
		t.Fatal("Sync returned no error after generation allocation failed")
	}

	run, err := store.LastSyncRun(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if run == nil {
		t.Fatal("Sync did not record a run")
	}
	if run.Status != "failed" || run.FinishedAt == nil {
		t.Fatalf("run status/finished_at = %q/%v, want failed/non-nil", run.Status, run.FinishedAt)
	}

	provider, err := store.Provider(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if provider == nil || provider.LastSyncError == "" {
		t.Fatalf("provider last_sync_error was not recorded: %#v", provider)
	}
}
