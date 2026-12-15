package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"reflect"
	"sort"
	"strings"
	"testing"
	"time"
)

func TestProgressWireCarriesKnownSelectedEpisodeCoordinatesForColdImport(t *testing.T) {
	a := versionMedia("actual-hd", "Lost [HD]", 2004, map[string]string{"tmdb": "4607"})
	b := versionMedia("selected-4k", "Lost [4K]", 2004, map[string]string{"tmdb": "4607"})
	store := newVersionFixture(t, []Media{a, b})
	aEpisodes, bEpisodes := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b)
	for _, fixture := range []struct {
		root Media
		rows []Episode
	}{{a, aEpisodes}, {b, bEpisodes}} {
		fixture.rows[0].SeasonNumber = 0
		current, err := store.MediaByID(t.Context(), fixture.root.ID)
		if err != nil || current == nil {
			t.Fatalf("current root missing: %v", err)
		}
		if err := store.CacheEpisodes(t.Context(), *current, fixture.rows); err != nil {
			t.Fatal(err)
		}
	}
	scope := versionScope(t, store, "cold-target-coordinate-owner")
	if _, _, err := store.AccountPutProgress(t.Context(), scope, aEpisodes[0].ID, ProgressMutationRequest{
		PositionMS: 55000, DurationMS: 600000, PlayedAt: time.Now().UTC().Add(-time.Minute), EventID: "cold-special-shared",
	}); err != nil {
		t.Fatal(err)
	}
	state, err := store.AccountPlaybackState(t.Context(), scope, bEpisodes[0].ID)
	if err != nil || state.PositionMS != 55000 || state.ParentSeriesID != b.ID ||
		state.SourceOrigin == nil || state.SourceOrigin.MediaID != aEpisodes[0].ID ||
		state.SourceOrigin.ParentSeriesID != a.ID || state.ExactWork == nil || state.ExactWork.Root.ID != b.ID {
		t.Fatalf("fixture did not produce a selected B projection with actual A source: %+v err=%v", state, err)
	}
	payload, err := json.Marshal(state)
	if err != nil {
		t.Fatal(err)
	}
	var wire struct {
		Season  *int `json:"season_number"`
		Episode *int `json:"episode_number"`
	}
	if err := json.Unmarshal(payload, &wire); err != nil {
		t.Fatal(err)
	}
	if wire.Season == nil || wire.Episode == nil || *wire.Season != 0 || *wire.Episode != 1 {
		t.Fatal("cold progress has the selected root and shared checkpoint but omits its known target S0/E1")
	}
}

func TestPlaybackTargetCoordinatesBindTargetInsteadOfOriginAndOmitUnsafeHints(t *testing.T) {
	a, b := versionMedia("source", "Lost", 2004, nil), versionMedia("target", "Lost", 2004, nil)
	store := newVersionFixture(t, []Media{a, b})
	aEpisodes, bEpisodes := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b)
	bEpisodes[0].EpisodeNumber = 0 // Unknown coordinates must not become a cold target hint.
	bEpisodes[1].SeasonNumber, bEpisodes[1].EpisodeNumber = 0, 7
	current, err := store.MediaByID(t.Context(), b.ID)
	if err != nil || current == nil {
		t.Fatalf("current target root missing: %v", err)
	}
	if err := store.CacheEpisodes(t.Context(), *current, bEpisodes); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`INSERT INTO providers(id,name,type,base_url,user_agent,generation,created_at,updated_at)
		VALUES(2,'Foreign fixture','XTREAM','','',0,0,0)`); err != nil {
		t.Fatal(err)
	}
	foreign := versionMedia("foreign", "Lost", 2004, nil)
	foreign.ProviderID, foreign.ID = 2, stableMediaID(2, ContentSeries, foreign.RemoteID)
	publishVersionFixture(t, store, 2, []Media{foreign})
	foreignEpisodes := cacheVersionEpisodes(t, store, foreign)
	// A transport source describes a different episode. Coordinate annotations
	// must resolve the current target and never infer its coordinates from that source.
	origin := &PlaybackSourceOrigin{MediaID: aEpisodes[0].ID, MediaType: MediaTypeEpisode, ProviderID: a.ProviderID, ParentSeriesID: a.ID}
	states := []PlaybackState{
		{MediaID: bEpisodes[1].ID, MediaType: MediaTypeEpisode, ParentSeriesID: b.ID, SourceOrigin: origin},
		{MediaID: bEpisodes[0].ID, MediaType: MediaTypeEpisode, ParentSeriesID: b.ID},
		{MediaID: bEpisodes[1].ID, MediaType: ContentMovie, ParentSeriesID: b.ID},
		{MediaID: bEpisodes[1].ID, MediaType: MediaTypeEpisode, ParentSeriesID: a.ID},
		{MediaID: "1:episode:unknown", MediaType: MediaTypeEpisode, ParentSeriesID: b.ID},
		{MediaID: foreignEpisodes[0].ID, MediaType: MediaTypeEpisode, ParentSeriesID: foreign.ID},
	}
	scope := versionScope(t, store, "target-hint-owner")
	ctx := withProgressIdentityReads(context.WithValue(t.Context(), accountScopeContextKey{}, scope), &scope)
	queries := &countedProgressReads{sqlQueryer: store.db}
	if err := preloadProgressIdentityReads(ctx, queries, &scope, states); err != nil {
		t.Fatal(err)
	}
	if err := attachPlaybackExactWork(ctx, queries, states); err != nil {
		t.Fatal(err)
	}
	if queries.count > 8 {
		t.Fatalf("target hints added per-row queries: %d", queries.count)
	}
	t.Logf("six target annotations including rejected hints: %d batched reads", queries.count)
	for i, state := range states {
		payload, err := json.Marshal(state)
		if err != nil {
			t.Fatal(err)
		}
		var wire struct {
			Season  *int `json:"season_number"`
			Episode *int `json:"episode_number"`
		}
		if err := json.Unmarshal(payload, &wire); err != nil {
			t.Fatal(err)
		}
		if i == 0 {
			if wire.Season == nil || wire.Episode == nil || *wire.Season != 0 || *wire.Episode != 7 {
				t.Fatal("target S0/E7 was absent or inferred from source A's S1/E1")
			}
		} else if wire.Season != nil || wire.Episode != nil {
			t.Fatalf("unsafe target %d received coordinate identity hints", i)
		}
	}
}

