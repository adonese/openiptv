package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestAccountHiddenChannelLWWIdempotencyTombstoneAndIsolation(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	live := insertHiddenChannelTestMedia(t, store, "live-hidden-1", ContentLive)
	scopeA, err := store.EnsureAccountScope(t.Context(), "hidden-account-A")
	if err != nil {
		t.Fatal(err)
	}
	scopeB, err := store.EnsureAccountScope(t.Context(), "hidden-account-B")
	if err != nil {
		t.Fatal(err)
	}
	base := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	hide := HiddenChannelMutationRequest{ChangedAt: base, EventID: "hidden-b"}

	first, applied, err := store.PutAccountHiddenChannel(t.Context(), scopeA, live.ID, hide)
	if err != nil || !applied || !first.Hidden || first.Revision != 1 || first.EventID != hide.EventID {
		t.Fatalf("first state=%+v applied=%t err=%v", first, applied, err)
	}
	replay, applied, err := store.PutAccountHiddenChannel(t.Context(), scopeA, live.ID, hide)
	if err != nil || applied || replay != first {
		t.Fatalf("replay state=%+v applied=%t err=%v", replay, applied, err)
	}
	if _, _, err := store.RemoveAccountHiddenChannel(t.Context(), scopeA, live.ID, hide); !errors.Is(err, ErrHiddenChannelEventConflict) {
		t.Fatalf("event conflict error=%v", err)
	}

	olderUnhide := HiddenChannelMutationRequest{
		ChangedAt: base.Add(-time.Second), EventID: "hidden-older-remove",
	}
	state, applied, err := store.RemoveAccountHiddenChannel(t.Context(), scopeA, live.ID, olderUnhide)
	if err != nil || applied || !state.Hidden || state.EventID != hide.EventID {
		t.Fatalf("older unhide state=%+v applied=%t err=%v", state, applied, err)
	}
	equalLower := HiddenChannelMutationRequest{ChangedAt: base, EventID: "hidden-a"}
	state, applied, err = store.RemoveAccountHiddenChannel(t.Context(), scopeA, live.ID, equalLower)
	if err != nil || applied || !state.Hidden || state.EventID != hide.EventID {
		t.Fatalf("equal lower state=%+v applied=%t err=%v", state, applied, err)
	}
	equalHigher := HiddenChannelMutationRequest{ChangedAt: base, EventID: "hidden-z"}
	state, applied, err = store.RemoveAccountHiddenChannel(t.Context(), scopeA, live.ID, equalHigher)
	if err != nil || !applied || state.Hidden || state.EventID != equalHigher.EventID || state.Revision != 2 {
		t.Fatalf("equal higher tombstone=%+v applied=%t err=%v", state, applied, err)
	}

	offlineOlderHide := HiddenChannelMutationRequest{
		ChangedAt: base.Add(-500 * time.Millisecond), EventID: "hidden-offline-older-hide",
	}
	state, applied, err = store.PutAccountHiddenChannel(t.Context(), scopeA, live.ID, offlineOlderHide)
	if err != nil || applied || state.Hidden || state.EventID != equalHigher.EventID {
		t.Fatalf("older hide resurrected state=%+v applied=%t err=%v", state, applied, err)
	}

	states, err := store.AccountHiddenChannels(t.Context(), scopeA, 10)
	if err != nil || len(states) != 1 || states[0].Hidden {
		t.Fatalf("account A states=%+v err=%v", states, err)
	}
	states, err = store.AccountHiddenChannels(t.Context(), scopeB, 10)
	if err != nil || len(states) != 0 {
		t.Fatalf("account B states=%+v err=%v", states, err)
	}

	// The preference deliberately has no media foreign key: an unhide must
	// remain writable and pullable after a catalog replacement drops the row.
	if _, err := store.db.ExecContext(t.Context(), `DELETE FROM media WHERE id=?`, live.ID); err != nil {
		t.Fatal(err)
	}
	removedAfterRotation, applied, err := store.RemoveAccountHiddenChannel(
		t.Context(), scopeA, live.ID,
		HiddenChannelMutationRequest{ChangedAt: base.Add(time.Second), EventID: "hidden-after-rotation"},
	)
	if err != nil || !applied || removedAfterRotation.Hidden || removedAfterRotation.Revision != 3 {
		t.Fatalf("post-rotation tombstone=%+v applied=%t err=%v", removedAfterRotation, applied, err)
	}
}

