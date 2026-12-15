package temporalworker

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestBBCStatusAndScoresAreAuthoritative(t *testing.T) {
	for _, tc := range []struct{ raw, period, want, clock string }{
		{"PreEvent", "Scheduled", "SCHEDULED", ""},
		{"MidEvent", "79'", "LIVE", "79'"},
		{"MidEvent", "90'+6", "LIVE", "90'+6"},
		{"MidEvent", "HT", "HALF_TIME", "HT"},
		{"MidEvent", "ET", "EXTRA_TIME", "ET"},
		{"MidEvent", "PENS", "PENALTIES", "PENS"},
		{"PostEvent", "FT", "FINISHED", "FT"},
		{"Postponed", "Match Postponed", "POSTPONED", ""},
		{"Cancelled", "Match Cancelled", "CANCELLED", ""},
		{"Suspended", "Suspended", "SUSPENDED", ""},
		{"Abandoned", "Abandoned", "ABANDONED", ""},
		{"FutureState", "Unknown", "UNKNOWN", ""},
	} {
		t.Run(tc.raw+tc.period, func(t *testing.T) {
			page := fmt.Sprintf(`{"id":"one","startDateTime":"2026-10-25T15:00:00Z",
                "home":{"fullName":"Home","score":"0"},"away":{"fullName":"Away","score":"2"},
                "status":%q,"periodLabel":{"value":%q}}`, tc.raw, tc.period)
			fixtures, err := ParseFootballFixturePage([]byte(page), SourceConfig{Broadcaster: "BBC"})
			if err != nil {
				t.Fatal(err)
			}
			f := fixtures[0]
			if f.Status != tc.want || f.MatchClock != tc.clock {
				t.Fatalf("state = %s/%s", f.Status, f.MatchClock)
			}
			if tc.want == "UNKNOWN" || tc.want == "SCHEDULED" {
				if f.HomeScore != nil || f.AwayScore != nil {
					t.Fatal("invented prematch score")
				}
			} else if f.HomeScore == nil || *f.HomeScore != 0 || f.AwayScore == nil || *f.AwayScore != 2 {
				t.Fatalf("score = %v/%v", f.HomeScore, f.AwayScore)
			}
		})
	}
	for _, score := range []any{nil, "", "-1", "99x", "100", -1.0, 1.5, 100.0} {
		if footballTeamScore(map[string]any{"score": score}) != nil {
			t.Fatalf("invalid score accepted: %v", score)
		}
	}
}

func TestLiveRefreshFetchesNeighborDatesAndKeepsLastGoodScoresOnFailure(t *testing.T) {
	now := time.Date(2026, 10, 26, 0, 19, 0, 0, time.UTC)
	var mu sync.Mutex
	var paths []string
	fail := false
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		paths = append(paths, r.URL.Path)
		broken := fail
		mu.Unlock()
		if broken {
			http.Error(w, "unavailable", 503)
			return
		}
		if strings.HasSuffix(r.URL.Path, "2026-10-25") {
			fmt.Fprint(w, `{"id":"night","startDateTime":"2026-10-25T23:00:00Z",
                "status":"MidEvent","periodLabel":{"value":"79'"},
                "home":{"fullName":"Home","score":"1"},"away":{"fullName":"Away","score":"0"}}`)
		} else {
			fmt.Fprint(w, `{}`)
		}
	}))
	defer server.Close()
	db := workerTestDB(t)
	defer db.Close()
	source := SourceConfig{Name: "bbc-live", Broadcaster: "BBC", URL: server.URL, LiveUpdates: true}
	activities := &Activities{DB: db, HTTPClient: server.Client(), Sources: map[string]SourceConfig{source.Name: source}, Now: func() time.Time { return now }}
	if err := activities.SyncFootballFixtures(context.Background(), FootballFixturesInput{Source: source.Name}); err != nil {
		t.Fatal(err)
	}
	sort.Strings(paths)
	if fmt.Sprint(paths) != "[/2026-10-25 /2026-10-26 /2026-10-27]" {
		t.Fatalf("paths = %v", paths)
	}
	var status, clock string
	var home, away int
	var observed int64
	if err := db.QueryRow(`SELECT status,match_clock,home_score,away_score,status_observed_at FROM football_fixtures`).Scan(&status, &clock, &home, &away, &observed); err != nil {
		t.Fatal(err)
	}
	if status != "LIVE" || clock != "79'" || home != 1 || away != 0 || observed != now.UnixMilli() {
		t.Fatalf("stored: %s %s %d-%d @ %d", status, clock, home, away, observed)
	}
	mu.Lock()
	fail = true
	mu.Unlock()
	if err := activities.SyncFootballFixtures(context.Background(), FootballFixturesInput{Source: source.Name}); err == nil {
		t.Fatal("failed source reported success")
	}
	var count int
	if err := db.QueryRow(`SELECT count(*) FROM football_fixtures WHERE status='LIVE' AND home_score=1`).Scan(&count); err != nil || count != 1 {
		t.Fatalf("last good score lost: %d %v", count, err)
	}
}
