package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/url"
	"regexp"
	"sort"
	"strings"
	"time"

	dbmigrations "openiptv/server/iptv-catalog/migrations"
)

const (
	maximumSkipDBDumpBytes    = 128 << 20
	maximumSkipDBDumpSegments = 250_000
	skipDBImportBatchSize     = 250
	skipDBExactToleranceMS    = int64(2_000)
	skipDBMaximumShiftMS      = int64(15_000)
	skipDBMatchAlgorithm      = "skipdb-dump-match-v1"
)

var validIMDbID = regexp.MustCompile(`^tt[0-9]{7,12}$`)

// OpenSkipDBImportStore applies the additive main-database migrations but
// intentionally skips every serving-process startup repair. A manual import
// may run beside the service and must never recover leases, rewrite sync runs,
// drain archive work, or clean catalog staging owned by that process.
func OpenSkipDBImportStore(databaseURL string) (*Store, error) {
	registerPostgresDriver()
	db, err := openPostgresDatabase(databaseURL, "openiptv-skipdb-import", 4, 1)
	if err != nil {
		return nil, fmt.Errorf("open PostgreSQL SkipDB import database: %w", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	if err := dbmigrations.Apply(ctx, db, dbmigrations.Main); err != nil {
		_ = db.Close()
		return nil, err
	}
	return &Store{db: db}, nil
}

const skipDBDumpSchemaSQL = `
CREATE TABLE IF NOT EXISTS skipdb_snapshot(
	singleton INTEGER PRIMARY KEY CHECK(singleton=1),
	source_sha256 TEXT NOT NULL CHECK(length(source_sha256)=64),
	generated_at INTEGER NOT NULL,
	data_license TEXT NOT NULL CHECK(length(data_license) BETWEEN 1 AND 128),
	license_url TEXT NOT NULL CHECK(length(license_url) BETWEEN 1 AND 1024),
	note TEXT NOT NULL DEFAULT '' CHECK(length(note) <= 4096),
	declared_count INTEGER NOT NULL CHECK(declared_count > 0),
	imported_count INTEGER NOT NULL CHECK(imported_count=declared_count),
	approved_count INTEGER NOT NULL CHECK(approved_count >= 0),
	pending_count INTEGER NOT NULL CHECK(pending_count >= 0),
	imported_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS skipdb_segments(
	source_id INTEGER PRIMARY KEY CHECK(source_id > 0),
	imdb_id TEXT NOT NULL CHECK(length(imdb_id) BETWEEN 9 AND 14),
	media_type TEXT NOT NULL CHECK(media_type IN ('movie', 'series')),
	season_number INTEGER CHECK(season_number IS NULL OR season_number >= 0),
	episode_number INTEGER CHECK(episode_number IS NULL OR episode_number >= 0),
	segment_type TEXT NOT NULL CHECK(segment_type IN ('intro', 'recap', 'outro', 'preview')),
	status TEXT NOT NULL CHECK(status IN ('approved', 'pending')),
	start_ms INTEGER NOT NULL CHECK(start_ms >= 0),
	end_ms INTEGER NOT NULL CHECK(end_ms >= start_ms),
	duration_ms INTEGER CHECK(duration_ms IS NULL OR duration_ms > 0),
	votes_up INTEGER NOT NULL CHECK(votes_up >= 0),
	votes_down INTEGER NOT NULL CHECK(votes_down >= 0),
	score INTEGER NOT NULL,
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	CHECK((season_number IS NULL AND episode_number IS NULL) OR
		(season_number IS NOT NULL AND episode_number IS NOT NULL)),
	CHECK(end_ms > start_ms OR (start_ms=0 AND end_ms=0))
);
CREATE INDEX IF NOT EXISTS skipdb_segments_episode_lookup
	ON skipdb_segments(imdb_id, season_number, episode_number, status, segment_type, duration_ms);
CREATE INDEX IF NOT EXISTS skipdb_segments_movie_lookup
	ON skipdb_segments(imdb_id, status, segment_type, duration_ms)
	WHERE media_type='movie';
`

const skipDBDumpDownSQL = `
DROP INDEX IF EXISTS skipdb_segments_movie_lookup;
DROP INDEX IF EXISTS skipdb_segments_episode_lookup;
DROP TABLE IF EXISTS skipdb_segments;
DROP TABLE IF EXISTS skipdb_snapshot;
`

type skipDBDumpDocument struct {
	Count       int                 `json:"count"`
	GeneratedAt string              `json:"generated_at"`
	License     string              `json:"license"`
	LicenseURL  string              `json:"license_url"`
	Note        string              `json:"note"`
	Segments    []skipDBDumpSegment `json:"segments"`
}

type skipDBDumpSegment struct {
	ID          int64  `json:"id"`
	IMDbID      string `json:"imdb_id"`
	MediaType   string `json:"media_type"`
	Season      *int   `json:"season"`
	Episode     *int   `json:"episode"`
	SegmentType string `json:"segment_type"`
	Status      string `json:"status"`
	StartMS     int64  `json:"start_ms"`
	EndMS       int64  `json:"end_ms"`
	DurationMS  *int64 `json:"duration_ms"`
	VotesUp     int64  `json:"votes_up"`
	VotesDown   int64  `json:"votes_down"`
	Score       int64  `json:"score"`
	CreatedAt   string `json:"created_at"`
	UpdatedAt   string `json:"updated_at"`

	createdAtMS int64
	updatedAtMS int64
}

type SkipDBImportResult struct {
	SourceSHA256 string    `json:"source_sha256"`
	GeneratedAt  time.Time `json:"generated_at"`
	ImportedAt   time.Time `json:"imported_at"`
	License      string    `json:"license"`
	LicenseURL   string    `json:"license_url"`
	Count        int       `json:"count"`
	Approved     int       `json:"approved"`
	Pending      int       `json:"pending"`
}

type SkipDBSnapshot struct {
	SourceSHA256 string    `json:"source_sha256"`
	GeneratedAt  time.Time `json:"generated_at"`
	ImportedAt   time.Time `json:"imported_at"`
	License      string    `json:"license"`
	LicenseURL   string    `json:"license_url"`
	Note         string    `json:"note,omitempty"`
	Count        int       `json:"count"`
	Approved     int       `json:"approved"`
	Pending      int       `json:"pending"`
}

func (s *Store) ImportSkipDBDump(ctx context.Context, reader io.Reader, importedAt time.Time) (SkipDBImportResult, error) {
	if reader == nil {
		return SkipDBImportResult{}, errors.New("SkipDB dump reader is required")
	}
	body, err := io.ReadAll(io.LimitReader(reader, maximumSkipDBDumpBytes+1))
	if err != nil {
		return SkipDBImportResult{}, fmt.Errorf("read SkipDB dump: %w", err)
	}
	if len(body) > maximumSkipDBDumpBytes {
		return SkipDBImportResult{}, fmt.Errorf("SkipDB dump exceeds %d bytes", maximumSkipDBDumpBytes)
	}
	digest := sha256.Sum256(body)
	document, generatedAt, approved, pending, err := decodeSkipDBDump(body)
	if err != nil {
		return SkipDBImportResult{}, err
	}
	if importedAt.IsZero() {
		importedAt = time.Now().UTC()
	}
	importedAt = importedAt.UTC().Truncate(time.Millisecond)
	sha := hex.EncodeToString(digest[:])
	err = withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `DELETE FROM skipdb_segments`); err != nil {
			return fmt.Errorf("clear previous SkipDB snapshot: %w", err)
		}
		for start := 0; start < len(document.Segments); start += skipDBImportBatchSize {
			end := min(start+skipDBImportBatchSize, len(document.Segments))
			if err := insertSkipDBDumpBatch(ctx, tx, document.Segments[start:end]); err != nil {
				return err
			}
		}
		_, err := tx.ExecContext(ctx, `
			INSERT INTO skipdb_snapshot(
				singleton, source_sha256, generated_at, data_license, license_url, note,
				declared_count, imported_count, approved_count, pending_count, imported_at
			) VALUES(1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
			ON CONFLICT(singleton) DO UPDATE SET
				source_sha256=excluded.source_sha256,
				generated_at=excluded.generated_at,
				data_license=excluded.data_license,
				license_url=excluded.license_url,
				note=excluded.note,
				declared_count=excluded.declared_count,
				imported_count=excluded.imported_count,
				approved_count=excluded.approved_count,
				pending_count=excluded.pending_count,
				imported_at=excluded.imported_at
		`, sha, generatedAt.UnixMilli(), document.License, document.LicenseURL,
			document.Note, document.Count, len(document.Segments), approved, pending,
			importedAt.UnixMilli())
		if err != nil {
			return fmt.Errorf("record SkipDB snapshot: %w", err)
		}
		return nil
	})
	if err != nil {
		return SkipDBImportResult{}, err
	}
	return SkipDBImportResult{
		SourceSHA256: sha, GeneratedAt: generatedAt, ImportedAt: importedAt,
		License: document.License, LicenseURL: document.LicenseURL,
		Count: len(document.Segments), Approved: approved, Pending: pending,
	}, nil
}

