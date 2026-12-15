package main

import "testing"

func TestCanonicalMatchUsesExactExternalIdentifierFirst(t *testing.T) {
	candidates := []CanonicalWorkIdentity{
		{WorkID: "work-2", CanonicalIdentityInput: CanonicalIdentityInput{
			MediaType: ContentMovie, Title: "Completely Different Provider Title", Year: 2020,
			ExternalIDs: []ExternalIdentity{{Source: "tmdb", ID: "123"}},
		}},
		{WorkID: "work-1", CanonicalIdentityInput: CanonicalIdentityInput{
			MediaType: ContentMovie, Title: "The Same Name", Year: 2020,
		}},
	}
	decision := MatchCanonicalWork(CanonicalIdentityInput{
		MediaType: ContentMovie, Title: "Localized Title", Year: 2020,
		ExternalIDs: []ExternalIdentity{{Source: "TMDB", ID: "123"}},
	}, candidates)
	if decision.WorkID != "work-2" || decision.Method != CanonicalMatchExternalID || decision.Confidence != 1 ||
		decision.AlgorithmVersion != canonicalMatchAlgorithmVersion || decision.ReviewRequired {
		t.Fatalf("external match = %#v", decision)
	}
}

func TestCanonicalMatchUsesNormalizedTitleTypeAndExactYear(t *testing.T) {
	decision := MatchCanonicalWork(CanonicalIdentityInput{
		MediaType: ContentSeries, Title: "A Show: The Return!", Year: 2024,
	}, []CanonicalWorkIdentity{{
		WorkID: "show", CanonicalIdentityInput: CanonicalIdentityInput{
			MediaType: ContentSeries, Title: "A SHOW — THE RETURN", Year: 2024,
		},
	}})
	if decision.WorkID != "show" || decision.Method != CanonicalMatchTitleYear || decision.Confidence != 0.98 {
		t.Fatalf("title/year match = %#v", decision)
	}
}

func TestCanonicalMatchNeverSilentlyMergesRemakeOrTypeConflict(t *testing.T) {
	candidates := []CanonicalWorkIdentity{
		{WorkID: "original", CanonicalIdentityInput: CanonicalIdentityInput{MediaType: ContentMovie, Title: "The Thing", Year: 1982}},
		{WorkID: "remake", CanonicalIdentityInput: CanonicalIdentityInput{MediaType: ContentMovie, Title: "The Thing", Year: 2011}},
		{WorkID: "series", CanonicalIdentityInput: CanonicalIdentityInput{
			MediaType: ContentSeries, Title: "The Thing", Year: 1982,
			ExternalIDs: []ExternalIdentity{{Source: "tmdb", ID: "999"}},
		}},
	}
	remake := MatchCanonicalWork(CanonicalIdentityInput{MediaType: ContentMovie, Title: "The Thing", Year: 2026}, candidates)
	if remake.Method != CanonicalMatchUnmatched || remake.WorkID != "" {
		t.Fatalf("new remake silently merged: %#v", remake)
	}
	typeConflict := MatchCanonicalWork(CanonicalIdentityInput{
		MediaType: ContentMovie, Title: "The Thing", Year: 1982,
		ExternalIDs: []ExternalIdentity{{Source: "tmdb", ID: "999"}},
	}, candidates)
	if typeConflict.Method != CanonicalMatchAmbiguous || !typeConflict.ReviewRequired || typeConflict.WorkID != "" {
		t.Fatalf("external type conflict silently merged: %#v", typeConflict)
	}
}

func TestCanonicalAliasMatchRequiresYearAndSupportingAgreement(t *testing.T) {
	candidate := CanonicalWorkIdentity{
		WorkID: "spirited-away",
		CanonicalIdentityInput: CanonicalIdentityInput{
			MediaType: ContentMovie, Title: "Sen to Chihiro no Kamikakushi",
			Aliases: []string{"Spirited Away"}, Year: 2001, RuntimeMS: 125 * 60_000, Language: "ja",
		},
	}
	matched := MatchCanonicalWork(CanonicalIdentityInput{
		MediaType: ContentMovie, Title: "Spirited Away", Aliases: []string{"Le voyage de Chihiro"},
		Year: 2001, RuntimeMS: 124 * 60_000, Language: "ja-JP",
	}, []CanonicalWorkIdentity{candidate})
	if matched.WorkID != candidate.WorkID || matched.Method != CanonicalMatchAlias || matched.Confidence != 0.94 {
		t.Fatalf("alias match = %#v", matched)
	}

	unsupported := MatchCanonicalWork(CanonicalIdentityInput{
		MediaType: ContentMovie, Title: "Spirited Away", Year: 2001,
	}, []CanonicalWorkIdentity{candidate})
	if unsupported.Method != CanonicalMatchUnmatched {
		t.Fatalf("alias without runtime/language agreement matched: %#v", unsupported)
	}
	wrongYear := MatchCanonicalWork(CanonicalIdentityInput{
		MediaType: ContentMovie, Title: "Spirited Away", Year: 2020, RuntimeMS: 124 * 60_000, Language: "ja",
	}, []CanonicalWorkIdentity{candidate})
	if wrongYear.Method != CanonicalMatchUnmatched {
		t.Fatalf("alias with wrong year matched: %#v", wrongYear)
	}
}

func TestCanonicalAmbiguityProducesSortedReviewCandidates(t *testing.T) {
	candidates := []CanonicalWorkIdentity{
		{WorkID: "z-work", CanonicalIdentityInput: CanonicalIdentityInput{MediaType: ContentMovie, Title: "Same", Year: 2020}},
		{WorkID: "a-work", CanonicalIdentityInput: CanonicalIdentityInput{MediaType: ContentMovie, Title: "Same", Year: 2020}},
	}
	decision := MatchCanonicalWork(CanonicalIdentityInput{MediaType: ContentMovie, Title: "Same", Year: 2020}, candidates)
	if decision.Method != CanonicalMatchAmbiguous || !decision.ReviewRequired || decision.WorkID != "" ||
		len(decision.CandidateWorkIDs) != 2 || decision.CandidateWorkIDs[0] != "a-work" || decision.CandidateWorkIDs[1] != "z-work" {
		t.Fatalf("ambiguous decision = %#v", decision)
	}
}

func TestCanonicalFuzzyTitleRemainsUnmatched(t *testing.T) {
	decision := MatchCanonicalWork(CanonicalIdentityInput{
		MediaType: ContentMovie, Title: "Spider Man", Year: 2002,
	}, []CanonicalWorkIdentity{{
		WorkID: "spider", CanonicalIdentityInput: CanonicalIdentityInput{
			MediaType: ContentMovie, Title: "Spiderman", Year: 2002,
		},
	}})
	if decision.Method != CanonicalMatchUnmatched || decision.WorkID != "" {
		t.Fatalf("fuzzy title silently matched: %#v", decision)
	}
}
