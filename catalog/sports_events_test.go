package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"sort"
	"strings"
	"testing"
	"time"
)

// Names observed in the provider listing and on bein.com on 2026-11-07.
func TestSportsChannelKeyLinksBroadcasterAndProviderNames(t *testing.T) {
	for _, test := range []struct {
		broadcaster string
		provider    []string
		other       []string
	}{
		{"beIN SPORTS 1", []string{"NM: beIN SP⚽RTS 1 ᴴᴰ", "◉: beIN Sp⚽rts 1 HD", "◉: beIN Sp⚽rts 1 4K", "8K: beIN SP⚽RTS 1 ʰᵉᵛᶜ"},
			[]string{"◉: beIN Sp⚽rts 1 ENGLISH 4K", "NM: beIN SP⚽RTS 1 XTRA ᴴᴰ", "◉: beIN Sp⚽rts 1 FRANCE 4K", "beIN SPORTS 11"}},
		{"beIN SPORTS XTRA 3", []string{"NM: beIN SP⚽RTS 3 XTRA ᴿᴬᵂ", "◉: beIN Sp⚽rts 3 XTRA HD"}, []string{"NM: beIN SP⚽RTS 3 ᴿᴬᵂ"}},
		{"beIN SPORTS 1 English", []string{"◉: beIN Sp⚽rts 1 ENGLISH 4K"}, nil},
		{"beIN SPORTS 2 French", []string{"◉: beIN Sp⚽rts 2 FRANCE 4K"}, nil},
		{"beIN SPORTS 4K", []string{"4K: BEIN 4K ᵁᴴᴰ ³⁸⁴⁰ᴾ (EVENT ONLY)", "4K: BEIN 4K ᵁᴴᴰ ³⁸⁴⁰ᴾ ᴺᴹ"},
			[]string{"##### beIN SP⚽RTS 4K ◉ #####x", "◉: beIN Sp⚽rts 4 4K", "AR: beIN SPORTS ᴴᴰ"}},
		{"Alkass 3", []string{"NM: AL KASS THREE ᴴᴰ", "SPO: Al Kass 3 HD", "SPO: Al Kass 3 4K"}, []string{"SPO: Al Kass 5 4K (LIVE EVENT ONLY)"}},
		{"Sky Sports Main Event", []string{"NOW: SKY SPORTS MAIN EVENT UHD 3840P", "UK: SKY SPORTS MAIN EVENTS UHD 3840P"}, []string{"Sky Sports UHD 1", "Sky Sports Premier League", "Sky Sports Main Event +1"}},
		{"Premier Sports 1", []string{"PRIME: PREMIER SPORTS 1 ᴿᴬᵂ"}, []string{"Premier Sports 2", "Premier Sports 1 Ireland"}},
		{"Alkass 5", []string{"SPO: Al Kass 5 4K (LIVE EVENT ONLY)"}, nil},
	} {
		want := sportsChannelKey(test.broadcaster)
		if want == "" {
			t.Fatalf("%q has no key", test.broadcaster)
		}
		for _, name := range test.provider {
			if got := sportsChannelKey(name); got != want {
				t.Errorf("%q key %q, want %q (%s)", name, got, want, test.broadcaster)
			}
		}
		for _, name := range test.other {
			if got := sportsChannelKey(name); got == want {
				t.Errorf("%q shares %s's key %q", name, test.broadcaster, got)
			}
		}
	}
	if region := sportsCategoryRegion("AR| BEIN SPORTS ᴺᴹ ⚽"); region != "AR" {
		t.Fatalf("region = %q", region)
	}
	if region := sportsCategoryRegion("4K| ᵁᴴᴰ ³⁸⁴⁰ᴾ"); region != "4K" {
		t.Fatalf("4K region = %q", region)
	}
}

func TestFixtureTextNamesTeamsInProse(t *testing.T) {
	for _, test := range []struct {
		text, home, away string
		want             bool
	}{
		{"On Saturday Night Football, Nottingham Forest play host to Manchester City at the City Ground.", "Nottingham Forest", "Manchester City", true},
		{"Leeds United host Tottenham Hotspur at Elland Road.", "Leeds United", "Tottenham Hotspur", true},
		{"Leeds take on Spurs.", "Leeds United", "Tottenham Hotspur", true},
		{"Wrexham play host to Wolves at the SToK Racecourse.", "Wrexham", "Wolverhampton Wanderers", true},
		{"Manchester United travel to Forest.", "Nottingham Forest", "Manchester City", false},
		{"Leeds United host Arsenal.", "Leeds United", "Tottenham Hotspur", false},
	} {
		teams := fixtureTeams{fixtureTeamForms(test.home), fixtureTeamForms(test.away)}
		if got := teams.namedIn(proseFootballWords(test.text)); got != test.want {
			t.Errorf("%q for %s v %s = %t, want %t", test.text, test.home, test.away, got, test.want)
		}
	}
}

func TestSportsEventsMergeOneMatchOrSessionListedUnderTwoNames(t *testing.T) {
	now := time.Date(2026, 11, 7, 15, 20, 0, 0, time.UTC)
	kickoff := time.Date(2026, 11, 7, 15, 15, 0, 0, time.UTC)
	fixtures := []FootballFixture{
		{ID: "bbc", League: "Spain - Spanish La Liga", HomeTeam: "Espanyol", AwayTeam: "Deportivo de A Coruña", KickoffAt: kickoff,
			Channels: []FootballFixtureChannel{{ChannelID: "1", ChannelRemoteID: "1", Name: "PL: CANAL+ SPORT", MatchSource: fixtureChannelGuide}}},
		{ID: "laliga", League: "LALIGA EA SPORTS", HomeTeam: "RCD Espanyol de Barcelona", AwayTeam: "RC Deportivo", KickoffAt: kickoff,
			Channels: []FootballFixtureChannel{{ChannelID: "2", ChannelRemoteID: "2", Name: "HR: SPORT KLUB 5", MatchSource: fixtureChannelGuide}}},
		{ID: "city", League: "Premier League", HomeTeam: "Manchester City", AwayTeam: "Leeds United", KickoffAt: kickoff,
			Channels: []FootballFixtureChannel{{ChannelID: "3", ChannelRemoteID: "3", Name: "UK: SKY", MatchSource: fixtureChannelGuide}}},
		{ID: "united", League: "Premier League", HomeTeam: "Manchester United", AwayTeam: "Everton", KickoffAt: kickoff,
			Channels: []FootballFixtureChannel{{ChannelID: "4", ChannelRemoteID: "4", Name: "UK: TNT", MatchSource: fixtureChannelGuide}}},
	}
	channel := func(id string) []guideLiveChannel {
		return []guideLiveChannel{{fixtureLiveChannel: fixtureLiveChannel{ID: id, RemoteID: id, Name: "CH " + id}}}
	}
	broadcasts := []sportsBroadcast{
		{title: "Tennis: ATP Paris Masters 2026", startAt: now.Add(-time.Hour), endAt: now.Add(time.Hour), channels: channel("t1"), source: fixtureChannelGuide},
		{title: "2026 Rolex Paris Masters Tennis", startAt: now.Add(-time.Hour), endAt: now.Add(time.Hour), channels: channel("t2"), source: fixtureChannelGuide},
	}
	events := assembleSportsEvents(fixtures, broadcasts, nil, nil, now.Add(-time.Hour), now.Add(time.Hour), now)
	var titles []string
	for _, event := range events {
		titles = append(titles, fmt.Sprintf("%s/%d", event.Title, len(event.Channels)))
	}
	want := "Espanyol v Deportivo de A Coruña/2,Manchester City v Leeds United/1,Manchester United v Everton/1,Tennis: ATP Paris Masters 2026/2"
	sort.Strings(titles)
	if strings.Join(titles, ",") != want {
		t.Fatalf("events = %v\nwant %s", titles, want)
	}
}

