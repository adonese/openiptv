package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"sort"
	"strings"
	"time"
)

// A provider can reuse a media or episode ID. Keep one LWW checkpoint per
// immutable work identity rather than making that mutable ID the only copy of
// watch history. This contains neither stream URLs nor provider credentials.
type progressWorkState struct {
	Identity contentIdentity
	State    PlaybackState
}

type scopedProgressWorkState struct {
	Subject, Profile string
	Work             progressWorkState
}

const progressWorkColumns = contentIdentityColumns + `, position_ms, duration_ms,
	completed, removed, played_at, event_id, updated_at, revision`

func progressIdentityKey(identity contentIdentity) string {
	payload, _ := json.Marshal([]any{identity.ProviderID, identity.MediaType, identity.TitleKey,
		identity.Year, identity.IMDbID, identity.TMDBID, identity.TVDBID, identity.Season, identity.Episode})
	hash := sha256.Sum256(payload)
	return hex.EncodeToString(hash[:])
}

func progressScopeKeys(scope *AccountScope) (string, string) {
	if scope == nil {
		return "", ""
	}
	return scope.Subject, scope.ProfileID
}

func putProgressWorkState(ctx context.Context, tx *sql.Tx, scope *AccountScope, identity contentIdentity, state PlaybackState) error {
	subject, profile := progressScopeKeys(scope)
	return putProgressWorkStates(ctx, tx, []scopedProgressWorkState{{Subject: subject, Profile: profile, Work: progressWorkState{Identity: identity, State: state}}})
}

