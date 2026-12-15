package webapp

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestSportsDiscoversLeaguesBeforePaginationAndKeepsEveryMatchReachable(t *testing.T) {
	var fixtures []FootballFixture
	start := time.Now().Add(time.Hour)
	for i := 0; i < 87; i++ {
		leagueID, league, home := "existing", "Existing League", fmt.Sprintf("Existing %02d", i)
		if i >= 45 {
			leagueID, league, home = "future", "Future Invitational", fmt.Sprintf("Future %02d", i-45)
		}
		fixtures = append(fixtures, FootballFixture{
			ID: fmt.Sprint(i), LeagueID: leagueID, League: league,
			HomeTeam: home, AwayTeam: "Visitors", KickoffAt: start.Add(time.Duration(i) * time.Minute),
		})
	}
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/football/fixtures" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(FootballPage{Items: fixtures})
	}))
	t.Cleanup(upstream.Close)
	cfg, err := NewCatalogPreviewConfig("127.0.0.1:8092", "http://127.0.0.1:8092", upstream.URL, "read-token")
	if err != nil {
		t.Fatal(err)
	}
	server, err := New(cfg, NewMemorySessionStore())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(server.Close)
	for _, test := range []struct {
		path  string
		count int
		want  []string
		omit  string
	}{
		{"/sports", 40, []string{"Future Invitational (42)", "Existing 00 vs Visitors", "Next matches"}, "Future 00 vs Visitors"},
		{"/sports?page=2", 40, []string{"Existing 44 vs Visitors", "Future 00 vs Visitors", "Previous", "Next matches"}, "Existing 00 vs Visitors"},
		{"/sports?league=id%3Afuture", 40, []string{"42 matches", "Future 00 vs Visitors", `href="/sports?league=id%3Afuture&amp;page=2"`}, "Existing 00 vs Visitors"},
		{"/sports?league=id%3Afuture&page=2", 2, []string{"Future 40 vs Visitors", "Future 41 vs Visitors", "Previous"}, "Next matches"},
	} {
		t.Run(test.path, func(t *testing.T) {
			response := httptest.NewRecorder()
			server.Handler().ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://127.0.0.1:8092"+test.path, nil))
			body := response.Body.String()
			if response.Code != http.StatusOK || strings.Count(body, `<article class="fixture">`) != test.count {
				t.Fatalf("status=%d, unexpected fixture count; body=%s", response.Code, body)
			}
			for _, want := range test.want {
				if !strings.Contains(body, want) {
					t.Errorf("missing %q", want)
				}
			}
			if strings.Contains(body, test.omit) {
				t.Errorf("unexpected %q", test.omit)
			}
		})
	}
}
