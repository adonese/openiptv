package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestListMediaSortModesIgnoreStreamHealth(t *testing.T) {
	store := newMediaSortFixture(t)
	tests := []struct {
		name string
		sort MediaSort
		want []string
	}{
		{name: "default provider order", want: []string{"1:live:d", "1:live:c", "1:live:a", "1:live:b"}},
		{name: "provider order", sort: MediaSortProviderOrder, want: []string{"1:live:d", "1:live:c", "1:live:a", "1:live:b"}},
		{name: "name ascending", sort: MediaSortNameAsc, want: []string{"1:live:b", "1:live:d", "1:live:c", "1:live:a"}},
		{name: "name descending", sort: MediaSortNameDesc, want: []string{"1:live:a", "1:live:c", "1:live:d", "1:live:b"}},
		{name: "newest", sort: MediaSortNewest, want: []string{"1:live:b", "1:live:d", "1:live:a", "1:live:c"}},
		{name: "rating", sort: MediaSortRating, want: []string{"1:live:b", "1:live:c", "1:live:a", "1:live:d"}},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			items, next, _, err := store.ListMedia(context.Background(), ListMediaOptions{
				Sort:          tt.sort,
				Limit:         10,
				IncludeLocked: true,
			})
			if err != nil {
				t.Fatal(err)
			}
			if next != "" {
				t.Fatalf("next cursor = %q, want empty", next)
			}
			got := make([]string, len(items))
			for i := range items {
				got[i] = items[i].ID
			}
			if !slices.Equal(got, tt.want) {
				t.Fatalf("ids = %v, want %v", got, tt.want)
			}
		})
	}
}

func TestListMediaRejectsInvalidSort(t *testing.T) {
	store := newMediaSortFixture(t)
	_, _, _, err := store.ListMedia(context.Background(), ListMediaOptions{
		Sort:          MediaSort("health_first"),
		Limit:         10,
		IncludeLocked: true,
	})
	if err == nil || err.Error() != `invalid sort "health_first"` {
		t.Fatalf("ListMedia error = %v", err)
	}
}

func TestMediaListHandlerSortModes(t *testing.T) {
	service := NewService(Config{ReadToken: "read-token"}, newMediaSortFixture(t))
	tests := []struct {
		sort string
		want []string
	}{
		{sort: "provider_order", want: []string{"1:live:d", "1:live:c", "1:live:a", "1:live:b"}},
		{sort: "name_asc", want: []string{"1:live:b", "1:live:d", "1:live:c", "1:live:a"}},
		{sort: "name_desc", want: []string{"1:live:a", "1:live:c", "1:live:d", "1:live:b"}},
		{sort: "newest", want: []string{"1:live:b", "1:live:d", "1:live:a", "1:live:c"}},
		{sort: "rating", want: []string{"1:live:b", "1:live:c", "1:live:a", "1:live:d"}},
	}

	for _, tt := range tests {
		t.Run(tt.sort, func(t *testing.T) {
			response := performMediaRequest(t, service, url.Values{
				"sort":  {tt.sort},
				"limit": {"10"},
			})
			if response.Code != http.StatusOK {
				t.Fatalf("response = %d %s", response.Code, response.Body.String())
			}
			var page ListResponse[Media]
			if err := json.NewDecoder(response.Body).Decode(&page); err != nil {
				t.Fatal(err)
			}
			got := make([]string, len(page.Items))
			for i := range page.Items {
				got[i] = page.Items[i].ID
			}
			if !slices.Equal(got, tt.want) {
				t.Fatalf("ids = %v, want %v", got, tt.want)
			}
		})
	}
}

