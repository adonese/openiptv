package main

import (
	"context"
	"database/sql"
	"errors"
	"strconv"
	"strings"
	"time"
)

const (
	animeSeriesLabelled    = "LABELLED"
	animeSeriesNoLinks     = "NO_LINKS"
	animeSeriesNoSources   = "NO_SOURCES"
	animeSeriesUnvalidated = "UNVALIDATED"
)

// EpisodeFiller is the contract-B1 label of one anime episode.
type EpisodeFiller struct {
	Kind      string   `json:"kind"`
	Skippable bool     `json:"skippable"`
	Number    int      `json:"number"`
	Sources   []string `json:"sources"`
}

type animeSourceFetch struct {
	Status    string
	Detail    string
	FetchedAt time.Time
	ExpiresAt time.Time
}

type animeEpisodeLabel struct {
	EpisodeID      string
	SeasonNumber   int
	EpisodeNumber  int
	MALID          int64
	AbsoluteNumber int
	Kind           string
	Skippable      bool
	Sources        []string
}

type animeSeriesStatus struct {
	SeriesID  string
	TMDBID    int64
	Status    string
	Reason    string
	Labelled  int
	Skippable int
}

// animeEpisodeLink is one available provider episode with a current TMDB link.
type animeEpisodeLink struct {
	EpisodeID         string
	SeasonNumber      int
	EpisodeNumber     int
	TMDBID            int64
	TMDBSeason        int
	TMDBEpisode       int
	PreferredLanguage string
}

func (s *Store) animeSourceFetch(ctx context.Context, source, key string) (*animeSourceFetch, error) {
	var fetch animeSourceFetch
	var fetchedAt, expiresAt int64
	err := s.db.QueryRowContext(ctx, `
		SELECT status, detail, fetched_at, expires_at FROM anime_source_fetches
		WHERE source=? AND source_key=?
	`, source, key).Scan(&fetch.Status, &fetch.Detail, &fetchedAt, &expiresAt)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	fetch.FetchedAt = time.UnixMilli(fetchedAt).UTC()
	fetch.ExpiresAt = time.UnixMilli(expiresAt).UTC()
	return &fetch, nil
}

func upsertAnimeSourceFetch(ctx context.Context, tx *sql.Tx, source, key string, fetch animeSourceFetch) error {
	_, err := tx.ExecContext(ctx, `
		INSERT INTO anime_source_fetches(source, source_key, status, detail, fetched_at, expires_at)
		VALUES(?, ?, ?, ?, ?, ?)
		ON CONFLICT(source, source_key) DO UPDATE SET
			status=excluded.status, detail=excluded.detail,
			fetched_at=excluded.fetched_at, expires_at=excluded.expires_at
	`, source, key, fetch.Status, fetch.Detail, fetch.FetchedAt.UnixMilli(), fetch.ExpiresAt.UnixMilli())
	return err
}

func (s *Store) storeAnimeSourceFetch(ctx context.Context, source, key string, fetch animeSourceFetch) error {
	return withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		return upsertAnimeSourceFetch(ctx, tx, source, key, fetch)
	})
}

// replaceAnimeMappings swaps the whole Fribb mapping in one transaction.
func (s *Store) replaceAnimeMappings(ctx context.Context, mappings []animeMapping, fetch animeSourceFetch) error {
	return withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `DELETE FROM anime_mappings`); err != nil {
			return err
		}
		for start := 0; start < len(mappings); start += 200 {
			end := min(start+200, len(mappings))
			args := make([]any, 0, (end-start)*5)
			for _, mapping := range mappings[start:end] {
				var season any
				if mapping.TMDBSeason != nil {
					season = *mapping.TMDBSeason
				}
				args = append(args, mapping.MALID, mapping.TMDBID, season, mapping.TMDBOffset, mapping.Type)
			}
			if _, err := tx.ExecContext(ctx, `
				INSERT INTO anime_mappings(mal_id, tmdb_id, tmdb_season, tmdb_episode_offset, anime_type)
				VALUES `+strings.TrimSuffix(strings.Repeat("(?, ?, ?, ?, ?),", end-start), ","),
				args...); err != nil {
				return err
			}
		}
		return upsertAnimeSourceFetch(ctx, tx, AnimeSourceFribb, "anime-list-full", fetch)
	})
}

