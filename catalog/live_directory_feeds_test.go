package main

import (
	"slices"
	"testing"
	"time"
)

func TestLiveDirectoryFeedBoundaries(t *testing.T) {
	for _, tc := range []struct {
		name, first, second, category, otherCategory, guide, otherGuide, kind, otherKind string
		join                                                                             bool
	}{
		{name: "technical copies", first: "X: Beacon Sports 2 HD", second: "Pack: Beacon Sport 2 FHD BACKUP", join: true},
		{name: "frame rate", first: "X: Beacon Sports 2 50 FPS", second: "Beacon Sport 2 60FPS", join: true},
		{name: "real slot numbers", first: "Box Office 50 4K", second: "Box Office 60 HD"},
		{name: "numbered siblings", first: "Beacon 1", second: "Beacon 2", guide: "bad.shared", otherGuide: "bad.shared"},
		{name: "numbered PPV duplicate", first: "Beacon 7 PPV", second: "Beacon 7 PPV 4K", kind: liveKindUnknown, otherKind: liveKindEvent, join: true},
		{name: "event-only slot", first: "Beacon Sport 1 HD", second: "Beacon Sport 1 (EVENT ONLY)", otherKind: liveKindEvent},
		{name: "timeshift", first: "Beacon Kids", second: "Beacon Kids +1", guide: "kids.xx", otherGuide: "kids.xx"},
		{name: "same offset", first: "Beacon Kids+1 SD", second: "Beacon Kids +1 HEVC", join: true},
		{name: "brand plus", first: "Beacon Sports", second: "Beacon Sports+"},
		{name: "extra", first: "Beacon Extra", second: "Beacon"},
		{name: "kids drama", first: "Beacon Kids", second: "Beacon Drama"},
		{name: "max", first: "Beacon Max", second: "Beacon"},
		{name: "vision", first: "Beacon Vision", second: "Beacon"},
		{name: "technical audio", first: "Beacon Dolby Vision", second: "Beacon Multi Audio", join: true},
		{name: "regional editions", first: "Beacon Midlands", second: "Beacon Wales", guide: "bad.shared", otherGuide: "bad.shared"},
		{name: "central is a channel name", first: "Beacon", second: "Beacon Central"},
		{name: "optional word channel", first: "Beacon", second: "Beacon Channel HD", join: true},
		{name: "east and west", first: "Beacon East", second: "Beacon (West)", category: "US| TV", guide: "east.us", otherGuide: "east.us"},
		{name: "english french", first: "EN: Beacon", second: "FR: Beacon"},
		{name: "french arabic", first: "FR: Beacon", second: "AR: Beacon"},
		{name: "country in category", first: "Canal 7", second: "Canal 7", category: "LA| HONDURAS", otherCategory: "LA| NICARAGUA"},
		{name: "audio in category", first: "Beacon", second: "Beacon", category: "CA| KIDS EN", otherCategory: "CA| KIDS FR"},
		{name: "country in sports collection", first: "IT: Beacon", second: "DE: Beacon", category: "TS| SPORTS"},
		{name: "country regions", first: "Beacon HD", second: "Beacon SD", category: "DE| TV", otherCategory: "FR| TV"},
		{name: "collection copy", first: "Beacon News HD", second: "4K: Beacon News UHD", category: "UK| NEWS", otherCategory: "4K| UHD", join: true},
		{name: "two countries in a quality collection", first: "UK 4K: Beacon", second: "DE 4K: Beacon", category: "4K| UHD"},
		{name: "unrelated collection loop", first: "Home", second: "4K: Home UHD", category: "ASIA| 24/7", otherCategory: "4K| UHD", kind: liveKindLoop, otherKind: liveKindUnknown},
		{name: "different guide territory", first: "Beacon", second: "Beacon HD", guide: "Beacon.uk", otherGuide: "Beacon.ie"},
		{name: "different guide language", first: "Beacon", second: "Beacon HD", guide: "Beacon.qa", otherGuide: "BeaconEn.qa"},
		{name: "case and sports guide aliases", first: "Beacon Sport 1", second: "Beacon Sports 1 HD", guide: "BeaconSport1.uk", otherGuide: "beaconsports1HD.uk", join: true},
		{name: "different guide slot", first: "Beacon", second: "Beacon", guide: "Beacon1.xx", otherGuide: "Beacon2.xx"},
		{name: "guide missing on backup", first: "Beacon", second: "Pack: Beacon Backup", guide: "Beacon.xx", join: true},
		{name: "radio", first: "Beacon", second: "Beacon", otherKind: liveKindRadio},
		{name: "loop", first: "Beacon", second: "Beacon", category: "UK| TV", otherCategory: "UK| 24/7", otherKind: liveKindLoop},
		{name: "duplicate categories", first: "Beacon", second: "Beacon HD", category: "UK| TV", otherCategory: "UK| NEWS", join: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cat := tc.category
			if cat == "" {
				cat = "XX| Fixture"
			}
			other := tc.otherCategory
			if other == "" {
				other = cat
			}
			rows := []liveDirectoryTestInput{
				{id: "a", name: tc.first, category: cat, guide: tc.guide, kind: tc.kind},
				{id: "b", name: tc.second, category: other, guide: tc.otherGuide, kind: tc.otherKind},
			}
			d := buildTestLiveDirectory(rows)
			a, b := d.byMedia["a"], d.byMedia["b"]
			if a == nil || b == nil || (a == b) != tc.join {
				t.Fatalf("expected join=%t, got %v and %v", tc.join, a, b)
			}
			slices.Reverse(rows)
			reversed := buildTestLiveDirectory(rows)
			if a.ID != reversed.byMedia["a"].ID || b.ID != reversed.byMedia["b"].ID || reversed.Version != d.Version {
				t.Fatal("input order changed identity")
			}
			if tc.otherKind == liveKindEvent && !tc.join && slices.Contains(d.channels, b) {
				t.Fatal("isolated slot in browse")
			}
		})
	}
}

