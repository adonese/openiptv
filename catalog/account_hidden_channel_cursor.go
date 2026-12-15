package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"strings"
)

const accountHiddenChannelCursorPrefix = "hc1."

type accountHiddenChannelCursor struct {
	ChangedAtMS int64  `json:"changed_at_ms"`
	EventID     string `json:"event_id"`
	MediaID     string `json:"media_id"`
	Scope       string `json:"scope"`
}

func encodeAccountHiddenChannelCursor(scope AccountScope, state AccountHiddenChannel) string {
	payload, err := json.Marshal(accountHiddenChannelCursor{
		ChangedAtMS: state.ChangedAt.UnixMilli(),
		EventID:     state.EventID,
		MediaID:     state.MediaID,
		Scope:       accountHiddenChannelCursorScope(scope),
	})
	if err != nil {
		return ""
	}
	return accountHiddenChannelCursorPrefix + base64.RawURLEncoding.EncodeToString(payload)
}

func parseAccountHiddenChannelCursor(
	value string,
	scope AccountScope,
) (accountHiddenChannelCursor, error) {
	value = strings.TrimSpace(value)
	if value == "" {
		return accountHiddenChannelCursor{}, nil
	}
	if !strings.HasPrefix(value, accountHiddenChannelCursorPrefix) || len(value) > 2048 {
		return accountHiddenChannelCursor{}, errors.New("invalid hidden channel cursor")
	}
	payload, err := base64.RawURLEncoding.DecodeString(
		strings.TrimPrefix(value, accountHiddenChannelCursorPrefix),
	)
	if err != nil {
		return accountHiddenChannelCursor{}, errors.New("invalid hidden channel cursor")
	}
	var cursor accountHiddenChannelCursor
	decoder := json.NewDecoder(strings.NewReader(string(payload)))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&cursor); err != nil {
		return accountHiddenChannelCursor{}, errors.New("invalid hidden channel cursor")
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		return accountHiddenChannelCursor{}, errors.New("invalid hidden channel cursor")
	}
	if validateInteractionIdentifier(
		"event_id", cursor.EventID, maximumInteractionEventIDLength, true,
	) != nil || strings.TrimSpace(cursor.MediaID) == "" || len(cursor.MediaID) > 512 ||
		strings.Contains(cursor.MediaID, "/") ||
		cursor.Scope != accountHiddenChannelCursorScope(scope) {
		return accountHiddenChannelCursor{}, errors.New("invalid hidden channel cursor")
	}
	return cursor, nil
}

func accountHiddenChannelCursorScope(scope AccountScope) string {
	digest := sha256.Sum256([]byte(scope.Subject + "\x00" + scope.ProfileID))
	return base64.RawURLEncoding.EncodeToString(digest[:16])
}

func (cursor accountHiddenChannelCursor) isZero() bool {
	return cursor.EventID == "" && cursor.MediaID == ""
}