func (s *Store) animeMappingsForTMDB(ctx context.Context, tmdbID int64) ([]animeMapping, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT mal_id, tmdb_id, tmdb_season, tmdb_episode_offset, anime_type
		FROM anime_mappings WHERE tmdb_id=? ORDER BY mal_id
	`, tmdbID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var mappings []animeMapping
	for rows.Next() {
		var mapping animeMapping
		var season sql.NullInt64
		if err := rows.Scan(&mapping.MALID, &mapping.TMDBID, &season, &mapping.TMDBOffset, &mapping.Type); err != nil {
			return nil, err
		}
		if season.Valid {
			value := int(season.Int64)
			mapping.TMDBSeason = &value
		}
		mappings = append(mappings, mapping)
	}
	return mappings, rows.Err()
}

func (s *Store) replaceAnimeFillerShows(ctx context.Context, shows []animeFillerShow, fetch animeSourceFetch) error {
	return withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `DELETE FROM anime_filler_shows`); err != nil {
			return err
		}
		for _, show := range shows {
			if _, err := tx.ExecContext(ctx, `
				INSERT INTO anime_filler_shows(slug, name) VALUES(?, ?)
			`, show.Slug, show.Name); err != nil {
				return err
			}
		}
		return upsertAnimeSourceFetch(ctx, tx, AnimeSourceAnimeFillerList, "shows", fetch)
	})
}

func (s *Store) animeFillerShows(ctx context.Context) ([]animeFillerShow, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT slug, name FROM anime_filler_shows ORDER BY slug`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var shows []animeFillerShow
	for rows.Next() {
		var show animeFillerShow
		if err := rows.Scan(&show.Slug, &show.Name); err != nil {
			return nil, err
		}
		shows = append(shows, show)
	}
	return shows, rows.Err()
}

// replaceAnimeSourceEpisodes stores one source document's complete episode
// list together with its fetch ledger row.
func (s *Store) replaceAnimeSourceEpisodes(
	ctx context.Context,
	source, key string,
	episodes []animeSourceEpisode,
	fetch animeSourceFetch,
) error {
	return withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `
			DELETE FROM anime_source_episodes WHERE source=? AND source_key=?
		`, source, key); err != nil {
			return err
		}
		for start := 0; start < len(episodes); start += 200 {
			end := min(start+200, len(episodes))
			args := make([]any, 0, (end-start)*5)
			for _, episode := range episodes[start:end] {
				args = append(args, source, key, episode.Number, episode.Kind, episode.Aired)
			}
			if _, err := tx.ExecContext(ctx, `
				INSERT INTO anime_source_episodes(source, source_key, episode_number, kind, aired)
				VALUES `+strings.TrimSuffix(strings.Repeat("(?, ?, ?, ?, ?),", end-start), ","),
				args...); err != nil {
				return err
			}
		}
		return upsertAnimeSourceFetch(ctx, tx, source, key, fetch)
	})
}

func (s *Store) animeSourceEpisodes(ctx context.Context, source, key string) (map[int]animeSourceEpisode, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT episode_number, kind, aired FROM anime_source_episodes
		WHERE source=? AND source_key=?
	`, source, key)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	episodes := make(map[int]animeSourceEpisode)
	for rows.Next() {
		var episode animeSourceEpisode
		if err := rows.Scan(&episode.Number, &episode.Kind, &episode.Aired); err != nil {
			return nil, err
		}
		episodes[episode.Number] = episode
	}
	return episodes, rows.Err()
}

// animeEpisodeLinks returns the series' available episodes whose TMDB link
// still matches the provider's numbering.
func (s *Store) animeEpisodeLinks(ctx context.Context, seriesID string) ([]animeEpisodeLink, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT e.id, e.season_number, e.episode_number, l.tmdb_id, l.tmdb_season,
			l.tmdb_episode, l.preferred_language
		FROM episodes e
		JOIN episode_tmdb_links l
			ON l.episode_id=e.id AND l.season_number=e.season_number AND l.episode_number=e.episode_number
		WHERE e.series_id=? AND e.available=1
		ORDER BY e.season_number, e.episode_number, e.id
	`, seriesID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var links []animeEpisodeLink
	for rows.Next() {
		var link animeEpisodeLink
		if err := rows.Scan(&link.EpisodeID, &link.SeasonNumber, &link.EpisodeNumber, &link.TMDBID,
			&link.TMDBSeason, &link.TMDBEpisode, &link.PreferredLanguage); err != nil {
			return nil, err
		}
		links = append(links, link)
	}
	return links, rows.Err()
}

// animeTMDBSeason reads a cached TMDB season for its episode list and air
// dates, preferring the language the episode links were made in. Air dates do
// not depend on the language, and expired rows are still good enough here.
func (s *Store) animeTMDBSeason(ctx context.Context, tmdbID int64, season int, language string) (*tmdbSeasonCache, error) {
	var found string
	err := s.db.QueryRowContext(ctx, `
		SELECT language FROM tmdb_tv_seasons
		WHERE tmdb_id=? AND season_number=? AND status='FOUND'
		ORDER BY CASE WHEN language=? THEN 0 ELSE 1 END, language
		LIMIT 1
	`, tmdbID, season, language).Scan(&found)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return s.tmdbSeasonCache(ctx, tmdbID, season, found)
}

