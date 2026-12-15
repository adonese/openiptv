package main

import (
	"context"
	"database/sql"
	"errors"
	"log"
	"strings"
	"time"
)

func (s *Store) AccountPutProgress(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
	request ProgressMutationRequest,
) (PlaybackState, bool, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return PlaybackState{}, false, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	target, err := s.resolveProgressTarget(ctx, strings.TrimSpace(mediaID), false)
	if err != nil {
		return PlaybackState{}, false, err
	}
	return s.applyAccountPlaybackMutation(ctx, scope, target, playbackMutation{
		Operation:  progressOperationUpsert,
		PositionMS: request.PositionMS,
		DurationMS: request.DurationMS,
		Completed:  request.Completed,
		PlayedAt:   request.PlayedAt,
		EventID:    strings.TrimSpace(request.EventID),
	})
}

func (s *Store) AccountRemoveProgress(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
	request RemoveProgressRequest,
) (PlaybackState, bool, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return PlaybackState{}, false, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	mediaID = strings.TrimSpace(mediaID)
	target, err := s.resolveProgressTarget(ctx, mediaID, true)
	if errors.Is(err, ErrProgressTargetNotFound) {
		state, stateErr := s.AccountPlaybackState(ctx, scope, mediaID)
		if stateErr != nil {
			return PlaybackState{}, false, stateErr
		}
		target = progressTarget{
			MediaID: state.MediaID, MediaType: state.MediaType,
			ParentSeriesID: state.ParentSeriesID, DurationMS: state.DurationMS,
		}
	} else if err != nil {
		return PlaybackState{}, false, err
	}
	return s.applyAccountPlaybackMutation(ctx, scope, target, playbackMutation{
		Operation: progressOperationRemove,
		PlayedAt:  request.PlayedAt,
		EventID:   strings.TrimSpace(request.EventID),
	})
}

func (s *Store) applyAccountPlaybackMutation(
	ctx context.Context,
	scope AccountScope,
	target progressTarget,
	mutation playbackMutation,
) (PlaybackState, bool, error) {
	state, applied, err := s.applySharedPlaybackMutation(ctx, &scope, target, mutation)
	state, err = s.playbackStateTransport(ctx, &scope, state, err)
	return state, applied, err
}

func accountPlaybackEventMatches(
	ctx context.Context,
	queryer sqlQueryer,
	scope AccountScope,
	mediaID string,
	mutation playbackMutation,
) (bool, error) {
	row := queryer.QueryRowContext(ctx, `
		SELECT media_id, operation, position_ms, duration_ms, completed, client_played_at
		FROM account_playback_events
		WHERE subject_id=? AND profile_id=? AND event_id=?
	`, scope.Subject, scope.ProfileID, mutation.EventID)
	var storedMediaID, operation string
	var positionMS, durationMS, playedAt int64
	var completed int
	if err := row.Scan(&storedMediaID, &operation, &positionMS, &durationMS, &completed, &playedAt); err != nil {
		return false, err
	}
	return storedMediaID == mediaID && operation == mutation.Operation &&
		positionMS == mutation.PositionMS && durationMS == mutation.DurationMS &&
		intBool(completed) == mutation.Completed && playedAt == mutation.ClientPlayedAt.UnixMilli(), nil
}

func (s *Store) AccountPlaybackState(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
) (PlaybackState, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return PlaybackState{}, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	if err := s.ensureContentIdentities(ctx); err != nil {
		return PlaybackState{}, err
	}
	return s.readPlaybackStateTransport(ctx, &scope, strings.TrimSpace(mediaID))
}

func accountPlaybackStateByID(
	ctx context.Context,
	queryer sqlQueryer,
	scope AccountScope,
	mediaID string,
) (PlaybackState, error) {
	return sharedPlaybackStateByID(ctx, queryer, &scope, mediaID)
}

func storedAccountPlaybackStateByID(
	ctx context.Context,
	queryer sqlQueryer,
	scope AccountScope,
	mediaID string,
) (PlaybackState, error) {
	row := queryer.QueryRowContext(ctx, `
		SELECT media_id, media_type, parent_series_id, position_ms, duration_ms,
			completed, removed, played_at, event_id, updated_at, revision
		FROM account_playback_progress
		WHERE subject_id=? AND profile_id=? AND media_id=?
	`, scope.Subject, scope.ProfileID, mediaID)
	return scanPlaybackState(row)
}

func (s *Store) AccountPlaybackStates(
	ctx context.Context,
	scope AccountScope,
	limit int,
) ([]PlaybackState, error) {
	states, _, err := s.AccountPlaybackStatesPage(ctx, scope, limit, accountProgressCursor{})
	return states, err
}

func (s *Store) AccountPlaybackStatesPage(
	ctx context.Context,
	scope AccountScope,
	limit int,
	cursor accountProgressCursor,
) ([]PlaybackState, string, error) {
	return s.accountPlaybackStatesPage(ctx, scope, limit, cursor, nil)
}

