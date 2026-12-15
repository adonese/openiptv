package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"time"
)

const (
	hiddenChannelOperationUpsert = "UPSERT"
	hiddenChannelOperationRemove = "REMOVE"
)

var (
	ErrInvalidHiddenChannel              = errors.New("invalid hidden channel mutation")
	ErrHiddenChannelMediaNotFound        = errors.New("hidden channel media not found")
	ErrHiddenChannelStateNotFound        = errors.New("hidden channel state not found")
	ErrHiddenChannelEventConflict        = errors.New("event_id was already used for a different hidden channel mutation")
	ErrUnsupportedHiddenChannelMediaType = errors.New("only LIVE media can be hidden")
)

// accountHiddenChannelSchemaSQL is the additive SQLite test/development
// migration. Production PostgreSQL uses migrations/postgres/main/000012_*.
// The account_sync_events rebuild expands its immutable SQLite CHECK without
// changing the checksum of the already-shipped v17 migration.
const accountHiddenChannelSchemaSQL = `
CREATE TABLE account_hidden_channels(
	subject_id TEXT NOT NULL,
	profile_id TEXT NOT NULL,
	media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 512),
	hidden INTEGER NOT NULL CHECK(hidden IN (0, 1)),
	changed_at INTEGER NOT NULL,
	event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
	updated_at INTEGER NOT NULL,
	revision INTEGER NOT NULL DEFAULT 1 CHECK(revision > 0),
	PRIMARY KEY(subject_id, profile_id, media_id),
	FOREIGN KEY(subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
CREATE TABLE account_hidden_channel_events(
	subject_id TEXT NOT NULL,
	profile_id TEXT NOT NULL,
	event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
	media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 512),
	operation TEXT NOT NULL CHECK(operation IN ('UPSERT', 'REMOVE')),
	changed_at INTEGER NOT NULL,
	client_changed_at INTEGER NOT NULL,
	received_at INTEGER NOT NULL,
	PRIMARY KEY(subject_id, profile_id, event_id),
	FOREIGN KEY(subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
CREATE INDEX account_hidden_channels_list ON account_hidden_channels(
	subject_id, profile_id, changed_at DESC, event_id DESC, media_id
);
CREATE INDEX account_hidden_channel_events_received ON account_hidden_channel_events(
	subject_id, profile_id, received_at, event_id
);

DROP INDEX account_sync_events_status_received;
ALTER TABLE account_sync_events RENAME TO account_sync_events_without_hidden_channels;
CREATE TABLE account_sync_events(
	subject_id TEXT NOT NULL,
	profile_id TEXT NOT NULL,
	event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
	mutation_kind TEXT NOT NULL CHECK(mutation_kind IN (
		'progress', 'favorite', 'subtitle_preference', 'hidden_channel', 'recommendation_event'
	)),
	payload_hash TEXT NOT NULL CHECK(length(payload_hash) = 64),
	status TEXT NOT NULL CHECK(status IN ('PENDING', 'ACCEPTED')),
	state_applied INTEGER NOT NULL DEFAULT 0 CHECK(state_applied IN (0, 1)),
	received_at INTEGER NOT NULL,
	accepted_at INTEGER,
	PRIMARY KEY(subject_id, profile_id, event_id),
	FOREIGN KEY(subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
INSERT INTO account_sync_events(
	subject_id, profile_id, event_id, mutation_kind, payload_hash,
	status, state_applied, received_at, accepted_at
)
SELECT subject_id, profile_id, event_id, mutation_kind, payload_hash,
	status, state_applied, received_at, accepted_at
FROM account_sync_events_without_hidden_channels;
DROP TABLE account_sync_events_without_hidden_channels;
CREATE INDEX account_sync_events_status_received ON account_sync_events(
	status, received_at, subject_id, profile_id, event_id
);
`

