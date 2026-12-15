package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"reflect"
	"testing"
	"time"
)

type countedProgressReads struct {
	sqlQueryer
	count int
}

type countedProjectionTx struct {
	*countedProgressReads
	tx     *sql.Tx
	writes int
}

func (q *countedProjectionTx) ExecContext(ctx context.Context, query string, args ...any) (sql.Result, error) {
	q.writes++
	return q.tx.ExecContext(ctx, query, args...)
}

func TestPlaybackCheckpointBatchesCopyReadsAndWrites(t *testing.T) {
	for _, size := range []int{1, 30, 127} {
		t.Run(fmt.Sprint(size), func(t *testing.T) {
			movies := make([]Media, size)
			for i := range movies {
				movies[i] = versionMovie(fmt.Sprintf("copy-%d", i), "A Shared Film", 2019, nil)
			}
			store := newVersionFixture(t, movies)
			scope := versionScope(t, store, "checkpoint-viewer")
			ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
			saved, _, err := store.AccountPutProgress(ctx, scope, movies[0].ID, ProgressMutationRequest{
				PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().UTC().Add(-time.Minute), EventID: "first",
			})
			if err != nil {
				t.Fatal(err)
			}
			tx, err := store.db.BeginTx(ctx, nil)
			if err != nil {
				t.Fatal(err)
			}
			defer tx.Rollback()
			root, err := contentIdentityByID(ctx, tx, movies[0].ID)
			if err != nil {
				t.Fatal(err)
			}
			aliases, err := progressAliasesForIdentity(ctx, tx, root)
			if err != nil || len(aliases) != size {
				t.Fatalf("got %d aliases: %v", len(aliases), err)
			}
			q := &countedProjectionTx{countedProgressReads: &countedProgressReads{sqlQueryer: tx}, tx: tx}
			next := saved
			next.EventID, next.PositionMS, next.PlayedAt = "next", 180000, saved.PlayedAt.Add(time.Second)
			if err := putProgressOrigin(ctx, tx, &scope, next.EventID, root); err != nil {
				t.Fatal(err)
			}
			if err := fanoutPlaybackState(ctx, q, &scope, aliases, next); err != nil {
				t.Fatal(err)
			}
			t.Logf("%d copies: %d reads, %d writes", size, q.count, q.writes)
			batches := (size + playbackProjectionBatch - 1) / playbackProjectionBatch
			if q.count > 4*batches || q.writes > batches {
				t.Errorf("per-copy work for %d copies: %d queries, %d writes", size, q.count, q.writes)
			}
			// A replay and a delayed save must not advance revisions or rewind.
			for _, state := range []PlaybackState{next, saved} {
				if err := fanoutPlaybackState(ctx, tx, &scope, aliases, state); err != nil {
					t.Fatal(err)
				}
			}
			got, err := queryAliasPlaybackStates(ctx, tx, &scope, aliases)
			if err != nil || len(got) != size {
				t.Fatalf("stored %d: %v", len(got), err)
			}
			for _, state := range got {
				if state.EventID != next.EventID || state.PositionMS != next.PositionMS || state.Revision != saved.Revision+1 {
					t.Fatalf("unexpected version after replays: %+v", state)
				}
			}
		})
	}
}

func (q *countedProgressReads) QueryContext(ctx context.Context, query string, args ...any) (*sql.Rows, error) {
	q.count++
	return q.sqlQueryer.QueryContext(ctx, query, args...)
}

func (q *countedProgressReads) QueryRowContext(ctx context.Context, query string, args ...any) *sql.Row {
	q.count++
	return q.sqlQueryer.QueryRowContext(ctx, query, args...)
}

