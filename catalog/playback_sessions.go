package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
)

// Playback sessions answer "how long did the viewer wait for the picture, and
// how often did it stall?" One record per playback attempt, sent by the player
// when the attempt ends. They hold no URLs or titles.

const (
	playbackSessionMaxAge      = 90 * 24 * time.Hour
	playbackSessionMaxSpanMS   = int64(7 * 24 * time.Hour / time.Millisecond)
	playbackSessionSummaryRows = 50_000
)

var (
	errInvalidPlaybackSession  = errors.New("invalid playback session batch")
	errPlaybackSessionConflict = errors.New("playback session event ID already has different content")
	playbackSessionContainer   = regexp.MustCompile(`^[a-z0-9]{0,8}$`)
	playbackSessionErrorCode   = regexp.MustCompile(`^[A-Za-z0-9_.:-]{0,128}$`)
)

type PlaybackSession struct {
	EventID        string `json:"event_id"`
	SessionID      string `json:"session_id"`
	InstallationID string `json:"installation_id"`
	MediaID        string `json:"media_id"`
	ContentType    string `json:"content_type"`
	StartKind      string `json:"start_kind"`
	Container      string `json:"container"`
	NetworkType    string `json:"network_type"`
	// started: a first frame was shown (an error may still have ended it later).
	// abandoned: the viewer left before the first frame. failed: an error came first.
	Outcome     string `json:"outcome"`
	ErrorCode   string `json:"error_code"`
	RequestedAt int64  `json:"requested_at"`
	EndedAt     int64  `json:"ended_at"`
	// Both measured from the request: when the player started loading, and when
	// the first frame was rendered.
	PrepareMS      *int64 `json:"prepare_ms"`
	FirstFrameMS   *int64 `json:"first_frame_ms"`
	PlayedMS       int64  `json:"played_ms"`
	StallCount     int64  `json:"stall_count"`
	StallMS        int64  `json:"stall_ms"`
	LongestStallMS int64  `json:"longest_stall_ms"`
	SeekWaitCount  int64  `json:"seek_wait_count"`
	SeekWaitMS     int64  `json:"seek_wait_ms"`
	AppVersion     string `json:"app_version"`
}

type playbackSessionBatch struct {
	SchemaVersion int               `json:"schema_version"`
	Sessions      []PlaybackSession `json:"sessions"`
}

func (p PlaybackSession) validate(now time.Time) bool {
	for _, id := range []string{p.EventID, p.SessionID, p.InstallationID} {
		if !streamObservationUUID.MatchString(id) {
			return false
		}
	}
	if p.MediaID == "" || len(p.MediaID) > 512 || strings.ContainsAny(p.MediaID, "\x00\r\n") ||
		p.AppVersion == "" || len(p.AppVersion) > 64 || strings.ContainsAny(p.AppVersion, "\x00\r\n") {
		return false
	}
	if !oneOf(p.ContentType, "LIVE", "MOVIE", "EPISODE", "UNKNOWN") ||
		!oneOf(p.StartKind, "resume", "beginning", "next_episode", "live") ||
		!oneOf(p.NetworkType, "wifi", "ethernet", "cellular", "other", "offline", "unknown") ||
		!playbackSessionContainer.MatchString(p.Container) || !playbackSessionErrorCode.MatchString(p.ErrorCode) {
		return false
	}
	switch p.Outcome {
	case "started":
		if p.FirstFrameMS == nil {
			return false
		}
	case "abandoned":
		if p.FirstFrameMS != nil || p.ErrorCode != "" {
			return false
		}
	case "failed":
		if p.FirstFrameMS != nil || p.ErrorCode == "" {
			return false
		}
	default:
		return false
	}
	if p.RequestedAt < now.Add(-playbackSessionMaxAge).UnixMilli() || p.EndedAt > now.Add(10*time.Minute).UnixMilli() ||
		p.EndedAt < p.RequestedAt || p.EndedAt-p.RequestedAt > playbackSessionMaxSpanMS {
		return false
	}
	for _, value := range []*int64{p.PrepareMS, p.FirstFrameMS} {
		if value != nil && (*value < 0 || *value > playbackSessionMaxSpanMS) {
			return false
		}
	}
	for _, value := range []int64{p.PlayedMS, p.StallMS, p.SeekWaitMS} {
		if value < 0 || value > playbackSessionMaxSpanMS {
			return false
		}
	}
	return p.StallCount >= 0 && p.StallCount <= 100_000 && p.SeekWaitCount >= 0 && p.SeekWaitCount <= 100_000 &&
		p.LongestStallMS >= 0 && p.LongestStallMS <= p.StallMS &&
		(p.StallCount > 0 || p.StallMS == 0) && (p.SeekWaitCount > 0 || p.SeekWaitMS == 0)
}

