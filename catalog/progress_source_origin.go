package main

import (
	"context"
	"database/sql"
	"strings"
	"time"
)

// Origin transport is a read-only annotation. It must not turn an imported
// alias into the source of a new playback event or change the next episode.
func attachPlaybackSourceOrigins(ctx context.Context, queryer sqlQueryer, scope *AccountScope, states []PlaybackState) error {
	if progressIdentityReads(ctx) == nil {
		ctx = withProgressIdentityReads(ctx, scope)
	}
	if err := preloadProgressIdentityReads(ctx, queryer, scope, states); err != nil {
		return err
	}
	cache := progressIdentityReads(ctx)
	sourceStates := make([]PlaybackState, 0, len(states))
	mediaIDs, episodeIDs := make(map[string]bool), make(map[string]bool)
	events := make(map[string]bool)
	for _, state := range states {
		origin := cache.origins[state.EventID]
		if origin == nil || !catalogProviderVisible(ctx, origin.ProviderID) {
			continue
		}
		if _, exists := cache.sourcePlayedAt[state.EventID]; !exists {
			events[state.EventID] = true
		}
		sourceStates = append(sourceStates, PlaybackState{MediaID: origin.MediaID, ParentSeriesID: origin.ParentSeriesID, EventID: state.EventID})
		if _, exists := cache.sourceAvailable[origin.MediaID]; !exists {
			if origin.MediaType == MediaTypeEpisode {
				episodeIDs[origin.MediaID] = true
			} else {
				mediaIDs[origin.MediaID] = true
			}
		}
	}
	if err := preloadProgressIdentityReads(ctx, queryer, scope, sourceStates); err != nil {
		return err
	}
	if err := preloadPlaybackSourceAvailability(ctx, queryer, mediaIDs, false); err != nil {
		return err
	}
	if err := preloadPlaybackSourceAvailability(ctx, queryer, episodeIDs, true); err != nil {
		return err
	}
	if err := preloadPlaybackSourceTimes(ctx, queryer, scope, events); err != nil {
		return err
	}
	for i := range states {
		state := &states[i]
		state.SourceOrigin = nil
		if source, found := cache.sourceOrigins[state.EventID]; found {
			state.SourceOrigin = source
			continue
		}
		cache.sourceOrigins[state.EventID] = nil
		origin := cache.origins[state.EventID]
		playedAt := cache.sourcePlayedAt[state.EventID]
		if origin == nil || playedAt == nil || !catalogProviderVisible(ctx, origin.ProviderID) {
			continue
		}
		if current, err := readContentIdentity(ctx, queryer, origin.MediaID); err == nil {
			if current.ProviderID != origin.ProviderID || current.ParentSeriesID != origin.ParentSeriesID {
				continue
			}
		}
		compatible, err := stateMatchesCurrentIdentity(ctx, queryer, scope, *state, origin.MediaID)
		if err != nil {
			return err
		}
		if !compatible {
			continue
		}
		source := &PlaybackSourceOrigin{
			MediaID: origin.MediaID, ParentSeriesID: origin.ParentSeriesID,
			ProviderID: origin.ProviderID, MediaType: origin.MediaType,
			EventID: state.EventID, PlayedAt: *playedAt,
			Available: cache.sourceAvailable[origin.MediaID],
		}
		state.SourceOrigin = source
		cache.sourceOrigins[state.EventID] = source
	}
	return attachPlaybackExactWork(ctx, queryer, states)
}

