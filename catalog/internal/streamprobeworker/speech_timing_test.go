package streamprobeworker

import (
	"encoding/binary"
	"math"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

// Exercise accurate input seeks, the media-time origin, HTTP ranges, PCM decoding,
// voice detection and the worker result together. Local tools are in the worker image.
func TestAudioProbeUsesMediaRelativeTimes(t *testing.T) {
	ffprobe, err := exec.LookPath("ffprobe")
	if err != nil {
		t.Skip("ffprobe unavailable")
	}
	ffmpeg := filepath.Join(filepath.Dir(ffprobe), "ffmpeg")
	if _, err := os.Stat(ffmpeg); err != nil {
		t.Skip("ffmpeg unavailable")
	}
	dir := t.TempDir()
	pcm := make([]byte, 400*sampleRate*2)
	var starts []int64
	for _, window := range []int{190, 350} {
		for i := 0; i < 7; i++ {
			start := window + 2 + i*5
			starts = append(starts, int64(start)*1000)
			for j := 0; j < sampleRate; j++ {
				tm := float64(j) / sampleRate
				signal := math.Sin(2*math.Pi*(300*tm+1600*tm*tm)) + 0.4*math.Sin(2*math.Pi*(700*tm+900*tm*tm))
				at := (start*sampleRate + j) * 2
				binary.LittleEndian.PutUint16(pcm[at:], uint16(int16(signal*11000)))
			}
		}
	}
	raw := filepath.Join(dir, "audio.pcm")
	if err := os.WriteFile(raw, pcm, 0600); err != nil {
		t.Fatal(err)
	}
	media := filepath.Join(dir, "sample.mkv")
	args := []string{"-v", "error", "-f", "lavfi", "-i", "color=s=16x16:r=1", "-f", "s16le", "-ar", "8000", "-ac", "1", "-i", raw,
		"-t", "400", "-threads", "1", "-c:v", "mpeg4", "-c:a", "flac", "-output_ts_offset", "7", media}
	if out, err := exec.CommandContext(t.Context(), ffmpeg, args...).CombinedOutput(); err != nil {
		t.Fatalf("fixture: %v %s", err, out)
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { http.ServeFile(w, r, media) }))
	defer server.Close()
	runner := FFprobeRunner{Path: ffprobe, HTTPClient: server.Client(), Timeout: 15 * time.Second}
	got, code := runner.Probe(t.Context(), probecontract.Job{StreamURL: server.URL + "/sample.mkv"})
	if code != "" || got.SpeechTiming == nil {
		t.Fatalf("probe failed: %s, %+v", code, got)
	}
	timing := got.SpeechTiming
	if timing.TrackIndex != 1 || len(timing.Spans) != len(starts) {
		t.Fatalf("speech spans: %+v", timing)
	}
	for i, span := range timing.Spans {
		if math.Abs(float64(span[0]-starts[i])) > 180 {
			t.Fatalf("span %v, expected onset near %d", span, starts[i])
		}
	}
	if spans := speechSpans(make([]byte, sampleRate*2), 0); len(spans) != 0 {
		t.Fatalf("speech in silence: %v", spans)
	}
}

func TestAudioProbeSkipsDrawableFullText(t *testing.T) {
	for _, c := range []struct {
		codec, title string
		forced, want bool
	}{
		{"subrip", "English SDH", false, true}, {"ass", "English", false, false}, {"hdmv_pgs_subtitle", "", false, false},
		{"subrip", "English", true, false}, {"webvtt", "Commentary", false, false},
	} {
		track := probecontract.ProbeTrack{Kind: "subtitle", Codec: c.codec, Title: c.title, Forced: c.forced}
		if got := probecontract.HasUsableFullTextSubtitle([]probecontract.ProbeTrack{track}); got != c.want {
			t.Errorf("%+v: %v", track, got)
		}
	}
}
