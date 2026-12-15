package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"reflect"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type vodDetailFixture struct {
	store    *Store
	service  *Service
	provider Provider
	media    Media
	dbPath   string
}

func newVODDetailFixture(t *testing.T, upstreamURL string) *vodDetailFixture {
	t.Helper()
	dbPath := t.TempDir() + "/catalog.db"
	store, err := openSQLiteTestStore(dbPath, "")
	if err != nil {
		t.Fatal(err)
	}
	cfg := Config{
		ProviderName: "detail-test", UpstreamBaseURL: upstreamURL,
		UpstreamUsername: "provider-user", UpstreamPassword: "provider-secret",
		UserAgent: "DetailContractTest", ReadToken: "read-token",
	}
	provider, err := store.EnsureProvider(t.Context(), cfg)
	if err != nil {
		_ = store.Close()
		t.Fatal(err)
	}
	generation, err := store.NextGeneration(t.Context(), provider.ID)
	if err != nil {
		_ = store.Close()
		t.Fatal(err)
	}
	movie := Media{
		ID: stableMediaID(provider.ID, ContentMovie, "44"), ProviderID: provider.ID,
		RemoteID: "44", Type: ContentMovie, CategoryRemoteID: "movies",
		Name: "AR-SUBS - Lost (2004) (US)", StreamURL: "https://stream.invalid/movie/44.mp4",
		LogoURL:  "https://images.invalid/listing.jpg",
		Metadata: map[string]string{"tmdb_id": "4607", "trailer": "listing-trailer"},
	}
	_, err = store.ReplaceCatalog(t.Context(), provider, generation, []Category{{
		ProviderID: provider.ID, RemoteID: "movies", Type: ContentMovie, Name: "Movies",
	}}, func(writer *CatalogTx) error {
		return writer.UpsertMedia(t.Context(), movie)
	})
	if err != nil {
		_ = store.Close()
		t.Fatal(err)
	}
	loaded, err := store.MediaByID(t.Context(), movie.ID)
	if err != nil || loaded == nil {
		_ = store.Close()
		t.Fatalf("load movie = %#v, %v", loaded, err)
	}
	service := NewService(cfg, store)
	t.Cleanup(func() {
		service.Close()
		_ = store.Close()
	})
	provider.Generation = generation
	return &vodDetailFixture{store: store, service: service, provider: provider, media: *loaded, dbPath: dbPath}
}

