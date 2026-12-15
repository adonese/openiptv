package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"mime"
	"regexp"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	subtitleSelectionOff           = "OFF"
	subtitleSelectionEmbedded      = "EMBEDDED"
	subtitleSelectionOpenSubtitles = "OPEN_SUBTITLES"

	subtitlePreferenceOperationUpsert = "UPSERT"
	subtitlePreferenceOperationRemove = "REMOVE"

	maximumSubtitleDelayMS           = int64(10 * time.Minute / time.Millisecond)
	maximumSubtitleSelectorJSON      = 2048
	subtitlePreferenceEventRetention = 120 * 24 * time.Hour
	subtitlePreferencePruneEvery     = 24 * time.Hour
)

var (
	ErrInvalidSubtitlePreference       = errors.New("invalid subtitle preference")
	ErrSubtitlePreferenceMediaNotFound = errors.New("subtitle preference media not found")
	ErrSubtitlePreferenceNotFound      = errors.New("subtitle preference not found")
	ErrSubtitlePreferenceEventConflict = errors.New("event_id was already used for a different subtitle preference mutation")
	ErrUnsupportedSubtitleMediaType    = errors.New("subtitle preferences are supported only for movies, series, and episodes")

	subtitleLanguagePattern   = regexp.MustCompile(`^[a-z0-9]{1,8}(?:-[a-z0-9]{1,8})*$`)
	subtitleProviderIDPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$`)
	subtitleFormatPattern     = regexp.MustCompile(`^[a-z0-9][a-z0-9.+_-]{0,15}$`)
)

// accountSubtitlePreferenceSchemaSQL is SQLite-only test/development schema.
// Production PostgreSQL uses migrations/postgres/main/000004_*.
const accountSubtitlePreferenceSchemaSQL = `
CREATE TABLE account_subtitle_preferences(
	subject_id TEXT NOT NULL,
	profile_id TEXT NOT NULL,
	media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 512),
	selection_kind TEXT NOT NULL CHECK(selection_kind IN ('OFF', 'EMBEDDED', 'OPEN_SUBTITLES')),
	selector_json TEXT NOT NULL CHECK(length(selector_json) BETWEEN 2 AND 2048),
	delay_ms INTEGER NOT NULL DEFAULT 0 CHECK(delay_ms BETWEEN -600000 AND 600000),
	removed INTEGER NOT NULL DEFAULT 0 CHECK(removed IN (0, 1)),
	changed_at INTEGER NOT NULL,
	event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
	updated_at INTEGER NOT NULL,
	revision INTEGER NOT NULL DEFAULT 1 CHECK(revision > 0),
	PRIMARY KEY(subject_id, profile_id, media_id),
	FOREIGN KEY(subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
CREATE TABLE account_subtitle_preference_events(
	subject_id TEXT NOT NULL,
	profile_id TEXT NOT NULL,
	event_id TEXT NOT NULL CHECK(length(event_id) BETWEEN 1 AND 128),
	media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 512),
	operation TEXT NOT NULL CHECK(operation IN ('UPSERT', 'REMOVE')),
	selection_kind TEXT NOT NULL CHECK(selection_kind IN ('OFF', 'EMBEDDED', 'OPEN_SUBTITLES')),
	selector_json TEXT NOT NULL CHECK(length(selector_json) BETWEEN 2 AND 2048),
	delay_ms INTEGER NOT NULL DEFAULT 0 CHECK(delay_ms BETWEEN -600000 AND 600000),
	changed_at INTEGER NOT NULL,
	client_changed_at INTEGER NOT NULL,
	received_at INTEGER NOT NULL,
	PRIMARY KEY(subject_id, profile_id, event_id),
	FOREIGN KEY(subject_id, profile_id) REFERENCES account_profiles(subject_id, profile_id) ON DELETE CASCADE
);
	CREATE INDEX account_subtitle_preferences_list ON account_subtitle_preferences(
		subject_id, profile_id, changed_at DESC, event_id DESC, media_id
	);
	CREATE INDEX account_subtitle_preferences_event ON account_subtitle_preferences(
		subject_id, profile_id, event_id
	);
	CREATE INDEX account_subtitle_preference_events_retention ON account_subtitle_preference_events(
	subject_id, profile_id, received_at, event_id
);
`

const accountSubtitlePreferenceDownSQL = `
	DROP INDEX IF EXISTS account_subtitle_preference_events_retention;
	DROP INDEX IF EXISTS account_subtitle_preferences_event;
	DROP INDEX IF EXISTS account_subtitle_preferences_list;
DROP TABLE IF EXISTS account_subtitle_preference_events;
DROP TABLE IF EXISTS account_subtitle_preferences;
`

// SubtitleSelection is a semantic descriptor, never a playback/download
// locator. In particular, it deliberately has no URL, path, header, token, or
// credential field.
type SubtitleSelection struct {
	Kind          string                     `json:"kind"`
	Embedded      *EmbeddedSubtitleSelection `json:"embedded,omitempty"`
	OpenSubtitles *OpenSubtitlesSelection    `json:"open_subtitles,omitempty"`
}

type EmbeddedSubtitleSelection struct {
	TrackID              string `json:"track_id,omitempty"`
	Language             string `json:"language,omitempty"`
	Label                string `json:"label,omitempty"`
	MIMEType             string `json:"mime_type,omitempty"`
	RoleFlags            int64  `json:"role_flags,omitempty"`
	SelectionFlags       int64  `json:"selection_flags,omitempty"`
	AccessibilityChannel *int64 `json:"accessibility_channel,omitempty"`
}

type OpenSubtitlesSelection struct {
	SubtitleID string `json:"subtitle_id"`
	FileID     int64  `json:"file_id"`
	Language   string `json:"language"`
	Label      string `json:"label,omitempty"`
	Format     string `json:"format"`
}

type AccountSubtitlePreference struct {
	InheritedFrom string            `json:"inherited_from,omitempty"`
	MediaID       string            `json:"media_id"`
	Selection     SubtitleSelection `json:"selection"`
	DelayMS       int64             `json:"delay_ms"`
	Removed       bool              `json:"removed"`
	ChangedAt     time.Time         `json:"changed_at"`
	EventID       string            `json:"event_id"`
	UpdatedAt     time.Time         `json:"updated_at"`
	Revision      int64             `json:"revision"`
}

type SubtitlePreferencePutRequest struct {
	Selection SubtitleSelection `json:"selection"`
	DelayMS   int64             `json:"delay_ms"`
	ChangedAt time.Time         `json:"changed_at"`
	EventID   string            `json:"event_id"`
}

type SubtitlePreferenceDeleteRequest struct {
	ChangedAt time.Time `json:"changed_at"`
	EventID   string    `json:"event_id"`
}

type SubtitlePreferenceMutationResponse struct {
	Applied    bool                      `json:"applied"`
	Preference AccountSubtitlePreference `json:"preference"`
}

type subtitlePreferenceMutation struct {
	Operation       string
	Selection       SubtitleSelection
	SelectorJSON    string
	DelayMS         int64
	ChangedAt       time.Time
	ClientChangedAt time.Time
	EventID         string
}

func (s *Store) AccountSubtitlePreferences(
	ctx context.Context,
	scope AccountScope,
	limit int,
) ([]AccountSubtitlePreference, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return nil, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	if limit < 1 {
		limit = 100
	}
	if limit > 500 {
		limit = 500
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT media_id, selection_kind, selector_json, delay_ms, removed,
			changed_at, event_id, updated_at, revision
		FROM account_subtitle_preferences
		WHERE subject_id=? AND profile_id=?
		ORDER BY changed_at DESC, event_id DESC, media_id
		LIMIT ?
	`, scope.Subject, scope.ProfileID, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	preferences := make([]AccountSubtitlePreference, 0)
	for rows.Next() {
		preference, err := scanAccountSubtitlePreference(rows)
		if err != nil {
			return nil, err
		}
		preferences = append(preferences, preference)
	}
	return preferences, rows.Err()
}

