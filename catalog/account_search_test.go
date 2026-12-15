package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"testing"
	"unicode/utf8"
)

func searchTestScope(t *testing.T, store *Store, subject string) AccountScope {
	t.Helper()
	scope, err := store.EnsureAccountScope(t.Context(), subject)
	if err != nil {
		t.Fatal(err)
	}
	if err = store.SetAccountCatalogAccess(t.Context(), subject, true); err != nil {
		t.Fatal(err)
	}
	return scope
}

// Shared behavioral checks exercise both SQLite fixtures and actual PostgreSQL
// when the existing opt-in PostgreSQL integration suite is configured.
func assertAccountSearchHistory(t *testing.T, store *Store) {
	t.Helper()
	alice := searchTestScope(t, store, "search-alice")
	bob := searchTestScope(t, store, "search-bob")
	for i := 0; i < 25; i++ {
		if _, err := store.RecordAccountSearch(t.Context(), alice, fmt.Sprintf("title %02d", i), ""); err != nil {
			t.Fatal(err)
		}
	}
	entry, err := store.RecordAccountSearch(t.Context(), alice, "  TITLE   07  ", "")
	if err != nil {
		t.Fatal(err)
	}
	if entry.Query != "TITLE 07" {
		t.Fatalf("normalization: %+v", entry)
	}
	result, err := store.AccountSearchSuggestions(t.Context(), alice, "", "", 20)
	if err != nil {
		t.Fatal(err)
	}
	if len(result.RecentSearches) != 20 || result.RecentSearches[0].Query != "TITLE 07" || result.RecentSearches[1].Query != "title 24" {
		t.Fatalf("recency/retention: %+v", result.RecentSearches)
	}
	for i := 1; i < len(result.RecentSearches); i++ {
		if !result.RecentSearches[i-1].SearchedAt.After(result.RecentSearches[i].SearchedAt) {
			t.Fatal("non-monotonic order")
		}
	}
	other, err := store.AccountSearchSuggestions(t.Context(), bob, "", "", 20)
	if err != nil || len(other.RecentSearches) != 0 {
		t.Fatalf("account leak: %+v %v", other, err)
	}
	mixed := alice
	mixed.StorageProfileID = bob.StorageProfileID
	if _, err = store.AccountSearchSuggestions(t.Context(), mixed, "", "", 8); err == nil {
		t.Fatal("mixed scope read accepted")
	}
	if _, err = store.RecordAccountSearch(t.Context(), mixed, "leak", ""); err == nil {
		t.Fatal("mixed scope write accepted")
	}
	if err = store.DeleteAccountSearchHistory(t.Context(), mixed, "", "", true); err == nil {
		t.Fatal("mixed scope clear accepted")
	}
	if err = store.DeleteAccountSearchHistory(t.Context(), bob, "title 07", "", false); err != nil {
		t.Fatal(err)
	}
	filtered, err := store.AccountSearchSuggestions(t.Context(), alice, "title 07", "", 8)
	if err != nil || len(filtered.RecentSearches) != 1 {
		t.Fatalf("prefix history: %+v %v", filtered, err)
	}
	if err = store.DeleteAccountSearchHistory(t.Context(), alice, "  title 07 ", "", false); err != nil {
		t.Fatal(err)
	}
	if _, err = store.RecordAccountSearch(t.Context(), bob, "Bob private", ContentMovie); err != nil {
		t.Fatal(err)
	}
	if err = store.DeleteAccountSearchHistory(t.Context(), alice, "", "", true); err != nil {
		t.Fatal(err)
	}
	result, err = store.AccountSearchSuggestions(t.Context(), alice, "", "", 20)
	if err != nil || len(result.RecentSearches) != 0 {
		t.Fatalf("clear: %+v %v", result, err)
	}
	other, err = store.AccountSearchSuggestions(t.Context(), bob, "", "", 20)
	if err != nil || len(other.RecentSearches) != 1 {
		t.Fatalf("clear leaked: %+v %v", other, err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err = store.RecordAccountSearch(ctx, alice, "Canceled", ""); err == nil {
		t.Fatal("canceled write accepted")
	}
	result, err = store.AccountSearchSuggestions(t.Context(), alice, "", "", 20)
	if err != nil || len(result.RecentSearches) != 0 {
		t.Fatalf("canceled history retained: %+v %v", result, err)
	}
	if err = store.SetAccountCatalogAccess(t.Context(), alice.Subject, false); err != nil {
		t.Fatal(err)
	}
	if _, err = store.AccountSearchSuggestions(t.Context(), alice, "", "", 8); !errors.Is(err, ErrAccountCatalogAccess) {
		t.Fatalf("revoked read: %v", err)
	}
	if _, err = store.RecordAccountSearch(t.Context(), alice, "Denied", ""); !errors.Is(err, ErrAccountCatalogAccess) {
		t.Fatalf("revoked write: %v", err)
	}
}
func TestAccountSearchHistory(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	assertAccountSearchHistory(t, store)
}

func TestSuggestionsPreferCleanTitlesOverCastAndProviderCopies(t *testing.T) {
	store := newLostSearchFixture(t)
	scope := searchTestScope(t, store, "viewer")
	for _, query := range []string{"Los", "Lost"} {
		response, err := store.AccountSearchSuggestions(t.Context(), scope, query, ContentSeries, 8)
		if err != nil {
			t.Fatal(err)
		}
		var names []string
		for _, item := range response.Suggestions {
			names = append(names, item.Query)
		}
		if strings.Join(names, "/") != "Lost/Lost in Space/Previously Lost" {
			t.Errorf("unexpected completions for %q: %v", query, names)
		}
	}
	if _, err := store.RecordAccountSearch(t.Context(), scope, "Amélie", ContentMovie); err != nil {
		t.Fatal(err)
	}
	for _, query := range []string{"amel", "amleie"} {
		response, err := store.AccountSearchSuggestions(t.Context(), scope, query, ContentMovie, 4)
		if err != nil || len(response.RecentSearches) != 1 || response.RecentSearches[0].Query != "Amélie" {
			t.Errorf("normalized history for %q: %+v, %v", query, response, err)
		}
	}
}

func TestSuggestionsExcludeHiddenItemsAndCategories(t *testing.T) {
	store := newLostSearchFixture(t)
	scope := searchTestScope(t, store, "viewer")
	if _, err := store.db.Exec(`UPDATE media SET hidden=1 WHERE name='Lost';
			INSERT INTO categories(provider_id,type,remote_id,name,hidden,generation,updated_at)
			 SELECT 1,'SERIES','private','Private',1,generation,0 FROM providers WHERE id=1;
			UPDATE media SET category_remote_id='private' WHERE name LIKE 'AR-SUBS%'`); err != nil {
		t.Fatal(err)
	}
	for _, query := range []string{"", "Lost"} {
		results, err := store.AccountSearchSuggestions(t.Context(), scope, query, "", 16)
		if err != nil || len(results.Suggestions) < 2 {
			t.Fatalf("expected visible alternatives: %+v %v", results, err)
		}
		for _, result := range results.Suggestions {
			if result.Query == "Lost" {
				t.Fatal("a hidden copy was suggested")
			}
		}
	}
}

func TestAccountSearchSuggestionsEligibilityAndReadOnly(t *testing.T) {
	store, movie, series, _ := newFeedFixture(t)
	scope := searchTestScope(t, store, "search-viewer")
	// Reuse real fixture rows for locked content, then add stale and foreign
	// provider offers with the same title to catch accidental visibility leaks.
	if _, err := store.db.Exec(`INSERT INTO providers(id,name,type,base_url,generation,created_at,updated_at) VALUES(2,'Other','xtream','https://other.invalid',1,0,0)`); err != nil {
		t.Fatal(err)
	}
	for _, row := range []struct {
		id                   string
		provider, generation int
	}{{"search-stale", 1, 999}, {"search-foreign", 2, 1}} {
		if _, err := store.db.Exec(`INSERT INTO media(id,provider_id,remote_id,type,name,generation,created_at,updated_at,last_seen_at) VALUES(?,?,?,'MOVIE','Moon Mystery',?,0,0,0)`, row.id, row.provider, row.id, row.generation); err != nil {
			t.Fatal(err)
		}
	}
	result, err := store.AccountSearchSuggestions(t.Context(), scope, "Moon", "", 8)
	if err != nil {
		t.Fatal(err)
	}
	if len(result.Suggestions) != 1 || result.Suggestions[0].MediaID != movie.ID {
		t.Fatalf("eligibility: %+v", result)
	}
	if len(result.RecentSearches) != 0 {
		t.Fatal("read wrote history")
	}
	result, err = store.AccountSearchSuggestions(t.Context(), scope, "", "SERIES", 8)
	if err != nil || len(result.Suggestions) != 1 || result.Suggestions[0].MediaID != series.ID {
		t.Fatalf("typed empty defaults: %+v %v", result, err)
	}
	result, err = store.AccountSearchSuggestions(t.Context(), scope, "Locked", "", 8)
	if err != nil || len(result.Suggestions) != 0 {
		t.Fatalf("locked returned: %+v %v", result, err)
	}
	if _, err = store.db.Exec(`INSERT INTO account_hidden_channels(subject_id,profile_id,media_id,hidden,changed_at,event_id,updated_at) VALUES(?,?,?,1,0,'hide',0)`, scope.Subject, scope.ProfileID, movie.ID); err != nil {
		t.Fatal(err)
	}
	result, err = store.AccountSearchSuggestions(t.Context(), scope, "Moon", "", 8)
	if err != nil || len(result.Suggestions) != 0 {
		t.Fatalf("hidden returned: %+v %v", result, err)
	}
	var count int
	if err = store.db.QueryRow(`SELECT COUNT(*) FROM account_search_history`).Scan(&count); err != nil || count != 0 {
		t.Fatalf("GET recorded search: count=%d err=%v", count, err)
	}
}

func TestAccountSearchRoutes(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"a": {Subject: "search-api-a"}, "b": {Subject: "search-api-b"}})
	handler := service.Routes()
	for _, path := range []string{"/v1/me/search/suggestions", "/v1/me/search/history"} {
		method := http.MethodGet
		if strings.HasSuffix(path, "history") {
			method = http.MethodPost
		}
		response := performAccountRequest(handler, method, path, `{"query":"Moon"}`, "")
		if response.Code != http.StatusUnauthorized {
			t.Fatalf("unauthenticated %s: %d", path, response.Code)
		}
	}
	post := performAccountRequest(handler, http.MethodPost, "/v1/me/search/history", `{"query":"  Moon   Mystery  ","type":"movie"}`, "a")
	if post.Code != http.StatusOK {
		t.Fatalf("post: %d %s", post.Code, post.Body.String())
	}
	for _, token := range []string{"a", "b"} {
		response := performAccountRequest(handler, http.MethodGet, "/v1/me/search/suggestions?q=Moon&type=MOVIE", "", token)
		if response.Code != http.StatusOK {
			t.Fatalf("suggest: %d %s", response.Code, response.Body.String())
		}
		assertPrivateNoStore(t, response)
		assertNoProfileIDInAccountWire(t, response.Body.String())
		var payload SearchSuggestionsResponse
		if err := json.Unmarshal(response.Body.Bytes(), &payload); err != nil {
			t.Fatal(err)
		}
		if payload.Query != "Moon" || len(payload.Suggestions) != 1 || len(payload.RecentSearches) != map[string]int{"a": 1, "b": 0}[token] {
			t.Fatalf("response %s: %+v", token, payload)
		}
		for _, secret := range []string{"stream_url", "provider_id", "playback_headers"} {
			if strings.Contains(response.Body.String(), secret) {
				t.Fatalf("autocomplete exposes %s", secret)
			}
		}
	}
	for _, path := range []string{"/v1/me/search/suggestions?profile_id=default", "/v1/me/search/suggestions?type=EPISODE", "/v1/me/search/suggestions?q=one&q=two", "/v1/me/search/suggestions?limit=21", "/v1/me/search/suggestions?q=" + url.QueryEscape("bad\x00text")} {
		response := performAccountRequest(handler, http.MethodGet, path, "", "a")
		if response.Code != http.StatusBadRequest {
			t.Fatalf("invalid query %s: %d %s", path, response.Code, response.Body.String())
		}
	}
	for _, body := range []string{`{"query":""}`, `{"query":"---"}`, `{"query":"Moon","profile_id":"default"}`, `{"query":"Moon","type":"EPISODE"}`} {
		response := performAccountRequest(handler, http.MethodPost, "/v1/me/search/history", body, "a")
		if response.Code != http.StatusBadRequest {
			t.Fatalf("invalid write %s: %d", body, response.Code)
		}
	}
	for _, path := range []string{"/v1/me/search/history?q=", "/v1/me/search/history?type=MOVIE", "/v1/me/search/history?query=Moon"} {
		response := performAccountRequest(handler, http.MethodDelete, path, "", "a")
		if response.Code != http.StatusBadRequest {
			t.Fatalf("ambiguous clear %s: %d", path, response.Code)
		}
	}
	remove := performAccountRequest(handler, http.MethodDelete, "/v1/me/search/history?q=moon%20mystery&type=MOVIE", "", "a")
	if remove.Code != http.StatusNoContent {
		t.Fatalf("remove: %d", remove.Code)
	}
	clear := performAccountRequest(handler, http.MethodDelete, "/v1/me/search/history", "", "a")
	if clear.Code != http.StatusNoContent {
		t.Fatalf("clear: %d", clear.Code)
	}
}

