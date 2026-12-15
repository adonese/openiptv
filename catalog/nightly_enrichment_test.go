package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

func TestNightlyWarmCachesOneSeriesQueuesProbesAndKeepsProgress(t *testing.T) {
	var calls atomic.Int32
	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.URL.Query().Get("action") != "get_series_info" {
			t.Error("overnight warm fetched non-series metadata")
		}
		writeJSON(w, 200, map[string]any{"episodes": map[string]any{"1": []any{map[string]any{"id": "overnight-one", "episode_num": 1, "title": "One", "container_extension": "mp4"}}}})
	}))
	defer provider.Close()
	store, service, _, series := newTechnicalInfoCatalog(t, provider.URL)
	service.mediaSegments = &MediaSegmentPipeline{store: store, now: time.Now}
	service.cfg.StreamProbes.Window = probecontract.DailyWindow{Timezone: "Asia/Dubai", EndHour: 6}
	tomorrow := time.Now().UTC().Add(24 * time.Hour)
	now := time.Date(tomorrow.Year(), tomorrow.Month(), tomorrow.Day(), 20, 0, 0, 0, time.UTC)
	result, err := service.warmNextSeries(t.Context(), now)
	if err != nil || result.Refreshed != 1 || calls.Load() != 1 {
		t.Fatalf("warm=%+v calls=%d err=%v", result, calls.Load(), err)
	}
	cached, complete, err := store.StaleEpisodesForSeries(t.Context(), series.ID, series.SourceHash)
	if err != nil || !complete || len(cached) != 1 || cached[0].StreamURL == "" {
		t.Fatalf("cache complete=%t count=%d err=%v", complete, len(cached), err)
	}
	var jobs int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM stream_probe_jobs`).Scan(&jobs); err != nil {
		t.Fatal(err)
	}
	if jobs != 1 {
		t.Fatalf("probe jobs=%d", jobs)
	}
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM workflow_jobs WHERE job_type=?`, MediaSegmentResolveWorkflowJobType).Scan(&jobs); err != nil {
		t.Fatal(err)
	}
	if jobs != 1 {
		t.Fatalf("overnight warming must enqueue segment work without a foreground read: jobs=%d", jobs)
	}
	result, err = service.warmNextSeries(t.Context(), now)
	if err != nil || result.Attempted != 0 || calls.Load() != 1 {
		t.Fatalf("same series re-fetched instead of retaining progress: %+v %v", result, err)
	}
	closed := now.Add(6 * time.Hour)
	result, err = service.warmNextSeries(t.Context(), closed)
	if err != nil || result.WindowOpen || calls.Load() != 1 {
		t.Fatalf("outside-window work: %+v %v", result, err)
	}
}

func TestNightlyWarmFailureBacksOff(t *testing.T) {
	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(502) }))
	defer provider.Close()
	store, service, _, series := newTechnicalInfoCatalog(t, provider.URL)
	// Keep the real date for backoff assertions, while opening today's whole day.
	service.cfg.StreamProbes.Window = probecontract.DailyWindow{Timezone: "UTC", EndHour: 24}
	now := time.Now().UTC()
	result, err := service.warmNextSeries(t.Context(), now)
	if err != nil || result.Failed != 1 {
		t.Fatalf("result=%+v err=%v", result, err)
	}
	var due int64
	var attempts int
	if err := store.db.QueryRow(`SELECT due_at, attempt_count FROM technical_info_refresh_queue WHERE media_id=?`, series.ID).Scan(&due, &attempts); err != nil {
		t.Fatal(err)
	}
	if attempts != 1 || due < now.Add(29*time.Minute).UnixMilli() {
		t.Fatalf("attempts=%d due=%d", attempts, due)
	}
	result, err = service.warmNextSeries(t.Context(), time.Now())
	if err != nil || result.Attempted != 0 {
		t.Fatalf("retried before due: %+v %v", result, err)
	}
}

func TestNightlyHTTPGatesWarmAndClaimOutsideWindow(t *testing.T) {
	store, service, _, series := newTechnicalInfoCatalog(t, "http://example.invalid")
	service.cfg.StreamProbes.Enabled = true
	service.cfg.AdminToken = "nightly-test"
	hour := (time.Now().UTC().Hour() + 2) % 24
	service.cfg.StreamProbes.Window = probecontract.DailyWindow{Timezone: "UTC", StartHour: hour, EndHour: hour + 1}
	if err := store.CacheEpisodes(t.Context(), series, []Episode{{ID: "1:episode:overnight", ProviderID: series.ProviderID, SeriesRemoteID: series.RemoteID, Name: "One", StreamURL: "https://example.invalid/one.mp4"}}); err != nil {
		t.Fatal(err)
	}
	if _, err := store.RequestSeriesStreamProbes(t.Context(), []Media{series}, 0, time.Now()); err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{"warm", "warm-movie", "claim"} {
		body := "{}"
		if path == "claim" {
			body = `{"worker_id":"test","limit":1,"lease_seconds":300}`
		}
		r := httptest.NewRequest(http.MethodPost, "/internal/v1/stream-probes/"+path, strings.NewReader(body))
		r.RemoteAddr = "127.0.0.1:30000"
		r.Header.Set("Authorization", "Bearer "+probecontract.DeriveToken(service.cfg.AdminToken))
		w := httptest.NewRecorder()
		service.Routes().ServeHTTP(w, r)
		if w.Code != 200 {
			t.Fatalf("%s status=%d body=%s", path, w.Code, w.Body.String())
		}
		if path == "claim" {
			var response probecontract.ClaimResponse
			if err := json.Unmarshal(w.Body.Bytes(), &response); err != nil || len(response.Jobs) != 0 {
				t.Fatalf("outside-window claim: %s", w.Body.String())
			}
		} else {
			var response probecontract.WarmResponse
			if err := json.Unmarshal(w.Body.Bytes(), &response); err != nil || response.WindowOpen || response.Attempted != 0 {
				t.Fatalf("outside-window warm: %s", w.Body.String())
			}
		}
	}
}