func publishVODDetailMovies(t *testing.T, fixture *vodDetailFixture, count int) []Media {
	t.Helper()
	generation, err := fixture.store.NextGeneration(t.Context(), fixture.provider.ID)
	if err != nil {
		t.Fatal(err)
	}
	items := make([]Media, count)
	for index := range items {
		remoteID := fmt.Sprintf("budget-%d", index)
		items[index] = Media{
			ID: stableMediaID(fixture.provider.ID, ContentMovie, remoteID), ProviderID: fixture.provider.ID,
			RemoteID: remoteID, Type: ContentMovie, CategoryRemoteID: "movies",
			Name: "Budget Movie " + remoteID, StreamURL: "https://stream.invalid/movie/" + remoteID + ".mp4",
		}
	}
	_, err = fixture.store.ReplaceCatalog(t.Context(), fixture.provider, generation, []Category{{
		ProviderID: fixture.provider.ID, RemoteID: "movies", Type: ContentMovie, Name: "Movies",
	}}, func(writer *CatalogTx) error {
		for _, item := range items {
			if err := writer.UpsertMedia(t.Context(), item); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	fixture.provider.Generation = generation
	for index := range items {
		loaded, err := fixture.store.MediaByID(t.Context(), items[index].ID)
		if err != nil || loaded == nil {
			t.Fatalf("load budget media %d = %#v, %v", index, loaded, err)
		}
		items[index] = *loaded
	}
	return items
}

func TestMovieDetailLazilyEnrichesExistingMediaContractAndPersistsCache(t *testing.T) {
	var calls atomic.Int64
	queries := make(chan url.Values, 1)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		queries <- r.URL.Query()
		writeJSON(w, http.StatusOK, map[string]any{
			"info": map[string]any{
				"plot": "A survivor uncovers an island mystery.", "duration_secs": 5400,
				"movie_image":     "https://images.invalid/detail.jpg",
				"backdrop_path":   []string{"/lost-wide.jpg", "javascript:alert(1)"},
				"youtube_trailer": "detail_trailer", "genre": "Drama, Mystery",
				"cast": "Actor One, Actor Two", "director": "Director One",
				"release_date": "2004-09-22", "rating": 8.7,
				"tmdb_id": "4607", "imdb_id": "tt0411008",
			},
			// This must never be persisted because only allowlisted fields are normalized.
			"provider_debug": map[string]any{"username": "provider-user", "password": "provider-secret"},
		})
	}))
	defer upstream.Close()
	fixture := newVODDetailFixture(t, upstream.URL)
	handler := fixture.service.Routes()

	list := httptest.NewRecorder()
	handler.ServeHTTP(list, authenticatedRequest(http.MethodGet, "/v1/media?type=MOVIE&limit=10", ""))
	if list.Code != http.StatusOK || calls.Load() != 0 {
		t.Fatalf("list response = %d calls=%d body=%s", list.Code, calls.Load(), list.Body.String())
	}
	var listing ListResponse[Media]
	if err := json.NewDecoder(list.Body).Decode(&listing); err != nil {
		t.Fatal(err)
	}
	if len(listing.Items) != 1 || listing.Items[0].Name != fixture.media.Name ||
		listing.Items[0].Presentation.DisplayTitle != "Lost" ||
		listing.Items[0].Presentation.SubtitleHint == nil ||
		listing.Items[0].ExternalIDs["tmdb"] != "4607" {
		t.Fatalf("listing projection = %#v", listing.Items)
	}

	first := httptest.NewRecorder()
	handler.ServeHTTP(first, authenticatedRequest(http.MethodGet, "/v1/media/"+fixture.media.ID, ""))
	if first.Code != http.StatusOK || first.Header().Get(vodDetailCacheHeader) != "miss" {
		t.Fatalf("first detail = %d headers=%v body=%s", first.Code, first.Header(), first.Body.String())
	}
	query := <-queries
	if query.Get("action") != "get_vod_info" || query.Get("vod_id") != fixture.media.RemoteID ||
		query.Get("username") != "provider-user" || query.Get("password") != "provider-secret" {
		t.Fatalf("upstream detail query = %v", query)
	}
	var enriched Media
	if err := json.NewDecoder(first.Body).Decode(&enriched); err != nil {
		t.Fatal(err)
	}
	if enriched.ID != fixture.media.ID || enriched.RemoteID != fixture.media.RemoteID ||
		enriched.Name != fixture.media.Name || enriched.Presentation.DisplayTitle != "Lost" ||
		enriched.Plot != "A survivor uncovers an island mystery." || enriched.DurationMS == nil ||
		*enriched.DurationMS != 5_400_000 || enriched.LogoURL != "https://images.invalid/detail.jpg" ||
		enriched.BackdropURL != "https://image.tmdb.org/t/p/w500/lost-wide.jpg" ||
		enriched.Metadata["trailer"] != "detail_trailer" || enriched.ExternalIDs["imdb"] != "tt0411008" {
		t.Fatalf("enriched media = %#v", enriched)
	}

	second := httptest.NewRecorder()
	handler.ServeHTTP(second, authenticatedRequest(http.MethodGet, "/v1/media/"+fixture.media.ID, ""))
	if second.Code != http.StatusOK || second.Header().Get(vodDetailCacheHeader) != "hit" || calls.Load() != 1 {
		t.Fatalf("cached detail = %d headers=%v calls=%d body=%s", second.Code, second.Header(), calls.Load(), second.Body.String())
	}
	var persisted string
	if err := fixture.store.db.QueryRow(`SELECT details_json FROM vod_detail_cache WHERE media_id=?`, fixture.media.ID).Scan(&persisted); err != nil {
		t.Fatal(err)
	}
	for _, forbidden := range []string{"provider-user", "provider-secret", "provider_debug", "username", "password"} {
		if strings.Contains(persisted, forbidden) {
			t.Fatalf("normalized cache leaked non-allowlisted value %q: %s", forbidden, persisted)
		}
	}

	laterList := httptest.NewRecorder()
	handler.ServeHTTP(laterList, authenticatedRequest(http.MethodGet, "/v1/media?type=MOVIE&limit=10", ""))
	if laterList.Code != http.StatusOK || calls.Load() != 1 {
		t.Fatalf("later list = %d calls=%d body=%s", laterList.Code, calls.Load(), laterList.Body.String())
	}
	if err := json.NewDecoder(laterList.Body).Decode(&listing); err != nil {
		t.Fatal(err)
	}
	if len(listing.Items) != 1 || listing.Items[0].Plot != "A survivor uncovers an island mystery." ||
		listing.Items[0].DurationMS == nil || *listing.Items[0].DurationMS != 5_400_000 ||
		listing.Items[0].BackdropURL != "https://image.tmdb.org/t/p/w500/lost-wide.jpg" ||
		listing.Items[0].Cast != "" || listing.Items[0].Director != "" {
		t.Fatalf("cached list overlay = %#v", listing.Items)
	}
}

