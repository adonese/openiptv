package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestSeriesListingRevisionRefreshesEpisodesAndKeepsSafeFallback(t *testing.T) {
	for _, failure := range []string{"none", "invalid envelope", "http outage"} {
		t.Run(failure, func(t *testing.T) {
			now := time.Now().UTC().Truncate(time.Second)
			var revision, detailCalls atomic.Int64
			var failRefresh atomic.Bool
			revision.Store(now.Add(-24 * time.Hour).Unix())
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch r.URL.Query().Get("action") {
				case "get_series_categories":
					_, _ = io.WriteString(w, `[{"category_id":"series","category_name":"Series"}]`)
				case "get_series":
					_, _ = fmt.Fprintf(w, `[{"series_id":"show","name":"Weekly Show","category_id":"series","last_modified":"%d"}]`, revision.Load())
				case "get_series_info":
					detailCalls.Add(1)
					if failRefresh.Load() {
						if failure == "http outage" {
							http.Error(w, "upstream unavailable", http.StatusServiceUnavailable)
						} else {
							_, _ = io.WriteString(w, `{"user_info":{"auth":0},"message":"upstream unavailable"}`)
						}
						return
					}
					if revision.Load() == now.Add(-24*time.Hour).Unix() {
						_, _ = io.WriteString(w, `{"episodes":{"1":[{"id":"101","episode_num":1}]}}`)
					} else {
						_, _ = io.WriteString(w, `{"episodes":{"1":[{"id":"101","episode_num":1},{"id":"102","episode_num":2}]}}`)
					}
				default:
					_, _ = io.WriteString(w, `[]`)
				}
			}))
			defer upstream.Close()
			store, err := openSQLiteTestStore(t.TempDir()+"/catalog.db", "")
			if err != nil {
				t.Fatal(err)
			}
			defer store.Close()
			service := NewService(Config{
				ReadToken: "read-token", ProviderName: "test", UpstreamBaseURL: upstream.URL,
				UpstreamUsername: "test-user", UpstreamPassword: "test-password",
			}, store)
			defer service.Close()
			if err := service.Sync(t.Context(), "initial"); err != nil {
				t.Fatal(err)
			}
			seriesID := stableMediaID(defaultProviderID, ContentSeries, "show")
			read := func() (*httptest.ResponseRecorder, ListResponse[Episode]) {
				t.Helper()
				response := httptest.NewRecorder()
				service.Routes().ServeHTTP(response, authenticatedRequest(http.MethodGet, "/v1/media/"+seriesID+"/episodes", ""))
				var payload ListResponse[Episode]
				if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &payload) != nil {
					t.Fatalf("episode response=%d %s", response.Code, response.Body.String())
				}
				return response, payload
			}
			_, initial := read()
			if len(initial.Items) != 1 || detailCalls.Load() != 1 {
				t.Fatalf("initial episode count=%d calls=%d", len(initial.Items), detailCalls.Load())
			}
			initialSeries, err := store.MediaByID(t.Context(), seriesID)
			if err != nil || initialSeries == nil {
				t.Fatalf("initial series=%#v err=%v", initialSeries, err)
			}
			// Simulate a detail fetch two hours ago, followed by the provider
			// publishing a new episode one hour ago and a normal catalog sync now.
			if _, err := store.db.Exec(`UPDATE episode_cache SET fetched_at=? WHERE series_id=?`, now.Add(-2*time.Hour).UnixMilli(), seriesID); err != nil {
				t.Fatal(err)
			}
			revision.Store(now.Add(-time.Hour).Unix())
			failRefresh.Store(failure != "none")
			if err := service.Sync(t.Context(), "new weekly episode"); err != nil {
				t.Fatal(err)
			}
			currentSeries, err := store.MediaByID(t.Context(), seriesID)
			if err != nil || currentSeries == nil || currentSeries.SourceHash != initialSeries.SourceHash {
				t.Fatalf("a discovery revision must retain the same playback identity: %#v err=%v", currentSeries, err)
			}
			// The stored collection is served at once and revalidated afterwards.
			response, payload := read()
			if len(payload.Items) != 1 || payload.Items[0].ID != initial.Items[0].ID ||
				response.Header().Get("X-OpenIPTV-Episode-Cache") != "stale" ||
				response.Header().Get("Warning") != revalidatingEpisodeWarning {
				t.Fatalf("outdated snapshot was not served while revalidating: headers=%v payload=%#v", response.Header(), payload)
			}
			waitForProviderRefreshes(t, &service.seriesEpisodeRefreshes)
			if detailCalls.Load() != 2 {
				t.Fatalf("new provider revision reused an old episode snapshot; provider calls=%d", detailCalls.Load())
			}
			response, payload = read()
			if failure != "none" {
				// A failed revalidation is retried by the durable queue rather
				// than by every following read.
				if len(payload.Items) != 1 || payload.Items[0].ID != initial.Items[0].ID ||
					response.Header().Get("X-OpenIPTV-Episode-Cache") != "stale" || detailCalls.Load() != 2 {
					t.Fatalf("failed refresh lost the safe cached episode or retried at once: calls=%d headers=%v payload=%#v",
						detailCalls.Load(), response.Header(), payload)
				}
				failRefresh.Store(false)
				if refreshed, err := service.RunVODDetailBatch(t.Context()); err != nil || refreshed != 1 {
					t.Fatalf("durable retry refreshed=%d err=%v", refreshed, err)
				}
				response, payload = read()
			}
			if response.Header().Get("X-OpenIPTV-Episode-Cache") != "hit" ||
				len(payload.Items) != 2 || payload.Items[1].ID != "1:episode:102" {
				t.Fatalf("new episode was not discovered: %#v", payload.Items)
			}
			before := detailCalls.Load()
			response, payload = read()
			if detailCalls.Load() != before || response.Header().Get("X-OpenIPTV-Episode-Cache") != "hit" || len(payload.Items) != 2 {
				t.Fatalf("refreshed snapshot was not reused: calls=%d headers=%v", detailCalls.Load(), response.Header())
			}
		})
	}
}

