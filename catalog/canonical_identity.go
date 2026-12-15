package main

import (
	"math"
	"sort"
	"strconv"
	"strings"
	"unicode"
)

const canonicalMatchAlgorithmVersion = "canonical-match-v2"

type CanonicalMatchMethod string

const (
	CanonicalMatchExternalID CanonicalMatchMethod = "EXACT_EXTERNAL_ID"
	CanonicalMatchTitleYear  CanonicalMatchMethod = "EXACT_TITLE_TYPE_YEAR"
	CanonicalMatchAlias      CanonicalMatchMethod = "ALIAS_WITH_METADATA_AGREEMENT"
	CanonicalMatchUnmatched  CanonicalMatchMethod = "UNMATCHED"
	CanonicalMatchAmbiguous  CanonicalMatchMethod = "AMBIGUOUS"
)

type ExternalIdentity struct {
	Source string
	ID     string
}

type CanonicalIdentityInput struct {
	MediaType   string
	Title       string
	Aliases     []string
	Year        int
	RuntimeMS   int64
	Language    string
	ExternalIDs []ExternalIdentity
}

type CanonicalWorkIdentity struct {
	WorkID string
	CanonicalIdentityInput
}

type CanonicalMatchDecision struct {
	WorkID           string
	Method           CanonicalMatchMethod
	Confidence       float64
	AlgorithmVersion string
	Evidence         []string
	CandidateWorkIDs []string
	ReviewRequired   bool
}

func MatchCanonicalWork(input CanonicalIdentityInput, candidates []CanonicalWorkIdentity) CanonicalMatchDecision {
	decision := CanonicalMatchDecision{
		Method:           CanonicalMatchUnmatched,
		AlgorithmVersion: canonicalMatchAlgorithmVersion,
	}
	input.MediaType = strings.ToUpper(strings.TrimSpace(input.MediaType))
	if input.MediaType == "" || normalizeCanonicalTitle(input.Title) == "" {
		decision.Evidence = []string{"missing normalized title or media type"}
		return decision
	}
	ordered := append([]CanonicalWorkIdentity(nil), candidates...)
	sort.Slice(ordered, func(i, j int) bool { return ordered[i].WorkID < ordered[j].WorkID })

	externalMatches := matchByExternalIdentity(input, ordered)
	if len(externalMatches) > 0 {
		if len(externalMatches) == 1 && sameCanonicalMediaType(input.MediaType, externalMatches[0].MediaType) {
			return canonicalMatchedDecision(externalMatches[0].WorkID, CanonicalMatchExternalID, 1,
				[]string{"exact external identifier"})
		}
		return canonicalAmbiguousDecision(externalMatches, "external identifier maps to multiple or incompatible works")
	}

	titleYearMatches := make([]CanonicalWorkIdentity, 0, 1)
	normalizedTitle := normalizeCanonicalTitle(input.Title)
	if input.Year > 0 {
		for _, candidate := range ordered {
			if !sameCanonicalMediaType(input.MediaType, candidate.MediaType) || candidate.Year != input.Year {
				continue
			}
			if normalizeCanonicalTitle(candidate.Title) == normalizedTitle {
				titleYearMatches = append(titleYearMatches, candidate)
			}
		}
	}
	if len(titleYearMatches) == 1 {
		return canonicalMatchedDecision(titleYearMatches[0].WorkID, CanonicalMatchTitleYear, 0.98,
			[]string{"exact normalized title", "same media type", "exact year"})
	}
	if len(titleYearMatches) > 1 {
		return canonicalAmbiguousDecision(titleYearMatches, "title, media type, and year identify multiple works")
	}

	aliasMatches := make([]CanonicalWorkIdentity, 0, 1)
	aliasEvidence := make(map[string][]string)
	for _, candidate := range ordered {
		if !sameCanonicalMediaType(input.MediaType, candidate.MediaType) || input.Year <= 0 || candidate.Year != input.Year {
			continue
		}
		if !canonicalAliasOverlap(input, candidate.CanonicalIdentityInput) {
			continue
		}
		runtimeAgreement := canonicalRuntimeAgreement(input.RuntimeMS, candidate.RuntimeMS)
		languageAgreement := canonicalLanguageAgreement(input.Language, candidate.Language)
		if !runtimeAgreement && !languageAgreement {
			continue
		}
		evidence := []string{"exact normalized alias", "same media type", "exact year"}
		if runtimeAgreement {
			evidence = append(evidence, "runtime agreement")
		}
		if languageAgreement {
			evidence = append(evidence, "language agreement")
		}
		aliasMatches = append(aliasMatches, candidate)
		aliasEvidence[candidate.WorkID] = evidence
	}
	if len(aliasMatches) == 1 {
		confidence := 0.90
		if canonicalRuntimeAgreement(input.RuntimeMS, aliasMatches[0].RuntimeMS) &&
			canonicalLanguageAgreement(input.Language, aliasMatches[0].Language) {
			confidence = 0.94
		}
		return canonicalMatchedDecision(aliasMatches[0].WorkID, CanonicalMatchAlias, confidence,
			aliasEvidence[aliasMatches[0].WorkID])
	}
	if len(aliasMatches) > 1 {
		return canonicalAmbiguousDecision(aliasMatches, "alias and supporting metadata identify multiple works")
	}
	decision.Evidence = []string{"no conservative identity rule matched"}
	return decision
}

