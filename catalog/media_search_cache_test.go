package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"errors"
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"
)

type countingSearchQueryer struct {
	sqlQueryer
	reads     int
	rankReads int
}

func (q *countingSearchQueryer) QueryContext(ctx context.Context, query string, args ...any) (*sql.Rows, error) {
	q.reads++
	if strings.HasPrefix(query, "SELECT m.id FROM media m") {
		q.rankReads++
	}
	return q.sqlQueryer.QueryContext(ctx, query, args...)
}

func TestAutocompleteAvoidsWideSearchOnlyForDistinctVisibleCompletions(t *testing.T) {
	store := newLostSearchFixture(t)
	generation := int64(1)
	clauses := []string{"m.provider_id=?", "m.generation=?", "m.type=?", "m.locked=0", "m.hidden=0"}
	args := []any{defaultProviderID, generation, ContentSeries}
	check := func(text string, limit, reads, count int) {
		t.Helper()
		q := &countingSearchQueryer{sqlQueryer: store.db}
		items, err := store.completeTitles(t.Context(), q, text, ContentSeries, clauses, args, limit, &generation)
		if err != nil || len(items) != count || q.reads != reads {
			t.Fatalf("%q limit %d: %d titles after %d reads, %v", text, limit, len(items), q.reads, err)
		}
	}
	// Prefix and alternate names. The fourth row is just a second copy of Lost.
	check("Los", 3, 2, 3)
	check("Los", 4, 3, 3)
	check("Lost", 3, 3, 3) // the typed word itself does not complete the input
	if _, err := store.db.Exec("UPDATE media SET hidden=1 WHERE name='Previously Lost'"); err != nil {
		t.Fatal(err)
	}
	check("Los", 3, 3, 2)
}

func TestMediaSearchCachePagesKeepTiesAndReuseRanking(t *testing.T) {
	var fixtures []Media
	var want []string
	for i := range 310 {
		id := fmt.Sprintf("news:%03d", i)
		fixtures = append(fixtures, Media{ID: id, RemoteID: id, Type: ContentLive, Name: "News"})
		want = append(want, id)
	}
	slices.Reverse(fixtures)
	store := newVersionFixture(t, fixtures)
	queryer := &countingSearchQueryer{sqlQueryer: store.db}
	opts := ListMediaOptions{Query: "News", Type: ContentLive, Limit: 50}
	order, _ := mediaSortOrder(MediaSortNameAsc)
	var got []string
	for {
		items, next, err := store.listMediaSearchPage(t.Context(), queryer, 1, opts, MediaSortNameAsc, order,
			[]string{"m.provider_id=?", "m.type=?"}, []any{defaultProviderID, opts.Type})
		if err != nil {
			t.Fatal(err)
		}
		for _, item := range items {
			got = append(got, item.ID)
		}
		if next == "" {
			break
		}
		cursor, err := parseMediaCursor(next)
		if err != nil || cursor.offset <= opts.Offset {
			t.Fatalf("cursor did not advance: %#v, %v", cursor, err)
		}
		opts.Offset, opts.Limit = cursor.offset, 250
	}
	if !slices.Equal(got, want) || queryer.rankReads != 1 {
		t.Fatalf("rank reads=%d, ids=%v; want one ranking and %v", queryer.rankReads, got, want)
	}
	// Changing the sort must get a separate ranking, even within the same query.
	opts.Offset, opts.Limit = 0, 1
	order, _ = mediaSortOrder(MediaSortNameDesc)
	items, _, err := store.listMediaSearchPage(t.Context(), queryer, 1, opts, MediaSortNameDesc, order,
		[]string{"m.provider_id=?", "m.type=?"}, []any{defaultProviderID, opts.Type})
	if err != nil || len(items) != 1 || items[0].ID != want[len(want)-1] || queryer.rankReads != 2 {
		t.Fatalf("changed sort: %v, reads=%d, err=%v", searchResultNames(items), queryer.rankReads, err)
	}
}

