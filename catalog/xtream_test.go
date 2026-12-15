package main

import (
	"context"
	"encoding/base64"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestEPGProgramsMatchesShortAndSimpleRequestShapes(t *testing.T) {
	tests := []struct {
		name         string
		source       string
		wantAction   string
		wantLimit    string
		responseBody string
	}{
		{
			name:       "short",
			source:     "short",
			wantAction: "get_short_epg",
			wantLimit:  "3",
			responseBody: `{"epg_listings":[
				{"id":"1","title":"First","start":"2026-07-26 08:00","end":"2026-07-26 09:00"},
				{"id":"2","title":"Second","start":"2026-07-26 09:00","end":"2026-07-26 10:00"}
			]}`,
		},
		{
			name:         "simple",
			source:       "simple",
			wantAction:   "get_simple_data_table",
			responseBody: `{"programmes":{"2":{"id":"2","title":"Second"},"1":{"id":"1","title":"First"}}}`,
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			var query string
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				query = r.URL.RawQuery
				w.Header().Set("Content-Type", "application/json")
				_, _ = io.WriteString(w, tt.responseBody)
			}))
			defer server.Close()
			client := NewXtreamClient(Config{
				UpstreamBaseURL:  server.URL,
				UpstreamUsername: "user",
				UpstreamPassword: "pass",
				UserAgent:        "test",
			})
			programs, err := client.EPGPrograms(context.Background(), Media{
				ID:           "1:live:100",
				RemoteID:     "100",
				EPGChannelID: "news",
			}, 3, tt.source)
			if err != nil {
				t.Fatal(err)
			}
			values, err := url.ParseQuery(query)
			if err != nil {
				t.Fatal(err)
			}
			if values.Get("action") != tt.wantAction || values.Get("stream_id") != "100" {
				t.Fatalf("query = %v", values)
			}
			if values.Get("limit") != tt.wantLimit {
				t.Fatalf("limit query = %q, want %q", values.Get("limit"), tt.wantLimit)
			}
			if len(programs) != 2 || programs[0].ID != "1" || programs[1].ID != "2" {
				t.Fatalf("programs = %#v", programs)
			}
		})
	}
}

func TestProgramFromXtreamMapsAndGeneratesStableID(t *testing.T) {
	now := time.Date(2026, 7, 26, 8, 30, 0, 0, time.UTC)
	title := base64.StdEncoding.EncodeToString([]byte("Morning News"))
	description := base64.RawURLEncoding.EncodeToString([]byte("Top stories"))
	item := map[string]any{
		"title":           title,
		"description":     description,
		"start":           "2026-07-26 08:00:00",
		"end":             "2026-07-26 09:00:00",
		"start_timestamp": "1785052800000",
		"end_timestamp":   "1785056400000",
		"channel_id":      "upstream-news",
		"language":        "en",
		"has_archive":     "1",
	}
	media := Media{ID: "1:live:100", RemoteID: "100"}
	first := programFromXtream(item, media, 4, now)
	second := programFromXtream(item, media, 4, now.Add(time.Hour))

	if first.ID != "56adbb107d19cee07ff3ae70410ffdc593c83f0b" || first.ID != second.ID {
		t.Fatalf("generated IDs = %q/%q", first.ID, second.ID)
	}
	if first.Title != "Morning News" || first.Description != "Top stories" {
		t.Fatalf("decoded text = %q/%q", first.Title, first.Description)
	}
	if first.EPGChannelID != "upstream-news" || first.ChannelID != "upstream-news" {
		t.Fatalf("channel IDs = %q/%q", first.EPGChannelID, first.ChannelID)
	}
	if first.StartAt == nil || first.EndAt == nil || !first.HasArchive || !first.NowPlaying {
		t.Fatalf("program = %#v", first)
	}
}

