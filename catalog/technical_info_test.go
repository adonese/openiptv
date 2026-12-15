package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"gopkg.in/yaml.v3"
)

func TestXtreamTechnicalInfoUsesOnlyExplicitByteAndDimensionFields(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Query().Get("action") {
		case "get_vod_info":
			if r.URL.Query().Get("vod_id") == "decorated" {
				writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{
					"plot": "Usable details", "name": "Film 4K UHD 2160p",
					"quality": "4K", "resolution": "3840x2160", "size": "12 GB",
					"stream_size": 12_000_000_000,
				}})
				return
			}
			writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{
				"width": json.Number("3840"), "height": "2160",
				"file_size_bytes": json.Number("12000000000"),
			}})
		case "get_series_info":
			writeJSON(w, http.StatusOK, map[string]any{"episodes": map[string]any{
				"1": []any{
					map[string]any{"id": "title-only", "title": "Episode 4K UHD", "info": map[string]any{"quality": "4K"}},
					map[string]any{"id": "native", "title": "Ordinary episode", "info": map[string]any{
						"video_width": 1920, "video_height": 1080, "size_bytes": 3_000_000_000,
					}},
				},
			}})
		default:
			http.Error(w, "unexpected action", http.StatusBadRequest)
		}
	}))
	defer server.Close()
	client := NewXtreamClient(Config{UpstreamBaseURL: server.URL})

	decorated, err := client.VODDetails(t.Context(), "decorated")
	if err != nil {
		t.Fatal(err)
	}
	if decorated.TechnicalInfo != nil {
		t.Fatalf("title/presentation fields produced technical info: %#v", decorated.TechnicalInfo)
	}
	explicit, err := client.VODDetails(t.Context(), "explicit")
	if err != nil {
		t.Fatal(err)
	}
	if explicit.TechnicalInfo == nil || explicit.TechnicalInfo.Width != 3840 ||
		explicit.TechnicalInfo.Height != 2160 || explicit.TechnicalInfo.SizeBytes == nil ||
		*explicit.TechnicalInfo.SizeBytes != 12_000_000_000 ||
		explicit.TechnicalInfo.Source != TechnicalInfoSourceXtreamVODInfo ||
		explicit.TechnicalInfo.Scope != TechnicalInfoScopeMedia {
		t.Fatalf("explicit VOD technical info = %#v", explicit.TechnicalInfo)
	}

	episodes, err := client.SeriesEpisodes(t.Context(), "series")
	if err != nil {
		t.Fatal(err)
	}
	if len(episodes) != 2 || episodes[0].TechnicalInfo != nil {
		t.Fatalf("title-only episode technical info = %#v", episodes)
	}
	if info := episodes[1].TechnicalInfo; info == nil || info.Width != 1920 || info.Height != 1080 ||
		info.SizeBytes == nil || *info.SizeBytes != 3_000_000_000 ||
		info.Source != TechnicalInfoSourceXtreamSeriesInfo || info.Scope != TechnicalInfoScopeEpisode {
		t.Fatalf("explicit episode technical info = %#v", info)
	}
}

func TestSeriesTechnicalSummaryPrefersMeasuredFactsAtEqualResolution(t *testing.T) {
	observedAt := time.Date(2026, time.September, 2, 6, 0, 0, 0, time.UTC)
	fps := 30.0
	size := int64(746_360_829)
	native := Episode{TechnicalInfo: &TechnicalInfo{
		Width: 1920, Height: 1080, Source: TechnicalInfoSourceXtreamSeriesInfo,
		Scope: TechnicalInfoScopeEpisode, ObservedAt: observedAt,
	}}
	measured := Episode{TechnicalInfo: &TechnicalInfo{
		Width: 1920, Height: 1080, FrameRateFPS: &fps, SizeBytes: &size,
		Source: TechnicalInfoSourceFFprobe, Scope: TechnicalInfoScopeEpisode,
		ObservedAt: observedAt.Add(time.Minute),
	}}
	for _, episodes := range [][]Episode{{native, measured}, {measured, native}} {
		summary := summarizeEpisodeTechnicalInfo(episodes, observedAt)
		if summary == nil || summary.Source != TechnicalInfoSourceFFprobe ||
			summary.Scope != TechnicalInfoScopeEpisodeAggregate || summary.FrameRateFPS == nil ||
			*summary.FrameRateFPS != fps || summary.SizeBytes != nil {
			t.Fatalf("measured summary=%#v", summary)
		}
	}
}

