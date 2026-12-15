package main

import (
	"cmp"
	"context"
	"database/sql"
	"encoding/json"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"

	"openiptv/server/iptv-catalog/internal/titlesearch"
)

// Keep the final, user-facing ranker independent of the full-text score. A
// rare provider label or an actor in a synopsis should never beat a title.
type titleCandidate struct {
	SearchSuggestion
	score int
}

func suggestionTitle(entry SearchSuggestion) string {
	if entry.Type == ContentLive {
		return parseLiveProviderTitle(entry.Title).DisplayTitle
	}
	return ParseProviderTitle(entry.Title).DisplayTitle
}

func titleCandidateKey(title, typ string) string {
	return strings.ReplaceAll(titlesearch.Normalize(title), " ", "") + "\x00" + typ
}

func (s *Store) completeTitles(ctx context.Context, db sqlQueryer, query, typ string, clauses []string, args []any, limit int, prefixGeneration *int64) ([]SearchSuggestion, error) {
	parsed := parseCatalogSearch(query)
	terms := parsed.queries
	if len(terms) == 0 {
		return []SearchSuggestion{}, nil
	}
	// A voice request can also be a literal title. Retain both interpretations
	// for the ranker and use the short interpretation for title completion.
	needle, literal := titlesearch.New(terms[len(terms)-1]), titlesearch.New(query)
	var candidates []titleCandidate
	add := func(entry SearchSuggestion, channel sql.NullInt64) {
		title, _, err := normalizeAccountSearch(suggestionTitle(entry), entry.Type)
		if err != nil || !hasMediaSearchText(title) {
			return
		}
		score := needle.Score(title)
		if len(terms) > 1 {
			score = max(score, literal.Score(title))
		}
		if channel.Valid && parsed.channel != nil && channel.Int64 == *parsed.channel {
			score = 1100
		}
		if score > 0 {
			entry.Query = title
			candidates = append(candidates, titleCandidate{entry, score})
		}
	}
	// Typed suggestions usually have plenty of ordinary prefix matches. Only
	// count distinct, visible completions. Copies and a repeat of the typed
	// text cannot crowd out the broader spelling search.
	var complete bool
	if prefixGeneration != nil && len(terms) == 1 && parsed.channel == nil {
		words := titlesearch.Normalize(terms[0])
		if utf8.RuneCountInString(words) >= 2 && len(strings.Fields(words)) <= 8 {
			if err := s.titlePrefixes(ctx, db, words, typ, *prefixGeneration, clauses, args, add); err != nil {
				return nil, err
			}
			strong := make(map[string]bool)
			for _, candidate := range candidates {
				if needle.Completes(candidate.Query) {
					strong[titleCandidateKey(candidate.Query, candidate.Type)] = true
				}
			}
			complete = len(strong) >= limit
		}
	}
	if !complete {
		if err := s.titleWordCandidates(ctx, db, parsed, typ, clauses, args, min(96, max(32, limit*8)), add); err != nil {
			return nil, err
		}
	}
	if typ != ContentLive {
		for _, term := range terms {
			if err := alternateTitleCandidates(ctx, db, term, clauses, args, add); err != nil {
				return nil, err
			}
		}
	}
	slices.SortStableFunc(candidates, func(a, b titleCandidate) int { return cmp.Compare(b.score, a.score) })
	out := make([]SearchSuggestion, 0, limit)
	seen := make(map[string]bool, limit)
	for _, candidate := range candidates {
		key := titleCandidateKey(candidate.Query, candidate.Type)
		if seen[key] {
			continue
		}
		seen[key] = true
		out = append(out, candidate.SearchSuggestion)
		if len(out) == limit {
			break
		}
	}
	return out, nil
}

// Keep LIMIT and relevance together on the search index. Joining profile and
// category visibility before LIMIT can sort tens of thousands of rows for
// "the". All eligibility checks still run before a candidate reaches Go.
func (s *Store) titlePrefixes(ctx context.Context, db sqlQueryer, words, typ string, generation int64,
	clauses []string, args []any, add func(SearchSuggestion, sql.NullInt64)) error {
	where := "m.provider_id=? AND m.generation=? AND m.locked=0"
	bind := []any{defaultProviderID, generation}
	if typ != "" {
		where += " AND m.type=?"
		bind = append(bind, typ)
	}
	score, filter := "pdb.score(m.id)", titlePhrasePrefix
	values := []any{words}
	if s.searchForTest != nil {
		score = "0"
		filter, values = s.searchForTest(words).sqlFilter(typ)
	} else if utf8.RuneCountInString(words) >= 3 {
		filter += " OR m.search_title_compact::pdb.alias('title_parts') &&& openiptv_search_compact(?)::pdb.boost(2)"
		values = append(values, words)
	}
	bind = append(bind, values...)
	rows, err := db.QueryContext(ctx, `WITH ranked AS MATERIALIZED (
		SELECT `+titleOfferFields+`,m.locked,m.hidden,m.logo_url,m.channel_number,`+score+` AS relevance
		FROM media m WHERE `+where+` AND (`+filter+`)
		ORDER BY relevance DESC LIMIT 96
	)
	SELECT m.id,m.name,m.type,COALESCE(m.logo_url,''),m.channel_number FROM ranked m
	WHERE `+strings.Join(clauses, " AND ")+` ORDER BY m.relevance DESC`, append(bind, args...)...)
	if err != nil {
		return err
	}
	return readTitleCandidates(rows, add)
}

