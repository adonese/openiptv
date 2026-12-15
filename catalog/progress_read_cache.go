package main

import (
	"context"
	"database/sql"
	"errors"
	"sort"
	"strings"
	"time"
)

// Progress lists contain many projections of the same source event. Keep the
// immutable origins and current identity cohort once per read request instead
// of issuing several SQL statements for every projected row. This cache is
// never shared across requests, catalog snapshots, account scopes or writes.
type progressIdentityReadCache struct {
	continuation     *continuationReadCache
	subject, profile string
	identities       map[string]*contentIdentity
	origins          map[string]*contentIdentity
	candidates       map[string][]contentIdentity
	sourceOrigins    map[string]*PlaybackSourceOrigin
	sourceAvailable  map[string]bool
	sourcePlayedAt   map[string]*time.Time
	exactRoots       map[string]*ExactWorkRoot
	exactWorks       map[string]*ExactWorkContext
	identityEpoch    *uint64
}

type progressIdentityReadCacheKey struct{}

func withProgressIdentityReads(ctx context.Context, scope *AccountScope) context.Context {
	subject, profile := progressScopeKeys(scope)
	return context.WithValue(ctx, progressIdentityReadCacheKey{}, &progressIdentityReadCache{
		subject: subject, profile: profile,
		identities: make(map[string]*contentIdentity), origins: make(map[string]*contentIdentity),
		candidates:    make(map[string][]contentIdentity),
		sourceOrigins: make(map[string]*PlaybackSourceOrigin), sourceAvailable: make(map[string]bool),
		sourcePlayedAt: make(map[string]*time.Time),
		exactRoots:     make(map[string]*ExactWorkRoot), exactWorks: make(map[string]*ExactWorkContext),
	})
}

func progressIdentityReads(ctx context.Context) *progressIdentityReadCache {
	cache, _ := ctx.Value(progressIdentityReadCacheKey{}).(*progressIdentityReadCache)
	return cache
}

func readContentIdentity(ctx context.Context, queryer sqlQueryer, id string) (contentIdentity, error) {
	cache := progressIdentityReads(ctx)
	if cache != nil {
		if identity, found := cache.identities[id]; found {
			if identity == nil {
				return contentIdentity{}, sql.ErrNoRows
			}
			return *identity, nil
		}
	}
	identity, err := scanContentIdentity(queryer.QueryRowContext(ctx,
		`SELECT `+contentIdentityColumns+` FROM content_identity_snapshots WHERE media_id=?`, id))
	if cache != nil {
		if err == nil {
			cache.identities[id] = &identity
		} else if errors.Is(err, sql.ErrNoRows) {
			cache.identities[id] = nil
		}
	}
	return identity, err
}

func exactWorkCandidateCacheKey(anchor contentIdentity) string {
	anchor = anchor.asWork()
	return strings.Join([]string{anchor.MediaType, anchor.TitleKey, anchor.IMDbID, anchor.TMDBID, anchor.TVDBID}, "\x00")
}

func preloadProgressIdentityReads(ctx context.Context, queryer sqlQueryer, scope *AccountScope, states []PlaybackState) error {
	if err := preloadProgressOrigins(ctx, queryer, scope, states); err != nil {
		return err
	}
	return preloadPlaybackIdentities(ctx, queryer, states)
}

const progressIdentityReadBatch = 250

func preloadPlaybackIdentities(ctx context.Context, queryer sqlQueryer, states []PlaybackState) error {
	cache := progressIdentityReads(ctx)
	if cache == nil {
		return nil
	}
	ids := make(map[string]bool)
	for _, state := range states {
		for _, id := range []string{state.MediaID, state.ParentSeriesID} {
			if _, exists := cache.identities[id]; id != "" && !exists {
				ids[id] = true
			}
		}
	}
	orderedIDs := sortedReadKeys(ids)
	for start := 0; start < len(orderedIDs); start += progressIdentityReadBatch {
		batch := orderedIDs[start:min(start+progressIdentityReadBatch, len(orderedIDs))]
		args := make([]any, 0, len(batch))
		for _, id := range batch {
			args = append(args, id)
			cache.identities[id] = nil
		}
		rows, err := queryer.QueryContext(ctx, `SELECT `+contentIdentityColumns+`
			FROM content_identity_snapshots WHERE media_id IN (`+placeholders(len(batch))+`)`, args...)
		if err != nil {
			return err
		}
		for rows.Next() {
			identity, err := scanContentIdentity(rows)
			if err != nil {
				_ = rows.Close()
				return err
			}
			cache.identities[identity.MediaID] = &identity
		}
		if err := rows.Err(); err != nil {
			_ = rows.Close()
			return err
		}
		if err := rows.Close(); err != nil {
			return err
		}
	}
	return nil
}

