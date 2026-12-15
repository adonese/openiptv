package webapp

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestGuideNeverFetchesProgramsForUnavailableChannel(t *testing.T) {
	var hiddenPrograms, visiblePrograms atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.URL.Path == "/v1/media":
			_ = json.NewEncoder(w).Encode(MediaPage{Items: []Media{
				{ID: "1:live:hidden", Type: ContentLive, Name: "Restricted schedule", Active: true, Hidden: true},
				{ID: "1:live:visible", Type: ContentLive, Name: "Visible channel", Active: true},
			}})
		case strings.Contains(r.URL.Path, "1:live:hidden/programs"):
			hiddenPrograms.Add(1)
			_ = json.NewEncoder(w).Encode(ProgramPage{})
		case strings.Contains(r.URL.Path, "1:live:visible/programs"):
			visiblePrograms.Add(1)
			_ = json.NewEncoder(w).Encode(ProgramPage{Items: []Program{{ID: "program", MediaID: "1:live:visible", Title: "Visible show", StartAt: timePointer(time.Now())}}})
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

	request := httptest.NewRequest(http.MethodGet, "http://127.0.0.1:8092/guide?channel=1:live:hidden", nil)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusNotFound || hiddenPrograms.Load() != 0 || strings.Contains(response.Body.String(), "Restricted schedule") {
		t.Fatalf("hidden channel response = %d, program calls=%d, body=%s", response.Code, hiddenPrograms.Load(), response.Body.String())
	}

	request = httptest.NewRequest(http.MethodGet, "http://127.0.0.1:8092/guide", nil)
	response = httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusOK || visiblePrograms.Load() != 1 || !strings.Contains(response.Body.String(), "Visible show") {
		t.Fatalf("default channel response = %d, program calls=%d, body=%s", response.Code, visiblePrograms.Load(), response.Body.String())
	}
}

func TestGuideFailsClosedWhenAccountVisibilityIsUnavailable(t *testing.T) {
	var programRequests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.URL.Path == "/v1/media":
			_ = json.NewEncoder(w).Encode(MediaPage{Items: []Media{{ID: "1:live:possibly-hidden", Type: ContentLive, Name: "Private schedule", Active: true}}})
		case r.URL.Path == "/v1/me/hidden-channels":
			http.Error(w, `{"code":"visibility_unavailable"}`, http.StatusServiceUnavailable)
		case strings.Contains(r.URL.Path, "/programs"):
			programRequests.Add(1)
			_ = json.NewEncoder(w).Encode(ProgramPage{})
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	server, session := newHiddenAccountTestServer(t, upstream.URL)

	response := hiddenPageRequest(server, &session, "/guide", false)
	if response.Code != http.StatusServiceUnavailable || programRequests.Load() != 0 || strings.Contains(response.Body.String(), "Private schedule") {
		t.Fatalf("visibility failure response = %d, program calls=%d, body=%s", response.Code, programRequests.Load(), response.Body.String())
	}
}

func TestGuideFailsClosedWhenCatalogVisibilityIsUnavailable(t *testing.T) {
	var programRequests atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.URL.Path == "/v1/media":
			http.Error(w, `{"code":"catalog_unavailable"}`, http.StatusServiceUnavailable)
		case strings.Contains(r.URL.Path, "/programs"):
			programRequests.Add(1)
			_ = json.NewEncoder(w).Encode(ProgramPage{Items: []Program{{Title: "Restricted schedule"}}})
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

	request := httptest.NewRequest(http.MethodGet, "http://127.0.0.1:8092/guide?channel=1:live:possibly-locked", nil)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusServiceUnavailable || programRequests.Load() != 0 || strings.Contains(response.Body.String(), "Restricted schedule") {
		t.Fatalf("catalog failure response=%d program calls=%d body=%s", response.Code, programRequests.Load(), response.Body.String())
	}
}

func timePointer(value time.Time) *time.Time { return &value }
