package main

import (
	"context"
	"errors"
	"fmt"
	"testing"
)

func TestCatalogShrinkGuardRejectsMediaCollapseWithoutMutation(t *testing.T) {
	for _, contentType := range catalogContentTypes {
		t.Run(contentType, func(t *testing.T) {
			store, provider := newAtomicCatalogFixture(t)
			seedCatalogShape(t, store, provider, 1, map[string]int{contentType: 100}, map[string]int{contentType: 1})

			_, err := replaceCatalogShape(store, provider, 2, map[string]int{contentType: 1}, map[string]int{contentType: 1}, CatalogReplaceOptions{
				MinimumRetainedRatio: defaultMinimumCatalogRetainedRatio,
			})
			assertCatalogShrinkError(t, err, "media", contentType, 100, 1)
			assertPublishedShape(t, store, 1, 100, 1)
			assertNoCatalogStaging(t, store)
			assertArchiveState(t, store, 0, 0, 0, 0)
		})
	}
}

func TestCatalogShrinkGuardRejectsCategoryCollapseWithoutMutation(t *testing.T) {
	for _, contentType := range catalogContentTypes {
		t.Run(contentType, func(t *testing.T) {
			store, provider := newAtomicCatalogFixture(t)
			seedCatalogShape(t, store, provider, 1, map[string]int{contentType: 1}, map[string]int{contentType: 10})

			_, err := replaceCatalogShape(store, provider, 2, map[string]int{contentType: 1}, map[string]int{contentType: 4}, CatalogReplaceOptions{
				MinimumRetainedRatio: defaultMinimumCatalogRetainedRatio,
			})
			assertCatalogShrinkError(t, err, "categories", contentType, 10, 4)
			assertPublishedShape(t, store, 1, 1, 10)
			assertNoCatalogStaging(t, store)
			assertArchiveState(t, store, 0, 0, 0, 0)
		})
	}
}

func TestCatalogShrinkGuardAllowsBootstrap(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	counts, err := replaceCatalogShape(store, provider, 1, map[string]int{ContentLive: 1}, map[string]int{ContentLive: 1}, CatalogReplaceOptions{
		MinimumRetainedRatio: defaultMinimumCatalogRetainedRatio,
	})
	if err != nil {
		t.Fatal(err)
	}
	if counts.Live != 1 || counts.Categories != 1 {
		t.Fatalf("bootstrap counts = %#v, want one live row and category", counts)
	}
	assertPublishedShape(t, store, 1, 1, 1)
}

func TestCatalogShrinkGuardRejectsSmallTypeDroppingToZero(t *testing.T) {
	t.Run("media", func(t *testing.T) {
		store, provider := newAtomicCatalogFixture(t)
		seedCatalogShape(t, store, provider, 1,
			map[string]int{ContentLive: 1, ContentMovie: 1},
			map[string]int{ContentLive: 1, ContentMovie: 1},
		)

		_, err := replaceCatalogShape(store, provider, 2,
			map[string]int{ContentMovie: 1},
			map[string]int{ContentLive: 1, ContentMovie: 1},
			CatalogReplaceOptions{MinimumRetainedRatio: defaultMinimumCatalogRetainedRatio},
		)
		assertCatalogShrinkError(t, err, "media", ContentLive, 1, 0)
		assertArchiveState(t, store, 0, 0, 0, 0)
	})

	t.Run("categories", func(t *testing.T) {
		store, provider := newAtomicCatalogFixture(t)
		seedCatalogShape(t, store, provider, 1,
			map[string]int{ContentLive: 1, ContentMovie: 1},
			map[string]int{ContentLive: 1, ContentMovie: 1},
		)

		_, err := replaceCatalogShape(store, provider, 2,
			map[string]int{ContentLive: 1, ContentMovie: 1},
			map[string]int{ContentMovie: 1},
			CatalogReplaceOptions{MinimumRetainedRatio: defaultMinimumCatalogRetainedRatio},
		)
		assertCatalogShrinkError(t, err, "categories", ContentLive, 1, 0)
		assertArchiveState(t, store, 0, 0, 0, 0)
	})
}

