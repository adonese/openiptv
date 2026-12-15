package main

import (
	"math"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"unicode"

	"golang.org/x/text/language"
	"golang.org/x/text/unicode/norm"
)

// Display-only syntax. Canonical titles, provider IDs and the year used in
// exact-work proofs continue to come from the identity parser.
const displayTechnicalToken = `(?:3840\s*[x×]\s*2160|1920\s*[x×]\s*1080|1280\s*[x×]\s*720|(?:3840|2160|1080|720|576|480)[pi](?:50|60)?\+?|[1-9]\d{1,2}\s*fps|[48]k|uhd|fhd|hd|sd|raw|hevc|h\.?26[45]|hdr10\+?|hdr|dv)`

var (
	displayTechnicalTail       = regexp.MustCompile(`(?i)(?:\s+|\s*[/&|·]\s*|\s*[\[(])(` + displayTechnicalToken + `)[\])]?\.?$`)
	displayTechnicalWord       = regexp.MustCompile(`(?i)^` + displayTechnicalToken + `$`)
	displayEventTail           = regexp.MustCompile(`(?i)\s+\((?:(live)[- ]+)?event( only)?\)$`)
	displayFormatPair          = regexp.MustCompile(`(?i)\s+\((fhd|hd|uhd|4k)@(\d{2,3}fps)\)`)
	displayLiveHead            = regexp.MustCompile(`^([A-Z0-9][A-Z0-9+&._-]{0,15})\s*([:|])\s*(.+)$`)
	displayEditionTail         = regexp.MustCompile(`(?i)(?:\s+[-–—|]\s*|\s*[\[(]\s*|\s+)(?:(?:english|hindi|urdu|turkish|persian|arabic|tagalog)\s+)?(?:dubbed|دوبله(?: فارسی)?|مدبلج(?:ة)?|مترجم(?:ة)?|מדובב|डब|vostfr|ger sub)\s*[\])]?$|\s*[\[(](?:complete|cam|hq|[a-z]{2,3} (?:audio|dub|subs?|gesproken))[\])]$`)
	displayCompactPackage      = regexp.MustCompile(`^((?:[48]K-[A-Z]{2}|[A-Z]{2}-[48]K))\s*[-.]\s+|^([A-Z]{2})-\s+`)
	displayRedundantResolution = regexp.MustCompile(`(?i)\b4k\s+(?:3840|2160)p\b`)
	displayBidiMarks           = strings.NewReplacer("\u061c", "", "\u200e", "", "\u200f", "")
	displayRegionHead          = regexp.MustCompile(`^\s*\(\s*[A-Z]{2,3}\s*\)\s*`)
	displayRegionTail          = regexp.MustCompile(`\s*\(\s*([A-Z]{2,3})\s*\)$`)
	displayFileName            = regexp.MustCompile(`(?i)^(.+)\.((?:19|20)\d{2})\.(?:720|1080|2160)p\..+$`)
	displayTranslatedYear      = regexp.MustCompile(`(?i)[\[(](?:18|19|20|21)\d{2}[\])]`)
	displayEpisodeCode         = regexp.MustCompile(`(?i)\b(?:S\s*\d{1,3}\s*[-.]?\s*E\s*\d{1,4}|\d{1,2}x\d{1,4})\b`)
	displayRank                = regexp.MustCompile(`^\d{1,4}[.)]\s+(.+)$`)
	displayTechnicalSpelling   = strings.NewReplacer(" ", "", ".", "", "×", "X")
)

func displayFold(raw string) string {
	return strings.Join(strings.Fields(liveDirectoryNameRunes.Replace(norm.NFKC.String(liveDirectorySuperscripts(raw)))), " ")
}

func addDisplayTag(tags []string, tag string) []string {
	if tag != "" && !slices.Contains(tags, tag) {
		return append(tags, tag)
	}
	return tags
}

// Strip complete trailing tokens only. A category called "4K" or a station
// named "Raw" must still have a name. Tags follow reading order.
func splitDisplayTechnical(title string, movie bool) (string, []string) {
	title = strings.TrimSpace(strings.TrimRight(title, "◉●☼️"))
	var tags []string
	for {
		m := displayTechnicalTail.FindStringSubmatchIndex(title)
		if m == nil || m[0] == 0 {
			break
		}
		head := strings.TrimRight(title[:m[0]], " /&|·")
		token := title[m[2]:m[3]]
		if movie && strings.EqualFold(token, "raw") && token != "RAW" && !strings.HasSuffix(title, ")") && !strings.HasSuffix(title, "]") {
			break
		}
		if head == "" || strings.EqualFold(head, "WWE") && strings.EqualFold(title[m[2]:m[3]], "RAW") {
			break
		}
		tag := strings.ToUpper(displayTechnicalSpelling.Replace(token))
		if strings.Contains(tag, "P+") || strings.Contains(tag, "I+") {
			tag = strings.TrimSuffix(tag, "+")
		}
		tags = append(tags, tag)
		title = head
	}
	slices.Reverse(tags)
	return title, tags
}

