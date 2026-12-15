package main

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"strings"
	"time"
)

const (
	InteractionEffectWorkflowSource      = "interaction"
	InteractionEffectWorkflowJobType     = "interaction_apply_effect"
	interactionEffectAlgorithmVersion    = "interaction-effect-v1"
	interactionEffectMaximumAttempts     = 8
	interactionEffectHealthPending       = ""
	interactionEffectHealthNone          = "NONE"
	interactionEffectHealthApplied       = "APPLIED"
	interactionEffectHealthInvalidOffer  = "INVALID_OFFER"
	interactionEffectDirtyTaste          = "TASTE"
	interactionEffectDirtyAvailability   = "AVAILABILITY"
	interactionEffectDirtyTasteAndHealth = "TASTE_AND_AVAILABILITY"
)

type interactionEffectJobInput struct {
	ProfileID string `json:"profile_id"`
	EventID   string `json:"event_id"`
}

type interactionEffectWorkflowHandler struct {
	store *Store
}

type interactionEffectRecord struct {
	ProfileID      string
	EventID        string
	EventType      InteractionEventType
	OfferID        string
	EventAt        time.Time
	TasteChanged   bool
	HealthStatus   string
	HealthChanged  bool
	DirtyAppliedAt *time.Time
}

func NewInteractionEffectWorkflowHandler(store *Store) (WorkflowHandler, error) {
	if store == nil || store.db == nil {
		return nil, errors.New("interaction effect store is required")
	}
	return interactionEffectWorkflowHandler{store: store}, nil
}

// ReconcileInteractionEffects repairs the narrow compatibility gap created by
// running an older interaction-aware binary against an already-migrated v8
// database during code rollback. It is bounded, idempotent, and creates the
// missing effect row and durable job in one transaction. Normal ingestion
// already does both atomically, so the steady-state result is zero.
func (s *Store) ReconcileInteractionEffects(ctx context.Context, limit int) (int, error) {
	if s == nil || s.db == nil {
		return 0, errors.New("interaction effect store is required")
	}
	limit = max(1, min(limit, 500))
	reconciled := 0
	err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		rows, err := tx.QueryContext(ctx, `
			SELECT ie.profile_id, ie.event_id, ie.event_type, ie.offer_id,
				ie.received_at,
				CASE
					WHEN ie.event_type IN ('details_open', 'search_selection', 'qualified_play', 'progress', 'completion') THEN 1
					WHEN ie.event_type IN ('favorite', 'more_like_this', 'not_interested', 'already_watched')
						AND rf.source_event_id=ie.event_id THEN 1
					WHEN rr.source_event_id=ie.event_id THEN 1
					WHEN ie.event_type='undo_feedback'
						AND EXISTS(SELECT 1 FROM recommendation_feedback undone WHERE undone.profile_id=ie.profile_id AND undone.source_event_id=ie.event_id) THEN 1
					ELSE 0
				END
			FROM interaction_events ie
			LEFT JOIN recommendation_feedback rf
				ON rf.profile_id=ie.profile_id AND rf.source_event_id=ie.event_id
			LEFT JOIN recommendation_ratings rr
				ON rr.profile_id=ie.profile_id AND rr.source_event_id=ie.event_id
			LEFT JOIN interaction_effects effects
				ON effects.profile_id=ie.profile_id AND effects.event_id=ie.event_id
			WHERE effects.event_id IS NULL AND (
				ie.event_type IN ('details_open', 'search_selection', 'qualified_play', 'progress', 'completion')
				OR (ie.offer_id<>'' AND ie.event_type IN ('qualified_play', 'completion', 'playback_failure'))
				OR (ie.event_type IN ('favorite', 'more_like_this', 'not_interested', 'already_watched') AND rf.source_event_id IS NOT NULL)
				OR rr.source_event_id IS NOT NULL
				OR (ie.event_type='undo_feedback' AND EXISTS(
					SELECT 1 FROM recommendation_feedback undone
					WHERE undone.profile_id=ie.profile_id AND undone.source_event_id=ie.event_id
				))
			)
			ORDER BY ie.received_at, ie.profile_id, ie.event_id
			LIMIT ?
		`, limit)
		if err != nil {
			return err
		}
		type missingEffect struct {
			profileID, eventID, eventType, offerID string
			receivedAt                             int64
			tasteChanged                           bool
		}
		missing := make([]missingEffect, 0, limit)
		for rows.Next() {
			var item missingEffect
			var tasteChanged int
			if err := rows.Scan(&item.profileID, &item.eventID, &item.eventType, &item.offerID,
				&item.receivedAt, &tasteChanged); err != nil {
				rows.Close()
				return err
			}
			item.tasteChanged = intBool(tasteChanged)
			missing = append(missing, item)
		}
		if err := rows.Close(); err != nil {
			return err
		}
		for _, item := range missing {
			healthStatus := interactionEffectHealthNone
			if item.offerID != "" && (item.eventType == string(InteractionQualifiedPlay) ||
				item.eventType == string(InteractionCompletion) || item.eventType == string(InteractionPlaybackFailure)) {
				healthStatus = interactionEffectHealthPending
			}
			result, err := tx.ExecContext(ctx, `
				INSERT INTO interaction_effects(
					profile_id, event_id, taste_changed, health_status, created_at, updated_at
				) VALUES(?, ?, ?, ?, ?, ?)
				ON CONFLICT(profile_id, event_id) DO NOTHING
			`, item.profileID, item.eventID, boolInt(item.tasteChanged), healthStatus,
				item.receivedAt, item.receivedAt)
			if err != nil {
				return err
			}
			inserted, err := result.RowsAffected()
			if err != nil {
				return err
			}
			if inserted == 0 {
				continue
			}
			_, jobInserted, err := enqueueWorkflowJob(ctx, tx, EnqueueWorkflowJob{
				JobType: InteractionEffectWorkflowJobType, Source: InteractionEffectWorkflowSource,
				DedupKey:         "profile:" + item.profileID + ":event:" + item.eventID,
				Input:            interactionEffectJobInput{ProfileID: item.profileID, EventID: item.eventID},
				AlgorithmVersion: interactionEffectAlgorithmVersion,
				RunAfter:         time.UnixMilli(item.receivedAt).UTC(), MaxAttempts: interactionEffectMaximumAttempts,
			}, time.Now().UTC())
			if err != nil {
				return err
			}
			if !jobInserted {
				return errors.New("reconciled interaction effect did not create its workflow job")
			}
			reconciled++
		}
		return nil
	})
	return reconciled, err
}

