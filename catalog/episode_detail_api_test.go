package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"gopkg.in/yaml.v3"
)

func TestSeriesEpisodeDetailReturnsOneOwnedEpisodeWithSegments(t *testing.T) {
	store, movie, series, episodes := newFeedFixture(t)
	identity := mediaSegmentIdentity{
		MediaID: episodes[0].ID, MediaType: MediaTypeEpisode, ParentSeriesID: series.ID,
		SeriesTitle: series.Name, SeasonNumber: episodes[0].SeasonNumber,
		EpisodeNumber: episodes[0].EpisodeNumber,
	}
	if err := store.ReplaceMediaSegments(t.Context(), identity, MediaSegmentSourceSkipDB, []MediaSegment{{
		Type: MediaSegmentIntro, StartMS: 12_000, EndMS: 48_000,
		SourceDurationMS: 2_400_000, Match: "exact", AlgorithmVersion: skipDBMatchAlgorithm,
	}}, time.Now()); err != nil {
		t.Fatal(err)
	}

	handler := NewService(Config{ReadToken: "read-token"}, store).Routes()
	target := "/v1/media/" + series.ID + "/episodes/" + episodes[0].ID

	unauthorized := httptest.NewRecorder()
	handler.ServeHTTP(unauthorized, httptest.NewRequest(http.MethodGet, target, nil))
	if unauthorized.Code != http.StatusUnauthorized {
		t.Fatalf("unauthorized status = %d", unauthorized.Code)
	}

	response := httptest.NewRecorder()
	handler.ServeHTTP(response, authenticatedRequest(http.MethodGet, target, ""))
	if response.Code != http.StatusOK {
		t.Fatalf("detail status = %d: %s", response.Code, response.Body.String())
	}
	var episode Episode
	if err := json.NewDecoder(response.Body).Decode(&episode); err != nil {
		t.Fatal(err)
	}
	if episode.ID != episodes[0].ID || episode.SeriesID != series.ID ||
		episode.ProviderID != series.ProviderID {
		t.Fatalf("episode identity = %#v", episode)
	}
	if len(episode.Segments) != 1 || episode.Segments[0].Type != MediaSegmentIntro ||
		episode.Segments[0].Source != MediaSegmentSourceSkipDB {
		t.Fatalf("episode segments = %#v", episode.Segments)
	}
	if strings.Contains(response.Body.String(), episodes[1].ID) {
		t.Fatalf("bounded response leaked sibling episode %q", episodes[1].ID)
	}

	wrongType := httptest.NewRecorder()
	handler.ServeHTTP(wrongType, authenticatedRequest(
		http.MethodGet, "/v1/media/"+movie.ID+"/episodes/"+episodes[0].ID, "",
	))
	if wrongType.Code != http.StatusBadRequest {
		t.Fatalf("movie parent status = %d: %s", wrongType.Code, wrongType.Body.String())
	}

	method := httptest.NewRecorder()
	handler.ServeHTTP(method, authenticatedRequest(http.MethodPost, target, ""))
	if method.Code != http.StatusMethodNotAllowed || !strings.Contains(method.Header().Get("Allow"), http.MethodGet) {
		t.Fatalf("POST status = %d allow=%q", method.Code, method.Header().Get("Allow"))
	}
}