func matchByExternalIdentity(input CanonicalIdentityInput, candidates []CanonicalWorkIdentity) []CanonicalWorkIdentity {
	inputIDs := make(map[string]struct{}, len(input.ExternalIDs))
	for _, identity := range input.ExternalIDs {
		if key := normalizedExternalIdentity(identity); key != "" {
			inputIDs[key] = struct{}{}
		}
	}
	if len(inputIDs) == 0 {
		return nil
	}
	matches := make([]CanonicalWorkIdentity, 0, 1)
	for _, candidate := range candidates {
		matched := false
		for _, identity := range candidate.ExternalIDs {
			if _, found := inputIDs[normalizedExternalIdentity(identity)]; found {
				matched = true
				break
			}
		}
		if matched {
			matches = append(matches, candidate)
		}
	}
	return matches
}

func normalizedExternalIdentity(identity ExternalIdentity) string {
	identity = normalizeExternalIdentity(identity)
	source := identity.Source
	id := identity.ID
	if source == "" || id == "" {
		return ""
	}
	return source + "\x00" + id
}

func normalizedExternalIdentities(values []ExternalIdentity) []ExternalIdentity {
	seen := make(map[string]struct{}, len(values))
	result := make([]ExternalIdentity, 0, len(values))
	for _, value := range values {
		value = normalizeExternalIdentity(value)
		key := normalizedExternalIdentity(value)
		if key == "" {
			continue
		}
		if _, duplicate := seen[key]; duplicate {
			continue
		}
		seen[key] = struct{}{}
		result = append(result, value)
	}
	sort.Slice(result, func(i, j int) bool {
		return normalizedExternalIdentity(result[i]) < normalizedExternalIdentity(result[j])
	})
	return result
}

func normalizeExternalIdentity(identity ExternalIdentity) ExternalIdentity {
	source := strings.ToLower(strings.TrimSpace(identity.Source))
	switch source {
	case "themoviedb", "tmdb_id":
		source = "tmdb"
	case "imdb_id":
		source = "imdb"
	case "thetvdb", "tvdb_id":
		source = "tvdb"
	case "wikidata_id":
		source = "wikidata"
	}
	id := strings.TrimSpace(identity.ID)
	switch source {
	case "tmdb", "tvdb":
		if parsed, err := strconv.ParseUint(id, 10, 64); err == nil && parsed > 0 {
			id = strconv.FormatUint(parsed, 10)
		}
	case "imdb":
		id = strings.ToLower(id)
	case "wikidata":
		id = strings.ToUpper(id)
	}
	return ExternalIdentity{Source: source, ID: id}
}

func normalizeCanonicalTitle(value string) string {
	var builder strings.Builder
	spacePending := false
	for _, r := range strings.ToLower(strings.TrimSpace(value)) {
		switch {
		case unicode.IsLetter(r) || unicode.IsDigit(r):
			if spacePending && builder.Len() > 0 {
				builder.WriteByte(' ')
			}
			builder.WriteRune(r)
			spacePending = false
		default:
			spacePending = builder.Len() > 0
		}
	}
	return builder.String()
}

func canonicalAliasOverlap(left, right CanonicalIdentityInput) bool {
	leftPrimary := normalizeCanonicalTitle(left.Title)
	rightPrimary := normalizeCanonicalTitle(right.Title)
	leftAliases := normalizedCanonicalAliases(left.Aliases)
	rightAliases := normalizedCanonicalAliases(right.Aliases)
	for alias := range leftAliases {
		if alias == rightPrimary {
			return true
		}
		if _, found := rightAliases[alias]; found {
			return true
		}
	}
	for alias := range rightAliases {
		if alias == leftPrimary {
			return true
		}
	}
	return false
}

func normalizedCanonicalAliases(values []string) map[string]struct{} {
	result := make(map[string]struct{}, len(values))
	for _, value := range values {
		if normalized := normalizeCanonicalTitle(value); normalized != "" {
			result[normalized] = struct{}{}
		}
	}
	return result
}

func canonicalRuntimeAgreement(left, right int64) bool {
	if left <= 0 || right <= 0 {
		return false
	}
	difference := math.Abs(float64(left - right))
	tolerance := math.Max(float64(5*timeMinuteMilliseconds), math.Min(float64(left), float64(right))*0.10)
	return difference <= tolerance
}

const timeMinuteMilliseconds int64 = 60_000

func canonicalLanguageAgreement(left, right string) bool {
	left = normalizeCanonicalLanguage(left)
	right = normalizeCanonicalLanguage(right)
	return left != "" && left == right
}

func normalizeCanonicalLanguage(value string) string {
	value = strings.ToLower(strings.TrimSpace(value))
	if separator := strings.IndexAny(value, "-_"); separator > 0 {
		value = value[:separator]
	}
	return value
}

func sameCanonicalMediaType(left, right string) bool {
	return strings.EqualFold(strings.TrimSpace(left), strings.TrimSpace(right))
}

func canonicalMatchedDecision(workID string, method CanonicalMatchMethod, confidence float64, evidence []string) CanonicalMatchDecision {
	return CanonicalMatchDecision{
		WorkID: workID, Method: method, Confidence: confidence,
		AlgorithmVersion: canonicalMatchAlgorithmVersion, Evidence: evidence,
		CandidateWorkIDs: []string{workID},
	}
}

func canonicalAmbiguousDecision(matches []CanonicalWorkIdentity, evidence string) CanonicalMatchDecision {
	ids := make([]string, 0, len(matches))
	for _, match := range matches {
		ids = append(ids, match.WorkID)
	}
	sort.Strings(ids)
	return CanonicalMatchDecision{
		Method: CanonicalMatchAmbiguous, AlgorithmVersion: canonicalMatchAlgorithmVersion,
		Evidence: []string{evidence}, CandidateWorkIDs: ids, ReviewRequired: true,
	}
}