const accountHiddenChannelDownSQL = `
CREATE TABLE account_hidden_channel_rollback_guard(
	value INTEGER NOT NULL CHECK(value=0)
);
INSERT INTO account_hidden_channel_rollback_guard(value)
SELECT 1
WHERE EXISTS(SELECT 1 FROM account_hidden_channels LIMIT 1)
	OR EXISTS(SELECT 1 FROM account_hidden_channel_events LIMIT 1)
	OR EXISTS(
		SELECT 1 FROM account_sync_events
		WHERE mutation_kind='hidden_channel'
		LIMIT 1
	);
DROP TABLE account_hidden_channel_rollback_guard;

DROP INDEX account_sync_events_status_received;
ALTER TABLE account_sync_events RENAME TO account_sync_events_with_hidden_channels;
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
INSERT INTO account_sync_events(
	subject_id, profile_id, event_id, mutation_kind, payload_hash,
	status, state_applied, received_at, accepted_at
)
SELECT subject_id, profile_id, event_id, mutation_kind, payload_hash,
	status, state_applied, received_at, accepted_at
FROM account_sync_events_with_hidden_channels;
DROP TABLE account_sync_events_with_hidden_channels;
CREATE INDEX account_sync_events_status_received ON account_sync_events(
	status, received_at, subject_id, profile_id, event_id
);

DROP INDEX account_hidden_channel_events_received;
DROP INDEX account_hidden_channels_list;
DROP TABLE account_hidden_channel_events;
DROP TABLE account_hidden_channels;
`

// AccountHiddenChannel is the canonical account state for one opaque LIVE
// media id. Hidden=false is a durable unhide tombstone and is intentionally
// returned by pull APIs so another device can discard an older local hide.
type AccountHiddenChannel struct {
	MediaID   string    `json:"media_id"`
	Hidden    bool      `json:"hidden"`
	ChangedAt time.Time `json:"changed_at"`
	EventID   string    `json:"event_id"`
	UpdatedAt time.Time `json:"updated_at"`
	Revision  int64     `json:"revision"`
}

type HiddenChannelMutationRequest struct {
	ChangedAt time.Time `json:"changed_at"`
	EventID   string    `json:"event_id"`
}

type HiddenChannelMutationResponse struct {
	Applied bool                 `json:"applied"`
	State   AccountHiddenChannel `json:"state"`
}

type hiddenChannelMutation struct {
	Operation       string
	ChangedAt       time.Time
	ClientChangedAt time.Time
	EventID         string
}

func (s *Store) AccountHiddenChannels(
	ctx context.Context,
	scope AccountScope,
	limit int,
) ([]AccountHiddenChannel, error) {
	states, _, err := s.AccountHiddenChannelsPage(
		ctx, scope, limit, accountHiddenChannelCursor{},
	)
	return states, err
}

func (s *Store) AccountHiddenChannelsPage(
	ctx context.Context,
	scope AccountScope,
	limit int,
	cursor accountHiddenChannelCursor,
) ([]AccountHiddenChannel, string, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return nil, "", err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	if !cursor.isZero() && cursor.Scope != accountHiddenChannelCursorScope(scope) {
		return nil, "", errors.New("invalid hidden channel cursor")
	}
	if limit < 1 {
		limit = 100
	}
	if limit > 500 {
		limit = 500
	}
	query := `
			SELECT media_id, hidden, changed_at, event_id, updated_at, revision
			FROM account_hidden_channels
			WHERE subject_id=? AND profile_id=?
			ORDER BY changed_at DESC, event_id DESC, media_id
			LIMIT ?
		`
	arguments := []any{scope.Subject, scope.ProfileID, limit + 1}
	if !cursor.isZero() {
		query = `
			SELECT media_id, hidden, changed_at, event_id, updated_at, revision
			FROM account_hidden_channels
			WHERE subject_id=? AND profile_id=? AND (
				changed_at<? OR
				(changed_at=? AND event_id<?) OR
				(changed_at=? AND event_id=? AND media_id>?)
			)
			ORDER BY changed_at DESC, event_id DESC, media_id
			LIMIT ?
		`
		arguments = []any{
			scope.Subject, scope.ProfileID,
			cursor.ChangedAtMS, cursor.ChangedAtMS, cursor.EventID,
			cursor.ChangedAtMS, cursor.EventID, cursor.MediaID,
			limit + 1,
		}
	}
	rows, err := s.db.QueryContext(ctx, query, arguments...)
	if err != nil {
		return nil, "", err
	}
	defer rows.Close()
	states := make([]AccountHiddenChannel, 0)
	for rows.Next() {
		state, err := scanAccountHiddenChannel(rows)
		if err != nil {
			return nil, "", err
		}
		states = append(states, state)
	}
	if err := rows.Err(); err != nil {
		return nil, "", err
	}
	if len(states) <= limit {
		return states, "", nil
	}
	states = states[:limit]
	return states, encodeAccountHiddenChannelCursor(scope, states[len(states)-1]), nil
}

func (s *Store) AccountHiddenChannel(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
) (AccountHiddenChannel, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return AccountHiddenChannel{}, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	mediaID, err := validateHiddenChannelMediaID(mediaID)
	if err != nil {
		return AccountHiddenChannel{}, err
	}
	return accountHiddenChannelByID(ctx, s.db, scope, mediaID)
}

