package main

import (
	"encoding/json"
	"net/http"
	"strings"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

// EpisodeStreamTracks is what the stream probe read from one episode's file:
// its audio and subtitle tracks in stream order, with the container's
// languages, names and flags. Samsung AVPlay reports subtitle tracks with no
// language or name, so a TV can only name them from here or from the file.
// It belongs to the probed stream: a changed stream URL clears it, and it
// expires with the probe's other facts.
type EpisodeStreamTracks struct {
	SpeechTiming *probecontract.SpeechTiming `json:"speech_timing,omitempty"`
	Source       string                      `json:"source"`
	ObservedAt   time.Time                   `json:"observed_at"`
	Tracks       []episodeStreamTrack        `json:"tracks"`
}

// Labels are derived on read. Stored rows and the strict worker contract
// contain only the original ffprobe tokens.
type episodeStreamTrack struct {
	probecontract.ProbeTrack
	CodecLabel string `json:"codec_label,omitempty"`
}

type storedEpisodeStreamTracks struct {
	SpeechTiming *probecontract.SpeechTiming `json:"speech_timing,omitempty"`
	Source       string                      `json:"source"`
	ObservedAt   time.Time                   `json:"observed_at"`
	Tracks       []probecontract.ProbeTrack  `json:"tracks"`
}

var episodeCodecLabels = map[string]string{
	"ac3": "Dolby Digital", "eac3": "Dolby Digital Plus", "truehd": "Dolby TrueHD",
	"aac": "AAC", "dts": "DTS", "flac": "FLAC", "opus": "Opus", "mp3": "MP3",
	"vorbis": "Vorbis", "subrip": "SubRip", "ass": "ASS", "ssa": "SSA", "webvtt": "WebVTT",
	"hdmv_pgs_subtitle": "PGS", "dvd_subtitle": "VobSub", "dvb_subtitle": "DVB subtitles",
}

// 64 audio + 64 subtitle tracks with 64-rune titles stay well under this.
const maximumEpisodeStreamTracksJSONBytes = 48 << 10

func episodeStreamTracksJSON(result *probecontract.ProbeResult, observedAt time.Time) any {
	tracks := probecontract.NormalizeProbeTracks(result.Tracks)
	if len(tracks) == 0 {
		return nil
	}
	stored := storedEpisodeStreamTracks{Source: TechnicalInfoSourceFFprobe, ObservedAt: observedAt.UTC().Truncate(time.Millisecond),
		Tracks: tracks, SpeechTiming: probecontract.ValidSpeechTiming(result.SpeechTiming, tracks)}
	payload, err := json.Marshal(stored)
	if len(payload) > maximumEpisodeStreamTracksJSONBytes && stored.SpeechTiming != nil {
		stored.SpeechTiming = nil
		payload, err = json.Marshal(stored)
	}
	if err != nil || len(payload) > maximumEpisodeStreamTracksJSONBytes {
		return nil
	}
	return string(payload)
}

// parseEpisodeStreamTracks returns the stored list while it is current, or nil.
func parseEpisodeStreamTracks(raw string, now time.Time) *EpisodeStreamTracks {
	raw = strings.TrimSpace(raw)
	if raw == "" || len(raw) > maximumEpisodeStreamTracksJSONBytes {
		return nil
	}
	var stored storedEpisodeStreamTracks
	if err := json.Unmarshal([]byte(raw), &stored); err != nil || stored.Source != TechnicalInfoSourceFFprobe ||
		stored.ObservedAt.IsZero() || !now.Before(stored.ObservedAt.Add(streamProbeFreshFor)) {
		return nil
	}
	stored.Tracks = probecontract.NormalizeProbeTracks(stored.Tracks)
	if len(stored.Tracks) == 0 {
		return nil
	}
	out := &EpisodeStreamTracks{Source: stored.Source, ObservedAt: stored.ObservedAt,
		SpeechTiming: probecontract.ValidSpeechTiming(stored.SpeechTiming, stored.Tracks)}
	for _, track := range stored.Tracks {
		track.Language = normalizeTrackLanguage(track.Language)
		out.Tracks = append(out.Tracks, episodeStreamTrack{ProbeTrack: track, CodecLabel: episodeCodecLabels[track.Codec]})
	}
	return out
}

// episodeStreamTracks serves one episode's probed tracks (GET /v1/media/{episode}/tracks).
// They are left out of episode lists, where a season of 53-track files would add hundreds of KB.
func (s *Service) episodeStreamTracks(w http.ResponseWriter, r *http.Request, id string) {
	episode, err := s.store.EpisodeByID(r.Context(), strings.TrimSpace(id))
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	if episode == nil {
		writeErrorMessage(w, http.StatusNotFound, "episode not found")
		return
	}
	writeJSON(w, http.StatusOK, struct {
		MediaID      string               `json:"media_id"`
		StreamTracks *EpisodeStreamTracks `json:"stream_tracks,omitempty"`
	}{MediaID: episode.ID, StreamTracks: episode.StreamTracks})
}