func TestSportsEventsDropProviderGuideNoise(t *testing.T) {
	now := time.Date(2026, 11, 7, 15, 10, 0, 0, time.UTC)
	channel := guideLiveChannel{fixtureLiveChannel: fixtureLiveChannel{ID: "1", RemoteID: "1", Name: "US: CHANNEL"}}
	broadcast := func(title, detail string) sportsBroadcast {
		return sportsBroadcast{title: title, detail: detail, startAt: now.Add(-10 * time.Minute), endAt: now.Add(time.Hour),
			channels: []guideLiveChannel{channel}, source: fixtureChannelGuide}
	}
	events := assembleSportsEvents(nil, []sportsBroadcast{
		broadcast("Premier League Soccer", "Arsenal host Hull City."),
		broadcast("Ποδόσφαιρο: Μάιντς - Μπάγερν Μονάχου", ""),
		broadcast("Tis the Season's Best Gifts! with Lesley Ann", ""),
		broadcast("Tennis: ATP Paris Masters 2026", ""),
	}, nil, nil, now.Add(-time.Hour), now.Add(time.Hour), now)
	if len(events) != 1 || events[0].Title != "Tennis: ATP Paris Masters 2026" {
		t.Fatalf("events = %+v", events)
	}
	// A broadcaster's own schedule is trusted for football it lists without a fixture.
	bein := broadcast("Al Hilal vs Al Nassr", "Saudi Pro League")
	bein.source = fixtureChannelSports
	if events := assembleSportsEvents(nil, []sportsBroadcast{bein}, nil, nil, now.Add(-time.Hour), now.Add(time.Hour), now); len(events) != 1 {
		t.Fatalf("beIN football = %+v", events)
	}
}

func TestSportsEventsKeepDifferentGamesUnderOneGenericTitleApart(t *testing.T) {
	now := time.Date(2026, 11, 7, 20, 0, 0, 0, time.UTC)
	channel := func(id, name string) guideLiveChannel {
		return guideLiveChannel{fixtureLiveChannel: fixtureLiveChannel{ID: id, RemoteID: id, Name: name}}
	}
	broadcasts := []sportsBroadcast{
		{title: "NBA", detail: "Lakers at Celtics.", startAt: now, endAt: now.Add(3 * time.Hour),
			channels: []guideLiveChannel{channel("1", "US: NBA TV 1")}, source: fixtureChannelGuide},
		{title: "NBA", detail: "Knicks at Heat.", startAt: now, endAt: now.Add(3 * time.Hour),
			channels: []guideLiveChannel{channel("2", "US: NBA TV 2")}, source: fixtureChannelGuide},
		{title: "NBA", detail: "Lakers at Celtics.", startAt: now.Add(10 * time.Minute), endAt: now.Add(3 * time.Hour),
			channels: []guideLiveChannel{channel("3", "CA: SPORTSNET ONE")}, source: fixtureChannelGuide},
	}
	events := assembleSportsEvents(nil, broadcasts, nil, nil, now.Add(-time.Hour), now.Add(time.Hour), now.Add(time.Minute))
	if len(events) != 2 || len(events[0].Channels)+len(events[1].Channels) != 3 {
		t.Fatalf("events = %+v", events)
	}
}

func TestSportsEventChannelsRankInferredFixtureLinksWithBroadcasts(t *testing.T) {
	now := time.Date(2026, 11, 7, 20, 0, 0, 0, time.UTC)
	fixture := FootballFixture{ID: "f", League: "Premier League", HomeTeam: "Leeds United", AwayTeam: "Tottenham Hotspur", KickoffAt: now}
	for index := range 9 {
		id := fmt.Sprintf("g%d", index)
		fixture.Channels = append(fixture.Channels, FootballFixtureChannel{
			ChannelID: id, ChannelRemoteID: id, Name: fmt.Sprintf("PT: SPORT TV %d", index+1), MatchSource: fixtureChannelGuide,
		})
	}
	bein := guideLiveChannel{fixtureLiveChannel: fixtureLiveChannel{ID: "b1", RemoteID: "b1", Name: "NM: beIN SP⚽RTS 1 ᴴᴰ"}}
	broadcasts := []sportsBroadcast{{
		title: "Leeds United vs Tottenham Hotspur", detail: "English Premier League", startAt: now.Add(-15 * time.Minute),
		endAt: now.Add(2 * time.Hour), channels: []guideLiveChannel{bein}, source: fixtureChannelSports,
	}}
	events := assembleSportsEvents([]FootballFixture{fixture}, broadcasts, map[string]int{"NM": 10}, nil, now.Add(-time.Hour), now.Add(time.Hour), now)
	if len(events) != 1 || len(events[0].Channels) != sportsEventChannels || events[0].Channels[0].ChannelID != "b1" ||
		events[0].Channels[0].MatchSource != fixtureChannelSports {
		t.Fatalf("channels = %+v", events)
	}
}

