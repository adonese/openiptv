package main

import (
	"context"
	"errors"
	"testing"
)

func TestArchiveIncludesEveryProviderGenerationAbsentFromStaging(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	ctx := context.Background()
	_, err := store.ReplaceCatalog(ctx, provider, 1,
		[]Category{{RemoteID: "active", Name: "Active", Type: ContentLive}},
		func(writer *CatalogTx) error {
			for _, item := range []Media{
				liveMedia("keep", "Keep", "active"),
				liveMedia("active-removed", "Active Removed", "active"),
			} {
				if err := writer.UpsertMedia(ctx, item); err != nil {
					return err
				}
			}
			return nil
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(ctx, `
		INSERT INTO media(
			id, provider_id, remote_id, type, category_remote_id, name, stream_url,
			generation, source_hash, created_at, updated_at, last_seen_at
		) VALUES(?, ?, 'stale-removed', 'LIVE', 'stale', 'Stale Removed', 'http://example.invalid/stale', 2, '', 0, 0, 0)
	`, stableMediaID(provider.ID, ContentLive, "stale-removed"), provider.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(ctx, `
		INSERT INTO categories(provider_id, remote_id, type, name, generation, updated_at)
		VALUES(?, 'stale', 'LIVE', 'Stale', 2, 0)
	`, provider.ID); err != nil {
		t.Fatal(err)
	}

	counts, err := store.ReplaceCatalog(ctx, provider, 3,
		[]Category{{RemoteID: "new", Name: "New", Type: ContentLive}},
		func(writer *CatalogTx) error {
			return writer.UpsertMedia(ctx, liveMedia("keep", "Keep Updated", "new"))
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	if counts.ArchivedMedia != 2 || counts.ArchivedCategories != 2 {
		t.Fatalf("archive counts = %#v, want two media and two category generations", counts)
	}

	rows, err := store.archive.Query(`
		SELECT remote_id, removed_generation
		FROM archived_media
		ORDER BY remote_id
	`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	want := []struct {
		remoteID   string
		generation int64
	}{
		{"active-removed", 1},
		{"stale-removed", 2},
	}
	for index := 0; rows.Next(); index++ {
		if index >= len(want) {
			t.Fatal("archived more media rows than expected")
		}
		var remoteID string
		var generation int64
		if err := rows.Scan(&remoteID, &generation); err != nil {
			t.Fatal(err)
		}
		if remoteID != want[index].remoteID || generation != want[index].generation {
			t.Fatalf("archive row %d = %s/%d, want %s/%d", index, remoteID, generation, want[index].remoteID, want[index].generation)
		}
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	var archiveCount int
	if err := store.archive.QueryRow(`SELECT COUNT(*) FROM archived_media`).Scan(&archiveCount); err != nil {
		t.Fatal(err)
	}
	if archiveCount != len(want) {
		t.Fatalf("archived media count = %d, want %d", archiveCount, len(want))
	}
	var deliveries int
	if err := store.archive.QueryRow(`
		SELECT COUNT(DISTINCT delivery_key)
		FROM archive_deliveries
		WHERE delivery_key LIKE 'media:1:3:%'
	`).Scan(&deliveries); err != nil {
		t.Fatal(err)
	}
	if deliveries != 2 {
		t.Fatalf("generation-bound media delivery keys = %d, want 2", deliveries)
	}
	rows, err = store.archive.Query(`
		SELECT remote_id, removed_generation
		FROM archived_categories
		ORDER BY removed_generation
	`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	for index, wantGeneration := range []int64{1, 2} {
		if !rows.Next() {
			t.Fatalf("missing archived category generation %d", wantGeneration)
		}
		var remoteID string
		var generation int64
		if err := rows.Scan(&remoteID, &generation); err != nil {
			t.Fatal(err)
		}
		if generation != wantGeneration {
			t.Fatalf("category archive row %d generation = %d, want %d", index, generation, wantGeneration)
		}
	}
	if rows.Next() {
		t.Fatal("archived more category rows than expected")
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
}

func TestArchiveDrainIsIdempotentAfterDurableCommitBeforeOutboxDelete(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedAtomicCatalog(t, store, provider)
	fault := errors.New("injected after archive commit")
	store.afterArchiveDeliveryCommit = func() error { return fault }

	ctx := context.Background()
	counts, err := store.ReplaceCatalog(ctx, provider, 2,
		[]Category{{RemoteID: "news", Name: "News", Type: ContentLive}},
		func(writer *CatalogTx) error {
			return writer.UpsertMedia(ctx, liveMedia("keep", "Updated", "news"))
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	if counts.ArchivedMedia != 1 || counts.ArchivedCategories != 0 {
		t.Fatalf("published archive counts = %#v, want one media outbox row", counts)
	}
	assertArchiveState(t, store, 1, 0, 1, 0)

	store.afterArchiveDeliveryCommit = nil
	if err := store.drainArchiveOutbox(ctx); err != nil {
		t.Fatal(err)
	}
	if err := store.drainArchiveOutbox(ctx); err != nil {
		t.Fatal(err)
	}
	assertArchiveState(t, store, 1, 0, 0, 0)
	var deliveries int
	if err := store.archive.QueryRow(`SELECT COUNT(*) FROM archive_deliveries`).Scan(&deliveries); err != nil {
		t.Fatal(err)
	}
	if deliveries != 1 {
		t.Fatalf("archive deliveries = %d, want one idempotency ledger row", deliveries)
	}
}