func TestIncompleteEpisodeCacheCanBeRepairedByOrdinaryAndExplicitRefresh(t *testing.T) {
	for _, query := range []string{"", "?refresh=true"} {
		t.Run(query, func(t *testing.T) {
			store, _, series, _ := newFeedFixture(t)
			if _, err := store.db.Exec(`UPDATE episode_cache SET episode_count=episode_count+1 WHERE series_id=?`, series.ID); err != nil {
				t.Fatal(err)
			}
			var calls atomic.Int64
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				calls.Add(1)
				_, _ = io.WriteString(w, `{"episodes":{"1":[{"id":"repaired","episode_num":1}]}}`)
			}))
			defer upstream.Close()
			service := NewService(Config{ReadToken: "read-token", UpstreamBaseURL: upstream.URL}, store)
			defer service.Close()
			for index := range 2 {
				response := httptest.NewRecorder()
				requestQuery := query
				if index == 1 {
					requestQuery = ""
				}
				service.Routes().ServeHTTP(response, authenticatedRequest(http.MethodGet, "/v1/media/"+series.ID+"/episodes"+requestQuery, ""))
				var payload ListResponse[Episode]
				if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &payload) != nil || len(payload.Items) != 1 || payload.Items[0].ID != "1:episode:repaired" {
					t.Fatalf("incomplete snapshot was not repaired: code=%d body=%s", response.Code, response.Body.String())
				}
			}
			if calls.Load() != 1 {
				t.Fatalf("repaired snapshot needed %d provider calls; want one", calls.Load())
			}
		})
	}
}

func TestEpisodeProviderClockCannotForceRepeatedRefreshes(t *testing.T) {
	observedAt := time.Date(2026, 10, 17, 10, 0, 0, 0, time.UTC)
	providerFuture := observedAt.Add(24 * time.Hour)
	series := Media{AddedAt: &providerFuture, UpdatedAt: observedAt}
	if !seriesEpisodeRevisionNeedsRefresh(series, observedAt.Add(-time.Minute)) {
		t.Fatal("newly observed provider revision should refresh an older snapshot")
	}
	if seriesEpisodeRevisionNeedsRefresh(series, observedAt.Add(time.Second)) {
		t.Fatal("provider clock in the future repeatedly invalidated a freshly fetched snapshot")
	}
	providerPast := observedAt.Add(-time.Hour)
	series.AddedAt = &providerPast
	if seriesEpisodeRevisionNeedsRefresh(series, observedAt.Add(-time.Minute)) {
		t.Fatal("ordinary catalog sync invalidated an unchanged episode collection")
	}
}