func TestSeriesEpisodeDetailCarriesCurrentRootProofWhenRawIDsAreReused(t *testing.T) {
	lost := versionMedia("reused-root", "Lost (2004) [4K]", 2004, map[string]string{"tmdb_id": "4607"})
	store := newVersionFixture(t, []Media{lost})
	oldEpisodes := cacheVersionEpisodes(t, store, lost)
	oldRoot, err := store.MediaByID(t.Context(), lost.ID)
	if err != nil || oldRoot == nil {
		t.Fatalf("original root: %v", err)
	}
	handler := NewService(Config{ReadToken: "read-token"}, store).Routes()
	target := "/v1/media/" + lost.ID + "/episodes/" + oldEpisodes[0].ID
	before := httptest.NewRecorder()
	handler.ServeHTTP(before, authenticatedRequest(http.MethodGet, target, ""))
	if before.Code != http.StatusOK {
		t.Fatalf("original episode status = %d", before.Code)
	}
	oldReadContext := withExactWorkReads(t.Context())
	if _, err := seriesEpisodeWithExactWork(oldReadContext, store.db, lost.ID, oldEpisodes[0].ID); err != nil {
		t.Fatal(err)
	}

	// The provider now assigns the same root and episode IDs to a different work.
	// A current source hash proves server-cache consistency, not the client's old intent.
	dark := versionMedia(lost.RemoteID, "Dark (2017) [4K]", 2017, map[string]string{"tmdb_id": "70523"})
	publishVersionFixture(t, store, dark.ProviderID, []Media{dark})
	current, err := store.MediaByID(t.Context(), dark.ID)
	if err != nil || current == nil || current.SourceHash == oldRoot.SourceHash {
		t.Fatalf("replacement root/source was not published: %v", err)
	}
	episodes := cacheVersionEpisodes(t, store, dark)
	episodes[0].StreamURL = "https://fixture.invalid/dark/current-4k.mp4"
	if err := store.CacheEpisodes(t.Context(), *current, episodes); err != nil {
		t.Fatal(err)
	}
	if episodes[0].ID != oldEpisodes[0].ID {
		t.Fatal("fixture must reuse the original episode ID")
	}
	fresh, err := store.seriesEpisodeWithExactWork(oldReadContext, current.ID, episodes[0].ID)
	if err != nil || fresh == nil || fresh.ExactWork == nil || fresh.ExactWork.Root.CanonicalTitle != "dark" {
		t.Fatalf("a new transaction reused the caller's old root proof: %v", err)
	}
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, authenticatedRequest(http.MethodGet, target, ""))
	if response.Code != http.StatusOK {
		t.Fatalf("replacement episode status = %d", response.Code)
	}
	var wire struct {
		ID        string            `json:"id"`
		SeriesID  string            `json:"series_id"`
		StreamURL string            `json:"stream_url"`
		ExactWork *ExactWorkContext `json:"exact_work"`
	}
	if err := json.NewDecoder(response.Body).Decode(&wire); err != nil {
		t.Fatal(err)
	}
	if wire.ID != oldEpisodes[0].ID || wire.SeriesID != lost.ID || wire.StreamURL != episodes[0].StreamURL {
		t.Fatal("fixture did not return the replacement episode under the reused IDs")
	}
	if wire.ExactWork == nil {
		t.Fatal("reused IDs return the current Dark URI without the current root proof needed to reject stale Lost intent")
	}
	root := wire.ExactWork.Root
	if root.ID != current.ID || root.ProviderID != current.ProviderID || root.MediaType != ContentSeries ||
		root.CanonicalTitle != "dark" || root.Year != 2017 || root.ExternalIDs["tmdb"] != "70523" ||
		root.CurrentGeneration != current.Generation || wire.ExactWork.Revision == 0 {
		t.Fatalf("episode did not carry the replacement root identity: %#v", root)
	}
}

