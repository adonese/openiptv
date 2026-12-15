package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestMediaSegmentResolveWorkflowCachesTMDBToIMDbIdentity(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	setSeriesTMDBID(t, store, series.ID, "4607")
	series = mustMediaByID(t, store, series.ID)
	if _, err := store.ImportSkipDBDump(t.Context(), strings.NewReader(skipDBTestDump()), time.Now()); err != nil {
		t.Fatal(err)
	}
	var calls atomic.Int64
	tmdb := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.URL.Path != "/tv/4607/external_ids" || r.URL.RawQuery != "" ||
			r.Header.Get("Authorization") != "Bearer tmdb-token" {
			t.Errorf("unexpected TMDb request path=%s query=%q auth=%q",
				r.URL.Path, r.URL.RawQuery, r.Header.Get("Authorization"))
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"imdb_id":"tt0903747"}`))
	}))
	defer tmdb.Close()
	pipeline, err := NewMediaSegmentPipeline(store, MediaSegmentConfig{
		PrivateUseOnly: true,
		SkipDB:         SkipDBConfig{Enabled: true, TMDBReadToken: "tmdb-token", TMDBAPIKey: "unused-api-key"},
	})
	if err != nil {
		t.Fatal(err)
	}
	pipeline.tmdb = newTMDBExternalIDClientAt(tmdb.URL, "tmdb-token")
	if err := pipeline.EnqueueSeries(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	job := mediaSegmentTestJob(t, store, MediaSegmentResolveWorkflowJobType)
	if !strings.Contains(string(job.InputJSON), `"series_tmdb_id":"4607"`) ||
		strings.Contains(string(job.InputJSON), "stream_url") {
		t.Fatalf("resolve job input = %s", job.InputJSON)
	}
	if failure := (mediaSegmentResolveHandler{pipeline: pipeline}).HandleWorkflowJob(t.Context(), job); failure != nil {
		t.Fatalf("resolve failure = %#v", failure)
	}
	if calls.Load() != 1 {
		t.Fatalf("TMDb calls = %d, want 1", calls.Load())
	}
	if cached, err := store.IMDbIDForTMDB(t.Context(), ContentSeries, "4607"); err != nil || cached != "tt0903747" {
		t.Fatalf("cached IMDb id = %q err=%v", cached, err)
	}
	if resolved, err := pipeline.resolveSeriesIMDbID(t.Context(), series); err != nil || resolved != "tt0903747" || calls.Load() != 1 {
		t.Fatalf("cached resolution = %q calls=%d err=%v", resolved, calls.Load(), err)
	}
	segments, err := store.MediaSegments(t.Context(), episodes[1].ID)
	if err != nil || len(segments) != 2 {
		t.Fatalf("resolved segments = %#v err=%v", segments, err)
	}
}

func TestMediaSegmentPipelineDoesNotUseTMDBAPIKeyAsFallback(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	pipeline, err := NewMediaSegmentPipeline(store, MediaSegmentConfig{
		PrivateUseOnly: true,
		SkipDB:         SkipDBConfig{Enabled: true, TMDBAPIKey: "api-key-without-read-token"},
	})
	if err != nil {
		t.Fatal(err)
	}
	if pipeline.tmdb != nil {
		t.Fatal("TMDb API key unexpectedly enabled the identity client")
	}
}

func TestMediaSegmentResolveWorkflowStoresLocalSkipDBMatchesWithoutStreamInJob(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	setSeriesIMDbID(t, store, series.ID, "tt0903747")
	series = mustMediaByID(t, store, series.ID)
	if _, err := store.ImportSkipDBDump(t.Context(), strings.NewReader(skipDBTestDump()), time.Now()); err != nil {
		t.Fatal(err)
	}
	pipeline, err := NewMediaSegmentPipeline(store, MediaSegmentConfig{
		PrivateUseOnly: true, SkipDB: SkipDBConfig{Enabled: true},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := store.ReplaceMediaSegments(t.Context(), mediaSegmentIdentity{
		MediaID: episodes[1].ID, MediaType: MediaTypeEpisode, ParentSeriesID: series.ID,
		SeasonNumber: 1, EpisodeNumber: 2,
	}, MediaSegmentSourceIntroSkipper, []MediaSegment{{
		Type: MediaSegmentRecap, StartMS: 1_000, EndMS: 20_000,
	}}, time.Now()); err != nil {
		t.Fatal(err)
	}
	if err := pipeline.EnqueueSeries(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	job := mediaSegmentTestJob(t, store, MediaSegmentResolveWorkflowJobType)
	if strings.Contains(string(job.InputJSON), "stream.invalid") || strings.Contains(string(job.InputJSON), "stream_url") {
		t.Fatalf("resolve job persisted stream data: %s", job.InputJSON)
	}
	if failure := (mediaSegmentResolveHandler{pipeline: pipeline}).HandleWorkflowJob(t.Context(), job); failure != nil {
		t.Fatalf("resolve failure = %#v", failure)
	}
	segments, err := store.MediaSegments(t.Context(), episodes[1].ID)
	if err != nil {
		t.Fatal(err)
	}
	if len(segments) != 2 || segments[0].Type != MediaSegmentIntro || segments[1].Type != MediaSegmentOutro {
		t.Fatalf("resolved segments = %#v", segments)
	}
}

func TestMediaSegmentAnalyzerWorkflowLoadsStreamsOnlyAtExecution(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	worker := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer worker-token" {
			t.Errorf("worker authorization = %q", r.Header.Get("Authorization"))
		}
		var request analyzerSeasonRequest
		if err := json.NewDecoder(r.Body).Decode(&request); err != nil {
			t.Error(err)
			return
		}
		if len(request.Episodes) != 2 || request.Episodes[0].StreamURL != episodes[0].StreamURL {
			t.Errorf("worker episodes = %#v", request.Episodes)
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"algorithm_version":"intro-skipper-test-v1","results":[
			{"media_id":"` + episodes[0].ID + `","segments":[{"type":"INTRO","start_ms":30000,"end_ms":90000,"confidence":0.82}]},
			{"media_id":"` + episodes[1].ID + `","segments":[]}
		]}`))
	}))
	defer worker.Close()
	pipeline, err := NewMediaSegmentPipeline(store, MediaSegmentConfig{
		PrivateUseOnly: true,
		Analyzer: MediaSegmentAnalyzerConfig{
			Enabled: true, BaseURL: worker.URL, Token: "worker-token",
			RequestTimeout: time.Second, AlgorithmVersion: "intro-skipper-test-v1",
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := pipeline.EnqueueSeries(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	resolveJob := mediaSegmentTestJob(t, store, MediaSegmentResolveWorkflowJobType)
	if strings.Contains(string(resolveJob.InputJSON), episodes[0].StreamURL) {
		t.Fatalf("resolve job contains a stream: %s", resolveJob.InputJSON)
	}
	if failure := (mediaSegmentResolveHandler{pipeline: pipeline}).HandleWorkflowJob(t.Context(), resolveJob); failure != nil {
		t.Fatalf("resolve failure = %#v", failure)
	}
	analyzeJob := mediaSegmentTestJob(t, store, MediaSegmentAnalyzeWorkflowJobType)
	if strings.Contains(string(analyzeJob.InputJSON), episodes[0].StreamURL) ||
		strings.Contains(string(analyzeJob.InputJSON), "stream_url") {
		t.Fatalf("analyzer job persisted a stream: %s", analyzeJob.InputJSON)
	}
	if failure := (mediaSegmentAnalyzeHandler{pipeline: pipeline}).HandleWorkflowJob(t.Context(), analyzeJob); failure != nil {
		t.Fatalf("analyzer failure = %#v", failure)
	}
	segments, err := store.MediaSegments(t.Context(), episodes[0].ID)
	if err != nil {
		t.Fatal(err)
	}
	if len(segments) != 1 || segments[0].Source != MediaSegmentSourceIntroSkipper ||
		segments[0].Type != MediaSegmentIntro {
		t.Fatalf("analyzed segments = %#v", segments)
	}
}

func TestMediaSegmentJobDropsTheProviderZeroTMDBID(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	if _, err := store.db.Exec(`UPDATE media SET metadata_json=? WHERE id=?`,
		`{"imdb_id":"tt0903747","tmdb_id":"0"}`, series.ID); err != nil {
		t.Fatal(err)
	}
	series = mustMediaByID(t, store, series.ID)
	if _, err := store.ImportSkipDBDump(t.Context(), strings.NewReader(skipDBTestDump()), time.Now()); err != nil {
		t.Fatal(err)
	}
	pipeline, err := NewMediaSegmentPipeline(store, MediaSegmentConfig{
		PrivateUseOnly: true, SkipDB: SkipDBConfig{Enabled: true},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := pipeline.EnqueueSeries(t.Context(), series, episodes); err != nil {
		t.Fatal(err)
	}
	job := mediaSegmentTestJob(t, store, MediaSegmentResolveWorkflowJobType)
	input, err := decodeMediaSegmentSeasonInput(job.InputJSON)
	if err != nil || input.SeriesTMDBID != "" || input.SeriesIMDbID != "tt0903747" {
		t.Fatalf("job input=%+v err=%v", input, err)
	}
	if failure := (mediaSegmentResolveHandler{pipeline: pipeline}).HandleWorkflowJob(t.Context(), job); failure != nil {
		t.Fatalf("resolve failure = %#v", failure)
	}
	// The IMDb identity still matches SkipDB segments; the job is not requeued as stale.
	segments, err := store.MediaSegments(t.Context(), episodes[1].ID)
	if err != nil || len(segments) == 0 {
		t.Fatalf("segments=%#v err=%v", segments, err)
	}
	if latest := mediaSegmentTestJob(t, store, MediaSegmentResolveWorkflowJobType); latest.ID != job.ID {
		t.Fatalf("current job was requeued as %d", latest.ID)
	}
}

func mediaSegmentTestJob(t *testing.T, store *Store, jobType string) WorkflowJob {
	t.Helper()
	var id int64
	if err := store.db.QueryRow(`SELECT id FROM workflow_jobs WHERE job_type=? ORDER BY id DESC LIMIT 1`, jobType).Scan(&id); err != nil {
		t.Fatal(err)
	}
	job, err := workflowJobByID(t.Context(), store.db, id)
	if err != nil {
		t.Fatal(err)
	}
	return job
}

func setSeriesIMDbID(t *testing.T, store *Store, seriesID, imdbID string) {
	t.Helper()
	if _, err := store.db.Exec(`UPDATE media SET metadata_json=? WHERE id=?`,
		`{"imdb_id":"`+imdbID+`"}`, seriesID); err != nil {
		t.Fatal(err)
	}
}

func setSeriesTMDBID(t *testing.T, store *Store, seriesID, tmdbID string) {
	t.Helper()
	if _, err := store.db.Exec(`UPDATE media SET metadata_json=? WHERE id=?`,
		`{"tmdb_id":"`+tmdbID+`"}`, seriesID); err != nil {
		t.Fatal(err)
	}
}

func mustMediaByID(t *testing.T, store *Store, mediaID string) Media {
	t.Helper()
	media, err := store.MediaByID(t.Context(), mediaID)
	if err != nil || media == nil {
		t.Fatalf("media %q = %#v err=%v", mediaID, media, err)
	}
	return *media
}