func (interactionEffectWorkflowHandler) JobType() string {
	return InteractionEffectWorkflowJobType
}

func (handler interactionEffectWorkflowHandler) HandleWorkflowJob(
	ctx context.Context,
	job WorkflowJob,
) *WorkflowFailure {
	if job.JobType != InteractionEffectWorkflowJobType ||
		job.Source != InteractionEffectWorkflowSource ||
		job.AlgorithmVersion != interactionEffectAlgorithmVersion {
		return permanentInteractionEffectFailure(
			"INVALID_JOB_CONTRACT", "interaction effect job contract is invalid",
		)
	}
	input, err := decodeInteractionEffectJobInput(job.InputJSON)
	if err != nil {
		return permanentInteractionEffectFailure(
			"MALFORMED_JOB_INPUT", "interaction effect job input is invalid",
		)
	}

	invalidOffer := false
	err = withSQLTransaction(ctx, handler.store.db, func(tx *sql.Tx) error {
		effect, err := loadInteractionEffect(ctx, tx, input)
		if err != nil {
			return err
		}
		if !interactionEffectMatchesImmutableEvent(effect) {
			return errInvalidInteractionEffect
		}
		if interactionHealthOutcome(effect) != "" &&
			effect.HealthStatus == interactionEffectHealthPending {
			if err := applyInteractionHealthTx(ctx, tx, &effect); err != nil {
				return err
			}
		}
		if effect.DirtyAppliedAt == nil {
			reason := interactionEffectDirtyReason(effect)
			if reason != "" {
				_, _, err := markRecommendationProfileDirtyOnceTx(
					ctx, tx, effect.ProfileID,
					"interaction:"+effect.ProfileID+":"+effect.EventID,
					effect.EventAt,
				)
				if err != nil {
					return err
				}
			}
			now := time.Now().UTC().Truncate(time.Millisecond)
			result, err := tx.ExecContext(ctx, `
				UPDATE interaction_effects
				SET dirty_applied_at=?, updated_at=?
				WHERE profile_id=? AND event_id=? AND dirty_applied_at IS NULL
			`, now.UnixMilli(), now.UnixMilli(), effect.ProfileID, effect.EventID)
			if err != nil {
				return err
			}
			if changed, changeErr := result.RowsAffected(); changeErr != nil || changed != 1 {
				if changeErr != nil {
					return changeErr
				}
				return errors.New("interaction dirty effect disappeared")
			}
		}
		invalidOffer = effect.HealthStatus == interactionEffectHealthInvalidOffer
		return nil
	})
	if errors.Is(err, sql.ErrNoRows) {
		return permanentInteractionEffectFailure(
			"MISSING_INTERACTION_EFFECT", "interaction effect does not exist",
		)
	}
	if errors.Is(err, errInvalidInteractionEffect) {
		return permanentInteractionEffectFailure(
			"INVALID_INTERACTION_EFFECT", "interaction event has no durable recommendation effect",
		)
	}
	if err != nil {
		return retryInteractionEffectFailure(
			"PERSISTENCE_ERROR", "interaction effect could not be applied",
		)
	}
	if invalidOffer {
		return permanentInteractionEffectFailure(
			"INVALID_OFFER", "interaction offer does not identify a catalog offering",
		)
	}
	return nil
}