func TestProgressReadCacheBatchesProjectionsWithoutChangingIdentityChecks(t *testing.T) {
	media := make([]Media, 30)
	for i := range media {
		media[i] = versionMovie(fmt.Sprintf("projection-%d", i), "Lost", 0, nil)
	}
	store := newVersionFixture(t, media)
	scope := versionScope(t, store, "projection-reader")
	if _, _, err := store.AccountPutProgress(t.Context(), scope, media[0].ID, ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().Add(-time.Minute), EventID: "shared-read-event",
	}); err != nil {
		t.Fatal(err)
	}
	states, err := queryPlaybackStates(t.Context(), store.db, `SELECT media_id, media_type, parent_series_id,
		position_ms, duration_ms, completed, removed, played_at, event_id, updated_at, revision
		FROM account_playback_progress WHERE subject_id=? AND profile_id=? ORDER BY media_id`, scope.Subject, scope.ProfileID)
	if err != nil || len(states) != len(media) {
		t.Fatalf("projected states=%d err=%v", len(states), err)
	}
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
	uncached := &countedProgressReads{sqlQueryer: store.db}
	for _, state := range states {
		if matches, err := stateMatchesCurrentIdentity(ctx, uncached, &scope, state, state.MediaID); err != nil || !matches {
			t.Fatalf("uncached projection match=%t err=%v", matches, err)
		}
	}
	cached := &countedProgressReads{sqlQueryer: store.db}
	readCtx := withProgressIdentityReads(ctx, &scope)
	if err := preloadProgressIdentityReads(readCtx, cached, &scope, states); err != nil {
		t.Fatal(err)
	}
	for _, state := range states {
		if matches, err := stateMatchesCurrentIdentity(readCtx, cached, &scope, state, state.MediaID); err != nil || !matches {
			t.Fatalf("cached projection match=%t err=%v", matches, err)
		}
	}
	if cached.count > 3 || uncached.count < 10*cached.count {
		t.Fatalf("identity reads were not reused: uncached=%d cached=%d", uncached.count, cached.count)
	}
	t.Logf("30 projections: identity statements %d -> %d", uncached.count, cached.count)
	if err := attachPlaybackSourceOrigins(readCtx, cached, &scope, states); err != nil {
		t.Fatal(err)
	}
	if cached.count > 7 {
		t.Fatalf("origin plus exact-work serialization caused per-projection reads: %d", cached.count)
	}
	for _, state := range states {
		if state.SourceOrigin == nil || state.SourceOrigin.MediaID != media[0].ID || !state.SourceOrigin.Available {
			t.Fatalf("projection did not retain available original source: %+v", state.SourceOrigin)
		}
		if state.ExactWork == nil || state.ExactWork.Root.ID != state.MediaID || len(state.ExactWork.RootIDs) != len(media) ||
			len(state.ExactWork.Witnesses) != 1 || state.ExactWork.Witnesses[0].CanonicalTitle != "lost" {
			t.Fatalf("projection lost current root or complete deduplicated cohort: %+v", state.ExactWork)
		}
	}
	baseline := append([]PlaybackState(nil), states...)
	for i := range baseline {
		baseline[i].ExactWork = nil
	}
	before, err := json.Marshal(ListResponse[PlaybackState]{Items: baseline})
	if err != nil {
		t.Fatal(err)
	}
	after, err := json.Marshal(ListResponse[PlaybackState]{Items: states})
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("30 projections including actual origin and exact work: %d statements; serialized bytes %d -> %d", cached.count, len(before), len(after))
	// A cold page may contain only aliases, with per-row times left over from
	// older clients. Read the omitted source once and use its canonical event time.
	aliases := make([]PlaybackState, 0, len(states)-1)
	for _, state := range states {
		if state.MediaID != media[0].ID {
			state.PlayedAt = state.PlayedAt.Add(time.Hour)
			aliases = append(aliases, state)
		}
	}
	cold := &countedProgressReads{sqlQueryer: store.db}
	if err := attachPlaybackSourceOrigins(withProgressIdentityReads(ctx, &scope), cold, &scope, aliases); err != nil {
		t.Fatal(err)
	}
	if cold.count > 9 {
		t.Fatalf("cold alias origin plus exact-work evidence caused per-row reads: %d", cold.count)
	}
	for _, state := range aliases {
		if state.SourceOrigin == nil || state.SourceOrigin.MediaID != media[0].ID || !state.SourceOrigin.PlayedAt.Equal(states[0].SourceOrigin.PlayedAt) {
			t.Fatalf("cold alias inferred its own source/time: %+v", state.SourceOrigin)
		}
	}
	otherScope := scope
	otherScope.ProfileID = "another-profile"
	if err := preloadProgressIdentityReads(readCtx, cached, &otherScope, states); err == nil {
		t.Fatal("accepted preloading a different account scope")
	}

	// A later request must see newly introduced ambiguity, rather than reuse
	// the previous request's accepted cohort or projected origins.
	media = append(media, versionMovie("known-original", "Lost", 2004, nil), versionMovie("known-remake", "Lost", 2018, nil))
	publishVersionFixture(t, store, 1, media)
	readCtx = withProgressIdentityReads(ctx, &scope)
	if err := preloadProgressIdentityReads(readCtx, store.db, &scope, states); err != nil {
		t.Fatal(err)
	}
	for _, state := range states {
		want := state.MediaID == media[0].ID // Actual source history remains valid.
		uncachedMatch, err := stateMatchesCurrentIdentity(ctx, store.db, &scope, state, state.MediaID)
		if err != nil || uncachedMatch != want {
			t.Fatalf("new uncached request match=%t want=%t err=%v", uncachedMatch, want, err)
		}
		cachedMatch, err := stateMatchesCurrentIdentity(readCtx, store.db, &scope, state, state.MediaID)
		if err != nil || cachedMatch != uncachedMatch {
			t.Fatalf("new cached request match=%t want=%t err=%v", cachedMatch, uncachedMatch, err)
		}
	}
}