func preloadProgressOrigins(ctx context.Context, queryer sqlQueryer, scope *AccountScope, states []PlaybackState) error {
	cache := progressIdentityReads(ctx)
	if cache == nil {
		return nil
	}
	subject, profile := progressScopeKeys(scope)
	if cache.subject != subject || cache.profile != profile {
		return errors.New("progress identity read scope mismatch")
	}
	events := make(map[string]bool)
	for _, state := range states {
		if _, exists := cache.origins[state.EventID]; !exists {
			events[state.EventID] = true
		}
	}
	orderedEvents := sortedReadKeys(events)
	for start := 0; start < len(orderedEvents); start += progressIdentityReadBatch {
		batch := orderedEvents[start:min(start+progressIdentityReadBatch, len(orderedEvents))]
		args := []any{subject, profile}
		for _, eventID := range batch {
			args = append(args, eventID)
			cache.origins[eventID] = nil
		}
		rows, err := queryer.QueryContext(ctx, `SELECT event_id, `+contentIdentityColumns+`
			FROM content_progress_origins WHERE subject_id=? AND profile_id=?
			AND event_id IN (`+placeholders(len(batch))+`)`, args...)
		if err != nil {
			return err
		}
		for rows.Next() {
			var identity contentIdentity
			var eventID string
			if err := rows.Scan(&eventID, &identity.MediaID, &identity.ProviderID, &identity.MediaType,
				&identity.ParentSeriesID, &identity.TitleKey, &identity.Year, &identity.IMDbID,
				&identity.TMDBID, &identity.TVDBID, &identity.Season, &identity.Episode); err != nil {
				_ = rows.Close()
				return err
			}
			cache.origins[eventID] = &identity
		}
		if err := rows.Err(); err != nil {
			_ = rows.Close()
			return err
		}
		if err := rows.Close(); err != nil {
			return err
		}
	}
	return nil
}

// A direct candidate may know another namespace that the anchor lacks. Its
// conflicting peer is part of the matcher universe for that pair, even when
// that peer has a translated title and shares none of the anchor's own keys.
// Read this evidence once through the indexed peer keys. Newly found witnesses
// never seed another expansion, so this is not a transitive catalog traversal.
func expandExactWorkCandidateNamespaces(ctx context.Context, queryer sqlQueryer, anchors map[string]contentIdentity, keys []string, candidates map[string][]contentIdentity) error {
	wanted := make(map[string][3]map[string]bool)
	type lookup struct {
		mediaType, value string
		namespace        int
	}
	lookups := make(map[string]lookup)
	lookupKeys := make(map[string]bool)
	seen := make(map[string]map[string]bool)
	for _, key := range keys {
		anchor := anchors[key].asWork()
		anchorIDs := []string{anchor.IMDbID, anchor.TMDBID, anchor.TVDBID}
		sets := [3]map[string]bool{{}, {}, {}}
		seen[key] = make(map[string]bool)
		for _, peer := range candidates[key] {
			seen[key][peer.MediaID] = true
			for i, value := range []string{peer.IMDbID, peer.TMDBID, peer.TVDBID} {
				if value != "" && value != anchorIDs[i] {
					sets[i][value] = true
					lookupKey := anchor.MediaType + "\x00" + []string{"imdb", "tmdb", "tvdb"}[i] + "\x00" + value
					lookups[lookupKey], lookupKeys[lookupKey] = lookup{anchor.MediaType, value, i}, true
				}
			}
		}
		wanted[key] = sets
	}
	ordered := sortedReadKeys(lookupKeys)
	const batchSize = 250
	for start := 0; start < len(ordered); start += batchSize {
		byType := make(map[string][3]map[string]bool)
		types := make(map[string]bool)
		for _, key := range ordered[start:min(start+batchSize, len(ordered))] {
			lookup := lookups[key]
			sets, found := byType[lookup.mediaType]
			if !found {
				sets = [3]map[string]bool{{}, {}, {}}
			}
			sets[lookup.namespace][lookup.value] = true
			byType[lookup.mediaType], types[lookup.mediaType] = sets, true
		}
		clauses, args := []string{}, []any{}
		for _, mediaType := range sortedReadKeys(types) {
			args = append(args, mediaType)
			matches := []string{}
			for i, column := range []string{"imdb_id", "tmdb_id", "tvdb_id"} {
				values := sortedReadKeys(byType[mediaType][i])
				if len(values) == 0 {
					continue
				}
				matches = append(matches, column+" IN ("+placeholders(len(values))+")")
				for _, value := range values {
					args = append(args, value)
				}
			}
			clauses = append(clauses, "(media_type=? AND ("+strings.Join(matches, " OR ")+"))")
		}
		rows, err := queryer.QueryContext(ctx, `SELECT `+contentIdentityColumns+`
   FROM content_identity_snapshots WHERE `+strings.Join(clauses, " OR ")+` ORDER BY media_id`, args...)
		if err != nil {
			return err
		}
		for rows.Next() {
			candidate, err := scanContentIdentity(rows)
			if err != nil {
				_ = rows.Close()
				return err
			}
			if !catalogProviderVisible(ctx, candidate.ProviderID) {
				continue
			}
			for _, key := range keys {
				if candidate.MediaType != anchors[key].MediaType || seen[key][candidate.MediaID] {
					continue
				}
				for i, value := range []string{candidate.IMDbID, candidate.TMDBID, candidate.TVDBID} {
					if value != "" && wanted[key][i][value] {
						candidates[key] = append(candidates[key], candidate)
						seen[key][candidate.MediaID] = true
						break
					}
				}
			}
		}
		if err := rows.Err(); err != nil {
			_ = rows.Close()
			return err
		}
		if err := rows.Close(); err != nil {
			return err
		}
	}
	for _, key := range keys {
		sort.Slice(candidates[key], func(i, j int) bool { return candidates[key][i].MediaID < candidates[key][j].MediaID })
	}
	return nil
}

