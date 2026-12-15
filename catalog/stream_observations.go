package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"

	dbmigrations "openiptv/server/iptv-catalog/migrations"
)

const streamObservationMaxAge = 90 * 24 * time.Hour

var (
	errInvalidStreamObservation  = errors.New("invalid stream observation batch")
	errStreamObservationConflict = errors.New("stream observation event ID already has different content")
	streamObservationUUID        = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
)

// The schema uses SQL shared by PostgreSQL and the SQLite test harness.
var streamObservationSchemaSQL = func() string {
	value, err := dbmigrations.Files.ReadFile("postgres/main/000019_stream_observations.up.sql")
	if err != nil {
		panic(err)
	}
	return string(value)
}()

// URLs are private account data. They are never labels in a public metrics endpoint,
// fetched by the server, or included in validation/database error responses.
type StreamObservation struct {
	EventID        string `json:"event_id"`
	SessionID      string `json:"session_id"`
	RequestID      string `json:"request_id"`
	InstallationID string `json:"installation_id"`
	ProviderID     string `json:"provider_id"`
	ProviderName   string `json:"provider_name"`
	MediaID        string `json:"media_id"`
	Title          string `json:"title"`
	ContentType    string `json:"content_type"`
	PlaybackKind   string `json:"playback_kind"`
	NetworkType    string `json:"network_type"`
	RequestKind    string `json:"request_kind"`
	StreamURL      string `json:"stream_url"`
	RequestURL     string `json:"request_url"`
	ResolvedURL    string `json:"resolved_url"`
	ObservedAt     int64  `json:"observed_at"`
	DurationMS     int64  `json:"duration_ms"`
	TTFBMS         *int64 `json:"ttfb_ms"`
	BytesRead      int64  `json:"bytes_read"`
	ReadDurationUS int64  `json:"read_duration_us"`
	HTTPStatus     int    `json:"http_status"`
	Outcome        string `json:"outcome"`
	ErrorCode      string `json:"error_code"`
	AppVersion     string `json:"app_version"`
}

type streamObservationBatch struct {
	SchemaVersion int                 `json:"schema_version"`
	Observations  []StreamObservation `json:"observations"`
}

func streamUpstreamOrigin(raw string) (string, bool) {
	if len(raw) < 8 || len(raw) > 8192 || strings.ContainsAny(raw, "\r\n\t\\") {
		return "", false
	}
	u, err := url.Parse(raw)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Hostname() == "" || u.Fragment != "" {
		return "", false
	}
	if port := u.Port(); port != "" {
		n, err := strconv.Atoi(port)
		if err != nil || n < 1 || n > 65535 {
			return "", false
		}
	}
	// The origin never includes userinfo, paths or queries.
	return u.Scheme + "://" + strings.ToLower(u.Host), true
}

func (o StreamObservation) validate(now time.Time) bool {
	for _, id := range []string{o.EventID, o.SessionID, o.RequestID, o.InstallationID} {
		if !streamObservationUUID.MatchString(id) {
			return false
		}
	}
	for _, field := range []struct {
		value   string
		maximum int
	}{{o.ProviderID, 128}, {o.ProviderName, 512}, {o.MediaID, 512}, {o.Title, 2048}, {o.AppVersion, 64}} {
		if len(field.value) > field.maximum || strings.ContainsAny(field.value, "\x00\r\n") {
			return false
		}
	}
	if o.ProviderID == "" || o.AppVersion == "" {
		return false
	}
	if !oneOf(o.ContentType, "LIVE", "MOVIE", "EPISODE", "UNKNOWN") ||
		!oneOf(o.PlaybackKind, "playback", "preview", "multiview") ||
		!oneOf(o.NetworkType, "wifi", "ethernet", "cellular", "other", "offline", "unknown") ||
		!oneOf(o.RequestKind, "manifest", "media") ||
		!oneOf(o.Outcome, "partial", "completed", "cancelled", "error") {
		return false
	}
	// OFF_AIR: a live URL answered with the provider's off-air placeholder.
	if (o.Outcome == "error" && !oneOf(o.ErrorCode, "IO", "TIMEOUT", "HTTP", "DNS", "CONNECTION", "OTHER", "OFF_AIR")) ||
		(o.Outcome != "error" && o.ErrorCode != "") {
		return false
	}
	for _, raw := range []string{o.StreamURL, o.RequestURL} {
		if _, ok := streamUpstreamOrigin(raw); !ok {
			return false
		}
	}
	if o.ResolvedURL != "" {
		if _, ok := streamUpstreamOrigin(o.ResolvedURL); !ok {
			return false
		}
	}
	if o.ObservedAt < now.Add(-streamObservationMaxAge).UnixMilli() || o.ObservedAt > now.Add(10*time.Minute).UnixMilli() {
		return false
	}
	const dayMS int64 = 24 * 60 * 60 * 1000
	return o.DurationMS >= 0 && o.DurationMS <= dayMS && o.BytesRead >= 0 && o.BytesRead <= 1<<40 &&
		o.ReadDurationUS >= 0 && o.ReadDurationUS <= dayMS*1000 &&
		(o.TTFBMS == nil || (*o.TTFBMS >= 0 && *o.TTFBMS <= dayMS)) &&
		(o.HTTPStatus == 0 || (o.HTTPStatus >= 100 && o.HTTPStatus <= 599))
}

