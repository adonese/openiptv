package streamprobeworker

import (
	"context"
	"math"
	"os"
	"path/filepath"
	"testing"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

func TestFFprobeProcessStopsWhenWindowContextExpires(t *testing.T) {
	path := filepath.Join(t.TempDir(), "fake-ffprobe")
	if err := os.WriteFile(path, []byte("#!/bin/sh\nexec sleep 30\n"), 0700); err != nil {
		t.Fatal(err)
	}
	window := probecontract.DailyWindow{Timezone: "Asia/Dubai", EndHour: 6}
	ctx, cancel, _ := window.Context(t.Context(), time.Date(2026, 10, 12, 2, 0, 0, 0, time.UTC).Add(-50*time.Millisecond))
	defer cancel()
	start := time.Now()
	runner := FFprobeRunner{Path: path, Timeout: 45 * time.Second}
	result, code := runner.Probe(ctx, probecontract.Job{StreamURL: "https://example.invalid/episode.mp4"})
	if result != nil || code != "timeout" || time.Since(start) > time.Second {
		t.Fatalf("result=%+v code=%s duration=%s", result, code, time.Since(start))
	}
}

func TestParseFFprobeResultSelectsVideoAndNormalizesFPSAndSize(t *testing.T) {
	result, formatName, err := parseFFprobeResult([]byte(`{
  "streams": [
    {"codec_type": "video", "width": 1200, "height": 800, "avg_frame_rate": "0/0", "r_frame_rate": "0/0", "disposition": {"attached_pic": 1}},
    {"codec_type": "video", "width": 3840, "height": 2160, "avg_frame_rate": "24000/1001", "r_frame_rate": "24/1", "disposition": {"attached_pic": 0}}
  ],
  "format": {"format_name": "mov,mp4,m4a,3gp,3g2,mj2", "size": "1750000000"}
}`))
	if err != nil {
		t.Fatal(err)
	}
	if formatName != "mov,mp4,m4a,3gp,3g2,mj2" || result.Width != 3840 || result.Height != 2160 ||
		result.FrameRateFPS == nil || math.Abs(*result.FrameRateFPS-23.976) > 0.0001 ||
		result.SizeBytes == nil || *result.SizeBytes != 1_750_000_000 {
		t.Fatalf("result=%#v format=%q", result, formatName)
	}
}

func TestParseFFprobeResultOmitsPlaylistByteSize(t *testing.T) {
	result, _, err := parseFFprobeResult([]byte(`{
  "streams": [{"codec_type": "video", "width": 1920, "height": 1080, "avg_frame_rate": "30000/1001", "disposition": {"attached_pic": 0}}],
  "format": {"format_name": "hls", "size": "12345"}
}`))
	if err != nil {
		t.Fatal(err)
	}
	if result.SizeBytes != nil || result.FrameRateFPS == nil || *result.FrameRateFPS != 29.97 {
		t.Fatalf("HLS result=%#v", result)
	}
}

func TestFFprobeHeaderBlockRejectsLineInjection(t *testing.T) {
	if _, ok := ffprobeHeaderBlock(map[string]string{"User-Agent": "safe\r\nX-Evil: yes"}); ok {
		t.Fatal("header line injection was accepted")
	}
	block, ok := ffprobeHeaderBlock(map[string]string{"User-Agent": "OpenIPTV", "Referer": "https://example.test/"})
	if !ok || block != "Referer: https://example.test/\r\nUser-Agent: OpenIPTV\r\n" {
		t.Fatalf("header block=%q ok=%t", block, ok)
	}
}

func TestClassifyProbeFailureRetainsHTTPStatus(t *testing.T) {
	ctx := context.Background()
	for input, want := range map[string]string{
		"Server returned 404 Not Found": "http_404",
		"HTTP error 458 Unknown":        "http_458",
		"Server returned an error":      "http_error",
	} {
		if got := classifyProbeFailure(ctx, input); got != want {
			t.Errorf("classify %q=%q, want %q", input, got, want)
		}
	}
}
