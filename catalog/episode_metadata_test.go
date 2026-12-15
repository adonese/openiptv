package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"gopkg.in/yaml.v3"
)

// --- fixtures -------------------------------------------------------------

type episodeMetadataEpisodeSpec struct {
	season, number int
	name, plot     string
	image          string
	durationMS     *int64
}

type episodeMetadataSeriesSpec struct {
	remoteID, name, tmdbID string
	episodes               []episodeMetadataEpisodeSpec
}

func newEpisodeMetadataCatalog(t *testing.T, specs ...episodeMetadataSeriesSpec) (*Store, []Media, [][]Episode) {
	t.Helper()
	store, err := openSQLiteTestStore(t.TempDir()+"/catalog.db", "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	provider, err := store.EnsureProvider(t.Context(), Config{
		ListenAddr: ":0", UpstreamBaseURL: "http://example.invalid", UpstreamUsername: "user",
		UpstreamPassword: "pass", ProviderName: "test", SyncInterval: time.Hour,
	})
	if err != nil {
		t.Fatal(err)
	}
	generation, err := store.NextGeneration(t.Context(), provider.ID)
	if err != nil {
		t.Fatal(err)
	}
	seriesList := make([]Media, len(specs))
	for index, spec := range specs {
		seriesList[index] = Media{
			ID: stableMediaID(provider.ID, ContentSeries, spec.remoteID), ProviderID: provider.ID,
			RemoteID: spec.remoteID, Type: ContentSeries, Name: spec.name, CategoryRemoteID: "series-cat",
		}
	}
	if _, err := store.ReplaceCatalog(t.Context(), provider, generation, []Category{
		{ProviderID: provider.ID, RemoteID: "series-cat", Type: ContentSeries, Name: "Series"},
	}, func(writer *CatalogTx) error {
		for _, series := range seriesList {
			if err := writer.UpsertMedia(t.Context(), series); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	episodesBySeries := make([][]Episode, len(specs))
	for index, spec := range specs {
		if spec.tmdbID != "" {
			setSeriesTMDBID(t, store, seriesList[index].ID, spec.tmdbID)
		}
		episodes := make([]Episode, 0, len(spec.episodes))
		for _, episode := range spec.episodes {
			remote := fmt.Sprintf("%s-s%de%d", spec.remoteID, episode.season, episode.number)
			episodes = append(episodes, Episode{
				ID: stableMediaID(provider.ID, MediaTypeEpisode, remote), ProviderID: provider.ID,
				SeriesRemoteID: spec.remoteID, SeasonNumber: episode.season, EpisodeNumber: episode.number,
				Name: episode.name, Plot: episode.plot, ImageURL: episode.image, DurationMS: episode.durationMS,
				StreamURL: "https://stream.invalid/" + remote,
			})
		}
		if err := store.CacheEpisodes(t.Context(), seriesList[index], episodes); err != nil {
			t.Fatal(err)
		}
		seriesList[index] = mustMediaByID(t, store, seriesList[index].ID)
		cached, err := store.EpisodesForSeries(t.Context(), seriesList[index].ID)
		if err != nil {
			t.Fatal(err)
		}
		episodesBySeries[index] = cached
	}
	return store, seriesList, episodesBySeries
}

type fakeTMDBEpisode struct {
	Number   int    `json:"episode_number"`
	Season   int    `json:"season_number"`
	ID       int64  `json:"id"`
	Name     string `json:"name"`
	Overview string `json:"overview"`
	Still    string `json:"still_path"`
	AirDate  string `json:"air_date"`
	Runtime  int    `json:"runtime,omitempty"`
}

type fakeTMDB struct {
	t          *testing.T
	mu         sync.Mutex
	bodies     map[string]string
	statuses   map[string]int
	retryAfter string
	calls      []string
	server     *httptest.Server
}

func newFakeTMDB(t *testing.T) *fakeTMDB {
	t.Helper()
	fake := &fakeTMDB{t: t, bodies: map[string]string{}, statuses: map[string]int{}}
	fake.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer fixture-token" {
			t.Errorf("TMDB request without the fixture bearer token: %s", r.URL.Path)
		}
		key := r.URL.Path
		if strings.Contains(r.URL.Path, "/season/") {
			key += "?" + r.URL.Query().Get("language")
		}
		fake.mu.Lock()
		fake.calls = append(fake.calls, key)
		status, hasStatus := fake.statuses[key]
		body, hasBody := fake.bodies[key]
		retryAfter := fake.retryAfter
		fake.mu.Unlock()
		if hasStatus {
			if retryAfter != "" {
				w.Header().Set("Retry-After", retryAfter)
			}
			w.WriteHeader(status)
			return
		}
		if !hasBody {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, body)
	}))
	t.Cleanup(fake.server.Close)
	return fake
}

func (f *fakeTMDB) season(tvID int64, season int, language string, episodes ...fakeTMDBEpisode) {
	for index := range episodes {
		episodes[index].Season = season
		if episodes[index].ID == 0 {
			episodes[index].ID = tvID*1000 + int64(season)*100 + int64(episodes[index].Number)
		}
	}
	body, err := json.Marshal(map[string]any{
		"id": tvID*10 + int64(season), "season_number": season, "air_date": "2015-01-01",
		"episodes": episodes,
	})
	if err != nil {
		f.t.Fatal(err)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	f.bodies[fmt.Sprintf("/tv/%d/season/%d?%s", tvID, season, language)] = string(body)
}

func (f *fakeTMDB) series(tvID int64, seasons ...tmdbSeasonSummary) {
	body, err := json.Marshal(map[string]any{"id": tvID, "seasons": seasons})
	if err != nil {
		f.t.Fatal(err)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	f.bodies[fmt.Sprintf("/tv/%d", tvID)] = string(body)
}

func (f *fakeTMDB) setStatus(key string, status int, retryAfter string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.statuses[key] = status
	f.retryAfter = retryAfter
}

func (f *fakeTMDB) clearStatus(key string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	delete(f.statuses, key)
}

func (f *fakeTMDB) count(key string) int {
	f.mu.Lock()
	defer f.mu.Unlock()
	count := 0
	for _, call := range f.calls {
		if call == key {
			count++
		}
	}
	return count
}

func (f *fakeTMDB) allCalls() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.calls...)
}

func testEpisodeMetadataConfig() TMDBMetadataConfig {
	return TMDBMetadataConfig{
		Enabled: true, Episodes: true, ReadToken: "fixture-token", RequestTimeout: 5 * time.Second,
		MaximumConcurrency: 2, RequestsPerMinute: 1000, DailyRequestBudget: 100000,
		FactTTL: 180 * 24 * time.Hour,
	}
}

func newTestEpisodePipeline(t *testing.T, store *Store, fake *fakeTMDB, mutate ...func(*TMDBMetadataConfig)) *EpisodeMetadataPipeline {
	t.Helper()
	cfg := testEpisodeMetadataConfig()
	for _, change := range mutate {
		change(&cfg)
	}
	adapter, err := newTMDBMetadataAdapterAt(fake.server.URL, tmdbMetadataImageBaseURL, cfg)
	if err != nil {
		t.Fatal(err)
	}
	pipeline, err := newEpisodeMetadataPipelineWithAdapter(store, cfg, adapter)
	if err != nil {
		t.Fatal(err)
	}
	return pipeline
}

type episodeJobOutcome struct {
	job     WorkflowJob
	failure *WorkflowFailure
}

// drainEpisodeMetadataJobs runs every currently runnable TMDB job through the
// real queue so retry and deferral bookkeeping is exercised.
func drainEpisodeMetadataJobs(t *testing.T, store *Store, pipeline *EpisodeMetadataPipeline) []episodeJobOutcome {
	t.Helper()
	handler := pipeline.Handlers()[0]
	var outcomes []episodeJobOutcome
	for range 200 {
		job, err := store.ClaimWorkflowJob(t.Context(), "test-worker", []string{tmdbMetadataSourceName}, time.Minute, time.Now())
		if err != nil {
			t.Fatal(err)
		}
		if job == nil {
			return outcomes
		}
		failure := handler.HandleWorkflowJob(t.Context(), *job)
		if failure == nil {
			if err := store.CompleteWorkflowJob(t.Context(), job.ID, job.LeaseOwner, job.LeaseToken, time.Now()); err != nil {
				t.Fatal(err)
			}
		} else if _, err := store.FailWorkflowJob(t.Context(), job.ID, job.LeaseOwner, job.LeaseToken, *failure, time.Now()); err != nil {
			t.Fatal(err)
		}
		outcomes = append(outcomes, episodeJobOutcome{job: *job, failure: failure})
	}
	t.Fatal("episode metadata jobs did not drain")
	return nil
}

func requireNoEpisodeJobFailures(t *testing.T, outcomes []episodeJobOutcome) {
	t.Helper()
	for _, outcome := range outcomes {
		if outcome.failure != nil {
			t.Fatalf("job %s failed: %#v", outcome.job.DedupKey, outcome.failure)
		}
	}
}

func attachedEpisodes(t *testing.T, store *Store, seriesID string, now time.Time) map[string]Episode {
	t.Helper()
	episodes, err := store.EpisodesForSeries(t.Context(), seriesID)
	if err != nil {
		t.Fatal(err)
	}
	if err := store.AttachEpisodeExternalMetadata(t.Context(), episodes, now); err != nil {
		t.Fatal(err)
	}
	result := make(map[string]Episode, len(episodes))
	for _, episode := range episodes {
		result[fmt.Sprintf("S%dE%d", episode.SeasonNumber, episode.EpisodeNumber)] = episode
	}
	return result
}

func episodeLinks(t *testing.T, store *Store, seriesID string) map[string]episodeTMDBLink {
	t.Helper()
	rows, err := store.db.Query(`
		SELECT episode_id, season_number, episode_number, tmdb_season, tmdb_episode, match_method, confidence
		FROM episode_tmdb_links WHERE series_id=?`, seriesID)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	links := map[string]episodeTMDBLink{}
	for rows.Next() {
		var link episodeTMDBLink
		if err := rows.Scan(&link.EpisodeID, &link.SeasonNumber, &link.EpisodeNumber, &link.TMDBSeason,
			&link.TMDBEpisode, &link.Method, &link.Confidence); err != nil {
			t.Fatal(err)
		}
		links[fmt.Sprintf("S%dE%d", link.SeasonNumber, link.EpisodeNumber)] = link
	}
	return links
}

func durationMS(value int64) *int64 { return &value }

// --- matching, language, and merge policy ---------------------------------

