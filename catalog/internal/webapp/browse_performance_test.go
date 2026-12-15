package webapp

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

func TestBrowseUsesOneMediaPageAndPinsCategoriesToItsGeneration(t *testing.T) {
	var mediaRequests atomic.Int32
	var categoryRequests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media":
			mediaRequests.Add(1)
			items := make([]Media, 24)
			for index := range items {
				items[index] = Media{ID: fmt.Sprintf("live-%02d", index), Type: ContentLive, Name: fmt.Sprintf("Channel %02d", index), Active: true}
			}
			items[0].Active = false
			items[1].Locked = true
			_ = json.NewEncoder(w).Encode(MediaPage{Items: items, NextCursor: "generation-bound-next", CatalogGeneration: 42})
		case "/v1/categories":
			categoryRequests.Add(1)
			generation := int64(41)
			if r.URL.Query().Get("catalog_generation") == "42" {
				generation = 42
			}
			_ = json.NewEncoder(w).Encode(CategoryPage{Items: []Category{{RemoteID: "news", Description: "News", Type: ContentLive, Active: true}}, CatalogGeneration: generation})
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
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://127.0.0.1:8092/live", nil))

	if response.Code != http.StatusOK {
		t.Fatalf("status = %d, body=%s", response.Code, response.Body.String())
	}
	if got := mediaRequests.Load(); got != 1 {
		t.Fatalf("media requests = %d, want one bounded page", got)
	}
	if got := categoryRequests.Load(); got != 2 {
		t.Fatalf("category requests = %d, want unpinned plus exact-generation refresh", got)
	}
	if got := strings.Count(response.Body.String(), `<article class="card`); got != 22 {
		t.Fatalf("rendered cards = %d, want 22 eligible rows from the first page", got)
	}
	if !strings.Contains(response.Body.String(), "generation-bound-next") || !strings.Contains(response.Body.String(), "News") {
		t.Fatal("response lost its API cursor or exact-generation category")
	}
}
