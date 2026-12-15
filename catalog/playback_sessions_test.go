package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func playbackSessionFixture(now time.Time) PlaybackSession {
	prepare, firstFrame := int64(420), int64(2400)
	return PlaybackSession{
		EventID: "00000000-0000-0000-0000-0000000000a1", SessionID: "00000000-0000-0000-0000-0000000000a2",
		InstallationID: "00000000-0000-0000-0000-0000000000a3", MediaID: "1:episode:447603",
		ContentType: "EPISODE", StartKind: "resume", Container: "mp4", NetworkType: "wifi", Outcome: "started",
		RequestedAt: now.Add(-30 * time.Minute).UnixMilli(), EndedAt: now.UnixMilli(),
		PrepareMS: &prepare, FirstFrameMS: &firstFrame, PlayedMS: 29 * 60_000,
		StallCount: 2, StallMS: 3500, LongestStallMS: 2500, SeekWaitCount: 1, SeekWaitMS: 800, AppVersion: "1.0-test",
	}
}

func TestPlaybackSessionValidation(t *testing.T) {
	now := time.Now().UTC()
	if !playbackSessionFixture(now).validate(now) {
		t.Fatal("fixture should be valid")
	}
	abandoned := playbackSessionFixture(now)
	abandoned.Outcome, abandoned.FirstFrameMS, abandoned.PlayedMS = "abandoned", nil, 0
	abandoned.StallCount, abandoned.StallMS, abandoned.LongestStallMS, abandoned.SeekWaitCount, abandoned.SeekWaitMS = 0, 0, 0, 0, 0
	if !abandoned.validate(now) {
		t.Fatal("an abandoned start should be valid")
	}
	failed := abandoned
	failed.Outcome, failed.ErrorCode = "failed", "http:io_bad_http_status:404"
	if !failed.validate(now) {
		t.Fatal("a failed start should be valid")
	}
	// A play held when the app went to the background is sent by the next
	// process, possibly days after it ended.
	if !playbackSessionFixture(now.Add(-50 * time.Hour)).validate(now) {
		t.Fatal("a session reported two days late should be valid")
	}
	endedByError := playbackSessionFixture(now)
	endedByError.ErrorCode = "io:io_network_connection_failed"
	if !endedByError.validate(now) {
		t.Fatal("a started session ended by an error should be valid")
	}
	invalid := map[string]func(*PlaybackSession){
		"event id":                 func(p *PlaybackSession) { p.EventID = "not-a-uuid" },
		"media id":                 func(p *PlaybackSession) { p.MediaID = "" },
		"start kind":               func(p *PlaybackSession) { p.StartKind = "autoplay" },
		"content type":             func(p *PlaybackSession) { p.ContentType = "SERIES" },
		"container":                func(p *PlaybackSession) { p.Container = "https://x" },
		"error code":               func(p *PlaybackSession) { p.ErrorCode = "has spaces" },
		"started without frame":    func(p *PlaybackSession) { p.FirstFrameMS = nil },
		"abandoned with frame":     func(p *PlaybackSession) { p.Outcome = "abandoned" },
		"failed without code":      func(p *PlaybackSession) { p.Outcome, p.FirstFrameMS = "failed", nil },
		"ends before request":      func(p *PlaybackSession) { p.EndedAt = p.RequestedAt - 1 },
		"from the future":          func(p *PlaybackSession) { p.EndedAt = now.Add(time.Hour).UnixMilli() },
		"too old":                  func(p *PlaybackSession) { p.RequestedAt = now.Add(-100 * 24 * time.Hour).UnixMilli() },
		"negative first frame":     func(p *PlaybackSession) { value := int64(-1); p.FirstFrameMS = &value },
		"longest above total":      func(p *PlaybackSession) { p.LongestStallMS = p.StallMS + 1 },
		"stall time without stall": func(p *PlaybackSession) { p.StallCount = 0 },
		"seek wait without seek":   func(p *PlaybackSession) { p.SeekWaitCount = 0 },
		"missing app version":      func(p *PlaybackSession) { p.AppVersion = "" },
	}
	for name, mutate := range invalid {
		session := playbackSessionFixture(now)
		mutate(&session)
		if session.validate(now) {
			t.Errorf("%s: accepted", name)
		}
	}
}