func TestEpisodeMetadataDirectMatchFillsOnlyProviderGaps(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "space", name: "Space Detectives", tmdbID: "100",
		episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "Space Detectives - S01E01 - Arrival"},
			{season: 1, number: 2, name: "S01E02", plot: "Provider plot", image: "https://images.invalid/e2.jpg",
				durationMS: durationMS(2_400_000)},
		},
	})
	fake := newFakeTMDB(t)
	fake.season(100, 1, "en-US",
		fakeTMDBEpisode{Number: 1, Name: "Arrival", Overview: "TMDB overview one", Still: "/one.jpg", AirDate: "2015-01-05", Runtime: 44},
		fakeTMDBEpisode{Number: 2, Name: "Signal", Overview: "TMDB overview two", Still: "/two.jpg", AirDate: "2015-01-12", Runtime: 45},
	)
	pipeline := newTestEpisodePipeline(t, store, fake)
	episodes, _ := store.EpisodesForSeries(t.Context(), series[0].ID)
	if inserted, err := pipeline.EnqueueSeries(t.Context(), series[0], episodes); err != nil || inserted != 1 {
		t.Fatalf("EnqueueSeries inserted=%d err=%v", inserted, err)
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	if calls := fake.allCalls(); len(calls) != 1 || calls[0] != "/tv/100/season/1?en-US" {
		t.Fatalf("TMDB calls = %v, want one English season request", calls)
	}

	attached := attachedEpisodes(t, store, series[0].ID, time.Now())
	first := attached["S1E1"]
	if first.Plot != "TMDB overview one" || first.ImageURL != "https://image.tmdb.org/t/p/w300/one.jpg" ||
		first.ExternalTitle != "Arrival" || first.DisplayTitle != first.ExternalTitle || first.AirDate != "2015-01-05" ||
		first.DurationMS == nil || *first.DurationMS != 44*60_000 {
		t.Fatalf("first episode = %#v", first)
	}
	meta := first.ExternalMetadata
	if meta == nil || meta.Source != "tmdb" || meta.Language != "en-US" || meta.Attribution != tmdbMetadataAttribution ||
		meta.Match.Method != episodeMatchDirect || meta.Match.Confidence != 1 ||
		meta.StillURLs["w780"] != "https://image.tmdb.org/t/p/w780/one.jpg" {
		t.Fatalf("first external metadata = %#v", meta)
	}
	fields := map[string]string{}
	for _, field := range meta.Fields {
		fields[field.Field] = field.Language
	}
	if fields["plot"] != "en-US" || fields["external_title"] != "en-US" {
		t.Fatalf("field languages = %#v", fields)
	}
	for _, field := range []string{"image_url", "duration_ms", "air_date"} {
		if _, found := fields[field]; !found {
			t.Fatalf("field %s missing from %#v", field, meta.Fields)
		}
	}

	second := attached["S1E2"]
	if second.Plot != "Provider plot" || second.ImageURL != "https://images.invalid/e2.jpg" ||
		*second.DurationMS != 2_400_000 || second.ExternalTitle != "Signal" {
		t.Fatalf("provider values did not win: %#v", second)
	}
	for _, field := range second.ExternalMetadata.Fields {
		if field.Field == "plot" || field.Field == "image_url" || field.Field == "duration_ms" {
			t.Fatalf("provider-owned field reported as TMDB: %#v", second.ExternalMetadata.Fields)
		}
	}
	if second.ExternalMetadata.StillURLs != nil || second.ExternalMetadata.Match.Confidence != 0.95 {
		t.Fatalf("second metadata = %#v", second.ExternalMetadata)
	}
	// Provider rows are never modified by enrichment.
	var plot, image string
	if err := store.db.QueryRow(`SELECT plot, image_url FROM episodes WHERE id=?`, first.ID).Scan(&plot, &image); err != nil ||
		plot != "" || image != "" {
		t.Fatalf("provider row changed: plot=%q image=%q err=%v", plot, image, err)
	}
}

func TestEpisodeMetadataArabicSeriesPrefersArabicAndFillsFromEnglish(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "arabic", name: "مسلسل الاختبار", tmdbID: "200",
		episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "الحلقة 1"},
			{season: 1, number: 2, name: "الحلقة 2"},
		},
	})
	fake := newFakeTMDB(t)
	fake.season(200, 1, "ar-SA",
		fakeTMDBEpisode{Number: 1, Name: "الحلقة 1", Overview: "نبذة عربية"},
		fakeTMDBEpisode{Number: 2, Name: "البداية", Overview: ""},
	)
	fake.season(200, 1, "en-US",
		fakeTMDBEpisode{Number: 1, Name: "Pilot", Overview: "English one", Still: "/ar1.jpg"},
		fakeTMDBEpisode{Number: 2, Name: "The Start", Overview: "English two", Still: "/ar2.jpg"},
	)
	pipeline := newTestEpisodePipeline(t, store, fake)
	episodes, _ := store.EpisodesForSeries(t.Context(), series[0].ID)
	if _, err := pipeline.EnqueueSeries(t.Context(), series[0], episodes); err != nil {
		t.Fatal(err)
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	if calls := fake.allCalls(); len(calls) != 2 || calls[0] != "/tv/200/season/1?ar-SA" || calls[1] != "/tv/200/season/1?en-US" {
		t.Fatalf("TMDB calls = %v, want Arabic then English", calls)
	}
	attached := attachedEpisodes(t, store, series[0].ID, time.Now())
	first, second := attached["S1E1"], attached["S1E2"]
	if first.Plot != "نبذة عربية" || first.ExternalMetadata.Language != "ar-SA" ||
		first.ExternalTitle != "Pilot" || first.ImageURL != "https://image.tmdb.org/t/p/w300/ar1.jpg" {
		t.Fatalf("Arabic-first episode = %#v metadata=%#v", first, first.ExternalMetadata)
	}
	if second.Plot != "English two" || second.ExternalMetadata.Language != "en-US" || second.ExternalTitle != "البداية" {
		t.Fatalf("English fallback episode = %#v metadata=%#v", second, second.ExternalMetadata)
	}
	languages := map[string]string{}
	for _, field := range first.ExternalMetadata.Fields {
		languages[field.Field] = field.Language
	}
	if languages["plot"] != "ar-SA" || languages["external_title"] != "en-US" {
		t.Fatalf("per-field languages = %#v", languages)
	}
}