func decodeSkipDBDump(body []byte) (skipDBDumpDocument, time.Time, int, int, error) {
	var document skipDBDumpDocument
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&document); err != nil {
		return document, time.Time{}, 0, 0, fmt.Errorf("decode SkipDB dump: %w", err)
	}
	if err := decoder.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		return document, time.Time{}, 0, 0, errors.New("decode SkipDB dump: trailing JSON data")
	}
	if document.Count <= 0 || document.Count != len(document.Segments) {
		return document, time.Time{}, 0, 0, fmt.Errorf("SkipDB dump count %d does not match %d segments", document.Count, len(document.Segments))
	}
	if len(document.Segments) > maximumSkipDBDumpSegments {
		return document, time.Time{}, 0, 0, fmt.Errorf("SkipDB dump contains more than %d segments", maximumSkipDBDumpSegments)
	}
	generatedAt, err := time.Parse(time.RFC3339Nano, document.GeneratedAt)
	if err != nil {
		return document, time.Time{}, 0, 0, errors.New("SkipDB dump generated_at is invalid")
	}
	document.License = strings.TrimSpace(document.License)
	document.LicenseURL = strings.TrimSpace(document.LicenseURL)
	document.Note = strings.TrimSpace(document.Note)
	if document.License == "" || len(document.License) > 128 {
		return document, time.Time{}, 0, 0, errors.New("SkipDB dump license is missing or too long")
	}
	licenseURL, err := url.ParseRequestURI(document.LicenseURL)
	if err != nil || licenseURL.Scheme != "https" || licenseURL.Host == "" || licenseURL.User != nil {
		return document, time.Time{}, 0, 0, errors.New("SkipDB dump license_url must be an absolute HTTPS URL")
	}
	if len(document.Note) > 4096 {
		return document, time.Time{}, 0, 0, errors.New("SkipDB dump note is too long")
	}
	seen := make(map[int64]struct{}, len(document.Segments))
	approved, pending := 0, 0
	for index := range document.Segments {
		segment := &document.Segments[index]
		if err := validateSkipDBDumpSegment(segment); err != nil {
			return document, time.Time{}, 0, 0, fmt.Errorf("SkipDB segment %d: %w", index, err)
		}
		if _, duplicate := seen[segment.ID]; duplicate {
			return document, time.Time{}, 0, 0, fmt.Errorf("SkipDB segment %d duplicates source id %d", index, segment.ID)
		}
		seen[segment.ID] = struct{}{}
		if segment.Status == "approved" {
			approved++
		} else {
			pending++
		}
	}
	return document, generatedAt.UTC().Truncate(time.Millisecond), approved, pending, nil
}