func TestSeriesEpisodeCollectionCarriesOneCurrentRootProofWhenRawIDsAreReused(t *testing.T) {
	lost := versionMedia("reused-collection", "Lost (2004) [4K]", 2004, map[string]string{"tmdb": "4607"})
	store := newVersionFixture(t, []Media{lost})
	oldEpisodes := cacheVersionEpisodes(t, store, lost)
	oldRoot, err := store.MediaByID(t.Context(), lost.ID)
	if err != nil || oldRoot == nil {
		t.Fatalf("original root missing: %v", err)
	}
	dark := versionMedia(lost.RemoteID, "Dark (2017) [4K]", 2017, map[string]string{"tmdb": "70523"})
	publishVersionFixture(t, store, dark.ProviderID, []Media{dark})
	current, err := store.MediaByID(t.Context(), dark.ID)
	if err != nil || current == nil || current.SourceHash == oldRoot.SourceHash {
		t.Fatalf("replacement root/source was not published: %v", err)
	}
	episodes := cacheVersionEpisodes(t, store, dark)
	for i := range episodes {
		if episodes[i].ID != oldEpisodes[i].ID {
			t.Fatal("fixture must reuse the original episode IDs")
		}
		episodes[i].StreamURL = fmt.Sprintf("https://fixture.invalid/dark/collection-%d.mp4", i)
	}
	if err := store.CacheEpisodes(t.Context(), *current, episodes); err != nil {
		t.Fatal(err)
	}
	response := httptest.NewRecorder()
	NewService(Config{ReadToken: "read-token"}, store).Routes().ServeHTTP(response,
		authenticatedRequest(http.MethodGet, "/v1/media/"+lost.ID+"/episodes", ""))
	if response.Code != http.StatusOK {
		t.Fatalf("replacement collection status = %d", response.Code)
	}
	var wire ListResponse[Episode]
	if err := json.NewDecoder(response.Body).Decode(&wire); err != nil {
		t.Fatal(err)
	}
	if len(wire.Items) != len(episodes) {
		t.Fatal("fixture did not return the replacement collection")
	}
	for i, item := range wire.Items {
		if item.ID != episodes[i].ID || item.SeriesID != current.ID || item.StreamURL != episodes[i].StreamURL {
			t.Fatal("fixture did not expose the current collection under reused IDs")
		}
	}
	if wire.ExactWork == nil {
		t.Fatal("full collection exposes Dark URLs under reused IDs without the current root proof needed to reject stale Lost intent")
	}
	root := wire.ExactWork.Root
	if root.ID != current.ID || root.ProviderID != current.ProviderID || root.MediaType != ContentSeries ||
		root.CanonicalTitle != "dark" || root.Year != 2017 || root.ExternalIDs["tmdb"] != "70523" ||
		root.CurrentGeneration != current.Generation || wire.ExactWork.Revision == 0 {
		t.Fatalf("collection did not carry its current root identity: %+v", root)
	}
	for _, item := range wire.Items {
		if item.ExactWork != nil {
			t.Fatal("collection repeats root proof on every episode instead of its envelope")
		}
	}
}

func TestSeriesEpisodeCollectionKeepsOneBatchedProofForManyEpisodesAndOffers(t *testing.T) {
	media := make([]Media, 30)
	for i := range media {
		media[i] = versionMedia(fmt.Sprintf("collection-offer-%02d", i), "Lost [4K]", 2004, map[string]string{"tmdb": "4607"})
	}
	store := newVersionFixture(t, media)
	current, err := store.MediaByID(t.Context(), media[0].ID)
	if err != nil || current == nil {
		t.Fatalf("current root missing: %v", err)
	}
	episodes := make([]Episode, 120)
	for i := range episodes {
		episodes[i] = Episode{ID: stableMediaID(current.ProviderID, MediaTypeEpisode, fmt.Sprintf("collection-ep-%03d", i)),
			ProviderID: current.ProviderID, SeriesRemoteID: current.RemoteID, SeasonNumber: 1, EpisodeNumber: i + 1,
			Name: fmt.Sprintf("Episode %d", i+1), StreamURL: fmt.Sprintf("https://fixture.invalid/collection/%03d", i)}
	}
	if err := store.CacheEpisodes(t.Context(), *current, episodes); err != nil {
		t.Fatal(err)
	}
	scope := versionScope(t, store, "complete-collection-reader")
	ctx := withExactWorkReads(context.WithValue(t.Context(), accountScopeContextKey{}, scope))
	queries := &countedProgressReads{sqlQueryer: store.db}
	result, complete, err := seriesEpisodesWithExactWork(ctx, queries, *current, 15*time.Minute)
	if err != nil || !complete || len(result.Items) != len(episodes) || result.ExactWork == nil {
		t.Fatalf("complete collection/proof missing: complete=%t count=%d err=%v", complete, len(result.Items), err)
	}
	if result.ExactWork.Root.ID != current.ID || len(result.ExactWork.RootIDs) != len(media) || len(result.ExactWork.Witnesses) != 1 {
		t.Fatal("collection did not retain its complete deduplicated work cohort")
	}
	for i, item := range result.Items {
		if item.ID != episodes[i].ID || item.ProviderID != current.ProviderID || item.SeriesID != current.ID ||
			item.StreamURL != episodes[i].StreamURL || item.ExactWork != nil {
			t.Fatalf("collection target %d changed or repeated its root proof", i)
		}
	}
	if queries.count > 8 {
		t.Fatalf("collection proof caused per-episode or per-offer reads: %d", queries.count)
	}
	baseline := result
	baseline.ExactWork = nil
	before, err := json.Marshal(baseline)
	if err != nil {
		t.Fatal(err)
	}
	after, err := json.Marshal(result)
	if err != nil {
		t.Fatal(err)
	}
	proof, err := json.Marshal(result.ExactWork)
	if err != nil {
		t.Fatal(err)
	}
	if len(after)-len(before) > len(proof)+32 {
		t.Fatal("root evidence grew with each episode instead of one collection envelope")
	}
	t.Logf("120 episodes and 30 offers: %d read statements; bytes %d -> %d", queries.count, len(before), len(after))
}