func TestEpisodeMetadataArabicSeriesSkipsEnglishWhenArabicIsComplete(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "arabic-complete", name: "مسلسل كامل", tmdbID: "201",
		episodes: []episodeMetadataEpisodeSpec{{season: 1, number: 1, name: "الحلقة 1"}},
	})
	fake := newFakeTMDB(t)
	fake.season(201, 1, "ar-SA", fakeTMDBEpisode{Number: 1, Name: "البداية", Overview: "نبذة", Still: "/x.jpg"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	episodes, _ := store.EpisodesForSeries(t.Context(), series[0].ID)
	if _, err := pipeline.EnqueueSeries(t.Context(), series[0], episodes); err != nil {
		t.Fatal(err)
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	if calls := fake.allCalls(); len(calls) != 1 || calls[0] != "/tv/201/season/1?ar-SA" {
		t.Fatalf("TMDB calls = %v, want only Arabic", calls)
	}
}

func TestEpisodeMetadataAbsoluteNumberingMapsAcrossTMDBSeasons(t *testing.T) {
	specs := make([]episodeMetadataEpisodeSpec, 0, 8)
	for number := 1; number <= 8; number++ {
		specs = append(specs, episodeMetadataEpisodeSpec{season: 1, number: number, name: "Episode " + strconv.Itoa(number)})
	}
	store, series, _ := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "absolute", name: "Long Runner", tmdbID: "300", episodes: specs,
	})
	fake := newFakeTMDB(t)
	fake.series(300, tmdbSeasonSummary{SeasonNumber: 0, EpisodeCount: 2},
		tmdbSeasonSummary{SeasonNumber: 1, EpisodeCount: 3}, tmdbSeasonSummary{SeasonNumber: 2, EpisodeCount: 5})
	fake.season(300, 1, "en-US",
		fakeTMDBEpisode{Number: 1, Overview: "a1"}, fakeTMDBEpisode{Number: 2, Overview: "a2"},
		fakeTMDBEpisode{Number: 3, Overview: "a3"})
	fake.season(300, 2, "en-US",
		fakeTMDBEpisode{Number: 1, Overview: "b1"}, fakeTMDBEpisode{Number: 2, Overview: "b2"},
		fakeTMDBEpisode{Number: 3, Overview: "b3"}, fakeTMDBEpisode{Number: 4, Overview: "b4"},
		fakeTMDBEpisode{Number: 5, Overview: "b5"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	episodes, _ := store.EpisodesForSeries(t.Context(), series[0].ID)
	if _, err := pipeline.EnqueueSeries(t.Context(), series[0], episodes); err != nil {
		t.Fatal(err)
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	links := episodeLinks(t, store, series[0].ID)
	if len(links) != 8 {
		t.Fatalf("absolute links = %#v", links)
	}
	for provider, want := range map[string][2]int{"S1E1": {1, 1}, "S1E3": {1, 3}, "S1E4": {2, 1}, "S1E8": {2, 5}} {
		link := links[provider]
		if link.Method != episodeMatchAbsolute || link.Confidence != 0.8 ||
			link.TMDBSeason != want[0] || link.TMDBEpisode != want[1] {
			t.Fatalf("%s link = %#v, want TMDB %v", provider, link, want)
		}
	}
	if attached := attachedEpisodes(t, store, series[0].ID, time.Now()); attached["S1E6"].Plot != "b3" {
		t.Fatalf("absolute plot = %q", attached["S1E6"].Plot)
	}
}

func TestEpisodeMetadataAbsoluteNumberingRequiresContiguousSummaryAndMatchingCounts(t *testing.T) {
	numbers := []int{1, 2, 3, 4, 5, 6}
	if _, ok := absoluteEpisodePositions(numbers, []tmdbSeasonSummary{
		{SeasonNumber: 1, EpisodeCount: 3}, {SeasonNumber: 3, EpisodeCount: 5},
	}); ok {
		t.Fatal("gapped TMDB season numbering was accepted")
	}
	if _, ok := absoluteEpisodePositions(numbers, []tmdbSeasonSummary{{SeasonNumber: 1, EpisodeCount: 4}}); ok {
		t.Fatal("TMDB total below the provider maximum was accepted")
	}
	// A TMDB season whose episode list disagrees with the summary is rejected.
	lookup := &fakeEpisodeLookup{
		seasons: map[int]*tmdbSeasonCache{
			1: seasonWithNumbers(1, 1, 2, 3),
			2: seasonWithNumbers(2, 1, 2),
		},
		summaryCache: &tmdbSeriesSummaryCache{Status: tmdbCacheFound, Seasons: []tmdbSeasonSummary{
			{SeasonNumber: 1, EpisodeCount: 3}, {SeasonNumber: 2, EpisodeCount: 5},
		}},
	}
	episodes := providerEpisodes(1, 1, 2, 3, 4, 5, 6, 7, 8)
	if matches, failure := matchProviderSeason(lookup, 1, episodes, map[int]int{1: 8}); failure != nil || len(matches) != 0 {
		t.Fatalf("mismatched season counts matched: %#v %#v", matches, failure)
	}
	// Multi-season providers whose numbers merely exceed TMDB do not map absolutely.
	lookup.seasons[2] = seasonWithNumbers(2, 1, 2, 3, 4, 5)
	if matches, _ := matchProviderSeason(lookup, 1, episodes, map[int]int{1: 8, 2: 3}); len(matches) != 0 {
		t.Fatalf("multi-season provider mapped absolutely: %#v", matches)
	}
	// Garbage numbers are sparse and never map absolutely.
	if matches, _ := matchProviderSeason(lookup, 1, providerEpisodes(1, 1, 2, 3, 4, 900), map[int]int{1: 900}); len(matches) != 0 {
		t.Fatalf("sparse numbering mapped: %#v", matches)
	}
}

func TestEpisodeMetadataLaterProviderSeasonContinuingNumbersMapsAbsolutely(t *testing.T) {
	lookup := &fakeEpisodeLookup{
		seasons: map[int]*tmdbSeasonCache{
			1: seasonWithNumbers(1, 1, 2, 3, 4),
			2: seasonWithNumbers(2, 1, 2, 3, 4),
		},
		summaryCache: &tmdbSeriesSummaryCache{Status: tmdbCacheFound, Seasons: []tmdbSeasonSummary{
			{SeasonNumber: 1, EpisodeCount: 4}, {SeasonNumber: 2, EpisodeCount: 4},
		}},
	}
	matches, failure := matchProviderSeason(lookup, 2, providerEpisodes(2, 5, 6, 7, 8), map[int]int{1: 4, 2: 8})
	if failure != nil || len(matches) != 4 || matches[0].TMDBSeason != 2 || matches[0].TMDBEpisode != 1 ||
		matches[3].TMDBEpisode != 4 || matches[0].Method != episodeMatchAbsolute {
		t.Fatalf("continuing season matches = %#v failure=%#v", matches, failure)
	}
}

func TestEpisodeMetadataYearSeasonUsesTheUniqueTMDBSeasonOfThatYear(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "yearly", name: "Yearly Show", tmdbID: "400",
		episodes: []episodeMetadataEpisodeSpec{
			{season: 2021, number: 1, name: "S2021E01"}, {season: 2021, number: 2, name: "S2021E02"},
		},
	})
	fake := newFakeTMDB(t)
	fake.series(400, tmdbSeasonSummary{SeasonNumber: 1, EpisodeCount: 2, AirDate: "2020-02-01"},
		tmdbSeasonSummary{SeasonNumber: 2, EpisodeCount: 2, AirDate: "2021-03-01"})
	fake.season(400, 2, "en-US", fakeTMDBEpisode{Number: 1, Overview: "y1"}, fakeTMDBEpisode{Number: 2, Overview: "y2"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	episodes, _ := store.EpisodesForSeries(t.Context(), series[0].ID)
	if _, err := pipeline.EnqueueSeries(t.Context(), series[0], episodes); err != nil {
		t.Fatal(err)
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	links := episodeLinks(t, store, series[0].ID)
	if len(links) != 2 || links["S2021E2"].TMDBSeason != 2 || links["S2021E2"].Method != episodeMatchYearSeason ||
		links["S2021E2"].Confidence != 0.85 {
		t.Fatalf("year-season links = %#v", links)
	}
	// Two TMDB seasons in the same year are ambiguous.
	lookup := &fakeEpisodeLookup{
		seasons: map[int]*tmdbSeasonCache{1: seasonWithNumbers(1, 1, 2), 2: seasonWithNumbers(2, 1, 2)},
		summaryCache: &tmdbSeriesSummaryCache{Status: tmdbCacheFound, Seasons: []tmdbSeasonSummary{
			{SeasonNumber: 1, EpisodeCount: 2, AirDate: "2021-01-01"}, {SeasonNumber: 2, EpisodeCount: 2, AirDate: "2021-09-01"},
		}},
	}
	if matches, _ := matchProviderSeason(lookup, 2021, providerEpisodes(2021, 1, 2), map[int]int{2021: 2}); len(matches) != 0 {
		t.Fatalf("ambiguous year matched: %#v", matches)
	}
}

func TestEpisodeMetadataSpecialsRequireExactAlignment(t *testing.T) {
	lookup := &fakeEpisodeLookup{seasons: map[int]*tmdbSeasonCache{0: seasonWithNumbers(0, 1, 2, 3)}}
	matches, failure := matchProviderSeason(lookup, 0, providerEpisodes(0, 1, 2), map[int]int{0: 2, 1: 3, 2: 3})
	if failure != nil || len(matches) != 2 || matches[0].Method != episodeMatchSpecial || matches[0].Confidence != 0.7 ||
		matches[0].TMDBSeason != 0 {
		t.Fatalf("special matches = %#v failure=%#v", matches, failure)
	}
	if matches, _ := matchProviderSeason(lookup, 0, providerEpisodes(0, 1, 2, 3, 4), map[int]int{0: 4, 1: 3, 2: 3}); len(matches) != 0 {
		t.Fatalf("misaligned specials matched: %#v", matches)
	}
}

func TestEpisodeMetadataTitleVetoRejectsDisagreeingSeasonsAndEpisodes(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t,
		episodeMetadataSeriesSpec{
			remoteID: "wrong-id", name: "Wrong Id", tmdbID: "500",
			episodes: []episodeMetadataEpisodeSpec{
				{season: 1, number: 1, name: "Wrong Id - S01E01 - The Beginning"},
				{season: 1, number: 2, name: "Wrong Id - S01E02 - Dark Water"},
				{season: 1, number: 3, name: "S01E03"},
			},
		},
		episodeMetadataSeriesSpec{
			remoteID: "one-off", name: "One Off", tmdbID: "501",
			episodes: []episodeMetadataEpisodeSpec{
				{season: 1, number: 1, name: "One Off - S01E01 - Morning Glory"},
				{season: 1, number: 2, name: "One Off - S01E02 - Evening Rain"},
				{season: 1, number: 3, name: "One Off - S01E03 - Totally Unrelated Words"},
				{season: 1, number: 4, name: "One Off - S01E04"},
			},
		},
	)
	fake := newFakeTMDB(t)
	fake.season(500, 1, "en-US",
		fakeTMDBEpisode{Number: 1, Name: "Completely Other", Overview: "x"},
		fakeTMDBEpisode{Number: 2, Name: "Nothing Alike", Overview: "y"},
		fakeTMDBEpisode{Number: 3, Name: "Episode 3", Overview: "z"})
	fake.season(501, 1, "en-US",
		fakeTMDBEpisode{Number: 1, Name: "Morning Glory", Overview: "m"},
		fakeTMDBEpisode{Number: 2, Name: "Evening Rain", Overview: "e"},
		fakeTMDBEpisode{Number: 3, Name: "Midnight Sun", Overview: "n"},
		fakeTMDBEpisode{Number: 4, Name: "Dawn", Overview: "d"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	for index := range series {
		episodes, _ := store.EpisodesForSeries(t.Context(), series[index].ID)
		if _, err := pipeline.EnqueueSeries(t.Context(), series[index], episodes); err != nil {
			t.Fatal(err)
		}
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	if links := episodeLinks(t, store, series[0].ID); len(links) != 0 {
		t.Fatalf("vetoed season kept links: %#v", links)
	}
	if attached := attachedEpisodes(t, store, series[0].ID, time.Now()); attached["S1E3"].Plot != "" ||
		attached["S1E3"].ExternalMetadata != nil {
		t.Fatalf("vetoed season attached TMDB data: %#v", attached["S1E3"])
	}
	links := episodeLinks(t, store, series[1].ID)
	if _, found := links["S1E3"]; found || len(links) != 3 {
		t.Fatalf("disagreeing episode kept or others dropped: %#v", links)
	}
	if links["S1E1"].Confidence != 1 || links["S1E2"].Confidence != 1 || links["S1E4"].Confidence != 0.95 {
		t.Fatalf("veto confidences = %#v", links)
	}
}

func TestEpisodeMetadataNoMatchCachesNotFoundAndAttachesNothing(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "missing", name: "Missing Show", tmdbID: "600",
		episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "S01E01"}, {season: 2, number: 1, name: "S02E01"},
		},
	})
	fake := newFakeTMDB(t)
	pipeline := newTestEpisodePipeline(t, store, fake)
	episodes, _ := store.EpisodesForSeries(t.Context(), series[0].ID)
	if _, err := pipeline.EnqueueSeries(t.Context(), series[0], episodes); err != nil {
		t.Fatal(err)
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	if links := episodeLinks(t, store, series[0].ID); len(links) != 0 {
		t.Fatalf("unmatched seasons linked: %#v", links)
	}
	before := len(fake.allCalls())
	if before != 2 {
		t.Fatalf("unmatched seasons made %d TMDB requests, want 2: %v", before, fake.allCalls())
	}
	cache, err := store.tmdbSeasonCache(t.Context(), 600, 1, "en-US")
	if err != nil || cache == nil || cache.Status != tmdbCacheNotFound ||
		cache.ExpiresAt.Sub(cache.FetchedAt) != episodeMetadataNegativeTTL {
		t.Fatalf("negative cache = %#v err=%v", cache, err)
	}
	// Running the season again inside the negative-cache window makes no call.
	job := mediaSegmentTestJob(t, store, EpisodeMetadataWorkflowJobType)
	if failure := pipeline.processSeason(t.Context(), decodeTestEpisodeInput(t, job)); failure != nil {
		t.Fatalf("rerun failure = %#v", failure)
	}
	if after := len(fake.allCalls()); after != before {
		t.Fatalf("negative cache refetched: before=%d after=%d", before, after)
	}
	// Low direct coverage on a multi-season provider never guesses.
	lookup := &fakeEpisodeLookup{seasons: map[int]*tmdbSeasonCache{1: seasonWithNumbers(1, 1, 2, 3, 4, 5)}}
	if matches, _ := matchProviderSeason(lookup, 1, providerEpisodes(1, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10), map[int]int{1: 10, 2: 1}); len(matches) != 0 {
		t.Fatalf("low coverage matched: %#v", matches)
	}
}

func TestEpisodeMetadataProviderEpisodeTitles(t *testing.T) {
	series := Media{Name: "EN - Breaking Bad (2008)"}
	series.Presentation = ParseProviderTitle(series.Name)
	for name, want := range map[string]string{
		"Breaking Bad - S01E01 - Pilot":          "pilot",
		"S01E02 - Cat's in the Bag...":           "cat s in the bag",
		"Breaking Bad S01E03":                    "",
		"Episode 4":                              "",
		"الحلقة 5":                               "",
		"مسلسل - الحلقة 6 - العودة":              "العوده",
		"EN - Breaking Bad (2008) - 1x07 - A No": "a no",
	} {
		if got := providerEpisodeRealTitle(name, series); got != want {
			t.Errorf("providerEpisodeRealTitle(%q) = %q, want %q", name, got, want)
		}
	}
	for name, generic := range map[string]bool{
		"Episode 3": true, "الحلقة 12": true, "Épisode 2": true, "Bölüm 4": true, "17": true, "": true,
		"Pilot": false, "البداية": false,
	} {
		if got := genericTMDBEpisodeName(name); got != generic {
			t.Errorf("genericTMDBEpisodeName(%q) = %t, want %t", name, got, generic)
		}
	}
	if languages := episodeMetadataLanguages(Media{Name: "AR - مسلسل الاختبار"}); len(languages) != 2 || languages[0] != "ar-SA" {
		t.Fatalf("Arabic languages = %v", languages)
	}
	if languages := episodeMetadataLanguages(Media{Name: "AR - The Crown"}); len(languages) != 1 || languages[0] != "en-US" {
		t.Fatalf("Latin-titled languages = %v", languages)
	}
}

// --- queue, dedup, hook, budget, and cache freshness -----------------------

func TestEpisodeMetadataEnqueueDeduplicatesAndSkipsSeriesWithoutTMDBID(t *testing.T) {
	store, series, episodes := newEpisodeMetadataCatalog(t,
		episodeMetadataSeriesSpec{remoteID: "with-id", name: "With Id", tmdbID: "700", episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "a"}, {season: 2, number: 1, name: "b"},
		}},
		episodeMetadataSeriesSpec{remoteID: "without-id", name: "Without Id", episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "c"},
		}},
	)
	pipeline := newTestEpisodePipeline(t, store, newFakeTMDB(t))
	if inserted, err := pipeline.EnqueueSeries(t.Context(), series[0], episodes[0]); err != nil || inserted != 2 {
		t.Fatalf("first enqueue = %d %v", inserted, err)
	}
	if inserted, err := pipeline.EnqueueSeries(t.Context(), series[0], episodes[0]); err != nil || inserted != 0 {
		t.Fatalf("duplicate enqueue = %d %v", inserted, err)
	}
	if inserted, err := pipeline.EnqueueSeries(t.Context(), series[1], episodes[1]); err != nil || inserted != 0 {
		t.Fatalf("series without TMDB id enqueued = %d %v", inserted, err)
	}
	// The nightly warmer passes a projection without catalog metadata.
	projection := Media{ID: series[0].ID, ProviderID: series[0].ProviderID, Type: ContentSeries, Name: series[0].Name}
	if _, err := store.db.Exec(`UPDATE workflow_jobs SET state='SUCCEEDED'`); err != nil {
		t.Fatal(err)
	}
	pipeline.now = func() time.Time { return time.Now().Add(episodeMetadataRefreshBucket) }
	if inserted, err := pipeline.EnqueueSeries(t.Context(), projection, episodes[0]); err != nil || inserted != 2 {
		t.Fatalf("projection enqueue = %d %v", inserted, err)
	}
	job := mediaSegmentTestJob(t, store, EpisodeMetadataWorkflowJobType)
	if job.Source != tmdbMetadataSourceName || job.MaxAttempts != episodeMetadataMaxAttempts ||
		!strings.HasPrefix(job.DedupKey, "tmdb-episodes:series:"+series[0].ID+":season:") ||
		strings.Contains(string(job.InputJSON), "stream") {
		t.Fatalf("job = %#v input=%s", job, job.InputJSON)
	}
}

func TestEpisodeMetadataEpisodeFetchHookEnqueuesSeasonJobs(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "hooked", name: "Hooked", tmdbID: "800",
		episodes: []episodeMetadataEpisodeSpec{{season: 1, number: 1, name: "old"}},
	})
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, `{"episodes":{"1":[{"id":"h1","episode_num":1,"title":"One","container_extension":"mp4"}],`+
			`"2":[{"id":"h2","episode_num":1,"title":"Two","container_extension":"mp4"}]}}`)
	}))
	defer upstream.Close()
	cfg := Config{ReadToken: "read-token", UpstreamBaseURL: upstream.URL}
	cfg.MetadataEnrichment.TMDB = testEpisodeMetadataConfig()
	service := NewService(cfg, store)
	defer service.Close()
	service.episodeMetadata = newTestEpisodePipeline(t, store, newFakeTMDB(t))

	countJobs := func() int {
		var count int
		if err := store.db.QueryRow(`SELECT COUNT(*) FROM workflow_jobs WHERE job_type=?`,
			EpisodeMetadataWorkflowJobType).Scan(&count); err != nil {
			t.Fatal(err)
		}
		return count
	}
	recorder := httptest.NewRecorder()
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+series[0].ID+"/episodes?refresh=true", ""))
	if recorder.Code != http.StatusOK || countJobs() != 2 {
		t.Fatalf("refresh status=%d jobs=%d body=%s", recorder.Code, countJobs(), recorder.Body.String())
	}
	// Cached reads never enqueue work.
	recorder = httptest.NewRecorder()
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+series[0].ID+"/episodes", ""))
	if recorder.Code != http.StatusOK || recorder.Header().Get("X-OpenIPTV-Episode-Cache") != "hit" || countJobs() != 2 {
		t.Fatalf("cached read status=%d header=%q jobs=%d", recorder.Code, recorder.Header().Get("X-OpenIPTV-Episode-Cache"), countJobs())
	}
}

