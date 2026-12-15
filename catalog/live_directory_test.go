package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestLiveDirectoryCleanNames(t *testing.T) {
	for raw, want := range map[string]string{
		"UK: SKY SPORTS MAIN EVENTS ᴴᴰ ◉":       "Sky Sports Main Events",
		"VIP: SKY SPORTS MAIN EVENT ⁴ᵏ & ³⁸⁴⁰ᴾ": "Sky Sports Main Event",
		"FR: beIN SP⚽RTS 1 HD":                  "beIN Sports 1",
		"AR: beIN SP⚽RTS 2 ᴿᴬᵂ":                 "beIN Sports 2",
		"UK: ITV 2 HEVC HD":                     "ITV 2",
		"CH: BLUE SPORT 2 ᴅᴇ ᴜʜᴅ":               "Blue Sport 2 DE",
		"AR: beIN NM ⁴ᴷ":                        "beIN",
		"NL: RTL 5 ᴿᴬᵂ ◉":                       "RTL 5",
		"TUBI: AMERICA'S TEST KITCHEN ᴿᴬᵂ":      "America's Test Kitchen",
		"RK: INCREDIBLE DR. POL ᴿᴬᵂ":            "Incredible Dr. Pol",
		"DE: SKY SPORT AUSTRIA 5 HD (720P)":     "Sky Sport Austria 5",
		"UK: AL JAZEERA EN HD ◉":                "Al Jazeera EN",
		"AR: Al Jazeera English 4K":             "Al Jazeera English",
		"TV: EUGENE KEZI ABC 9 ᶜᶦᵗʸ ᴿᴬᵂ":        "Eugene Kezi ABC 9 City",
		"US: CBS 11 SAVANNAH (WTOC)":            "CBS 11 Savannah (WTOC)",
		"UK: NICKELODEON +1":                    "Nickelodeon +1",
		"FR: CANAL+ SPORT 360":                  "Canal+ Sport 360",
		"UK: NOW 70S ᴴᴰ":                        "Now 70s",
		"24/7: DIARY OF A FUTURE PRESIDENT":     "Diary of a Future President",
		"UK: BBC 4 / CBEEBIES":                  "BBC 4 / CBeebies",
		"SA: beIN ⁴ᴷ ³⁸⁴⁰ᵖ (EVENT ONLY)":        "beIN",
		"♬♬♬ MUSIC TV ♬♬♬":                      "Music TV",
		"PL: POLSAT NEWS ᴴᴰ":                    "Polsat News",
	} {
		if got := liveDirectoryCleanName(raw); got != want {
			t.Errorf("clean name %q = %q, want %q", raw, got, want)
		}
	}
}

func TestLiveDirectoryKeysJoinCopiesOfOneChannel(t *testing.T) {
	same := [][]string{
		{"UK: SKY SPORTS MAIN EVENTS ᴴᴰ ◉", "VIP: SKY SPORTS MAIN EVENT ⁴ᵏ & ³⁸⁴⁰ᴾ", "NOW: SKY SPORTS MAIN EVENT ᴿᴬᵂ"},
		{"UK: TNT SPORTS 1 ᴴᴰ ◉", "VIP: TNT SPORT 1 ᴿᴬᵂ", "NOW: TNT SPORTS 1 (720P)", "UK: TNT SPORTS 1 HEVC 4K"},
		{"UK: ITV1 HD", "UK: ITV 1 ᴿᴬᵂ", "VIP: ITV ONE"},
		{"UK: AL JAZEERA EN HD ◉", "PLAY+: AL JAZEERA ENGLISH ᴿᴬᵂ"},
		{"FR: beIN SP⚽RTS 1 HD", "FR: BEIN SPORTS 1 HEVC"},
	}
	for _, names := range same {
		want := liveDirectoryKey(names[0])
		for _, name := range names[1:] {
			if got := liveDirectoryKey(name); got != want {
				t.Errorf("key %q = %q, want %q (as %q)", name, got, want, names[0])
			}
		}
	}
	different := [][2]string{
		{"UK: NICKELODEON", "UK: NICKELODEON +1"},
		{"AR: MBC 1 HD", "AR: MBC 1 HD +6H"},
		{"UK: SKY SPORTS NEWS", "UK: SKY NEWS"},
		{"FR: CANAL+ SPORT", "FR: CANAL+ 1"},
	}
	for _, pair := range different {
		if liveDirectoryKey(pair[0]) == liveDirectoryKey(pair[1]) {
			t.Errorf("%q and %q share key %q", pair[0], pair[1], liveDirectoryKey(pair[0]))
		}
	}
	if got := liveDirectoryKey("UK: NICKELODEON +1"); got != "nickelodeon +1" {
		t.Errorf("timeshift key = %q", got)
	}
}

func TestLiveDirectoryGenres(t *testing.T) {
	for _, test := range []struct{ name, category, group, want string }{
		{"Sky Sports News", "UK| SPORT ᴴᴰ", "sports", liveGenreSports},
		{"MTV Liiga 1", "FI| FINLAND", "entertainment", liveGenreSports},
		{"MTV Urheilu 3", "FI| FINLAND", "entertainment", liveGenreSports},
		{"MTV Lebanon", "AR| LEBANON", "other", liveGenreEntertainment},
		{"MTV Hits", "UK| MUSIC", "music", liveGenreMusic},
		{"beIN Sports News", "AR| BEIN SPORTS", "sports", liveGenreSports},
		{"beIN Movies 1", "AR| BEIN", "other", liveGenreMovies},
		{"Al Jazeera English", "UK| GENERAL", "other", liveGenreNews},
		{"CBeebies", "UK| GENERAL", "other", liveGenreKids},
		{"Sky Cinema Action", "UK| GENERAL", "other", liveGenreMovies},
		{"National Geographic", "ES| GENERAL", "other", liveGenreDocumentary},
		{"Dave", "UK| ENTERTAINMENT", "entertainment", liveGenreEntertainment},
		{"Dave", "UK| GENERAL", "other", liveGenreEntertainment},
		{"Unnamed 1", "UK| KIDS ᴴᴰ", "other", liveGenreKids},
		{"قناة الاخبار", "AR| GENERAL", "other", liveGenreNews},
		{"Çocuk TV", "TR| GENEL", "other", liveGenreKids},
		// beIN's entertainment network is not sport, whatever group its category got.
		{"beIN Nat Geo Wild", "AR| BEIN ENTERTAINMENT SS ▶ الترفيهية", "sports", liveGenreDocumentary},
		{"beIN BBC Earth", "AR| BEIN ENTERTAINMENT SS ▶ الترفيهية", "sports", liveGenreDocumentary},
		{"beIN HGTV", "AR| BEIN ENTERTAINMENT SS ▶ الترفيهية", "sports", liveGenreLifestyle},
		{"beIN Drama 1", "AR| BEIN ENTERTAINMENT SS ▶ الترفيهية", "sports", liveGenreEntertainment},
		{"beIN", "AR| BEIN SPORTS ⁸ᴷ & ³⁸⁴⁰ᴾ ⚽", "sports", liveGenreSports},
		{"beIN", "AR| BEIN ENTERTAINMENT ᴺᴹ ▶ الترفيهية", "sports", liveGenreSports},
		{"beIN Xtra 1", "AR| BEIN SPORTS ⁸ᴷ & ³⁸⁴⁰ᴾ ⚽", "sports", liveGenreSports},
	} {
		if got := liveDirectoryRuleGenre(test.name, test.category, test.group); got != test.want {
			t.Errorf("genre of %q in %q = %q, want %q", test.name, test.category, got, test.want)
		}
	}
}