func TestMediaListHandlerEmitsGenerationBoundCursorAndAcceptsLegacyNumericCursor(t *testing.T) {
	service := NewService(Config{ReadToken: "read-token"}, newMediaSortFixture(t))
	first := performMediaRequest(t, service, url.Values{
		"sort":  {"name_asc"},
		"limit": {"2"},
	})
	if first.Code != http.StatusOK {
		t.Fatalf("first response = %d %s", first.Code, first.Body.String())
	}
	var firstPage ListResponse[Media]
	if err := json.NewDecoder(first.Body).Decode(&firstPage); err != nil {
		t.Fatal(err)
	}
	if firstPage.NextCursor == "2" || !strings.HasPrefix(firstPage.NextCursor, mediaCursorPrefix) {
		t.Fatalf("first next cursor = %q, want an opaque generation-bound cursor", firstPage.NextCursor)
	}
	parsed, err := parseMediaCursor(firstPage.NextCursor)
	if err != nil {
		t.Fatal(err)
	}
	if parsed.offset != 2 || parsed.generation == nil || *parsed.generation != 1 {
		t.Fatalf("decoded cursor = %#v, want generation 1 offset 2", parsed)
	}

	second := performMediaRequest(t, service, url.Values{
		"sort":   {"name_asc"},
		"limit":  {"2"},
		"cursor": {firstPage.NextCursor},
	})
	if second.Code != http.StatusOK {
		t.Fatalf("second response = %d %s", second.Code, second.Body.String())
	}
	var secondPage ListResponse[Media]
	if err := json.NewDecoder(second.Body).Decode(&secondPage); err != nil {
		t.Fatal(err)
	}
	if len(secondPage.Items) != 2 {
		t.Fatalf("second page contains %d items, want 2", len(secondPage.Items))
	}
	got := []string{secondPage.Items[0].ID, secondPage.Items[1].ID}
	want := []string{"1:live:c", "1:live:a"}
	if !slices.Equal(got, want) || secondPage.NextCursor != "" {
		t.Fatalf("second page = %v next=%q, want %v with no cursor", got, secondPage.NextCursor, want)
	}

	legacy := performMediaRequest(t, service, url.Values{
		"sort":   {"name_asc"},
		"limit":  {"2"},
		"cursor": {"2"},
	})
	if legacy.Code != http.StatusOK {
		t.Fatalf("legacy cursor response = %d %s", legacy.Code, legacy.Body.String())
	}
	var legacyPage ListResponse[Media]
	if err := json.NewDecoder(legacy.Body).Decode(&legacyPage); err != nil {
		t.Fatal(err)
	}
	legacyIDs := []string{legacyPage.Items[0].ID, legacyPage.Items[1].ID}
	if !slices.Equal(legacyIDs, want) {
		t.Fatalf("legacy cursor page = %v, want %v", legacyIDs, want)
	}

	legacyOpaque := performMediaRequest(t, service, url.Values{
		"sort":   {"name_asc"},
		"limit":  {"2"},
		"cursor": {testLegacyMediaCursor(1, 2)},
	})
	if legacyOpaque.Code != http.StatusOK {
		t.Fatalf("legacy mc1 response = %d %s", legacyOpaque.Code, legacyOpaque.Body.String())
	}
	var legacyOpaquePage ListResponse[Media]
	if err := json.NewDecoder(legacyOpaque.Body).Decode(&legacyOpaquePage); err != nil {
		t.Fatal(err)
	}
	legacyOpaqueIDs := []string{legacyOpaquePage.Items[0].ID, legacyOpaquePage.Items[1].ID}
	if !slices.Equal(legacyOpaqueIDs, want) {
		t.Fatalf("legacy mc1 page = %v, want %v", legacyOpaqueIDs, want)
	}
}

func TestMediaListHandlerRejectsInvalidSort(t *testing.T) {
	service := NewService(Config{ReadToken: "read-token"}, newMediaSortFixture(t))
	response := performMediaRequest(t, service, url.Values{"sort": {"health_first"}})
	if response.Code != http.StatusBadRequest {
		t.Fatalf("response = %d %s", response.Code, response.Body.String())
	}
	var body map[string]string
	if err := json.NewDecoder(response.Body).Decode(&body); err != nil {
		t.Fatal(err)
	}
	if body["error"] != `invalid sort "health_first"` {
		t.Fatalf("error = %q", body["error"])
	}
}

func TestMediaListHandlerEncodesEmptyItemsAsArray(t *testing.T) {
	service := NewService(Config{ReadToken: "read-token"}, newMediaSortFixture(t))
	response := performMediaRequest(t, service, url.Values{"q": {"no such media"}})
	if response.Code != http.StatusOK {
		t.Fatalf("response = %d %s", response.Code, response.Body.String())
	}
	if got := response.Body.String(); got != "{\"items\":[],\"catalog_generation\":1}\n" {
		t.Fatalf("body = %q, want an empty JSON array", got)
	}
}

func TestCatalogListHandlersExposeSnapshotGeneration(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedAtomicCatalog(t, store, provider)
	service := NewService(Config{ReadToken: "read-token"}, store)

	categoryRequest := httptest.NewRequest(http.MethodGet, "/v1/categories?type=LIVE", nil)
	categoryRequest.Header.Set("Authorization", "Bearer read-token")
	categoryResponse := httptest.NewRecorder()
	service.Routes().ServeHTTP(categoryResponse, categoryRequest)
	if categoryResponse.Code != http.StatusOK {
		t.Fatalf("category response = %d %s", categoryResponse.Code, categoryResponse.Body.String())
	}
	var categoryPage ListResponse[Category]
	if err := json.NewDecoder(categoryResponse.Body).Decode(&categoryPage); err != nil {
		t.Fatal(err)
	}
	if categoryPage.CatalogGeneration == nil || *categoryPage.CatalogGeneration != 1 {
		t.Fatalf("category generation = %v, want 1", categoryPage.CatalogGeneration)
	}

	mediaResponse := performMediaRequest(t, service, url.Values{"type": {"LIVE"}})
	if mediaResponse.Code != http.StatusOK {
		t.Fatalf("media response = %d %s", mediaResponse.Code, mediaResponse.Body.String())
	}
	var mediaPage ListResponse[Media]
	if err := json.NewDecoder(mediaResponse.Body).Decode(&mediaPage); err != nil {
		t.Fatal(err)
	}
	if mediaPage.CatalogGeneration == nil || *mediaPage.CatalogGeneration != 1 {
		t.Fatalf("media generation = %v, want 1", mediaPage.CatalogGeneration)
	}
}

