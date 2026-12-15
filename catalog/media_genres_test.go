package main

import (
	"database/sql"
	"encoding/json"
	"errors"
	"maps"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"gopkg.in/yaml.v3"
)

type mediaGenreFixture struct {
	store      *Store
	service    *Service
	provider   Provider
	categories []Category
	catalog    []Media
}

func newMediaGenreFixture(t *testing.T) *mediaGenreFixture {
	t.Helper()
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	provider, err := store.EnsureProvider(t.Context(), Config{
		ProviderName: "genres", UpstreamBaseURL: "http://provider.example",
		UpstreamUsername: "user", UpstreamPassword: "private-pass",
	})
	if err != nil {
		t.Fatal(err)
	}
	movie := func(id, name, category string) Media {
		return Media{ID: "1:movie:" + id, RemoteID: id, Type: ContentMovie, CategoryRemoteID: category, Name: name,
			StreamURL: "http://provider.example/movie/user/private-pass/" + id + ".mp4"}
	}
	series := func(id, name, category, genre string) Media {
		return Media{ID: "1:series:" + id, RemoteID: id, Type: ContentSeries, CategoryRemoteID: category, Name: name, Genre: genre}
	}
	fixture := &mediaGenreFixture{
		store: store, provider: provider,
		categories: []Category{
			{RemoteID: "en", Name: "EN| MOVIES", Type: ContentMovie, SortOrder: 1},
			{RemoteID: "4k", Name: "4K| MOVIES", Type: ContentMovie, SortOrder: 2},
			{RemoteID: "horror", Name: "EN| HORROR", Type: ContentMovie, SortOrder: 3},
			{RemoteID: "ar", Name: "AR| SERIES", Type: ContentSeries, SortOrder: 4},
			{RemoteID: "anime", Name: "AR| ANIME", Type: ContentSeries, SortOrder: 5},
		},
		catalog: []Media{
			movie("m1", "EN - Heat (1995)", "en"),
			movie("m2", "4K-EN - Heat (1995)", "4k"),
			movie("m3", "EN - A Film Nobody Knows", "en"),
			movie("m4", "EN - Scary Night", "horror"),
			series("s1", "AR - باب الحارة", "ar", "دراما ,جريمة"),
			series("s2", "AR-ANM-S - One Piece", "anime", "Action, Adventure"),
		},
	}
	fixture.publish(t, 1, fixture.catalog)
	// Both Heat copies are one canonical work.
	now := time.Now().UTC().UnixMilli()
	if _, err := store.db.ExecContext(t.Context(), `
		INSERT INTO content_works(work_id, media_type, display_title, normalized_title, identity_year,
			match_algorithm_version, created_at, updated_at)
		VALUES('w-heat', 'MOVIE', 'Heat', 'heat', 1995, 'test', ?, ?)`, now, now); err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{"1:movie:m1", "1:movie:m2"} {
		if _, err := store.db.ExecContext(t.Context(), `
			INSERT INTO catalog_offerings(offer_id, work_id, provider_id, media_id, match_method,
				match_confidence, match_algorithm_version, created_at, updated_at)
			VALUES(?, 'w-heat', ?, ?, 'test', 1, 'test', ?, ?)`, "offer-"+id, provider.ID, id, now, now); err != nil {
			t.Fatal(err)
		}
	}
	fixture.service = NewService(Config{ReadToken: "read-token"}, store)
	return fixture
}