func TestAccountHiddenChannelValidationAndFutureClamp(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	live := insertHiddenChannelTestMedia(t, store, "live-hidden-validation", ContentLive)
	neverHidden := insertHiddenChannelTestMedia(t, store, "live-unhide-first", ContentLive)
	scope, err := store.EnsureAccountScope(t.Context(), "hidden-validation")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Truncate(time.Millisecond)
	if _, _, err := store.PutAccountHiddenChannel(t.Context(), scope, movie.ID,
		HiddenChannelMutationRequest{ChangedAt: now, EventID: "hidden-movie"},
	); !errors.Is(err, ErrUnsupportedHiddenChannelMediaType) {
		t.Fatalf("movie hide error=%v", err)
	}
	if _, _, err := store.PutAccountHiddenChannel(t.Context(), scope, "opaque:missing",
		HiddenChannelMutationRequest{ChangedAt: now, EventID: "hidden-missing"},
	); !errors.Is(err, ErrHiddenChannelMediaNotFound) {
		t.Fatalf("missing hide error=%v", err)
	}
	if _, _, err := store.PutAccountHiddenChannel(t.Context(), scope, live.ID,
		HiddenChannelMutationRequest{ChangedAt: now, EventID: "bad event id"},
	); !errors.Is(err, ErrInvalidHiddenChannel) {
		t.Fatalf("invalid event error=%v", err)
	}
	unhidden, applied, err := store.RemoveAccountHiddenChannel(t.Context(), scope, neverHidden.ID,
		HiddenChannelMutationRequest{ChangedAt: now, EventID: "hidden-unhide-first"})
	if err != nil || !applied || unhidden.Hidden || unhidden.Revision != 1 {
		t.Fatalf("first unhide tombstone=%+v applied=%t err=%v", unhidden, applied, err)
	}
	canonical, applied, err := store.PutAccountHiddenChannel(t.Context(), scope, neverHidden.ID,
		HiddenChannelMutationRequest{
			ChangedAt: now.Add(-time.Second), EventID: "hidden-delayed-before-unhide",
		})
	if err != nil || applied || canonical.Hidden || canonical.EventID != "hidden-unhide-first" {
		t.Fatalf("delayed hide after first unhide=%+v applied=%t err=%v", canonical, applied, err)
	}

	future := now.Add(maximumFuturePlayedAtSkew + time.Hour)
	state, applied, err := store.PutAccountHiddenChannel(t.Context(), scope, live.ID,
		HiddenChannelMutationRequest{ChangedAt: future, EventID: "hidden-future"})
	if err != nil || !applied || !state.Hidden || !state.ChangedAt.Before(future) ||
		time.Since(state.ChangedAt) > time.Minute {
		t.Fatalf("future-clamped state=%+v applied=%t err=%v", state, applied, err)
	}
	var clientChangedAt, changedAt int64
	if err := store.db.QueryRow(`
		SELECT client_changed_at, changed_at
		FROM account_hidden_channel_events
		WHERE subject_id=? AND profile_id=? AND event_id='hidden-future'
	`, scope.Subject, scope.ProfileID).Scan(&clientChangedAt, &changedAt); err != nil {
		t.Fatal(err)
	}
	if clientChangedAt != future.UnixMilli() || changedAt == clientChangedAt {
		t.Fatalf("future event client_changed_at=%d changed_at=%d", clientChangedAt, changedAt)
	}
}