func TestTechnicalInfoBatchPrewarmsMovieAndSeriesWithoutRequestPathUpstreamCalls(t *testing.T) {
	var upstreamCalls atomic.Int64
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upstreamCalls.Add(1)
		switch r.URL.Query().Get("action") {
		case "get_vod_info":
			writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{
				"width": 1920, "height": 1080, "size_bytes": 8_000_000_000,
			}})
		case "get_series_info":
			writeJSON(w, http.StatusOK, map[string]any{"episodes": map[string]any{
				"1": []any{
					map[string]any{"id": "episode-one", "episode_num": 1, "title": "One", "info": map[string]any{
						"width": 1920, "height": 1080, "size_bytes": 2_000_000_000,
					}},
					map[string]any{"id": "episode-two", "episode_num": 2, "title": "Two", "info": map[string]any{
						"width": 3840, "height": 2160, "file_size_bytes": 5_000_000_000,
					}},
				},
			}})
		default:
			http.Error(w, "unexpected action", http.StatusBadRequest)
		}
	}))
	defer server.Close()

	store, service, movie, series := newTechnicalInfoCatalog(t, server.URL)
	series.Locked = true
	if _, err := store.db.Exec(`UPDATE media SET locked=1 WHERE id=?`, series.ID); err != nil {
		t.Fatal(err)
	}
	refreshed, err := service.RunVODDetailBatch(t.Context())
	if err != nil || refreshed != 2 || upstreamCalls.Load() != 2 {
		t.Fatalf("technical batch refreshed=%d calls=%d err=%v", refreshed, upstreamCalls.Load(), err)
	}
	requestPathCallCount := upstreamCalls.Load()
	handler := service.Routes()

	seriesSearch := httptest.NewRecorder()
	handler.ServeHTTP(seriesSearch, authenticatedRequest(
		http.MethodGet, "/v1/media?type=SERIES&q=quality&limit=10", "",
	))
	if seriesSearch.Code != http.StatusOK {
		t.Fatalf("series search = %d: %s", seriesSearch.Code, seriesSearch.Body.String())
	}
	var seriesList ListResponse[Media]
	if err := json.NewDecoder(seriesSearch.Body).Decode(&seriesList); err != nil {
		t.Fatal(err)
	}
	if len(seriesList.Items) != 1 || seriesList.Items[0].TechnicalInfo == nil ||
		seriesList.Items[0].TechnicalInfo.Width != 3840 || seriesList.Items[0].TechnicalInfo.Height != 2160 ||
		seriesList.Items[0].TechnicalInfo.Scope != TechnicalInfoScopeEpisodeAggregate ||
		seriesList.Items[0].TechnicalInfo.SizeBytes != nil {
		t.Fatalf("prewarmed series search = %#v", seriesList.Items)
	}

	seriesDetail := httptest.NewRecorder()
	handler.ServeHTTP(seriesDetail, authenticatedRequest(http.MethodGet, "/v1/media/"+series.ID, ""))
	if seriesDetail.Code != http.StatusOK {
		t.Fatalf("series detail = %d: %s", seriesDetail.Code, seriesDetail.Body.String())
	}
	var detailedSeries Media
	if err := json.NewDecoder(seriesDetail.Body).Decode(&detailedSeries); err != nil {
		t.Fatal(err)
	}
	if detailedSeries.TechnicalInfo == nil || detailedSeries.TechnicalInfo.Scope != TechnicalInfoScopeEpisodeAggregate ||
		detailedSeries.TechnicalInfo.Width != 3840 {
		t.Fatalf("prewarmed series detail = %#v", detailedSeries.TechnicalInfo)
	}

	episodeList := httptest.NewRecorder()
	handler.ServeHTTP(episodeList, authenticatedRequest(
		http.MethodGet, "/v1/media/"+series.ID+"/episodes", "",
	))
	if episodeList.Code != http.StatusOK || episodeList.Header().Get("X-OpenIPTV-Episode-Cache") != "hit" {
		t.Fatalf("prewarmed episodes = %d headers=%v body=%s", episodeList.Code, episodeList.Header(), episodeList.Body.String())
	}
	var episodes ListResponse[Episode]
	if err := json.NewDecoder(episodeList.Body).Decode(&episodes); err != nil {
		t.Fatal(err)
	}
	if len(episodes.Items) != 2 || episodes.Items[1].TechnicalInfo == nil ||
		episodes.Items[1].TechnicalInfo.Width != 3840 || episodes.Items[1].TechnicalInfo.SizeBytes == nil ||
		*episodes.Items[1].TechnicalInfo.SizeBytes != 5_000_000_000 ||
		episodes.Items[1].TechnicalInfo.Scope != TechnicalInfoScopeEpisode {
		t.Fatalf("prewarmed episode facts = %#v", episodes.Items)
	}
	for _, episode := range episodes.Items {
		cached, err := cachedEpisodeByID(t.Context(), store.db, episode.ID)
		if err != nil || cached == nil {
			t.Fatalf("prewarmed episode = %#v, %v", cached, err)
		}
		if episode.SeriesName != series.Name || cached.SeriesName != series.Name ||
			cached.SeriesLogoURL != series.LogoURL || cached.SeriesBackdropURL != series.BackdropURL ||
			cached.SeriesGenre != series.Genre || cached.SeriesCategoryRemoteID != series.CategoryRemoteID ||
			cached.SeriesLocked != series.Locked {
			t.Fatalf("background refresh lost series presentation metadata: episode=%#v cached=%#v", episode, cached)
		}
	}

	movieSearch := httptest.NewRecorder()
	handler.ServeHTTP(movieSearch, authenticatedRequest(
		http.MethodGet, "/v1/media?type=MOVIE&q=quality&limit=10", "",
	))
	var movieList ListResponse[Media]
	if movieSearch.Code != http.StatusOK || json.NewDecoder(movieSearch.Body).Decode(&movieList) != nil ||
		len(movieList.Items) != 1 || movieList.Items[0].TechnicalInfo == nil ||
		movieList.Items[0].TechnicalInfo.Width != 1920 || movieList.Items[0].TechnicalInfo.SizeBytes == nil {
		t.Fatalf("prewarmed movie search = %d %#v", movieSearch.Code, movieList.Items)
	}
	if upstreamCalls.Load() != requestPathCallCount {
		t.Fatalf("list/search/series detail/episodes made upstream calls: before=%d after=%d",
			requestPathCallCount, upstreamCalls.Load())
	}

	var rawVOD, rawEpisode string
	if err := store.db.QueryRow(`SELECT details_json FROM vod_detail_cache WHERE media_id=?`, movie.ID).Scan(&rawVOD); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRow(`SELECT technical_info_json FROM episodes WHERE series_id=? ORDER BY episode_number DESC LIMIT 1`, series.ID).Scan(&rawEpisode); err != nil {
		t.Fatal(err)
	}
	for name, payload := range map[string]string{"VOD": rawVOD, "episode": rawEpisode} {
		if !strings.Contains(payload, `"technical_info"`) && name == "VOD" {
			t.Fatalf("%s cache omitted structured technical_info: %s", name, payload)
		}
		if strings.Contains(payload, "Quality Movie") || strings.Contains(payload, "Quality Series") {
			t.Fatalf("%s technical cache contains a title: %s", name, payload)
		}
	}

	// Repurposing the same series offer invalidates the aggregate immediately;
	// neither list nor detail is allowed to surface the old source hash's facts.
	provider, err := store.Provider(t.Context())
	if err != nil || provider == nil {
		t.Fatalf("provider = %#v, %v", provider, err)
	}
	nextGeneration, err := store.NextGeneration(t.Context(), provider.ID)
	if err != nil {
		t.Fatal(err)
	}
	repurposed := series
	repurposed.Name = "Quality Series Repurposed"
	_, err = store.ReplaceCatalog(t.Context(), *provider, nextGeneration, technicalInfoCategories(provider.ID), func(writer *CatalogTx) error {
		if err := writer.UpsertMedia(t.Context(), movie); err != nil {
			return err
		}
		return writer.UpsertMedia(t.Context(), repurposed)
	})
	if err != nil {
		t.Fatal(err)
	}
	invalidated, err := store.MediaByID(t.Context(), series.ID)
	if err != nil || invalidated == nil || invalidated.TechnicalInfo != nil || invalidated.SourceHash == series.SourceHash {
		t.Fatalf("source-hash invalidated series = %#v, %v", invalidated, err)
	}
	if cached, fresh, cacheErr := store.FreshEpisodesForSeries(
		t.Context(), series.ID, invalidated.SourceHash, 15*time.Minute,
	); cacheErr != nil || fresh || len(cached) != 0 {
		t.Fatalf("repurposed series retained fresh episodes: cached=%#v fresh=%t err=%v", cached, fresh, cacheErr)
	}
	if cached, complete, cacheErr := store.StaleEpisodesForSeries(
		t.Context(), series.ID, invalidated.SourceHash,
	); cacheErr != nil || complete || len(cached) != 0 {
		t.Fatalf("repurposed series retained stale episodes: cached=%#v complete=%t err=%v", cached, complete, cacheErr)
	}
	if upstreamCalls.Load() != requestPathCallCount {
		t.Fatal("source-hash invalidation performed upstream work")
	}
}

