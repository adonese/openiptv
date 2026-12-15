package main

import (
	"regexp"
	"slices"
	"strings"

	"golang.org/x/text/unicode/norm"
)

// Expand only unambiguous aliases, and only on British numbered channels.
// "East W" and "North East Cam", for example, are insufficient to assign a region.
var liveUKRegionAliases = map[string]string{
	"scot": "Scotland", "ni": "Northern Ireland", "yorks": "Yorkshire",
	"channel island": "Channel Islands", "yk li": "East Yorkshire & Lincolnshire",
}

var liveDirectorySlotNumber = regexp.MustCompile(`\b[0-9]+\b`)
var liveBBCNumber = regexp.MustCompile(`(?i)^bbc\s*(?:one|two|three|four|[1-4])\b`)
var liveUKNumberNames = map[string]string{"1": "One", "2": "Two", "3": "Three", "4": "Four"}

// XMLTV identifiers usually concatenate the region name, sometimes abbreviating it.
var liveUKGuideRegions = map[string]string{
	"wales": "Wales", "scotland": "Scotland", "england": "England", "ni": "Northern Ireland", "northernireland": "Northern Ireland",
	"london": "London", "oxford": "Oxford", "cambridge": "Cambridge", "channelisland": "Channel Islands", "channelislands": "Channel Islands",
	"east": "East", "eastmidland": "East Midlands", "eastmidlands": "East Midlands", "eastyorkshirelincolnshire": "East Yorkshire & Lincolnshire",
	"northeastcumbria": "North East & Cumbria", "northwest": "North West", "south": "South", "southeast": "South East",
	"southwest": "South West", "west": "West", "westmidland": "West Midlands", "westmidlands": "West Midlands", "yorkshire": "Yorkshire",
}

func liveBBCGuideRegion(guide, number string) string {
	stem, uk := strings.CutSuffix(strings.ToLower(guide), ".uk")
	if !uk {
		return ""
	}
	stem = strings.TrimSuffix(stem, "hd")
	for _, p := range []string{"bbc" + number, "bbc" + strings.ToLower(liveUKNumberNames[number])} {
		if region, ok := strings.CutPrefix(stem, p); ok {
			return liveUKGuideRegions[region]
		}
	}
	return ""
}

// A plain BBC One carrying the London guide can be the national listing.
// Only move an unnamed edition when this provider has a separate national copy.
func liveBBCNationalCopies(inputs []liveKindInput, decisions map[string]liveKindDecision) map[liveDirectoryGroupKey]bool {
	national := map[liveDirectoryGroupKey]bool{}
	for _, in := range inputs {
		if !strings.HasPrefix(strings.ToLower(in.GuideKey), "bbc") || liveDirectoryRegion(in.Category) != "UK" {
			continue
		}
		kind := decisions[in.MediaID].Kind
		if kind == "" || kind == liveKindAdult || kind == liveKindPlaceholder || kind == liveKindEvent {
			continue
		}
		key := liveDirectoryKey(in.Name)
		number, bare := strings.CutPrefix(key, "bbc ")
		word := liveUKNumberNames[number]
		id := strings.TrimSuffix(strings.ToLower(in.GuideKey), ".uk")
		id = strings.TrimSuffix(id, "hd")
		if bare && word != "" && strings.HasSuffix(strings.ToLower(in.GuideKey), ".uk") &&
			(id == "bbc"+number || id == "bbc"+strings.ToLower(word)) {
			national[liveDirectoryGroupKey{in.ProviderID, "UK", key}] = true
		}
	}
	return national
}

