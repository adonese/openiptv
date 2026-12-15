package main

import (
	"encoding/json"
	"errors"
	"math"
	"strings"
	"time"
)

const (
	maximumTechnicalDimension     = 16384
	maximumTechnicalInfoJSONBytes = 2048
	maximumTechnicalSizeBytes     = int64(1 << 50)
	maximumTechnicalFrameRateFPS  = 240.0
	episodeCacheFreshFor          = 15 * time.Minute
	technicalInfoFreshFor         = 30 * 24 * time.Hour
)

const mediaTechnicalInfoSchemaSQL = `
ALTER TABLE episodes ADD COLUMN technical_info_json TEXT NOT NULL DEFAULT '{}'
	CHECK(json_valid(technical_info_json) AND length(technical_info_json)<=2048);
ALTER TABLE episode_cache ADD COLUMN source_hash TEXT NOT NULL DEFAULT '';
ALTER TABLE episode_cache ADD COLUMN technical_info_json TEXT NOT NULL DEFAULT '{}'
	CHECK(json_valid(technical_info_json) AND length(technical_info_json)<=2048);
UPDATE episode_cache
	SET source_hash=COALESCE((SELECT m.source_hash FROM media m WHERE m.id=episode_cache.series_id), '');
CREATE TABLE technical_info_refresh_queue(
	media_id TEXT PRIMARY KEY,
	provider_id INTEGER NOT NULL,
	source_hash TEXT NOT NULL CHECK(length(source_hash)>0 AND length(source_hash)<=128),
	due_at INTEGER NOT NULL,
	attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count>=0),
	last_attempt_at INTEGER,
	FOREIGN KEY(media_id) REFERENCES media(id) ON DELETE CASCADE,
	FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
);
INSERT INTO technical_info_refresh_queue(media_id, provider_id, source_hash, due_at)
	SELECT m.id, m.provider_id, m.source_hash, 0
	FROM media m
	JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
	WHERE m.type IN ('MOVIE', 'SERIES') AND m.source_hash<>'';
CREATE INDEX technical_info_refresh_queue_due
	ON technical_info_refresh_queue(due_at, media_id);
`

const mediaTechnicalInfoDownSQL = `
CREATE TEMP TABLE media_technical_info_rollback_guard(
	technical_info_count INTEGER NOT NULL CHECK(technical_info_count=0)
);
INSERT INTO media_technical_info_rollback_guard(technical_info_count)
	SELECT
		(SELECT COUNT(*) FROM episodes WHERE technical_info_json<>'{}') +
		(SELECT COUNT(*) FROM episode_cache WHERE technical_info_json<>'{}');
DROP INDEX IF EXISTS technical_info_refresh_queue_due;
DROP TABLE IF EXISTS technical_info_refresh_queue;
ALTER TABLE episode_cache DROP COLUMN technical_info_json;
ALTER TABLE episode_cache DROP COLUMN source_hash;
ALTER TABLE episodes DROP COLUMN technical_info_json;
DROP TABLE media_technical_info_rollback_guard;
`

// technicalInfoFromNativeFields accepts only explicitly named numeric fields
// from Xtream's focused metadata responses. In particular, it never examines
// a title, category, filename, extension, or presentation tag.
func technicalInfoFromNativeFields(maps []map[string]any, source, scope string, observedAt time.Time) *TechnicalInfo {
	values := make([]map[string]any, 0, len(maps)*3)
	for _, current := range maps {
		if current == nil {
			continue
		}
		values = append(values, current)
		for _, key := range []string{"video", "video_stream", "stream_info"} {
			if nested, ok := current[key].(map[string]any); ok {
				values = append(values, nested)
			}
		}
	}
	width := technicalInt(values, "width", "video_width")
	height := technicalInt(values, "height", "video_height")
	sizeBytes := technicalInt64(values,
		"size_bytes", "file_size_bytes", "filesize_bytes",
	)
	frameRateFPS := technicalFloat64(values,
		"frame_rate_fps", "video_frame_rate", "video_fps", "fps",
	)
	info := &TechnicalInfo{
		Width: width, Height: height, FrameRateFPS: frameRateFPS,
		Source: source, Scope: scope, ObservedAt: observedAt,
	}
	if sizeBytes > 0 {
		info.SizeBytes = &sizeBytes
	}
	return normalizeTechnicalInfo(info, observedAt)
}