func TestMediaSearchCacheRechecksMutableFiltersAndSnapshotCursors(t *testing.T) {
	fixtures := []Media{
		{ID: "a", RemoteID: "a", Type: ContentLive, Name: "News", Locked: true},
		{ID: "b", RemoteID: "b", Type: ContentLive, Name: "News"},
		{ID: "c", RemoteID: "c", Type: ContentLive, Name: "News"},
		{ID: "d", RemoteID: "d", Type: ContentLive, Name: "News"},
		{ID: "movie", RemoteID: "movie", Type: ContentMovie, Name: "News"},
	}
	store := newVersionFixture(t, fixtures)
	opts := ListMediaOptions{Query: "News", Type: ContentLive, Limit: 1, Health: "unknown"}
	snapshot, err := store.ReadCatalogSnapshot(t.Context(), CatalogSnapshotOptions{Media: opts})
	if err != nil {
		t.Fatal(err)
	}
	assertOrderedMediaIDs(t, snapshot.Media, "b")
	cursor, err := parseMediaCursor(snapshot.NextCursor)
	if err != nil || cursor.offset != 2 {
		t.Fatalf("snapshot cursor=%#v, %v; want candidate offset 2", cursor, err)
	}
	if _, err := store.db.Exec(`UPDATE media SET locked=1 WHERE id='c'; UPDATE media SET hidden=1, logo_url='fresh' WHERE id='d'`); err != nil {
		t.Fatal(err)
	}
	opts.Offset, opts.CursorGeneration, opts.CursorVersion, opts.CursorOrdering = cursor.offset, cursor.generation, cursor.version, cursor.orderingBinding
	items, next, _, err := store.ListMedia(t.Context(), opts)
	if err != nil || next != "" {
		t.Fatalf("filtered next page: next=%q err=%v", next, err)
	}
	assertOrderedMediaIDs(t, items, "d")
	if !items[0].Hidden || items[0].LogoURL != "fresh" || len(store.mediaSearchCache.entries) != 1 {
		t.Fatalf("cached rank must hydrate fresh flags/details: %+v", items[0])
	}
	// Candidates becoming eligible without a publish must appear on a fresh page.
	if _, err := store.db.Exec(`UPDATE media SET locked=0 WHERE id='a'`); err != nil {
		t.Fatal(err)
	}
	if err := store.UpdateCheck(t.Context(), "b", Health{Status: "error"}); err != nil {
		t.Fatal(err)
	}
	opts.Offset, opts.Limit, opts.CursorVersion = 0, 50, 0
	items, _, _, err = store.ListMedia(t.Context(), opts)
	if err != nil {
		t.Fatal(err)
	}
	assertOrderedMediaIDs(t, items, "a", "d")
	if _, err := store.db.Exec(`UPDATE providers SET generation=2; UPDATE media SET generation=2`); err != nil {
		t.Fatal(err)
	}
	_, _, _, err = store.ListMedia(t.Context(), opts)
	var stale *StaleMediaCursorError
	if !errors.As(err, &stale) {
		t.Fatalf("old search generation accepted: %v", err)
	}
	opts.CursorGeneration = nil
	items, _, generation, err := store.ListMedia(t.Context(), opts)
	if err != nil || generation != 2 || len(store.mediaSearchCache.entries) != 2 {
		t.Fatalf("new generation did not get a new ranking: generation=%d err=%v", generation, err)
	}
	assertOrderedMediaIDs(t, items, "a", "d")
}

func TestMediaSearchCacheExpiryAndBounds(t *testing.T) {
	var cache mediaSearchCache
	now := time.Now()
	key := sha256.Sum256([]byte("first"))
	cache.put(key, []string{"a", "b"}, now)
	if ids, found := cache.get(key, now.Add(mediaSearchCacheTTL-time.Nanosecond)); !found || len(ids) != 2 {
		t.Fatal("unexpired ranking missing")
	}
	if _, found := cache.get(key, now.Add(mediaSearchCacheTTL)); found || cache.bytes != 0 {
		t.Fatal("expired ranking retained")
	}
	for i := range mediaSearchCacheMaxEntries + 1 {
		cache.put(sha256.Sum256([]byte(fmt.Sprint(i))), nil, now.Add(time.Duration(i)))
	}
	if len(cache.entries) != mediaSearchCacheMaxEntries {
		t.Fatal("cache entry bound exceeded")
	}
	if _, found := cache.get(sha256.Sum256([]byte("0")), now); found {
		t.Fatal("oldest entry was not evicted")
	}
	large := []string{strings.Repeat("x", mediaSearchCacheMaxBytes/2)}
	var byteCache mediaSearchCache
	byteCache.put(key, large, now)
	byteCache.put(sha256.Sum256([]byte("second")), large, now.Add(time.Second))
	if byteCache.bytes > mediaSearchCacheMaxBytes || len(byteCache.entries) != 1 {
		t.Fatal("cache byte bound exceeded")
	}
}
