package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"reflect"
	"sort"
	"strings"
	"testing"
	"time"
)

func versionMedia(remote, title string, year int, ids map[string]string) Media {
	media := Media{ID: stableMediaID(1, ContentSeries, remote), ProviderID: 1, RemoteID: remote, Type: ContentSeries, Name: title, CategoryRemoteID: "series", Metadata: ids}
	if year != 0 {
		media.Year = &year
	}
	return media
}

func newVersionFixture(t *testing.T, media []Media) *Store {
	t.Helper()
	store, err := openSQLiteTestStore(t.TempDir()+"/versions.db", "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	if _, err := store.EnsureProvider(t.Context(), Config{ProviderName: "Fixture provider", UpstreamBaseURL: "https://fixture.invalid"}); err != nil {
		t.Fatal(err)
	}
	if len(media) > 0 {
		publishVersionFixture(t, store, 1, media)
	}
	return store
}

func publishVersionFixture(t *testing.T, store *Store, providerID int64, media []Media) {
	t.Helper()
	generation, err := store.NextGeneration(t.Context(), providerID)
	if err != nil {
		t.Fatal(err)
	}
	_, err = store.ReplaceCatalogWithOptions(t.Context(), Provider{ID: providerID}, generation, []Category{
		{ProviderID: providerID, RemoteID: "series", Type: ContentSeries, Name: "Series"},
		{ProviderID: providerID, RemoteID: "movies", Type: ContentMovie, Name: "Movies"},
	}, func(writer *CatalogTx) error {
		for _, item := range media {
			if err := writer.UpsertMedia(t.Context(), item); err != nil {
				return err
			}
		}
		return nil
	}, CatalogReplaceOptions{AllowDestructiveShrink: true})
	if err != nil {
		t.Fatal(err)
	}
}

func cacheVersionEpisodes(t *testing.T, store *Store, series Media) []Episode {
	t.Helper()
	stored, err := store.MediaByID(t.Context(), series.ID)
	if err != nil || stored == nil {
		t.Fatalf("series lookup: %v %v", stored, err)
	}
	duration := int64(600000)
	episodes := []Episode{}
	for number := 1; number <= 2; number++ {
		episodes = append(episodes, Episode{ID: stableMediaID(series.ProviderID, MediaTypeEpisode, fmt.Sprintf("%s-%d", series.RemoteID, number)), ProviderID: series.ProviderID, SeriesRemoteID: series.RemoteID, SeasonNumber: 1, EpisodeNumber: number, Name: fmt.Sprintf("Episode %d", number), StreamURL: fmt.Sprintf("https://fixture.invalid/%s/%d", series.RemoteID, number), DurationMS: &duration})
	}
	if err := store.CacheEpisodes(t.Context(), *stored, episodes); err != nil {
		t.Fatal(err)
	}
	return episodes
}

func versionScope(t *testing.T, store *Store, subject string) AccountScope {
	t.Helper()
	scope, err := store.EnsureAccountScope(t.Context(), subject)
	if err != nil {
		t.Fatal(err)
	}
	return scope
}

