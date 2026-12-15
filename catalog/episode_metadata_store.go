package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"
	"time"

	dbmigrations "openiptv/server/iptv-catalog/migrations"
)

const (
	tmdbCacheFound    = "FOUND"
	tmdbCacheNotFound = "NOT_FOUND"
)

// tmdbSeasonCache is one cached /tv/{id}/season/{n} response in one language.
type tmdbSeasonCache struct {
	TMDBID       int64
	SeasonNumber int
	Language     string
	Status       string
	EpisodeCount int
	AirDate      string
	FetchedAt    time.Time
	ExpiresAt    time.Time
	// Episodes are ordered by episode number.
	Episodes []tmdbEpisodeCache
}

type tmdbEpisodeCache struct {
	EpisodeNumber  int
	TMDBEpisodeID  int64
	Name           string
	Overview       string
	StillPath      string
	AirDate        string
	RuntimeMinutes *int
}

type tmdbSeasonSummary struct {
	SeasonNumber int    `json:"season_number"`
	EpisodeCount int    `json:"episode_count"`
	AirDate      string `json:"air_date,omitempty"`
}

type tmdbSeriesSummaryCache struct {
	TMDBID    int64
	Status    string
	Seasons   []tmdbSeasonSummary
	FetchedAt time.Time
	ExpiresAt time.Time
}

type episodeTMDBLink struct {
	EpisodeID         string
	SeriesID          string
	SeasonNumber      int
	EpisodeNumber     int
	TMDBID            int64
	TMDBSeason        int
	TMDBEpisode       int
	Method            string
	Confidence        float64
	PreferredLanguage string
	EpisodeSetSHA256  string
}

func (s *Store) tmdbSeasonCache(ctx context.Context, tmdbID int64, season int, language string) (*tmdbSeasonCache, error) {
	var cache tmdbSeasonCache
	var fetchedAt, expiresAt int64
	err := s.db.QueryRowContext(ctx, `
		SELECT tmdb_id, season_number, language, status, episode_count, air_date, fetched_at, expires_at
		FROM tmdb_tv_seasons
		WHERE tmdb_id=? AND season_number=? AND language=?
	`, tmdbID, season, language).Scan(
		&cache.TMDBID, &cache.SeasonNumber, &cache.Language, &cache.Status,
		&cache.EpisodeCount, &cache.AirDate, &fetchedAt, &expiresAt,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	cache.FetchedAt = time.UnixMilli(fetchedAt).UTC()
	cache.ExpiresAt = time.UnixMilli(expiresAt).UTC()
	rows, err := s.db.QueryContext(ctx, `
		SELECT episode_number, tmdb_episode_id, name, overview, still_path, air_date, runtime_minutes
		FROM tmdb_tv_episodes
		WHERE tmdb_id=? AND season_number=? AND language=?
		ORDER BY episode_number
	`, tmdbID, season, language)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var episode tmdbEpisodeCache
		var runtime sql.NullInt64
		if err := rows.Scan(&episode.EpisodeNumber, &episode.TMDBEpisodeID, &episode.Name,
			&episode.Overview, &episode.StillPath, &episode.AirDate, &runtime); err != nil {
			return nil, err
		}
		if runtime.Valid {
			value := int(runtime.Int64)
			episode.RuntimeMinutes = &value
		}
		cache.Episodes = append(cache.Episodes, episode)
	}
	return &cache, rows.Err()
}

