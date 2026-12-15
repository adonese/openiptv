package main

import (
	"context"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// Production, 2026-11-05: the batch had re-fetched the same ~380 series about
// 76,000 times a day since 2026-10-16. Each background series refresh queued
// a details-priority probe request, which made that series due again ahead of
// every movie; no movie details were fetched for weeks.
func TestBackgroundSeriesRefreshDoesNotRequeueItself(t *testing.T) {
	var seriesCalls, movieCalls atomic.Int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Query().Get("action") {
		case "get_series_info":
			seriesCalls.Add(1)
			writeJSON(w, http.StatusOK, map[string]any{"episodes": map[string]any{
				"1": []any{map[string]any{"id": "loop-1", "episode_num": 1, "title": "One"}},
			}})
		case "get_vod_info":
			movieCalls.Add(1)
			writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"plot": "A plot"}})
		default:
			http.Error(w, "unexpected action", http.StatusBadRequest)
		}
	}))
	defer upstream.Close()
	store, service, _, series := newTechnicalInfoCatalog(t, upstream.URL)
	service.cfg.StreamProbes.Enabled = true
	service.technicalInfoSpacing = 0

	if refreshed, err := service.RunVODDetailBatch(t.Context()); err != nil || refreshed != 2 {
		t.Fatalf("first batch refreshed=%d err=%v", refreshed, err)
	}
	if pending := len(service.streamProbeRequests); pending != 0 {
		t.Fatalf("background series refresh queued %d probe requests", pending)
	}
	// Whatever requests arrive are applied exactly as Schedule applies them.
	drainStreamProbeRequests(t, service)
	if refreshed, err := service.RunVODDetailBatch(t.Context()); err != nil || refreshed != 0 {
		t.Fatalf("second batch refreshed=%d err=%v; a refreshed series came straight back", refreshed, err)
	}
	if seriesCalls.Load() != 1 || movieCalls.Load() != 1 {
		t.Fatalf("provider calls series=%d movie=%d, want one each", seriesCalls.Load(), movieCalls.Load())
	}
	dueAt, priority, _ := technicalInfoQueueRow(t, store, series.ID)
	if priority != 0 || dueAt <= time.Now().Add(technicalInfoFreshFor-time.Hour).UnixMilli() {
		t.Fatalf("refreshed series queue row due_at=%d priority=%d", dueAt, priority)
	}
}

