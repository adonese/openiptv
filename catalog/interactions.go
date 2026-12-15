package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"slices"
	"strings"
	"time"
	"unicode/utf8"
)

const (
	defaultProfileID                = "default"
	maximumInteractionBatchSize     = 50
	maximumInteractionEventIDLength = 128
	maximumInteractionIdentifier    = 256
	maximumInteractionClockSkew     = 5 * time.Minute
	maximumInteractionAge           = 365 * 24 * time.Hour
	maximumInteractionPlaybackMS    = int64((30 * 24 * time.Hour) / time.Millisecond)
	maximumInteractionEngagedMS     = int64((7 * 24 * time.Hour) / time.Millisecond)
)

var (
	ErrInvalidInteraction         = errors.New("invalid interaction")
	ErrInteractionEventConflict   = errors.New("event_id was already used for a different interaction")
	ErrInteractionProfileNotFound = errors.New("profile not found")
	ErrInteractionUndoTarget      = errors.New("undo_event_id does not identify reversible feedback in this profile")
	interactionIdentifier         = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:~-]*$`)
)

const (
	interactionSubjectWork  = "WORK"
	interactionSubjectMedia = "MEDIA"
	interactionSubjectOffer = "OFFER"
)

type Profile struct {
	ID        string    `json:"id"`
	Name      string    `json:"name"`
	CreatedAt time.Time `json:"created_at"`
	UpdatedAt time.Time `json:"updated_at"`
}

type InteractionEventType string

const (
	InteractionRecommendationExposure InteractionEventType = "recommendation_exposure"
	InteractionDetailsOpen            InteractionEventType = "details_open"
	InteractionSearchSelection        InteractionEventType = "search_selection"
	InteractionPlaybackStart          InteractionEventType = "playback_start"
	InteractionQualifiedPlay          InteractionEventType = "qualified_play"
	InteractionProgress               InteractionEventType = "progress"
	InteractionCompletion             InteractionEventType = "completion"
	InteractionPlaybackFailure        InteractionEventType = "playback_failure"
	InteractionFavorite               InteractionEventType = "favorite"
	InteractionMoreLikeThis           InteractionEventType = "more_like_this"
	InteractionNotInterested          InteractionEventType = "not_interested"
	InteractionUndoFeedback           InteractionEventType = "undo_feedback"
	InteractionRemoveContinueWatching InteractionEventType = "remove_continue_watching"
	InteractionAlreadyWatched         InteractionEventType = "already_watched"
	InteractionLovedIt                InteractionEventType = "loved_it"
	InteractionLikedIt                InteractionEventType = "liked_it"
	InteractionNotMyThing             InteractionEventType = "not_my_thing"
	InteractionClearRating            InteractionEventType = "clear_rating"
)

// Where a viewer gave a content rating, so the recommender can weigh, say, a
// verdict given mid-watch on the pause screen apart from one given after the
// end or in Details. Absent means unknown (older clients and the Android app).
var contentRatingSurfaces = []string{"details", "player_pause", "player_end"}

type InteractionEvent struct {
	EventID           string               `json:"event_id"`
	ProfileID         string               `json:"profile_id,omitempty"`
	InstallationID    string               `json:"installation_id"`
	SessionID         string               `json:"session_id"`
	CanonicalWorkID   string               `json:"canonical_work_id,omitempty"`
	OfferID           string               `json:"offer_id,omitempty"`
	MediaID           string               `json:"media_id,omitempty"`
	ItemID            string               `json:"item_id,omitempty"`
	DeliveryID        string               `json:"delivery_id,omitempty"`
	SnapshotID        string               `json:"snapshot_id,omitempty"`
	ModelVersion      string               `json:"model_version,omitempty"`
	SectionID         string               `json:"section_id,omitempty"`
	RowIndex          *int                 `json:"row_index,omitempty"`
	Rank              *int                 `json:"rank,omitempty"`
	EventType         InteractionEventType `json:"event_type"`
	EventAt           time.Time            `json:"event_at"`
	PositionMS        *int64               `json:"position_ms,omitempty"`
	DurationMS        *int64               `json:"duration_ms,omitempty"`
	EngagedMS         *int64               `json:"engaged_ms,omitempty"`
	FailureCategory   string               `json:"failure_category,omitempty"`
	FailureCode       string               `json:"failure_code,omitempty"`
	FailureHTTPStatus *int                 `json:"failure_http_status,omitempty"`
	UndoEventID       string               `json:"undo_event_id,omitempty"`
	Surface           string               `json:"surface,omitempty"`
}

type InteractionBatchRequest struct {
	ProfileID string             `json:"profile_id"`
	Events    []InteractionEvent `json:"events"`
}

type InteractionResult struct {
	EventID          string    `json:"event_id"`
	Stored           bool      `json:"stored"`
	Duplicate        bool      `json:"duplicate"`
	StateApplied     bool      `json:"state_applied"`
	CanonicalEventAt time.Time `json:"canonical_event_at"`
}

type InteractionBatchResponse struct {
	ProfileID string              `json:"profile_id"`
	Results   []InteractionResult `json:"results"`
}

type RecommendationFeedback struct {
	ProfileID       string    `json:"profile_id"`
	SubjectType     string    `json:"subject_type"`
	SubjectID       string    `json:"subject_id"`
	FeedbackType    string    `json:"feedback_type"`
	Active          bool      `json:"active"`
	CanonicalWorkID string    `json:"canonical_work_id,omitempty"`
	OfferID         string    `json:"offer_id,omitempty"`
	MediaID         string    `json:"media_id,omitempty"`
	EventAt         time.Time `json:"event_at"`
	SourceEventID   string    `json:"source_event_id"`
	UpdatedAt       time.Time `json:"updated_at"`
	Revision        int64     `json:"revision"`
}

type normalizedInteraction struct {
	InteractionEvent
	SubjectType   string
	SubjectID     string
	ClientEventAt time.Time
	PayloadHash   string
}

func (s *Store) DefaultProfile(ctx context.Context) (Profile, error) {
	return profileByID(ctx, s.db, defaultProfileID)
}

func profileByID(ctx context.Context, queryer interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}, profileID string) (Profile, error) {
	var profile Profile
	var createdAt, updatedAt int64
	err := queryer.QueryRowContext(ctx, `
		SELECT id, name, created_at, updated_at FROM profiles WHERE id=?
	`, profileID).Scan(&profile.ID, &profile.Name, &createdAt, &updatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return Profile{}, ErrInteractionProfileNotFound
	}
	if err != nil {
		return Profile{}, err
	}
	profile.CreatedAt = time.UnixMilli(createdAt).UTC()
	profile.UpdatedAt = time.UnixMilli(updatedAt).UTC()
	return profile, nil
}

func (s *Store) RecordInteractionBatch(ctx context.Context, request InteractionBatchRequest) (InteractionBatchResponse, error) {
	profileID := strings.TrimSpace(request.ProfileID)
	if profileID == "" {
		profileID = defaultProfileID
	}
	if err := validateInteractionIdentifier("profile_id", profileID, 64, true); err != nil {
		return InteractionBatchResponse{}, err
	}
	if len(request.Events) == 0 || len(request.Events) > maximumInteractionBatchSize {
		return InteractionBatchResponse{}, invalidInteractionf(
			"events must contain between 1 and %d items", maximumInteractionBatchSize,
		)
	}
	if _, err := profileByID(ctx, s.db, profileID); err != nil {
		return InteractionBatchResponse{}, err
	}

	receivedAt := time.Now().UTC().Truncate(time.Millisecond)
	normalized := make([]normalizedInteraction, len(request.Events))
	// An outbox may resend an event inside the batch that carries it. The repeat
	// is the same retry as one in a later batch: a duplicate of the first copy,
	// or a conflict when the event ID now describes different data.
	firstIndexByEventID := make(map[string]int, len(request.Events))
	repeatOf := make([]int, len(request.Events))
	for index := range request.Events {
		event, err := normalizeInteraction(request.Events[index], profileID, receivedAt)
		if err != nil {
			return InteractionBatchResponse{}, fmt.Errorf("events[%d]: %w", index, err)
		}
		repeatOf[index] = -1
		if first, repeated := firstIndexByEventID[event.EventID]; repeated {
			if normalized[first].PayloadHash != event.PayloadHash {
				return InteractionBatchResponse{}, fmt.Errorf("events[%d]: %w", index, ErrInteractionEventConflict)
			}
			repeatOf[index] = first
		} else {
			firstIndexByEventID[event.EventID] = index
		}
		normalized[index] = event
	}

	response := InteractionBatchResponse{
		ProfileID: profileID,
		Results:   make([]InteractionResult, 0, len(normalized)),
	}
	err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		for index, event := range normalized {
			if first := repeatOf[index]; first >= 0 {
				response.Results = append(response.Results, InteractionResult{
					EventID: event.EventID, Duplicate: true,
					CanonicalEventAt: response.Results[first].CanonicalEventAt,
				})
				continue
			}
			result, err := insertInteraction(ctx, tx, event, receivedAt)
			if err != nil {
				return err
			}
			response.Results = append(response.Results, result)
		}
		return nil
	})
	if err != nil {
		return InteractionBatchResponse{}, err
	}
	return response, nil
}

func normalizeInteraction(input InteractionEvent, profileID string, receivedAt time.Time) (normalizedInteraction, error) {
	input.EventID = strings.TrimSpace(input.EventID)
	input.ProfileID = strings.TrimSpace(input.ProfileID)
	if input.ProfileID == "" {
		input.ProfileID = profileID
	}
	if input.ProfileID != profileID {
		return normalizedInteraction{}, invalidInteractionf("event profile_id must match batch profile_id")
	}
	input.InstallationID = strings.TrimSpace(input.InstallationID)
	input.SessionID = strings.TrimSpace(input.SessionID)
	input.CanonicalWorkID = strings.TrimSpace(input.CanonicalWorkID)
	input.OfferID = strings.TrimSpace(input.OfferID)
	input.MediaID = strings.TrimSpace(input.MediaID)
	input.ItemID = strings.TrimSpace(input.ItemID)
	input.DeliveryID = strings.TrimSpace(input.DeliveryID)
	input.SnapshotID = strings.TrimSpace(input.SnapshotID)
	input.ModelVersion = strings.TrimSpace(input.ModelVersion)
	input.SectionID = strings.TrimSpace(input.SectionID)
	input.EventType = InteractionEventType(strings.ToLower(strings.TrimSpace(string(input.EventType))))
	input.FailureCategory = strings.TrimSpace(input.FailureCategory)
	input.FailureCode = strings.TrimSpace(input.FailureCode)
	input.UndoEventID = strings.TrimSpace(input.UndoEventID)
	input.Surface = strings.TrimSpace(input.Surface)

	identifiers := []struct {
		name     string
		value    string
		maximum  int
		required bool
	}{
		{"event_id", input.EventID, maximumInteractionEventIDLength, true},
		{"profile_id", input.ProfileID, 64, true},
		{"installation_id", input.InstallationID, 128, true},
		{"session_id", input.SessionID, 128, true},
		{"canonical_work_id", input.CanonicalWorkID, maximumInteractionIdentifier, false},
		{"offer_id", input.OfferID, maximumInteractionIdentifier, false},
		{"media_id", input.MediaID, maximumInteractionIdentifier, false},
		{"item_id", input.ItemID, 128, false},
		{"delivery_id", input.DeliveryID, 128, false},
		{"snapshot_id", input.SnapshotID, 128, false},
		{"model_version", input.ModelVersion, 128, false},
		{"section_id", input.SectionID, 128, false},
		{"failure_category", input.FailureCategory, 64, false},
		{"failure_code", input.FailureCode, 64, false},
		{"undo_event_id", input.UndoEventID, maximumInteractionEventIDLength, false},
	}
	for _, identifier := range identifiers {
		if err := validateInteractionIdentifier(
			identifier.name, identifier.value, identifier.maximum, identifier.required,
		); err != nil {
			return normalizedInteraction{}, err
		}
	}
	if !validInteractionEventType(input.EventType) {
		return normalizedInteraction{}, invalidInteractionf("invalid event_type")
	}
	if input.EventAt.IsZero() {
		return normalizedInteraction{}, invalidInteractionf("event_at is required")
	}
	clientEventAt := input.EventAt.UTC().Truncate(time.Millisecond)
	input.EventAt = clientEventAt
	if input.EventAt.After(receivedAt.Add(maximumInteractionClockSkew)) {
		input.EventAt = receivedAt
	}
	if input.EventAt.Before(receivedAt.Add(-maximumInteractionAge)) {
		return normalizedInteraction{}, invalidInteractionf("event_at is too old")
	}
	if err := validateInteractionNumber("row_index", input.RowIndex, 0, 1000); err != nil {
		return normalizedInteraction{}, err
	}
	if err := validateInteractionNumber("rank", input.Rank, 0, 1000); err != nil {
		return normalizedInteraction{}, err
	}
	if err := validateInteractionInt64("position_ms", input.PositionMS, 0, maximumInteractionPlaybackMS); err != nil {
		return normalizedInteraction{}, err
	}
	if err := validateInteractionInt64("duration_ms", input.DurationMS, 0, maximumInteractionPlaybackMS); err != nil {
		return normalizedInteraction{}, err
	}
	if err := validateInteractionInt64("engaged_ms", input.EngagedMS, 0, maximumInteractionEngagedMS); err != nil {
		return normalizedInteraction{}, err
	}
	if input.PositionMS != nil && input.DurationMS != nil && *input.DurationMS > 0 && *input.PositionMS > *input.DurationMS {
		return normalizedInteraction{}, invalidInteractionf("position_ms must not exceed duration_ms")
	}
	if input.FailureHTTPStatus != nil && (*input.FailureHTTPStatus < 100 || *input.FailureHTTPStatus > 599) {
		return normalizedInteraction{}, invalidInteractionf("failure_http_status must be between 100 and 599")
	}

	subjectType, subjectID := interactionSubject(input)
	hasPlayableTarget := input.MediaID != "" || input.OfferID != ""
	switch input.EventType {
	case InteractionRecommendationExposure:
		if input.DeliveryID == "" || input.ItemID == "" || subjectID == "" {
			return normalizedInteraction{}, invalidInteractionf(
				"recommendation_exposure requires delivery_id, item_id, and a content target",
			)
		}
	case InteractionDetailsOpen, InteractionSearchSelection:
		if subjectID == "" {
			return normalizedInteraction{}, invalidInteractionf("%s requires a content target", input.EventType)
		}
	case InteractionPlaybackStart, InteractionRemoveContinueWatching:
		if !hasPlayableTarget {
			return normalizedInteraction{}, invalidInteractionf("%s requires media_id or offer_id", input.EventType)
		}
	case InteractionQualifiedPlay:
		if !hasPlayableTarget || input.EngagedMS == nil || *input.EngagedMS == 0 {
			return normalizedInteraction{}, invalidInteractionf(
				"qualified_play requires media_id or offer_id and positive engaged_ms",
			)
		}
	case InteractionProgress:
		if !hasPlayableTarget || input.PositionMS == nil || input.DurationMS == nil || *input.DurationMS == 0 {
			return normalizedInteraction{}, invalidInteractionf(
				"progress requires media_id or offer_id, position_ms, and positive duration_ms",
			)
		}
	case InteractionCompletion:
		if !hasPlayableTarget || input.DurationMS == nil || *input.DurationMS == 0 {
			return normalizedInteraction{}, invalidInteractionf(
				"completion requires media_id or offer_id and positive duration_ms",
			)
		}
	case InteractionPlaybackFailure:
		if !hasPlayableTarget || input.FailureCategory == "" {
			return normalizedInteraction{}, invalidInteractionf(
				"playback_failure requires media_id or offer_id and failure_category",
			)
		}
	case InteractionFavorite, InteractionMoreLikeThis, InteractionNotInterested, InteractionAlreadyWatched,
		InteractionLovedIt, InteractionLikedIt, InteractionNotMyThing, InteractionClearRating:
		if subjectID == "" {
			return normalizedInteraction{}, invalidInteractionf("%s requires a content target", input.EventType)
		}
	case InteractionUndoFeedback:
		if input.UndoEventID == "" || input.UndoEventID == input.EventID {
			return normalizedInteraction{}, invalidInteractionf("undo_feedback requires a different undo_event_id")
		}
	}

	if input.EventType != InteractionPlaybackFailure &&
		(input.FailureCategory != "" || input.FailureCode != "" || input.FailureHTTPStatus != nil) {
		return normalizedInteraction{}, invalidInteractionf("failure context is allowed only for playback_failure")
	}
	if input.EventType != InteractionUndoFeedback && input.UndoEventID != "" {
		return normalizedInteraction{}, invalidInteractionf("undo_event_id is allowed only for undo_feedback")
	}
	if input.Surface != "" && !isContentRating(input.EventType) {
		return normalizedInteraction{}, invalidInteractionf("surface is allowed only for content ratings")
	}
	if input.Surface != "" && !slices.Contains(contentRatingSurfaces, input.Surface) {
		return normalizedInteraction{}, invalidInteractionf("invalid surface")
	}
	if !interactionAllowsPlaybackMeasurements(input.EventType) &&
		(input.PositionMS != nil || input.DurationMS != nil || input.EngagedMS != nil) {
		return normalizedInteraction{}, invalidInteractionf(
			"playback measurements are not allowed for %s", input.EventType,
		)
	}

	hashEvent := input
	hashEvent.EventAt = clientEventAt
	payload, err := json.Marshal(hashEvent)
	if err != nil {
		return normalizedInteraction{}, err
	}
	hash := sha256.Sum256(payload)
	return normalizedInteraction{
		InteractionEvent: input,
		SubjectType:      subjectType,
		SubjectID:        subjectID,
		ClientEventAt:    clientEventAt,
		PayloadHash:      hex.EncodeToString(hash[:]),
	}, nil
}

func insertInteraction(ctx context.Context, tx *sql.Tx, event normalizedInteraction, receivedAt time.Time) (InteractionResult, error) {
	result, err := tx.ExecContext(ctx, `
		INSERT INTO interaction_events(
			profile_id, event_id, installation_id, session_id, canonical_work_id, offer_id,
			media_id, subject_type, subject_id, item_id, delivery_id, snapshot_id,
			model_version, section_id, row_index, rank, event_type, event_at, client_event_at,
			received_at, payload_hash, position_ms, duration_ms, engaged_ms, failure_category,
			failure_code, failure_http_status, undo_event_id, surface
		) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(profile_id, event_id) DO NOTHING
	`, event.ProfileID, event.EventID, event.InstallationID, event.SessionID,
		event.CanonicalWorkID, event.OfferID, event.MediaID, event.SubjectType, event.SubjectID,
		event.ItemID, event.DeliveryID, event.SnapshotID, event.ModelVersion, event.SectionID,
		nullableInt(event.RowIndex), nullableInt(event.Rank), event.EventType, event.EventAt.UnixMilli(),
		event.ClientEventAt.UnixMilli(), receivedAt.UnixMilli(), event.PayloadHash,
		nullableInt64Pointer(event.PositionMS), nullableInt64Pointer(event.DurationMS),
		nullableInt64Pointer(event.EngagedMS), event.FailureCategory, event.FailureCode,
		nullableInt(event.FailureHTTPStatus), event.UndoEventID, event.Surface)
	if err != nil {
		if strings.Contains(strings.ToLower(err.Error()), "foreign key constraint") {
			return InteractionResult{}, ErrInteractionProfileNotFound
		}
		return InteractionResult{}, err
	}
	inserted, err := result.RowsAffected()
	if err != nil {
		return InteractionResult{}, err
	}
	if inserted == 0 {
		var storedHash string
		var eventAt int64
		if err := tx.QueryRowContext(ctx, `
			SELECT payload_hash, event_at
			FROM interaction_events
			WHERE profile_id=? AND event_id=?
		`, event.ProfileID, event.EventID).Scan(&storedHash, &eventAt); err != nil {
			return InteractionResult{}, err
		}
		if storedHash != event.PayloadHash {
			return InteractionResult{}, ErrInteractionEventConflict
		}
		return InteractionResult{
			EventID: event.EventID, Duplicate: true,
			CanonicalEventAt: time.UnixMilli(eventAt).UTC(),
		}, nil
	}

	stateApplied := false
	switch {
	case isContentRating(event.EventType):
		stateApplied, err = applyContentRating(ctx, tx, event, receivedAt)
		if err != nil {
			return InteractionResult{}, err
		}
	case event.EventType == InteractionRecommendationExposure:
		exposure, err := tx.ExecContext(ctx, `
			INSERT INTO recommendation_exposures(
				profile_id, session_id, delivery_id, item_id, event_id, exposed_at
			) VALUES(?, ?, ?, ?, ?, ?)
			ON CONFLICT(profile_id, session_id, delivery_id, item_id) DO NOTHING
		`, event.ProfileID, event.SessionID, event.DeliveryID, event.ItemID,
			event.EventID, event.EventAt.UnixMilli())
		if err != nil {
			return InteractionResult{}, err
		}
		stateApplied, err = sqlResultChanged(exposure)
		if err != nil {
			return InteractionResult{}, err
		}
	case feedbackTypeForInteraction(event.EventType) != "":
		stateApplied, err = applyInteractionFeedback(ctx, tx, event, receivedAt)
		if err != nil {
			return InteractionResult{}, err
		}
	case event.EventType == InteractionUndoFeedback:
		stateApplied, err = applyInteractionUndo(ctx, tx, event, receivedAt)
		if err != nil {
			return InteractionResult{}, err
		}
	}
	if err := enqueueInteractionEffect(ctx, tx, event, stateApplied, receivedAt); err != nil {
		return InteractionResult{}, err
	}
	return InteractionResult{
		EventID: event.EventID, Stored: true, StateApplied: stateApplied,
		CanonicalEventAt: event.EventAt,
	}, nil
}

func applyInteractionFeedback(ctx context.Context, tx *sql.Tx, event normalizedInteraction, receivedAt time.Time) (bool, error) {
	result, err := tx.ExecContext(ctx, `
		INSERT INTO recommendation_feedback(
			profile_id, subject_type, subject_id, feedback_type, active, canonical_work_id,
			offer_id, media_id, event_at, source_event_id, updated_at, revision
		) VALUES(?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, 1)
		ON CONFLICT(profile_id, subject_type, subject_id, feedback_type) DO UPDATE SET
			active=1,
			canonical_work_id=excluded.canonical_work_id,
			offer_id=excluded.offer_id,
			media_id=excluded.media_id,
			event_at=excluded.event_at,
			source_event_id=excluded.source_event_id,
			updated_at=excluded.updated_at,
			revision=recommendation_feedback.revision+1
		WHERE excluded.event_at > recommendation_feedback.event_at
			OR (excluded.event_at = recommendation_feedback.event_at
				AND excluded.source_event_id > recommendation_feedback.source_event_id)
	`, event.ProfileID, event.SubjectType, event.SubjectID, feedbackTypeForInteraction(event.EventType),
		event.CanonicalWorkID, event.OfferID, event.MediaID, event.EventAt.UnixMilli(),
		event.EventID, receivedAt.UnixMilli())
	if err != nil {
		return false, err
	}
	return sqlResultChanged(result)
}

func applyInteractionUndo(ctx context.Context, tx *sql.Tx, event normalizedInteraction, receivedAt time.Time) (bool, error) {
	var targetEventType InteractionEventType
	var canonicalWorkID, offerID, mediaID string
	err := tx.QueryRowContext(ctx, `
		SELECT event_type, canonical_work_id, offer_id, media_id
		FROM interaction_events
		WHERE profile_id=? AND event_id=?
	`, event.ProfileID, event.UndoEventID).Scan(
		&targetEventType, &canonicalWorkID, &offerID, &mediaID,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return false, ErrInteractionUndoTarget
	}
	if err != nil {
		return false, err
	}
	feedbackType := feedbackTypeForInteraction(targetEventType)
	if feedbackType == "" {
		return false, ErrInteractionUndoTarget
	}
	target := InteractionEvent{
		CanonicalWorkID: canonicalWorkID,
		OfferID:         offerID,
		MediaID:         mediaID,
	}
	subjectType, subjectID := interactionSubject(target)
	if subjectID == "" {
		return false, ErrInteractionUndoTarget
	}
	if event.SubjectID != "" && (event.SubjectType != subjectType || event.SubjectID != subjectID) {
		return false, ErrInteractionUndoTarget
	}
	result, err := tx.ExecContext(ctx, `
		UPDATE recommendation_feedback
		SET active=0,
			event_at=?,
			source_event_id=?,
			updated_at=?,
			revision=revision+1
		WHERE profile_id=? AND subject_type=? AND subject_id=? AND feedback_type=?
			AND active=1 AND source_event_id=?
			AND (? > event_at OR (? = event_at AND ? > source_event_id))
	`, event.EventAt.UnixMilli(), event.EventID, receivedAt.UnixMilli(), event.ProfileID,
		subjectType, subjectID, feedbackType, event.UndoEventID, event.EventAt.UnixMilli(),
		event.EventAt.UnixMilli(), event.EventID)
	if err != nil {
		return false, err
	}
	return sqlResultChanged(result)
}

func (s *Store) RecommendationFeedback(
	ctx context.Context,
	profileID, subjectType, subjectID, feedbackType string,
) (RecommendationFeedback, error) {
	profileID = strings.TrimSpace(profileID)
	if profileID == "" {
		profileID = defaultProfileID
	}
	var feedback RecommendationFeedback
	var active int
	var eventAt, updatedAt int64
	err := s.db.QueryRowContext(ctx, `
		SELECT profile_id, subject_type, subject_id, feedback_type, active,
			canonical_work_id, offer_id, media_id, event_at, source_event_id, updated_at, revision
		FROM recommendation_feedback
		WHERE profile_id=? AND subject_type=? AND subject_id=? AND feedback_type=?
	`, profileID, strings.TrimSpace(subjectType), strings.TrimSpace(subjectID),
		strings.TrimSpace(feedbackType)).Scan(
		&feedback.ProfileID, &feedback.SubjectType, &feedback.SubjectID, &feedback.FeedbackType,
		&active, &feedback.CanonicalWorkID, &feedback.OfferID, &feedback.MediaID, &eventAt,
		&feedback.SourceEventID, &updatedAt, &feedback.Revision,
	)
	if err != nil {
		return RecommendationFeedback{}, err
	}
	feedback.Active = intBool(active)
	feedback.EventAt = time.UnixMilli(eventAt).UTC()
	feedback.UpdatedAt = time.UnixMilli(updatedAt).UTC()
	return feedback, nil
}

func (s *Store) InteractionCounts(ctx context.Context) (map[string]int64, error) {
	counts := map[string]int64{
		"profiles":            0,
		"events":              0,
		"exposures":           0,
		"active_feedback":     0,
		"active_suppressions": 0,
		"rating_loves":        0,
		"rating_likes":        0,
		"rating_dislikes":     0,
		"rating_clears":       0,
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT 'profiles', COUNT(*) FROM profiles
		UNION ALL SELECT 'events', COUNT(*) FROM interaction_events
		UNION ALL SELECT 'exposures', COUNT(*) FROM recommendation_exposures
		UNION ALL SELECT 'active_feedback', COUNT(*) FROM recommendation_feedback WHERE active=1
		UNION ALL SELECT 'active_suppressions', COUNT(*) FROM recommendation_feedback
			WHERE active=1 AND feedback_type IN ('NOT_INTERESTED', 'ALREADY_WATCHED')
		UNION ALL SELECT 'rating_loves', COUNT(*) FROM recommendation_ratings WHERE rating='loved_it'
		UNION ALL SELECT 'rating_likes', COUNT(*) FROM recommendation_ratings WHERE rating='liked_it'
		UNION ALL SELECT 'rating_dislikes', COUNT(*) FROM recommendation_ratings WHERE rating='not_my_thing'
		UNION ALL SELECT 'rating_clears', COUNT(*) FROM recommendation_ratings WHERE rating='clear_rating'
	`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var name string
		var count int64
		if err := rows.Scan(&name, &count); err != nil {
			return nil, err
		}
		counts[name] = count
	}
	return counts, rows.Err()
}

