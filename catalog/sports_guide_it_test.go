package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestItalianMediasetFallbackMatchingAndScope(t *testing.T) {
	const general, platinum = "IT| GENERALE HD/4K", "IT| PLATINUM TV UHD/4K"
	rete4 := fallbackGuideLinkKey("IT", fallbackChannelKey("Rete 4", false))
	twentyseven := fallbackGuideLinkKey("IT", fallbackChannelKey("Mediaset Twentyseven", false))
	canale20 := fallbackGuideLinkKey("IT", "canale 20")
	cine34 := fallbackGuideLinkKey("IT", "cine 34")
	wanted := map[string]struct{}{
		rete4:       {},
		twentyseven: {},
		canale20:    {},
		cine34:      {},
	}
	for _, tc := range []struct {
		category, name, guide string
		wantLink              string
		checkXMLTV            bool
	}{
		{"IT| INTRATTENIMENTO", "IT: RETE 4 HD", "", rete4, false},
		{"IT| INTRATTENIMENTO", "IT: RETE 4 ᴴᴰ", "Rete4.it", rete4, true},
		{"IT| GENERAL", "IT: RETE4 FHD", "", rete4, false},
		{"IT| INTRATTENIMENTO", "IT: MEDIASET TWENTYSEVEN HD", "", twentyseven, false},
		{"IT| INTRATTENIMENTO", "IT: MEDIASET TWENTYSEVEN ᴴᴰ", "MediasetTwentyseven.it", twentyseven, true},
		// No unverified aliases for Mediaset Twentyseven.
		{"IT| INTRATTENIMENTO", "IT: TWENTYSEVEN HD", "", "", false},
		{"IT| INTRATTENIMENTO", "IT: 27 TWENTYSEVEN HD", "", "", false},
		{"IT| INTRATTENIMENTO", "IT: TWENTY SEVEN HD", "", "", false},
		// Unrelated Mediaset entries and timeshift/international variants stay unlinked.
		{"IT| INTRATTENIMENTO", "IT: RETE 4 +1 HD", "", "", false},
		{"IT| INTRATTENIMENTO", "IT: RETE 4 INTERNATIONAL", "", "", false},
		{"IT| INTRATTENIMENTO", "IT: MEDIASET TWENTYSEVEN +1", "", "", false},
		{"IT| INTRATTENIMENTO", "IT: MEDIASET 1", "", "", false},
		{"IT| INTRATTENIMENTO", "IT: MEDIASET 2", "", "", false},
		{"IT| INTRATTENIMENTO", "IT: MEDIA EXTRA", "", "", false},
		{"IT| INTRATTENIMENTO", "IT: MEDIASET ITALIA", "", "", false},
		// The six catalog copies all have empty XMLTV IDs.
		{general, "IT: CANALE 20 4K", "", canale20, false},
		{general, "IT: CANALE 20 HD", "", canale20, false},
		{general, "IT: CINE 34", "", cine34, false},
		{platinum, "IT: CANALE 20 4K", "", canale20, false},
		{platinum, "IT: CANALE 20 UHD", "", canale20, false},
		{platinum, "IT: CINE34 UHD", "", cine34, false},
		{general, "IT: CANALE20 HD", "Canale20.it", canale20, true},
		{platinum, "IT: CINE34 UHD", "Cine34.it", cine34, true},
		{general, "IT: 20 HD", "Canale20.it", "", false},
		{general, "IT: 34", "Cine34.it", "", false},
		{general, "IT: CANALE 20 EDT", "", "", false},
		{platinum, "IT: CINE34 +1 UHD", "", "", false},
		{general, "IT: CINE 34 SVIZZERA", "", "", false},
		{general, "IT: CINE 34 (EVENT ONLY)", "", "", false},
		{"CH| CINEMA", "IT: CINE34 UHD", "", "", false},
		{general, "CH: CANALE 20 HD", "", "", false},
		{general, "EDT: CINE34 UHD", "", "", false},
		{"IT| TIMESHIFT", "IT: CANALE 20 HD", "", "", false},
		{"IT| CINEMA ᴱᴰᵀ", "IT: CINE34 UHD", "", "", false},
		{"IT| REGIONALI", "IT: CINE 34", "", "", false},
		{general, "IT: CINE34", "Cine34.ch", "", false},
		{general, "IT: CINE34", "Cine34EDT.it", "", false},
		{general, "IT: CANALE 20 HD", "Canale20Plus1.it", "", false},
		{general, "IT: CANALE 20 HD", "Canale20Lombardia.it", "", false},
		// Foreign regions and foreign-language XMLTV tags stay isolated.
		{"CH| GENERAL", "CH: RETE 4 HD", "", "", false},
		{"FR| GENERAL", "FR: RETE 4 HD", "", "", false},
		{"ES| GENERAL", "ES: MEDIASET TWENTYSEVEN HD", "", "", false},
		{"IT| INTRATTENIMENTO", "IT: RETE 4 HD", "Rete4Fr.fr", "", false},
	} {
		link, check := fallbackMediaLink(tc.category, tc.name, tc.guide, wanted)
		if link != tc.wantLink || check != tc.checkXMLTV {
			t.Errorf("fallbackMediaLink(%q, %q, %q) = (%q, %t), want (%q, %t)",
				tc.category, tc.name, tc.guide, link, check, tc.wantLink, tc.checkXMLTV)
		}
	}
}

