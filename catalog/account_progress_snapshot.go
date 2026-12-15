package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"fmt"
)

type progressSnapshotRequest struct {
	known, revision string
	unchanged       bool
}

// Catalog publication versions the roots, categories and their visibility. The
// identity epoch also changes when an episode or offering changes its cohort.
// Check episode source availability separately: an episode cache may cease
// to describe the current series even without a new identity.
//
// xmin is read from each scoped PostgreSQL tuple in this transaction. An
// update replaces its tuple; deletion removes a key from the ordered digest.
// This avoids new writes or triggers on the playback checkpoint path.
func accountProgressSnapshotRevision(ctx context.Context, tx *sql.Tx, scope AccountScope) (string, error) {
	var digest string
	err := tx.QueryRowContext(ctx, `
		WITH progress AS MATERIALIZED (
			SELECT media_id, event_id, xmin::text AS version FROM account_playback_progress
			WHERE subject_id=? AND profile_id=?
		), events AS (SELECT DISTINCT event_id FROM progress),
		evidence AS (
			SELECT e.event_id, o.xmin::text AS origin_version, a.xmin::text AS ledger_version,
				(SELECT MAX(w.played_at) FROM content_progress_work_states w
				 WHERE w.subject_id=? AND w.profile_id=? AND w.event_id=e.event_id) AS work_time,
				ep.available, ec.source_hash=m.source_hash AS cache_current
			FROM events e
			LEFT JOIN content_progress_origins o ON o.subject_id=? AND o.profile_id=? AND o.event_id=e.event_id
			LEFT JOIN account_playback_events a ON a.subject_id=? AND a.profile_id=? AND a.event_id=e.event_id
			LEFT JOIN episodes ep ON ep.id=o.media_id
			LEFT JOIN episode_cache ec ON ec.series_id=ep.series_id
			LEFT JOIN media m ON m.id=ep.series_id
		)
		SELECT json_build_array(current_database(),current_schema(),
			(SELECT revision FROM content_identity_epoch WHERE id=1),
			(SELECT json_agg(ROW(id,generation) ORDER BY id) FROM providers),
			(SELECT md5(string_agg(ROW(media_id,version)::text, chr(10) ORDER BY media_id)) FROM progress),
			(SELECT md5(string_agg(evidence::text, chr(10) ORDER BY event_id)) FROM evidence)
		)::text
	`, scope.Subject, scope.ProfileID, scope.Subject, scope.ProfileID, scope.Subject, scope.ProfileID, scope.Subject, scope.ProfileID).Scan(&digest)
	if err != nil {
		return "", err
	}
	return fmt.Sprintf("%x", sha256.Sum256([]byte("progress-v1/"+accountProgressCursorScope(scope)+"/"+digest))), nil
}
