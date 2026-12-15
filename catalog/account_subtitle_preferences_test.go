package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestAccountSubtitlePreferenceLWWIdempotencyTombstoneAndIsolation(t *testing.T) {
	store, movie, _, episodes := newFeedFixture(t)
	scopeA, err := store.EnsureAccountScope(t.Context(), "subtitle-account-A")
	if err != nil {
		t.Fatal(err)
	}
	scopeB, err := store.EnsureAccountScope(t.Context(), "subtitle-account-B")
	if err != nil {
		t.Fatal(err)
	}
	base := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond)
	request := SubtitlePreferencePutRequest{
		Selection: SubtitleSelection{Kind: subtitleSelectionEmbedded, Embedded: &EmbeddedSubtitleSelection{
			TrackID: " subtitle-en ", Language: "EN_us", Label: " English ",
			MIMEType: "Text/VTT", RoleFlags: 1, SelectionFlags: 2,
		}},
		DelayMS: 250, ChangedAt: base, EventID: "preference-b",
	}
	first, applied, err := store.PutAccountSubtitlePreference(t.Context(), scopeA, movie.ID, request)
	if err != nil || !applied {
		t.Fatalf("first preference=%+v applied=%t err=%v", first, applied, err)
	}
	if first.Selection.Embedded == nil || first.Selection.Embedded.Language != "en-us" ||
		first.Selection.Embedded.MIMEType != "text/vtt" || first.DelayMS != 250 || first.Revision != 1 {
		t.Fatalf("canonical first preference=%+v", first)
	}

	replay, applied, err := store.PutAccountSubtitlePreference(t.Context(), scopeA, movie.ID, request)
	if err != nil || applied || replay.EventID != first.EventID || replay.Revision != 1 {
		t.Fatalf("replay preference=%+v applied=%t err=%v", replay, applied, err)
	}
	conflict := request
	conflict.DelayMS = 300
	if _, _, err = store.PutAccountSubtitlePreference(t.Context(), scopeA, movie.ID, conflict); !errors.Is(err, ErrSubtitlePreferenceEventConflict) {
		t.Fatalf("event conflict error=%v", err)
	}

	older := SubtitlePreferencePutRequest{
		Selection: openSubtitlesTestSelection(), DelayMS: -100,
		ChangedAt: base.Add(-time.Second), EventID: "preference-older",
	}
	state, applied, err := store.PutAccountSubtitlePreference(t.Context(), scopeA, movie.ID, older)
	if err != nil || applied || state.EventID != first.EventID {
		t.Fatalf("older preference=%+v applied=%t err=%v", state, applied, err)
	}
	equalButLower := older
	equalButLower.ChangedAt = base
	equalButLower.EventID = "preference-a"
	state, applied, err = store.PutAccountSubtitlePreference(t.Context(), scopeA, movie.ID, equalButLower)
	if err != nil || applied || state.EventID != first.EventID {
		t.Fatalf("equal lower preference=%+v applied=%t err=%v", state, applied, err)
	}
	equalButHigher := older
	equalButHigher.ChangedAt = base
	equalButHigher.EventID = "preference-z"
	state, applied, err = store.PutAccountSubtitlePreference(t.Context(), scopeA, movie.ID, equalButHigher)
	if err != nil || !applied || state.EventID != equalButHigher.EventID ||
		state.Selection.Kind != subtitleSelectionOpenSubtitles || state.Revision != 2 {
		t.Fatalf("equal higher preference=%+v applied=%t err=%v", state, applied, err)
	}

	removed, applied, err := store.RemoveAccountSubtitlePreference(t.Context(), scopeA, movie.ID,
		SubtitlePreferenceDeleteRequest{ChangedAt: base.Add(time.Second), EventID: "preference-remove"})
	if err != nil || !applied || !removed.Removed || removed.Selection.Kind != subtitleSelectionOpenSubtitles ||
		removed.DelayMS != -100 || removed.Revision != 3 {
		t.Fatalf("removed preference=%+v applied=%t err=%v", removed, applied, err)
	}
	state, applied, err = store.PutAccountSubtitlePreference(t.Context(), scopeA, movie.ID, older)
	if err != nil || applied || !state.Removed {
		t.Fatalf("older resurrection preference=%+v applied=%t err=%v", state, applied, err)
	}
	off := SubtitlePreferencePutRequest{
		Selection: SubtitleSelection{Kind: subtitleSelectionOff},
		ChangedAt: base.Add(2 * time.Second), EventID: "preference-off",
	}
	state, applied, err = store.PutAccountSubtitlePreference(t.Context(), scopeA, movie.ID, off)
	if err != nil || !applied || state.Removed || state.Selection.Kind != subtitleSelectionOff || state.DelayMS != 0 {
		t.Fatalf("later OFF preference=%+v applied=%t err=%v", state, applied, err)
	}

	episodeRequest := SubtitlePreferencePutRequest{
		Selection: openSubtitlesTestSelection(), ChangedAt: base, EventID: "episode-preference",
	}
	if _, applied, err = store.PutAccountSubtitlePreference(t.Context(), scopeA, episodes[0].ID, episodeRequest); err != nil || !applied {
		t.Fatalf("episode preference applied=%t err=%v", applied, err)
	}
	preferences, err := store.AccountSubtitlePreferences(t.Context(), scopeA, 10)
	if err != nil || len(preferences) != 2 {
		t.Fatalf("account A preferences=%+v err=%v", preferences, err)
	}
	preferences, err = store.AccountSubtitlePreferences(t.Context(), scopeB, 10)
	if err != nil || len(preferences) != 0 {
		t.Fatalf("account B preferences=%+v err=%v", preferences, err)
	}
}