func TestConcurrentAccountHiddenChannelsConvergeOnNewestOrderingKey(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	live := insertHiddenChannelTestMedia(t, store, "live-hidden-concurrent", ContentLive)
	scope, err := store.EnsureAccountScope(t.Context(), "hidden-concurrent")
	if err != nil {
		t.Fatal(err)
	}
	base := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	const workers = 20
	start := make(chan struct{})
	errorsFound := make(chan error, workers)
	var wait sync.WaitGroup
	for index := 0; index < workers; index++ {
		index := index
		wait.Add(1)
		go func() {
			defer wait.Done()
			<-start
			request := HiddenChannelMutationRequest{
				ChangedAt: base.Add(time.Duration(index) * time.Millisecond),
				EventID:   fmt.Sprintf("hidden-concurrent-%02d", index),
			}
			var err error
			if index%2 == 0 {
				_, _, err = store.PutAccountHiddenChannel(context.Background(), scope, live.ID, request)
			} else {
				_, _, err = store.RemoveAccountHiddenChannel(context.Background(), scope, live.ID, request)
			}
			if err != nil {
				errorsFound <- err
			}
		}()
	}
	close(start)
	wait.Wait()
	close(errorsFound)
	for err := range errorsFound {
		t.Errorf("concurrent hidden channel mutation: %v", err)
	}
	state, err := store.AccountHiddenChannel(t.Context(), scope, live.ID)
	if err != nil {
		t.Fatal(err)
	}
	if state.Hidden || state.EventID != "hidden-concurrent-19" ||
		!state.ChangedAt.Equal(base.Add(19*time.Millisecond)) {
		t.Fatalf("canonical concurrent hidden-channel state=%+v", state)
	}
	var eventCount int
	if err := store.db.QueryRow(`
		SELECT COUNT(*) FROM account_hidden_channel_events
		WHERE subject_id=? AND profile_id=? AND media_id=?
	`, scope.Subject, scope.ProfileID, live.ID).Scan(&eventCount); err != nil {
		t.Fatal(err)
	}
	if eventCount != workers {
		t.Fatalf("hidden-channel events=%d, want %d", eventCount, workers)
	}
}