var errInvalidInteractionEffect = errors.New("invalid interaction effect")

type interactionOfferHealthState struct {
	LastSuccessAt       sql.NullInt64
	LastFailureAt       sql.NullInt64
	ConsecutiveFailures int
}

type orderedInteractionHealthEvent struct {
	EventID   string
	EventType InteractionEventType
	EventAtMS int64
}

func applyInteractionHealthTx(
	ctx context.Context,
	tx *sql.Tx,
	effect *interactionEffectRecord,
) error {
	scoped, err := profileHasPersonalOfferHealth(ctx, tx, effect.ProfileID)
	if err != nil {
		return err
	}
	if scoped {
		return applyProfileInteractionHealthTx(ctx, tx, effect)
	}
	var current interactionOfferHealthState
	err = tx.QueryRowContext(ctx, `
		SELECT last_playback_success_at, last_playback_failure_at,
			consecutive_playback_failures
		FROM catalog_offerings
		WHERE offer_id=?
	`, effect.OfferID).Scan(
		&current.LastSuccessAt, &current.LastFailureAt, &current.ConsecutiveFailures,
	)
	if errors.Is(err, sql.ErrNoRows) {
		now := time.Now().UTC().Truncate(time.Millisecond)
		_, err = tx.ExecContext(ctx, `
			UPDATE interaction_effects
			SET health_status='INVALID_OFFER', health_changed=0, updated_at=?
			WHERE profile_id=? AND event_id=? AND health_status=''
		`, now.UnixMilli(), effect.ProfileID, effect.EventID)
		if err == nil {
			effect.HealthStatus = interactionEffectHealthInvalidOffer
			effect.HealthChanged = false
		}
		return err
	}
	if err != nil {
		return err
	}
	now := time.Now().UTC().Truncate(time.Millisecond)
	_, err = tx.ExecContext(ctx, `
		INSERT INTO interaction_offer_health_baselines(
			offer_id, last_success_at, last_failure_at, consecutive_failures, captured_at
		) VALUES(?, ?, ?, ?, ?)
		ON CONFLICT(offer_id) DO NOTHING
	`, effect.OfferID, nullableNullInt64(current.LastSuccessAt),
		nullableNullInt64(current.LastFailureAt), current.ConsecutiveFailures, now.UnixMilli())
	if err != nil {
		return err
	}
	result, err := tx.ExecContext(ctx, `
		UPDATE interaction_effects
		SET health_status='APPLIED', updated_at=?
		WHERE profile_id=? AND event_id=? AND health_status=''
	`, now.UnixMilli(), effect.ProfileID, effect.EventID)
	if err != nil {
		return err
	}
	if changed, changeErr := result.RowsAffected(); changeErr != nil || changed != 1 {
		if changeErr != nil {
			return changeErr
		}
		return errors.New("interaction health effect disappeared")
	}

	wanted, err := foldInteractionOfferHealth(ctx, tx, effect.OfferID)
	if err != nil {
		return err
	}
	healthChanged := !sameInteractionOfferHealth(current, wanted)
	_, err = tx.ExecContext(ctx, `
		UPDATE catalog_offerings
		SET last_playback_success_at=?, last_playback_failure_at=?,
			consecutive_playback_failures=?, updated_at=?
		WHERE offer_id=?
	`, nullableNullInt64(wanted.LastSuccessAt), nullableNullInt64(wanted.LastFailureAt),
		wanted.ConsecutiveFailures, now.UnixMilli(), effect.OfferID)
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `
		UPDATE interaction_effects
		SET health_changed=?, updated_at=?
		WHERE profile_id=? AND event_id=? AND health_status='APPLIED'
	`, boolInt(healthChanged), now.UnixMilli(), effect.ProfileID, effect.EventID)
	if err == nil {
		effect.HealthStatus = interactionEffectHealthApplied
		effect.HealthChanged = healthChanged
	}
	return err
}