func TestLiveDirectoryAmbiguousCopiesCannotBridgeFeeds(t *testing.T) {
	d := buildTestLiveDirectory([]liveDirectoryTestInput{
		{id: "a", name: "Beacon", category: "UK| TV", guide: "edition1.uk"},
		{id: "b", name: "Beacon HD", category: "UK| TV", guide: "edition2.uk"},
		{id: "backup", name: "Beacon Backup", category: "UK| TV"},
	})
	if len(d.channels) != 3 || d.byMedia["backup"].GuideStreamID != "" {
		t.Fatal("unidentified backup acquired another edition's guide")
	}
}

func TestLiveDirectoryNamedEditionsAndGuide(t *testing.T) {
	rows := []liveDirectoryTestInput{
		{id: "east", name: "Beacon East HD", category: "US| TV", guide: "BeaconEast.us"},
		{id: "west", name: "Beacon (West) HD", category: "US| TV", guide: "BeaconWest.us"},
		{id: "generic", name: "UK: BBC 2 HD", category: "UK| TV", guide: "BBC2.uk"},
		{id: "wales", name: "UK: BBC Two Wales", category: "UK| TV", guide: "BBCTwoWales.uk"},
		{id: "regional-guide", name: "UK: BBC 2 4K", category: "UK| TV", guide: "BBCTwoWales.uk"},
	}
	d := buildTestLiveDirectory(rows)
	for id, want := range map[string]string{"east": "Beacon (East)", "west": "Beacon (West)", "generic": "BBC Two", "wales": "BBC Two Wales", "regional-guide": "BBC Two Wales"} {
		if g := d.byMedia[id]; g.Name != want || d.byMedia[g.GuideStreamID] != g {
			t.Errorf("%s: %+v", id, g)
		}
	}
	for _, tc := range []struct {
		name, guide string
		valid       bool
	}{
		{"BBC One Wales HD", "BBCOneNorthWest.uk", false}, {"BBC One London", "BBCOneOxford.uk", false},
		{"BBC One NI", "BBC1.uk", false}, {"BBC Two Scotland", "BBC2.uk", false},
		{"BBC One East Midlands HD", "BBCOneEastMidland.uk", true}, {"BBC One NI", "BBC1NorthernIreland.uk", true},
		{"UK: BBC Two Wales", "BBCTwoWales.uk", true}, {"Beacon West HD", "Beacon.us", true},
		{"Beacon (West)", "BeaconEast.us", false}, {"Beacon West HD", "BeaconWest.us", true},
	} {
		m := Media{Name: tc.name, EPGChannelID: tc.guide}
		now := time.Now().UTC()
		sc := guideChannelSchedule{media: m, programmes: []guideProgramme{{StartAt: now.Add(-time.Minute), EndAt: now.Add(time.Minute), Title: "Fixture bulletin"}}}
		_, ok := nowNextFor(sc, now)
		if valid := guideChannelKey(m) != ""; valid != tc.valid || ok != tc.valid {
			t.Errorf("%s / %s: guide=%t nowNext=%t, want %t", tc.name, tc.guide, valid, ok, tc.valid)
		}
	}
}

