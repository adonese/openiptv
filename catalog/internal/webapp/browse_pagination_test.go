package webapp

import (
	"encoding/json"
	"html"
	"net/http"
	"net/http/httptest"
	"net/url"
	"regexp"
	"strings"
	"testing"
)

func TestBrowsePaginationPreservesEncodedFilters(t *testing.T) {
	const cursor = "page+two/=?&"
	var mediaQueries []url.Values
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media":
			mediaQueries = append(mediaQueries, r.URL.Query())
			_ = json.NewEncoder(w).Encode(MediaPage{NextCursor: cursor, CatalogGeneration: 42})
		case "/v1/categories":
			_ = json.NewEncoder(w).Encode(CategoryPage{CatalogGeneration: 42})
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)

	config, err := NewCatalogPreviewConfig("127.0.0.1:8092", "http://127.0.0.1:8092", upstream.URL, "read-token")
	if err != nil {
		t.Fatal(err)
	}
	server, err := New(config, NewMemorySessionStore())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(server.Close)

	filters := url.Values{
		"q":           {"Film & Fun"},
		"category_id": {"action & adventure"},
		"sort":        {"rating"},
		"type":        {"MOVIE"},
	}
	request := func(path string) string {
		t.Helper()
		response := httptest.NewRecorder()
		server.Handler().ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://127.0.0.1:8092"+path, nil))
		if response.Code != http.StatusOK {
			t.Fatalf("GET %s: status %d: %s", path, response.Code, response.Body.String())
		}
		return response.Body.String()
	}
	link := func(body, label string) string {
		t.Helper()
		pattern := regexp.MustCompile(`<a class="button" href="([^"]+)">` + regexp.QuoteMeta(label) + `</a>`)
		match := pattern.FindStringSubmatch(body)
		if len(match) != 2 {
			t.Fatalf("missing %q pagination link", label)
		}
		return html.UnescapeString(match[1])
	}

	first := request("/search?" + filters.Encode())
	if strings.Contains(first, ">Load more</a>") || strings.Contains(first, ">First page</a>") {
		t.Fatal("first page has misleading or premature pagination controls")
	}
	nextURL := link(first, "Next page")
	next, err := url.Parse(nextURL)
	if err != nil {
		t.Fatal(err)
	}
	for key, want := range map[string]string{
		"q": "Film & Fun", "category_id": "action & adventure", "sort": "rating", "type": "MOVIE", "cursor": cursor,
	} {
		if got := next.Query().Get(key); got != want {
			t.Errorf("next page %s = %q, want %q", key, got, want)
		}
	}
	second := request(nextURL)
	firstURL := link(second, "First page")
	back, err := url.Parse(firstURL)
	if err != nil {
		t.Fatal(err)
	}
	if back.Query().Has("cursor") {
		t.Fatalf("first page link retained cursor: %s", firstURL)
	}
	for key, want := range map[string]string{
		"q": "Film & Fun", "category_id": "action & adventure", "sort": "rating", "type": "MOVIE",
	} {
		if got := back.Query().Get(key); got != want {
			t.Errorf("first page %s = %q, want %q", key, got, want)
		}
	}
	if len(mediaQueries) != 2 || mediaQueries[1].Get("cursor") != cursor || mediaQueries[1].Get("q") != "Film & Fun" {
		t.Fatalf("upstream media queries did not retain filters and cursor: %+v", mediaQueries)
	}
}
