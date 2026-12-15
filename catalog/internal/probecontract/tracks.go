package probecontract

import (
	"encoding/json"
	"regexp"
	"sort"
	"strings"
	"unicode"
)

// MaximumProbeTracks bounds each kind (audio, subtitle) of a probe result. A
// measured NF copy listed 43 subtitle tracks; Slow Horses (4K-A+) lists 43.
const MaximumProbeTracks = 64

const (
	ProbeTrackAudio    = "audio"
	ProbeTrackSubtitle = "subtitle"
)

// ProbeTrack is one audio or subtitle stream as the file declares it. Index is
// ffprobe's stream index, which is the container's own order and the index
// Samsung AVPlay reports for the same track (checked on a QN85D: Matroska
// video 0, audio 1-9, subtitles 10-52). Language is the container tag as
// written ("eng", "pt-BR"); Title is the muxer's name ("SDH", "Latin
// American"). Codec is ffprobe's codec name ("subrip", "ass",
// "hdmv_pgs_subtitle", "eac3").
type ProbeTrack struct {
	Index           int    `json:"index"`
	Kind            string `json:"kind"`
	Codec           string `json:"codec,omitempty"`
	Language        string `json:"language,omitempty"`
	Title           string `json:"title,omitempty"`
	Default         bool   `json:"default,omitempty"`
	Forced          bool   `json:"forced,omitempty"`
	HearingImpaired bool   `json:"hearing_impaired,omitempty"`
	VisualImpaired  bool   `json:"visual_impaired,omitempty"`
	Commentary      bool   `json:"commentary,omitempty"`
}

// NormalizeProbeTracks keeps audio and subtitle tracks with plausible fields,
// in stream order, one per index and at most MaximumProbeTracks of each kind.
// A field that is not plausible is dropped rather than the track: one odd tag
// must not discard a measured list. Titles are provider-controlled text shown
// on a TV, so they are bounded, single-line and never a link.
func NormalizeProbeTracks(tracks []ProbeTrack) []ProbeTrack {
	if len(tracks) == 0 {
		return nil
	}
	sorted := append([]ProbeTrack(nil), tracks...)
	sort.SliceStable(sorted, func(i, j int) bool { return sorted[i].Index < sorted[j].Index })
	out := make([]ProbeTrack, 0, len(sorted))
	counts := map[string]int{}
	seen := map[int]bool{}
	for _, track := range sorted {
		if track.Index < 0 || track.Index > 1023 || seen[track.Index] ||
			(track.Kind != ProbeTrackAudio && track.Kind != ProbeTrackSubtitle) || counts[track.Kind] >= MaximumProbeTracks {
			continue
		}
		seen[track.Index] = true
		counts[track.Kind]++
		track.Codec = probeToken(strings.ToLower(track.Codec), 32, func(r rune) bool { return r >= 'a' && r <= 'z' || r >= '0' && r <= '9' || r == '_' })
		track.Language = probeToken(strings.ReplaceAll(strings.ToLower(track.Language), "_", "-"), 35,
			func(r rune) bool { return r >= 'a' && r <= 'z' || r >= '0' && r <= '9' || r == '-' })
		track.Title = probeTitle(track.Title)
		out = append(out, track)
	}
	if len(out) == 0 {
		return nil
	}
	return out
}

func probeToken(value string, limit int, allowed func(rune) bool) string {
	value = strings.TrimSpace(value)
	if value == "" || len(value) > limit {
		return ""
	}
	for _, r := range value {
		if !allowed(r) {
			return ""
		}
	}
	return value
}

// A token that reads like a site: "yts.mx", "opensubtitles.org", "www.x". Muxer names
// ("5.1", "Dr. Who", "Latin American") don't have a letter run right after a dot.
var domainLike = regexp.MustCompile(`(?i)[\p{L}\p{N}-]\.[a-z]{2,}(?:$|[^\p{L}])`)

// MaximumProbeTracksJSONBytes bounds the encoded track list (64 + 64 tracks with 64-rune
// titles stay well below it); a completion request has 64 KB.
const MaximumProbeTracksJSONBytes = 48 << 10

func probeTitle(value string) string {
	// Format characters (RLO U+202E, ZWSP U+200B, isolates U+2066-2069) can reorder or hide
	// text on screen; control characters and replacement marks carry nothing.
	value = strings.Join(strings.FieldsFunc(value, func(r rune) bool {
		return unicode.IsSpace(r)
	}), " ")
	value = strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) || r == '\uFFFD' {
			return -1
		}
		return r
	}, value)
	value = strings.Join(strings.Fields(value), " ")
	lower := strings.ToLower(value)
	if strings.Contains(lower, "/") || strings.Contains(lower, "@") || strings.Contains(lower, "www") || domainLike.MatchString(lower) {
		return ""
	}
	if runes := []rune(value); len(runes) > 64 {
		value = strings.TrimSpace(string(runes[:64]))
	}
	return value
}

// FitProbeTracks keeps a normalized list within MaximumProbeTracksJSONBytes: titles go
// first, then the list. Without it a hostile file could make the completion too large to post.
func FitProbeTracks(tracks []ProbeTrack) []ProbeTrack {
	tracks = NormalizeProbeTracks(tracks)
	fits := func(list []ProbeTrack) bool {
		payload, err := json.Marshal(list)
		return err == nil && len(payload) <= MaximumProbeTracksJSONBytes
	}
	if fits(tracks) {
		return tracks
	}
	untitled := make([]ProbeTrack, len(tracks))
	for i, track := range tracks {
		track.Title = ""
		untitled[i] = track
	}
	if fits(untitled) {
		return untitled
	}
	return nil
}
