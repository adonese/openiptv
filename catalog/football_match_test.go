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

const footballMatchOnTheDay = `{"events":[
 {"id":"s-other","status":"PreEvent","home":{"fullName":"Elsewhere"},"away":{"fullName":"Nowhere"}},
 {"id":"s-match","status":"MidEvent","periodLabel":{"value":"67'"},
  "home":{"fullName":"Liverpool","shortName":"Liverpool","score":"2","runningScores":{"halftime":"1"},
   "actions":[
    {"playerName":"D. Szoboszlai","actionType":"goal","actions":[{"type":"Goal","timeLabel":{"value":"10'"}},{"type":"Penalty","timeLabel":{"value":"45'+2"}}]},
    {"playerName":"M. Pacheco","actionType":"goal","actions":[{"type":"Own Goal","timeLabel":{"value":"6'"}}]}
   ]},
  "away":{"fullName":"Manchester United","shortName":"Man Utd","score":"0","runningScores":{"halftime":"0"},
   "actions":[{"playerName":"L. Yoro","actionType":"card","actions":[{"type":"Red Card","timeLabel":{"value":"8'"}}]}]}}
]}`

const footballMatchStatsPayload = `{"eventStatus":"MidEvent",
 "homeTeam":{"name":{"fullName":"Liverpool","shortName":"Liverpool","code":"LIV"},"stats":{
  "possessionPercentage":{"total":63.1},"shotsTotal":{"total":28},"shotsOnTarget":{"total":11},
  "cornersWon":{"total":15},"foulsCommitted":{"total":15},
  "distribution":{"totalPass":{"total":641},"accuratePassPercentage":{"total":88.66}},
  "defence":{"totalYellowCard":{"total":1}},"expected":{"goals":{"total":2.4567}}}},
 "awayTeam":{"name":{"fullName":"Manchester United","shortName":"Man Utd","code":"MUN"},"stats":{
  "possessionPercentage":{"total":36.9},"shotsTotal":{"total":10},"shotsOnTarget":{"total":3},
  "cornersWon":{"total":5},"foulsCommitted":{"total":7},
  "distribution":{"totalPass":{"total":341},"accuratePassPercentage":{"total":76.5}},
  "defence":{"totalRedCard":{"total":1}},"expected":{"goals":{"total":0.6309}}}}}`

const footballMatchLineupsPayload = `{"eventStatus":"MidEvent",
 "officials":[{"type":"Assistant referee 1","firstName":"A","lastName":"B"},{"type":"Referee","firstName":"Samuel","lastName":"Barrott"}],
 "homeTeam":{"name":{"fullName":"Liverpool"},"formation":{"value":"4 - 2 - 3 - 1"},"manager":{"name":{"full":"Arne Slot"}},
  "players":{"starters":[
   {"displayName":"D. Szoboszlai","position":"Midfielder","shirtNumber":8,"isCaptain":true,
    "cards":[{"type":"Yellow Card","timeLabel":{"value":"62'"}}],
    "substitutedOff":{"periodId":2,"timeMin":93,"playerOnName":"J. Gomez"}}],
   "substitutes":[
    {"displayName":"J. Gomez","position":"Substitute","shirtNumber":"2","cards":[],
     "substitutedOn":{"periodId":2,"timeMin":93,"playerOffName":"D. Szoboszlai"}},
    {"displayName":"","shirtNumber":3}]}},
 "awayTeam":{"name":{"fullName":"Manchester United"},"formation":{"value":"3 - 4 - 3"},
  "players":{"starters":[{"displayName":"L. Yoro","position":"Defender","shirtNumber":15,
   "cards":[{"type":"Red Card","timeLabel":{"value":"8'"}}]}],"substitutes":[]}}}`

type footballMatchUpstream struct {
	server   *httptest.Server
	requests atomic.Int32
	fail     atomic.Bool
	urns     chan string
}