func TestSportsScheduleRespectsImplicitAudioEdition(t *testing.T) {
	key := func(name string) string { return sportsGuideLinkKey("XX", sportsChannelKey(name)) }
	base, edition := key("Beacon Sport 1"), key("Beacon Sport 1 English")
	wanted := map[string]struct{}{base: {}, edition: {}}
	for _, tc := range []struct{ name, guide, link string }{
		{"Beacon Sports 1 HD", "BeaconSports1En.xx", edition},
		{"Beacon Sport 1", "BeaconSport1.xx", base},
	} {
		if link, check := sportsMediaLink("XX", tc.name, tc.guide, wanted); link != tc.link || check {
			t.Errorf("%s: got %q (check XMLTV %v)", tc.guide, link, check)
		}
	}
	delete(wanted, edition)
	if link, check := sportsMediaLink("XX", "Beacon Sports 1", "BeaconSports1En.xx", wanted); link != base || !check {
		t.Fatal("implicit edition must check its own XMLTV before falling back")
	}
	if link, _ := sportsMediaLink("XX", "Beacon Sport 1 English", "", wanted); link != "" {
		t.Fatal("explicitly named edition borrowed a base schedule")
	}
}

func TestLiveDirectorySplitKeepsBaseIDAndName(t *testing.T) {
	for _, tc := range []struct {
		name   string
		region string
		rows   []liveDirectoryTestInput
	}{
		{"radio and loop", "UK", []liveDirectoryTestInput{
			{id: "base", name: "Beacon HD", category: "UK| TV"},
			{id: "radio", name: "Beacon", category: "UK| RADIO", kind: liveKindRadio},
			{id: "loop", name: "Beacon", category: "UK| 24/7", kind: liveKindLoop},
		}},
		{"base guide", "UK", []liveDirectoryTestInput{
			{id: "base", name: "Beacon", category: "UK| TV", guide: "Beacon.uk"},
			{id: "foreign", name: "Beacon HD", category: "UK| TV", guide: "BeaconWest.uk"},
		}},
		{"largest labelled market", "LA", []liveDirectoryTestInput{
			{id: "base", name: "Beacon", category: "LA| URUGUAY"},
			{id: "copy", name: "Beacon HD", category: "LA| URUGUAY"},
			{id: "other", name: "Beacon", category: "LA| ECUADOR"},
		}},
		{"tied labelled markets", "LA", []liveDirectoryTestInput{
			{id: "base", name: "Beacon", category: "LA| ECUADOR"},
			{id: "other", name: "Beacon", category: "LA| URUGUAY"},
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			id := liveDirectoryChannelID(1, tc.region, "beacon")
			for range 2 {
				d := buildTestLiveDirectory(tc.rows)
				if tc.name == "radio and loop" && d.byID[liveDirectoryChannelID(1, "UK", "beacon\x00\x00TV")] != d.byMedia["base"] {
					t.Fatal("previous split ID does not open the same TV feed")
				}
				if g := d.byMedia["base"]; g == nil || g.Name != "Beacon" || g.ID != id || d.byID[id] != g {
					t.Fatalf("base = %+v", g)
				}
				for _, r := range tc.rows {
					if r.id != "base" && r.id != "copy" && (d.byMedia[r.id].ID == id || d.byMedia[r.id].Name == "Beacon") {
						t.Fatalf("missing variant identity for %s", r.id)
					}
				}
				slices.Reverse(tc.rows)
			}
		})
	}
}

func TestLiveDirectoryPreviousSpellingsResolveToOneCurrentTile(t *testing.T) {
	d := buildTestLiveDirectory([]liveDirectoryTestInput{
		{id: "a", name: "BBC Parliament", category: "UK| TV"},
		{id: "b", name: "BBC One Scotland", category: "UK| TV"},
		{id: "c", name: "Beacon Vision", category: "UK| TV"},
		{id: "s50", name: "Slot 50", category: "UK| TV"},
		{id: "s60", name: "Slot 60", category: "UK| TV"},
		{id: "real", name: "Radio", category: "UK| TV"},
		{id: "long", name: "Radio Vision", category: "UK| TV"},
	})
	for key, media := range map[string]string{"bbc parlament": "a", "bbc 1 scot": "b", "beacon": "c", "radio": "real"} {
		if ch := d.byID[liveDirectoryChannelID(1, "UK", key)]; ch != d.byMedia[media] {
			t.Errorf("alias %q returned %+v", key, ch)
		}
	}
	if d.byID[liveDirectoryChannelID(1, "UK", "slot")] != nil || len(d.channels) != 7 {
		t.Fatal("ambiguous alias or duplicate browse row")
	}
}