func TestDueTechnicalInfoCandidatesPrioritizeSeriesOnlyWhenDueTimesTie(t *testing.T) {
	store, _, movie, series := newTechnicalInfoCatalog(t, "http://example.invalid")
	now := time.Now().UTC()

	candidates, err := store.DueTechnicalInfoCandidates(t.Context(), 2, now)
	if err != nil {
		t.Fatal(err)
	}
	if len(candidates) != 2 || candidates[0].Media.ID != series.ID || candidates[1].Media.ID != movie.ID {
		t.Fatalf("initial candidate order = %#v, want series then movie", candidates)
	}

	// A genuinely older due time (including retry scheduling) still wins over
	// the content-type preference.
	if _, err := store.db.ExecContext(t.Context(), `
		UPDATE technical_info_refresh_queue SET due_at=? WHERE media_id=?
	`, now.Add(-time.Minute).UnixMilli(), movie.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(t.Context(), `
		UPDATE technical_info_refresh_queue SET due_at=? WHERE media_id=?
	`, now.Add(time.Minute).UnixMilli(), series.ID); err != nil {
		t.Fatal(err)
	}
	candidates, err = store.DueTechnicalInfoCandidates(t.Context(), 2, now.Add(2*time.Minute))
	if err != nil {
		t.Fatal(err)
	}
	if len(candidates) != 2 || candidates[0].Media.ID != movie.ID || candidates[1].Media.ID != series.ID {
		t.Fatalf("due-time candidate order = %#v, want older movie then newer series", candidates)
	}
}

func TestTechnicalInfoBatchLeavesBothForegroundVODSlotsAvailable(t *testing.T) {
	var batchRemoteID string
	batchStarted := make(chan struct{}, 1)
	foregroundStarted := make(chan string, 2)
	releaseBatch := make(chan struct{})
	releaseForeground := make(chan struct{})
	var active atomic.Int64
	var maximumActive atomic.Int64
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		current := active.Add(1)
		defer active.Add(-1)
		for {
			observed := maximumActive.Load()
			if current <= observed || maximumActive.CompareAndSwap(observed, current) {
				break
			}
		}
		remoteID := r.URL.Query().Get("vod_id")
		if remoteID == batchRemoteID {
			batchStarted <- struct{}{}
			<-releaseBatch
		} else {
			foregroundStarted <- remoteID
			<-releaseForeground
		}
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"width": 1920, "height": 1080}})
	}))
	defer server.Close()

	fixture := newVODDetailFixture(t, server.URL)
	items := publishVODDetailMovies(t, fixture, 3)
	candidates, err := fixture.store.DueTechnicalInfoCandidates(t.Context(), 3, time.Now().UTC())
	if err != nil || len(candidates) != 3 {
		t.Fatalf("due candidates = %#v, %v", candidates, err)
	}
	batchRemoteID = candidates[0].Media.RemoteID
	foreground := make([]Media, 0, 2)
	for _, item := range items {
		if item.RemoteID != batchRemoteID {
			foreground = append(foreground, item)
		}
	}
	batchResult := make(chan error, 1)
	go func() {
		_, err := fixture.service.RunVODDetailBatch(t.Context())
		batchResult <- err
	}()
	select {
	case <-batchStarted:
	case <-time.After(5 * time.Second):
		t.Fatal("background VOD request did not start")
	}

	responses := make(chan *httptest.ResponseRecorder, len(foreground))
	for _, media := range foreground {
		media := media
		go func() {
			recorder := httptest.NewRecorder()
			fixture.service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+media.ID, ""))
			responses <- recorder
		}()
	}
	seen := make(map[string]bool)
	for range foreground {
		select {
		case remoteID := <-foregroundStarted:
			seen[remoteID] = true
		case <-time.After(5 * time.Second):
			t.Fatalf("foreground slots blocked behind batch; started=%v", seen)
		}
	}
	if maximumActive.Load() != 3 {
		t.Fatalf("maximum simultaneous focused metadata calls = %d, want 3 (1 background + 2 foreground)", maximumActive.Load())
	}
	close(releaseForeground)
	for range foreground {
		if response := <-responses; response.Code != http.StatusOK {
			t.Fatalf("foreground detail = %d: %s", response.Code, response.Body.String())
		}
	}
	close(releaseBatch)
	if err := <-batchResult; err != nil {
		t.Fatalf("background batch = %v", err)
	}
}

