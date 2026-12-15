package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestTMDBMetadataAdapterPrefersSuppliedIDAndEmitsDiscoveryFacts(t *testing.T) {
	var mu sync.Mutex
	paths := make([]string, 0, 2)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		paths = append(paths, r.URL.Path)
		mu.Unlock()
		if r.Header.Get("Authorization") != "Bearer fixture-read-token" ||
			r.Header.Get("Accept") != "application/json" {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		if r.URL.Path != "/movie/603" || r.URL.Query().Get("language") != "en-US" ||
			r.URL.Query().Get("append_to_response") != "alternative_titles,keywords,credits,external_ids" {
			http.Error(w, "unexpected request", http.StatusNotFound)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{
			"id":603,"title":"The Matrix","original_title":"The Matrix",
			"overview":"A precise discovery plot.","original_language":"fa",
			"release_date":"1999-03-30","runtime":136,"vote_average":8.2,
			"vote_count":25000,"popularity":100,"backdrop_path":"/matrix.jpg",
			"genres":[{"name":"Action"},{"name":"Science Fiction"}],
			"production_countries":[{"iso_3166_1":"IR"}],
			"belongs_to_collection":{"name":"Matrix Collection"},
			"alternative_titles":{"titles":[{"title":"Matrix"}]},
			"keywords":{"keywords":[{"name":"artificial reality"}]},
			"credits":{"cast":[{"name":"Keanu Reeves","order":0}],
				"crew":[{"name":"Lana Wachowski","job":"Director"}]}
		}`))
	}))
	defer server.Close()

	adapter, err := newTMDBMetadataAdapterAt(server.URL, "https://images.example.test", TMDBMetadataConfig{
		ReadToken: "fixture-read-token", RequestTimeout: time.Second,
		MaximumConcurrency: 2, RequestsPerMinute: 30, DailyRequestBudget: 100,
		FactTTL: 30 * 24 * time.Hour,
	})
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2026, 8, 23, 8, 0, 0, 0, time.UTC)
	adapter.now = func() time.Time { return now }
	facts, err := adapter.Enrich(t.Context(), []EnrichmentRequest{{
		WorkID: "work-matrix", MediaType: ContentMovie, Title: "Wrong Provider Decoration", Year: 1999,
		ExternalIDs: []ExternalIdentity{{Source: "imdb", ID: "tt0133093"}, {Source: "tmdb_id", ID: "000603"}},
		Fields:      append([]MetadataField(nil), tmdbDiscoveryMetadataFields...),
	}})
	if err != nil {
		t.Fatal(err)
	}
	mu.Lock()
	gotPaths := append([]string(nil), paths...)
	mu.Unlock()
	if len(gotPaths) != 1 || gotPaths[0] != "/movie/603" {
		t.Fatalf("TMDB request paths = %v, want direct details only", gotPaths)
	}
	byField := make(map[MetadataField]MetadataFact, len(facts))
	for _, fact := range facts {
		byField[fact.Field] = fact
		if fact.Source != tmdbMetadataSourceName || fact.SourceRecordID != "603" ||
			fact.Confidence != 1 || fact.Attribution != tmdbMetadataAttribution ||
			!fact.ObservedAt.Equal(now) {
			t.Fatalf("fact provenance = %#v", fact)
		}
	}
	assertTMDBFactJSON(t, byField, MetadataGenres, []string{"Action", "Science Fiction"})
	assertTMDBFactJSON(t, byField, MetadataLanguage, "fa")
	assertTMDBFactJSON(t, byField, MetadataCountry, "IR")
	assertTMDBFactJSON(t, byField, MetadataRating, 8.2)
	assertTMDBFactJSON(t, byField, MetadataBackdropURL, "https://images.example.test/matrix.jpg")
	var popularity float64
	if err := json.Unmarshal(byField[MetadataPopularity].ValueJSON, &popularity); err != nil || popularity <= 0 || popularity >= 1 {
		t.Fatalf("normalized popularity=%v err=%v", popularity, err)
	}
	descriptor := adapter.Descriptor()
	if descriptor.RequestCost != 2 || descriptor.FactTTL != 30*24*time.Hour ||
		descriptor.Attribution != tmdbMetadataAttribution {
		t.Fatalf("descriptor = %#v", descriptor)
	}
}

func TestTMDBMetadataAdapterUsesExternalFindBeforeConservativeSearch(t *testing.T) {
	requests := make([]string, 0, 2)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests = append(requests, r.URL.Path+"?"+r.URL.RawQuery)
		switch r.URL.Path {
		case "/find/tt0133093":
			if r.URL.Query().Get("external_source") != "imdb_id" {
				http.Error(w, "bad source", http.StatusBadRequest)
				return
			}
			_, _ = w.Write([]byte(`{"movie_results":[{"id":603}],"tv_results":[]}`))
		case "/movie/603":
			_, _ = w.Write([]byte(`{"id":603,"title":"The Matrix","release_date":"1999-03-30"}`))
		default:
			http.Error(w, "unexpected", http.StatusNotFound)
		}
	}))
	defer server.Close()
	adapter, err := newTMDBMetadataAdapterAt(server.URL, server.URL, TMDBMetadataConfig{ReadToken: "fixture"})
	if err != nil {
		t.Fatal(err)
	}
	facts, err := adapter.Enrich(t.Context(), []EnrichmentRequest{{
		WorkID: "work", MediaType: ContentMovie, Title: "The Matrix", Year: 1999,
		ExternalIDs: []ExternalIdentity{{Source: "imdb_id", ID: "TT0133093"}},
		Fields:      []MetadataField{MetadataTitle},
	}})
	if err != nil || len(facts) != 1 || facts[0].Confidence != 0.99 {
		t.Fatalf("facts=%#v err=%v", facts, err)
	}
	for _, request := range requests {
		if strings.Contains(request, "/search/") {
			t.Fatalf("external-ID match fell back to search: %v", requests)
		}
	}
}

func TestTMDBMetadataAdapterRejectsAmbiguousTitleYearMatches(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/search/movie" || r.URL.Query().Get("query") != "The Signal" ||
			r.URL.Query().Get("primary_release_year") != "2024" {
			http.Error(w, "unexpected", http.StatusBadRequest)
			return
		}
		_, _ = w.Write([]byte(`{"page":1,"total_pages":1,"results":[
			{"id":1,"title":"The Signal","release_date":"2024-01-01"},
			{"id":2,"original_title":"The Signal","release_date":"2024-06-01"}
		]}`))
	}))
	defer server.Close()
	adapter, err := newTMDBMetadataAdapterAt(server.URL, server.URL, TMDBMetadataConfig{ReadToken: "fixture"})
	if err != nil {
		t.Fatal(err)
	}
	facts, err := adapter.Enrich(t.Context(), []EnrichmentRequest{{
		WorkID: "work", MediaType: ContentMovie, Title: "The Signal", Year: 2024,
	}})
	if err != nil || len(facts) != 0 {
		t.Fatalf("ambiguous title/year facts=%#v err=%v", facts, err)
	}
}

func TestTMDBMetadataAdapterAcceptsOneExactTitleYearMatchWithLowerConfidence(t *testing.T) {
	requests := make([]string, 0, 2)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests = append(requests, r.URL.Path)
		switch r.URL.Path {
		case "/search/movie":
			_, _ = w.Write([]byte(`{
				"page":1,"total_pages":1,
				"results":[{"id":42,"title":"Exact Match","release_date":"2024-02-03"}]
			}`))
		case "/movie/42":
			_, _ = w.Write([]byte(`{"id":42,"title":"Exact Match","release_date":"2024-02-03"}`))
		default:
			http.Error(w, "unexpected", http.StatusNotFound)
		}
	}))
	defer server.Close()
	adapter, err := newTMDBMetadataAdapterAt(server.URL, server.URL, TMDBMetadataConfig{ReadToken: "fixture"})
	if err != nil {
		t.Fatal(err)
	}
	facts, err := adapter.Enrich(t.Context(), []EnrichmentRequest{{
		WorkID: "work", MediaType: ContentMovie, Title: "Exact Match", Year: 2024,
		Fields: []MetadataField{MetadataTitle},
	}})
	if err != nil || len(facts) != 1 || facts[0].Confidence != 0.92 ||
		len(requests) != 2 || requests[0] != "/search/movie" || requests[1] != "/movie/42" {
		t.Fatalf("title/year facts=%#v requests=%v err=%v", facts, requests, err)
	}
}

func TestTMDBMetadataAdapterRejectsSearchWithUninspectedPages(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{
			"page":1,"total_pages":2,
			"results":[{"id":1,"title":"Exact","release_date":"2024-01-01"}]
		}`))
	}))
	defer server.Close()
	adapter, err := newTMDBMetadataAdapterAt(server.URL, server.URL, TMDBMetadataConfig{ReadToken: "fixture"})
	if err != nil {
		t.Fatal(err)
	}
	facts, err := adapter.Enrich(t.Context(), []EnrichmentRequest{{
		WorkID: "work", MediaType: ContentMovie, Title: "Exact", Year: 2024,
	}})
	if err != nil || len(facts) != 0 {
		t.Fatalf("multi-page search facts=%#v err=%v", facts, err)
	}
}

