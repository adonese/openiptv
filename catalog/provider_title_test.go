package main

import (
	"reflect"
	"testing"
)

func TestParseProviderTitlePreservesRawSemanticsAndExtractsKnownDecorations(t *testing.T) {
	tests := []struct {
		name          string
		raw           string
		wantTitle     string
		wantPrefix    string
		wantTags      []string
		wantYear      int
		wantCountry   string
		wantSubtitle  bool
		wantLanguages []string
	}{
		{
			name: "explicit Arabic subtitle edition",
			raw:  "AR-SUBS - Lost (2004) (US)", wantTitle: "Lost", wantPrefix: "AR-SUBS",
			wantTags: []string{"LANGUAGE:AR", "SUBTITLE:SUBS"}, wantYear: 2004, wantCountry: "US",
			wantSubtitle: true, wantLanguages: []string{"ar"},
		},
		{
			name: "multiple provider labels remain hints",
			raw:  "AR | EN - The Bureau [1080p]", wantTitle: "The Bureau", wantPrefix: "AR | EN",
			wantTags: []string{"LANGUAGE:AR", "LANGUAGE:EN", "QUALITY:1080P"},
		},
		{
			name: "unseen ISO region after release year",
			raw:  "EN - Tsotsi (2005) (ZA)", wantTitle: "Tsotsi", wantPrefix: "EN",
			wantTags: []string{"LANGUAGE:EN"}, wantYear: 2005, wantCountry: "ZA",
		},
		{
			name: "closed captions do not imply burned in subtitles",
			raw:  "EN-CC - The Bear", wantTitle: "The Bear", wantPrefix: "EN-CC",
			wantTags: []string{"LANGUAGE:EN", "SUBTITLE:CC"},
		},
		{
			name: "SDH captions do not imply burned in subtitles",
			raw:  "EN-SDH - The Diplomat", wantTitle: "The Diplomat", wantPrefix: "EN-SDH",
			wantTags: []string{"LANGUAGE:EN", "SUBTITLE:SDH"},
		},
		{
			name: "plain title is unchanged",
			raw:  "Spider-Man: Across the Spider-Verse", wantTitle: "Spider-Man: Across the Spider-Verse",
		},
		{
			name: "unknown prefix is not stripped",
			raw:  "DIRECTOR'S CUT - Brazil", wantTitle: "DIRECTOR'S CUT - Brazil",
		},
		{
			name: "unrecognized parenthetical is part of title",
			raw:  "The Office (Extended)", wantTitle: "The Office (Extended)",
		},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			got := ParseProviderTitle(test.raw)
			if got.DisplayTitle != test.wantTitle || got.CanonicalTitle != test.wantTitle ||
				got.Prefix != test.wantPrefix || got.Country != test.wantCountry ||
				got.ParserVersion != providerTitleParserVersion ||
				got.Provenance != presentationProvenanceProviderTitle {
				t.Fatalf("presentation = %#v", got)
			}
			if !reflect.DeepEqual(got.Tags, test.wantTags) {
				t.Fatalf("tags = %#v, want %#v", got.Tags, test.wantTags)
			}
			if test.wantYear == 0 {
				if got.Year != nil {
					t.Fatalf("year = %v, want nil", *got.Year)
				}
			} else if got.Year == nil || *got.Year != test.wantYear {
				t.Fatalf("year = %v, want %d", got.Year, test.wantYear)
			}
			if test.wantSubtitle {
				if got.SubtitleHint == nil || got.SubtitleHint.BurnedIn != presentationBurnedInLikely ||
					got.SubtitleHint.Provenance != presentationProvenanceProviderTitle ||
					!reflect.DeepEqual(got.SubtitleHint.Languages, test.wantLanguages) {
					t.Fatalf("subtitle hint = %#v", got.SubtitleHint)
				}
			} else if got.SubtitleHint != nil {
				t.Fatalf("ambiguous label became a subtitle claim: %#v", got.SubtitleHint)
			}
		})
	}
}