func newFootballMatchUpstream(t *testing.T, stats, lineups string) *footballMatchUpstream {
	upstream := &footballMatchUpstream{urns: make(chan string, 16)}
	upstream.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upstream.requests.Add(1)
		if upstream.fail.Load() {
			http.Error(w, "unavailable", http.StatusServiceUnavailable)
			return
		}
		urn := r.URL.Query().Get("urn") + r.URL.Query().Get("matchUrn")
		select {
		case upstream.urns <- urn:
		default:
		}
		switch strings.TrimPrefix(r.URL.Path, "/") {
		case "football-on-the-day-events":
			_, _ = w.Write([]byte(footballMatchOnTheDay))
		case "match-stats":
			if stats == "" {
				http.NotFound(w, r)
				return
			}
			_, _ = w.Write([]byte(stats))
		case "match-lineups":
			if lineups == "" {
				http.NotFound(w, r)
				return
			}
			_, _ = w.Write([]byte(lineups))
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.server.Close)
	return upstream
}

func footballMatchService(t *testing.T, upstream *footballMatchUpstream, now *time.Time) *Service {
	t.Helper()
	store, _, _, _ := newFeedFixture(t)
	kickoff := time.Date(2026, 11, 22, 16, 30, 0, 0, time.UTC)
	for _, row := range []struct{ id, source, event, home, away string }{
		{"fixture-bbc", "bbc", "s-match", "Liverpool", "Manchester United"},
		{"fixture-league", "laliga-ea-sports", "laliga-1", "Liverpool FC", "Manchester United"},
		{"fixture-alone", "bundesliga", "bl-1", "Bayern Munich", "Dortmund"},
	} {
		if _, err := store.db.Exec(`INSERT INTO football_fixtures(id,source,source_event_id,league,kickoff_at,home_team,away_team,broadcaster,source_url,observed_at)
			VALUES(?,?,?,'League',?,?,?,'publisher','https://fixture.invalid',?)`,
			row.id, row.source, row.event, kickoff.UnixMilli(), row.home, row.away, kickoff.UnixMilli()); err != nil {
			t.Fatal(err)
		}
	}
	service := NewService(Config{ReadToken: "read-token"}, store)
	t.Cleanup(service.Close)
	service.footballMatches.baseURL = upstream.server.URL + "/"
	service.footballMatches.now = func() time.Time { return *now }
	return service
}

func getFootballMatch(t *testing.T, service *Service, fixtureID string) (*httptest.ResponseRecorder, FootballMatchDetails) {
	t.Helper()
	request := httptest.NewRequest(http.MethodGet, "/v1/football/fixtures/"+fixtureID+"/match", nil)
	request.Header.Set("Authorization", "Bearer read-token")
	response := httptest.NewRecorder()
	service.Routes().ServeHTTP(response, request)
	var details FootballMatchDetails
	if response.Code == http.StatusOK {
		if err := json.Unmarshal(response.Body.Bytes(), &details); err != nil {
			t.Fatal(err)
		}
	}
	return response, details
}

