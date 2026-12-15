package main

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestPathEscapePreservesPlusAndEscapesPathSeparators(t *testing.T) {
	tests := []struct {
		name  string
		value string
		want  string
	}{
		{name: "literal plus", value: "user+name", want: "user+name"},
		{name: "space", value: "user name", want: "user%20name"},
		{name: "reserved separators", value: "user/name?part#two", want: "user%2Fname%3Fpart%23two"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got := pathEscape(tt.value); got != tt.want {
				t.Fatalf("pathEscape(%q) = %q, want %q", tt.value, got, tt.want)
			}
		})
	}
}

func TestStreamURLKeepsCredentialAndRemoteIDSemantics(t *testing.T) {
	client := NewXtreamClient(Config{
		UpstreamBaseURL:  "http://example.invalid/",
		UpstreamUsername: "user+name",
		UpstreamPassword: "pa ss/+word?",
	})

	got := client.streamURL("live", "42+part one", "ts")
	want := "http://example.invalid/live/user+name/pa%20ss%2F+word%3F/42+part%20one.ts"
	if got != want {
		t.Fatalf("streamURL() = %q, want %q", got, want)
	}
}

func TestAdultClassificationUsesMarkersNotSubstrings(t *testing.T) {
	tests := []struct {
		name       string
		title      string
		categories []string
		want       bool
	}{
		{name: "hotel title", title: "Hotel Transylvania", categories: []string{"Family"}},
		{name: "hotel category", title: "Evening News", categories: []string{"Hotel TV"}},
		{name: "hotstar title", title: "HOTSTAR Hindi", categories: []string{"India"}},
		{name: "hotstar category", title: "Cricket", categories: []string{"HOTSTAR Sports"}},
		{name: "embedded sex", title: "Essex County", categories: []string{"Drama"}},
		{name: "ambiguous hot title", title: "Hot Fuzz", categories: []string{"Movies"}},
		{name: "adult title", title: "Adults Only", categories: []string{"Movies"}, want: true},
		{name: "adult category", title: "Late Night", categories: []string{"18+ | Adults"}, want: true},
		{name: "brand phrase", title: "Private Spice", categories: []string{"Entertainment"}, want: true},
		{name: "localized category", title: "Canal", categories: []string{"Erótico"}, want: true},
		{name: "standalone hot category", title: "Late Night", categories: []string{"HOT"}, want: true},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got := isAdult(tt.title, tt.categories...); got != tt.want {
				t.Fatalf("isAdult(%q, %q) = %t, want %t", tt.title, tt.categories, got, tt.want)
			}
		})
	}
}

func TestSeriesHonorsExplicitAdultFlag(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if got := r.URL.Query().Get("action"); got != "get_series" {
			t.Errorf("action = %q, want get_series", got)
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, `[{"series_id":"42","name":"Ordinary Series","is_adult":1}]`)
	}))
	defer server.Close()

	client := NewXtreamClient(Config{UpstreamBaseURL: server.URL})
	var media []Media
	var counts CountSet
	err := client.streamSeries(context.Background(), nil, func(item Media) error {
		media = append(media, item)
		return nil
	}, &counts)
	if err != nil {
		t.Fatal(err)
	}
	if len(media) != 1 {
		t.Fatalf("series count = %d, want 1", len(media))
	}
	if !media[0].Locked {
		t.Fatal("series with is_adult=1 was not locked")
	}
	if counts.Series != 1 {
		t.Fatalf("count set series = %d, want 1", counts.Series)
	}
}
