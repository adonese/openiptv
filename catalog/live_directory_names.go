package main

import (
	"regexp"
	"strings"
	"unicode"

	"golang.org/x/text/unicode/norm"
)

// Provider live names carry their package ("UK:", "VIP:", "AT&T:"), quality
// labels in plain and superscript letters ("ᴴᴰ", "⁴ᵏ & ³⁸⁴⁰ᴾ", "HEVC"),
// catch-up and decoration symbols ("◉", "⚽") and shout in capitals. The live
// directory names one channel across all of its copies: the key below decides
// which copies are the same channel, and the display name is what a viewer
// reads ("UK: SKY SPORTS MAIN EVENTS ᴴᴰ ◉" is "Sky Sports Main Events").

// Match station brands and dedicated provider categories. Programme titles can
// describe an overnight shopping slot on an otherwise ordinary station.
var (
	liveShoppingName     = regexp.MustCompile(`\b(qvc(?:[1-3]| plus)?|hsn2?|home shopping(?: network)?|shop ?hq|shop ?lc|shop ?channel|tvsn|ideal world|gemporia|jewellery maker|jewelry television|jtv|hse ?24|hse extra|hse trend|create and craft|tele ?shopping|tele ?achat|tele ?tienda|shopping (?:tv|channel)|the shopping channel)\b`)
	liveShoppingCategory = regexp.MustCompile(`(?i)(?:^|[|:])\s*(?:(?:home|tele)[ -]?)?shopping(?:\s+channels?)?\s*$`)

	liveDirectorySourceTag = regexp.MustCompile(`^\s*[^:|]{1,12}:\s*`)
	liveDirectoryEventMark = regexp.MustCompile(`(?i)\(\s*(?:live[-\s]*)?event(?:\s*only)?\s*\)|\bevent\s*only\b`)
	// "+1" or "+6H" right after the plus; "CANAL+ 1" is not time-shifted.
	liveDirectoryTimeshift = regexp.MustCompile(`(?i)\+(\d{1,2})\s*(?:h|hr|hrs)?\b`)
	// Technical labels as whole tokens. Go has no look-around, so the
	// separators are captured and the replacement repeats until stable.
	liveDirectoryTechnical     = regexp.MustCompile(`(?i)(^|[^\p{L}\p{N}_])(?:8k|4k|uhd|fhd|hd\+?|sd|lq|hq|raw|hevc|h\.?26[45]|\d{3,4}p|\d{2,3}\s*fps|fps|ultra|vip|dolby(?:\s+(?:audio|vision|atmos))?|atmos|hdr10\+?|hdr|backup|multi(?:\s*audio)?|nm)($|[^\p{L}\p{N}_])`)
	liveDirectoryEmptyBrackets = regexp.MustCompile(`\(\s*\)|\[\s*\]`)
	liveDirectorySpaces        = regexp.MustCompile(`\s+`)
	liveDirectoryTrailingDigit = regexp.MustCompile(`^(\p{Ll}{2,})(\d{1,2})$`)
	liveDirectoryDecadeWord    = regexp.MustCompile(`^(\d+)S$`)
	liveDirectoryTrailingPlus  = regexp.MustCompile(`([\p{L}\p{N}])\s+\+$`)
)

var liveDirectoryQualityWords = map[string]struct{}{
	"hd": {}, "fhd": {}, "uhd": {}, "sd": {}, "lq": {}, "hq": {}, "raw": {}, "hevc": {}, "h264": {}, "h265": {},
	"4k": {}, "8k": {}, "720p": {}, "576p": {}, "480p": {}, "1080p": {}, "2160p": {}, "3840p": {},
	"fps": {}, "50fps": {}, "60fps": {}, "vip": {}, "ultra": {}, "backup": {}, "multi": {},
	"nm": {}, "dolby": {}, "atmos": {}, "hdr": {}, "hdr10": {},
}

var liveDirectoryNumberWords = map[string]string{"one": "1", "two": "2", "three": "3", "four": "4", "five": "5"}

var liveDirectoryKeyAliases = map[string]string{
	"en": "english", "eng": "english", "int": "international", "intl": "international", "sports": "sport",
	"events": "event", "plus": "+",
}

// Display spellings of one key word that a region writes one way
// ("Sports" or "Sport", "English" or "EN"); "plus" and "+" stay as written.
var liveDirectorySpellingWords = map[string]string{
	"sport": "sport", "sports": "sport", "event": "event", "events": "event",
	"en": "english", "eng": "english", "english": "english",
	"int": "international", "intl": "international", "international": "international",
}