func putProgressWorkStates(ctx context.Context, tx *sql.Tx, works []scopedProgressWorkState) error {
	indexed := make(map[string]scopedProgressWorkState, len(works))
	for _, work := range works {
		key := work.Subject + "\x00" + work.Profile + "\x00" + progressIdentityKey(work.Work.Identity)
		previous, exists := indexed[key]
		if !exists || newerPlaybackState(work.Work.State, previous.Work.State) {
			indexed[key] = work
		}
	}
	keys := make([]string, 0, len(indexed))
	for key := range indexed {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	const batchSize = 250
	for start := 0; start < len(keys); start += batchSize {
		end := min(start+batchSize, len(keys))
		values := make([]string, 0, end-start)
		args := make([]any, 0, (end-start)*22)
		for _, key := range keys[start:end] {
			work := indexed[key]
			identity, state := work.Work.Identity, work.Work.State
			values = append(values, "("+placeholders(22)+")")
			args = append(args, work.Subject, work.Profile, progressIdentityKey(identity), identity.MediaID, identity.ProviderID, identity.MediaType,
				identity.ParentSeriesID, identity.TitleKey, identity.Year, identity.IMDbID, identity.TMDBID, identity.TVDBID,
				identity.Season, identity.Episode, state.PositionMS, state.DurationMS, boolInt(state.Completed), boolInt(state.Removed),
				state.PlayedAt.UnixMilli(), state.EventID, state.UpdatedAt.UnixMilli(), max(int64(1), state.Revision))
		}
		_, err := tx.ExecContext(ctx, `
		INSERT INTO content_progress_work_states(subject_id, profile_id, identity_key, `+progressWorkColumns+`)
		VALUES `+strings.Join(values, ",")+`
		ON CONFLICT(subject_id, profile_id, identity_key) DO UPDATE SET
			media_id=excluded.media_id, parent_series_id=excluded.parent_series_id,
			position_ms=excluded.position_ms, duration_ms=excluded.duration_ms,
			completed=excluded.completed, removed=excluded.removed,
			played_at=excluded.played_at, event_id=excluded.event_id,
			updated_at=excluded.updated_at, revision=content_progress_work_states.revision+1
		WHERE excluded.played_at>content_progress_work_states.played_at OR
			(excluded.played_at=content_progress_work_states.played_at AND excluded.event_id>content_progress_work_states.event_id)
	`, args...)
		if err != nil {
			return err
		}
	}
	return nil
}

func scanProgressWorkState(row rowScanner) (progressWorkState, error) {
	var work progressWorkState
	identity, state := &work.Identity, &work.State
	var completed, removed int
	var playedAt, updatedAt int64
	err := row.Scan(&identity.MediaID, &identity.ProviderID, &identity.MediaType, &identity.ParentSeriesID,
		&identity.TitleKey, &identity.Year, &identity.IMDbID, &identity.TMDBID, &identity.TVDBID,
		&identity.Season, &identity.Episode, &state.PositionMS, &state.DurationMS, &completed, &removed,
		&playedAt, &state.EventID, &updatedAt, &state.Revision)
	state.MediaID, state.MediaType, state.ParentSeriesID = identity.MediaID, identity.MediaType, identity.ParentSeriesID
	state.Completed, state.Removed = intBool(completed), intBool(removed)
	state.PlayedAt, state.UpdatedAt = time.UnixMilli(playedAt).UTC(), time.UnixMilli(updatedAt).UTC()
	return work, err
}

func queryProgressWorkStates(ctx context.Context, queryer sqlQueryer, scope *AccountScope, anchor *contentIdentity) ([]progressWorkState, error) {
	cache := scopedContinuationReads(ctx, scope)
	key := progressWorkReadKeyFor(anchor)
	if cache != nil {
		if states, found := cache.works[key]; found {
			return append([]progressWorkState(nil), states...), nil
		}
	}
	states, err := readProgressWorkStates(ctx, queryer, scope, anchor)
	if err == nil && cache != nil {
		cache.works[key] = append([]progressWorkState(nil), states...)
	}
	return states, err
}

func readProgressWorkStates(ctx context.Context, queryer sqlQueryer, scope *AccountScope, anchor *contentIdentity) ([]progressWorkState, error) {
	subject, profile := progressScopeKeys(scope)
	args := []any{subject, profile}
	filter := ""
	if anchor != nil {
		args = append(args, anchor.MediaType, anchor.TitleKey)
		clauses := []string{"title_key=?"}
		for _, external := range []struct{ column, value string }{
			{"imdb_id", anchor.IMDbID}, {"tmdb_id", anchor.TMDBID}, {"tvdb_id", anchor.TVDBID},
		} {
			if external.value != "" {
				clauses = append(clauses, external.column+"=?")
				args = append(args, external.value)
			}
		}
		filter = " AND media_type=? AND (" + strings.Join(clauses, " OR ") + ")"
		if anchor.MediaType == MediaTypeEpisode {
			filter += " AND season_number=? AND episode_number=?"
			args = append(args, anchor.Season, anchor.Episode)
		}
	}
	rows, err := queryer.QueryContext(ctx, `SELECT `+progressWorkColumns+`
		FROM content_progress_work_states WHERE subject_id=? AND profile_id=?`+filter+`
		ORDER BY played_at DESC, event_id DESC, identity_key`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var states []progressWorkState
	for rows.Next() {
		work, err := scanProgressWorkState(rows)
		if err != nil {
			return nil, err
		}
		if catalogProviderVisible(ctx, work.Identity.ProviderID) {
			states = append(states, work)
		}
	}
	return states, rows.Err()
}

func backfillProgressWorkStates(ctx context.Context, tx *sql.Tx) error {
	for _, account := range []bool{false, true} {
		table, scopeSelect, scopeJoin := "playback_progress", "'', ''", "o.subject_id='' AND o.profile_id=''"
		if account {
			table, scopeSelect, scopeJoin = "account_playback_progress", "p.subject_id, p.profile_id", "o.subject_id=p.subject_id AND o.profile_id=p.profile_id"
		}
		// Aliases have identical events; the immutable origin determines the
		// checkpoint key and source, independent of which projected row is read.
		rows, err := tx.QueryContext(ctx, `SELECT `+scopeSelect+`,
			o.media_id, o.provider_id, o.media_type, o.parent_series_id, o.title_key,
			o.release_year, o.imdb_id, o.tmdb_id, o.tvdb_id, o.season_number, o.episode_number,
			p.position_ms, p.duration_ms, p.completed, p.removed, p.played_at, p.event_id, p.updated_at, p.revision
			FROM `+table+` p JOIN content_progress_origins o ON `+scopeJoin+` AND o.event_id=p.event_id
			ORDER BY p.media_id`)
		if err != nil {
			return err
		}
		var works []scopedProgressWorkState
		for rows.Next() {
			var item scopedProgressWorkState
			i, p := &item.Work.Identity, &item.Work.State
			var completed, removed int
			var playedAt, updatedAt int64
			if err := rows.Scan(&item.Subject, &item.Profile,
				&i.MediaID, &i.ProviderID, &i.MediaType, &i.ParentSeriesID, &i.TitleKey, &i.Year,
				&i.IMDbID, &i.TMDBID, &i.TVDBID, &i.Season, &i.Episode,
				&p.PositionMS, &p.DurationMS, &completed, &removed, &playedAt, &p.EventID, &updatedAt, &p.Revision); err != nil {
				_ = rows.Close()
				return err
			}
			p.Completed, p.Removed = intBool(completed), intBool(removed)
			p.PlayedAt, p.UpdatedAt = time.UnixMilli(playedAt).UTC(), time.UnixMilli(updatedAt).UTC()
			works = append(works, item)
		}
		if err := rows.Err(); err != nil {
			_ = rows.Close()
			return err
		}
		if err := rows.Close(); err != nil {
			return err
		}
		if err := putProgressWorkStates(ctx, tx, works); err != nil {
			return err
		}
	}
	return nil
}

func contentIdentityEpoch(ctx context.Context, queryer sqlQueryer) (uint64, error) {
	var revision uint64
	err := queryer.QueryRowContext(ctx, `SELECT revision FROM content_identity_epoch WHERE id=1`).Scan(&revision)
	return revision, err
}

// storedContentIdentities reads id's identity snapshot, bypassing read caches.
// It returns no identity when none is stored.
func storedContentIdentities(ctx context.Context, queryer sqlQueryer, id string) ([]contentIdentity, error) {
	identity, err := scanContentIdentity(queryer.QueryRowContext(ctx,
		`SELECT `+contentIdentityColumns+` FROM content_identity_snapshots WHERE media_id=?`, id))
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return []contentIdentity{identity}, nil
}

// bumpContentIdentityEpoch advances the epoch without describing the change, so
// every scope's next shared-progress reconcile is a full one.
func bumpContentIdentityEpoch(ctx context.Context, tx *sql.Tx) error {
	_, err := tx.ExecContext(ctx, `UPDATE content_identity_epoch SET revision=revision+1 WHERE id=1`)
	return err
}

// maximumLoggedEpochKeys bounds the work keys one epoch advance logs. A change
// with more (a provider retitling much of its catalog) advances unlogged: one
// full reconcile is then cheaper than logging and matching every key.
const maximumLoggedEpochKeys = 10000

// bumpContentIdentityEpochFor advances the epoch and logs the work keys of the
// changed identities (before and after a change, when both exist), and of the
// stored works sharing an external ID with them. Progress can only alias a
// work that shares one of these keys, so a reconcile whose range is fully
// logged re-checks just that progress instead of every playback row.
//
// The matcher also weighs works it reaches through a candidate's other IDs
// (expandExactWorkCandidateNamespaces): a changed copy sharing no key with a
// watched work can still decide whether two of its copies match, through a
// copy that shares its TMDB or TVDB id. Logging the works sharing a changed
// ID covers those copies, so the watched work shares a logged key too.
func bumpContentIdentityEpochFor(ctx context.Context, tx *sql.Tx, changed []contentIdentity) error {
	keys := make([]contentIdentity, 0, len(changed))
	seen := make(map[contentIdentity]bool, len(changed))
	for _, identity := range changed {
		work := identity.asWork()
		key := contentIdentity{MediaType: work.MediaType, TitleKey: work.TitleKey,
			IMDbID: work.IMDbID, TMDBID: work.TMDBID, TVDBID: work.TVDBID}
		if key.MediaType != ContentMovie && key.MediaType != ContentSeries {
			// An unlogged revision makes the next reconcile a full one.
			return bumpContentIdentityEpoch(ctx, tx)
		}
		if !seen[key] {
			seen[key] = true
			keys = append(keys, key)
		}
	}
	if len(keys) == 0 || len(keys) > maximumLoggedEpochKeys {
		return bumpContentIdentityEpoch(ctx, tx)
	}
	sharing, err := workKeysSharingExternalIDs(ctx, tx, keys)
	if err != nil {
		return err
	}
	for _, key := range sharing {
		if !seen[key] {
			seen[key] = true
			keys = append(keys, key)
		}
	}
	if len(keys) > maximumLoggedEpochKeys {
		return bumpContentIdentityEpoch(ctx, tx)
	}
	var revision int64
	if err := tx.QueryRowContext(ctx,
		`UPDATE content_identity_epoch SET revision=revision+1 WHERE id=1 RETURNING revision`).Scan(&revision); err != nil {
		return err
	}
	now := time.Now().UnixMilli()
	// A publish can log hundreds of keys; write them in bounded batches.
	const batchSize = 250
	for start := 0; start < len(keys); start += batchSize {
		batch := keys[start:min(start+batchSize, len(keys))]
		values := make([]string, 0, len(batch))
		args := make([]any, 0, len(batch)*7)
		for _, key := range batch {
			values = append(values, "("+placeholders(7)+")")
			args = append(args, revision, key.MediaType, key.TitleKey, key.IMDbID, key.TMDBID, key.TVDBID, now)
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO content_identity_epoch_changes(
			revision, media_type, title_key, imdb_id, tmdb_id, tvdb_id, created_at) VALUES `+strings.Join(values, ","),
			args...); err != nil {
			return err
		}
	}
	return nil
}

// workKeysSharingExternalIDs returns the work keys of the stored movies and
// series that share an IMDb, TMDB or TVDB id with one of keys.
func workKeysSharingExternalIDs(ctx context.Context, tx *sql.Tx, keys []contentIdentity) ([]contentIdentity, error) {
	type lookup struct{ mediaType, column, value string }
	seen := make(map[lookup]bool)
	var lookups []lookup
	for _, key := range keys {
		for _, id := range []struct{ column, value string }{
			{"imdb_id", key.IMDbID}, {"tmdb_id", key.TMDBID}, {"tvdb_id", key.TVDBID},
		} {
			wanted := lookup{key.MediaType, id.column, id.value}
			if id.value != "" && !seen[wanted] {
				seen[wanted] = true
				lookups = append(lookups, wanted)
			}
		}
	}
	var sharing []contentIdentity
	const batchSize = 250
	for start := 0; start < len(lookups); start += batchSize {
		batch := lookups[start:min(start+batchSize, len(lookups))]
		clauses := make([]string, 0, len(batch))
		args := make([]any, 0, 2*len(batch))
		for _, wanted := range batch {
			clauses = append(clauses, "(media_type=? AND "+wanted.column+"=?)")
			args = append(args, wanted.mediaType, wanted.value)
		}
		rows, err := tx.QueryContext(ctx, `SELECT DISTINCT media_type, title_key, imdb_id, tmdb_id, tvdb_id
			FROM content_identity_snapshots WHERE `+strings.Join(clauses, " OR "), args...)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var key contentIdentity
			if err := rows.Scan(&key.MediaType, &key.TitleKey, &key.IMDbID, &key.TMDBID, &key.TVDBID); err != nil {
				_ = rows.Close()
				return nil, err
			}
			sharing = append(sharing, key)
		}
		if err := rows.Err(); err != nil {
			_ = rows.Close()
			return nil, err
		}
		if err := rows.Close(); err != nil {
			return nil, err
		}
	}
	return sharing, nil
}

func copyDefaultOwnerWorkHistory(ctx context.Context, tx *sql.Tx, journal defaultOwnerJournal) error {
	// Prefer the captured legacy origin over today's mutable catalog identity.
	// The existing reviewed event backup bounds exactly which history is adopted.
	if _, err := tx.ExecContext(ctx, `INSERT INTO content_progress_origins(subject_id, profile_id, event_id, `+contentIdentityColumns+`)
		SELECT ?, ?, o.event_id, o.media_id, o.provider_id, o.media_type, o.parent_series_id,
			o.title_key, o.release_year, o.imdb_id, o.tmdb_id, o.tvdb_id, o.season_number, o.episode_number
		FROM content_progress_origins o JOIN default_owner_event_backup e ON e.event_id=o.event_id
		WHERE o.subject_id='' AND o.profile_id='' AND e.migration_id=?
		ON CONFLICT(subject_id, profile_id, event_id) DO NOTHING`, journal.OwnerSubject, defaultProfileID, journal.MigrationID); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO content_progress_work_states(subject_id, profile_id, identity_key, `+progressWorkColumns+`)
		SELECT ?, ?, w.identity_key, w.media_id, w.provider_id, w.media_type, w.parent_series_id,
			w.title_key, w.release_year, w.imdb_id, w.tmdb_id, w.tvdb_id, w.season_number, w.episode_number,
			w.position_ms, w.duration_ms, w.completed, w.removed, w.played_at, w.event_id, w.updated_at, w.revision
		FROM content_progress_work_states w JOIN default_owner_event_backup e ON e.event_id=w.event_id
		WHERE w.subject_id='' AND w.profile_id='' AND e.migration_id=?
		ON CONFLICT(subject_id, profile_id, identity_key) DO NOTHING`, journal.OwnerSubject, defaultProfileID, journal.MigrationID); err != nil {
		return err
	}
	if err := backfillProgressOrigins(ctx, tx); err != nil {
		return err
	}
	if err := backfillProgressWorkStates(ctx, tx); err != nil {
		return err
	}
	return bumpContentIdentityEpoch(ctx, tx)
}