func TestVODListOverlayKeepsMaximumPageResponseBounded(t *testing.T) {
	runtimeMS := int64(7_200_000)
	year := 2024
	rating := 8.5
	details := VODDetails{
		Plot: strings.Repeat("synopsis ", maximumVODPlotBytes), RuntimeMS: &runtimeMS,
		PosterURL: "https://images.invalid/poster.jpg",
		BackdropURLs: []string{
			"https://images.invalid/backdrop-one.jpg", "https://images.invalid/backdrop-two.jpg",
		},
		Trailer: "trailer_key", Year: &year, Rating: &rating,
		Cast: strings.Repeat("cast ", maximumVODTextBytes), Director: strings.Repeat("director ", maximumVODTextBytes),
		Genre: strings.Repeat("genre ", maximumVODTextBytes), ReleaseDate: "2024-01-01",
		ExternalIDs: map[string]string{"tmdb": "12345", "imdb": "tt1234567"},
	}
	items := make([]Media, maximumVODDetailOverlayItems)
	for index := range items {
		items[index] = Media{ID: "movie", Type: ContentMovie, Name: "Bounded Movie", Health: Health{Status: "unknown"}}
		mergeVODListOverlay(&items[index], details)
		if len(items[index].Plot) > maximumListOverlayPlotBytes || items[index].Cast != "" ||
			items[index].Director != "" || items[index].Genre != "" || items[index].ReleaseDate != "" {
			t.Fatalf("list overlay %d was not compact: %#v", index, items[index])
		}
	}
	payload, err := json.Marshal(ListResponse[Media]{Items: items})
	if err != nil {
		t.Fatal(err)
	}
	if len(payload) > 2<<20 {
		t.Fatalf("maximum overlaid page encoded %d bytes, want <= 2 MiB", len(payload))
	}
}

func readMovieDetail(t *testing.T, fixture *vodDetailFixture) (*httptest.ResponseRecorder, Media) {
	t.Helper()
	response := httptest.NewRecorder()
	fixture.service.Routes().ServeHTTP(response, authenticatedRequest(http.MethodGet, "/v1/media/"+fixture.media.ID, ""))
	var media Media
	if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &media) != nil {
		t.Fatalf("detail = %d headers=%v body=%s", response.Code, response.Header(), response.Body.String())
	}
	return response, media
}

func TestMovieDetailServesStaleCacheAndLeavesFailedRefreshToDurableQueue(t *testing.T) {
	var calls atomic.Int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		http.Error(w, "temporary provider failure", http.StatusBadGateway)
	}))
	defer upstream.Close()
	fixture := newVODDetailFixture(t, upstream.URL)
	if _, err := fixture.store.PutVODDetails(t.Context(), fixture.media, VODDetails{Plot: "Cached plot"},
		time.Now().Add(-2*time.Hour), time.Hour, 24*time.Hour); err != nil {
		t.Fatal(err)
	}

	response, media := readMovieDetail(t, fixture)
	if response.Header().Get(vodDetailCacheHeader) != "stale" ||
		response.Header().Get("Warning") != revalidatingVODWarning ||
		media.Plot != "Cached plot" || media.ID != fixture.media.ID {
		t.Fatalf("stale detail headers=%v media=%#v", response.Header(), media)
	}
	waitForProviderRefreshes(t, &fixture.service.vodDetailRefreshes)
	if calls.Load() != 1 {
		t.Fatalf("background refresh calls=%d", calls.Load())
	}
	dueAt, priority, _ := technicalInfoQueueRow(t, fixture.store, fixture.media.ID)
	if dueAt > time.Now().UnixMilli() || priority != providerRefreshRetryPriority {
		t.Fatalf("failed revalidation queue row due_at=%d priority=%d", dueAt, priority)
	}
	for range 3 {
		response, media = readMovieDetail(t, fixture)
		if response.Header().Get(vodDetailCacheHeader) != "stale" || media.Plot != "Cached plot" {
			t.Fatalf("repeat stale detail headers=%v media=%#v", response.Header(), media)
		}
	}
	waitForProviderRefreshes(t, &fixture.service.vodDetailRefreshes)
	if calls.Load() != 1 {
		t.Fatalf("reads retried a failing provider %d times; the durable queue owns retries", calls.Load()-1)
	}
}