func TestSeriesEpisodeCollectionRejectsCapturedSourceAndOldReadMemoAfterReplacement(t *testing.T) {
	lost := versionMedia("captured-collection", "Lost", 2004, map[string]string{"tmdb": "4607"})
	store := newVersionFixture(t, []Media{lost})
	cacheVersionEpisodes(t, store, lost)
	oldRoot, err := store.MediaByID(t.Context(), lost.ID)
	if err != nil || oldRoot == nil {
		t.Fatalf("original root missing: %v", err)
	}
	oldCtx := withExactWorkReads(t.Context())
	if _, complete, err := seriesEpisodesWithExactWork(oldCtx, store.db, *oldRoot, 0); err != nil || !complete {
		t.Fatalf("original collection missing: complete=%t err=%v", complete, err)
	}
	dark := versionMedia(lost.RemoteID, "Dark", 2017, map[string]string{"tmdb": "70523"})
	publishVersionFixture(t, store, dark.ProviderID, []Media{dark})
	cacheVersionEpisodes(t, store, dark)
	result, complete, err := store.seriesEpisodesWithExactWork(oldCtx, *oldRoot, 0)
	if !errors.Is(err, errEpisodeSnapshotSourceChanged) || complete || len(result.Items) != 0 || result.ExactWork != nil {
		t.Fatalf("old source published the replacement collection: complete=%t err=%v", complete, err)
	}
	current, err := store.MediaByID(t.Context(), dark.ID)
	if err != nil || current == nil {
		t.Fatalf("replacement root missing: %v", err)
	}
	result, complete, err = store.seriesEpisodesWithExactWork(oldCtx, *current, 0)
	if err != nil || !complete || result.ExactWork == nil || result.ExactWork.Root.CanonicalTitle != "dark" {
		t.Fatalf("current source reused an inherited old proof: complete=%t err=%v", complete, err)
	}
}

func TestSeriesEpisodeDetailBatchesRootProofWithoutReadingSiblingEpisodes(t *testing.T) {
	media := make([]Media, 30)
	for i := range media {
		media[i] = versionMedia(fmt.Sprintf("offer-%02d", i), "Lost (2004) [4K]", 2004,
			map[string]string{"tmdb": "4607", "fixture_private": "unserialized-fixture-value"})
		media[i].StreamURL = "https://fixture.invalid/root-only"
		media[i].Headers = map[string]string{"X-Fixture": "unserialized-fixture-header"}
	}
	store := newVersionFixture(t, media)
	episodes := cacheVersionEpisodes(t, store, media[0])
	scope := versionScope(t, store, "single-target-reader")
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
	queries := &countedProgressReads{sqlQueryer: store.db}
	episode, err := seriesEpisodeWithExactWork(withExactWorkReads(ctx), queries, media[0].ID, episodes[0].ID)
	if err != nil || episode == nil || episode.ExactWork == nil {
		t.Fatalf("target/proof missing: %v", err)
	}
	if episode.ID != episodes[0].ID || episode.StreamURL != episodes[0].StreamURL ||
		episode.ExactWork.Root.ID != media[0].ID || len(episode.ExactWork.RootIDs) != len(media) ||
		len(episode.ExactWork.Witnesses) != 1 {
		t.Fatalf("target or complete cohort changed: %+v", episode)
	}
	if queries.count > 8 {
		t.Fatalf("single target proof caused per-offer reads: %d", queries.count)
	}
	proof, err := json.Marshal(episode.ExactWork)
	if err != nil {
		t.Fatal(err)
	}
	for _, excluded := range []string{media[0].StreamURL, "unserialized-fixture-value", "unserialized-fixture-header", episodes[1].ID} {
		if strings.Contains(string(proof), excluded) {
			t.Fatalf("root proof included private catalog fields or a sibling episode: %q", excluded)
		}
	}
	t.Logf("one target with 30 exact offers: %d read statements; %d proof bytes", queries.count, len(proof))
}