// liveDirectoryNameRunes reads small capitals (left after NFKC of styled
// letters such as "ᶜᶦᵗʸ") as the capitals they stand for.
var liveDirectoryNameRunes = strings.NewReplacer(
	"ɪ", "I", "ʟ", "L", "ɴ", "N", "ʀ", "R", "ʏ", "Y", "ʜ", "H", "ɢ", "G", "ʙ", "B",
	// Phonetic small capitals ("BLUE SPORT 2 ᴅᴇ ᴜʜᴅ") are lowercase letters that NFKC keeps.
	"ᴀ", "A", "ᴄ", "C", "ᴅ", "D", "ᴇ", "E", "ꜰ", "F", "ᴊ", "J", "ᴋ", "K", "ᴍ", "M", "ᴏ", "O",
	"ᴘ", "P", "ǫ", "Q", "ꜱ", "S", "ᴛ", "T", "ᴜ", "U", "ᴠ", "V", "ᴡ", "W", "ᴢ", "Z",
)

// liveDirectoryFootball replaces the football some providers use as the O of
// SPORTS ("beIN SP⚽RTS"): a capital between capitals, otherwise a small o.
func liveDirectoryFootball(name string) string {
	if !strings.ContainsRune(name, '⚽') {
		return name
	}
	runes := []rune(name)
	var out strings.Builder
	for index, r := range runes {
		if r != '⚽' {
			out.WriteRune(r)
			continue
		}
		var before, after rune
		if index > 0 {
			before = runes[index-1]
		}
		if index+1 < len(runes) {
			after = runes[index+1]
		}
		if unicode.IsUpper(before) || unicode.IsUpper(after) {
			out.WriteRune('O')
		} else {
			out.WriteRune('o')
		}
	}
	return out.String()
}

// liveDirectorySuperscripts writes modifier letters as capitals: styled
// words mix small superscripts with small capitals ("ᶜᶦᵗʸ" is "CITY"), and
// a superscript word is always a label in capitals.
func liveDirectorySuperscripts(name string) string {
	if !strings.ContainsFunc(name, func(r rune) bool { return unicode.Is(unicode.Lm, r) }) {
		return name
	}
	var out strings.Builder
	for _, r := range name {
		if unicode.Is(unicode.Lm, r) {
			out.WriteString(strings.ToUpper(liveDirectoryNameRunes.Replace(norm.NFKC.String(string(r)))))
			continue
		}
		out.WriteRune(r)
	}
	return out.String()
}

// liveDirectoryKey names one channel across its copies within a region:
// "UK: TNT SPORTS 1 ᴴᴰ ◉", "VIP: TNT SPORT 1 ᴿᴬᵂ" and "NOW: TNT SPORTS 1
// (720P)" are all "tnt sport 1". A time-shifted copy keeps its offset ("+1"),
// and a plus that is part of the name ("SKY SPORTS+", "SKY SPORTS + ᴴᴰ",
// "CANAL+ SPORT") is its own word: Sky Sports+ is not Sky Sports.
func liveDirectoryKey(name string) string {
	return strings.Join(liveDirectoryKeyTokens(name, true), " ")
}

// Previous directory IDs dropped these words even inside station names.
// Recover unambiguous lookups without grouping by the lossy spelling again.
func liveDirectoryLegacyKey(name, key string) string {
	if !strings.Contains(key, "50") && !strings.Contains(key, "60") && !strings.Contains(key, "vision") && !strings.Contains(key, "audio") {
		return ""
	}
	words := strings.Fields(key)
	kept := words[:0]
	for _, word := range words {
		switch word {
		case "50", "60", "vision", "audio":
		default:
			kept = append(kept, word)
		}
	}
	if len(kept) == len(words) {
		return ""
	}
	if len(kept) == 0 {
		return strings.ToLower(strings.TrimSpace(name))
	}
	return strings.Join(kept, " ")
}

const (
	liveDirectoryGluedPlus = " xgluedplusx "
	liveDirectoryFreePlus  = " xfreeplusx "
)