func TestLiveDirectoryKeysKeepAPlusThatIsPartOfTheName(t *testing.T) {
	for raw, want := range map[string]string{
		"NOW: SKY SPORTS+ ᴴᴰ":             "sky sport +",
		"UK: SKY SPORTS + ᴴᴰ ◉":           "sky sport +",
		"VIP: SKY SPORTS + ᴿᴬᵂ ʰᵉᵛᶜ":      "sky sport +",
		"UK: SKY SPORTS ᴴᴰ":               "sky sport",
		"FR: CANAL+ SPORT":                "canal + sport",
		"FR: CANAL+ SPORT HD":             "canal + sport",
		"FR: CANAL PLUS SPORT":            "canal + sport",
		"UK: DISCOVERY PLUS 4K":           "discovery +",
		"US: ESPN+":                       "espn +",
		"TR VIP: BEIN SPORTS 1 HD+":       "bein sport 1",
		"TR VIP: BEIN SPORTS 1 HD":        "bein sport 1",
		"AT: CRIME + INVESTIGATION ᴿᴬᵂ":   "crime investigation",
		"UK: POP MAX+1":                   "pop max +1",
		"US: BLOOMBERG TV+ ᴴᴰ":            "bloomberg tv +",
		"UK: SKY SPORTS MAIN EVENTS ᴴᴰ ◉": "sky sport main event",
	} {
		if got := liveDirectoryKey(raw); got != want {
			t.Errorf("key %q = %q, want %q", raw, got, want)
		}
	}
	for raw, want := range map[string]string{
		"UK: SKY SPORTS + ᴴᴰ ◉":         "Sky Sports+",
		"NOW: SKY SPORTS+ ᴿᴬᵂ":          "Sky Sports+",
		"AT: CRIME + INVESTIGATION ᴿᴬᵂ": "Crime + Investigation",
		"TR VIP: BEIN SPORTS 1 HD+":     "beIN Sports 1",
	} {
		if got := liveDirectoryCleanName(raw); got != want {
			t.Errorf("clean name %q = %q, want %q", raw, got, want)
		}
	}
}

func TestLiveDirectoryRegionSpellsSiblingsAlike(t *testing.T) {
	directory := buildTestLiveDirectory([]liveDirectoryTestInput{
		// Most UK names say "SPORTS"; TNT Sports 1's own copies say "SPORT".
		{id: "tnt1-a", name: "UK: TNT SPORT 1 ᴴᴰ", category: "UK| SPORT ᴴᴰ", group: "sports"},
		{id: "tnt1-b", name: "VIP: TNT SPORT 1 ᴿᴬᵂ", category: "UK| SPORT ᴿᴬᵂ", group: "sports"},
		{id: "tnt1-c", name: "NOW: TNT SPORTS 1 SD", category: "UK| SPORT SD", group: "sports"},
		{id: "tnt4", name: "UK: TNT SPORTS 4 ᴴᴰ", category: "UK| SPORT ᴴᴰ", group: "sports"},
		{id: "sky-f1", name: "UK: SKY SPORTS F1 ᴴᴰ", category: "UK| SPORT ᴴᴰ", group: "sports"},
		{id: "sky-plus", name: "UK: SKY SPORTS + ᴴᴰ", category: "UK| SPORT ᴴᴰ", group: "sports"},
		{id: "sky-plus-now", name: "NOW: SKY SPORTS+ ᴿᴬᵂ", category: "UK| NOW TV SPORT", group: "sports"},
		{id: "sky", name: "UK: SKY SPORTS ᴴᴰ", category: "UK| SPORT ᴴᴰ", group: "sports"},
		{id: "aje", name: "UK: AL JAZEERA EN HD", category: "UK| NEWS", group: "news"},
		{id: "aje2", name: "UK: AL JAZEERA ENGLISH ᴿᴬᵂ", category: "UK| NEWS", group: "news"},
		{id: "bbc-world", name: "UK: BBC WORLD NEWS ENGLISH", category: "UK| NEWS", group: "news"},
		// Germany writes "Sport": its names keep it.
		{id: "de1", name: "DE: SKY SPORT 1 HD", category: "DE| SPORT", group: "sports"},
		{id: "de2", name: "DE: SKY SPORT 2 HD", category: "DE| SPORT", group: "sports"},
		{id: "de-euro", name: "DE: EUROSPORTS 1", category: "DE| SPORT", group: "sports"},
		{id: "de3", name: "DE: SKY SPORTS 3", category: "DE| SPORT", group: "sports"},
	})
	got := make(map[string]string)
	for _, channel := range directory.channels {
		got[channel.Streams[0].MediaID] = channel.Name
	}
	for id, want := range map[string]string{
		"tnt1-a": "TNT Sports 1", "tnt4": "TNT Sports 4", "sky-f1": "Sky Sports F1", "sky-plus": "Sky Sports+",
		"sky": "Sky Sports", "aje": "Al Jazeera English", "de1": "Sky Sport 1", "de3": "Sky Sport 3",
		"de-euro": "Eurosports 1",
	} {
		if got[id] != want {
			t.Errorf("channel of %s = %q, want %q (all %v)", id, got[id], want, got)
		}
	}
	if directory.byMedia["sky-plus"] == directory.byMedia["sky"] || directory.byMedia["sky-plus"] != directory.byMedia["sky-plus-now"] {
		t.Errorf("Sky Sports+ and Sky Sports: %+v / %+v", directory.byMedia["sky-plus"], directory.byMedia["sky"])
	}
}