func TestEpisodeMetadataOffersOfOneShowShareOneTMDBRequest(t *testing.T) {
	store, series, episodes := newEpisodeMetadataCatalog(t,
		episodeMetadataSeriesSpec{remoteID: "offer-hd", name: "Shared Show", tmdbID: "900",
			episodes: []episodeMetadataEpisodeSpec{{season: 1, number: 1, name: "x"}}},
		episodeMetadataSeriesSpec{remoteID: "offer-4k", name: "Shared Show 4K", tmdbID: "900",
			episodes: []episodeMetadataEpisodeSpec{{season: 1, number: 1, name: "y"}}},
	)
	fake := newFakeTMDB(t)
	fake.season(900, 1, "en-US", fakeTMDBEpisode{Number: 1, Name: "Shared", Overview: "shared overview"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	for index := range series {
		if _, err := pipeline.EnqueueSeries(t.Context(), series[index], episodes[index]); err != nil {
			t.Fatal(err)
		}
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	if calls := fake.count("/tv/900/season/1?en-US"); calls != 1 {
		t.Fatalf("shared season requests = %d, want 1", calls)
	}
	for index := range series {
		if attached := attachedEpisodes(t, store, series[index].ID, time.Now()); attached["S1E1"].Plot != "shared overview" {
			t.Fatalf("offer %d plot = %q", index, attached["S1E1"].Plot)
		}
	}
}

func TestEpisodeMetadataRateLimitsBackoffAndCredentialPause(t *testing.T) {
	store, series, episodes := newEpisodeMetadataCatalog(t,
		episodeMetadataSeriesSpec{remoteID: "limited", name: "Limited", tmdbID: "1000",
			episodes: []episodeMetadataEpisodeSpec{{season: 1, number: 1, name: "x"}}},
		episodeMetadataSeriesSpec{remoteID: "other", name: "Other", tmdbID: "1001",
			episodes: []episodeMetadataEpisodeSpec{{season: 1, number: 1, name: "y"}}},
	)
	fake := newFakeTMDB(t)
	fake.season(1000, 1, "en-US", fakeTMDBEpisode{Number: 1, Overview: "ok"})
	fake.season(1001, 1, "en-US", fakeTMDBEpisode{Number: 1, Overview: "ok"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	if _, err := pipeline.EnqueueSeries(t.Context(), series[0], episodes[0]); err != nil {
		t.Fatal(err)
	}

	key := "/tv/1000/season/1?en-US"
	fake.setStatus(key, http.StatusTooManyRequests, "7")
	outcomes := drainEpisodeMetadataJobs(t, store, pipeline)
	if len(outcomes) != 1 || outcomes[0].failure == nil || outcomes[0].failure.Category != "SOURCE_RATE_LIMITED" ||
		outcomes[0].failure.RetryAfter != 7*time.Second || outcomes[0].failure.Deferred {
		t.Fatalf("429 outcome = %#v", outcomes)
	}
	job, err := workflowJobByID(t.Context(), store.db, outcomes[0].job.ID)
	if err != nil || job.State != WorkflowJobRetryWait || job.AttemptCount != 1 ||
		job.RunAfter.Before(time.Now().Add(5*time.Second)) {
		t.Fatalf("429 job = %#v err=%v", job, err)
	}
	statuses, err := store.MetadataSourceStatuses(t.Context(), time.Now())
	if err != nil || len(statuses) != 1 || statuses[0].UpstreamRateLimits != 1 {
		t.Fatalf("source statuses = %#v err=%v", statuses, err)
	}

	fake.setStatus(key, http.StatusServiceUnavailable, "")
	failure := pipeline.processSeason(t.Context(), decodeTestEpisodeInput(t, job))
	if failure == nil || failure.Category != "SOURCE_UNAVAILABLE" || failure.Deferred || failure.Permanent {
		t.Fatalf("503 failure = %#v", failure)
	}
	if delay := workflowBackoff(2, func(time.Duration) time.Duration { return 0 }); delay != 10*time.Second {
		t.Fatalf("queue backoff after a 5xx = %s", delay)
	}

	fake.setStatus(key, http.StatusUnauthorized, "")
	failure = pipeline.processSeason(t.Context(), decodeTestEpisodeInput(t, job))
	if failure == nil || failure.Category != "SOURCE_REJECTED" || failure.RetryAfter != episodeMetadataCredentialPause {
		t.Fatalf("401 failure = %#v", failure)
	}
	callsBefore := len(fake.allCalls())
	if _, err := pipeline.EnqueueSeries(t.Context(), series[1], episodes[1]); err != nil {
		t.Fatal(err)
	}
	otherJob := mediaSegmentTestJob(t, store, EpisodeMetadataWorkflowJobType)
	failure = pipeline.processSeason(t.Context(), decodeTestEpisodeInput(t, otherJob))
	if failure == nil || failure.Category != "SOURCE_SUSPENDED" || !failure.Deferred ||
		len(fake.allCalls()) != callsBefore {
		t.Fatalf("paused failure = %#v calls=%d->%d", failure, callsBefore, len(fake.allCalls()))
	}
	if err := store.ApplyEpisodeMetadataBackfillAction(t.Context(), EpisodeBackfillActionStart, time.Now()); err != nil {
		t.Fatal(err)
	}
	if stepped, err := pipeline.BackfillStep(t.Context()); err != nil || stepped != 0 {
		t.Fatalf("backfill ran while paused: %d %v", stepped, err)
	}
	if state, _ := store.episodeMetadataBackfillState(t.Context()); state.SeriesScanned != 0 {
		t.Fatalf("backfill scanned while paused: %#v", state)
	}
	pipeline.now = func() time.Time { return time.Now().Add(episodeMetadataCredentialPause + time.Minute) }
	fake.clearStatus(key)
	if failure := pipeline.processSeason(t.Context(), decodeTestEpisodeInput(t, otherJob)); failure != nil {
		t.Fatalf("after pause failure = %#v", failure)
	}
}

func TestEpisodeMetadataBudgetDenialDefersWithoutConsumingAttempts(t *testing.T) {
	store, series, episodes := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "budget", name: "Budget", tmdbID: "1100",
		episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "a"}, {season: 2, number: 1, name: "b"}, {season: 3, number: 1, name: "c"},
		},
	})
	fake := newFakeTMDB(t)
	for season := 1; season <= 3; season++ {
		fake.season(1100, season, "en-US", fakeTMDBEpisode{Number: 1, Overview: "ok"})
	}
	pipeline := newTestEpisodePipeline(t, store, fake, func(cfg *TMDBMetadataConfig) { cfg.RequestsPerMinute = 2 })
	// Hold the budget clock mid-minute so the window cannot roll over mid-test.
	fixed := time.Now().UTC().Truncate(time.Minute).Add(30 * time.Second)
	pipeline.now = func() time.Time { return fixed }
	if _, err := pipeline.EnqueueSeries(t.Context(), series[0], episodes[0]); err != nil {
		t.Fatal(err)
	}
	outcomes := drainEpisodeMetadataJobs(t, store, pipeline)
	var deferred *episodeJobOutcome
	for index := range outcomes {
		if outcomes[index].failure != nil {
			deferred = &outcomes[index]
		}
	}
	if len(outcomes) != 3 || deferred == nil || deferred.failure.Category != "SOURCE_BUDGET" ||
		!deferred.failure.Deferred || len(fake.allCalls()) != 2 {
		t.Fatalf("budget outcomes = %#v calls=%v", outcomes, fake.allCalls())
	}
	job, err := workflowJobByID(t.Context(), store.db, deferred.job.ID)
	if err != nil || job.State != WorkflowJobRetryWait || job.AttemptCount != 0 || job.LastErrorCategory != "SOURCE_BUDGET" {
		t.Fatalf("deferred job = %#v err=%v", job, err)
	}
}

func TestEpisodeMetadataCacheFreshnessAndExpiry(t *testing.T) {
	recent := time.Now().UTC().Add(-10 * 24 * time.Hour).Format("2006-01-02")
	store, series, episodes := newEpisodeMetadataCatalog(t,
		episodeMetadataSeriesSpec{remoteID: "old", name: "Old Show", tmdbID: "1200", episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "x"}, {season: 1, number: 2, name: "y"},
		}},
		episodeMetadataSeriesSpec{remoteID: "airing", name: "Airing Show", tmdbID: "1201", episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "z"},
		}},
	)
	fake := newFakeTMDB(t)
	fake.season(1200, 1, "en-US", fakeTMDBEpisode{Number: 1, Overview: "one", AirDate: "2010-01-01"},
		fakeTMDBEpisode{Number: 2, Overview: "two", AirDate: "2010-01-08"})
	fake.season(1201, 1, "en-US", fakeTMDBEpisode{Number: 1, Overview: "new", AirDate: recent})
	pipeline := newTestEpisodePipeline(t, store, fake)
	for index := range series {
		if _, err := pipeline.EnqueueSeries(t.Context(), series[index], episodes[index]); err != nil {
			t.Fatal(err)
		}
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	old, _ := store.tmdbSeasonCache(t.Context(), 1200, 1, "en-US")
	airing, _ := store.tmdbSeasonCache(t.Context(), 1201, 1, "en-US")
	if old == nil || old.ExpiresAt.Sub(old.FetchedAt) != 180*24*time.Hour {
		t.Fatalf("successful cache lifetime = %#v", old)
	}
	if airing == nil || airing.ExpiresAt.Sub(airing.FetchedAt) != episodeMetadataRecentSeasonTTL {
		t.Fatalf("recent season lifetime = %#v", airing)
	}
	// Expired facts are never shown, even before the next refresh.
	if attached := attachedEpisodes(t, store, series[0].ID, time.Now().Add(181*24*time.Hour)); attached["S1E1"].Plot != "" {
		t.Fatalf("expired TMDB plot attached: %q", attached["S1E1"].Plot)
	}
	attempt := &episodeMetadataAttempt{pipeline: pipeline, ctx: t.Context(), tmdbID: 1200}
	// Fresh cache: no request even when the provider lists an episode TMDB lacks,
	// until the cached copy is a day old.
	if _, failure := attempt.season(1, "en-US", []int{1, 2, 3}); failure != nil || fake.count("/tv/1200/season/1?en-US") != 1 {
		t.Fatalf("fresh cache refetched: failure=%#v calls=%d", failure, fake.count("/tv/1200/season/1?en-US"))
	}
	pipeline.now = func() time.Time { return time.Now().Add(25 * time.Hour) }
	if _, failure := attempt.season(1, "en-US", []int{1, 2, 3}); failure != nil || fake.count("/tv/1200/season/1?en-US") != 2 {
		t.Fatalf("missing provider episode did not refetch after a day: %#v calls=%d", failure, fake.count("/tv/1200/season/1?en-US"))
	}
	pipeline.now = func() time.Time { return time.Now().Add(182 * 24 * time.Hour) }
	if _, failure := attempt.season(1, "en-US", nil); failure != nil || fake.count("/tv/1200/season/1?en-US") != 3 {
		t.Fatalf("expired season was not refetched: %#v", failure)
	}
}

// --- API, config, backfill, and schema --------------------------------------