func TestBBCNationalDefaultIsProviderLocal(t *testing.T) {
	var rows []liveKindInput
	kinds := map[string]liveKindDecision{}
	for _, r := range []struct {
		provider        int64
		id, name, guide string
	}{
		{1, "only", "BBC One HD", "BBCOneLondon.uk"}, {1, "london", "BBC One London", "BBCOneLondon.uk"},
		{2, "plain", "BBC One HD", "BBC1.uk"}, {2, "alternate", "BBC One HD", "BBCOneLondon.uk"},
		{1, "wrong-brand", "BBC Two HD", "BBC1.uk"},
	} {
		rows = append(rows, liveKindInput{ProviderID: r.provider, MediaID: r.id, Name: r.name, Category: "UK| TV", GuideKey: r.guide})
		kinds[r.id] = liveKindDecision{Kind: liveKindLinear}
	}
	d := buildLiveDirectory(rows, kinds, nil, time.Now())
	for id, want := range map[string]string{"only": "BBC One", "london": "BBC One London", "plain": "BBC One", "alternate": "BBC One London"} {
		if g := d.byMedia[id]; g.Name != want || g.GuideStreamID != id {
			t.Fatalf("%s = %+v", id, g)
		}
	}
}

func TestCoastGuideRequiresContradictoryEvidence(t *testing.T) {
	rows := []liveDirectoryTestInput{
		{id: "east", name: "Beacon East", category: "US| TV", guide: "Beacon.us", varied: true},
		{id: "west", name: "Beacon West HD", category: "US| TV", guide: "Beacon.us", varied: true},
		{id: "regional", name: "Beacon Sports West", category: "US| TV", guide: "RegionalNetwork.us", varied: true},
	}
	s := new(Service)
	for _, withWest := range []bool{false, true} {
		if withWest {
			rows = append(rows, liveDirectoryTestInput{id: "west-guide", name: "Beacon West", category: "US| TV", guide: "BeaconW.us", varied: true})
		}
		d := buildTestLiveDirectory(rows)
		s.liveDirectory.Store(d)
		want := "west"
		if withWest {
			want = "west-guide"
		}
		if d.byMedia["east"].GuideStreamID != "east" || d.byMedia["west"].GuideStreamID != want || d.byMedia["regional"].GuideStreamID != "regional" {
			t.Fatal("incorrect edition guide selection")
		}
		if s.conflictingCoastGuide(Media{ID: "west", EPGChannelID: "Beacon.us"}) != withWest || s.conflictingCoastGuide(Media{ID: "west", EPGChannelID: "BeaconW.us"}) {
			t.Fatal("unexpected per-media guide suppression")
		}
	}
}

func TestCoastGuidesForProgramsAndNowNext(t *testing.T) {
	f := newProviderGuideFixture(t)
	rows := []liveDirectoryTestInput{
		{id: f.plain.ID, name: "Beacon East", guide: "Beacon.us", category: "US| TV"},
		{id: f.catchup.ID, name: "Beacon West HD", guide: "Beacon.us", category: "US| TV"},
		{id: f.noGuide.ID, name: "Beacon West SD", guide: "BeaconWest.us", category: "US| TV"},
	}
	for _, r := range rows {
		if _, err := f.service.store.db.Exec("UPDATE media SET name=?,epg_channel_id=?,has_catchup=0 WHERE id=?", r.name, r.guide, r.id); err != nil {
			t.Fatal(err)
		}
	}
	now := time.Now().UTC()
	f.upstream.setGuide(200, xmltvDocument(
		xmltvProgramme("Beacon.us", "National bulletin", now.Add(-time.Hour), now.Add(time.Hour)),
		xmltvProgramme("BeaconWest.us", "Pacific bulletin", now.Add(-time.Hour), now.Add(time.Hour)),
	))
	// The cases below supply their own directories. The startup import leaves
	// classification to its caller, so a background refresh cannot replace them.
	if _, err := f.service.RefreshGuide(t.Context(), "startup"); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		rows []liveDirectoryTestInput
		west string
	}{
		{rows[:2], "National bulletin"}, {rows, ""},
	} {
		f.service.liveDirectory.Store(buildTestLiveDirectory(tc.rows))
		res, payload := readNowNext(t, f.service, f.plain.ID, f.catchup.ID, f.noGuide.ID)
		if res.Code != 200 {
			t.Fatal(res.Code)
		}
		on := map[string]string{}
		for _, item := range payload.Items {
			if item.Now != nil {
				on[item.MediaID] = item.Now.Title
			}
		}
		for id, title := range map[string]string{f.plain.ID: "National bulletin", f.catchup.ID: tc.west, f.noGuide.ID: "Pacific bulletin"} {
			res, programs := readEPGPrograms(t, f.service, id, "")
			got := ""
			if len(programs) > 0 {
				got = programs[0].Title
			}
			if res.Code != 200 || on[id] != title || got != title {
				t.Fatalf("%s: programs=%q now=%q, want %q", id, got, on[id], title)
			}
		}
	}
}