func TestMediaSortIndexesExist(t *testing.T) {
	store := newMediaSortFixture(t)
	want := map[string]bool{
		"media_provider_type_generation_provider_order": false,
		"media_provider_type_generation_name_id":        false,
		"media_provider_type_generation_added":          false,
		"media_provider_type_generation_rating":         false,
	}
	rows, err := store.db.Query(`SELECT name, COALESCE(sql, '') FROM sqlite_master WHERE type='index'`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	for rows.Next() {
		var name string
		var statement string
		if err := rows.Scan(&name, &statement); err != nil {
			t.Fatal(err)
		}
		if _, ok := want[name]; ok {
			want[name] = true
			if !strings.Contains(statement, "(provider_id, type, generation,") {
				t.Errorf("index %q does not constrain provider, type, and generation before its sort keys: %q", name, statement)
			}
		}
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	for name, found := range want {
		if !found {
			t.Errorf("index %q was not created", name)
		}
	}
}

func performMediaRequest(t *testing.T, service *Service, query url.Values) *httptest.ResponseRecorder {
	t.Helper()
	request := httptest.NewRequest(http.MethodGet, "/v1/media?"+query.Encode(), nil)
	request.Header.Set("Authorization", "Bearer read-token")
	response := httptest.NewRecorder()
	service.Routes().ServeHTTP(response, request)
	return response
}

func newMediaSortFixture(t *testing.T) *Store {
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
		ProviderName:     "sort-test",
		UpstreamBaseURL:  "http://example.invalid",
		UpstreamUsername: "user",
		UpstreamPassword: "pass",
	})
	if err != nil {
		t.Fatal(err)
	}
	channelOne := 1
	channelTwo := 2
	ratingThree := 3.0
	ratingFour := 4.0
	ratingFive := 5.0
	oldest := time.Date(2026, time.January, 1, 0, 0, 0, 0, time.UTC)
	middle := oldest.Add(24 * time.Hour)
	newest := middle.Add(24 * time.Hour)
	items := []Media{
		{
			ID: "1:live:a", RemoteID: "a", Type: ContentLive, Name: "Zulu",
			StreamURL: "http://example.invalid/a.ts", ChannelNumber: &channelTwo,
			AddedAt: &oldest, Rating: &ratingThree,
		},
		{
			ID: "1:live:b", RemoteID: "b", Type: ContentLive, Name: "alpha",
			StreamURL: "http://example.invalid/b.ts", AddedAt: &newest, Rating: &ratingFive,
		},
		{
			ID: "1:live:c", RemoteID: "c", Type: ContentLive, Name: "Bravo",
			StreamURL: "http://example.invalid/c.ts", ChannelNumber: &channelOne,
			Rating: &ratingFour,
		},
		{
			ID: "1:live:d", RemoteID: "d", Type: ContentLive, Name: "alpha",
			StreamURL: "http://example.invalid/d.ts", ChannelNumber: &channelOne,
			AddedAt: &middle,
		},
	}
	if _, err := store.ReplaceCatalog(ctx, provider, 1, nil, func(writer *CatalogTx) error {
		for _, item := range items {
			if err := writer.UpsertMedia(ctx, item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}

	statuses := map[string]string{
		"1:live:a": "unknown",
		"1:live:b": "ok",
		"1:live:c": "warning",
		"1:live:d": "error",
	}
	for id, status := range statuses {
		if err := store.UpdateCheck(ctx, id, Health{Status: status}); err != nil {
			t.Fatal(err)
		}
	}
	return store
}

func TestRegionalMovieOrderUsesReleaseYear(t *testing.T) {
	f := newSnapshotFixture(t)
	year := 2024
	f.publishMedia(t, []Media{
		{RemoteID: "new", Type: ContentMovie, CategoryRemoteID: "ir", Name: "IR - North Quay", Year: &year},
		{RemoteID: "old", Type: ContentMovie, CategoryRemoteID: "ir", Name: "IR - Bridge (2011)"},
		{RemoteID: "unknown", Type: ContentMovie, CategoryRemoteID: "ir", Name: "IR - Avenue"},
	})
	rows, _, _, err := f.store.ListMedia(t.Context(), ListMediaOptions{Type: ContentMovie, CategoryID: "ir", Sort: MediaSortReleaseYear, Limit: 10})
	if err != nil {
		t.Fatal(err)
	}
	var ids []string
	for _, row := range rows {
		ids = append(ids, row.RemoteID)
	}
	if !slices.Equal(ids, []string{"new", "old", "unknown"}) {
		t.Fatalf("release-year order: %v", ids)
	}
}