func TestItalianMediasetFallbackProtectsXMLTVAndSportsEvents(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	ctx, store := t.Context(), fixture.service.store
	now := time.Now().UTC().Truncate(time.Minute)
	categories := []Category{
		{RemoteID: "it-ent", Name: "IT| INTRATTENIMENTO", Type: ContentLive, SortOrder: 1},
		{RemoteID: "ch-gen", Name: "CH| GENERAL", Type: ContentLive, SortOrder: 2},
	}
	live := func(remote, category, name, guide string) Media {
		return Media{
			ID: "1:live:" + remote, RemoteID: remote, Type: ContentLive,
			CategoryRemoteID: category, Name: name,
			StreamURL: "http://media.invalid/live/" + remote + ".ts", EPGChannelID: guide,
		}
	}
	items := []Media{
		live("901", "it-ent", "IT: RETE 4 ᴴᴰ", ""),
		live("902", "it-ent", "IT: RETE 4 FHD", "Rete4.it"),
		live("903", "it-ent", "IT: MEDIASET TWENTYSEVEN ᴴᴰ", ""),
		live("904", "it-ent", "IT: MEDIASET TWENTYSEVEN HD", "Twentyseven.it"),
		live("905", "ch-gen", "CH: RETE 4 HD", ""),
		live("906", "it-ent", "IT: CANALE 20 4K", ""),
		live("907", "it-ent", "IT: CANALE 20 HD", "Canale20.it"),
		live("908", "it-ent", "IT: CINE34 UHD", "Cine34.it"),
	}
	provider, err := store.Provider(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.ReplaceCatalog(ctx, *provider, provider.Generation+1, categories, func(writer *CatalogTx) error {
		for _, item := range items {
			if err := writer.UpsertMedia(ctx, item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	start, end, nextEnd := now.Add(-15*time.Minute), now.Add(45*time.Minute), now.Add(90*time.Minute)
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("Rete4.it", "Provider Tg4", start, end),
		xmltvProgramme("Twentyseven.it", "TimeShift 27", start, end),
		xmltvProgramme("Canale20.it", "Provider film", start, end),
		xmltvProgramme("Cine34.it", "TimeShift 14", start, end),
	))
	if _, err := fixture.service.RefreshGuide(ctx, "startup"); err != nil {
		t.Fatal(err)
	}
	insert := func(source, channel, title string, liveFlag bool, from, to time.Time) {
		t.Helper()
		if _, err := store.db.ExecContext(ctx, `INSERT INTO sports_guide_programmes(
			source, channel_name, regions, start_at, end_at, title, competition, live, fallback, observed_at
		) VALUES(?, ?, 'IT', ?, ?, ?, '', ?, 1, ?)`,
			source, channel, from.UnixMilli(), to.UnixMilli(), title, liveFlag, now.UnixMilli()); err != nil {
			t.Fatal(err)
		}
	}
	insert("mediaset-it", "Rete 4", "Tempesta d'amore - PrimaTv", false, start, end)
	insert("mediaset-it", "Rete 4", "Quarto grado", false, end, nextEnd)
	insert("mediaset-it", "Mediaset Twentyseven", "Inter vs Milan", true, start, end)
	insert("mediaset-it-cinema", "Canale 20", "Delitti inquietanti", false, start, end)
	insert("mediaset-it-cinema", "Cine 34", "Le Comiche 2", false, start, end)
	if _, err := store.db.ExecContext(ctx, `INSERT INTO football_fixtures(
		id, source, source_event_id, league, kickoff_at, home_team, away_team, broadcaster, channel_id, channel_remote_id, source_url, observed_at
	) VALUES('bbc:it1', 'bbc', 'it1', 'Italy - Italian Serie A', ?, 'Inter', 'Milan', 'BBC', '', '', 'https://example.invalid', ?)`,
		now.UnixMilli(), now.UnixMilli()); err != nil {
		t.Fatal(err)
	}

	recorder, nn := readNowNext(t, fixture.service, "1:live:901", "1:live:902", "1:live:903", "1:live:904", "1:live:905",
		"1:live:906", "1:live:907", "1:live:908")
	if recorder.Code != http.StatusOK {
		t.Fatalf("now-next = %d %s", recorder.Code, recorder.Body.String())
	}
	byID := make(map[string]NowNextItem, len(nn.Items))
	for _, item := range nn.Items {
		byID[item.MediaID] = item
	}
	for id, want := range map[string]string{
		"1:live:901": "Tempesta d'amore - PrimaTv",
		"1:live:902": "Provider Tg4",   // real XMLTV takes priority
		"1:live:903": "Inter vs Milan", // unguided copy filled without sports leak
		"1:live:904": "Inter vs Milan", // placeholder XMLTV replaced by fallback
		"1:live:906": "Delitti inquietanti",
		"1:live:907": "Provider film",
		"1:live:908": "Le Comiche 2",
	} {
		if item := byID[id]; item.Now == nil || item.Now.Title != want {
			t.Errorf("%s now = %+v, want %q", id, item.Now, want)
		}
	}
	if byID["1:live:901"].Now.EPGChannelID != "broadcaster:mediaset-it:Rete 4" || byID["1:live:901"].Now.Description != "" {
		t.Fatalf("unexpected fallback metadata on 901: %+v", byID["1:live:901"].Now)
	}
	if _, linked := byID["1:live:905"]; linked {
		t.Fatalf("CH copy unexpectedly linked: %+v", byID["1:live:905"])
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
	if hdr, progs := readPrograms("1:live:901"); hdr != broadcasterGuideCacheHeader || len(progs) != 2 || progs[0].Title != "Tempesta d'amore - PrimaTv" {
		t.Fatalf("901 programs = %q %+v", hdr, progs)
	}
	if hdr, progs := readPrograms("1:live:902"); hdr != guideCacheHeaderValue || len(progs) != 1 || progs[0].Title != "Provider Tg4" {
		t.Fatalf("902 overwrote provider XMLTV: %q %+v", hdr, progs)
	}
	for _, tc := range []struct{ id, header, guide string }{
		{"1:live:906", broadcasterGuideCacheHeader, "broadcaster:mediaset-it-cinema:Canale 20"},
		{"1:live:907", guideCacheHeaderValue, "Canale20.it"},
		{"1:live:908", broadcasterGuideCacheHeader, "broadcaster:mediaset-it-cinema:Cine 34"},
	} {
		if hdr, progs := readPrograms(tc.id); hdr != tc.header || len(progs) != 1 || progs[0].EPGChannelID != tc.guide {
			t.Errorf("%s programs = %q %+v, want %q from %s", tc.id, hdr, progs, tc.header, tc.guide)
		}
	}

	for _, ev := range readSportsEvents(t, fixture.service, "").Items {
		if ev.FixtureID == "bbc:it1" || strings.Contains(ev.Title, "Inter") {
			t.Fatalf("IT fallback row leaked into /v1/sports/events: %+v", ev)
		}
	}
}