func technicalFloat64(maps []map[string]any, keys ...string) *float64 {
	for _, values := range maps {
		value := floatValue(values, keys...)
		if value > 0 && value <= maximumTechnicalFrameRateFPS && !math.IsNaN(value) && !math.IsInf(value, 0) {
			value = math.Round(value*1000) / 1000
			return &value
		}
	}
	return nil
}

func technicalInt(maps []map[string]any, keys ...string) int {
	for _, values := range maps {
		if value := intValue(values, keys...); value > 0 && value <= maximumTechnicalDimension {
			return value
		}
	}
	return 0
}

func technicalInt64(maps []map[string]any, keys ...string) int64 {
	for _, values := range maps {
		if value := int64Value(values, keys...); value > 0 && value <= maximumTechnicalSizeBytes {
			return value
		}
	}
	return 0
}

func normalizeTechnicalInfo(info *TechnicalInfo, fallbackObservedAt time.Time) *TechnicalInfo {
	if info == nil {
		return nil
	}
	normalized := *info
	if normalized.Width < 1 || normalized.Width > maximumTechnicalDimension {
		normalized.Width = 0
	}
	if normalized.Height < 1 || normalized.Height > maximumTechnicalDimension {
		normalized.Height = 0
	}
	if normalized.SizeBytes != nil {
		if *normalized.SizeBytes <= 0 || *normalized.SizeBytes > maximumTechnicalSizeBytes {
			normalized.SizeBytes = nil
		} else {
			value := *normalized.SizeBytes
			normalized.SizeBytes = &value
		}
	}
	if normalized.FrameRateFPS != nil {
		if *normalized.FrameRateFPS <= 0 || *normalized.FrameRateFPS > maximumTechnicalFrameRateFPS ||
			math.IsNaN(*normalized.FrameRateFPS) || math.IsInf(*normalized.FrameRateFPS, 0) {
			normalized.FrameRateFPS = nil
		} else {
			value := math.Round(*normalized.FrameRateFPS*1000) / 1000
			normalized.FrameRateFPS = &value
		}
	}
	switch strings.TrimSpace(normalized.Source) {
	case TechnicalInfoSourceXtreamVODInfo, TechnicalInfoSourceXtreamSeriesInfo, TechnicalInfoSourceFFprobe:
		normalized.Source = strings.TrimSpace(normalized.Source)
	default:
		return nil
	}
	switch strings.TrimSpace(normalized.Scope) {
	case TechnicalInfoScopeMedia, TechnicalInfoScopeEpisode, TechnicalInfoScopeEpisodeAggregate:
		normalized.Scope = strings.TrimSpace(normalized.Scope)
	default:
		return nil
	}
	if normalized.Width == 0 && normalized.Height == 0 && normalized.FrameRateFPS == nil && normalized.SizeBytes == nil {
		return nil
	}
	if normalized.ObservedAt.IsZero() {
		normalized.ObservedAt = fallbackObservedAt
	}
	if normalized.ObservedAt.IsZero() {
		return nil
	}
	normalized.ObservedAt = normalized.ObservedAt.UTC().Truncate(time.Millisecond)
	if normalized.ExpiresAt != nil {
		expiresAt := normalized.ExpiresAt.UTC().Truncate(time.Millisecond)
		if !expiresAt.After(normalized.ObservedAt) {
			normalized.ExpiresAt = nil
		} else {
			normalized.ExpiresAt = &expiresAt
		}
	}
	return &normalized
}

