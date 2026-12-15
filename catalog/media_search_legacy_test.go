package main

// Historical SQLite fixture implementation. Production search is implemented
// by ParadeDB in media_search.go and covered by PostgreSQL integration tests.

import (
	"database/sql/driver"
	"strconv"
	"strings"
	"unicode"
)

const maxMediaSearchTerms = 8

const mediaSearchRankFunction = "openiptv_media_search_rank"

type mediaSearch struct {
	terms []mediaSearchTerm
	types []string
}

type mediaSearchTerm struct {
	aliases       []string
	channelNumber *int64
	year          *int64
}

func parseMediaSearch(raw string) mediaSearch {
	tokens := mediaSearchTokens(raw)
	search := mediaSearch{types: mediaSearchContentTypes(tokens)}
	for index := 0; index < len(tokens) && len(search.terms) < maxMediaSearchTerms; index++ {
		token := tokens[index]
		if aliases, consumed := mediaQualityPhraseAliases(tokens, index); len(aliases) != 0 {
			search.terms = append(search.terms, mediaSearchTerm{aliases: aliases})
			index += consumed - 1
			continue
		}
		_, ignored := mediaSearchNoiseTokens[token]
		keepAmbiguousTVTitle := (token == "tv" || token == "television") && len(search.terms) != 0
		if ignored && !keepAmbiguousTVTitle {
			continue
		}
		term := mediaSearchTerm{aliases: mediaQualityAliases(token)}
		if number, err := strconv.ParseInt(token, 10, 64); err == nil {
			term.channelNumber = &number
			if len(token) == 4 && number >= 1800 && number <= 2200 {
				term.year = &number
			}
		}
		search.terms = append(search.terms, term)
	}
	return search
}

func mediaSearchTokens(raw string) []string {
	rawTokens := strings.FieldsFunc(strings.ToLower(strings.TrimSpace(raw)), func(r rune) bool {
		return !unicode.IsLetter(r) && !unicode.IsDigit(r)
	})
	tokens := make([]string, 0, len(rawTokens)+1)
	for _, token := range rawTokens {
		prefix, number, ok := splitCompactChannelToken(token)
		if ok {
			tokens = append(tokens, prefix, number)
			continue
		}
		tokens = append(tokens, token)
	}
	return tokens
}

func splitCompactChannelToken(token string) (string, string, bool) {
	for _, prefix := range [...]string{"channels", "channel", "chan", "ch"} {
		if !strings.HasPrefix(token, prefix) || len(token) == len(prefix) {
			continue
		}
		number := token[len(prefix):]
		if strings.IndexFunc(number, func(r rune) bool { return !unicode.IsDigit(r) }) == -1 {
			return prefix, number, true
		}
	}
	return "", "", false
}

func mediaQualityPhraseAliases(tokens []string, index int) ([]string, int) {
	if index+1 >= len(tokens) {
		return nil, 0
	}
	first, second := tokens[index], tokens[index+1]
	switch {
	case (first == "four" || first == "4") && second == "k":
		return []string{"4k", "4 k", "uhd"}, 2
	case first == "full" && second == "hd":
		return []string{"full hd", "fhd", "1080"}, 2
	default:
		return nil, 0
	}
}

func mediaQualityAliases(token string) []string {
	switch token {
	case "4k":
		return []string{"4k", "4 k", "uhd"}
	case "uhd":
		return []string{"uhd", "4k", "4 k"}
	case "fhd":
		return []string{"fhd", "full hd", "1080"}
	case "1080", "1080p":
		return []string{"1080", "fhd", "full hd"}
	default:
		return []string{token}
	}
}

func mediaSearchContentTypes(tokens []string) []string {
	found := make(map[string]bool, 3)
	if isStandaloneShowSearch(tokens) {
		found[ContentSeries] = true
	}
	for index := 0; index < len(tokens); index++ {
		token := tokens[index]
		if (token == "tv" || token == "television") && index+1 < len(tokens) {
			if typ := mediaTVPhraseContentType(tokens[index+1]); typ != "" {
				found[typ] = true
				index++
				continue
			}
		}
		switch token {
		case "ch", "chan", "channel", "channels", "live":
			found[ContentLive] = true
		case "film", "films", "movie", "movies", "vod":
			found[ContentMovie] = true
		case "episode", "episodes", "series", "shows":
			found[ContentSeries] = true
		}
	}
	types := make([]string, 0, len(found))
	for _, typ := range [...]string{ContentLive, ContentMovie, ContentSeries} {
		if found[typ] {
			types = append(types, typ)
		}
	}
	return types
}

func mediaTVPhraseContentType(token string) string {
	switch token {
	case "film", "films", "movie", "movies", "vod":
		return ContentMovie
	case "episode", "episodes", "series", "show", "shows":
		return ContentSeries
	default:
		return ""
	}
}

func isStandaloneShowSearch(tokens []string) bool {
	foundShow := false
	for _, token := range tokens {
		if token == "show" {
			foundShow = true
			continue
		}
		if token != "a" && token != "an" && token != "the" {
			return false
		}
	}
	return foundShow
}