func sortedReadKeys(keys map[string]bool) []string {
	ordered := make([]string, 0, len(keys))
	for key := range keys {
		ordered = append(ordered, key)
	}
	sort.Strings(ordered)
	return ordered
}

// Browse and progress pages can contain many roots. Fetch their indexed
// potential cohorts in bounded batches, rather than one statement per offer.
// Populate exactly the same unfiltered-by-year cohort as exactWorkCandidates.
func preloadExactWorkCandidates(ctx context.Context, queryer sqlQueryer, anchors []contentIdentity) error {
	cache := progressIdentityReads(ctx)
	if cache == nil {
		return errors.New("exact work reads require a request cache")
	}
	missing := make(map[string]contentIdentity)
	keys := make(map[string]bool)
	for _, anchor := range anchors {
		anchor = anchor.asWork()
		key := exactWorkCandidateCacheKey(anchor)
		if _, found := cache.candidates[key]; !found {
			missing[key], keys[key] = anchor, true
		}
	}
	ordered := sortedReadKeys(keys)
	const batchSize = 250
	for start := 0; start < len(ordered); start += batchSize {
		batch := ordered[start:min(start+batchSize, len(ordered))]
		byType := make(map[string][4]map[string]bool)
		types := make(map[string]bool)
		for _, key := range batch {
			anchor := missing[key]
			sets, found := byType[anchor.MediaType]
			if !found {
				sets = [4]map[string]bool{{}, {}, {}, {}}
			}
			for i, value := range []string{anchor.TitleKey, anchor.IMDbID, anchor.TMDBID, anchor.TVDBID} {
				if i == 0 || value != "" {
					sets[i][value] = true
				}
			}
			byType[anchor.MediaType], types[anchor.MediaType] = sets, true
			cache.candidates[key] = nil
		}
		clauses, args := []string{}, []any{}
		for _, mediaType := range sortedReadKeys(types) {
			args = append(args, mediaType)
			matches := []string{}
			for i, column := range []string{"title_key", "imdb_id", "tmdb_id", "tvdb_id"} {
				values := sortedReadKeys(byType[mediaType][i])
				if len(values) == 0 {
					continue
				}
				matches = append(matches, column+" IN ("+placeholders(len(values))+")")
				for _, value := range values {
					args = append(args, value)
				}
			}
			clauses = append(clauses, "(media_type=? AND ("+strings.Join(matches, " OR ")+"))")
		}
		rows, err := queryer.QueryContext(ctx, `SELECT `+contentIdentityColumns+`
			FROM content_identity_snapshots WHERE `+strings.Join(clauses, " OR ")+` ORDER BY media_id`, args...)
		if err != nil {
			return err
		}
		for rows.Next() {
			candidate, err := scanContentIdentity(rows)
			if err != nil {
				_ = rows.Close()
				return err
			}
			if !catalogProviderVisible(ctx, candidate.ProviderID) {
				continue
			}
			for _, key := range batch {
				anchor := missing[key]
				if anchor.MediaType == candidate.MediaType && (anchor.TitleKey == candidate.TitleKey || sharedExternalIdentity(anchor, candidate)) {
					cache.candidates[key] = append(cache.candidates[key], candidate)
				}
			}
		}
		if err := rows.Err(); err != nil {
			_ = rows.Close()
			return err
		}
		if err := rows.Close(); err != nil {
			return err
		}
		if err := expandExactWorkCandidateNamespaces(ctx, queryer, missing, batch, cache.candidates); err != nil {
			return err
		}
	}
	return nil
}
