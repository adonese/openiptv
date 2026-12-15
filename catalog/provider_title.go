package main

import (
	"regexp"
	"sort"
	"strconv"
	"strings"
	"unicode"

	"golang.org/x/text/language"
)

// providerTitleParserVersion is reported on every presentation. Content
// identity snapshots record the version they were derived with, and a store
// re-derives them at startup when it changes (refreshContentIdentitiesForParser).
const providerTitleParserVersion = "provider-title-v5"

const (
	presentationProvenanceProviderTitle = "provider_title"
	presentationBurnedInLikely          = "LIKELY"
)

var (
	providerTitleYearSuffix = regexp.MustCompile(`(?i)\s*[\[(](18\d{2}|19\d{2}|20\d{2}|21\d{2}|2200)[\])]\s*$`)
	// providerSectionLabel is the shape of a provider's own section label that
	// the vocabulary tables below do not know: 1-4 hyphen-joined parts of
	// capitals, digits and "+", as in SOC, TOP, AMZ, 4K-A+, AR-IN-S, DSC+D.
	providerSectionLabel = regexp.MustCompile(`^[A-Z0-9+]+(?:-[A-Z0-9+]+){0,3}$`)
	// A label whose separator lost its second space ("SC -True Fear (2024)",
	// "IN -- Crushed") or that split around it ("4K -SC- Dune").
	providerTightLabelSeparator = regexp.MustCompile(`^([A-Z0-9+]+(?:-[A-Z0-9+]+){0,3}) +-+ *([^ -])`)
	providerSplitLabelSeparator = regexp.MustCompile(`^([A-Z0-9+]+) +-([A-Z0-9+]+)- +([^ -])`)
)

const (
	maximumProviderSectionLabelLength = 16
	// A section label outside the vocabulary tables carries no structured
	// meaning: it yields no tags, and its confidence sits with a single known
	// label's rather than a composite's.
	providerSectionLabelConfidence = 0.75
)

var providerCountryCodes = map[string]struct{}{
	"AE": {}, "AR": {}, "AU": {}, "BR": {}, "CA": {}, "DE": {}, "ES": {},
	"FR": {}, "GB": {}, "GR": {}, "IN": {}, "IT": {}, "JP": {}, "KR": {},
	"IR": {}, "MX": {}, "NL": {}, "PL": {}, "PT": {}, "QC": {}, "RU": {}, "TR": {},
	"UK": {}, "US": {},
}

var providerLanguageCodes = map[string]string{
	"AR": "ar", "ARA": "ar", "DE": "de", "DEU": "de", "EN": "en", "ENG": "en",
	"ES": "es", "SPA": "es", "FA": "fa", "FAS": "fa", "FR": "fr", "FRA": "fr",
	"EL": "el", "HE": "he", "HI": "hi", "HIN": "hi",
	"IT": "it", "ITA": "it", "JA": "ja", "JPN": "ja",
	"KO": "ko", "KOR": "ko", "NL": "nl", "NLD": "nl", "PL": "pl", "POL": "pl",
	"PT": "pt", "POR": "pt", "RU": "ru", "RUS": "ru", "TR": "tr", "TUR": "tr",
	"UR": "ur", "URD": "ur", "ZH": "zh", "QC": "fr",
}

var providerQualityTags = map[string]string{
	"8K": "8K", "4K": "4K", "UHD": "UHD", "FHD": "FHD", "HD": "HD", "HDR": "HDR",
	"HDR10": "HDR10", "DV": "DV", "SD": "SD", "720P": "720P", "1080": "1080P",
	"1080P": "1080P", "2160P": "2160P",
}

var providerServiceTags = map[string]string{
	"NETFLIX": "NETFLIX", "NF": "NF", "AMAZON": "AMAZON", "AMZN": "AMZN",
	"PRIME": "PRIME", "D+": "D+", "DISNEY+": "DISNEY+", "DSNP": "DSNP",
	"HBO": "HBO", "HMAX": "HMAX", "MAX": "MAX", "APPLETV+": "APPLETV+",
	"ATVP": "ATVP", "OSN": "OSN", "SHAHID": "SHAHID",
}

var providerSubtitleTags = map[string]string{
	"SUB": "SUB", "SUBS": "SUBS", "SUBBED": "SUBBED", "SUBTITLE": "SUBS",
	"SUBTITLES": "SUBS", "HARDSUB": "HARDSUB", "HARDSUBS": "HARDSUBS",
	"CC": "CC", "SDH": "SDH",
}

