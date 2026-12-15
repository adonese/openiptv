package main

import (
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestSeriesEpisodesAcceptsPHPCollectionShapes(t *testing.T) {
	for _, test := range []struct {
		name        string
		body        string
		wantSeasons []int
	}{
		{"empty object", `{"episodes":{}}`, nil},
		{"empty array", `{"episodes":[]}`, nil},
		{"series without episodes yet", `{"seasons":[],"info":{"name":"Soon"},"episodes":null}`, nil},
		{"series with false episodes", `{"seasons":[],"info":{"name":"Soon"},"episodes":false}`, nil},
		{"series with empty-string episodes", `{"info":{"name":"Soon"},"episodes":""}`, nil},
		{"series without an episodes key", `{"seasons":[],"info":{"name":"Soon"}}`, nil},
		{"season map", `{"episodes":{"1":[{"id":"101"}],"0":[{"id":"100"}]}}`, []int{0, 1}},
		{"zero based season array", `{"episodes":[[{"id":"100"}],[{"id":"101"}]]}`, []int{0, 1}},
		{"sparse episode map", `{"episodes":{"1":{"2":{"id":"102","episode_num":2},"0":{"id":"101","episode_num":1}}}}`, []int{1, 1}},
	} {
		t.Run(test.name, func(t *testing.T) {
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				_, _ = io.WriteString(w, test.body)
			}))
			defer upstream.Close()
			client := NewXtreamClient(Config{UpstreamBaseURL: upstream.URL})
			episodes, err := client.SeriesEpisodes(t.Context(), "series")
			if err != nil || len(episodes) != len(test.wantSeasons) {
				t.Fatalf("episodes=%#v err=%v; want seasons %v", episodes, err, test.wantSeasons)
			}
			for index, season := range test.wantSeasons {
				if episodes[index].SeasonNumber != season {
					t.Fatalf("episode %d season=%d; want %d", index, episodes[index].SeasonNumber, season)
				}
			}
		})
	}
}

func TestSeriesEpisodesRejectsResponsesThatWouldPublishPartialOrEmptySnapshots(t *testing.T) {
	for _, test := range []struct {
		name string
		body string
	}{
		{"missing episodes", `{"user_info":{"auth":0},"message":"temporarily unavailable"}`},
		{"null episodes", `{"episodes":null}`},
		{"scalar episodes", `{"episodes":false}`},
		{"series with numeric episodes", `{"info":{"name":"Soon"},"episodes":7}`},
		{"error page with null episodes", `{"user_info":{"auth":0},"episodes":null}`},
		{"malformed season", `{"episodes":{"1":[{"id":"101"}],"2":"unavailable"}}`},
		{"malformed episode", `{"episodes":{"1":[{"id":"101"},null]}}`},
		{"missing episode identity", `{"episodes":{"1":[{"id":"101"},{"title":"Unidentified"}]}}`},
		{"duplicate episode identity", `{"episodes":{"1":[{"id":"101"},{"id":"101"}]}}`},
		{"trailing error page", `{"episodes":{"1":[{"id":"101"}]}} <html>provider error</html>`},
		{"multiple responses", `{"episodes":{"1":[{"id":"101"}]}} {"error":"failed"}`},
	} {
		t.Run(test.name, func(t *testing.T) {
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				_, _ = io.WriteString(w, test.body)
			}))
			defer upstream.Close()
			client := NewXtreamClient(Config{UpstreamBaseURL: upstream.URL})
			episodes, err := client.SeriesEpisodes(t.Context(), "series")
			var upstreamErr *UpstreamError
			if !errors.As(err, &upstreamErr) || upstreamErr.Kind != upstreamFailureInvalidResponse || episodes != nil {
				t.Fatalf("episodes=%#v err=%v; want invalid-response error and no snapshot", episodes, err)
			}
		})
	}
}