func TestNormalizeAccountSearchUnicode(t *testing.T) {
	query, typ, err := normalizeAccountSearch(" \t千と千尋\n  Dune ", " movie ")
	if err != nil || query != "千と千尋 Dune" || typ != "MOVIE" {
		t.Fatalf("normalization: %q %q %v", query, typ, err)
	}
	query, _, err = normalizeAccountSearch(strings.Repeat("界", 250), "")
	if err != nil || utf8.RuneCountInString(query) != 200 {
		t.Fatalf("truncate: %d %v", utf8.RuneCountInString(query), err)
	}
	for _, input := range []string{"bad\x00query", string([]byte{0xff}), strings.Repeat("x", 8193)} {
		if _, _, err = normalizeAccountSearch(input, ""); err == nil {
			t.Fatal("invalid input accepted")
		}
	}
}

func TestAccountSearchHistoryProfileTypeAndLiteralIsolation(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	first := searchTestScope(t, store, "search-multi-profile")
	second := AccountScope{Subject: first.Subject, ProfileID: "second", StorageProfileID: accountStorageProfileID(first.Subject, "second")}
	if _, err := store.db.Exec(`INSERT INTO profiles(id,name,created_at,updated_at) VALUES(?,'Second',0,0)`, second.StorageProfileID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`INSERT INTO account_profiles(subject_id,profile_id,storage_profile_id,created_at,updated_at) VALUES(?,?,?,0,0)`, second.Subject, second.ProfileID, second.StorageProfileID); err != nil {
		t.Fatal(err)
	}
	for _, typ := range []string{"", ContentMovie, ContentSeries} {
		if _, err := store.RecordAccountSearch(t.Context(), first, "Dune", typ); err != nil {
			t.Fatal(err)
		}
	}
	injection := `Moon'; DELETE FROM account_search_history; --`
	if _, err := store.RecordAccountSearch(t.Context(), second, injection, ""); err != nil {
		t.Fatal(err)
	}
	result, err := store.AccountSearchSuggestions(t.Context(), first, "", "", 20)
	if err != nil || len(result.RecentSearches) != 3 {
		t.Fatalf("type dedupe or profile leak: %+v %v", result, err)
	}
	result, err = store.AccountSearchSuggestions(t.Context(), first, "Dune", ContentMovie, 20)
	if err != nil || len(result.RecentSearches) != 1 || result.RecentSearches[0].Type != ContentMovie {
		t.Fatalf("type filter: %+v %v", result, err)
	}
	if err = store.DeleteAccountSearchHistory(t.Context(), first, "dune", ContentMovie, false); err != nil {
		t.Fatal(err)
	}
	result, err = store.AccountSearchSuggestions(t.Context(), first, "", "", 20)
	if err != nil || len(result.RecentSearches) != 2 {
		t.Fatalf("type removal: %+v %v", result, err)
	}
	if err = store.DeleteAccountSearchHistory(t.Context(), first, "", "", true); err != nil {
		t.Fatal(err)
	}
	result, err = store.AccountSearchSuggestions(t.Context(), second, "", "", 20)
	if err != nil || len(result.RecentSearches) != 1 || result.RecentSearches[0].Query != injection {
		t.Fatalf("profile clear or literal safety: %+v %v", result, err)
	}
}