func displayCategoryName(raw string) string {
	text := displayFold(raw)
	prefix, body := splitCategoryName(text)
	if prefix == "" {
		if head, rest, ok := strings.Cut(text, " - "); ok && providerSectionLabel.MatchString(head) && len(head) <= maximumProviderSectionLabelLength && rest != "" {
			prefix, body = head, rest
		}
	}
	body = displayRedundantResolution.ReplaceAllString(body, "4K")
	body, _ = splitDisplayTechnical(body, false)
	if displayTechnicalWord.MatchString(body) {
		body = strings.ToUpper(body)
	} else {
		body = liveDirectoryCase(strings.Join(strings.Fields(strings.ReplaceAll(body, "|", " · ")), " "))
	}
	if prefix != "" {
		if len(prefix) > 2 {
			prefix = liveDirectoryCase(prefix)
		}
		if prefix == "4K" && strings.EqualFold(body, "UHD") {
			return prefix
		}
		return prefix + " · " + body
	}
	return body
}

// Keep event qualifiers visible after extracting the technical tokens that
// precede them. Some listings also label a format pair inside the name.
func displayLiveTechnical(title string) (string, []string) {
	qualifier := ""
	if m := displayEventTail.FindStringSubmatchIndex(title); m != nil && m[0] > 0 {
		qualifier = " (Event)"
		if m[2] >= 0 {
			qualifier = " (Live event)"
		}
		if m[4] >= 0 {
			qualifier = " (Event only)"
		}
		title = title[:m[0]]
	}
	var tags []string
	if strings.Contains(title, "@") {
		if m := displayFormatPair.FindStringSubmatchIndex(title); m != nil && m[0] > 0 {
			tags = append(tags, strings.ToUpper(title[m[2]:m[3]]), strings.ToUpper(title[m[4]:m[5]]))
			title = title[:m[0]] + title[m[1]:]
		}
	}
	// NM is a package marker only when it follows a technical tail.
	if base, ok := strings.CutSuffix(title, " NM"); ok && displayTechnicalTail.MatchString(base) {
		title = base
	}
	clean, suffixTags := splitDisplayTechnical(title, false)
	return liveDirectoryCase(clean) + qualifier, append(tags, suffixTags...)
}

// Provider editions sometimes put the translated name after the release
// year, starting with punctuation or a localized numeral. The year is a
// field boundary even when neither title contains a Latin letter (e.g. 2049).
func displayVODName(title string, edition bool) string {
	title = strings.Join(strings.Fields(norm.NFKC.String(title)), " ")
	if file := displayFileName.FindStringSubmatch(title); file != nil {
		return strings.ReplaceAll(file[1], ".", " ") + " (" + file[2] + ")"
	}
	title = stripDisplayEdition(title)
	if edition {
		// Country codes without a release year can be ambiguous for work
		// matching, but on a labeled edition they are presentation metadata.
		if region := displayRegionTail.FindStringSubmatchIndex(title); region != nil && region[0] > 0 {
			if code, err := language.ParseRegion(title[region[2]:region[3]]); err == nil && code.IsCountry() {
				if _, _, known := trimProviderCountrySuffix(title); !known {
					title = strings.TrimSpace(title[:region[0]])
				}
			}
		}
	}
	if year := displayTranslatedYear.FindStringIndex(title); year != nil && year[0] > 0 {
		base := strings.TrimSpace(title[:year[0]])
		tail := strings.TrimSpace(title[year[1]:])
		// A territory may sit on either side of the translated field.
		tail = displayRegionHead.ReplaceAllString(tail, "")
		tail = displayRegionTail.ReplaceAllString(tail, "")
		latinOrNumeric := !strings.ContainsFunc(base, func(r rune) bool { return unicode.IsLetter(r) && !isLatinLetter(r) })
		if latinOrNumeric && (isLocalTitleHalf(tail) || strings.ContainsFunc(tail, func(r rune) bool { return unicode.Is(unicode.Arabic, r) })) {
			return title[:year[1]]
		}
		if isLocalTitleHalf(base) && isLatinTitleHalf(strings.TrimSpace(tail)) {
			return strings.TrimSpace(tail) + " " + title[year[0]:year[1]]
		}
	}
	return title
}