func TestTargetCoordinateHintsDoNotExposeProgressAfterParentWorkReplacement(t *testing.T) {
	lost := versionMedia("retained-parent", "Lost", 2004, map[string]string{"tmdb": "4607"})
	store := newVersionFixture(t, []Media{lost})
	episodes := cacheVersionEpisodes(t, store, lost)
	scope := versionScope(t, store, "retained-target-coordinate-owner")
	if _, _, err := store.AccountPutProgress(t.Context(), scope, episodes[0].ID, ProgressMutationRequest{
		PositionMS: 55000, DurationMS: 600000, PlayedAt: time.Now().UTC().Add(-time.Minute), EventID: "old-lost-target",
	}); err != nil {
		t.Fatal(err)
	}
	dark := versionMedia(lost.RemoteID, "Dark", 2017, map[string]string{"tmdb": "70523"})
	publishVersionFixture(t, store, dark.ProviderID, []Media{dark})
	if _, err := store.AccountPlaybackState(t.Context(), scope, episodes[0].ID); !errors.Is(err, ErrProgressStateNotFound) {
		t.Fatalf("direct cold state relabeled old Lost progress under Dark: %v", err)
	}
	states, err := store.AccountPlaybackStates(t.Context(), scope, 20)
	if err != nil || len(states) != 0 {
		t.Fatalf("cold progress page exposed old work as a new target: rows=%d err=%v", len(states), err)
	}
}