func TestLiveDirectoryKeepsBritishRegionalEditions(t *testing.T) {
	rows := []liveDirectoryTestInput{
		{id: "bbc1-hd", name: "UK: BBC 1 HD ◉", category: "UK| GENERAL", group: "other", guide: "bbc1.uk", varied: true},
		{id: "bbc1-4k", name: "UK: BBC 1 4K ◉", category: "UK| GENERAL", group: "other"},
		{id: "bbc1-hevc", name: "UK: BBC 1 HEVC HD", category: "UK| GENERAL", group: "other"},
	}
	for _, region := range []string{"LONDON", "WALES", "SCOTLAND HD", "NI HD", "WEST MIDLANDS", "YORKS"} {
		id := "bbc1-" + strings.ToLower(strings.Fields(region)[0])
		rows = append(rows, liveDirectoryTestInput{id: id, name: "UK: BBC ONE " + region + " ◉", category: "UK| GENERAL", group: "other"})
	}
	rows = append(rows,
		// Without editions a channel keeps its own copies' name.
		liveDirectoryTestInput{id: "itv1", name: "UK: ITV 1 HD", category: "UK| GENERAL", group: "other"},
		liveDirectoryTestInput{id: "itv1-raw", name: "VIP: ITV ONE ᴿᴬᵂ", category: "UK| GENERAL", group: "other"},
		liveDirectoryTestInput{id: "itv1-sd", name: "UK: ITV1 SD", category: "UK| GENERAL", group: "other"},
	)
	directory := buildTestLiveDirectory(rows)
	bbc := directory.byMedia["bbc1-hd"]
	if bbc == nil || bbc.Name != "BBC One" || len(bbc.Streams) != 3 || directory.byMedia["bbc1-wales"] == bbc {
		t.Fatalf("BBC family = %+v (channels %v)", bbc, liveDirectoryNames(directory.channels))
	}
	if itv := directory.byMedia["itv1"]; itv == nil || itv.Name != "ITV 1" || len(itv.Streams) != 3 {
		t.Fatalf("ITV 1 = %+v", itv)
	}

}

type liveDirectoryTestInput struct {
	id, name, category, group, kind, guide, health string
	sort, number                                   int
	varied                                         bool
	logo                                           string
}

func buildTestLiveDirectory(rows []liveDirectoryTestInput) *liveDirectory {
	inputs := make([]liveKindInput, 0, len(rows))
	decisions := make(map[string]liveKindDecision, len(rows))
	for _, row := range rows {
		in := liveKindInput{MediaID: row.id, ProviderID: 1, Name: row.name, Category: row.category,
			CategoryGroup: row.group, GuideKey: row.guide, CategorySort: row.sort, ChannelNumber: row.number,
			Health: row.health, LogoURL: "http://logo.example/" + row.id}
		if row.logo != "" {
			in.LogoURL = row.logo
		}
		if row.varied {
			in.Programmes, in.Titles = 5, 5
		}
		inputs = append(inputs, in)
		kind := row.kind
		if kind == "" {
			kind = liveKindLinear
		}
		decisions[row.id] = liveKindDecision{Kind: kind}
	}
	return buildLiveDirectory(inputs, decisions, nil, time.Now())
}

func liveDirectoryNames(channels []*liveDirectoryChannel) []string {
	names := make([]string, 0, len(channels))
	for _, channel := range channels {
		names = append(names, channel.Name)
	}
	return names
}

func liveDirectoryStreamIDs(channel *liveDirectoryChannel) []string {
	ids := make([]string, 0, len(channel.Streams))
	for _, stream := range channel.Streams {
		ids = append(ids, stream.MediaID)
	}
	return ids
}