func TestDecodeMaybeBase64LeavesOrdinaryTextAlone(t *testing.T) {
	if got := decodeMaybeBase64("Morning News"); got != "Morning News" {
		t.Fatalf("ordinary text decoded as %q", got)
	}
	if got := decodeMaybeBase64(base64.StdEncoding.EncodeToString([]byte("Morning News"))); got != "Morning News" {
		t.Fatalf("base64 text decoded as %q", got)
	}
	boundary := "123456789\x00"
	if got := decodeMaybeBase64(base64.StdEncoding.EncodeToString([]byte(boundary))); got != boundary {
		t.Fatalf("90%% printable Base64 text decoded as %q", got)
	}
}

func TestDoRequestRetriesTransportErrorsOnly(t *testing.T) {
	oldDelay := xtreamRetryDelay
	xtreamRetryDelay = func(int) time.Duration { return 0 }
	t.Cleanup(func() { xtreamRetryDelay = oldDelay })

	var calls atomic.Int64
	client := &XtreamClient{client: &http.Client{Transport: roundTripperFunc(func(*http.Request) (*http.Response, error) {
		attempt := calls.Add(1)
		if attempt < 3 {
			return nil, errors.New("temporary transport failure")
		}
		return &http.Response{
			StatusCode: http.StatusOK,
			Header:     make(http.Header),
			Body:       io.NopCloser(strings.NewReader("{}")),
		}, nil
	})}}
	request, err := http.NewRequest(http.MethodGet, "http://example.invalid/player_api.php", nil)
	if err != nil {
		t.Fatal(err)
	}
	response, err := client.doRequest(request, "get_live_streams")
	if err != nil {
		t.Fatal(err)
	}
	response.Body.Close()
	if calls.Load() != 3 {
		t.Fatalf("transport calls = %d, want 3", calls.Load())
	}

	calls.Store(0)
	client.client.Transport = roundTripperFunc(func(*http.Request) (*http.Response, error) {
		calls.Add(1)
		return &http.Response{
			StatusCode: http.StatusServiceUnavailable,
			Header:     make(http.Header),
			Body:       io.NopCloser(strings.NewReader("unavailable")),
		}, nil
	})
	response, err = client.doRequest(request, "get_live_streams")
	if err != nil {
		t.Fatal(err)
	}
	response.Body.Close()
	if calls.Load() != 1 || response.StatusCode != http.StatusServiceUnavailable {
		t.Fatalf("HTTP failure calls/status = %d/%d", calls.Load(), response.StatusCode)
	}
}

func TestDoRequestStopsDuringRetryBackoffWhenContextEnds(t *testing.T) {
	oldDelay := xtreamRetryDelay
	xtreamRetryDelay = func(int) time.Duration { return time.Hour }
	t.Cleanup(func() { xtreamRetryDelay = oldDelay })

	ctx, cancel := context.WithCancel(context.Background())
	var calls atomic.Int64
	client := &XtreamClient{client: &http.Client{Transport: roundTripperFunc(func(*http.Request) (*http.Response, error) {
		calls.Add(1)
		cancel()
		return nil, errors.New("transport failed")
	})}}
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://example.invalid", nil)
	if err != nil {
		t.Fatal(err)
	}
	_, err = client.doRequest(request, "test")
	if err == nil {
		t.Fatal("canceled request returned no error")
	}
	if calls.Load() != 1 {
		t.Fatalf("transport calls = %d, want 1", calls.Load())
	}
}

func TestXtreamFailuresCarryStructuredActionKindAndStatus(t *testing.T) {
	tests := []struct {
		name       string
		handler    http.HandlerFunc
		wantKind   string
		wantStatus int
	}{
		{
			name: "HTTP status",
			handler: func(w http.ResponseWriter, _ *http.Request) {
				http.Error(w, "provider unavailable", http.StatusServiceUnavailable)
			},
			wantKind:   upstreamFailureHTTPStatus,
			wantStatus: http.StatusServiceUnavailable,
		},
		{
			name: "invalid response",
			handler: func(w http.ResponseWriter, _ *http.Request) {
				_, _ = io.WriteString(w, "not-json")
			},
			wantKind: upstreamFailureInvalidResponse,
		},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			server := httptest.NewServer(test.handler)
			defer server.Close()
			client := NewXtreamClient(Config{
				UpstreamBaseURL: server.URL, UpstreamUsername: "user", UpstreamPassword: "pass",
			})
			_, err := client.EPGPrograms(context.Background(), Media{RemoteID: "100"}, 3, "short")
			var upstreamErr *UpstreamError
			if !errors.As(err, &upstreamErr) {
				t.Fatalf("error = %T %v, want UpstreamError", err, err)
			}
			if upstreamErr.Action != "get_short_epg" || upstreamErr.Kind != test.wantKind ||
				upstreamErr.StatusCode != test.wantStatus {
				t.Fatalf("structured upstream error = %#v", upstreamErr)
			}
		})
	}
}