// The ledger/checkpoint timestamp is authoritative even when an old projected
// row differs. Never infer actual-source recency from the first alias in a page.
func preloadPlaybackSourceTimes(ctx context.Context, queryer sqlQueryer, scope *AccountScope, events map[string]bool) error {
	cache := progressIdentityReads(ctx)
	ordered := sortedReadKeys(events)
	subject, profile := progressScopeKeys(scope)
	const batchSize = 250
	for start := 0; start < len(ordered); start += batchSize {
		batch := ordered[start:min(start+batchSize, len(ordered))]
		table, filter, eventArgs := "playback_events", "", []any{}
		if scope != nil {
			table, filter, eventArgs = "account_playback_events", "subject_id=? AND profile_id=? AND ", []any{subject, profile}
		}
		args := append([]any(nil), eventArgs...)
		for _, event := range batch {
			args = append(args, event)
			cache.sourcePlayedAt[event] = nil
		}
		args = append(args, subject, profile)
		for _, event := range batch {
			args = append(args, event)
		}
		rows, err := queryer.QueryContext(ctx, `SELECT event_id, MAX(played_at) FROM (
			SELECT event_id, played_at FROM `+table+` WHERE `+filter+`event_id IN (`+placeholders(len(batch))+`)
			UNION ALL SELECT event_id, played_at FROM content_progress_work_states
			WHERE subject_id=? AND profile_id=? AND event_id IN (`+placeholders(len(batch))+`)
		) source_times GROUP BY event_id`, args...)
		if err != nil {
			return err
		}
		for rows.Next() {
			var event string
			var milliseconds int64
			if err := rows.Scan(&event, &milliseconds); err != nil {
				_ = rows.Close()
				return err
			}
			at := time.UnixMilli(milliseconds).UTC()
			cache.sourcePlayedAt[event] = &at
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

func preloadPlaybackSourceAvailability(ctx context.Context, queryer sqlQueryer, ids map[string]bool, episodes bool) error {
	cache := progressIdentityReads(ctx)
	ordered := sortedReadKeys(ids)
	const batchSize = 250
	for start := 0; start < len(ordered); start += batchSize {
		batch := ordered[start:min(start+batchSize, len(ordered))]
		args := make([]any, 0, len(batch))
		for _, id := range batch {
			args = append(args, id)
			cache.sourceAvailable[id] = false
		}
		query := `SELECT m.id FROM media m JOIN providers p ON p.id=m.provider_id
			LEFT JOIN categories c ON c.provider_id=m.provider_id AND c.generation=p.generation
				AND c.type=m.type AND c.remote_id=m.category_remote_id
			WHERE m.generation=p.generation AND m.hidden=0 AND COALESCE(c.hidden,0)=0
				AND m.id IN (` + placeholders(len(batch)) + `)`
		if episodes {
			query = `SELECT e.id FROM episodes e JOIN media m ON m.id=e.series_id
				JOIN providers p ON p.id=m.provider_id
				JOIN episode_cache ec ON ec.series_id=m.id AND ec.source_hash=m.source_hash
				LEFT JOIN categories c ON c.provider_id=m.provider_id AND c.generation=p.generation
					AND c.type=m.type AND c.remote_id=m.category_remote_id
				WHERE e.available=1 AND e.provider_id=m.provider_id AND m.type='SERIES'
					AND m.generation=p.generation AND m.hidden=0 AND COALESCE(c.hidden,0)=0
					AND e.id IN (` + placeholders(len(batch)) + `)`
		}
		rows, err := queryer.QueryContext(ctx, query, args...)
		if err != nil {
			return err
		}
		for rows.Next() {
			var id string
			if err := rows.Scan(&id); err != nil {
				_ = rows.Close()
				return err
			}
			cache.sourceAvailable[id] = true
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

func attachPlaybackSourceOrigin(ctx context.Context, queryer sqlQueryer, scope *AccountScope, state PlaybackState, err error) (PlaybackState, error) {
	if err != nil {
		return state, err
	}
	states := []PlaybackState{state}
	if err := attachPlaybackSourceOrigins(ctx, queryer, scope, states); err != nil {
		return PlaybackState{}, err
	}
	return states[0], nil
}

func (s *Store) playbackStateTransport(ctx context.Context, scope *AccountScope, state PlaybackState, err error) (PlaybackState, error) {
	if err != nil {
		return state, err
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return PlaybackState{}, err
	}
	defer tx.Rollback()
	ctx = withProgressIdentityReads(ctx, scope)
	state, err = attachPlaybackSourceOrigin(ctx, tx, scope, state, nil)
	if err != nil {
		return PlaybackState{}, err
	}
	return state, tx.Commit()
}

func (s *Store) readPlaybackStateTransport(ctx context.Context, scope *AccountScope, mediaID string) (PlaybackState, error) {
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return PlaybackState{}, err
	}
	defer tx.Rollback()
	ctx = withProgressIdentityReads(ctx, scope)
	state, err := sharedPlaybackStateByID(ctx, tx, scope, mediaID)
	state, err = attachPlaybackSourceOrigin(ctx, tx, scope, state, err)
	if err != nil {
		return PlaybackState{}, err
	}
	return state, tx.Commit()
}

func (s *Store) attachAccountSyncSourceOrigins(ctx context.Context, scope AccountScope, mutations []AccountProgressSyncMutation, results []AccountSyncMutationResult) error {
	if len(mutations) == 0 {
		return nil
	}
	ids := make(map[string]bool)
	mediaByEvent := make(map[string]string, len(mutations))
	for _, mutation := range mutations {
		id := strings.TrimSpace(mutation.MediaID)
		ids[id] = true
		mediaByEvent[strings.TrimSpace(mutation.EventID)] = id
	}
	ordered := sortedReadKeys(ids)
	args := []any{scope.Subject, scope.ProfileID}
	for _, id := range ordered {
		args = append(args, id)
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return err
	}
	defer tx.Rollback()
	ctx = withProgressIdentityReads(ctx, &scope)
	states, err := queryPlaybackStates(ctx, tx, `SELECT media_id, media_type, parent_series_id,
		position_ms, duration_ms, completed, removed, played_at, event_id, updated_at, revision
		FROM account_playback_progress WHERE subject_id=? AND profile_id=?
		AND media_id IN (`+placeholders(len(ordered))+`)`, args...)
	if err != nil {
		return err
	}
	if err := preloadProgressIdentityReads(ctx, tx, &scope, states); err != nil {
		return err
	}
	compatible := make([]PlaybackState, 0, len(states))
	for _, state := range states {
		valid, err := stateMatchesCurrentIdentity(ctx, tx, &scope, state, state.MediaID)
		if err != nil {
			return err
		}
		if valid {
			compatible = append(compatible, state)
		}
	}
	if err := attachPlaybackSourceOrigins(ctx, tx, &scope, compatible); err != nil {
		return err
	}
	sources := make(map[string]*PlaybackSourceOrigin, len(compatible))
	exactWorks := make(map[string]*ExactWorkContext, len(compatible))
	for _, state := range compatible {
		sources[state.MediaID] = state.SourceOrigin
		exactWorks[state.MediaID] = state.ExactWork
	}
	for i := range results {
		if results[i].Kind == accountSyncKindProgress {
			results[i].SourceOrigin = sources[mediaByEvent[results[i].EventID]]
			results[i].ExactWork = exactWorks[mediaByEvent[results[i].EventID]]
		}
	}
	return tx.Commit()
}
