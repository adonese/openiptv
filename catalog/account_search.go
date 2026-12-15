package main

import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"openiptv/server/iptv-catalog/internal/titlesearch"
)

const maximumRecentSearches = 20
const maximumSearchQueryRunes = 200

var errInvalidSearch = errors.New("invalid search query or type")

type SearchHistoryEntry struct {
	Query      string    `json:"query"`
	Type       string    `json:"type"`
	SearchedAt time.Time `json:"searched_at"`
}
type SearchSuggestion struct {
	Query     string `json:"query"`
	MediaID   string `json:"media_id"`
	Title     string `json:"title"`
	Type      string `json:"type"`
	PosterURL string `json:"poster_url,omitempty"`
}
type SearchSuggestionsResponse struct {
	Query          string               `json:"query"`
	Suggestions    []SearchSuggestion   `json:"suggestions"`
	RecentSearches []SearchHistoryEntry `json:"recent_searches"`
}

func normalizeAccountSearch(query, typ string) (string, string, error) {
	if len(query) > 8192 || !utf8.ValidString(query) {
		return "", "", errInvalidSearch
	}
	for _, r := range query {
		if unicode.IsControl(r) && !unicode.IsSpace(r) {
			return "", "", errInvalidSearch
		}
	}
	query = strings.Join(strings.Fields(query), " ")
	runes := []rune(query)
	if len(runes) > maximumSearchQueryRunes {
		query = strings.TrimSpace(string(runes[:maximumSearchQueryRunes]))
	}
	typ = strings.ToUpper(strings.TrimSpace(typ))
	if typ != "" && typ != ContentMovie && typ != ContentSeries && typ != ContentLive {
		return "", "", errInvalidSearch
	}
	return query, typ, nil
}

func (s *Store) validateSearchScope(ctx context.Context, scope AccountScope) error {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return err
	}
	return s.RequireAccountCatalogAccess(ctx, scope.Subject)
}

// AccountSearchSuggestions is a read-only catalog lookup. Only the explicit
// history mutation endpoint records a submitted query, never typing or retries
// of a suggestion fetch. Suggestions use title matches, not plot or cast hits.
func (s *Store) AccountSearchSuggestions(ctx context.Context, scope AccountScope, query, typ string, limit int) (SearchSuggestionsResponse, error) {
	result := SearchSuggestionsResponse{Suggestions: []SearchSuggestion{}, RecentSearches: []SearchHistoryEntry{}}
	if err := s.validateSearchScope(ctx, scope); err != nil {
		return result, err
	}
	query, typ, err := normalizeAccountSearch(query, typ)
	if err != nil {
		return result, err
	}
	result.Query = query
	needle := titlesearch.New(query)
	if limit <= 0 {
		limit = 8
	}
	if limit > 20 {
		limit = 20
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return result, err
	}
	defer tx.Rollback()
	rows, err := tx.QueryContext(ctx, `SELECT query, media_type, searched_at FROM account_search_history
 WHERE subject_id=? AND profile_id=? ORDER BY searched_at DESC, query_key, media_type LIMIT ?`, scope.Subject, scope.ProfileID, maximumRecentSearches)
	if err != nil {
		return result, err
	}
	for rows.Next() {
		var entry SearchHistoryEntry
		var at int64
		if err = rows.Scan(&entry.Query, &entry.Type, &at); err != nil {
			rows.Close()
			return result, err
		}
		entry.SearchedAt = time.UnixMilli(at).UTC()
		if (typ == "" || entry.Type == typ) && (query == "" || needle.Score(entry.Query) > 0) && len(result.RecentSearches) < limit {
			result.RecentSearches = append(result.RecentSearches, entry)
		}
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return result, err
	}
	if err = s.prepareMediaSearch(ctx, tx, query); err != nil {
		return result, err
	}
	var generation int64
	if err = tx.QueryRowContext(ctx, `SELECT generation FROM providers WHERE id=?`, defaultProviderID).Scan(&generation); err != nil {
		return result, err
	}
	clauses := []string{"m.provider_id=?", "m.generation=?", "m.locked=0", "m.hidden=0", "m.type IN ('MOVIE','SERIES','LIVE')",
		"NOT EXISTS (SELECT 1 FROM account_hidden_channels h WHERE h.subject_id=? AND h.profile_id=? AND h.media_id=m.id AND h.hidden=1)",
		"NOT EXISTS (SELECT 1 FROM categories c WHERE c.provider_id=m.provider_id AND c.type=m.type AND c.generation=m.generation AND c.remote_id=m.category_remote_id AND (c.hidden=1 OR c.locked=1))"}
	args := []any{defaultProviderID, generation, scope.Subject, scope.ProfileID}
	if typ != "" {
		clauses = append(clauses, "m.type=?")
		args = append(args, typ)
	}
	if query != "" {
		if hasMediaSearchText(query) {
			result.Suggestions, err = s.completeTitles(ctx, tx, query, typ, clauses, args, limit, &generation)
			if err != nil {
				return result, err
			}
		}
		return result, tx.Commit()
	}
	order := "m.added_at IS NULL, m.added_at DESC, lower(m.name), m.id"
	// Oversample modestly to collapse duplicate provider titles without returning
	// an unbounded provider catalog or exposing playback URLs in autocomplete.
	columns := `m.id, m.name, m.type, COALESCE(m.logo_url,'') AS poster_url`
	where := strings.Join(clauses, " AND ")
	statement := `SELECT ` + columns + ` FROM media m WHERE ` + where + ` ORDER BY ` + order + ` LIMIT ?`
	if typ == "" {
		// Bound each type separately so PostgreSQL can use the existing
		// (provider_id,type,generation,added_at...) index. Sorting these few
		// candidates avoids a full-catalog sort for the empty search screen.
		var branches []string
		var branchArgs []any
		for _, contentType := range []string{ContentMovie, ContentSeries, ContentLive} {
			branches = append(branches, `SELECT * FROM (SELECT `+columns+`, m.added_at FROM media m WHERE `+where+` AND m.type=? ORDER BY `+order+` LIMIT ?) AS candidates`)
			branchArgs = append(branchArgs, args...)
			branchArgs = append(branchArgs, contentType, limit*4)
		}
		statement = `SELECT id, name, type, poster_url FROM (` + strings.Join(branches, ` UNION ALL `) + `) AS defaults ORDER BY added_at IS NULL, added_at DESC, lower(name), id LIMIT ?`
		args = branchArgs
	}
	args = append(args, limit*4)
	rows, err = tx.QueryContext(ctx, statement, args...)
	if err != nil {
		return result, err
	}
	seen := map[string]bool{}
	for rows.Next() {
		var entry SearchSuggestion
		if err = rows.Scan(&entry.MediaID, &entry.Title, &entry.Type, &entry.PosterURL); err != nil {
			rows.Close()
			return result, err
		}
		entry.Query, _, err = normalizeAccountSearch(suggestionTitle(entry), entry.Type)
		key := titlesearch.Normalize(entry.Query) + "\x00" + entry.Type
		if err != nil || !hasMediaSearchText(entry.Query) || seen[key] || len(result.Suggestions) >= limit {
			continue
		}
		seen[key] = true
		result.Suggestions = append(result.Suggestions, entry)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return result, err
	}
	return result, tx.Commit()
}

