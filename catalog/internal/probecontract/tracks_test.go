package probecontract

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestNormalizeProbeTracksBoundsProviderText(t *testing.T) {
	tracks := []ProbeTrack{
		{Index: 12, Kind: "subtitle", Codec: "SubRip", Language: "pt_BR", Title: "  Brazilian\tPortuguese \u0007"},
		{Index: 3, Kind: "audio", Codec: "e-ac-3!", Language: "<script>", Title: "Visit www.example.test for more"},
		{Index: 12, Kind: "subtitle", Language: "eng"},
		{Index: 5, Kind: "video"},
		{Index: -1, Kind: "audio"},
		{Index: 7, Kind: "subtitle", Title: strings.Repeat("é", 80)},
		{Index: 8, Kind: "subtitle", Title: "http://spam.example.test/subs"},
	}
	got := NormalizeProbeTracks(tracks)
	want := []ProbeTrack{
		{Index: 3, Kind: "audio"},
		{Index: 7, Kind: "subtitle", Title: strings.Repeat("é", 64)},
		{Index: 8, Kind: "subtitle"},
		{Index: 12, Kind: "subtitle", Codec: "subrip", Language: "pt-br", Title: "Brazilian Portuguese"},
	}
	if len(got) != len(want) {
		t.Fatalf("got %#v", got)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Errorf("track %d = %#v, want %#v", i, got[i], want[i])
		}
	}
}

func TestNormalizeProbeTracksKeepsAtMostSixtyFourOfEachKind(t *testing.T) {
	var tracks []ProbeTrack
	for i := 0; i < 100; i++ {
		tracks = append(tracks, ProbeTrack{Index: i, Kind: "subtitle", Language: "eng"}, ProbeTrack{Index: 200 + i, Kind: "audio"})
	}
	got := NormalizeProbeTracks(tracks)
	subtitles, audio := 0, 0
	for _, track := range got {
		if track.Kind == "subtitle" {
			subtitles++
		} else {
			audio++
		}
	}
	if subtitles != MaximumProbeTracks || audio != MaximumProbeTracks || got[0].Index != 0 {
		t.Fatalf("subtitles=%d audio=%d first=%d", subtitles, audio, got[0].Index)
	}
	if NormalizeProbeTracks(nil) != nil || NormalizeProbeTracks([]ProbeTrack{{Index: 1, Kind: "data"}}) != nil {
		t.Fatal("an empty result must stay nil")
	}
}

func TestProbeTitlesCannotHideTextOrAdvertise(t *testing.T) {
	for in, want := range map[string]string{
		"English\u202E HDS":             "English HDS",
		"Eng\u200Blish\u2066 SDH\u2069": "English SDH",
		"Subs by yts.mx":                "",
		"opensubtitles.org":             "",
		"t.me/channel":                  "",
		"Join @subsgroup":               "",
		"Latin American":                "Latin American",
		"5.1 Surround":                  "5.1 Surround",
		"Dr. Who commentary":            "Dr. Who commentary",
	} {
		if got := probeTitle(in); got != want {
			t.Errorf("probeTitle(%q) = %q, want %q", in, got, want)
		}
	}
}

func TestFitProbeTracksDropsTitlesThenTheList(t *testing.T) {
	var tracks []ProbeTrack
	for i := 0; i < 128; i++ {
		kind := ProbeTrackSubtitle
		if i%2 == 1 {
			kind = ProbeTrackAudio
		}
		tracks = append(tracks, ProbeTrack{Index: i, Kind: kind, Codec: "subrip", Language: "eng", Title: strings.Repeat("Ω", 64)})
	}
	fitted := FitProbeTracks(tracks)
	if len(fitted) != 128 {
		t.Fatalf("len=%d", len(fitted))
	}
	payload, _ := json.Marshal(fitted)
	if len(payload) > MaximumProbeTracksJSONBytes {
		t.Fatalf("%d bytes", len(payload))
	}
	short := FitProbeTracks(tracks[:4])
	if short[0].Title == "" {
		t.Fatal("a small list keeps its titles")
	}
}