func TestNightlyMovieWarmPersistsDetailsWithoutSeriesOrVideoWork(t *testing.T) {
	var calls atomic.Int32
	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.URL.Query().Get("action") != "get_vod_info" {
			t.Error("movie warm opened something other than movie metadata")
		}
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"plot": "Warmed movie plot", "duration_secs": 5400, "cast": "Actor One"}})
	}))
	defer provider.Close()
	store, service, movie, _ := newTechnicalInfoCatalog(t, provider.URL)
	service.cfg.StreamProbes.Window = probecontract.DailyWindow{Timezone: "UTC", EndHour: 24}
	result, err := service.warmNextMovie(t.Context(), time.Now(), probecontract.MovieWarmRequest{})
	if err != nil || result.Attempted != 1 || result.Refreshed != 1 || result.Failed != 0 {
		t.Fatalf("warm=%+v err=%v", result, err)
	}
	entry, err := store.CachedVODDetails(t.Context(), movie.ID, movie.SourceHash, time.Now())
	if err != nil || entry == nil || entry.Details.Plot != "Warmed movie plot" {
		t.Fatalf("cached details=%+v err=%v", entry, err)
	}
	result, err = service.warmNextMovie(t.Context(), time.Now(), probecontract.MovieWarmRequest{})
	if err != nil || result.Attempted != 0 || calls.Load() != 1 {
		t.Fatalf("repeated completed work: result=%+v calls=%d err=%v", result, calls.Load(), err)
	}
	response := httptest.NewRecorder()
	service.Routes().ServeHTTP(response, authenticatedRequest(http.MethodGet, "/v1/media/"+movie.ID, ""))
	if response.Code != 200 || response.Header().Get(vodDetailCacheHeader) != "hit" || calls.Load() != 1 {
		t.Fatalf("foreground did not use warm cache: status=%d headers=%v calls=%d", response.Code, response.Header(), calls.Load())
	}
	var probes int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM stream_probe_jobs`).Scan(&probes); err != nil || probes != 0 {
		t.Fatalf("movie warming queued video probes=%d err=%v", probes, err)
	}
}

func TestNightlyMovieFailureBacksOff(t *testing.T) {
	var calls atomic.Int32
	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		w.WriteHeader(http.StatusBadGateway)
	}))
	defer provider.Close()
	store, service, movie, _ := newTechnicalInfoCatalog(t, provider.URL)
	service.cfg.StreamProbes.Window = probecontract.DailyWindow{Timezone: "UTC", EndHour: 24}
	now := time.Now()
	result, err := service.warmNextMovie(t.Context(), now, probecontract.MovieWarmRequest{})
	if err != nil || result.Failed != 1 || result.Refreshed != 0 {
		t.Fatalf("result=%+v err=%v", result, err)
	}
	var attempts int
	var due int64
	if err := store.db.QueryRow(`SELECT attempt_count, due_at FROM technical_info_refresh_queue WHERE media_id=?`, movie.ID).Scan(&attempts, &due); err != nil {
		t.Fatal(err)
	}
	if attempts != 1 || due < now.Add(29*time.Minute).UnixMilli() {
		t.Fatalf("attempts=%d due=%d", attempts, due)
	}
	result, err = service.warmNextMovie(t.Context(), time.Now(), probecontract.MovieWarmRequest{})
	if err != nil || result.Attempted != 0 || calls.Load() != 1 {
		t.Fatalf("ignored backoff: %+v calls=%d err=%v", result, calls.Load(), err)
	}
}

func TestNightlyMovieBudgetDoesNotExtendForegroundBudget(t *testing.T) {
	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-r.Context().Done():
			return
		case <-time.After(80 * time.Millisecond):
			writeJSON(w, 200, map[string]any{"info": map[string]any{"plot": "Slow metadata"}})
		}
	}))
	defer provider.Close()
	_, service, movie, _ := newTechnicalInfoCatalog(t, provider.URL)
	service.vodDetailTimeout = 20 * time.Millisecond
	service.cfg.StreamProbes.Window = probecontract.DailyWindow{Timezone: "UTC", EndHour: 24}
	if _, err := service.refreshVODDetails(t.Context(), movie); err == nil {
		t.Fatal("foreground exceeded its configured budget")
	}
	result, err := service.warmNextMovie(t.Context(), time.Now(), probecontract.MovieWarmRequest{})
	if err != nil || result.Refreshed != 1 || service.vodDetailTimeout != 20*time.Millisecond {
		t.Fatalf("overnight budget=%+v err=%v foreground=%s", result, err, service.vodDetailTimeout)
	}
}

func TestMovieWarmCutoffCancelsProviderAndPreservesQueue(t *testing.T) {
	started := make(chan struct{})
	stopped := make(chan struct{})
	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		close(started)
		<-r.Context().Done()
		close(stopped)
	}))
	defer provider.Close()
	store, service, movie, _ := newTechnicalInfoCatalog(t, provider.URL)
	service.cfg.StreamProbes.Window = probecontract.DailyWindow{Timezone: "UTC", EndHour: 24}
	// Simulate the last fraction of a second before the nightly cutoff.
	day := time.Now().UTC().Add(24 * time.Hour)
	now := time.Date(day.Year(), day.Month(), day.Day(), 23, 59, 59, 850_000_000, time.UTC)
	_, err := service.warmNextMovie(t.Context(), now, probecontract.MovieWarmRequest{})
	if err == nil {
		t.Fatal("cutoff did not cancel the movie fetch")
	}
	select {
	case <-started:
	default:
		t.Fatal("provider was never called")
	}
	select {
	case <-stopped:
	case <-time.After(time.Second):
		t.Fatal("provider request outlived the nightly window")
	}
	var cached, attempts int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM vod_detail_cache`).Scan(&cached); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRow(`SELECT attempt_count FROM technical_info_refresh_queue WHERE media_id=?`, movie.ID).Scan(&attempts); err != nil {
		t.Fatal(err)
	}
	if cached != 0 || attempts != 0 || service.vodDetailBatchRunning.Load() || len(service.vodDetailBatchSlots) != 0 {
		t.Fatalf("cutoff left late writes, retry penalty, or held slots: cached=%d attempts=%d", cached, attempts)
	}
}

