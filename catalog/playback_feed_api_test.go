package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func authenticatedRequest(method, target, body string) *http.Request {
	request := httptest.NewRequest(method, target, strings.NewReader(body))
	if target == "/v1/feed" || strings.HasPrefix(target, "/v1/feed?") ||
		target == "/v1/interactions" || strings.HasPrefix(target, "/v1/progress/") {
		request.SetBasicAuth("household", "read-secret")
	} else {
		request.Header.Set("Authorization", "Bearer read-token")
	}
	if body != "" {
		request.Header.Set("Content-Type", "application/json")
	}
	return request
}

func withLegacyPersonalizationForTest(config Config) Config {
	config.ReadUsername = "household"
	config.ReadPassword = "read-secret"
	config.LegacyPersonalization = LegacyPersonalizationConfig{
		Enabled: true,
	}
	return config
}

func TestProgressAndFeedRoutesRequireReadAuthAndReturnCanonicalState(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store)
	handler := service.Routes()

	requestBody := `{"position_ms":120000,"duration_ms":6000000,"completed":false,"played_at":"2026-08-12T10:00:00.123Z","event_id":"android-1"}`
	unauthorized := httptest.NewRecorder()
	handler.ServeHTTP(unauthorized, httptest.NewRequest(http.MethodPut, "/v1/progress/"+movie.ID, strings.NewReader(requestBody)))
	if unauthorized.Code != http.StatusUnauthorized {
		t.Fatalf("unauthorized status = %d", unauthorized.Code)
	}
	assertPrivateNoStore(t, unauthorized)

	put := httptest.NewRecorder()
	handler.ServeHTTP(put, authenticatedRequest(http.MethodPut, "/v1/progress/"+movie.ID, requestBody))
	if put.Code != http.StatusOK {
		t.Fatalf("put status = %d: %s", put.Code, put.Body.String())
	}
	assertPrivateNoStore(t, put)
	var response ProgressMutationResponse
	if err := json.NewDecoder(put.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if !response.Applied || response.State.MediaID != movie.ID || response.State.MediaType != ContentMovie ||
		response.State.EventID != "android-1" || response.State.Revision != 1 {
		t.Fatalf("put response = %#v", response)
	}
	if response.State.SourceOrigin == nil || response.State.SourceOrigin.MediaID != movie.ID ||
		response.State.SourceOrigin.MediaType != ContentMovie || response.State.SourceOrigin.EventID != "android-1" || !response.State.SourceOrigin.Available {
		t.Fatalf("legacy movie mutation lost its actual source: %+v", response.State.SourceOrigin)
	}

	feed := httptest.NewRecorder()
	handler.ServeHTTP(feed, authenticatedRequest(http.MethodGet, "/v1/feed?limit=10&include_locked=false", ""))
	if feed.Code != http.StatusOK {
		t.Fatalf("feed status = %d: %s", feed.Code, feed.Body.String())
	}
	assertPrivateNoStore(t, feed)
	var feedResponse FeedResponse
	if err := json.NewDecoder(feed.Body).Decode(&feedResponse); err != nil {
		t.Fatal(err)
	}
	if feedResponse.ProfileID != singleHouseholdProfileID || len(feedResponse.Sections) != 1 ||
		len(feedResponse.Sections[0].Items) != 1 || feedResponse.Sections[0].Items[0].Progress == nil {
		t.Fatalf("feed response = %#v", feedResponse)
	}
	if feedResponse.GeneratedAt.Nanosecond()%int(time.Millisecond) != 0 {
		t.Fatalf("generated_at has sub-millisecond precision: %s", feedResponse.GeneratedAt.Format(time.RFC3339Nano))
	}
	if source := feedResponse.Sections[0].Items[0].SourceOrigin; source == nil || source.MediaID != movie.ID || source.EventID != "android-1" {
		t.Fatalf("legacy feed lost actual source: %+v", source)
	}

	remove := httptest.NewRecorder()
	handler.ServeHTTP(remove, authenticatedRequest(http.MethodDelete, "/v1/progress/"+movie.ID,
		`{"played_at":"2026-08-12T10:01:00.123Z","event_id":"android-remove"}`))
	if remove.Code != http.StatusOK {
		t.Fatalf("delete status = %d: %s", remove.Code, remove.Body.String())
	}
	assertPrivateNoStore(t, remove)
	if err := json.NewDecoder(remove.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if !response.Applied || !response.State.Removed || response.State.EventID != "android-remove" || response.State.Revision != 2 {
		t.Fatalf("delete response = %#v", response)
	}
	if response.State.SourceOrigin == nil || response.State.SourceOrigin.EventID != "android-remove" || response.State.SourceOrigin.MediaID != movie.ID {
		t.Fatalf("legacy removal lost actual source: %+v", response.State.SourceOrigin)
	}
}

func assertPrivateNoStore(t *testing.T, recorder *httptest.ResponseRecorder) {
	t.Helper()
	if got := recorder.Header().Get("Cache-Control"); got != "private, no-store" {
		t.Fatalf("Cache-Control = %q", got)
	}
	if got := recorder.Header().Values("Vary"); len(got) != 1 || got[0] != "Authorization" {
		t.Fatalf("Vary = %q", got)
	}
}

func TestPersonalizedRoutesSetNoStoreBeforeAuthAndMethodDispatch(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	handler := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store).Routes()
	for _, request := range []*http.Request{
		httptest.NewRequest(http.MethodGet, "/v1/feed", nil),
		httptest.NewRequest(http.MethodPut, "/v1/progress/"+movie.ID, strings.NewReader(`{}`)),
		httptest.NewRequest(http.MethodPost, "/v1/feed", nil),
		httptest.NewRequest(http.MethodGet, "/v1/progress/"+movie.ID, nil),
	} {
		recorder := httptest.NewRecorder()
		handler.ServeHTTP(recorder, request)
		assertPrivateNoStore(t, recorder)
	}
}