var providerBurnedInSubtitleMarkers = map[string]struct{}{
	"SUB": {}, "SUBS": {}, "SUBBED": {}, "SUBTITLE": {}, "SUBTITLES": {},
	"HARDSUB": {}, "HARDSUBS": {},
}

var providerSourceTags = map[string]string{
	"DUB": "DUB", "DUBBED": "DUB", "DO": "DO", "WEB": "WEB", "WEBDL": "WEBDL",
	"BLURAY": "BLURAY", "BD": "BD", "REMUX": "REMUX",
}

// ParseProviderTitle interprets only anchored, provider-style decorations. It
// never discards the raw value, which remains Media.Name, and it exposes the
// confidence/version needed for clients to fall back safely as rules evolve.
//
// It reads a movie or series name. Live channel names use parseLiveProviderTitle.
func ParseProviderTitle(raw string) MediaPresentation {
	return parseProviderPresentation(raw, providerTitleOptions{})
}

// parseLiveProviderTitle leaves unknown capitalized labels on channel names,
// whose brands are often written in capitals ("NEXT | LAL - LAKERS").
func parseLiveProviderTitle(raw string) MediaPresentation {
	return parseProviderPresentation(raw, providerTitleOptions{channel: true})
}

func parseProviderPresentation(raw string, options providerTitleOptions) MediaPresentation {
	presentation := parseProviderTitle(raw, options)
	// A translated title that a provider appended in another script comes off the display title
	// only. Clients check exact-work identity proofs against the canonical title and year, so
	// those keep the interpretation that durable identities were built with.
	options.stripTranslatedTitle = true
	if display := parseProviderTitle(raw, options); display.DisplayTitle != presentation.DisplayTitle {
		presentation.DisplayTitle = display.DisplayTitle
		if presentation.Prefix == "" {
			presentation.Prefix = display.Prefix
		}
		if presentation.Year == nil {
			presentation.DisplayYear = display.Year
		}
		if display.Confidence < presentation.Confidence {
			presentation.Confidence = display.Confidence
		}
	}
	return presentation
}

// parseProviderSearchTitle drops a trailing translated title from the canonical
// title too, for looking a work up by name (TMDB enrichment). It belongs to the
// recommendation index, so it reads titles as parseProviderIndexTitle does.
func parseProviderSearchTitle(raw string) MediaPresentation {
	return parseProviderTitle(raw, providerTitleOptions{stripTranslatedTitle: true, recommendationIndex: true})
}

// parseProviderIdentityTitle is the interpretation that exact-work identities
// are built with: content identity title keys, progress keys and recommendation
// edition signatures. It keeps a trailing translated title, so a display rule
// cannot move existing progress. Its canonical title equals ParseProviderTitle's:
// clients check exact-work proofs against it.
func parseProviderIdentityTitle(raw string) MediaPresentation {
	return parseProviderTitle(raw, providerTitleOptions{})
}

// parseProviderIndexTitle is the interpretation that the recommendation index
// hashed and matched canonical works with (provider-title-v4): no section
// labels outside the vocabulary tables and no repair of a title's start. An
// indexed offer whose identity input changes goes to review and leaves
// recommendations, so this parse stays fixed while the others improve.
func parseProviderIndexTitle(raw string) MediaPresentation {
	return parseProviderTitle(raw, providerTitleOptions{recommendationIndex: true})
}

type providerTitleOptions struct {
	// stripTranslatedTitle drops a trailing title in another script.
	stripTranslatedTitle bool
	// channel keeps a label outside the vocabulary tables: channel brands are
	// often written in capitals.
	channel bool
	// recommendationIndex reproduces provider-title-v4 (parseProviderIndexTitle).
	recommendationIndex bool
}

