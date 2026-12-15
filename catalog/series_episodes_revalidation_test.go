package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strconv"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func waitForProviderRefreshes[K comparable](t *testing.T, group *providerRefreshGroup[K]) {
	t.Helper()
	waitInflight(t, func() bool {
		group.mu.Lock()
		defer group.mu.Unlock()
		return len(group.running) == 0
	})
}

// markSeriesListingRevisionNewer simulates catalog sync observing a provider
// listing revision after the stored collection was fetched.
func markSeriesListingRevisionNewer(t *testing.T, store *Store, series Media) {
	t.Helper()
	now := time.Now().UTC()
	if _, err := store.db.Exec(`UPDATE episode_cache SET fetched_at=? WHERE series_id=?`,
		now.Add(-2*time.Hour).UnixMilli(), series.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`UPDATE media SET added_at=?, updated_at=? WHERE id=?`,
		now.Add(-time.Hour).UnixMilli(), now.Add(-time.Hour).UnixMilli(), series.ID); err != nil {
		t.Fatal(err)
	}
}

type episodeRevalidationUpstream struct {
	server    *httptest.Server
	calls     atomic.Int64
	started   chan struct{}
	cancelled chan struct{}
	release   chan struct{}
	once      sync.Once
}

// newEpisodeRevalidationUpstream hangs every get_series_info call until
// release (or until the caller gives up) and then answers with body.
func newEpisodeRevalidationUpstream(t *testing.T, status int, body string) *episodeRevalidationUpstream {
	t.Helper()
	upstream := &episodeRevalidationUpstream{
		started: make(chan struct{}, 16), cancelled: make(chan struct{}, 16), release: make(chan struct{}),
	}
	upstream.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upstream.calls.Add(1)
		upstream.started <- struct{}{}
		select {
		case <-r.Context().Done():
			upstream.cancelled <- struct{}{}
			return
		case <-upstream.release:
		}
		if status != http.StatusOK {
			http.Error(w, "provider unavailable", status)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, body)
	}))
	t.Cleanup(func() {
		upstream.unblock()
		upstream.server.Close()
	})
	return upstream
}

func (u *episodeRevalidationUpstream) unblock() { u.once.Do(func() { close(u.release) }) }

func (u *episodeRevalidationUpstream) waitStarted(t *testing.T) {
	t.Helper()
	select {
	case <-u.started:
	case <-time.After(5 * time.Second):
		t.Fatal("provider request did not start")
	}
}

func newEpisodeRevalidationService(t *testing.T, store *Store, upstreamURL string) *Service {
	t.Helper()
	service := NewService(Config{
		ReadToken: "read-token", UpstreamBaseURL: upstreamURL,
		UpstreamUsername: "user", UpstreamPassword: "pass",
	}, store)
	t.Cleanup(service.Close)
	return service
}

func readSeriesEpisodes(t *testing.T, service *Service, seriesID, query string) (*httptest.ResponseRecorder, ListResponse[Episode]) {
	t.Helper()
	recorder := httptest.NewRecorder()
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+seriesID+"/episodes"+query, ""))
	var payload ListResponse[Episode]
	if recorder.Code != http.StatusOK || json.Unmarshal(recorder.Body.Bytes(), &payload) != nil {
		t.Fatalf("episode response=%d %s", recorder.Code, recorder.Body.String())
	}
	return recorder, payload
}

func technicalInfoQueueRow(t *testing.T, store *Store, mediaID string) (dueAt int64, priority, attempts int) {
	t.Helper()
	if err := store.db.QueryRow(`SELECT due_at, priority, attempt_count FROM technical_info_refresh_queue WHERE media_id=?`,
		mediaID).Scan(&dueAt, &priority, &attempts); err != nil {
		t.Fatal(err)
	}
	return dueAt, priority, attempts
}

func TestSeriesEpisodesServeOutdatedCollectionWithoutWaitingForProvider(t *testing.T) {
	store, _, series, stored := newFeedFixture(t)
	markSeriesListingRevisionNewer(t, store, series)
	upstream := newEpisodeRevalidationUpstream(t, http.StatusOK,
		`{"episodes":{"1":[{"id":"fresh-1","episode_num":1},{"id":"fresh-2","episode_num":2},{"id":"fresh-3","episode_num":3}]}}`)
	service := newEpisodeRevalidationService(t, store, upstream.server.URL)

	for index := range 4 {
		started := time.Now()
		response, payload := readSeriesEpisodes(t, service, series.ID, "")
		if elapsed := time.Since(started); elapsed > 2*time.Second {
			t.Fatalf("read %d waited %s on a hanging provider", index, elapsed)
		}
		if response.Header().Get("X-OpenIPTV-Episode-Cache") != "stale" ||
			response.Header().Get("Warning") != revalidatingEpisodeWarning ||
			len(payload.Items) != len(stored) || payload.Items[0].ID != stored[0].ID || payload.ExactWork == nil {
			t.Fatalf("read %d headers=%v payload=%#v", index, response.Header(), payload)
		}
		if index == 0 {
			upstream.waitStarted(t)
		}
	}
	if calls := upstream.calls.Load(); calls != 1 {
		t.Fatalf("outdated reads made %d provider calls, want one shared background refresh", calls)
	}
	upstream.unblock()
	waitForProviderRefreshes(t, &service.seriesEpisodeRefreshes)

	response, payload := readSeriesEpisodes(t, service, series.ID, "")
	if response.Header().Get("X-OpenIPTV-Episode-Cache") != "hit" || response.Header().Get("Warning") != "" ||
		len(payload.Items) != 3 || payload.Items[2].ID != "1:episode:fresh-3" || upstream.calls.Load() != 1 {
		t.Fatalf("background refresh was not published: calls=%d headers=%v payload=%#v",
			upstream.calls.Load(), response.Header(), payload)
	}
}