func TestExactVersionIdentityIsConservative(t *testing.T) {
	for _, test := range []struct {
		name  string
		a, b  Media
		extra []Media
		want  bool
	}{
		{name: "decorated title", a: versionMedia("a", "US SUB - Lost (2004) [720p]", 0, nil), b: versionMedia("b", "Lost (2004) [1080p]", 0, nil), want: true},
		{name: "recognized single locale prefix", a: versionMedia("a", "EN - Lost (2004) [720p]", 0, nil), b: versionMedia("b", "Lost (2004) [1080p]", 0, nil), want: true},
		{name: "presentation year precedes listing year", a: versionMedia("a", "Lost (2004)", 2018, nil), b: versionMedia("b", "Lost", 2004, nil), want: true},
		{name: "unicode and whitespace", a: versionMedia("a", "Ｌｏｓｔ", 2004, nil), b: versionMedia("b", "  LOST  ", 2004, nil), want: true},
		{name: "meaningful punctuation retained", a: versionMedia("a", "Lost!", 2004, nil), b: versionMedia("b", "Lost", 2004, nil)},
		{name: "short title", a: versionMedia("a", "V", 1984, nil), b: versionMedia("b", "V [HD]", 1984, nil), want: true},
		{name: "external translated title", a: versionMedia("a", "Lost", 2004, map[string]string{"tmdb": "04607"}), b: versionMedia("b", "مفقود", 2004, map[string]string{"tmdb_id": "4607"}), want: true},
		{name: "namespaced external translated title", a: versionMedia("a", "Lost", 2004, map[string]string{"imdb": "IMDB:tt0411008", "tmdb": "tmdb:04607"}), b: versionMedia("b", "مفقود", 2004, map[string]string{"imdb_id": "tt0411008", "tmdb_id": "4607"}), want: true},
		{name: "IMDb zero placeholder is not identity", a: versionMedia("a", "Lost", 2004, map[string]string{"imdb": "tt0000000"}), b: versionMedia("b", "Fringe", 2004, map[string]string{"imdb_id": "tt0000000"})},
		{name: "conflicting year beats external id", a: versionMedia("a", "Lost", 2004, map[string]string{"tmdb": "4607"}), b: versionMedia("b", "Lost", 2010, map[string]string{"tmdb": "4607"})},
		{name: "conflicting namespace beats one matching id", a: versionMedia("a", "Lost", 2004, map[string]string{"tmdb": "4607", "imdb": "tt0411008"}), b: versionMedia("b", "Lost", 2004, map[string]string{"tmdb": "4607", "imdb": "tt1234567"})},
		{name: "partial shared ID cannot bridge namespaces", a: versionMedia("a", "Lost", 2004, map[string]string{"tmdb": "4607"}), b: versionMedia("b", "Lost", 2004, map[string]string{"tmdb": "4607", "imdb": "tt0411008"}), extra: []Media{versionMedia("c", "Lost", 2004, map[string]string{"tmdb": "4607", "imdb": "tt1234567"})}},
		{name: "partial shared ID cannot bridge translated namespaces", a: versionMedia("a", "مفقود", 2004, map[string]string{"tmdb": "4607"}), b: versionMedia("b", "Lost", 2004, map[string]string{"tmdb": "4607", "imdb": "tt0411008"}), extra: []Media{versionMedia("c", "Perdus", 2004, map[string]string{"tmdb": "4607", "imdb": "tt1234567"})}},
		{name: "yearless shared ID cannot bridge remake years", a: versionMedia("a", "مفقود", 0, map[string]string{"tmdb": "4607"}), b: versionMedia("b", "Lost", 2004, map[string]string{"tmdb": "4607"}), extra: []Media{versionMedia("c", "Perdus", 2018, map[string]string{"tmdb": "4607"})}},
		{name: "shared ID resolves unrelated title-only remake", a: versionMedia("a", "Lost", 0, map[string]string{"tmdb": "4607"}), b: versionMedia("b", "مفقود", 2004, map[string]string{"tmdb": "4607"}), extra: []Media{versionMedia("c", "Lost", 2018, map[string]string{"tmdb": "999"})}, want: true},
		{name: "genre is not identity", a: versionMedia("a", "Lost", 2004, nil), b: versionMedia("b", "Fringe", 2004, nil)},
		{name: "yearless remake bridge rejected", a: versionMedia("a", "Lost", 0, nil), b: versionMedia("b", "Lost", 2004, nil), extra: []Media{versionMedia("c", "Lost", 2018, nil)}},
		{name: "unidentified id bridge rejected", a: versionMedia("a", "Lost", 2004, nil), b: versionMedia("b", "Lost", 2004, map[string]string{"tmdb": "4607"}), extra: []Media{versionMedia("c", "Lost", 2004, map[string]string{"tmdb": "999"})}},
		{name: "id fallback where unambiguous", a: versionMedia("a", "Lost", 2004, nil), b: versionMedia("b", "Lost", 2004, map[string]string{"imdb": "tt0411008"}), want: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			a, b := identityForMedia(test.a), identityForMedia(test.b)
			universe := []contentIdentity{a, b}
			for _, media := range test.extra {
				universe = append(universe, identityForMedia(media))
			}
			if got := sameExactWork(a, b, universe); got != test.want {
				t.Fatalf("match=%t want=%t a=%+v b=%+v", got, test.want, a, b)
			}
			if got := sameExactWork(b, a, universe); got != test.want {
				t.Fatalf("reverse match=%t want=%t", got, test.want)
			}
		})
	}
}