func (s *Store) titleWordCandidates(ctx context.Context, db sqlQueryer, search paradeMediaSearch, typ string,
	clauses []string, args []any, limit int, add func(SearchSuggestion, sql.NullInt64)) error {
	var filters []string
	bind := slices.Clone(args)
	order := "pdb.score(m.id) DESC"
	if s.searchForTest != nil {
		// The legacy SQLite test store has no pg_search extension.
		plan := s.searchForTest(search.queries[0])
		filter, filterArgs := plan.sqlFilter(typ)
		filters = append(filters, filter)
		bind = append(bind, filterArgs...)
		rank, rankArgs := plan.sqlOrder()
		order = "m.id"
		if rank != "" {
			order = rank + ", m.id"
			bind = append(bind, rankArgs...)
		}
	} else {
		for _, term := range search.queries {
			words := titlesearch.Normalize(term)
			size := utf8.RuneCountInString(words)
			switch {
			case size < 2 || len(strings.Fields(words)) > 8:
				filters = append(filters, "m.name::pdb.alias('title_words') &&& ?")
			case size >= 4 && strings.ContainsFunc(words, unicode.IsLetter):
				// Match a missing letter or a transposition even while the last
				// word is unfinished. The ranker rejects unrelated short hits.
				filters = append(filters, "m.name::pdb.alias('title_words') &&& ?::pdb.fuzzy(1,t,t)")
			default:
				filters = append(filters, titlePhrasePrefix)
			}
			bind = append(bind, words)
			if size >= 3 {
				filters = append(filters, "m.search_title_compact::pdb.alias('title_parts') &&& openiptv_search_compact(?)::pdb.boost(2)")
				bind = append(bind, term)
			}
		}
		if search.channel != nil {
			filters = append(filters, "m.channel_number=?")
			bind = append(bind, *search.channel)
			order = "CASE WHEN m.channel_number=? THEN 0 ELSE 1 END, " + order
			bind = append(bind, *search.channel)
		}
	}
	rows, err := db.QueryContext(ctx, `SELECT m.id, m.name, m.type, COALESCE(m.logo_url,''), m.channel_number
		FROM media m WHERE `+strings.Join(clauses, " AND ")+` AND (`+strings.Join(filters, " OR ")+`)
		ORDER BY `+order+` LIMIT ?`, append(bind, limit)...)
	if err != nil {
		return err
	}
	return readTitleCandidates(rows, add)
}

func readTitleCandidates(rows *sql.Rows, add func(SearchSuggestion, sql.NullInt64)) error {
	defer rows.Close()
	for rows.Next() {
		var entry SearchSuggestion
		var channel sql.NullInt64
		if err := rows.Scan(&entry.MediaID, &entry.Title, &entry.Type, &entry.PosterURL, &channel); err != nil {
			return err
		}
		add(entry, channel)
	}
	return rows.Err()
}

// Use the existing B-tree indexes on normalized aliases and trusted TMDB
// titles. Bound each range before joining offers, then require an accepted
// mapping and the same viewer, provider, type and generation filters.
func alternateTitleCandidates(ctx context.Context, db sqlQueryer, query string, clauses []string, args []any, add func(SearchSuggestion, sql.NullInt64)) error {
	alias := normalizeCanonicalTitle(query)
	if utf8.RuneCountInString(alias) < 2 {
		return nil
	}
	encoded, _ := json.Marshal(strings.ToLower(strings.TrimSpace(query)))
	prefix := string(encoded[:len(encoded)-1])
	bind := []any{alias, alias + string(utf8.MaxRune), prefix, prefix + string(utf8.MaxRune)}
	rows, err := db.QueryContext(ctx, `WITH originals AS (
		SELECT work_id, alias AS title, 0 AS encoded FROM content_work_aliases
		WHERE normalized_alias>=? AND normalized_alias<? ORDER BY normalized_alias, work_id LIMIT 24
	), translations AS (
		SELECT work_id, value_json AS title, 1 AS encoded FROM metadata_facts
		WHERE source='tmdb' AND field='title' AND confidence>=0.90 AND lower(value_json)>=? AND lower(value_json)<?
		ORDER BY lower(value_json), work_id LIMIT 24
	), matches AS MATERIALIZED (
		SELECT `+titleOfferFields+`,m.locked,m.hidden,m.logo_url,t.title,t.encoded
		FROM (SELECT * FROM originals UNION ALL SELECT * FROM translations) t`+titleOfferJoins+`
	)
	SELECT m.id, m.type, COALESCE(m.logo_url,''), m.title, m.encoded FROM matches m
	WHERE m.type IN ('MOVIE','SERIES') AND `+strings.Join(clauses, " AND ")+`
	ORDER BY length(m.title) - m.encoded * 2, m.encoded, m.title, m.id LIMIT 64`, append(bind, args...)...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var entry SearchSuggestion
		var isJSON int
		if err := rows.Scan(&entry.MediaID, &entry.Type, &entry.PosterURL, &entry.Title, &isJSON); err != nil {
			return err
		}
		if isJSON == 1 && json.Unmarshal([]byte(entry.Title), &entry.Title) != nil {
			continue
		}
		add(entry, sql.NullInt64{})
	}
	return rows.Err()
}
