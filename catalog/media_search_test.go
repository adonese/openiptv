package main

import (
	"context"
	"database/sql/driver"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"slices"
	"testing"
	"time"
)

func TestListMediaSearchUnderstandsVoicePhrasesAndRequiresEveryTerm(t *testing.T) {
	store := newMediaSearchFixture(t)

	items := searchMedia(t, store, ListMediaOptions{
		Query:         "show me live stream bbc news now",
		Limit:         50,
		IncludeLocked: true,
	})

	assertMediaIDs(t, items, "1:live:bbc-news")
}

func TestListMediaSearchMatchesTermsAcrossMetadataFields(t *testing.T) {
	store := newMediaSearchFixture(t)

	items := searchMedia(t, store, ListMediaOptions{
		Query:         "planet documentary david",
		Limit:         50,
		IncludeLocked: true,
	})

	assertMediaIDs(t, items, "1:series:planet-earth")
}

func TestListMediaSearchInfersTypeWithoutOverridingExplicitType(t *testing.T) {
	store := newMediaSearchFixture(t)

	items := searchMedia(t, store, ListMediaOptions{
		Query:         "movies dune",
		Limit:         50,
		IncludeLocked: true,
	})
	assertMediaIDs(t, items, "1:movie:dune")

	conflicting := searchMedia(t, store, ListMediaOptions{
		Type:          ContentLive,
		Query:         "movies dune",
		Limit:         50,
		IncludeLocked: true,
	})
	assertMediaIDs(t, conflicting)

	series := searchMedia(t, store, ListMediaOptions{
		Query:         "show",
		Limit:         50,
		IncludeLocked: true,
	})
	assertMediaIDs(t, series, "1:series:planet-earth", "1:series:the-office")
}

func TestListMediaSearchSupportsQualityAliases(t *testing.T) {
	store := newMediaSearchFixture(t)
	tests := []struct {
		query string
		want  string
	}{
		{query: "movie four k nature", want: "1:movie:nature-uhd"},
		{query: "movie 4k nature", want: "1:movie:nature-uhd"},
		{query: "movie 1080p classic", want: "1:movie:classic-fhd"},
		{query: "movie full hd classic", want: "1:movie:classic-fhd"},
	}

	for _, tt := range tests {
		t.Run(tt.query, func(t *testing.T) {
			items := searchMedia(t, store, ListMediaOptions{
				Query:         tt.query,
				Limit:         50,
				IncludeLocked: true,
			})
			assertMediaIDs(t, items, tt.want)
		})
	}
}

func TestListMediaSearchSupportsCompactChannelNumberAndYear(t *testing.T) {
	store := newMediaSearchFixture(t)

	channel := searchMedia(t, store, ListMediaOptions{
		Query:         "channel101",
		Limit:         50,
		IncludeLocked: true,
	})
	assertMediaIDs(t, channel, "1:live:world-feed")

	year := searchMedia(t, store, ListMediaOptions{
		Query:         "movie dune 2021",
		Limit:         50,
		IncludeLocked: true,
	})
	assertMediaIDs(t, year, "1:movie:dune")
}

func TestListMediaSearchNoiseOnlyQueryDoesNotDisableFiltering(t *testing.T) {
	store := newMediaSearchFixture(t)

	items := searchMedia(t, store, ListMediaOptions{
		Query:         "please find me now",
		Limit:         50,
		IncludeLocked: true,
	})

	assertMediaIDs(t, items)
}

func TestListMediaSearchDoesNotTreatBrandNameAppleTVAsLiveIntent(t *testing.T) {
	store := newMediaSearchFixture(t)

	items := searchMedia(t, store, ListMediaOptions{
		Query:         "Apple TV",
		Limit:         50,
		IncludeLocked: true,
	})

	assertMediaIDs(t, items, "1:movie:apple-tv")
}

func TestListMediaSearchDropsCommandStyleTVBeforeTitleTerms(t *testing.T) {
	store := newMediaSearchFixture(t)

	items := searchMedia(t, store, ListMediaOptions{
		Query:         "watch tv bbc news",
		Limit:         50,
		IncludeLocked: true,
	})

	assertMediaIDs(t, items, "1:live:bbc-news")
}

func TestListMediaSearchRanksLostTitleMatchesAheadOfIncidentalMetadata(t *testing.T) {
	store := newLostSearchFixture(t)
	for _, sortMode := range []MediaSort{MediaSortProviderOrder, MediaSortRating, MediaSortNewest} {
		t.Run(string(sortMode), func(t *testing.T) {
			items, _, _, err := store.ListMedia(t.Context(), ListMediaOptions{
				Type: ContentSeries, Query: "Lost", Sort: sortMode, Limit: 10, IncludeLocked: true,
			})
			if err != nil {
				t.Fatal(err)
			}
			assertOrderedMediaIDs(t, items,
				"1:series:lost",
				"1:series:lost-ar-subs",
				"1:series:lost-in-space",
				"1:series:previously-lost",
				"1:series:citadel",
			)
		})
	}
}