func TestAccountHiddenChannelAPIContract(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	live := insertHiddenChannelTestMedia(t, store, "live-hidden-api", ContentLive)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{
		"token-a": {Subject: "hidden-api-A"},
		"token-b": {Subject: "hidden-api-B"},
	})
	handler := service.Routes()
	changedAt := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond).Format(time.RFC3339Nano)
	body := fmt.Sprintf(`{"changed_at":%q,"event_id":"hidden-api-put"}`, changedAt)

	unauthorized := performAccountRequest(handler, http.MethodGet, "/v1/me/hidden-channels", "", "")
	if unauthorized.Code != http.StatusUnauthorized {
		t.Fatalf("unauthorized status=%d body=%s", unauthorized.Code, unauthorized.Body.String())
	}
	assertPrivateNoStore(t, unauthorized)

	put := performAccountRequest(handler, http.MethodPut, "/v1/me/hidden-channels/"+live.ID, body, "token-a")
	if put.Code != http.StatusOK {
		t.Fatalf("PUT status=%d body=%s", put.Code, put.Body.String())
	}
	var putResult HiddenChannelMutationResponse
	if err := json.Unmarshal(put.Body.Bytes(), &putResult); err != nil {
		t.Fatal(err)
	}
	if !putResult.Applied || !putResult.State.Hidden || putResult.State.MediaID != live.ID ||
		strings.Contains(put.Body.String(), "profile_id") {
		t.Fatalf("PUT response=%s", put.Body.String())
	}
	get := performAccountRequest(handler, http.MethodGet, "/v1/me/hidden-channels/"+live.ID, "", "token-a")
	listA := performAccountRequest(handler, http.MethodGet, "/v1/me/hidden-channels?limit=10", "", "token-a")
	listB := performAccountRequest(handler, http.MethodGet, "/v1/me/hidden-channels", "", "token-b")
	if get.Code != http.StatusOK || listA.Code != http.StatusOK ||
		!strings.Contains(listA.Body.String(), live.ID) {
		t.Fatalf("GET=%d %s LIST=%d %s", get.Code, get.Body.String(), listA.Code, listA.Body.String())
	}
	if listB.Code != http.StatusOK || strings.Contains(listB.Body.String(), live.ID) {
		t.Fatalf("account B list=%d %s", listB.Code, listB.Body.String())
	}
	for _, response := range []*httptest.ResponseRecorder{put, get, listA, listB} {
		assertPrivateNoStore(t, response)
	}

	profile := performAccountRequest(handler, http.MethodGet,
		"/v1/me/hidden-channels?profile_id=default", "", "token-a")
	if profile.Code != http.StatusBadRequest {
		t.Fatalf("profile query=%d %s", profile.Code, profile.Body.String())
	}
	eventConflict := performAccountRequest(handler, http.MethodDelete,
		"/v1/me/hidden-channels/"+live.ID, body, "token-a")
	if eventConflict.Code != http.StatusConflict ||
		!strings.Contains(eventConflict.Body.String(), `"code":"event_id_conflict"`) {
		t.Fatalf("event conflict=%d body=%s", eventConflict.Code, eventConflict.Body.String())
	}
	unknown := performAccountRequest(handler, http.MethodPut, "/v1/me/hidden-channels/"+live.ID,
		fmt.Sprintf(`{"changed_at":%q,"event_id":"unknown","hidden":true}`, changedAt), "token-a")
	if unknown.Code != http.StatusBadRequest {
		t.Fatalf("unknown field status=%d body=%s", unknown.Code, unknown.Body.String())
	}
	movieResponse := performAccountRequest(handler, http.MethodPut, "/v1/me/hidden-channels/"+movie.ID,
		fmt.Sprintf(`{"changed_at":%q,"event_id":"hidden-api-movie"}`, changedAt), "token-a")
	if movieResponse.Code != http.StatusUnprocessableEntity {
		t.Fatalf("movie status=%d body=%s", movieResponse.Code, movieResponse.Body.String())
	}
	deleteResponse := performAccountRequest(handler, http.MethodDelete, "/v1/me/hidden-channels/"+live.ID,
		fmt.Sprintf(`{"changed_at":%q,"event_id":"hidden-api-delete"}`,
			time.Now().UTC().Format(time.RFC3339Nano)), "token-a")
	if deleteResponse.Code != http.StatusOK || !strings.Contains(deleteResponse.Body.String(), `"hidden":false`) {
		t.Fatalf("DELETE status=%d body=%s", deleteResponse.Code, deleteResponse.Body.String())
	}
	pulledTombstone := performAccountRequest(handler, http.MethodGet,
		"/v1/me/hidden-channels/"+live.ID, "", "token-a")
	if pulledTombstone.Code != http.StatusOK ||
		!strings.Contains(pulledTombstone.Body.String(), `"hidden":false`) {
		t.Fatalf("tombstone GET=%d body=%s", pulledTombstone.Code, pulledTombstone.Body.String())
	}
}

func TestAccountHiddenChannelPageUsesStableKeysetOrder(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "hidden-keyset-account")
	if err != nil {
		t.Fatal(err)
	}
	changedAt := time.Date(2026, 8, 23, 10, 30, 0, 0, time.UTC)
	for i, eventID := range []string{
		"hidden-keyset-a", "hidden-keyset-d", "hidden-keyset-b", "hidden-keyset-c",
	} {
		media := insertHiddenChannelTestMedia(t, store, fmt.Sprintf("live-keyset-%d", i), ContentLive)
		if _, applied, err := store.PutAccountHiddenChannel(
			t.Context(), scope, media.ID,
			HiddenChannelMutationRequest{ChangedAt: changedAt, EventID: eventID},
		); err != nil || !applied {
			t.Fatalf("mutation %s applied=%t err=%v", eventID, applied, err)
		}
	}

	first, next, err := store.AccountHiddenChannelsPage(
		t.Context(), scope, 2, accountHiddenChannelCursor{},
	)
	if err != nil {
		t.Fatal(err)
	}
	cursor, err := parseAccountHiddenChannelCursor(next, scope)
	if err != nil {
		t.Fatal(err)
	}
	second, finalCursor, err := store.AccountHiddenChannelsPage(t.Context(), scope, 2, cursor)
	if err != nil {
		t.Fatal(err)
	}
	if finalCursor != "" {
		t.Fatalf("final cursor=%q", finalCursor)
	}
	states := append(first, second...)
	want := []string{
		"hidden-keyset-d", "hidden-keyset-c", "hidden-keyset-b", "hidden-keyset-a",
	}
	if len(states) != len(want) {
		t.Fatalf("states=%d, want %d", len(states), len(want))
	}
	for i := range want {
		if states[i].EventID != want[i] {
			t.Fatalf("state[%d].event_id=%q, want %q", i, states[i].EventID, want[i])
		}
	}
}