func TestParseProviderTitleRecognizesControlledRealPrefixTaxonomy(t *testing.T) {
	tests := []struct {
		raw       string
		wantTitle string
		wantTags  []string
	}{
		{raw: "NF - Dark", wantTitle: "Dark", wantTags: []string{"SERVICE:NF"}},
		{raw: "D+ - Loki", wantTitle: "Loki", wantTags: []string{"SERVICE:D+"}},
		{raw: "MX - Roma", wantTitle: "Roma", wantTags: []string{"REGION:MX"}},
		{raw: "ZA - Tsotsi", wantTitle: "Tsotsi", wantTags: []string{"REGION:ZA"}},
		{raw: "AR-DUB - Dune", wantTitle: "Dune", wantTags: []string{"LANGUAGE:AR", "SOURCE:DUB"}},
		{raw: "4K-AR - Arrival", wantTitle: "Arrival", wantTags: []string{"LANGUAGE:AR", "QUALITY:4K"}},
		{
			raw: "4K-FR-HDR/NF-DO - Lupin", wantTitle: "Lupin",
			wantTags: []string{"LANGUAGE:FR", "QUALITY:4K", "QUALITY:HDR", "SERVICE:NF", "SOURCE:DO"},
		},
	}
	for _, test := range tests {
		t.Run(test.raw, func(t *testing.T) {
			got := ParseProviderTitle(test.raw)
			if got.DisplayTitle != test.wantTitle || !reflect.DeepEqual(got.Tags, test.wantTags) {
				t.Fatalf("presentation = %#v, want title=%q tags=%#v", got, test.wantTitle, test.wantTags)
			}
			if got.SubtitleHint != nil {
				t.Fatalf("non-subtitle prefix produced burned-in claim: %#v", got.SubtitleHint)
			}
		})
	}
}

func TestPopulateMediaDerivedUsesListingYearAndSafeExternalIDs(t *testing.T) {
	year := 2010
	media := Media{
		Name: "EN - Inception", Year: &year,
		Metadata: map[string]string{
			"tmdb_id": "27205", "imdb_id": "tt1375666", "tvdb_id": "https://user:secret@example.invalid",
		},
	}
	populateMediaDerived(&media)
	if media.Presentation.DisplayTitle != "Inception" || media.Presentation.Year == nil ||
		*media.Presentation.Year != 2010 {
		t.Fatalf("presentation = %#v", media.Presentation)
	}
	wantIDs := map[string]string{"tmdb": "27205", "imdb": "tt1375666"}
	if !reflect.DeepEqual(media.ExternalIDs, wantIDs) {
		t.Fatalf("external IDs = %#v, want %#v", media.ExternalIDs, wantIDs)
	}
}

func TestPopulateMediaDerivedClassifiesVIPLiveTitleWithoutChangingRawName(t *testing.T) {
	media := Media{Type: ContentLive, Name: "  VIP: TNT SPORT 1 ᴴᴰ  "}

	populateMediaDerived(&media)

	if media.Name != "  VIP: TNT SPORT 1 ᴴᴰ  " || !media.IsVIP {
		t.Fatalf("media = %#v", media)
	}
	if media.Presentation.DisplayTitle != "TNT Sport 1" ||
		media.Presentation.CanonicalTitle != "TNT SPORT 1 ᴴᴰ" ||
		media.Presentation.Prefix != "VIP" ||
		!reflect.DeepEqual(media.Presentation.Tags, []string{vipPresentationTag}) {
		t.Fatalf("presentation = %#v", media.Presentation)
	}

	movie := Media{Type: ContentMovie, Name: "VIP: A Film"}
	populateMediaDerived(&movie)
	if movie.IsVIP {
		t.Fatal("a movie title was classified as a VIP Live TV channel")
	}
}

func TestXtreamListingMetadataPreservesUsefulIdentifiers(t *testing.T) {
	metadata := xtreamListingMetadata(map[string]any{
		"tmdb": "1396", "imdb_id": "tt0903747", "tvdb": "81189",
		"youtube_trailer": "trailer-key", "episode_run_time": []any{47, 52},
		"original_language": "en",
	}, "https://stream.invalid/movie/1", "Drama")
	want := map[string]string{
		"xtream:direct_source":  "https://stream.invalid/movie/1",
		"xtream:category_names": "Drama",
		"tmdb_id":               "1396", "imdb_id": "tt0903747", "tvdb_id": "81189",
		"trailer": "trailer-key", "episode_runtime": "47", "original_language": "en",
	}
	if !reflect.DeepEqual(metadata, want) {
		t.Fatalf("listing metadata = %#v, want %#v", metadata, want)
	}
}