func TestMovieDetailServesStaleCacheWithoutWaitingAndRefreshesInBackground(t *testing.T) {
	var calls atomic.Int64
	started := make(chan struct{}, 4)
	release := make(chan struct{})
	var releaseOnce sync.Once
	unblock := func() { releaseOnce.Do(func() { close(release) }) }
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		started <- struct{}{}
		select {
		case <-release:
		case <-r.Context().Done():
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"plot": "Refreshed plot"}})
	}))
	defer upstream.Close()
	defer unblock()
	fixture := newVODDetailFixture(t, upstream.URL)
	fixture.service.vodDetailTimeout = 5 * time.Second
	if _, err := fixture.store.PutVODDetails(t.Context(), fixture.media, VODDetails{Plot: "Yesterday's plot"},
		time.Now().Add(-25*time.Hour), 24*time.Hour, 30*24*time.Hour); err != nil {
		t.Fatal(err)
	}

	for index := range 3 {
		requestStarted := time.Now()
		response, media := readMovieDetail(t, fixture)
		if elapsed := time.Since(requestStarted); elapsed > time.Second {
			t.Fatalf("read %d waited %s on a hanging provider", index, elapsed)
		}
		if response.Header().Get(vodDetailCacheHeader) != "stale" || media.Plot != "Yesterday's plot" {
			t.Fatalf("read %d headers=%v media=%#v", index, response.Header(), media)
		}
		if index == 0 {
			select {
			case <-started:
			case <-time.After(5 * time.Second):
				t.Fatal("background detail refresh did not start")
			}
		}
	}
	if calls.Load() != 1 {
		t.Fatalf("stale reads made %d provider calls, want one", calls.Load())
	}
	unblock()
	waitForProviderRefreshes(t, &fixture.service.vodDetailRefreshes)
	response, media := readMovieDetail(t, fixture)
	if response.Header().Get(vodDetailCacheHeader) != "hit" || response.Header().Get("Warning") != "" ||
		media.Plot != "Refreshed plot" || calls.Load() != 1 {
		t.Fatalf("refreshed detail headers=%v media=%#v calls=%d", response.Header(), media, calls.Load())
	}
}

func TestMovieDetailWithoutCacheStillWaitsForProvider(t *testing.T) {
	started := make(chan struct{}, 1)
	release := make(chan struct{})
	var releaseOnce sync.Once
	unblock := func() { releaseOnce.Do(func() { close(release) }) }
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		started <- struct{}{}
		select {
		case <-release:
		case <-r.Context().Done():
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"plot": "First plot"}})
	}))
	defer upstream.Close()
	defer unblock()
	fixture := newVODDetailFixture(t, upstream.URL)
	done := make(chan *httptest.ResponseRecorder, 1)
	go func() {
		recorder := httptest.NewRecorder()
		fixture.service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+fixture.media.ID, ""))
		done <- recorder
	}()
	select {
	case <-started:
	case <-time.After(5 * time.Second):
		t.Fatal("uncached detail did not reach the provider")
	}
	select {
	case response := <-done:
		t.Fatalf("uncached detail answered before the provider: %d %v", response.Code, response.Header())
	case <-time.After(100 * time.Millisecond):
	}
	unblock()
	var response *httptest.ResponseRecorder
	select {
	case response = <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("uncached detail did not complete")
	}
	var media Media
	if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &media) != nil ||
		response.Header().Get(vodDetailCacheHeader) != "miss" || media.Plot != "First plot" {
		t.Fatalf("uncached detail = %d headers=%v body=%s", response.Code, response.Header(), response.Body.String())
	}
}

func TestMovieDetailDelayedCacheMissUsesCompletedFill(t *testing.T) {
	var calls atomic.Int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"plot": "Updated plot"}})
	}))
	defer upstream.Close()
	f := newVODDetailFixture(t, upstream.URL)

	// A second caller completes its fetch between this caller's cache miss
	// and admission as the next leader for the same movie and source.
	if _, err := f.store.PutVODDetails(t.Context(), f.media, VODDetails{Plot: "Completed fill"},
		time.Now(), time.Hour, 24*time.Hour); err != nil {
		t.Fatal(err)
	}
	entry, err := f.service.refreshVODDetailsWithSlots(t.Context(), f.media, f.service.vodDetailFetchSlots, true)
	if err != nil || entry.Details.Plot != "Completed fill" || calls.Load() != 0 {
		t.Fatalf("delayed miss: plot=%q calls=%d err=%v", entry.Details.Plot, calls.Load(), err)
	}
	entry, err = f.service.refreshVODDetailsInBatch(t.Context(), f.media)
	if err != nil || entry.Details.Plot != "Updated plot" || calls.Load() != 1 {
		t.Fatalf("explicit refresh: plot=%q calls=%d err=%v", entry.Details.Plot, calls.Load(), err)
	}
}

