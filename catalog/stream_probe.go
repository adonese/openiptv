package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"sort"
	"strings"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

const (
	streamProbeStatePending   = "PENDING"
	streamProbeStateLeased    = "LEASED"
	streamProbeStateRetryWait = "RETRY_WAIT"
	streamProbeStateSucceeded = "SUCCEEDED"
	streamProbeStateFailed    = "FAILED"

	streamProbeSearchPriority        = 500
	streamProbeDetailsPriority       = 700
	streamProbeRepresentativeBoost   = 100
	streamProbeMaximumBatchSize      = 16
	streamProbeMaximumAttempts       = 6
	streamProbeFreshFor              = 30 * 24 * time.Hour
	streamProbeRetryBase             = 5 * time.Minute
	streamProbeRetryMaximum          = 6 * time.Hour
	streamProbeFailedRequeueInterval = 24 * time.Hour
)

var (
	ErrStreamProbeJobNotFound   = errors.New("stream probe job not found")
	ErrStreamProbeLeaseLost     = errors.New("stream probe lease was lost")
	ErrStreamProbeSourceChanged = errors.New("stream probe source changed")
	ErrStreamProbeInvalid       = errors.New("invalid stream probe request")
)

// streamProbeSchemaSQL mirrors PostgreSQL migration 000014 for focused SQLite
// store tests. Production schema ownership remains in migrations/postgres.
const streamProbeSchemaSQL = `
ALTER TABLE episodes ADD COLUMN stream_source_hash TEXT NOT NULL DEFAULT ''
	CHECK(length(stream_source_hash) IN (0, 64));
ALTER TABLE technical_info_refresh_queue ADD COLUMN priority INTEGER NOT NULL DEFAULT 0
	CHECK(priority BETWEEN 0 AND 1000);
CREATE TABLE stream_probe_series_requests(
	series_id TEXT PRIMARY KEY,
	source_hash TEXT NOT NULL CHECK(length(source_hash) BETWEEN 1 AND 128),
	requested_at INTEGER NOT NULL,
	FOREIGN KEY(series_id) REFERENCES media(id) ON DELETE CASCADE
);
CREATE TABLE stream_probe_jobs(
	episode_id TEXT PRIMARY KEY,
	series_id TEXT NOT NULL,
	source_hash TEXT NOT NULL CHECK(length(source_hash)=64),
	state TEXT NOT NULL CHECK(state IN ('PENDING','LEASED','RETRY_WAIT','SUCCEEDED','FAILED')),
	priority INTEGER NOT NULL DEFAULT 0 CHECK(priority BETWEEN 0 AND 1000),
	due_at INTEGER NOT NULL,
	lease_token TEXT NOT NULL DEFAULT '' CHECK(length(lease_token)<=128),
	lease_owner TEXT NOT NULL DEFAULT '' CHECK(length(lease_owner)<=128),
	lease_expires_at INTEGER,
	attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count>=0),
	last_error_code TEXT NOT NULL DEFAULT '' CHECK(length(last_error_code)<=64),
	last_attempt_at INTEGER,
	completed_at INTEGER,
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	FOREIGN KEY(episode_id) REFERENCES episodes(id) ON DELETE CASCADE,
	FOREIGN KEY(series_id) REFERENCES media(id) ON DELETE CASCADE
);
CREATE INDEX stream_probe_jobs_ready
	ON stream_probe_jobs(state, due_at, priority DESC, episode_id);
CREATE INDEX stream_probe_jobs_series
	ON stream_probe_jobs(series_id, state, episode_id);
`

const streamProbeDownSQL = `
DROP INDEX IF EXISTS stream_probe_jobs_series;
DROP INDEX IF EXISTS stream_probe_jobs_ready;
DROP TABLE IF EXISTS stream_probe_jobs;
DROP TABLE IF EXISTS stream_probe_series_requests;
ALTER TABLE episodes DROP COLUMN stream_source_hash;
ALTER TABLE technical_info_refresh_queue DROP COLUMN priority;
`

