package main

import (
	"context"
	"database/sql"
	"log"
	"sort"
	"strings"
	"time"
)

// contentIdentityRetitle is one stored movie or series identity whose title key
// the current provider title parser derives differently.
type contentIdentityRetitle struct {
	before, after contentIdentity
}

type contentIdentityParserRefresh struct {
	works, episodes, origins, workStates int64
}

// refreshContentIdentitiesForParser re-derives the title keys of stored movie
// and series identities, and of their episodes, when the provider title parser
// changed since they were derived. It runs once per parser version, before the
// store serves.
//
// Catalog publication re-derives every identity too, but only after the next
// provider sync. Until then each response would carry a presentation canonical
// title from the new parser beside an exact-work proof with the old title key,
// and apps reject a response whose proof contradicts its root.
//
// Stored progress origins and per-work checkpoints were recorded with the old
// keys. Those of the same media (or, for episodes, the same series) that still
// carry the old key move to the new one, so a title key change cannot detach
// progress from the copy that was actually watched.
func (s *Store) refreshContentIdentitiesForParser(ctx context.Context) error {
	var version string
	if err := s.db.QueryRowContext(ctx, `SELECT parser_version FROM content_identity_epoch WHERE id=1`).Scan(&version); err != nil {
		return err
	}
	if version == providerTitleParserVersion {
		return nil
	}
	started := time.Now()
	var result contentIdentityParserRefresh
	alreadyDerived := false
	err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		// Serialize with publication and other starting replicas before reading.
		if _, err := tx.ExecContext(ctx, `UPDATE content_identity_epoch SET revision=revision WHERE id=1`); err != nil {
			return err
		}
		if err := tx.QueryRowContext(ctx, `SELECT parser_version FROM content_identity_epoch WHERE id=1`).Scan(&version); err != nil {
			return err
		}
		if version == providerTitleParserVersion {
			alreadyDerived = true // by another starting process
			return nil
		}
		var err error
		result, err = retitleContentIdentities(ctx, tx)
		if err != nil {
			return err
		}
		if result.works > 0 {
			// Unlogged: the next shared-progress reconcile is a full one.
			if err := bumpContentIdentityEpoch(ctx, tx); err != nil {
				return err
			}
		}
		_, err = tx.ExecContext(ctx, `UPDATE content_identity_epoch SET parser_version=? WHERE id=1`, providerTitleParserVersion)
		return err
	})
	if err != nil {
		return err
	}
	if result.works > 0 {
		s.markContentIdentityChange()
	}
	if alreadyDerived || result.works == 0 && version == "" {
		return nil // A new database's identities were derived with this parser.
	}
	log.Printf("content identities re-derived parser_version=%s previous=%q works=%d episodes=%d progress_origins=%d progress_work_states=%d duration_ms=%d",
		providerTitleParserVersion, version, result.works, result.episodes, result.origins, result.workStates,
		time.Since(started).Milliseconds())
	return nil
}