func liveDirectoryEdition(region, key, name, guide string, hasNational bool) (string, string) {
	if region == "UK" && key == "bbc parlament" {
		return "bbc parliament", "BBC Parliament"
	}
	if region == "UK" && strings.HasPrefix(key, "bbc ") {
		words := strings.SplitN(key, " ", 3)
		if len(words) >= 2 {
			number := liveUKNumberNames[words[1]]
			if number != "" {
				label := "BBC " + number
				if len(words) == 2 {
					// A bare network label sometimes carries the specific regional guide.
					if edition := liveBBCGuideRegion(guide, words[1]); hasNational && edition != "" {
						return key + " " + liveDirectoryKey(edition), label + " " + edition
					}
					return key, label
				}
				if full, ok := liveUKRegionAliases[words[2]]; ok {
					return "bbc " + words[1] + " " + liveDirectoryKey(full), label + " " + full
				}
				name = liveBBCNumber.ReplaceAllString(name, label)
			}
		}
	}
	if region == "US" || region == "CA" {
		for _, coast := range []string{"East", "West"} {
			if liveDirectoryCoast(key, strings.ToLower(coast)) {
				// Keep the broadcaster's spelling, including punctuation in E!.
				last := strings.LastIndex(strings.ToLower(name), strings.ToLower(coast))
				if last > 0 {
					name = strings.TrimRight(name[:last], " (-") + " (" + coast + ")"
				}
				break
			}
		}
	}
	return key, name
}

func liveDirectoryCoast(key, coast string) bool {
	base, ok := strings.CutSuffix(key, " "+coast)
	return ok && !strings.HasSuffix(base, " north") && !strings.HasSuffix(base, " south")
}

// In multi-country or multilingual packages the category can be the only feed
// label. Treat technical tiers and general listings as unspecified.
func liveDirectoryMarket(region, name, category string) string {
	_, desc, _ := strings.Cut(category, "|")
	switch region {
	case "LA":
		label := strings.ToUpper(strings.TrimSpace(desc))
		switch label {
		case "COLOMBIA", "PUERTO RICO", "HONDURAS", "COSTA RICA", "ECUADOR", "PERU", "URUGUAY", "R.DOMINICANA", "CHILE", "EL SALVADOR", "GUATEMALA", "NICARAGUA", "PANAMA", "VENEZUELA", "VENEZULA", "MEXICO", "ARGENTINA", "BOLIVIA", "PARAGUAY":
			return liveDirectoryCase(label)
		}
	case "ASIA":
		words := strings.Fields(strings.ToUpper(norm.NFKC.String(desc)))
		for _, word := range words {
			switch word {
			case "UK", "HINDI", "TAMIL", "PUNJABI", "ENGLISH", "MALAYALAM", "TELUGU", "BENGALI", "KANNADA", "SINHALA", "MARATHI", "PAKISTAN", "BANGLADESH", "NEPAL", "GUJARATI/ASSAM", "BHOJPURI/ODISHA":
				return liveDirectoryCase(word)
			}
		}
	case "CA":
		for _, word := range strings.Fields(desc) {
			switch word {
			case "EN":
				return "English"
			case "FR":
				return "French"
			}
		}
	case "TS", "WT", liveRegionOther:
		tag, _, _ := strings.Cut(name, ":")
		if country, ok := liveDirectoryRegionNames[strings.ToUpper(strings.TrimSpace(tag))]; ok && country.Flag != "" {
			return country.Name
		}
	case "4K", "8K", "UHD":
		tag, _, ok := strings.Cut(norm.NFKC.String(name), ":")
		if words := strings.Fields(strings.ToUpper(tag)); ok && len(words) > 0 {
			if _, known := liveDirectoryRegionNames[words[0]]; known {
				if _, quality := liveDirectoryFloatingRegions[words[0]]; !quality {
					return words[0]
				}
			}
		}
	}
	// Language-only source tags are meaningful even without a country category.
	tag, _, ok := strings.Cut(name, ":")
	if !ok {
		return ""
	}
	switch strings.ToUpper(strings.TrimSpace(tag)) {
	case "EN", "ENG", "ENGLISH":
		return "English"
	case "FR", "FRENCH":
		return "French"
	case "AR", "ARABIC":
		return "Arabic"
	}
	return ""
}

