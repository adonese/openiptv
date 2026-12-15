package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"sort"
	"strings"
	"time"
)

const (
	MediaSegmentIntro      = "INTRO"
	MediaSegmentRecap      = "RECAP"
	MediaSegmentOutro      = "OUTRO"
	MediaSegmentCredits    = "CREDITS"
	MediaSegmentPreview    = "PREVIEW"
	MediaSegmentCommercial = "COMMERCIAL"

	MediaSegmentSourceSkipDB       = "skipdb"
	MediaSegmentSourceIntroSkipper = "intro_skipper"
	MediaSegmentSourceAniSkip      = "aniskip"

	SkipDBDataLicense = "ODbL 1.0 + Service Provider Reciprocity"
)

var mediaSegmentSourcePriority = map[string]int{
	MediaSegmentSourceSkipDB:       200,
	MediaSegmentSourceIntroSkipper: 100,
	// Crowd-sourced and matched by episode number only, so below both.
	MediaSegmentSourceAniSkip: 50,
}

// MediaSegment is the provider-neutral playback annotation returned to clients.
type MediaSegment struct {
	Type             string    `json:"type"`
	StartMS          int64     `json:"start_ms"`
	EndMS            int64     `json:"end_ms"`
	Source           string    `json:"source"`
	SourceDurationMS int64     `json:"source_duration_ms,omitempty"`
	Match            string    `json:"match,omitempty"`
	Adjusted         bool      `json:"adjusted,omitempty"`
	OffsetMS         int64     `json:"offset_ms,omitempty"`
	Confidence       *float64  `json:"confidence,omitempty"`
	AlgorithmVersion string    `json:"algorithm_version,omitempty"`
	Attribution      string    `json:"attribution,omitempty"`
	License          string    `json:"license,omitempty"`
	ObservedAt       time.Time `json:"observed_at"`
}

type mediaSegmentIdentity struct {
	MediaID        string
	MediaType      string
	ParentSeriesID string
	SeriesTitle    string
	IMDbID         string
	SeasonNumber   int
	EpisodeNumber  int
}

// Production uses the equivalent PostgreSQL migration. This form lets the
// repository's SQLite-only behavior fixtures exercise the same store methods.
const mediaSegmentSchemaSQL = `
CREATE TABLE IF NOT EXISTS media_segments(
	media_id TEXT NOT NULL CHECK(length(media_id) BETWEEN 1 AND 256),
	media_type TEXT NOT NULL CHECK(media_type IN ('MOVIE', 'EPISODE')),
	parent_series_id TEXT NOT NULL DEFAULT '' CHECK(length(parent_series_id) <= 256),
	series_title TEXT NOT NULL DEFAULT '' CHECK(length(series_title) <= 1024),
	imdb_id TEXT NOT NULL DEFAULT '' CHECK(length(imdb_id) <= 32),
	season_number INTEGER NOT NULL DEFAULT 0 CHECK(season_number >= 0),
	episode_number INTEGER NOT NULL DEFAULT 0 CHECK(episode_number >= 0),
	segment_type TEXT NOT NULL CHECK(segment_type IN ('INTRO', 'RECAP', 'OUTRO', 'CREDITS', 'PREVIEW', 'COMMERCIAL')),
	start_ms INTEGER NOT NULL CHECK(start_ms >= 0),
	end_ms INTEGER NOT NULL CHECK(end_ms > start_ms),
	source TEXT NOT NULL CHECK(source IN ('skipdb', 'intro_skipper')),
	source_duration_ms INTEGER NOT NULL DEFAULT 0 CHECK(source_duration_ms >= 0),
	match_kind TEXT NOT NULL DEFAULT '' CHECK(length(match_kind) <= 32),
	adjusted INTEGER NOT NULL DEFAULT 0 CHECK(adjusted IN (0, 1)),
	offset_ms INTEGER NOT NULL DEFAULT 0,
	confidence REAL CHECK(confidence IS NULL OR confidence BETWEEN 0 AND 1),
	algorithm_version TEXT NOT NULL DEFAULT '' CHECK(length(algorithm_version) <= 128),
	attribution TEXT NOT NULL DEFAULT '' CHECK(length(attribution) <= 256),
	data_license TEXT NOT NULL DEFAULT '' CHECK(length(data_license) <= 128),
	observed_at INTEGER NOT NULL,
	PRIMARY KEY(media_id, segment_type, source)
);
CREATE INDEX IF NOT EXISTS media_segments_media_priority
	ON media_segments(media_id, segment_type, source);
CREATE INDEX IF NOT EXISTS media_segments_identity
	ON media_segments(imdb_id, season_number, episode_number, segment_type, source);
`