// liveDirectoryKeyTokens are the key words of a name, or of one word of a
// display name when sourceTag is false.
func liveDirectoryKeyTokens(name string, sourceTag bool) []string {
	folded := liveDirectoryNameRunes.Replace(norm.NFKC.String(strings.ReplaceAll(name, "⚽", "o")))
	if sourceTag {
		folded = liveDirectorySourceTag.ReplaceAllString(folded, "")
	}
	folded = liveDirectoryEventMark.ReplaceAllString(folded, " ")
	shift := ""
	if match := liveDirectoryTimeshift.FindStringSubmatchIndex(folded); match != nil {
		shift = "+" + strings.TrimLeft(folded[match[2]:match[3]], "0")
		folded = folded[:match[0]] + " " + folded[match[1]:]
	}
	if strings.Contains(folded, "+") {
		var marked strings.Builder
		previous := ' '
		for _, r := range folded {
			if r != '+' {
				marked.WriteRune(r)
				previous = r
				continue
			}
			if unicode.IsLetter(previous) || unicode.IsDigit(previous) {
				marked.WriteString(liveDirectoryGluedPlus)
			} else {
				marked.WriteString(liveDirectoryFreePlus)
			}
			previous = '+'
		}
		folded = marked.String()
	}
	words := normalizedFootballWords(folded)
	key := make([]string, 0, len(words)+1)
	// A free-standing plus belongs to the word before it only when nothing
	// but quality labels follows ("SKY SPORTS + ᴴᴰ"); between two words it
	// means "and" ("CRIME + INVESTIGATION"). A plus after a quality label
	// ("HD+") is part of the label.
	afterQuality, freePlus := false, false
	for i, word := range words {
		// A bare 50 or 60 is a station/slot number. Only FPS makes it a rate.
		if (word == "50" || word == "60") && i+1 < len(words) && words[i+1] == "fps" {
			continue
		}
		if i > 0 && ((word == "audio" && (words[i-1] == "multi" || words[i-1] == "dolby")) ||
			(word == "vision" && words[i-1] == "dolby")) {
			continue
		}
		switch word {
		case strings.TrimSpace(liveDirectoryGluedPlus):
			if !afterQuality && len(key) > 0 {
				key = append(key, "+")
			}
			continue
		case strings.TrimSpace(liveDirectoryFreePlus):
			freePlus = !afterQuality && len(key) > 0
			continue
		}
		parts := []string{word}
		if _, quality := liveDirectoryQualityWords[word]; !quality {
			if match := liveDirectoryTrailingDigit.FindStringSubmatch(word); match != nil {
				parts = []string{match[1], match[2]}
			}
		}
		for _, part := range parts {
			if _, quality := liveDirectoryQualityWords[part]; quality {
				afterQuality = true
				continue
			}
			afterQuality, freePlus = false, false
			if number, found := liveDirectoryNumberWords[part]; found {
				part = number
			}
			if alias, found := liveDirectoryKeyAliases[part]; found {
				part = alias
			}
			key = append(key, part)
		}
	}
	if freePlus {
		key = append(key, "+")
	}
	if shift != "" && shift != "+" {
		key = append(key, shift)
	}
	return key
}

// liveDirectoryCleanName is the name a viewer reads: no package tag, quality
// labels, event marks or symbols, and capitals only where a name has them.
func liveDirectoryCleanName(name string) string {
	clean := liveDirectoryNameRunes.Replace(norm.NFKC.String(liveDirectorySuperscripts(liveDirectoryFootball(name))))
	clean = liveDirectorySourceTag.ReplaceAllString(clean, "")
	clean = liveDirectoryEventMark.ReplaceAllString(clean, " ")
	for {
		next := liveDirectoryTechnical.ReplaceAllString(clean, "${1} ${2}")
		if next == clean {
			break
		}
		clean = next
	}
	clean = strings.Map(func(r rune) rune {
		if r == '|' || r == '*' || unicode.Is(unicode.So, r) {
			return ' '
		}
		return r
	}, clean)
	clean = liveDirectoryEmptyBrackets.ReplaceAllString(clean, " ")
	clean = strings.TrimSpace(liveDirectorySpaces.ReplaceAllString(clean, " "))
	clean = strings.TrimLeft(clean, " -–—&/+:.,|")
	// A trailing "+" belongs to names like "Disney+" and "Canal+", also when
	// a space set it apart from its word ("SKY SPORTS + ᴴᴰ").
	clean = strings.TrimRight(clean, " -–—&/:,|")
	clean = strings.TrimSpace(liveDirectorySpaces.ReplaceAllString(clean, " "))
	clean = liveDirectoryTrailingPlus.ReplaceAllString(clean, "${1}+")
	if clean == "" {
		return strings.TrimSpace(liveDirectorySpaces.ReplaceAllString(name, " "))
	}
	return liveDirectoryCase(clean)
}

