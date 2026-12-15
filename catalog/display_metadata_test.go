package main

import (
	"slices"
	"testing"
)

func TestDisplayFieldsPreserveWorkIdentityAndSeparateProviderClaims(t *testing.T) {
	for _, test := range []struct {
		kind, raw, title string
		year             int
		quality, langs   []string
	}{
		{ContentLive, "UK| NEWS NETWORK +1 ᵁᴴᴰ 3840×2160 50 FPS H.265 ◉", "News Network +1", 0, []string{"UHD", "3840X2160", "50FPS", "H265"}, nil},
		{ContentLive, "FR: CINEMA+ 60", "Cinema+ 60", 0, nil, []string{"fr"}},
		{ContentLive, "VIP: BBC FOUR ᴴᴰ/ᴿᴬᵂ", "BBC Four", 0, []string{"HD", "RAW"}, nil},
		{ContentLive, "WWE RAW", "WWE Raw", 0, nil, nil},
		{ContentLive, "4K: SPORT 2 UHD 3840P+ (LIVE-EVENT)", "Sport 2 (Live event)", 0, []string{"4K", "UHD", "3840P"}, nil},
		{ContentLive, "ARENA (FHD@50FPS) WEST", "Arena West", 0, []string{"FHD", "50FPS"}, nil},
		{ContentLive, "STATION HD NM", "Station", 0, []string{"HD"}, nil},
		{ContentLive, "CHANNEL 80S (WABC) HD", "Channel 80s (WABC)", 0, []string{"HD"}, nil},
		{ContentLive, "Café News", "Café News", 0, nil, nil},
		{ContentMovie, "4K-EN - 3. The Crossing (2023) HEVC", "The Crossing", 2023, []string{"4K", "HEVC"}, []string{"en"}},
		{ContentMovie, "4K-A+ - North Pier (2024)", "North Pier", 2024, []string{"4K"}, nil},
		{ContentMovie, "AR-SUBS - Harbor (2016) (US)", "Harbor", 2016, nil, []string{"ar"}},
		{ContentMovie, "EN - In the Raw", "In the Raw", 0, nil, []string{"en"}},
		{ContentLive, "FR: THE CITY HD.", "The City", 0, []string{"HD"}, []string{"fr"}},
		{ContentMovie, "EN: Harbor (2021)", "Harbor", 2021, nil, []string{"en"}},
		{ContentMovie, "Plain Raw", "Plain Raw", 0, nil, nil},
		{ContentSeries, "EN - Signal (2021) إشارة", "Signal", 2021, nil, []string{"en"}},
		{ContentMovie, "IR - Bridge 2 (2019) ۲ پل - دوبله", "Bridge 2", 2019, nil, nil},
		{ContentMovie, "IR - 2049 (2019) ۲۰۴۹: راه", "2049", 2019, nil, nil},
		{ContentMovie, "FR - Winter Lodge (2012) VOSTFR", "Winter Lodge", 2012, nil, []string{"fr"}},
		{ContentMovie, "AR - باب الضوء مدبلج", "باب الضوء", 0, nil, []string{"ar"}},
		{ContentMovie, "EN - Paper.Bridge.2004.1080p.WEB-DL", "Paper Bridge", 2004, nil, []string{"en"}},
		{ContentMovie, "IR- Northern City\u200e (2019) شهر شمالی Z - دوبله", "Northern City", 2019, nil, nil},
		{ContentMovie, "IR - 1986 (2019) ۱۹۸۶", "1986", 2019, nil, nil},
		{ContentMovie, "IR - Lamp (2020) چراغ ( دوبله )", "Lamp", 2020, nil, nil},
		{ContentMovie, "ES-4K- Lago (2020) (Cam)", "Lago", 2020, []string{"4K"}, []string{"es"}},
		{ContentMovie, "4K-FR . Le Lac (2020)", "Le Lac", 2020, []string{"4K"}, []string{"fr"}},
		{ContentSeries, "River [1080p]", "River", 0, []string{"1080P"}, nil},
	} {
		t.Run(test.raw, func(t *testing.T) {
			m := Media{Type: test.kind, Name: test.raw}
			populateMediaDerived(&m)
			p := m.Presentation
			if m.Name != test.raw || p.DisplayTitle != test.title || !slices.Equal(p.QualityTags, test.quality) || !slices.Equal(p.LanguageCodes, test.langs) {
				t.Fatalf("presentation %#v", p)
			}
			if (p.DisplayYear != nil) != (test.year != 0) || p.DisplayYear != nil && *p.DisplayYear != test.year {
				t.Fatalf("display year %v", p.DisplayYear)
			}
			if test.kind != ContentLive {
				identity := parseProviderIdentityTitle(test.raw)
				if p.CanonicalTitle != identity.CanonicalTitle || (p.Year == nil) != (identity.Year == nil) || p.Year != nil && *p.Year != *identity.Year {
					t.Fatalf("changed exact-work inputs %#v", p)
				}
			}
			if m.VideoMetadata != nil || m.TechnicalInfo != nil {
				t.Fatal("title generated measured facts")
			}
		})
	}
}