func TestSharedProgressWirePreservesActualSourceAcrossEntryPoints(t *testing.T) {
	hd, fourK := versionMedia("a-hd", "Bad Sisters [HD]", 2022, nil), versionMedia("z-4k", "Bad Sisters [4K]", 2022, nil)
	store := newVersionFixture(t, []Media{hd, fourK})
	hdEpisodes, fourKEpisodes := cacheVersionEpisodes(t, store, hd), cacheVersionEpisodes(t, store, fourK)
	scope := versionScope(t, store, "wire-source-owner")
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"owner-token": {Subject: scope.Subject}, "peer-token": {Subject: "wire-source-peer"}})
	handler := service.Routes()
	at := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	hdWatch := ProgressMutationRequest{PositionMS: 180000, DurationMS: 600000, PlayedAt: at.Add(time.Minute), EventID: "newer-device-hd"}
	fourKWatch := ProgressMutationRequest{PositionMS: 120000, DurationMS: 600000, PlayedAt: at, EventID: "selected-4k"}
	completed := false
	coldSync := AccountSyncBatchRequest{Progress: []AccountProgressSyncMutation{{
		EventID: fourKWatch.EventID, MediaID: fourKEpisodes[0].ID, Operation: progressOperationUpsert,
		PositionMS: &fourKWatch.PositionMS, DurationMS: &fourKWatch.DurationMS, Completed: &completed, PlayedAt: fourKWatch.PlayedAt,
	}}}
	for _, stage := range []struct {
		name             string
		selected         Episode
		mutation         ProgressMutationRequest
		remove           bool
		wantOrigin       Episode
		wantEvent        string
		wantPlayedAt     time.Time
		wantContinuation *Episode
		wantNext         bool
		wantRemoved      bool
	}{
		{name: "cold progress replay", selected: fourKEpisodes[0], mutation: fourKWatch, wantOrigin: fourKEpisodes[0], wantEvent: fourKWatch.EventID, wantPlayedAt: at, wantContinuation: &fourKEpisodes[0]},
		{name: "newer actual HD device", selected: hdEpisodes[0], mutation: hdWatch, wantOrigin: hdEpisodes[0], wantEvent: hdWatch.EventID, wantPlayedAt: hdWatch.PlayedAt, wantContinuation: &hdEpisodes[0]},
		{name: "old 4K replay", selected: fourKEpisodes[0], mutation: fourKWatch, wantOrigin: hdEpisodes[0], wantEvent: hdWatch.EventID, wantPlayedAt: hdWatch.PlayedAt, wantContinuation: &hdEpisodes[0]},
		{name: "completed 4K next", selected: fourKEpisodes[0], mutation: ProgressMutationRequest{PositionMS: 600000, DurationMS: 600000, PlayedAt: at.Add(2 * time.Minute), EventID: "complete-4k"}, wantOrigin: fourKEpisodes[0], wantEvent: "complete-4k", wantPlayedAt: at.Add(2 * time.Minute), wantContinuation: &fourKEpisodes[1], wantNext: true},
		{name: "HD start over", selected: hdEpisodes[0], mutation: ProgressMutationRequest{PositionMS: 0, DurationMS: 600000, PlayedAt: at.Add(3 * time.Minute), EventID: "restart-hd"}, wantOrigin: hdEpisodes[0], wantEvent: "restart-hd", wantPlayedAt: at.Add(3 * time.Minute)},
		{name: "4K resume after restart", selected: fourKEpisodes[0], mutation: ProgressMutationRequest{PositionMS: 60000, DurationMS: 600000, PlayedAt: at.Add(4 * time.Minute), EventID: "resume-4k"}, wantOrigin: fourKEpisodes[0], wantEvent: "resume-4k", wantPlayedAt: at.Add(4 * time.Minute), wantContinuation: &fourKEpisodes[0]},
		{name: "HD removal", selected: hdEpisodes[0], mutation: ProgressMutationRequest{PlayedAt: at.Add(5 * time.Minute), EventID: "remove-hd"}, remove: true, wantOrigin: hdEpisodes[0], wantEvent: "remove-hd", wantPlayedAt: at.Add(5 * time.Minute), wantRemoved: true},
		{name: "old 4K after removal", selected: fourKEpisodes[0], mutation: fourKWatch, wantOrigin: hdEpisodes[0], wantEvent: "remove-hd", wantPlayedAt: at.Add(5 * time.Minute), wantRemoved: true},
	} {
		t.Run(stage.name, func(t *testing.T) {
			method, body := http.MethodPut, any(stage.mutation)
			if stage.remove {
				method, body = http.MethodDelete, RemoveProgressRequest{PlayedAt: stage.mutation.PlayedAt, EventID: stage.mutation.EventID}
			}
			payload, err := json.Marshal(body)
			if err != nil {
				t.Fatal(err)
			}
			response := performAccountRequest(handler, method, "/v1/me/progress/"+stage.selected.ID, string(payload), "owner-token")
			if response.Code != http.StatusOK {
				t.Fatalf("mutation status=%d body=%s", response.Code, response.Body.String())
			}
			var mutation ProgressMutationResponse
			if err := json.Unmarshal(response.Body.Bytes(), &mutation); err != nil {
				t.Fatal(err)
			}
			assertSourceOrigin(t, mutation.State.SourceOrigin, stage.wantOrigin, stage.wantEvent, stage.wantPlayedAt, true)
			assertPlaybackExactRoot(t, mutation.State.ExactWork, stage.selected.SeriesID, []string{hd.ID, fourK.ID})
			if stage.mutation.EventID == fourKWatch.EventID {
				syncPayload, err := json.Marshal(coldSync)
				if err != nil {
					t.Fatal(err)
				}
				syncResponse := performAccountRequest(handler, http.MethodPost, "/v1/me/sync", string(syncPayload), "owner-token")
				var ack AccountSyncBatchResponse
				if syncResponse.Code != http.StatusOK || json.Unmarshal(syncResponse.Body.Bytes(), &ack) != nil || len(ack.Results) != 1 || !ack.Results[0].Accepted {
					t.Fatalf("sync acknowledgment status=%d body=%s", syncResponse.Code, syncResponse.Body.String())
				}
				assertSourceOrigin(t, ack.Results[0].SourceOrigin, stage.wantOrigin, stage.wantEvent, stage.wantPlayedAt, true)
				assertPlaybackExactRoot(t, ack.Results[0].ExactWork, fourK.ID, []string{hd.ID, fourK.ID})
			}
			seen := make(map[string]bool)
			path := "/v1/me/progress?limit=1"
			for {
				response = performAccountRequest(handler, http.MethodGet, path, "", "owner-token")
				if response.Code != http.StatusOK {
					t.Fatalf("progress list status=%d body=%s", response.Code, response.Body.String())
				}
				var page ListResponse[PlaybackState]
				if err := json.Unmarshal(response.Body.Bytes(), &page); err != nil {
					t.Fatal(err)
				}
				for _, state := range page.Items {
					if seen[state.MediaID] || state.Removed != stage.wantRemoved {
						t.Fatalf("invalid projected progress=%+v", state)
					}
					seen[state.MediaID] = true
					assertSourceOrigin(t, state.SourceOrigin, stage.wantOrigin, stage.wantEvent, stage.wantPlayedAt, true)
					assertPlaybackExactRoot(t, state.ExactWork, state.ParentSeriesID, []string{hd.ID, fourK.ID})
				}
				if page.NextCursor == "" {
					break
				}
				path = "/v1/me/progress?limit=1&cursor=" + url.QueryEscape(page.NextCursor)
			}
			if len(seen) != 2 {
				t.Fatalf("progress projections=%d want=2", len(seen))
			}
			for _, episode := range []Episode{hdEpisodes[0], fourKEpisodes[0]} {
				response = performAccountRequest(handler, http.MethodGet, "/v1/me/progress/"+episode.ID, "", "owner-token")
				var state PlaybackState
				if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &state) != nil {
					t.Fatalf("exact progress status=%d body=%s", response.Code, response.Body.String())
				}
				assertSourceOrigin(t, state.SourceOrigin, stage.wantOrigin, stage.wantEvent, stage.wantPlayedAt, true)
				assertPlaybackExactRoot(t, state.ExactWork, episode.SeriesID, []string{hd.ID, fourK.ID})
			}
			for _, path := range []string{"/v1/me/home?limit=1", "/v1/me/continue-watching?limit=1"} {
				response = performAccountRequest(handler, http.MethodGet, path, "", "owner-token")
				var feed AccountFeedResponse
				if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &feed) != nil {
					t.Fatalf("%s status=%d body=%s", path, response.Code, response.Body.String())
				}
				var items []FeedItem
				for _, section := range feed.Sections {
					if section.ID == FeedSectionContinuation {
						items = section.Items
					}
				}
				if stage.wantContinuation == nil {
					if len(items) != 0 {
						t.Fatalf("%s resurrected cleared continuation=%+v", path, items)
					}
					continue
				}
				if len(items) != 1 || items[0].MediaID != stage.wantContinuation.ID || items[0].Episode == nil || items[0].Episode.StreamURL != stage.wantContinuation.StreamURL {
					t.Fatalf("%s changed playable source=%+v", path, items)
				}
				assertSourceOrigin(t, items[0].SourceOrigin, stage.wantOrigin, stage.wantEvent, stage.wantPlayedAt, true)
				assertPlaybackExactRoot(t, items[0].ExactWork, stage.wantContinuation.SeriesID, []string{hd.ID, fourK.ID})
				if stage.wantNext {
					if items[0].ContinuationType != ContinuationTypeNext || items[0].Progress != nil {
						t.Fatalf("NEXT must expose completed origin independently from next progress=%+v", items[0])
					}
				} else {
					if items[0].Progress == nil {
						t.Fatal("missing resumable progress")
					}
					assertSourceOrigin(t, items[0].Progress.SourceOrigin, stage.wantOrigin, stage.wantEvent, stage.wantPlayedAt, true)
					assertPlaybackExactRoot(t, items[0].Progress.ExactWork, stage.wantContinuation.SeriesID, []string{hd.ID, fourK.ID})
				}
			}
		})
	}
	// The same event ID may belong to a different account's actual source.
	peer := versionScope(t, store, "wire-source-peer")
	if _, _, err := store.AccountPutProgress(t.Context(), peer, fourKEpisodes[0].ID, hdWatch); err != nil {
		t.Fatal(err)
	}
	response := performAccountRequest(handler, http.MethodGet, "/v1/me/progress/"+hdEpisodes[0].ID, "", "peer-token")
	var state PlaybackState
	if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &state) != nil {
		t.Fatalf("peer progress status=%d body=%s", response.Code, response.Body.String())
	}
	assertSourceOrigin(t, state.SourceOrigin, fourKEpisodes[0], hdWatch.EventID, hdWatch.PlayedAt, true)
	assertPlaybackExactRoot(t, state.ExactWork, hd.ID, []string{hd.ID, fourK.ID})
}

