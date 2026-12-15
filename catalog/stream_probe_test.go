package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
	dbmigrations "openiptv/server/iptv-catalog/migrations"
)

func TestSeriesStreamProbeQueuesEveryEpisodeAndSurfacesMeasuredFacts(t *testing.T) {
	store, _, _, series := newTechnicalInfoCatalog(t, "http://example.invalid")
	episodes := []Episode{
		{
			ID:         stableMediaID(series.ProviderID, "EPISODE", "probe-1"),
			ProviderID: series.ProviderID, SeriesRemoteID: series.RemoteID,
			SeasonNumber: 1, EpisodeNumber: 1, Name: "One",
			StreamURL: "https://media.example.test/one.mp4",
			Headers:   map[string]string{"User-Agent": "OpenIPTV test"},
		},
		{
			ID:         stableMediaID(series.ProviderID, "EPISODE", "probe-2"),
			ProviderID: series.ProviderID, SeriesRemoteID: series.RemoteID,
			SeasonNumber: 1, EpisodeNumber: 2, Name: "Two",
			StreamURL: "https://media.example.test/two.mp4",
			Headers:   map[string]string{"User-Agent": "OpenIPTV test"},
		},
	}
	if err := store.CacheEpisodes(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Truncate(time.Millisecond)
	enqueued, err := store.RequestSeriesStreamProbes(
		t.Context(), []Media{series}, streamProbeSearchPriority, now,
	)
	if err != nil {
		t.Fatal(err)
	}
	if enqueued != 2 {
		t.Fatalf("enqueued=%d, want 2", enqueued)
	}
	var jobCount, refreshPriority int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM stream_probe_jobs`).Scan(&jobCount); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRow(`
		SELECT priority FROM technical_info_refresh_queue WHERE media_id=?
	`, series.ID).Scan(&refreshPriority); err != nil {
		t.Fatal(err)
	}
	// The collection was cached moments ago: probing starts from it without
	// promoting another provider fetch of the same series.
	if jobCount != 2 || refreshPriority != 0 {
		t.Fatalf("jobs=%d refresh_priority=%d", jobCount, refreshPriority)
	}

	jobs, err := store.ClaimStreamProbeJobs(t.Context(), "worker-one", 1, 5*time.Minute, now)
	if err != nil {
		t.Fatal(err)
	}
	if len(jobs) != 1 || jobs[0].EpisodeID != episodes[1].ID || jobs[0].StreamURL != episodes[1].StreamURL {
		t.Fatalf("representative claim=%#v", jobs)
	}
	fps := 23.976
	size := int64(1_750_000_000)
	if err := store.CompleteStreamProbeJob(t.Context(), probecontract.CompletionRequest{
		EpisodeID: jobs[0].EpisodeID, LeaseToken: jobs[0].LeaseToken,
		Result: &probecontract.ProbeResult{
			Width: 3840, Height: 2160, FrameRateFPS: &fps, SizeBytes: &size,
		},
	}, now.Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	measured, err := store.EpisodeByID(t.Context(), episodes[1].ID)
	if err != nil {
		t.Fatal(err)
	}
	if measured == nil || measured.TechnicalInfo == nil ||
		measured.TechnicalInfo.Source != TechnicalInfoSourceFFprobe ||
		measured.TechnicalInfo.Width != 3840 || measured.TechnicalInfo.FrameRateFPS == nil ||
		*measured.TechnicalInfo.FrameRateFPS != fps || measured.TechnicalInfo.SizeBytes == nil ||
		*measured.TechnicalInfo.SizeBytes != size {
		t.Fatalf("measured episode=%#v", measured)
	}
	show, err := store.MediaByID(t.Context(), series.ID)
	if err != nil {
		t.Fatal(err)
	}
	if show == nil || show.TechnicalInfo == nil || show.TechnicalInfo.Width != 3840 ||
		show.TechnicalInfo.FrameRateFPS == nil || *show.TechnicalInfo.FrameRateFPS != fps ||
		show.TechnicalInfo.SizeBytes != nil || show.TechnicalInfo.Scope != TechnicalInfoScopeEpisodeAggregate {
		t.Fatalf("series aggregate=%#v", show)
	}

	// A normal series-info refresh must retain an actual probe while the exact
	// stream URL and headers are unchanged.
	refreshed := append([]Episode(nil), episodes...)
	refreshed[1].TechnicalInfo = &TechnicalInfo{
		Width: 1280, Height: 720, Source: TechnicalInfoSourceXtreamSeriesInfo,
		Scope: TechnicalInfoScopeEpisode, ObservedAt: now.Add(2 * time.Minute),
	}
	if err := store.CacheEpisodes(t.Context(), series, refreshed); err != nil {
		t.Fatal(err)
	}
	preserved, err := store.EpisodeByID(t.Context(), episodes[1].ID)
	if err != nil || preserved == nil || preserved.TechnicalInfo == nil ||
		preserved.TechnicalInfo.Source != TechnicalInfoSourceFFprobe || preserved.TechnicalInfo.Width != 3840 {
		t.Fatalf("preserved probe=%#v err=%v", preserved, err)
	}

	// Changing the underlying URL invalidates the old result and makes the same
	// episode eligible for a fresh lease.
	refreshed[1].StreamURL = "https://media.example.test/two-replaced.mp4"
	if err := store.CacheEpisodes(t.Context(), series, refreshed); err != nil {
		t.Fatal(err)
	}
	invalidated, err := store.EpisodeByID(t.Context(), episodes[1].ID)
	if err != nil || invalidated == nil ||
		(invalidated.TechnicalInfo != nil && invalidated.TechnicalInfo.Source == TechnicalInfoSourceFFprobe) {
		t.Fatalf("invalidated episode=%#v err=%v", invalidated, err)
	}
	jobs, err = store.ClaimStreamProbeJobs(t.Context(), "worker-two", 1, 5*time.Minute, time.Now().UTC().Add(time.Minute))
	if err != nil {
		t.Fatal(err)
	}
	if len(jobs) != 1 || jobs[0].EpisodeID != episodes[1].ID || jobs[0].StreamURL != refreshed[1].StreamURL {
		t.Fatalf("replacement claim=%#v", jobs)
	}
}

func TestStreamProbeFailureUsesBoundedRetryState(t *testing.T) {
	store, _, _, series := newTechnicalInfoCatalog(t, "http://example.invalid")
	episode := Episode{
		ID:         stableMediaID(series.ProviderID, "EPISODE", "failure"),
		ProviderID: series.ProviderID, SeriesRemoteID: series.RemoteID,
		SeasonNumber: 1, EpisodeNumber: 1, Name: "Failure",
		StreamURL: "https://media.example.test/failure.mp4",
	}
	if err := store.CacheEpisodes(t.Context(), series, []Episode{episode}); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Truncate(time.Millisecond)
	if _, err := store.RequestSeriesStreamProbes(
		t.Context(), []Media{series}, streamProbeSearchPriority, now,
	); err != nil {
		t.Fatal(err)
	}
	var state, errorCode string
	var dueAt int64
	claimAt := now
	for attempt := 1; attempt <= streamProbeMaximumAttempts; attempt++ {
		jobs, err := store.ClaimStreamProbeJobs(t.Context(), "failure-worker", 1, 5*time.Minute, claimAt)
		if err != nil || len(jobs) != 1 || jobs[0].Attempt != attempt {
			t.Fatalf("attempt=%d claim=%#v err=%v", attempt, jobs, err)
		}
		if err := store.CompleteStreamProbeJob(t.Context(), probecontract.CompletionRequest{
			EpisodeID: episode.ID, LeaseToken: jobs[0].LeaseToken, ErrorCode: "timeout",
		}, claimAt.Add(time.Minute)); err != nil {
			t.Fatal(err)
		}
		if err := store.db.QueryRow(`
			SELECT state, last_error_code, due_at FROM stream_probe_jobs WHERE episode_id=?
		`, episode.ID).Scan(&state, &errorCode, &dueAt); err != nil {
			t.Fatal(err)
		}
		if attempt < streamProbeMaximumAttempts && state != streamProbeStateRetryWait {
			t.Fatalf("attempt=%d state=%s, want retry wait", attempt, state)
		}
		claimAt = time.UnixMilli(dueAt).UTC()
	}
	if state != streamProbeStateFailed || errorCode != "timeout" || dueAt <= now.UnixMilli() {
		t.Fatalf("retry state=%s code=%s due=%d", state, errorCode, dueAt)
	}
	jobs, err := store.ClaimStreamProbeJobs(t.Context(), "failure-worker", 1, 5*time.Minute, claimAt)
	if err != nil || len(jobs) != 1 || jobs[0].Attempt != streamProbeMaximumAttempts+1 {
		t.Fatalf("daily retry claim=%#v err=%v", jobs, err)
	}
}

func TestStreamProbeHTTP458StaysOnShortRetryAndStatusIsPreserved(t *testing.T) {
	store, _, _, series := newTechnicalInfoCatalog(t, "http://example.invalid")
	episode := Episode{
		ID:         stableMediaID(series.ProviderID, "EPISODE", "connection-limit"),
		ProviderID: series.ProviderID, SeriesRemoteID: series.RemoteID,
		SeasonNumber: 1, EpisodeNumber: 1, Name: "Connection limit",
		StreamURL: "https://media.example.test/connection-limit.mp4",
	}
	if err := store.CacheEpisodes(t.Context(), series, []Episode{episode}); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Truncate(time.Millisecond)
	if _, err := store.RequestSeriesStreamProbes(
		t.Context(), []Media{series}, streamProbeSearchPriority, now,
	); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`
		UPDATE stream_probe_jobs SET attempt_count=? WHERE episode_id=?
	`, streamProbeMaximumAttempts-1, episode.ID); err != nil {
		t.Fatal(err)
	}
	jobs, err := store.ClaimStreamProbeJobs(t.Context(), "serial-worker", 1, 5*time.Minute, now)
	if err != nil || len(jobs) != 1 || jobs[0].Attempt != streamProbeMaximumAttempts {
		t.Fatalf("claim=%#v err=%v", jobs, err)
	}
	completedAt := now.Add(time.Minute)
	if err := store.CompleteStreamProbeJob(t.Context(), probecontract.CompletionRequest{
		EpisodeID: episode.ID, LeaseToken: jobs[0].LeaseToken, ErrorCode: "HTTP_458",
	}, completedAt); err != nil {
		t.Fatal(err)
	}
	var state, errorCode string
	var dueAt int64
	if err := store.db.QueryRow(`
		SELECT state, last_error_code, due_at FROM stream_probe_jobs WHERE episode_id=?
	`, episode.ID).Scan(&state, &errorCode, &dueAt); err != nil {
		t.Fatal(err)
	}
	wantDueAt := completedAt.Add(streamProbeRetryBase).UnixMilli()
	if state != streamProbeStateRetryWait || errorCode != "http_458" || dueAt != wantDueAt {
		t.Fatalf("state=%s code=%s due=%d, want retry/http_458/%d", state, errorCode, dueAt, wantDueAt)
	}
	if got := normalizeProbeErrorCode("http_302"); got != "probe_failed" {
		t.Fatalf("unexpected status normalization=%q", got)
	}
}

func TestStreamProbeHTTPRequiresTailnetPeerAndDerivedToken(t *testing.T) {
	store, service, _, _ := newTechnicalInfoCatalog(t, "http://example.invalid")
	_ = store
	service.cfg.StreamProbes.Enabled = true
	service.cfg.AdminToken = "admin-token-only-for-test"
	handler := service.Routes()
	body := `{"worker_id":"worker","limit":1,"lease_seconds":300}`

	request := httptest.NewRequest(http.MethodPost, "/internal/v1/stream-probes/claim", strings.NewReader(body))
	request.RemoteAddr = "203.0.113.20:4000"
	request.Header.Set("Authorization", "Bearer "+probecontract.DeriveToken(service.cfg.AdminToken))
	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, request)
	if recorder.Code != http.StatusUnauthorized {
		t.Fatalf("public peer status=%d body=%s", recorder.Code, recorder.Body.String())
	}

	request = httptest.NewRequest(http.MethodPost, "/internal/v1/stream-probes/claim", strings.NewReader(body))
	request.RemoteAddr = "100.64.0.11:4000"
	request.Header.Set("Authorization", "Bearer wrong-token")
	recorder = httptest.NewRecorder()
	handler.ServeHTTP(recorder, request)
	if recorder.Code != http.StatusUnauthorized {
		t.Fatalf("wrong token status=%d body=%s", recorder.Code, recorder.Body.String())
	}

	request = httptest.NewRequest(http.MethodPost, "/internal/v1/stream-probes/claim", strings.NewReader(body))
	request.RemoteAddr = "100.64.0.11:4000"
	request.Header.Set("Authorization", "Bearer "+probecontract.DeriveToken(service.cfg.AdminToken))
	recorder = httptest.NewRecorder()
	handler.ServeHTTP(recorder, request)
	if recorder.Code != http.StatusOK {
		t.Fatalf("tailnet claim status=%d body=%s", recorder.Code, recorder.Body.String())
	}
	var response probecontract.ClaimResponse
	if err := json.Unmarshal(recorder.Body.Bytes(), &response); err != nil || response.Jobs == nil {
		t.Fatalf("claim response=%#v err=%v", response, err)
	}
}

func TestPostgresStreamProbeClaimOrderMigrationMatchesClaim(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000040_stream_probe_claim_order.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000040_stream_probe_claim_order.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	// The index order must match the claim's ORDER BY so the LIMIT stops the walk.
	if !strings.Contains(string(up), "CREATE INDEX CONCURRENTLY stream_probe_jobs_claim_order\n    ON stream_probe_jobs(priority DESC, due_at, episode_id);") ||
		strings.Contains(string(up), "IF NOT EXISTS") {
		t.Fatalf("claim order migration = %s", up)
	}
	if !strings.Contains(string(down), "DROP INDEX CONCURRENTLY IF EXISTS stream_probe_jobs_claim_order") {
		t.Fatal("claim order rollback does not remove its index")
	}
}
