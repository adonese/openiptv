package main

import (
	"context"
	"database/sql"
	"errors"
	"sort"
	"strings"
	"time"
)

func identityProgressTarget(identity contentIdentity) progressTarget {
	return progressTarget{MediaID: identity.MediaID, MediaType: identity.MediaType, ParentSeriesID: identity.ParentSeriesID}
}

// Only positive episode numbers and unambiguous coordinates can be shared.
// Season zero is valid for specials. Historical unavailable episode IDs remain
// aliases, while duplicate coordinates in a current snapshot are left alone.
func progressAliases(ctx context.Context, queryer sqlQueryer, target progressTarget) ([]progressTarget, error) {
	anchor, err := readContentIdentity(ctx, queryer, target.MediaID)
	if errors.Is(err, sql.ErrNoRows) {
		return []progressTarget{target}, nil
	}
	if err != nil {
		return nil, err
	}
	return progressAliasesForIdentity(ctx, queryer, anchor)
}

func immutableIdentityEqual(left, right contentIdentity) bool {
	return left.MediaType == right.MediaType && left.ProviderID == right.ProviderID &&
		left.TitleKey == right.TitleKey && left.Year == right.Year && left.IMDbID == right.IMDbID &&
		left.TMDBID == right.TMDBID && left.TVDBID == right.TVDBID &&
		(left.MediaType != MediaTypeEpisode || left.Season == right.Season && left.Episode == right.Episode)
}

func progressAliasesForIdentity(ctx context.Context, queryer sqlQueryer, anchor contentIdentity) ([]progressTarget, error) {
	cache := continuationReads(ctx)
	if cache != nil {
		if aliases, found := cache.aliases[anchor]; found {
			return append([]progressTarget(nil), aliases...), nil
		}
	}
	aliases, err := readProgressAliasesForIdentity(ctx, queryer, anchor)
	if err == nil && cache != nil {
		cache.aliases[anchor] = append([]progressTarget(nil), aliases...)
	}
	return aliases, err
}