func TestSeriesEpisodeDetailRejectsInvisibleRootWithoutExposingTarget(t *testing.T) {
	for _, boundary := range []string{"hidden media", "hidden category", "foreign provider"} {
		t.Run(boundary, func(t *testing.T) {
			root := versionMedia("selected", "Lost", 2004, map[string]string{"tmdb": "4607"})
			store := newVersionFixture(t, []Media{root})
			if boundary == "foreign provider" {
				if _, err := store.db.Exec(`INSERT INTO providers(id,name,type,base_url,user_agent,generation,created_at,updated_at)
					VALUES(2,'Foreign fixture','XTREAM','','',0,0,0)`); err != nil {
					t.Fatal(err)
				}
				root.ProviderID = 2
				root.ID = stableMediaID(root.ProviderID, root.Type, root.RemoteID)
				publishVersionFixture(t, store, root.ProviderID, []Media{root})
			}
			episodes := cacheVersionEpisodes(t, store, root)
			switch boundary {
			case "hidden media":
				if _, err := store.db.Exec(`UPDATE media SET hidden=1 WHERE id=?`, root.ID); err != nil {
					t.Fatal(err)
				}
			case "hidden category":
				if _, err := store.db.Exec(`UPDATE categories SET hidden=1 WHERE provider_id=? AND remote_id=?`, root.ProviderID, root.CategoryRemoteID); err != nil {
					t.Fatal(err)
				}
			}
			scope := versionScope(t, store, "scoped-single-target-reader")
			ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
			episode, err := store.seriesEpisodeWithExactWork(ctx, root.ID, episodes[0].ID)
			if episode != nil || !errors.Is(err, ErrProgressTargetNotFound) {
				t.Fatalf("invisible root exposed a playable target or proof: episode=%+v err=%v", episode, err)
			}
		})
	}
}

func TestAvailableEpisodeForSeriesEnforcesSnapshotOwnership(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	current, err := store.MediaByID(t.Context(), series.ID)
	if err != nil || current == nil {
		t.Fatalf("current series = %#v, %v", current, err)
	}

	got, err := store.AvailableEpisodeForSeries(t.Context(), *current, episodes[0].ID)
	if err != nil || got == nil || got.SeriesID != current.ID {
		t.Fatalf("owned episode = %#v, %v", got, err)
	}
	for name, mutate := range map[string]func(*Media){
		"series":   func(media *Media) { media.ID += ":other" },
		"provider": func(media *Media) { media.ProviderID++ },
		"source":   func(media *Media) { media.SourceHash += ":stale" },
	} {
		t.Run(name, func(t *testing.T) {
			candidate := *current
			mutate(&candidate)
			got, err := store.AvailableEpisodeForSeries(t.Context(), candidate, episodes[0].ID)
			if err != nil || got != nil {
				t.Fatalf("mismatched ownership = %#v, %v", got, err)
			}
		})
	}

	if _, err := store.db.ExecContext(t.Context(), `UPDATE episodes SET available=0 WHERE id=?`, episodes[0].ID); err != nil {
		t.Fatal(err)
	}
	got, err = store.AvailableEpisodeForSeries(t.Context(), *current, episodes[0].ID)
	if err != nil || got != nil {
		t.Fatalf("unavailable episode = %#v, %v", got, err)
	}
}

