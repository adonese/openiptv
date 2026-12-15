package main

import (
	"context"
	"database/sql"
	"errors"
)

// The identity behind an event is immutable. Catalog rows may be enriched with
// new external IDs or even reused for another show; old alias projections must
// not start referring to that new identity just because their media ID survived.
func putProgressOrigin(ctx context.Context, tx *sql.Tx, scope *AccountScope, eventID string, identity contentIdentity) error {
	subject, profile := "", ""
	if scope != nil {
		subject, profile = scope.Subject, scope.ProfileID
	}
	_, err := tx.ExecContext(ctx, `
		INSERT INTO content_progress_origins(subject_id, profile_id, event_id, `+contentIdentityColumns+`)
		VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(subject_id, profile_id, event_id) DO NOTHING
	`, subject, profile, eventID, identity.MediaID, identity.ProviderID, identity.MediaType,
		identity.ParentSeriesID, identity.TitleKey, identity.Year, identity.IMDbID, identity.TMDBID,
		identity.TVDBID, identity.Season, identity.Episode)
	return err
}

func progressOrigin(ctx context.Context, queryer sqlQueryer, scope *AccountScope, eventID string) (contentIdentity, error) {
	subject, profile := "", ""
	if scope != nil {
		subject, profile = scope.Subject, scope.ProfileID
	}
	cache := progressIdentityReads(ctx)
	if cache != nil && cache.subject == subject && cache.profile == profile {
		if origin, found := cache.origins[eventID]; found {
			if origin == nil {
				return contentIdentity{}, sql.ErrNoRows
			}
			return *origin, nil
		}
	}
	identity, err := scanContentIdentity(queryer.QueryRowContext(ctx, `SELECT `+contentIdentityColumns+`
		FROM content_progress_origins WHERE subject_id=? AND profile_id=? AND event_id=?`, subject, profile, eventID))
	if cache != nil && cache.subject == subject && cache.profile == profile {
		if err == nil {
			cache.origins[eventID] = &identity
		} else if errors.Is(err, sql.ErrNoRows) {
			cache.origins[eventID] = nil
		}
	}
	return identity, err
}

func backfillProgressOrigins(ctx context.Context, tx *sql.Tx) error {
	for _, account := range []bool{false, true} {
		table, eventTable, scopeColumns, joinScope := "playback_progress", "playback_events", "'', ''", ""
		if account {
			table, eventTable, scopeColumns, joinScope = "account_playback_progress", "account_playback_events", "p.subject_id, p.profile_id", " AND e.subject_id=p.subject_id AND e.profile_id=p.profile_id"
		}
		_, err := tx.ExecContext(ctx, `
			INSERT INTO content_progress_origins(subject_id, profile_id, event_id, `+contentIdentityColumns+`)
			SELECT `+scopeColumns+`, p.event_id, i.media_id, i.provider_id, i.media_type, i.parent_series_id,
				i.title_key, i.release_year, i.imdb_id, i.tmdb_id, i.tvdb_id, i.season_number, i.episode_number
			FROM `+table+` p LEFT JOIN `+eventTable+` e ON e.event_id=p.event_id`+joinScope+`
			JOIN content_identity_snapshots i ON i.media_id=COALESCE(e.media_id, p.media_id)
			WHERE 1=1 ON CONFLICT(subject_id, profile_id, event_id) DO NOTHING
		`)
		if err != nil {
			return err
		}
	}
	return nil
}

func stateMatchesCurrentIdentity(ctx context.Context, queryer sqlQueryer, scope *AccountScope, state PlaybackState, targetID string) (bool, error) {
	target, targetErr := readContentIdentity(ctx, queryer, targetID)
	if targetErr == nil && !catalogProviderVisible(ctx, target.ProviderID) {
		return false, nil
	}
	if targetErr != nil && !errors.Is(targetErr, sql.ErrNoRows) {
		return false, targetErr
	}
	origin, err := progressOrigin(ctx, queryer, scope, state.EventID)
	if errors.Is(err, sql.ErrNoRows) {
		return true, nil // Unresolvable legacy orphaned history has no aliases.
	}
	if err != nil {
		return false, err
	}
	if !catalogProviderVisible(ctx, origin.ProviderID) {
		return false, nil
	}
	if errors.Is(targetErr, sql.ErrNoRows) {
		return origin.MediaID == targetID && catalogProviderVisible(ctx, origin.ProviderID), nil
	}
	if origin.MediaType != target.MediaType || comparableIdentityConflict(origin, target) ||
		origin.MediaType == MediaTypeEpisode && (origin.Season != target.Season || origin.Episode != target.Episode) {
		return false, nil
	}
	// Retain actual source history when an unresolved title later becomes
	// ambiguous, while preventing its former projections from crossing groups.
	if origin.MediaID == targetID && origin.TitleKey == target.TitleKey && origin.Year == target.Year &&
		origin.IMDbID == target.IMDbID && origin.TMDBID == target.TMDBID && origin.TVDBID == target.TVDBID {
		return true, nil
	}
	candidates, err := exactWorkCandidates(ctx, queryer, target)
	if err != nil {
		return false, err
	}
	candidates = append(append([]contentIdentity(nil), candidates...), origin.asWork(), target.asWork())
	return sameExactWork(origin, target, candidates), nil
}

func (s *Store) pruneProgressOrigins(ctx context.Context, account bool) error {
	where := `o.subject_id='' AND o.profile_id='' AND
		NOT EXISTS(SELECT 1 FROM playback_events e WHERE e.event_id=o.event_id) AND
		NOT EXISTS(SELECT 1 FROM playback_progress p WHERE p.event_id=o.event_id)`
	if account {
		where = `o.subject_id<>'' AND
			NOT EXISTS(SELECT 1 FROM account_playback_events e WHERE e.subject_id=o.subject_id AND e.profile_id=o.profile_id AND e.event_id=o.event_id) AND
			NOT EXISTS(SELECT 1 FROM account_playback_progress p WHERE p.subject_id=o.subject_id AND p.profile_id=o.profile_id AND p.event_id=o.event_id)`
	}
	where += ` AND NOT EXISTS(SELECT 1 FROM content_progress_work_states w
		WHERE w.subject_id=o.subject_id AND w.profile_id=o.profile_id AND w.event_id=o.event_id)`
	_, err := s.db.ExecContext(ctx, `DELETE FROM content_progress_origins
		WHERE (subject_id, profile_id, event_id) IN (
			SELECT o.subject_id, o.profile_id, o.event_id FROM content_progress_origins o
			WHERE `+where+` ORDER BY o.subject_id, o.profile_id, o.event_id LIMIT 10000
		)`)
	return err
}