type existingEpisodeProbeInfo struct {
	SourceHash    string
	TechnicalInfo *TechnicalInfo
	Available     bool
}

func streamSourceHash(streamURL string, headers map[string]string) string {
	hash := sha256.New()
	writeHashPart := func(value string) {
		_, _ = fmt.Fprintf(hash, "%d:", len(value))
		_, _ = hash.Write([]byte(value))
	}
	writeHashPart(strings.TrimSpace(streamURL))
	type headerPart struct {
		key   string
		value string
	}
	parts := make([]headerPart, 0, len(headers))
	for key, value := range headers {
		parts = append(parts, headerPart{
			key: strings.ToLower(strings.TrimSpace(key)), value: strings.TrimSpace(value),
		})
	}
	sort.Slice(parts, func(i, j int) bool {
		if parts[i].key == parts[j].key {
			return parts[i].value < parts[j].value
		}
		return parts[i].key < parts[j].key
	})
	for _, part := range parts {
		writeHashPart(part.key)
		writeHashPart(part.value)
	}
	return hex.EncodeToString(hash.Sum(nil))
}

func (s *Store) existingEpisodeProbeInfo(
	ctx context.Context,
	tx *sql.Tx,
	seriesID string,
) (map[string]existingEpisodeProbeInfo, error) {
	rows, err := tx.QueryContext(ctx, `
		SELECT id, stream_source_hash, technical_info_json, available
		FROM episodes WHERE series_id=?
	`, seriesID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := make(map[string]existingEpisodeProbeInfo)
	for rows.Next() {
		var id, sourceHash, raw string
		var available int
		if err := rows.Scan(&id, &sourceHash, &raw, &available); err != nil {
			return nil, err
		}
		info, err := parseTechnicalInfoJSON(raw, time.Time{})
		if err != nil {
			return nil, fmt.Errorf("decode existing episode probe info: %w", err)
		}
		result[id] = existingEpisodeProbeInfo{SourceHash: sourceHash, TechnicalInfo: info, Available: available != 0}
	}
	return result, rows.Err()
}

// RequestSeriesStreamProbes marks search/detail results for eventual full
// episode coverage and promotes their upstream series-info refresh, unless the
// collection was fetched within episodeCacheFreshFor. It is idempotent and
// never performs provider I/O on the caller's request path.
func (s *Store) RequestSeriesStreamProbes(
	ctx context.Context,
	series []Media,
	priority int,
	now time.Time,
) (int64, error) {
	if len(series) == 0 {
		return 0, nil
	}
	if priority < 0 || priority > 1000 {
		return 0, errors.New("stream probe priority is outside the supported range")
	}
	if now.IsZero() {
		now = time.Now().UTC()
	}
	now = now.UTC().Truncate(time.Millisecond)
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	var enqueued int64
	seen := make(map[string]struct{}, len(series))
	for _, candidate := range series {
		if candidate.Type != ContentSeries || strings.TrimSpace(candidate.ID) == "" ||
			strings.TrimSpace(candidate.SourceHash) == "" {
			continue
		}
		if _, duplicate := seen[candidate.ID]; duplicate {
			continue
		}
		seen[candidate.ID] = struct{}{}
		result, err := tx.ExecContext(ctx, `
			INSERT INTO stream_probe_series_requests(series_id, source_hash, requested_at)
			SELECT m.id, m.source_hash, ?
			FROM media m JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
			WHERE m.id=? AND m.type='SERIES' AND m.source_hash=?
			ON CONFLICT(series_id) DO UPDATE SET
				source_hash=excluded.source_hash,
				requested_at=excluded.requested_at
		`, now.UnixMilli(), candidate.ID, candidate.SourceHash)
		if err != nil {
			return 0, err
		}
		changed, err := result.RowsAffected()
		if err != nil {
			return 0, err
		}
		if changed == 0 {
			continue
		}
		// A collection fetched moments ago (by this request's own refresh or an
		// earlier search) already holds the episodes to probe. Promoting it
		// again would only send the background lane straight back to the
		// provider for the same series.
		if _, err := tx.ExecContext(ctx, `
			UPDATE technical_info_refresh_queue
			SET due_at=CASE WHEN due_at>? THEN ? ELSE due_at END,
				priority=CASE WHEN priority<? THEN ? ELSE priority END
			WHERE media_id=? AND source_hash=?
				AND NOT EXISTS(
					SELECT 1 FROM episode_cache e
					WHERE e.series_id=? AND e.source_hash=? AND e.fetched_at>?
				)
		`, now.UnixMilli(), now.UnixMilli(), priority, priority, candidate.ID, candidate.SourceHash,
			candidate.ID, candidate.SourceHash, now.Add(-episodeCacheFreshFor).UnixMilli()); err != nil {
			return 0, err
		}
		count, err := enqueueSeriesProbeJobsTx(ctx, tx, candidate.ID, priority, now)
		if err != nil {
			return 0, err
		}
		enqueued += count
	}
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	return enqueued, nil
}

func enqueueRequestedSeriesProbeJobsTx(
	ctx context.Context,
	tx *sql.Tx,
	series Media,
	now time.Time,
) (int64, error) {
	var requested bool
	err := tx.QueryRowContext(ctx, `
		SELECT EXISTS(
			SELECT 1 FROM stream_probe_series_requests
			WHERE series_id=? AND source_hash=?
		)
	`, series.ID, series.SourceHash).Scan(&requested)
	if err != nil || !requested {
		return 0, err
	}
	return enqueueSeriesProbeJobsTx(ctx, tx, series.ID, streamProbeSearchPriority, now)
}

func enqueueSeriesProbeJobsTx(
	ctx context.Context,
	tx *sql.Tx,
	seriesID string,
	priority int,
	now time.Time,
) (int64, error) {
	nowMillis := now.UTC().Truncate(time.Millisecond).UnixMilli()
	freshCutoff := now.Add(-streamProbeFreshFor).UTC().Truncate(time.Millisecond).UnixMilli()
	result, err := tx.ExecContext(ctx, `
		INSERT INTO stream_probe_jobs(
			episode_id, series_id, source_hash, state, priority, due_at,
			attempt_count, created_at, updated_at
		)
		SELECT e.id, e.series_id, e.stream_source_hash, 'PENDING', ?, ?, 0, ?, ?
		FROM episodes e
		WHERE e.series_id=? AND e.available=1 AND length(e.stream_source_hash)=64
		ON CONFLICT(episode_id) DO UPDATE SET
			series_id=excluded.series_id,
			source_hash=excluded.source_hash,
			state=CASE
				WHEN stream_probe_jobs.source_hash<>excluded.source_hash THEN 'PENDING'
				WHEN stream_probe_jobs.state='LEASED' AND COALESCE(stream_probe_jobs.lease_expires_at, 0)>? THEN 'LEASED'
				WHEN stream_probe_jobs.state='SUCCEEDED' AND COALESCE(stream_probe_jobs.completed_at, 0)>=? THEN 'SUCCEEDED'
				ELSE 'PENDING'
			END,
			priority=CASE WHEN stream_probe_jobs.priority>excluded.priority
				THEN stream_probe_jobs.priority ELSE excluded.priority END,
			due_at=CASE
				WHEN stream_probe_jobs.source_hash=excluded.source_hash AND
					stream_probe_jobs.state='LEASED' AND COALESCE(stream_probe_jobs.lease_expires_at, 0)>?
					THEN stream_probe_jobs.due_at
				WHEN stream_probe_jobs.source_hash=excluded.source_hash AND
					stream_probe_jobs.state='SUCCEEDED' AND COALESCE(stream_probe_jobs.completed_at, 0)>=?
					THEN stream_probe_jobs.due_at
				ELSE excluded.due_at
			END,
			lease_token=CASE WHEN stream_probe_jobs.source_hash=excluded.source_hash AND
				stream_probe_jobs.state='LEASED' AND COALESCE(stream_probe_jobs.lease_expires_at, 0)>?
				THEN stream_probe_jobs.lease_token ELSE '' END,
			lease_owner=CASE WHEN stream_probe_jobs.source_hash=excluded.source_hash AND
				stream_probe_jobs.state='LEASED' AND COALESCE(stream_probe_jobs.lease_expires_at, 0)>?
				THEN stream_probe_jobs.lease_owner ELSE '' END,
			lease_expires_at=CASE WHEN stream_probe_jobs.source_hash=excluded.source_hash AND
				stream_probe_jobs.state='LEASED' AND COALESCE(stream_probe_jobs.lease_expires_at, 0)>?
				THEN stream_probe_jobs.lease_expires_at ELSE NULL END,
			attempt_count=CASE
				WHEN stream_probe_jobs.source_hash=excluded.source_hash AND
					((stream_probe_jobs.state='LEASED' AND COALESCE(stream_probe_jobs.lease_expires_at, 0)>?) OR
					 (stream_probe_jobs.state='SUCCEEDED' AND COALESCE(stream_probe_jobs.completed_at, 0)>=?))
					THEN stream_probe_jobs.attempt_count ELSE 0 END,
			last_error_code=CASE
				WHEN stream_probe_jobs.source_hash=excluded.source_hash AND
					stream_probe_jobs.state='SUCCEEDED' AND COALESCE(stream_probe_jobs.completed_at, 0)>=?
					THEN stream_probe_jobs.last_error_code ELSE '' END,
			last_attempt_at=CASE
				WHEN stream_probe_jobs.source_hash=excluded.source_hash AND
					((stream_probe_jobs.state='LEASED' AND COALESCE(stream_probe_jobs.lease_expires_at, 0)>?) OR
					 (stream_probe_jobs.state='SUCCEEDED' AND COALESCE(stream_probe_jobs.completed_at, 0)>=?))
					THEN stream_probe_jobs.last_attempt_at ELSE NULL END,
			completed_at=CASE WHEN stream_probe_jobs.source_hash=excluded.source_hash AND
				stream_probe_jobs.state='SUCCEEDED' AND COALESCE(stream_probe_jobs.completed_at, 0)>=?
				THEN stream_probe_jobs.completed_at ELSE NULL END,
			updated_at=excluded.updated_at
	`, priority, nowMillis, nowMillis, nowMillis, seriesID,
		nowMillis, freshCutoff, nowMillis, freshCutoff,
		nowMillis, nowMillis, nowMillis,
		nowMillis, freshCutoff, freshCutoff,
		nowMillis, freshCutoff, freshCutoff)
	if err != nil {
		return 0, err
	}
	changed, err := result.RowsAffected()
	if err != nil {
		return 0, err
	}
	representativePriority := priority + streamProbeRepresentativeBoost
	if representativePriority > 1000 {
		representativePriority = 1000
	}
	if _, err := tx.ExecContext(ctx, `
		UPDATE stream_probe_jobs
		SET priority=CASE WHEN priority<? THEN ? ELSE priority END, updated_at=?
		WHERE episode_id=(
			SELECT id FROM episodes
			WHERE series_id=? AND available=1 AND length(stream_source_hash)=64
			ORDER BY season_number DESC, episode_number DESC, id DESC
			LIMIT 1
		)
	`, representativePriority, representativePriority, nowMillis, seriesID); err != nil {
		return 0, err
	}
	return changed, nil
}

func randomProbeLeaseToken() (string, error) {
	value := make([]byte, 24)
	if _, err := rand.Read(value); err != nil {
		return "", err
	}
	return hex.EncodeToString(value), nil
}

// ClaimStreamProbeJobs leases only currently available episodes belonging to
// an active catalog series. A conditional update prevents duplicate delivery
// if two workers select the same candidate concurrently.
func (s *Store) ClaimStreamProbeJobs(
	ctx context.Context,
	workerID string,
	limit int,
	leaseDuration time.Duration,
	now time.Time,
) ([]probecontract.Job, error) {
	workerID = strings.TrimSpace(workerID)
	if workerID == "" || len(workerID) > 128 || strings.ContainsAny(workerID, "\r\n\t") {
		return nil, fmt.Errorf("%w: worker_id is invalid", ErrStreamProbeInvalid)
	}
	if limit < 1 || limit > streamProbeMaximumBatchSize {
		return nil, fmt.Errorf("%w: limit must be between 1 and %d", ErrStreamProbeInvalid, streamProbeMaximumBatchSize)
	}
	if leaseDuration < time.Minute || leaseDuration > 15*time.Minute {
		return nil, fmt.Errorf("%w: lease must be between one and fifteen minutes", ErrStreamProbeInvalid)
	}
	if now.IsZero() {
		now = time.Now().UTC()
	}
	now = now.UTC().Truncate(time.Millisecond)
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	rows, err := tx.QueryContext(ctx, `
		SELECT j.episode_id, j.series_id, j.source_hash, e.stream_url, e.headers_json,
			j.attempt_count, j.state, COALESCE(j.lease_expires_at, 0)
		FROM stream_probe_jobs j
		JOIN episodes e ON e.id=j.episode_id AND e.series_id=j.series_id AND e.available=1
		JOIN media m ON m.id=j.series_id AND m.type='SERIES'
		JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
		WHERE j.due_at<=? AND (
			j.state IN ('PENDING', 'RETRY_WAIT', 'FAILED') OR
			(j.state='LEASED' AND COALESCE(j.lease_expires_at, 0)<=?)
		)
		ORDER BY j.priority DESC, j.due_at, j.episode_id
		LIMIT ?
	`, now.UnixMilli(), now.UnixMilli(), limit)
	if err != nil {
		return nil, err
	}
	type candidate struct {
		episodeID, seriesID, sourceHash, streamURL, rawHeaders, state string
		attemptCount                                                  int
		leaseExpires                                                  int64
	}
	candidates := make([]candidate, 0, limit)
	for rows.Next() {
		var item candidate
		if err := rows.Scan(&item.episodeID, &item.seriesID, &item.sourceHash,
			&item.streamURL, &item.rawHeaders, &item.attemptCount, &item.state,
			&item.leaseExpires); err != nil {
			_ = rows.Close()
			return nil, err
		}
		candidates = append(candidates, item)
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	jobs := make([]probecontract.Job, 0, len(candidates))
	for _, item := range candidates {
		leaseToken, err := randomProbeLeaseToken()
		if err != nil {
			return nil, err
		}
		headers := parseStringMap(item.rawHeaders)
		currentHash := streamSourceHash(item.streamURL, headers)
		if currentHash != item.sourceHash {
			if _, err := tx.ExecContext(ctx, `
				UPDATE stream_probe_jobs SET source_hash=?, state='PENDING', due_at=?,
					lease_token='', lease_owner='', lease_expires_at=NULL,
					attempt_count=0, last_error_code='', last_attempt_at=NULL,
					completed_at=NULL, updated_at=?
				WHERE episode_id=?
			`, currentHash, now.UnixMilli(), now.UnixMilli(), item.episodeID); err != nil {
				return nil, err
			}
			item.sourceHash = currentHash
		}
		result, err := tx.ExecContext(ctx, `
			UPDATE stream_probe_jobs
			SET state='LEASED', lease_token=?, lease_owner=?, lease_expires_at=?,
				attempt_count=attempt_count+1, last_attempt_at=?, updated_at=?
			WHERE episode_id=? AND source_hash=? AND due_at<=? AND (
				state IN ('PENDING', 'RETRY_WAIT', 'FAILED') OR
				(state='LEASED' AND COALESCE(lease_expires_at, 0)<=?)
			)
		`, leaseToken, workerID, now.Add(leaseDuration).UnixMilli(), now.UnixMilli(),
			now.UnixMilli(), item.episodeID, item.sourceHash, now.UnixMilli(), now.UnixMilli())
		if err != nil {
			return nil, err
		}
		changed, err := result.RowsAffected()
		if err != nil {
			return nil, err
		}
		if changed != 1 {
			continue
		}
		jobs = append(jobs, probecontract.Job{
			EpisodeID: item.episodeID, SeriesID: item.seriesID, LeaseToken: leaseToken,
			StreamURL: item.streamURL, Headers: headers, Attempt: item.attemptCount + 1,
		})
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return jobs, nil
}

func streamProbeRetryDelay(attempt int) time.Duration {
	delay := streamProbeRetryBase
	for current := 1; current < attempt && delay < streamProbeRetryMaximum; current++ {
		delay *= 2
		if delay > streamProbeRetryMaximum {
			delay = streamProbeRetryMaximum
		}
	}
	return delay
}

func normalizeProbeErrorCode(value string) string {
	value = strings.ToLower(strings.TrimSpace(value))
	switch value {
	case "timeout", "unreachable", "http_error", "invalid_data", "no_video_stream", "unsupported_url", "probe_failed":
		return value
	}
	if len(value) == len("http_000") && strings.HasPrefix(value, "http_") &&
		(value[5] == '4' || value[5] == '5') &&
		value[6] >= '0' && value[6] <= '9' && value[7] >= '0' && value[7] <= '9' {
		return value
	}
	return "probe_failed"
}

func (s *Store) CompleteStreamProbeJob(
	ctx context.Context,
	request probecontract.CompletionRequest,
	now time.Time,
) error {
	request.EpisodeID = strings.TrimSpace(request.EpisodeID)
	request.LeaseToken = strings.TrimSpace(request.LeaseToken)
	if request.EpisodeID == "" || request.LeaseToken == "" || len(request.LeaseToken) > 128 {
		return ErrStreamProbeJobNotFound
	}
	if (request.Result == nil) == (strings.TrimSpace(request.ErrorCode) == "") {
		return fmt.Errorf("%w: completion must contain exactly one result or error_code", ErrStreamProbeInvalid)
	}
	if now.IsZero() {
		now = time.Now().UTC()
	}
	now = now.UTC().Truncate(time.Millisecond)
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var seriesID, expectedHash, state, leaseToken, streamURL, rawHeaders string
	var attemptCount int
	err = tx.QueryRowContext(ctx, `
		SELECT j.series_id, j.source_hash, j.state, j.lease_token, j.attempt_count,
			e.stream_url, e.headers_json
		FROM stream_probe_jobs j
		JOIN episodes e ON e.id=j.episode_id AND e.series_id=j.series_id
		WHERE j.episode_id=?
	`, request.EpisodeID).Scan(&seriesID, &expectedHash, &state, &leaseToken,
		&attemptCount, &streamURL, &rawHeaders)
	if errors.Is(err, sql.ErrNoRows) {
		return ErrStreamProbeJobNotFound
	}
	if err != nil {
		return err
	}
	if state != streamProbeStateLeased || !secureEqual(leaseToken, request.LeaseToken) {
		return ErrStreamProbeLeaseLost
	}
	currentHash := streamSourceHash(streamURL, parseStringMap(rawHeaders))
	if currentHash != expectedHash {
		if _, err := tx.ExecContext(ctx, `
			UPDATE stream_probe_jobs SET source_hash=?, state='PENDING', due_at=?,
				lease_token='', lease_owner='', lease_expires_at=NULL,
				attempt_count=0, last_error_code='', last_attempt_at=NULL,
				completed_at=NULL, updated_at=? WHERE episode_id=?
		`, currentHash, now.UnixMilli(), now.UnixMilli(), request.EpisodeID); err != nil {
			return err
		}
		if err := tx.Commit(); err != nil {
			return err
		}
		return ErrStreamProbeSourceChanged
	}
	if request.Result == nil {
		errorCode := normalizeProbeErrorCode(request.ErrorCode)
		state := streamProbeStateRetryWait
		dueAt := now.Add(streamProbeRetryDelay(attemptCount))
		if errorCode == "http_458" {
			dueAt = now.Add(streamProbeRetryBase)
		} else if attemptCount >= streamProbeMaximumAttempts {
			state = streamProbeStateFailed
			dueAt = now.Add(streamProbeFailedRequeueInterval)
		}
		result, err := tx.ExecContext(ctx, `
			UPDATE stream_probe_jobs SET state=?, due_at=?, lease_token='', lease_owner='',
				lease_expires_at=NULL, last_error_code=?, updated_at=?
			WHERE episode_id=? AND state='LEASED' AND lease_token=?
		`, state, dueAt.UnixMilli(), errorCode,
			now.UnixMilli(), request.EpisodeID, request.LeaseToken)
		if err != nil {
			return err
		}
		changed, err := result.RowsAffected()
		if err != nil {
			return err
		}
		if changed != 1 {
			return ErrStreamProbeLeaseLost
		}
		return tx.Commit()
	}
	info := &TechnicalInfo{
		Width: request.Result.Width, Height: request.Result.Height,
		FrameRateFPS: request.Result.FrameRateFPS, SizeBytes: request.Result.SizeBytes,
		Source: TechnicalInfoSourceFFprobe, Scope: TechnicalInfoScopeEpisode,
		ObservedAt: now,
	}
	expiresAt := now.Add(streamProbeFreshFor)
	info.ExpiresAt = &expiresAt
	info = normalizeTechnicalInfo(info, now)
	if info == nil {
		return fmt.Errorf("%w: result contains no valid technical facts", ErrStreamProbeInvalid)
	}
	rawInfo, err := technicalInfoJSON(info)
	if err != nil {
		return err
	}
	result, err := tx.ExecContext(ctx, `
		UPDATE episodes SET technical_info_json=?, stream_tracks_json=?, stream_source_hash=?
		WHERE id=? AND series_id=?
	`, rawInfo, episodeStreamTracksJSON(request.Result, now), currentHash, request.EpisodeID, seriesID)
	if err != nil {
		return err
	}
	changed, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if changed != 1 {
		return ErrStreamProbeJobNotFound
	}
	jobResult, err := tx.ExecContext(ctx, `
		UPDATE stream_probe_jobs SET state='SUCCEEDED', due_at=?, lease_token='',
			lease_owner='', lease_expires_at=NULL, last_error_code='', completed_at=?, updated_at=?
		WHERE episode_id=? AND state='LEASED' AND lease_token=?
	`, expiresAt.UnixMilli(), now.UnixMilli(), now.UnixMilli(), request.EpisodeID,
		request.LeaseToken)
	if err != nil {
		return err
	}
	jobChanged, err := jobResult.RowsAffected()
	if err != nil {
		return err
	}
	if jobChanged != 1 {
		return ErrStreamProbeLeaseLost
	}
	if err := refreshSeriesTechnicalSummaryTx(ctx, tx, seriesID, now); err != nil {
		return err
	}
	return tx.Commit()
}

func refreshSeriesTechnicalSummaryTx(ctx context.Context, tx *sql.Tx, seriesID string, now time.Time) error {
	rows, err := tx.QueryContext(ctx, `
		SELECT technical_info_json, fetched_at
		FROM episodes WHERE series_id=? AND available=1
	`, seriesID)
	if err != nil {
		return err
	}
	episodes := make([]Episode, 0)
	for rows.Next() {
		var raw string
		var fetchedAt int64
		if err := rows.Scan(&raw, &fetchedAt); err != nil {
			_ = rows.Close()
			return err
		}
		info, err := parseTechnicalInfoJSON(raw, time.UnixMilli(fetchedAt).UTC())
		if err != nil {
			_ = rows.Close()
			return err
		}
		episodes = append(episodes, Episode{TechnicalInfo: info})
	}
	if err := rows.Close(); err != nil {
		return err
	}
	if err := rows.Err(); err != nil {
		return err
	}
	summary := summarizeEpisodeTechnicalInfo(episodes, now)
	rawSummary, err := technicalInfoJSON(summary)
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `
		UPDATE episode_cache SET technical_info_json=? WHERE series_id=?
	`, rawSummary, seriesID)
	return err
}