// storeTMDBSeasonCache replaces one season/language atomically. A NOT_FOUND
// result removes any previously cached episodes for those coordinates.
func (s *Store) storeTMDBSeasonCache(ctx context.Context, cache tmdbSeasonCache) error {
	return withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `
			DELETE FROM tmdb_tv_episodes WHERE tmdb_id=? AND season_number=? AND language=?
		`, cache.TMDBID, cache.SeasonNumber, cache.Language); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO tmdb_tv_seasons(
				tmdb_id, season_number, language, status, episode_count, air_date,
				source_version, fetched_at, expires_at
			) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)
			ON CONFLICT(tmdb_id, season_number, language) DO UPDATE SET
				status=excluded.status, episode_count=excluded.episode_count,
				air_date=excluded.air_date, source_version=excluded.source_version,
				fetched_at=excluded.fetched_at, expires_at=excluded.expires_at
		`, cache.TMDBID, cache.SeasonNumber, cache.Language, cache.Status, len(cache.Episodes),
			cache.AirDate, episodeMetadataAlgorithmVersion, cache.FetchedAt.UnixMilli(),
			cache.ExpiresAt.UnixMilli()); err != nil {
			return err
		}
		for _, episode := range cache.Episodes {
			var runtime any
			if episode.RuntimeMinutes != nil {
				runtime = int64(*episode.RuntimeMinutes)
			}
			if _, err := tx.ExecContext(ctx, `
				INSERT INTO tmdb_tv_episodes(
					tmdb_id, season_number, language, episode_number, tmdb_episode_id,
					name, overview, still_path, air_date, runtime_minutes, fetched_at
				) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
			`, cache.TMDBID, cache.SeasonNumber, cache.Language, episode.EpisodeNumber,
				episode.TMDBEpisodeID, episode.Name, episode.Overview, episode.StillPath,
				episode.AirDate, runtime, cache.FetchedAt.UnixMilli()); err != nil {
				return err
			}
		}
		return nil
	})
}

func (s *Store) tmdbSeriesSummaryCache(ctx context.Context, tmdbID int64) (*tmdbSeriesSummaryCache, error) {
	var cache tmdbSeriesSummaryCache
	var seasons string
	var fetchedAt, expiresAt int64
	err := s.db.QueryRowContext(ctx, `
		SELECT tmdb_id, status, seasons_json, fetched_at, expires_at
		FROM tmdb_tv_series WHERE tmdb_id=?
	`, tmdbID).Scan(&cache.TMDBID, &cache.Status, &seasons, &fetchedAt, &expiresAt)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if err := json.Unmarshal([]byte(seasons), &cache.Seasons); err != nil {
		return nil, err
	}
	cache.FetchedAt = time.UnixMilli(fetchedAt).UTC()
	cache.ExpiresAt = time.UnixMilli(expiresAt).UTC()
	return &cache, nil
}

func (s *Store) storeTMDBSeriesSummaryCache(ctx context.Context, cache tmdbSeriesSummaryCache) error {
	if cache.Seasons == nil {
		cache.Seasons = []tmdbSeasonSummary{}
	}
	encoded, err := json.Marshal(cache.Seasons)
	if err != nil {
		return err
	}
	_, err = s.db.ExecContext(ctx, `
		INSERT INTO tmdb_tv_series(tmdb_id, status, seasons_json, source_version, fetched_at, expires_at)
		VALUES(?, ?, ?, ?, ?, ?)
		ON CONFLICT(tmdb_id) DO UPDATE SET
			status=excluded.status, seasons_json=excluded.seasons_json,
			source_version=excluded.source_version, fetched_at=excluded.fetched_at,
			expires_at=excluded.expires_at
	`, cache.TMDBID, cache.Status, string(encoded), episodeMetadataAlgorithmVersion,
		cache.FetchedAt.UnixMilli(), cache.ExpiresAt.UnixMilli())
	return err
}

// replaceEpisodeTMDBLinks makes the stored links for one provider season
// exactly match the latest conservative match. Episodes that no longer match
// (vetoed, renumbered, or removed from TMDB) lose their link.
func (s *Store) replaceEpisodeTMDBLinks(
	ctx context.Context,
	seriesID string,
	season int,
	episodeIDs []string,
	links []episodeTMDBLink,
	now time.Time,
) error {
	return withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `
			DELETE FROM episode_tmdb_links WHERE series_id=? AND season_number=?
		`, seriesID, season); err != nil {
			return err
		}
		for start := 0; start < len(episodeIDs); start += 500 {
			end := min(start+500, len(episodeIDs))
			args := make([]any, 0, end-start)
			for _, id := range episodeIDs[start:end] {
				args = append(args, id)
			}
			if _, err := tx.ExecContext(ctx, `
				DELETE FROM episode_tmdb_links WHERE episode_id IN (`+placeholders(end-start)+`)
			`, args...); err != nil {
				return err
			}
		}
		for _, link := range links {
			if _, err := tx.ExecContext(ctx, `
				INSERT INTO episode_tmdb_links(
					episode_id, series_id, season_number, episode_number, tmdb_id, tmdb_season,
					tmdb_episode, match_method, confidence, preferred_language,
					episode_set_sha256, algorithm_version, matched_at
				) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				ON CONFLICT(episode_id) DO UPDATE SET
					series_id=excluded.series_id, season_number=excluded.season_number,
					episode_number=excluded.episode_number, tmdb_id=excluded.tmdb_id,
					tmdb_season=excluded.tmdb_season, tmdb_episode=excluded.tmdb_episode,
					match_method=excluded.match_method, confidence=excluded.confidence,
					preferred_language=excluded.preferred_language,
					episode_set_sha256=excluded.episode_set_sha256,
					algorithm_version=excluded.algorithm_version, matched_at=excluded.matched_at
			`, link.EpisodeID, link.SeriesID, link.SeasonNumber, link.EpisodeNumber, link.TMDBID,
				link.TMDBSeason, link.TMDBEpisode, link.Method, link.Confidence,
				link.PreferredLanguage, link.EpisodeSetSHA256, episodeMetadataAlgorithmVersion,
				now.UTC().UnixMilli()); err != nil {
				return err
			}
		}
		return nil
	})
}

type episodeSeasonCoverage struct {
	Episodes int
	Linked   int
}

// episodeSeasonLinkCoverage counts available episodes and still-valid links
// (matching the provider's current numbering) per provider season.
func (s *Store) episodeSeasonLinkCoverage(ctx context.Context, seriesID string) (map[int]episodeSeasonCoverage, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT e.season_number, COUNT(*), COUNT(l.episode_id)
		FROM episodes e
		LEFT JOIN episode_tmdb_links l
			ON l.episode_id=e.id AND l.season_number=e.season_number AND l.episode_number=e.episode_number
		WHERE e.series_id=? AND e.available=1
		GROUP BY e.season_number
	`, seriesID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	coverage := make(map[int]episodeSeasonCoverage)
	for rows.Next() {
		var season int
		var covered episodeSeasonCoverage
		if err := rows.Scan(&season, &covered.Episodes, &covered.Linked); err != nil {
			return nil, err
		}
		coverage[season] = covered
	}
	return coverage, rows.Err()
}