func feedbackTypeForInteraction(eventType InteractionEventType) string {
	switch eventType {
	case InteractionNotInterested:
		return "NOT_INTERESTED"
	case InteractionMoreLikeThis:
		return "MORE_LIKE_THIS"
	case InteractionFavorite:
		return "FAVORITE"
	case InteractionAlreadyWatched:
		return "ALREADY_WATCHED"
	default:
		return ""
	}
}

func validInteractionEventType(eventType InteractionEventType) bool {
	switch eventType {
	case InteractionRecommendationExposure, InteractionDetailsOpen, InteractionSearchSelection, InteractionPlaybackStart,
		InteractionQualifiedPlay, InteractionProgress, InteractionCompletion, InteractionPlaybackFailure,
		InteractionFavorite, InteractionMoreLikeThis, InteractionNotInterested, InteractionUndoFeedback,
		InteractionRemoveContinueWatching, InteractionAlreadyWatched,
		InteractionLovedIt, InteractionLikedIt, InteractionNotMyThing, InteractionClearRating:
		return true
	default:
		return false
	}
}

func interactionAllowsPlaybackMeasurements(eventType InteractionEventType) bool {
	switch eventType {
	case InteractionQualifiedPlay, InteractionProgress, InteractionCompletion:
		return true
	default:
		return false
	}
}

