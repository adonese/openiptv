package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestGermanFallbackGuideExactEditionMatchingAndCollisions(t *testing.T) {
	for _, test := range []struct {
		broadcaster string
		matches     []string
		other       []string
	}{
		{
			"Radio Bremen",
			[]string{"JOYN: RADIO BREMEN ᴿᴬᵂ", "PRIME: RADIO BREMEN ᴿᴬᵂ", "DE: RADIO BREMEN TV"},
			[]string{"DE: RADIO BREMEN EINS", "JOYN: SAT.1 NIEDERSACHSEN / BREMEN ᴿᴬᵂ"},
		},
		{
			"ARTE",
			[]string{"DE: ARTE HD", "JOYN: ARTE ᴿᴬᵂ", "PRIME: ARTE ᴿᴬᵂ"},
			[]string{"DE: HOME GARTEN TV HD", "DE: RTL Haus & Garten ᴿᴬᵂ", "DE: ARTE +1 HD"},
		},
		{
			"3sat",
			[]string{"DE: 3SAT HD", "JOYN: 3SAT ᴿᴬᵂ", "PRIME: 3SAT ᴿᴬᵂ"},
			[]string{"DE: SAT.1 HD", "DE: SAT.1 GOLD HD"},
		},
		{
			"ARD-alpha",
			[]string{"DE: ARD-ALPHA HD", "JOYN: ARD-ALPHA ᴿᴬᵂ", "PRIME: ARD-ALPHA ᴿᴬᵂ"},
			[]string{"DE: DAS ERSTE HD", "JOYN: ARD PLUS KRIMI ᴿᴬᵂ"},
		},
		{
			"phoenix",
			[]string{"DE: PHOENIX HD", "JOYN: PHOENIX ᴿᴬᵂ", "PRIME: PHOENIX ᴿᴬᵂ"},
			[]string{"DE: PHOENIX HD (LOWBIT)"},
		},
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

	// Guard rail: ARD's ONE folds to "1" and collides with DE: UHD1, which is why ONE stays unconfigured.
	if fallbackChannelKey("ONE", false) != fallbackChannelKey("DE: UHD1", true) {
		t.Fatalf("expected ONE and DE: UHD1 key collision guard to hold")
	}

	wanted := map[string]struct{}{
		fallbackGuideLinkKey("DE", fallbackChannelKey("Radio Bremen", false)): {},
		fallbackGuideLinkKey("DE", fallbackChannelKey("ARTE", false)):         {},
	}
	if link, check := fallbackMediaLink("DE| GENERAL", "JOYN: RADIO BREMEN ᴿᴬᵂ", "", wanted); link == "" || check {
		t.Fatalf("unguided DE Radio Bremen = %q, %v", link, check)
	}
	if link, check := fallbackMediaLink("DE| GENERAL", "DE: ARTE HD", "ArteDe.de", wanted); link == "" || !check {
		t.Fatalf("German-tagged DE ARTE = %q, %v", link, check)
	}
	if link, _ := fallbackMediaLink("DE| GENERAL", "DE: ARTE HD", "ArteFr.fr", wanted); link != "" {
		t.Fatalf("French-tagged ARTE must not receive German fallback schedule: %q", link)
	}
	if link, _ := fallbackMediaLink("FR| GENERAL", "FR: ARTE HD", "", wanted); link != "" {
		t.Fatalf("DE ARTE crossed into FR: %q", link)
	}
}

func TestGermanFallbackGuideProtectsXMLTVAndSportsEvents(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	store := fixture.service.store
	now := time.Now().UTC().Truncate(time.Minute)
	categories := []Category{
		{RemoteID: "de-gen", Name: "DE| GENERAL HD/4K", Type: ContentLive, SortOrder: 1},
		{RemoteID: "de-joyn", Name: "DE| JOYN ᴿᴬᵂ", Type: ContentLive, SortOrder: 2},
		{RemoteID: "de-prime", Name: "DE| PRIME ᴿᴬᵂ ⁶⁰ᶠᵖˢ", Type: ContentLive, SortOrder: 3},
		{RemoteID: "de-radio", Name: "DE| RADIO", Type: ContentLive, SortOrder: 5},
		{RemoteID: "fr-gen", Name: "FR| GENERAL", Type: ContentLive, SortOrder: 4},
	}
	live := func(remote, category, name, guide string) Media {
		return Media{
			ID: "1:live:" + remote, RemoteID: remote, Type: ContentLive,
			CategoryRemoteID: category, Name: name,
			StreamURL: "http://media.invalid/live/" + remote + ".ts", EPGChannelID: guide,
		}
	}
	items := []Media{
		live("801", "de-joyn", "JOYN: RADIO BREMEN ᴿᴬᵂ", ""),
		live("802", "de-prime", "PRIME: RADIO BREMEN ᴿᴬᵂ", ""),
		live("803", "de-gen", "DE: RADIO BREMEN TV", ""),
		live("811", "de-radio", "DE: RADIO BREMEN", ""),
		live("804", "de-gen", "DE: ARTE HD", "arte.de"),
		live("805", "de-joyn", "JOYN: ARTE ᴿᴬᵂ", ""),
		live("806", "de-gen", "DE: 3SAT HD", "3sat.de"),
		live("807", "de-prime", "PRIME: ARD-ALPHA ᴿᴬᵂ", ""),
		live("808", "de-joyn", "JOYN: PHOENIX ᴿᴬᵂ", ""),
		live("809", "de-gen", "DE: PHOENIX HD (LOWBIT)", ""),
		live("810", "fr-gen", "FR: ARTE HD", ""),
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
		xmltvProgramme("arte.de", "Provider ARTE Doku", now.Add(-20*time.Minute), now.Add(40*time.Minute)),
		xmltvProgramme("3sat.de", "TimeShift 11", now.Add(-20*time.Minute), now.Add(40*time.Minute)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "startup"); err != nil {
		t.Fatal(err)
	}
	insert := func(channel, title string, liveFlag bool, start, end time.Time) {
		t.Helper()
		if _, err := store.db.Exec(`INSERT INTO sports_guide_programmes(source, channel_name, regions, start_at, end_at,
			title, competition, live, fallback, observed_at) VALUES('ard-de-public', ?, 'DE', ?, ?, ?, '', ?, 1, ?)`,
			channel, start.UnixMilli(), end.UnixMilli(), title, liveFlag, now.UnixMilli()); err != nil {
			t.Fatal(err)
		}
	}
	start, end, nextEnd := now.Add(-15*time.Minute), now.Add(45*time.Minute), now.Add(90*time.Minute)
	insert("Radio Bremen", "buten un binnen | regionalmagazin", false, start, end)
	insert("Radio Bremen", "Helge Schneider - The Klimperclown", false, end, nextEnd)
	insert("ARTE", "Leonardo da Vinci", false, start, end)
	insert("3sat", "Kulturzeit", false, start, end)
	insert("ARD-alpha", "The Day - News in Review", false, start, end)
	// Even with live=true and fixture team names, fallback rows never enter /v1/sports/events.
	insert("phoenix", "Bayern Munich vs Borussia Dortmund", true, start, end)
	if _, err := store.db.Exec(`INSERT INTO football_fixtures(id, source, source_event_id, league, kickoff_at,
		home_team, away_team, broadcaster, channel_id, channel_remote_id, source_url, observed_at)
		VALUES('bbc:de1', 'bbc', 'de1', 'Germany - German Bundesliga', ?, 'Bayern Munich', 'Borussia Dortmund', 'BBC', '', '', 'https://example.invalid', ?)`,
		now.UnixMilli(), now.UnixMilli()); err != nil {
		t.Fatal(err)
	}

	recorder, nn := readNowNext(t, fixture.service, "1:live:801", "1:live:802", "1:live:803", "1:live:804", "1:live:805", "1:live:806", "1:live:807", "1:live:808", "1:live:809", "1:live:810", "1:live:811")
	if recorder.Code != http.StatusOK {
		t.Fatalf("now-next = %d %s", recorder.Code, recorder.Body.String())
	}
	byID := make(map[string]NowNextItem, len(nn.Items))
	for _, item := range nn.Items {
		byID[item.MediaID] = item
	}
	for id, want := range map[string]string{
		"1:live:801": "buten un binnen | regionalmagazin",
		"1:live:802": "buten un binnen | regionalmagazin",
		"1:live:804": "Provider ARTE Doku", // real XMLTV preserved
		"1:live:805": "Leonardo da Vinci",  // unguided Joyn copy filled
		"1:live:806": "Kulturzeit",         // TimeShift placeholder replaced
		"1:live:807": "The Day - News in Review",
		"1:live:808": "Bayern Munich vs Borussia Dortmund",
	} {
		item, ok := byID[id]
		if !ok || item.Now == nil || item.Now.Title != want {
			t.Errorf("%s now = %+v, want %q", id, item.Now, want)
		}
	}
	if byID["1:live:801"].Next == nil || byID["1:live:801"].Next.Title != "Helge Schneider - The Klimperclown" || byID["1:live:801"].Next.Description != "" {
		t.Fatalf("Radio Bremen next title/description altered: %+v", byID["1:live:801"].Next)
	}
	if byID["1:live:801"].Now.EPGChannelID != "broadcaster:ard-de-public:Radio Bremen" {
		t.Fatalf("unexpected EPGChannelID: %q", byID["1:live:801"].Now.EPGChannelID)
	}
	if got := programTitle(byID["1:live:803"].Now); got == "" || got != programTitle(byID["1:live:801"].Now) {
		t.Fatalf("Radio Bremen TV alias programme = %q", got)
	}
	for _, unlinked := range []string{"1:live:811", "1:live:809", "1:live:810"} {
		if item, exists := byID[unlinked]; exists {
			t.Fatalf("%s unexpectedly linked: %+v", unlinked, item)
		}
	}

	// Grouped ARTE keeps DE: ARTE HD's working provider XMLTV over the guide-less copy's fallback.
	group := &liveDirectoryChannel{GuideStreamID: "1:live:804"}
	groups := fixture.service.liveDirectoryNowNext(t.Context(), []liveDirectoryPick{{channel: group}}, [][]string{{"1:live:805"}})
	if got := programTitle(groups[0].Now); got != "Provider ARTE Doku" {
		t.Fatalf("grouped ARTE programme = %q, want provider XMLTV", got)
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
	if hdr, progs := readPrograms("1:live:801"); hdr != broadcasterGuideCacheHeader || len(progs) != 2 || progs[0].Title != "buten un binnen | regionalmagazin" {
		t.Fatalf("801 programs = %q %+v", hdr, progs)
	}
	if hdr, progs := readPrograms("1:live:804"); hdr != guideCacheHeaderValue || len(progs) != 1 || progs[0].Title != "Provider ARTE Doku" {
		t.Fatalf("804 overwrote provider XMLTV: %q %+v", hdr, progs)
	}

	events := readSportsEvents(t, fixture.service, "")
	for _, ev := range events.Items {
		if ev.FixtureID == "bbc:de1" || strings.Contains(ev.Title, "Bayern Munich") {
			t.Fatalf("DE fallback row leaked into /v1/sports/events: %+v", ev)
		}
	}

	// Fresh real XMLTV for 3sat immediately wins over cached fallback.
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("3sat.de", "Fresh Provider nano", start, end),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "startup"); err != nil {
		t.Fatal(err)
	}
	_, updatedNN := readNowNext(t, fixture.service, "1:live:806")
	if len(updatedNN.Items) != 1 || updatedNN.Items[0].Now == nil || updatedNN.Items[0].Now.Title != "Fresh Provider nano" {
		t.Fatalf("3sat now-next kept fallback over fresh XMLTV: %+v", updatedNN.Items)
	}
	if hdr, progs := readPrograms("1:live:806"); hdr != guideCacheHeaderValue || len(progs) != 1 || progs[0].Title != "Fresh Provider nano" {
		t.Fatalf("3sat /programs kept fallback over fresh XMLTV: %q %+v", hdr, progs)
	}
}