func retitleContentIdentities(ctx context.Context, tx *sql.Tx) (contentIdentityParserRefresh, error) {
	var result contentIdentityParserRefresh
	rows, err := tx.QueryContext(ctx, `SELECT m.type, m.name, i.media_id, i.provider_id, i.media_type,
			i.parent_series_id, i.title_key, i.release_year, i.imdb_id, i.tmdb_id, i.tvdb_id,
			i.season_number, i.episode_number
		FROM media m JOIN content_identity_snapshots i ON i.media_id=m.id AND i.media_type=m.type
		WHERE m.type IN ('MOVIE', 'SERIES') ORDER BY m.id`)
	if err != nil {
		return result, err
	}
	changes := make(map[string]contentIdentityRetitle)
	for rows.Next() {
		var media Media
		var stored contentIdentity
		if err := rows.Scan(&media.Type, &media.Name, &stored.MediaID, &stored.ProviderID, &stored.MediaType,
			&stored.ParentSeriesID, &stored.TitleKey, &stored.Year, &stored.IMDbID, &stored.TMDBID, &stored.TVDBID,
			&stored.Season, &stored.Episode); err != nil {
			_ = rows.Close()
			return result, err
		}
		// Only the title key comes from the parser here. Years and external IDs
		// stay as publication and VOD details last derived them.
		key := identityForMedia(media).TitleKey
		if key == stored.TitleKey || key == "" {
			continue
		}
		after := stored
		after.TitleKey = key
		changes[stored.MediaID] = contentIdentityRetitle{before: stored, after: after}
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return result, err
	}
	if err := rows.Close(); err != nil {
		return result, err
	}
	if len(changes) == 0 {
		return result, nil
	}
	ids := make([]string, 0, len(changes))
	for id := range changes {
		ids = append(ids, id)
	}
	sort.Strings(ids)
	retitled := make([]contentIdentity, 0, len(ids))
	for _, id := range ids {
		retitled = append(retitled, changes[id].after)
	}
	if result.works, err = putContentIdentitiesCountingChanges(ctx, tx, retitled); err != nil {
		return result, err
	}
	// Episodes carry their series' identity (publishContentIdentities). Batch
	// the series: one statement each would cost a round trip and a plan.
	series := make([]contentIdentityRetitle, 0, len(ids))
	for _, id := range ids {
		if change := changes[id]; change.before.MediaType == ContentSeries {
			series = append(series, change)
		}
	}
	const seriesBatch = 200
	for start := 0; start < len(series); start += seriesBatch {
		batch := series[start:min(start+seriesBatch, len(series))]
		newKeys, oldKeys := make([]string, 0, len(batch)), make([]string, 0, len(batch))
		var newArgs, oldArgs, idArgs []any
		for _, change := range batch {
			newKeys = append(newKeys, "WHEN ? THEN CAST(? AS TEXT)")
			oldKeys = append(oldKeys, "WHEN ? THEN CAST(? AS TEXT)")
			newArgs = append(newArgs, change.before.MediaID, change.after.TitleKey)
			oldArgs = append(oldArgs, change.before.MediaID, change.before.TitleKey)
			idArgs = append(idArgs, change.before.MediaID)
		}
		args := append(append(append([]any{}, newArgs...), idArgs...), oldArgs...)
		updated, err := tx.ExecContext(ctx, `UPDATE content_identity_snapshots
			SET title_key=CASE parent_series_id `+strings.Join(newKeys, " ")+` END
			WHERE media_type='EPISODE' AND parent_series_id IN (`+placeholders(len(batch))+`)
				AND title_key=CASE parent_series_id `+strings.Join(oldKeys, " ")+` END`, args...)
		if err != nil {
			return result, err
		}
		count, err := updated.RowsAffected()
		if err != nil {
			return result, err
		}
		result.episodes += count
	}
	if result.origins, err = retitleProgressOrigins(ctx, tx, changes); err != nil {
		return result, err
	}
	result.workStates, err = retitleProgressWorkStates(ctx, tx, changes)
	return result, err
}

// retitledWorkFor returns the change that applies to a stored progress
// identity: its own movie or series, or an episode's series, still under the
// key that work had before.
func retitledWorkFor(changes map[string]contentIdentityRetitle, identity contentIdentity) (contentIdentityRetitle, bool) {
	workID := identity.MediaID
	if identity.MediaType == MediaTypeEpisode {
		workID = identity.ParentSeriesID
	}
	change, found := changes[workID]
	if !found || identity.TitleKey != change.before.TitleKey ||
		identity.ProviderID != change.before.ProviderID || identity.asWork().MediaType != change.before.MediaType {
		return contentIdentityRetitle{}, false
	}
	return change, true
}