func TestAccountHiddenChannelPullPaginatesPastHardCapWithTombstones(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "hidden-page-A")
	if err != nil {
		t.Fatal(err)
	}
	const total = 503
	base := time.Date(2026, 8, 23, 12, 0, 0, 0, time.UTC).UnixMilli()
	tx, err := store.db.BeginTx(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	for i := 0; i < total; i++ {
		mediaID := fmt.Sprintf("opaque:live:%04d", i)
		if _, err := tx.ExecContext(t.Context(), `
			INSERT INTO account_hidden_channels(
				subject_id, profile_id, media_id, hidden, changed_at,
				event_id, updated_at, revision
			) VALUES(?, ?, ?, ?, ?, ?, ?, 1)
		`, scope.Subject, scope.ProfileID, mediaID, i%2, base-int64(i),
			fmt.Sprintf("hidden-page-%04d", i), base+1); err != nil {
			_ = tx.Rollback()
			t.Fatal(err)
		}
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}

	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{
		"token-a": {Subject: scope.Subject},
		"token-b": {Subject: "hidden-page-B"},
	})
	handler := service.Routes()
	firstResponse := performAccountRequest(
		handler, http.MethodGet, "/v1/me/hidden-channels?limit=500", "", "token-a",
	)
	if firstResponse.Code != http.StatusOK {
		t.Fatalf("first page=%d body=%s", firstResponse.Code, firstResponse.Body.String())
	}
	var first ListResponse[AccountHiddenChannel]
	if err := json.Unmarshal(firstResponse.Body.Bytes(), &first); err != nil {
		t.Fatal(err)
	}
	if len(first.Items) != 500 || !strings.HasPrefix(first.NextCursor, accountHiddenChannelCursorPrefix) {
		t.Fatalf("first page items=%d next_cursor=%q", len(first.Items), first.NextCursor)
	}

	secondResponse := performAccountRequest(handler, http.MethodGet,
		"/v1/me/hidden-channels?limit=500&cursor="+url.QueryEscape(first.NextCursor), "", "token-a")
	if secondResponse.Code != http.StatusOK {
		t.Fatalf("second page=%d body=%s", secondResponse.Code, secondResponse.Body.String())
	}
	var second ListResponse[AccountHiddenChannel]
	if err := json.Unmarshal(secondResponse.Body.Bytes(), &second); err != nil {
		t.Fatal(err)
	}
	if len(second.Items) != total-500 || second.NextCursor != "" ||
		strings.Contains(secondResponse.Body.String(), `"next_cursor"`) {
		t.Fatalf("second page items=%d next_cursor=%q body=%s",
			len(second.Items), second.NextCursor, secondResponse.Body.String())
	}

	seen := make(map[string]bool, total)
	tombstones := 0
	for _, state := range append(first.Items, second.Items...) {
		if seen[state.MediaID] {
			t.Fatalf("duplicate state %q", state.MediaID)
		}
		seen[state.MediaID] = true
		if !state.Hidden {
			tombstones++
		}
	}
	if len(seen) != total || tombstones != (total+1)/2 {
		t.Fatalf("states=%d tombstones=%d, want states=%d tombstones=%d",
			len(seen), tombstones, total, (total+1)/2)
	}
	for i := 0; i < total; i++ {
		if !seen[fmt.Sprintf("opaque:live:%04d", i)] {
			t.Fatalf("missing state %d", i)
		}
	}

	otherAccount := performAccountRequest(handler, http.MethodGet,
		"/v1/me/hidden-channels?cursor="+url.QueryEscape(first.NextCursor), "", "token-b")
	if otherAccount.Code != http.StatusBadRequest {
		t.Fatalf("cross-account cursor=%d body=%s", otherAccount.Code, otherAccount.Body.String())
	}
	malformed := performAccountRequest(handler, http.MethodGet,
		"/v1/me/hidden-channels?cursor=hc1.invalid", "", "token-a")
	if malformed.Code != http.StatusBadRequest {
		t.Fatalf("malformed cursor=%d body=%s", malformed.Code, malformed.Body.String())
	}
	duplicate := performAccountRequest(handler, http.MethodGet,
		"/v1/me/hidden-channels?cursor=a&cursor=b", "", "token-a")
	if duplicate.Code != http.StatusBadRequest {
		t.Fatalf("duplicate cursor=%d body=%s", duplicate.Code, duplicate.Body.String())
	}
	for _, response := range []*httptest.ResponseRecorder{
		firstResponse, secondResponse, otherAccount, malformed, duplicate,
	} {
		assertPrivateNoStore(t, response)
	}
}