func TestMovieDetailSingleflightCoalescesConcurrentFocusRequests(t *testing.T) {
	var calls atomic.Int64
	release := make(chan struct{})
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		<-release
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"plot": "One request"}})
	}))
	defer upstream.Close()
	fixture := newVODDetailFixture(t, upstream.URL)
	fixture.service.vodDetailTimeout = 2 * time.Second
	handler := fixture.service.Routes()

	const requestCount = 12
	start := make(chan struct{})
	results := make(chan *httptest.ResponseRecorder, requestCount)
	var wait sync.WaitGroup
	for range requestCount {
		wait.Add(1)
		go func() {
			defer wait.Done()
			<-start
			recorder := httptest.NewRecorder()
			handler.ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+fixture.media.ID, ""))
			results <- recorder
		}()
	}
	close(start)
	deadline := time.After(time.Second)
	for calls.Load() == 0 {
		select {
		case <-deadline:
			t.Fatal("upstream detail request did not start")
		default:
			time.Sleep(time.Millisecond)
		}
	}
	close(release)
	wait.Wait()
	close(results)
	for response := range results {
		if response.Code != http.StatusOK {
			t.Fatalf("concurrent detail = %d: %s", response.Code, response.Body.String())
		}
	}
	if calls.Load() != 1 {
		t.Fatalf("upstream calls = %d, want 1", calls.Load())
	}
}

func TestVODDetailFetchesAcrossDistinctMediaRespectGlobalConcurrencyBudget(t *testing.T) {
	var calls atomic.Int64
	var active atomic.Int64
	var maximumActive atomic.Int64
	release := make(chan struct{})
	var releaseOnce sync.Once
	releaseAll := func() { releaseOnce.Do(func() { close(release) }) }
	defer releaseAll()
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		current := active.Add(1)
		for {
			observed := maximumActive.Load()
			if current <= observed || maximumActive.CompareAndSwap(observed, current) {
				break
			}
		}
		defer active.Add(-1)
		<-release
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"plot": "Budgeted result"}})
	}))
	defer upstream.Close()
	fixture := newVODDetailFixture(t, upstream.URL)
	fixture.service.vodDetailTimeout = 2 * time.Second
	items := publishVODDetailMovies(t, fixture, 7)

	results := make(chan error, len(items))
	for _, item := range items {
		item := item
		go func() {
			_, err := fixture.service.refreshVODDetails(context.Background(), item)
			results <- err
		}()
	}
	waitForVODDetailCalls(t, &calls, maximumConcurrentVODDetailFetches)
	time.Sleep(20 * time.Millisecond)
	if calls.Load() != maximumConcurrentVODDetailFetches || maximumActive.Load() > maximumConcurrentVODDetailFetches {
		t.Fatalf("before release calls=%d max_active=%d, budget=%d", calls.Load(), maximumActive.Load(), maximumConcurrentVODDetailFetches)
	}
	releaseAll()
	for range items {
		if err := <-results; err != nil {
			t.Fatalf("budgeted detail refresh = %v", err)
		}
	}
	if calls.Load() != int64(len(items)) || maximumActive.Load() > maximumConcurrentVODDetailFetches {
		t.Fatalf("calls=%d max_active=%d, want calls=%d max<=%d", calls.Load(), maximumActive.Load(), len(items), maximumConcurrentVODDetailFetches)
	}
}

func TestVODDetailQueueTimeoutKeepsStaleResponseWithoutStartingUpstream(t *testing.T) {
	var calls atomic.Int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"plot": "Unexpected"}})
	}))
	defer upstream.Close()
	fixture := newVODDetailFixture(t, upstream.URL)
	fixture.service.vodDetailTimeout = time.Second
	if _, err := fixture.store.PutVODDetails(t.Context(), fixture.media, VODDetails{Plot: "Queue fallback"},
		time.Now().Add(-2*time.Hour), time.Hour, 24*time.Hour); err != nil {
		t.Fatal(err)
	}
	for range maximumConcurrentVODDetailFetches {
		fixture.service.vodDetailFetchSlots <- struct{}{}
	}
	defer func() {
		for range maximumConcurrentVODDetailFetches {
			<-fixture.service.vodDetailFetchSlots
		}
	}()

	started := time.Now()
	response, media := readMovieDetail(t, fixture)
	if response.Header().Get(vodDetailCacheHeader) != "stale" || media.Plot != "Queue fallback" {
		t.Fatalf("queued fallback headers=%v media=%#v", response.Header(), media)
	}
	if elapsed := time.Since(started); elapsed >= fixture.service.vodDetailTimeout {
		t.Fatalf("stale detail waited %s for a fetch slot", elapsed)
	}
	// The background refresh times out in the queue without reaching the provider.
	waitForProviderRefreshes(t, &fixture.service.vodDetailRefreshes)
	if calls.Load() != 0 {
		t.Fatalf("queued refresh reached the provider %d times", calls.Load())
	}
}