// Profile-row locking serializes add/remove/clear and retention in PostgreSQL;
// timestamps increase even for two submissions within one millisecond. Canceled
// transactions cannot leave half-written history or partially applied pruning.
func (s *Store) RecordAccountSearch(ctx context.Context, scope AccountScope, query, typ string) (SearchHistoryEntry, error) {
	var result SearchHistoryEntry
	if err := s.validateSearchScope(ctx, scope); err != nil {
		return result, err
	}
	query, typ, err := normalizeAccountSearch(query, typ)
	if err != nil || !hasMediaSearchText(query) {
		return result, errInvalidSearch
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return result, err
	}
	defer tx.Rollback()
	if _, err = tx.ExecContext(ctx, `UPDATE account_profiles SET updated_at=updated_at WHERE subject_id=? AND profile_id=?`, scope.Subject, scope.ProfileID); err != nil {
		return result, err
	}
	var last int64
	if err = tx.QueryRowContext(ctx, `SELECT COALESCE(MAX(searched_at),0) FROM account_search_history WHERE subject_id=? AND profile_id=?`, scope.Subject, scope.ProfileID).Scan(&last); err != nil {
		return result, err
	}
	at := time.Now().UTC().UnixMilli()
	if at <= last {
		at = last + 1
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO account_search_history(subject_id,profile_id,query_key,media_type,query,searched_at) VALUES(?,?,?,?,?,?)
 ON CONFLICT(subject_id,profile_id,query_key,media_type) DO UPDATE SET query=excluded.query, searched_at=excluded.searched_at`, scope.Subject, scope.ProfileID, strings.ToLower(query), typ, query, at)
	if err != nil {
		return result, err
	}
	_, err = tx.ExecContext(ctx, `DELETE FROM account_search_history WHERE subject_id=? AND profile_id=? AND searched_at NOT IN
 (SELECT searched_at FROM account_search_history WHERE subject_id=? AND profile_id=? ORDER BY searched_at DESC LIMIT ?)`, scope.Subject, scope.ProfileID, scope.Subject, scope.ProfileID, maximumRecentSearches)
	if err != nil {
		return result, err
	}
	result = SearchHistoryEntry{Query: query, Type: typ, SearchedAt: time.UnixMilli(at).UTC()}
	return result, tx.Commit()
}

func (s *Store) DeleteAccountSearchHistory(ctx context.Context, scope AccountScope, query, typ string, clear bool) error {
	if err := s.validateSearchScope(ctx, scope); err != nil {
		return err
	}
	query, typ, err := normalizeAccountSearch(query, typ)
	if err != nil || (!clear && !hasMediaSearchText(query)) {
		return errInvalidSearch
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err = tx.ExecContext(ctx, `UPDATE account_profiles SET updated_at=updated_at WHERE subject_id=? AND profile_id=?`, scope.Subject, scope.ProfileID); err != nil {
		return err
	}
	statement := `DELETE FROM account_search_history WHERE subject_id=? AND profile_id=?`
	args := []any{scope.Subject, scope.ProfileID}
	if !clear {
		statement += ` AND query_key=? AND media_type=?`
		args = append(args, strings.ToLower(query), typ)
	}
	if _, err = tx.ExecContext(ctx, statement, args...); err != nil {
		return err
	}
	return tx.Commit()
}