const mediaSegmentDownSQL = `
DROP INDEX IF EXISTS media_segments_identity;
DROP INDEX IF EXISTS media_segments_media_priority;
DROP TABLE IF EXISTS media_segments;
`

func validMediaSegmentType(value string) bool {
	switch value {
	case MediaSegmentIntro, MediaSegmentRecap, MediaSegmentOutro,
		MediaSegmentCredits, MediaSegmentPreview, MediaSegmentCommercial:
		return true
	default:
		return false
	}
}

func validMediaSegmentSource(value string) bool {
	_, ok := mediaSegmentSourcePriority[value]
	return ok
}

func normalizeMediaSegments(source string, segments []MediaSegment, now time.Time) ([]MediaSegment, error) {
	source = strings.TrimSpace(source)
	if !validMediaSegmentSource(source) {
		return nil, fmt.Errorf("unsupported media segment source %q", source)
	}
	if now.IsZero() {
		now = time.Now().UTC()
	}
	now = now.UTC().Truncate(time.Millisecond)
	seen := make(map[string]struct{}, len(segments))
	result := make([]MediaSegment, 0, len(segments))
	for _, segment := range segments {
		segment.Type = strings.ToUpper(strings.TrimSpace(segment.Type))
		if !validMediaSegmentType(segment.Type) {
			return nil, fmt.Errorf("unsupported media segment type %q", segment.Type)
		}
		if _, duplicate := seen[segment.Type]; duplicate {
			return nil, fmt.Errorf("duplicate %s segment from %s", segment.Type, source)
		}
		seen[segment.Type] = struct{}{}
		if segment.StartMS < 0 || segment.EndMS <= segment.StartMS {
			return nil, fmt.Errorf("invalid %s segment bounds", segment.Type)
		}
		if segment.SourceDurationMS > 0 && segment.EndMS > segment.SourceDurationMS+10_000 {
			return nil, fmt.Errorf("%s segment exceeds source duration", segment.Type)
		}
		if segment.Confidence != nil && (*segment.Confidence < 0 || *segment.Confidence > 1) {
			return nil, fmt.Errorf("invalid %s confidence", segment.Type)
		}
		segment.Source = source
		segment.Match = boundedUTF8(strings.ToLower(strings.TrimSpace(segment.Match)), 32)
		segment.AlgorithmVersion = boundedUTF8(strings.TrimSpace(segment.AlgorithmVersion), 128)
		segment.ObservedAt = now
		switch source {
		case MediaSegmentSourceSkipDB:
			if strings.TrimSpace(segment.Attribution) == "" {
				segment.Attribution = "SkipDB"
			}
			if strings.TrimSpace(segment.License) == "" {
				segment.License = SkipDBDataLicense
			}
		case MediaSegmentSourceIntroSkipper:
			segment.Attribution = "OpenIPTV private analysis using Intro Skipper"
			segment.License = "private generated data"
		case MediaSegmentSourceAniSkip:
			segment.Attribution = "AniSkip"
		}
		segment.Attribution = boundedUTF8(strings.TrimSpace(segment.Attribution), 256)
		segment.License = boundedUTF8(strings.TrimSpace(segment.License), 128)
		result = append(result, segment)
	}
	sort.Slice(result, func(i, j int) bool { return result[i].Type < result[j].Type })
	return result, nil
}

