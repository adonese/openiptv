package webapp

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestPlayableEpisodeUsesBoundedEpisodeLookup(t *testing.T) {
	const (
		seriesID  = "1:series:space"
		episodeID = "1:episode:arrival"
	)
	var seriesCalls, directCalls, collectionCalls int
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media/" + seriesID:
			seriesCalls++
			_ = json.NewEncoder(w).Encode(Media{
				ID: seriesID, ProviderID: 7, Type: ContentSeries, Name: "Space Detectives", Active: true,
			})
		case "/v1/media/" + seriesID + "/episodes/" + episodeID:
			directCalls++
			_ = json.NewEncoder(w).Encode(Episode{
				ID: episodeID, SeriesID: seriesID, ProviderID: 7, Name: "Arrival",
				StreamURL: "https://stream.invalid/arrival.m3u8",
			})
		case "/v1/media/" + seriesID + "/episodes":
			collectionCalls++
			http.Error(w, "collection must not be fetched", http.StatusInternalServerError)
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)

	server := newDemoTestServer(t)
	server.config.Demo = false
	server.api.catalogBase = upstream.URL
	series, episode, err := server.playable(context.Background(), nil, episodeID, seriesID)
	if err != nil {
		t.Fatal(err)
	}
	if series.ID != seriesID || episode == nil || episode.ID != episodeID {
		t.Fatalf("playable = series %#v, episode %#v", series, episode)
	}
	if seriesCalls != 1 || directCalls != 1 || collectionCalls != 0 {
		t.Fatalf("calls: series=%d direct=%d collection=%d", seriesCalls, directCalls, collectionCalls)
	}
}

func TestPlayableEpisodeRejectsProviderMismatch(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media/series":
			_ = json.NewEncoder(w).Encode(Media{
				ID: "series", ProviderID: 7, Type: ContentSeries, Name: "Series", Active: true,
			})
		case "/v1/media/series/episodes/episode":
			_ = json.NewEncoder(w).Encode(Episode{
				ID: "episode", SeriesID: "series", ProviderID: 8, Name: "Foreign episode",
			})
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(upstream.Close)

	server := newDemoTestServer(t)
	server.config.Demo = false
	server.api.catalogBase = upstream.URL
	if _, _, err := server.playable(context.Background(), nil, "episode", "series"); !errors.Is(err, errMediaUnavailable) {
		t.Fatalf("provider mismatch error = %v", err)
	}
}

func TestEpisodePlayerDetailsLinkTargetsParentSeries(t *testing.T) {
	const (
		seriesID  = "series-parent"
		episodeID = "episode-child"
	)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/media/" + seriesID:
			_ = json.NewEncoder(w).Encode(Media{ID: seriesID, ProviderID: 7, Type: ContentSeries, Name: "Parent series", Active: true})
		case "/v1/media/" + seriesID + "/episodes/" + episodeID:
			_ = json.NewEncoder(w).Encode(Episode{ID: episodeID, SeriesID: seriesID, ProviderID: 7, Name: "Child episode"})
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
	server.Handler().ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://web.test/watch/"+episodeID+"?series="+seriesID, nil))

	if response.Code != http.StatusOK {
		t.Fatalf("status = %d, body=%s", response.Code, response.Body.String())
	}
	body := response.Body.String()
	if !strings.Contains(body, `href="/media/series-parent">Details</a>`) {
		t.Fatalf("parent details link missing: %s", body)
	}
	if strings.Contains(body, `href="/media/episode-child">Details</a>`) {
		t.Fatal("episode player linked to the episode-only media route")
	}
}
