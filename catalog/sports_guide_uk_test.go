package main

import (
	"net/http"
	"testing"
	"time"
)

func TestUKCinemaFallbackEditions(t *testing.T) {
	const movies = "UK| MOVIES"
	family := fallbackGuideLinkKey("UK", "sky cinema family")
	wanted := map[string]struct{}{family: {}}
	for _, tc := range []struct {
		category, name, guide string
		link                  string
		checkXMLTV            bool
	}{
		{movies, "UK: Sky Cinema Family ᴴᴰ", "", family, false},
		{movies, "Sky Cinema Family SD", "SkyCinemaFamilyHD.uk", family, true},
		{movies, "UK: Sky Cinema Family", "SkyFamilyHD.uk", family, true},
		{movies, "UK: Sky Cinema Family", "UK: Sky Cinema Family", family, false},
		{movies, "Sky Cinema Family +1", "", "", false},
		{movies, "Sky Cinema Family Ireland", "", "", false},
		{movies, "Sky Cinema Family", "SkyCinemaFamily.ie", "", false},
		{movies, "Sky Cinema Family", "SkyCinemaFamilyPlus1.uk", "", false},
		{movies, "Sky Cinema Family", "SkyCinemaFamilyWales.uk", "", false},
		{movies, "Sky Cinema Family", "SkyCinemaThriller.uk", "", false},
		{movies, "IE: Sky Cinema Family", "", "", false},
		{"IE| MOVIES", "Sky Cinema Family", "", "", false},
		{movies, "Sky Family HD", "", "", false},
		{movies, "Sky Cinema Family (Event Only)", "", "", false},
	} {
		link, check := fallbackMediaLink(tc.category, tc.name, tc.guide, wanted)
		if link != tc.link || check != tc.checkXMLTV {
			t.Errorf("fallbackMediaLink(%q, %q, %q) = (%q, %t), want (%q, %t)",
				tc.category, tc.name, tc.guide, link, check, tc.link, tc.checkXMLTV)
		}
	}
}

func TestUKCinemaMoviesDirectoryFallback(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	ctx, store := t.Context(), fixture.service.store
	provider, err := store.Provider(ctx)
	if err != nil {
		t.Fatal(err)
	}
	const familyGuide = "SkyCinemaFamily.uk"
	movies := Category{RemoteID: "movies", Name: "UK| MOVIES", Type: ContentLive}
	if _, err := store.ReplaceCatalog(ctx, *provider, provider.Generation+1, []Category{movies}, func(tx *CatalogTx) error {
		for _, copy := range []struct{ id, name, guide string }{
			{"201", "UK: Sky Cinema Animation HD", ""},
			{"202", "UK: Sky Cinema Family HD", ""},
			{"203", "UK: Sky Cinema Family SD", familyGuide},
			{"204", "UK: Sky Cinema Thriller UHD", ""},
		} {
			channel := Media{ID: stableMediaID(provider.ID, ContentLive, copy.id), Type: ContentLive,
				RemoteID: copy.id, CategoryRemoteID: movies.RemoteID, Name: copy.name, EPGChannelID: copy.guide}
			if err := tx.UpsertMedia(ctx, channel); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	start, end := now.Add(-time.Hour), now.Add(time.Hour)
	titles := map[string]string{"Sky Cinema Animation": "Sing", "Sky Cinema Family": "The BFG", "Sky Cinema Thriller": "Mr. & Mrs. Smith"}
	for channel, title := range titles {
		if _, err := store.db.ExecContext(ctx, `INSERT INTO sports_guide_programmes
			(source, channel_name, regions, start_at, end_at, title, fallback, observed_at)
			VALUES ('sky-uk-cinema', ?, 'UK', ?, ?, ?, TRUE, ?)`,
			channel, start.UnixMilli(), end.UnixMilli(), title, now.UnixMilli()); err != nil {
			t.Fatal(err)
		}
	}
	if err := fixture.service.RefreshLiveKinds(ctx, "test"); err != nil {
		t.Fatal(err)
	}
	directory := liveDirectoryAPIFixture{service: fixture.service, store: store}
	checkMovies := func(familyTitle, familyID string) {
		t.Helper()
		var page LiveChannelsResponse
		if rec := directory.get(t, "/v1/live/channels?region=UK&genre=movies", &page); rec.Code != http.StatusOK || len(page.Items) != len(titles) {
			t.Fatalf("UK Movies returned %d with %d groups", rec.Code, len(page.Items))
		}
		for _, ch := range page.Items {
			title, guide, count := titles[ch.Name], "broadcaster:sky-uk-cinema:"+ch.Name, 1
			if ch.Name == "Sky Cinema Family" {
				title, guide, count = familyTitle, familyID, 2
			}
			if ch.StreamCount != count || ch.Now == nil || ch.Now.Title != title || ch.Now.EPGChannelID != guide {
				t.Errorf("%s has %d copies and current programme %+v, want %d copies and %q from %q", ch.Name, ch.StreamCount, ch.Now, count, title, guide)
			}
		}
	}
	checkMovies("The BFG", "broadcaster:sky-uk-cinema:Sky Cinema Family")
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(xmltvProgramme(familyGuide, "Provider film", start, end)))
	if _, err := fixture.service.RefreshGuide(ctx, "test"); err != nil {
		t.Fatal(err)
	}
	checkMovies("Provider film", familyGuide)
}
