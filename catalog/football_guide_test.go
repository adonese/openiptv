package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// Titles below were observed in the provider guide on 2026-11-05.
func TestFixtureGuideTitleMatches(t *testing.T) {
	for _, test := range []struct {
		title, home, away string
		want              bool
	}{
		{"Fulham / Brentford", "Fulham", "Brentford", true},
		{"Fulham-Brentford", "Fulham", "Brentford", true},
		{"Slavia - Arsenal", "Slavia Prague", "Arsenal", true},
		{"SK Slavia Praha - Arsenal FC", "Slavia Prague", "Arsenal", true},
		{"UEFA Champions League 2026/27: Slavia Prague vs Arsenal - MD4 (Live)", "Slavia Prague", "Arsenal", true},
		{"Liga Mistrzów UEFA: 4. kolejka fazy ligowej: Borussia Dortmund - Real Betis", "Borussia Dortmund", "Real Betis", true},
		{"EFL Championship 2025-26 - Bristol City x Wolverhampton (Direto)", "Bristol City", "Wolverhampton Wanderers", true},
		{"Fudbal - Championship: Bristol City - Wolves", "Bristol City", "Wolverhampton Wanderers", true},
		{"AEK - Real Madrid", "AEK Athens", "Real Madrid", true},
		{"Atalanta - Kairat Almaty", "Atalanta", "Kairat", true},
		{"Campeonato Brasileiro - Botafogo X Atlético-MG", "Botafogo", "Atlético Mineiro", true},
		{"Live UEFA EL: Real Sociedad - Olympique Lyon, Ligaphase, 4. Spieltag", "Real Sociedad", "Olympique Lyonnais", true},
		{"UEFA Champions League 2026/27: Leipzig vs Man City - MD4 (Live)", "RB Leipzig", "Manchester City", true},
		{"Uživo: Fenerbahce - Liverpool", "Fenerbahçe", "Liverpool", true},
		{"Liverpool - Fenerbahce", "Fenerbahçe", "Liverpool", true}, // home and away swapped
		// A same-city club or another club of a shared name is not the team.
		{"Leipzig - Manchester United", "RB Leipzig", "Manchester City", false},
		{"Sparta - Arsenal", "Slavia Prague", "Arsenal", false},
		{"Real Madrid - Arsenal", "Real Betis", "Arsenal", false},
		{"Manchester United vs Roma - UEFA Champions League MD4", "Chippa United", "Sekhukhune United", false},
		// Both teams must be on opposite sides of one separator.
		{"Arsenal - Slavia Prague Highlights", "Arsenal", "Chelsea", false},
		{"Arsenal Slavia", "Arsenal", "Slavia Prague", false},
		{"Arsenal - Arsenal", "Arsenal", "Slavia Prague", false},
	} {
		if got := parseFixtureTitle(test.title).matches(fixtureTeamForms(test.home), fixtureTeamForms(test.away)); got != test.want {
			t.Errorf("%q for %s v %s = %t, want %t", test.title, test.home, test.away, got, test.want)
		}
	}
}

func TestFixtureGuideCoversKickoff(t *testing.T) {
	kickoff := time.Date(2026, 11, 5, 20, 0, 0, 0, time.UTC)
	for name, test := range map[string]struct {
		start, end time.Time
		want       bool
	}{
		"listed from kickoff":    {kickoff, kickoff.Add(2 * time.Hour), true},
		"pre-match show into it": {kickoff.Add(-30 * time.Minute), kickoff.Add(2 * time.Hour), true},
		"pre-match show only":    {kickoff.Add(-time.Hour), kickoff.Add(15 * time.Minute), false},
		"starts much later":      {kickoff.Add(time.Hour), kickoff.Add(3 * time.Hour), false},
		"all-day placeholder":    {kickoff.Add(-10 * time.Hour), kickoff.Add(10 * time.Hour), false},
	} {
		candidate := guideFixtureCandidate{StartAt: test.start, EndAt: test.end}
		if got := fixtureGuideCoversKickoff(candidate, kickoff); got != test.want {
			t.Errorf("%s = %t, want %t", name, got, test.want)
		}
	}
}

