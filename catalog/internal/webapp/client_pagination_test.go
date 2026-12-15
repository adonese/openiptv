package webapp

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestExactAccountStateReadsAreBoundedAndTreatMissingAsEmpty(t *testing.T) {
	var requests []string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests = append(requests, r.URL.Path)
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/me/progress/movie:one":
			_ = json.NewEncoder(w).Encode(PlaybackState{MediaID: "movie:one", PositionMS: 42_000})
		case "/v1/me/hidden-channels/live:one":
			_ = json.NewEncoder(w).Encode(HiddenChannel{MediaID: "live:one", Hidden: true})
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	client := NewAPIClient(Config{
		CatalogURL: upstream.URL, AccountURL: upstream.URL,
		CatalogReadToken: "read-token", UpstreamTimeout: time.Second,
	})

	progress, found, err := client.ProgressForMedia(t.Context(), "access-token", "movie:one")
	if err != nil || !found || progress.PositionMS != 42_000 {
		t.Fatalf("exact progress = %+v, %t, %v", progress, found, err)
	}
	if _, found, err = client.ProgressForMedia(t.Context(), "access-token", "movie:missing"); err != nil || found {
		t.Fatalf("missing progress found=%t err=%v", found, err)
	}
	hidden, found, err := client.HiddenChannel(t.Context(), "access-token", "live:one")
	if err != nil || !found || !hidden.Hidden {
		t.Fatalf("exact hidden state = %+v, %t, %v", hidden, found, err)
	}
	if _, found, err = client.HiddenChannel(t.Context(), "access-token", "live:missing"); err != nil || found {
		t.Fatalf("missing hidden state found=%t err=%v", found, err)
	}
	for _, path := range requests {
		if path == "/v1/me/progress" || path == "/v1/me/hidden-channels" {
			t.Fatalf("exact state read fell back to unbounded collection %q", path)
		}
	}
}

func TestAccountProjectionPaginationRejectsARepeatedCursor(t *testing.T) {
	for _, test := range []struct {
		name string
		path string
		load func(*APIClient) error
	}{
		{
			name: "hidden channels", path: "/v1/me/hidden-channels",
			load: func(client *APIClient) error {
				_, err := client.HiddenChannels(t.Context(), "access-token")
				return err
			},
		},
		{
			name: "progress", path: "/v1/me/progress",
			load: func(client *APIClient) error {
				_, err := client.Progress(t.Context(), "access-token")
				return err
			},
		},
	} {
		t.Run(test.name, func(t *testing.T) {
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path != test.path {
					http.NotFound(w, r)
					return
				}
				if r.URL.Query().Get("cursor") == "" {
					_ = json.NewEncoder(w).Encode(map[string]any{"items": []any{}, "next_cursor": "stalled"})
					return
				}
				_ = json.NewEncoder(w).Encode(map[string]any{"items": []any{}, "next_cursor": "stalled"})
			}))
			t.Cleanup(upstream.Close)
			client := NewAPIClient(Config{
				CatalogURL: upstream.URL, AccountURL: upstream.URL,
				CatalogReadToken: "read-token", UpstreamTimeout: time.Second,
			})
			if err := test.load(client); err == nil || !strings.Contains(err.Error(), "cursor did not advance") {
				t.Fatalf("projection load error = %v, want repeated-cursor rejection", err)
			}
		})
	}
}