func TestEpisodeMetadataAPIReturnsResolvedFieldsAndOptionalExtras(t *testing.T) {
	store, series, episodes := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "api", name: "Api Show", tmdbID: "1300",
		episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "S01E01"},
			{season: 1, number: 2, name: "S01E02", plot: "Provider words"},
			{season: 2, number: 1, name: "S02E01"},
		},
	})
	fake := newFakeTMDB(t)
	fake.season(1300, 1, "en-US", fakeTMDBEpisode{Number: 1, Name: "Opening", Overview: "From TMDB", Still: "/api.jpg", AirDate: "2019-05-01"},
		fakeTMDBEpisode{Number: 2, Name: "Second", Overview: "Unused"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	if _, err := pipeline.EnqueueSeries(t.Context(), series[0], episodes[0]); err != nil {
		t.Fatal(err)
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))

	serve := func(cfg Config, target string) map[string]any {
		t.Helper()
		cfg.ReadToken = "read-token"
		service := NewService(cfg, store)
		defer service.Close()
		recorder := httptest.NewRecorder()
		service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, target, ""))
		if recorder.Code != http.StatusOK {
			t.Fatalf("GET %s = %d %s", target, recorder.Code, recorder.Body.String())
		}
		var payload map[string]any
		if err := json.Unmarshal(recorder.Body.Bytes(), &payload); err != nil {
			t.Fatal(err)
		}
		return payload
	}
	enabled := Config{}
	enabled.MetadataEnrichment.TMDB = testEpisodeMetadataConfig()
	list := serve(enabled, "/v1/media/"+series[0].ID+"/episodes")
	items := list["items"].([]any)
	byNumber := map[string]map[string]any{}
	for _, raw := range items {
		item := raw.(map[string]any)
		byNumber[fmt.Sprintf("S%vE%v", item["season_number"], item["episode_number"])] = item
	}
	first := byNumber["S1E1"]
	for _, field := range []string{"id", "provider_id", "series_id", "series_remote_id", "season_number", "episode_number", "name", "stream_url"} {
		if _, found := first[field]; !found {
			t.Fatalf("required legacy field %s missing: %#v", field, first)
		}
	}
	if first["name"] != "S01E01" || first["plot"] != "From TMDB" || first["image_url"] != "https://image.tmdb.org/t/p/w300/api.jpg" ||
		first["external_title"] != "Opening" || first["air_date"] != "2019-05-01" {
		t.Fatalf("resolved episode = %#v", first)
	}
	external := first["external_metadata"].(map[string]any)
	if external["source"] != "tmdb" || external["language"] != "en-US" || external["attribution"] != tmdbMetadataAttribution {
		t.Fatalf("external metadata = %#v", external)
	}
	if byNumber["S1E2"]["plot"] != "Provider words" {
		t.Fatalf("provider plot replaced: %#v", byNumber["S1E2"])
	}
	unmatched := byNumber["S2E1"]
	for _, field := range []string{"plot", "image_url", "external_title", "air_date", "external_metadata"} {
		if _, found := unmatched[field]; found {
			t.Fatalf("unmatched episode has optional %s: %#v", field, unmatched)
		}
	}
	single := serve(enabled, "/v1/media/"+series[0].ID+"/episodes/"+episodes[0][0].ID)
	if single["plot"] != "From TMDB" || single["external_title"] != "Opening" {
		t.Fatalf("single episode = %#v", single)
	}
	// Disabled: the existing response shape is unchanged even with cached links.
	disabled := serve(Config{}, "/v1/media/"+series[0].ID+"/episodes")
	for _, raw := range disabled["items"].([]any) {
		item := raw.(map[string]any)
		if _, found := item["external_metadata"]; found || (item["episode_number"] == float64(1) && item["season_number"] == float64(1) && item["plot"] != nil) {
			t.Fatalf("disabled response changed: %#v", item)
		}
	}
	// Old clients decode the response into the previous shape without error.
	var legacy struct {
		Items []struct {
			ID       string `json:"id"`
			Plot     string `json:"plot"`
			ImageURL string `json:"image_url"`
		} `json:"items"`
	}
	encoded, _ := json.Marshal(list)
	if err := json.Unmarshal(encoded, &legacy); err != nil || len(legacy.Items) != 3 {
		t.Fatalf("legacy decode = %#v err=%v", legacy, err)
	}
}

func TestEpisodeMetadataConfigSplitKeepsDiscoveryOffAndDefaultsOff(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	if service := NewService(Config{}, store); service.EpisodeMetadataPipeline() != nil || service.MetadataEnrichmentWorkflow() != nil {
		t.Fatal("default configuration enabled TMDB work")
	}
	var defaults TMDBMetadataConfig
	if defaults.EpisodesEnabled() || defaults.DiscoveryEnabled() {
		t.Fatal("zero TMDB configuration is enabled")
	}
	episodesOnly := Config{
		ListenAddr: ":8088", DatabaseURL: "postgres:///iptv?host=/var/run/postgresql",
		ArchiveDatabaseURL: "postgres:///iptv_archive?host=/var/run/postgresql",
	}
	episodesOnly.MetadataEnrichment.TMDB = testEpisodeMetadataConfig()
	episodesOnly.MetadataEnrichment.TMDB.ReadToken = ""
	episodesOnly.MediaSegments.SkipDB = SkipDBConfig{Enabled: true, TMDBReadToken: "skipdb-token"}
	episodesOnly.MediaSegments.PrivateUseOnly = true
	episodesOnly.MetadataEnrichment.TMDB = resolveTMDBReadToken(episodesOnly.MetadataEnrichment.TMDB, episodesOnly.MediaSegments.SkipDB)
	if err := episodesOnly.Validate(); err != nil {
		t.Fatalf("episodes-only configuration rejected: %v", err)
	}
	if tmdb := episodesOnly.MetadataEnrichment.TMDB; tmdb.ReadToken != "skipdb-token" ||
		tmdb.ReadTokenSource != tmdbReadTokenSourceSkipDB || !tmdb.EpisodesEnabled() || tmdb.DiscoveryEnabled() {
		t.Fatalf("episodes-only token resolution = %#v", tmdb)
	}
	service := NewService(episodesOnly, store)
	defer service.Close()
	if service.EpisodeMetadataPipeline() == nil || service.MetadataEnrichmentWorkflow() != nil ||
		service.RecommendationPipeline() == nil || service.RecommendationPipeline().metadataEnrichment != nil {
		t.Fatalf("episodes-only service: episodes=%v discovery=%v", service.EpisodeMetadataPipeline() != nil, service.MetadataEnrichmentWorkflow() != nil)
	}
	// Discovery never borrows the SkipDB token.
	discovery := episodesOnly
	discovery.MetadataEnrichment.TMDB.Discovery = true
	discovery.MetadataEnrichment.TMDB.ReadToken = ""
	discovery.MetadataEnrichment.TMDB.ReadTokenSource = ""
	discovery.MetadataEnrichment.TMDB = resolveTMDBReadToken(discovery.MetadataEnrichment.TMDB, discovery.MediaSegments.SkipDB)
	if err := discovery.Validate(); err == nil || !strings.Contains(err.Error(), "read_token") {
		t.Fatalf("discovery without its own token = %v", err)
	}
	// Account runtimes never inherit the operator's episode integration.
	if !strings.Contains(readRepositoryFile(t, "tenant_runtime.go"), "cfg.MetadataEnrichment.TMDB.Episodes = false") ||
		!strings.Contains(readRepositoryFile(t, "managed_catalog.go"), "cfg.MetadataEnrichment.TMDB.Episodes = false") {
		t.Fatal("managed account runtimes may inherit TMDB episode metadata")
	}
}

func TestEpisodeMetadataBackfillIsOrderedBoundedAndResumable(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t,
		episodeMetadataSeriesSpec{remoteID: "a-rest", name: "Rest Show", tmdbID: "1401", episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "r"}}},
		episodeMetadataSeriesSpec{remoteID: "b-recent", name: "Recent Show", tmdbID: "1402", episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "n"}}},
		episodeMetadataSeriesSpec{remoteID: "c-watched", name: "Watched Show", tmdbID: "1403", episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "w"}, {season: 2, number: 1, name: "w2"}}},
		episodeMetadataSeriesSpec{remoteID: "d-no-id", name: "No Id"},
	)
	old := time.Now().Add(-90 * 24 * time.Hour).UnixMilli()
	if _, err := store.db.Exec(`UPDATE episode_cache SET fetched_at=? WHERE series_id IN (?, ?)`, old, series[0].ID, series[2].ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`UPDATE media SET added_at=? WHERE id IN (?, ?)`, old, series[0].ID, series[2].ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`
		INSERT INTO playback_progress(media_id, media_type, parent_series_id, played_at, event_id, updated_at)
		VALUES(?, 'EPISODE', ?, ?, 'event-1', ?)`, "watched-episode", series[2].ID, time.Now().UnixMilli(), time.Now().UnixMilli()); err != nil {
		t.Fatal(err)
	}
	fake := newFakeTMDB(t)
	pipeline := newTestEpisodePipeline(t, store, fake)
	pipeline.backfillQueueDepth = 1

	if added, err := pipeline.BackfillStep(t.Context()); err != nil || added != 0 {
		t.Fatalf("backfill ran before start: %d %v", added, err)
	}
	if err := store.ApplyEpisodeMetadataBackfillAction(t.Context(), EpisodeBackfillActionStart, time.Now()); err != nil {
		t.Fatal(err)
	}
	var order []string
	for step := 0; step < 10; step++ {
		// A new pipeline per step proves the cursor is persisted, not in memory.
		resumed := newTestEpisodePipeline(t, store, fake)
		resumed.backfillQueueDepth = 1
		added, err := resumed.BackfillStep(t.Context())
		if err != nil {
			t.Fatal(err)
		}
		if outstanding, _ := store.outstandingEpisodeMetadataJobs(t.Context()); added > 0 && outstanding > 2 {
			t.Fatalf("backfill exceeded its queue bound: outstanding=%d", outstanding)
		}
		rows, err := store.db.Query(`SELECT dedup_key FROM workflow_jobs WHERE job_type=? AND state='PENDING' ORDER BY id`,
			EpisodeMetadataWorkflowJobType)
		if err != nil {
			t.Fatal(err)
		}
		for rows.Next() {
			var key string
			if err := rows.Scan(&key); err != nil {
				t.Fatal(err)
			}
			order = append(order, key)
		}
		_ = rows.Close()
		if _, err := store.db.Exec(`UPDATE workflow_jobs SET state='SUCCEEDED' WHERE job_type=?`, EpisodeMetadataWorkflowJobType); err != nil {
			t.Fatal(err)
		}
	}
	want := []string{
		"tmdb-episodes:series:" + series[2].ID + ":season:1", "tmdb-episodes:series:" + series[2].ID + ":season:2",
		"tmdb-episodes:series:" + series[1].ID + ":season:1",
		"tmdb-episodes:series:" + series[0].ID + ":season:1",
	}
	if strings.Join(order, ",") != strings.Join(want, ",") {
		t.Fatalf("backfill order = %v, want %v", order, want)
	}
	status, err := store.EpisodeMetadataBackfillStatus(t.Context(), true, time.Now())
	if err != nil || status.Running || status.Phase != episodeBackfillPhaseDone || status.CompletedAt == nil ||
		status.SeasonsEnqueued != 4 || status.Counts["jobs_succeeded"] != 4 {
		t.Fatalf("backfill status = %#v err=%v", status, err)
	}
	if len(fake.allCalls()) != 0 {
		t.Fatalf("backfill itself called TMDB: %v", fake.allCalls())
	}
	if err := store.ApplyEpisodeMetadataBackfillAction(t.Context(), EpisodeBackfillActionRestart, time.Now()); err != nil {
		t.Fatal(err)
	}
	if err := store.ApplyEpisodeMetadataBackfillAction(t.Context(), EpisodeBackfillActionPause, time.Now()); err != nil {
		t.Fatal(err)
	}
	if status, _ := store.EpisodeMetadataBackfillStatus(t.Context(), true, time.Now()); status.Running || status.Phase != episodeBackfillPhaseWatched {
		t.Fatalf("restart/pause status = %#v", status)
	}
	if err := store.ApplyEpisodeMetadataBackfillAction(t.Context(), "explode", time.Now()); err == nil {
		t.Fatal("unknown backfill action accepted")
	}
}

