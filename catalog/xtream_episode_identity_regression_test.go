package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
)

func TestMalformedEpisodeIdentityPreservesCompleteSnapshot(t *testing.T) {
	for _, test := range []struct {
		name string
		id   string
	}{
		{"boolean", "false"},
		{"object", "{}"},
		{"array", `["broken"]`},
		{"null", "null"},
		{"fractional number", "101.5"},
		{"exponent number", "1e2"},
	} {
		t.Run(test.name, func(t *testing.T) {
			store, _, series, previous := newFeedFixture(t)
			service := NewService(Config{ReadToken: "read-token", UpstreamBaseURL: "http://provider.invalid"}, store)
			defer service.Close()
			service.upstream.client.Transport = roundTripperFunc(func(r *http.Request) (*http.Response, error) {
				body := `{"episodes":{"1":[{"id":` + test.id + `,"episode_num":1}]}}`
				return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(strings.NewReader(body)), Header: make(http.Header), Request: r}, nil
			})
			response := httptest.NewRecorder()
			service.Routes().ServeHTTP(response, authenticatedRequest(http.MethodGet, "/v1/media/"+series.ID+"/episodes?refresh=true", ""))
			var payload ListResponse[Episode]
			if err := json.Unmarshal(response.Body.Bytes(), &payload); err != nil {
				t.Fatal(err)
			}
			ids := make([]string, 0, len(payload.Items))
			for _, episode := range payload.Items {
				ids = append(ids, episode.ID)
			}
			wantIDs := make([]string, 0, len(previous))
			for _, episode := range previous {
				wantIDs = append(wantIDs, episode.ID)
			}
			if response.Code != http.StatusOK || response.Header().Get("X-OpenIPTV-Episode-Cache") != "stale" || !slices.Equal(ids, wantIDs) {
				t.Fatalf("malformed %s ID replaced usable snapshot: status=%d cache=%q returned_ids=%v want_ids=%v", test.name, response.Code, response.Header().Get("X-OpenIPTV-Episode-Cache"), ids, wantIDs)
			}
		})
	}
}

func TestEpisodeIdentifiersPreserveSupportedProviderRepresentations(t *testing.T) {
	for _, test := range []struct {
		name  string
		entry string
		id    string
	}{
		{"symbolic string", `{"id":"episode-a"}`, "episode-a"},
		{"trimmed string", `{"id":"  episode-a  "}`, "episode-a"},
		{"numeric string", `{"id":"00101"}`, "00101"},
		{"integer number", `{"id":101}`, "101"},
		{"integer beyond float precision", `{"id":9007199254740993}`, "9007199254740993"},
		{"integer beyond int64", `{"id":9223372036854775808}`, "9223372036854775808"},
		{"string alias", `{"episode_id":"episode-a"}`, "episode-a"},
		{"numeric alias", `{"episode_id":101}`, "101"},
		{"blank primary alias", `{"id":" ","episode_id":"episode-a"}`, "episode-a"},
	} {
		t.Run(test.name, func(t *testing.T) {
			client := NewXtreamClient(Config{UpstreamBaseURL: "http://provider.invalid"})
			client.client.Transport = roundTripperFunc(func(r *http.Request) (*http.Response, error) {
				body := `{"episodes":{"1":[` + test.entry + `]}}`
				return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(strings.NewReader(body)), Header: make(http.Header), Request: r}, nil
			})
			episodes, err := client.SeriesEpisodes(t.Context(), "series-a")
			if err != nil || len(episodes) != 1 || episodes[0].ID != "1:episode:"+test.id {
				t.Fatalf("supported identity changed: episodes=%+v err=%v want_id=%s", episodes, err, test.id)
			}
		})
	}
}