// Words kept in capitals: broadcaster initials and other names written so.
var liveDirectoryAcronyms = map[string]struct{}{}

func init() {
	for _, word := range strings.Fields(`BBC ITV CNN TNT HBO ESPN AMC MTV NBC CBS ABC RTL ZDF ARD NHK MBC OSN SBS
		TRT NTV ATV DAZN UFC WWE NFL NBA NHL MLB TV TVE RTP RTS ORF SVT NRK CBC CTV TSN BT CBBC HGTV TLC QVC PBS
		CNBC MSNBC BET TCM TBS USA FX FXX AXN DMAX RAI TF1 EPL UEFA EN AR UK US HD TVP RTV NOS NPO VTM RTBF HRT SRF
		RSI ERT CT ZEE SET PTV ARY LBC LBCI OTV NBN HTV TVB ATN GMA ABS CBN EWTN KBS MBN JTV VH1 CMT IFC SYFY DW RT
		TV5 KTV SAT CNA ITN LFC MUTV MLS NRL AFL PGA ATP WTA GB IRIB SNRT TVN TVR RTSH OSN ART CN F1 EU UTV CITV RTE STV
		NECN TRT DMC CBC`) {
		liveDirectoryAcronyms[word] = struct{}{}
	}
}

var liveDirectoryBrands = map[string]string{
	"BEIN": "beIN", "IPLAYER": "iPlayer", "YOUTUBE": "YouTube", "CBEEBIES": "CBeebies", "DSTV": "DStv",
	"ITVX": "ITVX", "IHEART": "iHeart",
}

// Joining words that stay small inside a title.
var liveDirectorySmallWords = map[string]struct{}{
	"and": {}, "of": {}, "the": {}, "de": {}, "du": {}, "la": {}, "le": {}, "el": {}, "y": {}, "e": {},
	"di": {}, "da": {}, "do": {}, "et": {}, "a": {}, "an": {}, "at": {}, "in": {}, "on": {}, "to": {}, "for": {},
}

// Abbreviations with a period are words, not initials ("DR." is "Dr.").
var liveDirectoryTitledAbbreviations = map[string]struct{}{"DR": {}, "MR": {}, "MRS": {}, "MS": {}, "ST": {}}

func liveDirectoryHasVowel(word string) bool {
	return strings.ContainsAny(word, "AEIOUY")
}

// liveDirectoryCase writes an all-capitals name in title case, keeping
// initials ("BBC", "CNN") and words with digits ("ITV2"). A name that already
// has small letters keeps them; only its shouted words are softened
// ("beIN SPORTS 1" is "beIN Sports 1").
func liveDirectoryCase(name string) string {
	shouting := !strings.ContainsFunc(name, unicode.IsLower)
	words := strings.Split(name, " ")
	for index, word := range words {
		if strings.ContainsFunc(word, unicode.IsLower) {
			continue
		}
		core := strings.Map(func(r rune) rune {
			if unicode.IsLetter(r) || unicode.IsDigit(r) {
				return unicode.ToUpper(r)
			}
			return -1
		}, word)
		if core == "" {
			continue
		}
		if brand, found := liveDirectoryBrands[core]; found {
			words[index] = strings.Replace(word, core, brand, 1)
			continue
		}
		if match := liveDirectoryDecadeWord.FindStringSubmatch(word); match != nil {
			words[index] = match[1] + "s"
			continue
		}
		letters := 0
		for _, r := range core {
			if unicode.IsLetter(r) {
				letters++
			}
		}
		// A US station's call sign: "(WTOC)", "(KSDK)".
		if strings.HasPrefix(word, "(") && strings.HasSuffix(word, ")") && letters >= 3 && letters <= 5 {
			continue
		}
		_, abbreviation := liveDirectoryTitledAbbreviations[core]
		abbreviation = abbreviation && strings.HasSuffix(word, ".")
		if !abbreviation {
			if _, acronym := liveDirectoryAcronyms[core]; acronym {
				continue
			}
			if strings.ContainsFunc(core, unicode.IsDigit) {
				continue
			}
			if !shouting && (letters < 4 || !liveDirectoryHasVowel(core)) {
				continue
			}
			if shouting && letters <= 4 && !liveDirectoryHasVowel(core) {
				continue
			}
			// A closing two-letter word is a language or country code ("BLUE SPORT 2 DE").
			if shouting && letters == 2 && len(core) == 2 && index == len(words)-1 && index > 0 {
				continue
			}
		}
		lower := strings.ToLower(word)
		if _, small := liveDirectorySmallWords[lower]; small && index > 0 {
			words[index] = lower
			continue
		}
		words[index] = liveDirectoryTitleWord(lower)
	}
	return strings.Join(words, " ")
}