func oneOf(value string, values ...string) bool {
	for _, candidate := range values {
		if value == candidate {
			return true
		}
	}
	return false
}

func (s *Store) RecordStreamObservations(ctx context.Context, scope AccountScope, batch streamObservationBatch, now time.Time) ([]string, error) {
	if validateAccountScope(scope) != nil || batch.SchemaVersion != 1 || len(batch.Observations) < 1 || len(batch.Observations) > 25 {
		return nil, errInvalidStreamObservation
	}
	seen := make(map[string]bool)
	for _, o := range batch.Observations {
		if !o.validate(now) || seen[o.EventID] {
			return nil, errInvalidStreamObservation
		}
		seen[o.EventID] = true
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	ids := make([]string, 0, len(batch.Observations))
	inserted := make([]StreamObservation, 0, len(batch.Observations))
	for _, o := range batch.Observations {
		payload, err := json.Marshal(o)
		if err != nil {
			return nil, err
		}
		hash := sha256.Sum256(payload)
		digest := hex.EncodeToString(hash[:])
		raw := o.ResolvedURL
		if raw == "" {
			raw = o.RequestURL
		}
		origin, _ := streamUpstreamOrigin(raw)
		streamHash := sha256.Sum256([]byte(o.StreamURL))
		// Preserve the original retry/stream hashes, including for pre-redaction
		// rows. Only the stored payload changes; credentials are never persisted.
		o = redactStreamObservation(o)
		payload, err = json.Marshal(o)
		if err != nil {
			return nil, err
		}
		result, err := tx.ExecContext(ctx, `INSERT INTO stream_observations(
			subject_id, profile_id, event_id, observed_at, received_at, installation_id,
			provider_id, provider_name, upstream_origin, content_type, playback_kind, network_type,
			request_kind, request_id, session_id, stream_key, outcome, ttfb_ms, bytes_read, read_duration_us, payload, payload_hash
		) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(subject_id, profile_id, event_id) DO NOTHING`,
			scope.Subject, scope.ProfileID, o.EventID, o.ObservedAt, now.UnixMilli(), o.InstallationID,
			o.ProviderID, o.ProviderName, origin, o.ContentType, o.PlaybackKind, o.NetworkType,
			o.RequestKind, o.RequestID, o.SessionID, hex.EncodeToString(streamHash[:]), o.Outcome, o.TTFBMS, o.BytesRead, o.ReadDurationUS, string(payload), digest)
		if err != nil {
			return nil, err
		}
		count, err := result.RowsAffected()
		if err != nil {
			return nil, err
		}
		if count == 0 {
			var prior string
			if err := tx.QueryRowContext(ctx, `SELECT payload_hash FROM stream_observations WHERE subject_id=? AND profile_id=? AND event_id=?`, scope.Subject, scope.ProfileID, o.EventID).Scan(&prior); err != nil {
				return nil, err
			}
			if prior != digest {
				return nil, errStreamObservationConflict
			}
		} else {
			inserted = append(inserted, o)
		}
		ids = append(ids, o.EventID)
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	// Replays were applied when first accepted.
	s.recordLiveAirSignals(ctx, inserted, now)
	return ids, nil
}

func (s *Service) accountStreamObservationsPost(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	var batch streamObservationBatch
	if err := decodeStrictInteractionJSON(w, r, &batch, 1<<20); err != nil {
		// Parser errors can echo secret-bearing input, including unknown JSON keys.
		status := http.StatusBadRequest
		var oversized *http.MaxBytesError
		if errors.As(err, &oversized) {
			status = http.StatusRequestEntityTooLarge
		}
		if errors.Is(err, errInteractionMediaType) {
			status = http.StatusUnsupportedMediaType
		}
		writeErrorMessage(w, status, "invalid stream observation batch")
		return
	}
	ids, err := s.store.RecordStreamObservations(r.Context(), scope, batch, time.Now().UTC())
	if err != nil {
		switch {
		case errors.Is(err, errInvalidStreamObservation):
			writeErrorMessage(w, 400, errInvalidStreamObservation.Error())
		case errors.Is(err, errStreamObservationConflict):
			writeErrorMessage(w, 409, errStreamObservationConflict.Error())
		default:
			writeErrorMessage(w, 503, "stream observations are temporarily unavailable")
		}
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"schema_version": 1, "accepted_event_ids": ids})
}

// History uses a stable (observed_at,event_id) cursor. Clients keep the same
// since/until bounds when following next_after; full URLs stay account-private.
func (s *Service) accountStreamObservationsGet(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	from, until, err := streamObservationBounds(r, time.Now().UTC())
	limit, limitErr := strictLimitQuery(r, "limit", 100, 500)
	after := r.URL.Query().Get("after")
	var cursorErr error
	if len(r.URL.Query()["after"]) > 1 {
		err = errInvalidStreamObservation
	}
	afterTime, afterID := int64(0), ""
	if after != "" {
		parts := strings.SplitN(after, ":", 2)
		if len(parts) != 2 {
			err = errInvalidStreamObservation
		} else {
			afterTime, cursorErr = strconv.ParseInt(parts[0], 10, 64)
			afterID = parts[1]
			if afterTime < 0 || !streamObservationUUID.MatchString(afterID) {
				err = errInvalidStreamObservation
			}
		}
	}
	if err != nil || limitErr != nil || cursorErr != nil {
		writeErrorMessage(w, 400, "invalid stream observation query")
		return
	}
	rows, err := s.store.db.QueryContext(r.Context(), `SELECT payload, received_at FROM stream_observations
		WHERE subject_id=? AND profile_id=? AND observed_at>=? AND observed_at<?
		AND (observed_at>? OR (observed_at=? AND event_id>?))
		ORDER BY observed_at, event_id LIMIT ?`, scope.Subject, scope.ProfileID, from, until, afterTime, afterTime, afterID, limit+1)
	if err != nil {
		writeErrorMessage(w, 503, "stream observations are temporarily unavailable")
		return
	}
	defer rows.Close()
	type record struct {
		StreamObservation
		ReceivedAt int64    `json:"received_at"`
		SpeedBPS   *float64 `json:"speed_bps"`
	}
	items := make([]record, 0, limit)
	next := ""
	for rows.Next() {
		var payload string
		var item record
		if err := rows.Scan(&payload, &item.ReceivedAt); err != nil {
			writeErrorMessage(w, 503, "stream observations are temporarily unavailable")
			return
		}
		if err := json.Unmarshal([]byte(payload), &item.StreamObservation); err != nil {
			writeErrorMessage(w, 503, "stream observations are temporarily unavailable")
			return
		}
		// Protect history reads while the bounded legacy backfill is catching up.
		item.StreamObservation = redactStreamObservation(item.StreamObservation)
		if len(items) == limit {
			last := items[len(items)-1]
			next = strconv.FormatInt(last.ObservedAt, 10) + ":" + last.EventID
			break
		}
		if item.BytesRead > 0 && item.ReadDurationUS > 0 {
			speed := float64(item.BytesRead) * 8_000_000 / float64(item.ReadDurationUS)
			item.SpeedBPS = &speed
		}
		items = append(items, item)
	}
	if rows.Err() != nil {
		writeErrorMessage(w, 503, "stream observations are temporarily unavailable")
		return
	}
	writeJSON(w, 200, map[string]any{"observations": items, "next_after": next, "since": from, "until": until})
}

func streamObservationBounds(r *http.Request, now time.Time) (int64, int64, error) {
	from, until := now.Add(-24*time.Hour).UnixMilli(), now.UnixMilli()+1
	for key, target := range map[string]*int64{"since": &from, "until": &until} {
		if values, exists := r.URL.Query()[key]; exists {
			if len(values) != 1 {
				return 0, 0, errInvalidStreamObservation
			}
			value, err := strconv.ParseInt(values[0], 10, 64)
			if err != nil {
				return 0, 0, errInvalidStreamObservation
			}
			*target = value
		}
	}
	if from < 0 || until <= from || until-from > streamObservationMaxAge.Milliseconds() || until > now.Add(10*time.Minute).UnixMilli() {
		return 0, 0, errInvalidStreamObservation
	}
	return from, until, nil
}

// Aggregate-only admin view. Never expose full URLs, subjects or installations.
func (s *Service) adminStreamObservationSummary(w http.ResponseWriter, r *http.Request) {
	from, until, err := streamObservationBounds(r, time.Now().UTC())
	limit, limitErr := strictLimitQuery(r, "limit", 100, 1000)
	group := r.URL.Query().Get("group_by")
	if group == "" {
		group = "upstream"
	}
	column, valid := map[string]string{"upstream": "upstream_origin", "provider": "provider_id", "stream": "stream_key"}[group]
	bucket := int64(86_400_000)
	if raw := r.URL.Query().Get("bucket"); raw == "hour" {
		bucket = 3_600_000
	} else if raw != "" && raw != "day" {
		valid = false
	}
	if err != nil || limitErr != nil || !valid {
		writeErrorMessage(w, 400, "invalid stream observation query")
		return
	}
	label := "''"
	if group == "provider" {
		label = "MAX(provider_name)"
	}
	rows, err := s.store.db.QueryContext(r.Context(), `SELECT (observed_at / ?) * ? AS bucket, `+column+`,`+label+`,
        content_type,playback_kind,network_type,request_kind,COUNT(*),COUNT(DISTINCT request_id),COUNT(DISTINCT stream_key),
        COUNT(ttfb_ms),AVG(CAST(ttfb_ms AS DOUBLE PRECISION)),MAX(ttfb_ms),SUM(bytes_read),SUM(read_duration_us),
        SUM(CASE WHEN outcome='error' THEN 1 ELSE 0 END),SUM(CASE WHEN outcome='cancelled' THEN 1 ELSE 0 END)
        FROM stream_observations WHERE observed_at>=? AND observed_at<?
        GROUP BY bucket,`+column+`,content_type,playback_kind,network_type,request_kind
        ORDER BY bucket DESC,`+column+`,content_type,playback_kind,network_type,request_kind LIMIT ?`, bucket, bucket, from, until, limit+1)
	if err != nil {
		writeErrorMessage(w, 503, "stream observations are temporarily unavailable")
		return
	}
	defer rows.Close()
	type summary struct {
		BucketAt       int64    `json:"bucket_at"`
		Group          string   `json:"group"`
		ProviderName   string   `json:"provider_name,omitempty"`
		ContentType    string   `json:"content_type"`
		PlaybackKind   string   `json:"playback_kind"`
		NetworkType    string   `json:"network_type"`
		RequestKind    string   `json:"request_kind"`
		Samples        int64    `json:"samples"`
		Requests       int64    `json:"requests"`
		Streams        int64    `json:"streams"`
		LatencySamples int64    `json:"latency_samples"`
		AvgTTFBMS      *float64 `json:"avg_ttfb_ms"`
		MaxTTFBMS      *int64   `json:"max_ttfb_ms"`
		BytesRead      int64    `json:"bytes_read"`
		ReadDurationUS int64    `json:"read_duration_us"`
		SpeedBPS       *float64 `json:"speed_bps"`
		Errors         int64    `json:"errors"`
		Cancelled      int64    `json:"cancelled"`
	}
	items := make([]summary, 0, limit)
	truncated := false
	for rows.Next() {
		if len(items) == limit {
			truncated = true
			break
		}
		var item summary
		if err := rows.Scan(&item.BucketAt, &item.Group, &item.ProviderName, &item.ContentType, &item.PlaybackKind, &item.NetworkType,
			&item.RequestKind, &item.Samples, &item.Requests, &item.Streams, &item.LatencySamples, &item.AvgTTFBMS,
			&item.MaxTTFBMS, &item.BytesRead, &item.ReadDurationUS, &item.Errors, &item.Cancelled); err != nil {
			writeErrorMessage(w, 503, "stream observations are temporarily unavailable")
			return
		}
		if item.BytesRead > 0 && item.ReadDurationUS > 0 {
			speed := float64(item.BytesRead) * 8_000_000 / float64(item.ReadDurationUS)
			item.SpeedBPS = &speed
		}
		items = append(items, item)
	}
	if rows.Err() != nil {
		writeErrorMessage(w, 503, "stream observations are temporarily unavailable")
		return
	}
	writeJSON(w, 200, map[string]any{"items": items, "since": from, "until": until, "group_by": group, "bucket_ms": bucket, "truncated": truncated})
}

// Telemetry is platform account data, independent of catalog entitlement or
// provider runtime. It cannot grant catalog access or fetch submitted URLs.
func (s *Service) streamObservationAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		setPrivateNoStore(w)
		if _, supplied := r.URL.Query()["profile_id"]; supplied {
			writeErrorMessage(w, http.StatusBadRequest, "profile_id must not be supplied")
			return
		}
		token, ok := strictBearerCredential(r)
		if !ok || s.accountVerifier == nil {
			writeBearerUnauthorized(w)
			return
		}
		claims, err := s.accountVerifier.Verify(r.Context(), token)
		if err != nil {
			writeCatalogVerificationError(w, r, err)
			return
		}
		scope, err := s.resolveViewerScope(r, claims.Subject)
		if err != nil {
			writeViewerProfileError(w, err)
			return
		}
		next(w, r.WithContext(context.WithValue(r.Context(), accountScopeContextKey{}, scope)))
	}
}