// ReplaceMediaSegments atomically replaces one source's complete result for a
// target. A successful empty result removes stale rows from that source.
func (s *Store) ReplaceMediaSegments(
	ctx context.Context,
	identity mediaSegmentIdentity,
	source string,
	segments []MediaSegment,
	now time.Time,
) error {
	identity.MediaID = strings.TrimSpace(identity.MediaID)
	identity.MediaType = strings.ToUpper(strings.TrimSpace(identity.MediaType))
	identity.ParentSeriesID = boundedUTF8(strings.TrimSpace(identity.ParentSeriesID), 256)
	identity.SeriesTitle = boundedUTF8(strings.TrimSpace(identity.SeriesTitle), 1024)
	identity.IMDbID = strings.TrimSpace(identity.IMDbID)
	if identity.MediaID == "" || (identity.MediaType != ContentMovie && identity.MediaType != MediaTypeEpisode) {
		return errors.New("media segment identity requires a movie or episode id")
	}
	if len(identity.IMDbID) > 32 {
		return errors.New("media segment IMDb id is too long")
	}
	normalized, err := normalizeMediaSegments(source, segments, now)
	if err != nil {
		return err
	}
	return withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `DELETE FROM media_segments WHERE media_id=? AND source=?`, identity.MediaID, source); err != nil {
			return err
		}
		for _, segment := range normalized {
			if _, err := tx.ExecContext(ctx, `
				INSERT INTO media_segments(
					media_id, media_type, parent_series_id, series_title, imdb_id,
					season_number, episode_number, segment_type, start_ms, end_ms,
					source, source_duration_ms, match_kind, adjusted, offset_ms,
					confidence, algorithm_version, attribution, data_license, observed_at
				) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
			`, identity.MediaID, identity.MediaType, identity.ParentSeriesID,
				identity.SeriesTitle, identity.IMDbID, identity.SeasonNumber,
				identity.EpisodeNumber, segment.Type, segment.StartMS, segment.EndMS,
				segment.Source, segment.SourceDurationMS, segment.Match,
				boolInt(segment.Adjusted), segment.OffsetMS, nullableFloat64(segment.Confidence),
				segment.AlgorithmVersion, segment.Attribution, segment.License,
				segment.ObservedAt.UnixMilli()); err != nil {
				return err
			}
		}
		return nil
	})
}

func (s *Store) MediaSegments(ctx context.Context, mediaID string) ([]MediaSegment, error) {
	return mediaSegments(ctx, s.db, mediaID)
}