// liveDirectoryTitleWord capitalises a lowercase word's first letter and the
// first letter after a hyphen, slash or opening bracket; never after an
// apostrophe ("America's").
func liveDirectoryTitleWord(word string) string {
	runes := []rune(word)
	capitalize := true
	for index, r := range runes {
		if capitalize && unicode.IsLetter(r) {
			runes[index] = unicode.ToTitle(r)
			capitalize = false
			continue
		}
		if r == '-' || r == '/' || r == '(' {
			capitalize = true
		} else if unicode.IsLetter(r) || unicode.IsDigit(r) {
			capitalize = false
		}
	}
	return string(runes)
}

// Live directory genres in browsing order.
const (
	liveGenreSports        = "sports"
	liveGenreNews          = "news"
	liveGenreEntertainment = "entertainment"
	liveGenreMovies        = "movies"
	liveGenreKids          = "kids"
	liveGenreDocumentary   = "documentary"
	liveGenreMusic         = "music"
	liveGenreLifestyle     = "lifestyle"
	liveGenreReligion      = "religion"
	liveGenreLoops         = "loops"
	liveGenreRadio         = "radio"
)

type liveDirectoryGenre struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

var liveDirectoryGenres = []liveDirectoryGenre{
	{liveGenreSports, "Sports"}, {liveGenreNews, "News"}, {liveGenreEntertainment, "Entertainment"},
	{liveGenreMovies, "Movies"}, {liveGenreKids, "Kids"}, {liveGenreDocumentary, "Documentaries"},
	{liveGenreMusic, "Music"}, {liveGenreLifestyle, "Lifestyle"}, {liveGenreReligion, "Religion"},
	{liveGenreLoops, "24/7"}, {liveGenreRadio, "Radio"},
}

func liveDirectoryGenreKnown(id string) bool {
	for _, genre := range liveDirectoryGenres {
		if genre.ID == id {
			return true
		}
	}
	return false
}

type liveGenrePattern struct {
	genre string
	match *regexp.Regexp
}

