package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"time"
)

type recommendationProfileRevision struct {
	DirtyRevision int64
	DirtyAt       time.Time
}

type RecommendationPipelineStatus struct {
	ProviderID             int64  `json:"provider_id"`
	Generation             int64  `json:"generation"`
	GenerationStatus       string `json:"generation_status"`
	PendingIndexCount      int64  `json:"pending_index_count"`
	ReviewRequiredCount    int64  `json:"review_required_count"`
	DeadJobCount           int64  `json:"dead_job_count"`
	ProfileDirtyRevision   int64  `json:"profile_dirty_revision"`
	PublishedDirtyRevision int64  `json:"published_dirty_revision"`
}

// RecommendationPipelineStatusForProfile is a bounded aggregate diagnostic;
// it exposes neither workflow inputs nor interaction subjects.
func (s *Store) RecommendationPipelineStatusForProfile(
	ctx context.Context,
	profileID string,
	providerID int64,
) (RecommendationPipelineStatus, error) {
	var status RecommendationPipelineStatus
	status.ProviderID = providerID
	if err := s.db.QueryRowContext(ctx, `
		SELECT generation FROM providers WHERE id=?
	`, providerID).Scan(&status.Generation); err != nil {
		return status, err
	}
	if err := s.db.QueryRowContext(ctx, `
		SELECT COALESCE((
			SELECT status FROM recommendation_pipeline_generations
			WHERE provider_id=? AND generation=? AND index_algorithm_version=?
		), 'PENDING'),
		(SELECT COUNT(*) FROM recommendation_catalog_index_state
			WHERE provider_id=? AND state='DIRTY'),
		(SELECT COUNT(*) FROM recommendation_catalog_index_state
			WHERE provider_id=? AND state='REVIEW_REQUIRED'),
		(SELECT COUNT(*) FROM workflow_jobs
			WHERE source=? AND state='DEAD')
	`, providerID, status.Generation, recommendationIndexAlgorithmVersion,
		providerID, providerID, RecommendationWorkflowSource).Scan(
		&status.GenerationStatus, &status.PendingIndexCount,
		&status.ReviewRequiredCount, &status.DeadJobCount,
	); err != nil {
		return status, err
	}
	if err := s.db.QueryRowContext(ctx, `
		SELECT dirty_revision, published_dirty_revision
		FROM recommendation_profile_pipeline_state WHERE profile_id=?
	`, profileID).Scan(&status.ProfileDirtyRevision, &status.PublishedDirtyRevision); errors.Is(err, sql.ErrNoRows) {
		return status, nil
	} else if err != nil {
		return status, err
	}
	return status, nil
}

// MarkRecommendationProfileDirty advances a durable monotonic revision. The
// revision is the small, queryable hand-off between domain writes and snapshot
// reconciliation; it does not enqueue work or perform ranking inline.
func (s *Store) MarkRecommendationProfileDirty(
	ctx context.Context,
	profileID string,
	changedAt time.Time,
) (int64, error) {
	if s == nil || s.db == nil {
		return 0, errors.New("mark recommendation profile dirty: nil store")
	}
	var revision int64
	err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		var err error
		revision, err = markRecommendationProfileDirtyTx(ctx, tx, profileID, changedAt)
		return err
	})
	return revision, err
}

// markRecommendationProfileDirtyTx lets interaction and metadata writers bump
// the revision in the same transaction as the durable state that caused it.
func markRecommendationProfileDirtyTx(
	ctx context.Context,
	tx *sql.Tx,
	profileID string,
	changedAt time.Time,
) (int64, error) {
	if tx == nil {
		return 0, errors.New("mark recommendation profile dirty: nil transaction")
	}
	profileID = strings.TrimSpace(profileID)
	if profileID == "" || len(profileID) > 64 {
		return 0, fmt.Errorf("%w: profile_id is required", ErrInvalidInteraction)
	}
	changedAt = changedAt.UTC().Truncate(time.Millisecond)
	if changedAt.IsZero() {
		changedAt = time.Now().UTC().Truncate(time.Millisecond)
	}
	var revision int64
	err := tx.QueryRowContext(ctx, `
		INSERT INTO recommendation_profile_pipeline_state(
			profile_id, dirty_revision, dirty_at, updated_at
		) VALUES(?, 1, ?, ?)
		ON CONFLICT(profile_id) DO UPDATE SET
			dirty_revision=recommendation_profile_pipeline_state.dirty_revision+1,
			dirty_at=CASE
				WHEN recommendation_profile_pipeline_state.dirty_at>excluded.dirty_at
				THEN recommendation_profile_pipeline_state.dirty_at ELSE excluded.dirty_at END,
			updated_at=CASE
				WHEN recommendation_profile_pipeline_state.updated_at>excluded.updated_at
				THEN recommendation_profile_pipeline_state.updated_at ELSE excluded.updated_at END
		RETURNING dirty_revision
	`, profileID, changedAt.UnixMilli(), changedAt.UnixMilli()).Scan(&revision)
	return revision, err
}

func markRecommendationProfileDirtyOnceTx(
	ctx context.Context,
	tx *sql.Tx,
	profileID string,
	idempotencyKey string,
	changedAt time.Time,
) (int64, bool, error) {
	if tx == nil {
		return 0, false, errors.New("mark recommendation profile dirty once: nil transaction")
	}
	profileID = strings.TrimSpace(profileID)
	idempotencyKey = strings.TrimSpace(idempotencyKey)
	if profileID == "" || len(profileID) > 64 || idempotencyKey == "" || len(idempotencyKey) > 256 {
		return 0, false, fmt.Errorf("%w: profile_id and idempotency_key are required", ErrInvalidInteraction)
	}
	changedAt = changedAt.UTC().Truncate(time.Millisecond)
	if changedAt.IsZero() {
		changedAt = time.Now().UTC().Truncate(time.Millisecond)
	}
	result, err := tx.ExecContext(ctx, `
		INSERT INTO recommendation_profile_dirty_events(profile_id, idempotency_key, changed_at)
		VALUES(?, ?, ?)
		ON CONFLICT(profile_id, idempotency_key) DO NOTHING
	`, profileID, idempotencyKey, changedAt.UnixMilli())
	if err != nil {
		return 0, false, err
	}
	changed, err := result.RowsAffected()
	if err != nil {
		return 0, false, err
	}
	if changed == 0 {
		revision, loadErr := loadRecommendationProfileRevision(ctx, tx, profileID)
		return revision.DirtyRevision, false, loadErr
	}
	revision, err := markRecommendationProfileDirtyTx(ctx, tx, profileID, changedAt)
	return revision, true, err
}

func loadRecommendationProfileRevision(
	ctx context.Context,
	queryer interface {
		QueryRowContext(context.Context, string, ...any) *sql.Row
	},
	profileID string,
) (recommendationProfileRevision, error) {
	var revision recommendationProfileRevision
	var dirtyAt int64
	err := queryer.QueryRowContext(ctx, `
		SELECT dirty_revision, dirty_at
		FROM recommendation_profile_pipeline_state
		WHERE profile_id=?
	`, profileID).Scan(&revision.DirtyRevision, &dirtyAt)
	if errors.Is(err, sql.ErrNoRows) {
		return revision, nil
	}
	if err != nil {
		return revision, err
	}
	if dirtyAt > 0 {
		revision.DirtyAt = time.UnixMilli(dirtyAt).UTC()
	}
	return revision, nil
}