// outstandingTMDBEpisodeJobs reports whether TMDB episode matching is still
// queued for any of these provider seasons.
func (s *Store) outstandingTMDBEpisodeJobs(ctx context.Context, seriesID string, seasons []int) (bool, error) {
	if len(seasons) == 0 {
		return false, nil
	}
	args := make([]any, 0, len(seasons)+1)
	args = append(args, EpisodeMetadataWorkflowJobType)
	for _, season := range seasons {
		args = append(args, "tmdb-episodes:series:"+seriesID+":season:"+strconv.Itoa(season))
	}
	var count int
	err := s.db.QueryRowContext(ctx, `
		SELECT COUNT(*) FROM workflow_jobs
		WHERE job_type=? AND dedup_key IN (`+placeholders(len(seasons))+`)
			AND state IN ('PENDING', 'LEASED', 'RETRY_WAIT')
	`, args...).Scan(&count)
	return count > 0, err
}

// replaceAnimeSeriesLabels makes the series' labels exactly the latest
// resolution and records why. A series without labels also loses its AniSkip
// segments, which were keyed by the same numbering.
func (s *Store) replaceAnimeSeriesLabels(
	ctx context.Context,
	status animeSeriesStatus,
	labels []animeEpisodeLabel,
	now time.Time,
) error {
	now = now.UTC().Truncate(time.Millisecond)
	return withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `DELETE FROM anime_episode_labels WHERE series_id=?`, status.SeriesID); err != nil {
			return err
		}
		for start := 0; start < len(labels); start += 100 {
			end := min(start+100, len(labels))
			args := make([]any, 0, (end-start)*11)
			for _, label := range labels[start:end] {
				args = append(args, label.EpisodeID, status.SeriesID, label.SeasonNumber, label.EpisodeNumber,
					label.MALID, label.AbsoluteNumber, label.Kind, boolInt(label.Skippable),
					strings.Join(label.Sources, ","), animeFillerAlgorithmVersion, now.UnixMilli())
			}
			if _, err := tx.ExecContext(ctx, `
				INSERT INTO anime_episode_labels(
					episode_id, series_id, season_number, episode_number, mal_id, absolute_number,
					kind, skippable, sources, algorithm_version, resolved_at
				) VALUES `+strings.TrimSuffix(strings.Repeat("(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?),", end-start), ","),
				args...); err != nil {
				return err
			}
		}
		if len(labels) == 0 {
			if _, err := tx.ExecContext(ctx, `
				DELETE FROM media_segments
				WHERE source=? AND media_id IN (SELECT id FROM episodes WHERE series_id=?)
			`, MediaSegmentSourceAniSkip, status.SeriesID); err != nil {
				return err
			}
		}
		if status.Status == "" {
			_, err := tx.ExecContext(ctx, `DELETE FROM anime_series_status WHERE series_id=?`, status.SeriesID)
			return err
		}
		_, err := tx.ExecContext(ctx, `
			INSERT INTO anime_series_status(
				series_id, tmdb_id, status, reason, labelled_episodes, skippable_episodes, resolved_at
			) VALUES(?, ?, ?, ?, ?, ?, ?)
			ON CONFLICT(series_id) DO UPDATE SET
				tmdb_id=excluded.tmdb_id, status=excluded.status, reason=excluded.reason,
				labelled_episodes=excluded.labelled_episodes,
				skippable_episodes=excluded.skippable_episodes, resolved_at=excluded.resolved_at
		`, status.SeriesID, status.TMDBID, status.Status, boundedUTF8(status.Reason, 1024),
			status.Labelled, status.Skippable, now.UnixMilli())
		return err
	})
}

// animeSeriesIDs lists series whose TMDB-linked episodes belong to a show in
// the anime mapping.
func (s *Store) animeSeriesIDs(ctx context.Context) ([]string, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT DISTINCT l.series_id FROM episode_tmdb_links l
		WHERE l.tmdb_id IN (SELECT tmdb_id FROM anime_mappings)
		ORDER BY l.series_id
	`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	return ids, rows.Err()
}

func (s *Store) animeTMDBMapped(ctx context.Context, tmdbID int64) (bool, error) {
	var count int
	err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM anime_mappings WHERE tmdb_id=?`, tmdbID).Scan(&count)
	return count > 0, err
}

// animeAniSkipTargets lists labelled episodes whose number MyAnimeList
// confirmed, with what an AniSkip match needs.
type animeAniSkipTarget struct {
	Episode        Episode
	MALID          int64
	AbsoluteNumber int
}