func TestVODDetailSingleflightCanceledCallerDoesNotPoisonLiveWaiter(t *testing.T) {
	var calls atomic.Int64
	started := make(chan struct{})
	release := make(chan struct{})
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		if calls.Add(1) == 1 {
			close(started)
		}
		<-release
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"plot": "Shared result"}})
	}))
	defer upstream.Close()
	fixture := newVODDetailFixture(t, upstream.URL)
	fixture.service.vodDetailTimeout = 2 * time.Second

	leaderContext, cancelLeader := context.WithCancel(context.Background())
	leaderResult := make(chan error, 1)
	go func() {
		_, err := fixture.service.refreshVODDetails(leaderContext, fixture.media)
		leaderResult <- err
	}()
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("shared upstream request did not start")
	}
	cancelLeader()
	if err := <-leaderResult; !errors.Is(err, context.Canceled) {
		t.Fatalf("canceled leader error = %v", err)
	}

	type detailResult struct {
		entry cachedVODDetails
		err   error
	}
	waiterResult := make(chan detailResult, 1)
	go func() {
		entry, err := fixture.service.refreshVODDetails(context.Background(), fixture.media)
		waiterResult <- detailResult{entry: entry, err: err}
	}()
	// Keep the provider request open long enough for the waiter to join the
	// in-flight call. The cancellation above must not have removed that call.
	time.Sleep(10 * time.Millisecond)
	close(release)
	result := <-waiterResult
	if result.err != nil || result.entry.Details.Plot != "Shared result" {
		t.Fatalf("live waiter result = %#v, %v", result.entry, result.err)
	}
	if calls.Load() != 1 {
		t.Fatalf("upstream calls = %d, want 1", calls.Load())
	}
}

func TestVODDetailSingleflightSeparatesRepurposedCatalogSource(t *testing.T) {
	var calls atomic.Int64
	release := make(chan struct{})
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		<-release
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"plot": "Versioned result"}})
	}))
	defer upstream.Close()
	fixture := newVODDetailFixture(t, upstream.URL)
	fixture.service.vodDetailTimeout = 2 * time.Second

	oldResult := make(chan error, 1)
	go func() {
		_, err := fixture.service.refreshVODDetails(context.Background(), fixture.media)
		oldResult <- err
	}()
	waitForVODDetailCalls(t, &calls, 1)

	generation, err := fixture.store.NextGeneration(t.Context(), fixture.provider.ID)
	if err != nil {
		t.Fatal(err)
	}
	repurposed := fixture.media
	repurposed.Name = "Repurposed Movie"
	repurposed.StreamURL = "https://stream.invalid/movie/44-new.mp4"
	_, err = fixture.store.ReplaceCatalog(t.Context(), fixture.provider, generation, []Category{{
		ProviderID: fixture.provider.ID, RemoteID: "movies", Type: ContentMovie, Name: "Movies",
	}}, func(writer *CatalogTx) error { return writer.UpsertMedia(t.Context(), repurposed) })
	if err != nil {
		t.Fatal(err)
	}
	current, err := fixture.store.MediaByID(t.Context(), fixture.media.ID)
	if err != nil || current == nil || current.SourceHash == fixture.media.SourceHash {
		t.Fatalf("current source = %#v, %v", current, err)
	}
	currentResult := make(chan error, 1)
	go func() {
		_, err := fixture.service.refreshVODDetails(context.Background(), *current)
		currentResult <- err
	}()
	waitForVODDetailCalls(t, &calls, 2)
	close(release)
	if err := <-currentResult; err != nil {
		t.Fatalf("current source refresh = %v", err)
	}
	<-oldResult // Either a source-mismatch miss or the current cache is safe.
	if calls.Load() != 2 {
		t.Fatalf("source-versioned upstream calls = %d, want 2", calls.Load())
	}
}