// AttachEpisodeExternalMetadata resolves display fields for episodes that are
// about to be serialized. Provider values always win; TMDB fills gaps only.
// Expired cache rows and links whose provider numbering changed are ignored.
func (s *Store) AttachEpisodeExternalMetadata(ctx context.Context, episodes []Episode, now time.Time) error {
	if len(episodes) == 0 {
		return nil
	}
	now = now.UTC()
	byEpisode := make(map[string]*episodeTMDBFacts, len(episodes))
	for start := 0; start < len(episodes); start += 1000 {
		end := min(start+1000, len(episodes))
		args := make([]any, 0, end-start+2)
		for index := start; index < end; index++ {
			args = append(args, episodes[index].ID)
		}
		args = append(args, now.UnixMilli(), tmdbEpisodeFallbackLanguage)
		rows, err := s.db.QueryContext(ctx, `
			SELECT l.episode_id, l.season_number, l.episode_number, l.match_method, l.confidence,
				l.preferred_language, t.language, t.name, t.overview, t.still_path, t.air_date,
				t.runtime_minutes
			FROM episode_tmdb_links l
			JOIN tmdb_tv_seasons s
				ON s.tmdb_id=l.tmdb_id AND s.season_number=l.tmdb_season
			JOIN tmdb_tv_episodes t
				ON t.tmdb_id=s.tmdb_id AND t.season_number=s.season_number
				AND t.language=s.language AND t.episode_number=l.tmdb_episode
			WHERE l.episode_id IN (`+placeholders(end-start)+`)
				AND s.status='FOUND' AND s.expires_at>?
				AND (s.language=l.preferred_language OR s.language=?)
		`, args...)
		if err != nil {
			return err
		}
		for rows.Next() {
			var episodeID, method, preferred string
			var season, number int
			var confidence float64
			var episode tmdbEpisodeCache
			var language string
			var runtime sql.NullInt64
			if err := rows.Scan(&episodeID, &season, &number, &method, &confidence, &preferred,
				&language, &episode.Name, &episode.Overview, &episode.StillPath, &episode.AirDate,
				&runtime); err != nil {
				_ = rows.Close()
				return err
			}
			if runtime.Valid {
				value := int(runtime.Int64)
				episode.RuntimeMinutes = &value
			}
			facts := byEpisode[episodeID]
			if facts == nil {
				facts = &episodeTMDBFacts{
					SeasonNumber: season, EpisodeNumber: number, Method: method,
					Confidence: confidence, PreferredLanguage: preferred,
					ByLanguage: make(map[string]tmdbEpisodeCache, 2),
				}
				byEpisode[episodeID] = facts
			}
			facts.ByLanguage[language] = episode
		}
		if err := rows.Close(); err != nil {
			return err
		}
		if err := rows.Err(); err != nil {
			return err
		}
	}
	for index := range episodes {
		facts := byEpisode[episodes[index].ID]
		if facts == nil || facts.SeasonNumber != episodes[index].SeasonNumber ||
			facts.EpisodeNumber != episodes[index].EpisodeNumber {
			continue
		}
		resolveEpisodeExternalMetadata(&episodes[index], *facts)
	}
	return nil
}