func TestEpisodeMetadataAdminBackfillEndpoint(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(Config{AdminToken: "admin-token"}, store)
	defer service.Close()
	request := func(method, target string) *httptest.ResponseRecorder {
		recorder := httptest.NewRecorder()
		r := httptest.NewRequest(method, target, nil)
		r.Header.Set("Authorization", "Bearer admin-token")
		service.Routes().ServeHTTP(recorder, r)
		return recorder
	}
	if response := request(http.MethodPost, "/admin/episode-metadata/backfill?action=start"); response.Code != http.StatusOK ||
		!strings.Contains(response.Body.String(), `"running":true`) || !strings.Contains(response.Body.String(), `"enabled":false`) {
		t.Fatalf("start = %d %s", response.Code, response.Body.String())
	}
	if response := request(http.MethodPost, "/admin/episode-metadata/backfill?action=bogus"); response.Code != http.StatusBadRequest {
		t.Fatalf("bogus action = %d", response.Code)
	}
	if response := request(http.MethodGet, "/admin/episode-metadata/backfill"); response.Code != http.StatusOK ||
		!strings.Contains(response.Body.String(), `"phase":"WATCHED"`) {
		t.Fatalf("status = %d %s", response.Code, response.Body.String())
	}
	unauthorized := httptest.NewRecorder()
	service.Routes().ServeHTTP(unauthorized, httptest.NewRequest(http.MethodGet, "/admin/episode-metadata/backfill", nil))
	if unauthorized.Code != http.StatusUnauthorized {
		t.Fatalf("unauthenticated status = %d", unauthorized.Code)
	}
}

