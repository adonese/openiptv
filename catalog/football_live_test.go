package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"
)

func TestFootballAPIExposesScoresAndMergesFreshLiveObservation(t *testing.T) {
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "main.db"), filepath.Join(t.TempDir(), "archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	kickoff := time.Date(2026, 10, 25, 15, 0, 0, 0, time.UTC)
	for _, row := range []struct {
		id, source, status, clock string
		observed                  int64
		home, away                any
	}{
		{"schedule", "bbc", "SCHEDULED", "", kickoff.Add(-6 * time.Hour).UnixMilli(), nil, nil},
		{"live", "bbc-live", "HALF_TIME", "HT", kickoff.Add(time.Hour).UnixMilli(), 0, 2},
		{"other", "bbc-premier-league", "UNKNOWN", "", 0, nil, nil},
	} {
		_, err = store.db.Exec(`INSERT INTO football_fixtures(id,source,source_event_id,league,kickoff_at,
            home_team,away_team,broadcaster,observed_at,status,match_clock,home_score,away_score,status_observed_at)
            VALUES(?,?,'same-event','England - Premier League',?,'Home','Away','BBC',?,?,?, ?,?,?)`,
			row.id, row.source, kickoff.UnixMilli(), row.observed, row.status, row.clock, row.home, row.away, row.observed)
		if err != nil {
			t.Fatal(err)
		}
	}
	handler := NewService(Config{ReadToken: "test-token"}, store).Routes()
	request := httptest.NewRequest(http.MethodGet, "/v1/football/fixtures?from=2026-10-25T00:00:00Z&to=2026-10-26T00:00:00Z", nil)
	request.Header.Set("Authorization", "Bearer test-token")
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	if response.Code != http.StatusOK {
		t.Fatalf("HTTP %d", response.Code)
	}
	var body FootballFixturesResponse
	if err = json.Unmarshal(response.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	if len(body.Items) != 1 {
		t.Fatalf("duplicate event: %d", len(body.Items))
	}
	f := body.Items[0]
	if f.ID != "schedule" || f.Status != "HALF_TIME" || f.MatchClock != "HT" || f.HomeScore == nil || *f.HomeScore != 0 || f.AwayScore == nil || *f.AwayScore != 2 || f.StatusUpdatedAt == nil {
		t.Fatalf("fixture: %#v", f)
	}
}

func TestRescheduledBBCEventMergesByEventIDAndLatestStatusWins(t *testing.T) {
	now := time.Date(2026, 10, 25, 20, 19, 0, 0, time.UTC)
	old := now.Add(-6 * time.Hour)
	zero, one := 0, 1
	schedule := FootballFixture{ID: "schedule", Source: "bbc", SourceEventID: "same", KickoffAt: now.Add(-3 * time.Hour), HomeTeam: "Home", AwayTeam: "Away", Status: "LIVE", StatusUpdatedAt: &old}
	result := schedule
	result.ID = "live"
	result.Source = "bbc-live"
	result.KickoffAt = now.Add(-2 * time.Hour)
	result.Status = "FINISHED"
	result.StatusUpdatedAt = &now
	result.HomeScore = &zero
	result.AwayScore = &one
	merged := mergeDuplicateFootballFixtures([]FootballFixture{schedule, result})
	if len(merged) != 1 || merged[0].ID != "schedule" || merged[0].Status != "FINISHED" || !merged[0].KickoffAt.Equal(result.KickoffAt) {
		t.Fatalf("merged: %#v", merged)
	}
	reversed := mergeDuplicateFootballFixtures([]FootballFixture{result, schedule})
	if len(reversed) != 1 || reversed[0].ID != "schedule" || reversed[0].Status != "FINISHED" {
		t.Fatalf("rescheduled source order changed identity: %#v", reversed)
	}
	stale := result
	stale.Status = "LIVE"
	stale.StatusUpdatedAt = &old
	merged = mergeDuplicateFootballFixtures(append(merged, stale))
	if merged[0].Status != "FINISHED" {
		t.Fatal("stale observation revived a finished match")
	}
}