func assertPlaybackExactRoot(t *testing.T, context *ExactWorkContext, root string, ids []string) {
	t.Helper()
	sort.Strings(ids)
	if context == nil || context.Revision == 0 || context.Root.ID != root || !reflect.DeepEqual(context.RootIDs, ids) {
		t.Fatalf("current target exact context=%+v want root=%s matches=%v", context, root, ids)
	}
}

func assertSourceOrigin(t *testing.T, source *PlaybackSourceOrigin, episode Episode, event string, playedAt time.Time, available bool) {
	t.Helper()
	if source == nil || source.MediaID != episode.ID || source.ParentSeriesID != episode.SeriesID || source.ProviderID != episode.ProviderID ||
		source.MediaType != MediaTypeEpisode || source.EventID != event || !source.PlayedAt.Equal(playedAt) || source.Available != available {
		t.Fatalf("source origin=%+v want media=%s event=%s playedAt=%s available=%t", source, episode.ID, event, playedAt, available)
	}
}

func TestSourceOriginCannotClaimRetiredOrRepurposedSourceAsPlayable(t *testing.T) {
	hd, fourK := versionMedia("a-hd", "Bad Sisters [HD]", 2022, nil), versionMedia("z-4k", "Bad Sisters [4K]", 2022, nil)
	store := newVersionFixture(t, []Media{hd, fourK})
	hdEpisodes, fourKEpisodes := cacheVersionEpisodes(t, store, hd), cacheVersionEpisodes(t, store, fourK)
	scope := versionScope(t, store, "retired-source-owner")
	at := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	if _, _, err := store.AccountPutProgress(t.Context(), scope, fourKEpisodes[0].ID, ProgressMutationRequest{PositionMS: 120000, DurationMS: 600000, PlayedAt: at, EventID: "retired-4k"}); err != nil {
		t.Fatal(err)
	}
	publishVersionFixture(t, store, 1, []Media{hd})
	state, err := store.AccountPlaybackState(t.Context(), scope, hdEpisodes[0].ID)
	if err != nil {
		t.Fatal(err)
	}
	assertSourceOrigin(t, state.SourceOrigin, fourKEpisodes[0], "retired-4k", at, false)
	feed, err := store.AccountFeed(t.Context(), scope, feedOptions{ContentType: ContentSeries, Limit: 1, IncludeLocked: true})
	if err != nil || len(feed.Sections[0].Items) != 1 || feed.Sections[0].Items[0].MediaID != hdEpisodes[0].ID {
		t.Fatalf("available fallback=%+v err=%v", feed, err)
	}
	assertSourceOrigin(t, feed.Sections[0].Items[0].SourceOrigin, fourKEpisodes[0], "retired-4k", at, false)
	fourK.Name = "Fringe"
	year := 2008
	fourK.Year, fourK.Metadata = &year, map[string]string{"tmdb": "1705"}
	publishVersionFixture(t, store, 1, []Media{hd, fourK})
	state, err = store.AccountPlaybackState(t.Context(), scope, hdEpisodes[0].ID)
	if err != nil || state.SourceOrigin != nil {
		t.Fatalf("repurposed source was falsely claimed=%+v err=%v", state, err)
	}
}