// A foreground series open caches the collection and then requests probes
// at details priority; neither it nor an immediate search may schedule a
// second provider fetch. An older collection is still promoted.
func TestSeriesProbeRequestPromotesOnlyCollectionsNotJustFetched(t *testing.T) {
	store, _, _, series := newTechnicalInfoCatalog(t, "http://example.invalid")
	episode := Episode{
		ID:         stableMediaID(series.ProviderID, "EPISODE", "promote-1"),
		ProviderID: series.ProviderID, SeriesRemoteID: series.RemoteID,
		SeasonNumber: 1, EpisodeNumber: 1, Name: "One",
		StreamURL: "https://media.example.test/promote-1.mp4",
	}
	if err := store.CacheEpisodes(t.Context(), series, []Episode{episode}); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	for _, priority := range []int{streamProbeDetailsPriority, streamProbeSearchPriority} {
		if _, err := store.RequestSeriesStreamProbes(t.Context(), []Media{series}, priority, now); err != nil {
			t.Fatal(err)
		}
		dueAt, queuePriority, _ := technicalInfoQueueRow(t, store, series.ID)
		if queuePriority != 0 || dueAt <= now.UnixMilli() {
			t.Fatalf("priority %d request promoted a just-fetched series: due_at=%d priority=%d",
				priority, dueAt, queuePriority)
		}
	}
	var jobs int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM stream_probe_jobs`).Scan(&jobs); err != nil {
		t.Fatal(err)
	}
	if jobs != 1 {
		t.Fatalf("probe jobs=%d, want the cached episode queued", jobs)
	}

	later := now.Add(episodeCacheFreshFor + time.Minute)
	if _, err := store.RequestSeriesStreamProbes(t.Context(), []Media{series}, streamProbeSearchPriority, later); err != nil {
		t.Fatal(err)
	}
	dueAt, queuePriority, _ := technicalInfoQueueRow(t, store, series.ID)
	if queuePriority != streamProbeSearchPriority || dueAt > later.UnixMilli() {
		t.Fatalf("older collection not promoted: due_at=%d priority=%d", dueAt, queuePriority)
	}
}

func TestTechnicalInfoBackfillDrainsBacklogBatchAfterBatch(t *testing.T) {
	var calls atomic.Int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"plot": "Backfilled plot"}})
	}))
	defer upstream.Close()
	fixture := newVODDetailFixture(t, upstream.URL)
	fixture.service.technicalInfoSpacing = time.Millisecond
	backlog := maximumTechnicalInfoBatchSize + 7
	publishVODDetailMovies(t, fixture, backlog)

	ctx, cancel := context.WithCancel(t.Context())
	done := make(chan struct{})
	go func() {
		defer close(done)
		fixture.service.runTechnicalInfoBackfill(ctx)
	}()
	defer func() {
		cancel()
		<-done
	}()
	fixture.service.wakeTechnicalInfoBackfill()

	deadline := time.Now().Add(20 * time.Second)
	for {
		var cached int
		if err := fixture.store.db.QueryRow(`SELECT COUNT(*) FROM vod_detail_cache`).Scan(&cached); err != nil {
			t.Fatal(err)
		}
		if cached == backlog {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("backfill cached %d of %d movies; a full batch must be followed by the next one", cached, backlog)
		}
		time.Sleep(20 * time.Millisecond)
	}
	if calls.Load() != int64(backlog) {
		t.Fatalf("provider calls=%d, want one per movie (%d)", calls.Load(), backlog)
	}
}

func TestTechnicalInfoBatchStopsAfterConsecutiveFailures(t *testing.T) {
	var calls atomic.Int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		http.Error(w, "provider unavailable", http.StatusBadGateway)
	}))
	defer upstream.Close()
	fixture := newVODDetailFixture(t, upstream.URL)
	fixture.service.technicalInfoSpacing = 0
	items := publishVODDetailMovies(t, fixture, 6)

	result, err := fixture.service.runVODDetailBatch(t.Context())
	if err == nil || result.Failed != technicalInfoBatchFailureStreak || result.Refreshed != 0 ||
		!result.ProviderUnavailable || calls.Load() != technicalInfoBatchFailureStreak {
		t.Fatalf("result=%+v calls=%d err=%v", result, calls.Load(), err)
	}
	if delay := fixture.service.technicalInfoBackfillDelay(result); delay != technicalInfoBatchInterval {
		t.Fatalf("delay after a failed batch=%s, want the rest interval", delay)
	}
	deferred, untouched := 0, 0
	for _, item := range items {
		dueAt, _, attempts := technicalInfoQueueRow(t, fixture.store, item.ID)
		switch {
		case attempts == 1 && dueAt > time.Now().UnixMilli():
			deferred++
		case attempts == 0 && dueAt <= time.Now().UnixMilli():
			untouched++
		}
	}
	if deferred != technicalInfoBatchFailureStreak || untouched != len(items)-technicalInfoBatchFailureStreak {
		t.Fatalf("deferred=%d untouched=%d", deferred, untouched)
	}
}

// Production, 2026-11-05: listings without details cluster in queue order.
// The provider answers for them, so a run of them must not rest the lane.
func TestTechnicalInfoBatchWorksThroughListingsWithoutDetails(t *testing.T) {
	var calls atomic.Int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{}})
	}))
	defer upstream.Close()
	fixture := newVODDetailFixture(t, upstream.URL)
	fixture.service.technicalInfoSpacing = 0
	items := publishVODDetailMovies(t, fixture, technicalInfoBatchFailureStreak+3)

	result, err := fixture.service.runVODDetailBatch(t.Context())
	if err == nil || result.ProviderUnavailable || result.Failed != len(items) || calls.Load() != int64(len(items)) {
		t.Fatalf("result=%+v calls=%d err=%v", result, calls.Load(), err)
	}
	for _, item := range items {
		if dueAt, _, attempts := technicalInfoQueueRow(t, fixture.store, item.ID); attempts != 1 || dueAt <= time.Now().UnixMilli() {
			t.Fatalf("listing without details not deferred: due_at=%d attempts=%d", dueAt, attempts)
		}
	}
	full := technicalInfoBatchResult{Due: maximumTechnicalInfoBatchSize, Failed: maximumTechnicalInfoBatchSize}
	if delay := fixture.service.technicalInfoBackfillDelay(full); delay != fixture.service.technicalInfoSpacing {
		t.Fatalf("a full batch of listings without details rests %s; the next rows are due now", delay)
	}
}

func TestProviderUnavailableSeparatesOutagesFromItemFailures(t *testing.T) {
	for _, test := range []struct {
		err  error
		want bool
	}{
		{&UpstreamError{Action: "get_vod_info", Kind: upstreamFailureTimeout}, true},
		{&UpstreamError{Action: "get_vod_info", Kind: upstreamFailureTransport}, true},
		{&UpstreamError{Action: "get_vod_info", Kind: upstreamFailureHTTPStatus, StatusCode: http.StatusBadGateway}, true},
		{&UpstreamError{Action: "get_vod_info", Kind: upstreamFailureHTTPStatus, StatusCode: http.StatusTooManyRequests}, true},
		{&UpstreamError{Action: "get_vod_info", Kind: upstreamFailureHTTPStatus, StatusCode: http.StatusNotFound}, false},
		{&UpstreamError{Action: "get_vod_info", Kind: upstreamFailureInvalidResponse}, false},
		{ErrVODDetailTargetNotFound, false},
	} {
		if got := providerUnavailable(test.err); got != test.want {
			t.Errorf("providerUnavailable(%v) = %v, want %v", test.err, got, test.want)
		}
	}
}

func TestTechnicalInfoBatchPacesProviderCalls(t *testing.T) {
	var mu sync.Mutex
	var starts []time.Time
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		mu.Lock()
		starts = append(starts, time.Now())
		mu.Unlock()
		writeJSON(w, http.StatusOK, map[string]any{"info": map[string]any{"plot": "Paced plot"}})
	}))
	defer upstream.Close()
	fixture := newVODDetailFixture(t, upstream.URL)
	spacing := 150 * time.Millisecond
	fixture.service.technicalInfoSpacing = spacing
	publishVODDetailMovies(t, fixture, 3)

	if refreshed, err := fixture.service.RunVODDetailBatch(t.Context()); err != nil || refreshed != 3 {
		t.Fatalf("refreshed=%d err=%v", refreshed, err)
	}
	mu.Lock()
	defer mu.Unlock()
	for index := 1; index < len(starts); index++ {
		if gap := starts[index].Sub(starts[index-1]); gap < spacing-10*time.Millisecond {
			t.Fatalf("calls %d and %d started %s apart, want at least %s", index-1, index, gap, spacing)
		}
	}
}

func TestTechnicalInfoBackfillDelay(t *testing.T) {
	service := &Service{technicalInfoSpacing: technicalInfoBatchSpacing}
	for _, test := range []struct {
		name   string
		result technicalInfoBatchResult
		want   time.Duration
	}{
		{"full batch with progress", technicalInfoBatchResult{Due: maximumTechnicalInfoBatchSize, Refreshed: 1, Failed: 23}, technicalInfoBatchSpacing},
		{"full batch of item failures", technicalInfoBatchResult{Due: maximumTechnicalInfoBatchSize, Failed: maximumTechnicalInfoBatchSize}, technicalInfoBatchSpacing},
		{"provider stopped answering", technicalInfoBatchResult{Due: maximumTechnicalInfoBatchSize, Refreshed: 20, Failed: 3, ProviderUnavailable: true}, technicalInfoBatchInterval},
		{"full batch, nothing still due", technicalInfoBatchResult{Due: maximumTechnicalInfoBatchSize}, technicalInfoBatchInterval},
		{"partial batch", technicalInfoBatchResult{Due: maximumTechnicalInfoBatchSize - 1, Refreshed: maximumTechnicalInfoBatchSize - 1}, technicalInfoBatchInterval},
		{"lane busy", technicalInfoBatchResult{Busy: true}, technicalInfoBatchInterval},
	} {
		if got := service.technicalInfoBackfillDelay(test.result); got != test.want {
			t.Errorf("%s: delay=%s, want %s", test.name, got, test.want)
		}
	}
}

func TestTechnicalInfoBackfillTraversesCatalogWellInsideServableWindow(t *testing.T) {
	// Production, 2026-11-05: 184,908 movies and 49,188 series.
	const catalog = 250_000
	refreshPeriod := technicalInfoFreshFor
	if traversal := time.Duration(catalog) * technicalInfoBatchSpacing; traversal*4 > vodDetailServableFor-refreshPeriod {
		t.Fatalf("a %d-offer traversal takes %s; the servable margin after the refresh is due is only %s",
			catalog, traversal, vodDetailServableFor-refreshPeriod)
	}
	if time.Duration(catalog)*technicalInfoBatchSpacing > refreshPeriod/4 {
		t.Fatal("steady-state refreshes would occupy more than a quarter of the paced lane")
	}
	worstBatch := time.Duration(maximumTechnicalInfoBatchSize) * (technicalInfoSeriesBatchTimeout + technicalInfoBatchSpacing)
	if worstBatch > technicalInfoBatchInterval {
		t.Fatalf("a worst-case all-series batch takes %s, longer than the rest interval", worstBatch)
	}
}

func TestVODDetailsWrittenUnderTheFormerWindowStayServable(t *testing.T) {
	fixture := newVODDetailFixture(t, "http://example.invalid")
	now := time.Now().UTC()
	fetchedAt := now.Add(-40 * 24 * time.Hour)
	// Written with the former 30-day stale window, which has passed.
	if _, err := fixture.store.PutVODDetails(t.Context(), fixture.media, VODDetails{Plot: "September plot"},
		fetchedAt, 24*time.Hour, 30*24*time.Hour); err != nil {
		t.Fatal(err)
	}
	entry, err := fixture.store.CachedVODDetails(t.Context(), fixture.media.ID, fixture.media.SourceHash, now)
	if err != nil || entry == nil || entry.Details.Plot != "September plot" || entry.fresh(now) {
		t.Fatalf("detail read = %#v, %v", entry, err)
	}
	if want := fetchedAt.Truncate(time.Millisecond).Add(vodDetailServableFor); !entry.StaleUntil.Equal(want) {
		t.Fatalf("stale_until=%s, want %s", entry.StaleUntil, want)
	}
	overlay, err := fixture.store.CachedVODDetailsForMedia(t.Context(), []vodDetailCacheTarget{{
		MediaID: fixture.media.ID, SourceHash: fixture.media.SourceHash,
	}}, now)
	if err != nil || overlay[fixture.media.ID].Details.Plot != "September plot" {
		t.Fatalf("list overlay = %#v, %v", overlay, err)
	}

	pastWindow := fetchedAt.Add(vodDetailServableFor + time.Minute)
	if entry, err := fixture.store.CachedVODDetails(t.Context(), fixture.media.ID, fixture.media.SourceHash, pastWindow); err != nil || entry != nil {
		t.Fatalf("detail read past the servable window = %#v, %v", entry, err)
	}
	if overlay, err := fixture.store.CachedVODDetailsForMedia(t.Context(), []vodDetailCacheTarget{{
		MediaID: fixture.media.ID, SourceHash: fixture.media.SourceHash,
	}}, pastWindow); err != nil || len(overlay) != 0 {
		t.Fatalf("list overlay past the servable window = %#v, %v", overlay, err)
	}
}

// drainStreamProbeRequests applies pending probe requests the way Schedule
// does, without running its loop.
func drainStreamProbeRequests(t *testing.T, service *Service) {
	t.Helper()
	for {
		select {
		case request := <-service.streamProbeRequests:
			if _, err := service.store.RequestSeriesStreamProbes(
				t.Context(), request.series, request.priority, time.Now().UTC(),
			); err != nil {
				t.Fatal(err)
			}
		default:
			return
		}
	}
}