func stripDisplayEdition(title string) string {
	if tag := displayEditionTail.FindStringIndex(title); tag != nil && tag[0] > 0 {
		return strings.TrimSpace(title[:tag[0]])
	}
	return title
}

func displayRating(value float64, source string) *DisplayRating {
	if !(value > 0 && value <= 10) || source == "provider" && value >= 9.95 {
		return nil
	}
	return &DisplayRating{Value: math.Round(value*10) / 10, Source: source}
}

func applyDisplayFields(media *Media) {
	p := &media.Presentation
	if p.DisplayYear == nil {
		p.DisplayYear = p.Year
	}
	if media.Rating != nil {
		p.Rating = displayRating(*media.Rating, "provider")
	}
	prefix := p.Prefix
	title := p.DisplayTitle
	if media.Type != ContentLive && prefix == "" {
		if head := displayLiveHead.FindStringSubmatch(title); head != nil {
			// Colon/pipe editions use the same controlled vocabulary as dash editions.
			if _, _, known, _, _, _ := parseProviderTitlePrefix(head[1] + " - " + head[3]); known || head[1] == "TOP" || head[1] == "SC" {
				prefix, title = head[1], head[3]
			}
		}
	}
	if media.Type == ContentLive {
		title = displayFold(liveDirectoryFootball(title))
		if head := displayLiveHead.FindStringSubmatch(title); head != nil {
			lang, region := providerPrefixLocale(head[1])
			if head[2] == ":" || lang != "" || region != "" || providerQualityTags[head[1]] != "" {
				prefix, title = head[1], head[3]
			}
		}
	}
	for _, token := range providerPrefixParts(prefix) {
		tag := strings.ToUpper(token)
		p.LanguageCodes = addDisplayTag(p.LanguageCodes, providerLanguageCodes[tag])
		if displayTechnicalWord.MatchString(tag) {
			p.QualityTags = addDisplayTag(p.QualityTags, tag)
		}
	}
	for _, tag := range p.Tags {
		if value, ok := strings.CutPrefix(tag, "QUALITY:"); ok {
			p.QualityTags = addDisplayTag(p.QualityTags, value)
		}
	}
	if media.Type == ContentLive {
		clean, tags := displayLiveTechnical(title)
		p.DisplayTitle = clean
		for _, tag := range tags {
			p.QualityTags = addDisplayTag(p.QualityTags, tag)
		}
		return
	}
	if prefix != "" {
		clean, tags := splitDisplayTechnical(title, true)
		for _, tag := range tags {
			p.QualityTags = addDisplayTag(p.QualityTags, tag)
		}
		title = clean
		if rank := displayRank.FindStringSubmatch(title); rank != nil {
			title = rank[1]
		}
	}
	title = stripDisplayEdition(title)
	// Only the display year may use evidence revealed by removing a suffix.
	if match := providerTitleYearSuffix.FindStringSubmatchIndex(title); match != nil && match[0] > 0 {
		year, _ := strconv.Atoi(title[match[2]:match[3]])
		title = strings.TrimSpace(title[:match[0]])
		p.DisplayYear = &year
	}
	p.DisplayTitle = title
}

// Only remove the series when it occupies the entire leading field. A series
// called "Harbor" may have an episode called "Harbor Lights".
func displayEpisodeTitle(ep Episode) string {
	if ep.ExternalTitle != "" {
		return ep.ExternalTitle
	}
	title := strings.TrimSpace(ep.Name)
	if before, suffix, found := strings.Cut(title, " - Last"); found && suffix == "" && before != "" {
		title = before
	}
	match := displayEpisodeCode.FindStringIndex(title)
	if match != nil {
		if after := strings.Trim(title[match[1]:], " -–—:|·."); after != "" {
			return after
		}
		title = strings.Trim(title[:match[0]], " -–—:|·.")
	}
	if title != "" {
		title = ParseProviderTitle(title).DisplayTitle
	}
	if title != "" && ep.SeriesName != "" {
		series := ParseProviderTitle(ep.SeriesName).DisplayTitle
		if strings.EqualFold(series, title) {
			title = ""
		} else if match == nil {
			for _, sep := range []string{" - ", " – ", " — ", ": ", " | "} {
				if head, rest, ok := strings.Cut(title, sep); ok && strings.EqualFold(head, series) {
					title = rest
					break
				}
			}
		}
	}
	if !strings.ContainsFunc(title, func(r rune) bool { return unicode.IsLetter(r) || unicode.IsDigit(r) }) && ep.EpisodeNumber > 0 {
		return "Episode " + strconv.Itoa(ep.EpisodeNumber)
	}
	return title
}