func TestMediaSearchLostRespectsSeriesTypeInferredAndExplicit(t *testing.T) {
	store := newLostSearchFixture(t)
	inferred, _, _, err := store.ListMedia(t.Context(), ListMediaOptions{
		Query: "series Lost", Limit: 10, IncludeLocked: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, item := range inferred {
		if item.Type != ContentSeries {
			t.Fatalf("inferred Series search returned %#v", item)
		}
	}

	service := NewService(Config{ReadToken: "read-token"}, store)
	response := performMediaRequest(t, service, url.Values{
		"q": {"Lost"}, "type": {ContentSeries}, "sort": {string(MediaSortProviderOrder)}, "limit": {"2"},
	})
	if response.Code != http.StatusOK {
		t.Fatalf("Lost search response = %d %s", response.Code, response.Body.String())
	}
	var page ListResponse[Media]
	if err := json.NewDecoder(response.Body).Decode(&page); err != nil {
		t.Fatal(err)
	}
	assertOrderedMediaIDs(t, page.Items, "1:series:lost", "1:series:lost-ar-subs")
	if page.NextCursor == "" {
		t.Fatal("bounded Lost search omitted the next cursor")
	}
	parsedCursor, err := parseMediaCursor(page.NextCursor)
	if err != nil || parsedCursor.version != 2 || parsedCursor.orderingBinding == "" {
		t.Fatalf("Lost cursor = %#v, %v; want ordering-bound v2 cursor", parsedCursor, err)
	}

	secondResponse := performMediaRequest(t, service, url.Values{
		"q": {"Lost"}, "type": {ContentSeries}, "sort": {string(MediaSortProviderOrder)},
		"limit": {"2"}, "cursor": {page.NextCursor},
	})
	if secondResponse.Code != http.StatusOK {
		t.Fatalf("Lost second page = %d %s", secondResponse.Code, secondResponse.Body.String())
	}
	var secondPage ListResponse[Media]
	if err := json.NewDecoder(secondResponse.Body).Decode(&secondPage); err != nil {
		t.Fatal(err)
	}
	assertOrderedMediaIDs(t, secondPage.Items, "1:series:lost-in-space", "1:series:previously-lost")
	for _, firstItem := range page.Items {
		for _, secondItem := range secondPage.Items {
			if firstItem.ID == secondItem.ID {
				t.Fatalf("Lost pagination duplicated %q", firstItem.ID)
			}
		}
	}

	legacy := performMediaRequest(t, service, url.Values{
		"q": {"Lost"}, "type": {ContentSeries}, "sort": {string(MediaSortProviderOrder)},
		"limit": {"2"}, "cursor": {testLegacyMediaCursor(1, 2)},
	})
	assertStaleSearchCursorResponse(t, legacy)

	changedQuery := performMediaRequest(t, service, url.Values{
		"q": {"Lost Europe"}, "type": {ContentSeries}, "sort": {string(MediaSortProviderOrder)},
		"limit": {"2"}, "cursor": {page.NextCursor},
	})
	assertStaleSearchCursorResponse(t, changedQuery)
}

func assertStaleSearchCursorResponse(t *testing.T, response *httptest.ResponseRecorder) {
	t.Helper()
	if response.Code != http.StatusConflict {
		t.Fatalf("stale search cursor response = %d %s", response.Code, response.Body.String())
	}
	var body struct {
		Code              string `json:"code"`
		CatalogGeneration int64  `json:"catalog_generation"`
	}
	if err := json.NewDecoder(response.Body).Decode(&body); err != nil {
		t.Fatal(err)
	}
	if body.Code != "stale_cursor" || body.CatalogGeneration != 1 {
		t.Fatalf("stale search cursor body = %#v", body)
	}
}

func TestMediaSearchRelevanceRecognizesNormalizedExactAndStableTiers(t *testing.T) {
	search := parseMediaSearch("Lost")
	spec := search.rankSpec()
	rank := func(name, plot string) int64 {
		return mediaSearchRelevance([]driver.Value{name, "", plot, "", "", "", nil, nil, spec})
	}
	values := []int64{
		rank("Lost", ""),
		rank("AR-SUBS - Lost (2004) (US)", ""),
		rank("Lost in Space", ""),
		rank("Previously Lost", ""),
		rank("Citadel", "A spy is lost in Europe"),
	}
	for index := 1; index < len(values); index++ {
		if values[index-1] >= values[index] {
			t.Fatalf("relevance tiers = %v, index %d was not strictly ranked", values, index)
		}
	}
}

func searchMedia(t *testing.T, store *Store, options ListMediaOptions) []Media {
	t.Helper()
	items, next, _, err := store.ListMedia(context.Background(), options)
	if err != nil {
		t.Fatal(err)
	}
	if next != "" {
		t.Fatalf("next cursor = %q, want empty", next)
	}
	return items
}

func assertMediaIDs(t *testing.T, items []Media, want ...string) {
	t.Helper()
	got := make([]string, len(items))
	for index := range items {
		got[index] = items[index].ID
	}
	slices.Sort(got)
	slices.Sort(want)
	if !slices.Equal(got, want) {
		t.Fatalf("media ids = %v, want %v", got, want)
	}
}

func assertOrderedMediaIDs(t *testing.T, items []Media, want ...string) {
	t.Helper()
	got := make([]string, len(items))
	for index := range items {
		got[index] = items[index].ID
	}
	if !slices.Equal(got, want) {
		t.Fatalf("ordered media ids = %v, want %v", got, want)
	}
}

func newLostSearchFixture(t *testing.T) *Store {
	t.Helper()
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := store.Close(); err != nil {
			t.Errorf("close store: %v", err)
		}
	})
	provider, err := store.EnsureProvider(t.Context(), Config{
		ProviderName: "lost-search-test", UpstreamBaseURL: "http://example.invalid",
		UpstreamUsername: "user", UpstreamPassword: "pass",
	})
	if err != nil {
		t.Fatal(err)
	}
	highRating := 9.9
	newest := time.Date(2026, 8, 16, 0, 0, 0, 0, time.UTC)
	items := []Media{
		{ID: "1:series:citadel", RemoteID: "citadel", Type: ContentSeries, Name: "Citadel", Plot: "An agent is lost in Europe", Rating: &highRating, AddedAt: &newest},
		{ID: "1:series:previously-lost", RemoteID: "previously-lost", Type: ContentSeries, Name: "Previously Lost"},
		{ID: "1:series:lost-in-space", RemoteID: "lost-in-space", Type: ContentSeries, Name: "Lost in Space"},
		{ID: "1:series:lost-ar-subs", RemoteID: "lost-ar-subs", Type: ContentSeries, Name: "AR-SUBS - Lost (2004) (US)"},
		{ID: "1:series:lost", RemoteID: "lost", Type: ContentSeries, Name: "Lost"},
		{ID: "1:movie:lost", RemoteID: "movie-lost", Type: ContentMovie, Name: "Lost", Rating: &highRating},
	}
	if _, err := store.ReplaceCatalog(t.Context(), provider, 1, nil, func(writer *CatalogTx) error {
		for _, item := range items {
			if err := writer.UpsertMedia(t.Context(), item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	return store
}

func newMediaSearchFixture(t *testing.T) *Store {
	t.Helper()
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "archive.db"))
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
		ProviderName:     "search-test",
		UpstreamBaseURL:  "http://example.invalid",
		UpstreamUsername: "user",
		UpstreamPassword: "pass",
	})
	if err != nil {
		t.Fatal(err)
	}
	channelNumber := 101
	duneYear := 2021
	items := []Media{
		{
			ID: "1:live:bbc-news", RemoteID: "bbc-news", Type: ContentLive,
			Name: "BBC World News HD", Genre: "News",
		},
		{
			ID: "1:live:bbc-sport", RemoteID: "bbc-sport", Type: ContentLive,
			Name: "BBC Sport", Genre: "Sports",
		},
		{
			ID: "1:live:dune", RemoteID: "dune", Type: ContentLive,
			Name: "Dune TV",
		},
		{
			ID: "1:live:world-feed", RemoteID: "world-feed", Type: ContentLive,
			Name: "World Feed", ChannelNumber: &channelNumber,
		},
		{
			ID: "1:movie:dune", RemoteID: "dune", Type: ContentMovie,
			Name: "Dune", Genre: "Science Fiction", Director: "Denis Villeneuve",
			Cast: "Timothee Chalamet", Year: &duneYear,
		},
		{
			ID: "1:movie:nature-uhd", RemoteID: "nature-uhd", Type: ContentMovie,
			Name: "Nature UHD",
		},
		{
			ID: "1:movie:classic-fhd", RemoteID: "classic-fhd", Type: ContentMovie,
			Name: "Classic FHD",
		},
		{
			ID: "1:movie:apple-tv", RemoteID: "apple-tv", Type: ContentMovie,
			Name: "Apple TV Originals",
		},
		{
			ID: "1:series:planet-earth", RemoteID: "planet-earth", Type: ContentSeries,
			Name: "Planet Earth", Genre: "Documentary", Director: "David Attenborough",
		},
		{
			ID: "1:series:the-office", RemoteID: "the-office", Type: ContentSeries,
			Name: "The Office", Genre: "Comedy",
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
	return store
}