func TestAccountSyncHiddenChannelsIsIdempotentAndOutOfOrderSafe(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	live := insertHiddenChannelTestMedia(t, store, "live-hidden-sync", ContentLive)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{
		"token-a": {Subject: "hidden-sync-A"},
		"token-b": {Subject: "hidden-sync-B"},
		"token-c": {Subject: "hidden-sync-C"},
	})
	handler := service.Routes()
	base := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	hideBody := hiddenChannelSyncBody("sync-hidden-hide", live.ID, "UPSERT", base)

	first := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", hideBody, "token-a")
	if first.Code != http.StatusOK {
		t.Fatalf("first sync=%d body=%s", first.Code, first.Body.String())
	}
	var firstResult AccountSyncBatchResponse
	if err := json.Unmarshal(first.Body.Bytes(), &firstResult); err != nil {
		t.Fatal(err)
	}
	if len(firstResult.Results) != 1 || firstResult.Results[0].Kind != accountSyncKindHiddenChannel ||
		!firstResult.Results[0].Accepted || firstResult.Results[0].AlreadyAccepted ||
		!firstResult.Results[0].StateApplied {
		t.Fatalf("first sync result=%+v", firstResult.Results)
	}
	replay := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", hideBody, "token-a")
	if replay.Code != http.StatusOK {
		t.Fatalf("replay sync=%d body=%s", replay.Code, replay.Body.String())
	}
	var replayResult AccountSyncBatchResponse
	if err := json.Unmarshal(replay.Body.Bytes(), &replayResult); err != nil {
		t.Fatal(err)
	}
	if len(replayResult.Results) != 1 || !replayResult.Results[0].AlreadyAccepted ||
		!replayResult.Results[0].StateApplied {
		t.Fatalf("replay result=%+v", replayResult.Results)
	}

	removeBody := hiddenChannelSyncBody("sync-hidden-remove", live.ID, "REMOVE", base.Add(2*time.Second))
	remove := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", removeBody, "token-a")
	if remove.Code != http.StatusOK || !strings.Contains(remove.Body.String(), `"state_applied":true`) {
		t.Fatalf("remove sync=%d body=%s", remove.Code, remove.Body.String())
	}
	olderBody := hiddenChannelSyncBody("sync-hidden-older", live.ID, "UPSERT", base.Add(time.Second))
	older := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", olderBody, "token-a")
	if older.Code != http.StatusOK || !strings.Contains(older.Body.String(), `"state_applied":false`) {
		t.Fatalf("older sync=%d body=%s", older.Code, older.Body.String())
	}
	scopeA, err := store.EnsureAccountScope(t.Context(), "hidden-sync-A")
	if err != nil {
		t.Fatal(err)
	}
	state, err := store.AccountHiddenChannel(t.Context(), scopeA, live.ID)
	if err != nil || state.Hidden || state.EventID != "sync-hidden-remove" {
		t.Fatalf("canonical state=%+v err=%v", state, err)
	}

	conflicting := hiddenChannelSyncBody("sync-hidden-hide", live.ID, "REMOVE", base)
	conflict := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", conflicting, "token-a")
	if conflict.Code != http.StatusConflict || !strings.Contains(conflict.Body.String(), `"code":"event_id_conflict"`) {
		t.Fatalf("conflict=%d body=%s", conflict.Code, conflict.Body.String())
	}
	otherAccount := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", hideBody, "token-b")
	if otherAccount.Code != http.StatusOK || !strings.Contains(otherAccount.Body.String(), `"already_accepted":false`) {
		t.Fatalf("other account=%d body=%s", otherAccount.Code, otherAccount.Body.String())
	}

	// A bad hidden-channel target rejects the fully preflighted mixed request
	// before its otherwise valid progress mutation reaches either ledger.
	invalidBatch := fmt.Sprintf(`{
		"progress":[{"event_id":"hidden-preflight-progress","media_id":%q,"operation":"UPSERT","position_ms":1,"duration_ms":6000000,"completed":false,"played_at":%q}],
		"hidden_channels":[{"event_id":"hidden-preflight-movie","media_id":%q,"operation":"UPSERT","changed_at":%q}]
	}`, movie.ID, base.Format(time.RFC3339Nano), movie.ID, base.Format(time.RFC3339Nano))
	invalid := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", invalidBatch, "token-c")
	if invalid.Code != http.StatusUnprocessableEntity {
		t.Fatalf("invalid mixed sync=%d body=%s", invalid.Code, invalid.Body.String())
	}
	scopeC, err := store.EnsureAccountScope(t.Context(), "hidden-sync-C")
	if err != nil {
		t.Fatal(err)
	}
	var syncRows, progressRows int
	if err := store.db.QueryRow(`
		SELECT COUNT(*) FROM account_sync_events WHERE subject_id=? AND profile_id=?
	`, scopeC.Subject, scopeC.ProfileID).Scan(&syncRows); err != nil {
		t.Fatal(err)
	}
	if err := store.db.QueryRow(`
		SELECT COUNT(*) FROM account_playback_events
		WHERE subject_id=? AND profile_id=? AND event_id='hidden-preflight-progress'
	`, scopeC.Subject, scopeC.ProfileID).Scan(&progressRows); err != nil {
		t.Fatal(err)
	}
	if syncRows != 0 || progressRows != 0 {
		t.Fatalf("invalid batch wrote sync=%d progress=%d", syncRows, progressRows)
	}
}

