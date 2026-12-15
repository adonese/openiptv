package streamprobeworker

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

// The shape of ffprobe's answer for Slow Horses S5E3 (4K-A+, MKV), shortened: video 0, audio
// with regional names, then English Forced (default+forced) before English and English SDH.
const slowHorsesProbe = `{
  "streams": [
    {"index": 0, "codec_name": "hevc", "codec_type": "video", "width": 3840, "height": 1920, "avg_frame_rate": "24000/1001",
     "r_frame_rate": "24000/1001", "disposition": {"default": 1, "attached_pic": 0}, "tags": {"language": "eng"}},
    {"index": 1, "codec_name": "eac3", "codec_type": "audio", "disposition": {"default": 1}, "tags": {"language": "eng"}},
    {"index": 4, "codec_name": "ac3", "codec_type": "audio", "disposition": {"default": 0}, "tags": {"language": "spa", "title": "Latin American"}},
    {"index": 10, "codec_name": "subrip", "codec_type": "subtitle", "disposition": {"default": 1, "forced": 1}, "tags": {"language": "eng", "title": "Forced"}},
    {"index": 11, "codec_name": "subrip", "codec_type": "subtitle", "disposition": {"default": 0}, "tags": {"language": "eng"}},
    {"index": 12, "codec_name": "subrip", "codec_type": "subtitle", "disposition": {"hearing_impaired": 1}, "tags": {"language": "eng", "title": "SDH"}},
    {"index": 13, "codec_name": "subrip", "codec_type": "subtitle", "disposition": {}, "tags": {"language": "ara"}},
    {"index": 14, "codec_name": "hdmv_pgs_subtitle", "codec_type": "subtitle", "disposition": {}, "tags": {"language": "fre"}},
    {"index": 15, "codec_name": "ass", "codec_type": "subtitle", "disposition": {}, "tags": {"language": "ger", "title": "Signs\u0000 & Songs\n"}},
    {"index": 16, "codec_name": "ttf", "codec_type": "attachment", "disposition": {}, "tags": {}}
  ],
  "format": {"format_name": "matroska,webm", "size": "8406834416"}
}`

func TestParseFFprobeResultKeepsAudioAndSubtitleTracksInStreamOrder(t *testing.T) {
	result, _, err := parseFFprobeResult([]byte(slowHorsesProbe))
	if err != nil {
		t.Fatal(err)
	}
	if result.Width != 3840 || result.Height != 1920 || result.SizeBytes == nil {
		t.Fatalf("video facts changed: %#v", result)
	}
	want := []probecontract.ProbeTrack{
		{Index: 1, Kind: "audio", Codec: "eac3", Language: "eng", Default: true},
		{Index: 4, Kind: "audio", Codec: "ac3", Language: "spa", Title: "Latin American"},
		{Index: 10, Kind: "subtitle", Codec: "subrip", Language: "eng", Title: "Forced", Default: true, Forced: true},
		{Index: 11, Kind: "subtitle", Codec: "subrip", Language: "eng"},
		{Index: 12, Kind: "subtitle", Codec: "subrip", Language: "eng", Title: "SDH", HearingImpaired: true},
		{Index: 13, Kind: "subtitle", Codec: "subrip", Language: "ara"},
		{Index: 14, Kind: "subtitle", Codec: "hdmv_pgs_subtitle", Language: "fre"},
		{Index: 15, Kind: "subtitle", Codec: "ass", Language: "ger", Title: "Signs & Songs"},
	}
	if len(result.Tracks) != len(want) {
		t.Fatalf("tracks=%#v", result.Tracks)
	}
	for i := range want {
		if result.Tracks[i] != want[i] {
			t.Errorf("track %d = %#v, want %#v", i, result.Tracks[i], want[i])
		}
	}
}

func TestParseFFprobeResultWithTracksButNoVideoIsStillNoVideo(t *testing.T) {
	result, _, err := parseFFprobeResult([]byte(`{"streams": [{"index": 0, "codec_type": "audio", "codec_name": "aac", "tags": {"language": "eng"}}],
  "format": {"format_name": "mp3"}}`))
	if err != nil {
		t.Fatal(err)
	}
	if result.Width != 0 || result.Height != 0 || result.FrameRateFPS != nil || len(result.Tracks) != 1 {
		t.Fatalf("result=%#v", result)
	}
}

