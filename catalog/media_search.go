package main

import (
	"context"
	"database/sql"
	"regexp"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	"openiptv/server/iptv-catalog/internal/titlesearch"
)

type mediaSearchPlan interface {
	sqlFilter(explicitType string) (string, []any)
	sqlOrder() (string, []any)
}

type paradeMediaSearch struct {
	queries []string
	channel *int64
}

func (s *Store) prepareMediaSearch(ctx context.Context, tx *sql.Tx, query string) error {
	if s.searchForTest != nil || !hasMediaSearchText(query) {
		return nil
	}
	// pg_search 0.25 requires query values when planning typed match operators.
	// Otherwise pgx's reused statements fail when PostgreSQL tries a generic
	// plan after several executions. Keep this setting local to search reads.
	_, err := tx.ExecContext(ctx, "SET LOCAL plan_cache_mode = force_custom_plan")
	return err
}

var (
	mediaVoicePrefix  = regexp.MustCompile(`(?i)^(?:please\s+)?(?:show\s+me|find|search(?:\s+for)?|play|watch|open)\s+`)
	mediaVoiceSuffix  = regexp.MustCompile(`(?i)\s+(?:now|please)$`)
	mediaStreamPrefix = regexp.MustCompile(`(?i)^(?:live\s+)?stream\s+`)
	mediaChannelQuery = regexp.MustCompile(`(?i)^(?:(?:channels?|chan|ch)\s*)?([0-9]+)$`)
)

func (s *Store) mediaSearch(query string) mediaSearchPlan {
	if s.searchForTest != nil {
		return s.searchForTest(query)
	}
	return parseCatalogSearch(query)
}

func parseCatalogSearch(query string) paradeMediaSearch {
	query = strings.TrimSpace(query)
	search := paradeMediaSearch{}
	if !hasMediaSearchText(query) {
		return search
	}
	search.queries = []string{query}
	// Keep the literal query, even when it resembles a voice command. Titles
	// such as Live and Let Die, It and V must never become filters/stop words.
	voice := mediaVoicePrefix.ReplaceAllString(query, "")
	if voice != query {
		voice = mediaVoiceSuffix.ReplaceAllString(voice, "")
		voice = mediaStreamPrefix.ReplaceAllString(voice, "")
		if hasMediaSearchText(voice) {
			search.queries = append(search.queries, voice)
		}
	}
	if match := mediaChannelQuery.FindStringSubmatch(voice); match != nil {
		if channel, err := strconv.ParseInt(match[1], 10, 64); err == nil {
			search.channel = &channel
		}
	}
	return search
}

func hasMediaSearchText(query string) bool {
	return strings.ContainsFunc(query, func(r rune) bool { return unicode.IsLetter(r) || unicode.IsDigit(r) })
}

func (s paradeMediaSearch) sqlFilter(_ string) (string, []any) {
	if len(s.queries) == 0 {
		return "0=1", nil
	}
	var clauses []string
	var args []any
	for _, query := range s.queries {
		// Match operators tokenize bound text using the indexed field's tokenizer;
		// input is never interpreted as SQL or as ParadeDB query-language syntax.
		clauses = append(clauses,
			"m.name::pdb.alias('title_words') &&& ?::pdb.boost(8)",
			"m.search_document &&& ?",
			"m.search_title_compact &&& openiptv_search_compact(?)::pdb.const(200)",
			"m.search_title_core &&& openiptv_search_compact(?)::pdb.const(200)",
		)
		args = append(args, query, query, query, query)
		if words := titlesearch.Normalize(query); utf8.RuneCountInString(words) >= 2 && len(strings.Fields(words)) <= 8 {
			// pg_search 0.25 treats distance-zero fuzzy queries as exact words
			// even with prefix=true. Use the indexed phrase prefix explicitly.
			clauses = append(clauses, titlePhrasePrefix)
			args = append(args, words)
		}
		if utf8.RuneCountInString(query) >= 3 {
			clauses = append(clauses, "m.search_title_compact::pdb.alias('title_parts') &&& openiptv_search_compact(?)::pdb.boost(0.5)")
			args = append(args, query)
		}
		// One edit is useful for longer Latin titles, but too broad for short
		// words and scripts whose words can consist of one or two characters.
		latinLetters := 0
		onlyLatin := true
		for _, r := range query {
			if unicode.IsLetter(r) {
				latinLetters++
				onlyLatin = onlyLatin && unicode.In(r, unicode.Latin)
			}
		}
		if onlyLatin && latinLetters >= 5 {
			clauses = append(clauses,
				"m.name::pdb.alias('title_words') &&& ?::pdb.fuzzy(1,f,t)::pdb.boost(0.25)",
				"m.search_title_core &&& openiptv_search_compact(?)::pdb.fuzzy(1,f,t)::pdb.const(16)",
			)
			args = append(args, query, query)
		}
	}
	if s.channel != nil {
		clauses = append(clauses, "m.channel_number=?")
		args = append(args, *s.channel)
	}
	return "(" + strings.Join(clauses, " OR ") + ")", args
}

const titlePhrasePrefix = "m.id @@@ paradedb.phrase_prefix('title_words', string_to_array(?, ' '), 128)"

func (s paradeMediaSearch) sqlOrder() (string, []any) {
	if len(s.queries) == 0 {
		return "", nil
	}
	if s.channel != nil {
		return "CASE WHEN m.channel_number=? THEN 0 ELSE 1 END, pdb.score(m.id) DESC", []any{*s.channel}
	}
	return "pdb.score(m.id) DESC", nil
}