func TestParseProviderTitleStripsTrailingTranslatedTitleInAnotherScript(t *testing.T) {
	tests := []struct {
		name      string
		raw       string
		wantTitle string
		stripped  bool
		wantYear  int
	}{
		{name: "Persian translation after a subtitle", raw: "Leverage: Redemption قدرت: رستگاری", wantTitle: "Leverage: Redemption", stripped: true},
		{name: "Persian single word", raw: "The Audacity جسارت", wantTitle: "The Audacity", stripped: true},
		{name: "provider prefix and translation", raw: "EN - The Audacity جسارت", wantTitle: "The Audacity", stripped: true},
		{name: "sequel number stays with the Latin title", raw: "Toy Story 2 داستان اسباب بازی 2", wantTitle: "Toy Story 2", stripped: true},
		{name: "separator before translation", raw: "Dark | Тьма", wantTitle: "Dark", stripped: true},
		{name: "Greek translation", raw: "The Bear Η Αρκούδα", wantTitle: "The Bear", stripped: true},
		{name: "CJK translation", raw: "Spirited Away 千と千尋の神隠し", wantTitle: "Spirited Away", stripped: true},
		{name: "Hebrew translation", raw: "Fauda פאודה", wantTitle: "Fauda", stripped: true},
		{name: "year after the translation", raw: "The Audacity جسارت (2024)", wantTitle: "The Audacity", stripped: true, wantYear: 2024},
		{name: "year between title and translation", raw: "The Audacity (2024) جسارت", wantTitle: "The Audacity", stripped: true, wantYear: 2024},
		{name: "pure Arabic title", raw: "باب الحارة", wantTitle: "باب الحارة"},
		{name: "plain Latin title", raw: "Lost", wantTitle: "Lost"},
		{name: "Arabic title before an episode code", raw: "ام هارون - S01E01", wantTitle: "ام هارون - S01E01"},
		{name: "other script first", raw: "قدرت Leverage", wantTitle: "قدرت Leverage"},
		{name: "other script in the middle", raw: "Leverage قدرت Redemption رستگاری", wantTitle: "Leverage قدرت Redemption رستگاری"},
		{name: "accented Latin is Latin", raw: "Amélie Poulain", wantTitle: "Amélie Poulain"},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			got := ParseProviderTitle(test.raw)
			identity := parseProviderIdentityTitle(test.raw)
			if got.DisplayTitle != test.wantTitle {
				t.Fatalf("display title = %q, want %q", got.DisplayTitle, test.wantTitle)
			}
			// Clients check exact-work proofs against the canonical title and year; only the
			// display title loses the translation.
			if got.CanonicalTitle != identity.CanonicalTitle || !reflect.DeepEqual(got.Year, identity.Year) {
				t.Fatalf("canonical identity changed: %#v != %#v", got, identity)
			}
			if test.stripped && got.Confidence > 0.90 {
				t.Fatalf("stripped title kept confidence %.2f", got.Confidence)
			}
			if !test.stripped && !reflect.DeepEqual(got, identity) {
				t.Fatalf("unstripped title diverged from its identity parse: %#v != %#v", got, identity)
			}
			search := parseProviderSearchTitle(test.raw)
			if search.CanonicalTitle != test.wantTitle {
				t.Fatalf("search title = %q, want %q", search.CanonicalTitle, test.wantTitle)
			}
			if test.wantYear == 0 && search.Year != nil {
				t.Fatalf("year = %d, want none", *search.Year)
			}
			if test.wantYear != 0 && (search.Year == nil || *search.Year != test.wantYear) {
				t.Fatalf("year = %v, want %d", search.Year, test.wantYear)
			}
		})
	}
}

// Durable identities (exact-work progress keys, recommendation identity
// hashes, canonical work matching) were built with the full provider title.
// The display rule must not change them.
func TestProviderIdentityTitleKeepsTrailingTranslation(t *testing.T) {
	raw := "Leverage: Redemption قدرت: رستگاری"
	if got := parseProviderIdentityTitle(raw); got.CanonicalTitle != raw || got.Confidence != 1 {
		t.Fatalf("identity presentation = %#v", got)
	}
	if got := identityForMedia(Media{Name: raw, Type: ContentSeries}); got.TitleKey != exactTitleKey(raw) {
		t.Fatalf("exact-work title key = %q", got.TitleKey)
	}
	if got := ParseProviderTitle("Lost (2004)"); got.CanonicalTitle != parseProviderIdentityTitle("Lost (2004)").CanonicalTitle {
		t.Fatalf("identity and display parses diverged for a plain title: %#v", got)
	}
}