func TestReadableCategoryNames(t *testing.T) {
	for _, test := range []struct{ raw, want string }{
		{"UK| GENERAL ᴴᴰ/ᴿᴬᵂ", "UK · General"},
		{"KIDS ⁴ᴷ ³⁸⁴⁰ᴾ ᴰᵒˡᵇʸ ⱽᶦˢᶦᵒⁿ", "Kids 4K Dolby Vision"},
		{"FR| NEWS | INTERNATIONAL UHD", "FR · News · International"},
		{"EN - FAMILY MOVIES", "EN · Family Movies"},
		{"UK| 4K", "UK · 4K"}, {"UK| HEVC", "UK · HEVC"}, {"4K| UHD 3840P", "4K"}, {"4K| RELAX UHD 3840P ☼", "4K · Relax"}, {"Family films", "Family films"}, {"AR| أفلام", "AR · أفلام"},
	} {
		c := Category{Name: test.raw}
		populateCategoryNameParts(&c)
		if c.Name != test.raw || c.DisplayName != test.want {
			t.Errorf("%q -> %q, want %q", c.Name, c.DisplayName, test.want)
		}
	}
}

func TestEpisodeDisplayKeepsDistinctiveNames(t *testing.T) {
	for _, test := range []struct{ name, external, want string }{
		{"4K-EN - Harbor - S01E02 - Harbor Lights", "", "Harbor Lights"},
		{"Harbor 1x02", "", "Episode 2"}, {"Harbor - The Pier", "", "The Pier"},
		{"Harbor Lights", "", "Harbor Lights"}, {"Harbor - S01E02 - Harbor", "", "Harbor"}, {"SOS", "", "SOS"}, {"S01E02 - 42", "", "42"},
		{"Harbor S01E02", "The Quay", "The Quay"},
	} {
		ep := Episode{Name: test.name, SeriesName: "EN - Harbor (2019)", EpisodeNumber: 2, ExternalTitle: test.external}
		if got := displayEpisodeTitle(ep); got != test.want {
			t.Errorf("%q -> %q want %q", test.name, got, test.want)
		}
	}
}

func TestFeedDisplayRatingAndMissingArtwork(t *testing.T) {
	for _, test := range []struct {
		provider, tmdb, want float64
		source               string
	}{
		{5.833, 0, 5.8, "provider"}, {5.833, 7.85, 7.9, "TMDB"}, {10, 0, 0, ""}, {0, 0, 0, ""}, {10, 10, 10, "TMDB"},
	} {
		m := Media{Name: "Harbor", Type: ContentMovie, Rating: &test.provider}
		populateMediaDerived(&m)
		normalizeFeedCardMedia(&m, feedCardFacts{rating: test.tmdb, backdrop: "https://images.example/harbor.jpg"})
		if m.BackdropURL != "https://images.example/harbor.jpg" || *m.Rating != test.provider {
			t.Fatal("missing art or changed original rating")
		}
		rating := m.Presentation.Rating
		if rating == nil && test.source != "" || rating != nil && (rating.Value != test.want || rating.Source != test.source) {
			t.Errorf("display rating %#v", rating)
		}
		normalizeFeedCardMedia(&m, feedCardFacts{backdrop: "https://images.example/other.jpg"})
		if m.BackdropURL != "https://images.example/harbor.jpg" {
			t.Error("existing backdrop overwritten")
		}
	}
}

func TestCategoryVariantsStayDistinctInMixedLists(t *testing.T) {
	cats := []Category{{Name: "UK| NEWS HD", Type: ContentLive}, {Name: "UK| NEWS SD", Type: ContentLive}, {Name: "UK| NEWS HD", Type: ContentMovie}}
	for i := range cats {
		populateCategoryNameParts(&cats[i])
	}
	distinguishCategoryNames(cats)
	for i, want := range []string{"UK · News (HD)", "UK · News (SD)", "UK · News"} {
		if cats[i].DisplayName != want {
			t.Errorf("label %d = %q", i, cats[i].DisplayName)
		}
	}
}