// A cold client sees watched A and B, but has never fetched unplayed C. The
// server must send the full conflicting cohort so that client-side matching
// cannot turn B's partial external identity into a bridge between A and C.
func TestExactWorkWireKeepsUnplayedConflictAndCurrentTargetRoot(t *testing.T) {
	a := versionMedia("a-hd", "Lost [HD]", 2004, map[string]string{"tmdb": "4607", "imdb": "tt0411008"})
	a.Locked, a.StreamURL, a.Headers = true, "https://fixture.invalid/private-root", map[string]string{"Authorization": "fixture-only"}
	alias := versionMedia("a-720p", "Lost [720p]", 2004, map[string]string{"tmdb": "04607", "imdb": "tt0411008"})
	b := versionMedia("b-4k", "Lost [4K]", 2004, map[string]string{"tmdb": "4607"})
	c := versionMedia("c-unplayed", "مفقود", 2004, map[string]string{"tmdb": "4607", "imdb": "tt1234567"})
	store := newVersionFixture(t, []Media{a, alias, b, c})
	aEpisodes, bEpisodes := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b)
	if _, err := store.db.Exec(`INSERT INTO providers(id,name,type,base_url,user_agent,generation,created_at,updated_at) VALUES(2,'Foreign fixture','XTREAM','','',0,0,0)`); err != nil {
		t.Fatal(err)
	}
	foreign := versionMedia("foreign", "Lost", 2004, map[string]string{"tmdb": "4607", "imdb": "tt7654321"})
	foreign.ID, foreign.ProviderID = stableMediaID(2, ContentSeries, foreign.RemoteID), 2
	publishVersionFixture(t, store, 2, []Media{foreign})
	scope := versionScope(t, store, "cold-exact-work-owner")
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"owner-token": {Subject: scope.Subject}})
	handler := service.Routes()
	witnesses := []exactWorkWireWitness{
		{MediaType: ContentSeries, CanonicalTitle: "lost", Year: 2004, ExternalIDs: map[string]string{"tmdb": "4607", "imdb": "tt0411008"}},
		{MediaType: ContentSeries, CanonicalTitle: "lost", Year: 2004, ExternalIDs: map[string]string{"tmdb": "4607"}},
		{MediaType: ContentSeries, CanonicalTitle: "مفقود", Year: 2004, ExternalIDs: map[string]string{"tmdb": "4607", "imdb": "tt1234567"}},
	}
	t.Run("cold detail and empty versions without prior progress", func(t *testing.T) {
		states, err := store.AccountPlaybackStates(t.Context(), scope, 10)
		if err != nil || len(states) != 0 {
			t.Fatalf("cold fixture has progress rows=%d err=%v", len(states), err)
		}
		response := performAccountRequest(handler, http.MethodGet, "/v1/media/"+a.ID, "", "owner-token")
		if response.Code != http.StatusOK {
			t.Fatalf("detail status=%d body=%s", response.Code, response.Body.String())
		}
		assertExactWorkWire(t, response.Body.Bytes(), store, a, []string{a.ID, alias.ID}, witnesses)
		response = performAccountRequest(handler, http.MethodGet, "/v1/media/"+b.ID+"/versions", "", "owner-token")
		var alternatives ListResponse[Media]
		if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &alternatives) != nil || len(alternatives.Items) != 0 {
			t.Fatalf("partial root must have no conflicting alternatives: status=%d body=%s", response.Code, response.Body.String())
		}
		assertExactWorkWire(t, response.Body.Bytes(), store, b, []string{b.ID}, witnesses)
	})
	for _, path := range []string{"/v1/media?type=SERIES&q=Lost&limit=10", "/v1/catalog?type=SERIES&q=Lost&limit=10"} {
		t.Run("cold discovery "+path, func(t *testing.T) {
			response := performAccountRequest(handler, http.MethodGet, path, "", "owner-token")
			if response.Code != http.StatusOK {
				t.Fatalf("discovery status=%d body=%s", response.Code, response.Body.String())
			}
			payload := response.Body.Bytes()
			if strings.HasPrefix(path, "/v1/catalog") {
				var snapshot struct {
					Media json.RawMessage `json:"media"`
				}
				if err := json.Unmarshal(payload, &snapshot); err != nil {
					t.Fatal(err)
				}
				payload = snapshot.Media
			}
			var list ListResponse[json.RawMessage]
			if err := json.Unmarshal(payload, &list); err != nil {
				t.Fatal(err)
			}
			if len(list.Items) != 3 {
				t.Fatalf("Lost search must omit translated unplayed C; rows=%d", len(list.Items))
			}
			for _, item := range list.Items {
				var media Media
				if err := json.Unmarshal(item, &media); err != nil {
					t.Fatal(err)
				}
				root, ids := a, []string{a.ID, alias.ID}
				if media.ID == alias.ID {
					root = alias
				}
				if media.ID == b.ID {
					root, ids = b, []string{b.ID}
				}
				assertExactWorkWire(t, item, store, root, ids, witnesses)
			}
		})
	}
	at := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	for i, episode := range []Episode{aEpisodes[0], bEpisodes[0]} {
		if _, _, err := store.AccountPutProgress(t.Context(), scope, episode.ID, ProgressMutationRequest{
			PositionMS: 120000, DurationMS: 600000, PlayedAt: at.Add(time.Duration(i) * time.Minute), EventID: episode.ID + "-watch",
		}); err != nil {
			t.Fatal(err)
		}
	}
	feed, err := store.AccountFeed(t.Context(), scope, feedOptions{ContentType: ContentSeries, Limit: 10, IncludeLocked: true})
	if err != nil || len(feed.Sections[0].Items) != 2 {
		t.Fatalf("server must keep watched strong and partial identities distinct despite unplayed C: feed=%+v err=%v", feed, err)
	}
	var revision uint64
	for _, check := range []struct {
		root    Media
		episode Episode
		ids     []string
	}{{a, aEpisodes[0], []string{a.ID, alias.ID}}, {b, bEpisodes[0], []string{b.ID}}} {
		t.Run(check.root.RemoteID, func(t *testing.T) {
			response := performAccountRequest(handler, http.MethodGet, "/v1/me/progress/"+check.episode.ID, "", "owner-token")
			if response.Code != http.StatusOK {
				t.Fatalf("progress status=%d body=%s", response.Code, response.Body.String())
			}
			context := assertExactWorkWire(t, response.Body.Bytes(), store, check.root, check.ids, witnesses)
			if revision != 0 && context.Revision != revision {
				t.Fatalf("one snapshot produced differing revisions: %d vs %d", revision, context.Revision)
			}
			revision = context.Revision
		})
	}
	t.Run("home carries the same missing conflict", func(t *testing.T) {
		response := performAccountRequest(handler, http.MethodGet, "/v1/me/home?content_type=SERIES&limit=10&include_locked=true", "", "owner-token")
		var wire struct {
			Sections []struct {
				ID    string            `json:"id"`
				Items []json.RawMessage `json:"items"`
			} `json:"sections"`
		}
		if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &wire) != nil {
			t.Fatalf("home status=%d body=%s", response.Code, response.Body.String())
		}
		seen := make(map[string]bool)
		for _, section := range wire.Sections {
			if section.ID != FeedSectionContinuation {
				continue
			}
			for _, item := range section.Items {
				var target struct {
					MediaID string `json:"media_id"`
				}
				if err := json.Unmarshal(item, &target); err != nil {
					t.Fatal(err)
				}
				root, ids := a, []string{a.ID, alias.ID}
				if target.MediaID == bEpisodes[0].ID {
					root, ids = b, []string{b.ID}
				}
				context := assertExactWorkWire(t, item, store, root, ids, witnesses)
				seen[context.Root.ID] = true
			}
		}
		if len(seen) != 2 {
			t.Fatalf("home exact roots=%v want two distinct works", seen)
		}
	})
	// A corrected current catalog may remove the ambiguity, but evidence must
	// advance with it and remain bound to A even when B is the newer watch source.
	c.Metadata = map[string]string{"tmdb": "4607", "imdb": "tt0411008"}
	publishVersionFixture(t, store, 1, []Media{a, alias, b, c})
	witnesses[2].ExternalIDs = map[string]string{"tmdb": "4607", "imdb": "tt0411008"}
	t.Run("catalog correction and projected target", func(t *testing.T) {
		response := performAccountRequest(handler, http.MethodGet, "/v1/me/progress/"+aEpisodes[0].ID, "", "owner-token")
		if response.Code != http.StatusOK {
			t.Fatalf("corrected progress status=%d body=%s", response.Code, response.Body.String())
		}
		var state PlaybackState
		if err := json.Unmarshal(response.Body.Bytes(), &state); err != nil {
			t.Fatal(err)
		}
		assertSourceOrigin(t, state.SourceOrigin, bEpisodes[0], bEpisodes[0].ID+"-watch", at.Add(time.Minute), true)
		context := assertExactWorkWire(t, response.Body.Bytes(), store, a, []string{a.ID, alias.ID, b.ID, c.ID}, witnesses)
		if context.Revision <= revision {
			t.Fatalf("corrected context revision=%d must advance after %d", context.Revision, revision)
		}
	})
}