func TestSportsEventsKeepAMatchThatKickedOffBeforeTheWindow(t *testing.T) {
	fixture := newSportsTestFixture(t)
	if _, err := fixture.service.store.db.Exec(`INSERT INTO football_fixtures(id, source, source_event_id, league, kickoff_at,
		home_team, away_team, broadcaster, channel_id, channel_remote_id, source_url, observed_at, status)
		VALUES('bbc:early', 'bbc', 'early', 'Premier League', ?, 'Arsenal', 'Chelsea', 'BBC', '1:live:401', '401', 'https://example.invalid', ?, 'LIVE')`,
		fixture.now.Add(-70*time.Minute).UnixMilli(), fixture.now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	payload := readSportsEvents(t, fixture.service, "?from="+fixture.now.Format(time.RFC3339))
	for _, event := range payload.Items {
		if event.FixtureID == "bbc:early" {
			if event.Status != sportsEventLive || event.Channels[0].MatchSource != fixtureChannelExplicit {
				t.Fatalf("early match = %+v", event)
			}
			return
		}
	}
	t.Fatalf("a live match that kicked off before the window is missing: %+v", payload.Items)
}

func TestSportsEventImportanceRanksMajorCompetitions(t *testing.T) {
	for _, test := range []struct {
		event SportsEvent
		major bool
		sport string
	}{
		{SportsEvent{Title: "Leeds United v Tottenham Hotspur", Competition: "English Premier League"}, true, "football"},
		{SportsEvent{Title: "Real Madrid v Barcelona", Competition: "Spanish La Liga"}, true, "football"},
		{SportsEvent{Title: "Sao Paulo F1 GP", Subtitle: "The race from Interlagos."}, true, "motorsport"},
		{SportsEvent{Title: "F1 Sao Paolo Grand Prix", Competition: "Formula One World Championship"}, false, "motorsport"},
		{SportsEvent{Title: "Gymnastics", Competition: "2026 Youth Olympic Games – Dakar"}, false, "sports"},
		{SportsEvent{Title: "Casper Ruud (NOR) vs Carlos Alcaraz (ESP)", Competition: "SF"}, false, "tennis"},
		{SportsEvent{Title: "Paraguay vs Portugal", Competition: "FIP World Cup Qatar 2026"}, false, "padel"},
		{SportsEvent{Title: "Wigan v Bolton", Competition: "EFL"}, false, "football"},
		{SportsEvent{Title: "Al Sadd vs Al Gharafa", Competition: "QSL"}, false, "football"},
		{SportsEvent{Title: "Zamalek vs Pyramids", Competition: "Egyptian Premier League"}, false, "football"},
		{SportsEvent{Title: "2026 FIFA U-17 Women's World Cup"}, false, "sports"},
		{SportsEvent{Title: "F1: 3. Freies Training - GP Sao Paulo"}, false, "motorsport"},
		{SportsEvent{Title: "Sao Paulo F1 GP", Subtitle: "The lights go green for the third and final Formula 1 practice session."}, false, "motorsport"},
		{SportsEvent{Title: "Sao Paulo F1 GP", Subtitle: "The starting grid is set with F1 qualifying."}, true, "motorsport"},
	} {
		importance := sportsEventImportance(test.event)
		sport := sportsEventSport(test.event.Title + " " + test.event.Competition + " " + test.event.Subtitle)
		if (importance >= sportsEventMajor) != test.major || sport != test.sport {
			t.Errorf("%s / %s = %d %s, want major=%t %s", test.event.Title, test.event.Competition, importance, sport, test.major, test.sport)
		}
	}
}

type sportsTestFixture struct {
	providerGuideFixture
	now time.Time
}

func newSportsTestFixture(t *testing.T) sportsTestFixture {
	t.Helper()
	fixture := newProviderGuideFixture(t)
	store := fixture.service.store
	now := time.Now().UTC().Truncate(time.Minute)
	categories := []Category{
		{RemoteID: "bein-nm", Name: "AR| BEIN SPORTS ᴺᴹ ⚽", Type: ContentLive, SortOrder: 1},
		{RemoteID: "bein-cu", Name: "AR| BEIN SPORTS ◉ ⚽", Type: ContentLive, SortOrder: 2},
		{RemoteID: "uhd", Name: "4K| ᵁᴴᴰ ³⁸⁴⁰ᴾ", Type: ContentLive, SortOrder: 3},
		{RemoteID: "fr", Name: "FR| SPORT HD/4K", Type: ContentLive, SortOrder: 4},
		{RemoteID: "sport", Name: "UK| SPORT", Type: ContentLive, SortOrder: 5},
		{RemoteID: "news", Name: "UK| NEWS", Type: ContentLive, SortOrder: 6},
	}
	live := func(remote, category, name, guide string) Media {
		return Media{ID: "1:live:" + remote, RemoteID: remote, Type: ContentLive, CategoryRemoteID: category, Name: name,
			StreamURL: "http://media.invalid/live/" + remote + ".ts", EPGChannelID: guide}
	}
	catchup := live("502", "bein-cu", "◉: beIN Sp⚽rts 1 HD", "beINSports1.qa")
	catchup.HasCatchup, catchup.CatchupDays = true, 3
	items := []Media{
		live("501", "bein-nm", "NM: beIN SP⚽RTS 1 ᴴᴰ", ""),
		catchup,
		live("508", "bein-cu", "◉: beIN Sp⚽rts 1 HD", "beINSports1En.qa"),
		live("503", "bein-nm", "NM: beIN SP⚽RTS 3 XTRA ᴿᴬᵂ", ""),
		live("504", "uhd", "4K: BEIN 4K ᵁᴴᴰ ³⁸⁴⁰ᴾ (EVENT ONLY)", ""),
		live("505", "fr", "FR: beIN SPORTS 1 HD", ""),
		live("506", "bein-nm", "##### beIN SP⚽RTS ᴴᴰ #####", ""),
		live("507", "bein-nm", "NM: AL KASS THREE ᴴᴰ", ""),
		live("401", "sport", "UK: SKY SPORTS MAIN EVENT ᴴᴰ", "skyme.uk"),
		live("402", "news", "UK: SKY NEWS ᴴᴰ", "skynews.uk"),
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
	if _, err := store.db.Exec(`UPDATE categories SET group_id='sports', group_name='Sports', group_sort_order=10
		WHERE type='LIVE' AND remote_id<>'news'`); err != nil {
		t.Fatal(err)
	}
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		// The provider lists beIN SPORTS 1 three hours late.
		xmltvProgramme("beINSports1En.qa", "English edition bulletin", now.Add(-time.Hour), now.Add(time.Hour)),
		xmltvProgramme("beINSports1.qa", "Leeds United vs Tottenham Hotspur", now.Add(170*time.Minute), now.Add(5*time.Hour)),
		`<programme start="`+xmltvStamp(now.Add(-30*time.Minute))+`" stop="`+xmltvStamp(now.Add(2*time.Hour))+
			`" channel="skyme.uk"><title>Live SNF</title><desc>On Saturday Night Football, Nottingham Forest play host to Manchester City at the City Ground. Kick-off 5.30pm.</desc></programme>`,
		xmltvProgramme("skyme.uk", "Soccer Saturday", now.Add(2*time.Hour), now.Add(4*time.Hour)),
		xmltvProgramme("skynews.uk", "Live News", now.Add(-time.Hour), now.Add(time.Hour)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	insert := func(source, channel, title, competition string, live bool, start, end, observed time.Time) {
		t.Helper()
		if _, err := store.db.Exec(`INSERT INTO sports_guide_programmes(source, channel_name, regions, start_at, end_at,
			title, competition, live, observed_at) VALUES(?, ?, 'AR,4K', ?, ?, ?, ?, ?, ?)`,
			source, channel, start.UnixMilli(), end.UnixMilli(), title, competition, live, observed.UnixMilli()); err != nil {
			t.Fatal(err)
		}
	}
	leeds := "Leeds United vs Tottenham Hotspur - English Premier League 2026/2027"
	insert("bein-mena", "beIN SPORTS 1", leeds, "English Premier League", true, now.Add(-10*time.Minute), now.Add(2*time.Hour), now)
	insert("bein-mena", "beIN SPORTS 1", "Ligue 1 Show - 2026/2027", "French League - Ligue 1", false, now.Add(2*time.Hour), now.Add(3*time.Hour), now)
	insert("bein-mena", "beIN SPORTS 4K", leeds, "English Premier League", true, now.Add(-10*time.Minute), now.Add(2*time.Hour), now)
	insert("bein-mena", "beIN SPORTS XTRA 3", "Melbourne City vs Beijing Guoan - AFC Champions League Elite", "AFC Champions League", true, now.Add(3*time.Hour), now.Add(5*time.Hour), now)
	insert("bein-mena", "Alkass 3", "Al Sadd vs Al Gharafa - QSL", "Sports General", true, now.Add(time.Hour), now.Add(3*time.Hour), now)
	// A source the worker stopped refreshing is ignored.
	insert("stale", "beIN SPORTS 3", "Old Match vs Older Match", "", true, now.Add(-time.Hour), now.Add(time.Hour), now.Add(-72*time.Hour))
	for _, row := range []struct {
		id, league, home, away string
		kickoff                time.Time
	}{
		{"bbc:leeds", "Premier League", "Leeds United", "Tottenham Hotspur", now.Add(5 * time.Minute)},
		{"bbc:forest", "Premier League", "Nottingham Forest", "Manchester City", now},
	} {
		if _, err := store.db.Exec(`INSERT INTO football_fixtures(id, source, source_event_id, league, kickoff_at,
			home_team, away_team, broadcaster, channel_id, channel_remote_id, source_url, observed_at)
			VALUES(?, 'bbc', ?, ?, ?, ?, ?, 'BBC', '', '', 'https://example.invalid', ?)`,
			row.id, row.id, row.league, row.kickoff.UnixMilli(), row.home, row.away, now.UnixMilli()); err != nil {
			t.Fatal(err)
		}
	}
	return sportsTestFixture{providerGuideFixture: fixture, now: now}
}

func TestSportsGuideAnswersNowNextAndProgramsForLinkedChannels(t *testing.T) {
	fixture := newSportsTestFixture(t)
	recorder, payload := readNowNext(t, fixture.service, "1:live:501", "1:live:502", "1:live:504", "1:live:505", "1:live:506", "1:live:507", "1:live:508")
	if recorder.Code != http.StatusOK {
		t.Fatalf("now-next = %d %s", recorder.Code, recorder.Body.String())
	}
	got := make([]string, 0, len(payload.Items))
	for _, item := range payload.Items {
		got = append(got, item.MediaID+"="+programTitle(item.Now)+"/"+programTitle(item.Next))
	}
	want := []string{
		"1:live:501=Leeds United vs Tottenham Hotspur/Ligue 1 Show",
		// The broadcaster's schedule replaces the provider's late listing.
		"1:live:502=Leeds United vs Tottenham Hotspur/Ligue 1 Show",
		"1:live:504=Leeds United vs Tottenham Hotspur/-",
		"1:live:507=-/Al Sadd vs Al Gharafa",
		"1:live:508=English edition bulletin/-",
	}
	if strings.Join(got, ",") != strings.Join(want, ",") {
		t.Fatalf("now-next = %v\nwant %v", got, want)
	}
	if now := payload.Items[0].Now; now.Description != "Live · English Premier League 2026/2027" || !now.NowPlaying {
		t.Fatalf("live programme = %+v", now)
	}

	programs := httptest.NewRecorder()
	fixture.service.Routes().ServeHTTP(programs, authenticatedRequest(http.MethodGet, "/v1/media/1:live:502/programs", ""))
	var listing ListResponse[Program]
	if programs.Code != http.StatusOK || json.Unmarshal(programs.Body.Bytes(), &listing) != nil {
		t.Fatalf("programs = %d %s", programs.Code, programs.Body.String())
	}
	if programs.Header().Get(epgCacheHeader) != sportsGuideCacheHeader || len(listing.Items) != 2 ||
		listing.Items[0].Title != "Leeds United vs Tottenham Hotspur" || !listing.Items[0].HasArchive ||
		listing.Items[1].HasArchive || listing.Items[0].EPGChannelID != "beINSports1.qa" {
		t.Fatalf("programs = %s %+v", programs.Header().Get(epgCacheHeader), listing.Items)
	}
	if hits := fixture.upstream.epgHits.Load(); hits != 0 {
		t.Fatalf("linked channel called the provider EPG %d times", hits)
	}
}

func readSportsEvents(t *testing.T, service *Service, query string) SportsEventsResponse {
	t.Helper()
	recorder := httptest.NewRecorder()
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/sports/events"+query, ""))
	var payload SportsEventsResponse
	if recorder.Code != http.StatusOK || json.Unmarshal(recorder.Body.Bytes(), &payload) != nil {
		t.Fatalf("sports events = %d %s", recorder.Code, recorder.Body.String())
	}
	return payload
}

func TestSportsEventsMergeBroadcastsWithFixturesAndRankChannels(t *testing.T) {
	fixture := newSportsTestFixture(t)
	payload := readSportsEvents(t, fixture.service, "")
	var got []string
	for _, event := range payload.Items {
		var channels []string
		for _, channel := range event.Channels {
			channels = append(channels, strings.TrimPrefix(channel.ChannelID, "1:live:")+":"+channel.MatchSource)
		}
		got = append(got, fmt.Sprintf("%s|%s|%s|%t|%s", event.Status, event.Title, event.Competition, event.Major, strings.Join(channels, ",")))
	}
	want := []string{
		// Sky's "Live SNF" names the teams only in its description.
		"LIVE|Nottingham Forest v Manchester City|Premier League|true|401:GUIDE",
		// One beIN SPORTS 1 offer (the catch-up one), then the 4K event channel.
		"UPCOMING|Leeds United v Tottenham Hotspur|Premier League|true|502:SPORTS_GUIDE,504:SPORTS_GUIDE",
		"UPCOMING|Al Sadd vs Al Gharafa|QSL|false|507:SPORTS_GUIDE",
		"UPCOMING|Melbourne City vs Beijing Guoan|AFC Champions League|true|503:SPORTS_GUIDE",
	}
	if strings.Join(got, "\n") != strings.Join(want, "\n") {
		t.Fatalf("events =\n%s\nwant\n%s", strings.Join(got, "\n"), strings.Join(want, "\n"))
	}
	leeds := payload.Items[1]
	if leeds.FixtureID != "bbc:leeds" || leeds.Sport != "football" || leeds.HomeTeam != "Leeds United" ||
		!leeds.StartAt.Equal(fixture.now.Add(5*time.Minute)) || !leeds.EndAt.Equal(fixture.now.Add(2*time.Hour+20*time.Minute)) ||
		!strings.HasPrefix(leeds.ID, "sev_") {
		t.Fatalf("Leeds event = %+v", leeds)
	}
	again := readSportsEvents(t, fixture.service, "")
	if len(again.Items) != len(payload.Items) || again.Items[1].ID != leeds.ID {
		t.Fatalf("event identity changed: %+v", again.Items)
	}
	// A window that ends before anything starts is empty.
	early := readSportsEvents(t, fixture.service, "?from="+fixture.now.Add(-6*time.Hour).Format(time.RFC3339)+
		"&to="+fixture.now.Add(-4*time.Hour).Format(time.RFC3339))
	if len(early.Items) != 0 {
		t.Fatalf("early window = %+v", early.Items)
	}
}

func TestSportsEventsRejectsUnboundedWindowsAndNeedsAuth(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	for _, query := range []string{"?from=yesterday", "?from=2026-11-07T10:00:00Z&to=2026-11-07T09:00:00Z",
		"?from=2026-11-01T00:00:00Z&to=2026-11-20T00:00:00Z"} {
		recorder := httptest.NewRecorder()
		fixture.service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/sports/events"+query, ""))
		if recorder.Code != http.StatusBadRequest {
			t.Errorf("%s = %d", query, recorder.Code)
		}
	}
	recorder := httptest.NewRecorder()
	fixture.service.Routes().ServeHTTP(recorder, httptest.NewRequest(http.MethodGet, "/v1/sports/events", nil))
	if recorder.Code != http.StatusUnauthorized {
		t.Fatalf("unauthenticated = %d", recorder.Code)
	}
	// Without any guide or fixtures the list is empty, not an error.
	if payload := readSportsEvents(t, fixture.service, ""); len(payload.Items) != 0 {
		t.Fatalf("events = %+v", payload.Items)
	}
}

func TestSportsEventCacheHonorsExplicitWindowAndSharesRollingWindow(t *testing.T) {
	f := newSportsTestFixture(t)
	from, to := f.now.Add(-time.Hour), f.now.Add(3*time.Hour)
	list := func(to, now time.Time, rolling bool) []SportsEvent {
		t.Helper()
		items, err := f.service.cachedSportsEvents(t.Context(), from, to, now, rolling)
		if err != nil {
			t.Fatal(err)
		}
		return items
	}
	count := func(items []SportsEvent) int {
		n := 0
		for _, event := range items {
			if strings.Contains(event.Title, "Melbourne City") {
				n++
			}
		}
		return n
	}
	if count(list(to, f.now, false)) != 0 || count(list(to.Add(time.Millisecond), f.now, false)) != 1 {
		t.Fatal("distinct explicit endpoints in the same minute must retain their own broadcasts")
	}
	// The rolling window can cross a minute boundary within its cache lifetime.
	now := f.now.Add(59 * time.Second)
	if count(list(to.Add(time.Millisecond), now, true)) != 1 {
		t.Fatal("rolling window did not populate")
	}
	if _, ok := f.service.sportsEventsCache.get(sportsEventWindow{}, now.Add(2*time.Second)); !ok {
		t.Fatal("rolling window not available across minute boundary")
	}
	if _, ok := f.service.sportsEventsCache.get(sportsEventWindow{}, now.Add(sportsEventsCacheTTL)); ok {
		t.Fatal("expired rolling window returned")
	}
}

func TestSportsListDeadlinesReturnRetryableTimeout(t *testing.T) {
	f := newSportsTestFixture(t)
	ctx, cancel := context.WithDeadline(t.Context(), time.Now().Add(-time.Second))
	defer cancel()
	for _, serve := range []http.HandlerFunc{f.service.sportsEvents, f.service.footballFixtures} {
		recorder := httptest.NewRecorder()
		serve(recorder, httptest.NewRequestWithContext(ctx, http.MethodGet, "/", nil))
		if recorder.Code != http.StatusGatewayTimeout {
			t.Errorf("expired request returned %d", recorder.Code)
		}
	}
}

func TestSportsImplicitEditionScheduleFallback(t *testing.T) {
	f := newSportsTestFixture(t)
	// The offer's XMLTV ID still identifies an audio edition, but the
	// provider only supplies a placeholder for it.
	f.upstream.setGuide(http.StatusOK, xmltvDocument(xmltvProgramme("beINSports1En.qa", "TimeShift 14", f.now.Add(-time.Hour), f.now.Add(time.Hour))))
	if _, err := f.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	const id = "1:live:508"
	check := func(want string) {
		t.Helper()
		snapshot, err := f.service.buildSportsGuide(t.Context(), f.now)
		if err != nil {
			t.Fatal(err)
		}
		item := snapshot.nowNext([]string{id}, f.now)[id]
		if item.Now == nil || item.Now.Title != want {
			t.Fatalf("now = %+v, want %q", item.Now, want)
		}
	}
	check("Leeds United vs Tottenham Hotspur")
	_, err := f.service.store.db.Exec(`INSERT INTO sports_guide_programmes(source, channel_name, regions, start_at, end_at,
		title, competition, live, observed_at) VALUES('test', 'beIN SPORTS 1 English', 'AR', ?, ?, 'English edition sport', '', false, ?)`, f.now.Add(-time.Hour).UnixMilli(), f.now.Add(time.Hour).UnixMilli(), f.now.UnixMilli())
	if err != nil {
		t.Fatal(err)
	}
	check("English edition sport")
}

func TestSpanishListingsKeepOtherEditionsAndRepeatsSeparate(t *testing.T) {
	for _, example := range [][2]string{
		{"M+ LALIGA", "ES: MOVISTAR LALIGA ᴿᴬᵂ"}, {"M+ LALIGA HDR", "ES: MOVISTAR LALIGA ᴴᴰᴿ ( SOLO EVENTOS)"},
		{"DAZN LALIGA", "ES: DAZN LA LIGA ᴴᴰ"},
	} {
		if sportsChannelKey(example[0]) != sportsChannelKey(example[1]) {
			t.Fatal(example)
		}
	}
	for _, name := range []string{"M+ LALIGA 2", "MOVISTAR LALIGA HDR", "DAZN LALIGA", "LALIGA REPLAY 1"} {
		if sportsChannelKey(name) == sportsChannelKey("M+ LALIGA") {
			t.Fatal(name)
		}
	}
	now := time.Now().UTC()
	channel := guideLiveChannel{fixtureLiveChannel: fixtureLiveChannel{ID: "1:live:1", RemoteID: "1", Name: "Movistar LaLiga"}}
	program := sportsBroadcast{title: "Athletic Club vs Real Madrid", text: "Athletic Club vs Real Madrid", competition: "LALIGA EA SPORTS",
		startAt: now.Add(-15 * time.Minute), endAt: now.Add(2 * time.Hour), channels: []guideLiveChannel{channel}, requiresFixture: true, source: fixtureChannelSports}
	fixture := FootballFixture{ID: "f", League: "Spain - Spanish La Liga", HomeTeam: "Athletic Club", AwayTeam: "Real Madrid", KickoffAt: now}
	events := assembleSportsEvents([]FootballFixture{fixture}, []sportsBroadcast{program}, nil, nil, now.Add(-time.Hour), now.Add(3*time.Hour), now)
	if len(events) != 1 || len(events[0].Channels) != 1 {
		t.Fatal(events)
	}
	fixture.KickoffAt = now.Add(-24 * time.Hour)
	events = assembleSportsEvents([]FootballFixture{fixture}, []sportsBroadcast{program}, nil, nil, now.Add(-time.Hour), now.Add(3*time.Hour), now)
	if len(events) != 0 {
		t.Fatal("repeat offered as live", events)
	}
}

func TestSportsEventPicksMeasuredUHDAndKeepsUnmeasuredBroadcasters(t *testing.T) {
	channel := func(id, name string) guideLiveChannel {
		return guideLiveChannel{fixtureLiveChannel: fixtureLiveChannel{ID: id, RemoteID: id, Name: name}}
	}
	draft := &sportsEventDraft{channels: []guideLiveChannel{
		channel("720", "Sky Sports Main Event HD"), channel("2160", "Sky Sports Main Event UHD"), channel("unknown", "Premier Sports 1"), channel("off", "Football HDR"),
	}}
	got := sportsEventChannelList(draft, nil, map[string]int{"2160": 2, "off": -1})
	if len(got) != 2 || got[0].ChannelID != "2160" || got[1].ChannelID != "unknown" {
		t.Fatalf("channels: %+v", got)
	}
}

func TestFallbackBroadcasterGuideExactEditionMatchingAndCollisions(t *testing.T) {
	for _, test := range []struct {
		broadcaster string
		matches     []string
		other       []string
	}{
		{"ITV 4", []string{"UK: ITV 4 ᴴᴰ", "UK: ITV4 ᴴᴰ", "VIP: ITV FOUR ᴿᴬᵂ"},
			[]string{"UK: ITV 4 +1 ᴴᴰ", "UK: ITV4+1", "UK: ITV 1", "UK: ITV 3"}},
		{"Mezzo", []string{"ES: MEZZO ᴴᴰ", "M+: MEZZO FHD"},
			[]string{"ES: MEZZO LIVE ᴴᴰ", "ES: MEZZO LIVE HD"}},
		{"Mezzo Live", []string{"ES: MEZZO LIVE ᴴᴰ", "M+: MEZZO LIVE"},
			[]string{"ES: MEZZO ᴴᴰ", "ES: MEZZO"}},
		{"BBC Radio 1", []string{"UK: BBC RADIO 1 ᴿᴬᵂ"}, []string{"UK: BBC RADIO 1 DANCE", "UK: BBC RADIO 1 ANTHEMS", "UK: BBC RADIO 1XTRA"}},
		{"BBC Radio 4 Extra", []string{"UK: BBC RADIO 4 EXTRA ᴿᴬᵂ"}, []string{"UK: BBC RADIO 4"}},
		{"TV 2000", []string{"IT: TV2000 UHD", "IT: TV 2000 4K"}, []string{"IT: TV 2000 +1", "IT: Radio 2000"}},
		{"MTV", []string{"ES: MTV ᴴᴰ", "UK: MTV 4K"},
			[]string{"ES: MTV LIVE ᴴᴰ", "ES: MTV 80S", "ES: MTV 00S", "UK: MTV LIVE 4K", "UK: MTV BASE", "UK: MTV DANCE", "UK: MTV MUSIC"}},
		{"GOD Channel", []string{"UK: GOD CHANNEL ◉"},
			[]string{"UK: GOD CHANNEL +1", "UK: GOD CHANNEL WEST"}},
		{"Daystar", []string{"UK: DAYSTAR HD ◉"},
			[]string{"UK: DAYSTAR ESPAÑOL", "UK: DAYSTAR EAST"}},
		{"Son Life", []string{"UK: SON LIFE"},
			[]string{"UK: SON LIFE +1", "UK: SON LIFE RADIO"}},
		{"Hobby Maker", []string{"UK: HOBBY MAKER ◉"},
			[]string{"UK: HOBBY MAKER +1", "UK: HOBBY MAKER USA"}},
		{"Discovery History +1", []string{"UK: DISCOVERY HISTORY +1"},
			[]string{"UK: DISCOVERY HISTORY", "UK: DISCOVERY HISTORY ◉"}},
		{"Discovery Turbo +1", []string{"UK: DISCOVERY TURBO +1 ◉"},
			[]string{"UK: DISCOVERY TURBO", "UK: DISCOVERY TURBO ◉"}},
		{"Investigation Discovery +1", []string{"UK: INVESTIGATION DISCOVERY +1 ◉"},
			[]string{"UK: INVESTIGATION DISCOVERY ◉"}},
		{"Food Network +1", []string{"UK: FOOD NETWORK +1 ◉"},
			[]string{"UK: FOOD NETWORK", "UK: FOOD NETWORK ◉"}},
		{"Sky News", []string{"UK: SKY NEWS ᴴᴰ"},
			[]string{"UK: SKY SPORTS NEWS ᴴᴰ"}},
		{"BBC Three", []string{"UK: BBC THREE ᴴᴰ", "UK: BBC 3 ᴴᴰ", "UK: BBC3 HD"},
			[]string{"UK: BBC THREE / CBBC ᴴᴰ", "UK: BBC FOUR ᴴᴰ", "UK: BBC THREE (24/7)"}},
		{"Al Jazeera English", []string{"UK: AL JAZEERA ENGLISH ᴴᴰ", "UK: AL JAZEERA EN ᴴᴰ", "UK: AL JAZEERA ENG"},
			[]string{"UK: AL JAZEERA ᴴᴰ", "UK: AL JAZEERA ARABIC ᴴᴰ", "UK: AL JAZEERA MUBASHER"}},
		{"La 1", []string{"ES: LA 1 ᴴᴰ", "ES: LA 1 4K UHD", "ES: LA1 HD"},
			[]string{"ES: LA 1 CANARIAS ᴴᴰ", "ES: LA 2 ᴴᴰ"}},
	} {
		want := fallbackChannelKey(test.broadcaster, false)
		if want == "" {
			t.Fatalf("%q produced empty key", test.broadcaster)
		}
		for _, name := range test.matches {
			if got := fallbackChannelKey(name, true); got != want {
				t.Errorf("%q key %q, want %q (%s)", name, got, want, test.broadcaster)
			}
		}
		for _, name := range test.other {
			if got := fallbackChannelKey(name, true); got == want {
				t.Errorf("%q collided with %s (%q)", name, test.broadcaster, got)
			}
		}
	}

	wanted := map[string]struct{}{
		fallbackGuideLinkKey("UK", fallbackChannelKey("MTV", false)):                {},
		fallbackGuideLinkKey("UK", fallbackChannelKey("France 24", false)):          {},
		fallbackGuideLinkKey("UK", fallbackChannelKey("Food Network +1", false)):    {},
		fallbackGuideLinkKey("UK", fallbackChannelKey("Al Jazeera English", false)): {},
		fallbackGuideLinkKey("ES", fallbackChannelKey("Nickelodeon", false)):        {},
	}
	if link, check := fallbackMediaLink("UK| GENERAL", "UK: FRANCE 24 ᴴᴰ", "", wanted); link == "" || check {
		t.Fatalf("unguided UK France 24 = %q, %v", link, check)
	}
	if link, check := fallbackMediaLink("UK| GENERAL", "UK: FRANCE 24 ᴴᴰ", "France24En.uk", wanted); link == "" || !check {
		t.Fatalf("English-tagged UK France 24 = %q, %v", link, check)
	}
	if link, _ := fallbackMediaLink("UK| GENERAL", "UK: FRANCE 24 ᴴᴰ", "France24Fr.fr", wanted); link != "" {
		t.Fatalf("French-tagged France 24 must not use UK English schedule: %q", link)
	}
	if link, _ := fallbackMediaLink("UK| GENERAL", "UK: AL JAZEERA ᴴᴰ", "", wanted); link != "" {
		t.Fatalf("unqualified Al Jazeera must not use English schedule: %q", link)
	}
	if link, check := fallbackMediaLink("UK| GENERAL", "UK: AL JAZEERA ᴴᴰ", "AlJazeeraEn.uk", wanted); link == "" || !check {
		t.Fatalf("English-tagged Al Jazeera = %q, %v", link, check)
	}
	if link, _ := fallbackMediaLink("UK| GENERAL", "UK: NICKELODEON ᴴᴰ", "", wanted); link != "" {
		t.Fatalf("ES Nickelodeon crossed into UK: %q", link)
	}
	if link, check := fallbackMediaLink("UK| GENERAL", "UK: MTV 4K", "", wanted); link == "" || check {
		t.Fatalf("guide-less UK MTV = %q, %v", link, check)
	}
	if link, _ := fallbackMediaLink("ES| GENERAL", "ES: MTV HD", "", wanted); link != "" {
		t.Fatalf("UK MTV crossed into ES: %q", link)
	}
	if link, _ := fallbackMediaLink("IE| GENERAL", "IE: FOOD NETWORK +1 ◉", "", wanted); link != "" {
		t.Fatalf("UK Food Network +1 crossed into IE: %q", link)
	}
}

func TestFallbackBroadcasterGuidePrecedenceIsolationAndPublisherIDs(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	store := fixture.service.store
	now := time.Now().UTC().Truncate(time.Minute)
	categories := []Category{
		{RemoteID: "uk-news", Name: "UK| NEWS", Type: ContentLive, SortOrder: 1},
		{RemoteID: "uk-ent", Name: "UK| ENTERTAINMENT", Type: ContentLive, SortOrder: 2},
		{RemoteID: "uk-doc", Name: "UK| DOCUMENTARY", Type: ContentLive, SortOrder: 3},
		{RemoteID: "uk-sport", Name: "UK| SPORT", Type: ContentLive, SortOrder: 4},
		{RemoteID: "es-music", Name: "ES| MUSIC", Type: ContentLive, SortOrder: 5},
		{RemoteID: "es-kids", Name: "ES| KIDS", Type: ContentLive, SortOrder: 6},
		{RemoteID: "uk-kids", Name: "UK| KIDS", Type: ContentLive, SortOrder: 7},
		{RemoteID: "uk-general", Name: "UK| GENERAL ᴴᴰ/ᴿᴬᵂ", Type: ContentLive, SortOrder: 8},
	}
	live := func(remote, category, name, guide string) Media {
		return Media{ID: "1:live:" + remote, RemoteID: remote, Type: ContentLive, CategoryRemoteID: category, Name: name,
			StreamURL: "http://media.invalid/live/" + remote + ".ts", EPGChannelID: guide}
	}
	placeholderCatchup := live("703", "uk-ent", "UK: SKY WITNESS ᴴᴰ", "skywitness.uk")
	placeholderCatchup.HasCatchup, placeholderCatchup.CatchupDays = true, 3
	items := []Media{
		live("701", "uk-news", "UK: BBC PARLIAMENT ᴴᴰ", ""),
		live("702", "uk-doc", "UK: SKY NATURE ᴴᴰ", "skynature.uk"),
		live("712", "uk-doc", "UK: SKY NATURE 4K", ""),
		placeholderCatchup,
		live("704", "uk-ent", "UK: ITV4 ᴴᴰ", "itv4.uk"),
		live("705", "uk-ent", "UK: ITV 4 +1 ᴴᴰ", ""),
		live("706", "es-music", "ES: MEZZO ᴴᴰ", ""),
		live("707", "es-music", "ES: MEZZO LIVE ᴴᴰ", ""),
		live("708", "uk-sport", "UK: SKY SPORTS MAIN EVENT ᴴᴰ", ""),
		live("709", "es-kids", "ES: NICKELODEON ᴴᴰ", ""),
		live("710", "uk-kids", "UK: NICKELODEON ᴴᴰ", ""),
		live("711", "uk-ent", "UK: SKY WITNESS +1 ᴴᴰ", ""),
		live("713", "uk-general", "UK: FOOD NETWORK +1 ◉", ""),
		live("714", "uk-general", "UK: FOOD NETWORK ◉", "FoodNetwork.uk"),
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
	if _, err := store.db.Exec(`UPDATE categories SET group_id='sports', group_name='Sports', group_sort_order=10 WHERE remote_id='uk-sport'`); err != nil {
		t.Fatal(err)
	}
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("skynature.uk", "Provider Wild Isles", now.Add(-20*time.Minute), now.Add(40*time.Minute)),
		xmltvProgramme("FoodNetwork.uk", "Provider Food Network programme", now.Add(-20*time.Minute), now.Add(40*time.Minute)),
		xmltvProgramme("skywitness.uk", "TimeShift 10", now.Add(-2*time.Hour), now.Add(-time.Hour)),
		xmltvProgramme("skywitness.uk", "TimeShift 11", now.Add(-20*time.Minute), now.Add(40*time.Minute)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "startup"); err != nil {
		t.Fatal(err)
	}
	insert := func(source, channel, regions, title, competition string, liveFlag, fallback bool, start, end time.Time) {
		t.Helper()
		if _, err := store.db.Exec(`INSERT INTO sports_guide_programmes(source, channel_name, regions, start_at, end_at,
			title, competition, live, fallback, observed_at) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
			source, channel, regions, start.UnixMilli(), end.UnixMilli(), title, competition, liveFlag, fallback, now.UnixMilli()); err != nil {
			t.Fatal(err)
		}
	}
	start, end := now.Add(-15*time.Minute), now.Add(45*time.Minute)
	nextEnd := now.Add(105 * time.Minute)
	insert("sky-uk-news", "BBC Parliament", "UK", "Scottish Parliament - Prison Service Culture Report", "", false, true, start, end)
	insert("sky-uk-news", "BBC Parliament", "UK", "Prime Minister's Questions", "", false, true, end, nextEnd)
	insert("sky-uk-factual-kids", "Sky Nature", "UK", "Fallback Planet Weird", "", false, true, start, end)
	insert("sky-uk-entertainment", "Sky Witness", "UK", "The Rookie", "", false, true, start, end)
	// Even with live=true and a football fixture title/competition, fallback rows must never enter /v1/sports/events.
	insert("sky-uk-entertainment", "ITV 4", "UK", "Athletic Club vs Real Madrid", "LALIGA EA SPORTS", true, true, start, end)
	insert("sky-uk-entertainment", "Sky Witness +1", "UK", "The Rookie Delayed", "", false, true, start, end)
	insert("sky-uk-factual-plus-one", "Food Network +1", "UK", "The Great British Bake Off", "", false, true, start, end)
	insert("movistar-mezzo", "Mezzo", "ES", "Gauthier Dance - Poppea", "", false, true, start, end)
	insert("movistar-mezzo-live", "Mezzo Live", "ES", "Puccini: Il Trittico - Bruselas", "", false, true, start, end)
	// Alphabetically earlier fallback source must lose to authoritative sports source.
	insert("aaa-fallback", "Sky Sports Main Event", "UK", "Fallback Override Attempt", "", false, true, start, end)
	insert("sky-uk", "Sky Sports Main Event", "UK", "Official Sky Sports Match", "Premier League", true, false, start, end)
	// Same channel name across two publishers in two markets keeps distinct IDs.
	insert("movistar-nickelodeon", "Nickelodeon", "ES", "Bob Esponja", "", false, true, start, end)
	insert("sky-uk-kids-test", "Nickelodeon", "UK", "SpongeBob UK", "", false, true, start, end)
	if _, err := store.db.Exec(`INSERT INTO football_fixtures(id, source, source_event_id, league, kickoff_at,
		home_team, away_team, broadcaster, channel_id, channel_remote_id, source_url, observed_at)
		VALUES('bbc:m1', 'bbc', 'm1', 'Spain - Spanish La Liga', ?, 'Athletic Club', 'Real Madrid', 'BBC', '', '', 'https://example.invalid', ?)`,
		now.UnixMilli(), now.UnixMilli()); err != nil {
		t.Fatal(err)
	}

	recorder, nn := readNowNext(t, fixture.service, "1:live:701", "1:live:702", "1:live:703", "1:live:704", "1:live:705", "1:live:706", "1:live:707", "1:live:708", "1:live:709", "1:live:710", "1:live:711", "1:live:713", "1:live:714")
	if recorder.Code != http.StatusOK {
		t.Fatalf("now-next = %d %s", recorder.Code, recorder.Body.String())
	}
	// A measured sibling can tune without XMLTV while its regional group keeps
	// the provider's programme from a different copy.
	if !fixture.service.sportsGuide(t.Context(), now).isFallback("1:live:712") {
		t.Fatal("guide-less Sky Nature copy missing its broadcaster link")
	}
	group := &liveDirectoryChannel{GuideStreamID: "1:live:702"}
	groups := fixture.service.liveDirectoryNowNext(t.Context(), []liveDirectoryPick{{channel: group}}, [][]string{{"1:live:712"}})
	if got := programTitle(groups[0].Now); got != "Provider Wild Isles" {
		t.Fatalf("programme for grouped guide-less copy = %q", got)
	}
	byID := make(map[string]NowNextItem, len(nn.Items))
	for _, item := range nn.Items {
		byID[item.MediaID] = item
	}
	for id, wantTitle := range map[string]string{
		"1:live:701": "Scottish Parliament - Prison Service Culture Report",
		"1:live:702": "Provider Wild Isles", // good XMLTV preserved
		"1:live:703": "The Rookie",          // TimeShift placeholders replaced
		"1:live:704": "Athletic Club vs Real Madrid",
		"1:live:706": "Gauthier Dance - Poppea",
		"1:live:707": "Puccini: Il Trittico - Bruselas",
		"1:live:708": "Official Sky Sports Match", // sports override beats aaa-fallback
		"1:live:709": "Bob Esponja",
		"1:live:710": "SpongeBob UK",
		"1:live:711": "The Rookie Delayed",
		"1:live:713": "The Great British Bake Off",
		"1:live:714": "Provider Food Network programme",
	} {
		item, ok := byID[id]
		if !ok || item.Now == nil || item.Now.Title != wantTitle {
			t.Errorf("%s now = %+v, want %q", id, item.Now, wantTitle)
		}
	}
	if _, shifted := byID["1:live:705"]; shifted {
		t.Fatalf("ITV 4 +1 unexpectedly inherited base ITV 4 fallback: %+v", byID["1:live:705"])
	}
	if !byID["1:live:711"].Now.StartAt.Equal(start) {
		t.Fatalf("explicit +1 fallback service was double-shifted: got %v, want %v", byID["1:live:711"].Now.StartAt, start)
	}
	if p := byID["1:live:713"].Now; p == nil || p.StartAt == nil || !p.StartAt.Equal(start) || p.EPGChannelID != "broadcaster:sky-uk-factual-plus-one:Food Network +1" {
		t.Fatalf("Food Network +1 now = %+v, want Sky's delayed service at %v", p, start)
	}
	if byID["1:live:701"].Now.Description != "" {
		t.Fatalf("fallback title with hyphen was split: %+v", byID["1:live:701"].Now)
	}
	if byID["1:live:709"].Now.EPGChannelID == byID["1:live:710"].Now.EPGChannelID ||
		byID["1:live:709"].Now.ID == byID["1:live:710"].Now.ID ||
		byID["1:live:709"].Now.EPGChannelID != "broadcaster:movistar-nickelodeon:Nickelodeon" ||
		byID["1:live:710"].Now.EPGChannelID != "broadcaster:sky-uk-kids-test:Nickelodeon" {
		t.Fatalf("publisher IDs not scoped: es=%+v uk=%+v", byID["1:live:709"].Now, byID["1:live:710"].Now)
	}

	readPrograms := func(id string) (string, []Program) {
		t.Helper()
		rec := httptest.NewRecorder()
		fixture.service.Routes().ServeHTTP(rec, authenticatedRequest(http.MethodGet, "/v1/media/"+id+"/programs", ""))
		var list ListResponse[Program]
		if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &list) != nil {
			t.Fatalf("programs %s = %d %s", id, rec.Code, rec.Body.String())
		}
		return rec.Header().Get(epgCacheHeader), list.Items
	}
	if hdr, progs := readPrograms("1:live:701"); hdr != broadcasterGuideCacheHeader || len(progs) != 2 || progs[0].Title != "Scottish Parliament - Prison Service Culture Report" {
		t.Fatalf("701 = %q %+v", hdr, progs)
	}
	if hdr, progs := readPrograms("1:live:702"); hdr != guideCacheHeaderValue || len(progs) != 1 || progs[0].Title != "Provider Wild Isles" {
		t.Fatalf("702 overwrote XMLTV: %q %+v", hdr, progs)
	}
	if hdr, progs := readPrograms("1:live:703"); hdr != broadcasterGuideCacheHeader || len(progs) != 1 || !progs[0].HasArchive {
		t.Fatalf("703 placeholder catch-up = %q %+v", hdr, progs)
	}
	if hdr, progs := readPrograms("1:live:708"); hdr != sportsGuideCacheHeader || len(progs) != 1 || progs[0].Title != "Official Sky Sports Match" {
		t.Fatalf("708 sports header changed: %q %+v", hdr, progs)
	}
	if hits := fixture.upstream.epgHits.Load(); hits != 0 {
		t.Fatalf("fallback/XMLTV requests hit upstream EPG %d times", hits)
	}

	// Fallback rows never enter /v1/sports/events or attach to football fixtures.
	events := readSportsEvents(t, fixture.service, "")
	for _, ev := range events.Items {
		if ev.FixtureID == "bbc:m1" || strings.Contains(ev.Title, "Athletic Club") {
			t.Fatalf("fallback row leaked into sports events: %+v", ev)
		}
	}

	// When provider XMLTV later begins supplying a channel already cached in
	// sportsGuideCache as fallback, both endpoints prefer the new XMLTV immediately.
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("itv4.uk", "Fresh Provider ITV4 Film", start, end),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "startup"); err != nil {
		t.Fatal(err)
	}
	_, updatedNN := readNowNext(t, fixture.service, "1:live:704")
	if len(updatedNN.Items) != 1 || updatedNN.Items[0].Now == nil || updatedNN.Items[0].Now.Title != "Fresh Provider ITV4 Film" {
		t.Fatalf("now-next kept fallback over fresh XMLTV: %+v", updatedNN.Items)
	}
	if hdr, progs := readPrograms("1:live:704"); hdr != guideCacheHeaderValue || len(progs) != 1 || progs[0].Title != "Fresh Provider ITV4 Film" {
		t.Fatalf("/programs kept fallback over fresh XMLTV: %q %+v", hdr, progs)
	}

	// Without a fresh provider XMLTV guide, fallback serves uncached channels
	// without calling upstream, while a fresh cached real provider listing wins.
	fixture.service.guideStatus.Store(nil)
	if _, err := store.db.Exec(`DELETE FROM epg_guide_state`); err != nil {
		t.Fatal(err)
	}
	if hdr, progs := readPrograms("1:live:701"); hdr != broadcasterGuideCacheHeader || len(progs) != 2 {
		t.Fatalf("701 without XMLTV = %q %+v", hdr, progs)
	}
	cachedMedia, err := store.MediaByID(t.Context(), "1:live:701")
	if err != nil {
		t.Fatal(err)
	}
	fixture.service.epgPrograms.put(
		epgCacheKey{MediaID: cachedMedia.ID, SourceHash: cachedMedia.SourceHash, Source: "short", Limit: 50},
		[]Program{{Title: "Cached Provider Bulletin", StartAt: &start, EndAt: &end}},
		now,
	)
	if hdr, progs := readPrograms("1:live:701"); hdr != "hit" || len(progs) != 1 || progs[0].Title != "Cached Provider Bulletin" {
		t.Fatalf("701 overwrote fresh cached provider listing: %q %+v", hdr, progs)
	}
	if hits := fixture.upstream.epgHits.Load(); hits != 0 {
		t.Fatalf("expected 0 upstream EPG calls, got %d", hits)
	}
}