func TestXtreamDeadlineIsClassifiedWithoutRetrying(t *testing.T) {
	var calls atomic.Int64
	client := &XtreamClient{client: &http.Client{Transport: roundTripperFunc(func(request *http.Request) (*http.Response, error) {
		calls.Add(1)
		<-request.Context().Done()
		return nil, request.Context().Err()
	})}}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Millisecond)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://example.invalid", nil)
	if err != nil {
		t.Fatal(err)
	}
	_, err = client.doRequest(request, "get_series_info")
	var upstreamErr *UpstreamError
	if !errors.As(err, &upstreamErr) || upstreamErr.Action != "get_series_info" ||
		upstreamErr.Kind != upstreamFailureTimeout {
		t.Fatalf("deadline error = %#v", err)
	}
	if calls.Load() != 1 {
		t.Fatalf("deadline transport calls = %d, want 1", calls.Load())
	}
}

func TestStreamObjectsDoesNotMisclassifyCatalogWriterFailureAsUpstream(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, `[{"id":"1"}]`)
	}))
	defer server.Close()
	client := NewXtreamClient(Config{
		UpstreamBaseURL: server.URL, UpstreamUsername: "user", UpstreamPassword: "pass",
	})
	want := errors.New("database writer failed")
	err := client.streamObjects(context.Background(), "get_series", nil, func(map[string]any, int) error {
		return want
	})
	if !errors.Is(err, want) {
		t.Fatalf("streamObjects error = %v, want writer error", err)
	}
	var upstreamErr *UpstreamError
	if errors.As(err, &upstreamErr) {
		t.Fatalf("writer failure was classified as upstream: %#v", upstreamErr)
	}
}

type roundTripperFunc func(*http.Request) (*http.Response, error)

func (fn roundTripperFunc) RoundTrip(request *http.Request) (*http.Response, error) {
	return fn(request)
}

func TestXtreamRatingDoublesFiveBasedFallbackAndClamps(t *testing.T) {
	tests := []struct {
		name   string
		values map[string]any
		want   float64
	}{
		{name: "ten based rating wins", values: map[string]any{"rating": "7.4", "rating_5based": "3.7"}, want: 7.4},
		{name: "five based fallback is doubled", values: map[string]any{"rating_5based": "3.5"}, want: 7},
		{name: "zero rating falls back", values: map[string]any{"rating": "0", "rating_5based": 4.5}, want: 9},
		{name: "out of range rating is untrusted", values: map[string]any{"rating": "85"}, want: 0},
		{name: "out of range rating falls back", values: map[string]any{"rating": "85", "rating_5based": "4"}, want: 8},
		{name: "five based out of range clamps", values: map[string]any{"rating_5based": "7"}, want: 10},
		{name: "negative is unknown", values: map[string]any{"rating": "-1"}, want: 0},
		{name: "missing", values: map[string]any{}, want: 0},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			if got := xtreamRating(test.values); got != test.want {
				t.Fatalf("rating = %v, want %v", got, test.want)
			}
		})
	}
	detail := detailRatingPtr([]map[string]any{{"rating": ""}, {"rating_5based": "4"}})
	if detail == nil || *detail != 8 {
		t.Fatalf("detail rating = %v, want 8", detail)
	}
	if detailRatingPtr([]map[string]any{{"name": "x"}}) != nil {
		t.Fatal("detail without a rating produced one")
	}
}
