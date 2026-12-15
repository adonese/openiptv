package main

import (
	"testing"
	"time"
)

func TestContinueWatchingKeepsWatched4KSourceAfterEarlierSortingHDAlias(t *testing.T) {
	hd := versionMedia("a-hd", "Bad Sisters [HD]", 2022, nil)
	fourK := versionMedia("z-4k", "Bad Sisters [4K]", 2022, nil)
	store := newVersionFixture(t, []Media{hd, fourK})
	hdEpisodes := cacheVersionEpisodes(t, store, hd)
	fourKEpisodes := cacheVersionEpisodes(t, store, fourK)
	if hd.ID >= fourK.ID || hdEpisodes[0].ID >= fourKEpisodes[0].ID {
		t.Fatal("fixture does not put HD before watched 4K in the feed's media-ID order")
	}
	scope := versionScope(t, store, "selected-source-owner")
	request := ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000,
		PlayedAt: time.Now().UTC().Add(-time.Minute), EventID: "watched-selected-4k",
	}
	for _, completed := range []bool{false, true} {
		if completed {
			request.PositionMS = request.DurationMS
			request.PlayedAt = request.PlayedAt.Add(time.Second)
			request.EventID = "completed-selected-4k"
		}
		if _, _, err := store.AccountPutProgress(t.Context(), scope, fourKEpisodes[0].ID, request); err != nil {
			t.Fatal(err)
		}
		origin, err := progressOrigin(t.Context(), store.db, &scope, request.EventID)
		if err != nil || origin.MediaID != fourKEpisodes[0].ID || origin.ParentSeriesID != fourK.ID {
			t.Fatalf("lost actual 4K origin: %+v err=%v", origin, err)
		}
		aliasState, err := store.AccountPlaybackState(t.Context(), scope, hdEpisodes[0].ID)
		if err != nil || aliasState.EventID != request.EventID || aliasState.PositionMS != request.PositionMS {
			t.Fatalf("HD checkpoint was not shared: %+v err=%v", aliasState, err)
		}
		feed, err := store.AccountFeed(t.Context(), scope, feedOptions{ContentType: ContentSeries, Limit: 1, IncludeLocked: true})
		if err != nil || len(feed.Sections) == 0 || len(feed.Sections[0].Items) != 1 {
			t.Fatalf("unexpected continuation feed=%+v err=%v", feed, err)
		}
		want := fourKEpisodes[0]
		if completed {
			want = fourKEpisodes[1]
		}
		item := feed.Sections[0].Items[0]
		if item.MediaID != want.ID || item.Episode == nil || item.Episode.StreamURL != want.StreamURL ||
			item.ParentSeries == nil || item.ParentSeries.ID != fourK.ID {
			t.Fatalf("completed=%t chose alias instead of watched 4K: %+v want=%s", completed, item, want.ID)
		}
	}
}

// 2026-11-06: the owner watched "GR - Son-In-Law (2026)" and Continue watching showed
// "PT - O Genro 2026". Seven copies share the checkpoint; PT has the lowest id, GR is the origin.
func TestContinueWatchingKeepsThePlayedMovieCopyWhenALowerIdCopySharesItsCheckpoint(t *testing.T) {
	names := []struct{ remote, name string }{
		{"1969234", "PT - O Genro 2026"}, {"1969266", "GR - Son-In-Law (2026)"},
		{"1971071", "AR-SUBS - Son-In-Law (2026)"}, {"1976451", "4K-NF - Son-in-Law (2026)"},
		{"1978525", "NF - Son-in-Law (2026)"}, {"1978555", "AL - Son-in-Law (2026)"},
		{"1981047", "SC - Son-in-Law (2026)"},
	}
	copies := make([]Media, 0, len(names))
	for _, copy := range names {
		media := versionMedia(copy.remote, copy.name, 2026, map[string]string{"tmdb_id": "1651233"})
		media.Type, media.CategoryRemoteID = ContentMovie, "movies"
		media.ID = stableMediaID(1, ContentMovie, media.RemoteID)
		copies = append(copies, media)
	}
	pt, gr := copies[0], copies[1]
	if pt.ID >= gr.ID {
		t.Fatal("fixture does not put PT before the watched GR copy in id order")
	}
	store := newVersionFixture(t, copies)
	scope := versionScope(t, store, "son-in-law-owner")
	request := ProgressMutationRequest{
		PositionMS: 458901, DurationMS: 6232000,
		PlayedAt: time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond), EventID: "0a866c56-0ff5-407a-86a1-de5b66f7e72d",
	}
	if _, _, err := store.AccountPutProgress(t.Context(), scope, gr.ID, request); err != nil {
		t.Fatal(err)
	}
	origin, err := progressOrigin(t.Context(), store.db, &scope, request.EventID)
	if err != nil || origin.MediaID != gr.ID {
		t.Fatalf("origin=%+v err=%v", origin, err)
	}
	for _, copy := range copies {
		state, err := store.AccountPlaybackState(t.Context(), scope, copy.ID)
		if err != nil || state.EventID != request.EventID || state.PositionMS != request.PositionMS {
			t.Fatalf("%s did not share the checkpoint: %+v err=%v", copy.Name, state, err)
		}
	}
	for _, options := range []feedOptions{
		{ContentType: ContentMovie, Limit: 30, IncludeLocked: true},
		{Limit: 30, IncludeLocked: true},
		{ContentType: ContentMovie, Limit: 30, IncludeLocked: true, ContinuationOnly: true},
		{ContentType: ContentMovie, Limit: 30, IncludeLocked: true, Layout: feedLayoutBrowse},
	} {
		feed, err := store.AccountFeed(t.Context(), scope, options)
		if err != nil {
			t.Fatal(err)
		}
		var continuation []FeedItem
		for _, section := range feed.Sections {
			if section.ID == FeedSectionContinuation {
				continuation = append(continuation, section.Items...)
			}
		}
		if len(continuation) != 1 || continuation[0].MediaID != gr.ID || continuation[0].SourceOrigin == nil ||
			continuation[0].SourceOrigin.MediaID != gr.ID || !continuation[0].SourceOrigin.Available {
			ids := []string{}
			for _, item := range continuation {
				ids = append(ids, item.MediaID)
			}
			t.Fatalf("options=%+v continuation=%v, want only the played GR copy %s", options, ids, gr.ID)
		}
	}
}