// The shape of an unknown section label distinguishes it from a title.
// The fictional titles exercise bidirectional text, spacing, dates and country hints.
func TestParseProviderTitleStripsUnknownProviderSectionLabels(t *testing.T) {
	tests := []struct {
		raw, wantTitle, wantPrefix, wantCountry string
		wantYear                                int
	}{
		{raw: "AJ - \u200fأضواء الساحل", wantTitle: "أضواء الساحل", wantPrefix: "AJ"},
		{raw: "AMZ - Riverton (IN)", wantTitle: "Riverton", wantPrefix: "AMZ", wantCountry: "IN"},
		{raw: "EX - The Map at the End of the River", wantTitle: "The Map at the End of the River", wantPrefix: "EX"},
		{raw: "SOC - Elm Town - Dale City 26.06.2024", wantTitle: "Elm Town - Dale City 26.06.2024", wantPrefix: "SOC"},
		{raw: "TOP - Run-Away Lanterns (2024)", wantTitle: "Run-Away Lanterns", wantPrefix: "TOP", wantYear: 2024},
		{raw: "UNV - Hidden Orchard (2011)", wantTitle: "Hidden Orchard", wantPrefix: "UNV", wantYear: 2011},
		{raw: "VP - Westhaven (US)", wantTitle: "Westhaven", wantPrefix: "VP", wantCountry: "US"},
		{raw: "4K-A+ - \u0650\u0650Silver Pier", wantTitle: "Silver Pier", wantPrefix: "4K-A+"},
		{raw: "AR-IN-S - The Little Pier (2024)", wantTitle: "The Little Pier", wantPrefix: "AR-IN-S", wantYear: 2024},
		{raw: "KU-S - Cloudbanks (2018)", wantTitle: "Cloudbanks", wantPrefix: "KU-S", wantYear: 2018},
		{raw: "DSC+ - Moss Valley", wantTitle: "Moss Valley", wantPrefix: "DSC+"},
		{raw: "S0C - Western Waves - Eastern Pines 23.05.2024", wantTitle: "Western Waves - Eastern Pines 23.05.2024", wantPrefix: "S0C"},
		{raw: "AR-SHAM  - وادي الزهور", wantTitle: "وادي الزهور", wantPrefix: "AR-SHAM"},
	}
	for _, test := range tests {
		t.Run(test.raw, func(t *testing.T) {
			got := ParseProviderTitle(test.raw)
			if got.DisplayTitle != test.wantTitle || got.CanonicalTitle != test.wantTitle ||
				got.Prefix != test.wantPrefix || got.Country != test.wantCountry {
				t.Fatalf("presentation = %#v", got)
			}
			if test.wantYear == 0 && got.Year != nil || test.wantYear != 0 && (got.Year == nil || *got.Year != test.wantYear) {
				t.Fatalf("year = %v, want %d", got.Year, test.wantYear)
			}
			// An unknown label is not a language, quality, service or subtitle claim.
			if len(got.Tags) != 0 || got.SubtitleHint != nil || got.Confidence != providerSectionLabelConfidence {
				t.Fatalf("unknown label made claims: %#v", got)
			}
			if identity := parseProviderIdentityTitle(test.raw); identity.CanonicalTitle != got.CanonicalTitle {
				t.Fatalf("identity canonical title %q != presentation %q", identity.CanonicalTitle, got.CanonicalTitle)
			}
		})
	}
}

func TestParseProviderTitleRepairsLabelSeparatorsAndRepeatedLabels(t *testing.T) {
	for raw, want := range map[string]string{
		// No-break space before the separator, a known composite label.
		"AR-KH\u00a0- بلوغ": "بلوغ",
		// A stray kasra before the label and a right-to-left mark after it.
		"\u0650AJ - \u200fالقصة الخامسة": "القصة الخامسة",
		// A right-to-left mark after a known label.
		"FR - \u200eCash Out 2: High Rollers (2025)": "Cash Out 2: High Rollers",
		// A separator that lost a space or split around a second label.
		"SC -True Fear (2024)":                  "True Fear",
		"IN -- Crushed (2022) (IN)":             "Crushed",
		"4K -SC- Dune: Part Two (2024)":         "Dune: Part Two",
		"EN-TOP -63.Avengers.Infinity.War.2018": "63.Avengers.Infinity.War.2018",
		// The provider repeated its label.
		"NL - NL - The Fugitive":          "The Fugitive",
		"4K-AR - AR-SUBS - Alien (1979)":  "Alien",
		"AR-DE - DE  - The Longest Night": "The Longest Night",
	} {
		if got := ParseProviderTitle(raw); got.CanonicalTitle != want || got.DisplayTitle != want {
			t.Errorf("%q -> %#v, want %q", raw, got, want)
		}
	}
}

