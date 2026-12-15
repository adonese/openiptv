package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestSportsCollectionsIncludeOnlyUsefulSlots(t *testing.T) {
	now := time.Date(2026, 8, 22, 14, 10, 0, 0, time.UTC)
	var inputs []liveKindInput
	kinds := map[string]liveKindDecision{}
	add := func(id, name, category, kind string) {
		inputs = append(inputs, liveKindInput{MediaID: "1:live:" + id, RemoteID: id, ProviderID: 1, Name: name, Category: category, CatalogSync: now.UnixMilli()})
		kinds["1:live:"+id] = liveKindDecision{Kind: kind}
	}
	add("pl", "UK: SKY SPORTS PREMIER LEAGUE HD", "UK| SPORT", liveKindLinear)
	add("main", "UK: SKY SPORTS MAIN EVENT HD", "UK| SPORT", liveKindLinear)
	add("international", "DE: SKY SPORT PREMIER LEAGUE", "DE| SPORT", liveKindLinear)
	add("news", "UK: Sky News", "UK| NEWS", liveKindLinear)
	add("other", "UK: Sky Sports News", "UK| SPORT", liveKindLinear)
	for _, n := range []string{"10", "2", "1"} {
		add(n, "UK: SKY SPORTS+ EVENT "+n, "UK| SKY SPORT+ PPV", liveKindEvent)
	}
	add("hidden", "UK: SKY SPORTS+ EVENT 3", "UK| SKY SPORT+ PPV", liveKindEvent)
	inputs[len(inputs)-1].Hidden = true
	add("locked", "UK: SKY SPORTS+ EVENT 4", "UK| SKY SPORT+ PPV", liveKindEvent)
	inputs[len(inputs)-1].Locked = true
	add("off", "UK: SKY SPORTS+ EVENT 5", "UK| SKY SPORT+ PPV", liveKindEvent)
	inputs[len(inputs)-1].Health = "error"
	add("blank", "EPL 08:", "UK| EPL PPV", liveKindEvent)
	add("team", "UK: EPL FULHAM", "UK| EPL PPV", liveKindEvent)
	add("ppv", "UK: PREMIER LEAGUE+ 4", "UK| PREMIER LEAGUE+ PPV", liveKindEvent)
	add("a", "EPL 01: 15:00 Fulham vs Brentford", "UK| EPL PPV", liveKindEvent)
	add("b", "EPL 01: 15:00 Fulham vs Brentford", "UK| EPL PPV", liveKindEvent)
	d := buildLiveDirectory(inputs, kinds, nil, now)
	names := func(id string) string { return strings.Join(liveDirectoryNames(d.sports[id]), "|") }
	if got := names("sky-sports"); got != "Sky Sports Premier League|Sky Sports Main Event|Sky Sports News|Sky Sport Premier League|Sky Sports+ Event 1|Sky Sports+ Event 2|Sky Sports+ Event 10" {
		t.Fatal(got)
	}
	if got := names("premier-league"); got != "EPL 01 · Fulham v Brentford|Sky Sports Premier League|Sky Sports Main Event|Sky Sport Premier League|Premier League+ 4" {
		t.Fatal(got)
	}
	if got := names("sky-sports-plus"); got != "Sky Sports+ Event 1|Sky Sports+ Event 2|Sky Sports+ Event 10" {
		t.Fatal(got)
	}
	if len(d.sports["event-only"]) != 5 || d.byMedia["1:live:a"] != d.byMedia["1:live:b"] || len(d.byMedia["1:live:a"].Streams) != 2 {
		t.Fatal(names("event-only"))
	}
	for _, ch := range d.channels {
		if ch.Kind == liveKindEvent {
			t.Fatal("event in regular lineup")
		}
	}
	fixture := FootballFixture{ID: "f", League: "England - Premier League", HomeTeam: "Fulham", AwayTeam: "Brentford", KickoffAt: now.Add(-10 * time.Minute)}
	events := func() []SportsEvent {
		return assembleSportsEvents([]FootballFixture{fixture}, d.scheduledSlots, nil, nil, now.Add(-time.Hour), now.Add(time.Hour), now)
	}
	if rows := events(); len(rows) != 1 || len(rows[0].Channels) != 1 || rows[0].Channels[0].Name != "EPL 01" || rows[0].Channels[0].MatchSource != fixtureChannelEvent {
		t.Fatalf("summer time assignment: %+v", rows)
	}
	fixture.KickoffAt = now
	if len(events()) != 0 {
		t.Fatal("wrong time")
	}
	fixture.KickoffAt = now.Add(-10 * time.Minute)
	fixture.AwayTeam = "Chelsea"
	if len(events()) != 0 {
		t.Fatal("wrong opponent")
	}
	stale := buildLiveDirectory(inputs, kinds, nil, now.Add(24*time.Hour))
	if len(stale.scheduledSlots) != 0 || stale.Version == d.Version {
		t.Fatal("undated assignment rolled to tomorrow")
	}
}

