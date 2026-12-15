package temporalworker

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestParseFootballFixturePageReadsBBCInitialData(t *testing.T) {
	initial := map[string]any{"data": map[string]any{"events": []any{
		map[string]any{
			"id": "urn:bbc:sportsdata:football:event:1", "eventGroupingLabel": "England - Premier League",
			"startDateTime": "2026-08-23T15:00:00Z",
			"home":          map[string]any{"fullName": "Arsenal"},
			"away":          map[string]any{"fullName": "Chelsea"},
		},
	}}}
	encoded, err := json.Marshal(initial)
	if err != nil {
		t.Fatal(err)
	}
	quoted, err := json.Marshal(string(encoded))
	if err != nil {
		t.Fatal(err)
	}
	page := append([]byte(`<html><script>window.__INITIAL_DATA__=`), quoted...)
	page = append(page, []byte(`;</script></html>`)...)
	fixtures, err := ParseFootballFixturePage(page, SourceConfig{
		Name: "bbc", Broadcaster: "BBC", URL: "https://www.bbc.com/sport/football/scores-fixtures",
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(fixtures) != 1 {
		t.Fatalf("fixtures = %#v", fixtures)
	}
	wantKickoff := time.Date(2026, 8, 23, 15, 0, 0, 0, time.UTC)
	if fixtures[0].SourceEventID != "urn:bbc:sportsdata:football:event:1" ||
		fixtures[0].League != "England - Premier League" || fixtures[0].HomeTeam != "Arsenal" ||
		fixtures[0].AwayTeam != "Chelsea" || !fixtures[0].KickoffAt.Equal(wantKickoff) {
		t.Fatalf("fixture = %#v", fixtures[0])
	}
}

func TestFetchFootballFixturesExpandsDatedPagesAndKeepsChronology(t *testing.T) {
	now := time.Date(2026, 8, 28, 12, 0, 0, 0, time.UTC)
	requested := make([]string, 0, 3)
	var requestedMu sync.Mutex
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requestedMu.Lock()
		requested = append(requested, r.URL.Path)
		requestedMu.Unlock()
		fixtures := map[string]string{
			"/fixtures/2026-08-28": `{"@type":"SportsEvent","@id":"today","name":"Arsenal vs Chelsea","startDate":"2026-08-28T18:00:00Z"}`,
			"/fixtures/2026-08-30": `{"@type":"SportsEvent","@id":"future","name":"Liverpool vs Everton","startDate":"2026-08-30T15:00:00Z"}`,
		}
		payload := fixtures[r.URL.Path]
		if payload == "" {
			payload = `{}`
		}
		_, _ = fmt.Fprintf(w, `<script type="application/ld+json">%s</script>`, payload)
	}))
	defer server.Close()

	fixtures, err := fetchFootballFixturesAt(t.Context(), server.Client(), SourceConfig{
		Name: "dated", Broadcaster: "Fixture publisher", League: "Premier League",
		URL: server.URL + "/fixtures", DatePathDays: 2,
	}, now)
	if err != nil {
		t.Fatal(err)
	}
	wantPaths := []string{
		"/fixtures/2026-08-28", "/fixtures/2026-08-29", "/fixtures/2026-08-30",
	}
	sort.Strings(requested)
	if fmt.Sprint(requested) != fmt.Sprint(wantPaths) {
		t.Fatalf("requested paths = %v, want %v", requested, wantPaths)
	}
	if len(fixtures) != 2 || fixtures[0].SourceEventID != "today" ||
		fixtures[1].SourceEventID != "future" ||
		fixtures[1].SourceURL != server.URL+"/fixtures/2026-08-30" {
		t.Fatalf("fixtures = %#v", fixtures)
	}
}

func TestConfiguredPublicFixtureSourcesLive(t *testing.T) {
	if os.Getenv("OPENIPTV_LIVE_FIXTURE_TEST") != "1" {
		t.Skip("live public fixture source test is opt-in")
	}
	sources := fixtureWorkerConfig(t).Sources
	client := &http.Client{Timeout: 30 * time.Second}
	for _, source := range sources {
		t.Run(source.Name, func(t *testing.T) {
			fixtures, err := FetchFootballFixtures(t.Context(), client, source)
			if err != nil {
				t.Fatal(err)
			}
			if len(fixtures) == 0 {
				t.Fatal("source returned no fixtures")
			}
			first, last := fixtures[0].KickoffAt, fixtures[len(fixtures)-1].KickoffAt
			if source.DatePathDays > 0 && !last.After(time.Now().UTC().Add(14*24*time.Hour)) {
				t.Fatalf("dated source ended too early at %s", last)
			}
			if source.MonthPathMonths > 0 {
				for _, fixture := range fixtures {
					if !strings.Contains(fixture.League, source.League) {
						t.Fatalf("unexpected league %q for %s", fixture.League, source.Name)
					}
				}
			}
			t.Logf("parsed %d fixtures from %s through %s", len(fixtures), first, last)
		})
	}
}