// The revision check and the page it describes must see the very same rows.
func (s *Store) accountPlaybackStatesPage(ctx context.Context, scope AccountScope, limit int,
	cursor accountProgressCursor, snapshot *progressSnapshotRequest,
) ([]PlaybackState, string, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return nil, "", err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	if err := s.reconcileSharedProgress(ctx, &scope); err != nil {
		return nil, "", err
	}
	if !cursor.isZero() && cursor.Scope != accountProgressCursorScope(scope) {
		return nil, "", errors.New("invalid progress cursor")
	}
	if limit < 1 {
		limit = 100
	}
	if limit > 500 {
		limit = 500
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return nil, "", err
	}
	defer tx.Rollback()
	if snapshot != nil {
		if _, supported := s.db.Driver().(postgresRebindingDriver); supported {
			snapshot.revision, err = accountProgressSnapshotRevision(ctx, tx, scope)
			if err != nil {
				return nil, "", err
			}
			if cursor.isZero() && snapshot.known == snapshot.revision {
				snapshot.unchanged = true
				return nil, "", tx.Commit()
			}
		}
	}
	ctx = withProgressIdentityReads(ctx, &scope)
	states := make([]PlaybackState, 0, limit+1)
	for len(states) <= limit {
		query := `
			SELECT media_id, media_type, parent_series_id, position_ms, duration_ms,
				completed, removed, played_at, event_id, updated_at, revision
			FROM account_playback_progress
			WHERE subject_id=? AND profile_id=?
			ORDER BY played_at DESC, event_id DESC, media_id
			LIMIT ?
		`
		arguments := []any{scope.Subject, scope.ProfileID, limit + 1}
		if !cursor.isZero() {
			query = `
			SELECT media_id, media_type, parent_series_id, position_ms, duration_ms,
				completed, removed, played_at, event_id, updated_at, revision
			FROM account_playback_progress
			WHERE subject_id=? AND profile_id=? AND (
				played_at<? OR
				(played_at=? AND event_id<?) OR
				(played_at=? AND event_id=? AND media_id>?)
			)
			ORDER BY played_at DESC, event_id DESC, media_id
			LIMIT ?
		`
			arguments = []any{
				scope.Subject, scope.ProfileID,
				cursor.PlayedAtMS, cursor.PlayedAtMS, cursor.EventID,
				cursor.PlayedAtMS, cursor.EventID, cursor.MediaID,
				limit + 1,
			}
		}
		batch, err := queryPlaybackStates(ctx, tx, query, arguments...)
		if err != nil {
			return nil, "", err
		}
		if err := preloadProgressIdentityReads(ctx, tx, &scope, batch); err != nil {
			return nil, "", err
		}
		for _, state := range batch {
			compatible, err := stateMatchesCurrentIdentity(ctx, tx, &scope, state, state.MediaID)
			if err != nil {
				return nil, "", err
			}
			if compatible {
				states = append(states, state)
			}
			cursor = accountProgressCursor{Scope: accountProgressCursorScope(scope), PlayedAtMS: state.PlayedAt.UnixMilli(), EventID: state.EventID, MediaID: state.MediaID}
			if len(states) > limit {
				break
			}
		}
		if len(batch) < limit+1 {
			break
		}
	}
	if err := attachPlaybackSourceOrigins(ctx, tx, &scope, states[:min(limit, len(states))]); err != nil {
		return nil, "", err
	}
	if err := tx.Commit(); err != nil {
		return nil, "", err
	}
	if len(states) <= limit {
		return states, "", nil
	}
	states = states[:limit]
	return states, encodeAccountProgressCursor(scope, states[len(states)-1]), nil
}

func (s *Store) PruneAccountPlaybackEvents(ctx context.Context, now time.Time) (int64, error) {
	cutoff := now.UTC().Add(-playbackEventRetention).UnixMilli()
	result, err := s.db.ExecContext(ctx, `
		DELETE FROM account_playback_events
		WHERE (subject_id, profile_id, event_id) IN (
			SELECT candidate.subject_id, candidate.profile_id, candidate.event_id
			FROM account_playback_events AS candidate
			WHERE candidate.received_at < ?
				AND candidate.client_played_at = candidate.played_at
				AND NOT EXISTS (
					SELECT 1 FROM account_playback_progress AS progress
					WHERE progress.subject_id=candidate.subject_id
						AND progress.profile_id=candidate.profile_id
						AND progress.event_id=candidate.event_id
				)
				AND NOT EXISTS (
					SELECT 1 FROM content_progress_work_states w
					WHERE w.subject_id=candidate.subject_id AND w.profile_id=candidate.profile_id
						AND w.event_id=candidate.event_id
				)
			ORDER BY candidate.received_at, candidate.subject_id, candidate.profile_id, candidate.event_id
			LIMIT 10000
		)
	`, cutoff)
	if err != nil {
		return 0, err
	}
	count, err := result.RowsAffected()
	if err != nil {
		return 0, err
	}
	if err := s.pruneProgressOrigins(ctx, true); err != nil {
		return count, err
	}
	return count, nil
}

func (s *Store) maybePruneAccountPlaybackEvents(now time.Time) {
	s.accountPlaybackMaintenanceMu.Lock()
	if !s.lastAccountPlaybackEventPrune.IsZero() &&
		now.Sub(s.lastAccountPlaybackEventPrune) < playbackEventPruneEvery {
		s.accountPlaybackMaintenanceMu.Unlock()
		return
	}
	s.lastAccountPlaybackEventPrune = now
	s.accountPlaybackMaintenanceMu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, err := s.PruneAccountPlaybackEvents(ctx, now); err != nil {
		log.Printf("account playback event pruning failed: %v", redactError(err))
		s.accountPlaybackMaintenanceMu.Lock()
		if s.lastAccountPlaybackEventPrune.Equal(now) {
			s.lastAccountPlaybackEventPrune = time.Time{}
		}
		s.accountPlaybackMaintenanceMu.Unlock()
	}
}