func TestAccountSubtitlePreferenceValidationAndFutureClamp(t *testing.T) {
	store, movie, series, _ := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "subtitle-validation")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Truncate(time.Millisecond)
	requests := []struct {
		name      string
		selection SubtitleSelection
		delayMS   int64
	}{
		{name: "off with payload", selection: SubtitleSelection{Kind: subtitleSelectionOff, Embedded: &EmbeddedSubtitleSelection{Language: "en"}}},
		{name: "off with delay", selection: SubtitleSelection{Kind: subtitleSelectionOff}, delayMS: 1},
		{name: "embedded without identity", selection: SubtitleSelection{Kind: subtitleSelectionEmbedded, Embedded: &EmbeddedSubtitleSelection{Label: "English"}}},
		{name: "embedded URL track", selection: SubtitleSelection{Kind: subtitleSelectionEmbedded, Embedded: &EmbeddedSubtitleSelection{TrackID: "https://example.invalid/track"}}},
		{name: "embedded bad mime", selection: SubtitleSelection{Kind: subtitleSelectionEmbedded, Embedded: &EmbeddedSubtitleSelection{Language: "en", MIMEType: "video/mp4"}}},
		{name: "provider missing file", selection: SubtitleSelection{Kind: subtitleSelectionOpenSubtitles, OpenSubtitles: &OpenSubtitlesSelection{SubtitleID: "sub-1", Language: "en", Format: "srt"}}},
		{name: "provider bad id", selection: SubtitleSelection{Kind: subtitleSelectionOpenSubtitles, OpenSubtitles: &OpenSubtitlesSelection{SubtitleID: "https://example.invalid", FileID: 1, Language: "en", Format: "srt"}}},
		{name: "excess delay", selection: openSubtitlesTestSelection(), delayMS: maximumSubtitleDelayMS + 1},
	}
	for index, test := range requests {
		t.Run(test.name, func(t *testing.T) {
			_, _, err := store.PutAccountSubtitlePreference(t.Context(), scope, movie.ID, SubtitlePreferencePutRequest{
				Selection: test.selection, DelayMS: test.delayMS, ChangedAt: now,
				EventID: fmt.Sprintf("invalid-%d", index),
			})
			if !errors.Is(err, ErrInvalidSubtitlePreference) {
				t.Fatalf("validation error=%v", err)
			}
		})
	}
	seriesState, applied, err := store.PutAccountSubtitlePreference(t.Context(), scope, series.ID, SubtitlePreferencePutRequest{
		Selection: SubtitleSelection{Kind: subtitleSelectionEmbedded, Embedded: &EmbeddedSubtitleSelection{Language: "en"}},
		ChangedAt: now, EventID: "series-english",
	})
	if err != nil || !applied || seriesState.MediaID != series.ID || seriesState.Selection.Embedded == nil ||
		seriesState.Selection.Embedded.Language != "en" {
		t.Fatalf("series preference=%+v applied=%t err=%v", seriesState, applied, err)
	}
	if _, _, err := store.PutAccountSubtitlePreference(t.Context(), scope, series.ID, SubtitlePreferencePutRequest{
		Selection: openSubtitlesTestSelection(), ChangedAt: now.Add(time.Second), EventID: "series-file-invalid",
	}); !errors.Is(err, ErrInvalidSubtitlePreference) {
		t.Fatalf("series OpenSubtitles error=%v", err)
	}

	future := now.Add(maximumFuturePlayedAtSkew + time.Hour)
	state, applied, err := store.PutAccountSubtitlePreference(t.Context(), scope, movie.ID, SubtitlePreferencePutRequest{
		Selection: openSubtitlesTestSelection(), ChangedAt: future, EventID: "future-clamped",
	})
	if err != nil || !applied || !state.ChangedAt.Before(future) || time.Since(state.ChangedAt) > time.Minute {
		t.Fatalf("future-clamped state=%+v applied=%t err=%v", state, applied, err)
	}
	var clientChangedAt, changedAt int64
	if err := store.db.QueryRow(`
		SELECT client_changed_at, changed_at FROM account_subtitle_preference_events
		WHERE subject_id=? AND profile_id=? AND event_id='future-clamped'
	`, scope.Subject, scope.ProfileID).Scan(&clientChangedAt, &changedAt); err != nil {
		t.Fatal(err)
	}
	if clientChangedAt != future.UnixMilli() || changedAt == clientChangedAt {
		t.Fatalf("future event client_changed_at=%d changed_at=%d", clientChangedAt, changedAt)
	}
}

