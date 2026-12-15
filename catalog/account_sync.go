package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"
)

const (
	maximumAccountSyncBatchSize = 100

	accountSyncKindProgress            = "progress"
	accountSyncKindFavorite            = "favorite"
	accountSyncKindSubtitlePreference  = "subtitle_preference"
	accountSyncKindHiddenChannel       = "hidden_channel"
	accountSyncKindRecommendationEvent = "recommendation_event"
	accountSyncStatusPending           = "PENDING"
	accountSyncStatusAccepted          = "ACCEPTED"
)

var ErrAccountSyncEventConflict = errors.New("event_id was already used for a different sync mutation")

const accountSyncSchemaSQL = `
CREATE TABLE account_sync_events(
	subject_id TEXT NOT NULL,
	profile_id TEXT NOT NULL,
	event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
	mutation_kind TEXT NOT NULL CHECK(mutation_kind IN (
		'progress', 'favorite', 'subtitle_preference', 'recommendation_event'
	)),
	payload_hash TEXT NOT NULL CHECK(length(payload_hash) = 64),
	status TEXT NOT NULL CHECK(status IN ('PENDING', 'ACCEPTED')),
	state_applied INTEGER NOT NULL DEFAULT 0 CHECK(state_applied IN (0, 1)),
	received_at INTEGER NOT NULL,
	accepted_at INTEGER,
	PRIMARY KEY(subject_id, profile_id, event_id),
	FOREIGN KEY(subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
CREATE INDEX account_sync_events_status_received ON account_sync_events(
	status, received_at, subject_id, profile_id, event_id
);
`

const accountSyncDownSQL = `
DROP INDEX IF EXISTS account_sync_events_status_received;
DROP TABLE IF EXISTS account_sync_events;
`

type AccountSyncBatchRequest struct {
	Progress             []AccountProgressSyncMutation           `json:"progress,omitempty"`
	Favorites            []AccountFavoriteSyncMutation           `json:"favorites,omitempty"`
	SubtitlePreferences  []AccountSubtitlePreferenceSyncMutation `json:"subtitle_preferences,omitempty"`
	HiddenChannels       []AccountHiddenChannelSyncMutation      `json:"hidden_channels,omitempty"`
	RecommendationEvents []AccountSyncInteractionEvent           `json:"recommendation_events,omitempty"`
}

type AccountProgressSyncMutation struct {
	EventID    string    `json:"event_id"`
	MediaID    string    `json:"media_id"`
	Operation  string    `json:"operation"`
	PositionMS *int64    `json:"position_ms,omitempty"`
	DurationMS *int64    `json:"duration_ms,omitempty"`
	Completed  *bool     `json:"completed,omitempty"`
	PlayedAt   time.Time `json:"played_at"`
}

type AccountFavoriteSyncMutation struct {
	EventID        string    `json:"event_id"`
	MediaID        string    `json:"media_id"`
	Operation      string    `json:"operation"`
	InstallationID string    `json:"installation_id"`
	SessionID      string    `json:"session_id"`
	EventAt        time.Time `json:"event_at"`
}

type AccountSubtitlePreferenceSyncMutation struct {
	EventID   string             `json:"event_id"`
	MediaID   string             `json:"media_id"`
	Operation string             `json:"operation"`
	Selection *SubtitleSelection `json:"selection,omitempty"`
	DelayMS   *int64             `json:"delay_ms,omitempty"`
	ChangedAt time.Time          `json:"changed_at"`
}

type AccountHiddenChannelSyncMutation struct {
	EventID   string    `json:"event_id"`
	MediaID   string    `json:"media_id"`
	Operation string    `json:"operation"`
	ChangedAt time.Time `json:"changed_at"`
}

