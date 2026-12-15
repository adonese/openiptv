package main

import (
	"encoding/base64"
	"strings"
	"testing"
	"time"
)

func TestAccountHiddenChannelCursorRoundTripAndScopeBinding(t *testing.T) {
	scope := AccountScope{
		Subject:          "hidden-cursor-account",
		ProfileID:        defaultProfileID,
		StorageProfileID: "storage-profile",
	}
	state := AccountHiddenChannel{
		MediaID: "1:live:42", EventID: "install:session:sequence",
		ChangedAt: time.Date(2026, 8, 23, 7, 2, 3, 456_000_000, time.UTC),
	}
	encoded := encodeAccountHiddenChannelCursor(scope, state)
	parsed, err := parseAccountHiddenChannelCursor(encoded, scope)
	if err != nil {
		t.Fatal(err)
	}
	if parsed.ChangedAtMS != state.ChangedAt.UnixMilli() || parsed.EventID != state.EventID ||
		parsed.MediaID != state.MediaID || parsed.Scope == "" {
		t.Fatalf("parsed cursor=%+v", parsed)
	}

	otherScope := scope
	otherScope.Subject = "other-hidden-cursor-account"
	if _, err := parseAccountHiddenChannelCursor(encoded, otherScope); err == nil {
		t.Fatal("cursor was accepted for a different account scope")
	}
}

func TestAccountHiddenChannelCursorRejectsMalformedValues(t *testing.T) {
	scope := AccountScope{
		Subject:          "hidden-cursor-account",
		ProfileID:        defaultProfileID,
		StorageProfileID: "storage-profile",
	}
	unknownField := base64.RawURLEncoding.EncodeToString([]byte(
		`{"changed_at_ms":1,"event_id":"e","media_id":"m","scope":"s","unknown":true}`,
	))
	for _, value := range []string{
		"hc2.invalid",
		"hc1.invalid",
		"hc1.e30",
		"hc1." + unknownField,
		"hc1." + strings.Repeat("a", 2048),
	} {
		if _, err := parseAccountHiddenChannelCursor(value, scope); err == nil {
			t.Fatalf("parseAccountHiddenChannelCursor(%q) succeeded", value)
		}
	}
	if cursor, err := parseAccountHiddenChannelCursor("", scope); err != nil || !cursor.isZero() {
		t.Fatalf("empty cursor=%+v err=%v", cursor, err)
	}
}