// Name patterns are matched against folded words (lowercase, no accents or
// punctuation), so "Çocuk" is "cocuk" and "C-SPAN" is "c span". Arabic words
// carry no ASCII word boundary and are listed apart. Earlier patterns win:
// "Sky Sports News" is sport, "beIN Movies" is a film channel.
var liveDirectoryGenrePatterns = []liveGenrePattern{
	{liveGenreKids, regexp.MustCompile(`\b(kids?|kidz|junior|jr|cartoons?|cartoonito|boomerang|nick|nickelodeon|nickjr|nicktoons|disney (channel|junior|jr|xd)|cbeebies|cbbc|baby ?tv|baraem|jeem|spacetoon|space toon|toons?|tiji|gulli|duck ?tv|pop kids|tiny pop|ketnet|zouzou|kika|super rtl|toggo|minimax|majid|karameesh|mbc 3|cn arabia|kinder|enfants|ninos|infantil|cocuk|barn|moonbug)\b`)},
	{liveGenreKids, regexp.MustCompile(`(^| )(اطفال|أطفال|كرتون)( |$)`)},
	{liveGenreMovies, regexp.MustCompile(`\b(movies?|cinemas?|cine|cinema\w*|films?|filmes?|filme|filmbox|kino|aflam|fimler|filmy|filmowe)\b`)},
	{liveGenreMovies, regexp.MustCompile(`(^| )(افلام|أفلام|سينما)( |$)`)},
	{liveGenreSports, regexp.MustCompile(`\b(sports?|sport\d*|deportes?|esportes?|desporto|spor|sportowe|football|futbol|soccer|calcio|espn|dazn|eurosport|arena sport|supersport|ssc|alkass|ad sports?|abu dhabi sports?|dubai sports?|sharjah sports?|nba|nfl|nhl|mlb|ufc|wwe|golf|tennis|racing|f1|motorsports?|cricket|rugby|premier league|laliga|la liga|bundesliga|serie a|ligue 1|liga|mtv liiga|urheilu|ziggo sport|viaplay sport|tsn|sportsnet|setanta|matchroom|lfc|mutv|chelsea tv|barca tv|real madrid tv|nbcsn|stadium|fight|boxing|horse|racetv|at the races|trackside|olympics?|arryadia)\b`)},
	{liveGenreSports, regexp.MustCompile(`(^| )(رياضة|الرياضية|الرياضيه|رياضيه)( |$)`)},
	// beIN's own feed, named for the broadcaster alone once "4K" is read as quality.
	{liveGenreSports, regexp.MustCompile(`^bein$`)},
	{liveGenreDocumentary, regexp.MustCompile(`\b(documentar\w*|docu\w*|dok\w*|discovery|nat geo|nat geographic|national geographic|natgeo|history|h2|animal planet|science|investigation discovery|discovery id|curiosity|smithsonian|nature|viasat (history|nature|explore)|travel\w*|love nature|blaze|crime investigation|crime \+ investigation|explore|wild|bbc earth|wathaeqya)\b`)},
	{liveGenreDocumentary, regexp.MustCompile(`(^| )(وثائقي|وثائقية|الوثائقية)( |$)`)},
	{liveGenreNews, regexp.MustCompile(`\b(news|nieuws|nachrichten|noticias|notizie|nyheter|nyheder|uutiset|actualites?|info|journal|haber|haberler|akhbar|ikhbaria|ekhbariya|alekhbariya|al arabiya|al hadath|asharq|al jazeera|aljazeera|al mayadeen|bbc world|bbc arabic|bbc persian|cnn|cnbc|msnbc|bloomberg|euronews|france 24|dw|rt|gb news|i24|trt world|nhk world|cgtn|tagesschau|n tv|ntv|welt|lci|bfm\w*|franceinfo|rai news|tg 24|24 horas|tvn24|newsmax|c span|cspan|parliament|parlament)\b`)},
	{liveGenreNews, regexp.MustCompile(`(^| )(الاخبار|اخبار|الإخبارية|الاخبارية|الاخباريه|الإخباريه)( |$)`)},
	{liveGenreMovies, regexp.MustCompile(`\b(hbo|cinemax|showtime|starz|epix|mgm|tcm|amc|paramount network|ocs|rotana (cinema|classic|aflam)|mbc (2|max|action|bollywood)|zee aflam|b4u|hollywood|bollywood|western|action|thriller|horror|telecine|megapix|sony max|star movies|osn movies)\b`)},
	// MTV Lebanon is a general television service distinct from the music network.
	{liveGenreEntertainment, regexp.MustCompile(`\bmtv lebanon\b`)},
	{liveGenreMusic, regexp.MustCompile(`\b(music|musique|musik|musica|muziek|mtv|vh1|cmt|kiss|capital tv|clubland|now \d0s|the box|4music|trace|mezzo|stingray|melody|mazzika|rotana (music|clip)|wanasah|nogoum|power turk|kral|deejay|music box|karaoke)\b`)},
	{liveGenreMusic, regexp.MustCompile(`(^| )(موسيقى|اغاني|الاغاني)( |$)`)},
	{liveGenreReligion, regexp.MustCompile(`\b(quran|qur an|islam\w*|sunnah|makkah|mecca|madinah|iqraa|al majd|almajd|resalah|ressala|huda|peace tv|ewtn|god tv|tbn|daystar|christ\w*|catholic|church|gospel|bible|kto|telelumiere|sat 7|noursat|aghapy|coptic|3abn)\b`)},
	{liveGenreReligion, regexp.MustCompile(`(^| )(القران|قران|الرسالة|المجد)( |$)`)},
	{liveGenreLifestyle, regexp.MustCompile(`\b(food|cook\w*|kitchen|chef|home|garden|hgtv|tlc|lifestyle|fashion|shop\w*|qvc|tvsn|ideal world|bravo|real lives|quest|fine living)\b`)},
	// Last: a category that calls itself general or entertainment ("AR| BEIN
	// ENTERTAINMENT") is not the sport its broadcaster is known for.
	{liveGenreEntertainment, regexp.MustCompile(`\b(entertainment|general|generale|generalistas|algemeen|allgemein|variety|drama|series|serie|dizi\w*|vermaak)\b`)},
	{liveGenreEntertainment, regexp.MustCompile(`(^| )(الترفيهية|ترفيه|منوعات)( |$)`)},
}

