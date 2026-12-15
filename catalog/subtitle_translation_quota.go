package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"time"
)

// SQLite permits one writer. PostgreSQL uses a transaction-scoped lock for
// each account's allowance and (for embedded cues) each translated track.
func (s *Store) lockSubtitleTranslation(ctx context.Context, tx *sql.Tx, key string) error {
	if _, postgres := s.db.Driver().(postgresRebindingDriver); !postgres {
		return nil
	}
	_, err := tx.ExecContext(ctx, `SELECT pg_advisory_xact_lock(hashtextextended(?, 0))`, key)
	return err
}

type subtitleQuotaError struct {
	retryAt time.Time
	seconds int64
}

func (*subtitleQuotaError) Error() string { return "The daily translation limit has been reached." }

// The Nth newest charge determines exactly when enough slots become free
// for this request, including a batch that needs more than one new line.
func checkSubtitleAllowance(ctx context.Context, tx *sql.Tx, subject string, now time.Time, limit, needed int, cues bool) error {
	if needed > limit {
		return fmt.Errorf("%w: this batch exceeds the daily allowance. Send fewer lines.", ErrUnsupportedSubtitleTranslation)
	}
	query := `SELECT started_at FROM subtitle_translation_runs WHERE requested_by=? AND started_at>? ORDER BY started_at DESC LIMIT 1 OFFSET ?`
	if cues {
		query = `SELECT created_at FROM subtitle_translation_cues WHERE requested_by=? AND created_at>? ORDER BY created_at DESC LIMIT 1 OFFSET ?`
	}
	var stamp int64
	err := tx.QueryRowContext(ctx, query, subject, now.Add(-24*time.Hour).UnixMilli(), limit-needed).Scan(&stamp)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	retryAt := time.UnixMilli(stamp).UTC().Add(24 * time.Hour)
	return &subtitleQuotaError{retryAt: retryAt, seconds: max(1, int64((retryAt.Sub(now)+time.Second-1)/time.Second))}
}