func TestCatalogShrinkGuardAllowsSixtyPercentRetention(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedCatalogShape(t, store, provider, 1, map[string]int{ContentLive: 100}, map[string]int{ContentLive: 10})

	counts, err := replaceCatalogShape(store, provider, 2, map[string]int{ContentLive: 60}, map[string]int{ContentLive: 6}, CatalogReplaceOptions{
		MinimumRetainedRatio: defaultMinimumCatalogRetainedRatio,
	})
	if err != nil {
		t.Fatal(err)
	}
	if counts.Live != 60 || counts.Categories != 6 || counts.ArchivedMedia != 40 || counts.ArchivedCategories != 4 {
		t.Fatalf("retained counts = %#v, want 60/6 active and 40/4 archived", counts)
	}
	assertPublishedShape(t, store, 2, 60, 6)
	assertArchiveState(t, store, 40, 4, 0, 0)
}

func TestCatalogShrinkGuardCountsDistinctStagedRowsNotWriterCalls(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedCatalogShape(t, store, provider, 1, map[string]int{ContentLive: 100}, map[string]int{ContentLive: 1})
	ctx := context.Background()

	_, err := store.ReplaceCatalogWithOptions(ctx, provider, 2,
		[]Category{shapeCategory(ContentLive, 0)},
		func(writer *CatalogTx) error {
			for i := 0; i < 100; i++ {
				if err := writer.UpsertMedia(ctx, shapeMedia(ContentLive, 0)); err != nil {
					return err
				}
			}
			return nil
		},
		CatalogReplaceOptions{MinimumRetainedRatio: defaultMinimumCatalogRetainedRatio},
	)
	assertCatalogShrinkError(t, err, "media", ContentLive, 100, 1)
	assertPublishedShape(t, store, 1, 100, 1)
}