func TestSeriesEpisodesFailedRevalidationIsLeftToDurableQueue(t *testing.T) {
	store, _, series, stored := newFeedFixture(t)
	markSeriesListingRevisionNewer(t, store, series)
	future := time.Now().Add(30 * 24 * time.Hour).UnixMilli()
	if _, err := store.db.Exec(`UPDATE technical_info_refresh_queue SET due_at=?, priority=0, attempt_count=2 WHERE media_id=?`,
		future, series.ID); err != nil {
		t.Fatal(err)
	}
	upstream := newEpisodeRevalidationUpstream(t, http.StatusBadGateway, "")
	upstream.unblock()
	service := newEpisodeRevalidationService(t, store, upstream.server.URL)

	response, payload := readSeriesEpisodes(t, service, series.ID, "")
	if response.Header().Get("X-OpenIPTV-Episode-Cache") != "stale" || len(payload.Items) != len(stored) {
		t.Fatalf("first read headers=%v payload=%#v", response.Header(), payload)
	}
	waitForProviderRefreshes(t, &service.seriesEpisodeRefreshes)
	if upstream.calls.Load() != 1 {
		t.Fatalf("background refresh calls=%d", upstream.calls.Load())
	}
	dueAt, priority, attempts := technicalInfoQueueRow(t, store, series.ID)
	if dueAt > time.Now().UnixMilli() || priority != providerRefreshRetryPriority || attempts != 2 {
		t.Fatalf("failed revalidation queue row due_at=%d priority=%d attempts=%d", dueAt, priority, attempts)
	}
	for range 3 {
		response, payload = readSeriesEpisodes(t, service, series.ID, "")
		if response.Header().Get("X-OpenIPTV-Episode-Cache") != "stale" || len(payload.Items) != len(stored) {
			t.Fatalf("repeat read headers=%v payload=%#v", response.Header(), payload)
		}
	}
	waitForProviderRefreshes(t, &service.seriesEpisodeRefreshes)
	if upstream.calls.Load() != 1 {
		t.Fatalf("reads retried a failing provider %d times; the durable queue owns retries", upstream.calls.Load()-1)
	}
	candidates, err := store.DueTechnicalInfoCandidates(t.Context(), 1, time.Now())
	if err != nil || len(candidates) != 1 || candidates[0].Media.ID != series.ID {
		t.Fatalf("durable queue candidates=%#v err=%v", candidates, err)
	}
}

func TestSeriesEpisodesExplicitRefreshStillWaitsForProvider(t *testing.T) {
	for _, outdated := range []bool{false, true} {
		t.Run(map[bool]string{false: "current", true: "outdated"}[outdated], func(t *testing.T) {
			store, _, series, _ := newFeedFixture(t)
			if outdated {
				markSeriesListingRevisionNewer(t, store, series)
			}
			upstream := newEpisodeRevalidationUpstream(t, http.StatusOK,
				`{"episodes":{"1":[{"id":"repaired","episode_num":1,"container_extension":"mp4"}]}}`)
			service := newEpisodeRevalidationService(t, store, upstream.server.URL)
			done := make(chan *httptest.ResponseRecorder, 1)
			go func() {
				recorder := httptest.NewRecorder()
				service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+series.ID+"/episodes?refresh=true", ""))
				done <- recorder
			}()
			upstream.waitStarted(t)
			select {
			case response := <-done:
				t.Fatalf("refresh=true answered before the provider: %d %v", response.Code, response.Header())
			case <-time.After(100 * time.Millisecond):
			}
			upstream.unblock()
			var response *httptest.ResponseRecorder
			select {
			case response = <-done:
			case <-time.After(5 * time.Second):
				t.Fatal("refresh=true did not complete")
			}
			var payload ListResponse[Episode]
			if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &payload) != nil ||
				len(payload.Items) != 1 || payload.Items[0].ID != "1:episode:repaired" ||
				response.Header().Get("X-OpenIPTV-Episode-Cache") != "" {
				t.Fatalf("refresh=true response=%d headers=%v body=%s", response.Code, response.Header(), response.Body.String())
			}
			service.seriesEpisodeRefreshes.mu.Lock()
			background := len(service.seriesEpisodeRefreshes.running) + len(service.seriesEpisodeRefreshes.retryAt)
			service.seriesEpisodeRefreshes.mu.Unlock()
			if background != 0 || upstream.calls.Load() != 1 {
				t.Fatalf("refresh=true started background work=%d calls=%d", background, upstream.calls.Load())
			}
		})
	}
}