func interactionSubject(event InteractionEvent) (string, string) {
	switch {
	case event.CanonicalWorkID != "":
		return interactionSubjectWork, event.CanonicalWorkID
	case event.MediaID != "":
		return interactionSubjectMedia, event.MediaID
	case event.OfferID != "":
		return interactionSubjectOffer, event.OfferID
	default:
		return "", ""
	}
}

func validateInteractionIdentifier(name, value string, maximum int, required bool) error {
	if value == "" {
		if required {
			return invalidInteractionf("%s is required", name)
		}
		return nil
	}
	if len(value) > maximum || !utf8.ValidString(value) || !interactionIdentifier.MatchString(value) {
		return invalidInteractionf(
			"%s contains invalid characters or exceeds %d bytes", name, maximum,
		)
	}
	lower := strings.ToLower(value)
	if interactionIdentifierLooksSensitive(lower) || strings.Contains(value, "://") ||
		redactURL(value) != value {
		return invalidInteractionf("%s contains sensitive data", name)
	}
	return nil
}

func interactionIdentifierLooksSensitive(lower string) bool {
	for _, marker := range []string{
		"bearer", "password", "passwd", "token", "secret", "apikey", "api-key", "api_key",
	} {
		if lower == marker || strings.HasPrefix(lower, marker+":") ||
			strings.HasPrefix(lower, marker+"-") || strings.HasPrefix(lower, marker+"_") {
			return true
		}
	}
	return false
}

func validateInteractionNumber(name string, value *int, minimum, maximum int) error {
	if value == nil {
		return nil
	}
	if *value < minimum || *value > maximum {
		return invalidInteractionf("%s must be between %d and %d", name, minimum, maximum)
	}
	return nil
}

func validateInteractionInt64(name string, value *int64, minimum, maximum int64) error {
	if value == nil {
		return nil
	}
	if *value < minimum || *value > maximum {
		return invalidInteractionf("%s must be between %d and %d", name, minimum, maximum)
	}
	return nil
}

func invalidInteractionf(format string, args ...any) error {
	return fmt.Errorf("%w: %s", ErrInvalidInteraction, fmt.Sprintf(format, args...))
}

func sqlResultChanged(result sql.Result) (bool, error) {
	changed, err := result.RowsAffected()
	return changed > 0, err
}

func nullableInt(value *int) any {
	if value == nil {
		return nil
	}
	return *value
}

func nullableInt64Pointer(value *int64) any {
	if value == nil {
		return nil
	}
	return *value
}