type exactWorkWireWitness struct {
	MediaType      string            `json:"media_type"`
	CanonicalTitle string            `json:"canonical_title"`
	Year           int               `json:"year,omitempty"`
	ExternalIDs    map[string]string `json:"external_ids"`
}

type exactWorkWireContext struct {
	Revision uint64 `json:"revision"`
	Root     struct {
		ID                string            `json:"id"`
		RemoteID          string            `json:"remote_id"`
		Name              string            `json:"name"`
		ProviderID        int64             `json:"provider_id"`
		MediaType         string            `json:"media_type"`
		CanonicalTitle    string            `json:"canonical_title"`
		Year              int               `json:"year"`
		ExternalIDs       map[string]string `json:"external_ids"`
		Locked            bool              `json:"locked"`
		CurrentGeneration int64             `json:"current_generation"`
	} `json:"root"`
	RootIDs   []string               `json:"root_ids"`
	Witnesses []exactWorkWireWitness `json:"witnesses"`
}

func assertExactWorkWire(t *testing.T, payload []byte, store *Store, root Media, ids []string, witnesses []exactWorkWireWitness) *exactWorkWireContext {
	t.Helper()
	var wire struct {
		ExactWork json.RawMessage `json:"exact_work"`
	}
	if err := json.Unmarshal(payload, &wire); err != nil {
		t.Fatal(err)
	}
	if len(wire.ExactWork) == 0 || string(wire.ExactWork) == "null" {
		t.Fatal("missing exact_work: a cold client cannot see the unplayed conflicting identity")
	}
	for _, forbidden := range []string{"stream_url", "headers", "base_url", "provider_name", "private-root", "fixture-only"} {
		if strings.Contains(string(wire.ExactWork), forbidden) {
			t.Fatalf("exact_work leaked %s", forbidden)
		}
	}
	var context exactWorkWireContext
	if err := json.Unmarshal(wire.ExactWork, &context); err != nil {
		t.Fatal(err)
	}
	stored, err := store.MediaByID(t.Context(), root.ID)
	if err != nil || stored == nil {
		t.Fatalf("root lookup=%+v err=%v", stored, err)
	}
	identity := identityForMedia(*stored)
	expectedIDs := map[string]string{}
	for namespace, value := range map[string]string{"imdb": identity.IMDbID, "tmdb": identity.TMDBID, "tvdb": identity.TVDBID} {
		if value != "" {
			expectedIDs[namespace] = value
		}
	}
	if context.Revision == 0 || context.Root.ID != root.ID || context.Root.ProviderID != root.ProviderID ||
		context.Root.MediaType != root.Type || context.Root.RemoteID != root.RemoteID || context.Root.Name != root.Name ||
		context.Root.CanonicalTitle != identity.TitleKey || context.Root.Year != identity.Year || context.Root.Locked != stored.Locked ||
		context.Root.CurrentGeneration != stored.Generation || !reflect.DeepEqual(context.Root.ExternalIDs, expectedIDs) {
		t.Fatalf("incorrect current root context=%+v expected root=%+v identity=%+v", context, stored, identity)
	}
	sort.Strings(ids)
	if !reflect.DeepEqual(context.RootIDs, ids) {
		t.Fatalf("matched roots=%v want=%v", context.RootIDs, ids)
	}
	keys := func(values []exactWorkWireWitness) []string {
		out := make([]string, 0, len(values))
		for _, value := range values {
			encoded, _ := json.Marshal(value)
			out = append(out, string(encoded))
		}
		sort.Strings(out)
		return out
	}
	actualKeys := make([]string, 0, len(context.Witnesses))
	for _, witness := range context.Witnesses {
		encoded, _ := json.Marshal(witness)
		actualKeys = append(actualKeys, string(encoded))
	}
	if !reflect.DeepEqual(actualKeys, keys(context.Witnesses)) || !reflect.DeepEqual(actualKeys, keys(witnesses)) {
		t.Fatalf("complete deduplicated witnesses=%+v want=%+v", context.Witnesses, witnesses)
	}
	return &context
}