func TestSeriesEpisodeRevalidationIsCancelledAndAwaitedOnClose(t *testing.T) {
	store, _, series, _ := newFeedFixture(t)
	markSeriesListingRevisionNewer(t, store, series)
	dueBefore, _, _ := technicalInfoQueueRow(t, store, series.ID)
	upstream := newEpisodeRevalidationUpstream(t, http.StatusOK, `{"episodes":{}}`)
	service := NewService(Config{
		ReadToken: "read-token", UpstreamBaseURL: upstream.server.URL,
		UpstreamUsername: "user", UpstreamPassword: "pass",
	}, store)
	readSeriesEpisodes(t, service, series.ID, "")
	upstream.waitStarted(t)

	closed := make(chan struct{})
	go func() {
		service.Close()
		close(closed)
	}()
	select {
	case <-closed:
	case <-time.After(5 * time.Second):
		t.Fatal("Close did not cancel the background provider refresh")
	}
	select {
	case <-upstream.cancelled:
	case <-time.After(5 * time.Second):
		t.Fatal("provider request was not cancelled")
	}
	service.seriesEpisodeRefreshes.mu.Lock()
	running, cooldowns := len(service.seriesEpisodeRefreshes.running), len(service.seriesEpisodeRefreshes.retryAt)
	service.seriesEpisodeRefreshes.mu.Unlock()
	dueAfter, _, _ := technicalInfoQueueRow(t, store, series.ID)
	if running != 0 || cooldowns != 0 || dueAfter != dueBefore {
		t.Fatalf("shutdown was treated as a provider failure: running=%d cooldowns=%d due %d -> %d",
			running, cooldowns, dueBefore, dueAfter)
	}
	if service.revalidateSeriesEpisodes(t.Context(), series) {
		t.Fatal("closed service admitted a background refresh")
	}
}

func TestProviderRefreshGroupDeduplicatesBoundsAndCoolsDownFailures(t *testing.T) {
	group := providerRefreshGroup[string]{limit: 2, retryAfter: time.Hour}
	release := make(chan struct{})
	var runs atomic.Int64
	block := func(err error) func(context.Context) error {
		return func(ctx context.Context) error {
			runs.Add(1)
			select {
			case <-release:
				return err
			case <-ctx.Done():
				return nil
			}
		}
	}
	failure := errors.New("provider failed")
	now := time.Now()
	requestCtx, cancelRequest := context.WithCancel(t.Context())
	if !group.start(requestCtx, "a", now, block(failure)) {
		t.Fatal("first refresh was not started")
	}
	cancelRequest() // a revalidation outlives the request that started it
	if group.start(t.Context(), "a", now, block(nil)) {
		t.Fatal("duplicate key started a second refresh")
	}
	if !group.start(t.Context(), "b", now, block(nil)) {
		t.Fatal("second key was not started")
	}
	if group.start(t.Context(), "c", now, block(nil)) {
		t.Fatal("refresh limit was exceeded")
	}
	close(release)
	waitForProviderRefreshes(t, &group)
	if runs.Load() != 2 {
		t.Fatalf("runs=%d", runs.Load())
	}
	if group.start(t.Context(), "a", time.Now(), block(nil)) {
		t.Fatal("failed key was retried during its cooldown")
	}
	if !group.start(t.Context(), "a", time.Now().Add(2*time.Hour), func(context.Context) error { return nil }) {
		t.Fatal("failed key was not retried after its cooldown")
	}
	if !group.start(t.Context(), "b", time.Now(), func(context.Context) error { return nil }) {
		t.Fatal("successful key was put on cooldown")
	}
	waitForProviderRefreshes(t, &group)

	for index := range maximumProviderRefreshCooldowns + 10 {
		group.finish("cooldown-"+strconv.Itoa(index), failure)
	}
	if len(group.retryAt) > maximumProviderRefreshCooldowns {
		t.Fatalf("cooldowns=%d exceed bound %d", len(group.retryAt), maximumProviderRefreshCooldowns)
	}

	stuck := make(chan struct{})
	if !group.start(t.Context(), "stuck", time.Now(), func(ctx context.Context) error {
		close(stuck)
		<-ctx.Done()
		return failure
	}) {
		t.Fatal("refresh was not started")
	}
	<-stuck
	group.close()
	if len(group.running) != 0 || group.start(t.Context(), "late", time.Now(), block(nil)) {
		t.Fatal("close did not drain and stop admission")
	}
	if until, found := group.retryAt["stuck"]; found {
		t.Fatalf("shutdown recorded a cooldown until %s", until)
	}
}