func TestConcurrentAccountSubtitlePreferencesConvergeOnNewestOrderingKey(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "subtitle-concurrent")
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
			_, _, err := store.PutAccountSubtitlePreference(context.Background(), scope, movie.ID,
				SubtitlePreferencePutRequest{
					Selection: openSubtitlesTestSelection(), DelayMS: int64(index),
					ChangedAt: base.Add(time.Duration(index) * time.Millisecond),
					EventID:   fmt.Sprintf("subtitle-concurrent-%02d", index),
				})
			if err != nil {
				errorsFound <- err
			}
		}()
	}
	close(start)
	wait.Wait()
	close(errorsFound)
	for err := range errorsFound {
		t.Errorf("concurrent subtitle preference: %v", err)
	}
	preference, err := store.AccountSubtitlePreference(t.Context(), scope, movie.ID)
	if err != nil {
		t.Fatal(err)
	}
	if preference.DelayMS != workers-1 || preference.EventID != "subtitle-concurrent-19" ||
		!preference.ChangedAt.Equal(base.Add(19*time.Millisecond)) {
		t.Fatalf("canonical subtitle preference=%+v", preference)
	}
	var eventCount int
	if err := store.db.QueryRow(`
		SELECT COUNT(*) FROM account_subtitle_preference_events
		WHERE subject_id=? AND profile_id=? AND media_id=?
	`, scope.Subject, scope.ProfileID, movie.ID).Scan(&eventCount); err != nil {
		t.Fatal(err)
	}
	if eventCount != workers {
		t.Fatalf("subtitle preference events=%d, want %d", eventCount, workers)
	}
}