func TestCatalogShrinkGuardUsesAllPriorProviderRowsAcrossLegacyGenerations(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedCatalogShape(t, store, provider, 1, map[string]int{ContentLive: 60}, map[string]int{ContentLive: 1})
	ctx := context.Background()
	tx, err := store.db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	for index := 60; index < 120; index++ {
		item := shapeMedia(ContentLive, index)
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO media(
				id, provider_id, remote_id, type, category_remote_id, name, stream_url,
				generation, source_hash, created_at, updated_at, last_seen_at
			) VALUES(?, ?, ?, ?, ?, ?, ?, 2, '', 0, 0, 0)
		`, item.ID, provider.ID, item.RemoteID, item.Type, item.CategoryRemoteID, item.Name, item.StreamURL); err != nil {
			tx.Rollback()
			t.Fatal(err)
		}
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}

	_, err = replaceCatalogShape(store, provider, 3, map[string]int{ContentLive: 59}, map[string]int{ContentLive: 1}, CatalogReplaceOptions{
		MinimumRetainedRatio: defaultMinimumCatalogRetainedRatio,
	})
	assertCatalogShrinkError(t, err, "media", ContentLive, 120, 59)
	assertPublishedShape(t, store, 1, 120, 1)
	assertArchiveState(t, store, 0, 0, 0, 0)
}

func TestCatalogShrinkOverrideArchivesExactRemovedRows(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedCatalogShape(t, store, provider, 1, map[string]int{ContentLive: 100}, map[string]int{ContentLive: 10})

	counts, err := replaceCatalogShape(store, provider, 2, map[string]int{ContentLive: 1}, map[string]int{ContentLive: 1}, CatalogReplaceOptions{
		MinimumRetainedRatio:   defaultMinimumCatalogRetainedRatio,
		AllowDestructiveShrink: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if counts.Live != 1 || counts.Categories != 1 || counts.ArchivedMedia != 99 || counts.ArchivedCategories != 9 {
		t.Fatalf("override counts = %#v, want 1/1 active and 99/9 archived", counts)
	}
	assertPublishedShape(t, store, 2, 1, 1)
	assertArchiveState(t, store, 99, 9, 0, 0)
	var deliveries int
	if err := store.archive.QueryRow(`SELECT COUNT(*) FROM archive_deliveries`).Scan(&deliveries); err != nil {
		t.Fatal(err)
	}
	if deliveries != 108 {
		t.Fatalf("archive deliveries = %d, want 108", deliveries)
	}
}

func seedCatalogShape(t *testing.T, store *Store, provider Provider, generation int64, mediaByType, categoriesByType map[string]int) {
	t.Helper()
	if _, err := replaceCatalogShape(store, provider, generation, mediaByType, categoriesByType, CatalogReplaceOptions{
		MinimumRetainedRatio: defaultMinimumCatalogRetainedRatio,
	}); err != nil {
		t.Fatal(err)
	}
}

func replaceCatalogShape(store *Store, provider Provider, generation int64, mediaByType, categoriesByType map[string]int, options CatalogReplaceOptions) (CountSet, error) {
	ctx := context.Background()
	var categories []Category
	for _, contentType := range catalogContentTypes {
		for index := 0; index < categoriesByType[contentType]; index++ {
			categories = append(categories, shapeCategory(contentType, index))
		}
	}
	return store.ReplaceCatalogWithOptions(ctx, provider, generation, categories, func(writer *CatalogTx) error {
		for _, contentType := range catalogContentTypes {
			for index := 0; index < mediaByType[contentType]; index++ {
				if err := writer.UpsertMedia(ctx, shapeMedia(contentType, index)); err != nil {
					return err
				}
			}
		}
		return nil
	}, options)
}

func shapeCategory(contentType string, index int) Category {
	return Category{
		RemoteID:  fmt.Sprintf("%s-category-%03d", contentType, index),
		Name:      fmt.Sprintf("%s Category %03d", contentType, index),
		Type:      contentType,
		SortOrder: index,
	}
}

func shapeMedia(contentType string, index int) Media {
	remoteID := fmt.Sprintf("%s-%03d", contentType, index)
	return Media{
		ID:               stableMediaID(defaultProviderID, contentType, remoteID),
		ProviderID:       defaultProviderID,
		RemoteID:         remoteID,
		Type:             contentType,
		CategoryRemoteID: shapeCategory(contentType, 0).RemoteID,
		Name:             fmt.Sprintf("%s Item %03d", contentType, index),
		StreamURL:        "http://example.invalid/" + remoteID,
	}
}

func assertCatalogShrinkError(t *testing.T, err error, kind, contentType string, previousCount, stagedCount int64) {
	t.Helper()
	var shrink *CatalogShrinkError
	if !errors.As(err, &shrink) {
		t.Fatalf("error = %v, want CatalogShrinkError", err)
	}
	if shrink.Kind != kind || shrink.ContentType != contentType || shrink.PreviousCount != previousCount || shrink.StagedCount != stagedCount {
		t.Fatalf("shrink error = %#v, want %s/%s %d->%d", shrink, kind, contentType, previousCount, stagedCount)
	}
}

func assertPublishedShape(t *testing.T, store *Store, generation int64, mediaCount, categoryCount int) {
	t.Helper()
	provider, err := store.Provider(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if provider == nil || provider.Generation != generation {
		t.Fatalf("provider = %#v, want generation %d", provider, generation)
	}
	var gotMedia, gotCategories int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM media WHERE provider_id=?`, defaultProviderID).Scan(&gotMedia); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM categories WHERE provider_id=?`, defaultProviderID).Scan(&gotCategories); err != nil {
		t.Fatal(err)
	}
	if gotMedia != mediaCount || gotCategories != categoryCount {
		t.Fatalf("published shape = %d media/%d categories, want %d/%d", gotMedia, gotCategories, mediaCount, categoryCount)
	}
}