// AccountSyncInteractionEvent intentionally has no ProfileID field. Unknown
// fields are rejected by the strict batch decoder, so account scope cannot be
// supplied even as null or an empty string.
type AccountSyncInteractionEvent struct {
	EventID           string               `json:"event_id"`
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

func (event AccountSyncInteractionEvent) interactionEvent() InteractionEvent {
	return InteractionEvent{
		EventID: event.EventID, InstallationID: event.InstallationID,
		SessionID: event.SessionID, CanonicalWorkID: event.CanonicalWorkID,
		OfferID: event.OfferID, MediaID: event.MediaID, ItemID: event.ItemID,
		DeliveryID: event.DeliveryID, SnapshotID: event.SnapshotID,
		ModelVersion: event.ModelVersion, SectionID: event.SectionID,
		RowIndex: event.RowIndex, Rank: event.Rank, EventType: event.EventType,
		EventAt: event.EventAt, PositionMS: event.PositionMS,
		DurationMS: event.DurationMS, EngagedMS: event.EngagedMS,
		FailureCategory: event.FailureCategory, FailureCode: event.FailureCode,
		FailureHTTPStatus: event.FailureHTTPStatus, UndoEventID: event.UndoEventID,
		Surface: event.Surface,
	}
}

type AccountSyncMutationResult struct {
	EventID         string                `json:"event_id"`
	Kind            string                `json:"kind"`
	Accepted        bool                  `json:"accepted"`
	AlreadyAccepted bool                  `json:"already_accepted"`
	StateApplied    bool                  `json:"state_applied"`
	SourceOrigin    *PlaybackSourceOrigin `json:"source_origin,omitempty"`
	ExactWork       *ExactWorkContext     `json:"exact_work,omitempty"`
}

type AccountSyncBatchResponse struct {
	Results []AccountSyncMutationResult `json:"results"`
}

type accountSyncWorkItem struct {
	eventID     string
	kind        string
	payloadHash string
	apply       func(context.Context) (bool, error)
}

type accountSyncClaim struct {
	existed      bool
	accepted     bool
	stateApplied bool
}

func accountSyncPayloadHash(kind string, payload any) (string, error) {
	encoded, err := json.Marshal(struct {
		Kind    string `json:"kind"`
		Payload any    `json:"payload"`
	}{Kind: kind, Payload: payload})
	if err != nil {
		return "", err
	}
	hash := sha256.Sum256(encoded)
	return hex.EncodeToString(hash[:]), nil
}

func (s *Store) claimAccountSyncEvent(
	ctx context.Context,
	scope AccountScope,
	eventID string,
	kind string,
	payloadHash string,
) (accountSyncClaim, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return accountSyncClaim{}, err
	}
	now := time.Now().UTC().Truncate(time.Millisecond).UnixMilli()
	result, err := s.db.ExecContext(ctx, `
		INSERT INTO account_sync_events(
			subject_id, profile_id, event_id, mutation_kind, payload_hash,
			status, state_applied, received_at
		) VALUES(?, ?, ?, ?, ?, ?, 0, ?)
		ON CONFLICT(subject_id, profile_id, event_id) DO NOTHING
	`, scope.Subject, scope.ProfileID, eventID, kind, payloadHash, accountSyncStatusPending, now)
	if err != nil {
		return accountSyncClaim{}, err
	}
	inserted, err := result.RowsAffected()
	if err != nil {
		return accountSyncClaim{}, err
	}
	if inserted > 0 {
		return accountSyncClaim{}, nil
	}
	var storedKind, storedHash, status string
	var stateApplied int
	if err := s.db.QueryRowContext(ctx, `
		SELECT mutation_kind, payload_hash, status, state_applied
		FROM account_sync_events
		WHERE subject_id=? AND profile_id=? AND event_id=?
	`, scope.Subject, scope.ProfileID, eventID).Scan(
		&storedKind, &storedHash, &status, &stateApplied,
	); err != nil {
		return accountSyncClaim{}, err
	}
	if storedKind != kind || storedHash != payloadHash {
		return accountSyncClaim{}, ErrAccountSyncEventConflict
	}
	return accountSyncClaim{
		existed: true, accepted: status == accountSyncStatusAccepted,
		stateApplied: intBool(stateApplied),
	}, nil
}

func (s *Store) acceptAccountSyncEvent(
	ctx context.Context,
	scope AccountScope,
	eventID string,
	kind string,
	payloadHash string,
	stateApplied bool,
) (bool, error) {
	now := time.Now().UTC().Truncate(time.Millisecond).UnixMilli()
	result, err := s.db.ExecContext(ctx, `
		UPDATE account_sync_events
		SET status=?,
			state_applied=CASE WHEN state_applied=1 OR ?=1 THEN 1 ELSE 0 END,
			accepted_at=COALESCE(accepted_at, ?)
		WHERE subject_id=? AND profile_id=? AND event_id=?
			AND mutation_kind=? AND payload_hash=?
	`, accountSyncStatusAccepted, boolInt(stateApplied), now, scope.Subject, scope.ProfileID,
		eventID, kind, payloadHash)
	if err != nil {
		return false, err
	}
	updated, err := result.RowsAffected()
	if err != nil {
		return false, err
	}
	if updated != 1 {
		return false, sql.ErrNoRows
	}
	var storedApplied int
	if err := s.db.QueryRowContext(ctx, `
		SELECT state_applied FROM account_sync_events
		WHERE subject_id=? AND profile_id=? AND event_id=?
	`, scope.Subject, scope.ProfileID, eventID).Scan(&storedApplied); err != nil {
		return false, err
	}
	return intBool(storedApplied), nil
}

func normalizeSyncOperation(raw string, allowed ...string) (string, error) {
	operation := strings.ToUpper(strings.TrimSpace(raw))
	for _, candidate := range allowed {
		if operation == candidate {
			return operation, nil
		}
	}
	return "", fmt.Errorf("operation must be %s", strings.Join(allowed, " or "))
}