func liveDirectoryCollectionCopy(home liveDirectoryGroupKey, native []liveDirectoryStream, copy liveDirectoryStream) bool {
	if copy.Market != "" && copy.Market != home.region {
		return false
	}
	var sameKind, sameGuide bool
	guides := map[string]bool{}
	for _, s := range native {
		if s.Kind == copy.Kind {
			sameKind = true
		}
		if s.GuideKey != "" {
			k := liveDirectoryGuideIdentity(s.GuideKey)
			guides[k] = true
			if copy.GuideKey != "" && k == liveDirectoryGuideIdentity(copy.GuideKey) {
				sameGuide = true
			}
		}
	}
	if copy.GuideKey != "" && len(guides) > 0 {
		return sameGuide
	}
	if len(guides) > 1 && liveDirectoryBaseGuide(home.key, native) == "" {
		return false
	}
	if sameKind || copy.Market == home.region {
		return true
	}
	// An unlabelled 4K "Home" is not evidence for the series loop "Home".
	return !slices.ContainsFunc(native, func(s liveDirectoryStream) bool {
		return s.Kind == liveKindLoop || s.Kind == liveKindRadio || s.Kind == liveKindAmbient ||
			copy.Kind == liveKindLoop || copy.Kind == liveKindRadio || copy.Kind == liveKindAmbient || copy.Event || s.Event
	})
}

// Preserve the country and all feed-specific words/numbers. XMLTV identifiers
// themselves remain case sensitive for schedule reads.
func liveDirectoryGuideIdentity(guide string) string {
	if guide == "" {
		return ""
	}
	id := strings.ToLower(strings.TrimSpace(guide))
	stem, country, _ := strings.Cut(id, ".")
	stem = strings.ReplaceAll(stem, "sports", "sport")
	if !strings.HasSuffix(stem, "uhd") {
		stem = strings.TrimSuffix(stem, "hd")
	}
	return stem + "." + country
}

type liveDirectoryFeed struct {
	identity, label  string
	previousIdentity string // split IDs originally included the default bucket label
	streams          []liveDirectoryStream
}

// Split on conflicting evidence only. An unlabelled stream cannot bridge two
// editions. It keeps the base tile unless its name identifies one guide.
func (f liveDirectoryFeed) partition(value func(liveDirectoryStream) string, defaultValue string) []liveDirectoryFeed {
	// Most groups are identical HD/SD copies. Only allocate buckets once
	// there are two distinct nonempty labels.
	first := ""
	conflict := slices.ContainsFunc(f.streams, func(s liveDirectoryStream) bool {
		k := value(s)
		if first == "" {
			first = k
		}
		return k != "" && k != first
	})
	if !conflict {
		return []liveDirectoryFeed{f}
	}
	buckets := map[string][]liveDirectoryStream{}
	for _, s := range f.streams {
		k := value(s)
		buckets[k] = append(buckets[k], s)
	}
	if unknown := buckets[""]; len(unknown) > 0 && defaultValue != "" && buckets[defaultValue] != nil {
		buckets[defaultValue] = append(buckets[defaultValue], unknown...)
		delete(buckets, "")
	}
	heir := liveDirectoryDefaultBucket(buckets, defaultValue)
	out := make([]liveDirectoryFeed, 0, len(buckets))
	for k, streams := range buckets {
		next := liveDirectoryFeed{identity: f.identity, previousIdentity: f.previousIdentity, label: f.label, streams: streams}
		if k != "" {
			next.previousIdentity += "\x00" + k
		}
		if k != heir {
			next.identity += "\x00" + k
			if next.label != "" {
				next.label += " · "
			}
			next.label += k
		}
		out = append(out, next)
	}
	return out
}