func TestSeriesEpisodeDetailReturnsExplicitNotFoundCodes(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	handler := NewService(Config{ReadToken: "read-token"}, store).Routes()
	tests := []struct {
		name       string
		target     string
		status     int
		wantedCode string
	}{
		{
			name: "series", target: "/v1/media/missing-series/episodes/" + episodes[0].ID,
			status: http.StatusNotFound, wantedCode: "series_not_found",
		},
		{
			name: "episode", target: "/v1/media/" + series.ID + "/episodes/missing-episode",
			status: http.StatusNotFound, wantedCode: "episode_not_found",
		},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			response := httptest.NewRecorder()
			handler.ServeHTTP(response, authenticatedRequest(http.MethodGet, test.target, ""))
			if response.Code != test.status {
				t.Fatalf("status = %d: %s", response.Code, response.Body.String())
			}
			var problem apiErrorResponse
			if err := json.NewDecoder(response.Body).Decode(&problem); err != nil {
				t.Fatal(err)
			}
			if problem.Code != test.wantedCode {
				t.Fatalf("error code = %q, want %q", problem.Code, test.wantedCode)
			}
		})
	}
}

func TestSeriesEpisodeDetailRejectsStaleParentGeneration(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	if _, err := store.db.ExecContext(
		t.Context(),
		`UPDATE providers SET generation=generation+1 WHERE id=?`,
		series.ProviderID,
	); err != nil {
		t.Fatal(err)
	}
	stale, err := store.MediaByID(t.Context(), series.ID)
	if err != nil || stale == nil || stale.Active {
		t.Fatalf("stale series = %#v, %v", stale, err)
	}

	target := "/v1/media/" + series.ID + "/episodes/" + episodes[0].ID
	response := httptest.NewRecorder()
	NewService(Config{ReadToken: "read-token"}, store).Routes().ServeHTTP(
		response,
		authenticatedRequest(http.MethodGet, target, ""),
	)
	if response.Code != http.StatusNotFound {
		t.Fatalf("stale series status = %d: %s", response.Code, response.Body.String())
	}
	var problem apiErrorResponse
	if err := json.NewDecoder(response.Body).Decode(&problem); err != nil {
		t.Fatal(err)
	}
	if problem.Code != "series_not_found" {
		t.Fatalf("error code = %q, want series_not_found", problem.Code)
	}
	if strings.Contains(response.Body.String(), episodes[0].StreamURL) {
		t.Fatalf("stale series response leaked the episode stream URL")
	}
}

func TestSeriesEpisodeDetailRouteAndOpenAPIContract(t *testing.T) {
	target := "/v1/media/1:series:123/episodes/1:episode:456"
	if got := requestRouteLabel(httptest.NewRequest(http.MethodGet, target, nil)); got != "/v1/media/{series_id}/episodes/{episode_id}" {
		t.Fatalf("route label = %q", got)
	}
	if got := requestRouteLabel(httptest.NewRequest(http.MethodGet, "/v1/media/1:series:123/episodes", nil)); got != "/v1/media/{media_id}/episodes" {
		t.Fatalf("collection route label = %q", got)
	}

	type operation struct {
		Responses map[string]any `yaml:"responses"`
	}
	var document struct {
		Paths map[string]struct {
			Get *operation `yaml:"get"`
		} `yaml:"paths"`
	}
	if err := yaml.Unmarshal(openAPISpec, &document); err != nil {
		t.Fatalf("OpenAPI YAML is invalid: %v", err)
	}
	path, ok := document.Paths["/v1/media/{series_id}/episodes/{episode_id}"]
	if !ok || path.Get == nil {
		t.Fatal("OpenAPI is missing the single-episode GET operation")
	}
	if _, ok := path.Get.Responses["200"]; !ok {
		t.Fatal("single-episode OpenAPI operation is missing its 200 response")
	}
}
