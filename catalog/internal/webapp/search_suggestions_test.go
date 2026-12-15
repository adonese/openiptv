package webapp

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
	"unicode/utf8"
)

func TestQuickSearchProjectsOnlyDistinctTitlesForTheViewer(t *testing.T) {
	var reads atomic.Int32
	const path = "/actions/search-suggestions?q="
	query := "cité & نور"
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		reads.Add(1)
		if r.URL.Path != "/v1/me/search/suggestions" || r.Method != http.MethodGet ||
			r.Header.Get("Authorization") != "Bearer account-access-secret" ||
			r.Header.Get("X-OpenIPTV-Profile-ID") != "viewer-one" || r.Header.Get("X-OpenIPTV-Provider-ID") != "catalog-one" {
			t.Error("unexpected or unscoped catalog request")
		}
		params := r.URL.Query()
		if len(params) != 2 || params.Get("q") != query || params.Get("limit") != "6" {
			t.Error("unexpected search parameters")
		}
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprint(w, `{"recent_searches":[{"query":"private history"}],"suggestions":[
			{"query":"CITE نور"},{"query":"Cité & نور One","poster_url":"https://private.invalid","title":"raw name","media_id":"private"},
			{"query":"CITE نور ONE"},{"query":"المدينة"},{"query":"City 2"},{"query":"City 3"},{"query":"City 4"},{"query":"City 5"}]}`)
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)
	session.CatalogProviderID, session.ViewerProfileID = "catalog-one", "viewer-one"
	if err := server.sessions.Update(t.Context(), session); err != nil {
		t.Fatal(err)
	}
	if got := hiddenPageRequest(server, nil, path+"city", false); got.Code != http.StatusUnauthorized {
		t.Fatalf("anonymous search status %d", got.Code)
	}
	for _, value := range []string{"", "a", "نـَ", " ! "} {
		got := hiddenPageRequest(server, &session, path+url.QueryEscape(value), false)
		if got.Code != 200 || strings.TrimSpace(got.Body.String()) != "[]" {
			t.Fatalf("short query response %d %s", got.Code, got.Body)
		}
	}
	got := hiddenPageRequest(server, &session, path+url.QueryEscape(query)+"&profile_id=other&limit=200", false)
	if got.Code != 200 || reads.Load() != 1 || !strings.Contains(got.Header().Get("Cache-Control"), "no-store") ||
		strings.TrimSpace(got.Body.String()) != `["Cité \u0026 نور One","المدينة","City 2","City 3","City 4"]` {
		t.Fatalf("header suggestions %d after %d requests: %s", got.Code, reads.Load(), got.Body)
	}
}

func TestSearchTextLimitsCharacters(t *testing.T) {
	value := "x" + strings.Repeat("مساء", 48)
	got := cleanSearchText(value)
	if !utf8.ValidString(got) || got != string([]rune(value)[:160]) {
		t.Fatal("search truncated a UTF-8 character")
	}
	if got := cleanSearchText(" \tمدينة\r\n \x00الليل "); got != "مدينة الليل" {
		t.Fatalf("control characters in query %q", got)
	}
}