func TestTechnicalInfoQueriesUseRefreshAndSeriesCacheIndexes(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	queries := []struct {
		name      string
		query     string
		wantIndex string
	}{
		{
			name: "due queue",
			query: `SELECT m.id, m.provider_id, m.remote_id, m.type, m.source_hash, q.attempt_count
				FROM technical_info_refresh_queue q
				JOIN media m ON m.id=q.media_id AND m.provider_id=q.provider_id AND m.source_hash=q.source_hash
				JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
				WHERE q.due_at<=0 AND m.type IN ('MOVIE', 'SERIES')
				ORDER BY q.due_at, CASE WHEN m.type='SERIES' THEN 0 ELSE 1 END, q.media_id LIMIT 16`,
			wantIndex: "technical_info_refresh_queue_due",
		},
		{
			name: "series aggregate join",
			query: `SELECT m.id, ec.technical_info_json
				FROM media m
				JOIN providers p ON p.id=m.provider_id
				LEFT JOIN episode_cache ec ON m.type='SERIES' AND ec.series_id=m.id AND ec.source_hash=m.source_hash
				WHERE m.provider_id=1 AND m.type='SERIES' AND m.generation=p.generation
				ORDER BY lower(m.name), m.id LIMIT 10`,
			wantIndex: "sqlite_autoindex_episode_cache_1",
		},
	}
	for _, test := range queries {
		t.Run(test.name, func(t *testing.T) {
			rows, err := store.db.QueryContext(t.Context(), "EXPLAIN QUERY PLAN "+test.query)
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
			if !strings.Contains(plan.String(), test.wantIndex) {
				t.Fatalf("query plan omitted %s:\n%s", test.wantIndex, plan.String())
			}
		})
	}
}

