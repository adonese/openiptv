package main

import (
	"encoding/json"
	"testing"
	"time"
)

func TestAccountProgressCursorRoundTrip(t *testing.T) {
	state := PlaybackState{
		MediaID: "1:episode:42", EventID: "install:session:sequence",
		PlayedAt: time.Date(2026, 8, 21, 7, 2, 3, 456_000_000, time.UTC),
	}
	scope := AccountScope{Subject: "viewer", ProfileID: "default", StorageProfileID: "storage"}
	encoded := encodeAccountProgressCursor(scope, state)
	parsed, err := parseAccountProgressCursor(encoded, scope)
	if err != nil {
		t.Fatal(err)
	}
	if parsed.PlayedAtMS != state.PlayedAt.UnixMilli() || parsed.EventID != state.EventID ||
		parsed.MediaID != state.MediaID {
		t.Fatalf("parsed cursor=%+v", parsed)
	}
}

func TestAccountProgressCursorRejectsMalformedValues(t *testing.T) {
	for _, value := range []string{
		"pc3.invalid",
		"pc2.invalid",
		"pc1.invalid",
		"pc1.e30",
		"pc1.eyJwbGF5ZWRfYXRfbXMiOjEsImV2ZW50X2lkIjoiZSIsIm1lZGlhX2lkIjoibSIsInVua25vd24iOnRydWV9",
	} {
		if _, err := parseAccountProgressCursor(value, AccountScope{Subject: "viewer", ProfileID: "default"}); err == nil {
			t.Fatalf("parseAccountProgressCursor(%q) succeeded", value)
		}
	}
}

func TestAccountProgressCursorRejectsAnotherAccountOrProfile(t *testing.T) {
	scope := AccountScope{Subject: "alice", ProfileID: "default", StorageProfileID: "alice-profile"}
	encoded := encodeAccountProgressCursor(scope, PlaybackState{
		MediaID: "movie", EventID: "event", PlayedAt: time.Now().UTC(),
	})
	for _, other := range []AccountScope{
		{Subject: "bob", ProfileID: scope.ProfileID, StorageProfileID: scope.StorageProfileID},
		{Subject: scope.Subject, ProfileID: "other", StorageProfileID: scope.StorageProfileID},
		{Subject: scope.Subject, ProfileID: scope.ProfileID, StorageProfileID: "rotated-profile"},
	} {
		if _, err := parseAccountProgressCursor(encoded, other); err == nil {
			t.Fatalf("accepted cursor for another scope: %+v", other)
		}
	}
}

func TestProgressListMarshalsSnapshotRevisionOnEmptyAndPagedHistory(t *testing.T) {
	for _, response := range []ListResponse[PlaybackState]{
		{SnapshotRevision: "current"},
		{Items: []PlaybackState{{MediaID: "one"}}, NextCursor: "page2", SnapshotRevision: "current"},
	} {
		data, err := json.Marshal(response)
		if err != nil {
			t.Fatal(err)
		}
		var wire struct {
			Items    []PlaybackState `json:"items"`
			Revision string          `json:"snapshot_revision"`
			Cursor   string          `json:"next_cursor"`
		}
		if err := json.Unmarshal(data, &wire); err != nil || wire.Items == nil || len(wire.Items) != len(response.Items) || wire.Cursor != response.NextCursor || wire.Revision != response.SnapshotRevision {
			t.Fatalf("snapshot response = %s, err=%v", data, err)
		}
	}
}
