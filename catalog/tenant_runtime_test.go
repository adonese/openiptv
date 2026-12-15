package main

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestTenantRuntimeDoesNotServeEmptyOrPreviousProviderCatalogWhileSyncing(t *testing.T) {
	runtime := &TenantRuntime{}
	called := false
	handler := runtime.readinessHandler(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		called = true
		w.WriteHeader(http.StatusNoContent)
	}))
	for _, path := range []string{"/v1/catalog", "/v1/media", "/v1/me/home", "/v1/me/sync", "/v1/media/old-credential-url"} {
		called = false
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, httptest.NewRequest(http.MethodGet, path, nil))
		if called || response.Code != http.StatusServiceUnavailable || response.Header().Get("Retry-After") != "3" || !strings.Contains(response.Body.String(), "catalog_sync_pending") {
			t.Fatalf("pending %s response=%d %s", path, response.Code, response.Body.String())
		}
		assertPrivateNoStore(t, response)
	}
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "/v1/status", nil))
	if response.Code != http.StatusNoContent {
		t.Fatalf("pending status unavailable: %d", response.Code)
	}
	runtime.ready.Store(true)
	response = httptest.NewRecorder()
	handler.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "/v1/catalog", nil))
	if response.Code != http.StatusNoContent {
		t.Fatalf("synced catalog unavailable: %d", response.Code)
	}
}

func TestManagedSourceRevisionInvalidatesURLsAndRetainsPersonalProgress(t *testing.T) {
	store, movie, series, episodes := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "tenant-owner")
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.AccountPutProgress(t.Context(), scope, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 60_000, DurationMS: 600_000, PlayedAt: time.Now().UTC(), EventID: "before-password-change",
	}); err != nil {
		t.Fatal(err)
	}
	if revision, err := store.managedSourceRevision(t.Context()); err != nil || revision != 0 {
		t.Fatalf("new source revision=%d err=%v", revision, err)
	}
	if err := store.completeManagedSourceRevision(t.Context(), 1, false); err != nil {
		t.Fatal(err)
	}
	if _, err := store.RecordVideoTrackObservation(t.Context(), movie.ID, 3840, 2160); err != nil {
		t.Fatal(err)
	}
	if observed, err := store.MediaByID(t.Context(), movie.ID); err != nil || observed == nil || observed.VideoMetadata == nil {
		t.Fatalf("old source observation not installed=%+v err=%v", observed, err)
	}
	if episode, err := store.EpisodeByID(t.Context(), episodes[0].ID); err != nil || episode == nil {
		t.Fatalf("unchanged source lost cached episode=%+v err=%v", episode, err)
	}
	if err := store.completeManagedSourceRevision(t.Context(), 2, true); err != nil {
		t.Fatal(err)
	}
	if observed, err := store.MediaByID(t.Context(), movie.ID); err != nil || observed == nil || observed.VideoMetadata != nil {
		t.Fatalf("new source retained old source dimensions=%+v err=%v", observed, err)
	}
	if episode, err := store.EpisodeByID(t.Context(), episodes[0].ID); err != nil || episode != nil {
		t.Fatalf("changed source retained old credential URL episode=%+v err=%v", episode, err)
	}
	if _, fresh, err := store.FreshEpisodesForSeries(t.Context(), series.ID, series.SourceHash, time.Hour); err != nil || fresh {
		t.Fatalf("changed source retained episode freshness=%t err=%v", fresh, err)
	}
	state, err := store.AccountPlaybackState(t.Context(), scope, episodes[0].ID)
	if err != nil || state.PositionMS != 60_000 {
		t.Fatalf("source change lost personal progress=%+v err=%v", state, err)
	}
	if err := store.completeManagedSourceRevision(t.Context(), 1, true); err == nil {
		t.Fatal("stale runtime replaced a newer provider revision")
	}
	if revision, err := store.managedSourceRevision(t.Context()); err != nil || revision != 2 {
		t.Fatalf("completed source revision=%d err=%v", revision, err)
	}
}