func TestConflictFreeBrowsePageKeepsPayloadAndBatchesMatchingReads(t *testing.T) {
	media := make([]Media, 500)
	for i := range media {
		media[i] = versionMovie(fmt.Sprintf("browse-%03d", i), fmt.Sprintf("Fixture film %03d", i), 2000+i%20, nil)
	}
	store := newVersionFixture(t, media)
	scope := versionScope(t, store, "bounded-browse-owner")
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
	queries := &countedProgressReads{sqlQueryer: store.db}
	items, _, err := store.listMediaAtGeneration(ctx, queries, 1, ListMediaOptions{Type: ContentMovie, Limit: 500, IncludeLocked: true})
	if err != nil || len(items) != 500 {
		t.Fatalf("browse rows=%d err=%v", len(items), err)
	}
	before, err := json.Marshal(ListResponse[Media]{Items: items})
	if err != nil {
		t.Fatal(err)
	}
	if err := attachBrowseExactWork(withProgressIdentityReads(ctx, &scope), queries, items); err != nil {
		t.Fatal(err)
	}
	for _, item := range items {
		if item.ExactWork != nil {
			t.Fatalf("conflict-free import row grew authoritative metadata: %+v", item.ExactWork)
		}
	}
	after, err := json.Marshal(ListResponse[Media]{Items: items})
	if err != nil {
		t.Fatal(err)
	}
	if string(before) != string(after) || queries.count > 5 {
		t.Fatalf("bounded browse regressed: payload %d -> %d bytes, %d read statements", len(before), len(after), queries.count)
	}
	t.Logf("500 conflict-free roots: payload %d -> %d bytes; %d read statements including media query", len(before), len(after), queries.count)
}

func TestVersionListBatchesVisibilityAndDetails(t *testing.T) {
	items := make([]Media, progressIdentityReadBatch+3)
	for i := range items {
		items[i] = versionMovie(fmt.Sprintf("edition-%03d", i), "Same Movie", 2024, nil)
	}
	// The chosen copy and one peer have no provider category. Another copy
	// is individually locked and all remaining peers use the movie category.
	items[0].CategoryRemoteID, items[1].CategoryRemoteID = "", ""
	items[2].Locked = true
	store := newVersionFixture(t, items)
	scope := versionScope(t, store, "versions-reader")
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
	check := func(includeLocked bool, want, locked int) {
		t.Helper()
		queries := &countedProgressReads{sqlQueryer: store.db}
		got, err := readSourceVersions(ctx, queries, items[0].ID, versionOptions{includeLocked: includeLocked})
		if err != nil || got.ExactWork == nil || got.ExactWork.Root.ID != items[0].ID || len(got.Items) != want {
			t.Fatalf("got %d versions, expected %d, err=%v", len(got.Items), want, err)
		}
		if queries.count > 9 {
			t.Fatalf("per-copy queries returned: %d reads for %d versions", queries.count, want)
		}
		seen := map[string]bool{items[0].ID: true}
		var nLocked int
		for _, item := range got.Items {
			if seen[item.ID] || item.ExactWork == nil || item.ExactWork.Root.ID != item.ID ||
				item.ExactWork.Root.Locked != item.Locked || item.Metadata["openiptv:server_provider_name"] != "Fixture provider" {
				t.Fatalf("invalid or repeated source %s", item.ID)
			}
			seen[item.ID] = true
			if item.Locked {
				nLocked++
			}
		}
		if !seen[items[1].ID] || nLocked != locked {
			t.Fatalf("expected one uncategorized peer and %d locked versions, got %d locked", locked, nLocked)
		}
	}
	check(false, len(items)-2, 0)
	check(true, len(items)-1, 1)
	if _, err := store.db.Exec(`UPDATE categories SET locked=1 WHERE remote_id='movies'`); err != nil {
		t.Fatal(err)
	}
	check(false, 1, 0)
	check(true, len(items)-1, len(items)-2)
	if _, err := store.db.Exec(`UPDATE categories SET hidden=1 WHERE remote_id='movies'`); err != nil {
		t.Fatal(err)
	}
	check(true, 1, 0)
	if _, err := store.SeriesVersions(ctx, items[2].ID, true); err != ErrProgressTargetNotFound {
		t.Fatalf("hidden source was accepted as the selected version: %v", err)
	}
}

