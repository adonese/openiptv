package main

import (
	"context"
	"path/filepath"
	"strings"
	"testing"
)

func TestStatusHealthCountsUseStreamingStatusIndexes(t *testing.T) {
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	provider, err := store.EnsureProvider(t.Context(), Config{ProviderName: "status-plan"})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(t.Context(), `
		INSERT INTO media(
			id, provider_id, remote_id, type, name, stream_url,
			generation, created_at, updated_at, last_seen_at
		) VALUES
			('status-ok', ?, 'ok', 'MOVIE', 'Okay', 'https://example.invalid/ok', 1, 0, 0, 0),
			('status-unknown', ?, 'unknown', 'MOVIE', 'Unknown', 'https://example.invalid/unknown', 1, 0, 0, 0)
	`, provider.ID, provider.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(t.Context(), `
		INSERT INTO stream_checks(media_id, status) VALUES('status-ok', 'ok')
	`); err != nil {
		t.Fatal(err)
	}
	_, health, err := store.Counts(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if health["ok"] != 1 || health["unknown"] != 1 {
		t.Fatalf("health counts = %#v", health)
	}

	queries := []string{
		`SELECT sc.status, COUNT(*)
		 FROM stream_checks sc INDEXED BY stream_checks_status_media
		 JOIN media m INDEXED BY media_provider_stream_status ON m.id=sc.media_id
		 WHERE m.provider_id=1 AND m.stream_url<>'' GROUP BY sc.status`,
		`SELECT COUNT(*) FROM media m INDEXED BY media_provider_stream_status
		 WHERE m.provider_id=1 AND m.stream_url<>''
		 AND NOT EXISTS(SELECT 1 FROM stream_checks sc WHERE sc.media_id=m.id)`,
	}
	for _, query := range queries {
		rows, err := store.db.QueryContext(t.Context(), "EXPLAIN QUERY PLAN "+query)
		if err != nil {
			t.Fatal(err)
		}
		var plan strings.Builder
		for rows.Next() {
			var id, parent, unused int
			var detail string
			if err := rows.Scan(&id, &parent, &unused, &detail); err != nil {
				rows.Close()
				t.Fatal(err)
			}
			plan.WriteString(detail)
			plan.WriteByte('\n')
		}
		if err := rows.Close(); err != nil {
			t.Fatal(err)
		}
		if strings.Contains(plan.String(), "USE TEMP B-TREE") {
			t.Fatalf("status health plan spills to a temporary sort:\n%s", plan.String())
		}
	}
}

func TestReplaceCatalogArchivesAndDeletesRemovedRows(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()

	provider, err := store.EnsureProvider(ctx, Config{
		ProviderName:     "test",
		UpstreamBaseURL:  "http://example.invalid",
		UpstreamUsername: "user",
		UpstreamPassword: "pass",
		UserAgent:        "test-agent",
	})
	if err != nil {
		t.Fatal(err)
	}

	initialCategories := []Category{{RemoteID: "news", Name: "News", Type: ContentLive}}
	_, err = store.ReplaceCatalog(ctx, provider, 1, initialCategories, func(writer *CatalogTx) error {
		for _, item := range []Media{
			liveMedia("1", "Old Channel", "news"),
			liveMedia("2", "Kept Channel", "news"),
		} {
			if err := writer.UpsertMedia(ctx, item); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}

	nextCategories := []Category{{RemoteID: "sports", Name: "Sports", Type: ContentLive}}
	counts, err := store.ReplaceCatalog(ctx, provider, 2, nextCategories, func(writer *CatalogTx) error {
		for _, item := range []Media{
			liveMedia("2", "Kept Channel", "sports"),
			liveMedia("3", "New Channel", "sports"),
		} {
			if err := writer.UpsertMedia(ctx, item); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if counts.ArchivedMedia != 1 {
		t.Fatalf("ArchivedMedia = %d, want 1", counts.ArchivedMedia)
	}
	if counts.ArchivedCategories != 1 {
		t.Fatalf("ArchivedCategories = %d, want 1", counts.ArchivedCategories)
	}

	active, _, _, err := store.ListMedia(ctx, ListMediaOptions{Type: ContentLive, Limit: 10, IncludeLocked: true, IncludeStale: true})
	if err != nil {
		t.Fatal(err)
	}
	if len(active) != 2 {
		t.Fatalf("active media count = %d, want 2", len(active))
	}
	for _, item := range active {
		if item.RemoteID == "1" {
			t.Fatalf("removed media %q is still active", item.ID)
		}
	}

	var archivedName string
	if err := store.archive.QueryRowContext(ctx, `SELECT name FROM archived_media WHERE remote_id='1'`).Scan(&archivedName); err != nil {
		t.Fatal(err)
	}
	if archivedName != "Old Channel" {
		t.Fatalf("archived name = %q, want Old Channel", archivedName)
	}

	var archivedCategory string
	if err := store.archive.QueryRowContext(ctx, `SELECT name FROM archived_categories WHERE remote_id='news'`).Scan(&archivedCategory); err != nil {
		t.Fatal(err)
	}
	if archivedCategory != "News" {
		t.Fatalf("archived category = %q, want News", archivedCategory)
	}
}

func TestNextGenerationUsesEveryCatalogTable(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	provider, err := store.EnsureProvider(ctx, Config{
		ProviderName:     "test",
		UpstreamBaseURL:  "http://example.invalid",
		UpstreamUsername: "user",
		UpstreamPassword: "pass",
		UserAgent:        "test-agent",
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(ctx, `
		INSERT INTO categories(provider_id, remote_id, type, name, generation, updated_at)
		VALUES(?, 'future', 'LIVE', 'Future', 8, 0)
	`, provider.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(ctx, `
		INSERT INTO media(id, provider_id, remote_id, type, name, generation, created_at, updated_at, last_seen_at)
		VALUES('1:live:future', ?, 'future', 'LIVE', 'Future', 12, 0, 0, 0)
	`, provider.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(ctx, `
		INSERT INTO catalog_staging_runs(provider_id, generation, started_at)
		VALUES(?, 20, 0)
	`, provider.ID); err != nil {
		t.Fatal(err)
	}
	generation, err := store.NextGeneration(ctx, provider.ID)
	if err != nil {
		t.Fatal(err)
	}
	if generation != 21 {
		t.Fatalf("NextGeneration = %d, want 21", generation)
	}
}

func TestReplaceCatalogRefusesEmptyUpstreamWithoutDeletingActiveCatalog(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()

	provider, err := store.EnsureProvider(ctx, Config{
		ProviderName:     "test",
		UpstreamBaseURL:  "http://example.invalid",
		UpstreamUsername: "user",
		UpstreamPassword: "pass",
		UserAgent:        "test-agent",
	})
	if err != nil {
		t.Fatal(err)
	}
	initialCategories := []Category{{RemoteID: "news", Name: "News", Type: ContentLive}}
	if _, err := store.ReplaceCatalog(ctx, provider, 1, initialCategories, func(writer *CatalogTx) error {
		return writer.UpsertMedia(ctx, liveMedia("1", "Channel", "news"))
	}); err != nil {
		t.Fatal(err)
	}

	_, err = store.ReplaceCatalog(ctx, provider, 2,
		[]Category{{RemoteID: "empty", Name: "Empty", Type: ContentLive}},
		func(*CatalogTx) error { return nil },
	)
	if err == nil || err.Error() != "upstream returned no playable media; refusing to replace catalog" {
		t.Fatalf("ReplaceCatalog error = %v", err)
	}

	items, _, _, err := store.ListMedia(ctx, ListMediaOptions{
		Limit:         10,
		IncludeLocked: true,
		IncludeStale:  false,
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(items) != 1 || items[0].RemoteID != "1" {
		t.Fatalf("active media after empty replacement = %#v", items)
	}
	categories, _, err := store.ListCategories(ctx, "", true, false)
	if err != nil {
		t.Fatal(err)
	}
	if len(categories) != 1 || categories[0].RemoteID != "news" {
		t.Fatalf("active categories after empty replacement = %#v", categories)
	}
	statusProvider, err := store.Provider(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if statusProvider.Generation != 1 {
		t.Fatalf("provider generation = %d, want 1", statusProvider.Generation)
	}
}

func liveMedia(remoteID string, name string, category string) Media {
	return Media{
		ID:                 stableMediaID(defaultProviderID, ContentLive, remoteID),
		ProviderID:         defaultProviderID,
		RemoteID:           remoteID,
		Type:               ContentLive,
		CategoryRemoteID:   category,
		Name:               name,
		StreamURL:          "http://example.invalid/live/" + remoteID + ".ts",
		ContainerExtension: "ts",
	}
}