func TestLiveDirectoryGroupsRanksAndOrdersChannels(t *testing.T) {
	directory := buildTestLiveDirectory([]liveDirectoryTestInput{
		{id: "tnt-sd", name: "UK: TNT SPORTS 1 SD", category: "UK| SPORT SD", group: "sports", sort: 3},
		{id: "tnt-hd", name: "UK: TNT SPORTS 1 ᴴᴰ ◉", category: "UK| SPORT ᴴᴰ", group: "sports", sort: 2, guide: "tnt1.uk", varied: true},
		{id: "tnt-raw", name: "VIP: TNT SPORTS 1 ᴿᴬᵂ", category: "UK| SPORT ᴿᴬᵂ ⱽᴵᴾ", group: "sports", sort: 1},
		{id: "tnt-hevc", name: "UK: TNT SPORTS 1 HEVC HD", category: "UK| SPORT ʰᵉᵛᶜ", group: "sports", sort: 4},
		{id: "tnt-event", name: "UK: TNT SPORTS 1 UHD 3840P (EVENT)", category: "UK| PPV EVENT", group: "sports", kind: liveKindEvent, sort: 0},
		{id: "tnt-failing", name: "NOW: TNT SPORTS 1 FHD", category: "UK| NOW TV SPORT", group: "sports", sort: 0, health: "error"},
		{id: "tnt2", name: "UK: TNT SPORTS 2 ᴴᴰ", category: "UK| SPORT ᴴᴰ", group: "sports", sort: 2, guide: "tnt2.uk"},
		{id: "event-only", name: "UK: PREMIER LEAGUE+ 4", category: "UK| PREMIER LEAGUE+ PPV", group: "sports", kind: liveKindEvent},
		{id: "divider", name: "##### UK SPORT #####", category: "UK| SPORT ᴴᴰ", group: "sports", kind: liveKindPlaceholder},
		{id: "adult", name: "ADULT: HUSTLER TV", category: "FOR ADULTS", kind: liveKindAdult},
		{id: "nick", name: "UK: NICKELODEON ᴴᴰ", category: "UK| KIDS ᴴᴰ", group: "kids-family", guide: "nick.uk", varied: true},
		{id: "nick1", name: "UK: NICKELODEON +1", category: "UK| KIDS ᴴᴰ", group: "kids-family", guide: "nick1.uk", varied: true},
		{id: "bbc1", name: "UK: BBC ONE HD ◉", category: "UK| GENERAL ᴴᴰ/ᴿᴬᵂ", group: "other", guide: "BBC1.uk", varied: true},
		{id: "bbc1-london", name: "UK: BBC ONE LONDON 4K ◉", category: "UK| GENERAL ᴴᴰ/ᴿᴬᵂ", group: "other", guide: "BBC1London.uk"},
		{id: "bbc1-wales", name: "UK: BBC ONE WALES ᴿᴬᵂ", category: "UK| GENERAL ᴴᴰ/ᴿᴬᵂ", group: "other"},
		{id: "bbc-news", name: "UK: BBC NEWS HD", category: "UK| GENERAL ᴴᴰ/ᴿᴬᵂ", group: "other", guide: "bbcnews.uk", varied: true},
		{id: "unknown-news", name: "UK: LOCAL NEWS ONE", category: "UK| GENERAL ᴴᴰ/ᴿᴬᵂ", group: "other", kind: liveKindUnknown},
		{id: "sky-me-4k", name: "4K: SKY SPORTS MAIN EVENTS ᵁᴴᴰ ³⁸⁴⁰ᴾ", category: "4K| ᵁᴴᴰ ³⁸⁴⁰ᴾ"},
		{id: "sky-me", name: "UK: SKY SPORTS MAIN EVENT ᴴᴰ", category: "UK| SPORT ᴴᴰ", group: "sports", guide: "skyme.uk", varied: true},
		{id: "bein-4k", name: "4K: BEIN SPORTS 1 ᵁᴴᴰ", category: "4K| ᵁᴴᴰ ³⁸⁴⁰ᴾ"},
		{id: "bein-fr", name: "FR: BEIN SPORTS 1 HD", category: "FR| SPORT", group: "sports", guide: "beinsports1.fr"},
		{id: "bein-au", name: "AU: BEIN SPORTS 1 HD", category: "AU| SPORT", group: "sports", guide: "beINSports1.au"},
		{id: "loop", name: "24/7: BAYWATCH", category: "UK| 24/7 ᴴᴰ/ᴿᴬᵂ", group: "other", kind: liveKindLoop},
		{id: "radio", name: "UK: BBC RADIO 1", category: "UK| RADIO", group: "music", kind: liveKindRadio},
	})
	byName := make(map[string]*liveDirectoryChannel)
	for _, channel := range directory.channels {
		byName[channel.Region+"/"+channel.Name] = channel
	}
	tnt := byName["UK/TNT Sports 1"]
	if tnt == nil {
		t.Fatalf("no TNT Sports 1 in %v", liveDirectoryNames(directory.channels))
	}
	// A failing copy follows the healthy copies; event-only slots resolve separately.
	if got, want := strings.Join(liveDirectoryStreamIDs(tnt), ","), "tnt-hd,tnt-raw,tnt-hevc,tnt-sd,tnt-failing"; got != want {
		t.Errorf("TNT Sports 1 streams = %s, want %s", got, want)
	}
	if tnt.Genre != liveGenreSports || tnt.Kind != liveKindLinear || tnt.GuideStreamID != "tnt-hd" || tnt.Prominence != 5 {
		t.Errorf("TNT Sports 1 = %+v", tnt)
	}
	for _, id := range []string{"divider", "adult"} {
		if directory.byMedia[id] != nil {
			t.Errorf("%s is listed in %s", id, directory.byMedia[id].Name)
		}
	}
	nick, shifted := byName["UK/Nickelodeon"], byName["UK/Nickelodeon +1"]
	if nick == nil || shifted == nil || nick == shifted || nick.Timeshift || !shifted.Timeshift {
		t.Fatalf("Nickelodeon %+v, +1 %+v", nick, shifted)
	}
	bbc := byName["UK/BBC One"]
	if bbc == nil || strings.Join(liveDirectoryStreamIDs(bbc), ",") != "bbc1" {
		t.Fatalf("BBC One family = %+v (channels %v)", bbc, liveDirectoryNames(directory.channels))
	}
	if bbc.Genre != liveGenreEntertainment || bbc.GuideStreamID != "bbc1" {
		t.Errorf("BBC One = %+v", bbc)
	}
	// One copy says "EVENT", the 4K copy "EVENTS": a tie goes to the fuller word.
	main := byName["UK/Sky Sports Main Events"]
	if main == nil || directory.byMedia["sky-me-4k"] != main {
		t.Errorf("4K copy did not join the one UK Sky Sports Main Event: %v", liveDirectoryNames(directory.channels))
	}
	if bein := byName["4K/beIN Sports 1"]; bein == nil || directory.byMedia["bein-fr"] == bein || directory.byMedia["bein-au"] == bein {
		t.Errorf("ambiguous 4K beIN copy was not kept apart: %v", liveDirectoryNames(directory.channels))
	}
	if byName["UK/Baywatch"].Genre != liveGenreLoops || byName["UK/BBC Radio 1"].Genre != liveGenreRadio {
		t.Errorf("loop/radio genres = %q/%q", byName["UK/Baywatch"].Genre, byName["UK/BBC Radio 1"].Genre)
	}
	if byName["UK/BBC News"].Genre != liveGenreNews {
		t.Errorf("BBC News genre = %q", byName["UK/BBC News"].Genre)
	}
	if byName["UK/BBC News"].LogoURL != "http://logo.example/bbc-news" {
		t.Errorf("logo = %q", byName["UK/BBC News"].LogoURL)
	}

	// Browsing order: real channels with a guide by how many packages carry
	// them, then real channels without one, time-shifted copies after their
	// channels, unknown streams, loops and radio last.
	got := liveDirectoryNames(directory.lists[liveDirectoryListKey("UK", "")])
	want := []string{
		"TNT Sports 1", "Sky Sports Main Events", "BBC News", "BBC One", "BBC One London", "Nickelodeon", "TNT Sports 2",
		"Nickelodeon +1", "BBC One Wales", "Local News One", "Baywatch", "BBC Radio 1",
	}
	if strings.Join(got, "|") != strings.Join(want, "|") {
		t.Errorf("UK order = %v\nwant %v", got, want)
	}
	if got := liveDirectoryNames(directory.lists[liveDirectoryListKey("UK", liveGenreSports)]); strings.Join(got, "|") != "TNT Sports 1|Sky Sports Main Events|TNT Sports 2" {
		t.Errorf("UK sports = %v", got)
	}
	if directory.counts[liveDirectoryCountKey{providerID: 1}]["UK"][""] != 12 || directory.counts[liveDirectoryCountKey{providerID: 1}]["UK"][liveGenreSports] != 3 {
		t.Errorf("UK counts = %v", directory.counts[liveDirectoryCountKey{providerID: 1}]["UK"])
	}
	again := buildTestLiveDirectory([]liveDirectoryTestInput{{id: "x", name: "UK: X", category: "UK| GENERAL"}})
	if again.Version == directory.Version || len(directory.Version) != 12 {
		t.Errorf("versions %q and %q", directory.Version, again.Version)
	}
	if tnt.ID != liveDirectoryChannelID(1, "UK", "tnt sport 1") || !strings.HasPrefix(tnt.ID, "lc_") || len(tnt.ID) != 19 {
		t.Errorf("TNT id = %q", tnt.ID)
	}
}