// sonInLawCopies publishes seven editions of one film and plays the GR one, so
// shared progress copies the viewing to all seven.
func sonInLawCopies(t *testing.T) (*Store, AccountScope, []Media, Media) {
	t.Helper()
	names := []struct{ remote, name string }{
		{"1969234", "PT - O Genro 2026"}, {"1969266", "GR - Son-In-Law (2026)"},
		{"1971071", "AR-SUBS - Son-In-Law (2026)"}, {"1976451", "4K-NF - Son-in-Law (2026)"},
		{"1978525", "NF - Son-in-Law (2026)"}, {"1978555", "AL - Son-in-Law (2026)"},
		{"1981047", "SC - Son-in-Law (2026)"},
	}
	copies := make([]Media, 0, len(names))
	for _, copy := range names {
		media := versionMedia(copy.remote, copy.name, 2026, map[string]string{"tmdb_id": "1651233"})
		media.Type, media.CategoryRemoteID = ContentMovie, "movies"
		media.ID = stableMediaID(1, ContentMovie, media.RemoteID)
		copies = append(copies, media)
	}
	store := newVersionFixture(t, copies)
	scope := versionScope(t, store, "son-in-law-owner")
	played := copies[1]
	if _, _, err := store.AccountPutProgress(t.Context(), scope, played.ID, ProgressMutationRequest{
		PositionMS: 458901, DurationMS: 6232000,
		PlayedAt: time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond), EventID: "5e0f63a4-3c55-4f1e-9a43-55f0b1c2d7aa",
	}); err != nil {
		t.Fatal(err)
	}
	return store, scope, copies, played
}

func movieContinuation(t *testing.T, store *Store, scope AccountScope) []FeedItem {
	t.Helper()
	feed, err := store.AccountFeed(t.Context(), scope, feedOptions{Limit: 30, IncludeLocked: true})
	if err != nil {
		t.Fatal(err)
	}
	var continuation []FeedItem
	for _, section := range feed.Sections {
		if section.ID == FeedSectionContinuation {
			continuation = append(continuation, section.Items...)
		}
	}
	return continuation
}

// Continue watching stops at the played copy only when it resolves. A played
// copy that left the catalog still yields one current copy of the film.
func TestContinueWatchingFallsBackToACurrentCopyWhenThePlayedOneLeft(t *testing.T) {
	store, scope, copies, played := sonInLawCopies(t)
	if _, err := store.db.ExecContext(t.Context(), `UPDATE media SET generation=generation-1 WHERE id=?`, played.ID); err != nil {
		t.Fatal(err)
	}
	continuation := movieContinuation(t, store, scope)
	if len(continuation) != 1 || continuation[0].MediaID == played.ID {
		t.Fatalf("continuation=%+v, want one current copy other than the played %s", continuation, played.ID)
	}
	current := false
	for _, copy := range copies {
		current = current || copy.ID == continuation[0].MediaID
	}
	if !current {
		t.Fatalf("continuation chose %s, not a copy of the film", continuation[0].MediaID)
	}
}

// A hidden category hides every copy, read once for the whole Continue
// watching read; a played copy hidden on its own gives way to another copy.
func TestContinueWatchingHidesEveryCopyInAHiddenCategory(t *testing.T) {
	store, scope, _, played := sonInLawCopies(t)
	if _, err := store.db.ExecContext(t.Context(), `UPDATE media SET hidden=1 WHERE id=?`, played.ID); err != nil {
		t.Fatal(err)
	}
	if continuation := movieContinuation(t, store, scope); len(continuation) != 1 || continuation[0].MediaID == played.ID {
		t.Fatalf("continuation=%+v, want one visible copy other than the hidden played one", continuation)
	}
	if _, err := store.db.ExecContext(t.Context(), `
		UPDATE categories SET hidden=1 WHERE provider_id=1 AND type=? AND remote_id='movies'
	`, ContentMovie); err != nil {
		t.Fatal(err)
	}
	if continuation := movieContinuation(t, store, scope); len(continuation) != 0 {
		t.Fatalf("hidden category leaked %d continuation items: %+v", len(continuation), continuation)
	}
}