func TestVersionSourcesShareOneProofAndKeepFullListOrder(t *testing.T) {
	items := make([]Media, 127)
	for i := range items {
		items[i] = versionMovie(fmt.Sprintf("source-%03d", i), "AR-DUB - Harbor (2020)", 2020, nil)
		items[i].StreamURL = "https://private.invalid/file"
		items[i].Headers = map[string]string{"Authorization": "private token"}
		items[i].Metadata = map[string]string{"private": "private metadata"}
		items[i].ContainerExtension = "mkv"
	}
	items[1].Locked, items[2].Hidden = true, true
	store := newVersionFixture(t, items)
	scope := versionScope(t, store, "picker-viewer")
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token": {Subject: scope.Subject}})
	handler := service.Routes()
	const query = "/versions?include_locked=false&audio_language=ar"
	list := func(fields string) []byte {
		t.Helper()
		got := performAccountRequest(handler, http.MethodGet, "/v1/media/"+items[0].ID+query+fields, "", "token")
		if got.Code != http.StatusOK {
			t.Fatalf("sources status = %d", got.Code)
		}
		assertPrivateNoStore(t, got)
		return got.Body.Bytes()
	}
	full, compact := list(""), list("&fields=sources")
	if len(compact) >= len(full)/3 {
		t.Errorf("a picker should not repeat every peer's identity, full %d B, picker %d B", len(full), len(compact))
	}
	t.Logf("127 copies, full %d B, picker %d B", len(full), len(compact))
	for _, key := range []string{"private", "stream_url", "headers", "openiptv:server_provider_name", "Fixture provider", "logo_url"} {
		if strings.Contains(string(compact), key) {
			t.Errorf("sources included %q", key)
		}
	}
	var want, got ListResponse[Media]
	if json.Unmarshal(full, &want) != nil || json.Unmarshal(compact, &got) != nil ||
		len(got.Items) != len(items)-3 || len(got.Items) != len(want.Items) ||
		got.ExactWork == nil || !reflect.DeepEqual(want.ExactWork, got.ExactWork) {
		t.Fatal("chooser changed the matching set or its proof")
	}
	for i, item := range got.Items {
		peer := want.Items[i]
		if item.ID != peer.ID || item.ExactWork != nil || item.Locked || item.Hidden || !item.Active ||
			item.Type != ContentMovie || item.ProviderID != peer.ProviderID || item.Generation != peer.Generation ||
			item.ContainerExtension != "mkv" || len(item.Presentation.Tags) == 0 || !reflect.DeepEqual(item.Presentation.Tags, peer.Presentation.Tags) {
			t.Fatalf("unexpected source at %d", i)
		}
	}
	for _, params := range []string{"&fields=unknown", "&fields=sources&fields=sources"} {
		if got := performAccountRequest(handler, http.MethodGet, "/v1/media/"+items[0].ID+query+params, "", "token"); got.Code != http.StatusBadRequest {
			t.Errorf("invalid projection status %d", got.Code)
		}
	}
}

func TestSeriesVersionsReturnsExactActiveAuthorizedOffers(t *testing.T) {
	ids := map[string]string{"imdb": "tt0411008", "tmdb": "4607"}
	a := versionMedia("a", "US SUB - Lost (2004) [720p]", 0, ids)
	b := versionMedia("b", "Lost (2004) [1080p]", 0, ids)
	c := versionMedia("c", "مفقود", 2004, ids)
	hidden := versionMedia("hidden", "Lost", 2004, ids)
	hidden.Hidden = true
	locked := versionMedia("locked", "Lost [4K]", 2004, ids)
	locked.Locked = true
	stale := versionMedia("stale", "Lost", 2004, ids)
	media := []Media{a, b, c, hidden, locked, stale, versionMedia("remake", "Lost", 2018, nil), versionMedia("conflict", "Lost", 2004, map[string]string{"tmdb": "999"}), versionMedia("unknown", "Lost", 0, nil), versionMedia("genre", "Fringe", 2008, nil)}
	store := newVersionFixture(t, media)
	if _, err := store.db.Exec(`UPDATE media SET generation=0 WHERE id=?`, stale.ID); err != nil {
		t.Fatal(err)
	}
	scope := versionScope(t, store, "owner")
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, scope)
	got, err := store.SeriesVersions(ctx, a.ID, false)
	if err != nil {
		t.Fatal(err)
	}
	actual := []string{}
	for _, item := range got {
		actual = append(actual, item.ID)
		if item.Metadata["openiptv:server_provider_name"] != "Fixture provider" {
			t.Fatalf("missing provider label: %+v", item.Metadata)
		}
	}
	expected := []string{b.ID, c.ID}
	sort.Strings(expected)
	if !reflect.DeepEqual(actual, expected) {
		t.Fatalf("versions=%v want=%v", actual, expected)
	}
	got, err = store.SeriesVersions(ctx, a.ID, true)
	if err != nil || len(got) != 3 {
		t.Fatalf("locked versions=%+v err=%v", got, err)
	}
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"owner-token": {Subject: "owner"}})
	response := performAccountRequest(service.Routes(), http.MethodGet, "/v1/media/"+a.ID+"/versions?include_locked=false", "", "owner-token")
	if response.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
	}
	assertPrivateNoStore(t, response)
	if err := store.SetAccountCatalogAccess(t.Context(), "owner", false); err != nil {
		t.Fatal(err)
	}
	denied := performAccountRequest(service.Routes(), http.MethodGet, "/v1/media/"+a.ID+"/versions", "", "owner-token")
	if denied.Code != http.StatusForbidden {
		t.Fatalf("revoked status=%d", denied.Code)
	}
}