func assertTMDBFactJSON(t *testing.T, facts map[MetadataField]MetadataFact, field MetadataField, want any) {
	t.Helper()
	fact, found := facts[field]
	if !found {
		t.Fatalf("TMDB fact %q missing", field)
	}
	wantJSON, err := json.Marshal(want)
	if err != nil {
		t.Fatal(err)
	}
	if string(fact.ValueJSON) != string(wantJSON) {
		t.Fatalf("TMDB fact %q=%s want=%s", field, fact.ValueJSON, wantJSON)
	}
}

// TMDB embeds every episode's crew and guest stars in season responses, so
// long anime seasons exceed the 2 MiB general limit (Boruto S1 is ~3.1 MB).
func TestTMDBSeasonAcceptsLargeCrewPayloadWithinSeasonLimit(t *testing.T) {
	padding := strings.Repeat("x", 1024)
	serve := func(episodes, guestStarsPerEpisode int) *httptest.Server {
		return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			guestStars := make([]map[string]string, guestStarsPerEpisode)
			for index := range guestStars {
				guestStars[index] = map[string]string{"character": padding}
			}
			list := make([]map[string]any, episodes)
			for index := range list {
				list[index] = map[string]any{
					"id": 9000 + index, "episode_number": index + 1, "season_number": 1,
					"name": "Episode", "overview": "Plot", "guest_stars": guestStars,
				}
			}
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]any{"id": 70881, "season_number": 1, "episodes": list})
		}))
	}
	load := func(server *httptest.Server) (tmdbTVSeason, bool, error) {
		t.Helper()
		adapter, err := newTMDBMetadataAdapterAt(server.URL, tmdbMetadataImageBaseURL, TMDBMetadataConfig{
			Enabled: true, Episodes: true, ReadToken: "fixture-token", RequestTimeout: 5 * time.Second,
		})
		if err != nil {
			t.Fatal(err)
		}
		return adapter.TVSeason(context.Background(), 70881, 1, "en-US")
	}

	large := serve(293, 10) // ~3 MiB: over the general limit, under the season limit.
	defer large.Close()
	season, found, err := load(large)
	if err != nil || !found {
		t.Fatalf("TVSeason over the general limit: found=%v err=%v", found, err)
	}
	if len(season.Episodes) != 293 || season.Episodes[292].EpisodeNumber != 293 {
		t.Fatalf("TVSeason decoded %d episodes", len(season.Episodes))
	}

	oversized := serve(1100, 30) // ~33 MiB: over the season limit.
	defer oversized.Close()
	if _, _, err := load(oversized); !errors.Is(err, ErrMalformedMetadataResponse) {
		t.Fatalf("TVSeason over the season limit: err=%v, want ErrMalformedMetadataResponse", err)
	}
}

// A rating needs votes to move far from the middle: one 10 is not a classic.
func TestTMDBRatingWeighsTheAverageByItsVotes(t *testing.T) {
	for _, test := range []struct {
		average float64
		votes   int64
		want    float64
	}{
		{average: 10, votes: 1, want: 6.08},
		{average: 9, votes: 500, want: 8.73},
		{average: 8.2, votes: 25000, want: 8.2},
		{average: 3, votes: 2000, want: 3.07},
	} {
		if got := credibleTMDBRating(test.average, test.votes); got != test.want {
			t.Fatalf("rating %.1f from %d votes = %.2f, want %.2f", test.average, test.votes, got, test.want)
		}
	}
}