func TestAccountSubtitlePreferenceAPIContract(t *testing.T) {
	store, movie, series, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{
		"token-a": {Subject: "subtitle-api-A"},
		"token-b": {Subject: "subtitle-api-B"},
	})
	handler := service.Routes()
	changedAt := time.Now().UTC().Add(-time.Minute).Truncate(time.Millisecond).Format(time.RFC3339Nano)
	body := fmt.Sprintf(`{"selection":{"kind":"OPEN_SUBTITLES","open_subtitles":{"subtitle_id":"result-17","file_id":1701,"language":"EN_us","label":"English","format":".SRT"}},"delay_ms":-250,"changed_at":%q,"event_id":"subtitle-api-put"}`, changedAt)

	unauthorized := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-preferences", "", "")
	if unauthorized.Code != http.StatusUnauthorized {
		t.Fatalf("unauthorized status=%d body=%s", unauthorized.Code, unauthorized.Body.String())
	}
	assertPrivateNoStore(t, unauthorized)

	put := performAccountRequest(handler, http.MethodPut, "/v1/me/subtitle-preferences/"+movie.ID, body, "token-a")
	if put.Code != http.StatusOK || !strings.Contains(put.Body.String(), `"language":"en-us"`) ||
		!strings.Contains(put.Body.String(), `"format":"srt"`) || strings.Contains(put.Body.String(), `profile_id`) {
		t.Fatalf("PUT status=%d body=%s", put.Code, put.Body.String())
	}
	get := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-preferences/"+movie.ID, "", "token-a")
	list := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-preferences?limit=10", "", "token-a")
	listB := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-preferences", "", "token-b")
	if get.Code != http.StatusOK || list.Code != http.StatusOK || !strings.Contains(list.Body.String(), movie.ID) {
		t.Fatalf("GET=%d %s LIST=%d %s", get.Code, get.Body.String(), list.Code, list.Body.String())
	}
	if listB.Code != http.StatusOK || strings.Contains(listB.Body.String(), movie.ID) {
		t.Fatalf("account B list=%d %s", listB.Code, listB.Body.String())
	}
	assertPrivateNoStore(t, put)
	assertPrivateNoStore(t, get)
	assertPrivateNoStore(t, list)
	assertPrivateNoStore(t, listB)

	profile := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-preferences?profile_id=default", "", "token-a")
	if profile.Code != http.StatusBadRequest {
		t.Fatalf("profile query=%d %s", profile.Code, profile.Body.String())
	}
	unknown := fmt.Sprintf(`{"selection":{"kind":"OPEN_SUBTITLES","open_subtitles":{"subtitle_id":"result-18","file_id":1801,"language":"en","format":"srt","download_url":"https://example.invalid"}},"delay_ms":0,"changed_at":%q,"event_id":"unknown"}`, changedAt)
	invalid := performAccountRequest(handler, http.MethodPut, "/v1/me/subtitle-preferences/"+movie.ID, unknown, "token-a")
	if invalid.Code != http.StatusBadRequest {
		t.Fatalf("unknown locator field status=%d body=%s", invalid.Code, invalid.Body.String())
	}
	seriesResponse := performAccountRequest(handler, http.MethodPut, "/v1/me/subtitle-preferences/"+series.ID,
		fmt.Sprintf(`{"selection":{"kind":"OFF"},"delay_ms":0,"changed_at":%q,"event_id":"series"}`, changedAt), "token-a")
	if seriesResponse.Code != http.StatusOK || !strings.Contains(seriesResponse.Body.String(), series.ID) {
		t.Fatalf("series status=%d body=%s", seriesResponse.Code, seriesResponse.Body.String())
	}
	seriesGet := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-preferences/"+series.ID, "", "token-a")
	if seriesGet.Code != http.StatusOK || !strings.Contains(seriesGet.Body.String(), `"kind":"OFF"`) {
		t.Fatalf("series GET status=%d body=%s", seriesGet.Code, seriesGet.Body.String())
	}
	deleteResponse := performAccountRequest(handler, http.MethodDelete, "/v1/me/subtitle-preferences/"+movie.ID,
		fmt.Sprintf(`{"changed_at":%q,"event_id":"subtitle-api-delete"}`, time.Now().UTC().Format(time.RFC3339Nano)), "token-a")
	if deleteResponse.Code != http.StatusOK || !strings.Contains(deleteResponse.Body.String(), `"removed":true`) {
		t.Fatalf("delete status=%d body=%s", deleteResponse.Code, deleteResponse.Body.String())
	}
}

