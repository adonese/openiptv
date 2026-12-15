package main

import (
	"context"
	"reflect"
	"testing"
	"time"
)

func TestContinuationCacheFreshRequestsSeeWatchRemovalAndIdentityConflicts(t *testing.T) {
	hd := versionMedia("a-hd", "Bad Sisters [HD]", 2022, map[string]string{"tmdb": "154385"})
	fourK := versionMedia("z-4k", "Bad Sisters [4K]", 2022, nil)
	store := newVersionFixture(t, []Media{hd, fourK})
	hdEpisodes, fourKEpisodes := cacheVersionEpisodes(t, store, hd), cacheVersionEpisodes(t, store, fourK)
	scope := versionScope(t, store, "fresh-continuation-reader")
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
	at := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	watch := func(episode Episode, event string, playedAt time.Time) {
		t.Helper()
		state, applied, err := store.AccountPutProgress(ctx, scope, episode.ID, ProgressMutationRequest{
			PositionMS: 120000, DurationMS: 600000, PlayedAt: playedAt, EventID: event,
		})
		if err != nil || !applied || state.EventID != event {
			t.Fatalf("watch applied=%t state=%+v err=%v", applied, state, err)
		}
	}
	read := func(want *Episode, event string, playedAt time.Time) {
		t.Helper()
		feed, err := store.AccountFeed(ctx, scope, feedOptions{ContentType: ContentSeries, Limit: 1, IncludeLocked: true})
		if err != nil {
			t.Fatal(err)
		}
		items := feed.Sections[0].Items
		if want == nil {
			if len(items) != 0 {
				t.Fatalf("cleared continuation was resurrected: %+v", items)
			}
			return
		}
		if len(items) != 1 || items[0].MediaID != want.ID || items[0].Episode == nil || items[0].Episode.StreamURL != want.StreamURL ||
			items[0].Progress == nil || items[0].Progress.EventID != event || items[0].ContinuationType != ContinuationTypeContinue {
			t.Fatalf("fresh request retained stale continuation: %+v", items)
		}
		assertSourceOrigin(t, items[0].SourceOrigin, *want, event, playedAt, true)
	}
	watch(fourKEpisodes[0], "first-4k", at)
	read(&fourKEpisodes[0], "first-4k", at)
	watch(hdEpisodes[0], "newer-hd", at.Add(time.Minute))
	read(&hdEpisodes[0], "newer-hd", at.Add(time.Minute))
	if _, applied, err := store.AccountRemoveProgress(ctx, scope, fourKEpisodes[0].ID, RemoveProgressRequest{
		EventID: "clear-group", PlayedAt: at.Add(2 * time.Minute),
	}); err != nil || !applied {
		t.Fatalf("remove applied=%t err=%v", applied, err)
	}
	read(nil, "", time.Time{})
	watch(fourKEpisodes[0], "resume-4k", at.Add(3*time.Minute))
	read(&fourKEpisodes[0], "resume-4k", at.Add(3*time.Minute))

	anchor, err := contentIdentityByID(ctx, store.db, fourKEpisodes[0].ID)
	if err != nil {
		t.Fatal(err)
	}
	readAliases := func() []progressTarget {
		t.Helper()
		readCtx := withProgressIdentityReads(ctx, &scope)
		progressIdentityReads(readCtx).continuation = newContinuationReadCache(&scope)
		aliases, err := progressAliasesForIdentity(readCtx, store.db, anchor)
		if err != nil {
			t.Fatal(err)
		}
		return aliases
	}
	if aliases := readAliases(); len(aliases) != 2 {
		t.Fatalf("initial aliases=%+v want two", aliases)
	}
	// The unknown-ID actual source cannot bridge two incompatible known IDs.
	// Its unchanged identity is intentionally the same cache key on each request.
	conflict := versionMedia("conflicting-id", "Bad Sisters", 2022, map[string]string{"tmdb": "999"})
	publishVersionFixture(t, store, 1, []Media{hd, fourK, conflict})
	cacheVersionEpisodes(t, store, conflict)
	if aliases := readAliases(); len(aliases) != 1 || aliases[0].MediaID != fourKEpisodes[0].ID {
		t.Fatalf("fresh request reused an ambiguous alias cohort: %+v", aliases)
	}
	read(&fourKEpisodes[0], "resume-4k", at.Add(3*time.Minute))
	// HD's own older event remains valid; the newer unknown-ID source must no
	// longer replace it once that source would bridge incompatible known IDs.
	state, err := store.AccountPlaybackState(ctx, scope, hdEpisodes[0].ID)
	if err != nil || state.EventID != "newer-hd" {
		t.Fatalf("new conflict retained another offer's projected event: %+v err=%v", state, err)
	}
	assertSourceOrigin(t, state.SourceOrigin, hdEpisodes[0], "newer-hd", at.Add(time.Minute), true)
	if progressIdentityReads(ctx) != nil {
		t.Fatal("read or mutation leaked a request cache into the parent context")
	}
}

