package webapp

import (
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestEpisodeUsesBoundedCatalogRoute(t *testing.T) {
	const (
		seriesID  = "1:series:space"
		episodeID = "1:episode:arrival"
	)
	var directCalls, collectionCalls int
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer read-token" {
			t.Errorf("Authorization = %q", r.Header.Get("Authorization"))
		}
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media/" + seriesID + "/episodes/" + episodeID:
			directCalls++
			_ = json.NewEncoder(w).Encode(Episode{
				ID: episodeID, SeriesID: seriesID, ProviderID: 7, Name: "Arrival",
				Segments: []MediaSegment{{Type: "INTRO", StartMS: 1_000, EndMS: 2_000}},
			})
		case "/v1/media/" + seriesID + "/episodes":
			collectionCalls++
			http.Error(w, "collection must not be fetched", http.StatusInternalServerError)
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	client := NewAPIClient(Config{
		CatalogURL: upstream.URL, AccountURL: upstream.URL,
		CatalogPreview: true, CatalogReadToken: "read-token", UpstreamTimeout: time.Second,
	})
	t.Cleanup(client.http.CloseIdleConnections)

	episode, err := client.Episode(t.Context(), seriesID, episodeID)
	if err != nil {
		t.Fatal(err)
	}
	if episode.ID != episodeID || episode.SeriesID != seriesID || len(episode.Segments) != 1 {
		t.Fatalf("episode = %#v", episode)
	}
	if directCalls != 1 || collectionCalls != 0 {
		t.Fatalf("calls: direct=%d collection=%d", directCalls, collectionCalls)
	}
}

func TestEpisodeFallsBackOnlyForLegacyMissingRoute(t *testing.T) {
	const (
		seriesID  = "1:series:space"
		episodeID = "1:episode:signal"
	)
	var directCalls, collectionCalls int
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media/" + seriesID + "/episodes/" + episodeID:
			directCalls++
			w.WriteHeader(http.StatusNotFound)
			_ = json.NewEncoder(w).Encode(map[string]string{"error": "media not found", "code": "not_found"})
		case "/v1/media/" + seriesID + "/episodes":
			collectionCalls++
			_ = json.NewEncoder(w).Encode(EpisodePage{Items: []Episode{
				{ID: episodeID, SeriesID: "different-series", Name: "Wrong parent"},
				{ID: episodeID, SeriesID: seriesID, ProviderID: 7, Name: "Signal"},
			}})
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)
	client := NewAPIClient(Config{
		CatalogURL: upstream.URL, AccountURL: upstream.URL,
		CatalogPreview: true, CatalogReadToken: "read-token", UpstreamTimeout: time.Second,
	})
	t.Cleanup(client.http.CloseIdleConnections)

	episode, err := client.Episode(t.Context(), seriesID, episodeID)
	if err != nil {
		t.Fatal(err)
	}
	if episode.Name != "Signal" || episode.SeriesID != seriesID {
		t.Fatalf("legacy episode = %#v", episode)
	}
	if directCalls != 1 || collectionCalls != 1 {
		t.Fatalf("calls: direct=%d collection=%d", directCalls, collectionCalls)
	}
}

func TestEpisodeDoesNotFallbackForDirectRouteFailures(t *testing.T) {
	for _, test := range []struct {
		name   string
		status int
		code   string
	}{
		{name: "explicit miss", status: http.StatusNotFound, code: "episode_not_found"},
		{name: "series miss", status: http.StatusNotFound, code: "series_not_found"},
		{name: "temporary failure", status: http.StatusServiceUnavailable, code: "temporarily_unavailable"},
	} {
		t.Run(test.name, func(t *testing.T) {
			var collectionCalls int
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "application/json")
				if r.URL.Path == "/v1/media/series/episodes" {
					collectionCalls++
				}
				w.WriteHeader(test.status)
				_ = json.NewEncoder(w).Encode(map[string]string{"error": "failed", "code": test.code})
			}))
			t.Cleanup(upstream.Close)
			client := NewAPIClient(Config{
				CatalogURL: upstream.URL, AccountURL: upstream.URL,
				CatalogPreview: true, CatalogReadToken: "read-token", UpstreamTimeout: time.Second,
			})
			t.Cleanup(client.http.CloseIdleConnections)

			_, err := client.Episode(t.Context(), "series", "episode")
			var apiError *APIError
			if !errors.As(err, &apiError) || apiError.Status != test.status || apiError.Code != test.code {
				t.Fatalf("error = %#v", err)
			}
			if collectionCalls != 0 {
				t.Fatalf("collection calls = %d", collectionCalls)
			}
		})
	}
}

func TestEpisodeRejectsMismatchedDirectIdentity(t *testing.T) {
	var collectionCalls int
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/v1/media/series/episodes" {
			collectionCalls++
		}
		_ = json.NewEncoder(w).Encode(Episode{ID: "other", SeriesID: "series"})
	}))
	t.Cleanup(upstream.Close)
	client := NewAPIClient(Config{
		CatalogURL: upstream.URL, AccountURL: upstream.URL,
		CatalogPreview: true, CatalogReadToken: "read-token", UpstreamTimeout: time.Second,
	})
	t.Cleanup(client.http.CloseIdleConnections)

	if _, err := client.Episode(t.Context(), "series", "episode"); err == nil {
		t.Fatal("mismatched direct response unexpectedly succeeded")
	}
	if collectionCalls != 0 {
		t.Fatalf("collection calls = %d", collectionCalls)
	}
}