func readProgressAliasesForIdentity(ctx context.Context, queryer sqlQueryer, anchor contentIdentity) ([]progressTarget, error) {
	target := identityProgressTarget(anchor)
	if !catalogProviderVisible(ctx, anchor.ProviderID) {
		return nil, ErrProgressTargetNotFound
	}
	if anchor.MediaType == MediaTypeEpisode && (anchor.Season < 0 || anchor.Episode <= 0) {
		current, err := contentIdentityByID(ctx, queryer, anchor.MediaID)
		if errors.Is(err, sql.ErrNoRows) {
			return nil, nil
		}
		if err != nil {
			return nil, err
		}
		if immutableIdentityEqual(current, anchor) {
			return []progressTarget{target}, nil
		}
		return nil, nil
	}
	candidates, err := exactWorkCandidates(ctx, queryer, anchor)
	if err != nil {
		return nil, err
	}
	// A parent may already have left the catalog; the episode's durable work
	// snapshot is still sufficient to match a newly discovered replacement.
	parentPresent := false
	for _, candidate := range candidates {
		parentPresent = parentPresent || candidate.MediaID == anchor.asWork().MediaID
	}
	if anchor.MediaType == MediaTypeEpisode && !parentPresent {
		if _, err := contentIdentityByID(ctx, queryer, anchor.ParentSeriesID); errors.Is(err, sql.ErrNoRows) {
			candidates = append(candidates, anchor.asWork())
		} else if err != nil {
			return nil, err
		}
	}
	universe := append(append([]contentIdentity(nil), candidates...), anchor.asWork())
	workIDs := make([]string, 0, len(candidates))
	seen := make(map[string]bool)
	for _, candidate := range candidates {
		if !seen[candidate.MediaID] && (candidate.MediaID == anchor.asWork().MediaID && immutableIdentityEqual(candidate.asWork(), anchor.asWork()) || sameExactWork(anchor, candidate, universe)) {
			seen[candidate.MediaID] = true
			workIDs = append(workIDs, candidate.MediaID)
		}
	}
	if len(workIDs) == 0 {
		return nil, nil
	}
	if anchor.MediaType != MediaTypeEpisode {
		aliases := make([]progressTarget, 0, len(workIDs))
		for _, id := range workIDs {
			aliases = append(aliases, progressTarget{MediaID: id, MediaType: anchor.MediaType})
		}
		sort.Slice(aliases, func(i, j int) bool { return aliases[i].MediaID < aliases[j].MediaID })
		return aliases, nil
	}
	args := []any{anchor.Season, anchor.Episode}
	for _, id := range workIDs {
		args = append(args, id)
	}
	rows, err := queryer.QueryContext(ctx, `
		SELECT series_id, COUNT(*) FROM episodes
		WHERE available=1 AND season_number=? AND episode_number=?
			AND series_id IN (`+placeholders(len(workIDs))+`) GROUP BY series_id`, args...)
	if err != nil {
		return nil, err
	}
	duplicates := make(map[string]bool)
	for rows.Next() {
		var seriesID string
		var count int
		if err := rows.Scan(&seriesID, &count); err != nil {
			_ = rows.Close()
			return nil, err
		}
		duplicates[seriesID] = count > 1
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return nil, err
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	if duplicates[anchor.ParentSeriesID] {
		current, err := contentIdentityByID(ctx, queryer, anchor.MediaID)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return nil, err
		}
		if err == nil && immutableIdentityEqual(current, anchor) {
			return []progressTarget{target}, nil
		}
		return nil, nil
	}
	rows, err = queryer.QueryContext(ctx, `SELECT `+contentIdentityColumns+`
		FROM content_identity_snapshots WHERE media_type='EPISODE' AND season_number=? AND episode_number=?
			AND parent_series_id IN (`+placeholders(len(workIDs))+`) ORDER BY media_id`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	aliases := make([]progressTarget, 0)
	for rows.Next() {
		identity, err := scanContentIdentity(rows)
		if err != nil {
			return nil, err
		}
		if catalogProviderVisible(ctx, identity.ProviderID) && (identity.MediaID == target.MediaID && immutableIdentityEqual(anchor, identity) || !duplicates[identity.ParentSeriesID] && sameExactWork(anchor, identity, universe)) {
			aliases = append(aliases, identityProgressTarget(identity))
		}
	}
	return aliases, rows.Err()
}

func progressTable(scope *AccountScope) (string, string, []any) {
	if scope == nil {
		return "playback_progress", "", nil
	}
	return "account_playback_progress", "subject_id=? AND profile_id=? AND ", []any{scope.Subject, scope.ProfileID}
}

func latestAliasPlaybackState(ctx context.Context, queryer sqlQueryer, scope *AccountScope, aliases []progressTarget, targetID string) (PlaybackState, error) {
	if len(aliases) == 0 {
		return PlaybackState{}, ErrProgressStateNotFound
	}
	states, err := queryAliasPlaybackStates(ctx, queryer, scope, aliases)
	if err != nil {
		return PlaybackState{}, err
	}
	anchor, err := contentIdentityByID(ctx, queryer, targetID)
	if err == nil {
		works, err := queryProgressWorkStates(ctx, queryer, scope, &anchor)
		if err != nil {
			return PlaybackState{}, err
		}
		for _, work := range works {
			// Episode sharing must still obey unknown/duplicate coordinate
			// guards. Derive current projections from the immutable source.
			workAliases, err := progressAliasesForIdentity(ctx, queryer, work.Identity)
			if err != nil {
				return PlaybackState{}, err
			}
			for _, alias := range workAliases {
				if alias.MediaID == targetID {
					states = append(states, work.State)
					break
				}
			}
		}
	} else if !errors.Is(err, sql.ErrNoRows) {
		return PlaybackState{}, err
	}
	sort.SliceStable(states, func(i, j int) bool { return newerPlaybackState(states[i], states[j]) })
	for _, state := range states {
		compatible, err := stateMatchesCurrentIdentity(ctx, queryer, scope, state, targetID)
		if err != nil {
			return PlaybackState{}, err
		}
		if compatible {
			return state, nil
		}
	}
	return PlaybackState{}, ErrProgressStateNotFound
}

func newerPlaybackState(left, right PlaybackState) bool {
	return left.PlayedAt.After(right.PlayedAt) || left.PlayedAt.Equal(right.PlayedAt) && left.EventID > right.EventID
}

func storedStateForScope(ctx context.Context, queryer sqlQueryer, scope *AccountScope, id string) (PlaybackState, error) {
	if scope == nil {
		return storedPlaybackStateByID(ctx, queryer, id)
	}
	return storedAccountPlaybackStateByID(ctx, queryer, *scope, id)
}

func sharedPlaybackStateByID(ctx context.Context, queryer sqlQueryer, scope *AccountScope, id string) (PlaybackState, error) {
	if progressIdentityReads(ctx) == nil {
		ctx = withProgressIdentityReads(ctx, scope)
		progressIdentityReads(ctx).continuation = newContinuationReadCache(scope)
	}
	identity, err := contentIdentityByID(ctx, queryer, id)
	if errors.Is(err, sql.ErrNoRows) {
		// No identity is expected for old orphaned tombstones. An inaccessible
		// provider identity must never be interpreted as such an orphan.
		var providerID int64
		if lookupErr := queryer.QueryRowContext(ctx, `SELECT provider_id FROM content_identity_snapshots WHERE media_id=?`, id).Scan(&providerID); lookupErr == nil && !catalogProviderVisible(ctx, providerID) {
			return PlaybackState{}, ErrProgressStateNotFound
		}
		return storedStateForScope(ctx, queryer, scope, id)
	}
	if err != nil {
		return PlaybackState{}, err
	}
	aliases, err := progressAliases(ctx, queryer, identityProgressTarget(identity))
	if err != nil {
		return PlaybackState{}, err
	}
	state, err := latestAliasPlaybackState(ctx, queryer, scope, aliases, id)
	if err != nil {
		return PlaybackState{}, err
	}
	if own, ownErr := storedStateForScope(ctx, queryer, scope, id); ownErr == nil && !newerPlaybackState(state, own) {
		compatible, err := stateMatchesCurrentIdentity(ctx, queryer, scope, own, id)
		if err != nil {
			return PlaybackState{}, err
		}
		if compatible {
			return own, nil
		}
	}
	state.MediaID, state.MediaType, state.ParentSeriesID = identity.MediaID, identity.MediaType, identity.ParentSeriesID
	return state, nil
}

type progressProjectionTx interface {
	sqlQueryer
	ExecContext(context.Context, string, ...any) (sql.Result, error)
}

// Up to 12 values and three conditional repair arguments per copy. Keep each
// statement under the SQLite fixture limit even when all rows need repair.
const playbackProjectionBatch = 60

// Acquire row locks in the same order, even when concurrent saves came from
// different offers. Each batch reads its identities once and discards its
// read cache before writing. Later batches never reuse a pre-write snapshot.
func fanoutPlaybackState(ctx context.Context, tx progressProjectionTx, scope *AccountScope, aliases []progressTarget, state PlaybackState) error {
	sort.Slice(aliases, func(i, j int) bool { return aliases[i].MediaID < aliases[j].MediaID })
	for start := 0; start < len(aliases); start += playbackProjectionBatch {
		batch := aliases[start:min(start+playbackProjectionBatch, len(aliases))]
		query, args, err := playbackProjection(ctx, tx, scope, batch, state)
		if err != nil {
			return err
		}
		if query != "" {
			if _, err := tx.ExecContext(ctx, query, args...); err != nil {
				return err
			}
		}
	}
	return nil
}

func playbackProjection(ctx context.Context, tx sqlQueryer, scope *AccountScope, aliases []progressTarget, state PlaybackState) (string, []any, error) {
	ctx = withProgressIdentityReads(ctx, scope)
	stored, err := queryAliasPlaybackStates(ctx, tx, scope, aliases)
	if err != nil {
		return "", nil, err
	}
	previous := make(map[string]PlaybackState, len(stored))
	for _, row := range stored {
		previous[row.MediaID] = row
	}
	if err := preloadProgressOrigins(ctx, tx, scope, append(stored, state)); err != nil {
		return "", nil, err
	}
	targets := make([]PlaybackState, len(aliases))
	for i, alias := range aliases {
		targets[i].MediaID = alias.MediaID
	}
	if err := preloadPlaybackIdentities(ctx, tx, targets); err != nil {
		return "", nil, err
	}
	if len(aliases) > 1 {
		anchors := make([]contentIdentity, 0, len(aliases))
		for _, identity := range progressIdentityReads(ctx).identities {
			if identity != nil {
				anchors = append(anchors, *identity)
			}
		}
		if err := preloadExactWorkCandidates(ctx, tx, anchors); err != nil {
			return "", nil, err
		}
	}

	table, _, _ := progressTable(scope)
	columns, prefix, conflict := "", "", "media_id"
	if scope != nil {
		columns, prefix, conflict = "subject_id, profile_id, ", "?, ?, ", "subject_id, profile_id, media_id"
	}
	var values, repairs []string
	var repairArgs []any
	args := make([]any, 0, 12*len(aliases))
	for _, alias := range aliases {
		compatible, err := stateMatchesCurrentIdentity(ctx, tx, scope, state, alias.MediaID)
		if err != nil {
			return "", nil, err
		}
		if !compatible {
			continue
		}
		// A later identity conflict may invalidate a previous projection. Repair
		// only that exact copy and observed winner, never a concurrent save.
		if own, ok := previous[alias.MediaID]; ok {
			valid, err := stateMatchesCurrentIdentity(ctx, tx, scope, own, alias.MediaID)
			if err != nil {
				return "", nil, err
			}
			if !valid {
				_, err := progressOrigin(ctx, tx, scope, own.EventID)
				if err != nil && !errors.Is(err, sql.ErrNoRows) {
					return "", nil, err
				}
				if err == nil {
					repairs = append(repairs, " OR ("+table+".media_id=? AND "+table+".event_id=? AND "+table+".played_at=?)")
					repairArgs = append(repairArgs, alias.MediaID, own.EventID, own.PlayedAt.UnixMilli())
				}
			}
		}
		values = append(values, "("+prefix+"?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)")
		if scope != nil {
			args = append(args, scope.Subject, scope.ProfileID)
		}
		args = append(args, alias.MediaID, alias.MediaType, alias.ParentSeriesID,
			state.PositionMS, state.DurationMS, boolInt(state.Completed), boolInt(state.Removed),
			state.PlayedAt.UnixMilli(), state.EventID, state.UpdatedAt.UnixMilli())
	}
	if len(values) == 0 {
		return "", nil, nil
	}
	query := `INSERT INTO ` + table + `(` + columns + `media_id, media_type, parent_series_id, position_ms,
		duration_ms, completed, removed, played_at, event_id, updated_at, revision)
		VALUES ` + strings.Join(values, ", ") + `
		ON CONFLICT(` + conflict + `) DO UPDATE SET
			media_type=excluded.media_type, parent_series_id=excluded.parent_series_id,
			position_ms=excluded.position_ms, duration_ms=excluded.duration_ms,
			completed=excluded.completed, removed=excluded.removed,
			played_at=excluded.played_at, event_id=excluded.event_id,
			updated_at=excluded.updated_at, revision=` + table + `.revision+1
		WHERE excluded.played_at>` + table + `.played_at OR
			(excluded.played_at=` + table + `.played_at AND excluded.event_id>` + table + `.event_id)` + strings.Join(repairs, "")
	return query, append(args, repairArgs...), nil
}

func (s *Store) applySharedPlaybackMutation(ctx context.Context, scope *AccountScope, target progressTarget, mutation playbackMutation) (PlaybackState, bool, error) {
	mutation.PlayedAt = mutation.PlayedAt.UTC().Truncate(time.Millisecond)
	mutation.ClientPlayedAt = mutation.PlayedAt
	if err := validatePlaybackMutation(mutation); err != nil {
		return PlaybackState{}, false, err
	}
	if err := s.ensureContentIdentities(ctx); err != nil {
		return PlaybackState{}, false, err
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return PlaybackState{}, false, err
	}
	defer tx.Rollback()
	receivedAt := time.Now().UTC().Truncate(time.Millisecond)
	if mutation.PlayedAt.After(receivedAt.Add(maximumFuturePlayedAtSkew)) {
		mutation.PlayedAt = receivedAt
	}
	table, columns, values, conflict := "playback_events", "", "", "event_id"
	args := make([]any, 0, 11)
	if scope != nil {
		table, columns, values, conflict = "account_playback_events", "subject_id, profile_id, ", "?, ?, ", "subject_id, profile_id, event_id"
		args = append(args, scope.Subject, scope.ProfileID)
	}
	args = append(args, mutation.EventID, target.MediaID, mutation.Operation, mutation.PositionMS,
		mutation.DurationMS, boolInt(mutation.Completed), mutation.PlayedAt.UnixMilli(), mutation.ClientPlayedAt.UnixMilli(), receivedAt.UnixMilli())
	result, err := tx.ExecContext(ctx, `INSERT INTO `+table+`(`+columns+`
		event_id, media_id, operation, position_ms, duration_ms, completed, played_at, client_played_at, received_at)
		VALUES(`+values+`?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(`+conflict+`) DO NOTHING`, args...)
	if err != nil {
		return PlaybackState{}, false, err
	}
	inserted, err := result.RowsAffected()
	if err != nil {
		return PlaybackState{}, false, err
	}
	// The same immutable work can be referenced by the requested copy, the
	// previous checkpoint and its source. Reuse only this pre-write read.
	readCtx := withProgressIdentityReads(ctx, scope)
	progressIdentityReads(readCtx).continuation = newContinuationReadCache(scope)
	aliases, err := progressAliases(readCtx, tx, target)
	if err != nil {
		return PlaybackState{}, false, err
	}
	previous, previousErr := latestAliasPlaybackState(readCtx, tx, scope, aliases, target.MediaID)
	if previousErr != nil && !errors.Is(previousErr, ErrProgressStateNotFound) {
		return PlaybackState{}, false, previousErr
	}
	if inserted > 0 {
		identity, identityErr := contentIdentityByID(readCtx, tx, target.MediaID)
		if identityErr == nil {
			if err := putProgressOrigin(ctx, tx, scope, mutation.EventID, identity); err != nil {
				return PlaybackState{}, false, err
			}
		} else if !errors.Is(identityErr, sql.ErrNoRows) {
			return PlaybackState{}, false, identityErr
		}
	}
	if inserted == 0 {
		var matches bool
		if scope == nil {
			matches, err = playbackEventMatches(ctx, tx, target.MediaID, mutation)
		} else {
			matches, err = accountPlaybackEventMatches(ctx, tx, *scope, target.MediaID, mutation)
		}
		if err != nil {
			return PlaybackState{}, false, err
		}
		if !matches {
			return PlaybackState{}, false, ErrProgressEventConflict
		}
		if previousErr != nil {
			return PlaybackState{}, false, previousErr
		}
		if err := fanoutPlaybackState(ctx, tx, scope, aliases, previous); err != nil {
			return PlaybackState{}, false, err
		}
	} else {
		state := PlaybackState{
			MediaID: target.MediaID, MediaType: target.MediaType, ParentSeriesID: target.ParentSeriesID,
			PositionMS: mutation.PositionMS, DurationMS: mutation.DurationMS, Completed: mutation.Completed,
			Removed:  mutation.Operation == progressOperationRemove,
			PlayedAt: mutation.PlayedAt, EventID: mutation.EventID, UpdatedAt: receivedAt,
		}
		if state.Removed && previousErr == nil {
			state.PositionMS, state.DurationMS, state.Completed = previous.PositionMS, previous.DurationMS, previous.Completed
		} else if !state.Removed {
			if state.DurationMS == 0 {
				state.DurationMS = target.DurationMS
			}
			if state.DurationMS > 0 && state.PositionMS > state.DurationMS {
				state.PositionMS = state.DurationMS
			}
			state.Completed, err = playbackFinished(ctx, tx, scope, state)
			if err != nil {
				return PlaybackState{}, false, err
			}
		}
		// Preserve a stale event under its own immutable work identity before
		// projecting the winner, so catalog correction cannot relabel history.
		if identity, err := progressOrigin(ctx, tx, scope, mutation.EventID); err == nil {
			if err := putProgressWorkState(ctx, tx, scope, identity, state); err != nil {
				return PlaybackState{}, false, err
			}
		} else if !errors.Is(err, sql.ErrNoRows) {
			return PlaybackState{}, false, err
		}
		if previousErr == nil && !newerPlaybackState(state, previous) {
			state = previous
		}
		if err := fanoutPlaybackState(ctx, tx, scope, aliases, state); err != nil {
			return PlaybackState{}, false, err
		}
	}
	state, err := sharedPlaybackStateByID(ctx, tx, scope, target.MediaID)
	if err != nil {
		return PlaybackState{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return PlaybackState{}, false, err
	}
	if scope == nil {
		s.maybePrunePlaybackEvents(receivedAt)
	} else {
		s.maybePruneAccountPlaybackEvents(receivedAt)
	}
	return state, inserted > 0 && (previousErr != nil || newerPlaybackState(state, previous)) && state.EventID == mutation.EventID, nil
}

// Reconciliation projects old source rows onto newly discovered offers before
// paginating progress or building a feed. It is idempotent and does not create
// client events, change LWW keys, or advance an already reconciled revision.
// A progress read waits this long for a shared-progress reconcile. A longer
// reconcile (a full one takes about a minute for a large account) keeps
// running detached and records its mark; reads serve the stored rows meanwhile
// instead of holding the request open.
var progressReconcileWait = 2 * time.Second

const (
	progressReconcileTimeout             = 10 * time.Minute
	progressReconcileBatchSize           = 64
	maximumIncrementalReconcileRevisions = 100000
	identityEpochChangeRetention         = 72 * time.Hour
)

type progressReconcileRun struct {
	done chan struct{}
	err  error
}

func (s *Store) reconcileSharedProgress(ctx context.Context, scope *AccountScope) error {
	return s.reconcileSharedProgressWithin(ctx, scope, progressReconcileWait)
}

// reconcileSharedProgressWithin waits up to wait for the reconcile; a longer run
// continues detached. A wait of zero or less waits for the run to finish, which
// only background work such as the home prewarm may do.
func (s *Store) reconcileSharedProgressWithin(ctx context.Context, scope *AccountScope, wait time.Duration) error {
	if err := s.ensureContentIdentities(ctx); err != nil {
		return err
	}
	key := "legacy"
	if scope != nil {
		key = accountProgressCursorScope(*scope)
	}
	revision, err := contentIdentityEpoch(ctx, s.db)
	if err != nil {
		return err
	}
	if reconciled, err := s.progressReconciledAt(ctx, key, revision); err != nil || reconciled {
		return err
	}
	run := s.startProgressReconcile(ctx, key, scope)
	if wait <= 0 {
		select {
		case <-run.done:
			return run.err
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	timer := time.NewTimer(wait)
	defer timer.Stop()
	select {
	case <-run.done:
		return run.err
	case <-timer.C:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// startProgressReconcile joins key's running reconcile or starts one. The run
// is detached from the request that started it, so a client giving up cannot
// roll back work the next read would otherwise repeat from the beginning.
func (s *Store) startProgressReconcile(ctx context.Context, key string, scope *AccountScope) *progressReconcileRun {
	s.contentIdentityMu.Lock()
	defer s.contentIdentityMu.Unlock()
	if run := s.progressReconcileRuns[key]; run != nil {
		return run
	}
	if s.progressReconcileRuns == nil {
		s.progressReconcileRuns = make(map[string]*progressReconcileRun)
	}
	run := &progressReconcileRun{done: make(chan struct{})}
	s.progressReconcileRuns[key] = run
	var runScope *AccountScope
	if scope != nil {
		copied := *scope
		runScope = &copied
	}
	// Keep the request's authorization values but not its per-request read
	// cache, which the request goroutine may keep using after the wait ends.
	detached := context.WithValue(context.WithoutCancel(ctx), progressIdentityReadCacheKey{}, (*progressIdentityReadCache)(nil))
	runCtx, cancel := context.WithTimeout(detached, progressReconcileTimeout)
	go func() {
		defer cancel()
		run.err = s.runProgressReconcile(runCtx, key, runScope)
		s.contentIdentityMu.Lock()
		delete(s.progressReconcileRuns, key)
		s.contentIdentityMu.Unlock()
		close(run.done)
	}()
	return run
}

func (s *Store) runProgressReconcile(ctx context.Context, key string, scope *AccountScope) error {
	// One reconcile runs at a time per store; a run for another account waits.
	release, err := s.acquireProgressReconcile(ctx)
	if err != nil {
		return err
	}
	defer release()
	// The epoch is read before anything it covers and is deliberately not
	// locked: holding its row for a minute-long reconcile made every episode
	// and movie detail refresh that advances it fail on lock_timeout. Changes
	// committed while this runs may or may not be seen; the mark records this
	// revision, so the next read re-checks them.
	revision, err := contentIdentityEpoch(ctx, s.db)
	if err != nil {
		return err
	}
	if reconciled, err := s.progressReconciledAt(ctx, key, revision); err != nil || reconciled {
		return err
	}
	if s.progressReconcileStartedForTest != nil {
		s.progressReconcileStartedForTest()
	}
	changes, incremental, err := s.identityChangesSinceMark(ctx, key, revision)
	if err != nil {
		return err
	}
	table, filter, args := progressTable(scope)
	query := `SELECT media_id, media_type, parent_series_id, position_ms, duration_ms,
		completed, removed, played_at, event_id, updated_at, revision FROM ` + table
	if filter != "" {
		query += " WHERE " + strings.TrimSuffix(filter, " AND ")
	}
	query += " ORDER BY media_id"
	states, err := queryPlaybackStates(ctx, s.db, query, args...)
	if err != nil {
		return err
	}
	works, err := queryProgressWorkStates(ctx, s.db, scope, nil)
	if err != nil {
		return err
	}
	if incremental {
		// Progress can only alias a work sharing a logged title key or
		// external ID, so everything else is already reconciled.
		works = slicesFilter(works, func(work progressWorkState) bool { return changes.matches(work.Identity) })
		identities, err := progressRowIdentities(ctx, s.db, table, filter, args)
		if err != nil {
			return err
		}
		states = slicesFilter(states, func(state PlaybackState) bool {
			identity, found := identities[state.MediaID]
			return found && changes.matches(identity)
		})
	}
	if s.progressReconcilePlanForTest != nil {
		s.progressReconcilePlanForTest(incremental, len(works), len(states))
	}
	// Short transactions keep row locks brief; each fanout is idempotent and
	// LWW-guarded, so a run interrupted between batches is simply repeated.
	batch := progressReconcileBatch{db: s.db}
	defer batch.rollback()
	visited := make(map[string]bool)
	for _, work := range works {
		tx, err := batch.next(ctx)
		if err != nil {
			return err
		}
		aliases, err := progressAliasesForIdentity(ctx, tx, work.Identity)
		if err != nil {
			return err
		}
		if len(aliases) == 0 || visited[aliases[0].MediaID] {
			continue
		}
		latest, err := latestAliasPlaybackState(ctx, tx, scope, aliases, aliases[0].MediaID)
		if errors.Is(err, ErrProgressStateNotFound) {
			continue
		}
		if err != nil {
			return err
		}
		if err := fanoutPlaybackState(ctx, tx, scope, aliases, latest); err != nil {
			return err
		}
		for _, alias := range aliases {
			visited[alias.MediaID] = true
		}
	}
	for _, source := range states {
		if visited[source.MediaID] {
			continue
		}
		tx, err := batch.next(ctx)
		if err != nil {
			return err
		}
		aliases, err := progressAliases(ctx, tx, progressTarget{MediaID: source.MediaID, MediaType: source.MediaType, ParentSeriesID: source.ParentSeriesID})
		if errors.Is(err, ErrProgressTargetNotFound) {
			continue
		}
		if err != nil {
			return err
		}
		latest, err := latestAliasPlaybackState(ctx, tx, scope, aliases, source.MediaID)
		if errors.Is(err, ErrProgressStateNotFound) {
			continue
		}
		if err != nil {
			return err
		}
		if err := fanoutPlaybackState(ctx, tx, scope, aliases, latest); err != nil {
			return err
		}
		for _, alias := range aliases {
			visited[alias.MediaID] = true
		}
	}
	if err := batch.commit(); err != nil {
		return err
	}
	if _, err := s.db.ExecContext(ctx, `
		INSERT INTO progress_reconcile_marks(scope_key, revision, reconciled_at) VALUES(?, ?, ?)
		ON CONFLICT(scope_key) DO UPDATE SET revision=excluded.revision, reconciled_at=excluded.reconciled_at
		WHERE excluded.revision>=progress_reconcile_marks.revision
	`, key, int64(revision), time.Now().UnixMilli()); err != nil {
		return err
	}
	currentRevision, err := contentIdentityEpoch(ctx, s.db)
	if err != nil {
		return err
	}
	s.contentIdentityMu.Lock()
	if revision == currentRevision {
		if s.progressReconciled == nil {
			s.progressReconciled = make(map[string]uint64)
		}
		s.progressReconciled[key] = revision
	}
	s.contentIdentityMu.Unlock()
	s.pruneIdentityEpochChanges(ctx)
	return nil
}

func slicesFilter[T any](values []T, keep func(T) bool) []T {
	kept := values[:0:0]
	for _, value := range values {
		if keep(value) {
			kept = append(kept, value)
		}
	}
	return kept
}

type progressReconcileBatch struct {
	db    *sql.DB
	tx    *sql.Tx
	items int
}

func (b *progressReconcileBatch) next(ctx context.Context) (*sql.Tx, error) {
	if b.tx != nil && b.items >= progressReconcileBatchSize {
		if err := b.commit(); err != nil {
			return nil, err
		}
	}
	if b.tx == nil {
		tx, err := b.db.BeginTx(ctx, nil)
		if err != nil {
			return nil, err
		}
		b.tx, b.items = tx, 0
	}
	b.items++
	return b.tx, nil
}

func (b *progressReconcileBatch) commit() error {
	if b.tx == nil {
		return nil
	}
	err := b.tx.Commit()
	b.tx = nil
	return err
}

func (b *progressReconcileBatch) rollback() {
	if b.tx != nil {
		_ = b.tx.Rollback()
		b.tx = nil
	}
}

// identityChangeKeys holds logged work keys: a work type with its title key,
// or with one external ID. These are exactly the keys exactWorkCandidates
// matches, so a work sharing none of them cannot gain or lose an alias.
type identityChangeKeys map[contentIdentity]bool

func (keys identityChangeKeys) add(work contentIdentity) {
	keys[contentIdentity{MediaType: work.MediaType, TitleKey: work.TitleKey}] = true
	for _, id := range []contentIdentity{
		{MediaType: work.MediaType, IMDbID: work.IMDbID},
		{MediaType: work.MediaType, TMDBID: work.TMDBID},
		{MediaType: work.MediaType, TVDBID: work.TVDBID},
	} {
		if id.IMDbID != "" || id.TMDBID != "" || id.TVDBID != "" {
			keys[id] = true
		}
	}
}

func (keys identityChangeKeys) matches(identity contentIdentity) bool {
	work := identity.asWork()
	if keys[contentIdentity{MediaType: work.MediaType, TitleKey: work.TitleKey}] {
		return true
	}
	return work.IMDbID != "" && keys[contentIdentity{MediaType: work.MediaType, IMDbID: work.IMDbID}] ||
		work.TMDBID != "" && keys[contentIdentity{MediaType: work.MediaType, TMDBID: work.TMDBID}] ||
		work.TVDBID != "" && keys[contentIdentity{MediaType: work.MediaType, TVDBID: work.TVDBID}]
}

// identityChangesSinceMark returns the work keys changed after key's last
// reconcile, or incremental=false when any revision in that range is unlogged
// (a migration, a title parser change, a change with too many keys to log, or
// pruned history) or no mark exists.
func (s *Store) identityChangesSinceMark(ctx context.Context, key string, revision uint64) (identityChangeKeys, bool, error) {
	from, err := s.progressMarkRevision(ctx, key)
	if err != nil || from == 0 || from >= revision || revision-from > maximumIncrementalReconcileRevisions {
		return nil, false, err
	}
	rows, err := s.db.QueryContext(ctx, `SELECT revision, media_type, title_key, imdb_id, tmdb_id, tvdb_id
		FROM content_identity_epoch_changes WHERE revision>? AND revision<=?`, int64(from), int64(revision))
	if err != nil {
		return nil, false, err
	}
	defer rows.Close()
	keys := make(identityChangeKeys)
	logged := make(map[int64]bool)
	for rows.Next() {
		var changed int64
		var work contentIdentity
		if err := rows.Scan(&changed, &work.MediaType, &work.TitleKey, &work.IMDbID, &work.TMDBID, &work.TVDBID); err != nil {
			return nil, false, err
		}
		logged[changed] = true
		keys.add(work)
	}
	if err := rows.Err(); err != nil {
		return nil, false, err
	}
	return keys, uint64(len(logged)) == revision-from, nil
}

// progressMarkRevision is the epoch key's progress was last reconciled at, or 0.
func (s *Store) progressMarkRevision(ctx context.Context, key string) (uint64, error) {
	s.contentIdentityMu.Lock()
	reconciled, found := s.progressReconciled[key]
	s.contentIdentityMu.Unlock()
	if found {
		return reconciled, nil
	}
	var marked int64
	err := s.db.QueryRowContext(ctx, `SELECT revision FROM progress_reconcile_marks WHERE scope_key=?`, key).Scan(&marked)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, nil
	}
	return uint64(marked), err
}

// progressRowIdentities reads the current identity of every progress row in
// one query.
func progressRowIdentities(ctx context.Context, queryer sqlQueryer, table, filter string, args []any) (map[string]contentIdentity, error) {
	query := `SELECT ` + contentIdentityColumns + ` FROM content_identity_snapshots
		WHERE media_id IN (SELECT media_id FROM ` + table
	if filter != "" {
		query += " WHERE " + strings.TrimSuffix(filter, " AND ")
	}
	rows, err := queryer.QueryContext(ctx, query+")", args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	identities := make(map[string]contentIdentity)
	for rows.Next() {
		identity, err := scanContentIdentity(rows)
		if err != nil {
			return nil, err
		}
		identities[identity.MediaID] = identity
	}
	return identities, rows.Err()
}

// pruneIdentityEpochChanges drops change history older than the retention at
// most hourly. A scope whose mark predates it reconciles in full once.
func (s *Store) pruneIdentityEpochChanges(ctx context.Context) {
	s.contentIdentityMu.Lock()
	due := time.Since(s.identityEpochChangesPrunedAt) >= time.Hour
	if due {
		s.identityEpochChangesPrunedAt = time.Now()
	}
	s.contentIdentityMu.Unlock()
	if due {
		_, _ = s.db.ExecContext(ctx, `DELETE FROM content_identity_epoch_changes WHERE created_at<?`,
			time.Now().Add(-identityEpochChangeRetention).UnixMilli())
	}
}

// progressReconciledAt reports whether key's progress was already reconciled
// at revision, by this process or (from its durable mark) by an earlier one.
func (s *Store) progressReconciledAt(ctx context.Context, key string, revision uint64) (bool, error) {
	s.contentIdentityMu.Lock()
	reconciled, found := s.progressReconciled[key]
	s.contentIdentityMu.Unlock()
	if found && reconciled == revision {
		return true, nil
	}
	var marked int64
	err := s.db.QueryRowContext(ctx, `SELECT revision FROM progress_reconcile_marks WHERE scope_key=?`, key).Scan(&marked)
	if errors.Is(err, sql.ErrNoRows) || err == nil && uint64(marked) != revision {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	s.contentIdentityMu.Lock()
	if s.progressReconciled == nil {
		s.progressReconciled = make(map[string]uint64)
	}
	s.progressReconciled[key] = revision
	s.contentIdentityMu.Unlock()
	return true, nil
}

// acquireProgressReconcile admits one shared-progress reconciliation per store
// at a time. Waiting honours the caller's context.
func (s *Store) acquireProgressReconcile(ctx context.Context) (func(), error) {
	s.contentIdentityMu.Lock()
	if s.progressReconcileGate == nil {
		s.progressReconcileGate = make(chan struct{}, 1)
	}
	gate := s.progressReconcileGate
	s.contentIdentityMu.Unlock()
	select {
	case gate <- struct{}{}:
		return func() { <-gate }, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}