func TestPlaybackSessionsReplayConflictAndAtomicity(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "viewer-a")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	session := playbackSessionFixture(now)
	batch := playbackSessionBatch{SchemaVersion: 1, Sessions: []PlaybackSession{session}}
	for range 2 {
		ids, err := store.RecordPlaybackSessions(t.Context(), scope, batch, now)
		if err != nil || len(ids) != 1 || ids[0] != session.EventID {
			t.Fatalf("ids=%v err=%v", ids, err)
		}
	}
	second := session
	second.EventID = "00000000-0000-0000-0000-0000000000b1"
	changed := session
	changed.StallCount++
	_, err = store.RecordPlaybackSessions(t.Context(), scope, playbackSessionBatch{1, []PlaybackSession{second, changed}}, now)
	if !errors.Is(err, errPlaybackSessionConflict) {
		t.Fatalf("conflict error=%v", err)
	}
	var count int
	if err := store.db.QueryRow("SELECT COUNT(*) FROM playback_sessions").Scan(&count); err != nil || count != 1 {
		t.Fatalf("partial batch was committed: %d %v", count, err)
	}
	if _, err := store.RecordPlaybackSessions(t.Context(), scope, playbackSessionBatch{2, batch.Sessions}, now); !errors.Is(err, errInvalidPlaybackSession) {
		t.Fatalf("schema version error=%v", err)
	}
}

