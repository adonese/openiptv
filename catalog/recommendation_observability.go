package main

import (
	"context"
	"database/sql"
	"errors"
	"math"
	"time"
)

const recommendationSnapshotStatusSQL = `
	SELECT s.profile_id, s.snapshot_id, s.revision, s.model_version,
		s.generated_at, s.expires_at,
		(SELECT COUNT(*) FROM recommendation_snapshot_rows r
			WHERE r.snapshot_id=s.snapshot_id),
		(SELECT COUNT(*) FROM recommendation_snapshot_items i
			WHERE i.snapshot_id=s.snapshot_id)
	FROM recommendation_active_snapshots a
	JOIN recommendation_snapshots s
		ON s.profile_id=a.profile_id AND s.snapshot_id=a.snapshot_id
	WHERE a.profile_id=? AND s.status='COMPLETE'
`

// RecommendationSnapshotStatus reports only bounded aggregate publication
// state. It never exposes scores, interaction subjects, or recommendation
// payloads.
func (s *Store) RecommendationSnapshotStatus(
	ctx context.Context,
	profileID string,
	now time.Time,
) (*RecommendationSnapshotStatus, error) {
	if now.IsZero() {
		now = time.Now().UTC()
	}
	var status RecommendationSnapshotStatus
	var generatedAt, expiresAt int64
	err := s.db.QueryRowContext(ctx, recommendationSnapshotStatusSQL, profileID).Scan(
		&status.ProfileID, &status.SnapshotID, &status.FeedRevision,
		&status.AlgorithmVersion, &generatedAt, &expiresAt,
		&status.RowCount, &status.ItemCount,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	status.AssignedArm, err = s.recommendationArm(ctx, s.db, profileID)
	if err != nil {
		return nil, err
	}
	status.PublishedArm = publishedArm(status.AlgorithmVersion)
	status.GeneratedAt = time.UnixMilli(generatedAt).UTC()
	status.ExpiresAt = time.UnixMilli(expiresAt).UTC()
	status.Stale = !now.UTC().Before(status.ExpiresAt)
	return &status, nil
}

// RecommendationEngagementStatus exposes only aggregate funnel/quality
// counters. It deliberately omits profile targets, delivery ids, failure
// context, and event ids.
func (s *Store) RecommendationEngagementStatus(
	ctx context.Context,
) (RecommendationEngagementStatus, error) {
	var status RecommendationEngagementStatus
	var attributedQualified int64
	err := s.db.QueryRowContext(ctx, `
		SELECT
			(SELECT COUNT(*) FROM recommendation_exposures),
			(SELECT COUNT(*) FROM interaction_events WHERE event_type='details_open'),
			(SELECT COUNT(*) FROM interaction_events WHERE event_type='search_selection'),
			(SELECT COUNT(*) FROM interaction_events WHERE event_type='playback_start'),
			(SELECT COUNT(*) FROM interaction_events WHERE event_type='qualified_play'),
			(SELECT COUNT(*) FROM interaction_events WHERE event_type='completion'),
			(SELECT COUNT(*) FROM interaction_events WHERE event_type='playback_failure'),
			(SELECT COUNT(*) FROM interaction_events WHERE event_type='not_interested'),
			(SELECT COUNT(*) FROM interaction_events WHERE event_type='undo_feedback'),
			(SELECT COUNT(*) FROM (
				SELECT profile_id, session_id, delivery_id, item_id
				FROM interaction_events
				WHERE event_type='qualified_play' AND delivery_id<>'' AND item_id<>''
				GROUP BY profile_id, session_id, delivery_id, item_id
			)),
			COALESCE((
				SELECT AVG(
					CASE WHEN COALESCE(position_ms, duration_ms)<duration_ms
						THEN COALESCE(position_ms, duration_ms) ELSE duration_ms END
					* 1.0 / duration_ms
				)
				FROM interaction_events
				WHERE event_type IN ('progress', 'completion') AND duration_ms>0
			), 0.0)
	`).Scan(
		&status.Exposures, &status.DetailsOpens, &status.SearchSelections,
		&status.PlaybackStarts, &status.QualifiedPlays, &status.Completions,
		&status.PlaybackFailures, &status.NotInterested, &status.Undos,
		&attributedQualified, &status.MeanNormalizedProgress,
	)
	if err != nil {
		return status, err
	}
	rows, err := s.db.QueryContext(ctx, `SELECT s.model_version, COUNT(*) FROM recommendation_active_snapshots a JOIN recommendation_snapshots s ON s.snapshot_id=a.snapshot_id AND s.profile_id=a.profile_id WHERE s.status='COMPLETE' GROUP BY s.model_version`)
	if err != nil {
		return status, err
	}
	defer rows.Close()
	status.PublishedProfilesByArm = map[string]int64{"baseline": 0, "a": 0, "b": 0}
	for rows.Next() {
		var model string
		var count int64
		if err := rows.Scan(&model, &count); err != nil {
			return status, err
		}
		status.PublishedProfilesByArm[publishedArm(model)] += count
	}
	if err := rows.Err(); err != nil {
		return status, err
	}
	status.ExposureToQualifiedPlayRate = boundedAggregateRatio(attributedQualified, status.Exposures)
	status.HideRate = boundedAggregateRatio(status.NotInterested, status.Exposures)
	status.PlaybackFailureRate = boundedAggregateRatio(status.PlaybackFailures, status.PlaybackStarts)
	status.MeanNormalizedProgress = math.Max(0, math.Min(1, status.MeanNormalizedProgress))
	return status, nil
}

func boundedAggregateRatio(numerator, denominator int64) float64 {
	if denominator <= 0 || numerator <= 0 {
		return 0
	}
	return math.Min(1, float64(numerator)/float64(denominator))
}