func TestMovieTechnicalInfoOutlivesOrdinaryVODFreshnessButNotTechnicalTTL(t *testing.T) {
	fixture := newVODDetailFixture(t, "http://example.invalid")
	fetchedAt := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	if _, err := fixture.store.PutVODDetails(t.Context(), fixture.media, VODDetails{
		Plot: "Cached metadata",
		TechnicalInfo: &TechnicalInfo{
			Width: 1920, Height: 1080, Source: TechnicalInfoSourceXtreamVODInfo,
			Scope: TechnicalInfoScopeMedia, ObservedAt: fetchedAt,
		},
	}, fetchedAt, 24*time.Hour, technicalInfoFreshFor+24*time.Hour); err != nil {
		t.Fatal(err)
	}
	ordinaryMetadataStale := fetchedAt.Add(48 * time.Hour)
	entry, err := fixture.store.CachedVODDetails(
		t.Context(), fixture.media.ID, fixture.media.SourceHash, ordinaryMetadataStale,
	)
	if err != nil || entry == nil || entry.fresh(ordinaryMetadataStale) ||
		entry.Details.TechnicalInfo == nil || entry.Details.TechnicalInfo.Width != 1920 {
		t.Fatalf("technical info after ordinary freshness = %#v, %v", entry, err)
	}
	technicalExpired := fetchedAt.Add(technicalInfoFreshFor)
	entry, err = fixture.store.CachedVODDetails(
		t.Context(), fixture.media.ID, fixture.media.SourceHash, technicalExpired,
	)
	if err != nil || entry == nil || entry.Details.TechnicalInfo != nil {
		t.Fatalf("ordinary cache at technical TTL = %#v, %v; want entry without technical info", entry, err)
	}
}