func TestSportsCollectionAPI(t *testing.T) {
	f := newLiveDirectoryAPIFixture(t, "UK: SKY SPORTS PREMIER LEAGUE HD", "UK: SKY SPORTS MAIN EVENT")
	if err := f.service.RefreshLiveKinds(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	var index LiveDirectoryResponse
	f.get(t, "/v1/live/directory", &index)
	if !slices.Contains(index.SportsCollections, liveDirectoryGenre{"sky-sports", "Sky Sports"}) {
		t.Fatal(index.SportsCollections)
	}
	var page LiveChannelsResponse
	if res := f.get(t, "/v1/live/channels?collection=sky-sports&limit=1", &page); res.Code != 200 || page.Total != 3 || page.NextCursor == nil || liveChannelNames(page.Items) != "Sky Sports Premier League" {
		t.Fatalf("%d: %+v", res.Code, page)
	}
	f.get(t, "/v1/live/channels?collection=sky-sports&cursor="+url.QueryEscape(*page.NextCursor), &page)
	if got := liveChannelNames(page.Items); got != "Sky Sports Main Event|Sky Sports News" {
		t.Fatal(got)
	}
	for _, q := range []string{"collection=missing", "collection=sky-sports&genre=sports", "collection=sky-sports&ids=123"} {
		if res := f.get(t, "/v1/live/channels?"+q, nil); res.Code != 400 {
			t.Fatal(q, res.Code)
		}
	}
}

func TestFixturesIncludeBroadcasterChannelsWithoutProviderListings(t *testing.T) {
	f := newSportsTestFixture(t)
	w := httptest.NewRecorder()
	f.service.Routes().ServeHTTP(w, authenticatedRequest(http.MethodGet, "/v1/football/fixtures", ""))
	var page FootballFixturesResponse
	if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &page) != nil {
		t.Fatal(w.Code)
	}
	for _, row := range page.Items {
		if row.ID == "bbc:leeds" {
			if len(row.Channels) != 2 || row.Channels[0].MatchSource != fixtureChannelSports || row.ChannelID != row.Channels[0].ChannelID || row.ChannelRemoteID != "502" {
				t.Fatalf("missing beIN: %+v", row.Channels)
			}
			return
		}
	}
	t.Fatal("missing match")
}

func TestDatedSportsSlotsAcrossLeagues(t *testing.T) {
	now := time.Date(2026, 12, 12, 15, 20, 0, 0, time.UTC)
	inputs := []liveKindInput{
		{Category: "ES| SPORT", Name: "ES: MOVISTAR LALIGA HD"},
		{Category: "ES| SPORT", Name: "ES: DAZN LA LIGA HD"},
		{Category: "ES| SPORT", Name: "ES: LALIGA TV HYPERMOTION"},
		{Category: "ES| SPORT", Name: "ES: LALIGA Replay 1"},
		{Category: "ES| SPORT", Name: "ES: M+ LALIGA DE CAMPEONES 2"},
		{Category: "BE| DAZN PPV", Name: "Next | Villarreal - Rayo Vallecano | LaLiga | 2026-12-12 | 15:15 (GMT) | 8K EXCLUSIVE | BE: DAZN PPV 45"},
		{Category: "CA| DAZN PPV", Name: "Next | Stuttgart vs. Union Berlin | Bundesliga | 2026-12-12 | 14:30 (GMT) | CA: DAZN PPV 35"},
		{Category: "BE| DAZN PPV", Name: "Live | Villarreal - Rayo Vallecano | LaLiga | 8K EXCLUSIVE | BE: DAZN PPV 4"},
		{Category: "CA| DAZN PPV", Name: "Next | Stuttgart vs. Union Berlin | Bundesliga | 2026-12-11 | 14:30 (GMT) | CA: DAZN PPV 5"},
	}
	kinds := map[string]liveKindDecision{}
	for i := range inputs {
		in := &inputs[i]
		in.ProviderID, in.RemoteID = 1, string(rune('a'+i))
		in.MediaID = "1:live:" + in.RemoteID
		kinds[in.MediaID] = classifyLiveChannel(*in, nil, nil)
	}
	d := buildLiveDirectory(inputs, kinds, nil, now)
	if got := liveDirectoryNames(d.sports["la-liga"]); len(got) != 3 || !strings.Contains(got[0], "Villarreal") {
		t.Fatal(got)
	}
	if len(d.scheduledSlots) != 2 || len(d.sports["event-only"]) != 2 {
		t.Fatal(liveDirectoryNames(d.sports["event-only"]))
	}
	fixtures := []FootballFixture{
		{ID: "de", League: "Germany - German Bundesliga", HomeTeam: "Stuttgart", AwayTeam: "Union Berlin", KickoffAt: now.Add(-50 * time.Minute)},
		{ID: "es", League: "Spain - Spanish La Liga", HomeTeam: "Villarreal", AwayTeam: "Rayo Vallecano", KickoffAt: now.Add(-5 * time.Minute)},
	}
	got := assembleSportsEvents(fixtures, d.scheduledSlots, nil, nil, now.Add(-time.Hour), now.Add(time.Hour), now)
	if len(got) != 2 {
		t.Fatal(got)
	}
	if slots := d.eventSlots(got[:1]); len(slots) != 1 || slots[0] != d.byMedia[got[0].Channels[0].ChannelID] {
		t.Fatal(liveDirectoryNames(slots))
	}
	for _, e := range got {
		if len(e.Channels) != 1 || e.Channels[0].MatchSource != "EVENT" || e.Channels[0].Name != map[string]string{"de": "DAZN PPV 35", "es": "DAZN PPV 45"}[e.FixtureID] {
			t.Fatal(e)
		}
	}
}