func waitForVODDetailCalls(t *testing.T, calls *atomic.Int64, want int64) {
	t.Helper()
	deadline := time.After(time.Second)
	for calls.Load() < want {
		select {
		case <-deadline:
			t.Fatalf("upstream calls = %d, want at least %d", calls.Load(), want)
		default:
			time.Sleep(time.Millisecond)
		}
	}
}

func TestVODDetailCacheMissesAfterCatalogSourceChangeAndRejectsEmptyDetails(t *testing.T) {
	fixture := newVODDetailFixture(t, "http://example.invalid")
	if _, err := fixture.store.PutVODDetails(t.Context(), fixture.media, VODDetails{Plot: "Old offer"},
		time.Now(), time.Hour, 24*time.Hour); err != nil {
		t.Fatal(err)
	}
	if cached, err := fixture.store.CachedVODDetails(t.Context(), fixture.media.ID, fixture.media.SourceHash, time.Now()); err != nil || cached == nil {
		t.Fatalf("initial cache = %#v, %v", cached, err)
	}

	generation, err := fixture.store.NextGeneration(t.Context(), fixture.provider.ID)
	if err != nil {
		t.Fatal(err)
	}
	repurposed := fixture.media
	repurposed.Name = "A Different Movie"
	repurposed.StreamURL = "https://stream.invalid/movie/44-repurposed.mp4"
	_, err = fixture.store.ReplaceCatalog(t.Context(), fixture.provider, generation, []Category{{
		ProviderID: fixture.provider.ID, RemoteID: "movies", Type: ContentMovie, Name: "Movies",
	}}, func(writer *CatalogTx) error { return writer.UpsertMedia(t.Context(), repurposed) })
	if err != nil {
		t.Fatal(err)
	}
	changed, err := fixture.store.MediaByID(t.Context(), fixture.media.ID)
	if err != nil || changed == nil || changed.SourceHash == fixture.media.SourceHash {
		t.Fatalf("repurposed media = %#v, %v", changed, err)
	}
	if cached, err := fixture.store.CachedVODDetails(t.Context(), fixture.media.ID, fixture.media.SourceHash, time.Now()); err != nil || cached != nil {
		t.Fatalf("cache after source change = %#v, %v", cached, err)
	}
	if _, err := fixture.store.PutVODDetails(t.Context(), *changed, VODDetails{Plot: "New offer"},
		time.Now(), time.Hour, 24*time.Hour); err != nil {
		t.Fatal(err)
	}
	oldOverlay, err := fixture.store.CachedVODDetailsForMedia(t.Context(), []vodDetailCacheTarget{{
		MediaID: fixture.media.ID, SourceHash: fixture.media.SourceHash,
	}}, time.Now())
	if err != nil || len(oldOverlay) != 0 {
		t.Fatalf("old-source list overlay = %#v, %v", oldOverlay, err)
	}
	newOverlay, err := fixture.store.CachedVODDetailsForMedia(t.Context(), []vodDetailCacheTarget{{
		MediaID: changed.ID, SourceHash: changed.SourceHash,
	}}, time.Now())
	if err != nil || newOverlay[changed.ID].Details.Plot != "New offer" {
		t.Fatalf("new-source list overlay = %#v, %v", newOverlay, err)
	}
	if _, err := fixture.store.PutVODDetails(t.Context(), *changed, VODDetails{}, time.Now(), time.Hour, 24*time.Hour); !errors.Is(err, ErrEmptyVODDetails) {
		t.Fatalf("empty cache write error = %v", err)
	}
}

func TestVODDetailCacheIsDurableAndCascadesWithItsOffer(t *testing.T) {
	fixture := newVODDetailFixture(t, "http://example.invalid")
	if _, err := fixture.store.PutVODDetails(t.Context(), fixture.media, VODDetails{Plot: "Durable plot"},
		time.Now(), time.Hour, 24*time.Hour); err != nil {
		t.Fatal(err)
	}
	secondStore, err := openSQLiteTestStore(fixture.dbPath, "")
	if err != nil {
		t.Fatal(err)
	}
	defer secondStore.Close()
	entry, err := secondStore.CachedVODDetails(t.Context(), fixture.media.ID, fixture.media.SourceHash, time.Now())
	if err != nil || entry == nil || entry.Details.Plot != "Durable plot" {
		t.Fatalf("durable cache = %#v, %v", entry, err)
	}
	if _, err := secondStore.db.ExecContext(t.Context(), `DELETE FROM media WHERE id=?`, fixture.media.ID); err != nil {
		t.Fatal(err)
	}
	var cacheRows int
	if err := secondStore.db.QueryRowContext(t.Context(), `
		SELECT COUNT(*) FROM vod_detail_cache WHERE media_id=?
	`, fixture.media.ID).Scan(&cacheRows); err != nil || cacheRows != 0 {
		t.Fatalf("cache rows after media delete = %d, %v", cacheRows, err)
	}
}