func technicalInfoWithFreshness(info *TechnicalInfo, observedAt, expiresAt, now time.Time) *TechnicalInfo {
	normalized := normalizeTechnicalInfo(info, observedAt)
	if normalized == nil {
		return nil
	}
	observedAt = observedAt.UTC().Truncate(time.Millisecond)
	expiresAt = expiresAt.UTC().Truncate(time.Millisecond)
	if !observedAt.IsZero() {
		normalized.ObservedAt = observedAt
	}
	if expiresAt.After(normalized.ObservedAt) {
		normalized.ExpiresAt = &expiresAt
		if !now.Before(expiresAt) {
			return nil
		}
		normalized.Stale = false
	}
	return normalized
}

func technicalInfoExpiresAt(info *TechnicalInfo, fallback time.Time) time.Time {
	if info != nil && info.ExpiresAt != nil && info.ExpiresAt.After(info.ObservedAt) {
		return info.ExpiresAt.UTC().Truncate(time.Millisecond)
	}
	return fallback.UTC().Truncate(time.Millisecond)
}

func technicalInfoJSON(info *TechnicalInfo) (string, error) {
	if info == nil {
		return "{}", nil
	}
	payload, err := json.Marshal(info)
	if err != nil {
		return "", err
	}
	if len(payload) > maximumTechnicalInfoJSONBytes {
		return "", errors.New("technical info JSON exceeds the size limit")
	}
	return string(payload), nil
}

func parseTechnicalInfoJSON(raw string, fallbackObservedAt time.Time) (*TechnicalInfo, error) {
	if strings.TrimSpace(raw) == "" || strings.TrimSpace(raw) == "{}" {
		return nil, nil
	}
	if len(raw) > maximumTechnicalInfoJSONBytes {
		return nil, errors.New("technical info JSON exceeds the size limit")
	}
	var info TechnicalInfo
	if err := json.Unmarshal([]byte(raw), &info); err != nil {
		return nil, err
	}
	return normalizeTechnicalInfo(&info, fallbackObservedAt), nil
}

// summarizeEpisodeTechnicalInfo exposes the best explicitly declared episode
// dimensions on a series search card. Size is intentionally omitted because a
// single episode's byte count is not the size of the series.
func summarizeEpisodeTechnicalInfo(episodes []Episode, observedAt time.Time) *TechnicalInfo {
	var best *TechnicalInfo
	for index := range episodes {
		candidate := normalizeTechnicalInfo(episodes[index].TechnicalInfo, observedAt)
		if candidate == nil || (candidate.Width == 0 && candidate.Height == 0) {
			continue
		}
		if betterEpisodeTechnicalSummary(candidate, best) {
			copy := *candidate
			copy.SizeBytes = nil
			if candidate.FrameRateFPS != nil {
				frameRateFPS := *candidate.FrameRateFPS
				copy.FrameRateFPS = &frameRateFPS
			}
			copy.Scope = TechnicalInfoScopeEpisodeAggregate
			best = &copy
		}
	}
	return best
}

func betterEpisodeTechnicalSummary(candidate, current *TechnicalInfo) bool {
	if current == nil {
		return true
	}
	candidateArea, currentArea := technicalPixelArea(candidate), technicalPixelArea(current)
	if candidateArea != currentArea {
		return candidateArea > currentArea
	}
	if candidate.Height != current.Height {
		return candidate.Height > current.Height
	}
	if candidate.Width != current.Width {
		return candidate.Width > current.Width
	}
	// At the same resolution, prefer facts measured from the actual stream over
	// provider-declared metadata. This also makes FPS visible as soon as one
	// representative episode has been probed, regardless of database row order.
	if candidate.Source != current.Source {
		return candidate.Source == TechnicalInfoSourceFFprobe
	}
	return candidate.FrameRateFPS != nil && current.FrameRateFPS == nil
}

func technicalPixelArea(info *TechnicalInfo) int64 {
	if info == nil {
		return 0
	}
	return int64(info.Width) * int64(info.Height)
}