func (search mediaSearch) sqlFilter(explicitType string) (string, []any) {
	clauses := make([]string, 0, len(search.terms)+1)
	args := make([]any, 0, len(search.terms)*6)
	for _, term := range search.terms {
		predicates := make([]string, 0, len(term.aliases)+2)
		for _, alias := range term.aliases {
			like := "%" + escapeMediaSearchLike(alias) + "%"
			predicates = append(predicates, mediaSearchTextExpression+" LIKE ? ESCAPE '\\'")
			args = append(args, like)
		}
		if term.channelNumber != nil {
			predicates = append(predicates, "m.channel_number=?")
			args = append(args, *term.channelNumber)
		}
		if term.year != nil {
			predicates = append(predicates, "m.year=?")
			args = append(args, *term.year)
		}
		clauses = append(clauses, strings.Join(predicates, " OR "))
	}
	if len(search.types) != 0 {
		if explicitType == "" {
			placeholders := make([]string, len(search.types))
			for index, typ := range search.types {
				placeholders[index] = "?"
				args = append(args, typ)
			}
			clauses = append(clauses, "m.type IN ("+strings.Join(placeholders, ",")+")")
		} else if !search.supportsType(explicitType) {
			clauses = append(clauses, "0=1")
		}
	}
	if len(clauses) == 0 {
		return "0=1", nil
	}
	for index := range clauses {
		clauses[index] = "(" + clauses[index] + ")"
	}
	return strings.Join(clauses, " AND "), args
}

func (search mediaSearch) supportsType(typ string) bool {
	for _, candidate := range search.types {
		if candidate == typ {
			return true
		}
	}
	return false
}

func (search mediaSearch) sqlOrder() (string, []any) {
	if len(search.terms) == 0 {
		return "", nil
	}
	return mediaSearchRankFunction + `(m.name, m.genre, m.plot, m.cast_names, m.director,
		m.release_date, m.channel_number, m.year, ?)`, []any{search.rankSpec()}
}

const (
	mediaSearchPhraseSeparator = "\x1d"
	mediaSearchTermSeparator   = "\x1e"
	mediaSearchAliasSeparator  = "\x1f"
)

func (search mediaSearch) rankSpec() string {
	primary := make([]string, 0, len(search.terms))
	terms := make([]string, 0, len(search.terms))
	for _, term := range search.terms {
		if len(term.aliases) == 0 {
			continue
		}
		primary = append(primary, term.aliases[0])
		terms = append(terms, strings.Join(term.aliases, mediaSearchAliasSeparator))
	}
	return normalizeCanonicalTitle(strings.Join(primary, " ")) + mediaSearchPhraseSeparator +
		strings.Join(terms, mediaSearchTermSeparator)
}

func mediaSearchRelevance(args []driver.Value) int64 {
	if len(args) != 9 {
		return 10000
	}
	name := normalizeCanonicalTitle(sqliteSearchText(args[0]))
	genre := normalizeCanonicalTitle(sqliteSearchText(args[1]))
	plot := normalizeCanonicalTitle(sqliteSearchText(args[2]))
	cast := normalizeCanonicalTitle(sqliteSearchText(args[3]))
	director := normalizeCanonicalTitle(sqliteSearchText(args[4]))
	releaseDate := normalizeCanonicalTitle(sqliteSearchText(args[5]))
	channelNumber := sqliteSearchInteger(args[6])
	year := sqliteSearchInteger(args[7])
	phrase, terms := parseMediaSearchRankSpec(sqliteSearchText(args[8]))
	if phrase == "" || len(terms) == 0 {
		return 10000
	}

	extra := int64(len([]rune(name)) - len([]rune(phrase)))
	if extra < 0 {
		extra = 0
	}
	if extra > 99 {
		extra = 99
	}
	if name == phrase {
		return 0
	}
	if strings.ReplaceAll(name, " ", "") == strings.ReplaceAll(phrase, " ", "") {
		return 10
	}
	if coreMediaSearchTitle(name, phrase) == phrase {
		return 100 + extra
	}
	if hasNormalizedPhrasePrefix(name, phrase) {
		return 200 + extra
	}
	if containsNormalizedPhrase(name, phrase) {
		return 300 + extra
	}
	if mediaSearchTextMatchesAllTerms(name, terms) {
		return 400 + extra
	}

	nameMatches := mediaSearchTermMatchCount(name, terms)
	genreMatches := mediaSearchTermMatchCount(genre, terms)
	castMatches := mediaSearchTermMatchCount(cast, terms)
	directorMatches := mediaSearchTermMatchCount(director, terms)
	plotMatches := mediaSearchTermMatchCount(plot, terms)
	releaseMatches := mediaSearchTermMatchCount(releaseDate, terms)
	numericMatches := mediaSearchNumericMatchCount(channelNumber, year, terms)
	score := nameMatches*100 + genreMatches*30 + castMatches*20 + directorMatches*20 +
		plotMatches*10 + releaseMatches*15 + numericMatches*50
	if score > 9000 {
		score = 9000
	}
	return int64(10000 - score)
}