func TestSQLiteHiddenChannelMigrationPreservesSyncLedgerAndExpandsKind(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "hidden-channel-upgrade.db"))
	defer db.Close()
	if err := applySchemaMigrations(t.Context(), db, mainSchemaMigrations[:19]); err != nil {
		t.Fatal(err)
	}
	store := &Store{db: db}
	scope, err := store.EnsureAccountScope(t.Context(), "hidden-migration-account")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(`
		INSERT INTO account_sync_events(
			subject_id, profile_id, event_id, mutation_kind, payload_hash,
			status, state_applied, received_at, accepted_at
		) VALUES(?, ?, 'before-hidden', 'progress', ?, 'ACCEPTED', 1, 1, 2)
	`, scope.Subject, scope.ProfileID, strings.Repeat("a", 64)); err != nil {
		t.Fatal(err)
	}
	if err := applySchemaMigrations(t.Context(), db, mainSchemaMigrations); err != nil {
		t.Fatal(err)
	}
	if !tableExists(t, db, "account_hidden_channels") ||
		!tableExists(t, db, "account_hidden_channel_events") ||
		!indexExists(t, db, "account_hidden_channels_list") {
		t.Fatal("hidden-channel migration did not create its state, event, and list schema")
	}
	var preserved int
	if err := db.QueryRow(`
		SELECT COUNT(*) FROM account_sync_events
		WHERE subject_id=? AND profile_id=? AND event_id='before-hidden'
			AND mutation_kind='progress' AND state_applied=1
	`, scope.Subject, scope.ProfileID).Scan(&preserved); err != nil || preserved != 1 {
		t.Fatalf("preserved sync rows=%d err=%v", preserved, err)
	}
	if _, err := db.Exec(`
		INSERT INTO account_sync_events(
			subject_id, profile_id, event_id, mutation_kind, payload_hash,
			status, state_applied, received_at
		) VALUES(?, ?, 'after-hidden', 'hidden_channel', ?, 'PENDING', 0, 3)
	`, scope.Subject, scope.ProfileID, strings.Repeat("b", 64)); err != nil {
		t.Fatalf("expanded hidden_channel sync kind was rejected: %v", err)
	}
	var mediaForeignKeys int
	if err := db.QueryRow(`
		SELECT COUNT(*) FROM pragma_foreign_key_list('account_hidden_channels')
		WHERE "table"='media'
	`).Scan(&mediaForeignKeys); err != nil {
		t.Fatal(err)
	}
	if mediaForeignKeys != 0 {
		t.Fatal("hidden channel tombstones must survive catalog row replacement")
	}
}