func TestEpisodeMetadataLinksCascadeWithProviderEpisodes(t *testing.T) {
	store, series, episodes := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "cascade", name: "Cascade", tmdbID: "1500",
		episodes: []episodeMetadataEpisodeSpec{{season: 1, number: 1, name: "x"}},
	})
	fake := newFakeTMDB(t)
	fake.season(1500, 1, "en-US", fakeTMDBEpisode{Number: 1, Overview: "c"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	if _, err := pipeline.EnqueueSeries(t.Context(), series[0], episodes[0]); err != nil {
		t.Fatal(err)
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	if len(episodeLinks(t, store, series[0].ID)) != 1 {
		t.Fatal("link was not stored")
	}
	// A provider renumbering is ignored on read until the season is matched again.
	if _, err := store.db.Exec(`UPDATE episodes SET episode_number=7 WHERE id=?`, episodes[0][0].ID); err != nil {
		t.Fatal(err)
	}
	if attached := attachedEpisodes(t, store, series[0].ID, time.Now()); attached["S1E7"].Plot != "" {
		t.Fatalf("renumbered episode kept stale text: %#v", attached["S1E7"])
	}
	if _, err := store.db.Exec(`DELETE FROM episodes WHERE id=?`, episodes[0][0].ID); err != nil {
		t.Fatal(err)
	}
	if len(episodeLinks(t, store, series[0].ID)) != 0 {
		t.Fatal("link survived its provider episode")
	}
}

func TestOpenAPIDocumentsOptionalEpisodeMetadata(t *testing.T) {
	var document struct {
		Paths      map[string]map[string]any `yaml:"paths"`
		Components struct {
			Schemas map[string]struct {
				Required   []string       `yaml:"required"`
				Properties map[string]any `yaml:"properties"`
			} `yaml:"schemas"`
		} `yaml:"components"`
	}
	if err := yaml.Unmarshal(openAPISpec, &document); err != nil {
		t.Fatalf("OpenAPI YAML is invalid: %v", err)
	}
	episode := document.Components.Schemas["Episode"]
	for _, field := range []string{"plot", "image_url", "external_title", "air_date", "external_metadata"} {
		if _, found := episode.Properties[field]; !found {
			t.Errorf("Episode schema is missing %s", field)
		}
	}
	for _, field := range episode.Required {
		if field == "external_title" || field == "air_date" || field == "external_metadata" {
			t.Errorf("optional episode field %s is required", field)
		}
	}
	for _, schema := range []string{"EpisodeExternalMetadata", "EpisodeExternalField", "EpisodeExternalMatch", "EpisodeMetadataBackfillStatus"} {
		if _, found := document.Components.Schemas[schema]; !found {
			t.Errorf("OpenAPI is missing schema %s", schema)
		}
	}
	path := document.Paths["/admin/episode-metadata/backfill"]
	if path["get"] == nil || path["post"] == nil {
		t.Fatal("OpenAPI is missing the episode metadata backfill operations")
	}
}

// --- small helpers ---------------------------------------------------------

type fakeEpisodeLookup struct {
	seasons      map[int]*tmdbSeasonCache
	summaryCache *tmdbSeriesSummaryCache
}

func (lookup *fakeEpisodeLookup) season(number int, _ string, _ []int) (*tmdbSeasonCache, *WorkflowFailure) {
	if season := lookup.seasons[number]; season != nil {
		return season, nil
	}
	return &tmdbSeasonCache{SeasonNumber: number, Status: tmdbCacheNotFound}, nil
}

func (lookup *fakeEpisodeLookup) summary() (*tmdbSeriesSummaryCache, *WorkflowFailure) {
	if lookup.summaryCache == nil {
		return &tmdbSeriesSummaryCache{Status: tmdbCacheNotFound}, nil
	}
	return lookup.summaryCache, nil
}

func seasonWithNumbers(season int, numbers ...int) *tmdbSeasonCache {
	cache := &tmdbSeasonCache{SeasonNumber: season, Status: tmdbCacheFound}
	for _, number := range numbers {
		cache.Episodes = append(cache.Episodes, tmdbEpisodeCache{EpisodeNumber: number})
	}
	return cache
}

func providerEpisodes(season int, numbers ...int) []Episode {
	episodes := make([]Episode, 0, len(numbers))
	for _, number := range numbers {
		episodes = append(episodes, Episode{
			ID: fmt.Sprintf("p-%d-%d", season, number), SeasonNumber: season, EpisodeNumber: number,
		})
	}
	return episodes
}

func decodeTestEpisodeInput(t *testing.T, job WorkflowJob) episodeMetadataSeasonInput {
	t.Helper()
	input, err := decodeEpisodeMetadataSeasonInput(job.InputJSON)
	if err != nil {
		t.Fatal(err)
	}
	return input
}

func readRepositoryFile(t *testing.T, name string) string {
	t.Helper()
	data, err := os.ReadFile(name)
	if err != nil {
		t.Fatal(err)
	}
	return string(data)
}

// assertPostgresEpisodeMetadata runs the season job, read path, deferral, and
// backfill queries against PostgreSQL (TestPostgresStoreIntegration only).
func assertPostgresEpisodeMetadata(t *testing.T, store *Store) {
	t.Helper()
	const seriesID = "integration:series:episode-metadata"
	now := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	if _, err := store.db.ExecContext(t.Context(), `
		INSERT INTO media(
			id, provider_id, remote_id, type, name, stream_url, metadata_json,
			generation, created_at, updated_at, last_seen_at
		) VALUES(?, ?, 'episode-metadata', 'SERIES', 'مسلسل التكامل', '', '{"tmdb_id":"4242"}', 1, ?, ?, ?)
	`, seriesID, defaultProviderID, now.UnixMilli(), now.UnixMilli(), now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	series := Media{ID: seriesID, ProviderID: defaultProviderID, RemoteID: "episode-metadata", Type: ContentSeries}
	episodes := []Episode{
		{ID: "integration:episode:metadata-1", ProviderID: defaultProviderID, SeriesRemoteID: series.RemoteID,
			SeasonNumber: 1, EpisodeNumber: 1, Name: "الحلقة 1", StreamURL: "https://stream.invalid/metadata-1"},
		{ID: "integration:episode:metadata-2", ProviderID: defaultProviderID, SeriesRemoteID: series.RemoteID,
			SeasonNumber: 1, EpisodeNumber: 2, Name: "الحلقة 2", StreamURL: "https://stream.invalid/metadata-2",
			Plot: "نص المزود"},
	}
	if err := store.CacheEpisodes(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	scope, err := store.EnsureAccountScope(t.Context(), "postgres-episode-metadata")
	if err != nil {
		t.Fatal(err)
	}
	if _, applied, err := store.AccountPutProgress(t.Context(), scope, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 60_000, DurationMS: 2_400_000, PlayedAt: now, EventID: "postgres-episode-metadata-progress",
	}); err != nil || !applied {
		t.Fatalf("episode metadata progress applied=%t err=%v", applied, err)
	}
	fake := newFakeTMDB(t)
	fake.season(4242, 1, "ar-SA", fakeTMDBEpisode{Number: 1, Name: "البداية", Overview: "نبذة"},
		fakeTMDBEpisode{Number: 2, Name: "الحلقة 2", Overview: ""})
	fake.season(4242, 1, "en-US", fakeTMDBEpisode{Number: 1, Name: "Start", Overview: "One", Still: "/pg1.jpg"},
		fakeTMDBEpisode{Number: 2, Name: "Second", Overview: "Two", Still: "/pg2.jpg", Runtime: 41})
	pipeline := newTestEpisodePipeline(t, store, fake)
	loaded := mustMediaByID(t, store, seriesID)
	cached, err := store.EpisodesForSeries(t.Context(), seriesID)
	if err != nil {
		t.Fatal(err)
	}
	if inserted, err := pipeline.EnqueueSeries(t.Context(), loaded, cached); err != nil || inserted != 1 {
		t.Fatalf("PostgreSQL episode metadata enqueue = %d %v", inserted, err)
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	attached := attachedEpisodes(t, store, seriesID, time.Now())
	if attached["S1E1"].Plot != "نبذة" || attached["S1E1"].ExternalTitle != "البداية" ||
		attached["S1E2"].Plot != "نص المزود" || attached["S1E2"].ExternalTitle != "Second" ||
		attached["S1E2"].DurationMS == nil || *attached["S1E2"].DurationMS != 41*60_000 ||
		attached["S1E1"].ImageURL != "https://image.tmdb.org/t/p/w300/pg1.jpg" {
		t.Fatalf("PostgreSQL attached episodes = %#v", attached)
	}
	// A deferred failure refunds its attempt on PostgreSQL as well.
	queued, _, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{
		JobType: "deferred-integration", Source: "deferred-integration", DedupKey: "one",
		Input: map[string]int{"n": 1}, AlgorithmVersion: "v1", MaxAttempts: 1,
	})
	if err != nil {
		t.Fatal(err)
	}
	claimed, err := store.ClaimWorkflowJob(t.Context(), "deferred-worker", []string{"deferred-integration"}, time.Minute, time.Now())
	if err != nil || claimed == nil || claimed.ID != queued.ID {
		t.Fatalf("deferred claim = %#v %v", claimed, err)
	}
	if updated, err := store.FailWorkflowJob(t.Context(), claimed.ID, claimed.LeaseOwner, claimed.LeaseToken,
		WorkflowFailure{Category: "SOURCE_BUDGET", Deferred: true, RetryAfter: time.Minute}, time.Now()); err != nil ||
		updated.State != WorkflowJobRetryWait || updated.AttemptCount != 0 {
		t.Fatalf("PostgreSQL deferred failure = %#v %v", updated, err)
	}
	// The backfill keyset queries run on PostgreSQL through every phase.
	if err := store.ApplyEpisodeMetadataBackfillAction(t.Context(), EpisodeBackfillActionStart, time.Now()); err != nil {
		t.Fatal(err)
	}
	for range 20 {
		if _, err := pipeline.BackfillStep(t.Context()); err != nil {
			t.Fatalf("PostgreSQL backfill step: %v", err)
		}
	}
	status, err := store.EpisodeMetadataBackfillStatus(t.Context(), true, time.Now())
	if err != nil || status.Phase != episodeBackfillPhaseDone || status.SeriesScanned < 2 ||
		status.Counts["links_direct"] != 2 || status.Counts["tmdb_seasons_found"] != 2 {
		t.Fatalf("PostgreSQL backfill status = %#v err=%v", status, err)
	}
	// The operator command opens only the main database and changes only the cursor.
	command := Config{DatabaseURL: *postgresIntegrationMainURL}
	if status, err := runEpisodeMetadataBackfillCommand(command, EpisodeBackfillActionRestart); err != nil ||
		!status.Running || status.Phase != episodeBackfillPhaseWatched || status.Enabled {
		t.Fatalf("backfill restart command = %#v err=%v", status, err)
	}
	if status, err := runEpisodeMetadataBackfillCommand(command, EpisodeBackfillActionPause); err != nil || status.Running {
		t.Fatalf("backfill pause command = %#v err=%v", status, err)
	}
	if _, err := runEpisodeMetadataBackfillCommand(command, "bogus"); err == nil {
		t.Fatal("backfill command accepted an unknown action")
	}
}

// --- localized editions, title extraction, positional seasons, rematch -----

func runEpisodeMetadataSeries(t *testing.T, store *Store, pipeline *EpisodeMetadataPipeline, series Media) []episodeJobOutcome {
	t.Helper()
	episodes, err := store.EpisodesForSeries(t.Context(), series.ID)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := pipeline.EnqueueSeries(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	return drainEpisodeMetadataJobs(t, store, pipeline)
}

func germanSopranosSpec(tmdbID string) episodeMetadataSeriesSpec {
	return episodeMetadataSeriesSpec{
		remoteID: "sopranos-de-" + tmdbID, name: "DE - Die Sopranos (1999) (US)", tmdbID: tmdbID,
		episodes: []episodeMetadataEpisodeSpec{
			{season: 6, number: 14, name: "Die Sopranos - S06E14 - Stufe 5"},
			{season: 6, number: 15, name: "Die Sopranos - S06E15 - Der Zug ist abgefahren"},
			{season: 6, number: 16, name: "Die Sopranos - S06E16 - Familienbande"},
		},
	}
}

func germanSopranosEnglish(fake *fakeTMDB, tvID int64) {
	fake.season(tvID, 6, "en-US",
		fakeTMDBEpisode{Number: 14, Name: "Stage 5", Overview: "English fourteen"},
		fakeTMDBEpisode{Number: 15, Name: "Remember When", Overview: "English fifteen"},
		fakeTMDBEpisode{Number: 16, Name: "Chasing It", Overview: "English sixteen"})
}

func TestEpisodeMetadataGermanEditionComparesGermanTitlesAndDisplaysEnglish(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t, germanSopranosSpec("1600"))
	fake := newFakeTMDB(t)
	germanSopranosEnglish(fake, 1600)
	fake.season(1600, 6, "de-DE",
		fakeTMDBEpisode{Number: 14, Name: "Stufe 5", Overview: "Deutsch"},
		fakeTMDBEpisode{Number: 15, Name: "Der Zug ist abgefahren"},
		fakeTMDBEpisode{Number: 16, Name: "Familienbande"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	requireNoEpisodeJobFailures(t, runEpisodeMetadataSeries(t, store, pipeline, series[0]))
	if calls := fake.allCalls(); len(calls) != 2 || calls[0] != "/tv/1600/season/6?en-US" || calls[1] != "/tv/1600/season/6?de-DE" {
		t.Fatalf("TMDB calls = %v, want English display data then German titles", calls)
	}
	links := episodeLinks(t, store, series[0].ID)
	if len(links) != 3 || links["S6E14"].Confidence != 1 || links["S6E16"].Confidence != 1 {
		t.Fatalf("German edition links = %#v", links)
	}
	// Display policy is unchanged: English text, not the German fetch.
	attached := attachedEpisodes(t, store, series[0].ID, time.Now())
	if attached["S6E14"].Plot != "English fourteen" || attached["S6E14"].ExternalTitle != "Stage 5" ||
		attached["S6E14"].ExternalMetadata.Language != "en-US" {
		t.Fatalf("German edition display = %#v", attached["S6E14"])
	}
}

func TestEpisodeMetadataGermanEditionStillRejectsAWrongTMDBID(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t, germanSopranosSpec("1601"))
	fake := newFakeTMDB(t)
	germanSopranosEnglish(fake, 1601)
	fake.season(1601, 6, "de-DE",
		fakeTMDBEpisode{Number: 14, Name: "Ein ganz anderer Fall"},
		fakeTMDBEpisode{Number: 15, Name: "Nichts passt hier"},
		fakeTMDBEpisode{Number: 16, Name: "Falsche Serie"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	requireNoEpisodeJobFailures(t, runEpisodeMetadataSeries(t, store, pipeline, series[0]))
	if links := episodeLinks(t, store, series[0].ID); len(links) != 0 {
		t.Fatalf("wrong TMDB id linked a German edition: %#v", links)
	}
}

func TestEpisodeMetadataUntranslatedOrUnavailableLocalizedTitlesAreNotComparable(t *testing.T) {
	t.Run("untranslated", func(t *testing.T) {
		store, series, _ := newEpisodeMetadataCatalog(t, germanSopranosSpec("1602"))
		fake := newFakeTMDB(t)
		germanSopranosEnglish(fake, 1602)
		// TMDB returns the English title, or a generic label, when it has no
		// German translation.
		fake.season(1602, 6, "de-DE",
			fakeTMDBEpisode{Number: 14, Name: "Stage 5"},
			fakeTMDBEpisode{Number: 15, Name: "Folge 15"},
			fakeTMDBEpisode{Number: 16, Name: "Episode 16"})
		pipeline := newTestEpisodePipeline(t, store, fake)
		requireNoEpisodeJobFailures(t, runEpisodeMetadataSeries(t, store, pipeline, series[0]))
		links := episodeLinks(t, store, series[0].ID)
		if len(links) != 3 || links["S6E15"].Confidence != 0.95 {
			t.Fatalf("untranslated German names vetoed the season: %#v", links)
		}
	})
	t.Run("fetch failure", func(t *testing.T) {
		store, series, _ := newEpisodeMetadataCatalog(t, germanSopranosSpec("1603"))
		fake := newFakeTMDB(t)
		germanSopranosEnglish(fake, 1603)
		fake.setStatus("/tv/1603/season/6?de-DE", http.StatusInternalServerError, "")
		pipeline := newTestEpisodePipeline(t, store, fake)
		requireNoEpisodeJobFailures(t, runEpisodeMetadataSeries(t, store, pipeline, series[0]))
		if links := episodeLinks(t, store, series[0].ID); len(links) != 3 {
			t.Fatalf("failed German fetch vetoed the season: %#v", links)
		}
		statuses, err := store.MetadataSourceStatuses(t.Context(), time.Now())
		if err != nil || len(statuses) != 1 || statuses[0].RequestsFailed != 1 {
			t.Fatalf("localized failure not recorded: %#v err=%v", statuses, err)
		}
	})
	t.Run("budget", func(t *testing.T) {
		store, series, _ := newEpisodeMetadataCatalog(t, germanSopranosSpec("1604"))
		fake := newFakeTMDB(t)
		germanSopranosEnglish(fake, 1604)
		pipeline := newTestEpisodePipeline(t, store, fake, func(cfg *TMDBMetadataConfig) { cfg.RequestsPerMinute = 2 })
		fixed := time.Now().UTC().Truncate(time.Minute).Add(30 * time.Second)
		pipeline.now = func() time.Time { return fixed }
		// Another TMDB request already used half of this minute's budget.
		if retryAfter, err := store.reserveMetadataSourceRequest(t.Context(), pipeline.descriptor, fixed); err != nil || retryAfter != 0 {
			t.Fatalf("pre-reservation retryAfter=%s err=%v", retryAfter, err)
		}
		outcomes := runEpisodeMetadataSeries(t, store, pipeline, series[0])
		if len(outcomes) != 1 || outcomes[0].failure == nil || outcomes[0].failure.Category != "SOURCE_BUDGET" ||
			!outcomes[0].failure.Deferred {
			t.Fatalf("localized budget denial = %#v", outcomes)
		}
		if links := episodeLinks(t, store, series[0].ID); len(links) != 0 {
			t.Fatalf("season linked before its title evidence was available: %#v", links)
		}
	})
}

func TestEpisodeMetadataSpanishEditionAcceptsEitherRegionalTranslation(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "modern-es", name: "ES - Modern Family (2009) (US)", tmdbID: "1700",
		episodes: []episodeMetadataEpisodeSpec{
			{season: 2, number: 1, name: "Modern Family - S02E01 - El viejo vagón"},
			{season: 2, number: 2, name: "Modern Family - S02E02 - El canguro"},
		},
	})
	fake := newFakeTMDB(t)
	fake.season(1700, 2, "en-US", fakeTMDBEpisode{Number: 1, Name: "The Old Wagon"}, fakeTMDBEpisode{Number: 2, Name: "The Kiss"})
	fake.season(1700, 2, "es-ES", fakeTMDBEpisode{Number: 1, Name: "La vieja carreta"}, fakeTMDBEpisode{Number: 2, Name: "El beso"})
	fake.season(1700, 2, "es-MX", fakeTMDBEpisode{Number: 1, Name: "El viejo vagón"}, fakeTMDBEpisode{Number: 2, Name: "El canguro"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	requireNoEpisodeJobFailures(t, runEpisodeMetadataSeries(t, store, pipeline, series[0]))
	if fake.count("/tv/1700/season/2?es-ES") != 1 || fake.count("/tv/1700/season/2?es-MX") != 1 {
		t.Fatalf("Spanish translations not both consulted: %v", fake.allCalls())
	}
	if links := episodeLinks(t, store, series[0].ID); len(links) != 2 || links["S2E1"].Confidence != 1 {
		t.Fatalf("Spanish edition links = %#v", links)
	}
}

func TestEpisodeMetadataProviderTitleLanguagesFromPrefixes(t *testing.T) {
	media := func(name string) Media {
		series := Media{Name: name}
		series.Presentation = ParseProviderTitle(name)
		return series
	}
	for name, want := range map[string]string{
		"DE - 9-1-1 Notruf L.A. (2018)":          "de-DE",
		"PL - Malcolm in the Middle":             "pl-PL",
		"ES - Modern Family (2009) (US)":         "es-ES,es-MX",
		"IT - The Office (US) (2005)":            "it-IT",
		"GR - One Piece (1999) (JP)":             "el-GR",
		"FR - Le Bureau":                         "fr-FR",
		"TR - Dizi":                              "tr-TR",
		"4K-DE - Dark":                           "de-DE",
		"EN - It's Always Sunny in Philadelphia": "en-US",
		"The Wire":                               "en-US",
		"AR - مسلسل الاختبار":                    "ar-SA",
	} {
		if got := strings.Join(providerTitleLanguages(media(name), nil), ","); got != want {
			t.Errorf("providerTitleLanguages(%q) = %s, want %s", name, got, want)
		}
	}
	unprefixed := media("Dark")
	if got := providerTitleLanguages(unprefixed, []Episode{{Name: "DE - Dark - S01E01 - Geheimnisse"}}); len(got) != 1 || got[0] != "de-DE" {
		t.Fatalf("episode prefix language = %v", got)
	}
}

func TestEpisodeMetadataSeriesPartSpellingAndProviderOrderDoNotVetoEnglishSeasons(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "sunny", name: "EN - It's Always Sunny in Philadelphia", tmdbID: "1800",
		episodes: []episodeMetadataEpisodeSpec{
			// The series part differs from the catalog name and there is no title.
			{season: 5, number: 6, name: "Its Always Sunny in Philadelphia (US) - S05E06"},
			{season: 5, number: 7, name: "Its Always Sunny in Philadelphia (US) - S05E07"},
			{season: 5, number: 8, name: "Its Always Sunny in Philadelphia (US) - S05E08 [MULTI]"},
			// The provider orders two episodes differently from TMDB.
			{season: 15, number: 1, name: "It's Always Sunny in Philadelphia - S15E01 - 2020: A Year in Review"},
			{season: 15, number: 6, name: "It's Always Sunny in Philadelphia - S15E06 - Dee Sinks in a Bog"},
			{season: 15, number: 7, name: "It's Always Sunny in Philadelphia - S15E07 - The Gang Carries a Corpse Up a Mountain"},
		},
	})
	fake := newFakeTMDB(t)
	fake.season(1800, 5, "en-US",
		fakeTMDBEpisode{Number: 6, Name: "The World Series Defense", Overview: "e6"},
		fakeTMDBEpisode{Number: 7, Name: "The Gang Wrestles for the Troops", Overview: "e7"},
		fakeTMDBEpisode{Number: 8, Name: "Paddy's Pub: The Worst Bar in Philadelphia", Overview: "e8"})
	episodes := []fakeTMDBEpisode{{Number: 1, Name: "2020: A Year in Review", Overview: "review"}}
	for number := 2; number <= 5; number++ {
		episodes = append(episodes, fakeTMDBEpisode{Number: number, Name: "Filler " + strconv.Itoa(number)})
	}
	episodes = append(episodes,
		fakeTMDBEpisode{Number: 6, Name: "The Gang Carries a Corpse Up a Mountain", Overview: "corpse"},
		fakeTMDBEpisode{Number: 7, Name: "Dee Sinks in a Bog", Overview: "bog"})
	fake.season(1800, 15, "en-US", episodes...)
	pipeline := newTestEpisodePipeline(t, store, fake)
	requireNoEpisodeJobFailures(t, runEpisodeMetadataSeries(t, store, pipeline, series[0]))
	links := episodeLinks(t, store, series[0].ID)
	if len(links) != 6 || links["S5E7"].TMDBEpisode != 7 || links["S5E7"].Confidence != 0.95 {
		t.Fatalf("code-only English episodes = %#v", links)
	}
	if links["S15E6"].TMDBEpisode != 7 || links["S15E7"].TMDBEpisode != 6 ||
		links["S15E6"].Confidence != 0.9 || links["S15E1"].Confidence != 1 {
		t.Fatalf("reordered episodes = %#v", links)
	}
	if attached := attachedEpisodes(t, store, series[0].ID, time.Now()); attached["S15E6"].Plot != "bog" ||
		attached["S15E7"].Plot != "corpse" {
		t.Fatalf("realigned plots = %q / %q", attached["S15E6"].Plot, attached["S15E7"].Plot)
	}
	sunny := Media{Name: "EN - It's Always Sunny in Philadelphia"}
	sunny.Presentation = ParseProviderTitle(sunny.Name)
	for name, want := range map[string]string{
		"Its Always Sunny in Philadelphia (US) - S05E07":                         "",
		"It's Always Sunny in Philadelphia (2005) S05E07 The Gang Wrestles":      "the gang wrestles",
		"It's Always Sunny In Philadelphia - S05 E07 - Mac & Dennis: Manhunters": "mac dennis manhunters",
		"Its Always Sunny - 5x07 - 1080p":                                        "",
	} {
		if got := providerEpisodeRealTitle(name, sunny); got != want {
			t.Errorf("providerEpisodeRealTitle(%q) = %q, want %q", name, got, want)
		}
	}
}

func TestEpisodeMetadataOnePieceStyleSeasonsMapByPosition(t *testing.T) {
	store, series, _ := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "one-piece", name: "GR - One Piece (1999) (JP)", tmdbID: "1900",
		episodes: []episodeMetadataEpisodeSpec{
			{season: 1, number: 1, name: "One Piece - S01E01"}, {season: 1, number: 2, name: "One Piece - S01E02"},
			{season: 1, number: 3, name: "One Piece - S01E03"},
			{season: 2, number: 1, name: "One Piece - S02E01"}, {season: 2, number: 2, name: "One Piece - S02E02"},
			{season: 2, number: 3, name: "One Piece - S02E03"}, {season: 2, number: 4, name: "One Piece - S02E04"},
		},
	})
	fake := newFakeTMDB(t)
	fake.series(1900, tmdbSeasonSummary{SeasonNumber: 0, EpisodeCount: 9},
		tmdbSeasonSummary{SeasonNumber: 1, EpisodeCount: 3}, tmdbSeasonSummary{SeasonNumber: 2, EpisodeCount: 4})
	fake.season(1900, 1, "en-US", fakeTMDBEpisode{Number: 1}, fakeTMDBEpisode{Number: 2}, fakeTMDBEpisode{Number: 3})
	fake.season(1900, 2, "en-US",
		fakeTMDBEpisode{Number: 4, Overview: "p4"}, fakeTMDBEpisode{Number: 5, Overview: "p5"},
		fakeTMDBEpisode{Number: 6, Overview: "p6"}, fakeTMDBEpisode{Number: 7, Overview: "p7"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	requireNoEpisodeJobFailures(t, runEpisodeMetadataSeries(t, store, pipeline, series[0]))
	links := episodeLinks(t, store, series[0].ID)
	if len(links) != 7 || links["S1E2"].Method != episodeMatchDirect ||
		links["S2E1"].Method != episodeMatchAbsolute || links["S2E1"].TMDBEpisode != 4 ||
		links["S2E4"].TMDBEpisode != 7 || links["S2E4"].Confidence != 0.75 {
		t.Fatalf("positional links = %#v", links)
	}
	if attached := attachedEpisodes(t, store, series[0].ID, time.Now()); attached["S2E3"].Plot != "p6" {
		t.Fatalf("positional plot = %q", attached["S2E3"].Plot)
	}

	absoluteSeason := &tmdbSeasonCache{SeasonNumber: 2, Status: tmdbCacheFound}
	for number := 4; number <= 7; number++ {
		absoluteSeason.Episodes = append(absoluteSeason.Episodes, tmdbEpisodeCache{EpisodeNumber: number})
	}
	summary := []tmdbSeasonSummary{{SeasonNumber: 1, EpisodeCount: 3}, {SeasonNumber: 2, EpisodeCount: 4}}
	numbers := []int{1, 2, 3, 4}
	for name, test := range map[string]struct {
		providerSeasons map[int]int
		summary         []tmdbSeasonSummary
		numbers         []int
		want            bool
	}{
		"same split":                    {map[int]int{1: 3, 2: 4}, summary, numbers, true},
		"provider season longer":        {map[int]int{1: 5, 2: 4}, summary, numbers, false},
		"no other complete season":      {map[int]int{1: 2, 2: 4}, summary, numbers, false},
		"lone complete season":          {map[int]int{2: 4}, summary, numbers, true},
		"lone partial season":           {map[int]int{2: 3}, summary, []int{1, 2, 3}, false},
		"TMDB numbering not cumulative": {map[int]int{1: 3, 2: 4}, []tmdbSeasonSummary{{SeasonNumber: 1, EpisodeCount: 5}, {SeasonNumber: 2, EpisodeCount: 4}}, numbers, false},
	} {
		if got := seasonPositionsAgree(test.numbers, absoluteSeason, test.summary, 2, test.providerSeasons); got != test.want {
			t.Errorf("%s: seasonPositionsAgree = %t, want %t", name, got, test.want)
		}
	}
}

func TestEpisodeMetadataBackfillRestartRematchesUnlinkedSeasonsFromCache(t *testing.T) {
	spec := episodeMetadataSeriesSpec{remoteID: "rematch", name: "DE - Rematch Serie", tmdbID: "2100"}
	for number := 1; number <= 5; number++ {
		spec.episodes = append(spec.episodes, episodeMetadataEpisodeSpec{
			season: 1, number: number, name: fmt.Sprintf("Rematch Serie - S01E%02d - Deutscher Titel %c", number, 'A'+number),
		})
	}
	spec.episodes = append(spec.episodes,
		episodeMetadataEpisodeSpec{season: 2, number: 1, name: "Rematch Serie - S02E01"},
		episodeMetadataEpisodeSpec{season: 2, number: 2, name: "Rematch Serie - S02E02"})
	store, series, _ := newEpisodeMetadataCatalog(t, spec)
	fake := newFakeTMDB(t)
	var english, german []fakeTMDBEpisode
	for number := 1; number <= 4; number++ {
		english = append(english, fakeTMDBEpisode{Number: number, Name: fmt.Sprintf("English title %c", 'A'+number), Overview: "en"})
		german = append(german, fakeTMDBEpisode{Number: number, Name: fmt.Sprintf("Deutscher Titel %c", 'A'+number)})
	}
	fake.season(2100, 1, "en-US", english...)
	fake.season(2100, 1, "de-DE", german...)
	fake.season(2100, 2, "en-US", fakeTMDBEpisode{Number: 1, Overview: "x"}, fakeTMDBEpisode{Number: 2, Overview: "y"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	requireNoEpisodeJobFailures(t, runEpisodeMetadataSeries(t, store, pipeline, series[0]))
	if links := episodeLinks(t, store, series[0].ID); len(links) != 6 {
		t.Fatalf("initial links = %#v", links)
	}
	// Reproduce a season that an earlier release rejected: no links, no German
	// cache, and an English cache older than a day while the provider lists an
	// episode (E5) TMDB lacks, which would normally trigger an early refetch.
	if _, err := store.db.Exec(`DELETE FROM episode_tmdb_links WHERE series_id=? AND season_number=1`, series[0].ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`DELETE FROM tmdb_tv_seasons WHERE tmdb_id=2100 AND language='de-DE'`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`UPDATE tmdb_tv_seasons SET fetched_at=? WHERE tmdb_id=2100`,
		time.Now().Add(-48*time.Hour).UnixMilli()); err != nil {
		t.Fatal(err)
	}
	before := len(fake.allCalls())
	if err := store.ApplyEpisodeMetadataBackfillAction(t.Context(), EpisodeBackfillActionRestart, time.Now()); err != nil {
		t.Fatal(err)
	}
	for range 5 {
		if _, err := pipeline.BackfillStep(t.Context()); err != nil {
			t.Fatal(err)
		}
		requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	}
	calls := fake.allCalls()[before:]
	if len(calls) != 1 || calls[0] != "/tv/2100/season/1?de-DE" {
		t.Fatalf("rematch TMDB calls = %v, want only the new German season", calls)
	}
	links := episodeLinks(t, store, series[0].ID)
	if len(links) != 6 || links["S1E1"].Confidence != 1 {
		t.Fatalf("rematched links = %#v", links)
	}
	var seasonTwoJobs int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM workflow_jobs WHERE dedup_key=?`,
		"tmdb-episodes:series:"+series[0].ID+":season:2").Scan(&seasonTwoJobs); err != nil || seasonTwoJobs != 1 {
		t.Fatalf("fully linked season was re-enqueued: jobs=%d err=%v", seasonTwoJobs, err)
	}
	var cacheFirst int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM workflow_jobs WHERE job_type=? AND input_json LIKE '%"cache_first":true%'`,
		EpisodeMetadataWorkflowJobType).Scan(&cacheFirst); err != nil || cacheFirst != 1 {
		t.Fatalf("rematch jobs = %d err=%v", cacheFirst, err)
	}
}

func TestEpisodeMetadataProcessesVersionOneJobs(t *testing.T) {
	store, series, episodes := newEpisodeMetadataCatalog(t, episodeMetadataSeriesSpec{
		remoteID: "v1", name: "Version One", tmdbID: "2200",
		episodes: []episodeMetadataEpisodeSpec{{season: 1, number: 1, name: "S01E01"}},
	})
	fake := newFakeTMDB(t)
	fake.season(2200, 1, "en-US", fakeTMDBEpisode{Number: 1, Overview: "v1"})
	pipeline := newTestEpisodePipeline(t, store, fake)
	if _, _, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{
		JobType: EpisodeMetadataWorkflowJobType, Source: tmdbMetadataSourceName, DedupKey: "v1",
		Input: episodeMetadataSeasonInput{
			SeriesID: series[0].ID, SeasonNumber: 1, SeriesTMDBID: "2200",
			EpisodeSetSHA256: episodeMetadataEpisodeSetHash(episodes[0]), PreferredLanguage: "en-US",
		},
		AlgorithmVersion: episodeMetadataAlgorithmVersionV1, MaxAttempts: episodeMetadataMaxAttempts,
	}); err != nil {
		t.Fatal(err)
	}
	requireNoEpisodeJobFailures(t, drainEpisodeMetadataJobs(t, store, pipeline))
	if links := episodeLinks(t, store, series[0].ID); len(links) != 1 {
		t.Fatalf("v1 job links = %#v", links)
	}
}

func TestEpisodeMetadataEarlyRefetchOnlyForNewlyAiredEpisodes(t *testing.T) {
	season := seasonWithNumbers(1, 1, 2, 3, 4)
	for name, test := range map[string]struct {
		wanted []int
		want   bool
	}{
		"complete":           {[]int{1, 2, 3, 4}, false},
		"one new episode":    {[]int{1, 2, 3, 4, 5}, true},
		"absolute numbering": {[]int{1, 2, 3, 4, 5, 300}, false},
		"garbage number":     {[]int{1, 2, 1721080}, false},
	} {
		if got := seasonListsNewEpisodes(season, test.wanted); got != test.want {
			t.Errorf("%s: seasonListsNewEpisodes = %t, want %t", name, got, test.want)
		}
	}
}