func (s *Store) PutAccountHiddenChannel(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
	request HiddenChannelMutationRequest,
) (AccountHiddenChannel, bool, error) {
	return s.mutateAccountHiddenChannel(
		ctx, scope, mediaID, hiddenChannelOperationUpsert, request,
	)
}

func (s *Store) RemoveAccountHiddenChannel(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
	request HiddenChannelMutationRequest,
) (AccountHiddenChannel, bool, error) {
	return s.mutateAccountHiddenChannel(
		ctx, scope, mediaID, hiddenChannelOperationRemove, request,
	)
}

func (s *Store) mutateAccountHiddenChannel(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
	operation string,
	request HiddenChannelMutationRequest,
) (AccountHiddenChannel, bool, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return AccountHiddenChannel{}, false, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	mediaID, err := validateHiddenChannelMediaID(mediaID)
	if err != nil {
		return AccountHiddenChannel{}, false, err
	}
	mutation := hiddenChannelMutation{
		Operation: operation,
		ChangedAt: request.ChangedAt.UTC().Truncate(time.Millisecond),
		EventID:   strings.TrimSpace(request.EventID),
	}
	mutation.ClientChangedAt = mutation.ChangedAt
	if err := validateHiddenChannelMutation(mutation); err != nil {
		return AccountHiddenChannel{}, false, err
	}
	if err := s.validateHiddenChannelTarget(ctx, scope, mediaID); err != nil {
		return AccountHiddenChannel{}, false, err
	}
	return s.applyAccountHiddenChannelMutation(ctx, scope, mediaID, mutation)
}

// validateHiddenChannelTarget accepts a current LIVE catalog row or a stored
// hidden-channel state that proves the opaque id was previously accepted as
// LIVE. The latter keeps unhide and retry delivery available across catalog
// replacement without introducing a media foreign key that would erase the
// tombstone.
func (s *Store) validateHiddenChannelTarget(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
) error {
	media, err := currentMediaByID(ctx, s.db, mediaID)
	if err != nil {
		return err
	}
	if media != nil {
		if media.Type != ContentLive {
			return ErrUnsupportedHiddenChannelMediaType
		}
		return nil
	}
	if _, err := accountHiddenChannelByID(ctx, s.db, scope, mediaID); err == nil {
		return nil
	} else if !errors.Is(err, ErrHiddenChannelStateNotFound) {
		return err
	}
	return ErrHiddenChannelMediaNotFound
}

func (s *Store) applyAccountHiddenChannelMutation(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
	mutation hiddenChannelMutation,
) (AccountHiddenChannel, bool, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return AccountHiddenChannel{}, false, err
	}
	defer tx.Rollback()

	receivedAt := time.Now().UTC().Truncate(time.Millisecond)
	if mutation.ChangedAt.After(receivedAt.Add(maximumFuturePlayedAtSkew)) {
		mutation.ChangedAt = receivedAt
	}
	result, err := tx.ExecContext(ctx, `
		INSERT INTO account_hidden_channel_events(
			subject_id, profile_id, event_id, media_id, operation,
			changed_at, client_changed_at, received_at
		) VALUES(?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(subject_id, profile_id, event_id) DO NOTHING
	`, scope.Subject, scope.ProfileID, mutation.EventID, mediaID, mutation.Operation,
		mutation.ChangedAt.UnixMilli(), mutation.ClientChangedAt.UnixMilli(), receivedAt.UnixMilli())
	if err != nil {
		return AccountHiddenChannel{}, false, err
	}
	inserted, err := result.RowsAffected()
	if err != nil {
		return AccountHiddenChannel{}, false, err
	}
	if inserted == 0 {
		matches, err := accountHiddenChannelEventMatches(ctx, tx, scope, mediaID, mutation)
		if err != nil {
			return AccountHiddenChannel{}, false, err
		}
		if !matches {
			return AccountHiddenChannel{}, false, ErrHiddenChannelEventConflict
		}
		state, err := accountHiddenChannelByID(ctx, tx, scope, mediaID)
		if err != nil {
			return AccountHiddenChannel{}, false, err
		}
		if err := tx.Commit(); err != nil {
			return AccountHiddenChannel{}, false, err
		}
		return state, false, nil
	}

	hidden := mutation.Operation == hiddenChannelOperationUpsert
	result, err = tx.ExecContext(ctx, `
		INSERT INTO account_hidden_channels(
			subject_id, profile_id, media_id, hidden, changed_at,
			event_id, updated_at, revision
		) VALUES(?, ?, ?, ?, ?, ?, ?, 1)
		ON CONFLICT(subject_id, profile_id, media_id) DO UPDATE SET
			hidden=excluded.hidden,
			changed_at=excluded.changed_at,
			event_id=excluded.event_id,
			updated_at=excluded.updated_at,
			revision=account_hidden_channels.revision+1
		WHERE excluded.changed_at > account_hidden_channels.changed_at
			OR (excluded.changed_at = account_hidden_channels.changed_at
				AND excluded.event_id > account_hidden_channels.event_id)
	`, scope.Subject, scope.ProfileID, mediaID, boolInt(hidden), mutation.ChangedAt.UnixMilli(),
		mutation.EventID, receivedAt.UnixMilli())
	if err != nil {
		return AccountHiddenChannel{}, false, err
	}
	appliedRows, err := result.RowsAffected()
	if err != nil {
		return AccountHiddenChannel{}, false, err
	}
	state, err := accountHiddenChannelByID(ctx, tx, scope, mediaID)
	if err != nil {
		return AccountHiddenChannel{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return AccountHiddenChannel{}, false, err
	}
	return state, appliedRows > 0, nil
}