func TestMovieWarmSharesBackgroundLockAndManualDeadline(t *testing.T) {
	_, service, _, _ := newTechnicalInfoCatalog(t, "http://example.invalid")
	now := time.Now()
	hour := (now.UTC().Hour() + 2) % 24
	service.cfg.StreamProbes.Window = probecontract.DailyWindow{Timezone: "UTC", StartHour: hour, EndHour: hour + 1}
	manual := probecontract.MovieWarmRequest{RunUntil: now.Add(time.Minute)}
	for _, running := range []*atomic.Bool{&service.syncRunning, &service.vodDetailBatchRunning} {
		running.Store(true)
		result, err := service.warmNextMovie(t.Context(), now, manual)
		running.Store(false)
		if err != nil || !result.Busy || !result.WindowOpen || result.Attempted != 0 {
			t.Fatalf("manual work bypassed background lock: %+v %v", result, err)
		}
	}
	for _, request := range []probecontract.MovieWarmRequest{{}, {RunUntil: now.Add(-time.Second)}} {
		result, err := service.warmNextMovie(t.Context(), now, request)
		if err != nil || result.WindowOpen || result.Attempted != 0 {
			t.Fatalf("work outside permitted window: %+v %v", result, err)
		}
	}
	if _, err := service.warmNextMovie(context.Background(), now, probecontract.MovieWarmRequest{RunUntil: now.Add(time.Hour)}); err == nil {
		t.Fatal("unbounded manual window accepted")
	}
}

func TestMovieWarmHTTPRequiresPrivateWorkerAuth(t *testing.T) {
	_, service, _, _ := newTechnicalInfoCatalog(t, "http://example.invalid")
	service.cfg.StreamProbes.Enabled = true
	service.cfg.AdminToken = "nightly-test"
	token := probecontract.DeriveToken(service.cfg.AdminToken)
	for _, tc := range []struct{ peer, token string }{{"127.0.0.1:1234", "wrong"}, {"203.0.113.1:1234", token}} {
		r := httptest.NewRequest(http.MethodPost, "/internal/v1/stream-probes/warm-movie", strings.NewReader(`{"run_until":"2099-01-01T00:00:00Z"}`))
		r.RemoteAddr = tc.peer
		r.Header.Set("Authorization", "Bearer "+tc.token)
		w := httptest.NewRecorder()
		service.Routes().ServeHTTP(w, r)
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("unauthorized movie warm returned %d", w.Code)
		}
	}
	r := httptest.NewRequest(http.MethodPost, "/internal/v1/stream-probes/warm-movie", strings.NewReader(`{"run_until":"2099-01-01T00:00:00Z"}`))
	r.RemoteAddr = "100.64.0.18:1234"
	r.Header.Set("Authorization", "Bearer "+token)
	w := httptest.NewRecorder()
	service.Routes().ServeHTTP(w, r)
	if w.Code != http.StatusBadRequest {
		t.Fatalf("unbounded authenticated run returned %d", w.Code)
	}
}