func (f *mediaGenreFixture) publish(t *testing.T, generation int64, items []Media) {
	t.Helper()
	if _, err := f.store.ReplaceCatalog(t.Context(), f.provider, generation, f.categories, func(writer *CatalogTx) error {
		for _, item := range items {
			if err := writer.UpsertMedia(t.Context(), item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
}

func (f *mediaGenreFixture) refresh(t *testing.T, scan bool) {
	t.Helper()
	if err := f.service.RefreshMediaGenres(t.Context(), "test", scan, scan); err != nil {
		t.Fatal(err)
	}
}

func (f *mediaGenreFixture) media(t *testing.T, id string) Media {
	t.Helper()
	media, err := f.store.MediaByID(t.Context(), id)
	if err != nil || media == nil {
		t.Fatalf("media %s: %v", id, err)
	}
	return *media
}

func (f *mediaGenreFixture) list(t *testing.T, opts ListMediaOptions) []string {
	t.Helper()
	items, _, _, err := f.store.ListMedia(t.Context(), opts)
	if err != nil {
		t.Fatal(err)
	}
	ids := make([]string, 0, len(items))
	for _, item := range items {
		ids = append(ids, item.ID)
	}
	return ids
}

func TestMediaGenresResolveFilterAndCountPerWork(t *testing.T) {
	f := newMediaGenreFixture(t)
	ctx := t.Context()
	f.refresh(t, true)

	for id, want := range map[string][]string{
		"1:movie:m1":  nil,
		"1:movie:m3":  nil,
		"1:movie:m4":  {"horror"},
		"1:series:s1": {"drama", "crime"},
		"1:series:s2": {"anime", "action", "adventure"},
	} {
		if got := f.media(t, id).Genres; !slices.Equal(got, want) {
			t.Errorf("%s genres = %q, want %q", id, got, want)
		}
	}
	if got := f.media(t, "1:movie:m4").Genre; got != "Horror" {
		t.Errorf("an empty provider genre is not filled: %q", got)
	}
	if got := f.media(t, "1:series:s1").Genre; got != "دراما ,جريمة" {
		t.Errorf("the provider's own genre was replaced: %q", got)
	}

	// TMDB's genres reach every copy of the work at the next refresh.
	if _, err := f.store.UpsertMetadataFacts(ctx, []MetadataFact{{
		WorkID: "w-heat", Field: MetadataGenres, ValueJSON: json.RawMessage(`["Crime","Drama","Thriller"]`),
		Source: tmdbMetadataSourceName, SourceRecordID: "949", SourceVersion: tmdbMetadataAlgorithmVersion,
		Confidence: 0.99, ObservedAt: time.Now().UTC(),
	}}); err != nil {
		t.Fatal(err)
	}
	f.refresh(t, false)
	for _, id := range []string{"1:movie:m1", "1:movie:m2"} {
		media := f.media(t, id)
		if !slices.Equal(media.Genres, []string{"crime", "drama", "thriller"}) || media.Genre != "Crime / Drama / Thriller" {
			t.Errorf("%s genres = %q genre = %q", id, media.Genres, media.Genre)
		}
	}

	// One row per work: unlocked copies first, then a stable order.
	if got := f.list(t, ListMediaOptions{Type: ContentMovie, Genre: "crime", Sort: MediaSortNameAsc}); !slices.Equal(got, []string{"1:movie:m1"}) {
		t.Errorf("crime movies = %q", got)
	}
	// Within a category, the work's best copy there.
	if got := f.list(t, ListMediaOptions{Type: ContentMovie, Genre: "crime", CategoryID: "en"}); !slices.Equal(got, []string{"1:movie:m1"}) {
		t.Errorf("crime movies in EN = %q", got)
	}
	if got := f.list(t, ListMediaOptions{Type: ContentMovie, Genre: "horror", CategoryID: "en"}); len(got) != 0 {
		t.Errorf("horror movies in EN = %q", got)
	}
	if got := f.list(t, ListMediaOptions{Genre: "drama", Sort: MediaSortNameAsc}); !slices.Equal(got, []string{"1:series:s1", "1:movie:m1"}) {
		t.Errorf("drama of both types = %q", got)
	}
	// Without genre the list is unchanged.
	if got := f.list(t, ListMediaOptions{Type: ContentMovie}); len(got) != 4 {
		t.Errorf("movies = %q", got)
	}

	genres, generation, err := f.store.ListMediaGenres(ctx, ContentMovie, true)
	if err != nil {
		t.Fatal(err)
	}
	if generation != 1 || len(genres) != 4 || genres[0] != (MediaGenreCount{ID: "crime", Name: "Crime", Count: 1}) ||
		genres[2].ID != "horror" || genres[3].ID != "thriller" {
		t.Errorf("movie genres = %+v generation=%d", genres, generation)
	}

	// An unchanged catalog rewrites nothing.
	resolvedAt := func(id string) int64 {
		t.Helper()
		var at int64
		if err := f.store.db.QueryRowContext(ctx, `SELECT resolved_at FROM media_genre_state WHERE media_id=?`, id).Scan(&at); err != nil {
			t.Fatal(err)
		}
		return at
	}
	before := resolvedAt("1:series:s1")
	time.Sleep(5 * time.Millisecond)
	f.refresh(t, true)
	if after := resolvedAt("1:series:s1"); after != before {
		t.Errorf("an unchanged row was rewritten: %d -> %d", before, after)
	}

	// A republished catalog: a changed genre is resolved again and a removed
	// title leaves the genre tables.
	next := slices.Clone(f.catalog)
	next[4].Genre = "كوميدي"
	next = slices.DeleteFunc(next, func(media Media) bool { return media.ID == "1:movie:m4" })
	f.publish(t, 2, next)
	f.refresh(t, true)
	if got := f.media(t, "1:series:s1").Genres; !slices.Equal(got, []string{"comedy"}) {
		t.Errorf("republished series genres = %q", got)
	}
	var left int
	if err := f.store.db.QueryRowContext(ctx, `
		SELECT (SELECT COUNT(*) FROM media_genres WHERE media_id='1:movie:m4')
			+ (SELECT COUNT(*) FROM media_genre_state WHERE media_id='1:movie:m4')`).Scan(&left); err != nil {
		t.Fatal(err)
	}
	if left != 0 {
		t.Errorf("a removed movie kept %d genre rows", left)
	}
}

func TestMediaGenreCursorIsBoundToTheGenre(t *testing.T) {
	opts := ListMediaOptions{Type: ContentMovie, Sort: MediaSortNameAsc}
	plain := mediaCursorOrderingBinding(opts, MediaSortNameAsc)
	opts.Genre = "drama"
	if drama := mediaCursorOrderingBinding(opts, MediaSortNameAsc); drama == plain {
		t.Fatal("a genre cursor is valid for the unfiltered list")
	}
}

func TestGenreAPIValidatesAndCounts(t *testing.T) {
	f := newMediaGenreFixture(t)
	f.refresh(t, true)
	get := func(path string) *httptest.ResponseRecorder {
		request := httptest.NewRequest(http.MethodGet, path, nil)
		request.Header.Set("Authorization", "Bearer read-token")
		response := httptest.NewRecorder()
		f.service.Routes().ServeHTTP(response, request)
		return response
	}
	for _, path := range []string{"/v1/genres", "/v1/genres?type=LIVE", "/v1/media?genre=gardening",
		"/v1/media?type=LIVE&genre=drama"} {
		if response := get(path); response.Code != http.StatusBadRequest {
			t.Errorf("%s = %d %s", path, response.Code, response.Body.String())
		}
	}
	response := get("/v1/genres?type=SERIES")
	if response.Code != http.StatusOK {
		t.Fatalf("genres = %d %s", response.Code, response.Body.String())
	}
	var page ListResponse[MediaGenreCount]
	if err := json.NewDecoder(response.Body).Decode(&page); err != nil {
		t.Fatal(err)
	}
	ids := make([]string, 0, len(page.Items))
	for _, item := range page.Items {
		ids = append(ids, item.ID)
	}
	if !slices.Equal(ids, []string{"action", "adventure", "anime", "crime", "drama"}) {
		t.Errorf("series genres = %+v", page.Items)
	}
	response = get("/v1/media?type=SERIES&genre=anime")
	var media ListResponse[Media]
	if err := json.NewDecoder(response.Body).Decode(&media); err != nil {
		t.Fatal(err)
	}
	if response.Code != http.StatusOK || len(media.Items) != 1 || !slices.Equal(media.Items[0].Genres, []string{"anime", "action", "adventure"}) {
		t.Errorf("anime series = %d %+v", response.Code, media.Items)
	}
}

func TestOpenAPIDeclaresTheGenreContract(t *testing.T) {
	var document struct {
		Paths      map[string]any `yaml:"paths"`
		Components struct {
			Schemas map[string]struct {
				Enum       []string       `yaml:"enum"`
				Properties map[string]any `yaml:"properties"`
			} `yaml:"schemas"`
		} `yaml:"components"`
	}
	if err := yaml.Unmarshal(openAPISpec, &document); err != nil {
		t.Fatalf("OpenAPI YAML is invalid: %v", err)
	}
	if _, found := document.Paths["/v1/genres"]; !found {
		t.Fatal("/v1/genres is not documented")
	}
	ids := make([]string, 0, len(mediaGenres))
	for _, genre := range mediaGenres {
		ids = append(ids, genre.ID)
	}
	if got := document.Components.Schemas["MediaGenreId"].Enum; !slices.Equal(got, ids) {
		t.Fatalf("MediaGenreId = %q", got)
	}
	if _, found := document.Components.Schemas["Media"].Properties["genres"]; !found {
		t.Fatal("Media.genres is not documented")
	}
}

func TestGenreCountsFollowCommittedCatalogAndMemberships(t *testing.T) {
	f := newMediaGenreFixture(t)
	ctx := t.Context()
	db := f.store.db
	// Compare every type and visibility bucket to the original query, including
	// between publication and asynchronous genre resolution.
	check := func(wantGeneration int64) {
		t.Helper()
		for _, typ := range []string{ContentMovie, ContentSeries} {
			for _, locked := range []bool{false, true} {
				got, gen, err := f.store.ListMediaGenres(ctx, typ, locked)
				if err != nil || gen != wantGeneration {
					t.Fatalf("genres generation=%d want=%d err=%v", gen, wantGeneration, err)
				}
				want := map[string]int64{}
				rows, err := db.QueryContext(ctx, `SELECT g.genre, COUNT(*) FROM media_genres g
					JOIN media m ON m.id=g.media_id WHERE g.copy_rank=1 AND m.type=? AND m.provider_id=?
					AND m.generation=? AND (m.locked=0 OR ?=1) GROUP BY g.genre`, typ, f.provider.ID, gen, boolInt(locked))
				if err != nil {
					t.Fatal(err)
				}
				for rows.Next() {
					var id string
					var n int64
					if err := rows.Scan(&id, &n); err != nil {
						t.Fatal(err)
					}
					want[id] = n
				}
				if err := rows.Err(); err != nil {
					t.Fatal(err)
				}
				rows.Close()
				counts := map[string]int64{}
				for _, item := range got {
					counts[item.ID] = item.Count
				}
				if !maps.Equal(counts, want) {
					t.Fatalf("%s include_locked=%v generation=%d got=%v want=%v", typ, locked, gen, counts, want)
				}
			}
		}
	}
	check(1)
	next := slices.Clone(f.catalog)
	next[0].Genre = "crime, drama"
	next[3].Genre = "crime"
	next[3].Locked = true
	f.publish(t, 2, next)
	f.refresh(t, true)
	check(2)

	// Upgrade an existing, resolved catalog. Counts must be ready on first read.
	for _, direction := range []string{"down", "up"} {
		if _, err := db.ExecContext(ctx, sharedPostgresTestMigration("000047_media_genre_counts", direction)); err != nil {
			t.Fatal(err)
		}
	}
	check(2)

	next[0].Locked = true // The other Heat copy becomes first at the next refresh.
	next[3].Genre = "music"
	next[3].Locked = false
	next = slices.Delete(next, 4, 5)
	f.publish(t, 3, next)
	check(3)
	f.refresh(t, true)
	check(3)
	// A retry may see the same batch again.
	for i := 0; i < 2; i++ {
		if err := f.store.deleteMediaGenreRows(ctx, []string{next[3].ID}); err != nil {
			t.Fatal(err)
		}
		check(3)
	}
	// Roll back a complete publish after the summary has been rebuilt.
	abort := errors.New("abort publish")
	f.store.beforeCatalogPublishCommit = func(*sql.Tx) error { return abort }
	_, err := f.store.ReplaceCatalog(ctx, f.provider, 4, f.categories, func(writer *CatalogTx) error {
		for _, m := range f.catalog {
			if err := writer.UpsertMedia(ctx, m); err != nil {
				return err
			}
		}
		return nil
	})
	if !errors.Is(err, abort) {
		t.Fatalf("publish error=%v", err)
	}
	check(3)
}

func TestKidsGenreCountsAndDiscoverExcludeLockedTitles(t *testing.T) {
	f := newMediaGenreFixture(t)
	next := slices.Clone(f.catalog)
	next[3].Locked = true // Only title in Horror.
	f.publish(t, 2, next)
	f.refresh(t, true)
	setAccountVerifierForTest(t, f.service, catalogVerifierMap{"a": {Subject: "a"}, "b": {Subject: "b"}})
	kids, err := f.store.CreateViewerProfile(t.Context(), "a", "Kids", true)
	if err != nil {
		t.Fatal(err)
	}
	handler := f.service.Routes()
	for _, route := range []struct{ path, marker string }{
		{"/v1/genres?type=MOVIE", `"id":"horror"`},
		{"/v1/media?type=MOVIE&genre=horror&sort=rating", next[3].ID},
		{"/v1/media?type=MOVIE&sort=newest&limit=24", next[3].ID},
		{"/v1/media?type=MOVIE&sort=rating&limit=24", next[3].ID},
	} {
		for _, tc := range []struct {
			profile, query string
			visible        bool
		}{
			{"", "&include_locked=true", true}, {kids.ID, "&include_locked=true", false},
			{kids.ID, "", false}, {"", "&include_locked=false", false}, {"", "", true},
		} {
			res := viewerRequest(handler, "GET", route.path+tc.query, "", "a", tc.profile)
			if res.Code != 200 || strings.Contains(res.Body.String(), route.marker) != tc.visible {
				t.Fatalf("%s%s profile=%q status=%d body=%s", route.path, tc.query, tc.profile, res.Code, res.Body)
			}
		}
		if res := viewerRequest(handler, "GET", route.path, "", "b", kids.ID); res.Code != 404 {
			t.Errorf("foreign kid profile on %s: %d", route.path, res.Code)
		}
	}
}

func TestGenreRefreshCheckpointAndConcurrentChange(t *testing.T) {
	f := newMediaGenreFixture(t)
	ctx := t.Context()
	refresh := func(s *Service, reason string) {
		t.Helper()
		if err := s.RefreshMediaGenres(ctx, reason, true, reason == "startup"); err != nil {
			t.Fatal(err)
		}
	}
	refresh(f.service, "startup")
	// A different store/service after restart can use the persistent checkpoint.
	restarted := NewService(Config{}, f.store)
	defer restarted.Close()
	// Temporarily remove the comparison input to detect an accidental full read.
	if _, err := f.store.db.Exec("ALTER TABLE media_genre_state RENAME TO saved_genre_state"); err != nil {
		t.Fatal(err)
	}
	refresh(restarted, "startup")
	refresh(restarted, "schedule")
	if _, err := f.store.db.Exec("ALTER TABLE saved_genre_state RENAME TO media_genre_state"); err != nil {
		t.Fatal(err)
	}

	id := "1:movie:m2"
	if _, err := f.store.db.Exec("DELETE FROM catalog_offerings WHERE media_id=?", id); err != nil {
		t.Fatal(err)
	}
	pending, err := f.store.pendingGenreChanges(ctx)
	if err != nil || len(pending) != 1 {
		t.Fatalf("pending after unlink: %v %v", pending, err)
	}
	if _, err := f.store.db.Exec(`INSERT INTO catalog_offerings(offer_id,work_id,provider_id,media_id,match_method,match_confidence,match_algorithm_version,created_at,updated_at)
		VALUES('replacement','w-heat',1,?,'test',1,'test',1,1)`, id); err != nil {
		t.Fatal(err)
	}
	if err := f.store.acknowledgeGenreChanges(ctx, pending); err != nil {
		t.Fatal(err)
	}
	remaining, err := f.store.pendingGenreChanges(ctx)
	if err != nil || len(remaining) != 1 || remaining[0].stamp == pending[0].stamp {
		t.Fatalf("newer change was lost: %+v, %v", remaining, err)
	}
	refresh(restarted, "schedule")
	if remaining, err = f.store.pendingGenreChanges(ctx); err != nil || len(remaining) != 0 {
		t.Fatalf("queue did not drain: %v %v", remaining, err)
	}

	if _, err := f.store.UpsertMetadataFacts(ctx, []MetadataFact{{WorkID: "w-heat", Field: MetadataGenres, ValueJSON: json.RawMessage(`["Drama"]`), Source: tmdbMetadataSourceName, SourceRecordID: "949", SourceVersion: tmdbMetadataAlgorithmVersion, Confidence: 1, ObservedAt: time.Now().UTC()}}); err != nil {
		t.Fatal(err)
	}
	f.store.takeMediaGenreChanges() // simulate process exit after the writer committed
	refresh(restarted, "startup")
	if got := f.media(t, id).Genres; !slices.Equal(got, []string{"drama"}) {
		t.Fatalf("missed offline fact: %v", got)
	}
	if _, err := f.store.db.Exec("DELETE FROM metadata_facts WHERE work_id='w-heat' AND field='genres'"); err != nil {
		t.Fatal(err)
	}
	refresh(restarted, "schedule")
	if got := f.media(t, id).Genres; len(got) != 0 {
		t.Fatalf("deleted fact still visible: %v", got)
	}
	next := slices.Clone(f.catalog)
	next[3].Genre = "music"
	f.publish(t, 2, next)
	refresh(restarted, "schedule") // missed publish notification
	if got := f.media(t, next[3].ID).Genres; !slices.Contains(got, "music") {
		t.Fatalf("missed new generation: %v", got)
	}
}

func TestVODGenrePagesPreserveTiesVisibilityAndLegacyIDs(t *testing.T) {
	f := newMediaGenreFixture(t)
	items := slices.Clone(f.catalog)
	template := items[3]
	var want []string
	for _, id := range []string{"1:movie:new-a", "1:movie:new-b", "legacy-id"} {
		item := template
		item.ID, item.RemoteID = id, id
		item.Name = template.Name
		items = append(items, item)
		want = append(want, id)
	}
	items[3].Locked = true
	f.publish(t, 2, items)
	f.refresh(t, true)
	for _, sortMode := range []MediaSort{MediaSortNameAsc, MediaSortNewest, MediaSortRating} {
		opts := ListMediaOptions{Type: ContentMovie, Genre: "horror", Sort: sortMode, Limit: 1}
		for i, id := range want {
			opts.Offset = i
			if got := f.list(t, opts); !slices.Equal(got, []string{id}) {
				t.Fatalf("%s page %d = %v, want %s", sortMode, i, got, id)
			}
		}
		opts.Offset = len(want)
		if got := f.list(t, opts); len(got) != 0 {
			t.Fatalf("%s after last page = %v", sortMode, got)
		}
	}
	// After removing the legacy copy all matches use the bounded index range.
	f.publish(t, 3, items[:len(items)-1])
	f.refresh(t, true)
	opts := ListMediaOptions{Type: ContentMovie, Genre: "horror", Sort: MediaSortRating, Limit: 1, Offset: 1}
	if got := f.list(t, opts); !slices.Equal(got, want[1:2]) {
		t.Fatalf("bounded second page = %v, want %v", got, want[1:2])
	}
}