func accountHiddenChannelEventMatches(
	ctx context.Context,
	queryer sqlQueryer,
	scope AccountScope,
	mediaID string,
	mutation hiddenChannelMutation,
) (bool, error) {
	var storedMediaID, operation string
	var clientChangedAt int64
	err := queryer.QueryRowContext(ctx, `
		SELECT media_id, operation, client_changed_at
		FROM account_hidden_channel_events
		WHERE subject_id=? AND profile_id=? AND event_id=?
	`, scope.Subject, scope.ProfileID, mutation.EventID).Scan(
		&storedMediaID, &operation, &clientChangedAt,
	)
	if err != nil {
		return false, err
	}
	return storedMediaID == mediaID && operation == mutation.Operation &&
		clientChangedAt == mutation.ClientChangedAt.UnixMilli(), nil
}

func accountHiddenChannelByID(
	ctx context.Context,
	queryer sqlQueryer,
	scope AccountScope,
	mediaID string,
) (AccountHiddenChannel, error) {
	return scanAccountHiddenChannel(queryer.QueryRowContext(ctx, `
		SELECT media_id, hidden, changed_at, event_id, updated_at, revision
		FROM account_hidden_channels
		WHERE subject_id=? AND profile_id=? AND media_id=?
	`, scope.Subject, scope.ProfileID, mediaID))
}

func scanAccountHiddenChannel(row rowScanner) (AccountHiddenChannel, error) {
	var state AccountHiddenChannel
	var hidden int
	var changedAt, updatedAt int64
	if err := row.Scan(
		&state.MediaID, &hidden, &changedAt, &state.EventID, &updatedAt, &state.Revision,
	); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return AccountHiddenChannel{}, ErrHiddenChannelStateNotFound
		}
		return AccountHiddenChannel{}, err
	}
	state.Hidden = intBool(hidden)
	state.ChangedAt = time.UnixMilli(changedAt).UTC()
	state.UpdatedAt = time.UnixMilli(updatedAt).UTC()
	return state, nil
}

func validateHiddenChannelMediaID(raw string) (string, error) {
	mediaID := strings.TrimSpace(raw)
	if mediaID == "" || len(mediaID) > 512 || strings.Contains(mediaID, "/") {
		return "", ErrHiddenChannelMediaNotFound
	}
	return mediaID, nil
}

func validateHiddenChannelMutation(mutation hiddenChannelMutation) error {
	if mutation.Operation != hiddenChannelOperationUpsert &&
		mutation.Operation != hiddenChannelOperationRemove {
		return invalidHiddenChannelf("operation must be UPSERT or REMOVE")
	}
	if err := validateInteractionIdentifier(
		"event_id", mutation.EventID, maximumInteractionEventIDLength, true,
	); err != nil {
		return fmt.Errorf("%w: %s", ErrInvalidHiddenChannel, err.Error())
	}
	if mutation.ChangedAt.IsZero() {
		return invalidHiddenChannelf("changed_at is required")
	}
	return nil
}

func invalidHiddenChannelf(format string, arguments ...any) error {
	return fmt.Errorf("%w: %s", ErrInvalidHiddenChannel, fmt.Sprintf(format, arguments...))
}