func validateSkipDBDumpSegment(segment *skipDBDumpSegment) error {
	segment.IMDbID = strings.TrimSpace(segment.IMDbID)
	segment.MediaType = strings.ToLower(strings.TrimSpace(segment.MediaType))
	segment.SegmentType = strings.ToLower(strings.TrimSpace(segment.SegmentType))
	segment.Status = strings.ToLower(strings.TrimSpace(segment.Status))
	if segment.ID <= 0 || !validIMDbID.MatchString(segment.IMDbID) {
		return errors.New("source id or IMDb id is invalid")
	}
	switch segment.MediaType {
	case "series":
		if segment.Season == nil || *segment.Season < 0 || segment.Episode == nil || *segment.Episode < 0 {
			return errors.New("series season and episode are invalid")
		}
	case "movie":
		// A small number of current dump rows are episodic titles labeled as
		// movie. Preserve the source snapshot faithfully, while still requiring
		// season and episode to be either both present or both absent.
		if (segment.Season == nil) != (segment.Episode == nil) ||
			(segment.Season != nil && (*segment.Season < 0 || *segment.Episode < 0)) {
			return errors.New("movie season and episode are inconsistent")
		}
	default:
		return errors.New("media_type is unsupported")
	}
	switch segment.SegmentType {
	case "intro", "recap", "outro", "preview":
	default:
		return errors.New("segment_type is unsupported")
	}
	if segment.Status != "approved" && segment.Status != "pending" {
		return errors.New("status is unsupported")
	}
	if segment.StartMS < 0 || segment.EndMS < segment.StartMS ||
		(segment.EndMS == segment.StartMS && segment.StartMS != 0) {
		return errors.New("bounds are invalid")
	}
	if segment.DurationMS != nil {
		if *segment.DurationMS <= 0 || segment.EndMS > *segment.DurationMS+10_000 {
			return errors.New("duration is invalid")
		}
	}
	if segment.VotesUp < 0 || segment.VotesDown < 0 {
		return errors.New("votes are invalid")
	}
	createdAt, err := time.Parse(time.RFC3339Nano, segment.CreatedAt)
	if err != nil {
		return errors.New("created_at is invalid")
	}
	updatedAt, err := time.Parse(time.RFC3339Nano, segment.UpdatedAt)
	if err != nil || updatedAt.Before(createdAt) {
		return errors.New("updated_at is invalid")
	}
	segment.createdAtMS = createdAt.UTC().UnixMilli()
	segment.updatedAtMS = updatedAt.UTC().UnixMilli()
	return nil
}

