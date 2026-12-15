package main

import (
	"context"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const liveVIPCategoryLookupSQLiteUpSQL = `
CREATE INDEX IF NOT EXISTS media_live_vip_generation_updated
	ON media(provider_id, generation, updated_at DESC, locked)
	WHERE type='LIVE'
		AND lower(ltrim(name)) LIKE 'vip:%'
		AND length(trim(substr(ltrim(name), 5))) > 0;
`

const liveVIPCategoryLookupSQLiteDownSQL = `
DROP INDEX IF EXISTS media_live_vip_generation_updated;
`

func TestVIPLiveCategoryAggregatesChannelsWithoutReplacingProviderCategory(t *testing.T) {
	ctx := context.Background()
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	provider, err := store.EnsureProvider(ctx, Config{ProviderName: "vip-category"})
	if err != nil {
		t.Fatal(err)
	}
	categories := []Category{
		{RemoteID: "uk-sport", Name: "UK| Sport", Type: ContentLive},
		{RemoteID: "france", Name: "FR| France", Type: ContentLive},
		{RemoteID: "movies", Name: "Movies", Type: ContentMovie},
	}
	_, err = store.ReplaceCatalog(ctx, provider, 1, categories, func(writer *CatalogTx) error {
		items := []Media{
			liveMedia("vip-uk", "VIP: TNT SPORT 1 HD", "uk-sport"),
			liveMedia("vip-fr", "vip: CANAL+ FOOT", "france"),
			liveMedia("ordinary", "BBC NEWS", "uk-sport"),
			{
				ID: stableMediaID(provider.ID, ContentMovie, "vip-film"), ProviderID: provider.ID,
				RemoteID: "vip-film", Type: ContentMovie, CategoryRemoteID: "movies",
				Name: "VIP: A Film", StreamURL: "https://example.invalid/vip-film",
			},
		}
		for _, item := range items {
			if err := writer.UpsertMedia(ctx, item); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}

	liveCategories, _, err := store.ListCategories(ctx, ContentLive, true, false)
	if err != nil {
		t.Fatal(err)
	}
	if len(liveCategories) != 3 {
		t.Fatalf("live category count = %d, want 3: %#v", len(liveCategories), liveCategories)
	}
	vipCategory := liveCategories[0]
	if vipCategory.RemoteID != virtualVIPCategoryRemoteID || vipCategory.Name != "VIP" ||
		vipCategory.Description != "VIP" || !vipCategory.Synthetic || !vipCategory.Active {
		t.Fatalf("VIP category = %#v", vipCategory)
	}

	items, next, _, err := store.ListMedia(ctx, ListMediaOptions{
		Type: ContentLive, CategoryID: virtualVIPCategoryRemoteID, Limit: 10, IncludeLocked: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if next != "" || len(items) != 2 {
		t.Fatalf("VIP media = %d items, next=%q; want 2 and no cursor", len(items), next)
	}
	gotCategories := map[string]bool{}
	for _, item := range items {
		if !item.IsVIP {
			t.Fatalf("VIP-filtered item is not classified: %#v", item)
		}
		gotCategories[item.CategoryRemoteID] = true
	}
	if !gotCategories["uk-sport"] || !gotCategories["france"] {
		t.Fatalf("provider category identities were not preserved: %#v", gotCategories)
	}
}

func TestVIPLiveCategoryIsOmittedWhenTheGenerationHasNoVIPChannels(t *testing.T) {
	ctx := context.Background()
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	provider, err := store.EnsureProvider(ctx, Config{ProviderName: "no-vip-category"})
	if err != nil {
		t.Fatal(err)
	}
	_, err = store.ReplaceCatalog(
		ctx,
		provider,
		1,
		[]Category{{RemoteID: "news", Name: "News", Type: ContentLive}},
		func(writer *CatalogTx) error {
			return writer.UpsertMedia(ctx, liveMedia("news", "World News", "news"))
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	categories, _, err := store.ListCategories(ctx, ContentLive, true, false)
	if err != nil {
		t.Fatal(err)
	}
	if len(categories) != 1 || categories[0].RemoteID == virtualVIPCategoryRemoteID {
		t.Fatalf("categories = %#v", categories)
	}
}

func TestVIPLiveCategoryUsesNewestEligibleUpdatedAt(t *testing.T) {
	ctx := context.Background()
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	provider, err := store.EnsureProvider(ctx, Config{ProviderName: "vip-updated-at"})
	if err != nil {
		t.Fatal(err)
	}
	items := []Media{
		liveMedia("vip-old", "VIP: Old", "news"),
		liveMedia("vip-new", " vip: New ", "news"),
		liveMedia("vip-locked", "VIP: Locked", "news"),
		liveMedia("ordinary-newest", "Ordinary", "news"),
	}
	items[2].Locked = true
	_, err = store.ReplaceCatalog(
		ctx,
		provider,
		1,
		[]Category{{RemoteID: "news", Name: "News", Type: ContentLive}},
		func(writer *CatalogTx) error {
			for _, item := range items {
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
	updates := []struct {
		id        string
		updatedAt int64
	}{{items[0].ID, 100}, {items[1].ID, 300}, {items[2].ID, 500}, {items[3].ID, 900}}
	for _, update := range updates {
		if _, err := store.db.ExecContext(ctx, `UPDATE media SET updated_at=? WHERE id=?`, update.updatedAt, update.id); err != nil {
			t.Fatal(err)
		}
	}

	assertVIPUpdatedAt := func(includeLocked bool, wanted int64) {
		t.Helper()
		categories, _, err := store.ListCategories(ctx, ContentLive, includeLocked, false)
		if err != nil {
			t.Fatal(err)
		}
		vip, ok := findVirtualVIPCategory(categories)
		if !ok {
			t.Fatalf("VIP category missing with includeLocked=%t: %#v", includeLocked, categories)
		}
		if got := vip.UpdatedAt; !got.Equal(time.UnixMilli(wanted).UTC()) {
			t.Fatalf("VIP updated_at with includeLocked=%t = %s, want %s", includeLocked, got, time.UnixMilli(wanted).UTC())
		}
	}
	assertVIPUpdatedAt(true, 500)
	assertVIPUpdatedAt(false, 300)

	if _, err := store.db.ExecContext(ctx, `UPDATE media SET locked=1 WHERE id IN (?, ?)`, items[0].ID, items[1].ID); err != nil {
		t.Fatal(err)
	}
	categories, _, err := store.ListCategories(ctx, ContentLive, false, false)
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := findVirtualVIPCategory(categories); ok {
		t.Fatalf("locked-only VIP category was returned: %#v", categories)
	}
}

func TestVIPLiveCategoryLookupUsesCoveringIndex(t *testing.T) {
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	for _, test := range []struct {
		name         string
		lockedClause string
	}{
		{"including locked", ""},
		{"excluding locked", " AND m.locked=0"},
	} {
		t.Run(test.name, func(t *testing.T) {
			rows, err := store.db.QueryContext(t.Context(), `
				EXPLAIN QUERY PLAN
				SELECT m.updated_at
				FROM media m
				WHERE m.provider_id=? AND m.type='LIVE' AND m.generation=?
					AND lower(ltrim(m.name)) LIKE 'vip:%'
					AND length(trim(substr(ltrim(m.name), 5))) > 0`+test.lockedClause+`
				ORDER BY m.updated_at DESC
				LIMIT 1
			`, defaultProviderID, 1)
			if err != nil {
				t.Fatal(err)
			}
			defer rows.Close()
			var plan strings.Builder
			for rows.Next() {
				var id, parent, unused int
				var detail string
				if err := rows.Scan(&id, &parent, &unused, &detail); err != nil {
					t.Fatal(err)
				}
				plan.WriteString(detail)
				plan.WriteByte('\n')
			}
			if err := rows.Err(); err != nil {
				t.Fatal(err)
			}
			if !strings.Contains(plan.String(), "media_live_vip_generation_updated") {
				t.Fatalf("query plan does not use VIP lookup index:\n%s", plan.String())
			}
		})
	}
}

func findVirtualVIPCategory(categories []Category) (Category, bool) {
	for _, category := range categories {
		if category.RemoteID == virtualVIPCategoryRemoteID {
			return category, true
		}
	}
	return Category{}, false
}