// Category groups set by the catalog's category worker.
var liveDirectoryGroupGenres = map[string]string{
	"sports": liveGenreSports, "news": liveGenreNews, "entertainment": liveGenreEntertainment,
	"movies-series": liveGenreMovies, "kids-family": liveGenreKids, "documentary": liveGenreDocumentary,
	"music": liveGenreMusic, "religion": liveGenreReligion, "lifestyle": liveGenreLifestyle,
	"international": liveGenreEntertainment,
}

func liveDirectoryGenreFromText(text string) string {
	folded := strings.Join(normalizedFootballWords(norm.NFKC.String(liveDirectoryFootball(text))), " ")
	if folded == "" {
		return ""
	}
	for _, pattern := range liveDirectoryGenrePatterns {
		if pattern.match.MatchString(folded) {
			return pattern.genre
		}
	}
	return ""
}

// liveDirectoryRuleGenre is one copy's genre: its own name first, then the
// category's name, then the catalog's category group; "" when no rule
// matches (the directory then uses a language model's answer, else
// entertainment).
func liveDirectoryRuleGenre(cleanName, category, groupID string) string {
	if genre := liveDirectoryGenreFromText(cleanName); genre != "" {
		return genre
	}
	// The category's own words outrank its group: the category worker files
	// "AR| BEIN ENTERTAINMENT" under sports for its broadcaster's name.
	description := category
	if _, after, found := strings.Cut(category, "|"); found {
		description = after
	}
	if genre := liveDirectoryGenreFromText(description); genre != "" {
		return genre
	}
	return liveDirectoryGroupGenres[groupID]
}

// liveDirectoryRegion is the country or collection a category belongs to:
// the text before "|" in "UK| SPORT ᴴᴰ".
func liveDirectoryRegion(category string) string {
	before, _, found := strings.Cut(norm.NFKC.String(category), "|")
	if !found {
		return liveRegionOther
	}
	region := strings.ToUpper(strings.TrimSpace(before))
	if region == "" {
		return liveRegionOther
	}
	return region
}

const liveRegionOther = "OTHER"

// Collections that are a quality tier, not a country: their channels belong
// to the country that carries the same channel.
var liveDirectoryFloatingRegions = map[string]struct{}{"4K": {}, "8K": {}, "UHD": {}}

type liveDirectoryRegionInfo struct {
	Name string
	Flag string
}

// liveDirectoryRegionNames names the provider's collection codes. Codes that
// are not countries ("AR" is Arabic, "ASIA" South Asia) carry no flag.
var liveDirectoryRegionNames = map[string]liveDirectoryRegionInfo{}

func liveDirectoryFlag(iso string) string {
	if len(iso) != 2 {
		return ""
	}
	var flag strings.Builder
	for _, r := range strings.ToUpper(iso) {
		flag.WriteRune(0x1F1E6 + (r - 'A'))
	}
	return flag.String()
}

