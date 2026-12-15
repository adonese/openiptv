package main

import (
	"context"
	"net"
	"net/http"
	"path/filepath"
	"testing"
	"time"
)

func TestClassifyProbe(t *testing.T) {
	tests := []struct {
		name        string
		statusCode  int
		contentType string
		body        []byte
		want        string
	}{
		{name: "partial media", statusCode: http.StatusPartialContent, contentType: "video/mp2t", body: []byte{0, 1}, want: "ok"},
		{name: "upstream unavailable", statusCode: http.StatusBadGateway, contentType: "text/plain", body: []byte("bad gateway"), want: "warning"},
		{name: "expired html", statusCode: http.StatusOK, contentType: "text/html", body: []byte("stream expired"), want: "error"},
		{name: "not found", statusCode: http.StatusNotFound, contentType: "text/plain", body: []byte("missing"), want: "error"},
		{name: "connection limit", statusCode: http.StatusNetworkAuthenticationRequired, contentType: "text/html", body: []byte("max connections"), want: "unknown"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			got := classifyProbe(tt.statusCode, tt.contentType, tt.body)
			if got != tt.want {
				t.Fatalf("classifyProbe() = %q, want %q", got, tt.want)
			}
		})
	}
}

func TestRunCheckBatchSkipsWhileSyncRunning(t *testing.T) {
	store, err := openSQLiteTestStore(filepath.Join(t.TempDir(), "catalog.db"), filepath.Join(t.TempDir(), "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()

	service := NewService(Config{}, store)
	service.syncRunning.Store(true)

	checked, err := service.RunCheckBatch(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if checked != 0 {
		t.Fatalf("checked = %d, want 0", checked)
	}
}

// The catalog host's route to the provider is not the viewer's. A dial or DNS
// failure from the server says nothing about the stream itself.
func TestProbeStreamTransportFailureIsUnknown(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	address := listener.Addr().String()
	_ = listener.Close()
	health := probeStream(context.Background(), probeClient(time.Second), CheckCandidate{
		MediaID: "1:live:x", StreamURL: "http://" + address + "/live/user/pass/1.ts",
	}, "")
	if health.Status != "unknown" || health.Error == "" || health.HTTPStatus != nil {
		t.Fatalf("health = %+v, want unknown with the transport error", health)
	}
}

func TestUpdateCheckUnknownDoesNotCountAsFailure(t *testing.T) {
	store := newMediaSortFixture(t)
	ctx := context.Background()
	notFound := http.StatusNotFound
	if err := store.UpdateCheck(ctx, "1:live:a", Health{Status: "error", HTTPStatus: &notFound}); err != nil {
		t.Fatal(err)
	}
	if err := store.UpdateCheck(ctx, "1:live:a", Health{Status: "unknown", Error: "dial tcp: i/o timeout"}); err != nil {
		t.Fatal(err)
	}
	if err := store.UpdateCheck(ctx, "1:live:b", Health{Status: "unknown", Error: "dial tcp: i/o timeout"}); err != nil {
		t.Fatal(err)
	}
	for mediaID, want := range map[string]int{"1:live:a": 1, "1:live:b": 0} {
		var status string
		var failures int
		if err := store.db.QueryRowContext(ctx,
			`SELECT status, consecutive_failures FROM stream_checks WHERE media_id=?`, mediaID,
		).Scan(&status, &failures); err != nil {
			t.Fatal(err)
		}
		if status != "unknown" || failures != want {
			t.Fatalf("%s = %s/%d, want unknown/%d", mediaID, status, failures, want)
		}
	}
}
