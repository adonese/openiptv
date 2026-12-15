package probecontract

import (
	"encoding/json"
	"errors"
	"regexp"
	"slices"
	"strings"
)

const MaximumSpeechTimingSpans = 256
const MaximumSpeechTimingMS = 24 * 60 * 60 * 1000

// SpeechTiming contains only media-relative speech intervals from the probed audio track.
type SpeechTiming struct {
	TrackIndex int                `json:"track_index"`
	DurationMS int64              `json:"duration_ms"`
	Spans      []SpeechTimingSpan `json:"spans"`
}

type SpeechTimingSpan [2]int64

func (s *SpeechTimingSpan) UnmarshalJSON(data []byte) error {
	var pair []*int64
	if err := json.Unmarshal(data, &pair); err != nil {
		return err
	}
	if len(pair) != 2 || pair[0] == nil || pair[1] == nil {
		return errors.New("speech timing requires a start and end in milliseconds")
	}
	*s = SpeechTimingSpan{*pair[0], *pair[1]}
	return nil
}

var partialSubtitle = regexp.MustCompile(`(?i)\b(forced|commentary|foreign[ -]parts?[ -]only|signs[ -]only|songs[ -]only)\b`)

func HasUsableFullTextSubtitle(tracks []ProbeTrack) bool {
	return slices.ContainsFunc(tracks, func(t ProbeTrack) bool {
		if t.Kind != ProbeTrackSubtitle || t.Forced || t.Commentary || partialSubtitle.MatchString(t.Title) {
			return false
		}
		switch strings.ToLower(t.Codec) {
		case "subrip", "srt", "webvtt", "mov_text", "text":
			return true
		}
		return false
	})
}

func ValidSpeechTiming(timing *SpeechTiming, tracks []ProbeTrack) *SpeechTiming {
	if timing == nil || len(timing.Spans) == 0 || len(timing.Spans) > MaximumSpeechTimingSpans ||
		timing.DurationMS <= 0 || timing.DurationMS > MaximumSpeechTimingMS {
		return nil
	}
	if !slices.ContainsFunc(tracks, func(t ProbeTrack) bool {
		return t.Kind == ProbeTrackAudio && t.Index == timing.TrackIndex && !t.Commentary && !t.VisualImpaired
	}) {
		return nil
	}
	var last int64
	for _, span := range timing.Spans {
		if span[0] < last || span[0] >= span[1] || span[1] > timing.DurationMS {
			return nil
		}
		last = span[1]
	}
	return timing
}