func insertSkipDBDumpBatch(ctx context.Context, tx *sql.Tx, segments []skipDBDumpSegment) error {
	if len(segments) == 0 {
		return nil
	}
	const row = "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
	query := `INSERT INTO skipdb_segments(
		source_id, imdb_id, media_type, season_number, episode_number,
		segment_type, status, start_ms, end_ms, duration_ms, votes_up,
		votes_down, score, created_at, updated_at
	) VALUES ` + strings.TrimSuffix(strings.Repeat(row+",", len(segments)), ",")
	args := make([]any, 0, len(segments)*15)
	for index := range segments {
		segment := &segments[index]
		args = append(args, segment.ID, segment.IMDbID, segment.MediaType,
			nullableInt(segment.Season), nullableInt(segment.Episode), segment.SegmentType,
			segment.Status, segment.StartMS, segment.EndMS, nullableInt64(segment.DurationMS),
			segment.VotesUp, segment.VotesDown, segment.Score, segment.createdAtMS,
			segment.updatedAtMS)
	}
	if _, err := tx.ExecContext(ctx, query, args...); err != nil {
		return fmt.Errorf("insert SkipDB segments: %w", err)
	}
	return nil
}

func (s *Store) SkipDBSnapshot(ctx context.Context) (*SkipDBSnapshot, error) {
	var snapshot SkipDBSnapshot
	var generatedAt, importedAt int64
	err := s.db.QueryRowContext(ctx, `
		SELECT source_sha256, generated_at, imported_at, data_license, license_url,
			note, imported_count, approved_count, pending_count
		FROM skipdb_snapshot WHERE singleton=1
	`).Scan(&snapshot.SourceSHA256, &generatedAt, &importedAt, &snapshot.License,
		&snapshot.LicenseURL, &snapshot.Note, &snapshot.Count, &snapshot.Approved,
		&snapshot.Pending)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	snapshot.GeneratedAt = time.UnixMilli(generatedAt).UTC()
	snapshot.ImportedAt = time.UnixMilli(importedAt).UTC()
	return &snapshot, nil
}

type skipDBEpisodeMatch struct {
	Segments       []MediaSegment
	CoveredTypes   map[string]bool
	SnapshotSHA256 string
}

type skipDBMatchCandidate struct {
	ID          int64
	SegmentType string
	StartMS     int64
	EndMS       int64
	DurationMS  *int64
	VotesUp     int64
	VotesDown   int64
	Score       int64
	UpdatedAtMS int64
}

type skipDBCandidateFit struct {
	candidate skipDBMatchCandidate
	rank      int
	distance  int64
	match     string
	adjusted  bool
	offsetMS  int64
}