func TestProbeAsksFFprobeForEveryStreamsLanguageNameAndFlags(t *testing.T) {
	dir := t.TempDir()
	argsFile := filepath.Join(dir, "args")
	script := "#!/bin/sh\nprintf '%s\\n' \"$@\" > '" + argsFile + "'\ncat <<'JSON'\n" + slowHorsesProbe + "\nJSON\n"
	path := filepath.Join(dir, "ffprobe")
	if err := os.WriteFile(path, []byte(script), 0o700); err != nil {
		t.Fatal(err)
	}
	runner := FFprobeRunner{Path: path, Timeout: 10 * time.Second}
	result, code := runner.Probe(t.Context(), probecontract.Job{StreamURL: "https://example.invalid/series/e3.mkv"})
	if code != "" || result == nil || len(result.Tracks) != 8 {
		t.Fatalf("result=%#v code=%q", result, code)
	}
	raw, err := os.ReadFile(argsFile)
	if err != nil {
		t.Fatal(err)
	}
	args := string(raw)
	if strings.Contains(args, "-select_streams") {
		t.Fatal("ffprobe was limited to video streams")
	}
	for _, want := range []string{"stream_tags=language,title", "forced", "hearing_impaired", "codec_type", "codec_name"} {
		if !strings.Contains(args, want) {
			t.Errorf("ffprobe arguments lack %q: %s", want, args)
		}
	}
}

func TestTruncatedFFprobeOutputKeepsTheVideoFactsAndDropsTheTracks(t *testing.T) {
	cut := slowHorsesProbe[:strings.Index(slowHorsesProbe, `{"index": 12`)+20]
	result, _, err := parseFFprobeResult([]byte(cut))
	if err != nil {
		t.Fatal(err)
	}
	if result.Width != 3840 || result.Height != 1920 || result.FrameRateFPS == nil {
		t.Fatalf("video facts lost: %#v", result)
	}
	if result.Tracks != nil || result.SizeBytes != nil {
		t.Fatalf("an incomplete track list or a missing format must not be reported: %#v", result)
	}
	if _, _, err := parseFFprobeResult([]byte(`{"streams": [{"index": 0, "codec_type": "audio"`)); err == nil {
		t.Fatal("output cut before any video stream is not a result")
	}
	if _, _, err := parseFFprobeResult([]byte(`not json`)); err == nil {
		t.Fatal("garbage is an error")
	}
}

func TestOnlyVideoStreamsSupplyTheVideoFacts(t *testing.T) {
	result, _, err := parseFFprobeResult([]byte(`{"streams": [
    {"index": 0, "codec_type": "data", "width": 7680, "height": 4320},
    {"index": 1, "width": 7680, "height": 4320},
    {"index": 2, "codec_type": "video", "width": 1920, "height": 1080, "avg_frame_rate": "25/1"}],
  "format": {"format_name": "mov,mp4,m4a,3gp,3g2,mj2"}}`))
	if err != nil || result.Width != 1920 || result.Height != 1080 {
		t.Fatalf("result=%#v err=%v", result, err)
	}
}

func TestProbeResultFitsTheCompletionBody(t *testing.T) {
	var streams []string
	for i := 0; i < 64; i++ {
		title := strings.Repeat("Ω", 64)
		streams = append(streams, fmt.Sprintf(`{"index": %d, "codec_type": "subtitle", "codec_name": "subrip", "tags": {"language": "eng", "title": %q}}`, 10+i, title),
			fmt.Sprintf(`{"index": %d, "codec_type": "audio", "codec_name": "eac3", "tags": {"language": "eng", "title": %q}}`, 100+i, title))
	}
	payload := `{"streams": [{"index": 0, "codec_type": "video", "width": 1920, "height": 1080}, ` + strings.Join(streams, ",") + `], "format": {}}`
	result, _, err := parseFFprobeResult([]byte(payload))
	if err != nil || len(result.Tracks) != 128 {
		t.Fatalf("tracks=%d err=%v", len(result.Tracks), err)
	}
	body, _ := json.Marshal(probecontract.CompletionRequest{EpisodeID: strings.Repeat("e", 64), LeaseToken: strings.Repeat("t", 128), Result: result})
	if len(body) > 64<<10 {
		t.Fatalf("completion body %d bytes exceeds the 64 KB limit", len(body))
	}
}
