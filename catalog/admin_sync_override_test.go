package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestAdminShrinkOverrideIsAuthenticatedAndDoesNotPersist(t *testing.T) {
	var replaceLiveWithMovie atomic.Bool
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var response any = []any{}
		switch r.URL.Query().Get("action") {
		case "get_live_categories":
			response = []map[string]any{{"category_id": "LIVE-category-000", "category_name": "Live"}}
		case "get_vod_categories":
			response = []map[string]any{{"category_id": "MOVIE-category-000", "category_name": "Movies"}}
		case "get_live_streams":
			if !replaceLiveWithMovie.Load() {
				response = []map[string]any{{
					"stream_id":           "LIVE-000",
					"name":                "Retained Live",
					"category_id":         "LIVE-category-000",
					"container_extension": "ts",
				}}
			}
		case "get_vod_streams":
			if replaceLiveWithMovie.Load() {
				response = []map[string]any{{
					"stream_id":           "replacement",
					"name":                "Replacement Movie",
					"category_id":         "MOVIE-category-000",
					"container_extension": "mp4",
				}}
			}
		}
		writeJSON(w, http.StatusOK, response)
	}))
	defer upstream.Close()

	store, provider := newAtomicCatalogFixture(t)
	seedCatalogShape(t, store, provider, 1, map[string]int{ContentLive: 100}, map[string]int{ContentLive: 1})
	service := NewService(Config{
		UpstreamBaseURL:             upstream.URL,
		UpstreamUsername:            "upstream-user",
		UpstreamPassword:            "upstream-password",
		ProviderName:                "admin-override-test",
		UserAgent:                   "admin-override-test",
		AdminUsername:               "admin",
		AdminPassword:               "secret",
		MinimumCatalogRetainedRatio: defaultMinimumCatalogRetainedRatio,
	}, store)
	handler := service.Routes()

	unauthorized := httptest.NewRecorder()
	handler.ServeHTTP(unauthorized, httptest.NewRequest(http.MethodPost, "/admin/sync?allow_destructive_shrink=true", nil))
	if unauthorized.Code != http.StatusUnauthorized {
		t.Fatalf("unauthorized override status = %d, want 401", unauthorized.Code)
	}

	overrideResponse := performAdminSync(t, handler, "/admin/sync?allow_destructive_shrink=true")
	if overrideResponse.AllowDestructiveShrink != true {
		t.Fatal("accepted admin response did not acknowledge the destructive-shrink override")
	}
	waitForSyncRun(t, store, service, 1, "succeeded")
	assertPublishedShape(t, store, 2, 1, 2)
	assertArchiveState(t, store, 99, 0, 0, 0)

	replaceLiveWithMovie.Store(true)
	normalResponse := performAdminSync(t, handler, "/admin/sync")
	if normalResponse.AllowDestructiveShrink {
		t.Fatal("destructive-shrink override leaked into the next admin sync")
	}
	waitForSyncRun(t, store, service, 2, "failed")
	assertPublishedShape(t, store, 2, 1, 2)
}

type adminSyncResponse struct {
	Status                 string `json:"status"`
	SyncRunning            bool   `json:"sync_running"`
	AllowDestructiveShrink bool   `json:"allow_destructive_shrink"`
}

func performAdminSync(t *testing.T, handler http.Handler, target string) adminSyncResponse {
	t.Helper()
	recorder := httptest.NewRecorder()
	request := httptest.NewRequest(http.MethodPost, target, nil)
	request.SetBasicAuth("admin", "secret")
	handler.ServeHTTP(recorder, request)
	if recorder.Code != http.StatusAccepted {
		t.Fatalf("admin sync response = %d %s", recorder.Code, recorder.Body.String())
	}
	var response adminSyncResponse
	if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if response.Status != "accepted" || !response.SyncRunning {
		t.Fatalf("admin sync response = %#v", response)
	}
	return response
}

func waitForSyncRun(t *testing.T, store *Store, service *Service, minimumRunID int64, wantStatus string) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		run, err := store.LastSyncRun(t.Context())
		if err != nil {
			t.Fatal(err)
		}
		if run != nil && run.ID >= minimumRunID && run.Status == wantStatus && !service.syncRunning.Load() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	run, err := store.LastSyncRun(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	t.Fatalf("sync run did not reach id >= %d with status %q: %#v", minimumRunID, wantStatus, run)
}