func (s *Store) animeAniSkipTargets(ctx context.Context, seriesID string) ([]animeAniSkipTarget, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT e.id, e.season_number, e.episode_number, e.duration_ms, l.mal_id, l.absolute_number
		FROM anime_episode_labels l
		JOIN episodes e
			ON e.id=l.episode_id AND e.season_number=l.season_number AND e.episode_number=l.episode_number
		WHERE l.series_id=? AND e.available=1 AND l.sources LIKE '%myanimelist%'
		ORDER BY l.absolute_number, e.id
	`, seriesID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var targets []animeAniSkipTarget
	for rows.Next() {
		var target animeAniSkipTarget
		var duration sql.NullInt64
		if err := rows.Scan(&target.Episode.ID, &target.Episode.SeasonNumber, &target.Episode.EpisodeNumber,
			&duration, &target.MALID, &target.AbsoluteNumber); err != nil {
			return nil, err
		}
		if duration.Valid && duration.Int64 > 0 {
			value := duration.Int64
			target.Episode.DurationMS = &value
		}
		target.Episode.SeriesID = seriesID
		targets = append(targets, target)
	}
	return targets, rows.Err()
}

// deleteStaleAniSkipSegments removes AniSkip segments from series episodes
// that are no longer AniSkip targets.
func (s *Store) deleteStaleAniSkipSegments(ctx context.Context, seriesID string, keep []string) error {
	args := []any{MediaSegmentSourceAniSkip, seriesID}
	query := `DELETE FROM media_segments WHERE source=? AND media_id IN (SELECT id FROM episodes WHERE series_id=?)`
	if len(keep) > 0 {
		query += ` AND media_id NOT IN (` + placeholders(len(keep)) + `)`
		for _, id := range keep {
			args = append(args, id)
		}
	}
	_, err := s.db.ExecContext(ctx, query, args...)
	return err
}

// animeFillerLabels reads current labels for these episodes. A label whose
// provider numbering changed since it was resolved is ignored.
func animeFillerLabels(ctx context.Context, queryer sqlQueryer, episodes []*Episode) (map[string]*EpisodeFiller, error) {
	byID := make(map[string]*EpisodeFiller)
	for start := 0; start < len(episodes); start += 1000 {
		end := min(start+1000, len(episodes))
		args := make([]any, 0, end-start)
		for _, episode := range episodes[start:end] {
			args = append(args, episode.ID)
		}
		rows, err := queryer.QueryContext(ctx, `
			SELECT episode_id, season_number, episode_number, absolute_number, kind, skippable, sources
			FROM anime_episode_labels WHERE episode_id IN (`+placeholders(end-start)+`)
		`, args...)
		if err != nil {
			return nil, err
		}
		numbers := make(map[string][2]int, end-start)
		for _, episode := range episodes[start:end] {
			numbers[episode.ID] = [2]int{episode.SeasonNumber, episode.EpisodeNumber}
		}
		for rows.Next() {
			var id, kind, sources string
			var season, number, absolute, skippable int
			if err := rows.Scan(&id, &season, &number, &absolute, &kind, &skippable, &sources); err != nil {
				_ = rows.Close()
				return nil, err
			}
			if numbers[id] != [2]int{season, number} {
				continue
			}
			byID[id] = &EpisodeFiller{
				Kind: kind, Skippable: intBool(skippable), Number: absolute,
				Sources: strings.Split(sources, ","),
			}
		}
		if err := rows.Close(); err != nil {
			return nil, err
		}
		if err := rows.Err(); err != nil {
			return nil, err
		}
	}
	return byID, nil
}

// AttachAnimeFillerLabels sets Episode.Filler on episodes about to be served.
func (s *Store) AttachAnimeFillerLabels(ctx context.Context, episodes []Episode) error {
	if len(episodes) == 0 {
		return nil
	}
	pointers := make([]*Episode, len(episodes))
	for index := range episodes {
		pointers[index] = &episodes[index]
	}
	labels, err := animeFillerLabels(ctx, s.db, pointers)
	if err != nil {
		return err
	}
	for _, episode := range pointers {
		episode.Filler = labels[episode.ID]
	}
	return nil
}

// attachFeedAnimeFiller labels the episodes embedded in feed items.
func attachFeedAnimeFiller(ctx context.Context, queryer sqlQueryer, sections []FeedSection) error {
	var episodes []*Episode
	for i := range sections {
		for j := range sections[i].Items {
			if episode := sections[i].Items[j].Episode; episode != nil {
				episodes = append(episodes, episode)
			}
		}
	}
	if len(episodes) == 0 {
		return nil
	}
	labels, err := animeFillerLabels(ctx, queryer, episodes)
	if err != nil {
		return err
	}
	for _, episode := range episodes {
		episode.Filler = labels[episode.ID]
	}
	return nil
}