func mediaSegments(ctx context.Context, queryer sqlQueryer, mediaID string) ([]MediaSegment, error) {
	rows, err := queryer.QueryContext(ctx, `
		SELECT segment_type, start_ms, end_ms, source, source_duration_ms,
			match_kind, adjusted, offset_ms, confidence, algorithm_version,
			attribution, data_license, observed_at
		FROM media_segments
		WHERE media_id=?
		ORDER BY segment_type, source
	`, strings.TrimSpace(mediaID))
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var candidates []MediaSegment
	for rows.Next() {
		segment, err := scanMediaSegment(rows)
		if err != nil {
			return nil, err
		}
		candidates = append(candidates, segment)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return effectiveMediaSegments(candidates), nil
}

func (s *Store) DeleteMediaSegmentTypes(
	ctx context.Context,
	mediaID string,
	source string,
	covered map[string]bool,
) error {
	mediaID = strings.TrimSpace(mediaID)
	if mediaID == "" || !validMediaSegmentSource(source) {
		return errors.New("media segment deletion requires a media id and source")
	}
	types := make([]string, 0, len(covered))
	for typ, enabled := range covered {
		typ = strings.ToUpper(strings.TrimSpace(typ))
		if enabled && validMediaSegmentType(typ) {
			types = append(types, typ)
		}
	}
	if len(types) == 0 {
		return nil
	}
	sort.Strings(types)
	placeholders := strings.TrimSuffix(strings.Repeat("?,", len(types)), ",")
	args := make([]any, 0, len(types)+2)
	args = append(args, mediaID, source)
	for _, typ := range types {
		args = append(args, typ)
	}
	_, err := s.db.ExecContext(ctx, `
		DELETE FROM media_segments
		WHERE media_id=? AND source=? AND segment_type IN (`+placeholders+`)
	`, args...)
	return err
}

func scanMediaSegment(scanner rowScanner) (MediaSegment, error) {
	var segment MediaSegment
	var adjusted int
	var confidence sql.NullFloat64
	var observedAt int64
	if err := scanner.Scan(
		&segment.Type, &segment.StartMS, &segment.EndMS, &segment.Source,
		&segment.SourceDurationMS, &segment.Match, &adjusted, &segment.OffsetMS,
		&confidence, &segment.AlgorithmVersion, &segment.Attribution,
		&segment.License, &observedAt,
	); err != nil {
		return MediaSegment{}, err
	}
	segment.Adjusted = intBool(adjusted)
	if confidence.Valid {
		value := confidence.Float64
		segment.Confidence = &value
	}
	segment.ObservedAt = time.UnixMilli(observedAt).UTC()
	return segment, nil
}

func effectiveMediaSegments(candidates []MediaSegment) []MediaSegment {
	best := make(map[string]MediaSegment)
	for _, candidate := range candidates {
		current, found := best[candidate.Type]
		if !found || mediaSegmentSourcePriority[candidate.Source] > mediaSegmentSourcePriority[current.Source] ||
			(mediaSegmentSourcePriority[candidate.Source] == mediaSegmentSourcePriority[current.Source] &&
				candidate.ObservedAt.After(current.ObservedAt)) {
			best[candidate.Type] = candidate
		}
	}
	result := make([]MediaSegment, 0, len(best))
	for _, segment := range best {
		result = append(result, segment)
	}
	sort.Slice(result, func(i, j int) bool {
		if result[i].StartMS != result[j].StartMS {
			return result[i].StartMS < result[j].StartMS
		}
		return result[i].Type < result[j].Type
	})
	return result
}

func (s *Store) AttachMediaSegments(ctx context.Context, episodes []Episode) error {
	if len(episodes) == 0 {
		return nil
	}
	placeholders := strings.TrimSuffix(strings.Repeat("?,", len(episodes)), ",")
	args := make([]any, 0, len(episodes))
	for index := range episodes {
		args = append(args, episodes[index].ID)
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT media_id, segment_type, start_ms, end_ms, source, source_duration_ms,
			match_kind, adjusted, offset_ms, confidence, algorithm_version,
			attribution, data_license, observed_at
		FROM media_segments
		WHERE media_id IN (`+placeholders+`)
		ORDER BY media_id, segment_type, source
	`, args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	byMedia := make(map[string][]MediaSegment, len(episodes))
	for rows.Next() {
		var mediaID string
		var segment MediaSegment
		var adjusted int
		var confidence sql.NullFloat64
		var observedAt int64
		if err := rows.Scan(&mediaID, &segment.Type, &segment.StartMS, &segment.EndMS,
			&segment.Source, &segment.SourceDurationMS, &segment.Match, &adjusted,
			&segment.OffsetMS, &confidence, &segment.AlgorithmVersion,
			&segment.Attribution, &segment.License, &observedAt); err != nil {
			return err
		}
		segment.Adjusted = intBool(adjusted)
		if confidence.Valid {
			value := confidence.Float64
			segment.Confidence = &value
		}
		segment.ObservedAt = time.UnixMilli(observedAt).UTC()
		byMedia[mediaID] = append(byMedia[mediaID], segment)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	for index := range episodes {
		episodes[index].Segments = effectiveMediaSegments(byMedia[episodes[index].ID])
	}
	return nil
}