type liveDirectoryAPIFixture struct {
	service *Service
	store   *Store
}

func newLiveDirectoryAPIFixture(t *testing.T, extraNames ...string) liveDirectoryAPIFixture {
	t.Helper()
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	ctx := context.Background()
	cfg := Config{ProviderName: "live-directory", UpstreamBaseURL: "http://provider.example",
		UpstreamUsername: "user", UpstreamPassword: "private-pass", ReadToken: "read-token"}
	provider, err := store.EnsureProvider(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	categories := []Category{
		{RemoteID: "sport-hd", Name: "UK| SPORT ᴴᴰ", Type: ContentLive, SortOrder: 1},
		{RemoteID: "sport-sd", Name: "UK| SPORT SD", Type: ContentLive, SortOrder: 2},
		{RemoteID: "general", Name: "UK| GENERAL ᴴᴰ/ᴿᴬᵂ", Type: ContentLive, SortOrder: 3},
		{RemoteID: "ar", Name: "AR| GENERAL", Type: ContentLive, SortOrder: 4},
	}
	live := func(id, name, category, epg string) Media {
		return Media{ID: "1:live:" + id, RemoteID: id, Type: ContentLive, CategoryRemoteID: category, Name: name,
			EPGChannelID: epg, LogoURL: "http://logo.example/" + id + ".png",
			StreamURL: "http://provider.example/live/user/private-pass/" + id + ".ts"}
	}
	items := []Media{
		live("1", "UK: TNT SPORTS 1 ᴴᴰ ◉", "sport-hd", "tnt1.uk"),
		live("2", "UK: TNT SPORTS 1 SD", "sport-sd", ""),
		live("3", "UK: TNT SPORTS 2 ᴴᴰ", "sport-hd", ""),
		live("4", "UK: SKY SPORTS NEWS ᴴᴰ", "sport-hd", ""),
		live("5", "UK: BBC NEWS HD", "general", "bbcnews.uk"),
		live("6", "AR: MBC 1 HD", "ar", ""),
	}
	for i, name := range extraNames {
		items = append(items, live(strconv.Itoa(7+i), name, "sport-hd", "tnt1.uk"))
	}
	items[1].LogoURL = "" // One copy lacks the station logo.
	if _, err := store.ReplaceCatalog(ctx, provider, 1, categories, func(writer *CatalogTx) error {
		for _, item := range items {
			if err := writer.UpsertMedia(ctx, item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(ctx, `UPDATE categories SET group_id='sports' WHERE remote_id IN ('sport-hd','sport-sd')`); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	guide, err := store.beginGuideImport(ctx, provider.ID, now)
	if err != nil {
		t.Fatal(err)
	}
	for channel, titles := range map[string][]string{
		"tnt1.uk":    {"Premier League Live", "Football Countdown", "Rugby Tonight", "Boxing"},
		"bbcnews.uk": {"BBC News at Six", "Newsnight", "The Papers", "World News"},
	} {
		for index, title := range titles {
			start := now.Truncate(time.Hour).Add(time.Duration(index) * time.Hour)
			if err := guide.add(ctx, guideProgramme{ChannelKey: channel, StartAt: start, EndAt: start.Add(time.Hour), Title: title}); err != nil {
				t.Fatal(err)
			}
		}
	}
	if _, err := guide.publish(ctx, 1); err != nil {
		t.Fatal(err)
	}
	service := NewService(cfg, store)
	t.Cleanup(service.Close)
	return liveDirectoryAPIFixture{service: service, store: store}
}

func (f liveDirectoryAPIFixture) get(t *testing.T, target string, into any) *httptest.ResponseRecorder {
	t.Helper()
	recorder := httptest.NewRecorder()
	f.service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, target, ""))
	if into != nil && recorder.Code == http.StatusOK {
		if err := json.Unmarshal(recorder.Body.Bytes(), into); err != nil {
			t.Fatalf("%s body %s: %v", target, recorder.Body.String(), err)
		}
	}
	return recorder
}

func liveChannelNames(items []LiveChannel) string {
	names := make([]string, 0, len(items))
	for _, item := range items {
		names = append(names, item.Name)
	}
	return strings.Join(names, "|")
}

func TestLiveDirectoryEndpoints(t *testing.T) {
	fixture := newLiveDirectoryAPIFixture(t)
	if recorder := fixture.get(t, "/v1/live/directory", nil); recorder.Code != http.StatusServiceUnavailable ||
		!strings.Contains(recorder.Body.String(), "live_directory_unavailable") || recorder.Header().Get("Retry-After") != "30" {
		t.Fatalf("before the first build = %d %s", recorder.Code, recorder.Body.String())
	}
	if err := fixture.service.RefreshLiveKinds(context.Background(), "test"); err != nil {
		t.Fatal(err)
	}

	var index LiveDirectoryResponse
	if recorder := fixture.get(t, "/v1/live/directory", &index); recorder.Code != http.StatusOK {
		t.Fatalf("directory = %d %s", recorder.Code, recorder.Body.String())
	}
	if len(index.Regions) != 2 || index.Regions[0].ID != "UK" || index.Regions[0].Name != "United Kingdom" ||
		index.Regions[0].Flag != "🇬🇧" || index.Regions[0].Channels != 4 || index.Regions[0].Genres["sports"] != 3 ||
		index.Regions[0].Genres["news"] != 1 || index.Regions[1].ID != "AR" || index.Regions[1].Flag != "" {
		t.Fatalf("regions = %+v", index.Regions)
	}
	if len(index.Genres) != 11 || index.Genres[0].ID != "sports" || index.Genres[9].Name != "24/7" || index.Version == "" {
		t.Fatalf("genres = %+v version %q", index.Genres, index.Version)
	}

	var page LiveChannelsResponse
	if recorder := fixture.get(t, "/v1/live/channels?region=uk&genre=sports&limit=2", &page); recorder.Code != http.StatusOK {
		t.Fatalf("channels = %d %s", recorder.Code, recorder.Body.String())
	}
	if page.Total != 3 || page.NextCursor == nil || liveChannelNames(page.Items) != "TNT Sports 1|Sky Sports News" {
		t.Fatalf("first page = total %d next %v %s", page.Total, page.NextCursor, liveChannelNames(page.Items))
	}
	tnt := page.Items[0]
	if tnt.Kind != liveKindLinear || tnt.Region != "UK" || tnt.Genre != "sports" || tnt.StreamCount != 2 ||
		len(tnt.Streams) != 2 || tnt.Streams[0].ID != "1:live:1" || tnt.Streams[1].ID != "1:live:2" ||
		tnt.Streams[0].StreamURL == "" || tnt.LogoURL != "http://logo.example/1.png" || tnt.MatchedMediaID != "" {
		t.Fatalf("TNT Sports 1 = %+v", tnt)
	}
	if tnt.Now == nil || tnt.Now.Title != "Premier League Live" || tnt.Next == nil || tnt.Next.Title != "Football Countdown" {
		t.Fatalf("TNT now/next = %+v / %+v", tnt.Now, tnt.Next)
	}
	if page.Items[1].Now != nil {
		t.Fatalf("a channel without a guide has a programme: %+v", page.Items[1].Now)
	}
	var raw map[string]any
	recorder := fixture.get(t, "/v1/live/channels?region=UK&genre=sports&limit=2", &raw)
	first := raw["items"].([]any)[1].(map[string]any)
	if _, present := first["now"]; !present || first["now"] != nil {
		t.Fatalf("now is not an explicit null: %s", recorder.Body.String())
	}

	var second LiveChannelsResponse
	if recorder := fixture.get(t, "/v1/live/channels?region=UK&genre=sports&limit=2&cursor="+url.QueryEscape(*page.NextCursor), &second); recorder.Code != http.StatusOK {
		t.Fatalf("second page = %d %s", recorder.Code, recorder.Body.String())
	}
	if second.NextCursor != nil || liveChannelNames(second.Items) != "TNT Sports 2" {
		t.Fatalf("second page = %+v", second)
	}
	stale := encodeLiveDirectoryCursor("000000000000", 2)
	if recorder := fixture.get(t, "/v1/live/channels?region=UK&cursor="+stale, nil); recorder.Code != http.StatusConflict ||
		!strings.Contains(recorder.Body.String(), `"stale_cursor"`) {
		t.Fatalf("stale cursor = %d %s", recorder.Code, recorder.Body.String())
	}
	for _, target := range []string{"/v1/live/channels", "/v1/live/channels?region=UK&genre=gardening", "/v1/live/channels?region=UK&cursor=not-a-cursor!"} {
		if recorder := fixture.get(t, target, nil); recorder.Code != http.StatusBadRequest {
			t.Errorf("%s = %d %s", target, recorder.Code, recorder.Body.String())
		}
	}
	var empty LiveChannelsResponse
	if recorder := fixture.get(t, "/v1/live/channels?region=ZZ", &empty); recorder.Code != http.StatusOK || empty.Total != 0 || empty.Items == nil {
		t.Fatalf("unknown region = %d %s", recorder.Code, recorder.Body.String())
	}

	// Lookups keep the request order, once per channel; a media id puts its
	// own copy first.
	var lookup LiveChannelsResponse
	fixture.get(t, "/v1/live/channels?media_ids=1:live:6,1:live:2,1:live:missing,1:live:1", &lookup)
	if liveChannelNames(lookup.Items) != "MBC 1|TNT Sports 1" || lookup.Total != 2 {
		t.Fatalf("media lookup = %s", liveChannelNames(lookup.Items))
	}
	if matched := lookup.Items[1]; matched.Streams[0].LogoURL != matched.LogoURL || matched.LogoURL == "" || matched.MatchedMediaID != "1:live:2" || matched.Streams[0].ID != "1:live:2" || matched.Streams[1].ID != "1:live:1" || matched.GuideMediaID != "1:live:1" {
		t.Fatalf("matched TNT = %+v", matched)
	}
	var byID LiveChannelsResponse
	fixture.get(t, "/v1/live/channels?ids="+tnt.ID+",lc_unknown,"+lookup.Items[0].ID, &byID)
	if liveChannelNames(byID.Items) != "TNT Sports 1|MBC 1" {
		t.Fatalf("id lookup = %s", liveChannelNames(byID.Items))
	}

	var detail LiveChannel
	if recorder := fixture.get(t, "/v1/live/channels/"+tnt.ID, &detail); recorder.Code != http.StatusOK || detail.ID != tnt.ID || len(detail.Streams) != 2 {
		t.Fatalf("detail = %d %s", recorder.Code, recorder.Body.String())
	}
	if recorder := fixture.get(t, "/v1/live/channels/lc_0000000000000000", nil); recorder.Code != http.StatusNotFound {
		t.Fatalf("unknown detail = %d", recorder.Code)
	}

	// A copy failing its health check now moves behind the others.
	if _, err := fixture.store.db.ExecContext(context.Background(),
		`INSERT INTO stream_checks(media_id, status) VALUES ('1:live:1', 'error')
		ON CONFLICT(media_id) DO UPDATE SET status=excluded.status`); err != nil {
		t.Fatal(err)
	}
	fixture.get(t, "/v1/live/channels/"+tnt.ID, &detail)
	if detail.Streams[0].ID != "1:live:2" || detail.Streams[1].ID != "1:live:1" {
		t.Fatalf("failing copy still leads: %s, %s", detail.Streams[0].ID, detail.Streams[1].ID)
	}
	// The one-copy preview must still find the healthy stream outside the
	// preview window when health changes between directory rebuilds.
	channel := fixture.service.liveDirectory.Load().byID[tnt.ID]
	preview := fixture.service.liveChannelItems(t.Context(), []liveDirectoryPick{{channel: channel}}, 1)
	if len(preview) != 1 || len(preview[0].Streams) != 1 || preview[0].Streams[0].ID != "1:live:2" {
		t.Fatal("failed preview hid a healthy alternative")
	}

}

func TestLiveDirectoryShoppingAndAllRegions(t *testing.T) {
	f := newLiveDirectoryAPIFixture(t, "UK: QVC 4K", "UK: HGTV HD")
	if err := f.service.RefreshLiveKinds(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	var inclusive, filtered LiveDirectoryResponse
	f.get(t, "/v1/live/directory", &inclusive)
	f.get(t, "/v1/live/directory?include_shopping=false", &filtered)
	uk, hidden := inclusive.Regions[0], filtered.Regions[0]
	if hidden.Channels != uk.Channels-1 || hidden.UHDChannels != uk.UHDChannels-1 || hidden.Genres[liveGenreLifestyle] != uk.Genres[liveGenreLifestyle]-1 {
		t.Fatalf("shopping counts: before %+v after %+v", uk, hidden)
	}

	read := func(query string) LiveChannelsResponse {
		t.Helper()
		var page LiveChannelsResponse
		if res := f.get(t, "/v1/live/channels?"+query, &page); res.Code != http.StatusOK {
			t.Fatal(res.Body.String())
		}
		return page
	}
	if page := read("media_ids=1:live:7"); len(page.Items) != 1 || !page.Items[0].Shopping {
		t.Fatalf("shopping flag absent: %+v", page)
	}
	for _, query := range []string{"media_ids=1:live:7", "region=UK&quality=uhd", "order=discovery&genre=lifestyle"} {
		for _, item := range read(query + "&include_shopping=false").Items {
			if item.Shopping {
				t.Fatalf("shopping item in %s", query)
			}
		}
	}
	if page := read("region=*&genre=lifestyle&include_shopping=false"); page.Total != 1 || page.Items[0].Streams[0].ID != "1:live:8" {
		t.Fatalf("filtered lifestyle: %+v", page)
	}
	query := "region=*&include_shopping=false&limit=2"
	ids := map[string]bool{}
	for page := read(query); ; page = read(query + "&cursor=" + *page.NextCursor) {
		if page.Total != hidden.Channels+filtered.Regions[1].Channels || len(page.Items) == 0 {
			t.Fatalf("incorrect global page: %+v", page)
		}
		for _, ch := range page.Items {
			if ch.Shopping || ids[ch.ID] {
				t.Fatalf("unexpected channel: %+v", ch)
			}
			ids[ch.ID] = true
		}
		if page.NextCursor == nil {
			if len(ids) != page.Total {
				t.Fatalf("listed %d of %d channels", len(ids), page.Total)
			}
			break
		}
	}
}

func TestLiveDirectoryUHDDiscoveryAndPreview(t *testing.T) {
	fixture := newLiveDirectoryAPIFixture(t, "UK: TNT SPORTS 1 HD", "UK: TNT SPORTS 1 HD", "UK: TNT SPORTS 1 HD",
		"UK: TNT SPORTS 1 HD", "UK: TNT SPORTS 1 HD", "UK: TNT SPORTS 1 HD", "UK: TNT SPORTS 1 HD", "UK: TNT SPORTS 1 ⁴ᴷ")
	ctx := t.Context()
	// A labelled 4K copy actually decodes at 720p. Another channel is UHD
	// only by measurement. A stale observation on a third channel has expired.
	for _, row := range []struct {
		id            string
		width, height int
		age           time.Duration
	}{
		{"14", 1280, 720, 0}, {"5", 3840, 2160, 0}, {"3", 3840, 2160, videoObservationTTL + time.Hour},
	} {
		_, err := fixture.store.db.ExecContext(ctx,
			`INSERT INTO stream_checks(media_id, status, video_width, video_height, video_observed_at, video_source)
             VALUES (?, 'ok', ?, ?, ?, ?) ON CONFLICT(media_id) DO UPDATE SET video_width=excluded.video_width,
             video_height=excluded.video_height, video_observed_at=excluded.video_observed_at, video_source=excluded.video_source`,
			"1:live:"+row.id, row.width, row.height, time.Now().Add(-row.age).UnixMilli(), "MEDIA3_SELECTED_TRACK")
		if err != nil {
			t.Fatal(err)
		}
	}
	refresh := func() {
		t.Helper()
		if err := fixture.service.RefreshLiveKinds(ctx, "test"); err != nil {
			t.Fatal(err)
		}
	}
	refresh()
	var page LiveChannelsResponse
	fixture.get(t, "/v1/live/channels?region=UK&quality=uhd&include_locked=false", &page)
	if page.Total != 1 || liveChannelNames(page.Items) != "BBC News" {
		t.Fatalf("measured UHD channels: %s", liveChannelNames(page.Items))
	}
	if _, err := fixture.store.db.ExecContext(ctx, `DELETE FROM stream_checks WHERE media_id='1:live:14'`); err != nil {
		t.Fatal(err)
	}
	refresh()
	var index LiveDirectoryResponse
	fixture.get(t, "/v1/live/directory?include_locked=false", &index)
	if index.Regions[0].UHDChannels != 2 || index.Regions[0].Genres[liveUHDCountKey] != 0 {
		t.Fatal("wrong UHD region count")
	}
	fixture.get(t, "/v1/live/channels?region=UK&quality=uhd&limit=1", &page)
	if page.Total != 2 || len(page.Items) != 1 || page.NextCursor == nil {
		t.Fatal("expected two paged channels")
	}
	var next LiveChannelsResponse
	fixture.get(t, "/v1/live/channels?region=UK&quality=uhd&limit=1&cursor="+*page.NextCursor, &next)
	if len(next.Items) != 1 || page.Items[0].ID == next.Items[0].ID {
		t.Fatal("UHD cursor repeated a channel")
	}
	id := fixture.service.liveDirectory.Load().byMedia["1:live:14"].ID
	var plain, preview LiveChannelsResponse
	fixture.get(t, "/v1/live/channels?ids="+id, &plain)
	fixture.get(t, "/v1/live/channels?ids="+id+"&picture_preview=true", &preview)
	has4K := func(m Media) bool { return m.ID == "1:live:14" && m.ListedPictureQuality == "4K" }
	if len(plain.Items) != 1 || len(preview.Items) != 1 || len(plain.Items[0].Streams) != 6 ||
		slices.ContainsFunc(plain.Items[0].Streams, has4K) || !slices.ContainsFunc(preview.Items[0].Streams, has4K) ||
		plain.Items[0].Streams[0].ID != preview.Items[0].Streams[0].ID {
		t.Fatal("4K source beyond the preview was lost or replaced the catalog default")
	}
	if _, err := fixture.store.db.ExecContext(ctx, `UPDATE media SET locked=1 WHERE id='1:live:14'`); err != nil {
		t.Fatal(err)
	}
	refresh()
	fixture.get(t, "/v1/live/channels?region=UK&quality=uhd&include_locked=false", &page)
	if page.Total != 1 || liveChannelNames(page.Items) != "BBC News" {
		t.Fatal("locked-only UHD copy advertised")
	}
}

func TestLiveDirectoryFeatureIsAdvertised(t *testing.T) {
	found := false
	for _, feature := range catalogFeatures {
		found = found || feature == "live_directory"
	}
	if !found {
		t.Fatalf("features = %v", catalogFeatures)
	}
}

func TestLiveDirectoryPrefersAChannelsOwnLogoOverItsPackages(t *testing.T) {
	prime := "http://logo.example/prime.png"
	directory := buildTestLiveDirectory([]liveDirectoryTestInput{
		{id: "euronews-prime", name: "PRIME: EURONEWS ᴿᴬᵂ", category: "UK| PRIME ᴿᴬᵂ", sort: 1, logo: prime},
		{id: "euronews-uk", name: "UK: EURONEWS", category: "UK| NEWS ᴴᴰ", sort: 2, logo: "http://logo.example/euronews.png"},
		{id: "cnn-prime", name: "PRIME: CNN ᴿᴬᵂ", category: "UK| PRIME ᴿᴬᵂ", logo: prime},
		{id: "bloomberg-prime", name: "PRIME: BLOOMBERG ᴿᴬᵂ", category: "UK| PRIME ᴿᴬᵂ", logo: prime},
		{id: "dw-prime", name: "PRIME: DW ᴿᴬᵂ", category: "UK| PRIME ᴿᴬᵂ", logo: prime},
		{id: "baywatch-prime", name: "PRIME: BAYWATCH ᴿᴬᵂ", category: "UK| PRIME ᴿᴬᵂ", logo: prime},
	})
	euronews := directory.byMedia["euronews-prime"]
	if euronews == nil || euronews.LogoURL != "http://logo.example/euronews.png" {
		t.Fatalf("euronews logo = %+v", euronews)
	}
	// A channel with only the package's logo still shows it.
	if cnn := directory.byMedia["cnn-prime"]; cnn == nil || cnn.LogoURL != prime {
		t.Fatalf("cnn logo = %+v", cnn)
	}
}

func TestLiveDirectoryDiscoverWithoutGuideAcrossRegions(t *testing.T) {
	f := newLiveDirectoryAPIFixture(t)
	ctx := t.Context()
	now := time.Now().UnixMilli()
	for _, id := range []string{"3", "6"} {
		if _, err := f.store.db.ExecContext(ctx, `INSERT INTO stream_checks(media_id,status,video_width,video_height,video_observed_at,video_source)
			VALUES(?, 'ok', 3840, 2160, ?, 'MEDIA3_SELECTED_TRACK') ON CONFLICT(media_id) DO UPDATE SET
			status='ok', video_width=3840, video_height=2160, video_observed_at=excluded.video_observed_at, video_source=excluded.video_source`, "1:live:"+id, now); err != nil {
			t.Fatal(err)
		}
	}
	if err := f.service.RefreshLiveKinds(ctx, "test"); err != nil {
		t.Fatal(err)
	}
	page := func(params string) LiveChannelsResponse {
		t.Helper()
		var p LiveChannelsResponse
		if r := f.get(t, "/v1/live/channels?order=discovery&"+params, &p); r.Code != http.StatusOK {
			t.Fatal(r.Code)
		}
		return p
	}
	first := page("limit=1")
	if len(first.Items) != 1 || first.Items[0].Now != nil || first.NextCursor == nil {
		t.Fatalf("first discovery page: %s", liveChannelNames(first.Items))
	}
	second := page("limit=1&cursor=" + *first.NextCursor)
	if len(second.Items) != 1 || second.Items[0].Region == first.Items[0].Region || second.Items[0].Now != nil {
		t.Fatalf("expected measured guide-less channels from both regions, got %s and %s", liveChannelNames(first.Items), liveChannelNames(second.Items))
	}
	sports := page("genre=sports&region=UK")
	if len(sports.Items) == 0 || sports.Items[0].Name != "TNT Sports 2" {
		t.Fatalf("sports: %s", liveChannelNames(sports.Items))
	}
	if _, err := f.store.db.ExecContext(ctx, `INSERT INTO live_off_air(media_id,off_air_at,updated_at) VALUES('1:live:3',?,?)`, now, now); err != nil {
		t.Fatal(err)
	}
	if _, err := f.store.db.ExecContext(ctx, `UPDATE media SET hidden=1 WHERE id='1:live:1'`); err != nil {
		t.Fatal(err)
	}
	for _, ch := range page("genre=sports").Items {
		for _, m := range ch.Streams {
			if m.ID == "1:live:3" || m.ID == "1:live:1" {
				t.Fatalf("discovery returned unavailable stream %s", m.ID)
			}
		}
	}
}

func TestLiveDirectorySpecialGenreDiscovery(t *testing.T) {
	d := buildTestLiveDirectory([]liveDirectoryTestInput{
		{id: "radio", name: "UK: Example FM", category: "UK| RADIO", kind: liveKindRadio},
		{id: "loop", name: "US: Baywatch", category: "US| 24/7", kind: liveKindLoop},
		{id: "ambient", name: "ES: Fireplace", category: "ES| AMBIENT", kind: liveKindAmbient},
		{id: "news", name: "UK: London News", category: "UK| NEWS", kind: liveKindLinear},
		{id: "failed", name: "UK: Off FM", category: "UK| RADIO", kind: liveKindRadio, health: "error"},
	})
	for _, tc := range []struct{ id, genre, region string }{
		{"radio", liveGenreRadio, "UK"}, {"loop", liveGenreLoops, "US"}, {"ambient", liveGenreLoops, "ES"},
	} {
		ch := d.byMedia[tc.id]
		if ch == nil || ch.discoveryMediaID != tc.id || !slices.Contains(d.discovery, ch) ||
			!ch.matchesDiscovery(tc.region, tc.genre, false) || ch.matchesDiscovery("", "", false) ||
			ch.matchesDiscovery("FR", tc.genre, false) || ch.matchesDiscovery("", liveGenreNews, false) {
			t.Fatalf("incorrect discovery scope for %s", tc.id)
		}
	}
	if d.byMedia["radio"].matchesDiscovery("", liveGenreRadio, true) ||
		slices.Contains(d.discovery, d.byMedia["failed"]) || !d.byMedia["news"].matchesDiscovery("", "", false) {
		t.Fatal("radio UHD, failed radio or ordinary linear discovery eligibility changed")
	}
}

func TestLiveDirectoryMixesRegionsBeforePagingWithinEachPictureTier(t *testing.T) {
	news := func(id, region string, rank int) *liveDirectoryChannel {
		return &liveDirectoryChannel{ID: id, ProviderID: 1, Genre: liveGenreNews, Region: region, discoveryRank: rank}
	}
	rows := []*liveDirectoryChannel{
		news("uk-uhd", "UK", 1), news("uk-first", "UK", 2), news("uk-second", "UK", 2),
		news("es-first", "ES", 2), news("es-second", "ES", 2), news("ar-first", "AR", 2),
		news("uk-listed", "UK", 4),
	}
	mixDiscoveryRegions(rows)
	want := []string{"uk-uhd", "uk-first", "es-first", "ar-first", "uk-second", "es-second", "uk-listed"}
	for i, ch := range rows {
		if ch.ID != want[i] {
			t.Fatalf("position %d: %s, want %s", i, ch.ID, want[i])
		}
	}
}
