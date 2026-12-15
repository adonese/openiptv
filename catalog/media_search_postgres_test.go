package main

import (
	"fmt"
	"strings"
	"testing"
)

// Search acceptance tests run against the actual PostgreSQL tokenizer/index,
// not the legacy SQLite fixture scorer. Invoked by TestPostgresStoreIntegration.
func assertPostgresMediaSearch(t *testing.T, store *Store) {
	t.Helper()
	fixtures := []struct{ id, name, typ, genre, cast, plot string }{
		{"spider", "Spider-Man", ContentMovie, "", "", ""},
		{"wall", "WALL·E", ContentMovie, "", "", ""},
		{"bbc", "BBC News", ContentLive, "", "", ""},
		{"amelie", "Amélie", ContentMovie, "", "", ""},
		{"angel", "Angel’s Egg", ContentMovie, "", "", ""},
		{"bond", "Live and Let Die", ContentMovie, "", "", ""},
		{"it", "EN - It (2017)", ContentMovie, "", "", ""},
		{"italian", "IT - Incastrati (IT)", ContentSeries, "", "", ""},
		{"us", "AR-SUBS - Us (2019) (US)", ContentMovie, "", "", ""},
		{"spider-other", "Spider-Man: Another Story", ContentMovie, "", "", ""},
		{"v", "V", ContentSeries, "", "", ""},
		{"planet", "Planet Earth", ContentSeries, "Documentary", "David Attenborough", ""},
		{"dune", "Dune", ContentMovie, "", "", ""},
		{"nature", "Nature UHD", ContentMovie, "", "", ""},
		{"classic", "Classic FHD", ContentMovie, "", "", ""},
		{"lost", "Lost", ContentSeries, "", "", ""},
		{"lost-subs", "AR-SUBS - Lost (2004) (US)", ContentSeries, "", "", ""},
		{"lost-space", "Lost in Space", ContentSeries, "", "", ""},
		{"metadata", "A completely different story", ContentSeries, "", "", "A lost traveler returns home"},
		{"unicode", "千と千尋の神隠し", ContentMovie, "", "", ""},
	}
	var generation int64
	if err := store.db.QueryRow(`SELECT generation FROM providers WHERE id=?`, defaultProviderID).Scan(&generation); err != nil {
		t.Fatal(err)
	}
	for _, fixture := range fixtures {
		_, err := store.db.Exec(`INSERT INTO media
			(id,provider_id,remote_id,type,name,genre,cast_names,plot,generation,created_at,updated_at,last_seen_at)
			VALUES(?,1,?,?,?,?,?,?,?,0,0,0)`, "search:"+fixture.id, fixture.id, fixture.typ,
			fixture.name, fixture.genre, fixture.cast, fixture.plot, generation)
		if err != nil {
			t.Fatal(err)
		}
	}
	defer store.db.Exec(`DELETE FROM media WHERE id LIKE 'search:%'`)
	if _, err := store.db.Exec(`UPDATE media SET channel_number=101 WHERE id='search:bbc'; UPDATE media SET year=2021 WHERE id='search:dune'`); err != nil {
		t.Fatal(err)
	}
	viewer := searchTestScope(t, store, "search-prefix")
	for _, tc := range []struct{ query, kind, completion string }{
		{"sp", ContentMovie, "Spider-Man"}, {"spidr ma", ContentMovie, "Spider-Man"},
		{"spi der", ContentMovie, "Spider-Man"}, {"planer ea", ContentSeries, "Planet Earth"},
		{"bb", ContentLive, "BBC News"}, {"ch101", ContentLive, "BBC News"},
		{"ameli", ContentMovie, "Amélie"}, {"los", ContentSeries, "Lost"},
	} {
		hints, err := store.AccountSearchSuggestions(t.Context(), viewer, tc.query, tc.kind, 8)
		if err != nil || len(hints.Suggestions) == 0 || hints.Suggestions[0].Query != tc.completion {
			t.Errorf("completions for %q: %+v, %v", tc.query, hints.Suggestions, err)
		}
	}
	if hints, err := store.AccountSearchSuggestions(t.Context(), viewer, "Lost", ContentSeries, 8); err != nil || len(hints.Suggestions) != 2 {
		t.Errorf("expected two unique titles, without plot-only matches: %+v, %v", hints.Suggestions, err)
	}
	for _, tc := range []struct{ query, first string }{
		{"spider man", "spider"}, {"spider:---man", "spider"}, {"  spider   man  ", "spider"},
		{"spiderman", "spider"}, {"spid", "spider"}, {"spidr man", "spider"},
		{"wall e", "wall"}, {"walle", "wall"}, {"bbcnews", "bbc"},
		{"amelie", "amelie"}, {"Angels Egg", "angel"},
		{"Live and Let Die", "bond"}, {"It", "it"}, {"Us", "us"}, {"V", "v"},
		{"planet documentary david", "planet"}, {"movies dune 2021", "dune"},
		{"movie four k nature", "nature"}, {"movie 1080p classic", "classic"},
		{"show me live stream bbc news now", "bbc"}, {"watch tv bbc news", "bbc"},
		{"channel101", "bbc"}, {"101", "bbc"}, {"千と千尋", "unicode"},
	} {
		t.Run("ParadeDB/"+tc.query, func(t *testing.T) {
			items, _, _, err := store.ListMedia(t.Context(), ListMediaOptions{Query: tc.query, Limit: 50})
			if err != nil {
				t.Fatal(err)
			}
			if len(items) == 0 || items[0].ID != "search:"+tc.first {
				t.Fatalf("query %q: wanted %s first, got %v", tc.query, tc.first, searchResultNames(items))
			}
		})
	}
	for _, query := range []string{": - \t", `"'; DROP TABLE media; --`, "nonesuchzxq"} {
		items, _, _, err := store.ListMedia(t.Context(), ListMediaOptions{Query: query, Limit: 50})
		if err != nil || len(items) != 0 {
			t.Fatalf("query %q: %v, %v", query, searchResultNames(items), err)
		}
	}
	for _, sort := range []MediaSort{MediaSortProviderOrder, MediaSortNameAsc, MediaSortNameDesc, MediaSortNewest, MediaSortRating} {
		items, _, _, err := store.ListMedia(t.Context(), ListMediaOptions{Query: "Lost", Sort: sort, Limit: 50})
		if err != nil {
			t.Fatal(err)
		}
		if len(items) != 4 || items[0].ID != "search:lost" || items[1].ID != "search:lost-subs" || items[3].ID != "search:metadata" {
			t.Fatalf("title relevance with sort %s: %v", sort, searchResultNames(items))
		}
	}
	items, _, _, err := store.ListMedia(t.Context(), ListMediaOptions{Type: ContentLive, Query: "Live and Let Die", Limit: 50})
	if err != nil || len(items) != 0 {
		t.Fatalf("explicit type filter: %v, %v", searchResultNames(items), err)
	}
	options := ListMediaOptions{Query: "Lost", Limit: 2}
	first, next, _, err := store.ListMedia(t.Context(), options)
	if err != nil || len(first) != 2 || next == "" {
		t.Fatalf("search first page: %v, %q, %v", searchResultNames(first), next, err)
	}
	cursor, err := parseMediaCursor(next)
	if err != nil {
		t.Fatal(err)
	}
	options.Offset, options.CursorGeneration, options.CursorOrdering, options.CursorVersion = cursor.offset, cursor.generation, cursor.orderingBinding, cursor.version
	second, next, _, err := store.ListMedia(t.Context(), options)
	if err != nil || len(second) != 2 || next != "" || first[0].ID == second[0].ID {
		t.Fatalf("search second page: %v, %q, %v", searchResultNames(second), next, err)
	}
	snapshot, err := store.ReadCatalogSnapshot(t.Context(), CatalogSnapshotOptions{Media: ListMediaOptions{Query: "spiderman", Limit: 10}})
	if err != nil || len(snapshot.Media) == 0 || snapshot.Media[0].ID != "search:spider" {
		t.Fatalf("search snapshot: %v, %v", searchResultNames(snapshot.Media), err)
	}
	if _, err := store.db.Exec(`UPDATE media SET locked=1 WHERE id='search:spider'`); err != nil {
		t.Fatal(err)
	}
	items, _, _, err = store.ListMedia(t.Context(), ListMediaOptions{Query: "spiderman", Limit: 50})
	if err != nil || strings.Contains(searchResultNames(items), "search:spider=") {
		t.Fatalf("locked search: %v, %v", searchResultNames(items), err)
	}
	if _, err := store.db.Exec(`UPDATE media SET locked=0, name='Spider-Woman' WHERE id='search:spider'`); err != nil {
		t.Fatal(err)
	}
	items, _, _, err = store.ListMedia(t.Context(), ListMediaOptions{Query: "spiderwoman", Limit: 50})
	if err != nil || len(items) != 1 || items[0].ID != "search:spider" {
		t.Fatalf("updated index: %v, %v", searchResultNames(items), err)
	}
}

func searchResultNames(items []Media) string {
	values := make([]string, 0, len(items))
	for _, item := range items {
		values = append(values, fmt.Sprintf("%s=%q", item.ID, item.Name))
	}
	return strings.Join(values, ", ")
}