func (s *Store) MatchSkipDBEpisode(
	ctx context.Context,
	imdbID string,
	season int,
	episode int,
	durationMS int64,
	now time.Time,
) (skipDBEpisodeMatch, error) {
	result := skipDBEpisodeMatch{CoveredTypes: make(map[string]bool)}
	imdbID = strings.TrimSpace(imdbID)
	if !validIMDbID.MatchString(imdbID) || season < 0 || episode <= 0 || durationMS < 0 {
		return result, errors.New("SkipDB episode match requires a valid IMDb id, season, episode, and duration")
	}
	snapshot, err := s.SkipDBSnapshot(ctx)
	if err != nil || snapshot == nil {
		return result, err
	}
	result.SnapshotSHA256 = snapshot.SourceSHA256
	rows, err := s.db.QueryContext(ctx, `
		SELECT source_id, segment_type, start_ms, end_ms, duration_ms,
			votes_up, votes_down, score, updated_at
		FROM skipdb_segments
		WHERE imdb_id=? AND season_number=? AND episode_number=?
			AND status='approved'
		ORDER BY segment_type, source_id
	`, imdbID, season, episode)
	if err != nil {
		return result, err
	}
	defer rows.Close()
	best := make(map[string]skipDBCandidateFit)
	for rows.Next() {
		var candidate skipDBMatchCandidate
		var sourceDuration sql.NullInt64
		if err := rows.Scan(&candidate.ID, &candidate.SegmentType, &candidate.StartMS,
			&candidate.EndMS, &sourceDuration, &candidate.VotesUp,
			&candidate.VotesDown, &candidate.Score, &candidate.UpdatedAtMS); err != nil {
			return result, err
		}
		if sourceDuration.Valid {
			value := sourceDuration.Int64
			candidate.DurationMS = &value
		}
		fit, usable := fitSkipDBCandidate(candidate, durationMS)
		if !usable {
			continue
		}
		current, found := best[candidate.SegmentType]
		if !found || betterSkipDBFit(fit, current) {
			best[candidate.SegmentType] = fit
		}
	}
	if err := rows.Err(); err != nil {
		return result, err
	}
	for rawType, fit := range best {
		typ := strings.ToUpper(rawType)
		result.CoveredTypes[typ] = true
		if fit.candidate.StartMS == 0 && fit.candidate.EndMS == 0 {
			continue
		}
		startMS, endMS := fit.candidate.StartMS, fit.candidate.EndMS
		if fit.adjusted {
			startMS = max(0, startMS+fit.offsetMS)
			endMS = max(0, endMS+fit.offsetMS)
		}
		if endMS <= startMS || (durationMS > 0 && endMS > durationMS+10_000) {
			delete(result.CoveredTypes, typ)
			continue
		}
		segment := MediaSegment{
			Type: typ, StartMS: startMS, EndMS: endMS, Match: fit.match,
			Adjusted: fit.adjusted, OffsetMS: fit.offsetMS,
			AlgorithmVersion: skipDBMatchAlgorithm, Attribution: "SkipDB",
			License: snapshot.License,
		}
		if fit.candidate.DurationMS != nil {
			segment.SourceDurationMS = *fit.candidate.DurationMS
		}
		result.Segments = append(result.Segments, segment)
	}
	normalized, err := normalizeMediaSegments(MediaSegmentSourceSkipDB, result.Segments, now)
	if err != nil {
		return skipDBEpisodeMatch{}, err
	}
	result.Segments = normalized
	sort.Slice(result.Segments, func(i, j int) bool { return result.Segments[i].StartMS < result.Segments[j].StartMS })
	return result, nil
}

func fitSkipDBCandidate(candidate skipDBMatchCandidate, durationMS int64) (skipDBCandidateFit, bool) {
	fit := skipDBCandidateFit{candidate: candidate, distance: skipDBMaximumShiftMS + 1}
	if candidate.DurationMS == nil {
		if durationMS > 0 && candidate.EndMS > durationMS+10_000 {
			return fit, false
		}
		fit.rank, fit.match = 1, "agnostic"
		return fit, true
	}
	if durationMS <= 0 {
		return fit, false
	}
	delta := durationMS - *candidate.DurationMS
	fit.distance = absInt64(delta)
	switch {
	case fit.distance <= skipDBExactToleranceMS:
		fit.rank, fit.match = 3, "exact"
	case fit.distance <= skipDBMaximumShiftMS:
		fit.rank, fit.match = 2, "shifted"
		// Conservative matching only moves markers earlier when the current
		// release is shorter. Extra leading material cannot be inferred safely.
		if delta < 0 {
			fit.adjusted = true
			fit.offsetMS = delta
		}
	default:
		return fit, false
	}
	return fit, true
}

func betterSkipDBFit(candidate, current skipDBCandidateFit) bool {
	if candidate.rank != current.rank {
		return candidate.rank > current.rank
	}
	if candidate.distance != current.distance {
		return candidate.distance < current.distance
	}
	if candidate.candidate.Score != current.candidate.Score {
		return candidate.candidate.Score > current.candidate.Score
	}
	if candidate.candidate.VotesUp != current.candidate.VotesUp {
		return candidate.candidate.VotesUp > current.candidate.VotesUp
	}
	if candidate.candidate.VotesDown != current.candidate.VotesDown {
		return candidate.candidate.VotesDown < current.candidate.VotesDown
	}
	if candidate.candidate.UpdatedAtMS != current.candidate.UpdatedAtMS {
		return candidate.candidate.UpdatedAtMS > current.candidate.UpdatedAtMS
	}
	return candidate.candidate.ID < current.candidate.ID
}

func absInt64(value int64) int64 {
	if value < 0 {
		return -value
	}
	return value
}