func parseProviderTitle(raw string, options providerTitleOptions) MediaPresentation {
	raw = strings.TrimSpace(raw)
	presentation := MediaPresentation{
		DisplayTitle: raw, CanonicalTitle: raw, Confidence: 1,
		Provenance: presentationProvenanceProviderTitle, ParserVersion: providerTitleParserVersion,
	}
	if raw == "" {
		return presentation
	}

	title := raw
	if !options.recommendationIndex {
		// Providers write no-break spaces around separators ("AR-KH\u00a0- ").
		// Stray combining marks and invisible format characters before a label
		// ("\u0650AJ - ...") belong to no letter and would hide the label.
		title = trimLeadingProviderInvisibles(strings.Map(normalizeProviderSpace, title))
		if title == "" {
			return presentation
		}
		if !options.channel {
			if options.stripTranslatedTitle {
				title = displayBidiMarks.Replace(title)
				if match := displayCompactPackage.FindStringSubmatchIndex(title); match != nil {
					prefix := strings.TrimRight(strings.TrimSpace(title[:match[1]]), " .-")
					if locale, region := providerPrefixLocale(prefix); match[2] >= 0 || locale != "" || region != "" {
						title = prefix + " - " + title[match[1]:]
					}
				}
			}
			title = repairProviderLabelSeparator(title)
		}
	}
	confidence := 1.0
	tags := make(map[string]struct{})
	if remainder, classified := splitVIPProviderTitle(title); classified {
		presentation.Prefix = "VIP"
		title = remainder
		tags[vipPresentationTag] = struct{}{}
		confidence = minFloat(confidence, 0.99)
	}

	strippedLabel := ""
	if prefix, remainder, parsed, prefixConfidence, prefixTags, subtitleLanguages := parseProviderTitlePrefix(title); parsed {
		if presentation.Prefix == "" {
			presentation.Prefix = prefix
		}
		strippedLabel = prefix
		title = remainder
		confidence = minFloat(confidence, prefixConfidence)
		for _, tag := range prefixTags {
			tags[tag] = struct{}{}
		}
		if len(subtitleLanguages) > 0 {
			hintConfidence := 0.80
			for _, tag := range prefixTags {
				if tag == "SUBTITLE:HARDSUB" || tag == "SUBTITLE:HARDSUBS" {
					hintConfidence = 0.90
				}
			}
			presentation.SubtitleHint = &PresentationSubtitleHint{
				BurnedIn: presentationBurnedInLikely, Languages: subtitleLanguages,
				Confidence: hintConfidence, Provenance: presentationProvenanceProviderTitle,
			}
		}
	} else if label, remainder, found := splitProviderSectionLabel(title); found && !options.channel && !options.recommendationIndex {
		if presentation.Prefix == "" {
			presentation.Prefix = label
		}
		strippedLabel = label
		title = remainder
		confidence = minFloat(confidence, providerSectionLabelConfidence)
	}
	if !options.recommendationIndex {
		// A label can leave a right-to-left mark or a stray kasra before the
		// title ("4K-A+ - \u0650\u0650Black Bird").
		title = trimLeadingProviderInvisibles(title)
		if options.stripTranslatedTitle && !options.channel && strippedLabel != "" {
			title = repairProviderLabelSeparator(title)
		}
		if remainder, repeated := trimRepeatedProviderLabel(strippedLabel, title); repeated {
			title = remainder
		}
	}

	if options.stripTranslatedTitle && !options.channel && !options.recommendationIndex {
		if clean := displayVODName(title, strippedLabel != ""); clean != title {
			title = clean
			confidence = minFloat(confidence, 0.90)
		}
	}
	for {
		trimmed, tag, ok := trimProviderQualitySuffix(title)
		if !ok {
			break
		}
		title = trimmed
		tags["QUALITY:"+tag] = struct{}{}
		confidence = minFloat(confidence, 0.94)
	}

	if match := providerTitleYearSuffix.FindStringSubmatch(title); len(match) == 2 {
		if year, err := strconv.Atoi(match[1]); err == nil {
			presentation.Year = &year
			title = strings.TrimSpace(title[:len(title)-len(match[0])])
			confidence = minFloat(confidence, 0.98)
		}
	}

	if trimmed, country, ok := trimProviderCountrySuffix(title); ok {
		presentation.Country = country
		title = trimmed
		confidence = minFloat(confidence, 0.90)
		// Some provider names put territory after year; accept either order.
		if match := providerTitleYearSuffix.FindStringSubmatch(title); len(match) == 2 {
			if year, err := strconv.Atoi(match[1]); err == nil {
				presentation.Year = &year
				title = strings.TrimSpace(title[:len(title)-len(match[0])])
			}
		}
	}

	if options.stripTranslatedTitle {
		if trimmed, ok := providerTranslatedTitle(title, options.channel); ok {
			title = trimmed
			confidence = minFloat(confidence, 0.90)
			// A provider can put both the year and market before the translation.
			if base, country, ok := trimProviderCountrySuffix(title); ok {
				title = base
				presentation.Country = country
			}
			if presentation.Year == nil {
				if match := providerTitleYearSuffix.FindStringSubmatch(title); len(match) == 2 {
					if year, err := strconv.Atoi(match[1]); err == nil {
						presentation.Year = &year
						title = strings.TrimSpace(title[:len(title)-len(match[0])])
					}
				}
			}
		}
	}

	title = strings.TrimSpace(strings.Trim(title, "-|–— "))
	if title == "" {
		// A malformed/all-decoration label is not allowed to erase the only
		// usable title.
		title = raw
		confidence = 0
	}
	presentation.DisplayTitle = title
	presentation.CanonicalTitle = title
	presentation.Confidence = confidence
	if len(tags) != 0 {
		presentation.Tags = make([]string, 0, len(tags))
		for tag := range tags {
			presentation.Tags = append(presentation.Tags, tag)
		}
		sort.Strings(presentation.Tags)
	}
	return presentation
}