func TestContinuationCacheCopiesRowsAndBypassesOtherAccountScopes(t *testing.T) {
	a, b := versionMovie("a", "Cache fixture [HD]", 2022, nil), versionMovie("b", "Cache fixture [4K]", 2022, nil)
	store := newVersionFixture(t, []Media{a, b})
	owner, peer := versionScope(t, store, "cache-owner"), versionScope(t, store, "cache-peer")
	second := AccountScope{Subject: owner.Subject, ProfileID: "second", StorageProfileID: accountStorageProfileID(owner.Subject, "second")}
	if _, err := store.db.Exec(`INSERT INTO profiles(id,name,created_at,updated_at) VALUES(?,'Second',0,0)`, second.StorageProfileID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`INSERT INTO account_profiles(subject_id,profile_id,storage_profile_id,created_at,updated_at) VALUES(?,?,?,0,0)`, second.Subject, second.ProfileID, second.StorageProfileID); err != nil {
		t.Fatal(err)
	}
	at := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	for _, test := range []struct {
		scope AccountScope
		event string
	}{
		{owner, "owner-event"}, {peer, "peer-event"}, {second, "second-profile-event"},
	} {
		if _, _, err := store.AccountPutProgress(t.Context(), test.scope, a.ID, ProgressMutationRequest{
			PositionMS: 120000, DurationMS: 600000, PlayedAt: at, EventID: test.event,
		}); err != nil {
			t.Fatal(err)
		}
	}
	ctx := withProgressIdentityReads(context.WithValue(t.Context(), accountScopeContextKey{}, owner), &owner)
	progressIdentityReads(ctx).continuation = newContinuationReadCache(&owner)
	queries := &countedProgressReads{sqlQueryer: store.db}
	anchor, err := contentIdentityByID(ctx, store.db, a.ID)
	if err != nil {
		t.Fatal(err)
	}
	aliases, err := progressAliasesForIdentity(ctx, queries, anchor)
	if err != nil || len(aliases) != 2 {
		t.Fatalf("aliases=%+v err=%v", aliases, err)
	}
	wantAliases := append([]progressTarget(nil), aliases...)
	aliases[0].MediaID = "caller-mutated-alias"
	aliases, err = progressAliasesForIdentity(ctx, queries, anchor)
	if err != nil || !reflect.DeepEqual(aliases, wantAliases) {
		t.Fatalf("first caller mutated cached aliases: %+v err=%v", aliases, err)
	}
	aliases[0].MediaID = "caller-mutated-cache-hit"
	aliases, err = progressAliasesForIdentity(ctx, queries, anchor)
	if err != nil || !reflect.DeepEqual(aliases, wantAliases) {
		t.Fatalf("cache-hit caller mutated cached aliases: %+v err=%v", aliases, err)
	}
	states, err := queryAliasPlaybackStates(ctx, queries, &owner, aliases)
	if err != nil || len(states) != 2 {
		t.Fatalf("owner states=%+v err=%v", states, err)
	}
	wantStates := append([]PlaybackState(nil), states...)
	states[0].EventID = "caller-mutated-state"
	states, err = queryAliasPlaybackStates(ctx, queries, &owner, aliases)
	if err != nil || !reflect.DeepEqual(states, wantStates) {
		t.Fatalf("first caller mutated cached states: %+v err=%v", states, err)
	}
	states[0].EventID = "caller-mutated-state-hit"
	states, err = queryAliasPlaybackStates(ctx, queries, &owner, aliases)
	if err != nil || !reflect.DeepEqual(states, wantStates) {
		t.Fatalf("cache-hit caller mutated cached states: %+v err=%v", states, err)
	}
	works, err := queryProgressWorkStates(ctx, queries, &owner, &anchor)
	if err != nil || len(works) != 1 {
		t.Fatalf("owner works=%+v err=%v", works, err)
	}
	wantWorks := append([]progressWorkState(nil), works...)
	works[0].State.EventID = "caller-mutated-work"
	works, err = queryProgressWorkStates(ctx, queries, &owner, &anchor)
	if err != nil || !reflect.DeepEqual(works, wantWorks) {
		t.Fatalf("first caller mutated cached works: %+v err=%v", works, err)
	}
	works[0].Identity.MediaID = "caller-mutated-work-hit"
	works, err = queryProgressWorkStates(ctx, queries, &owner, &anchor)
	if err != nil || !reflect.DeepEqual(works, wantWorks) {
		t.Fatalf("cache-hit caller mutated cached works: %+v err=%v", works, err)
	}
	for _, test := range []struct {
		scope AccountScope
		event string
	}{
		{peer, "peer-event"}, {second, "second-profile-event"},
	} {
		before := queries.count
		states, err = queryAliasPlaybackStates(ctx, queries, &test.scope, aliases)
		if err != nil || len(states) != 2 || queries.count != before+1 {
			t.Fatalf("scope did not bypass raw-state cache: states=%+v queries=%d err=%v", states, queries.count-before, err)
		}
		for _, state := range states {
			if state.EventID != test.event {
				t.Fatalf("scope received another account's event: %+v", state)
			}
		}
		before = queries.count
		works, err = queryProgressWorkStates(ctx, queries, &test.scope, &anchor)
		if err != nil || len(works) != 1 || works[0].State.EventID != test.event || queries.count != before+1 {
			t.Fatalf("scope did not bypass work cache: works=%+v queries=%d err=%v", works, queries.count-before, err)
		}
	}
	before := queries.count
	states, err = queryAliasPlaybackStates(ctx, queries, &owner, aliases)
	if err != nil || !reflect.DeepEqual(states, wantStates) || queries.count != before {
		t.Fatalf("other scopes overwrote owner cache: states=%+v queries=%d err=%v", states, queries.count-before, err)
	}
	works, err = queryProgressWorkStates(ctx, queries, &owner, &anchor)
	if err != nil || !reflect.DeepEqual(works, wantWorks) || queries.count != before {
		t.Fatalf("other scopes overwrote owner work cache: works=%+v queries=%d err=%v", works, queries.count-before, err)
	}
}
