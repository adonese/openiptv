package main

import (
	"net/http"
	"testing"
	"time"
)

func TestSpanishDMAXFallback(t *testing.T) {
	const documentary = "ES| DOCUMENTARY"
	domestic := fallbackGuideLinkKey("ES", "dmax")
	wanted := map[string]struct{}{domestic: {}}
	for _, tc := range []struct {
		category, name, guide string
		wantLink              string
		checkXMLTV            bool
	}{
		{documentary, "ES: DMAX SD", "Dmax.es", domestic, true},
		{documentary, "ES: DMAX ᴴᴰ", "Dmax.es", domestic, true},
		{documentary, "ES: DMAX ᵁᴴᴰ", "Dmax.es", domestic, true},
		{documentary, "TV: DMAX ᴿᴬᵂ", "dmax.es", domestic, true},
		{documentary, "M+: DMAX ᴿᴬᵂ", "dmax.es", domestic, true},
		{documentary, "GO: DMAX ᴿᴬᵂ", "dmax.es", domestic, true},
		{documentary, "VO: DMAX ᴴᴰ", "dmax.es", domestic, true},
		{"ES| AVATEL", "AV: DMAX ᴿᴬᵂ", "", domestic, false},
		{"DE| DOKU", "DE: DMAX HD", "DMAX.de", "", false},
		{"IT| DOCUMENTARI", "IT: DMAX HD", "", "", false},
		{"UK| DOCUMENTARY", "UK: DMAX", "DMAX.uk", "", false},
		{documentary, "DMAX Italia", "DMAX.it", "", false},
		{documentary, "ES: DMAX +1 ᴴᴰ", "Dmax.es", "", false},
		{"ES| AVATEL", "AV: DMAX+1 ᴿᴬᵂ", "", "", false},
	} {
		link, check := fallbackMediaLink(tc.category, tc.name, tc.guide, wanted)
		if link != tc.wantLink || check != tc.checkXMLTV {
			t.Errorf("fallbackMediaLink(%q, %q, %q) = (%q, %t), want (%q, %t)",
				tc.category, tc.name, tc.guide, link, check, tc.wantLink, tc.checkXMLTV)
		}
	}
}

func TestSpanishWarnerTVFallback(t *testing.T) {
	const movies = "ES| MOVIES"
	domestic := fallbackGuideLinkKey("ES", "warner tv")
	wanted := map[string]struct{}{domestic: {}}
	for _, tc := range []struct {
		category, name, guide string
		wantLink              string
		checkXMLTV            bool
	}{
		{"ES| M+ CINE VIP", "ES: WARNER TV ᵁᴴᴰ", "", domestic, false},
		{movies, "ES: WARNER TV ᴴᴰ", "WarnerTV.es", domestic, true},
		{"ES| CABEL TV ᴿᴬᵂ", "TV: WARNER TV ᴿᴬᵂ", "", domestic, false},
		{"ES| ORANGE ᴿᴬᵂ", "GO: WARNER TV ᴿᴬᵂ", "", domestic, false},
		{"ES| MOVISTAR ᴿᴬᵂ", "M+: WARNER TV ᴿᴬᵂ", "", domestic, false},
		{movies, "ES: WARNER TV SD", "", domestic, false},
		{"ES| AVATEL ᴿᴬᵂ", "AV: WARNERTV ᴿᴬᵂ", "", domestic, false},
		{"ES| AVATEL", "AV: WARNERTV HD", "WarnerTV.es", domestic, true},
		{"ES| AVATEL", "AV: WARNERTV HD", "WarnerTV.fr", "", false},
		{"ES| AVATEL", "AV: WARNERTV +1", "", "", false},
		{"ES| AVATEL", "AV: WARNERTV (EVENT ONLY)", "", "", false},
		{movies, "AV: WARNERTV", "", "", false},
		{"ES| AVATEL", "FR: WARNERTV", "", "", false},
		{movies, "FR: WARNER TV", "", "", false},
		{movies, "ES: WARNER TV", "WarnerTV.fr", "", false},
		{"ES| EVENTOS", "ES: WARNER TV", "", "", false},
		{"ES| RADIO", "ES: WARNER TV", "", "", false},
		{"US| MOVIES", "US: WARNER TV HD", "", "", false},
		{movies, "ES: WARNER TV FRENCH HD", "", "", false},
		{movies, "ES: WARNER TV ᴴᴰ", "WarnerTVFr.es", "", false},
		{movies, "ES: WARNER TV +1 ᴴᴰ", "", "", false},
		{movies, "ES: TNT ᴴᴰ", "", "", false},
	} {
		link, check := fallbackMediaLink(tc.category, tc.name, tc.guide, wanted)
		if link != tc.wantLink || check != tc.checkXMLTV {
			t.Errorf("fallbackMediaLink(%q, %q, %q) = (%q, %t), want (%q, %t)",
				tc.category, tc.name, tc.guide, link, check, tc.wantLink, tc.checkXMLTV)
		}
	}
}