func TestExactWorkIncludesConflictsThroughCandidateNamespace(t *testing.T) {
	a := versionMedia("peer-a", "Lost", 2004, map[string]string{"tmdb": "4607", "imdb": "tt0411008"})
	b := versionMedia("peer-b", "مفقود", 2004, map[string]string{"tmdb": "4607", "tvdb": "73739"})
	c := versionMedia("peer-c", "Perdus", 2004, map[string]string{"tvdb": "73739", "imdb": "tt1234567"})
	// D shares only the newly found witness's extra namespace. It must not
	// seed a recursive/global traversal beyond this pair's evidence.
	d := versionMedia("peer-d", "Outside the pair", 2004, map[string]string{"imdb": "tt1234567", "tmdb": "999"})
	store := newVersionFixture(t, []Media{a, b, c, d})
	if _, err := store.db.Exec(`INSERT INTO providers(id,name,type,base_url,user_agent,generation,created_at,updated_at) VALUES(2,'Foreign fixture','XTREAM','','',0,0,0)`); err != nil {
		t.Fatal(err)
	}
	foreign := versionMedia("peer-foreign", "Foreign peer", 2008, map[string]string{"tvdb": "73739", "imdb": "tt7654321"})
	foreign.ID, foreign.ProviderID = stableMediaID(2, ContentSeries, foreign.RemoteID), 2
	publishVersionFixture(t, store, 2, []Media{foreign})
	scope := versionScope(t, store, "candidate-namespace-owner")
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"token": {Subject: scope.Subject}})
	witnesses := []exactWorkWireWitness{
		{MediaType: ContentSeries, CanonicalTitle: "lost", Year: 2004, ExternalIDs: map[string]string{"tmdb": "4607", "imdb": "tt0411008"}},
		{MediaType: ContentSeries, CanonicalTitle: "مفقود", Year: 2004, ExternalIDs: map[string]string{"tmdb": "4607", "tvdb": "73739"}},
		{MediaType: ContentSeries, CanonicalTitle: "perdus", Year: 2004, ExternalIDs: map[string]string{"tvdb": "73739", "imdb": "tt1234567"}},
	}
	if sameExactWork(identityForMedia(a), identityForMedia(b), []contentIdentity{identityForMedia(a), identityForMedia(b), identityForMedia(c)}) {
		t.Fatal("fixture did not establish the full-universe namespace conflict")
	}
	for _, path := range []string{"/v1/media/" + a.ID, "/v1/media/" + a.ID + "/versions"} {
		response := performAccountRequest(service.Routes(), http.MethodGet, path, "", "token")
		if response.Code != http.StatusOK {
			t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
		}
		if strings.HasSuffix(path, "/versions") {
			var versions ListResponse[Media]
			if err := json.Unmarshal(response.Body.Bytes(), &versions); err != nil {
				t.Fatal(err)
			}
			if len(versions.Items) != 0 {
				t.Fatalf("candidate's other namespace hid an unplayed conflict: alternatives=%+v", versions.Items)
			}
		}
		assertExactWorkWire(t, response.Body.Bytes(), store, a, []string{a.ID}, witnesses)
	}
	ea, eb := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b)
	if _, _, err := store.AccountPutProgress(t.Context(), scope, ea[0].ID, ProgressMutationRequest{
		PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().UTC().Add(-time.Hour), EventID: "candidate-namespace-watch",
	}); err != nil {
		t.Fatal(err)
	}
	var copies int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_progress WHERE subject_id=? AND profile_id=? AND media_id=?`,
		scope.Subject, scope.ProfileID, eb[0].ID).Scan(&copies); err != nil {
		t.Fatal(err)
	}
	if copies != 0 {
		t.Fatal("fanout persisted a checkpoint across the candidate-namespace conflict")
	}
	if _, err := store.AccountPlaybackState(t.Context(), scope, eb[0].ID); !errors.Is(err, ErrProgressStateNotFound) {
		t.Fatalf("candidate namespace conflict inherited playback: %v", err)
	}
}

func TestSharedEpisodeProgressOrdersMutationsAndHydratesTombstones(t *testing.T) {
	a, b, c := versionMedia("a", "Lost [720p]", 2004, nil), versionMedia("b", "Lost [1080p]", 2004, nil), versionMedia("c", "US SUB - Lost", 2004, nil)
	store := newVersionFixture(t, []Media{a, b, c})
	ea, eb := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b)
	scope := versionScope(t, store, "owner")
	playedAt := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	first := ProgressMutationRequest{PositionMS: 120000, DurationMS: 600000, PlayedAt: playedAt, EventID: "first"}
	if _, applied, err := store.AccountPutProgress(t.Context(), scope, ea[0].ID, first); err != nil || !applied {
		t.Fatalf("first applied=%t err=%v", applied, err)
	}
	newer := first
	newer.PositionMS = 600000
	newer.PlayedAt = playedAt.Add(time.Minute)
	newer.EventID = "complete"
	complete, applied, err := store.AccountPutProgress(t.Context(), scope, eb[0].ID, newer)
	if err != nil || !applied || !complete.Completed {
		t.Fatalf("complete=%+v applied=%t err=%v", complete, applied, err)
	}
	stale := first
	stale.EventID = "older-other-source"
	if state, applied, err := store.AccountPutProgress(t.Context(), scope, ea[0].ID, stale); err != nil || applied || state.EventID != newer.EventID {
		t.Fatalf("stale=%+v applied=%t err=%v", state, applied, err)
	}
	retry, applied, err := store.AccountPutProgress(t.Context(), scope, eb[0].ID, newer)
	if err != nil || applied || retry.Revision != complete.Revision {
		t.Fatalf("retry=%+v applied=%t err=%v", retry, applied, err)
	}
	start := first
	start.PositionMS = 0
	start.PlayedAt = playedAt.Add(2 * time.Minute)
	start.EventID = "restart"
	if _, applied, err := store.AccountPutProgress(t.Context(), scope, ea[0].ID, start); err != nil || !applied {
		t.Fatalf("restart applied=%t err=%v", applied, err)
	}
	for _, id := range []string{ea[0].ID, eb[0].ID} {
		state, err := store.AccountPlaybackState(t.Context(), scope, id)
		if err != nil || state.Completed || state.PositionMS != 0 {
			t.Fatalf("restart alias=%+v err=%v", state, err)
		}
	}
	remove := RemoveProgressRequest{PlayedAt: playedAt.Add(3 * time.Minute), EventID: "remove"}
	if _, applied, err := store.AccountRemoveProgress(t.Context(), scope, eb[0].ID, remove); err != nil || !applied {
		t.Fatalf("remove applied=%t err=%v", applied, err)
	}
	if state, applied, err := store.AccountPutProgress(t.Context(), scope, eb[0].ID, newer); err != nil || applied || !state.Removed {
		t.Fatalf("old replay=%+v applied=%t err=%v", state, applied, err)
	}
	ec := cacheVersionEpisodes(t, store, c)
	for _, id := range []string{ea[0].ID, eb[0].ID, ec[0].ID} {
		state, err := store.AccountPlaybackState(t.Context(), scope, id)
		if err != nil || !state.Removed || state.EventID != remove.EventID || state.MediaID != id {
			t.Fatalf("tombstone alias=%+v err=%v", state, err)
		}
	}
	if _, err := store.AccountPlaybackState(t.Context(), scope, ec[1].ID); !errors.Is(err, ErrProgressStateNotFound) {
		t.Fatalf("other episode got progress: %v", err)
	}
	seen := map[string]bool{}
	cursor := accountProgressCursor{}
	for {
		states, next, err := store.AccountPlaybackStatesPage(t.Context(), scope, 1, cursor)
		if err != nil {
			t.Fatal(err)
		}
		for _, state := range states {
			if seen[state.MediaID] || !state.Removed {
				t.Fatalf("invalid page %+v", state)
			}
			seen[state.MediaID] = true
		}
		if next == "" {
			break
		}
		cursor, err = parseAccountProgressCursor(next, scope)
		if err != nil {
			t.Fatal(err)
		}
	}
	if len(seen) != 3 {
		t.Fatalf("walked aliases=%v", seen)
	}
	if _, _, err := store.AccountPutProgress(t.Context(), scope, ea[0].ID, ProgressMutationRequest{PositionMS: 1, DurationMS: 600000, PlayedAt: newer.PlayedAt, EventID: newer.EventID}); !errors.Is(err, ErrProgressEventConflict) {
		t.Fatalf("event conflict=%v", err)
	}
	var events int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_playback_events WHERE subject_id=?`, scope.Subject).Scan(&events); err != nil || events != 5 {
		t.Fatalf("source events=%d err=%v", events, err)
	}
}

