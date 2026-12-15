package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

const (
	mediaSearchCacheTTL        = 2 * time.Minute
	mediaSearchCacheMaxEntries = 32
	mediaSearchCacheMaxBytes   = 32 << 20
)

type mediaSearchCacheEntry struct {
	ids       []string // Immutable; pages hydrate current media and health separately.
	expiresAt time.Time
	bytes     int
}

// Each Store owns its cache, so catalog databases and tenants cannot share IDs.
type mediaSearchCache struct {
	mu      sync.Mutex
	entries map[[sha256.Size]byte]mediaSearchCacheEntry
	bytes   int
}

func (c *mediaSearchCache) get(key [sha256.Size]byte, now time.Time) ([]string, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	entry, ok := c.entries[key]
	if ok && !now.Before(entry.expiresAt) {
		c.remove(key)
		return nil, false
	}
	return entry.ids, ok
}

func (c *mediaSearchCache) put(key [sha256.Size]byte, ids []string, now time.Time) {
	size := cap(ids) * 16
	for _, id := range ids {
		size += len(id)
	}
	if size > mediaSearchCacheMaxBytes {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.entries == nil {
		c.entries = make(map[[sha256.Size]byte]mediaSearchCacheEntry)
	}
	for key, entry := range c.entries {
		if !now.Before(entry.expiresAt) {
			c.remove(key)
		}
	}
	c.remove(key)
	for len(c.entries) >= mediaSearchCacheMaxEntries || c.bytes+size > mediaSearchCacheMaxBytes {
		var oldest [sha256.Size]byte
		var expiry time.Time
		for key, entry := range c.entries {
			if expiry.IsZero() || entry.expiresAt.Before(expiry) {
				oldest, expiry = key, entry.expiresAt
			}
		}
		c.remove(oldest)
	}
	c.entries[key] = mediaSearchCacheEntry{ids: ids, expiresAt: now.Add(mediaSearchCacheTTL), bytes: size}
	c.bytes += size
}

// Caller holds mu.
func (c *mediaSearchCache) remove(key [sha256.Size]byte) {
	c.bytes -= c.entries[key].bytes
	delete(c.entries, key)
}

func (s *Store) listMediaSearchPage(
	ctx context.Context, queryer sqlQueryer, generation int64, opts ListMediaOptions,
	sortMode MediaSort, orderBy string, clauses []string, args []any,
) ([]Media, string, error) {
	clauses, args = appendMediaGuideFilter(clauses, args, opts.Guide)
	if !opts.IncludeStale {
		clauses = append(clauses, "m.generation=?")
		args = append(args, generation)
	}
	search := s.mediaSearch(opts.Query)
	filter, filterArgs := search.sqlFilter(opts.Type)
	rankArgs := append(append([]any(nil), args...), filterArgs...)
	var order []string
	if opts.IncludeStale {
		order = append(order, "CASE WHEN m.generation=p.generation THEN 0 ELSE 1 END")
	}
	if relevance, relevanceArgs := search.sqlOrder(); relevance != "" {
		order = append(order, relevance)
		rankArgs = append(rankArgs, relevanceArgs...)
	}
	order = append(order, orderBy)
	// A score-only LIMIT can split ties before the requested sort and ID decide
	// their order. Rank once instead, without joining per-item detail tables.
	rankQuery := `SELECT m.id FROM media m JOIN providers p ON p.id=m.provider_id
		WHERE ` + strings.Join(clauses, " AND ") + ` AND (` + filter + `)
		ORDER BY ` + strings.Join(order, ", ")
	orderingBinding := mediaCursorOrderingBinding(opts, sortMode)
	keyData, err := json.Marshal([]any{generation, orderingBinding, rankQuery, rankArgs})
	if err != nil {
		return nil, "", err
	}
	key := sha256.Sum256(keyData)
	ids, found := s.mediaSearchCache.get(key, time.Now())
	if !found {
		ids, err = queryMediaSearchIDs(ctx, queryer, rankQuery, rankArgs)
		if err != nil {
			return nil, "", err
		}
		if opts.Type != ContentLive && hasMediaSearchText(opts.Query) {
			exact, err := exactTitleSearchIDs(ctx, queryer, opts.Query, clauses, args, orderBy)
			if err != nil {
				return nil, "", err
			}
			if len(exact) > 0 {
				seen := make(map[string]bool, len(exact))
				for _, id := range exact {
					seen[id] = true
				}
				ids = append(exact, slices.DeleteFunc(ids, func(id string) bool { return seen[id] })...)
			}
		}
		// Preserve the rank and pagination of an existing result set. Fill a
		// sparse first page from translated names, or rescue a misspelled,
		// unfinished title. Do this once per cached search, never per card.
		if len(ids) < 8 && !opts.IncludeStale && utf8.RuneCountInString(opts.Query) >= 2 && hasMediaSearchText(opts.Query) {
			if len(ids) == 0 {
				// The full results query has already tried ordinary prefixes.
				near, err := s.completeTitles(ctx, queryer, opts.Query, opts.Type, clauses, args, 12, nil)
				if err != nil {
					return nil, "", err
				}
				for _, match := range near {
					if !slices.Contains(ids, match.MediaID) {
						ids = append(ids, match.MediaID)
					}
				}
			} else if opts.Type != ContentLive {
				err := alternateTitleCandidates(ctx, queryer, opts.Query, clauses, args, func(entry SearchSuggestion, _ sql.NullInt64) {
					if !slices.Contains(ids, entry.MediaID) {
						ids = append(ids, entry.MediaID)
					}
				})
				if err != nil {
					return nil, "", err
				}
			}
		}
		s.mediaSearchCache.put(key, ids, time.Now())
	}
	// These can change without a catalog publish. Keep them out of the cached
	// ranking and recheck them in this page's repeatable-read transaction.
	if !opts.IncludeLocked {
		clauses = append(clauses, "m.locked=0")
	}
	if opts.Health != "" {
		clauses = append(clauses, "COALESCE(sc.status, 'unknown')=?")
		args = append(args, opts.Health)
	}
	var out []Media
	for offset := max(opts.Offset, 0); offset < len(ids); {
		pageIDs := ids[offset:min(offset+opts.Limit+1, len(ids))]
		pageArgs := append([]any(nil), args...)
		for _, id := range pageIDs {
			pageArgs = append(pageArgs, id)
		}
		// Bound IN parameters also let SQLite fixtures exercise pagination.
		placeholders := strings.TrimSuffix(strings.Repeat("?,", len(pageIDs)), ",")
		query := `SELECT ` + mediaSelectColumns + ` FROM media m
			JOIN providers p ON p.id=m.provider_id
			LEFT JOIN stream_checks sc ON sc.media_id=m.id
			LEFT JOIN episode_cache ec ON m.type='SERIES' AND ec.series_id=m.id AND ec.source_hash=m.source_hash
			WHERE ` + strings.Join(clauses, " AND ") + ` AND m.id IN (` + placeholders + `)`
		rows, err := queryer.QueryContext(ctx, query, pageArgs...)
		if err != nil {
			return nil, "", err
		}
		byID := make(map[string]Media, len(pageIDs))
		for rows.Next() {
			media, err := scanMedia(rows)
			if err != nil {
				_ = rows.Close()
				return nil, "", err
			}
			byID[media.ID] = media
		}
		if err := rows.Err(); err != nil {
			_ = rows.Close()
			return nil, "", err
		}
		if err := rows.Close(); err != nil {
			return nil, "", err
		}
		for _, id := range pageIDs {
			if media, ok := byID[id]; ok {
				if len(out) == opts.Limit {
					return out, encodeMediaCursor(generation, offset, orderingBinding), nil
				}
				out = append(out, media)
			}
			offset++
		}
	}
	return out, "", nil
}

// The newest generation can be absent from the planner's statistics right
// after publication. Keep the small title → offering lookup separate from
// the generation filter. Otherwise a one-row estimate on media can turn an
// absent title into a scan of every offer, repeating the alias lookup for each.
const titleOfferJoins = `
	JOIN catalog_offerings co ON co.work_id=t.work_id
	JOIN recommendation_catalog_index_state idx ON idx.provider_id=co.provider_id
		AND idx.media_id=co.media_id AND idx.work_id=co.work_id AND ` + acceptedTitleWork + `
	JOIN media m ON m.id=co.media_id AND m.provider_id=co.provider_id`

// Only fields used by list filters, suggestion visibility checks and sorting
// cross the materialization boundary. The full page is hydrated separately.
const titleOfferFields = `m.id,m.provider_id,m.generation,m.type,m.category_remote_id,m.name,m.epg_channel_id`

func exactTitleSearchIDs(ctx context.Context, queryer sqlQueryer, title string, clauses []string, args []any, orderBy string) ([]string, error) {
	titleJSON, _ := json.Marshal(strings.TrimSpace(title))
	query := `WITH titles AS (
			SELECT work_id FROM content_work_aliases WHERE normalized_alias=?
			UNION SELECT work_id FROM metadata_facts
				WHERE source='tmdb' AND field='title' AND confidence>=0.90 AND lower(value_json)=lower(?)
		), matches AS MATERIALIZED (
			SELECT ` + titleOfferFields + `,m.channel_number,m.year,m.added_at,m.rating FROM titles t` + titleOfferJoins + `
		)
		SELECT m.id FROM matches m JOIN providers p ON p.id=m.provider_id
		WHERE ` + strings.Join(clauses, " AND ") + ` ORDER BY ` + orderBy
	return queryMediaSearchIDs(ctx, queryer, query, append([]any{normalizeCanonicalTitle(title), string(titleJSON)}, args...))
}

func queryMediaSearchIDs(ctx context.Context, queryer sqlQueryer, query string, args []any) ([]string, error) {
	rows, err := queryer.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	return ids, rows.Err()
}
