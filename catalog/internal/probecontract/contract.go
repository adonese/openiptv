// Package probecontract contains the private, Tailscale-only contract shared
// by the catalog and its remote stream-probe worker. Playback URLs and headers
// exist only in claim responses and are never workflow inputs or results.
package probecontract

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"time"
)

const tokenContext = "openiptv-stream-probe-worker-v1"

// DeriveToken creates a purpose-specific worker credential. The derived value
// cannot be used as, or reversed into, the catalog administrator credential.
func DeriveToken(adminToken string) string {
	mac := hmac.New(sha256.New, []byte(adminToken))
	_, _ = mac.Write([]byte(tokenContext))
	return hex.EncodeToString(mac.Sum(nil))
}

type ClaimRequest struct {
	WorkerID     string `json:"worker_id"`
	Limit        int    `json:"limit"`
	LeaseSeconds int    `json:"lease_seconds"`
}

type Job struct {
	EpisodeID  string            `json:"episode_id"`
	SeriesID   string            `json:"series_id"`
	LeaseToken string            `json:"lease_token"`
	StreamURL  string            `json:"stream_url"`
	Headers    map[string]string `json:"headers,omitempty"`
	Attempt    int               `json:"attempt"`
}

type ClaimResponse struct {
	Jobs []Job `json:"jobs"`
}

type WarmResponse struct {
	WindowOpen bool `json:"window_open"`
	Busy       bool `json:"busy,omitempty"`
	Attempted  int  `json:"attempted"`
	Refreshed  int  `json:"refreshed"`
	Failed     int  `json:"failed"`
}

// RunUntil is set only by an operator-started, bounded movie-only workflow.
// It never changes the automatic window or permits video stream probes.
type MovieWarmRequest struct {
	RunUntil time.Time `json:"run_until,omitzero"`
}

type ProbeResult struct {
	Width        int      `json:"width,omitempty"`
	Height       int      `json:"height,omitempty"`
	FrameRateFPS *float64 `json:"frame_rate_fps,omitempty"`
	SizeBytes    *int64   `json:"size_bytes,omitempty"`
	// Tracks are the file's audio and subtitle streams (NormalizeProbeTracks).
	// A catalog that predates them rejects the field, so the catalog deploys first.
	Tracks []ProbeTrack `json:"tracks,omitempty"`
	// SpeechTiming is a bounded, best-effort audio speech-activity reference
	// captured only when the file lacks a usable full text subtitle track.
	// A catalog that predates it rejects the field, so the catalog deploys first.
	SpeechTiming *SpeechTiming `json:"speech_timing,omitempty"`
}

type CompletionRequest struct {
	EpisodeID  string       `json:"episode_id"`
	LeaseToken string       `json:"lease_token"`
	Result     *ProbeResult `json:"result,omitempty"`
	ErrorCode  string       `json:"error_code,omitempty"`
}

type CompletionResponse struct {
	Accepted bool `json:"accepted"`
}