func TestXtreamVODDetailsRejectsEmptyResponseAndBoundsUntrustedFields(t *testing.T) {
	responses := []string{
		`{}`,
		`{"info":{"plot":"usable","duration_secs":999999,"movie_image":"https://images.invalid/private.jpg?access_token=secret","backdrop_path":["https://images.invalid/one.jpg","https://images.invalid/one.jpg","https://images.invalid/private.jpg?token=secret","javascript:alert(1)"],"youtube_trailer":"javascript:alert(1)","year":2500,"rating":42,"tmdb_id":"1396"}}`,
	}
	var index atomic.Int64
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(responses[index.Add(1)-1]))
	}))
	defer server.Close()
	client := NewXtreamClient(Config{UpstreamBaseURL: server.URL})

	if _, err := client.VODDetails(t.Context(), "empty"); err == nil ||
		upstreamFailureDetails(err).Kind != upstreamFailureInvalidResponse {
		t.Fatalf("empty response error = %v", err)
	}
	details, err := client.VODDetails(t.Context(), "bounded")
	if err != nil {
		t.Fatal(err)
	}
	if details.Plot != "usable" || details.RuntimeMS != nil || details.PosterURL != "" ||
		!reflect.DeepEqual(details.BackdropURLs, []string{"https://images.invalid/one.jpg"}) ||
		details.Trailer != "" || details.Year != nil || details.Rating != nil || details.ExternalIDs["tmdb"] != "1396" {
		t.Fatalf("bounded details = %#v", details)
	}
}

func TestTMDBCanonicalLinkingKeepsOfferMediaIDsAndProgressIndependent(t *testing.T) {
	fixture := newSnapshotFixture(t)
	first := snapshotMovie("tmdb-first", "Shared Work EN", "Drama", 2024, 8, fixture.now)
	first.Metadata = map[string]string{"tmdb_id": "12345"}
	second := snapshotMovie("tmdb-second", "AR-SUBS - Shared Work", "Drama", 2024, 8, fixture.now)
	second.Metadata = map[string]string{"tmdb_id": "12345"}
	fixture.publishMedia(t, []Media{first, second})

	firstID := stableMediaID(fixture.provider.ID, ContentMovie, first.RemoteID)
	secondID := stableMediaID(fixture.provider.ID, ContentMovie, second.RemoteID)
	firstOffer, err := fixture.store.IndexCatalogOffering(t.Context(), recommendationOfferingInput(
		fixture.provider.ID, firstID, first.Metadata, fixture.now,
	))
	if err != nil {
		t.Fatal(err)
	}
	secondOffer, err := fixture.store.IndexCatalogOffering(t.Context(), recommendationOfferingInput(
		fixture.provider.ID, secondID, second.Metadata, fixture.now,
	))
	if err != nil {
		t.Fatal(err)
	}
	if firstOffer.WorkID != secondOffer.WorkID || firstOffer.MediaID != firstID || secondOffer.MediaID != secondID ||
		firstOffer.MediaID == secondOffer.MediaID {
		t.Fatalf("canonical offers = first %#v second %#v", firstOffer, secondOffer)
	}
	for index, mediaID := range []string{firstID, secondID} {
		state, applied, err := fixture.store.PutProgress(t.Context(), mediaID, ProgressMutationRequest{
			PositionMS: int64(index+1) * 1_000, DurationMS: 100_000,
			PlayedAt: fixture.now.Add(time.Duration(index) * time.Minute), EventID: "tmdb-progress-" + mediaID,
		})
		if err != nil || !applied || state.MediaID != mediaID {
			t.Fatalf("progress %s = %#v applied=%t err=%v", mediaID, state, applied, err)
		}
	}
	var distinctMediaIDs int
	if err := fixture.store.db.QueryRow(`
		SELECT COUNT(DISTINCT media_id) FROM playback_progress WHERE media_id IN (?, ?)
	`, firstID, secondID).Scan(&distinctMediaIDs); err != nil {
		t.Fatal(err)
	}
	if distinctMediaIDs != 2 {
		t.Fatalf("offer progress collapsed to %d media IDs", distinctMediaIDs)
	}
}