func parseMediaSearchRankSpec(spec string) (string, [][]string) {
	phrase, rawTerms, found := strings.Cut(spec, mediaSearchPhraseSeparator)
	if !found || phrase == "" || rawTerms == "" {
		return "", nil
	}
	termValues := strings.Split(rawTerms, mediaSearchTermSeparator)
	terms := make([][]string, 0, len(termValues))
	for _, rawTerm := range termValues {
		rawAliases := strings.Split(rawTerm, mediaSearchAliasSeparator)
		aliases := make([]string, 0, len(rawAliases))
		for _, alias := range rawAliases {
			if normalized := normalizeCanonicalTitle(alias); normalized != "" {
				aliases = append(aliases, normalized)
			}
		}
		if len(aliases) != 0 {
			terms = append(terms, aliases)
		}
	}
	return phrase, terms
}

func sqliteSearchText(value driver.Value) string {
	switch typed := value.(type) {
	case string:
		return typed
	case []byte:
		return string(typed)
	default:
		return ""
	}
}

func sqliteSearchInteger(value driver.Value) int64 {
	switch typed := value.(type) {
	case int64:
		return typed
	case float64:
		return int64(typed)
	case string:
		parsed, _ := strconv.ParseInt(typed, 10, 64)
		return parsed
	default:
		return 0
	}
}

func coreMediaSearchTitle(name, phrase string) string {
	queryTokens := make(map[string]struct{})
	for _, token := range strings.Fields(phrase) {
		queryTokens[token] = struct{}{}
	}
	tokens := strings.Fields(name)
	core := make([]string, 0, len(tokens))
	for _, token := range tokens {
		if _, queried := queryTokens[token]; queried || !isMediaTitleDecoration(token) {
			core = append(core, token)
		}
	}
	return strings.Join(core, " ")
}

func isMediaTitleDecoration(token string) bool {
	if year, err := strconv.Atoi(token); err == nil && year >= 1900 && year <= 2099 {
		return true
	}
	_, found := mediaTitleDecorationTokens[token]
	return found
}

var mediaTitleDecorationTokens = map[string]struct{}{
	"a": {}, "an": {}, "the": {},
	"ar": {}, "de": {}, "en": {}, "es": {}, "fa": {}, "fr": {}, "hi": {}, "it": {},
	"nl": {}, "pl": {}, "pt": {}, "ru": {}, "tr": {}, "ur": {},
	"au": {}, "ca": {}, "uk": {}, "us": {},
	"arabic": {}, "audio": {}, "dub": {}, "dubbed": {}, "dual": {}, "english": {},
	"french": {}, "multi": {}, "sub": {}, "subs": {}, "subtitle": {}, "subtitles": {},
	"4k": {}, "720p": {}, "1080": {}, "1080p": {}, "fhd": {}, "fullhd": {}, "hd": {}, "uhd": {},
}

func hasNormalizedPhrasePrefix(text, phrase string) bool {
	return text == phrase || strings.HasPrefix(text, phrase+" ")
}

func containsNormalizedPhrase(text, phrase string) bool {
	return strings.Contains(" "+text+" ", " "+phrase+" ")
}

func mediaSearchTextMatchesAllTerms(text string, terms [][]string) bool {
	return mediaSearchTermMatchCount(text, terms) == len(terms)
}

func mediaSearchTermMatchCount(text string, terms [][]string) int {
	matched := 0
	for _, aliases := range terms {
		for _, alias := range aliases {
			if strings.Contains(text, alias) {
				matched++
				break
			}
		}
	}
	return matched
}

func mediaSearchNumericMatchCount(channelNumber, year int64, terms [][]string) int {
	matched := 0
	for _, aliases := range terms {
		for _, alias := range aliases {
			value, err := strconv.ParseInt(alias, 10, 64)
			if err == nil && value != 0 && (value == channelNumber || value == year) {
				matched++
				break
			}
		}
	}
	return matched
}

func escapeMediaSearchLike(value string) string {
	replacer := strings.NewReplacer("\\", "\\\\", "%", "\\%", "_", "\\_")
	return replacer.Replace(value)
}

const mediaSearchTextExpression = `m.search_text`

var mediaSearchNoiseTokens = map[string]struct{}{
	"a": {}, "an": {}, "and": {}, "ch": {}, "chan": {}, "channel": {}, "channels": {},
	"episode": {}, "episodes": {}, "find": {}, "film": {}, "films": {}, "for": {}, "in": {},
	"live": {}, "me": {}, "movie": {}, "movies": {}, "now": {}, "of": {}, "on": {}, "open": {},
	"or": {}, "play": {}, "please": {}, "search": {}, "show": {}, "shows": {}, "stream": {},
	"series": {}, "television": {}, "the": {}, "to": {}, "tv": {}, "vod": {}, "watch": {},
	"v": {}, "versus": {}, "vs": {},
}