func (s *Store) RecordPlaybackSessions(ctx context.Context, scope AccountScope, batch playbackSessionBatch, now time.Time) ([]string, error) {
	if validateAccountScope(scope) != nil || batch.SchemaVersion != 1 || len(batch.Sessions) < 1 || len(batch.Sessions) > 25 {
		return nil, errInvalidPlaybackSession
	}
	seen := make(map[string]bool)
	for _, p := range batch.Sessions {
		if !p.validate(now) || seen[p.EventID] {
			return nil, errInvalidPlaybackSession
		}
		seen[p.EventID] = true
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	ids := make([]string, 0, len(batch.Sessions))
	for _, p := range batch.Sessions {
		payload, err := json.Marshal(p)
		if err != nil {
			return nil, err
		}
		hash := sha256.Sum256(payload)
		digest := hex.EncodeToString(hash[:])
		result, err := tx.ExecContext(ctx, `INSERT INTO playback_sessions(
			subject_id, profile_id, event_id, session_id, installation_id, media_id, content_type, start_kind,
			container, network_type, outcome, error_code, requested_at, ended_at, received_at, prepare_ms,
			first_frame_ms, played_ms, stall_count, stall_ms, longest_stall_ms, seek_wait_count, seek_wait_ms,
			app_version, payload_hash
		) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(subject_id, profile_id, event_id) DO NOTHING`,
			scope.Subject, scope.ProfileID, p.EventID, p.SessionID, p.InstallationID, p.MediaID, p.ContentType, p.StartKind,
			p.Container, p.NetworkType, p.Outcome, p.ErrorCode, p.RequestedAt, p.EndedAt, now.UnixMilli(), p.PrepareMS,
			p.FirstFrameMS, p.PlayedMS, p.StallCount, p.StallMS, p.LongestStallMS, p.SeekWaitCount, p.SeekWaitMS,
			p.AppVersion, digest)
		if err != nil {
			return nil, err
		}
		count, err := result.RowsAffected()
		if err != nil {
			return nil, err
		}
		if count == 0 {
			var prior string
			if err := tx.QueryRowContext(ctx, `SELECT payload_hash FROM playback_sessions WHERE subject_id=? AND profile_id=? AND event_id=?`,
				scope.Subject, scope.ProfileID, p.EventID).Scan(&prior); err != nil {
				return nil, err
			}
			if prior != digest {
				return nil, errPlaybackSessionConflict
			}
		}
		ids = append(ids, p.EventID)
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return ids, nil
}

func (s *Service) accountPlaybackSessionsPost(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	var batch playbackSessionBatch
	if err := decodeStrictInteractionJSON(w, r, &batch, 1<<20); err != nil {
		status := http.StatusBadRequest
		var oversized *http.MaxBytesError
		if errors.As(err, &oversized) {
			status = http.StatusRequestEntityTooLarge
		}
		if errors.Is(err, errInteractionMediaType) {
			status = http.StatusUnsupportedMediaType
		}
		writeErrorMessage(w, status, errInvalidPlaybackSession.Error())
		return
	}
	ids, err := s.store.RecordPlaybackSessions(r.Context(), scope, batch, time.Now().UTC())
	if err != nil {
		switch {
		case errors.Is(err, errInvalidPlaybackSession):
			writeErrorMessage(w, 400, errInvalidPlaybackSession.Error())
		case errors.Is(err, errPlaybackSessionConflict):
			writeErrorMessage(w, 409, errPlaybackSessionConflict.Error())
		default:
			writeErrorMessage(w, 503, "playback sessions are temporarily unavailable")
		}
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"schema_version": 1, "accepted_event_ids": ids})
}

type playbackSessionPercentiles struct {
	Samples int    `json:"samples"`
	P50     *int64 `json:"p50"`
	P90     *int64 `json:"p90"`
	Max     *int64 `json:"max"`
}

type playbackSessionSummary struct {
	Group               string                     `json:"group"`
	Sessions            int64                      `json:"sessions"`
	Started             int64                      `json:"started"`
	Abandoned           int64                      `json:"abandoned"`
	Failed              int64                      `json:"failed"`
	EndedByError        int64                      `json:"ended_by_error"`
	FirstFrameMS        playbackSessionPercentiles `json:"first_frame_ms"`
	PrepareMS           playbackSessionPercentiles `json:"prepare_ms"`
	PlayedHours         float64                    `json:"played_hours"`
	Stalls              int64                      `json:"stalls"`
	StallSeconds        float64                    `json:"stall_seconds"`
	StallsPerHour       *float64                   `json:"stalls_per_hour"`
	StallSecondsPerHour *float64                   `json:"stall_seconds_per_hour"`
	LongestStallMS      int64                      `json:"longest_stall_ms"`
	SessionsWithStalls  int64                      `json:"sessions_with_stalls"`
	SeekWaits           int64                      `json:"seek_waits"`
	AvgSeekWaitMS       *int64                     `json:"avg_seek_wait_ms"`

	firstFrames, prepares []int64
	playedMS, stallMS     int64
	seekWaitMS            int64
}

func newPlaybackSessionPercentiles(values []int64) playbackSessionPercentiles {
	result := playbackSessionPercentiles{Samples: len(values)}
	if len(values) == 0 {
		return result
	}
	sort.Slice(values, func(i, j int) bool { return values[i] < values[j] })
	rank := func(q float64) *int64 {
		index := int(q*float64(len(values)) + 0.999999)
		if index < 1 {
			index = 1
		}
		if index > len(values) {
			index = len(values)
		}
		value := values[index-1]
		return &value
	}
	result.P50, result.P90 = rank(0.5), rank(0.9)
	maximum := values[len(values)-1]
	result.Max = &maximum
	return result
}

// Aggregate-only admin view: no media, subjects or installations. group_by is
// start_kind (default: content type and how playback started), container,
// app_version, day or all.
func (s *Service) adminPlaybackSessionSummary(w http.ResponseWriter, r *http.Request) {
	days := 7
	valid := true
	if raw := r.URL.Query().Get("days"); raw != "" {
		parsed, err := strconv.Atoi(raw)
		if err != nil || parsed < 1 || parsed > 90 {
			valid = false
		}
		days = parsed
	}
	group := r.URL.Query().Get("group_by")
	if group == "" {
		group = "start_kind"
	}
	if !oneOf(group, "start_kind", "container", "app_version", "day", "all") {
		valid = false
	}
	if !valid {
		writeErrorMessage(w, 400, "invalid playback session query")
		return
	}
	now := time.Now().UTC()
	from := now.Add(-time.Duration(days) * 24 * time.Hour).UnixMilli()
	rows, err := s.store.db.QueryContext(r.Context(), `SELECT content_type,start_kind,container,app_version,outcome,error_code,
		requested_at,prepare_ms,first_frame_ms,played_ms,stall_count,stall_ms,longest_stall_ms,seek_wait_count,seek_wait_ms
		FROM playback_sessions WHERE requested_at>=? ORDER BY requested_at DESC LIMIT ?`, from, playbackSessionSummaryRows+1)
	if err != nil {
		writeErrorMessage(w, 503, "playback sessions are temporarily unavailable")
		return
	}
	defer rows.Close()
	groups := map[string]*playbackSessionSummary{}
	var order []string
	scanned, truncated := 0, false
	for rows.Next() {
		if scanned == playbackSessionSummaryRows {
			truncated = true
			break
		}
		scanned++
		var contentType, startKind, container, appVersion, outcome, errorCode string
		var requestedAt, playedMS, stallCount, stallMS, longestStallMS, seekWaitCount, seekWaitMS int64
		var prepareMS, firstFrameMS *int64
		if err := rows.Scan(&contentType, &startKind, &container, &appVersion, &outcome, &errorCode, &requestedAt, &prepareMS,
			&firstFrameMS, &playedMS, &stallCount, &stallMS, &longestStallMS, &seekWaitCount, &seekWaitMS); err != nil {
			writeErrorMessage(w, 503, "playback sessions are temporarily unavailable")
			return
		}
		key := "all"
		switch group {
		case "start_kind":
			key = contentType + "/" + startKind
		case "container":
			key = contentType + "/" + container
		case "app_version":
			key = appVersion
		case "day":
			key = time.UnixMilli(requestedAt).UTC().Format("2006-01-02")
		}
		item := groups[key]
		if item == nil {
			item = &playbackSessionSummary{Group: key}
			groups[key] = item
			order = append(order, key)
		}
		item.Sessions++
		switch outcome {
		case "started":
			item.Started++
			if errorCode != "" {
				item.EndedByError++
			}
		case "abandoned":
			item.Abandoned++
		case "failed":
			item.Failed++
		}
		if firstFrameMS != nil {
			item.firstFrames = append(item.firstFrames, *firstFrameMS)
		}
		if prepareMS != nil {
			item.prepares = append(item.prepares, *prepareMS)
		}
		item.playedMS += playedMS
		item.Stalls += stallCount
		item.stallMS += stallMS
		if stallCount > 0 {
			item.SessionsWithStalls++
		}
		item.LongestStallMS = max(item.LongestStallMS, longestStallMS)
		item.SeekWaits += seekWaitCount
		item.seekWaitMS += seekWaitMS
	}
	if rows.Err() != nil {
		writeErrorMessage(w, 503, "playback sessions are temporarily unavailable")
		return
	}
	sort.Strings(order)
	items := make([]playbackSessionSummary, 0, len(order))
	for _, key := range order {
		item := groups[key]
		item.FirstFrameMS = newPlaybackSessionPercentiles(item.firstFrames)
		item.PrepareMS = newPlaybackSessionPercentiles(item.prepares)
		item.PlayedHours = float64(item.playedMS) / 3_600_000
		item.StallSeconds = float64(item.stallMS) / 1000
		if item.PlayedHours > 0 {
			perHour := float64(item.Stalls) / item.PlayedHours
			secondsPerHour := item.StallSeconds / item.PlayedHours
			item.StallsPerHour, item.StallSecondsPerHour = &perHour, &secondsPerHour
		}
		if item.SeekWaits > 0 {
			average := item.seekWaitMS / item.SeekWaits
			item.AvgSeekWaitMS = &average
		}
		items = append(items, *item)
	}
	writeJSON(w, 200, map[string]any{"items": items, "since": from, "until": now.UnixMilli(), "days": days, "group_by": group, "truncated": truncated})
}
