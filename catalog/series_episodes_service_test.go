package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestSeriesEpisodesServeOldCompleteSnapshotsWithoutProviderOrWorkflowWrites(t *testing.T) {
	for _, empty := range []bool{false, true} {
		t.Run(map[bool]string{false: "episodes", true: "empty"}[empty], func(t *testing.T) {
			store, _, series, episodes := newFeedFixture(t)
			if empty {
				episodes = nil
				if err := store.CacheEpisodes(t.Context(), series, episodes); err != nil {
					t.Fatal(err)
				}
			}
			if _, err := store.db.Exec(`UPDATE episode_cache SET fetched_at=? WHERE series_id=?`, time.Now().Add(-365*24*time.Hour).UnixMilli(), series.ID); err != nil {
				t.Fatal(err)
			}
			var calls atomic.Int64
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				calls.Add(1)
				http.Error(w, "provider must not be needed", http.StatusBadGateway)
			}))
			defer upstream.Close()
			service := NewService(Config{ReadToken: "read-token", UpstreamBaseURL: upstream.URL}, store)
			defer service.Close()
			service.mediaSegments = &MediaSegmentPipeline{store: store, now: time.Now}
			var before int
			if err := store.db.QueryRow(`SELECT COUNT(*) FROM workflow_jobs`).Scan(&before); err != nil {
				t.Fatal(err)
			}
			recorder := httptest.NewRecorder()
			service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+series.ID+"/episodes", ""))
			var payload ListResponse[Episode]
			if recorder.Code != http.StatusOK || json.Unmarshal(recorder.Body.Bytes(), &payload) != nil {
				t.Fatalf("cached response=%d %s", recorder.Code, recorder.Body.String())
			}
			if recorder.Header().Get("X-OpenIPTV-Episode-Cache") != "hit" || len(payload.Items) != len(episodes) || calls.Load() != 0 {
				t.Fatalf("old cache not reused: header=%q episodes=%d upstream=%d", recorder.Header().Get("X-OpenIPTV-Episode-Cache"), len(payload.Items), calls.Load())
			}
			var after int
			if err := store.db.QueryRow(`SELECT COUNT(*) FROM workflow_jobs`).Scan(&after); err != nil {
				t.Fatal(err)
			}
			if after != before {
				t.Fatalf("cache read enqueued workflow writes: before=%d after=%d", before, after)
			}
		})
	}
}

func TestSeriesEpisodesExplicitRefreshBypassesEvenANewSnapshot(t *testing.T) {
	store, _, series, _ := newFeedFixture(t)
	var calls atomic.Int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		_, _ = io.WriteString(w, `{"episodes":{"1":[{"id":"repaired","episode_num":1,"title":"Repaired","container_extension":"mp4"}]}}`)
	}))
	defer upstream.Close()
	service := NewService(Config{ReadToken: "read-token", UpstreamBaseURL: upstream.URL}, store)
	defer service.Close()
	response := httptest.NewRecorder()
	service.Routes().ServeHTTP(response, authenticatedRequest(http.MethodGet, "/v1/media/"+series.ID+"/episodes?refresh=true", ""))
	var payload ListResponse[Episode]
	if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &payload) != nil || calls.Load() != 1 || len(payload.Items) != 1 || payload.Items[0].ID != "1:episode:repaired" {
		t.Fatalf("explicit refresh=%d calls=%d body=%s", response.Code, calls.Load(), response.Body.String())
	}
	for _, query := range []string{"refresh=invalid", "refresh=true&refresh=false", "refresh="} {
		response := httptest.NewRecorder()
		service.Routes().ServeHTTP(response, authenticatedRequest(http.MethodGet, "/v1/media/"+series.ID+"/episodes?"+query, ""))
		if response.Code != http.StatusBadRequest || calls.Load() != 1 {
			t.Fatalf("invalid refresh=%d calls=%d", response.Code, calls.Load())
		}
	}
}