type episodeMetadataBackfillState struct {
	Running         bool
	Phase           string
	CursorTS        int64
	CursorID        string
	RecentSince     int64
	SeriesScanned   int64
	SeasonsEnqueued int64
	StartedAt       *time.Time
	CompletedAt     *time.Time
	UpdatedAt       *time.Time
}

func (s *Store) episodeMetadataBackfillState(ctx context.Context) (episodeMetadataBackfillState, error) {
	state := episodeMetadataBackfillState{Phase: episodeBackfillPhaseWatched}
	var running int
	var startedAt, completedAt sql.NullInt64
	var updatedAt int64
	err := s.db.QueryRowContext(ctx, `
		SELECT running, phase, cursor_ts, cursor_id, recent_since, series_scanned,
			seasons_enqueued, started_at, completed_at, updated_at
		FROM episode_metadata_backfill WHERE singleton=1
	`).Scan(&running, &state.Phase, &state.CursorTS, &state.CursorID, &state.RecentSince,
		&state.SeriesScanned, &state.SeasonsEnqueued, &startedAt, &completedAt, &updatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return state, nil
	}
	if err != nil {
		return state, err
	}
	state.Running = running == 1
	state.StartedAt = nullableMetadataTime(startedAt)
	state.CompletedAt = nullableMetadataTime(completedAt)
	updated := time.UnixMilli(updatedAt).UTC()
	state.UpdatedAt = &updated
	return state, nil
}