func TestBrowseSkipsUnneededCopyDetailsWithoutChangingTheSharedReadCache(t *testing.T) {
	media := make([]Media, 127)
	for i := range media {
		media[i] = versionMovie(fmt.Sprintf("copy-%03d", i), "Harbor Light", 2019, nil)
	}
	store := newVersionFixture(t, media)
	scope := versionScope(t, store, "browse-reader")
	ctx := withProgressIdentityReads(context.WithValue(t.Context(), accountScopeContextKey{}, scope), &scope)
	page, _, err := store.listMediaAtGeneration(ctx, store.db, 1, ListMediaOptions{Type: ContentMovie, Limit: 24})
	if err != nil || len(page) != 24 {
		t.Fatalf("page has %d rows, %v", len(page), err)
	}
	queries := &countedProgressReads{sqlQueryer: store.db}
	if err := attachBrowseExactWork(ctx, queries, page); err != nil {
		t.Fatal(err)
	}
	if queries.count != 2 || len(progressIdentityReads(ctx).exactWorks) != 0 {
		t.Fatalf("browse built unneeded copy details in %d queries", queries.count)
	}
	if err := attachMediaExactWork(ctx, queries, page[:1]); err != nil {
		t.Fatal(err)
	}
	if work := page[0].ExactWork; work == nil || len(work.RootIDs) != len(media) {
		t.Fatalf("the omitted context prevented full details later: %+v", work)
	}
	reads := queries.count
	if err := attachBrowseExactWork(ctx, queries, page); err != nil {
		t.Fatal(err)
	}
	if page[0].ExactWork != nil || queries.count != reads {
		t.Fatalf("warm browse retained a full context or repeated queries: %d -> %d", reads, queries.count)
	}
}

func TestBrowseRetainsAllConflictingCopyEvidence(t *testing.T) {
	// The missing year on a and missing IMDb ID on d must not hide an
	// ambiguity between two other candidates, even across different titles.
	a := versionMovie("a", "Harbor Light", 0, nil)
	b := versionMovie("b", "Harbor Light", 2019, nil)
	c := versionMovie("c", "Harbor Light", 2025, nil)
	d := versionMovie("d", "Northern Sky", 2010, map[string]string{"tmdb": "713"})
	e := versionMovie("e", "Ciel du nord", 2010, map[string]string{"tmdb": "713", "imdb": "tt1234567", "tvdb": "875"})
	f := versionMovie("f", "سماء الشمال", 2010, map[string]string{"imdb": "tt2345678", "tvdb": "875"})
	ordinary := versionMovie("g", "A Different Story", 2021, nil)
	store := newVersionFixture(t, []Media{a, b, c, d, e, f, ordinary})
	scope := versionScope(t, store, "mixed-reader")
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
	items := []Media{a, d, ordinary}
	for i := range items {
		items[i].Generation = 1
	}
	reference := append([]Media(nil), items...)
	if err := attachMediaExactWork(ctx, store.db, reference); err != nil {
		t.Fatal(err)
	}
	if reference[0].ExactWork == nil || len(reference[0].ExactWork.Witnesses) < 3 ||
		reference[1].ExactWork == nil || len(reference[1].ExactWork.Witnesses) < 3 || reference[2].ExactWork == nil {
		t.Fatal("fixture must expose both ambiguous cohorts and an ordinary title")
	}
	reference[2].ExactWork = nil
	ctx = withProgressIdentityReads(ctx, &scope)
	for pass := 0; pass < 2; pass++ {
		if err := attachBrowseExactWork(ctx, store.db, items); err != nil {
			t.Fatal(err)
		}
		for i := range items {
			got, want := items[i].ExactWork, reference[i].ExactWork
			if !reflect.DeepEqual(got, want) {
				t.Fatalf("pass %d root %d: %+v, expected %+v", pass, i, got, want)
			}
		}
	}
}
