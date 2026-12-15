package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"strings"
)

const accountProgressCursorPrefix = "pc2."

type accountProgressCursor struct {
	PlayedAtMS int64  `json:"played_at_ms"`
	EventID    string `json:"event_id"`
	MediaID    string `json:"media_id"`
	Scope      string `json:"scope"`
}

func encodeAccountProgressCursor(scope AccountScope, state PlaybackState) string {
	payload, err := json.Marshal(accountProgressCursor{
		PlayedAtMS: state.PlayedAt.UnixMilli(),
		EventID:    state.EventID,
		MediaID:    state.MediaID,
		Scope:      accountProgressCursorScope(scope),
	})
	if err != nil {
		return ""
	}
	return accountProgressCursorPrefix + base64.RawURLEncoding.EncodeToString(payload)
}

func parseAccountProgressCursor(value string, scope AccountScope) (accountProgressCursor, error) {
	value = strings.TrimSpace(value)
	if value == "" {
		return accountProgressCursor{}, nil
	}
	if !strings.HasPrefix(value, accountProgressCursorPrefix) || len(value) > 2048 {
		return accountProgressCursor{}, errors.New("invalid progress cursor")
	}
	payload, err := base64.RawURLEncoding.DecodeString(strings.TrimPrefix(value, accountProgressCursorPrefix))
	if err != nil {
		return accountProgressCursor{}, errors.New("invalid progress cursor")
	}
	var cursor accountProgressCursor
	decoder := json.NewDecoder(strings.NewReader(string(payload)))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&cursor); err != nil {
		return accountProgressCursor{}, errors.New("invalid progress cursor")
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		return accountProgressCursor{}, errors.New("invalid progress cursor")
	}
	if strings.TrimSpace(cursor.EventID) == "" || len(cursor.EventID) > maxProgressEventIDLength ||
		strings.TrimSpace(cursor.MediaID) == "" || len(cursor.MediaID) > 1024 ||
		cursor.Scope != accountProgressCursorScope(scope) {
		return accountProgressCursor{}, errors.New("invalid progress cursor")
	}
	return cursor, nil
}

func (cursor accountProgressCursor) isZero() bool {
	return cursor.EventID == "" && cursor.MediaID == ""
}

func accountProgressCursorScope(scope AccountScope) string {
	digest := sha256.Sum256([]byte(scope.Subject + "\x00" + scope.ProfileID + "\x00" + scope.StorageProfileID))
	return base64.RawURLEncoding.EncodeToString(digest[:16])
}
