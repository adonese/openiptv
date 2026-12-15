package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

// newCategoryPrefixFixture stores three live categories: two "AR" categories
// late in provider order and one "UK" category first, as the production
// provider does. Channel numbers follow category order.
func newCategoryPrefixFixture(t *testing.T) *Store {
	t.Helper()
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := store.Close(); err != nil {
			t.Errorf("close store: %v", err)
		}
	})
	ctx := context.Background()
	provider, err := store.EnsureProvider(ctx, Config{
		ProviderName:     "prefix-test",
		UpstreamBaseURL:  "http://example.invalid",
		UpstreamUsername: "user",
		UpstreamPassword: "pass",
	})
	if err != nil {
		t.Fatal(err)
	}
	categories := []Category{
		{RemoteID: "uk-news", Name: "UK| NEWS ᴴᴰ", Type: ContentLive, SortOrder: 1},
		{RemoteID: "ar-sport", Name: "AR| BEIN SPORTS ⚽", Type: ContentLive, SortOrder: 2},
		{RemoteID: "ar-news", Name: "AR| NEWS 4K ▶ الاخبار", Type: ContentLive, SortOrder: 3},
		{RemoteID: "ar-movies", Name: "AR| MOVIES", Type: ContentMovie, SortOrder: 4},
	}
	type seed struct {
		category string
		count    int
	}
	channel := 0
	var items []Media
	for _, s := range []seed{{"uk-news", 4}, {"ar-sport", 5}, {"ar-news", 3}} {
		for i := 0; i < s.count; i++ {
			channel++
			number := channel
			remoteID := fmt.Sprintf("%s-%d", s.category, i)
			items = append(items, Media{
				ID: "1:live:" + remoteID, RemoteID: remoteID, Type: ContentLive,
				CategoryRemoteID: s.category, Name: fmt.Sprintf("%s channel %d", s.category, i),
				StreamURL: "http://example.invalid/" + remoteID + ".ts", ChannelNumber: &number,
			})
		}
	}
	items = append(items, Media{
		ID: "1:movie:ar-film", RemoteID: "ar-film", Type: ContentMovie, CategoryRemoteID: "ar-movies",
		Name: "Film", StreamURL: "http://example.invalid/film.mkv",
	})
	if _, err := store.ReplaceCatalog(ctx, provider, 1, categories, func(writer *CatalogTx) error {
		for _, item := range items {
			if err := writer.UpsertMedia(ctx, item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	return store
}

func mediaIDs(items []Media) []string {
	ids := make([]string, len(items))
	for i := range items {
		ids[i] = items[i].ID
	}
	return ids
}

func TestListMediaCategoryPrefixReachesCategoriesPastTheFirstPage(t *testing.T) {
	store := newCategoryPrefixFixture(t)
	ctx := context.Background()
	first, next, _, err := store.ListMedia(ctx, ListMediaOptions{
		Type: ContentLive, CategoryPrefix: "AR", Limit: 6, IncludeLocked: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, item := range first {
		if !strings.HasPrefix(item.CategoryRemoteID, "ar-") {
			t.Fatalf("prefix AR returned %s from %s", item.ID, item.CategoryRemoteID)
		}
	}
	if len(first) != 6 || next == "" {
		t.Fatalf("first page = %d items next=%q, want 6 and a cursor", len(first), next)
	}
	cursor, err := parseMediaCursor(next)
	if err != nil {
		t.Fatal(err)
	}
	second, next, _, err := store.ListMedia(ctx, ListMediaOptions{
		Type: ContentLive, CategoryPrefix: "AR", Limit: 6, IncludeLocked: true,
		Offset: cursor.offset, CursorGeneration: cursor.generation,
		CursorVersion: cursor.version, CursorOrdering: cursor.orderingBinding,
	})
	if err != nil {
		t.Fatal(err)
	}
	if got := mediaIDs(second); !slices.Equal(got, []string{"1:live:ar-news-1", "1:live:ar-news-2"}) || next != "" {
		t.Fatalf("second page = %v next=%q", got, next)
	}

	// A cursor is bound to its prefix; reusing it for another prefix is stale.
	if _, _, _, err := store.ListMedia(ctx, ListMediaOptions{
		Type: ContentLive, CategoryPrefix: "UK", Limit: 6, IncludeLocked: true,
		Offset: cursor.offset, CursorGeneration: cursor.generation,
		CursorVersion: cursor.version, CursorOrdering: cursor.orderingBinding,
	}); err == nil {
		t.Fatal("an AR cursor was accepted for the UK prefix")
	}

	unknown, _, _, err := store.ListMedia(ctx, ListMediaOptions{
		Type: ContentLive, CategoryPrefix: "ZZ", Limit: 10, IncludeLocked: true,
	})
	if err != nil || len(unknown) != 0 {
		t.Fatalf("unknown prefix = %v, %v; want no items", mediaIDs(unknown), err)
	}
}

func TestCatalogSnapshotPerCategorySampleCoversEveryCategory(t *testing.T) {
	store := newCategoryPrefixFixture(t)
	snapshot, err := store.ReadCatalogSnapshot(context.Background(), CatalogSnapshotOptions{
		CategoryType: ContentLive, CategoryIncludeLocked: true,
		Media: ListMediaOptions{
			Type: ContentLive, CategoryPrefix: "AR", PerCategory: 2, Limit: 100, IncludeLocked: true,
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	want := []string{"1:live:ar-sport-0", "1:live:ar-sport-1", "1:live:ar-news-0", "1:live:ar-news-1"}
	if got := mediaIDs(snapshot.Media); !slices.Equal(got, want) {
		t.Fatalf("sample = %v, want %v", got, want)
	}
	if snapshot.NextCursor != "" {
		t.Fatalf("a sample has no cursor, got %q", snapshot.NextCursor)
	}
	// Categories stay complete so clients can offer every prefix.
	if len(snapshot.Categories) < 3 {
		t.Fatalf("categories = %d, want every live category", len(snapshot.Categories))
	}
}

func TestCatalogSnapshotHandlerCategoryPrefixValidation(t *testing.T) {
	service := NewService(Config{ReadToken: "read-token"}, newCategoryPrefixFixture(t))
	request := func(path string, query url.Values) *httptest.ResponseRecorder {
		r := httptest.NewRequest(http.MethodGet, path+"?"+query.Encode(), nil)
		r.Header.Set("Authorization", "Bearer read-token")
		w := httptest.NewRecorder()
		service.Routes().ServeHTTP(w, r)
		return w
	}
	ok := request("/v1/catalog", url.Values{"type": {"LIVE"}, "category_prefix": {"AR"}, "per_category": {"1"}})
	if ok.Code != http.StatusOK {
		t.Fatalf("sample = %d %s", ok.Code, ok.Body.String())
	}
	var snapshot CatalogSnapshotResponse
	if err := json.NewDecoder(ok.Body).Decode(&snapshot); err != nil {
		t.Fatal(err)
	}
	if got := mediaIDs(snapshot.Media.Items); !slices.Equal(got, []string{"1:live:ar-sport-0", "1:live:ar-news-0"}) {
		t.Fatalf("sample items = %v", got)
	}
	list := request("/v1/media", url.Values{"type": {"LIVE"}, "category_prefix": {"UK"}, "limit": {"10"}})
	if list.Code != http.StatusOK {
		t.Fatalf("list = %d %s", list.Code, list.Body.String())
	}
	var page ListResponse[Media]
	if err := json.NewDecoder(list.Body).Decode(&page); err != nil {
		t.Fatal(err)
	}
	if len(page.Items) != 4 {
		t.Fatalf("UK list = %v", mediaIDs(page.Items))
	}
	for name, query := range map[string]url.Values{
		"prefix without type": {"category_prefix": {"AR"}},
		"prefix and category": {"type": {"LIVE"}, "category_prefix": {"AR"}, "category_id": {"ar-news"}},
		"blank prefix":        {"type": {"LIVE"}, "category_prefix": {" "}},
		"sample with query":   {"type": {"LIVE"}, "per_category": {"2"}, "q": {"news"}},
		"sample too large":    {"type": {"LIVE"}, "per_category": {"51"}},
	} {
		if response := request("/v1/catalog", query); response.Code != http.StatusBadRequest {
			t.Errorf("%s: status %d, want 400 (%s)", name, response.Code, response.Body.String())
		}
	}
}
