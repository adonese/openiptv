package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestAnalyzerClientKeepsStreamsInsideAuthenticatedRequestAndValidatesResponse(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/analyze/season" || r.Header.Get("Authorization") != "Bearer private-token" {
			t.Errorf("unexpected analyzer request path=%s auth=%q", r.URL.Path, r.Header.Get("Authorization"))
		}
		var request analyzerSeasonRequest
		if err := json.NewDecoder(r.Body).Decode(&request); err != nil {
			t.Error(err)
			return
		}
		if request.RequestID != "snapshot-1" || request.AlgorithmVersion != "intro-skipper-v1" ||
			len(request.Episodes) != 2 || !strings.Contains(request.Episodes[0].StreamURL, "private-user") ||
			request.Episodes[0].Headers["Referer"] != "https://provider.invalid" {
			t.Errorf("analyzer body = %#v", request)
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{
			"algorithm_version":"intro-skipper-v1",
			"results":[
				{"media_id":"episode-1","segments":[{"type":"INTRO","start_ms":30000,"end_ms":90000,"confidence":0.84}]},
				{"media_id":"episode-2","segments":[]}
			]
		}`))
	}))
	defer server.Close()
	client := newMediaSegmentAnalyzerClient(MediaSegmentAnalyzerConfig{
		BaseURL: server.URL, Token: "private-token", RequestTimeout: time.Second,
		AlgorithmVersion: "intro-skipper-v1",
	})
	results, err := client.analyzeSeason(t.Context(), analyzerSeasonRequest{
		RequestID: "snapshot-1", SeriesID: "series-1", SeasonNumber: 1,
		Episodes: []analyzerEpisodeRequest{
			{MediaID: "episode-1", EpisodeNumber: 1, StreamURL: "https://private-user:private-pass@provider.invalid/1", DurationMS: 2_400_000, Headers: map[string]string{"Referer": "https://provider.invalid"}},
			{MediaID: "episode-2", EpisodeNumber: 2, StreamURL: "https://private-user:private-pass@provider.invalid/2", DurationMS: 2_400_000},
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(results) != 2 || len(results["episode-1"]) != 1 || results["episode-1"][0].SourceDurationMS != 2_400_000 ||
		results["episode-1"][0].AlgorithmVersion != "intro-skipper-v1" || len(results["episode-2"]) != 0 {
		t.Fatalf("analyzer results = %#v", results)
	}
}

func TestAnalyzerClientRejectsOmittedEpisode(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{"algorithm_version":"intro-skipper-v1","results":[{"media_id":"episode-1","segments":[]}]}`))
	}))
	defer server.Close()
	client := newMediaSegmentAnalyzerClient(MediaSegmentAnalyzerConfig{
		BaseURL: server.URL, Token: "private-token", RequestTimeout: time.Second,
		AlgorithmVersion: "intro-skipper-v1",
	})
	_, err := client.analyzeSeason(t.Context(), analyzerSeasonRequest{
		RequestID: "snapshot-1", SeriesID: "series-1", SeasonNumber: 1,
		Episodes: []analyzerEpisodeRequest{
			{MediaID: "episode-1", EpisodeNumber: 1, StreamURL: "https://provider.invalid/1"},
			{MediaID: "episode-2", EpisodeNumber: 2, StreamURL: "https://provider.invalid/2"},
		},
	})
	dependency, ok := err.(*mediaSegmentDependencyError)
	if !ok || dependency.Category != "ANALYZER_INVALID_RESPONSE" {
		t.Fatalf("omitted episode error = %#v", err)
	}
}
