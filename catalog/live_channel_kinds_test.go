package main

import (
	"context"
	"encoding/json"
	"fmt"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// Names and categories below are copied from the production lineup.
func TestClassifyLiveChannelsSeparatesRealChannelsFromLoops(t *testing.T) {
	variedGuide := func(in liveKindInput) liveKindInput {
		in.GuideKey, in.Programmes, in.Titles = "guide."+in.MediaID, 24, 12
		return in
	}
	inputs := []liveKindInput{
		variedGuide(liveKindInput{MediaID: "news", Name: "UK: AL JAZEERA EN HD ◉", Category: "UK| NEWS ᴴᴰ/ᴿᴬᵂ"}),
		variedGuide(liveKindInput{MediaID: "f24-guide", Name: "FR: FRANCE 24", Category: "FR| INFO"}),
		{MediaID: "f24-copy", Name: "UK: FRANCE 24 ◉", Category: "UK| NEWS ᴴᴰ/ᴿᴬᵂ"},
		variedGuide(liveKindInput{MediaID: "cinema-guide", Name: "UK: SKY CINEMA ACTION ᴴᴰ", Category: "UK| SKY CINEMA ᴴᴰ/ᴿᴬᵂ"}),
		{MediaID: "cinema-in-247", Name: "NM: SKY CINEMA ACTION ᴿᴬᵂ", Category: "AR| 24/7 ᴺᴹ"},
		variedGuide(liveKindInput{MediaID: "tnt-guide", Name: "UK: TNT SPORTS 1 ᴴᴰ ◉", Category: "UK| SPORT ᴴᴰ"}),
		{MediaID: "tnt-vip", Name: "VIP: TNT SPORTS 1 ᴿᴬᵂ ⁵⁰ FPS", Category: "UK| TNT SPORT ᴿᴬᵂ ⱽᴵᴾ"},
		{MediaID: "tnt-720", Name: "C+: TNT SPORTS 1 (720P)", Category: "AFR| CANAL+ VIP HD/4K"},
		{MediaID: "loop-name", Name: "24/7: 30 ROCK", Category: "US| 24/7 COMEDY ᴿᴬᵂ ⁶⁰ᶠᵖˢ"},
		{MediaID: "netflix", Name: "UK: 24/7 NETFLIX ACTION 1 4K", Category: "UK| 24/7 ᴴᴰ/ᴿᴬᵂ"},
		{MediaID: "part-time", Name: "IT: TVL HD [NOT 24/7]", Category: "IT| REGIONALI HD/4K"},
		{MediaID: "prime-show", Name: "PRIME: ARE WE THERE YET? ᴿᴬᵂ", Category: "US| PRIME ᴿᴬᵂ ⁶⁰ᶠᵖˢ"},
		{MediaID: "prime-station", Name: "PRIME: FOX 2 DETROIT ᴿᴬᵂ", Category: "US| PRIME ᴿᴬᵂ ⁶⁰ᶠᵖˢ"},
		{MediaID: "kika", Name: "DE: KIKA HEVC", Category: "DE| SKY HEVC", GuideKey: "kika.de"},
		{MediaID: "copa", Name: "ES: COPA DEL REY HD", Category: "ES| COPA DEL REY VIP"},
		{MediaID: "relax", Name: "RX: RELAX MOROCCO ᵁᴴᴰ 3840P", Category: "4K| RELAX ᵁᴴᴰ ³⁸⁴⁰ᴾ ☼"},
		{MediaID: "event", Name: "4K: TNT SPORTS ᵁᴴᴰ ³⁸⁴⁰ᴾ (EVENT)", Category: "4K| ᵁᴴᴰ ³⁸⁴⁰ᴾ"},
		{MediaID: "match", Name: "LIVE | WASHINGTON CAPITALS VS. BOSTON BRUINS", Category: "NL| DISNEY+ PPV"},
		{MediaID: "movie-ppv", Name: "DE: TWO AND A HALF MAN 2 + 4K", Category: "DE| 24/7 CINEMA PPV HD/4K"},
		{MediaID: "on-demand", Name: "AR: Resident Evil 4K", Category: "AR| NETFLIX SERIES 4K ▶ مسلسلات نتفليكس"},
		{MediaID: "iplayer-simulcast", Name: "UK: BBC ONE EAST ᴿᴬᵂ", Category: "UK| BBC IPLAYER ᴿᴬᵂ"},
		{MediaID: "season", Name: "TR: Evil Sezon 1 4K", Category: "TR| DIZILER 4K"},
		{MediaID: "radio", Name: "TR: Hur FM", Category: "TR| RADIO MIX"},
		{MediaID: "radio-tv", Name: "GR: SPORT FM TV 1 ᴿᴬᵂ ◉", Category: "GR| ΑΘΛΗΤΙΚΑ/SPORTS ⱽᴵᴾ"},
		{MediaID: "scheduled-marathon", Name: "Next | Valencia Marathon | World Athletics | 2026-12-06 | 07:00 (GMT) | IT: DAZN PPV 32", Category: "IT| DAZN PPV"},
		{MediaID: "scheduled-tennis", Name: "Live Tennis TV 24/7 Mon 18 Nov 11:00 UTC", Category: "TS| TENNIS PPV"},
		{MediaID: "film-marathon", Name: "Classic Movies Marathon", Category: "US| MOVIES PPV"},
		{MediaID: "bremen", Name: "JOYN: RADIO BREMEN ᴿᴬᵂ", Category: "DE| JOYN"},
		{MediaID: "bremen-tv", Name: "DE: RADIO BREMEN TV", Category: "DE| GENERAL HD/4K"},
		{MediaID: "bremen-radio", Name: "DE: RADIO BREMEN", Category: "DE| RADIO"},
		{MediaID: "divider", Name: "####### MALTA VIP #######", Category: "MA| MALTA VIP"},
		{MediaID: "adult", Name: "XX: Channel", Category: "FOR ADULTS"},
		// A guide that repeats the channel's name proves neither a schedule nor a loop.
		{MediaID: "one-title", Name: "ES: LALIGA TV HYPERMOTION 3 ᴿᴬᵂ", Category: "ES| M+ LALIGA VIP",
			GuideKey: "laliga3.es", Programmes: 12, Titles: 1},
	}
	library := map[string]struct{}{
		liveKindLibraryTitleKey("EN - Are We There Yet? (2010)"): {},
		liveKindLibraryTitleKey("DE - KiKA (2019)"):              {},
		liveKindLibraryTitleKey("ES - Copa del Rey (2014)"):      {},
	}
	want := map[string]liveKindDecision{
		"news":               {liveKindLinear, "varied-guide"},
		"f24-copy":           {liveKindLinear, "copy-has-varied-guide"},
		"cinema-in-247":      {liveKindLinear, "copy-has-varied-guide"},
		"tnt-vip":            {liveKindLinear, "copy-has-varied-guide"},
		"tnt-720":            {liveKindLinear, "copy-has-varied-guide"},
		"loop-name":          {liveKindLoop, "24/7-name"},
		"netflix":            {liveKindLoop, "24/7-name"},
		"part-time":          {liveKindUnknown, "no-evidence"},
		"prime-show":         {liveKindLoop, "library-title-in-shows-category"},
		"prime-station":      {liveKindUnknown, "no-evidence"},
		"kika":               {liveKindLinear, "guide-id"},
		"copa":               {liveKindUnknown, "no-evidence"},
		"relax":              {liveKindAmbient, "ambient"},
		"event":              {liveKindEvent, "event-slot"},
		"match":              {liveKindEvent, "event-slot"},
		"movie-ppv":          {liveKindLoop, "24/7-category"},
		"on-demand":          {liveKindLoop, "on-demand-service"},
		"iplayer-simulcast":  {liveKindUnknown, "no-evidence"},
		"season":             {liveKindLoop, "season-in-name"},
		"radio":              {liveKindRadio, "radio-category"},
		"radio-tv":           {liveKindUnknown, "no-evidence"},
		"scheduled-marathon": {liveKindEvent, "event-slot"},
		"scheduled-tennis":   {liveKindEvent, "event-slot"},
		"film-marathon":      {liveKindLoop, "24/7-name"},
		"bremen":             {liveKindLinear, "regional-tv-service"},
		"bremen-tv":          {liveKindLinear, "regional-tv-service"},
		"bremen-radio":       {liveKindRadio, "radio-category"},
		"divider":            {liveKindPlaceholder, "divider-or-empty-slot"},
		"adult":              {liveKindAdult, "adult-category"},
		"one-title":          {liveKindLinear, "guide-id"},
	}
	decisions := classifyLiveChannels(inputs, library)
	for id, expected := range want {
		if got := decisions[id]; got != expected {
			t.Errorf("%s = %+v, want %+v", id, got, expected)
		}
	}
	if len(decisions) != len(inputs) {
		t.Fatalf("decided %d of %d channels", len(decisions), len(inputs))
	}
}

func TestClassifyLiveChannelsPassesLoopsOnOnlyInShowsCategories(t *testing.T) {
	var inputs []liveKindInput
	library := make(map[string]struct{})
	for index := range 12 {
		show := fmt.Sprintf("Show Number %c", 'A'+index)
		library[liveKindLibraryTitleKey("EN - "+show)] = struct{}{}
		inputs = append(inputs,
			liveKindInput{MediaID: fmt.Sprintf("shows-%d", index), Name: "US: " + strings.ToUpper(show) + " 4K",
				Category: "US| CINEMA TV SHOWS ᴴᴰ/ᴿᴬᵂ ⁶⁰ᶠᵖˢ"},
			liveKindInput{MediaID: fmt.Sprintf("country-%d", index), Name: fmt.Sprintf("MT-VIP: SERIAL %d 24/7 ᴴᴰ", index),
				Category: "MA| MALTA VIP"})
	}
	inputs = append(inputs,
		liveKindInput{MediaID: "shows-unnamed", Name: "US: TOM AND JERRY CLASSIC 4K", Category: "US| CINEMA TV SHOWS ᴴᴰ/ᴿᴬᵂ ⁶⁰ᶠᵖˢ"},
		liveKindInput{MediaID: "country-station", Name: "MT-VIP: TVM ᴴᴰ", Category: "MA| MALTA VIP"})
	decisions := classifyLiveChannels(inputs, library)
	if got := decisions["shows-unnamed"]; got != (liveKindDecision{liveKindLoop, "loop-category"}) {
		t.Errorf("unnamed show in a shows category = %+v", got)
	}
	if got := decisions["country-station"]; got.Kind != liveKindUnknown {
		t.Errorf("a country category's own station became %+v", got)
	}
}

func TestLiveChannelKindsAreServedAndRefreshedIncrementally(t *testing.T) {
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	ctx := context.Background()
	provider, err := store.EnsureProvider(ctx, Config{
		ProviderName: "live-kinds", UpstreamBaseURL: "http://provider.example",
		UpstreamUsername: "user", UpstreamPassword: "private-pass",
	})
	if err != nil {
		t.Fatal(err)
	}
	categories := []Category{
		{RemoteID: "news", Name: "UK| NEWS ᴴᴰ/ᴿᴬᵂ", Type: ContentLive, SortOrder: 1},
		{RemoteID: "prime", Name: "US| PRIME ᴿᴬᵂ ⁶⁰ᶠᵖˢ", Type: ContentLive, SortOrder: 2},
		{RemoteID: "shows", Name: "EN| SERIES", Type: ContentSeries, SortOrder: 3},
	}
	live := func(id, name, category, epg string) Media {
		return Media{ID: "1:live:" + id, RemoteID: id, Type: ContentLive, CategoryRemoteID: category, Name: name,
			EPGChannelID: epg, StreamURL: "http://provider.example/live/user/private-pass/" + id + ".ts"}
	}
	catalog := []Media{
		live("101", "UK: AL JAZEERA EN HD ◉", "news", "aljazeera.uk"),
		live("102", "PRIME: ARE WE THERE YET? ᴿᴬᵂ", "prime", ""),
		live("103", "PRIME: FOX 2 DETROIT ᴿᴬᵂ", "prime", ""),
		{ID: "1:series:s1", RemoteID: "s1", Type: ContentSeries, CategoryRemoteID: "shows", Name: "EN - Are We There Yet? (2010)"},
	}
	publish := func(generation int64, items []Media) {
		t.Helper()
		if _, err := store.ReplaceCatalog(ctx, provider, generation, categories, func(writer *CatalogTx) error {
			for _, item := range items {
				if err := writer.UpsertMedia(ctx, item); err != nil {
					return err
				}
			}
			return nil
		}); err != nil {
			t.Fatal(err)
		}
	}
	publish(1, catalog)
	now := time.Now().UTC()
	guide, err := store.beginGuideImport(ctx, provider.ID, now)
	if err != nil {
		t.Fatal(err)
	}
	for index, title := range []string{"Newshour", "Inside Story", "The Stream", "Witness"} {
		start := now.Truncate(time.Hour).Add(time.Duration(index) * time.Hour)
		if err := guide.add(ctx, guideProgramme{ChannelKey: "aljazeera.uk", StartAt: start, EndAt: start.Add(time.Hour), Title: title}); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := guide.publish(ctx, 1); err != nil {
		t.Fatal(err)
	}

	service := NewService(Config{}, store)
	if err := service.RefreshLiveKinds(ctx, "test"); err != nil {
		t.Fatal(err)
	}
	wantKinds := map[string]string{"1:live:101": liveKindLinear, "1:live:102": liveKindLoop, "1:live:103": liveKindUnknown}
	for id, want := range wantKinds {
		media, err := store.MediaByID(ctx, id)
		if err != nil || media == nil {
			t.Fatalf("media %s: %v", id, err)
		}
		if media.LiveKind != want {
			t.Errorf("%s live_kind = %q, want %q", id, media.LiveKind, want)
		}
	}
	series, err := store.MediaByID(ctx, "1:series:s1")
	if err != nil || series == nil {
		t.Fatal(err)
	}
	encoded, err := json.Marshal(series)
	if err != nil {
		t.Fatal(err)
	}
	if series.LiveKind != "" || strings.Contains(string(encoded), "live_kind") {
		t.Errorf("a series carries a live kind: %s", encoded)
	}
	media, _ := store.MediaByID(ctx, "1:live:102")
	encoded, _ = json.Marshal(media)
	if !strings.Contains(string(encoded), `"live_kind":"loop"`) {
		t.Errorf("live channel JSON lacks its kind: %s", encoded)
	}

	updatedAt := func(id string) int64 {
		t.Helper()
		var at int64
		if err := store.db.QueryRowContext(ctx, `SELECT updated_at FROM live_channel_kinds WHERE media_id=?`, id).Scan(&at); err != nil {
			t.Fatal(err)
		}
		return at
	}
	before := updatedAt("1:live:101")
	time.Sleep(5 * time.Millisecond)
	if err := service.RefreshLiveKinds(ctx, "test"); err != nil {
		t.Fatal(err)
	}
	if after := updatedAt("1:live:101"); after != before {
		t.Errorf("an unchanged label was rewritten: %d -> %d", before, after)
	}

	// A channel that leaves the catalog loses its label.
	publish(2, []Media{catalog[0], catalog[2], catalog[3]})
	if err := service.RefreshLiveKinds(ctx, "test"); err != nil {
		t.Fatal(err)
	}
	var remaining int
	if err := store.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM live_channel_kinds WHERE media_id='1:live:102'`).Scan(&remaining); err != nil {
		t.Fatal(err)
	}
	if remaining != 0 {
		t.Errorf("removed channel kept its label")
	}
}