func TestSpanish24HorasFallback(t *testing.T) {
	const name = "ES: 24H TVE ᴴᴰ"
	const news = "ES| NEWS"
	spain := fallbackGuideLinkKey("ES", "24 horas")
	wanted := map[string]struct{}{
		spain:                                  {},
		fallbackGuideLinkKey("CL", "24 horas"): {},
	}
	for _, test := range []struct {
		category, name, guide string
		link                  string
		checkXMLTV            bool
	}{
		{"ES| TDT ESPAÑA VIP", "ES: 24H TVE ᵁᴴᴰ", "", spain, false},
		{"ES| SOLO EVENTOS", name, "", "", false},
		{"ES| RADIO", name, "", "", false},
		{"ES| BUCLES", name, "", "", false},
		{"ES| CANALES INTERNACIONALES", name, "", "", false},
		{news, name, "", spain, false},
		{news, name, name, spain, false}, // provider repeats the listing name when it has no guide
		{news, "24H TVE", "24HTVEEs.es", spain, true},
		{news, name, "24Horas.es", spain, true},
		{news, name, "24HTVEFr.es", "", false},
		{news, name, "24HorasEn.es", "", false},
		{news, name, "24Horas.cl", "", false},
		{news, name, "24HTVEPlus1.es", "", false},
		{news, name, "24HorasInternacional.es", "", false},
		{"CL| NEWS", name, "", "", false},
		{news, "ES: 24H HD", "", "", false},
		{news, "ES: TVE 24H", "", "", false},
		{news, "ES: 24H TVE +1", "", "", false},
		{news, "ES: 24H TVE Internacional", "", "", false},
		{news, "CL: 24H TVE HD", "", "", false},
		{news, "PPV: 24H TVE", "", "", false},
		{news, "24/7: 24H TVE", "", "", false},
		{news, "ES: 24H TVE (EVENT ONLY)", "", "", false},
		{"ES| PPV", name, "", "", false},
		{"ES| 24/7", name, "", "", false},
		{"ES| INTERNATIONAL", name, "", "", false},
	} {
		link, check := fallbackMediaLink(test.category, test.name, test.guide, wanted)
		if link != test.link || check != test.checkXMLTV {
			t.Errorf("fallbackMediaLink(%q, %q, %q) = (%q, %t), want (%q, %t)",
				test.category, test.name, test.guide, link, check, test.link, test.checkXMLTV)
		}
	}
}

func TestSpanish24HorasDirectoryGuide(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	ctx, store := t.Context(), fixture.service.store
	provider, err := store.Provider(ctx)
	if err != nil {
		t.Fatal(err)
	}
	category := Category{RemoteID: "es-news", Name: "ES| NEWS", Type: ContentLive}
	hd, sd := fixture.noGuide, fixture.plain
	hd.CategoryRemoteID, hd.Name = category.RemoteID, "ES: 24H TVE ᴴᴰ"
	sd.CategoryRemoteID, sd.Name, sd.EPGChannelID = category.RemoteID, "ES: 24H TVE SD", "24HTVE.es"
	if _, err := store.ReplaceCatalog(ctx, *provider, provider.Generation+1, []Category{category}, func(tx *CatalogTx) error {
		if err := tx.UpsertMedia(ctx, hd); err != nil {
			return err
		}
		return tx.UpsertMedia(ctx, sd)
	}); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	start, end := now.Add(-time.Hour), now.Add(time.Hour)
	if _, err := store.db.ExecContext(ctx, `INSERT INTO sports_guide_programmes
		(source, channel_name, regions, start_at, end_at, title, competition, live, fallback, observed_at)
		VALUES ('movistar-24-horas', '24 Horas', 'ES', ?, ?, 'Noticias 24h', '', 0, 1, ?)`,
		start.UnixMilli(), end.UnixMilli(), now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if err := fixture.service.RefreshLiveKinds(ctx, "test"); err != nil {
		t.Fatal(err)
	}
	directory := liveDirectoryAPIFixture{service: fixture.service, store: store}
	checkGroup := func(wantTitle, wantGuide string) {
		t.Helper()
		var page LiveChannelsResponse
		if rec := directory.get(t, "/v1/live/channels?region=ES&genre=news", &page); rec.Code != http.StatusOK {
			t.Fatalf("Spain News = %d %s", rec.Code, rec.Body.String())
		}
		if len(page.Items) != 1 || page.Items[0].StreamCount != 2 {
			t.Fatalf("expected one channel with two copies in Spain News, got %+v", page.Items)
		}
		if got := page.Items[0].Now; got == nil || got.Title != wantTitle || got.EPGChannelID != wantGuide {
			t.Errorf("24H TVE now = %+v, want %q from %q", got, wantTitle, wantGuide)
		}
	}
	checkGroup("Noticias 24h", "broadcaster:movistar-24-horas:24 Horas")

	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(xmltvProgramme(sd.EPGChannelID, "Provider Telediario", start, end)))
	if _, err := fixture.service.RefreshGuide(ctx, "test"); err != nil {
		t.Fatal(err)
	}
	checkGroup("Provider Telediario", sd.EPGChannelID)
}