func TestParseProviderTitleKeepsTitlesThatOnlyResembleLabels(t *testing.T) {
	for raw, want := range map[string]string{
		"007 - Octopussy (1983)":                      "007 - Octopussy",
		"Mission: Impossible - Ghost Protocol (2011)": "Mission: Impossible - Ghost Protocol",
		"The Last Match - Der letzte Fight (1990)":    "The Last Match - Der letzte Fight",
		"M – Eine Stadt sucht einen Mörder":           "M – Eine Stadt sucht einen Mörder",
		"R - Hesse Sevom":                             "R - Hesse Sevom",
		"Act-S - Example":                             "Act-S - Example",
		"DIRECTOR'S CUT - Brazil":                     "DIRECTOR'S CUT - Brazil",
		// Only the first label goes: the rest is the title, even in capitals or
		// when a second word is a known code.
		"SOC - AZ - Elfsborg 25.09.2024":     "AZ - Elfsborg 25.09.2024",
		"GR - USA - Paraguay (Group D)":      "USA - Paraguay (Group D)",
		"IT - It - Capitolo due":             "It - Capitolo due",
		"DE - CSI - Den Tätern auf der Spur": "CSI - Den Tätern auf der Spur",
		"SOC - PSG - Strasbourg 19.10.2024":  "PSG - Strasbourg 19.10.2024",
	} {
		if got := ParseProviderTitle(raw); got.CanonicalTitle != want {
			t.Errorf("%q -> %q, want %q", raw, got.CanonicalTitle, want)
		}
	}
}

func TestLiveChannelNamesKeepUnknownCapitalizedLabels(t *testing.T) {
	channel := Media{Type: ContentLive, Name: "ESPN - LIVE EVENT"}
	populateMediaDerived(&channel)
	if channel.Presentation.DisplayTitle != "ESPN - Live Event" || channel.Presentation.Prefix != "" {
		t.Fatalf("channel presentation = %#v", channel.Presentation)
	}
	film := Media{Type: ContentMovie, Name: "UNV - Your Highness (2011)"}
	populateMediaDerived(&film)
	if film.Presentation.DisplayTitle != "Your Highness" {
		t.Fatalf("film presentation = %#v", film.Presentation)
	}
}

// The recommendation index hashed and matched works with provider-title-v4. A
// changed identity input sends an indexed offer to review and out of
// recommendations, so the index parse must not see the new rules.
func TestProviderIndexTitleKeepsTheParseTheIndexWasBuiltWith(t *testing.T) {
	for _, test := range []struct {
		raw, want  string
		confidence float64
	}{
		{raw: "4K-A+ - \u0650\u0650Black Bird", want: "4K-A+ - \u0650\u0650Black Bird", confidence: 1},
		{raw: "TOP - Drive-Away Dolls (2024)", want: "TOP - Drive-Away Dolls", confidence: 0.98},
		{raw: "AR-KH\u00a0- بلوغ", want: "AR-KH\u00a0- بلوغ", confidence: 1},
		{raw: "\u0650AR-SUB - Little Lord Fauntleroy (1980)", want: "\u0650AR-SUB - Little Lord Fauntleroy", confidence: 0.98},
		{raw: "NL - NL - The Fugitive", want: "NL - The Fugitive", confidence: 0.72},
		{raw: "4K-AR - Black Bird (US)", want: "Black Bird", confidence: 0.82},
	} {
		if got := parseProviderIndexTitle(test.raw); got.CanonicalTitle != test.want || got.Confidence != test.confidence {
			t.Errorf("index parse of %q = %q (%.2f), want %q (%.2f)", test.raw, got.CanonicalTitle, got.Confidence, test.want, test.confidence)
		}
	}
	item := recommendationMediaPageItem{MediaType: ContentSeries, Title: "4K-A+ - \u0650\u0650Black Bird", Year: 2022}
	if got, want := normalizeCanonicalTitle(parseProviderIndexTitle(item.Title).CanonicalTitle), "4k a black bird"; got != want {
		t.Fatalf("index identity title = %q, want %q", got, want)
	}
}