func TestExactWorkRevisionAdvancesForMovieDetailsWithoutCatalogGenerationChange(t *testing.T) {
	movie := versionMovie("detail-identity", "The Thing", 0, nil)
	store := newVersionFixture(t, []Media{movie})
	scope := versionScope(t, store, "detail-exact-owner")
	if _, _, err := store.AccountPutProgress(t.Context(), scope, movie.ID, ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().Add(-time.Hour), EventID: "movie-watch",
	}); err != nil {
		t.Fatal(err)
	}
	before, err := store.AccountPlaybackState(t.Context(), scope, movie.ID)
	if err != nil {
		t.Fatal(err)
	}
	assertPlaybackExactRoot(t, before.ExactWork, movie.ID, []string{movie.ID})
	stored, err := store.MediaByID(t.Context(), movie.ID)
	if err != nil || stored == nil {
		t.Fatalf("movie lookup=%+v err=%v", stored, err)
	}
	year := 1982
	if _, err := store.PutVODDetails(t.Context(), *stored, VODDetails{Year: &year, ExternalIDs: map[string]string{"tmdb": "1091"}},
		time.Now().UTC(), time.Hour, 2*time.Hour); err != nil {
		t.Fatal(err)
	}
	after, err := store.AccountPlaybackState(t.Context(), scope, movie.ID)
	if err != nil {
		t.Fatal(err)
	}
	assertPlaybackExactRoot(t, after.ExactWork, movie.ID, []string{movie.ID})
	if after.EventID != before.EventID || after.ExactWork.Revision <= before.ExactWork.Revision ||
		after.ExactWork.Root.CurrentGeneration != before.ExactWork.Root.CurrentGeneration || after.ExactWork.Root.Year != year ||
		after.ExactWork.Root.ExternalIDs["tmdb"] != "1091" || len(after.ExactWork.Witnesses) != 1 || after.ExactWork.Witnesses[0].Year != year {
		t.Fatalf("detail identity did not advance context independently of catalog/watch: before=%+v after=%+v", before.ExactWork, after.ExactWork)
	}
}