func TestSpanishClanFallback(t *testing.T) {
	const tivify, avatel = "ES| TIVIFY ᴴᴰ", "ES| AVATEL ᴿᴬᵂ"
	const esName, avName = "ES: CLAN ᴴᴰ", "AV: CLAN ᴿᴬᵂ"
	clanTVE := fallbackGuideLinkKey("ES", "clan tve")
	wanted := map[string]struct{}{clanTVE: {}, fallbackGuideLinkKey("MX", "clan tve"): {}}
	for _, tc := range []struct {
		category, name, guide string
		want                  string
		checkXMLTV            bool
	}{
		{tivify, esName, "", clanTVE, false},
		{avatel, avName, "", clanTVE, false},
		{avatel, avName, avName, clanTVE, false},
		{tivify, esName, "ClanTVE.es", clanTVE, true},
		{"MX| TIVIFY ᴴᴰ", esName, "", "", false},
		{tivify, "MX: CLAN ᴴᴰ", "", "", false},
		{tivify, avName, "", "", false},
		{avatel, esName, "", "", false},
		{"ES| INFANTIL VIP", esName, "", "", false},
		{avatel, "VO: CLAN ᴿᴬᵂ", "", "", false},
		{tivify, "ES: CLAN +1 ᴴᴰ", "", "", false},
		{tivify, "ES: CLAN INTERNACIONAL", "", "", false},
		{avatel, "AV: CLAN LATINOAMÉRICA", "", "", false},
		{avatel, "AV: CLAN (EVENT ONLY)", "", "", false},
		{"ES| AVATEL RADIO", avName, "", "", false},
		{"ES| TIVIFY 24/7", esName, "", "", false},
		{"ES| TIVIFY LATAM", esName, "", "", false},
		{tivify, esName, "ClanTVE.mx", "", false},
		{avatel, avName, "ClanTVEInternacional.es", "", false},
		{tivify, esName, "ClanTVEPlus1.es", "", false},
		{tivify, "ES: CLAN TV ᴴᴰ", "", "", false},
	} {
		if link, check := fallbackMediaLink(tc.category, tc.name, tc.guide, wanted); link != tc.want || check != tc.checkXMLTV {
			t.Errorf("fallbackMediaLink(%q, %q, %q) = (%q, %t), want (%q, %t)", tc.category, tc.name, tc.guide, link, check, tc.want, tc.checkXMLTV)
		}
	}
	// A schedule published under the exact listing name still wins.
	clan := fallbackGuideLinkKey("ES", "clan")
	wanted[clan] = struct{}{}
	if link, _ := fallbackMediaLink(tivify, esName, "", wanted); link != clan {
		t.Errorf("exact Clan schedule = %q, want %q", link, clan)
	}
}