func TestSeriesEpisodesShareConcurrentRefreshWithoutCancelledLeaderPoisoningFollowers(t *testing.T) {
	for _, test := range []struct {
		name         string
		cancelLeader bool
		upstreamFail bool
	}{
		{name: "success"},
		{name: "cancelled leader", cancelLeader: true},
		{name: "shared failure uses durable fallback", upstreamFail: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			store, _, series, existingEpisodes := newFeedFixture(t)
			if _, err := store.db.Exec(`UPDATE episode_cache SET fetched_at=? WHERE series_id=?`,
				time.Now().Add(-time.Hour).UnixMilli(), series.ID); err != nil {
				t.Fatal(err)
			}
			var calls atomic.Int64
			started := make(chan struct{}, 16)
			release := make(chan struct{})
			var releaseOnce sync.Once
			unblock := func() { releaseOnce.Do(func() { close(release) }) }
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				calls.Add(1)
				started <- struct{}{}
				select {
				case <-r.Context().Done():
					return
				case <-release:
				}
				if test.upstreamFail {
					http.Error(w, "provider unavailable", http.StatusBadGateway)
					return
				}
				w.Header().Set("Content-Type", "application/json")
				_, _ = io.WriteString(w, `{"episodes":{"1":[{"id":"shared-episode","episode_num":1,"title":"Shared","container_extension":"mp4"}]}}`)
			}))
			defer upstream.Close()
			defer unblock()
			service := NewService(Config{
				ReadToken: "read-token", UpstreamBaseURL: upstream.URL,
				UpstreamUsername: "user", UpstreamPassword: "pass",
			}, store)
			defer service.Close()
			handler := service.Routes()
			const requests = 12
			type result struct {
				index    int
				response *httptest.ResponseRecorder
			}
			results := make(chan result, requests)
			leaderCtx, cancelLeader := context.WithCancel(t.Context())
			defer cancelLeader()
			request := func(index int, ctx context.Context) {
				recorder := httptest.NewRecorder()
				handler.ServeHTTP(recorder, authenticatedRequest(http.MethodGet,
					"/v1/media/"+series.ID+"/episodes?refresh=true", "").WithContext(ctx))
				results <- result{index: index, response: recorder}
			}
			go request(0, leaderCtx)
			select {
			case <-started:
			case <-time.After(5 * time.Second):
				t.Fatal("episode provider request did not start")
			}
			for index := 1; index < requests; index++ {
				go request(index, t.Context())
			}
			waitInflight(t, func() bool {
				service.seriesEpisodeCalls.mu.Lock()
				defer service.seriesEpisodeCalls.mu.Unlock()
				for _, call := range service.seriesEpisodeCalls.calls {
					return call.waiters == requests
				}
				return false
			})
			remaining := requests
			if test.cancelLeader {
				cancelLeader()
				select {
				case result := <-results:
					if result.index != 0 {
						t.Fatal("follower returned before upstream completed")
					}
					remaining--
				case <-time.After(5 * time.Second):
					t.Fatal("cancelled leader did not return promptly")
				}
			}
			unblock()
			for range remaining {
				var response *httptest.ResponseRecorder
				select {
				case result := <-results:
					response = result.response
				case <-time.After(5 * time.Second):
					t.Fatal("episode request did not complete")
				}
				var payload ListResponse[Episode]
				if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &payload) != nil {
					t.Fatalf("episode response=%d %s", response.Code, response.Body.String())
				}
				wantID, wantCount := "1:episode:shared-episode", 1
				if test.upstreamFail {
					wantID, wantCount = existingEpisodes[0].ID, len(existingEpisodes)
					if response.Header().Get("X-OpenIPTV-Episode-Cache") != "stale" {
						t.Fatal("provider failure omitted durable fallback marker")
					}
				}
				if len(payload.Items) != wantCount || payload.Items[0].ID != wantID ||
					payload.Items[0].SeriesName != series.Name {
					t.Fatalf("shared episode identities=%#v", payload.Items)
				}
			}
			if calls.Load() != 1 {
				t.Fatalf("%d simultaneous requests made %d provider calls, want one", requests, calls.Load())
			}
		})
	}
}
