package webapp

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestSeriesDetailsExposeEpisodeCollectionFailure(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media/series":
			_ = json.NewEncoder(w).Encode(Media{ID: "series", Type: ContentSeries, Name: "Still visible", Active: true})
		case "/v1/media/series/episodes":
			http.Error(w, `{"code":"temporarily_unavailable"}`, http.StatusServiceUnavailable)
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server := newDemoTestServer(t)
	server.config.Demo = false
	server.config.CatalogPreview = true
	server.api.catalogBase = upstream.URL
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://web.test/media/series", nil))

	if response.Code != http.StatusServiceUnavailable {
		t.Fatalf("status = %d, want 503; body=%s", response.Code, response.Body.String())
	}
	for _, want := range []string{"Still visible", "Episodes could not be loaded", `role="alert"`} {
		if !strings.Contains(response.Body.String(), want) {
			t.Errorf("response omitted %q: %s", want, response.Body.String())
		}
	}
}