func TestSQLiteHiddenChannelMigrationRollbackRefusesStateLoss(t *testing.T) {
	db := openMigrationTestDB(t, filepath.Join(t.TempDir(), "hidden-channel-rollback.db"))
	defer db.Close()
	if err := applySchemaMigrations(t.Context(), db, mainSchemaMigrations[:20]); err != nil {
		t.Fatal(err)
	}
	store := &Store{db: db}
	scope, err := store.EnsureAccountScope(t.Context(), "hidden-rollback-account")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(`
		INSERT INTO account_hidden_channels(
			subject_id, profile_id, media_id, hidden, changed_at,
			event_id, updated_at, revision
		) VALUES(?, ?, 'opaque:live:retained', 0, 1, 'retained-unhide', 2, 1)
	`, scope.Subject, scope.ProfileID); err != nil {
		t.Fatal(err)
	}
	migration := mainSchemaMigrations[19]
	if err := rollbackSchemaMigration(t.Context(), db, migration); err == nil {
		t.Fatal("non-empty hidden-channel migration rollback unexpectedly succeeded")
	}
	if !tableExists(t, db, "account_hidden_channels") {
		t.Fatal("failed rollback did not retain the hidden-channel state table")
	}
	var latest int
	if err := db.QueryRow(`SELECT MAX(version) FROM schema_migrations`).Scan(&latest); err != nil {
		t.Fatal(err)
	}
	if latest != migration.Version {
		t.Fatalf("failed rollback changed schema version to %d", latest)
	}
}

func insertHiddenChannelTestMedia(t *testing.T, store *Store, remoteID, mediaType string) Media {
	t.Helper()
	now := time.Now().UTC().Truncate(time.Millisecond)
	media := Media{
		ID: stableMediaID(defaultProviderID, mediaType, remoteID), ProviderID: defaultProviderID,
		RemoteID: remoteID, Type: mediaType, Name: "Hidden channel fixture",
		StreamURL: "https://stream.invalid/" + remoteID,
	}
	if _, err := store.db.ExecContext(t.Context(), `
		INSERT INTO media(
			id, provider_id, remote_id, type, name, stream_url,
			generation, created_at, updated_at, last_seen_at
		) VALUES(?, ?, ?, ?, ?, ?, 1, ?, ?, ?)
	`, media.ID, media.ProviderID, media.RemoteID, media.Type, media.Name, media.StreamURL,
		now.UnixMilli(), now.UnixMilli(), now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	return media
}

func hiddenChannelSyncBody(eventID, mediaID, operation string, changedAt time.Time) string {
	return fmt.Sprintf(`{"hidden_channels":[{"event_id":%q,"media_id":%q,"operation":%q,"changed_at":%q}]}`,
		eventID, mediaID, operation, changedAt.Format(time.RFC3339Nano))
}