func TestFeedAndProgressRejectAdminOnlyCredentials(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(Config{
		ReadUsername:          "household",
		ReadPassword:          "read-secret",
		AdminUsername:         "operator",
		AdminPassword:         "admin-secret",
		LegacyPersonalization: LegacyPersonalizationConfig{Enabled: true},
	}, store)
	for _, test := range []struct {
		method string
		path   string
		body   string
	}{
		{method: http.MethodGet, path: "/v1/feed"},
		{method: http.MethodPut, path: "/v1/progress/" + movie.ID, body: `{"position_ms":1,"duration_ms":1,"completed":false,"played_at":"2026-08-12T10:00:00Z","event_id":"isolation"}`},
	} {
		request := httptest.NewRequest(test.method, test.path, strings.NewReader(test.body))
		request.SetBasicAuth("operator", "admin-secret")
		recorder := httptest.NewRecorder()
		service.Routes().ServeHTTP(recorder, request)
		if recorder.Code != http.StatusUnauthorized {
			t.Fatalf("admin credential accessed %s: %d %s", test.path, recorder.Code, recorder.Body.String())
		}
	}
}

func TestDeletingSeriesProgressDoesNotCreateRecommendationFeedback(t *testing.T) {
	store, _, series, _ := newFeedFixture(t)
	publishFixtureRecommendationSnapshot(t, store, series.ID)
	handler := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store).Routes()

	getFeed := func() FeedResponse {
		t.Helper()
		recorder := httptest.NewRecorder()
		handler.ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/feed?limit=10", ""))
		if recorder.Code != http.StatusOK {
			t.Fatalf("feed = %d: %s", recorder.Code, recorder.Body.String())
		}
		var response FeedResponse
		if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
			t.Fatal(err)
		}
		return response
	}
	containsSeries := func(feed FeedResponse) bool {
		for _, section := range feed.Sections {
			for _, item := range section.Items {
				if item.MediaID == series.ID {
					return true
				}
			}
		}
		return false
	}
	if !containsSeries(getFeed()) {
		t.Fatal("fixture series was not initially recommended")
	}

	body := `{"played_at":"2026-08-12T10:00:00.123Z","event_id":"dismiss-series-1"}`
	remove := httptest.NewRecorder()
	handler.ServeHTTP(remove, authenticatedRequest(http.MethodDelete, "/v1/progress/"+series.ID, body))
	if remove.Code != http.StatusOK {
		t.Fatalf("delete series = %d: %s", remove.Code, remove.Body.String())
	}
	assertPrivateNoStore(t, remove)
	var mutation ProgressMutationResponse
	if err := json.NewDecoder(remove.Body).Decode(&mutation); err != nil {
		t.Fatal(err)
	}
	if !mutation.Applied || !mutation.State.Removed || mutation.State.MediaType != ContentSeries ||
		mutation.State.MediaID != series.ID || mutation.State.PositionMS != 0 || mutation.State.DurationMS != 0 {
		t.Fatalf("series tombstone = %#v", mutation)
	}

	retry := httptest.NewRecorder()
	handler.ServeHTTP(retry, authenticatedRequest(http.MethodDelete, "/v1/progress/"+series.ID, body))
	if retry.Code != http.StatusOK {
		t.Fatalf("retry series delete = %d: %s", retry.Code, retry.Body.String())
	}
	if err := json.NewDecoder(retry.Body).Decode(&mutation); err != nil {
		t.Fatal(err)
	}
	if mutation.Applied || !mutation.State.Removed || mutation.State.EventID != "dismiss-series-1" {
		t.Fatalf("series delete retry = %#v", mutation)
	}
	if !containsSeries(getFeed()) {
		t.Fatal("progress removal incorrectly suppressed an independent recommendation")
	}
	var feedbackRows int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM recommendation_feedback`).Scan(&feedbackRows); err != nil {
		t.Fatal(err)
	}
	if feedbackRows != 0 {
		t.Fatalf("progress removal created %d recommendation feedback rows", feedbackRows)
	}

	put := httptest.NewRecorder()
	handler.ServeHTTP(put, authenticatedRequest(http.MethodPut, "/v1/progress/"+series.ID,
		`{"position_ms":1,"duration_ms":1,"completed":false,"played_at":"2026-08-12T10:01:00Z","event_id":"series-progress"}`))
	if put.Code != http.StatusUnprocessableEntity {
		t.Fatalf("series PUT = %d, want 422: %s", put.Code, put.Body.String())
	}
}

func TestProgressRouteValidationAndConflictStatuses(t *testing.T) {
	store, movie, series, _ := newFeedFixture(t)
	service := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store)
	handler := service.Routes()
	tests := []struct {
		name   string
		path   string
		body   string
		status int
	}{
		{name: "unknown field", path: movie.ID, body: `{"position_ms":1,"duration_ms":1,"completed":false,"played_at":"2026-08-12T10:00:00Z","event_id":"a","extra":true}`, status: http.StatusBadRequest},
		{name: "missing event", path: movie.ID, body: `{"position_ms":1,"duration_ms":1,"completed":false,"played_at":"2026-08-12T10:00:00Z"}`, status: http.StatusBadRequest},
		{name: "negative position", path: movie.ID, body: `{"position_ms":-1,"duration_ms":1,"completed":false,"played_at":"2026-08-12T10:00:00Z","event_id":"b"}`, status: http.StatusBadRequest},
		{name: "unsupported series", path: series.ID, body: `{"position_ms":1,"duration_ms":1,"completed":false,"played_at":"2026-08-12T10:00:00Z","event_id":"c"}`, status: http.StatusUnprocessableEntity},
		{name: "missing target", path: "1:movie:missing", body: `{"position_ms":1,"duration_ms":1,"completed":false,"played_at":"2026-08-12T10:00:00Z","event_id":"d"}`, status: http.StatusNotFound},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			recorder := httptest.NewRecorder()
			handler.ServeHTTP(recorder, authenticatedRequest(http.MethodPut, "/v1/progress/"+test.path, test.body))
			if recorder.Code != test.status {
				t.Fatalf("status = %d, want %d: %s", recorder.Code, test.status, recorder.Body.String())
			}
		})
	}

	first := `{"position_ms":1,"duration_ms":1,"completed":false,"played_at":"2026-08-12T10:00:00Z","event_id":"same-event"}`
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, authenticatedRequest(http.MethodPut, "/v1/progress/"+movie.ID, first))
	if response.Code != http.StatusOK {
		t.Fatalf("first event = %d: %s", response.Code, response.Body.String())
	}
	conflict := httptest.NewRecorder()
	handler.ServeHTTP(conflict, authenticatedRequest(http.MethodPut, "/v1/progress/"+movie.ID,
		`{"position_ms":2,"duration_ms":2,"completed":false,"played_at":"2026-08-12T10:00:00Z","event_id":"same-event"}`))
	if conflict.Code != http.StatusConflict {
		t.Fatalf("conflict = %d: %s", conflict.Code, conflict.Body.String())
	}
}

func TestSeriesEpisodesFallsBackToDurableCacheWithoutFeedUpstreamCalls(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	if _, err := store.db.Exec(`UPDATE episode_cache SET fetched_at=? WHERE series_id=?`, time.Now().Add(-time.Hour).UnixMilli(), series.ID); err != nil {
		t.Fatal(err)
	}
	var calls atomic.Int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		http.Error(w, "temporary provider failure", http.StatusBadGateway)
	}))
	defer upstream.Close()
	service := NewService(withLegacyPersonalizationForTest(Config{
		ReadToken:        "read-token",
		UpstreamBaseURL:  upstream.URL,
		UpstreamUsername: "user",
		UpstreamPassword: "pass",
	}), store)
	handler := service.Routes()

	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+series.ID+"/episodes?refresh=true", ""))
	if recorder.Code != http.StatusOK {
		t.Fatalf("episode fallback = %d: %s", recorder.Code, recorder.Body.String())
	}
	if recorder.Header().Get("Warning") == "" {
		t.Fatal("episode fallback omitted stale Warning header")
	}
	var response ListResponse[Episode]
	if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if len(response.Items) != len(episodes) || response.Items[0].SeriesID != series.ID ||
		response.Items[0].SeriesName != series.Name {
		t.Fatalf("cached response = %#v", response.Items)
	}
	upstreamCalls := calls.Load()

	feed := httptest.NewRecorder()
	handler.ServeHTTP(feed, authenticatedRequest(http.MethodGet, "/v1/feed", ""))
	if feed.Code != http.StatusOK {
		t.Fatalf("feed = %d: %s", feed.Code, feed.Body.String())
	}
	if calls.Load() != upstreamCalls {
		t.Fatalf("feed called upstream: before=%d after=%d", upstreamCalls, calls.Load())
	}
}

func TestSeriesEpisodesFallsBackToDurableCacheOnUpstreamTimeout(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	if _, err := store.db.Exec(`UPDATE episode_cache SET fetched_at=? WHERE series_id=?`, time.Now().Add(-time.Hour).UnixMilli(), series.ID); err != nil {
		t.Fatal(err)
	}
	upstream := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		<-r.Context().Done()
	}))
	defer upstream.Close()
	service := NewService(Config{
		ReadToken:        "read-token",
		UpstreamBaseURL:  upstream.URL,
		UpstreamUsername: "user",
		UpstreamPassword: "pass",
	}, store)
	service.episodeFetchTimeout = 20 * time.Millisecond
	recorder := httptest.NewRecorder()
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+series.ID+"/episodes?refresh=true", ""))
	if recorder.Code != http.StatusOK || recorder.Header().Get("X-OpenIPTV-Episode-Cache") != "stale" {
		t.Fatalf("timeout fallback = %d headers=%v body=%s", recorder.Code, recorder.Header(), recorder.Body.String())
	}
	var response ListResponse[Episode]
	if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if len(response.Items) != len(episodes) || response.Items[1].ID != episodes[1].ID {
		t.Fatalf("timeout cached episodes = %#v", response.Items)
	}
}

func TestSeriesEpisodesReturnsCachedSuccessfulEmptySnapshotOnUpstreamFailure(t *testing.T) {
	store, _, series, _ := newFeedFixture(t)
	if err := store.CacheEpisodes(t.Context(), series, nil); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`UPDATE episode_cache SET fetched_at=? WHERE series_id=?`, time.Now().Add(-time.Hour).UnixMilli(), series.ID); err != nil {
		t.Fatal(err)
	}
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		http.Error(w, "provider unavailable", http.StatusBadGateway)
	}))
	defer upstream.Close()
	service := NewService(Config{
		ReadToken: "read-token", UpstreamBaseURL: upstream.URL,
		UpstreamUsername: "user", UpstreamPassword: "pass",
	}, store)
	recorder := httptest.NewRecorder()
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+series.ID+"/episodes?refresh=true", ""))
	if recorder.Code != http.StatusOK || recorder.Header().Get("X-OpenIPTV-Episode-Cache") != "stale" {
		t.Fatalf("empty fallback = %d headers=%v body=%s", recorder.Code, recorder.Header(), recorder.Body.String())
	}
	var response ListResponse[Episode]
	if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if response.Items == nil || len(response.Items) != 0 {
		t.Fatalf("empty cached items = %#v", response.Items)
	}
}

func TestSeriesEpisodeSuccessPopulatesDurableCacheAndIdentity(t *testing.T) {
	store, _, series, _ := newFeedFixture(t)
	if _, err := store.db.Exec(`DELETE FROM episodes`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`DELETE FROM episode_cache`); err != nil {
		t.Fatal(err)
	}
	var calls atomic.Int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, `{"episodes":{"1":[{"id":"fresh-episode","episode_num":1,"title":"Fresh","container_extension":"mp4","info":{"duration_secs":1200}}]}}`)
	}))
	defer upstream.Close()
	service := NewService(Config{
		ReadToken:        "read-token",
		UpstreamBaseURL:  upstream.URL,
		UpstreamUsername: "user",
		UpstreamPassword: "pass",
	}, store)
	recorder := httptest.NewRecorder()
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/"+series.ID+"/episodes", ""))
	if recorder.Code != http.StatusOK {
		t.Fatalf("episodes = %d: %s", recorder.Code, recorder.Body.String())
	}
	data := bytes.NewBuffer(recorder.Body.Bytes())
	var response ListResponse[Episode]
	if err := json.NewDecoder(data).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if len(response.Items) != 1 || response.Items[0].ID != "1:episode:fresh-episode" ||
		response.Items[0].SeriesID != series.ID || response.Items[0].SeriesName != series.Name {
		t.Fatalf("response = %#v", response.Items)
	}
	cached, err := store.EpisodeByID(t.Context(), response.Items[0].ID)
	if err != nil || cached == nil || cached.SeriesID != series.ID {
		t.Fatalf("cache = %#v err=%v", cached, err)
	}
	cacheHit := httptest.NewRecorder()
	service.Routes().ServeHTTP(cacheHit, authenticatedRequest(http.MethodGet, "/v1/media/"+series.ID+"/episodes", ""))
	if cacheHit.Code != http.StatusOK || cacheHit.Header().Get("X-OpenIPTV-Episode-Cache") != "hit" || calls.Load() != 1 {
		t.Fatalf("fresh cache = %d headers=%v upstream_calls=%d body=%s", cacheHit.Code, cacheHit.Header(), calls.Load(), cacheHit.Body.String())
	}
}

func TestEpisodeResponsesExposeNormalizedMediaSegments(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	identity := mediaSegmentIdentity{
		MediaID: episodes[0].ID, MediaType: MediaTypeEpisode, ParentSeriesID: series.ID,
		SeriesTitle: series.Name, SeasonNumber: 1, EpisodeNumber: 1,
	}
	if err := store.ReplaceMediaSegments(t.Context(), identity, MediaSegmentSourceSkipDB, []MediaSegment{{
		Type: MediaSegmentIntro, StartMS: 30_000, EndMS: 90_000,
		SourceDurationMS: 2_400_000, Match: "exact", AlgorithmVersion: skipDBMatchAlgorithm,
	}}, time.Now()); err != nil {
		t.Fatal(err)
	}
	service := NewService(Config{ReadToken: "read-token"}, store)

	episodeList := httptest.NewRecorder()
	service.Routes().ServeHTTP(episodeList, authenticatedRequest(
		http.MethodGet, "/v1/media/"+series.ID+"/episodes", "",
	))
	if episodeList.Code != http.StatusOK {
		t.Fatalf("episode list = %d: %s", episodeList.Code, episodeList.Body.String())
	}
	var episodesResponse ListResponse[Episode]
	if err := json.NewDecoder(episodeList.Body).Decode(&episodesResponse); err != nil {
		t.Fatal(err)
	}
	if len(episodesResponse.Items) != 2 || len(episodesResponse.Items[0].Segments) != 1 ||
		episodesResponse.Items[0].Segments[0].Type != MediaSegmentIntro {
		t.Fatalf("episode response segments = %#v", episodesResponse.Items)
	}

	segmentList := httptest.NewRecorder()
	service.Routes().ServeHTTP(segmentList, authenticatedRequest(
		http.MethodGet, "/v1/media/"+episodes[0].ID+"/segments", "",
	))
	if segmentList.Code != http.StatusOK {
		t.Fatalf("segment list = %d: %s", segmentList.Code, segmentList.Body.String())
	}
	var segmentsResponse ListResponse[MediaSegment]
	if err := json.NewDecoder(segmentList.Body).Decode(&segmentsResponse); err != nil {
		t.Fatal(err)
	}
	if len(segmentsResponse.Items) != 1 || segmentsResponse.Items[0].Source != MediaSegmentSourceSkipDB {
		t.Fatalf("segment endpoint = %#v", segmentsResponse.Items)
	}
}

func TestFeedLimitAndLockedQueriesAreStrict(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store)
	for _, target := range []string{
		"/v1/feed?limit=0",
		"/v1/feed?limit=51",
		"/v1/feed?include_locked=1",
		"/v1/feed?include_locked=true&include_locked=false",
		"/v1/feed?content_type=",
		"/v1/feed?content_type=LIVE",
		"/v1/feed?content_type=MOVIE&content_type=SERIES",
	} {
		recorder := httptest.NewRecorder()
		service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, target, ""))
		if recorder.Code != http.StatusBadRequest {
			t.Fatalf("%s = %d: %s", target, recorder.Code, recorder.Body.String())
		}
	}
}

func TestFeedContentTypeQueryIsCaseInsensitiveAndScoped(t *testing.T) {
	store, movie, _, episodes := newFeedFixture(t)
	now := time.Date(2026, 8, 15, 12, 0, 0, 0, time.UTC)
	if _, _, err := store.PutProgress(t.Context(), movie.ID, ProgressMutationRequest{
		PositionMS: 60_000, DurationMS: 6_000_000, PlayedAt: now,
		EventID: "api-scoped-movie",
	}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.PutProgress(t.Context(), episodes[0].ID, ProgressMutationRequest{
		PositionMS: 60_000, DurationMS: 2_400_000, PlayedAt: now.Add(time.Minute),
		EventID: "api-scoped-series",
	}); err != nil {
		t.Fatal(err)
	}

	handler := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store).Routes()
	for _, test := range []struct {
		query    string
		wantKind string
	}{
		{query: "movie", wantKind: ContentMovie},
		{query: "series", wantKind: MediaTypeEpisode},
	} {
		recorder := httptest.NewRecorder()
		handler.ServeHTTP(recorder, authenticatedRequest(
			http.MethodGet,
			"/v1/feed?limit=10&content_type="+test.query,
			"",
		))
		if recorder.Code != http.StatusOK {
			t.Fatalf("content_type=%s status = %d: %s", test.query, recorder.Code, recorder.Body.String())
		}
		var response FeedResponse
		if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
			t.Fatal(err)
		}
		if len(response.Sections) != 1 || len(response.Sections[0].Items) != 1 ||
			response.Sections[0].Items[0].Kind != test.wantKind {
			t.Fatalf("content_type=%s response = %#v", test.query, response.Sections)
		}
	}
}

func TestEpisodeFeedJSONContractIsSelfDescribing(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	_, _, err := store.PutProgress(t.Context(), episodes[0].ID, ProgressMutationRequest{
		PositionMS: 200_000, DurationMS: 2_400_000,
		PlayedAt: time.Date(2026, 8, 12, 10, 0, 0, 0, time.UTC), EventID: "episode-json-contract",
	})
	if err != nil {
		t.Fatal(err)
	}
	service := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store)
	recorder := httptest.NewRecorder()
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/feed?limit=1", ""))
	if recorder.Code != http.StatusOK {
		t.Fatalf("feed = %d: %s", recorder.Code, recorder.Body.String())
	}
	var document map[string]any
	if err := json.NewDecoder(recorder.Body).Decode(&document); err != nil {
		t.Fatal(err)
	}
	sections := document["sections"].([]any)
	item := sections[0].(map[string]any)["items"].([]any)[0].(map[string]any)
	if item["media_id"] != episodes[0].ID || item["provider_id"] != float64(1) ||
		item["kind"] != MediaTypeEpisode || item["continuation_type"] != ContinuationTypeContinue {
		t.Fatalf("common episode identity = %#v", item)
	}
	if _, present := item["media"]; present {
		t.Fatalf("episode item unexpectedly contains media: %#v", item)
	}
	episode := item["episode"].(map[string]any)
	if episode["id"] != episodes[0].ID || episode["provider_id"] != float64(1) ||
		episode["series_id"] != series.ID || episode["series_remote_id"] != series.RemoteID ||
		episode["series_name"] != series.Name || episode["season_number"] != float64(1) ||
		episode["episode_number"] != float64(1) {
		t.Fatalf("episode object = %#v", episode)
	}
	parent := item["parent_series"].(map[string]any)
	if parent["id"] != series.ID || parent["provider_id"] != float64(1) || parent["type"] != ContentSeries {
		t.Fatalf("parent series = %#v", parent)
	}
	progress := item["progress"].(map[string]any)
	if progress["media_id"] != episodes[0].ID || progress["parent_series_id"] != series.ID ||
		progress["media_type"] != MediaTypeEpisode || progress["removed"] != false ||
		progress["event_id"] != "episode-json-contract" {
		t.Fatalf("progress = %#v", progress)
	}
}

func TestProgressJSONBodyLimit(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store)
	body := `{"position_ms":1,"played_at":"2026-08-12T10:00:00Z","event_id":"` + strings.Repeat("x", 70<<10) + `"}`
	recorder := httptest.NewRecorder()
	request := authenticatedRequest(http.MethodPut, "/v1/progress/"+movie.ID, body)
	service.Routes().ServeHTTP(recorder, request)
	if recorder.Code != http.StatusBadRequest {
		t.Fatalf("oversize = %d: %s", recorder.Code, recorder.Body.String())
	}
}

func TestProgressTimestampPreservesMillisecondOrdering(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store)
	handler := service.Routes()
	firstAt := time.Date(2026, 8, 12, 10, 0, 0, 100_000_000, time.UTC)
	secondAt := firstAt.Add(time.Millisecond)
	for index, playedAt := range []time.Time{firstAt, secondAt} {
		body, err := json.Marshal(ProgressMutationRequest{
			PositionMS: int64(index + 1), PlayedAt: playedAt, EventID: "event-" + playedAt.Format(time.RFC3339Nano),
		})
		if err != nil {
			t.Fatal(err)
		}
		recorder := httptest.NewRecorder()
		request := httptest.NewRequest(http.MethodPut, "/v1/progress/"+movie.ID, bytes.NewReader(body))
		request.SetBasicAuth("household", "read-secret")
		handler.ServeHTTP(recorder, request)
		if recorder.Code != http.StatusOK {
			t.Fatalf("progress %d = %d: %s", index, recorder.Code, recorder.Body.String())
		}
	}
	state, err := store.PlaybackState(t.Context(), movie.ID)
	if err != nil || state.PositionMS != 2 || !state.PlayedAt.Equal(secondAt) {
		t.Fatalf("state = %#v err=%v", state, err)
	}
}

func TestFutureClockAPIReturnsClampedCanonicalTimestamp(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	service := NewService(withLegacyPersonalizationForTest(Config{ReadToken: "read-token"}), store)
	before := time.Now().UTC().Truncate(time.Millisecond)
	recorder := httptest.NewRecorder()
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodPut, "/v1/progress/"+movie.ID,
		`{"position_ms":1,"duration_ms":1,"completed":false,"played_at":"2099-01-01T00:00:00Z","event_id":"future-api"}`))
	after := time.Now().UTC().Truncate(time.Millisecond)
	if recorder.Code != http.StatusOK {
		t.Fatalf("future API = %d: %s", recorder.Code, recorder.Body.String())
	}
	var response ProgressMutationResponse
	if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if !response.Applied || response.State.EventID != "future-api" ||
		response.State.PlayedAt.Before(before) || response.State.PlayedAt.After(after) ||
		response.State.PlayedAt.Nanosecond()%int(time.Millisecond) != 0 {
		t.Fatalf("future canonical ACK = %#v, receive=%s..%s", response, before, after)
	}
}

func TestConcurrentProgressPutsConvergeOnNewestOrderingKey(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	base := time.Date(2026, 8, 12, 10, 0, 0, 0, time.UTC)
	const workers = 40
	start := make(chan struct{})
	var wait sync.WaitGroup
	errorsFound := make(chan error, workers)
	for index := 0; index < workers; index++ {
		index := index
		wait.Add(1)
		go func() {
			defer wait.Done()
			<-start
			_, _, err := store.PutProgress(context.Background(), movie.ID, ProgressMutationRequest{
				PositionMS: int64(index + 1),
				DurationMS: 6_000_000,
				PlayedAt:   base.Add(time.Duration(index) * time.Millisecond),
				EventID:    fmt.Sprintf("concurrent-%02d", index),
			})
			if err != nil {
				errorsFound <- err
			}
		}()
	}
	close(start)
	wait.Wait()
	close(errorsFound)
	for err := range errorsFound {
		t.Errorf("concurrent put: %v", err)
	}
	state, err := store.PlaybackState(t.Context(), movie.ID)
	if err != nil {
		t.Fatal(err)
	}
	if state.PositionMS != workers || state.EventID != "concurrent-39" ||
		!state.PlayedAt.Equal(base.Add(39*time.Millisecond)) {
		t.Fatalf("canonical state = %#v", state)
	}
	var eventCount int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM playback_events WHERE media_id=?`, movie.ID).Scan(&eventCount); err != nil {
		t.Fatal(err)
	}
	if eventCount != workers {
		t.Fatalf("events = %d, want %d", eventCount, workers)
	}
}