func TestSpanishClanDirectoryAndMediaGuide(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	ctx, store := t.Context(), fixture.service.store
	provider, err := store.Provider(ctx)
	if err != nil {
		t.Fatal(err)
	}
	categories := []Category{
		{RemoteID: "tivify", Name: "ES| TIVIFY ᴴᴰ", Type: ContentLive},
		{RemoteID: "avatel", Name: "ES| AVATEL ᴿᴬᵂ", Type: ContentLive},
		{RemoteID: "infantil", Name: "ES| INFANTIL VIP", Type: ContentLive},
	}
	tivify, avatel, tve := fixture.noGuide, fixture.plain, fixture.catchup
	tivify.CategoryRemoteID, tivify.Name = "tivify", "ES: CLAN ᴴᴰ"
	avatel.CategoryRemoteID, avatel.Name, avatel.EPGChannelID = "avatel", "AV: CLAN ᴿᴬᵂ", ""
	tve.CategoryRemoteID, tve.Name, tve.EPGChannelID = "infantil", "ES: CLAN TVE ᴴᴰ", "ClanTVE.es"
	if _, err := store.ReplaceCatalog(ctx, *provider, provider.Generation+1, categories, func(tx *CatalogTx) error {
		for _, media := range []Media{tivify, avatel, tve} {
			if err := tx.UpsertMedia(ctx, media); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	start, end, nextEnd := now.Add(-time.Hour), now.Add(time.Hour), now.Add(2*time.Hour)
	if _, err := store.db.ExecContext(ctx, `INSERT INTO live_channel_genres(channel_key, genre, source_version, updated_at)
		VALUES ('clan', 'kids', 'test', ?)`, now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	const current, next = "Mensajes secretos", "Taumatropo"
	if _, err := store.db.ExecContext(ctx, `INSERT INTO sports_guide_programmes
		(source, channel_name, regions, start_at, end_at, title, competition, live, fallback, observed_at)
		VALUES ('movistar-clan', 'Clan TVE', 'ES', ?, ?, ?, '', 0, 1, ?),
		       ('movistar-clan', 'Clan TVE', 'ES', ?, ?, ?, '', 0, 1, ?)`,
		start.UnixMilli(), end.UnixMilli(), current, now.UnixMilli(),
		end.UnixMilli(), nextEnd.UnixMilli(), next, now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(xmltvProgramme(tve.EPGChannelID, "Dora", start, end)))
	if _, err := fixture.service.RefreshGuide(ctx, "startup"); err != nil {
		t.Fatal(err)
	}
	if err := fixture.service.RefreshLiveKinds(ctx, "test"); err != nil {
		t.Fatal(err)
	}
	directory := liveDirectoryAPIFixture{service: fixture.service, store: store}
	var page LiveChannelsResponse
	if rec := directory.get(t, "/v1/live/channels?region=ES&genre=kids", &page); rec.Code != http.StatusOK || len(page.Items) != 2 {
		t.Fatalf("Spain Kids = %d %s", rec.Code, rec.Body.String())
	}
	for _, ch := range page.Items {
		switch ch.Name {
		case "Clan":
			if ch.StreamCount != 2 || programTitle(ch.Now) != current || programTitle(ch.Next) != next {
				t.Errorf("Clan has %d streams, now %q, next %q", ch.StreamCount, programTitle(ch.Now), programTitle(ch.Next))
			}
		case "Clan TVE":
			if ch.StreamCount != 1 || programTitle(ch.Now) != "Dora" || ch.Now.EPGChannelID != tve.EPGChannelID {
				t.Errorf("Clan TVE has %d streams, now %+v", ch.StreamCount, ch.Now)
			}
		default:
			t.Errorf("unexpected Kids group %q", ch.Name)
		}
	}
	ids := []string{tivify.ID, avatel.ID}
	rec, nn := readNowNext(t, fixture.service, ids...)
	if rec.Code != http.StatusOK || len(nn.Items) != len(ids) {
		t.Fatalf("Clan now-next = %d %s", rec.Code, rec.Body.String())
	}
	for i, id := range ids {
		item := nn.Items[i]
		if item.MediaID != id || programTitle(item.Now) != current || programTitle(item.Next) != next || item.Now.EPGChannelID != "broadcaster:movistar-clan:Clan TVE" {
			t.Errorf("%s now-next = %s now %+v, next %+v", id, item.MediaID, item.Now, item.Next)
		}
		rec, programmes := readEPGPrograms(t, fixture.service, id, "")
		if rec.Header().Get(epgCacheHeader) != broadcasterGuideCacheHeader || len(programmes) != 2 || programmes[0].Title != current || programmes[1].Title != next {
			t.Errorf("%s programmes = %s %s", id, rec.Header().Get(epgCacheHeader), rec.Body.String())
		}
	}
}