func TestFootballMatchCombinesTimelineStatsAndLineups(t *testing.T) {
	now := time.Date(2026, 11, 22, 17, 45, 0, 0, time.UTC)
	upstream := newFootballMatchUpstream(t, footballMatchStatsPayload, footballMatchLineupsPayload)
	service := footballMatchService(t, upstream, &now)

	response, details := getFootballMatch(t, service, "fixture-bbc")
	if response.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", response.Code, response.Body)
	}
	if urn := <-upstream.urns; urn != "urn:bbc:sportsdata:football:event:s-match" {
		t.Fatalf("requested %q", urn)
	}
	if details.FixtureID != "fixture-bbc" || details.Status != "LIVE" || details.MatchClock != "67'" ||
		details.HomeScore == nil || *details.HomeScore != 2 || details.AwayScore == nil || *details.AwayScore != 0 {
		t.Fatalf("header = %+v", details)
	}
	if details.HalfTime != nil {
		t.Fatalf("a running first-half score is not a half-time score: %+v", details.HalfTime)
	}
	if details.Home.Code != "LIV" || details.Home.Formation != "4-2-3-1" || details.Home.Manager != "Arne Slot" ||
		details.Away.Formation != "3-4-3" || details.Referee != "Samuel Barrott" || details.Source != "BBC Sport" {
		t.Fatalf("teams = %+v / %+v referee=%q", details.Home, details.Away, details.Referee)
	}

	var timeline []string
	for _, event := range details.Events {
		timeline = append(timeline, event.TimeLabel+" "+event.Type+" "+event.Team+" "+event.Player+" "+event.PlayerOff)
	}
	want := []string{
		"6' OWN_GOAL home M. Pacheco ",
		"8' RED_CARD away L. Yoro ",
		"10' GOAL home D. Szoboszlai ",
		"45'+2 PENALTY_GOAL home D. Szoboszlai ",
		"62' YELLOW_CARD home D. Szoboszlai ",
		"90'+3 SUBSTITUTION home J. Gomez D. Szoboszlai",
	}
	if strings.Join(timeline, "|") != strings.Join(want, "|") {
		t.Fatalf("timeline:\n%s", strings.Join(timeline, "\n"))
	}

	captain := details.Home.Starters[0]
	if !captain.Captain || captain.Goals != 2 || captain.YellowCards != 1 || captain.SubbedOff != "90'+3" ||
		captain.ShirtNumber == nil || *captain.ShirtNumber != 8 {
		t.Fatalf("captain = %+v", captain)
	}
	if len(details.Home.Substitutes) != 1 || details.Home.Substitutes[0].Position != "" ||
		details.Home.Substitutes[0].SubbedOn != "90'+3" || *details.Home.Substitutes[0].ShirtNumber != 2 {
		t.Fatalf("substitutes = %+v", details.Home.Substitutes)
	}
	if !details.Away.Starters[0].RedCard {
		t.Fatalf("dismissed player = %+v", details.Away.Starters[0])
	}

	stats := map[string]FootballMatchStat{}
	var order []string
	for _, stat := range details.Stats {
		stats[stat.Key] = stat
		order = append(order, stat.Key)
	}
	if strings.Join(order, ",") != "possession,expected_goals,shots,shots_on_target,corners,passes,pass_accuracy,fouls,yellow_cards,red_cards" {
		t.Fatalf("stat rows = %v", order)
	}
	if s := stats["possession"]; s.Home != 63.1 || s.Away != 36.9 || s.Unit != "%" {
		t.Fatalf("possession = %+v", s)
	}
	if s := stats["expected_goals"]; s.Home != 2.46 || s.Away != 0.63 || s.Decimals != 2 {
		t.Fatalf("xG = %+v", s)
	}
	if s := stats["pass_accuracy"]; s.Home != 88.7 {
		t.Fatalf("pass accuracy = %+v", s)
	}
	if s := stats["yellow_cards"]; s.Home != 1 || s.Away != 0 {
		t.Fatalf("bookings = %+v", s)
	}
	if s := stats["red_cards"]; s.Home != 0 || s.Away != 1 {
		t.Fatalf("dismissals = %+v", s)
	}
}

func TestFootballMatchCountsDismissalsTheStatisticsOmit(t *testing.T) {
	details := FootballMatchDetails{
		Events: []FootballMatchEvent{{Type: "RED_CARD", Team: "away"}, {Type: "SECOND_YELLOW", Team: "away"}, {Type: "YELLOW_CARD", Team: "home"}},
		Stats:  []FootballMatchStat{{Key: "fouls"}, {Key: "yellow_cards", Home: 1}, {Key: "distance"}},
	}
	countFootballMatchDismissals(&details)
	var order []string
	for _, stat := range details.Stats {
		order = append(order, stat.Key)
	}
	if strings.Join(order, ",") != "fouls,yellow_cards,red_cards,distance" || details.Stats[2].Away != 2 || details.Stats[2].Home != 0 {
		t.Fatalf("stats = %+v", details.Stats)
	}
	empty := FootballMatchDetails{Events: details.Events}
	countFootballMatchDismissals(&empty)
	if len(empty.Stats) != 0 {
		t.Fatalf("a dismissal alone must not invent a statistics table: %+v", empty.Stats)
	}
}