// The base guide, ordinary TV or unspecified market retains the parent's
// ID. With only named variants, prefer a TV bucket, then size and spelling.
func liveDirectoryDefaultBucket(buckets map[string][]liveDirectoryStream, preferred string) string {
	if buckets[preferred] != nil {
		return preferred
	}
	if buckets[""] != nil {
		return ""
	}
	best, size, bestTV := "", 0, false
	for key, streams := range buckets {
		tv := slices.ContainsFunc(streams, func(s liveDirectoryStream) bool {
			return s.Kind == liveKindLinear || s.Kind == liveKindUnknown
		})
		if (tv && !bestTV) || (tv == bestTV && (len(streams) > size || (len(streams) == size && key < best))) {
			best, size, bestTV = key, len(streams), tv
		}
	}
	return best
}

func liveDirectoryFeeds(streams []liveDirectoryStream, key string) []liveDirectoryFeed {
	if len(streams) == 0 {
		return nil
	}
	f := liveDirectoryFeed{streams: streams}
	if len(streams) == 1 {
		return []liveDirectoryFeed{f}
	}
	var out []liveDirectoryFeed
	for _, market := range f.partition(func(s liveDirectoryStream) string { return s.Market }, "") {
		hasLinear := slices.ContainsFunc(market.streams, func(s liveDirectoryStream) bool { return s.Kind == liveKindLinear })
		for _, kind := range market.partition(func(s liveDirectoryStream) string {
			switch s.Kind {
			case liveKindRadio:
				return "Radio"
			case liveKindAmbient:
				return "Ambient"
			case liveKindLoop:
				if hasLinear && (liveKindLoopName(liveKindFold(s.Category)) || liveKindLoopName(liveKindFold(s.Name))) {
					return "24/7"
				}
			}
			return "TV"
		}, "TV") {
			out = append(out, kind.splitGuides(key)...)
		}
	}
	return out
}

func liveDirectoryBaseGuide(key string, streams []liveDirectoryStream) string {
	base := strings.ReplaceAll(strings.ReplaceAll(key, " ", ""), "+", "plus")
	guess := ""
	for _, s := range streams {
		id := liveDirectoryGuideIdentity(s.GuideKey)
		if stem, _, _ := strings.Cut(id, "."); stem == base {
			if guess != "" && guess != id {
				return ""
			}
			guess = id
		}
	}
	return guess
}

func (f liveDirectoryFeed) splitGuides(key string) []liveDirectoryFeed {
	first := ""
	different := slices.ContainsFunc(f.streams, func(s liveDirectoryStream) bool {
		if first == "" {
			first = s.GuideKey
		}
		return s.GuideKey != "" && s.GuideKey != first
	})
	if !different {
		return []liveDirectoryFeed{f}
	}
	base := liveDirectoryBaseGuide(key, f.streams)
	feeds := f.partition(func(s liveDirectoryStream) string { return liveDirectoryGuideIdentity(s.GuideKey) }, base)
	if len(feeds) == 1 {
		return feeds
	}
	for i, feed := range feeds {
		if feed.identity == f.identity {
			continue
		}
		id := strings.TrimPrefix(feed.identity, f.identity+"\x00")
		stem, country, _ := strings.Cut(id, ".")
		label := ""
		if id != base {
			for _, s := range feed.streams {
				if s.GuideKey != "" && (label == "" || s.GuideKey < label) {
					label = s.GuideKey
				}
			}
			if strings.ContainsAny(label, "/?@=&") {
				label = "Separate guide"
			} else {
				label = "EPG " + label
			}
			if place := liveDirectoryRegionNames[strings.ToUpper(country)]; place.Flag != "" && slices.ContainsFunc(f.streams, func(s liveDirectoryStream) bool {
				other, c, _ := strings.Cut(liveDirectoryGuideIdentity(s.GuideKey), ".")
				return other == stem && c != country
			}) {
				label = place.Name
			}
			for suffix, language := range map[string]string{"en": "English", "ar": "Arabic", "fr": "French", "english": "English", "french": "French"} {
				if root, ok := strings.CutSuffix(stem, suffix); ok && slices.ContainsFunc(f.streams, func(s liveDirectoryStream) bool {
					other, _, _ := strings.Cut(liveDirectoryGuideIdentity(s.GuideKey), ".")
					return other == root
				}) {
					label = language
					break
				}
			}
		}
		feeds[i].label = strings.Trim(strings.Join([]string{f.label, label}, " · "), " ·")
	}
	return feeds
}