func TestSharedProgressSurvivesCatalogAndEpisodeCacheReplacement(t *testing.T) {
	a := versionMedia("original", "Lost (2004) [720p]", 0, map[string]string{"tmdb": "4607"})
	store := newVersionFixture(t, []Media{a})
	episodes := cacheVersionEpisodes(t, store, a)
	scope := versionScope(t, store, "owner")
	at := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	if _, _, err := store.AccountPutProgress(t.Context(), scope, episodes[0].ID, ProgressMutationRequest{PositionMS: 120000, DurationMS: 600000, PlayedAt: at, EventID: "watch"}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.AccountRemoveProgress(t.Context(), scope, episodes[0].ID, RemoveProgressRequest{PlayedAt: at.Add(time.Minute), EventID: "remove"}); err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{"episodes", "episode_cache"} {
		if _, err := store.db.Exec("DELETE FROM " + table); err != nil {
			t.Fatal(err)
		}
	}
	b := versionMedia("replacement", "مفقود", 2004, map[string]string{"tmdb_id": "4607"})
	publishVersionFixture(t, store, 1, []Media{b})
	replacement := cacheVersionEpisodes(t, store, b)
	state, err := store.AccountPlaybackState(t.Context(), scope, replacement[0].ID)
	if err != nil || !state.Removed || state.EventID != "remove" || state.PositionMS != 120000 {
		t.Fatalf("replacement=%+v err=%v", state, err)
	}
	states, err := store.AccountPlaybackStates(t.Context(), scope, 100)
	if err != nil {
		t.Fatal(err)
	}
	found := false
	for _, state := range states {
		if state.MediaID == replacement[0].ID {
			found = state.Removed
		}
	}
	if !found {
		t.Fatalf("replacement absent from sync: %+v", states)
	}
}

func TestSharedProgressRejectsUnknownAndDuplicateEpisodeCoordinates(t *testing.T) {
	a, b := versionMedia("a", "Lost", 2004, nil), versionMedia("b", "Lost", 2004, nil)
	store := newVersionFixture(t, []Media{a, b})
	ea, eb := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b)
	duplicate := eb[0]
	duplicate.ID = stableMediaID(1, MediaTypeEpisode, "duplicate")
	stored, _ := store.MediaByID(t.Context(), b.ID)
	if err := store.CacheEpisodes(t.Context(), *stored, append(eb, duplicate)); err != nil {
		t.Fatal(err)
	}
	scope := versionScope(t, store, "owner")
	at := time.Now().UTC().Add(-time.Hour)
	if _, _, err := store.AccountPutProgress(t.Context(), scope, ea[0].ID, ProgressMutationRequest{PositionMS: 100, DurationMS: 600000, PlayedAt: at, EventID: "known"}); err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{eb[0].ID, duplicate.ID} {
		if _, err := store.AccountPlaybackState(t.Context(), scope, id); !errors.Is(err, ErrProgressStateNotFound) {
			t.Fatalf("duplicate inherited: %s %v", id, err)
		}
	}
	unknown := ea[1]
	unknown.EpisodeNumber = 0
	stored, _ = store.MediaByID(t.Context(), a.ID)
	if err := store.CacheEpisodes(t.Context(), *stored, []Episode{unknown}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := store.AccountPutProgress(t.Context(), scope, unknown.ID, ProgressMutationRequest{PositionMS: 100, DurationMS: 600000, PlayedAt: at, EventID: "unknown"}); err != nil {
		t.Fatal(err)
	}
	if _, err := store.AccountPlaybackState(t.Context(), scope, eb[1].ID); !errors.Is(err, ErrProgressStateNotFound) {
		t.Fatalf("unknown coordinate inherited: %v", err)
	}
}

func TestSharedProgressDoesNotCrossAccountsProfilesOrUnauthorizedProviders(t *testing.T) {
	a, b := versionMedia("a", "Lost", 2004, nil), versionMedia("b", "Lost", 2004, nil)
	store := newVersionFixture(t, []Media{a, b})
	ea := cacheVersionEpisodes(t, store, a)
	eb := cacheVersionEpisodes(t, store, b)
	if _, err := store.db.Exec(`INSERT INTO providers(id,name,type,base_url,user_agent,generation,created_at,updated_at) VALUES(2,'Other','XTREAM','','',0,0,0)`); err != nil {
		t.Fatal(err)
	}
	other := versionMedia("other", "Lost", 2004, nil)
	other.ProviderID = 2
	other.ID = stableMediaID(2, ContentSeries, "other")
	publishVersionFixture(t, store, 2, []Media{other})
	eo := cacheVersionEpisodes(t, store, other)
	versions, err := store.SeriesVersions(t.Context(), a.ID, true)
	if err != nil || len(versions) != 1 || versions[0].ID != b.ID {
		t.Fatalf("deployment versions=%+v err=%v", versions, err)
	}
	owner, peer := versionScope(t, store, "owner"), versionScope(t, store, "peer")
	second := AccountScope{Subject: owner.Subject, ProfileID: "second", StorageProfileID: accountStorageProfileID(owner.Subject, "second")}
	if _, err := store.db.Exec(`INSERT INTO profiles(id,name,created_at,updated_at) VALUES(?,'Second',0,0)`, second.StorageProfileID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`INSERT INTO account_profiles(subject_id,profile_id,storage_profile_id,created_at,updated_at) VALUES(?,?,?,0,0)`, second.Subject, second.ProfileID, second.StorageProfileID); err != nil {
		t.Fatal(err)
	}
	request := ProgressMutationRequest{PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().UTC().Add(-time.Hour), EventID: "shared-id"}
	if _, _, err := store.AccountPutProgress(t.Context(), owner, ea[0].ID, request); err != nil {
		t.Fatal(err)
	}
	if _, err := store.AccountPlaybackState(t.Context(), owner, eb[0].ID); err != nil {
		t.Fatal(err)
	}
	for _, scope := range []AccountScope{peer, second} {
		if _, err := store.AccountPlaybackState(t.Context(), scope, eb[0].ID); !errors.Is(err, ErrProgressStateNotFound) {
			t.Fatalf("scope leak %+v: %v", scope, err)
		}
	}
	if _, err := store.AccountPlaybackState(t.Context(), owner, eo[0].ID); !errors.Is(err, ErrProgressStateNotFound) {
		t.Fatalf("provider progress leaked: %v", err)
	}
	if _, _, err := store.AccountPutProgress(t.Context(), owner, eo[0].ID, request); !errors.Is(err, ErrProgressTargetNotFound) {
		t.Fatalf("provider write=%v", err)
	}
	if _, err := store.PlaybackState(t.Context(), eb[0].ID); !errors.Is(err, ErrProgressStateNotFound) {
		t.Fatalf("account->legacy leak: %v", err)
	}
	if _, _, err := store.PutProgress(t.Context(), ea[0].ID, request); err != nil {
		t.Fatal(err)
	}
	if state, err := store.PlaybackState(t.Context(), eo[0].ID); err != nil || state.PositionMS != request.PositionMS {
		t.Fatalf("authorized legacy cross-provider=%+v %v", state, err)
	}
}

func TestSharedMovieProgressUsesLWWWithoutChangingStreamMetadata(t *testing.T) {
	a, b := versionMedia("a", "Moon Mystery [720p]", 2024, nil), versionMedia("b", "Moon Mystery [4K]", 2024, nil)
	for _, media := range []*Media{&a, &b} {
		media.Type, media.CategoryRemoteID = ContentMovie, "movies"
		media.ID = stableMediaID(1, ContentMovie, media.RemoteID)
	}
	short, long := int64(500000), int64(600000)
	a.DurationMS, b.DurationMS = &short, &long
	store := newVersionFixture(t, []Media{a, b})
	scope := versionScope(t, store, "owner")
	at := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	newer := ProgressMutationRequest{PositionMS: 120000, DurationMS: long, PlayedAt: at, EventID: "z-event"}
	if _, _, err := store.AccountPutProgress(t.Context(), scope, b.ID, newer); err != nil {
		t.Fatal(err)
	}
	older := newer
	older.PositionMS, older.EventID = 300000, "a-event"
	state, applied, err := store.AccountPutProgress(t.Context(), scope, a.ID, older)
	if err != nil || applied || state.PositionMS != newer.PositionMS || state.EventID != newer.EventID {
		t.Fatalf("equal-time ordering=%+v applied=%t err=%v", state, applied, err)
	}
	media, err := store.MediaByID(t.Context(), a.ID)
	if err != nil || media.DurationMS == nil || *media.DurationMS != short {
		t.Fatalf("stream duration changed=%+v err=%v", media, err)
	}
	feed, err := store.AccountFeed(t.Context(), scope, feedOptions{ContentType: ContentMovie, Limit: 30, IncludeLocked: true})
	if err != nil || len(feed.Sections[0].Items) != 1 || feed.Sections[0].Items[0].MediaID != b.ID {
		t.Fatalf("movie continuation=%+v err=%v", feed, err)
	}
}

func TestContinueWatchingDeduplicatesVersionsAndRetainsPlayedSource(t *testing.T) {
	a, b := versionMedia("a", "Lost", 2004, nil), versionMedia("b", "Lost [4K]", 2004, nil)
	store := newVersionFixture(t, []Media{a, b})
	ea, eb := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b)
	scope := versionScope(t, store, "owner")
	request := ProgressMutationRequest{PositionMS: 120000, DurationMS: 600000, PlayedAt: time.Now().UTC().Add(-time.Hour), EventID: "watch-other-version"}
	if _, _, err := store.AccountPutProgress(t.Context(), scope, eb[0].ID, request); err != nil {
		t.Fatal(err)
	}
	feed, err := store.AccountFeed(t.Context(), scope, feedOptions{ContentType: ContentSeries, Limit: 30, IncludeLocked: true})
	if err != nil {
		t.Fatal(err)
	}
	items := feed.Sections[0].Items
	if len(items) != 1 || items[0].MediaID != eb[0].ID || items[0].Progress.PositionMS != 120000 {
		t.Fatalf("continuation=%+v", items)
	}
	request.PositionMS = 600000
	request.PlayedAt = request.PlayedAt.Add(time.Minute)
	request.EventID = "complete"
	if _, _, err := store.AccountPutProgress(t.Context(), scope, eb[0].ID, request); err != nil {
		t.Fatal(err)
	}
	feed, err = store.AccountFeed(t.Context(), scope, feedOptions{ContentType: ContentSeries, Limit: 30, IncludeLocked: true})
	if err != nil {
		t.Fatal(err)
	}
	items = feed.Sections[0].Items
	if len(items) != 1 || items[0].MediaID != eb[1].ID || items[0].ContinuationType != ContinuationTypeNext {
		t.Fatalf("next continuation=%+v ea=%+v", items, ea)
	}
}