func TestFootballMatchSharesOneLiveReadAndKeepsTheLastGoodCopy(t *testing.T) {
	now := time.Date(2026, 11, 22, 17, 45, 0, 0, time.UTC)
	upstream := newFootballMatchUpstream(t, footballMatchStatsPayload, footballMatchLineupsPayload)
	service := footballMatchService(t, upstream, &now)

	if response, _ := getFootballMatch(t, service, "fixture-bbc"); response.Code != http.StatusOK {
		t.Fatalf("first read %d", response.Code)
	}
	first := upstream.requests.Load()
	if first != 3 {
		t.Fatalf("one read fetches three containers, got %d", first)
	}
	// Another device in the same half-minute shares the copy.
	if response, _ := getFootballMatch(t, service, "fixture-bbc"); response.Code != http.StatusOK || upstream.requests.Load() != first {
		t.Fatalf("live copy was not shared: %d requests", upstream.requests.Load())
	}
	// After the live TTL the publisher fails; the last good copy still answers.
	now = now.Add(footballMatchLiveTTL + time.Second)
	upstream.fail.Store(true)
	response, details := getFootballMatch(t, service, "fixture-bbc")
	if response.Code != http.StatusOK || details.MatchClock != "67'" || upstream.requests.Load() == first {
		t.Fatalf("stale fallback: status=%d requests=%d", response.Code, upstream.requests.Load())
	}
	// Too old to stand in for the match: the failure shows.
	now = now.Add(footballMatchStaleFor)
	if response, _ := getFootballMatch(t, service, "fixture-bbc"); response.Code != http.StatusBadGateway {
		t.Fatalf("expired copy status=%d", response.Code)
	}
}

func TestFootballMatchBeforeKickoffHasTeamsButNoStatsOrLineups(t *testing.T) {
	now := time.Date(2026, 11, 22, 15, 0, 0, 0, time.UTC)
	upstream := newFootballMatchUpstream(t, "", "")
	service := footballMatchService(t, upstream, &now)
	response, details := getFootballMatch(t, service, "fixture-bbc")
	if response.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", response.Code, response.Body)
	}
	if details.Home.Name != "Liverpool" || details.Away.ShortName != "Man Utd" ||
		len(details.Stats) != 0 || len(details.Home.Starters) != 0 || details.Events == nil || details.Stats == nil {
		t.Fatalf("pre-match = %+v", details)
	}
}

func TestFootballMatchFindsTheBBCEventOfAMergedFixture(t *testing.T) {
	now := time.Date(2026, 11, 22, 17, 45, 0, 0, time.UTC)
	upstream := newFootballMatchUpstream(t, footballMatchStatsPayload, footballMatchLineupsPayload)
	service := footballMatchService(t, upstream, &now)

	response, details := getFootballMatch(t, service, "fixture-league")
	if response.Code != http.StatusOK || details.FixtureID != "fixture-league" {
		t.Fatalf("merged fixture status=%d", response.Code)
	}
	if urn := <-upstream.urns; urn != "urn:bbc:sportsdata:football:event:s-match" {
		t.Fatalf("merged fixture read %q", urn)
	}
	for _, id := range []string{"fixture-alone", "missing"} {
		if response, _ := getFootballMatch(t, service, id); response.Code != http.StatusNotFound {
			t.Fatalf("%s status=%d", id, response.Code)
		}
	}
}

func TestFootballMatchClockLabels(t *testing.T) {
	for _, tc := range []struct {
		sub  bbcSubstitution
		want string
	}{
		{bbcSubstitution{PeriodID: 1, TimeMin: 30}, "30'"},
		{bbcSubstitution{PeriodID: 1, TimeMin: 47}, "45'+2"},
		{bbcSubstitution{PeriodID: 2, TimeMin: 46}, "46'"},
		{bbcSubstitution{PeriodID: 2, TimeMin: 95}, "90'+5"},
		{bbcSubstitution{PeriodID: 4, TimeMin: 121}, "120'+1"},
		{bbcSubstitution{PeriodID: 2, TimeMin: 0}, ""},
	} {
		if got := substitutionTimeLabel(tc.sub); got != tc.want {
			t.Fatalf("%+v -> %q want %q", tc.sub, got, tc.want)
		}
	}
	for _, tc := range []struct {
		label         string
		minute, added int
		ok            bool
	}{
		{"90'+2", 90, 2, true}, {"7'", 7, 0, true}, {"45' + 1", 45, 1, true}, {"HT", 0, 0, false},
	} {
		minute, added, ok := parseFootballMinute(tc.label)
		if minute != tc.minute || added != tc.added || ok != tc.ok {
			t.Fatalf("%q -> %d %d %v", tc.label, minute, added, ok)
		}
	}
}