func openSubtitlesTestSelection() SubtitleSelection {
	return SubtitleSelection{Kind: subtitleSelectionOpenSubtitles, OpenSubtitles: &OpenSubtitlesSelection{
		SubtitleID: "result-42", FileID: 4201, Language: "en", Label: "English", Format: "srt",
	}}
}

func TestSubtitleLanguageAndOffFollowCopiesWithoutTrackIDsOrTiming(t *testing.T) {
	a, b, c, remake := versionMovie("a", "Lantern", 2001, nil), versionMovie("b", "Lantern", 2001, nil), versionMovie("c", "Lantern", 2001, nil), versionMovie("remake", "Lantern", 2019, nil)
	store := newVersionFixture(t, []Media{a, b, c, remake})
	scope := versionScope(t, store, "language")
	ctx := t.Context()
	if _, err := store.playbackSubtitlePreference(ctx, scope, b.ID); !errors.Is(err, ErrSubtitlePreferenceNotFound) {
		t.Fatalf("empty account: %v", err)
	}
	at := time.Now().UTC().Add(-time.Minute)
	save := func(id, event string, selection SubtitleSelection, delay int64) {
		t.Helper()
		at = at.Add(time.Second)
		_, applied, err := store.PutAccountSubtitlePreference(ctx, scope, id, SubtitlePreferencePutRequest{Selection: selection, DelayMS: delay, ChangedAt: at, EventID: event})
		if err != nil || !applied {
			t.Fatalf("saving %s: applied %t %v", id, applied, err)
		}
	}
	save(a.ID, "embedded", SubtitleSelection{Kind: subtitleSelectionEmbedded, Embedded: &EmbeddedSubtitleSelection{TrackID: "avplay:text:7", Language: "ar", Label: "Source-specific", RoleFlags: 1}}, 500)
	for _, lang := range []string{"und", "mis", "qaa-raw", "off", "x-private"} {
		save(c.ID, "unknown-"+lang, SubtitleSelection{Kind: subtitleSelectionEmbedded, Embedded: &EmbeddedSubtitleSelection{TrackID: "avplay:text:0", Language: lang}}, -500)
		got, err := store.playbackSubtitlePreference(ctx, scope, b.ID)
		if err != nil || got.InheritedFrom != a.ID || got.MediaID != b.ID || got.DelayMS != 0 || got.Selection.Embedded == nil || *got.Selection.Embedded != (EmbeddedSubtitleSelection{Language: "ar"}) {
			t.Fatalf("borrowed embedded language with %s: %+v, %v", lang, got, err)
		}
	}
	own, err := store.playbackSubtitlePreference(ctx, scope, a.ID)
	if err != nil || own.DelayMS != 500 || own.Selection.Embedded.TrackID != "avplay:text:7" {
		t.Fatalf("changed original: %+v, %v", own, err)
	}
	if _, err := store.playbackSubtitlePreference(ctx, scope, remake.ID); !errors.Is(err, ErrSubtitlePreferenceNotFound) {
		t.Fatalf("remake inherited: %v", err)
	}
	save(c.ID, "off", SubtitleSelection{Kind: subtitleSelectionOff}, 0)
	got, err := store.playbackSubtitlePreference(ctx, scope, b.ID)
	if err != nil || got.Selection.Kind != subtitleSelectionOff || got.InheritedFrom != c.ID {
		t.Fatalf("borrowed off: %+v, %v", got, err)
	}
	if _, err := store.AccountSubtitlePreference(ctx, scope, b.ID); !errors.Is(err, ErrSubtitlePreferenceNotFound) {
		t.Fatalf("read materialized an inherited choice: %v", err)
	}
}

