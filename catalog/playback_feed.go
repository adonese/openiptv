package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"log"
	"sort"
	"strconv"
	"strings"
	"time"
)

const (
	singleHouseholdProfileID  = defaultProfileID
	progressOperationUpsert   = "UPSERT"
	progressOperationRemove   = "REMOVE"
	progressCompletionRatio   = 0.92
	maxProgressEventIDLength  = 128
	playbackEventRetention    = 120 * 24 * time.Hour
	playbackEventPruneEvery   = 24 * time.Hour
	maximumFuturePlayedAtSkew = 5 * time.Minute
)

var (
	ErrProgressTargetNotFound       = errors.New("progress target not found")
	ErrUnsupportedProgressType      = errors.New("progress is supported only for movies and episodes")
	ErrProgressStateNotFound        = errors.New("progress state not found")
	ErrProgressEventConflict        = errors.New("event_id was already used for a different mutation")
	ErrUnsupportedFeedType          = errors.New("feed content_type must be MOVIE or SERIES")
	ErrUnsupportedFeedLayout        = errors.New("feed layout must be browse")
	ErrBrowseLayoutCursor           = errors.New("cursor is not supported with layout=browse")
	errEpisodeSnapshotSourceChanged = errors.New("episode source changed while loading")
)

type progressTarget struct {
	MediaID        string
	MediaType      string
	ParentSeriesID string
	DurationMS     int64
}

type playbackMutation struct {
	Operation      string
	PositionMS     int64
	DurationMS     int64
	Completed      bool
	PlayedAt       time.Time
	ClientPlayedAt time.Time
	EventID        string
}

type feedOptions struct {
	Limit                int
	IncludeLocked        bool
	ProfileID            string
	ContentType          string
	AccountScope         *AccountScope
	RecommendationCursor recommendationCursor
	ContinuationOnly     bool
	// Layout is "" for the ranked-row feed or feedLayoutBrowse.
	Layout string
}

type cachedEpisode struct {
	Episode
	SeriesLogoURL          string
	SeriesBackdropURL      string
	SeriesGenre            string
	SeriesCategoryRemoteID string
	SeriesLocked           bool
}