func init() {
	// code, ISO country for the flag ("-" for none), name
	for _, row := range []string{
		"US|US|United States", "AR|-|Arabic", "UK|GB|United Kingdom", "ES|ES|Spain", "DE|DE|Germany",
		"FR|FR|France", "SE|SE|Sweden", "NL|NL|Netherlands", "ASIA|-|South Asia", "CA|CA|Canada", "IT|IT|Italy",
		"TR|TR|Türkiye", "AL|AL|Albania", "DK|DK|Denmark", "AFR|-|Africa", "NO|NO|Norway", "PL|PL|Poland",
		"PT|PT|Portugal", "IR|IR|Iran", "FI|FI|Finland", "BR|BR|Brazil", "AT|AT|Austria", "IL|IL|Israel",
		"CZ|CZ|Czechia", "GR|GR|Greece", "LA|-|Latin America", "BE|BE|Belgium", "SR|RS|Serbia", "AU|AU|Australia",
		"RU|RU|Russia", "KU|-|Kurdish", "CR|-|Caribbean", "CH|CH|Switzerland", "HR|HR|Croatia", "BG|BG|Bulgaria",
		"CG|ME|Montenegro", "PH|PH|Philippines", "HU|HU|Hungary", "RO|RO|Romania", "ID|ID|Indonesia",
		"IE|IE|Ireland", "MA|MT|Malta", "MC|-|Radio", "TH|TH|Thailand", "EXYU|-|Balkans", "4K|-|4K Ultra HD",
		"MK|MK|North Macedonia", "BH|BA|Bosnia and Herzegovina", "IS|IS|Iceland", "CY|CY|Cyprus",
		"NZ|NZ|New Zealand", "KR|KR|South Korea", "VI|VN|Vietnam", "JP|JP|Japan", "SU|SR|Suriname",
		"TS|-|Tennis", "WT|-|Cricket", "SI|SI|Slovenia", "AM|AM|Armenia", "LT|LT|Lithuania", "AZ|AZ|Azerbaijan",
		"RX|-|Relax", "HK|HK|Hong Kong", "TN|TW|Taiwan", "AG|AF|Afghanistan", "VE|VE|Venezuela",
		"KZ|KZ|Kazakhstan", "GE|GE|Georgia", "UZ|UZ|Uzbekistan", "BO|BO|Bolivia", "OTHER|-|Other channels",
	} {
		parts := strings.SplitN(row, "|", 3)
		info := liveDirectoryRegionInfo{Name: parts[2]}
		if parts[1] != "-" {
			info.Flag = liveDirectoryFlag(parts[1])
		}
		liveDirectoryRegionNames[parts[0]] = info
	}
}

func liveDirectoryRegionLabel(code string) liveDirectoryRegionInfo {
	if info, found := liveDirectoryRegionNames[code]; found {
		return info
	}
	return liveDirectoryRegionInfo{Name: code}
}

// Keep measured dimensions separate from labels. The TV uses the same picture
// classes for its decoder badge, including wide pictures with cropped height.
func liveMeasuredPicture(width, height int) string {
	switch {
	case width <= 0 || height <= 0:
		return ""
	case width >= 7000 || height >= 4000:
		return "8K"
	case width >= 3200 || height >= 2000:
		return "4K"
	case width >= 1800 || height >= 1000:
		return "Full HD"
	case width >= 1200 || height >= 700:
		return "HD"
	default:
		return "SD"
	}
}

var livePictureLabels = []struct {
	tier  string
	label *regexp.Regexp
}{
	{"8K", regexp.MustCompile(`(?i)\b(?:8k|4320p|7680[x×]4320)\b`)},
	{"4K", regexp.MustCompile(`(?i)\b(?:4k|uhd|ultra[ -]?hd|(?:2160|3840)p(?:50|60)?|3840[x×]2160)\b`)},
	{"Full HD", regexp.MustCompile(`(?i)\b(?:fhd|full[ -]?hd|1080[pi](?:50|60)?|1920[x×]1080)\b`)},
	{"HD", regexp.MustCompile(`(?i)\b(?:hd|720p(?:50|60)?|1280[x×]720)\b`)},
	{"SD", regexp.MustCompile(`(?i)\b(?:sd|480[pi]|576[pi])\b`)},
}

func liveListedPicture(name, region string) string {
	name = liveDirectoryNameRunes.Replace(norm.NFKC.String(name))
	for _, candidate := range livePictureLabels {
		if candidate.label.MatchString(name) {
			return candidate.tier
		}
	}
	if region == "8K" {
		return "8K"
	}
	if region == "4K" || region == "UHD" {
		return "4K"
	}
	return ""
}

// liveDirectoryQualityRank orders the copies of one channel by how well they
// play: Full HD/HD first, the heavier RAW feed next, unlabelled copies, 4K,
// HEVC, 720p, SD and low quality last.
func liveDirectoryQualityRank(name string) int {
	words := normalizedFootballWords(norm.NFKC.String(liveDirectorySourceTag.ReplaceAllString(norm.NFKC.String(name), "")))
	has := make(map[string]bool, len(words))
	for _, word := range words {
		has[word] = true
	}
	switch {
	case has["lq"]:
		return 7
	case has["4k"] || has["uhd"] || has["2160p"] || has["3840p"] || has["8k"]:
		return 3
	case has["hevc"] || has["h265"]:
		return 4
	case has["720p"]:
		return 5
	case has["sd"] && !has["hd"] && !has["fhd"]:
		return 6
	case has["fhd"] || has["hd"] || has["1080p"]:
		return 0
	case has["raw"]:
		return 1
	}
	return 2
}