func retitleProgressOrigins(ctx context.Context, tx *sql.Tx, changes map[string]contentIdentityRetitle) (int64, error) {
	rows, err := tx.QueryContext(ctx, `SELECT subject_id, profile_id, event_id, `+contentIdentityColumns+`
		FROM content_progress_origins WHERE media_type IN ('MOVIE', 'SERIES', 'EPISODE')
		ORDER BY subject_id, profile_id, event_id`)
	if err != nil {
		return 0, err
	}
	type originKey struct{ subject, profile, event, titleKey string }
	var updates []originKey
	for rows.Next() {
		var key originKey
		var identity contentIdentity
		if err := rows.Scan(&key.subject, &key.profile, &key.event, &identity.MediaID, &identity.ProviderID,
			&identity.MediaType, &identity.ParentSeriesID, &identity.TitleKey, &identity.Year, &identity.IMDbID,
			&identity.TMDBID, &identity.TVDBID, &identity.Season, &identity.Episode); err != nil {
			_ = rows.Close()
			return 0, err
		}
		if change, found := retitledWorkFor(changes, identity); found {
			key.titleKey = change.after.TitleKey
			updates = append(updates, key)
		}
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return 0, err
	}
	if err := rows.Close(); err != nil {
		return 0, err
	}
	for _, update := range updates {
		if _, err := tx.ExecContext(ctx, `UPDATE content_progress_origins SET title_key=?
			WHERE subject_id=? AND profile_id=? AND event_id=?`,
			update.titleKey, update.subject, update.profile, update.event); err != nil {
			return 0, err
		}
	}
	return int64(len(updates)), nil
}

// retitleProgressWorkStates moves per-work checkpoints to the new title key.
// The key is part of identity_key, so each row is replaced; two checkpoints
// that now name the same identity keep the later play.
func retitleProgressWorkStates(ctx context.Context, tx *sql.Tx, changes map[string]contentIdentityRetitle) (int64, error) {
	rows, err := tx.QueryContext(ctx, `SELECT subject_id, profile_id, identity_key, `+progressWorkColumns+`
		FROM content_progress_work_states WHERE media_type IN ('MOVIE', 'SERIES', 'EPISODE')
		ORDER BY subject_id, profile_id, identity_key`)
	if err != nil {
		return 0, err
	}
	type stateKey struct{ subject, profile, identity string }
	var removed []stateKey
	var moved []scopedProgressWorkState
	for rows.Next() {
		var key stateKey
		var work progressWorkState
		var completed, removedFlag int
		var playedAt, updatedAt int64
		identity, state := &work.Identity, &work.State
		if err := rows.Scan(&key.subject, &key.profile, &key.identity,
			&identity.MediaID, &identity.ProviderID, &identity.MediaType, &identity.ParentSeriesID,
			&identity.TitleKey, &identity.Year, &identity.IMDbID, &identity.TMDBID, &identity.TVDBID,
			&identity.Season, &identity.Episode, &state.PositionMS, &state.DurationMS, &completed, &removedFlag,
			&playedAt, &state.EventID, &updatedAt, &state.Revision); err != nil {
			_ = rows.Close()
			return 0, err
		}
		change, found := retitledWorkFor(changes, *identity)
		if !found {
			continue
		}
		state.MediaID, state.MediaType, state.ParentSeriesID = identity.MediaID, identity.MediaType, identity.ParentSeriesID
		state.Completed, state.Removed = intBool(completed), intBool(removedFlag)
		state.PlayedAt, state.UpdatedAt = time.UnixMilli(playedAt).UTC(), time.UnixMilli(updatedAt).UTC()
		identity.TitleKey = change.after.TitleKey
		removed = append(removed, key)
		moved = append(moved, scopedProgressWorkState{Subject: key.subject, Profile: key.profile, Work: work})
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return 0, err
	}
	if err := rows.Close(); err != nil {
		return 0, err
	}
	for _, key := range removed {
		if _, err := tx.ExecContext(ctx, `DELETE FROM content_progress_work_states
			WHERE subject_id=? AND profile_id=? AND identity_key=?`, key.subject, key.profile, key.identity); err != nil {
			return 0, err
		}
	}
	if err := putProgressWorkStates(ctx, tx, moved); err != nil {
		return 0, err
	}
	return int64(len(moved)), nil
}