func foldInteractionOfferHealth(
	ctx context.Context,
	queryer interface {
		QueryRowContext(context.Context, string, ...any) *sql.Row
		QueryContext(context.Context, string, ...any) (*sql.Rows, error)
	},
	offerID string,
) (interactionOfferHealthState, error) {
	var baseline interactionOfferHealthState
	if err := queryer.QueryRowContext(ctx, `
		SELECT last_success_at, last_failure_at, consecutive_failures
		FROM interaction_offer_health_baselines WHERE offer_id=?
	`, offerID).Scan(
		&baseline.LastSuccessAt, &baseline.LastFailureAt, &baseline.ConsecutiveFailures,
	); err != nil {
		return interactionOfferHealthState{}, err
	}
	return foldProfileInteractionOfferHealth(ctx, queryer, defaultProfileID, offerID, baseline)
}

func foldProfileInteractionOfferHealth(
	ctx context.Context,
	queryer interface {
		QueryContext(context.Context, string, ...any) (*sql.Rows, error)
	},
	profileID, offerID string,
	baseline interactionOfferHealthState,
) (interactionOfferHealthState, error) {
	rows, err := queryer.QueryContext(ctx, `
		SELECT events.event_id, events.event_type, events.event_at
		FROM interaction_effects effects
		JOIN interaction_events events
			ON events.profile_id=effects.profile_id AND events.event_id=effects.event_id
		WHERE events.profile_id=? AND events.offer_id=? AND effects.health_status='APPLIED'
			AND events.event_at>=COALESCE((SELECT updated_at FROM managed_catalog_source_state WHERE id=1), 0)
			AND events.event_type IN ('qualified_play', 'completion', 'playback_failure')
		ORDER BY events.event_at, events.event_id
	`, profileID, offerID)
	if err != nil {
		return interactionOfferHealthState{}, err
	}
	defer rows.Close()
	events := make([]orderedInteractionHealthEvent, 0)
	for rows.Next() {
		var event orderedInteractionHealthEvent
		if err := rows.Scan(&event.EventID, &event.EventType, &event.EventAtMS); err != nil {
			return interactionOfferHealthState{}, err
		}
		events = append(events, event)
	}
	if err := rows.Err(); err != nil {
		return interactionOfferHealthState{}, err
	}

	lastSuccessAt, lastSuccessID := baseline.LastSuccessAt, ""
	lastFailureAt, lastFailureID := baseline.LastFailureAt, ""
	for _, event := range events {
		switch event.EventType {
		case InteractionQualifiedPlay, InteractionCompletion:
			if tupleAfterOrEqual(event.EventAtMS, event.EventID, lastSuccessAt, lastSuccessID) {
				lastSuccessAt = sql.NullInt64{Int64: event.EventAtMS, Valid: true}
				lastSuccessID = event.EventID
			}
		case InteractionPlaybackFailure:
			if tupleAfterOrEqual(event.EventAtMS, event.EventID, lastFailureAt, lastFailureID) {
				lastFailureAt = sql.NullInt64{Int64: event.EventAtMS, Valid: true}
				lastFailureID = event.EventID
			}
		}
	}
	consecutiveFailures := 0
	if baseline.ConsecutiveFailures > 0 && baseline.LastFailureAt.Valid &&
		tupleAfter(baseline.LastFailureAt.Int64, "", lastSuccessAt, lastSuccessID) {
		consecutiveFailures = baseline.ConsecutiveFailures
	}
	for _, event := range events {
		if event.EventType == InteractionPlaybackFailure &&
			tupleAfter(event.EventAtMS, event.EventID, lastSuccessAt, lastSuccessID) {
			consecutiveFailures++
		}
	}
	return interactionOfferHealthState{
		LastSuccessAt: lastSuccessAt, LastFailureAt: lastFailureAt,
		ConsecutiveFailures: consecutiveFailures,
	}, nil
}

