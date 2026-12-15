package main

import (
	"context"
	"database/sql"
	"sort"
	"time"
)

func isContentRating(eventType InteractionEventType) bool {
	switch eventType {
	case InteractionLovedIt, InteractionLikedIt, InteractionNotMyThing, InteractionClearRating:
		return true
	default:
		return false
	}
}

// A clear is a retained tombstone, so a delayed offline rating cannot restore it.
// Favorites are a separate collection and are never changed by a taste rating.
func applyContentRating(ctx context.Context, tx *sql.Tx, event normalizedInteraction, receivedAt time.Time) (bool, error) {
	workID := event.CanonicalWorkID
	if workID == "" {
		// A rating given from an episode rates its series.
		err := tx.QueryRowContext(ctx, `
			SELECT work_id FROM (
				SELECT work_id, 0 AS priority FROM catalog_offerings WHERE offer_id=? OR media_id=?
				UNION ALL
				SELECT series_offering.work_id, 1 AS priority
				FROM episodes episode
				JOIN catalog_offerings series_offering ON series_offering.media_id=episode.series_id
				WHERE episode.id=?
			) candidates
			ORDER BY priority
			LIMIT 1
		`, event.OfferID, event.MediaID, event.MediaID).Scan(&workID)
		if err != nil && err != sql.ErrNoRows {
			return false, err
		}
	}
	subjectType, subjectID := event.SubjectType, event.SubjectID
	if workID != "" {
		subjectType, subjectID = interactionSubjectWork, workID
	}
	result, err := tx.ExecContext(ctx, `
		INSERT INTO recommendation_ratings(
			profile_id, subject_type, subject_id, rating, canonical_work_id,
			offer_id, media_id, event_at, source_event_id, updated_at
		) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(profile_id, subject_type, subject_id) DO UPDATE SET
			rating=excluded.rating, canonical_work_id=excluded.canonical_work_id,
			offer_id=excluded.offer_id, media_id=excluded.media_id,
			event_at=excluded.event_at, source_event_id=excluded.source_event_id,
			updated_at=excluded.updated_at
		WHERE excluded.event_at > recommendation_ratings.event_at
			OR (excluded.event_at = recommendation_ratings.event_at
				AND excluded.source_event_id > recommendation_ratings.source_event_id)
	`, event.ProfileID, subjectType, subjectID, event.EventType, workID, event.OfferID,
		event.MediaID, event.EventAt.UnixMilli(), event.EventID, receivedAt.UnixMilli())
	if err != nil {
		return false, err
	}
	return sqlResultChanged(result)
}

type effectiveRecommendationFeedback struct {
	RecommendationBehavior
	SubjectType string
	SubjectID   string
	OfferID     string
	MediaID     string
}

// Merge legacy controls with the rating projection by canonical work. This also
// covers a rating collected before canonical matching became available. The
// latest explicit preference wins independently of delivery order or edition;
// clearing it does not resurrect an older legacy Not Interested preference.
// A preference recorded against an episode belongs to its series.
func loadEffectiveRecommendationFeedback(ctx context.Context, queryer sqlQueryer, profileID string, limit int) ([]effectiveRecommendationFeedback, error) {
	query := `
		SELECT source_event_id, subject_type, subject_id,
			COALESCE(NULLIF(f.canonical_work_id, ''), oo.work_id, om.work_id, os.work_id, ''),
			f.offer_id, f.media_id, preference, event_at
		FROM (
			SELECT source_event_id, subject_type, subject_id, canonical_work_id,
				offer_id, media_id, feedback_type AS preference, event_at
			FROM recommendation_feedback WHERE profile_id=? AND active=1
			UNION ALL
			SELECT source_event_id, subject_type, subject_id, canonical_work_id,
				offer_id, media_id, rating AS preference, event_at
			FROM recommendation_ratings WHERE profile_id=?
		) f
		LEFT JOIN catalog_offerings oo ON oo.offer_id=f.offer_id
		LEFT JOIN catalog_offerings om ON om.media_id=f.media_id
		LEFT JOIN episodes episode ON episode.id=f.media_id
		LEFT JOIN catalog_offerings os ON os.media_id=episode.series_id
		ORDER BY event_at DESC, source_event_id DESC
	`
	args := []any{profileID, profileID}
	if limit > 0 {
		query += " LIMIT ?"
		args = append(args, limit)
	}
	rows, err := queryer.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var result []effectiveRecommendationFeedback
	seen := make(map[string]bool)
	for rows.Next() {
		var feedback effectiveRecommendationFeedback
		var preference string
		var eventAt int64
		if err := rows.Scan(&feedback.EventID, &feedback.SubjectType, &feedback.SubjectID,
			&feedback.WorkID, &feedback.OfferID, &feedback.MediaID, &preference, &eventAt); err != nil {
			return nil, err
		}
		feedback.OccurredAt = time.UnixMilli(eventAt).UTC()
		if isContentRating(InteractionEventType(preference)) {
			feedback.EventType = RecommendationEventType(preference)
		} else {
			feedback.EventType = recommendationEventForFeedback(preference)
		}
		if keepEffectiveFeedback(feedback, seen) {
			result = append(result, feedback)
		}
	}
	// Stable ordering keeps deterministic ranker input and sanitized AI input.
	sort.Slice(result, func(i, j int) bool {
		if !result[i].OccurredAt.Equal(result[j].OccurredAt) {
			return result[i].OccurredAt.Before(result[j].OccurredAt)
		}
		return result[i].EventID < result[j].EventID
	})
	return result, rows.Err()
}

// Rows arrive newest first (event_at, source_event_id). A clear consumes the
// preference slot, while favorites and watched state remain independent.
func keepEffectiveFeedback(feedback effectiveRecommendationFeedback, seen map[string]bool) bool {
	if feedback.EventType == FavoriteEvent || feedback.EventType == AlreadyWatchedEvent {
		return true
	}
	key := feedback.SubjectType + ":" + feedback.SubjectID
	if feedback.WorkID != "" {
		key = "WORK:" + feedback.WorkID
	}
	if seen[key] {
		return false
	}
	seen[key] = true
	return feedback.EventType != ClearRatingEvent && feedback.EventType != ""
}