var bilingualDivider = regexp.MustCompile(`[|–—-]`)

// A leading local name needs a field boundary. A trailing Latin word alone
// can be part of an Arabic title. Same-script pairs need a matched work.
func providerTranslatedTitle(title string, channel bool) (string, bool) {
	if !channel && strings.ContainsAny(title, "|-–—") {
		for _, div := range bilingualDivider.FindAllStringIndex(title, -1) {
			left, right := strings.TrimSpace(title[:div[0]]), strings.TrimSpace(title[div[1]:])
			if isLocalTitleHalf(left) && isLatinTitleHalf(right) {
				return right, true
			}
			if isLocalTitleHalf(right) && isLatinTitleHalf(left) {
				return left, true
			}
		}
	}
	return trimTrailingTranslatedTitle(title)
}

func isLatinLetter(r rune) bool { return unicode.Is(unicode.Latin, r) }

func isLocalTitleHalf(value string) bool {
	return strings.ContainsFunc(value, unicode.IsLetter) && !strings.ContainsFunc(value, isLatinLetter)
}

func isLatinTitleHalf(value string) bool {
	if !strings.ContainsFunc(value, isLatinLetter) || strings.ContainsFunc(value, func(r rune) bool {
		return unicode.IsLetter(r) && !unicode.Is(unicode.Latin, r)
	}) {
		return false
	}
	// "HD" and "DUB" are editions, even when the provider uses a pipe.
	if displayEpisodeCode.FindString(value) == value {
		return false
	}
	tag := strings.ToUpper(value)
	return !displayTechnicalWord.MatchString(value) && providerQualityTags[tag] == "" &&
		providerSubtitleTags[tag] == "" && providerSourceTags[tag] == ""
}

// trimTrailingTranslatedTitle removes a translation that a provider appended
// in another script, such as "Leverage: Redemption قدرت: رستگاری". The title
// must start with Latin words, and everything kept must be Latin or
// script-neutral (digits, punctuation). Titles written wholly or first in
// another script are left alone.
func trimTrailingTranslatedTitle(title string) (string, bool) {
	type word struct {
		start  int
		script textScript
	}
	words := make([]word, 0, 8)
	start := -1
	for index, r := range title {
		if unicode.IsSpace(r) {
			if start >= 0 {
				words = append(words, word{start: start, script: dominantScript(title[start:index])})
				start = -1
			}
			continue
		}
		if start < 0 {
			start = index
		}
	}
	if start >= 0 {
		words = append(words, word{start: start, script: dominantScript(title[start:])})
	}
	// cut is the first word of the trailing run in another script. Script-
	// neutral words inside the run go with it; those before it are kept.
	cut := -1
trailing:
	for index := len(words) - 1; index >= 0; index-- {
		switch words[index].script {
		case scriptNone:
		case scriptLatin:
			break trailing
		default:
			cut = index
		}
	}
	if cut <= 0 {
		return title, false
	}
	latinKept := false
	for _, kept := range words[:cut] {
		switch kept.script {
		case scriptNone:
		case scriptLatin:
			latinKept = true
		default:
			return title, false
		}
	}
	trimmed := strings.TrimSpace(strings.TrimRight(title[:words[cut].start], " -|–—:/·,"))
	if !latinKept || trimmed == "" {
		return title, false
	}
	return trimmed, true
}