func TestDelayedIdentityConflictsCannotResurrectOldAliasCopies(t *testing.T) {
	a, b := versionMedia("a", "Lost", 2004, map[string]string{"tmdb": "4607"}), versionMedia("b", "Lost", 2004, map[string]string{"tmdb": "4607"})
	weak := versionMedia("weak", "Lost", 0, nil)
	store := newVersionFixture(t, []Media{a, b, weak})
	ea, eb, ew := cacheVersionEpisodes(t, store, a), cacheVersionEpisodes(t, store, b), cacheVersionEpisodes(t, store, weak)
	scope := versionScope(t, store, "owner")
	at := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	request := ProgressMutationRequest{PositionMS: 100000, DurationMS: 600000, PlayedAt: at, EventID: "identified"}
	older, _, err := store.AccountPutProgress(t.Context(), scope, ea[0].ID, request)
	if err != nil {
		t.Fatal(err)
	}
	request.PositionMS = 200000
	request.PlayedAt = at.Add(time.Minute)
	request.EventID = "weak-source"
	if _, _, err := store.AccountPutProgress(t.Context(), scope, ew[0].ID, request); err != nil {
		t.Fatal(err)
	}
	// Keep an older compatible state, modeling an existing offline history row.
	if _, err := store.db.Exec(`UPDATE account_playback_progress SET position_ms=?,played_at=?,event_id=? WHERE subject_id=? AND profile_id=? AND media_id=?`, older.PositionMS, older.PlayedAt.UnixMilli(), older.EventID, scope.Subject, scope.ProfileID, ea[0].ID); err != nil {
		t.Fatal(err)
	}
	weak.Year = new(int)
	*weak.Year = 2018
	weak.Metadata = map[string]string{"tmdb": "999"}
	publishVersionFixture(t, store, 1, []Media{a, b, weak})
	for _, id := range []string{ea[0].ID, eb[0].ID} {
		state, err := store.AccountPlaybackState(t.Context(), scope, id)
		if err != nil || state.EventID != "identified" || state.PositionMS != 100000 {
			t.Fatalf("compatible exact GET=%+v err=%v", state, err)
		}
	}
	if _, err := store.AccountPlaybackState(t.Context(), scope, ew[0].ID); !errors.Is(err, ErrProgressStateNotFound) {
		t.Fatalf("repurposed source inherited old history: %v", err)
	}
	states, err := store.AccountPlaybackStates(t.Context(), scope, 100)
	if err != nil {
		t.Fatal(err)
	}
	for _, state := range states {
		if state.MediaID == ew[0].ID || state.EventID == "weak-source" {
			t.Fatalf("invalid origin survived list: %+v", state)
		}
	}
	// A genuinely new event for the repurposed row can establish new progress.
	request.PlayedAt = at.Add(2 * time.Minute)
	request.EventID = "new-show"
	if _, _, err := store.AccountPutProgress(t.Context(), scope, ew[0].ID, request); err != nil {
		t.Fatal(err)
	}
	if state, err := store.AccountPlaybackState(t.Context(), scope, eb[0].ID); err != nil || state.EventID != "identified" {
		t.Fatalf("new remake contaminated source=%+v err=%v", state, err)
	}
}