func TestFetchFootballFixturesExpandsMonthlyPages(t *testing.T) {
	for _, test := range []struct {
		name string
		now  time.Time
		want []string
	}{
		{"month-end", time.Date(2026, 1, 31, 12, 0, 0, 0, time.UTC), []string{"2026-01", "2026-02", "2026-03"}},
		{"year-end", time.Date(2026, 12, 31, 12, 0, 0, 0, time.UTC), []string{"2026-12", "2027-01", "2027-02"}},
		{"utc-boundary", time.Date(2026, 2, 1, 1, 0, 0, 0, time.FixedZone("UTC+4", 4*60*60)), []string{"2026-01", "2026-02", "2026-03"}},
	} {
		t.Run(test.name, func(t *testing.T) {
			var requested []string
			var mu sync.Mutex
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				mu.Lock()
				requested = append(requested, strings.TrimPrefix(r.URL.Path, "/fixtures/"))
				mu.Unlock()
				switch r.URL.Path {
				case "/fixtures/" + test.want[0]:
					_, _ = fmt.Fprintf(w, `[{"id":"first","name":"Inter vs Milan","startDate":"%s-15T18:00:00Z"}]`, test.want[0])
				case "/fixtures/" + test.want[1]:
					_, _ = fmt.Fprint(w, `{}`) // A competition can have a month without matches.
				case "/fixtures/" + test.want[2]:
					_, _ = fmt.Fprintf(w, `[
						{"id":"last","name":"Roma vs Napoli","startDate":"%s-15T18:00:00Z"},
						{"id":"first","name":"Inter vs Milan","startDate":"%s-15T18:00:00Z"}
					]`, test.want[2], test.want[0])
				default:
					http.NotFound(w, r)
				}
			}))
			defer server.Close()
			fixtures, err := fetchFootballFixturesAt(t.Context(), server.Client(), SourceConfig{
				Name: "serie-a", Broadcaster: "BBC", League: "Italy - Italian Serie A",
				URL: server.URL + "/fixtures/", MonthPathMonths: 2,
			}, test.now)
			if err != nil {
				t.Fatal(err)
			}
			sort.Strings(requested)
			if fmt.Sprint(requested) != fmt.Sprint(test.want) {
				t.Fatalf("requested months = %v, want %v", requested, test.want)
			}
			if len(fixtures) != 2 || fixtures[0].SourceEventID != "first" || fixtures[1].SourceEventID != "last" ||
				fixtures[0].League != "Italy - Italian Serie A" ||
				fixtures[0].SourceURL != server.URL+"/fixtures/"+test.want[0] ||
				fixtures[1].SourceURL != server.URL+"/fixtures/"+test.want[2] {
				t.Fatalf("fixtures = %#v", fixtures)
			}
		})
	}
}

func TestFetchMonthlyFootballFixturesRejectsEmptyOrFailedRefresh(t *testing.T) {
	for _, failed := range []bool{false, true} {
		t.Run(fmt.Sprintf("http_failure=%v", failed), func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if !failed {
					_, _ = fmt.Fprint(w, `{}`)
				} else if strings.HasSuffix(r.URL.Path, "/2026-09") {
					_, _ = fmt.Fprint(w, `{"id":"one","name":"Inter vs Milan","startDate":"2026-09-15T18:00:00Z"}`)
				} else {
					http.Error(w, "unavailable", http.StatusServiceUnavailable)
				}
			}))
			defer server.Close()
			fixtures, err := fetchFootballFixturesAt(t.Context(), server.Client(), SourceConfig{
				Name: "serie-a", Broadcaster: "BBC", URL: server.URL, MonthPathMonths: 1,
			}, time.Date(2026, 9, 9, 0, 0, 0, 0, time.UTC))
			if err == nil || len(fixtures) != 0 {
				t.Fatalf("fixtures=%#v err=%v; want an error without a partial snapshot", fixtures, err)
			}
			if !failed && !errors.Is(err, errNoParseableFootballFixtures) {
				t.Fatalf("empty source error = %v", err)
			}
			if failed && !strings.Contains(err.Error(), "HTTP 503") {
				t.Fatalf("failed source error = %v", err)
			}
		})
	}
}

func TestParseFootballFixturePageUsesConfiguredLeagueAndNumericOffset(t *testing.T) {
	page := []byte(`<script type="application/ld+json">{
		"@context":"https://schema.org","@type":"SportsEvent",
		"url":"https://www.bundesliga.com/match/1",
		"startDate":"2026-08-28T16:30:00+0000",
		"homeTeam":{"name":"Schalke"},"awayTeam":{"name":"Hertha"}
	}</script>`)
	fixtures, err := ParseFootballFixturePage(page, SourceConfig{
		Name: "2-bundesliga", Broadcaster: "Bundesliga", League: "2. Bundesliga",
		URL: "https://www.bundesliga.com/en/2bundesliga/matchday",
	})
	if err != nil {
		t.Fatal(err)
	}
	wantKickoff := time.Date(2026, 8, 28, 16, 30, 0, 0, time.UTC)
	if len(fixtures) != 1 || fixtures[0].League != "2. Bundesliga" ||
		fixtures[0].Broadcaster != "Bundesliga" || !fixtures[0].KickoffAt.Equal(wantKickoff) {
		t.Fatalf("fixtures = %#v", fixtures)
	}
}