// splitProviderSectionLabel splits a leading section label that the vocabulary
// tables do not know ("SOC - Venezuela - Mexico 26.06.2024" -> SOC). The label
// is written in capitals in the raw name, has at least two characters with a
// letter, and is followed by " - " and a remainder with a letter or digit.
// Only the first label is removed: the remainder is the title, even when it
// has its own " - ". Lower-case and digit-only starts ("007 - Octopussy") stay.
func splitProviderSectionLabel(raw string) (string, string, bool) {
	separatorAt := strings.Index(raw, " - ")
	if separatorAt <= 0 {
		return "", raw, false
	}
	if other, _ := providerTitleSeparator(raw); other < separatorAt {
		// An en or em dash comes first: that is not a provider label.
		return "", raw, false
	}
	label := strings.TrimSpace(raw[:separatorAt])
	if len(label) < 2 || len(label) > maximumProviderSectionLabelLength ||
		!providerSectionLabel.MatchString(label) || !strings.ContainsFunc(label, isASCIIUpper) {
		return "", raw, false
	}
	remainder := trimLeadingProviderInvisibles(raw[separatorAt+len(" - "):])
	if !strings.ContainsFunc(remainder, func(r rune) bool { return unicode.IsLetter(r) || unicode.IsDigit(r) }) {
		return "", raw, false
	}
	return label, remainder, true
}

func isASCIIUpper(r rune) bool { return r >= 'A' && r <= 'Z' }

// repairProviderLabelSeparator restores " - " after a leading label written in
// capitals whose separator a provider mistyped, so the label parses like any
// other: "SC -True Fear" and "IN -- Crushed" become "SC - True Fear" and
// "IN - Crushed", "4K -SC- Dune" becomes "4K-SC - Dune". A well-formed
// separator reads back unchanged.
func repairProviderLabelSeparator(title string) string {
	if match := providerSplitLabelSeparator.FindStringSubmatchIndex(title); match != nil {
		if label := title[match[2]:match[3]] + "-" + title[match[4]:match[5]]; len(label) <= maximumProviderSectionLabelLength {
			return label + " - " + title[match[6]:]
		}
	}
	if match := providerTightLabelSeparator.FindStringSubmatchIndex(title); match != nil {
		label := title[match[2]:match[3]]
		if len(label) >= 2 && len(label) <= maximumProviderSectionLabelLength && strings.ContainsFunc(label, isASCIIUpper) {
			return label + " - " + title[match[4]:]
		}
	}
	return title
}

// trimRepeatedProviderLabel removes a second label that repeats the first one
// ("NL - NL - The Fugitive", "4K-AR - AR-SUBS - Alien (1979)"). The second label
// must be written in capitals, be fully known to the vocabulary tables and share
// a token with the first, so a title such as "SOC - AZ - Elfsborg", "GR - USA -
// Paraguay" or "IT - It - Capitolo due" keeps its own first word.
func trimRepeatedProviderLabel(first, title string) (string, bool) {
	if first == "" {
		return title, false
	}
	prefix, remainder, parsed, _, _, _ := parseProviderTitlePrefix(title)
	if !parsed || strings.ToUpper(prefix) != prefix || !strings.ContainsFunc(prefix, isASCIIUpper) {
		return title, false
	}
	firstTokens := make(map[string]struct{})
	for _, part := range providerPrefixParts(first) {
		firstTokens[normalizeProviderToken(part)] = struct{}{}
	}
	for _, part := range providerPrefixParts(prefix) {
		if _, shared := firstTokens[normalizeProviderToken(part)]; shared {
			return trimLeadingProviderInvisibles(remainder), true
		}
	}
	return title, false
}

// normalizeProviderSpace maps every Unicode space to an ASCII space. Title keys
// already fold them (strings.Fields), so only label detection changes.
func normalizeProviderSpace(r rune) rune {
	if unicode.IsSpace(r) {
		return ' '
	}
	return r
}