func TestGuideCoverageAndConflictingAllocations(t *testing.T) {
	desc := "Live coverage of Match Week 15 of the Premier League between Fulham and Brentford at Craven Cottage"
	if title := guideFixtureTitle("Premier League", desc); title != "Fulham v Brentford" {
		t.Fatal(title)
	}
	if title := guideFixtureTitle("Studio", strings.TrimPrefix(desc, "Live ")); title != "Studio" {
		t.Fatal(title)
	}
	original := []string{"shared", "direct"}
	keys := [][]string{original, {"shared"}, {"shared"}}
	removeConflictingGuideMatches([]FootballFixture{{}, {}, {KickoffAt: time.Unix(123, 0)}}, keys)
	if strings.Join(keys[0], ",") != "direct" || len(keys[1]) != 0 || len(keys[2]) != 1 || original[0] != "shared" {
		t.Fatal(keys)
	}
}

func TestFootballFixturesListGuideChannels(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	store := fixture.service.store
	kickoff := time.Now().UTC().Add(time.Hour).Truncate(time.Minute)
	// Three offers of one guide channel: the HD one represents it.
	categories := []Category{{RemoteID: "sport", Name: "UK| SPORT", Type: ContentLive, SortOrder: 1}}
	items := []Media{
		{ID: "1:live:401", RemoteID: "401", Type: ContentLive, CategoryRemoteID: "sport", Name: "UK: TNT SPORTS 1 4K",
			StreamURL: "http://media.invalid/live/401.ts", EPGChannelID: "tnt1.uk"},
		{ID: "1:live:402", RemoteID: "402", Type: ContentLive, CategoryRemoteID: "sport", Name: "UK: TNT SPORTS 1 HD",
			StreamURL: "http://media.invalid/live/402.ts", EPGChannelID: "tnt1.uk"},
		{ID: "1:live:403", RemoteID: "403", Type: ContentLive, CategoryRemoteID: "sport", Name: "UK: TNT SPORTS 1 SD",
			StreamURL: "http://media.invalid/live/403.ts", EPGChannelID: "tnt1.uk"},
		{ID: "1:live:404", RemoteID: "404", Type: ContentLive, CategoryRemoteID: "sport", Name: "CZ: NOVA SPORT 1",
			StreamURL: "http://media.invalid/live/404.ts", EPGChannelID: "novasport1.cz"},
		{ID: "1:live:405", RemoteID: "405", Type: ContentLive, CategoryRemoteID: "sport", Name: "UK: OTHER",
			StreamURL: "http://media.invalid/live/405.ts", EPGChannelID: "other.uk"},
	}
	provider, err := store.Provider(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.ReplaceCatalog(t.Context(), *provider, provider.Generation+1, categories, func(writer *CatalogTx) error {
		for _, item := range items {
			if err := writer.UpsertMedia(t.Context(), item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("tnt1.uk", "Live: Slavia Prague v Arsenal", kickoff.Add(-30*time.Minute), kickoff.Add(2*time.Hour)),
		xmltvProgramme("novasport1.cz", "SK Slavia Praha - Arsenal FC", kickoff, kickoff.Add(2*time.Hour)),
		xmltvProgramme("other.uk", "Sparta - Arsenal", kickoff, kickoff.Add(2*time.Hour)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`INSERT INTO football_fixtures(id, source, source_event_id, league, kickoff_at,
		home_team, away_team, broadcaster, observed_at)
		VALUES('bbc:1', 'bbc', 'e1', 'Champions League', ?, 'Slavia Prague', 'Arsenal', 'BBC', ?)`,
		kickoff.UnixMilli(), time.Now().UnixMilli()); err != nil {
		t.Fatal(err)
	}
	recorder := httptest.NewRecorder()
	fixture.service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/football/fixtures", ""))
	var response FootballFixturesResponse
	if recorder.Code != http.StatusOK || json.Unmarshal(recorder.Body.Bytes(), &response) != nil || len(response.Items) != 1 {
		t.Fatalf("fixtures = %d %s", recorder.Code, recorder.Body.String())
	}
	channels := response.Items[0].Channels
	// One offer per guide channel (HD over 4K and SD); "Sparta - Arsenal" is
	// another match.
	if len(channels) != 2 || channels[0].ChannelID != "1:live:402" || channels[1].ChannelID != "1:live:404" ||
		channels[0].MatchSource != fixtureChannelGuide || response.Items[0].ChannelID != channels[0].ChannelID {
		t.Fatalf("channels = %#v", channels)
	}
}

// Names observed in the provider listing on 2026-11-05.
func TestFixtureChannelOfferRanking(t *testing.T) {
	for name, want := range map[string]int{
		"8K: beIN SP⚽RTS 1 ᴴᴰ ◉":           0,
		"UK: TNT SPORTS 1 ᴴᴰ ◉":            0,
		"IT: SKY SPORT UNO HD":             0,
		"VIP: TNT SPORT 1 ᴿᴬᵂ":             1,
		"8K: beIN SP⚽RTS 1 SD":             2,
		"8K: beIN SP⚽RTS 1 LQ":             3,
		"8K: beIN SP⚽RTS 1 ʰᵉᵛᶜ":           4,
		"UK: TNT SPORTS 1 HEVC HD":         4,
		"4K: SKY SPORTS ᵁᴴᴰ ³⁸⁴⁰ᴾ (EVENT)": 5,
		"IT: SKY SPORT UNO 4K":             5,
	} {
		if got := fixtureVariantRank(name); got != want {
			t.Errorf("rank(%q) = %d, want %d", name, got, want)
		}
	}
	for _, names := range [][2]string{
		{"UK: TNT SPORTS 1 ᴴᴰ ◉", "VIP: TNT SPORT 1 ᴿᴬᵂ ʰᵉᵛᶜ"},
		{"CY: CYTAVISION SPORT 3 ᴴᴰ", "CY: CYTAVISION SPORT 3 ᴿᴬᵂ ◉"},
		{"8K: beIN SP⚽RTS 1 LQ", "8K: beIN SPORTS 1 ᴴᴰ ◉"},
	} {
		if channelBaseName(names[0]) != channelBaseName(names[1]) {
			t.Errorf("%q and %q should be one channel: %q vs %q", names[0], names[1],
				channelBaseName(names[0]), channelBaseName(names[1]))
		}
	}
	if channelBaseName("UK: TNT SPORTS 1 ᴴᴰ") == channelBaseName("UK: TNT SPORTS 2 ᴴᴰ") {
		t.Error("different channel numbers must stay different channels")
	}
}

func TestFixtureGuideChannelListMergesAndPrefersWatchedCategories(t *testing.T) {
	offer := func(id, name, key string) guideLiveChannel {
		return guideLiveChannel{fixtureLiveChannel: fixtureLiveChannel{ID: id, Name: name}, GuideKey: key, GroupSort: 10}
	}
	channels := map[string][]guideLiveChannel{
		"CytavisionSports3.cy": {offer("cy-hd", "CY: CYTAVISION SPORT 3 ᴴᴰ", "CytavisionSports3.cy")},
		"cytavisionsports3.cy": {offer("cy-raw", "CY: CYTAVISION SPORT 3 ᴿᴬᵂ ◉", "cytavisionsports3.cy")},
		"tntsport1.uk": {
			offer("tnt-sd", "UK: TNT SPORTS 1 SD", "tntsport1.uk"),
			offer("tnt-vip-hd", "VIP: TNT SPORT 1 ᴴᴰ", "tntsport1.uk"),
		},
		"tntsports1.uk": {offer("tnt-uk-hd", "UK: TNT SPORTS 1 ᴴᴰ ◉", "tntsports1.uk")},
		"polsat4.pl":    {offer("pl", "PL: POLSAT SPORT PREMIUM 4 ᴿᴬᵂ", "polsat4.pl")},
	}
	keys := []string{"CytavisionSports3.cy", "cytavisionsports3.cy", "polsat4.pl", "tntsport1.uk", "tntsports1.uk"}
	list := fixtureGuideChannelList(keys, channels, map[string]int{"UK": 97})
	var ids []string
	for _, channel := range list {
		ids = append(ids, channel.ChannelID)
	}
	// One TNT Sports 1 (the watched UK prefix and its catch-up offer), one
	// Cytavision 3 (HD over RAW), and the watched category first.
	if got := strings.Join(ids, ","); got != "tnt-uk-hd,cy-hd,pl" {
		t.Fatalf("channels = %s", got)
	}
}