func TestTechnicalInfoOpenAPIContract(t *testing.T) {
	type property struct {
		Ref  string   `yaml:"$ref"`
		Enum []string `yaml:"enum"`
	}
	var document struct {
		Components struct {
			Schemas map[string]struct {
				Required   []string            `yaml:"required"`
				Properties map[string]property `yaml:"properties"`
			} `yaml:"schemas"`
		} `yaml:"components"`
	}
	if err := yaml.Unmarshal(openAPISpec, &document); err != nil {
		t.Fatal(err)
	}
	technical := document.Components.Schemas["TechnicalInfo"]
	for _, required := range []string{"source", "scope", "observed_at", "stale"} {
		if !containsString(technical.Required, required) {
			t.Errorf("TechnicalInfo.required=%v, missing %s", technical.Required, required)
		}
	}
	if !containsString(technical.Properties["scope"].Enum, TechnicalInfoScopeEpisodeAggregate) {
		t.Fatalf("TechnicalInfo.scope enum=%v", technical.Properties["scope"].Enum)
	}
	if _, found := technical.Properties["frame_rate_fps"]; !found {
		t.Fatal("TechnicalInfo.frame_rate_fps is missing")
	}
	if !containsString(technical.Properties["source"].Enum, TechnicalInfoSourceFFprobe) {
		t.Fatalf("TechnicalInfo.source enum=%v", technical.Properties["source"].Enum)
	}
	for _, schemaName := range []string{"Media", "Episode"} {
		if got := document.Components.Schemas[schemaName].Properties["technical_info"].Ref; got != "#/components/schemas/TechnicalInfo" {
			t.Errorf("%s.technical_info ref=%q", schemaName, got)
		}
	}
}

func newTechnicalInfoCatalog(t *testing.T, upstreamURL string) (*Store, *Service, Media, Media) {
	t.Helper()
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	cfg := Config{
		ProviderName: "technical-info", UpstreamBaseURL: upstreamURL,
		UpstreamUsername: "user", UpstreamPassword: "secret", UserAgent: "TechnicalInfoTest",
		ReadToken: "read-token",
	}
	provider, err := store.EnsureProvider(t.Context(), cfg)
	if err != nil {
		_ = store.Close()
		t.Fatal(err)
	}
	movie := Media{
		ID: stableMediaID(provider.ID, ContentMovie, "quality-movie"), ProviderID: provider.ID,
		RemoteID: "quality-movie", Type: ContentMovie, CategoryRemoteID: "movies", Name: "Quality Movie",
	}
	series := Media{
		ID: stableMediaID(provider.ID, ContentSeries, "quality-series"), ProviderID: provider.ID,
		RemoteID: "quality-series", Type: ContentSeries, CategoryRemoteID: "series", Name: "Quality Series",
		LogoURL: "https://images.invalid/series.jpg", BackdropURL: "https://images.invalid/backdrop.jpg",
		Genre: "Drama",
	}
	_, err = store.ReplaceCatalog(t.Context(), provider, 1, technicalInfoCategories(provider.ID), func(writer *CatalogTx) error {
		if err := writer.UpsertMedia(t.Context(), movie); err != nil {
			return err
		}
		return writer.UpsertMedia(t.Context(), series)
	})
	if err != nil {
		_ = store.Close()
		t.Fatal(err)
	}
	loadedMovie, err := store.MediaByID(t.Context(), movie.ID)
	if err != nil || loadedMovie == nil {
		_ = store.Close()
		t.Fatalf("movie = %#v, %v", loadedMovie, err)
	}
	loadedSeries, err := store.MediaByID(t.Context(), series.ID)
	if err != nil || loadedSeries == nil {
		_ = store.Close()
		t.Fatalf("series = %#v, %v", loadedSeries, err)
	}
	service := NewService(cfg, store)
	t.Cleanup(func() {
		service.Close()
		_ = store.Close()
	})
	return store, service, *loadedMovie, *loadedSeries
}

func technicalInfoCategories(providerID int64) []Category {
	return []Category{
		{ProviderID: providerID, RemoteID: "movies", Type: ContentMovie, Name: "Movies"},
		{ProviderID: providerID, RemoteID: "series", Type: ContentSeries, Name: "Series"},
	}
}

func containsString(items []string, value string) bool {
	for _, item := range items {
		if item == value {
			return true
		}
	}
	return false
}