func TestPlaybackSubtitlePreferenceFollowsOnlyEquivalentEditions(t *testing.T) {
	a, b := blackBirdCopies()
	store := newVersionFixture(t, []Media{a, b})
	ea, eb := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b)
	scope := versionScope(t, store, "subtitle-versions")
	other := versionScope(t, store, "another-viewer")
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"viewer": {Subject: scope.Subject}})
	handler := service.Routes()
	base := time.Now().UTC().Add(-time.Hour)
	save := func(id, event string, selection SubtitleSelection, delay int64) {
		t.Helper()
		_, applied, err := store.PutAccountSubtitlePreference(t.Context(), scope, id, SubtitlePreferencePutRequest{
			Selection: selection, DelayMS: delay, ChangedAt: base, EventID: event,
		})
		if err != nil || !applied {
			t.Fatalf("save %s: applied=%t, %v", id, applied, err)
		}
	}
	save(ea[0].ID, "file", openSubtitlesTestSelection(), -750)
	save(a.ID, "series-off", SubtitleSelection{Kind: subtitleSelectionOff}, 0)
	read := func(id string) AccountSubtitlePreference {
		t.Helper()
		response := performAccountRequest(handler, http.MethodGet, "/v1/me/subtitle-preferences/"+id+"?follow_versions=1", "", "viewer")
		var result AccountSubtitlePreference
		if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &result) != nil {
			t.Fatalf("get %s: %d %s", id, response.Code, response.Body.String())
		}
		return result
	}
	if row := read(eb[0].ID); row.MediaID != eb[0].ID || row.InheritedFrom != ea[0].ID || row.DelayMS != -750 || row.Selection.OpenSubtitles.FileID != 4201 {
		t.Fatalf("borrowed episode file: %+v", row)
	}
	if row := read(b.ID); row.Selection.Kind != subtitleSelectionOff || row.InheritedFrom != a.ID {
		t.Fatalf("series policy: %+v", row)
	}
	if _, err := store.AccountSubtitlePreference(t.Context(), scope, eb[0].ID); !errors.Is(err, ErrSubtitlePreferenceNotFound) {
		t.Fatalf("playback created an exact preference: %v", err)
	}
	for _, check := range []struct {
		scope AccountScope
		id    string
	}{{other, eb[0].ID}, {scope, eb[1].ID}} {
		if _, err := store.playbackSubtitlePreference(t.Context(), check.scope, check.id); !errors.Is(err, ErrSubtitlePreferenceNotFound) {
			t.Fatalf("unexpected preference for %s: %v", check.id, err)
		}
	}
	base = base.Add(-time.Minute)
	save(eb[0].ID, "explicit-off", SubtitleSelection{Kind: subtitleSelectionOff}, 0)
	if row := read(eb[0].ID); row.InheritedFrom != "" || row.Selection.Kind != subtitleSelectionOff {
		t.Fatalf("explicit Off: %+v", row)
	}
	if _, _, err := store.RemoveAccountSubtitlePreference(t.Context(), scope, eb[0].ID, SubtitlePreferenceDeleteRequest{
		EventID: "remove", ChangedAt: time.Now().UTC(),
	}); err != nil {
		t.Fatal(err)
	}
	if row := read(eb[0].ID); !row.Removed || row.InheritedFrom != "" {
		t.Fatalf("tombstone: %+v", row)
	}

	duplicate := eb[1]
	duplicate.ID = stableMediaID(b.ProviderID, MediaTypeEpisode, "duplicate")
	parent, err := store.MediaByID(t.Context(), b.ID)
	if err != nil {
		t.Fatal(err)
	}
	if err := store.CacheEpisodes(t.Context(), *parent, append(eb, duplicate)); err != nil {
		t.Fatal(err)
	}
	save(ea[1].ID, "second-file", openSubtitlesTestSelection(), 200)
	if _, err := store.playbackSubtitlePreference(t.Context(), scope, eb[1].ID); !errors.Is(err, ErrSubtitlePreferenceNotFound) {
		t.Fatalf("borrowed subtitles across ambiguous episode coordinates: %v", err)
	}
}