type sqlQueryer interface {
	QueryContext(context.Context, string, ...any) (*sql.Rows, error)
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

// CacheEpisodes records the server identities and playback snapshots returned
// by the upstream series endpoint. The cache deliberately survives catalog
// replacement so episode progress and next-episode promotion remain resolvable.
func (s *Store) CacheEpisodes(ctx context.Context, series Media, episodes []Episode) error {
	if series.Type != ContentSeries {
		return ErrUnsupportedProgressType
	}
	if err := s.ensureContentIdentities(ctx); err != nil {
		return err
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead})
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var currentSourceHash string
	var currentType string
	var currentProviderID int64
	sourceErr := tx.QueryRowContext(ctx, `SELECT source_hash, type, provider_id FROM media
		WHERE id=?`, series.ID).Scan(&currentSourceHash, &currentType, &currentProviderID)
	if sourceErr != nil && !errors.Is(sourceErr, sql.ErrNoRows) {
		return sourceErr
	}
	if sourceErr == nil {
		if currentType != ContentSeries || currentProviderID != series.ProviderID ||
			strings.TrimSpace(series.SourceHash) != "" && series.SourceHash != currentSourceHash {
			return ErrProgressTargetNotFound
		}
		series.SourceHash = currentSourceHash
	}
	advanceEpoch := false
	seriesIdentity := identityForMedia(series)
	if stored, identityErr := contentIdentityByID(ctx, tx, series.ID); identityErr == nil {
		seriesIdentity = stored
	} else if !errors.Is(identityErr, sql.ErrNoRows) {
		return identityErr
	} else if err := putContentIdentity(ctx, tx, seriesIdentity); err != nil {
		return err
	} else {
		advanceEpoch = true
	}
	existingProbeInfo, err := s.existingEpisodeProbeInfo(ctx, tx, series.ID)
	if err != nil {
		return err
	}

	fetchedAtTime := time.Now().UTC().Truncate(time.Millisecond)
	fetchedAt := fetchedAtTime.UnixMilli()
	technicalExpiresAt := fetchedAtTime.Add(technicalInfoFreshFor)
	if _, err := tx.ExecContext(ctx, `UPDATE episodes SET available=0 WHERE series_id=?`, series.ID); err != nil {
		return err
	}
	episodeIdentities := make([]contentIdentity, 0, len(episodes))
	incomingIDs := make(map[string]bool, len(episodes))
	for index := range episodes {
		episode := &episodes[index]
		if episode.ID == "" || episode.SeriesRemoteID == "" {
			return errors.New("episode id and series_remote_id are required")
		}
		episode.SeriesID = series.ID
		episode.SeriesName = series.Name
		streamHash := streamSourceHash(episode.StreamURL, episode.Headers)
		existing := existingProbeInfo[episode.ID]
		incomingIDs[episode.ID] = true
		if !existing.Available {
			advanceEpoch = true
		}
		if existing.SourceHash == streamHash && existing.TechnicalInfo != nil &&
			existing.TechnicalInfo.Source == TechnicalInfoSourceFFprobe &&
			(existing.TechnicalInfo.ExpiresAt == nil || fetchedAtTime.Before(*existing.TechnicalInfo.ExpiresAt)) {
			episode.TechnicalInfo = existing.TechnicalInfo
		} else {
			// FFPROBE facts are trusted only when loaded from the row whose
			// fingerprint matched above. CacheEpisodes otherwise handles provider
			// input, so accepting an incoming FFPROBE source could carry a stale
			// measurement onto a replaced stream URL.
			if episode.TechnicalInfo != nil && episode.TechnicalInfo.Source == TechnicalInfoSourceFFprobe {
				episode.TechnicalInfo = nil
			}
			episode.TechnicalInfo = technicalInfoWithFreshness(
				episode.TechnicalInfo, fetchedAtTime, technicalExpiresAt, fetchedAtTime,
			)
		}
		rawTechnicalInfo, err := technicalInfoJSON(episode.TechnicalInfo)
		if err != nil {
			return err
		}
		_, err = tx.ExecContext(ctx, `
			INSERT INTO episodes(
				id, provider_id, series_id, series_remote_id, series_name, series_logo_url,
				series_backdrop_url, series_genre, series_category_remote_id, series_locked,
				season_number, episode_number, name, stream_url, container_extension, plot,
				image_url, duration_ms, rating, headers_json, technical_info_json,
				stream_source_hash, available, fetched_at
			) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
			ON CONFLICT(id) DO UPDATE SET
				provider_id=excluded.provider_id,
				series_id=excluded.series_id,
				series_remote_id=excluded.series_remote_id,
				series_name=excluded.series_name,
				series_logo_url=excluded.series_logo_url,
				series_backdrop_url=excluded.series_backdrop_url,
				series_genre=excluded.series_genre,
				series_category_remote_id=excluded.series_category_remote_id,
				series_locked=excluded.series_locked,
				season_number=excluded.season_number,
				episode_number=excluded.episode_number,
				name=excluded.name,
				stream_url=excluded.stream_url,
				container_extension=excluded.container_extension,
				plot=excluded.plot,
				image_url=excluded.image_url,
				duration_ms=excluded.duration_ms,
				rating=excluded.rating,
				headers_json=excluded.headers_json,
				technical_info_json=excluded.technical_info_json,
				stream_tracks_json=CASE WHEN episodes.stream_source_hash=excluded.stream_source_hash
					THEN episodes.stream_tracks_json END,
				stream_source_hash=excluded.stream_source_hash,
				available=1,
				fetched_at=excluded.fetched_at
		`, episode.ID, episode.ProviderID, episode.SeriesID, episode.SeriesRemoteID,
			episode.SeriesName, series.LogoURL, series.BackdropURL, series.Genre,
			series.CategoryRemoteID, boolInt(series.Locked), episode.SeasonNumber,
			episode.EpisodeNumber, episode.Name, episode.StreamURL,
			episode.ContainerExtension, episode.Plot, episode.ImageURL,
			nullableInt64(episode.DurationMS), nullableFloat64(episode.Rating),
			jsonMap(episode.Headers), rawTechnicalInfo, streamHash, fetchedAt)
		if err != nil {
			return err
		}
		identity := seriesIdentity
		identity.MediaID, identity.MediaType, identity.ParentSeriesID = episode.ID, MediaTypeEpisode, series.ID
		identity.Season, identity.Episode = episode.SeasonNumber, episode.EpisodeNumber
		episodeIdentities = append(episodeIdentities, identity)
	}
	// Availability changes can remove or introduce duplicate coordinates,
	// changing progress aliases even when retained identities are unchanged.
	for id, existing := range existingProbeInfo {
		if existing.Available && !incomingIDs[id] {
			advanceEpoch = true
			break
		}
	}
	identitiesChanged, err := putContentIdentitiesCountingChanges(ctx, tx, episodeIdentities)
	if err != nil {
		return err
	}
	advanceEpoch = advanceEpoch || identitiesChanged > 0
	seriesTechnicalInfo := summarizeEpisodeTechnicalInfo(episodes, fetchedAtTime)
	seriesTechnicalInfo = technicalInfoWithFreshness(
		seriesTechnicalInfo, fetchedAtTime, technicalExpiresAt, fetchedAtTime,
	)
	rawSeriesTechnicalInfo, err := technicalInfoJSON(seriesTechnicalInfo)
	if err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `
		INSERT INTO episode_cache(series_id, fetched_at, episode_count, source_hash, technical_info_json)
		VALUES(?, ?, ?, ?, ?)
		ON CONFLICT(series_id) DO UPDATE SET
			fetched_at=excluded.fetched_at,
			episode_count=excluded.episode_count,
			source_hash=excluded.source_hash,
			technical_info_json=excluded.technical_info_json
	`, series.ID, fetchedAt, len(episodes), series.SourceHash, rawSeriesTechnicalInfo); err != nil {
		return err
	}
	if strings.TrimSpace(series.SourceHash) != "" {
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO technical_info_refresh_queue(
				media_id, provider_id, source_hash, due_at, attempt_count, priority, last_attempt_at
			) VALUES(?, ?, ?, ?, 0, 0, ?)
			ON CONFLICT(media_id) DO UPDATE SET
				provider_id=excluded.provider_id,
				source_hash=excluded.source_hash,
				due_at=excluded.due_at,
				attempt_count=0,
				priority=0,
				last_attempt_at=excluded.last_attempt_at
		`, series.ID, series.ProviderID, series.SourceHash, technicalExpiresAt.UnixMilli(), fetchedAt); err != nil {
			return err
		}
	}
	if _, err := enqueueRequestedSeriesProbeJobsTx(ctx, tx, series, fetchedAtTime); err != nil {
		return err
	}
	// Refreshing an unchanged collection must not advance the epoch. A change
	// is logged by the series' work keys (its episodes share them), so the
	// next reconcile re-checks only progress that may alias this series.
	if advanceEpoch {
		if err := bumpContentIdentityEpochFor(ctx, tx, []contentIdentity{seriesIdentity}); err != nil {
			return err
		}
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	if advanceEpoch {
		s.markContentIdentityChange()
	}
	return nil
}

func nullableInt64(value *int64) any {
	if value == nil {
		return nil
	}
	return *value
}

func nullableFloat64(value *float64) any {
	if value == nil {
		return nil
	}
	return *value
}

func (s *Store) EpisodeByID(ctx context.Context, id string) (*Episode, error) {
	episode, err := cachedEpisodeByID(ctx, s.db, id)
	if err != nil || episode == nil {
		return nil, err
	}
	result := episode.Episode
	return &result, nil
}

// AvailableEpisodeForSeries resolves one episode only when it belongs to the
// requested series, remains available in that series' latest successful
// snapshot, and that snapshot still matches the current catalog source.
func (s *Store) AvailableEpisodeForSeries(ctx context.Context, series Media, episodeID string) (*Episode, error) {
	return availableEpisodeForSeries(ctx, s.db, series, episodeID)
}

func availableEpisodeForSeries(ctx context.Context, queryer sqlQueryer, series Media, episodeID string) (*Episode, error) {
	row := queryer.QueryRowContext(ctx, `
		SELECT e.id, e.provider_id, e.series_id, e.series_remote_id, e.series_name,
			e.series_logo_url, e.series_backdrop_url, e.series_genre, e.series_category_remote_id,
			e.series_locked, e.season_number, e.episode_number, e.name, e.stream_url,
			e.container_extension, e.plot, e.image_url, e.duration_ms, e.rating, e.headers_json,
			e.technical_info_json, ''
		FROM episodes e
		JOIN episode_cache ec
			ON ec.series_id=e.series_id AND ec.source_hash=?
		WHERE e.id=? AND e.series_id=? AND e.provider_id=? AND e.available=1
	`, series.SourceHash, strings.TrimSpace(episodeID), series.ID, series.ProviderID)
	cached, err := scanCachedEpisode(row)
	if err != nil || cached == nil {
		return nil, err
	}
	result := cached.Episode
	return &result, nil
}

// A single target carries its current root proof from the same read snapshot.
// Reused raw IDs do not prove that an old client intent still names this work.
func (s *Store) seriesEpisodeWithExactWork(ctx context.Context, seriesID, episodeID string) (*Episode, error) {
	if err := s.ensureContentIdentities(ctx); err != nil {
		return nil, err
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	// An inherited read memo may describe an older transaction on the same
	// caller context. The proof must be built entirely inside this snapshot.
	var scope *AccountScope
	if account, found := ctx.Value(accountScopeContextKey{}).(AccountScope); found {
		scope = &account
	}
	ctx = withProgressIdentityReads(ctx, scope)
	episode, err := seriesEpisodeWithExactWork(ctx, tx, seriesID, episodeID)
	if err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return episode, nil
}

func seriesEpisodeWithExactWork(ctx context.Context, queryer sqlQueryer, seriesID, episodeID string) (*Episode, error) {
	series, err := currentMediaByID(ctx, queryer, seriesID)
	if err != nil {
		return nil, err
	}
	if series == nil || series.Hidden {
		return nil, ErrProgressTargetNotFound
	}
	if series.Type != ContentSeries {
		return nil, ErrUnsupportedProgressType
	}
	episode, err := availableEpisodeForSeries(ctx, queryer, *series, episodeID)
	if err != nil || episode == nil {
		return nil, err
	}
	roots := []Media{*series}
	if err := attachMediaExactWork(ctx, queryer, roots); err != nil {
		return nil, err
	}
	if roots[0].ExactWork == nil {
		return nil, ErrProgressTargetNotFound
	}
	episode.ExactWork = roots[0].ExactWork
	return episode, nil
}

func (s *Store) EpisodesForSeries(ctx context.Context, seriesID string) ([]Episode, error) {
	return episodesForSeries(ctx, s.db, seriesID, 0)
}

func episodesForSeries(ctx context.Context, queryer sqlQueryer, seriesID string, providerID int64) ([]Episode, error) {
	where := "series_id=? AND available=1"
	args := []any{seriesID}
	if providerID > 0 {
		where += " AND provider_id=?"
		args = append(args, providerID)
	}
	rows, err := queryer.QueryContext(ctx, `
		SELECT id, provider_id, series_id, series_remote_id, series_name,
			series_logo_url, series_backdrop_url, series_genre, series_category_remote_id,
			series_locked, season_number, episode_number, name, stream_url,
			container_extension, plot, image_url, duration_ms, rating, headers_json,
			technical_info_json, ''
		FROM episodes
		WHERE `+where+`
		ORDER BY season_number, episode_number, id
	`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var episodes []Episode
	for rows.Next() {
		cached, err := scanCachedEpisode(rows)
		if err != nil {
			return nil, err
		}
		episodes = append(episodes, cached.Episode)
	}
	return episodes, rows.Err()
}

func (s *Store) seriesEpisodesWithExactWork(ctx context.Context, expected Media, maxAge time.Duration) (seriesEpisodeSnapshot, bool, error) {
	if err := s.ensureContentIdentities(ctx); err != nil {
		return seriesEpisodeSnapshot{}, false, err
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return seriesEpisodeSnapshot{}, false, err
	}
	defer tx.Rollback()
	var scope *AccountScope
	if account, found := ctx.Value(accountScopeContextKey{}).(AccountScope); found {
		scope = &account
	}
	ctx = withProgressIdentityReads(ctx, scope)
	result, found, err := seriesEpisodesWithExactWork(ctx, tx, expected, maxAge)
	if err != nil {
		return seriesEpisodeSnapshot{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return seriesEpisodeSnapshot{}, false, err
	}
	return result, found, nil
}

// Bind the complete collection once to its current root. The expected source
// prevents a refresh for an old catalog entry from publishing another work.
func seriesEpisodesWithExactWork(ctx context.Context, queryer sqlQueryer, expected Media, maxAge time.Duration) (seriesEpisodeSnapshot, bool, error) {
	series, err := currentMediaByID(ctx, queryer, expected.ID)
	if err != nil {
		return seriesEpisodeSnapshot{}, false, err
	}
	if series == nil || series.Hidden {
		return seriesEpisodeSnapshot{}, false, ErrProgressTargetNotFound
	}
	if series.Type != ContentSeries {
		return seriesEpisodeSnapshot{}, false, ErrUnsupportedProgressType
	}
	if series.ProviderID != expected.ProviderID || series.SourceHash != expected.SourceHash {
		return seriesEpisodeSnapshot{}, false, errEpisodeSnapshotSourceChanged
	}
	var fetchedAt int64
	var count int
	err = queryer.QueryRowContext(ctx, `SELECT fetched_at,episode_count FROM episode_cache
		WHERE series_id=? AND source_hash=?`, series.ID, series.SourceHash).Scan(&fetchedAt, &count)
	if errors.Is(err, sql.ErrNoRows) {
		return seriesEpisodeSnapshot{}, false, nil
	}
	if err != nil {
		return seriesEpisodeSnapshot{}, false, err
	}
	if maxAge > 0 && time.UnixMilli(fetchedAt).Before(time.Now().UTC().Add(-maxAge)) {
		return seriesEpisodeSnapshot{}, false, nil
	}
	episodes, err := episodesForSeries(ctx, queryer, series.ID, series.ProviderID)
	if err != nil {
		return seriesEpisodeSnapshot{}, false, err
	}
	if len(episodes) != count {
		// Treat an incomplete derived snapshot as a cache miss so even an
		// ordinary browse can repair it. Returning a storage error here would
		// prevent explicit refresh from reaching the provider as well.
		return seriesEpisodeSnapshot{}, false, nil
	}
	roots := []Media{*series}
	if err := attachMediaExactWork(ctx, queryer, roots); err != nil {
		return seriesEpisodeSnapshot{}, false, err
	}
	if roots[0].ExactWork == nil {
		return seriesEpisodeSnapshot{}, false, ErrProgressTargetNotFound
	}
	return seriesEpisodeSnapshot{
		ListResponse: ListResponse[Episode]{Items: episodes, ExactWork: roots[0].ExactWork},
		NeedsRefresh: seriesEpisodeRevisionNeedsRefresh(*series, time.UnixMilli(fetchedAt)),
	}, true, nil
}

func (s *Store) StaleEpisodesForSeries(
	ctx context.Context,
	seriesID string,
	sourceHash string,
) ([]Episode, bool, error) {
	var expectedCount int
	err := s.db.QueryRowContext(ctx, `
		SELECT episode_count
		FROM episode_cache
		WHERE series_id=? AND source_hash=?
	`, seriesID, sourceHash).Scan(&expectedCount)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, false, nil
	}
	if err != nil {
		return nil, false, err
	}
	episodes, err := s.EpisodesForSeries(ctx, seriesID)
	if err != nil {
		return nil, false, err
	}
	if len(episodes) != expectedCount {
		return nil, false, errors.New("episode cache is incomplete")
	}
	return episodes, true, nil
}

func (s *Store) FreshEpisodesForSeries(
	ctx context.Context,
	seriesID string,
	sourceHash string,
	maxAge time.Duration,
) ([]Episode, bool, error) {
	if maxAge <= 0 {
		return nil, false, nil
	}
	var fetchedAt int64
	var expectedCount int
	err := s.db.QueryRowContext(ctx, `
		SELECT fetched_at, episode_count
		FROM episode_cache
		WHERE series_id=? AND source_hash=?
	`, seriesID, sourceHash).Scan(&fetchedAt, &expectedCount)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, false, nil
	}
	if err != nil {
		return nil, false, err
	}
	if time.UnixMilli(fetchedAt).Before(time.Now().UTC().Add(-maxAge)) {
		return nil, false, nil
	}
	episodes, err := s.EpisodesForSeries(ctx, seriesID)
	if err != nil {
		return nil, false, err
	}
	if len(episodes) != expectedCount {
		return nil, false, errors.New("episode cache is incomplete")
	}
	return episodes, true, nil
}

func cachedEpisodeByID(ctx context.Context, queryer sqlQueryer, id string) (*cachedEpisode, error) {
	row := queryer.QueryRowContext(ctx, `
		SELECT id, provider_id, series_id, series_remote_id, series_name,
			series_logo_url, series_backdrop_url, series_genre, series_category_remote_id,
			series_locked, season_number, episode_number, name, stream_url,
			container_extension, plot, image_url, duration_ms, rating, headers_json,
			technical_info_json, COALESCE(stream_tracks_json, '')
		FROM episodes
		WHERE id=?
	`, id)
	episode, err := scanCachedEpisode(row)
	if episode != nil && !catalogProviderVisible(ctx, episode.ProviderID) {
		return nil, nil
	}
	return episode, err
}

// The last column is the probe's track list: only the single-episode lookup selects it; lists
// and next-episode candidates select an empty string so a season's response stays small.
func scanCachedEpisode(row rowScanner) (*cachedEpisode, error) {
	var cached cachedEpisode
	var locked int
	var duration sql.NullInt64
	var rating sql.NullFloat64
	var rawHeaders, rawTechnicalInfo, rawStreamTracks string
	if err := row.Scan(
		&cached.ID, &cached.ProviderID, &cached.SeriesID, &cached.SeriesRemoteID,
		&cached.SeriesName, &cached.SeriesLogoURL, &cached.SeriesBackdropURL,
		&cached.SeriesGenre, &cached.SeriesCategoryRemoteID, &locked,
		&cached.SeasonNumber, &cached.EpisodeNumber, &cached.Name, &cached.StreamURL,
		&cached.ContainerExtension, &cached.Plot, &cached.ImageURL, &duration, &rating,
		&rawHeaders, &rawTechnicalInfo, &rawStreamTracks,
	); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return nil, nil
		}
		return nil, err
	}
	cached.DisplayTitle = displayEpisodeTitle(cached.Episode)
	cached.SeriesLocked = intBool(locked)
	if duration.Valid {
		value := duration.Int64
		cached.DurationMS = &value
	}
	if rating.Valid {
		value := rating.Float64
		cached.Rating = &value
	}
	cached.Headers = parseStringMap(rawHeaders)
	technicalInfo, err := parseTechnicalInfoJSON(rawTechnicalInfo, time.Time{})
	if err != nil {
		return nil, fmt.Errorf("decode cached episode technical info: %w", err)
	}
	if technicalInfo != nil && technicalInfo.ExpiresAt != nil && !time.Now().UTC().Before(*technicalInfo.ExpiresAt) {
		technicalInfo = nil
	}
	cached.TechnicalInfo = technicalInfo
	cached.StreamTracks = parseEpisodeStreamTracks(rawStreamTracks, time.Now().UTC())
	return &cached, nil
}

func (s *Store) PutProgress(ctx context.Context, mediaID string, request ProgressMutationRequest) (PlaybackState, bool, error) {
	target, err := s.resolveProgressTarget(ctx, strings.TrimSpace(mediaID), false)
	if err != nil {
		return PlaybackState{}, false, err
	}
	mutation := playbackMutation{
		Operation:  progressOperationUpsert,
		PositionMS: request.PositionMS,
		DurationMS: request.DurationMS,
		Completed:  request.Completed,
		PlayedAt:   request.PlayedAt,
		EventID:    strings.TrimSpace(request.EventID),
	}
	return s.applyPlaybackMutation(ctx, target, mutation)
}

func (s *Store) RemoveProgress(ctx context.Context, mediaID string, request RemoveProgressRequest) (PlaybackState, bool, error) {
	mediaID = strings.TrimSpace(mediaID)
	target, err := s.resolveProgressTarget(ctx, mediaID, true)
	if errors.Is(err, ErrProgressTargetNotFound) {
		state, stateErr := s.PlaybackState(ctx, mediaID)
		if stateErr != nil {
			return PlaybackState{}, false, err
		}
		target = progressTarget{
			MediaID:        state.MediaID,
			MediaType:      state.MediaType,
			ParentSeriesID: state.ParentSeriesID,
			DurationMS:     state.DurationMS,
		}
	} else if err != nil {
		return PlaybackState{}, false, err
	}
	return s.applyPlaybackMutation(ctx, target, playbackMutation{
		Operation: progressOperationRemove,
		PlayedAt:  request.PlayedAt,
		EventID:   strings.TrimSpace(request.EventID),
	})
}

func (s *Store) resolveProgressTarget(ctx context.Context, mediaID string, allowSeries bool) (progressTarget, error) {
	if mediaID == "" {
		return progressTarget{}, ErrProgressTargetNotFound
	}
	row := s.db.QueryRowContext(ctx, `
		SELECT m.type, m.duration_ms, m.provider_id
		FROM media m
		JOIN providers p ON p.id=m.provider_id
		WHERE m.id=? AND m.generation=p.generation
	`, mediaID)
	var mediaType string
	var duration sql.NullInt64
	var providerID int64
	err := row.Scan(&mediaType, &duration, &providerID)
	if err == nil {
		if !catalogProviderVisible(ctx, providerID) {
			return progressTarget{}, ErrProgressTargetNotFound
		}
		if mediaType != ContentMovie && !(allowSeries && mediaType == ContentSeries) {
			return progressTarget{}, ErrUnsupportedProgressType
		}
		target := progressTarget{MediaID: mediaID, MediaType: mediaType}
		if duration.Valid {
			target.DurationMS = duration.Int64
		}
		return target, nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return progressTarget{}, err
	}
	episode, err := cachedEpisodeByID(ctx, s.db, mediaID)
	if err != nil {
		return progressTarget{}, err
	}
	if episode == nil {
		return progressTarget{}, ErrProgressTargetNotFound
	}
	target := progressTarget{
		MediaID:        episode.ID,
		MediaType:      MediaTypeEpisode,
		ParentSeriesID: episode.SeriesID,
	}
	if episode.DurationMS != nil {
		target.DurationMS = *episode.DurationMS
	}
	return target, nil
}

func validatePlaybackMutation(mutation playbackMutation) error {
	if mutation.Operation != progressOperationUpsert && mutation.Operation != progressOperationRemove {
		return errors.New("invalid progress operation")
	}
	if mutation.EventID == "" {
		return errors.New("event_id is required")
	}
	if len(mutation.EventID) > maxProgressEventIDLength {
		return fmt.Errorf("event_id must be at most %d characters", maxProgressEventIDLength)
	}
	if mutation.PlayedAt.IsZero() {
		return errors.New("played_at is required")
	}
	if mutation.PositionMS < 0 {
		return errors.New("position_ms must not be negative")
	}
	if mutation.DurationMS < 0 {
		return errors.New("duration_ms must not be negative")
	}
	return nil
}

func (s *Store) applyPlaybackMutation(ctx context.Context, target progressTarget, mutation playbackMutation) (PlaybackState, bool, error) {
	state, applied, err := s.applySharedPlaybackMutation(ctx, nil, target, mutation)
	state, err = s.playbackStateTransport(ctx, nil, state, err)
	return state, applied, err
}

// PrunePlaybackEvents bounds the idempotency ledger while retaining the event
// behind every canonical state, even when that state is older than the normal
// offline retry window. Deleting ledger rows cannot change playback_progress.
func (s *Store) PrunePlaybackEvents(ctx context.Context, now time.Time) (int64, error) {
	cutoff := now.UTC().Add(-playbackEventRetention).UnixMilli()
	result, err := s.db.ExecContext(ctx, `
		DELETE FROM playback_events
		WHERE event_id IN (
			SELECT candidate.event_id
			FROM playback_events AS candidate
			WHERE candidate.received_at < ?
				-- Future-clock events are clamped. Retain their ids beyond the
				-- normal window so a very late identical retry cannot be clamped
				-- to a newer receipt time and incorrectly win canonical LWW state.
				AND candidate.client_played_at = candidate.played_at
				AND NOT EXISTS (
					SELECT 1
					FROM playback_progress
					WHERE playback_progress.event_id=candidate.event_id
				)
				AND NOT EXISTS (
					SELECT 1 FROM content_progress_work_states w
					WHERE w.subject_id='' AND w.profile_id='' AND w.event_id=candidate.event_id
				)
			ORDER BY candidate.received_at, candidate.event_id
			LIMIT 10000
		)
	`, cutoff)
	if err != nil {
		return 0, err
	}
	count, err := result.RowsAffected()
	if err != nil {
		return 0, err
	}
	if err := s.pruneProgressOrigins(ctx, false); err != nil {
		return count, err
	}
	return count, nil
}

func (s *Store) maybePrunePlaybackEvents(now time.Time) {
	s.playbackMaintenanceMu.Lock()
	if !s.lastPlaybackEventPrune.IsZero() && now.Sub(s.lastPlaybackEventPrune) < playbackEventPruneEvery {
		s.playbackMaintenanceMu.Unlock()
		return
	}
	s.lastPlaybackEventPrune = now
	s.playbackMaintenanceMu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, err := s.PrunePlaybackEvents(ctx, now); err != nil {
		log.Printf("playback event pruning failed: %v", redactError(err))
		s.playbackMaintenanceMu.Lock()
		if s.lastPlaybackEventPrune.Equal(now) {
			s.lastPlaybackEventPrune = time.Time{}
		}
		s.playbackMaintenanceMu.Unlock()
	}
}

func playbackEventMatches(ctx context.Context, queryer sqlQueryer, mediaID string, mutation playbackMutation) (bool, error) {
	row := queryer.QueryRowContext(ctx, `
		SELECT media_id, operation, position_ms, duration_ms, completed, client_played_at
		FROM playback_events
		WHERE event_id=?
	`, mutation.EventID)
	var storedMediaID, operation string
	var positionMS, durationMS, playedAt int64
	var completed int
	if err := row.Scan(&storedMediaID, &operation, &positionMS, &durationMS, &completed, &playedAt); err != nil {
		return false, err
	}
	return storedMediaID == mediaID && operation == mutation.Operation &&
		positionMS == mutation.PositionMS && durationMS == mutation.DurationMS &&
		intBool(completed) == mutation.Completed && playedAt == mutation.ClientPlayedAt.UnixMilli(), nil
}

func (s *Store) PlaybackState(ctx context.Context, mediaID string) (PlaybackState, error) {
	if err := s.ensureContentIdentities(ctx); err != nil {
		return PlaybackState{}, err
	}
	return s.readPlaybackStateTransport(ctx, nil, strings.TrimSpace(mediaID))
}

func playbackStateByID(ctx context.Context, queryer sqlQueryer, mediaID string) (PlaybackState, error) {
	return sharedPlaybackStateByID(ctx, queryer, nil, mediaID)
}

func storedPlaybackStateByID(ctx context.Context, queryer sqlQueryer, mediaID string) (PlaybackState, error) {
	row := queryer.QueryRowContext(ctx, `
		SELECT media_id, media_type, parent_series_id, position_ms, duration_ms,
			completed, removed, played_at, event_id, updated_at, revision
		FROM playback_progress
		WHERE media_id=?
	`, mediaID)
	return scanPlaybackState(row)
}

// Matches TVState.finished (which uses seconds). A short clip can start inside the tail.
func finishedRuntime(positionMS, durationMS int64) bool {
	if positionMS <= 0 || durationMS <= 0 {
		return false
	}
	const tailMS = int64(2 * time.Minute / time.Millisecond)
	return float64(positionMS)/float64(durationMS) >= progressCompletionRatio ||
		positionMS > tailMS && durationMS-positionMS <= tailMS
}

func playbackFinished(ctx context.Context, queryer sqlQueryer, scope *AccountScope, state PlaybackState) (bool, error) {
	if state.Completed || finishedRuntime(state.PositionMS, state.DurationMS) {
		return true, nil
	}
	if state.MediaType != MediaTypeEpisode || state.PositionMS <= 0 || state.DurationMS <= 0 {
		return false, nil
	}
	// Copies share progress, but the credits belong to the cut that was played.
	mediaID := state.MediaID
	origin, err := progressOrigin(ctx, queryer, scope, state.EventID)
	if err == nil {
		mediaID = origin.MediaID
	} else if !errors.Is(err, sql.ErrNoRows) {
		return false, err
	}
	segments, err := mediaSegments(ctx, queryer, mediaID)
	if err != nil {
		return false, err
	}
	for _, part := range segments {
		if (part.Type == MediaSegmentCredits || part.Type == MediaSegmentOutro) &&
			part.StartMS >= 0 && part.EndMS <= state.DurationMS && state.PositionMS >= part.StartMS {
			return true, nil
		}
	}
	return false, nil
}

func scanPlaybackState(row rowScanner) (PlaybackState, error) {
	var state PlaybackState
	var completed, removed int
	var playedAt, updatedAt int64
	if err := row.Scan(&state.MediaID, &state.MediaType, &state.ParentSeriesID,
		&state.PositionMS, &state.DurationMS, &completed, &removed, &playedAt,
		&state.EventID, &updatedAt, &state.Revision); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return PlaybackState{}, ErrProgressStateNotFound
		}
		return PlaybackState{}, err
	}
	state.Completed = intBool(completed) || finishedRuntime(state.PositionMS, state.DurationMS)
	state.Removed = intBool(removed)
	state.PlayedAt = time.UnixMilli(playedAt).UTC()
	state.UpdatedAt = time.UnixMilli(updatedAt).UTC()
	return state, nil
}

func (s *Store) Feed(ctx context.Context, options feedOptions) (FeedResponse, error) {
	if err := s.reconcileSharedProgress(ctx, nil); err != nil {
		return FeedResponse{}, err
	}
	return s.feed(ctx, options, false)
}

func (s *Store) AccountFeed(ctx context.Context, scope AccountScope, options feedOptions) (FeedResponse, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return FeedResponse{}, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	options.ProfileID = scope.StorageProfileID
	options.AccountScope = &scope
	if !options.ContinuationOnly && options.RecommendationCursor.isZero() {
		if err := s.ensureViewerRecommendationSnapshot(ctx, scope); errors.Is(err, errViewerRecommendationPending) {
			log.Printf("event=viewer_recommendation_pending wait=%s", viewerRecommendationReadWait)
		} else if err != nil {
			log.Printf("viewer recommendation initialization unavailable: %s", redactError(err))
		}
	}
	reconcileStarted := time.Now()
	if err := s.reconcileSharedProgress(ctx, &scope); err != nil {
		return FeedResponse{}, err
	}
	if waited := time.Since(reconcileStarted); waited > 500*time.Millisecond {
		log.Printf("event=feed_reconcile_wait duration=%q", waited.Round(time.Millisecond))
	}
	return s.feed(ctx, options, true)
}

// feedTiming records how long each phase of a feed read took. A slow read logs
// one line, so production latency can be attributed without tracing.
type feedTiming struct {
	event             string
	contentType       string
	started, last     time.Time
	phases            []string
	continuationItems int
}

func newFeedTiming(contentType string) *feedTiming {
	now := time.Now()
	return &feedTiming{event: "feed_timing", contentType: contentType, started: now, last: now}
}

func (t *feedTiming) mark(phase string) {
	now := time.Now()
	t.phases = append(t.phases, fmt.Sprintf("%s=%q", phase, now.Sub(t.last).Round(time.Millisecond)))
	t.last = now
}

func (t *feedTiming) logIfSlow() {
	total := time.Since(t.started)
	if total < 500*time.Millisecond {
		return
	}
	log.Printf("event=%s content_type=%q total=%q continuation_items=%d %s",
		t.event, t.contentType, total.Round(time.Millisecond), t.continuationItems, strings.Join(t.phases, " "))
}

func (s *Store) feed(ctx context.Context, options feedOptions, allowAccountProfile bool) (FeedResponse, error) {
	if options.Limit < 1 {
		options.Limit = 30
	}
	if options.Limit > 50 {
		options.Limit = 50
	}
	profileID := strings.TrimSpace(options.ProfileID)
	if profileID == "" {
		profileID = defaultProfileID
	}
	if !allowAccountProfile && profileID != defaultProfileID {
		return FeedResponse{}, ErrInteractionProfileNotFound
	}
	contentType := strings.ToUpper(strings.TrimSpace(options.ContentType))
	switch contentType {
	case "", ContentMovie, ContentSeries:
		options.ContentType = contentType
	default:
		return FeedResponse{}, ErrUnsupportedFeedType
	}
	switch options.Layout {
	case "":
	case feedLayoutBrowse:
		if !options.RecommendationCursor.isZero() {
			return FeedResponse{}, ErrBrowseLayoutCursor
		}
	default:
		return FeedResponse{}, ErrUnsupportedFeedLayout
	}
	now := time.Now().UTC().Truncate(time.Millisecond)
	timing := newFeedTiming(options.ContentType)
	defer timing.logIfSlow()
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{
		Isolation: sql.LevelRepeatableRead,
		ReadOnly:  true,
	})
	if err != nil {
		return FeedResponse{}, err
	}
	defer tx.Rollback()
	profile, err := profileByID(ctx, tx, profileID)
	if err != nil {
		return FeedResponse{}, err
	}
	var catalogGeneration, catalogUpdatedAt int64
	if err := tx.QueryRowContext(ctx, `
		SELECT generation, updated_at FROM providers WHERE id=?
	`, defaultProviderID).Scan(&catalogGeneration, &catalogUpdatedAt); err != nil {
		if !errors.Is(err, sql.ErrNoRows) {
			return FeedResponse{}, err
		}
		catalogUpdatedAt = profile.UpdatedAt.UnixMilli()
	}
	options.ProfileID = profileID
	var snapshot MaterializedRecommendationSnapshot
	var snapshotErr error
	if cursor := options.RecommendationCursor; !cursor.isZero() {
		effective, _, err := effectiveRecommendationFeedOptions(ctx, tx, options)
		if err != nil {
			return FeedResponse{}, err
		}
		if cursor.Binding != recommendationCursorBinding(effective) {
			return FeedResponse{}, &StaleRecommendationCursorError{}
		}
		snapshot, snapshotErr = loadRecommendationSnapshotByID(ctx, tx, cursor.SnapshotID, now)
		if errors.Is(snapshotErr, ErrRecommendationSnapshotNotFound) ||
			(snapshotErr == nil && snapshot.ProfileID != profileID) {
			return FeedResponse{}, &StaleRecommendationCursorError{}
		}
		if snapshotErr != nil {
			return FeedResponse{}, snapshotErr
		}
	} else if options.ContinuationOnly {
		// The continuation endpoint returns no recommendation items. Preserve its
		// snapshot metadata without loading or hydrating all the discarded rows.
		snapshot, snapshotErr = loadActiveRecommendationSnapshotHeader(ctx, tx, profileID, now)
	} else {
		snapshot, snapshotErr = loadActiveRecommendationSnapshot(ctx, tx, profileID, now)
	}
	if snapshotErr != nil && !errors.Is(snapshotErr, ErrRecommendationSnapshotNotFound) {
		log.Printf("recommendation snapshot unavailable; serving continuation only: %s", redactError(snapshotErr))
	}
	hasSnapshot := snapshotErr == nil
	arm, err := s.recommendationArm(ctx, tx, profileID)
	if err != nil {
		return FeedResponse{}, err
	}
	if hasSnapshot && publishedArm(snapshot.ModelVersion) != arm {
		if !options.RecommendationCursor.isZero() {
			return FeedResponse{}, &StaleRecommendationCursorError{}
		}
		hasSnapshot = false
	}
	timing.mark("snapshot")

	continuation, err := buildContinuationFeed(ctx, tx, options)
	timing.mark("continuation")
	if err != nil {
		return FeedResponse{}, err
	}
	timing.continuationItems = len(continuation)
	sections := []FeedSection{
		{ID: FeedSectionContinuation, Title: "Continue watching", Items: continuation},
	}
	if options.Layout == feedLayoutBrowse && len(continuation) == 0 {
		// The browse layout omits every empty row.
		sections = sections[:0]
	}
	if hasSnapshot && !options.ContinuationOnly {
		recommendationSections, err := buildMaterializedRecommendationFeed(ctx, tx, options, continuation, snapshot)
		if err != nil {
			if !options.RecommendationCursor.isZero() {
				return FeedResponse{}, err
			}
			log.Printf("materialized recommendation snapshot could not be reconciled; serving continuation only: %s", redactError(err))
			// Omitting the complete-snapshot header tells clients to preserve their
			// last successful recommendation cache instead of replacing it with an
			// empty response produced by a transient local read failure.
			hasSnapshot = false
		} else {
			sections = append(sections, recommendationSections...)
		}
	}
	timing.mark("recommendations")
	// When no recommendation snapshot exists, keep the representation metadata
	// stable across reads. This makes continuation-only home responses useful
	// with conditional requests instead of changing their ETag on every poll.
	generatedAt := profile.UpdatedAt
	if catalogTime := time.UnixMilli(catalogUpdatedAt).UTC(); catalogTime.After(generatedAt) {
		generatedAt = catalogTime
	}
	progressTable := "playback_progress"
	progressWhere := ""
	progressArgs := []any(nil)
	if options.AccountScope != nil {
		progressTable = "account_playback_progress"
		progressWhere = " WHERE subject_id=? AND profile_id=?"
		progressArgs = []any{options.AccountScope.Subject, options.AccountScope.ProfileID}
	}
	var progressUpdatedAt sql.NullInt64
	if err := tx.QueryRowContext(ctx, `SELECT MAX(updated_at) FROM `+progressTable+progressWhere,
		progressArgs...).Scan(&progressUpdatedAt); err != nil {
		return FeedResponse{}, err
	}
	if progressUpdatedAt.Valid {
		progressTime := time.UnixMilli(progressUpdatedAt.Int64).UTC()
		if progressTime.After(generatedAt) {
			generatedAt = progressTime
		}
	}
	if err := attachFeedExactWork(ctx, tx, sections); err != nil {
		return FeedResponse{}, err
	}
	timing.mark("exact_work")
	if err := attachFeedAnimeFiller(ctx, tx, sections); err != nil {
		return FeedResponse{}, err
	}
	if err := tx.Commit(); err != nil {
		return FeedResponse{}, err
	}
	response := FeedResponse{
		ProfileID: profileID, GeneratedAt: generatedAt,
		CatalogGeneration: catalogGeneration, Sections: sections,
	}
	if hasSnapshot {
		expiresAt := snapshot.ExpiresAt
		response.GeneratedAt = snapshot.GeneratedAt
		response.SnapshotID = snapshot.SnapshotID
		response.FeedRevision = strconv.FormatInt(snapshot.Revision, 10)
		response.AlgorithmVersion = snapshot.ModelVersion
		response.ExpiresAt = &expiresAt
		response.Stale = snapshot.Stale
	}
	return response, nil
}

func buildContinuationFeed(ctx context.Context, queryer sqlQueryer, options feedOptions) ([]FeedItem, error) {
	ctx = withProgressIdentityReads(ctx, options.AccountScope)
	progressIdentityReads(ctx).continuation = newContinuationReadCache(options.AccountScope)
	items := make([]FeedItem, 0, options.Limit*2)
	candidateLimit := max(4, options.Limit*4)
	if options.ContentType != ContentSeries {
		movieQuery := `
		SELECT media_id, media_type, parent_series_id, position_ms, duration_ms,
			completed, removed, played_at, event_id, updated_at, revision
		FROM playback_progress
		WHERE media_type=? AND removed=0 AND completed=0 AND position_ms>0
		ORDER BY played_at DESC, event_id DESC, media_id
		LIMIT ? OFFSET ?
		`
		movieArgs := []any{ContentMovie, candidateLimit, 0}
		if options.AccountScope != nil {
			movieQuery = `
			SELECT media_id, media_type, parent_series_id, position_ms, duration_ms,
				completed, removed, played_at, event_id, updated_at, revision
			FROM account_playback_progress
			WHERE subject_id=? AND profile_id=? AND media_type=?
				AND removed=0 AND completed=0 AND position_ms>0
			ORDER BY played_at DESC, event_id DESC, media_id
			LIMIT ? OFFSET ?
			`
			movieArgs = []any{
				options.AccountScope.Subject, options.AccountScope.ProfileID,
				ContentMovie, candidateLimit, 0,
			}
		}
		for offset := 0; ; offset += candidateLimit {
			movieArgs[len(movieArgs)-1] = offset
			movieStates, err := queryPlaybackStates(ctx, queryer, movieQuery, movieArgs...)
			if err != nil {
				return nil, err
			}
			groups, err := preloadContinuationGroups(ctx, queryer, options.AccountScope, movieStates)
			if err != nil {
				return nil, err
			}
			// Each viewing is copied to every edition of the film. Once its
			// played edition resolves active and visible, no other copy can
			// win deduplication, so the rest are not resolved (as for episodes).
			for _, group := range groups {
				for position, state := range group.states {
					if state.Completed {
						continue // A checkpoint saved before tail completion was introduced.
					}
					if err := group.preloadFallback(ctx, queryer, position); err != nil {
						return nil, err
					}
					compatible, err := stateMatchesCurrentIdentity(ctx, queryer, options.AccountScope, state, state.MediaID)
					if err != nil {
						return nil, err
					}
					if !compatible {
						continue
					}
					media, err := currentMediaByID(ctx, queryer, state.MediaID)
					if err != nil {
						return nil, err
					}
					if media == nil {
						continue
					}
					hidden, locked, err := currentContinuationVisibility(ctx, queryer, media)
					if err != nil {
						return nil, err
					}
					if hidden || (!options.IncludeLocked && locked) {
						continue
					}
					stateCopy := state
					engagedAt := state.PlayedAt
					items = append(items, FeedItem{
						sourceEventID:    state.EventID,
						ID:               "continuation:" + media.ID,
						MediaID:          media.ID,
						ProviderID:       media.ProviderID,
						Kind:             ContentMovie,
						ContinuationType: ContinuationTypeContinue,
						Reason:           "Continue watching",
						LastEngagedAt:    &engagedAt,
						Media:            media,
						Progress:         &stateCopy,
					})
					if group.settlesMovie(position, media) {
						break
					}
				}
			}
			items, err = deduplicateContinuationVersions(ctx, queryer, options.AccountScope, items)
			if err != nil {
				return nil, err
			}
			if len(items) > options.Limit || len(movieStates) < candidateLimit {
				break
			}
		}
	}

	movieCount := len(items)
	if options.ContentType != ContentMovie {
		episodeQuery := `
		WITH ranked AS (
			SELECT media_id, media_type, parent_series_id, position_ms, duration_ms,
				completed, removed, played_at, event_id, updated_at, revision,
				ROW_NUMBER() OVER (
					PARTITION BY parent_series_id
					ORDER BY played_at DESC, event_id DESC, media_id
				) AS row_number
			FROM playback_progress
			WHERE media_type=? AND parent_series_id<>''
		)
		SELECT media_id, media_type, parent_series_id, position_ms, duration_ms,
			completed, removed, played_at, event_id, updated_at, revision
		FROM ranked
		WHERE row_number=1 AND removed=0
		ORDER BY played_at DESC, event_id DESC, media_id
		LIMIT ? OFFSET ?
		`
		episodeArgs := []any{MediaTypeEpisode, candidateLimit, 0}
		if options.AccountScope != nil {
			episodeQuery = `
			WITH ranked AS (
				SELECT media_id, media_type, parent_series_id, position_ms, duration_ms,
					completed, removed, played_at, event_id, updated_at, revision,
					ROW_NUMBER() OVER (
						PARTITION BY parent_series_id
						ORDER BY played_at DESC, event_id DESC, media_id
					) AS row_number
				FROM account_playback_progress
				WHERE subject_id=? AND profile_id=? AND media_type=? AND parent_series_id<>''
			)
			SELECT media_id, media_type, parent_series_id, position_ms, duration_ms,
				completed, removed, played_at, event_id, updated_at, revision
			FROM ranked
			WHERE row_number=1 AND removed=0
			ORDER BY played_at DESC, event_id DESC, media_id
			LIMIT ? OFFSET ?
			`
			episodeArgs = []any{
				options.AccountScope.Subject, options.AccountScope.ProfileID,
				MediaTypeEpisode, candidateLimit, 0,
			}
		}
		for offset := 0; ; offset += candidateLimit {
			episodeArgs[len(episodeArgs)-1] = offset
			episodeStates, err := queryPlaybackStates(ctx, queryer, episodeQuery, episodeArgs...)
			if err != nil {
				return nil, err
			}
			groups, err := preloadContinuationGroups(ctx, queryer, options.AccountScope, episodeStates)
			if err != nil {
				return nil, err
			}
			for _, group := range groups {
				for position, state := range group.states {
					if err := group.preloadFallback(ctx, queryer, position); err != nil {
						return nil, err
					}
					item, err := episodeContinuationItem(ctx, queryer, options, state)
					if err != nil {
						return nil, err
					}
					if item == nil {
						continue
					}
					items = append(items, *item)
					if group.settles(position, item) {
						break
					}
				}
			}
			items, err = deduplicateContinuationVersions(ctx, queryer, options.AccountScope, items)
			if err != nil {
				return nil, err
			}
			if len(items)-movieCount > options.Limit || len(episodeStates) < candidateLimit {
				break
			}
		}
	}

	items, err := deduplicateContinuationVersions(ctx, queryer, options.AccountScope, items)
	if err != nil {
		return nil, err
	}
	sort.Slice(items, func(i, j int) bool {
		left, right := items[i].LastEngagedAt, items[j].LastEngagedAt
		if left != nil && right != nil && !left.Equal(*right) {
			return left.After(*right)
		}
		return items[i].ID < items[j].ID
	})
	if len(items) > options.Limit {
		items = items[:options.Limit]
	}
	origins := make([]PlaybackState, len(items))
	for i, item := range items {
		origins[i] = PlaybackState{MediaID: item.MediaID, EventID: item.sourceEventID}
	}
	if err := attachPlaybackSourceOrigins(ctx, queryer, options.AccountScope, origins); err != nil {
		return nil, err
	}
	progress := make([]PlaybackState, 0, len(items))
	for _, item := range items {
		if item.Progress != nil {
			progress = append(progress, *item.Progress)
		}
	}
	if err := attachPlaybackSourceOrigins(ctx, queryer, options.AccountScope, progress); err != nil {
		return nil, err
	}
	progressIndex := 0
	for i := range items {
		items[i].SourceOrigin = origins[i].SourceOrigin
		items[i].ExactWork = origins[i].ExactWork
		if items[i].ParentSeries != nil {
			items[i].ParentSeries.ExactWork = origins[i].ExactWork
		}
		if items[i].Media != nil {
			items[i].Media.ExactWork = origins[i].ExactWork
		}
		if items[i].Progress != nil {
			state := progress[progressIndex]
			items[i].Progress = &state
			progressIndex++
		}
	}
	return items, nil
}

func queryPlaybackStates(ctx context.Context, queryer sqlQueryer, query string, args ...any) ([]PlaybackState, error) {
	rows, err := queryer.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var states []PlaybackState
	for rows.Next() {
		state, err := scanPlaybackState(rows)
		if err != nil {
			return nil, err
		}
		states = append(states, state)
	}
	return states, rows.Err()
}

const nextEpisodeCandidatePage = 100

func nextEpisodeCandidate(
	ctx context.Context,
	queryer sqlQueryer,
	current *cachedEpisode,
	accountScope *AccountScope,
) (*cachedEpisode, *PlaybackState, string, error) {
	// Page through later episodes: a long series rewatched from an early
	// episode can have more than one page of completed successors before the
	// next unwatched one.
	after := current
	for {
		candidates, err := nextEpisodeCandidatesAfter(ctx, queryer, after)
		if err != nil {
			return nil, nil, "", err
		}
		// PostgreSQL permits only one active result set on a transaction's
		// connection, so the page is materialized before reading progress.
		for _, candidate := range candidates {
			var state PlaybackState
			if accountScope == nil {
				state, err = playbackStateByID(ctx, queryer, candidate.ID)
			} else {
				state, err = accountPlaybackStateByID(ctx, queryer, *accountScope, candidate.ID)
			}
			if err == nil && !state.Removed {
				state.Completed, err = playbackFinished(ctx, queryer, accountScope, state)
			}
			switch {
			case errors.Is(err, ErrProgressStateNotFound):
				return candidate, nil, ContinuationTypeNext, nil
			case err != nil:
				return nil, nil, "", err
			case state.Removed:
				return nil, nil, "", nil
			case state.Completed:
				continue
			case state.PositionMS > 0:
				stateCopy := state
				return candidate, &stateCopy, ContinuationTypeContinue, nil
			default:
				return nil, nil, "", nil
			}
		}
		if len(candidates) < nextEpisodeCandidatePage {
			return nil, nil, "", nil
		}
		after = candidates[len(candidates)-1]
	}
}

func nextEpisodeCandidatesAfter(ctx context.Context, queryer sqlQueryer, after *cachedEpisode) ([]*cachedEpisode, error) {
	rows, err := queryer.QueryContext(ctx, `
		SELECT id, provider_id, series_id, series_remote_id, series_name,
			series_logo_url, series_backdrop_url, series_genre, series_category_remote_id,
			series_locked, season_number, episode_number, name, stream_url,
			container_extension, plot, image_url, duration_ms, rating, headers_json,
			technical_info_json, ''
		FROM episodes
		WHERE series_id=? AND available=1 AND (
			season_number>? OR
			(season_number=? AND episode_number>?) OR
			(season_number=? AND episode_number=? AND id>?)
		)
		ORDER BY season_number, episode_number, id
		LIMIT ?
	`, after.SeriesID, after.SeasonNumber, after.SeasonNumber, after.EpisodeNumber,
		after.SeasonNumber, after.EpisodeNumber, after.ID, nextEpisodeCandidatePage)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	candidates := make([]*cachedEpisode, 0, nextEpisodeCandidatePage)
	for rows.Next() {
		candidate, err := scanCachedEpisode(rows)
		if err != nil {
			return nil, err
		}
		candidates = append(candidates, candidate)
	}
	return candidates, rows.Err()
}

func parentSeriesForEpisode(ctx context.Context, queryer sqlQueryer, episode *cachedEpisode) (*Media, error) {
	media, err := currentMediaByID(ctx, queryer, episode.SeriesID)
	if err != nil || media != nil {
		return media, err
	}
	return &Media{
		ID:               episode.SeriesID,
		ProviderID:       episode.ProviderID,
		RemoteID:         episode.SeriesRemoteID,
		Type:             ContentSeries,
		CategoryRemoteID: episode.SeriesCategoryRemoteID,
		Name:             episode.SeriesName,
		LogoURL:          episode.SeriesLogoURL,
		BackdropURL:      episode.SeriesBackdropURL,
		Genre:            episode.SeriesGenre,
		Locked:           episode.SeriesLocked,
		Active:           false,
		Health:           Health{Status: "unknown"},
	}, nil
}

func currentMediaByID(ctx context.Context, queryer sqlQueryer, id string) (*Media, error) {
	row := queryer.QueryRowContext(ctx, `
		SELECT `+mediaSelectColumns+`
		FROM media m
		JOIN providers p ON p.id=m.provider_id
		LEFT JOIN stream_checks sc ON sc.media_id=m.id
		LEFT JOIN episode_cache ec ON m.type='SERIES' AND ec.series_id=m.id AND ec.source_hash=m.source_hash
		WHERE m.id=? AND m.generation=p.generation
	`, id)
	media, err := scanMedia(row)
	if err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return nil, nil
		}
		return nil, err
	}
	if !catalogProviderVisible(ctx, media.ProviderID) {
		return nil, nil
	}
	return &media, nil
}

func currentContinuationVisibility(
	ctx context.Context,
	queryer sqlQueryer,
	media *Media,
) (hidden bool, locked bool, err error) {
	if media == nil {
		return true, false, nil
	}
	hidden, locked = media.Hidden, media.Locked
	if cache := continuationReads(ctx); cache != nil {
		flags, err := cache.categoryFlags(ctx, queryer, media.ProviderID)
		if err != nil {
			return false, false, err
		}
		flag := flags[categoryFlagKey{media.Type, media.CategoryRemoteID}]
		return hidden || flag.hidden, locked || flag.locked, nil
	}
	var categoryHidden, categoryLocked int
	err = queryer.QueryRowContext(ctx, `
		SELECT COALESCE(c.hidden, 0), COALESCE(c.locked, 0)
		FROM providers p
		LEFT JOIN categories c
			ON c.provider_id=p.id AND c.generation=p.generation
			AND c.type=? AND c.remote_id=?
		WHERE p.id=?
	`, media.Type, media.CategoryRemoteID, media.ProviderID).Scan(&categoryHidden, &categoryLocked)
	if errors.Is(err, sql.ErrNoRows) {
		return hidden, locked, nil
	}
	if err != nil {
		return false, false, err
	}
	return hidden || categoryHidden != 0, locked || categoryLocked != 0, nil
}

// continuationCopyGroup holds the ranked rows of one viewing. Shared progress
// copies a viewing to every provider edition, so one show watched in seven
// editions is seven candidate rows; production pages of 120 rows held only
// 17 viewings. Rows keep their ranked order, except that the played edition
// (the progress origin) moves first when it is present.
type continuationCopyGroup struct {
	states      []PlaybackState
	origin      contentIdentity
	originFirst bool
}

// settles reports whether item, resolved from the group's first row, is the
// edition deduplication keeps: the played edition, and active. Every viewing
// row shares its played time and event, so no other edition can rank higher.
func (group continuationCopyGroup) settles(position int, item *FeedItem) bool {
	return position == 0 && group.originFirst && item.ParentSeries != nil && item.ParentSeries.Active &&
		(group.origin.MediaID == item.MediaID || group.origin.ParentSeriesID == item.ParentSeries.ID)
}

// settlesMovie is settles for a film row: the played edition, active.
func (group continuationCopyGroup) settlesMovie(position int, media *Media) bool {
	return position == 0 && group.originFirst && media != nil && media.Active && group.origin.MediaID == media.ID
}

// Progress is projected onto every edition. The stored origin chooses which
// copy to try first without needing any identity rows for the other copies.
func preloadContinuationGroups(ctx context.Context, queryer sqlQueryer, scope *AccountScope, states []PlaybackState) ([]continuationCopyGroup, error) {
	if err := preloadProgressOrigins(ctx, queryer, scope, states); err != nil {
		return nil, err
	}
	groups := continuationCopyGroups(ctx, queryer, scope, states)
	var needed []PlaybackState
	for _, group := range groups {
		if group.originFirst {
			needed = append(needed, group.states[0])
		} else {
			needed = append(needed, group.states...)
		}
	}
	return groups, preloadPlaybackIdentities(ctx, queryer, needed)
}

// Only a failed preferred copy needs the remaining identities of that group.
func (group continuationCopyGroup) preloadFallback(ctx context.Context, queryer sqlQueryer, position int) error {
	if position == 1 && group.originFirst {
		return preloadPlaybackIdentities(ctx, queryer, group.states[1:])
	}
	return nil
}

func continuationCopyGroups(ctx context.Context, queryer sqlQueryer, scope *AccountScope, states []PlaybackState) []continuationCopyGroup {
	groups := make([]continuationCopyGroup, 0, len(states))
	byEvent := make(map[string]int, len(states))
	for _, state := range states {
		if state.EventID == "" {
			groups = append(groups, continuationCopyGroup{states: []PlaybackState{state}})
			continue
		}
		index, found := byEvent[state.EventID]
		if !found {
			index = len(groups)
			byEvent[state.EventID] = index
			groups = append(groups, continuationCopyGroup{})
		}
		groups[index].states = append(groups[index].states, state)
	}
	for index := range groups {
		group := &groups[index]
		if len(group.states) < 2 {
			continue
		}
		origin, err := progressOrigin(ctx, queryer, scope, group.states[0].EventID)
		if err != nil {
			continue // without a known origin every edition is resolved
		}
		for position, state := range group.states {
			if origin.MediaID == state.MediaID || origin.ParentSeriesID != "" && origin.ParentSeriesID == state.ParentSeriesID {
				group.states[0], group.states[position] = group.states[position], group.states[0]
				group.origin, group.originFirst = origin, true
				break
			}
		}
	}
	return groups
}

// episodeContinuationItem resolves one ranked episode row to its Continue
// Watching item, or nil when the row yields none.
func episodeContinuationItem(ctx context.Context, queryer sqlQueryer, options feedOptions, state PlaybackState) (*FeedItem, error) {
	compatible, err := stateMatchesCurrentIdentity(ctx, queryer, options.AccountScope, state, state.MediaID)
	if err != nil {
		return nil, err
	}
	if !compatible {
		return nil, nil
	}
	cached, err := cachedEpisodeByID(ctx, queryer, state.MediaID)
	if err != nil {
		return nil, err
	}
	if cached == nil {
		return nil, nil
	}
	candidate := cached
	continuationType := ContinuationTypeContinue
	reason := "Continue watching"
	var candidateProgress *PlaybackState
	engagedAt := state.PlayedAt
	// Older checkpoints may predate the runtime rule or the episode's credit markers.
	state.Completed, err = playbackFinished(ctx, queryer, options.AccountScope, state)
	if err != nil {
		return nil, err
	}
	if state.Completed {
		candidate, candidateProgress, continuationType, err = nextEpisodeCandidate(
			ctx, queryer, cached, options.AccountScope,
		)
		if err != nil {
			return nil, err
		}
		if candidate == nil {
			return nil, nil
		}
		if continuationType == ContinuationTypeNext {
			reason = "Next episode"
		} else {
			reason = "Continue watching"
			engagedAt = candidateProgress.PlayedAt
		}
	} else {
		if state.PositionMS <= 0 {
			return nil, nil
		}
		stateCopy := state
		candidateProgress = &stateCopy
	}
	parent, err := parentSeriesForEpisode(ctx, queryer, candidate)
	if err != nil {
		return nil, err
	}
	if parent == nil {
		return nil, nil
	}
	hidden, locked, err := currentContinuationVisibility(ctx, queryer, parent)
	if err != nil {
		return nil, err
	}
	if hidden || (!options.IncludeLocked && (locked || candidate.SeriesLocked)) {
		return nil, nil
	}
	episodeCopy := candidate.Episode
	return &FeedItem{
		sourceEventID:    state.EventID,
		ID:               "continuation:" + candidate.ID,
		MediaID:          candidate.ID,
		ProviderID:       candidate.ProviderID,
		Kind:             MediaTypeEpisode,
		ContinuationType: continuationType,
		Reason:           reason,
		LastEngagedAt:    &engagedAt,
		Episode:          &episodeCopy,
		ParentSeries:     parent,
		Progress:         candidateProgress,
	}, nil
}