// trimLeadingProviderInvisibles removes spaces, combining marks (Mn) and format
// characters (Cf) from the start of a title, and spaces from its end. Providers
// leave Arabic kasra (U+0650) and right-to-left marks (U+200F) there; nothing
// visible depends on them because a leading mark has no letter to attach to.
func trimLeadingProviderInvisibles(value string) string {
	return strings.TrimRightFunc(strings.TrimLeftFunc(value, func(r rune) bool {
		return unicode.IsSpace(r) || unicode.Is(unicode.Mn, r) || unicode.Is(unicode.Cf, r)
	}), unicode.IsSpace)
}

func parseProviderTitlePrefix(raw string) (string, string, bool, float64, []string, []string) {
	separatorAt, separatorLength := providerTitleSeparator(raw)
	if separatorAt <= 0 {
		return "", raw, false, 0, nil, nil
	}
	prefix := strings.TrimSpace(raw[:separatorAt])
	remainder := strings.TrimSpace(raw[separatorAt+separatorLength:])
	if prefix == "" || remainder == "" || len(prefix) > 48 {
		return "", raw, false, 0, nil, nil
	}
	parts := providerPrefixParts(prefix)
	if len(parts) == 0 || len(parts) > 8 {
		return "", raw, false, 0, nil, nil
	}
	burnedInSubtitleMarker := false
	languages := make(map[string]struct{})
	structuredTags := make(map[string]struct{})
	for _, part := range parts {
		upper := normalizeProviderToken(part)
		if languageCode, regionCode := providerPrefixLocale(upper); languageCode != "" {
			structuredTags["LANGUAGE:"+upper] = struct{}{}
			continue
		} else if regionCode != "" {
			structuredTags["REGION:"+regionCode] = struct{}{}
			continue
		}
		if value := providerSubtitleTags[upper]; value != "" {
			structuredTags["SUBTITLE:"+value] = struct{}{}
			if _, likelyBurnedIn := providerBurnedInSubtitleMarkers[upper]; likelyBurnedIn {
				burnedInSubtitleMarker = true
			}
			continue
		}
		if value := providerQualityTags[upper]; value != "" {
			structuredTags["QUALITY:"+value] = struct{}{}
			continue
		}
		if value := providerServiceTags[upper]; value != "" {
			structuredTags["SERVICE:"+value] = struct{}{}
			continue
		}
		if value := providerSourceTags[upper]; value != "" {
			structuredTags["SOURCE:"+value] = struct{}{}
			continue
		}
		return "", raw, false, 0, nil, nil
	}
	if burnedInSubtitleMarker {
		for _, part := range parts {
			if language := providerLanguageCodes[normalizeProviderToken(part)]; language != "" {
				languages[language] = struct{}{}
			}
		}
	}
	confidence := 0.72
	if burnedInSubtitleMarker {
		confidence = 0.95
	} else if len(parts) > 1 {
		confidence = 0.82
	}
	orderedLanguages := make([]string, 0, len(languages))
	for language := range languages {
		orderedLanguages = append(orderedLanguages, language)
	}
	sort.Strings(orderedLanguages)
	orderedTags := make([]string, 0, len(structuredTags))
	for tag := range structuredTags {
		orderedTags = append(orderedTags, tag)
	}
	sort.Strings(orderedTags)
	return prefix, remainder, true, confidence, orderedTags, orderedLanguages
}

// providerPrefixLocale recognizes locale-shaped provider prefixes without a
// feed-specific allow-list. Controlled non-locale decorations win first, then
// known provider language conventions, then any valid ISO region from CLDR.
func providerPrefixLocale(value string) (string, string) {
	value = normalizeProviderToken(value)
	if providerSubtitleTags[value] != "" || providerQualityTags[value] != "" ||
		providerServiceTags[value] != "" || providerSourceTags[value] != "" {
		return "", ""
	}
	if languageCode := providerLanguageCodes[value]; languageCode != "" {
		return languageCode, ""
	}
	region, err := language.ParseRegion(value)
	if err != nil {
		return "", ""
	}
	return "", strings.ToUpper(region.String())
}

func providerTitleSeparator(value string) (int, int) {
	best := -1
	length := 0
	for _, separator := range []string{" - ", " – ", " — "} {
		if index := strings.Index(value, separator); index > 0 && (best == -1 || index < best) {
			best = index
			length = len(separator)
		}
	}
	return best, length
}