func tupleAfterOrEqual(eventAt int64, eventID string, priorAt sql.NullInt64, priorID string) bool {
	return !priorAt.Valid || eventAt > priorAt.Int64 || (eventAt == priorAt.Int64 && eventID >= priorID)
}

func tupleAfter(eventAt int64, eventID string, priorAt sql.NullInt64, priorID string) bool {
	return !priorAt.Valid || eventAt > priorAt.Int64 || (eventAt == priorAt.Int64 && eventID > priorID)
}

func sameInteractionOfferHealth(left, right interactionOfferHealthState) bool {
	return left.LastSuccessAt.Valid == right.LastSuccessAt.Valid &&
		(!left.LastSuccessAt.Valid || left.LastSuccessAt.Int64 == right.LastSuccessAt.Int64) &&
		left.LastFailureAt.Valid == right.LastFailureAt.Valid &&
		(!left.LastFailureAt.Valid || left.LastFailureAt.Int64 == right.LastFailureAt.Int64) &&
		left.ConsecutiveFailures == right.ConsecutiveFailures
}

func nullableNullInt64(value sql.NullInt64) any {
	if !value.Valid {
		return nil
	}
	return value.Int64
}

func enqueueInteractionEffect(
	ctx context.Context,
	tx *sql.Tx,
	event normalizedInteraction,
	stateApplied bool,
	receivedAt time.Time,
) error {
	tasteChanged := interactionTasteChanged(event.EventType, stateApplied)
	hasHealthEffect := interactionEventHasHealthEffect(event.InteractionEvent)
	if !tasteChanged && !hasHealthEffect {
		return nil
	}
	healthStatus := interactionEffectHealthNone
	if hasHealthEffect {
		healthStatus = interactionEffectHealthPending
	}
	result, err := tx.ExecContext(ctx, `
		INSERT INTO interaction_effects(
			profile_id, event_id, taste_changed, health_status, created_at, updated_at
		) VALUES(?, ?, ?, ?, ?, ?)
		ON CONFLICT(profile_id, event_id) DO NOTHING
	`, event.ProfileID, event.EventID, boolInt(tasteChanged), healthStatus,
		receivedAt.UnixMilli(), receivedAt.UnixMilli())
	if err != nil {
		return err
	}
	inserted, err := result.RowsAffected()
	if err != nil {
		return err
	}
	input := interactionEffectJobInput{ProfileID: event.ProfileID, EventID: event.EventID}
	job, jobInserted, err := enqueueWorkflowJob(ctx, tx, EnqueueWorkflowJob{
		JobType: InteractionEffectWorkflowJobType, Source: InteractionEffectWorkflowSource,
		DedupKey: "profile:" + event.ProfileID + ":event:" + event.EventID,
		Input:    input, AlgorithmVersion: interactionEffectAlgorithmVersion,
		RunAfter: receivedAt, MaxAttempts: interactionEffectMaximumAttempts,
	}, receivedAt)
	if err != nil {
		return err
	}
	if inserted != 1 || !jobInserted || job.State != WorkflowJobPending {
		return errors.New("new interaction effect did not create exactly one pending workflow job")
	}
	return nil
}

func interactionTasteChanged(eventType InteractionEventType, stateApplied bool) bool {
	switch eventType {
	case InteractionDetailsOpen, InteractionSearchSelection, InteractionQualifiedPlay,
		InteractionProgress, InteractionCompletion:
		return true
	case InteractionFavorite, InteractionMoreLikeThis, InteractionNotInterested,
		InteractionUndoFeedback, InteractionAlreadyWatched,
		InteractionLovedIt, InteractionLikedIt, InteractionNotMyThing, InteractionClearRating:
		return stateApplied
	default:
		return false
	}
}