// A compass word in a station name is insufficient evidence on its own.
// Match the station including its coast, with common one-letter guide IDs.
func liveDirectoryGuideCoast(base, guide string) string {
	stem, country, _ := strings.Cut(liveDirectoryGuideIdentity(guide), ".")
	if country != "us" && country != "ca" {
		return ""
	}
	base = strings.ReplaceAll(base, " ", "")
	for _, coast := range []string{"east", "west"} {
		if stem == base+coast || stem == base+coast[:1] {
			return coast
		}
	}
	return ""
}

// For a West tile with its own specific West guide, reject a second
// assignment copied verbatim from the corresponding East edition.
func liveDirectoryCoastConflicts(groups map[liveDirectoryGroupKey][]liveDirectoryStream) map[string]string {
	var conflicts map[string]string
	for group, west := range groups {
		if (group.region != "US" && group.region != "CA") || len(west) < 2 || !liveDirectoryCoast(group.key, "west") {
			continue
		}
		base := strings.TrimSuffix(group.key, " west")
		east := groups[liveDirectoryGroupKey{group.provider, group.region, base + " east"}]
		if len(east) == 0 || !slices.ContainsFunc(west, func(s liveDirectoryStream) bool { return liveDirectoryGuideCoast(base, s.GuideKey) == "west" }) {
			continue
		}
		for i, s := range west {
			if s.GuideKey == "" || liveDirectoryGuideCoast(base, s.GuideKey) == "west" ||
				!slices.ContainsFunc(east, func(e liveDirectoryStream) bool { return e.GuideKey == s.GuideKey }) {
				continue
			}
			if conflicts == nil {
				conflicts = map[string]string{}
			}
			conflicts[s.MediaID] = s.GuideKey
			west[i].GuideKey, west[i].Varied = "", false
		}
	}
	return conflicts
}

func (s *Service) conflictingCoastGuide(media Media) bool {
	d := s.liveDirectory.Load()
	return d != nil && media.EPGChannelID != "" && d.coastConflicts[media.ID] == media.EPGChannelID
}

// A provider sometimes reuses its national guide for every regional copy,
// or assigns the guide of a different named edition. Suppress that XMLTV
// mapping for both directory reads and individual media guide requests.
func conflictingGuideEdition(name, guide string) bool {
	id := strings.ToLower(guide)
	stem, country, _ := strings.Cut(id, ".")
	switch country {
	case "us", "ca":
		lower := strings.ToLower(name)
		if !strings.Contains(lower, "west") && !strings.Contains(lower, "east") {
			return false
		}
		key := liveDirectoryKey(name)
		for _, coast := range []string{"east", "west"} {
			if liveDirectoryCoast(key, coast) {
				base := strings.TrimSuffix(key, " "+coast)
				// A national XMLTV ID is often the East feed. Regional
				// sports networks can also have a compass point in the name.
				// Only an explicitly opposite coast contradicts this assignment.
				actual := liveDirectoryGuideCoast(base, id)
				return actual != "" && actual != coast
			}
		}
	case "uk":
		if !strings.HasPrefix(stem, "bbc") {
			return false
		}
		key := liveDirectoryKey(name)
		words := strings.SplitN(key, " ", 3)
		if len(words) != 3 || words[0] != "bbc" || (words[1] != "1" && words[1] != "2") {
			return false
		}
		edition := words[2]
		if alias := liveUKRegionAliases[edition]; alias != "" {
			edition = liveDirectoryKey(alias)
		}
		want := liveUKGuideRegions[strings.ReplaceAll(edition, " ", "")]
		if want != "" {
			return liveBBCGuideRegion(id, words[1]) != want
		}
		// Ambiguous provider abbreviations cannot safely use a different region's guide.
		return edition == "east w" || edition == "north east cam"
	}
	return false
}