func (s *Store) AccountSubtitlePreference(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
) (AccountSubtitlePreference, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return AccountSubtitlePreference{}, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	mediaID, err := validateSubtitlePreferenceMediaID(mediaID)
	if err != nil {
		return AccountSubtitlePreference{}, err
	}
	return accountSubtitlePreferenceByID(ctx, s.db, scope, mediaID)
}

// A playback read can borrow another edition's file, language, or Off choice.
// Keep the source row untouched so this edition continues following it until
// the viewer makes an explicit choice (including Off or a removal).
func (s *Store) playbackSubtitlePreference(ctx context.Context, scope AccountScope, mediaID string) (AccountSubtitlePreference, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return AccountSubtitlePreference{}, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	if err := s.ensureContentIdentities(ctx); err != nil {
		return AccountSubtitlePreference{}, err
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return AccountSubtitlePreference{}, err
	}
	defer tx.Rollback()
	own, err := accountSubtitlePreferenceByID(ctx, tx, scope, mediaID)
	if !errors.Is(err, ErrSubtitlePreferenceNotFound) {
		return own, err
	}
	// A new viewer has no choices to inherit. Avoid resolving every matching
	// title and episode on each open until the viewer actually saves one.
	var hasPreferences bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM account_subtitle_preferences
		WHERE subject_id=? AND profile_id=? AND removed=0)`, scope.Subject, scope.ProfileID).Scan(&hasPreferences); err != nil {
		return AccountSubtitlePreference{}, err
	}
	if !hasPreferences {
		return AccountSubtitlePreference{}, ErrSubtitlePreferenceNotFound
	}
	anchor, err := contentIdentityByID(ctx, tx, mediaID)
	if errors.Is(err, sql.ErrNoRows) {
		return AccountSubtitlePreference{}, ErrSubtitlePreferenceNotFound
	}
	if err != nil {
		return AccountSubtitlePreference{}, err
	}
	aliases, err := progressAliasesForIdentity(ctx, tx, anchor)
	if err != nil {
		return AccountSubtitlePreference{}, err
	}
	return inheritedSubtitles(ctx, tx, scope, anchor, aliases)
}

func inheritedSubtitles(ctx context.Context, tx sqlQueryer, scope AccountScope, anchor contentIdentity, aliases []progressTarget) (AccountSubtitlePreference, error) {
	args := []any{scope.Subject, scope.ProfileID}
	for _, alias := range aliases {
		if alias.MediaID != anchor.MediaID {
			args = append(args, alias.MediaID)
		}
	}
	if len(args) == 2 {
		return AccountSubtitlePreference{}, ErrSubtitlePreferenceNotFound
	}
	rows, err := tx.QueryContext(ctx, `
		SELECT media_id, selection_kind, selector_json, delay_ms, removed, changed_at, event_id, updated_at, revision
		FROM account_subtitle_preferences
		WHERE subject_id=? AND profile_id=? AND media_id IN (`+placeholders(len(args)-2)+`)
			AND removed=0 ORDER BY changed_at DESC, event_id DESC`, args...)
	if err != nil {
		return AccountSubtitlePreference{}, err
	}
	defer rows.Close()
	for rows.Next() {
		pref, err := scanAccountSubtitlePreference(rows)
		if err != nil {
			return AccountSubtitlePreference{}, err
		}
		switch pref.Selection.Kind {
		case subtitleSelectionOpenSubtitles:
			// The offset belongs to the selected online file. A series must
			// never lend one episode's file to another episode.
			if anchor.MediaType == ContentSeries {
				continue
			}
		case subtitleSelectionEmbedded:
			// Container indices, labels, flags and delay describe this source
			// alone. An unknown language cannot select a track on a new copy.
			lang := pref.Selection.Embedded.Language
			if !shareableTrackLanguage(lang) {
				continue
			}
			pref.Selection.Embedded = &EmbeddedSubtitleSelection{Language: lang}
			pref.DelayMS = 0
		case subtitleSelectionOff:
			pref.DelayMS = 0
		default:
			continue
		}
		pref.InheritedFrom, pref.MediaID = pref.MediaID, anchor.MediaID
		return pref, nil
	}
	if err := rows.Err(); err != nil {
		return AccountSubtitlePreference{}, err
	}
	return AccountSubtitlePreference{}, ErrSubtitlePreferenceNotFound
}

func (s *Store) PutAccountSubtitlePreference(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
	request SubtitlePreferencePutRequest,
) (AccountSubtitlePreference, bool, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	mediaID, err := validateSubtitlePreferenceMediaID(mediaID)
	if err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	selection, selectorJSON, err := normalizeSubtitleSelection(request.Selection)
	if err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	target, err := s.resolveSubtitlePreferenceTarget(ctx, mediaID)
	if err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	if err := validateSubtitlePreferenceSelectionForTarget(target, selection); err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	mutation := subtitlePreferenceMutation{
		Operation:    subtitlePreferenceOperationUpsert,
		Selection:    selection,
		SelectorJSON: selectorJSON,
		DelayMS:      request.DelayMS,
		ChangedAt:    request.ChangedAt,
		EventID:      strings.TrimSpace(request.EventID),
	}
	return s.applyAccountSubtitlePreferenceMutation(ctx, scope, mediaID, mutation)
}

func (s *Store) RemoveAccountSubtitlePreference(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
	request SubtitlePreferenceDeleteRequest,
) (AccountSubtitlePreference, bool, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	mediaID, err := validateSubtitlePreferenceMediaID(mediaID)
	if err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	if _, targetErr := s.resolveSubtitlePreferenceTarget(ctx, mediaID); targetErr != nil {
		if !errors.Is(targetErr, ErrSubtitlePreferenceMediaNotFound) {
			return AccountSubtitlePreference{}, false, targetErr
		}
		if _, stateErr := s.AccountSubtitlePreference(ctx, scope, mediaID); stateErr != nil {
			return AccountSubtitlePreference{}, false, stateErr
		}
	}
	off, selectorJSON, err := normalizeSubtitleSelection(SubtitleSelection{Kind: subtitleSelectionOff})
	if err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	return s.applyAccountSubtitlePreferenceMutation(ctx, scope, mediaID, subtitlePreferenceMutation{
		Operation:    subtitlePreferenceOperationRemove,
		Selection:    off,
		SelectorJSON: selectorJSON,
		ChangedAt:    request.ChangedAt,
		EventID:      strings.TrimSpace(request.EventID),
	})
}

func (s *Store) resolveSubtitlePreferenceTarget(ctx context.Context, mediaID string) (progressTarget, error) {
	target, err := s.resolveProgressTarget(ctx, mediaID, true)
	if err == nil {
		return target, nil
	}
	switch {
	case errors.Is(err, ErrUnsupportedProgressType):
		return progressTarget{}, ErrUnsupportedSubtitleMediaType
	case errors.Is(err, ErrProgressTargetNotFound):
		return progressTarget{}, ErrSubtitlePreferenceMediaNotFound
	default:
		return progressTarget{}, err
	}
}

func validateSubtitlePreferenceSelectionForTarget(
	target progressTarget,
	selection SubtitleSelection,
) error {
	if target.MediaType == ContentSeries && selection.Kind == subtitleSelectionOpenSubtitles {
		return fmt.Errorf("%w: OpenSubtitles files must remain scoped to an exact movie or episode", ErrInvalidSubtitlePreference)
	}
	return nil
}

func (s *Store) applyAccountSubtitlePreferenceMutation(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
	mutation subtitlePreferenceMutation,
) (AccountSubtitlePreference, bool, error) {
	mutation.ChangedAt = mutation.ChangedAt.UTC().Truncate(time.Millisecond)
	mutation.ClientChangedAt = mutation.ChangedAt
	if err := validateSubtitlePreferenceMutation(mutation); err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	defer tx.Rollback()

	receivedAt := time.Now().UTC().Truncate(time.Millisecond)
	if mutation.ChangedAt.After(receivedAt.Add(maximumFuturePlayedAtSkew)) {
		mutation.ChangedAt = receivedAt
	}
	result, err := tx.ExecContext(ctx, `
		INSERT INTO account_subtitle_preference_events(
			subject_id, profile_id, event_id, media_id, operation, selection_kind,
			selector_json, delay_ms, changed_at, client_changed_at, received_at
		) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(subject_id, profile_id, event_id) DO NOTHING
	`, scope.Subject, scope.ProfileID, mutation.EventID, mediaID, mutation.Operation,
		mutation.Selection.Kind, mutation.SelectorJSON, mutation.DelayMS,
		mutation.ChangedAt.UnixMilli(), mutation.ClientChangedAt.UnixMilli(), receivedAt.UnixMilli())
	if err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	inserted, err := result.RowsAffected()
	if err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	if inserted == 0 {
		matches, err := accountSubtitlePreferenceEventMatches(ctx, tx, scope, mediaID, mutation)
		if err != nil {
			return AccountSubtitlePreference{}, false, err
		}
		if !matches {
			return AccountSubtitlePreference{}, false, ErrSubtitlePreferenceEventConflict
		}
		preference, err := accountSubtitlePreferenceByID(ctx, tx, scope, mediaID)
		if err != nil {
			return AccountSubtitlePreference{}, false, err
		}
		if err := tx.Commit(); err != nil {
			return AccountSubtitlePreference{}, false, err
		}
		s.maybePruneAccountSubtitlePreferenceEvents(receivedAt)
		return preference, false, nil
	}

	selectionKind := mutation.Selection.Kind
	selectorJSON := mutation.SelectorJSON
	delayMS := mutation.DelayMS
	removed := mutation.Operation == subtitlePreferenceOperationRemove
	if removed {
		previous, previousErr := accountSubtitlePreferenceByID(ctx, tx, scope, mediaID)
		if previousErr == nil {
			selectionKind = previous.Selection.Kind
			previousJSON, marshalErr := json.Marshal(previous.Selection)
			if marshalErr != nil {
				return AccountSubtitlePreference{}, false, marshalErr
			}
			selectorJSON = string(previousJSON)
			delayMS = previous.DelayMS
		} else if !errors.Is(previousErr, ErrSubtitlePreferenceNotFound) {
			return AccountSubtitlePreference{}, false, previousErr
		}
	}

	result, err = tx.ExecContext(ctx, `
		INSERT INTO account_subtitle_preferences(
			subject_id, profile_id, media_id, selection_kind, selector_json, delay_ms,
			removed, changed_at, event_id, updated_at, revision
		) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
		ON CONFLICT(subject_id, profile_id, media_id) DO UPDATE SET
			selection_kind=excluded.selection_kind,
			selector_json=excluded.selector_json,
			delay_ms=excluded.delay_ms,
			removed=excluded.removed,
			changed_at=excluded.changed_at,
			event_id=excluded.event_id,
			updated_at=excluded.updated_at,
			revision=account_subtitle_preferences.revision+1
		WHERE excluded.changed_at > account_subtitle_preferences.changed_at
			OR (excluded.changed_at = account_subtitle_preferences.changed_at
				AND excluded.event_id > account_subtitle_preferences.event_id)
	`, scope.Subject, scope.ProfileID, mediaID, selectionKind, selectorJSON, delayMS,
		boolInt(removed), mutation.ChangedAt.UnixMilli(), mutation.EventID, receivedAt.UnixMilli())
	if err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	appliedRows, err := result.RowsAffected()
	if err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	preference, err := accountSubtitlePreferenceByID(ctx, tx, scope, mediaID)
	if err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return AccountSubtitlePreference{}, false, err
	}
	s.maybePruneAccountSubtitlePreferenceEvents(receivedAt)
	return preference, appliedRows > 0, nil
}

func accountSubtitlePreferenceEventMatches(
	ctx context.Context,
	queryer sqlQueryer,
	scope AccountScope,
	mediaID string,
	mutation subtitlePreferenceMutation,
) (bool, error) {
	var storedMediaID, operation, selectionKind, selectorJSON string
	var delayMS, clientChangedAt int64
	err := queryer.QueryRowContext(ctx, `
		SELECT media_id, operation, selection_kind, selector_json, delay_ms, client_changed_at
		FROM account_subtitle_preference_events
		WHERE subject_id=? AND profile_id=? AND event_id=?
	`, scope.Subject, scope.ProfileID, mutation.EventID).Scan(
		&storedMediaID, &operation, &selectionKind, &selectorJSON, &delayMS, &clientChangedAt,
	)
	if err != nil {
		return false, err
	}
	return storedMediaID == mediaID && operation == mutation.Operation &&
		selectionKind == mutation.Selection.Kind && selectorJSON == mutation.SelectorJSON &&
		delayMS == mutation.DelayMS && clientChangedAt == mutation.ClientChangedAt.UnixMilli(), nil
}

func accountSubtitlePreferenceByID(
	ctx context.Context,
	queryer sqlQueryer,
	scope AccountScope,
	mediaID string,
) (AccountSubtitlePreference, error) {
	return scanAccountSubtitlePreference(queryer.QueryRowContext(ctx, `
		SELECT media_id, selection_kind, selector_json, delay_ms, removed,
			changed_at, event_id, updated_at, revision
		FROM account_subtitle_preferences
		WHERE subject_id=? AND profile_id=? AND media_id=?
	`, scope.Subject, scope.ProfileID, mediaID))
}

func scanAccountSubtitlePreference(row rowScanner) (AccountSubtitlePreference, error) {
	var preference AccountSubtitlePreference
	var selectionKind, selectorJSON string
	var removed int
	var changedAt, updatedAt int64
	if err := row.Scan(&preference.MediaID, &selectionKind, &selectorJSON, &preference.DelayMS,
		&removed, &changedAt, &preference.EventID, &updatedAt, &preference.Revision); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return AccountSubtitlePreference{}, ErrSubtitlePreferenceNotFound
		}
		return AccountSubtitlePreference{}, err
	}
	if err := decodeStrictAccountJSON([]byte(selectorJSON), &preference.Selection); err != nil {
		return AccountSubtitlePreference{}, fmt.Errorf("stored subtitle selector is invalid: %w", err)
	}
	normalized, canonical, err := normalizeSubtitleSelection(preference.Selection)
	if err != nil || normalized.Kind != selectionKind || canonical != selectorJSON {
		if err == nil {
			err = errors.New("selector is not canonical")
		}
		return AccountSubtitlePreference{}, fmt.Errorf("stored subtitle selector is invalid: %w", err)
	}
	preference.Selection = normalized
	preference.Removed = intBool(removed)
	preference.ChangedAt = time.UnixMilli(changedAt).UTC()
	preference.UpdatedAt = time.UnixMilli(updatedAt).UTC()
	return preference, nil
}

func validateSubtitlePreferenceMediaID(raw string) (string, error) {
	mediaID := strings.TrimSpace(raw)
	if mediaID == "" || len(mediaID) > 512 || strings.Contains(mediaID, "/") {
		return "", ErrSubtitlePreferenceMediaNotFound
	}
	return mediaID, nil
}

func validateSubtitlePreferenceMutation(mutation subtitlePreferenceMutation) error {
	if mutation.Operation != subtitlePreferenceOperationUpsert &&
		mutation.Operation != subtitlePreferenceOperationRemove {
		return invalidSubtitlePreferencef("operation is invalid")
	}
	if mutation.EventID == "" {
		return invalidSubtitlePreferencef("event_id is required")
	}
	if err := validateBoundedSubtitleText("event_id", mutation.EventID, maxProgressEventIDLength, false); err != nil {
		return err
	}
	if mutation.ChangedAt.IsZero() {
		return invalidSubtitlePreferencef("changed_at is required")
	}
	if mutation.DelayMS < -maximumSubtitleDelayMS || mutation.DelayMS > maximumSubtitleDelayMS {
		return invalidSubtitlePreferencef("delay_ms must be between -600000 and 600000")
	}
	if mutation.Selection.Kind == subtitleSelectionOff && mutation.DelayMS != 0 {
		return invalidSubtitlePreferencef("delay_ms must be zero when selection.kind is OFF")
	}
	if len(mutation.SelectorJSON) < 2 || len(mutation.SelectorJSON) > maximumSubtitleSelectorJSON {
		return invalidSubtitlePreferencef("selection is too large")
	}
	return nil
}

func normalizeSubtitleSelection(selection SubtitleSelection) (SubtitleSelection, string, error) {
	selection.Kind = strings.ToUpper(strings.TrimSpace(selection.Kind))
	switch selection.Kind {
	case subtitleSelectionOff:
		if selection.Embedded != nil || selection.OpenSubtitles != nil {
			return SubtitleSelection{}, "", invalidSubtitlePreferencef("OFF selection must not include embedded or open_subtitles")
		}
	case subtitleSelectionEmbedded:
		if selection.Embedded == nil || selection.OpenSubtitles != nil {
			return SubtitleSelection{}, "", invalidSubtitlePreferencef("EMBEDDED selection requires only embedded")
		}
		embedded := *selection.Embedded
		embedded.TrackID = strings.TrimSpace(embedded.TrackID)
		embedded.Language = normalizeSubtitleLanguage(embedded.Language)
		embedded.Label = strings.TrimSpace(embedded.Label)
		embedded.MIMEType = strings.ToLower(strings.TrimSpace(embedded.MIMEType))
		if embedded.TrackID == "" && embedded.Language == "" {
			return SubtitleSelection{}, "", invalidSubtitlePreferencef("embedded.track_id or embedded.language is required")
		}
		if err := validateBoundedSubtitleText("embedded.track_id", embedded.TrackID, 256, true); err != nil {
			return SubtitleSelection{}, "", err
		}
		if looksLikeAbsoluteSubtitleLocator(embedded.TrackID) {
			return SubtitleSelection{}, "", invalidSubtitlePreferencef("embedded.track_id must be a semantic identifier, not a path or URL")
		}
		if err := validateSubtitleLanguage("embedded.language", embedded.Language, true); err != nil {
			return SubtitleSelection{}, "", err
		}
		if err := validateBoundedSubtitleText("embedded.label", embedded.Label, 256, true); err != nil {
			return SubtitleSelection{}, "", err
		}
		if err := validateBoundedSubtitleText("embedded.mime_type", embedded.MIMEType, 127, true); err != nil {
			return SubtitleSelection{}, "", err
		}
		if embedded.MIMEType != "" {
			mediaType, parameters, err := mime.ParseMediaType(embedded.MIMEType)
			if err != nil || len(parameters) != 0 ||
				(!strings.HasPrefix(mediaType, "text/") && !strings.HasPrefix(mediaType, "application/")) {
				return SubtitleSelection{}, "", invalidSubtitlePreferencef("embedded.mime_type must be a subtitle text/application media type without parameters")
			}
			embedded.MIMEType = strings.ToLower(mediaType)
		}
		if embedded.RoleFlags < 0 || embedded.RoleFlags > 1<<31-1 {
			return SubtitleSelection{}, "", invalidSubtitlePreferencef("embedded.role_flags must be between 0 and 2147483647")
		}
		if embedded.SelectionFlags < 0 || embedded.SelectionFlags > 1<<31-1 {
			return SubtitleSelection{}, "", invalidSubtitlePreferencef("embedded.selection_flags must be between 0 and 2147483647")
		}
		if embedded.AccessibilityChannel != nil &&
			(*embedded.AccessibilityChannel < 1 || *embedded.AccessibilityChannel > 65535) {
			return SubtitleSelection{}, "", invalidSubtitlePreferencef("embedded.accessibility_channel must be between 1 and 65535")
		}
		selection.Embedded = &embedded
	case subtitleSelectionOpenSubtitles:
		if selection.OpenSubtitles == nil || selection.Embedded != nil {
			return SubtitleSelection{}, "", invalidSubtitlePreferencef("OPEN_SUBTITLES selection requires only open_subtitles")
		}
		provider := *selection.OpenSubtitles
		provider.SubtitleID = strings.TrimSpace(provider.SubtitleID)
		provider.Language = normalizeSubtitleLanguage(provider.Language)
		provider.Label = strings.TrimSpace(provider.Label)
		provider.Format = strings.ToLower(strings.TrimPrefix(strings.TrimSpace(provider.Format), "."))
		if !subtitleProviderIDPattern.MatchString(provider.SubtitleID) {
			return SubtitleSelection{}, "", invalidSubtitlePreferencef("open_subtitles.subtitle_id is invalid")
		}
		if provider.FileID <= 0 {
			return SubtitleSelection{}, "", invalidSubtitlePreferencef("open_subtitles.file_id must be positive")
		}
		if err := validateSubtitleLanguage("open_subtitles.language", provider.Language, false); err != nil {
			return SubtitleSelection{}, "", err
		}
		if err := validateBoundedSubtitleText("open_subtitles.label", provider.Label, 256, true); err != nil {
			return SubtitleSelection{}, "", err
		}
		if !subtitleFormatPattern.MatchString(provider.Format) {
			return SubtitleSelection{}, "", invalidSubtitlePreferencef("open_subtitles.format is invalid")
		}
		selection.OpenSubtitles = &provider
	default:
		return SubtitleSelection{}, "", invalidSubtitlePreferencef("selection.kind must be OFF, EMBEDDED, or OPEN_SUBTITLES")
	}
	encoded, err := json.Marshal(selection)
	if err != nil {
		return SubtitleSelection{}, "", err
	}
	if len(encoded) > maximumSubtitleSelectorJSON {
		return SubtitleSelection{}, "", invalidSubtitlePreferencef("selection is too large")
	}
	return selection, string(encoded), nil
}

func normalizeSubtitleLanguage(value string) string {
	return strings.ToLower(strings.ReplaceAll(strings.TrimSpace(value), "_", "-"))
}

func validateSubtitleLanguage(field, value string, optional bool) error {
	if value == "" && optional {
		return nil
	}
	if len(value) > 35 || !subtitleLanguagePattern.MatchString(value) {
		return invalidSubtitlePreferencef("%s must be a bounded BCP-47-style language tag", field)
	}
	return nil
}

func validateBoundedSubtitleText(field, value string, maximum int, optional bool) error {
	if value == "" {
		if optional {
			return nil
		}
		return invalidSubtitlePreferencef("%s is required", field)
	}
	if len(value) > maximum || !utf8.ValidString(value) {
		return invalidSubtitlePreferencef("%s must be at most %d UTF-8 bytes", field, maximum)
	}
	for _, character := range value {
		if unicode.IsControl(character) {
			return invalidSubtitlePreferencef("%s must not contain control characters", field)
		}
	}
	return nil
}

func looksLikeAbsoluteSubtitleLocator(value string) bool {
	lower := strings.ToLower(value)
	if strings.Contains(lower, "://") || strings.HasPrefix(lower, "file:") ||
		strings.HasPrefix(value, "/") || strings.HasPrefix(value, `\`) {
		return true
	}
	return len(value) >= 3 && ((value[0] >= 'a' && value[0] <= 'z') ||
		(value[0] >= 'A' && value[0] <= 'Z')) && value[1] == ':' &&
		(value[2] == '/' || value[2] == '\\')
}

func invalidSubtitlePreferencef(format string, arguments ...any) error {
	return fmt.Errorf("%w: %s", ErrInvalidSubtitlePreference, fmt.Sprintf(format, arguments...))
}

func (s *Store) PruneAccountSubtitlePreferenceEvents(ctx context.Context, now time.Time) (int64, error) {
	cutoff := now.UTC().Add(-subtitlePreferenceEventRetention).UnixMilli()
	result, err := s.db.ExecContext(ctx, `
		DELETE FROM account_subtitle_preference_events
		WHERE (subject_id, profile_id, event_id) IN (
			SELECT candidate.subject_id, candidate.profile_id, candidate.event_id
			FROM account_subtitle_preference_events AS candidate
			WHERE candidate.received_at < ?
				AND candidate.client_changed_at = candidate.changed_at
				AND NOT EXISTS (
					SELECT 1 FROM account_subtitle_preferences AS preference
					WHERE preference.subject_id=candidate.subject_id
						AND preference.profile_id=candidate.profile_id
						AND preference.event_id=candidate.event_id
				)
			ORDER BY candidate.received_at, candidate.subject_id, candidate.profile_id, candidate.event_id
			LIMIT 10000
		)
	`, cutoff)
	if err != nil {
		return 0, err
	}
	return result.RowsAffected()
}

func (s *Store) maybePruneAccountSubtitlePreferenceEvents(now time.Time) {
	s.subtitlePreferenceMaintenanceMu.Lock()
	if !s.lastSubtitlePreferenceEventPrune.IsZero() &&
		now.Sub(s.lastSubtitlePreferenceEventPrune) < subtitlePreferencePruneEvery {
		s.subtitlePreferenceMaintenanceMu.Unlock()
		return
	}
	s.lastSubtitlePreferenceEventPrune = now
	s.subtitlePreferenceMaintenanceMu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, err := s.PruneAccountSubtitlePreferenceEvents(ctx, now); err != nil {
		log.Printf("account subtitle preference event pruning failed: %v", redactError(err))
		s.subtitlePreferenceMaintenanceMu.Lock()
		if s.lastSubtitlePreferenceEventPrune.Equal(now) {
			s.lastSubtitlePreferenceEventPrune = time.Time{}
		}
		s.subtitlePreferenceMaintenanceMu.Unlock()
	}
}