func providerPrefixParts(prefix string) []string {
	prefix = strings.TrimSpace(strings.TrimSuffix(strings.TrimPrefix(strings.TrimSpace(prefix), "["), "]"))
	parts := strings.FieldsFunc(prefix, func(char rune) bool {
		return char == '-' || char == '_' || char == '/' || char == '|' || char == '·' ||
			char == ',' || char == ' ' || char == '\t'
	})
	result := parts[:0]
	for _, part := range parts {
		if part = strings.TrimSpace(part); part != "" {
			result = append(result, part)
		}
	}
	return result
}

func normalizeProviderToken(value string) string {
	value = strings.ToUpper(strings.TrimSpace(value))
	value = strings.Join(strings.Fields(value), " ")
	return value
}

func trimProviderQualitySuffix(title string) (string, string, bool) {
	title = strings.TrimSpace(title)
	if len(title) < 3 {
		return title, "", false
	}
	for _, brackets := range [][2]byte{{'(', ')'}, {'[', ']'}} {
		if title[len(title)-1] != brackets[1] {
			continue
		}
		open := strings.LastIndexByte(title, brackets[0])
		if open < 0 {
			continue
		}
		value := normalizeProviderToken(title[open+1 : len(title)-1])
		if tag, found := providerQualityTags[value]; found {
			return strings.TrimSpace(title[:open]), tag, true
		}
	}
	return title, "", false
}

func trimProviderCountrySuffix(title string) (string, string, bool) {
	title = strings.TrimSpace(title)
	if len(title) < 4 || title[len(title)-1] != ')' {
		return title, "", false
	}
	open := strings.LastIndexByte(title, '(')
	if open < 0 {
		return title, "", false
	}
	country := normalizeProviderToken(title[open+1 : len(title)-1])
	prefix := strings.TrimSpace(title[:open])
	if _, found := providerCountryCodes[country]; !found {
		// Extend beyond the controlled legacy suffix vocabulary only when a
		// valid ISO region follows an explicit release year. That shape is
		// strong enough to avoid treating ordinary short parentheticals as a
		// country while allowing unseen catalog regions to emerge dynamically.
		if _, err := language.ParseRegion(country); err != nil || !providerTitleYearSuffix.MatchString(prefix) {
			return title, "", false
		}
	}
	return prefix, country, true
}

func minFloat(left, right float64) float64 {
	if left < right {
		return left
	}
	return right
}

func populateMediaDerived(media *Media) {
	if media == nil {
		return
	}
	if media.Type == ContentLive {
		media.Presentation = parseLiveProviderTitle(media.Name)
	} else {
		media.Presentation = ParseProviderTitle(media.Name)
	}
	// Films filed under market sections whose sampled copies had burned-in
	// subtitles get the same likely hint. Display only: identities never read
	// it. Only films were sampled, and live channels and series (TR holds many
	// Turkish originals) share those prefixes.
	if media.Type == ContentMovie && media.Presentation.SubtitleHint == nil {
		if languages := editionMarketBurnedInLanguages(media.Name); len(languages) > 0 {
			media.Presentation.SubtitleHint = &PresentationSubtitleHint{
				BurnedIn: presentationBurnedInLikely, Languages: languages,
				Confidence: 0.75, Provenance: providerMarketProvenance,
			}
		}
	}
	media.IsVIP = media.Type == ContentLive && isVIPProviderTitle(media.Name)
	if media.Presentation.Year == nil && media.Year != nil {
		value := *media.Year
		media.Presentation.Year = &value
	}
	applyDisplayFields(media)
	media.ExternalIDs = externalIDsFromMetadata(media.Metadata)
}

func externalIDsFromMetadata(metadata map[string]string) map[string]string {
	result := make(map[string]string, 3)
	for _, identity := range []struct {
		name string
		keys []string
	}{
		{name: "tmdb", keys: []string{"tmdb_id", "tmdb"}},
		{name: "imdb", keys: []string{"imdb_id", "imdb"}},
		{name: "tvdb", keys: []string{"tvdb_id", "tvdb"}},
	} {
		for _, key := range identity.keys {
			value := strings.TrimSpace(metadata[key])
			if value != "" && len(value) <= 128 && metadataOpaqueIdentifier.MatchString(value) {
				result[identity.name] = value
				break
			}
		}
	}
	if len(result) == 0 {
		return nil
	}
	return result
}