func interactionEventHasHealthEffect(event InteractionEvent) bool {
	if event.OfferID == "" {
		return false
	}
	switch event.EventType {
	case InteractionQualifiedPlay, InteractionCompletion, InteractionPlaybackFailure:
		return true
	default:
		return false
	}
}

func interactionEffectMatchesImmutableEvent(effect interactionEffectRecord) bool {
	return effect.TasteChanged || interactionHealthOutcome(effect) != ""
}

func interactionHealthOutcome(effect interactionEffectRecord) string {
	if effect.OfferID == "" {
		return ""
	}
	switch effect.EventType {
	case InteractionQualifiedPlay, InteractionCompletion:
		return "SUCCESS"
	case InteractionPlaybackFailure:
		return "FAILURE"
	default:
		return ""
	}
}

func interactionEffectDirtyReason(effect interactionEffectRecord) string {
	switch {
	case effect.TasteChanged && effect.HealthChanged:
		return interactionEffectDirtyTasteAndHealth
	case effect.TasteChanged:
		return interactionEffectDirtyTaste
	case effect.HealthChanged:
		return interactionEffectDirtyAvailability
	default:
		return ""
	}
}

type interactionEffectQueryer interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

func loadInteractionEffect(
	ctx context.Context,
	queryer interactionEffectQueryer,
	input interactionEffectJobInput,
) (interactionEffectRecord, error) {
	var effect interactionEffectRecord
	var eventType string
	var eventAt int64
	var tasteChanged, healthChanged int
	var dirtyAppliedAt sql.NullInt64
	err := queryer.QueryRowContext(ctx, `
		SELECT effects.profile_id, effects.event_id, events.event_type, events.offer_id,
			events.event_at, effects.taste_changed, effects.health_status,
			effects.health_changed, effects.dirty_applied_at
		FROM interaction_effects effects
		JOIN interaction_events events
			ON events.profile_id=effects.profile_id AND events.event_id=effects.event_id
		WHERE effects.profile_id=? AND effects.event_id=?
	`, input.ProfileID, input.EventID).Scan(
		&effect.ProfileID, &effect.EventID, &eventType, &effect.OfferID, &eventAt,
		&tasteChanged, &effect.HealthStatus, &healthChanged, &dirtyAppliedAt,
	)
	if err != nil {
		return interactionEffectRecord{}, err
	}
	effect.EventType = InteractionEventType(eventType)
	effect.EventAt = time.UnixMilli(eventAt).UTC()
	effect.TasteChanged = intBool(tasteChanged)
	effect.HealthChanged = intBool(healthChanged)
	if dirtyAppliedAt.Valid {
		value := time.UnixMilli(dirtyAppliedAt.Int64).UTC()
		effect.DirtyAppliedAt = &value
	}
	return effect, nil
}

func decodeInteractionEffectJobInput(payload json.RawMessage) (interactionEffectJobInput, error) {
	var input interactionEffectJobInput
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&input); err != nil {
		return interactionEffectJobInput{}, err
	}
	if err := decoder.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		return interactionEffectJobInput{}, errors.New("interaction effect input must contain one JSON value")
	}
	input.ProfileID = strings.TrimSpace(input.ProfileID)
	input.EventID = strings.TrimSpace(input.EventID)
	if err := validateInteractionIdentifier("profile_id", input.ProfileID, 64, true); err != nil {
		return interactionEffectJobInput{}, err
	}
	if err := validateInteractionIdentifier(
		"event_id", input.EventID, maximumInteractionEventIDLength, true,
	); err != nil {
		return interactionEffectJobInput{}, err
	}
	return input, nil
}

func retryInteractionEffectFailure(category, message string) *WorkflowFailure {
	return &WorkflowFailure{Category: category, Message: message, RetryAfter: time.Second}
}

func permanentInteractionEffectFailure(category, message string) *WorkflowFailure {
	return &WorkflowFailure{Category: category, Message: message, Permanent: true}
}
