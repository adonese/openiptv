package main

import (
	"context"
	"encoding/json"
	"sort"
)

// Only a continuation read enables this cache. Mutation and reconciliation
// paths do not reuse these reads, even when they annotate progress identities.
// All entries belong to one fixed account and database read snapshot.
type continuationReadCache struct {
	subject, profile string
	aliases          map[contentIdentity][]progressTarget
	aliasStates      map[string][]PlaybackState
	works            map[progressWorkReadKey][]progressWorkState
	categories       map[int64]map[categoryFlagKey]categoryFlags
}

type categoryFlagKey struct{ mediaType, remoteID string }

type categoryFlags struct{ hidden, locked bool }

// categoryFlags reads a provider's hidden or locked current categories once per
// continuation read, instead of once per candidate row. A category missing from
// the map is neither; so is every category of a provider row that is missing,
// which leaves the media's own flags, as the per-row query does.
func (c *continuationReadCache) categoryFlags(ctx context.Context, queryer sqlQueryer, providerID int64) (map[categoryFlagKey]categoryFlags, error) {
	if flags, found := c.categories[providerID]; found {
		return flags, nil
	}
	rows, err := queryer.QueryContext(ctx, `
		SELECT c.type, c.remote_id, c.hidden, c.locked
		FROM providers p
		JOIN categories c ON c.provider_id=p.id AND c.generation=p.generation
		WHERE p.id=? AND (c.hidden<>0 OR c.locked<>0)
	`, providerID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	flags := make(map[categoryFlagKey]categoryFlags)
	for rows.Next() {
		var key categoryFlagKey
		var hidden, locked int
		if err := rows.Scan(&key.mediaType, &key.remoteID, &hidden, &locked); err != nil {
			return nil, err
		}
		flags[key] = categoryFlags{hidden: hidden != 0, locked: locked != 0}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if c.categories == nil {
		c.categories = make(map[int64]map[categoryFlagKey]categoryFlags)
	}
	c.categories[providerID] = flags
	return flags, nil
}

type progressWorkReadKey struct {
	all                                bool
	mediaType, title, imdb, tmdb, tvdb string
	season, episode                    int
}

func progressWorkReadKeyFor(anchor *contentIdentity) progressWorkReadKey {
	if anchor == nil {
		return progressWorkReadKey{all: true}
	}
	key := progressWorkReadKey{mediaType: anchor.MediaType, title: anchor.TitleKey,
		imdb: anchor.IMDbID, tmdb: anchor.TMDBID, tvdb: anchor.TVDBID}
	if anchor.MediaType == MediaTypeEpisode {
		key.season, key.episode = anchor.Season, anchor.Episode
	}
	return key
}

func newContinuationReadCache(scope *AccountScope) *continuationReadCache {
	subject, profile := progressScopeKeys(scope)
	return &continuationReadCache{
		subject: subject, profile: profile,
		aliases:     make(map[contentIdentity][]progressTarget),
		aliasStates: make(map[string][]PlaybackState), works: make(map[progressWorkReadKey][]progressWorkState),
	}
}

func continuationReads(ctx context.Context) *continuationReadCache {
	if cache := progressIdentityReads(ctx); cache != nil {
		return cache.continuation
	}
	return nil
}

func scopedContinuationReads(ctx context.Context, scope *AccountScope) *continuationReadCache {
	cache := continuationReads(ctx)
	subject, profile := progressScopeKeys(scope)
	if cache == nil || cache.subject != subject || cache.profile != profile {
		return nil
	}
	return cache
}

func queryAliasPlaybackStates(ctx context.Context, queryer sqlQueryer, scope *AccountScope, aliases []progressTarget) ([]PlaybackState, error) {
	ids := make([]string, len(aliases))
	for i, alias := range aliases {
		ids[i] = alias.MediaID
	}
	sort.Strings(ids)
	payload, _ := json.Marshal(ids)
	key := string(payload)
	cache := scopedContinuationReads(ctx, scope)
	if cache != nil {
		if states, found := cache.aliasStates[key]; found {
			// Callers append durable checkpoints and sort by recency; preserve raw rows.
			return append([]PlaybackState(nil), states...), nil
		}
	}
	table, filter, args := progressTable(scope)
	for _, id := range ids {
		args = append(args, id)
	}
	states, err := queryPlaybackStates(ctx, queryer, `
		SELECT media_id, media_type, parent_series_id, position_ms, duration_ms,
			completed, removed, played_at, event_id, updated_at, revision
		FROM `+table+` WHERE `+filter+`media_id IN (`+placeholders(len(ids))+`)
		ORDER BY played_at DESC, event_id DESC, media_id`, args...)
	if err == nil && cache != nil {
		cache.aliasStates[key] = append([]PlaybackState(nil), states...)
	}
	return states, err
}