func (s *Store) saveEpisodeMetadataBackfillState(ctx context.Context, state episodeMetadataBackfillState, now time.Time) error {
	var startedAt, completedAt any
	if state.StartedAt != nil {
		startedAt = state.StartedAt.UTC().UnixMilli()
	}
	if state.CompletedAt != nil {
		completedAt = state.CompletedAt.UTC().UnixMilli()
	}
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO episode_metadata_backfill(
			singleton, running, phase, cursor_ts, cursor_id, recent_since, series_scanned,
			seasons_enqueued, started_at, completed_at, updated_at
		) VALUES(1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(singleton) DO UPDATE SET
			running=excluded.running, phase=excluded.phase, cursor_ts=excluded.cursor_ts,
			cursor_id=excluded.cursor_id, recent_since=excluded.recent_since,
			series_scanned=excluded.series_scanned, seasons_enqueued=excluded.seasons_enqueued,
			started_at=excluded.started_at, completed_at=excluded.completed_at,
			updated_at=excluded.updated_at
	`, boolInt(state.Running), state.Phase, state.CursorTS, state.CursorID, state.RecentSince,
		state.SeriesScanned, state.SeasonsEnqueued, startedAt, completedAt, now.UTC().UnixMilli())
	return err
}

type episodeBackfillCandidate struct {
	SeriesID string
	SortTS   int64
}

// episodeMetadataBackfillPage returns the next keyset page of series with a
// cached episode list for one backfill phase.
func (s *Store) episodeMetadataBackfillPage(
	ctx context.Context,
	state episodeMetadataBackfillState,
	limit int,
) ([]episodeBackfillCandidate, error) {
	var query string
	var args []any
	switch state.Phase {
	case episodeBackfillPhaseWatched:
		// Continue Watching rows are a subset of watched series and sort first
		// because they carry the most recent playback.
		query = `
			SELECT watched.series_id, MAX(watched.played_at) AS last_played
			FROM (
				SELECT CASE WHEN media_type='SERIES' THEN media_id ELSE parent_series_id END AS series_id,
					played_at
				FROM account_playback_progress
				WHERE removed=0 AND media_type IN ('EPISODE', 'SERIES')
				UNION ALL
				SELECT CASE WHEN media_type='SERIES' THEN media_id ELSE parent_series_id END AS series_id,
					played_at
				FROM playback_progress
				WHERE removed=0 AND media_type IN ('EPISODE', 'SERIES')
			) watched
			JOIN episode_cache ec ON ec.series_id=watched.series_id
			WHERE watched.series_id<>''
			GROUP BY watched.series_id`
		if state.CursorID != "" {
			query += ` HAVING MAX(watched.played_at)<? OR (MAX(watched.played_at)=? AND watched.series_id>?)`
			args = append(args, state.CursorTS, state.CursorTS, state.CursorID)
		}
		query += ` ORDER BY last_played DESC, watched.series_id LIMIT ?`
	case episodeBackfillPhaseRecent:
		recency := `CASE WHEN COALESCE(m.added_at, 0)>ec.fetched_at THEN COALESCE(m.added_at, 0) ELSE ec.fetched_at END`
		query = `
			SELECT m.id, ` + recency + ` AS recency
			FROM media m
			JOIN episode_cache ec ON ec.series_id=m.id
			WHERE m.type='SERIES' AND m.hidden=0 AND ` + recency + `>=?`
		args = append(args, state.RecentSince)
		if state.CursorID != "" {
			query += ` AND (` + recency + `<? OR (` + recency + `=? AND m.id>?))`
			args = append(args, state.CursorTS, state.CursorTS, state.CursorID)
		}
		query += ` ORDER BY recency DESC, m.id LIMIT ?`
	case episodeBackfillPhaseRest:
		query = `
			SELECT m.id, 0
			FROM media m
			JOIN episode_cache ec ON ec.series_id=m.id
			WHERE m.type='SERIES' AND m.hidden=0 AND m.id>?
			ORDER BY m.id LIMIT ?`
		args = append(args, state.CursorID)
	default:
		return nil, nil
	}
	args = append(args, limit)
	rows, err := s.db.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var candidates []episodeBackfillCandidate
	for rows.Next() {
		var candidate episodeBackfillCandidate
		if err := rows.Scan(&candidate.SeriesID, &candidate.SortTS); err != nil {
			return nil, err
		}
		candidates = append(candidates, candidate)
	}
	return candidates, rows.Err()
}

func (s *Store) outstandingEpisodeMetadataJobs(ctx context.Context) (int, error) {
	var count int
	err := s.db.QueryRowContext(ctx, `
		SELECT COUNT(*) FROM workflow_jobs
		WHERE job_type=? AND state IN ('PENDING', 'RETRY_WAIT', 'LEASED')
	`, EpisodeMetadataWorkflowJobType).Scan(&count)
	return count, err
}

// EpisodeMetadataCounts is a bounded operator summary for verification. It
// never returns titles, overviews, or provider identifiers.
func (s *Store) EpisodeMetadataCounts(ctx context.Context, now time.Time) (map[string]int64, error) {
	counts := map[string]int64{}
	queries := []struct {
		prefix string
		query  string
		args   []any
	}{
		{"jobs_", `SELECT state, COUNT(*) FROM workflow_jobs WHERE job_type=? GROUP BY state`,
			[]any{EpisodeMetadataWorkflowJobType}},
		{"tmdb_seasons_", `SELECT status, COUNT(*) FROM tmdb_tv_seasons WHERE expires_at>? GROUP BY status`,
			[]any{now.UTC().UnixMilli()}},
		{"tmdb_series_", `SELECT status, COUNT(*) FROM tmdb_tv_series WHERE expires_at>? GROUP BY status`,
			[]any{now.UTC().UnixMilli()}},
		{"links_", `SELECT match_method, COUNT(*) FROM episode_tmdb_links GROUP BY match_method`, nil},
	}
	for _, item := range queries {
		rows, err := s.db.QueryContext(ctx, item.query, item.args...)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var key string
			var count int64
			if err := rows.Scan(&key, &count); err != nil {
				_ = rows.Close()
				return nil, err
			}
			counts[item.prefix+strings.ToLower(key)] = count
		}
		if err := rows.Close(); err != nil {
			return nil, err
		}
	}
	var episodes int64
	if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM tmdb_tv_episodes`).Scan(&episodes); err != nil {
		return nil, err
	}
	counts["tmdb_episodes"] = episodes
	return counts, nil
}

func sortedTMDBEpisodes(episodes []tmdbEpisodeCache) []tmdbEpisodeCache {
	sort.SliceStable(episodes, func(i, j int) bool { return episodes[i].EpisodeNumber < episodes[j].EpisodeNumber })
	return episodes
}

// OpenEpisodeMetadataMaintenanceStore opens only the main catalog database for
// the backfill command. Unlike OpenStore it performs no catalog repair or
// cleanup, so it is safe beside the running service.
func OpenEpisodeMetadataMaintenanceStore(databaseURL string) (*Store, error) {
	registerPostgresDriver()
	db, err := openPostgresDatabase(databaseURL, "openiptv-episode-metadata", 2, 1)
	if err != nil {
		return nil, fmt.Errorf("open PostgreSQL catalog database: %w", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	if err := dbmigrations.Apply(ctx, db, dbmigrations.Main); err != nil {
		_ = db.Close()
		return nil, err
	}
	return &Store{db: db}, nil
}