func TestAccountSearchMalformedQueriesNeverClearHistory(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"a": {Subject: "search-malformed-query"}})
	handler := service.Routes()
	seed := func() {
		t.Helper()
		for _, query := range []string{"Moon Mystery", "Space Detectives"} {
			body, _ := json.Marshal(map[string]string{"query": query})
			response := performAccountRequest(handler, http.MethodPost, "/v1/me/search/history", string(body), "a")
			if response.Code != http.StatusOK {
				t.Fatalf("seed history: %d %s", response.Code, response.Body.String())
			}
		}
	}
	assertHistoryCount := func(t *testing.T, want int) {
		t.Helper()
		response := performAccountRequest(handler, http.MethodGet, "/v1/me/search/suggestions", "", "a")
		var payload SearchSuggestionsResponse
		if response.Code != http.StatusOK {
			t.Fatalf("read history: %d %s", response.Code, response.Body.String())
		}
		if err := json.Unmarshal(response.Body.Bytes(), &payload); err != nil {
			t.Fatal(err)
		}
		if len(payload.RecentSearches) != want {
			t.Fatalf("history count=%d, want %d: %+v", len(payload.RecentSearches), want, payload.RecentSearches)
		}
		if want == 2 && (payload.RecentSearches[0].Query != "Space Detectives" || payload.RecentSearches[1].Query != "Moon Mystery") {
			t.Fatalf("history changed: %+v", payload.RecentSearches)
		}
	}
	seed()
	for _, rawQuery := range []string{"q=%ZZ", "q=Moon;Mystery", "other=%ZZ", "other=Moon;Mystery", "q=Moon%20Mystery&other=%ZZ", "q=Moon%20Mystery&other=Moon;Mystery", "q=", "q=%20", "unknown=Moon", "type=MOVIE", "&", "&&"} {
		t.Run(rawQuery, func(t *testing.T) {
			response := performAccountRequest(handler, http.MethodDelete, "/v1/me/search/history?"+rawQuery, "", "a")
			if response.Code != http.StatusBadRequest {
				t.Fatalf("malformed delete: %d %s", response.Code, response.Body.String())
			}
			assertHistoryCount(t, 2)
		})
	}
	for _, rawQuery := range []string{"q=%ZZ", "q=Moon;Mystery", "other=%ZZ", "q=Moon%20Mystery&other=Moon;Mystery"} {
		response := performAccountRequest(handler, http.MethodGet, "/v1/me/search/suggestions?"+rawQuery, "", "a")
		if response.Code != http.StatusBadRequest {
			t.Fatalf("malformed suggestions %q: %d %s", rawQuery, response.Code, response.Body.String())
		}
		assertHistoryCount(t, 2)
	}
	for _, path := range []string{"/v1/me/search/history", "/v1/me/search/history?"} {
		response := performAccountRequest(handler, http.MethodDelete, path, "", "a")
		if response.Code != http.StatusNoContent {
			t.Fatalf("valid clear: %d %s", response.Code, response.Body.String())
		}
		assertHistoryCount(t, 0)
		seed()
	}
}