func TestPlaybackSessionsAPIAndAdminSummary(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(Config{AdminUsername: "admin", AdminPassword: "test-admin"}, store)
	service.accountVerifier = catalogVerifierMap{"token-a": {Subject: "viewer-a"}}
	handler := service.Routes()
	now := time.Now().UTC()
	resume := playbackSessionFixture(now)
	next := playbackSessionFixture(now)
	next.EventID, next.SessionID, next.StartKind = "00000000-0000-0000-0000-0000000000c1", "00000000-0000-0000-0000-0000000000c2", "next_episode"
	firstFrame := int64(1200)
	next.FirstFrameMS, next.StallCount, next.StallMS, next.LongestStallMS = &firstFrame, 0, 0, 0
	abandoned := playbackSessionFixture(now)
	abandoned.EventID, abandoned.SessionID, abandoned.Outcome = "00000000-0000-0000-0000-0000000000d1", "00000000-0000-0000-0000-0000000000d2", "abandoned"
	abandoned.FirstFrameMS, abandoned.PlayedMS, abandoned.StallCount, abandoned.StallMS, abandoned.LongestStallMS = nil, 0, 0, 0, 0
	abandoned.SeekWaitCount, abandoned.SeekWaitMS = 0, 0
	raw, _ := json.Marshal(playbackSessionBatch{1, []PlaybackSession{resume, next, abandoned}})
	target := "/v1/me/playback-sessions"
	if unauthorized := performAccountRequest(handler, http.MethodPost, target, string(raw), ""); unauthorized.Code != 401 {
		t.Fatalf("unauthorized=%d", unauthorized.Code)
	}
	response := performAccountRequest(handler, http.MethodPost, target, string(raw), "token-a")
	if response.Code != 200 || !strings.Contains(response.Body.String(), resume.EventID) {
		t.Fatalf("post=%d %s", response.Code, response.Body.String())
	}
	assertPrivateNoStore(t, response)
	unknownField := strings.Replace(string(raw), `"stall_count"`, `"stream_url":"https://x/y","stall_count"`, 1)
	if rejected := performAccountRequest(handler, http.MethodPost, target, unknownField, "token-a"); rejected.Code != 400 ||
		strings.Contains(rejected.Body.String(), "https://x/y") {
		t.Fatalf("unknown field=%d %s", rejected.Code, rejected.Body.String())
	}

	noAdmin := httptest.NewRecorder()
	handler.ServeHTTP(noAdmin, httptest.NewRequest(http.MethodGet, "/admin/playback-sessions/summary", nil))
	if noAdmin.Code != 401 {
		t.Fatalf("summary without admin=%d", noAdmin.Code)
	}
	request := httptest.NewRequest(http.MethodGet, "/admin/playback-sessions/summary", nil)
	request.SetBasicAuth("admin", "test-admin")
	summary := httptest.NewRecorder()
	handler.ServeHTTP(summary, request)
	if summary.Code != 200 || strings.Contains(summary.Body.String(), "447603") || strings.Contains(summary.Body.String(), "viewer-a") {
		t.Fatalf("summary=%d %s", summary.Code, summary.Body.String())
	}
	var decoded struct {
		Items []playbackSessionSummary `json:"items"`
	}
	if err := json.Unmarshal(summary.Body.Bytes(), &decoded); err != nil {
		t.Fatal(err)
	}
	byGroup := map[string]playbackSessionSummary{}
	for _, item := range decoded.Items {
		byGroup[item.Group] = item
	}
	resumed := byGroup["EPISODE/resume"]
	if resumed.Sessions != 2 || resumed.Started != 1 || resumed.Abandoned != 1 || resumed.Stalls != 2 ||
		resumed.FirstFrameMS.Samples != 1 || resumed.FirstFrameMS.P50 == nil || *resumed.FirstFrameMS.P50 != 2400 ||
		resumed.StallsPerHour == nil || resumed.AvgSeekWaitMS == nil || *resumed.AvgSeekWaitMS != 800 {
		t.Fatalf("resume summary=%+v", resumed)
	}
	if advanced := byGroup["EPISODE/next_episode"]; advanced.Sessions != 1 || advanced.FirstFrameMS.P90 == nil || *advanced.FirstFrameMS.P90 != 1200 {
		t.Fatalf("next episode summary=%+v", advanced)
	}
	bad := httptest.NewRequest(http.MethodGet, "/admin/playback-sessions/summary?days=0", nil)
	bad.SetBasicAuth("admin", "test-admin")
	badResponse := httptest.NewRecorder()
	handler.ServeHTTP(badResponse, bad)
	if badResponse.Code != 400 {
		t.Fatalf("bad days=%d", badResponse.Code)
	}
}

func TestPlaybackSessionPercentilesUseNearestRank(t *testing.T) {
	result := newPlaybackSessionPercentiles([]int64{5000, 1000, 3000, 2000, 4000, 6000, 7000, 8000, 9000, 10000})
	if *result.P50 != 5000 || *result.P90 != 9000 || *result.Max != 10000 || result.Samples != 10 {
		t.Fatalf("percentiles=%+v p50=%d p90=%d", result, *result.P50, *result.P90)
	}
	if empty := newPlaybackSessionPercentiles(nil); empty.P50 != nil || empty.Samples != 0 {
		t.Fatalf("empty=%+v", empty)
	}
}

func TestManagedRouterKeepsPlaybackSessionsInRoot(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	root := NewService(Config{ManagedAccountURL: "https://account.example", ManagedCatalogURL: "https://catalog.example"}, store)
	root.accountVerifier = catalogVerifierMap{"viewer": {Subject: "viewer"}}
	manager := NewManagedCatalogs(t.Context(), root)
	t.Cleanup(manager.Close)
	manager.fetch = func(_ context.Context, _, _, _ string) ([]ManagedCatalogProvider, error) {
		t.Fatal("playback sessions must not fetch provider configuration")
		return nil, nil
	}
	raw, _ := json.Marshal(playbackSessionBatch{1, []PlaybackSession{playbackSessionFixture(time.Now().UTC())}})
	if post := performAccountRequest(manager.Handler(), http.MethodPost, "/v1/me/playback-sessions", string(raw), "viewer"); post.Code != 200 {
		t.Fatalf("post=%d %s", post.Code, post.Body.String())
	}
}
