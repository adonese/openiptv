package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"log"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	dbmigrations "openiptv/server/iptv-catalog/migrations"
)

const defaultProviderID int64 = 1

type Store struct {
	profileHoldout                   bool // Assigned once at service startup.
	homeWrites                       homeWriteVersions
	db                               *sql.DB
	archive                          *sql.DB
	checkMu                          sync.Mutex
	playbackMaintenanceMu            sync.Mutex
	lastPlaybackEventPrune           time.Time
	accountPlaybackMaintenanceMu     sync.Mutex
	lastAccountPlaybackEventPrune    time.Time
	subtitlePreferenceMaintenanceMu  sync.Mutex
	lastSubtitlePreferenceEventPrune time.Time
	retentionMu                      sync.Mutex
	lastRetentionRun                 time.Time
	retentionWorkflowAfterID         int64
	beforeCatalogPublishCommit       func(*sql.Tx) error
	afterArchiveDeliveryCommit       func() error
	afterCategoryGenerationRead      func()
	afterMediaGenerationRead         func()
	claimWorkflowJobForTest          func(context.Context, string, []string, time.Duration, time.Time) (*WorkflowJob, error)
	searchForTest                    func(string) mediaSearchPlan
	mediaSearchCache                 mediaSearchCache
	contentIdentityMu                sync.Mutex
	contentIdentitiesReady           bool
	progressReconciled               map[string]uint64
	progressReconcileGate            chan struct{}
	progressReconcileStartedForTest  func()
	progressReconcileRuns            map[string]*progressReconcileRun
	progressReconcilePlanForTest     func(incremental bool, works, states int)
	identityEpochChangesPrunedAt     time.Time
	viewerRecommendationBuilds       inflightGroup[string, struct{}]
	recommendationCatalogIndex       recommendationCatalogIndexCache
	mediaGenreChanges                mediaGenreChanges
}

func OpenStore(databaseURL string, archiveDatabaseURL string) (*Store, error) {
	registerPostgresDriver()
	db, err := openPostgresDatabase(databaseURL, "openiptv-catalog", 12, 4)
	if err != nil {
		return nil, fmt.Errorf("open PostgreSQL catalog database: %w", err)
	}
	var archive *sql.DB
	if strings.TrimSpace(archiveDatabaseURL) != "" {
		archive, err = openPostgresDatabase(archiveDatabaseURL, "openiptv-catalog-archive", 2, 1)
		if err != nil {
			_ = db.Close()
			return nil, fmt.Errorf("open PostgreSQL archive database: %w", err)
		}
	}
	store := &Store{db: db, archive: archive}
	initCtx, cancel := context.WithTimeout(context.Background(), 10*time.Minute)
	defer cancel()
	if err := store.init(initCtx); err != nil {
		_ = db.Close()
		if archive != nil {
			_ = archive.Close()
		}
		return nil, err
	}
	return store, nil
}

func openPostgresDatabase(source, applicationName string, maxOpen, maxIdle int) (*sql.DB, error) {
	parsed, err := url.Parse(strings.TrimSpace(source))
	if err != nil {
		return nil, err
	}
	parameters := parsed.Query()
	if parameters.Get("application_name") == "" {
		parameters.Set("application_name", applicationName)
	}
	if parameters.Get("timezone") == "" {
		parameters.Set("timezone", "UTC")
	}
	if parameters.Get("lock_timeout") == "" {
		parameters.Set("lock_timeout", "10s")
	}
	if parameters.Get("idle_in_transaction_session_timeout") == "" {
		parameters.Set("idle_in_transaction_session_timeout", "15min")
	}
	parsed.RawQuery = parameters.Encode()
	db, err := sql.Open(postgresDriverName, parsed.String())
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(maxOpen)
	db.SetMaxIdleConns(maxIdle)
	db.SetConnMaxIdleTime(5 * time.Minute)
	db.SetConnMaxLifetime(time.Hour)
	pingCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := db.PingContext(pingCtx); err != nil {
		_ = db.Close()
		return nil, err
	}
	return db, nil
}

func (s *Store) Close() error {
	s.viewerRecommendationBuilds.Close()
	err := s.db.Close()
	if s.archive != nil {
		if archiveErr := s.archive.Close(); err == nil {
			err = archiveErr
		}
	}
	return err
}

func (s *Store) init(ctx context.Context) error {
	if err := dbmigrations.Apply(ctx, s.db, dbmigrations.Main); err != nil {
		return err
	}
	if recovered, err := s.RecoverExpiredWorkflowLeases(ctx, time.Now().UTC()); err != nil {
		return fmt.Errorf("recover expired workflow leases: %w", err)
	} else if recovered > 0 {
		log.Printf("expired workflow leases recovered count=%d", recovered)
	}
	if err := s.repairInterruptedSyncs(ctx); err != nil {
		return fmt.Errorf("repair legacy database state: %w", err)
	}
	if err := s.ensureContentIdentities(ctx); err != nil {
		return fmt.Errorf("backfill existing playback identities: %w", err)
	}
	if err := s.refreshContentIdentitiesForParser(ctx); err != nil {
		return fmt.Errorf("re-derive content identity title keys: %w", err)
	}
	if s.archive != nil {
		if err := dbmigrations.Apply(ctx, s.archive, dbmigrations.Archive); err != nil {
			return err
		}
		if err := s.drainArchiveOutbox(ctx); err != nil {
			return fmt.Errorf("drain archive outbox: %w", err)
		}
	}
	if err := s.cleanupAllCatalogStages(ctx); err != nil {
		return fmt.Errorf("clean stale catalog staging: %w", err)
	}
	return nil
}

// Mark interrupted runs before accepting a new sync. Orphaned stream checks
// cannot join to visible media, so their catalog-wide repair can wait.
func (s *Store) repairInterruptedSyncs(ctx context.Context) error {
	result, err := s.db.ExecContext(ctx, `
		UPDATE sync_runs SET finished_at=?, status='failed', message='interrupted before completion'
		WHERE status='running' AND finished_at IS NULL`, time.Now().UTC().UnixMilli())
	if err == nil {
		if n, _ := result.RowsAffected(); n > 0 {
			log.Printf("legacy database state repaired interrupted_sync_runs=%d", n)
		}
	}
	return err
}

func (s *Store) repairOrphanStreamChecks(ctx context.Context) error {
	result, err := s.db.ExecContext(ctx, `DELETE FROM stream_checks
		WHERE NOT EXISTS (SELECT 1 FROM media WHERE media.id=stream_checks.media_id)`)
	if err == nil {
		if n, _ := result.RowsAffected(); n > 0 {
			log.Printf("legacy database state repaired orphan_stream_checks=%d", n)
		}
	}
	return err
}

func (s *Store) EnsureProvider(ctx context.Context, cfg Config) (Provider, error) {
	now := time.Now().UTC()
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO providers(id, name, type, base_url, user_agent, generation, created_at, updated_at)
		VALUES(?, ?, 'XTREAM', ?, ?, 0, ?, ?)
		ON CONFLICT(id) DO UPDATE SET
			name=excluded.name,
			base_url=excluded.base_url,
			user_agent=excluded.user_agent,
			updated_at=excluded.updated_at
	`, defaultProviderID, cfg.ProviderName, normalizeBaseURL(cfg.UpstreamBaseURL), cfg.UserAgent, now.UnixMilli(), now.UnixMilli())
	if err != nil {
		return Provider{}, err
	}
	provider, err := s.Provider(ctx)
	if err != nil {
		return Provider{}, err
	}
	return *provider, nil
}

func (s *Store) Provider(ctx context.Context) (*Provider, error) {
	row := s.db.QueryRowContext(ctx, `
		SELECT id, name, type, base_url, generation, last_sync_at, COALESCE(last_sync_error, ''),
			created_at, updated_at
		FROM providers
		WHERE id=?
	`, defaultProviderID)
	var p Provider
	var lastSync sql.NullInt64
	var createdAt, updatedAt int64
	if err := row.Scan(&p.ID, &p.Name, &p.Type, &p.BaseURL, &p.Generation, &lastSync, &p.LastSyncError, &createdAt, &updatedAt); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return nil, nil
		}
		return nil, err
	}
	if lastSync.Valid {
		t := time.UnixMilli(lastSync.Int64).UTC()
		p.LastSyncAt = &t
	}
	p.CreatedAt = time.UnixMilli(createdAt).UTC()
	p.UpdatedAt = time.UnixMilli(updatedAt).UTC()
	return &p, nil
}

func (s *Store) NextGeneration(ctx context.Context, providerID int64) (int64, error) {
	row := s.db.QueryRowContext(ctx, `
		SELECT COALESCE(MAX(generation), 0)
		FROM (
			SELECT generation FROM providers WHERE id=?
			UNION ALL
			SELECT MAX(generation) FROM categories WHERE provider_id=?
			UNION ALL
			SELECT MAX(generation) FROM media WHERE provider_id=?
			UNION ALL
			SELECT MAX(generation) FROM catalog_staging_runs WHERE provider_id=?
		)
	`, providerID, providerID, providerID, providerID)
	var generation int64
	if err := row.Scan(&generation); err != nil {
		return 0, err
	}
	return generation + 1, nil
}

func (s *Store) StartSyncRun(ctx context.Context, reason string) (int64, error) {
	var runID int64
	err := s.db.QueryRowContext(ctx, `
		INSERT INTO sync_runs(started_at, status, message)
		VALUES(?, 'running', ?)
		RETURNING id
	`, time.Now().UTC().UnixMilli(), reason).Scan(&runID)
	if err != nil {
		return 0, err
	}
	return runID, nil
}

func (s *Store) FinishSyncRun(ctx context.Context, runID int64, status string, message string, counts CountSet) error {
	_, err := s.db.ExecContext(ctx, `
		UPDATE sync_runs
		SET finished_at=?, status=?, message=?, live_count=?, movie_count=?, series_count=?, category_count=?,
			archived_media_count=?, archived_category_count=?
		WHERE id=?
	`, time.Now().UTC().UnixMilli(), status, message, counts.Live, counts.Movie, counts.Series, counts.Categories,
		counts.ArchivedMedia, counts.ArchivedCategories, runID)
	return err
}

func (s *Store) LastSyncRun(ctx context.Context) (*SyncRun, error) {
	row := s.db.QueryRowContext(ctx, `
		SELECT id, started_at, finished_at, status, COALESCE(message, ''), live_count, movie_count, series_count,
			category_count, archived_media_count, archived_category_count
		FROM sync_runs
		ORDER BY id DESC
		LIMIT 1
	`)
	var run SyncRun
	var startedAt int64
	var finishedAt sql.NullInt64
	if err := row.Scan(&run.ID, &startedAt, &finishedAt, &run.Status, &run.Message, &run.LiveCount, &run.MovieCount,
		&run.SeriesCount, &run.CategoryCount, &run.ArchivedMediaCount, &run.ArchivedCategoryCount); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return nil, nil
		}
		return nil, err
	}
	run.StartedAt = time.UnixMilli(startedAt).UTC()
	if finishedAt.Valid {
		t := time.UnixMilli(finishedAt.Int64).UTC()
		run.FinishedAt = &t
	}
	return &run, nil
}

type CatalogReplaceOptions struct {
	MinimumRetainedRatio   float64
	AllowDestructiveShrink bool
}

func (s *Store) ReplaceCatalog(ctx context.Context, provider Provider, generation int64, categories []Category, writeMedia func(*CatalogTx) error) (CountSet, error) {
	return s.ReplaceCatalogWithOptions(ctx, provider, generation, categories, writeMedia, CatalogReplaceOptions{
		MinimumRetainedRatio: defaultMinimumCatalogRetainedRatio,
	})
}

func (s *Store) ReplaceCatalogWithOptions(ctx context.Context, provider Provider, generation int64, categories []Category, writeMedia func(*CatalogTx) error, options CatalogReplaceOptions) (CountSet, error) {
	// Capture pre-feature work identities and event origins before a sync can
	// overwrite or retire a catalog ID. Startup also performs this backfill.
	if err := s.ensureContentIdentities(ctx); err != nil {
		return CountSet{}, err
	}
	if options.MinimumRetainedRatio == 0 {
		options.MinimumRetainedRatio = defaultMinimumCatalogRetainedRatio
	}
	if options.MinimumRetainedRatio <= 0 || options.MinimumRetainedRatio > 1 {
		return CountSet{}, fmt.Errorf("minimum retained ratio %.4f is outside (0, 1]", options.MinimumRetainedRatio)
	}
	if err := s.prepareCatalogStage(ctx, provider.ID, generation, categories); err != nil {
		return CountSet{}, err
	}
	published := false
	defer func() {
		if !published {
			s.discardCatalogStage(provider.ID, generation)
		}
	}()

	writer, err := newCatalogTx(ctx, s.db, provider.ID, generation)
	if err != nil {
		return CountSet{}, err
	}
	var counts CountSet
	if err := writeMedia(writer); err != nil {
		writer.Rollback()
		return CountSet{}, err
	}
	if err := writer.Close(ctx); err != nil {
		return CountSet{}, err
	}
	publishStarted := time.Now()
	log.Printf(
		"catalog publish started provider_id=%d generation=%d staged_live=%d staged_movie=%d staged_series=%d",
		provider.ID, generation, writer.liveCount, writer.movieCount, writer.seriesCount,
	)
	identityChanges, err := s.publishCatalogStage(ctx, provider.ID, generation, options, &counts)
	if err != nil {
		log.Printf(
			"catalog publish failed provider_id=%d generation=%d duration=%s error=%v",
			provider.ID, generation, time.Since(publishStarted).Round(time.Millisecond), redactError(err),
		)
		return CountSet{}, err
	}
	log.Printf(
		"catalog publish completed provider_id=%d generation=%d live=%d movie=%d series=%d categories=%d duration=%s identity_changes=%d",
		provider.ID, generation, counts.Live, counts.Movie, counts.Series, counts.Categories,
		time.Since(publishStarted).Round(time.Millisecond), identityChanges,
	)
	published = true
	if identityChanges > 0 {
		s.markContentIdentityChange()
	}
	s.discardCatalogStage(provider.ID, generation)
	if s.archive != nil {
		drainCtx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
		if err := s.drainArchiveOutbox(drainCtx); err != nil {
			log.Printf("archive outbox delivery deferred: %v", err)
		}
		cancel()
	}
	return counts, nil
}

// maximumLiveChannelsPerGuideID bounds how many live offers one guide id
// may identify. Clients merge channels that share a guide id. A real id is
// shared only by the offers of one channel (quality and regional variants;
// at most 27 on 2026-11-05), while the provider gives 446 unrelated channels
// the id "TS", whose guide is hourly "TimeShift 00".."TimeShift 23" blocks.
const maximumLiveChannelsPerGuideID = 100

// clearSharedGuideIDs empties a staged guide id that more live offers share
// than any real channel has, so those channels are neither merged nor linked
// to its programmes. Catch-up is addressed by stream id and is unaffected.
func clearSharedGuideIDs(ctx context.Context, tx *sql.Tx, providerID, generation int64) error {
	_, err := tx.ExecContext(ctx, `
		UPDATE staged_media SET epg_channel_id=''
		WHERE provider_id=? AND generation=? AND type='LIVE' AND epg_channel_id IN (
			SELECT epg_channel_id FROM staged_media
			WHERE provider_id=? AND generation=? AND type='LIVE' AND epg_channel_id<>''
			GROUP BY epg_channel_id HAVING COUNT(*)>?
		)
	`, providerID, generation, providerID, generation, maximumLiveChannelsPerGuideID)
	return err
}

func (s *Store) prepareCatalogStage(ctx context.Context, providerID int64, generation int64, categories []Category) error {
	if err := s.cleanupCatalogStages(ctx, providerID); err != nil {
		return fmt.Errorf("clean prior catalog staging: %w", err)
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	result, err := tx.ExecContext(ctx, `
		INSERT INTO catalog_staging_runs(provider_id, generation, started_at)
		SELECT ?, ?, ?
		WHERE ? > COALESCE((SELECT generation FROM providers WHERE id=?), -1)
	`, providerID, generation, time.Now().UTC().UnixMilli(), generation, providerID)
	if err != nil {
		return err
	}
	inserted, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if inserted != 1 {
		return fmt.Errorf("catalog generation %d is not newer than the active generation", generation)
	}
	stmt, err := tx.PrepareContext(ctx, `
		INSERT INTO staged_categories(provider_id, remote_id, type, name, sort_order, hidden, locked, generation, updated_at)
		VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(provider_id, generation, type, remote_id) DO UPDATE SET
			name=excluded.name,
			sort_order=excluded.sort_order,
			hidden=excluded.hidden,
			locked=excluded.locked,
			updated_at=excluded.updated_at
	`)
	if err != nil {
		return err
	}
	defer stmt.Close()
	now := time.Now().UTC().UnixMilli()
	for _, category := range categories {
		if _, err := stmt.ExecContext(ctx,
			providerID,
			category.RemoteID,
			category.Type,
			category.Name,
			category.SortOrder,
			boolInt(category.Hidden),
			boolInt(category.Locked),
			generation,
			now,
		); err != nil {
			return err
		}
	}
	return tx.Commit()
}

const (
	archiveDeliveryBatchSize     = 250
	mediaShrinkGuardThreshold    = 100
	categoryShrinkGuardThreshold = 10
)

var catalogContentTypes = [...]string{ContentLive, ContentMovie, ContentSeries}

type CatalogShrinkError struct {
	Kind                 string
	ContentType          string
	PreviousCount        int64
	StagedCount          int64
	MinimumRetainedRatio float64
}

func (e *CatalogShrinkError) Error() string {
	return fmt.Sprintf(
		"refusing destructive catalog shrink for %s %s: staged %d of previous %d rows (minimum retained ratio %s)",
		e.ContentType,
		e.Kind,
		e.StagedCount,
		e.PreviousCount,
		formatMinimumCatalogRetainedRatio(e.MinimumRetainedRatio),
	)
}

func stagedCatalogCounts(ctx context.Context, tx *sql.Tx, providerID, generation int64) (CountSet, map[string]int64, map[string]int64, error) {
	mediaByType, err := catalogRowCountsByType(ctx, tx, `
		SELECT type, COUNT(*)
		FROM staged_media
		WHERE provider_id=? AND generation=?
		GROUP BY type
	`, providerID, generation)
	if err != nil {
		return CountSet{}, nil, nil, err
	}
	categoriesByType, err := catalogRowCountsByType(ctx, tx, `
		SELECT type, COUNT(*)
		FROM staged_categories
		WHERE provider_id=? AND generation=?
		GROUP BY type
	`, providerID, generation)
	if err != nil {
		return CountSet{}, nil, nil, err
	}
	var categoryCount int64
	for _, count := range categoriesByType {
		categoryCount += count
	}
	return CountSet{
		Live:       mediaByType[ContentLive],
		Movie:      mediaByType[ContentMovie],
		Series:     mediaByType[ContentSeries],
		Categories: categoryCount,
	}, mediaByType, categoriesByType, nil
}

type catalogTypeCountQuerier interface {
	QueryContext(context.Context, string, ...any) (*sql.Rows, error)
}

func catalogRowCountsByType(ctx context.Context, querier catalogTypeCountQuerier, query string, args ...any) (map[string]int64, error) {
	rows, err := querier.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	counts := make(map[string]int64, len(catalogContentTypes))
	for rows.Next() {
		var contentType string
		var count int64
		if err := rows.Scan(&contentType, &count); err != nil {
			return nil, err
		}
		counts[contentType] = count
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return counts, nil
}

func validateCatalogRetainedCounts(ctx context.Context, tx *sql.Tx, providerID int64, stagedMediaByType, stagedCategoriesByType map[string]int64, minimumRetainedRatio float64) error {
	// Count every prior provider row, rather than filtering by the provider's
	// active generation. Older databases can contain generation mismatches, and
	// publish will prune all of those rows when they are absent from staging.
	previousMediaByType, err := catalogRowCountsByType(ctx, tx, `
		SELECT type, COUNT(*)
		FROM media
		WHERE provider_id=?
		GROUP BY type
	`, providerID)
	if err != nil {
		return err
	}
	previousCategoriesByType, err := catalogRowCountsByType(ctx, tx, `
		SELECT type, COUNT(*)
		FROM categories
		WHERE provider_id=?
		GROUP BY type
	`, providerID)
	if err != nil {
		return err
	}
	for _, contentType := range catalogContentTypes {
		if err := validateRetainedCount("media", contentType, previousMediaByType[contentType], stagedMediaByType[contentType], mediaShrinkGuardThreshold, minimumRetainedRatio); err != nil {
			return err
		}
		if err := validateRetainedCount("categories", contentType, previousCategoriesByType[contentType], stagedCategoriesByType[contentType], categoryShrinkGuardThreshold, minimumRetainedRatio); err != nil {
			return err
		}
	}
	return nil
}

func validateRetainedCount(kind, contentType string, previousCount, stagedCount, ratioThreshold int64, minimumRetainedRatio float64) error {
	if previousCount == 0 {
		return nil
	}
	if stagedCount > 0 && (previousCount < ratioThreshold || float64(stagedCount)/float64(previousCount) >= minimumRetainedRatio) {
		return nil
	}
	return &CatalogShrinkError{
		Kind:                 kind,
		ContentType:          contentType,
		PreviousCount:        previousCount,
		StagedCount:          stagedCount,
		MinimumRetainedRatio: minimumRetainedRatio,
	}
}

// publishCatalogStage makes a staged generation the provider's active catalog
// in one transaction. It returns how many stored content identities changed;
// the content identity epoch advances only when some did, logging their work
// keys so the next progress reconcile re-checks only progress sharing them.
func (s *Store) publishCatalogStage(ctx context.Context, providerID int64, generation int64, options CatalogReplaceOptions, counts *CountSet) (int, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()

	var activeGeneration int64
	if err := tx.QueryRowContext(ctx, `SELECT generation FROM providers WHERE id=?`, providerID).Scan(&activeGeneration); err != nil {
		return 0, err
	}
	if generation <= activeGeneration {
		return 0, fmt.Errorf("catalog generation %d is not newer than the active generation %d", generation, activeGeneration)
	}
	var stageExists bool
	if err := tx.QueryRowContext(ctx, `
		SELECT EXISTS(
			SELECT 1 FROM catalog_staging_runs WHERE provider_id=? AND generation=?
		)
	`, providerID, generation).Scan(&stageExists); err != nil {
		return 0, err
	}
	if !stageExists {
		return 0, fmt.Errorf("catalog staging generation %d does not exist", generation)
	}
	if options.MinimumRetainedRatio <= 0 || options.MinimumRetainedRatio > 1 {
		return 0, fmt.Errorf("minimum retained ratio %.4f is outside (0, 1]", options.MinimumRetainedRatio)
	}

	stagedCounts, stagedMediaByType, stagedCategoriesByType, err := stagedCatalogCounts(ctx, tx, providerID, generation)
	if err != nil {
		return 0, err
	}
	if stagedCounts.Live+stagedCounts.Movie+stagedCounts.Series == 0 {
		return 0, errors.New("upstream returned no playable media; refusing to replace catalog")
	}
	*counts = stagedCounts
	if !options.AllowDestructiveShrink {
		if err := validateCatalogRetainedCounts(ctx, tx, providerID, stagedMediaByType, stagedCategoriesByType, options.MinimumRetainedRatio); err != nil {
			return 0, err
		}
	}

	if s.archive != nil {
		archivedAt := time.Now().UTC().UnixMilli()
		counts.ArchivedMedia, counts.ArchivedCategories, err = enqueueRemovedArchives(ctx, tx, providerID, generation, archivedAt)
		if err != nil {
			return 0, err
		}
	}
	if err := clearSharedGuideIDs(ctx, tx, providerID, generation); err != nil {
		return 0, err
	}

	if _, err := tx.ExecContext(ctx, `
		INSERT INTO media(
			id, provider_id, remote_id, type, category_remote_id, name, stream_url, logo_url, backdrop_url,
			plot, cast_names, director, genre, release_date, year, rating, duration_ms, added_at,
			container_extension, epg_channel_id, channel_number, has_catchup, catchup_source, catchup_days,
			headers_json, metadata_json, hidden, locked, generation, source_hash, created_at, updated_at, last_seen_at
		)
		SELECT
			s.id, s.provider_id, s.remote_id, s.type, s.category_remote_id, s.name, s.stream_url, s.logo_url, s.backdrop_url,
			s.plot, s.cast_names, s.director, s.genre, s.release_date, s.year, s.rating, s.duration_ms, s.added_at,
			s.container_extension, s.epg_channel_id, s.channel_number, s.has_catchup, s.catchup_source, s.catchup_days,
			s.headers_json, s.metadata_json, s.hidden, s.locked, s.generation, s.source_hash, s.created_at, s.updated_at, s.last_seen_at
		FROM staged_media s
		WHERE s.provider_id=? AND s.generation=?
		ON CONFLICT(id) DO UPDATE SET
			remote_id=excluded.remote_id,
			type=excluded.type,
			category_remote_id=excluded.category_remote_id,
			name=excluded.name,
			stream_url=excluded.stream_url,
			logo_url=excluded.logo_url,
			backdrop_url=excluded.backdrop_url,
			plot=excluded.plot,
			cast_names=excluded.cast_names,
			director=excluded.director,
			genre=excluded.genre,
			release_date=excluded.release_date,
			year=excluded.year,
			rating=excluded.rating,
			duration_ms=excluded.duration_ms,
			added_at=excluded.added_at,
			container_extension=excluded.container_extension,
			epg_channel_id=excluded.epg_channel_id,
			channel_number=excluded.channel_number,
			has_catchup=excluded.has_catchup,
			catchup_source=excluded.catchup_source,
			catchup_days=excluded.catchup_days,
			headers_json=excluded.headers_json,
			metadata_json=excluded.metadata_json,
			hidden=excluded.hidden,
			locked=excluded.locked,
			generation=excluded.generation,
			source_hash=excluded.source_hash,
			updated_at=excluded.updated_at,
			last_seen_at=excluded.last_seen_at
	`, providerID, generation); err != nil {
		return 0, err
	}
	if _, err := tx.ExecContext(ctx, `
		INSERT INTO stream_checks(media_id, status)
		SELECT s.id, 'unknown'
		FROM staged_media s
		WHERE s.provider_id=? AND s.generation=? AND s.stream_url<>''
		ON CONFLICT(media_id) DO NOTHING
	`, providerID, generation); err != nil {
		return 0, err
	}
	identitiesStarted := time.Now()
	identityChanges, err := publishContentIdentities(ctx, tx, providerID, generation)
	if err != nil {
		return 0, err
	}
	log.Printf("catalog publish identities provider_id=%d generation=%d changed=%d duration=%s",
		providerID, generation, len(identityChanges), time.Since(identitiesStarted).Round(time.Millisecond))
	// Unchanged rows are filtered out before the insert: a conflicting row is
	// locked even when the update's WHERE rejects it, which had every publish
	// lock and log all ~236k queued rows to change a few hundred.
	if _, err := tx.ExecContext(ctx, `
		INSERT INTO technical_info_refresh_queue(media_id, provider_id, source_hash, due_at)
		SELECT s.id, s.provider_id, s.source_hash, 0
		FROM staged_media s
		WHERE s.provider_id=? AND s.generation=?
			AND s.type IN ('MOVIE', 'SERIES') AND s.source_hash<>''
			AND NOT EXISTS(
				SELECT 1 FROM technical_info_refresh_queue q
				WHERE q.media_id=s.id AND q.source_hash=s.source_hash
			)
		ON CONFLICT(media_id) DO UPDATE SET
			provider_id=excluded.provider_id,
			source_hash=excluded.source_hash,
			due_at=0,
			attempt_count=0,
			priority=0,
			last_attempt_at=NULL
		WHERE technical_info_refresh_queue.source_hash<>excluded.source_hash
	`, providerID, generation); err != nil {
		return 0, err
	}
	if _, err := tx.ExecContext(ctx, `
		DELETE FROM technical_info_refresh_queue
		WHERE provider_id=?
			AND NOT EXISTS(
				SELECT 1 FROM staged_media s
				WHERE s.provider_id=? AND s.generation=?
					AND s.id=technical_info_refresh_queue.media_id
					AND s.type IN ('MOVIE', 'SERIES')
			)
	`, providerID, providerID, generation); err != nil {
		return 0, err
	}
	if _, err := tx.ExecContext(ctx, `
		DELETE FROM media
		WHERE provider_id=?
			AND NOT EXISTS(
				SELECT 1 FROM staged_media s
				WHERE s.provider_id=? AND s.generation=? AND s.id=media.id
			)
	`, providerID, providerID, generation); err != nil {
		return 0, err
	}

	if _, err := tx.ExecContext(ctx, `
		INSERT INTO categories(provider_id, remote_id, type, name, sort_order, hidden, locked, generation, updated_at)
		SELECT s.provider_id, s.remote_id, s.type, s.name, s.sort_order, s.hidden, s.locked, s.generation, s.updated_at
		FROM staged_categories s
		WHERE s.provider_id=? AND s.generation=?
		ON CONFLICT(provider_id, type, remote_id) DO UPDATE SET
			name=excluded.name,
			sort_order=excluded.sort_order,
			hidden=excluded.hidden,
			locked=excluded.locked,
			generation=excluded.generation,
			updated_at=excluded.updated_at
	`, providerID, generation); err != nil {
		return 0, err
	}
	if _, err := tx.ExecContext(ctx, `
		DELETE FROM categories
		WHERE provider_id=?
			AND NOT EXISTS(
				SELECT 1 FROM staged_categories s
				WHERE s.provider_id=? AND s.generation=?
					AND s.type=categories.type AND s.remote_id=categories.remote_id
			)
	`, providerID, providerID, generation); err != nil {
		return 0, err
	}

	now := time.Now().UTC().UnixMilli()
	result, err := tx.ExecContext(ctx, `
		UPDATE providers
		SET generation=?, last_sync_at=?, last_sync_error=NULL, updated_at=?
		WHERE id=? AND generation=?
	`, generation, now, now, providerID, activeGeneration)
	if err != nil {
		return 0, err
	}
	updated, err := result.RowsAffected()
	if err != nil {
		return 0, err
	}
	if updated != 1 {
		return 0, errors.New("active catalog generation changed while publishing")
	}
	if err := rebuildMediaGenreCounts(ctx, tx, providerID); err != nil {
		return 0, err
	}
	// Advance last: the epoch row lock is then held only until commit, not
	// through the media and category writes. An unchanged catalog leaves the
	// epoch, and with it every account's progress reconcile, where it was.
	if len(identityChanges) > 0 {
		if err := bumpContentIdentityEpochFor(ctx, tx, changedIdentities(identityChanges)); err != nil {
			return 0, err
		}
	}
	if s.beforeCatalogPublishCommit != nil {
		if err := s.beforeCatalogPublishCommit(tx); err != nil {
			return 0, err
		}
	}
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	return len(identityChanges), nil
}

func enqueueRemovedArchives(ctx context.Context, tx *sql.Tx, providerID int64, generation int64, archivedAt int64) (int64, int64, error) {
	mediaResult, err := tx.ExecContext(ctx, `
		INSERT INTO archive_media_outbox(
			delivery_key, archived_at, removed_generation, active_generation,
			id, provider_id, remote_id, type, category_remote_id, name, stream_url,
			logo_url, backdrop_url, plot, cast_names, director, genre, release_date,
			year, rating, duration_ms, added_at, container_extension, epg_channel_id,
			channel_number, has_catchup, catchup_source, catchup_days, headers_json, metadata_json,
			hidden, locked, generation, source_hash, created_at, updated_at, last_seen_at,
			health_status, health_http_status, health_content_type, health_error,
			health_checked_at, health_latency_ms, health_consecutive_failures
		)
		SELECT
			'media:' || m.provider_id || ':' || CAST(? AS BIGINT) || ':' || m.generation || ':' || m.id,
			?, m.generation, ?,
			m.id, m.provider_id, m.remote_id, m.type, m.category_remote_id, m.name, m.stream_url,
			m.logo_url, m.backdrop_url, m.plot, m.cast_names, m.director, m.genre, m.release_date,
			m.year, m.rating, m.duration_ms, m.added_at, m.container_extension, m.epg_channel_id,
			m.channel_number, m.has_catchup, m.catchup_source, m.catchup_days, m.headers_json, m.metadata_json,
			m.hidden, m.locked, m.generation, m.source_hash, m.created_at, m.updated_at, m.last_seen_at,
			COALESCE(sc.status, 'unknown'), sc.http_status, COALESCE(sc.content_type, ''), COALESCE(sc.error, ''),
			sc.checked_at, sc.latency_ms, COALESCE(sc.consecutive_failures, 0)
		FROM media m
		LEFT JOIN stream_checks sc ON sc.media_id=m.id
		WHERE m.provider_id=?
			AND NOT EXISTS(
				SELECT 1 FROM staged_media s
				WHERE s.provider_id=? AND s.generation=? AND s.id=m.id
			)
		ON CONFLICT(delivery_key) DO NOTHING
	`, generation, archivedAt, generation, providerID, providerID, generation)
	if err != nil {
		return 0, 0, err
	}
	mediaCount, err := mediaResult.RowsAffected()
	if err != nil {
		return 0, 0, err
	}

	categoryResult, err := tx.ExecContext(ctx, `
		INSERT INTO archive_category_outbox(
			delivery_key, archived_at, removed_generation, active_generation,
			id, provider_id, remote_id, type, name, sort_order, hidden, locked, generation, updated_at
		)
		SELECT
			'category:' || c.provider_id || ':' || CAST(? AS BIGINT) || ':' || c.generation || ':' || c.type || ':' || c.remote_id,
			?, c.generation, ?,
			c.id, c.provider_id, c.remote_id, c.type, c.name, c.sort_order, c.hidden, c.locked, c.generation, c.updated_at
		FROM categories c
		WHERE c.provider_id=?
			AND NOT EXISTS(
				SELECT 1 FROM staged_categories s
				WHERE s.provider_id=? AND s.generation=? AND s.type=c.type AND s.remote_id=c.remote_id
			)
		ON CONFLICT(delivery_key) DO NOTHING
	`, generation, archivedAt, generation, providerID, providerID, generation)
	if err != nil {
		return 0, 0, err
	}
	categoryCount, err := categoryResult.RowsAffected()
	if err != nil {
		return 0, 0, err
	}
	return mediaCount, categoryCount, nil
}

func (s *Store) cleanupAllCatalogStages(ctx context.Context) error {
	for _, table := range []string{"staged_content_identities", "staged_media", "staged_categories"} {
		if err := deleteRowsInBatches(ctx, s.db, table, "", nil); err != nil {
			return err
		}
	}
	_, err := s.db.ExecContext(ctx, `DELETE FROM catalog_staging_runs`)
	return err
}

func (s *Store) cleanupCatalogStages(ctx context.Context, providerID int64) error {
	for _, table := range []string{"staged_content_identities", "staged_media", "staged_categories"} {
		if err := deleteRowsInBatches(ctx, s.db, table, "provider_id=?", []any{providerID}); err != nil {
			return err
		}
	}
	_, err := s.db.ExecContext(ctx, `DELETE FROM catalog_staging_runs WHERE provider_id=?`, providerID)
	return err
}

func (s *Store) cleanupCatalogStage(ctx context.Context, providerID int64, generation int64) error {
	for _, table := range []string{"staged_content_identities", "staged_media", "staged_categories"} {
		if err := deleteRowsInBatches(ctx, s.db, table, "provider_id=? AND generation=?", []any{providerID, generation}); err != nil {
			return err
		}
	}
	_, err := s.db.ExecContext(ctx, `DELETE FROM catalog_staging_runs WHERE provider_id=? AND generation=?`, providerID, generation)
	return err
}

func (s *Store) discardCatalogStage(providerID int64, generation int64) {
	cleanupCtx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	if err := s.cleanupCatalogStage(cleanupCtx, providerID, generation); err != nil {
		log.Printf("catalog staging cleanup deferred provider=%d generation=%d: %v", providerID, generation, err)
	}
}

func deleteRowsInBatches(ctx context.Context, db *sql.DB, table string, where string, args []any) error {
	query := "DELETE FROM " + table
	if where != "" {
		query += " WHERE " + where
	}
	_, err := db.ExecContext(ctx, query, args...)
	return err
}

type archiveOutboxSpec struct {
	table     string
	selectSQL string
	insertSQL string
}

func (s *Store) drainArchiveOutbox(ctx context.Context) error {
	if s.archive == nil {
		return nil
	}
	specs := []archiveOutboxSpec{
		{
			table: "archive_media_outbox",
			selectSQL: `SELECT
				delivery_key, archived_at, removed_generation, active_generation,
				id, provider_id, remote_id, type, category_remote_id, name, stream_url,
				logo_url, backdrop_url, plot, cast_names, director, genre, release_date,
				year, rating, duration_ms, added_at, container_extension, epg_channel_id,
				channel_number, has_catchup, catchup_source, catchup_days, headers_json, metadata_json,
				hidden, locked, generation, source_hash, created_at, updated_at, last_seen_at,
				health_status, health_http_status, health_content_type, health_error,
				health_checked_at, health_latency_ms, health_consecutive_failures
				FROM archive_media_outbox ORDER BY delivery_key LIMIT ?`,
			insertSQL: `INSERT INTO archived_media(
				archived_at, removed_generation, active_generation,
				id, provider_id, remote_id, type, category_remote_id, name, stream_url,
				logo_url, backdrop_url, plot, cast_names, director, genre, release_date,
				year, rating, duration_ms, added_at, container_extension, epg_channel_id,
				channel_number, has_catchup, catchup_source, catchup_days, headers_json, metadata_json,
				hidden, locked, generation, source_hash, created_at, updated_at, last_seen_at,
				health_status, health_http_status, health_content_type, health_error,
				health_checked_at, health_latency_ms, health_consecutive_failures
			) VALUES (` + placeholders(43) + `)`,
		},
		{
			table: "archive_category_outbox",
			selectSQL: `SELECT
				delivery_key, archived_at, removed_generation, active_generation,
				id, provider_id, remote_id, type, name, sort_order, hidden, locked, generation, updated_at
				FROM archive_category_outbox ORDER BY delivery_key LIMIT ?`,
			insertSQL: `INSERT INTO archived_categories(
				archived_at, removed_generation, active_generation,
				id, provider_id, remote_id, type, name, sort_order, hidden, locked, generation, updated_at
			) VALUES (` + placeholders(13) + `)`,
		},
	}
	for _, spec := range specs {
		if err := s.drainArchiveOutboxTable(ctx, spec); err != nil {
			return err
		}
	}
	return nil
}

type archiveOutboxRow struct {
	deliveryKey string
	values      []any
}

func (s *Store) drainArchiveOutboxTable(ctx context.Context, spec archiveOutboxSpec) error {
	for {
		rows, err := s.db.QueryContext(ctx, spec.selectSQL, archiveDeliveryBatchSize)
		if err != nil {
			return err
		}
		columns, err := rows.Columns()
		if err != nil {
			rows.Close()
			return err
		}
		batch := make([]archiveOutboxRow, 0, archiveDeliveryBatchSize)
		for rows.Next() {
			values := make([]any, len(columns))
			destinations := make([]any, len(columns))
			for index := range values {
				destinations[index] = &values[index]
			}
			if err := rows.Scan(destinations...); err != nil {
				rows.Close()
				return err
			}
			deliveryKey, ok := values[0].(string)
			if !ok || deliveryKey == "" {
				rows.Close()
				return fmt.Errorf("invalid archive delivery key %v", values[0])
			}
			batch = append(batch, archiveOutboxRow{deliveryKey: deliveryKey, values: values[1:]})
		}
		if err := rows.Err(); err != nil {
			rows.Close()
			return err
		}
		if err := rows.Close(); err != nil {
			return err
		}
		if len(batch) == 0 {
			return nil
		}

		archiveTx, err := s.archive.BeginTx(ctx, nil)
		if err != nil {
			return err
		}
		delivery, err := archiveTx.PrepareContext(ctx, `
			INSERT INTO archive_deliveries(delivery_key, delivered_at) VALUES(?, ?)
			ON CONFLICT(delivery_key) DO NOTHING
		`)
		if err != nil {
			archiveTx.Rollback()
			return err
		}
		insert, err := archiveTx.PrepareContext(ctx, spec.insertSQL)
		if err != nil {
			delivery.Close()
			archiveTx.Rollback()
			return err
		}
		for _, item := range batch {
			result, err := delivery.ExecContext(ctx, item.deliveryKey, time.Now().UTC().UnixMilli())
			if err != nil {
				insert.Close()
				delivery.Close()
				archiveTx.Rollback()
				return err
			}
			newDelivery, err := result.RowsAffected()
			if err != nil {
				insert.Close()
				delivery.Close()
				archiveTx.Rollback()
				return err
			}
			if newDelivery == 1 {
				if _, err := insert.ExecContext(ctx, item.values...); err != nil {
					insert.Close()
					delivery.Close()
					archiveTx.Rollback()
					return err
				}
			}
		}
		if err := insert.Close(); err != nil {
			delivery.Close()
			archiveTx.Rollback()
			return err
		}
		if err := delivery.Close(); err != nil {
			archiveTx.Rollback()
			return err
		}
		if err := archiveTx.Commit(); err != nil {
			return err
		}
		if s.afterArchiveDeliveryCommit != nil {
			if err := s.afterArchiveDeliveryCommit(); err != nil {
				return err
			}
		}

		deleteArgs := make([]any, len(batch))
		for index := range batch {
			deleteArgs[index] = batch[index].deliveryKey
		}
		deleteSQL := "DELETE FROM " + spec.table + " WHERE delivery_key IN (" + placeholders(len(batch)) + ")"
		if _, err := s.db.ExecContext(ctx, deleteSQL, deleteArgs...); err != nil {
			return err
		}
	}
}

func placeholders(count int) string {
	if count <= 0 {
		return ""
	}
	return strings.TrimRight(strings.Repeat("?,", count), ",")
}

func (s *Store) MarkProviderSyncError(ctx context.Context, providerID int64, err error) error {
	_, execErr := s.db.ExecContext(ctx, `
		UPDATE providers
		SET last_sync_error=?, updated_at=?
		WHERE id=?
	`, redactError(err), time.Now().UTC().UnixMilli(), providerID)
	return execErr
}

type CatalogTx struct {
	providerID       int64
	generation       int64
	db               *sql.DB
	tx               *sql.Tx
	media            *sql.Stmt
	identities       map[string]contentIdentity
	pending          int
	committedBatches int
	afterBatchCommit func(int) error
	liveCount        int64
	movieCount       int64
	seriesCount      int64
}

func newCatalogTx(ctx context.Context, db *sql.DB, providerID, generation int64) (*CatalogTx, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	return &CatalogTx{db: db, providerID: providerID, generation: generation}, nil
}

func (w *CatalogTx) begin(ctx context.Context) error {
	tx, err := w.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	media, err := tx.PrepareContext(ctx, `
		INSERT INTO staged_media(
			id, provider_id, remote_id, type, category_remote_id, name, stream_url, logo_url, backdrop_url,
			plot, cast_names, director, genre, release_date, year, rating, duration_ms, added_at,
			container_extension, epg_channel_id, channel_number, has_catchup, catchup_source, catchup_days,
			headers_json, metadata_json, hidden, locked, generation, source_hash, created_at, updated_at, last_seen_at
		)
		VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(provider_id, generation, id) DO UPDATE SET
			remote_id=excluded.remote_id,
			type=excluded.type,
			category_remote_id=excluded.category_remote_id,
			name=excluded.name,
			stream_url=excluded.stream_url,
			logo_url=excluded.logo_url,
			backdrop_url=excluded.backdrop_url,
			plot=excluded.plot,
			cast_names=excluded.cast_names,
			director=excluded.director,
			genre=excluded.genre,
			release_date=excluded.release_date,
			year=excluded.year,
			rating=excluded.rating,
			duration_ms=excluded.duration_ms,
			added_at=excluded.added_at,
			container_extension=excluded.container_extension,
			epg_channel_id=excluded.epg_channel_id,
			channel_number=excluded.channel_number,
			has_catchup=excluded.has_catchup,
			catchup_source=excluded.catchup_source,
			catchup_days=excluded.catchup_days,
			headers_json=excluded.headers_json,
			metadata_json=excluded.metadata_json,
			hidden=excluded.hidden,
			locked=excluded.locked,
			source_hash=excluded.source_hash,
			created_at=excluded.created_at,
			updated_at=excluded.updated_at,
			last_seen_at=excluded.last_seen_at
	`)
	if err != nil {
		_ = tx.Rollback()
		return err
	}
	w.tx = tx
	w.media = media
	w.pending = 0
	w.identities = nil
	return nil
}

func (w *CatalogTx) Close(ctx context.Context) error {
	if w.tx == nil {
		return nil
	}
	if w.pending == 0 {
		w.Rollback()
		return nil
	}
	return w.commit(ctx)
}

func (w *CatalogTx) Rollback() {
	if w.media != nil {
		_ = w.media.Close()
	}
	if w.tx != nil {
		_ = w.tx.Rollback()
	}
	w.tx = nil
	w.media = nil
	w.pending = 0
	w.identities = nil
}

func (w *CatalogTx) commit(ctx context.Context) error {
	if err := putStagedContentIdentities(ctx, w.tx, w.providerID, w.generation, w.identities); err != nil {
		w.Rollback()
		return err
	}
	if w.media != nil {
		if err := w.media.Close(); err != nil {
			return err
		}
	}
	if err := w.tx.Commit(); err != nil {
		return err
	}
	w.tx = nil
	w.media = nil
	w.pending = 0
	w.identities = nil
	w.committedBatches++
	if w.afterBatchCommit != nil {
		return w.afterBatchCommit(w.committedBatches)
	}
	return nil
}

func (w *CatalogTx) UpsertMedia(ctx context.Context, media Media) error {
	if w.tx == nil {
		if err := w.begin(ctx); err != nil {
			return err
		}
	}
	now := time.Now().UTC().UnixMilli()
	var year any
	if media.Year != nil {
		year = *media.Year
	}
	var rating any
	if media.Rating != nil {
		rating = *media.Rating
	}
	var duration any
	if media.DurationMS != nil {
		duration = *media.DurationMS
	}
	var added any
	if media.AddedAt != nil {
		added = media.AddedAt.UTC().UnixMilli()
	}
	var channel any
	if media.ChannelNumber != nil {
		channel = *media.ChannelNumber
	}
	sourceHash := stringHash(media.Name + "|" + media.StreamURL + "|" + media.LogoURL + "|" + media.CategoryRemoteID)
	_, err := w.media.ExecContext(ctx,
		media.ID,
		w.providerID,
		media.RemoteID,
		media.Type,
		media.CategoryRemoteID,
		media.Name,
		media.StreamURL,
		media.LogoURL,
		media.BackdropURL,
		media.Plot,
		media.Cast,
		media.Director,
		media.Genre,
		media.ReleaseDate,
		year,
		rating,
		duration,
		added,
		media.ContainerExtension,
		media.EPGChannelID,
		channel,
		boolInt(media.HasCatchup),
		media.CatchupSource,
		media.CatchupDays,
		jsonMap(media.Headers),
		jsonMap(media.Metadata),
		boolInt(media.Hidden),
		boolInt(media.Locked),
		w.generation,
		sourceHash,
		now,
		now,
		now,
	)
	if err != nil {
		return err
	}
	if media.Type == ContentSeries || media.Type == ContentMovie {
		media.ProviderID = w.providerID
		identity := identityForMedia(media)
		if w.identities == nil {
			w.identities = make(map[string]contentIdentity)
		}
		w.identities[identity.MediaID] = identity
	}
	switch media.Type {
	case ContentLive:
		w.liveCount++
	case ContentMovie:
		w.movieCount++
	case ContentSeries:
		w.seriesCount++
	}
	w.pending++
	if w.pending >= catalogBatchSize {
		return w.commit(ctx)
	}
	return nil
}

const catalogBatchSize = 1000

type MediaSort string

const (
	MediaSortProviderOrder MediaSort = "provider_order"
	MediaSortNameAsc       MediaSort = "name_asc"
	MediaSortNameDesc      MediaSort = "name_desc"
	MediaSortNewest        MediaSort = "newest"
	MediaSortReleaseYear   MediaSort = "release_year"
	MediaSortRating        MediaSort = "rating"
)

type ListMediaOptions struct {
	Type             string
	CategoryID       string
	CategoryPrefix   string
	PerCategory      int // > 0: up to N items per category (catalog snapshots only, no cursor)
	Query            string
	Health           string
	Sort             MediaSort
	Limit            int
	Offset           int
	CursorGeneration *int64
	CursorVersion    int
	CursorOrdering   string
	IncludeLocked    bool
	IncludeStale     bool
	Guide            *MediaGuideFilter // live channels with programmes in this guide only
	Genre            string            // movies and series of this genre, each work once
}

func (s *Store) ListCategories(ctx context.Context, typ string, includeLocked, includeStale bool) ([]Category, int64, error) {
	readTx, err := s.db.BeginTx(ctx, &sql.TxOptions{
		Isolation: sql.LevelRepeatableRead,
		ReadOnly:  true,
	})
	if err != nil {
		return nil, 0, err
	}
	defer readTx.Rollback()
	var activeGeneration int64
	if err := readTx.QueryRowContext(ctx, `SELECT generation FROM providers WHERE id=?`, defaultProviderID).Scan(&activeGeneration); err != nil {
		return nil, 0, err
	}
	if s.afterCategoryGenerationRead != nil {
		s.afterCategoryGenerationRead()
	}
	out, err := listCategoriesAtGeneration(
		ctx, readTx, activeGeneration, typ, includeLocked, includeStale,
	)
	if err != nil {
		return nil, 0, err
	}
	if err := readTx.Commit(); err != nil {
		return nil, 0, err
	}
	return out, activeGeneration, nil
}

func (s *Store) ListMedia(ctx context.Context, opts ListMediaOptions) ([]Media, string, int64, error) {
	sortMode, err := parseMediaSort(string(opts.Sort))
	if err != nil {
		return nil, "", 0, err
	}
	orderBy, err := mediaSortOrder(sortMode)
	if err != nil {
		return nil, "", 0, err
	}
	if opts.Limit <= 0 {
		opts.Limit = 100
	}
	if opts.Limit > 500 {
		opts.Limit = 500
	}
	if opts.Offset < 0 {
		opts.Offset = 0
	}
	if err := s.ensureContentIdentities(ctx); err != nil {
		return nil, "", 0, err
	}
	ctx = withExactWorkReads(ctx)
	readTx, err := s.db.BeginTx(ctx, &sql.TxOptions{
		Isolation: sql.LevelRepeatableRead,
		ReadOnly:  true,
	})
	if err != nil {
		return nil, "", 0, err
	}
	defer readTx.Rollback()
	if err := s.prepareMediaSearch(ctx, readTx, opts.Query); err != nil {
		return nil, "", 0, err
	}
	var activeGeneration int64
	if err := readTx.QueryRowContext(ctx, `SELECT generation FROM providers WHERE id=?`, defaultProviderID).Scan(&activeGeneration); err != nil {
		return nil, "", 0, err
	}
	if s.afterMediaGenerationRead != nil {
		s.afterMediaGenerationRead()
	}
	if opts.CursorGeneration != nil && *opts.CursorGeneration != activeGeneration {
		return nil, "", 0, &StaleMediaCursorError{
			CursorGeneration: *opts.CursorGeneration,
			ActiveGeneration: activeGeneration,
		}
	}
	orderingBinding := mediaCursorOrderingBinding(opts, sortMode)
	legacySearchCursor := opts.CursorVersion == 1 && strings.TrimSpace(opts.Query) != ""
	mismatchedBoundCursor := opts.CursorVersion == 2 && opts.CursorOrdering != orderingBinding
	if legacySearchCursor || mismatchedBoundCursor {
		cursorGeneration := activeGeneration
		if opts.CursorGeneration != nil {
			cursorGeneration = *opts.CursorGeneration
		}
		return nil, "", 0, &StaleMediaCursorError{
			CursorGeneration: cursorGeneration,
			ActiveGeneration: activeGeneration,
		}
	}
	args := []any{defaultProviderID}
	clauses := []string{"m.provider_id=?"}
	if opts.Type != "" {
		clauses = append(clauses, "m.type=?")
		args = append(args, opts.Type)
	}
	categoryClauses, categoryArgs := appendMediaCategoryFilter(nil, nil, opts.CategoryID)
	categoryClauses, categoryArgs, err = appendMediaCategoryPrefixFilter(ctx, readTx, activeGeneration, opts, categoryClauses, categoryArgs)
	if err != nil {
		return nil, "", 0, err
	}
	clauses, args = append(clauses, categoryClauses...), append(args, categoryArgs...)
	clauses, args = appendMediaGenreFilter(clauses, args, opts.Genre, categoryClauses, categoryArgs)
	if opts.Query != "" {
		out, next, err := s.listMediaSearchPage(ctx, readTx, activeGeneration, opts, sortMode, orderBy, clauses, args)
		if err != nil {
			return nil, "", 0, err
		}
		if err := attachBrowseExactWork(ctx, readTx, out); err != nil {
			return nil, "", 0, err
		}
		if err := readTx.Commit(); err != nil {
			return nil, "", 0, err
		}
		return out, next, activeGeneration, nil
	}
	if opts.Health != "" {
		clauses = append(clauses, "COALESCE(sc.status, 'unknown')=?")
		args = append(args, opts.Health)
	}
	clauses, args = appendMediaGuideFilter(clauses, args, opts.Guide)
	if !opts.IncludeLocked {
		clauses = append(clauses, "m.locked=0")
	}
	if !opts.IncludeStale {
		// The active generation was read in this transaction above. Binding it
		// directly exposes the complete leading key of the typed sort indexes to
		// PostgreSQL; comparing through the one-row providers join can otherwise
		// produce a full catalog scan before a small LIMIT.
		clauses = append(clauses, "m.generation=?")
		args = append(args, activeGeneration)
	}
	orderParts := make([]string, 0, 3)
	if opts.IncludeStale {
		orderParts = append(orderParts, "CASE WHEN m.generation=p.generation THEN 0 ELSE 1 END")
	}
	orderParts = append(orderParts, orderBy)
	from := "media m"
	where := " WHERE " + strings.Join(clauses, " AND ")
	order := " ORDER BY " + strings.Join(orderParts, ", ")
	page := " LIMIT ? OFFSET ?"
	vodPage := (opts.Type == ContentMovie || opts.Type == ContentSeries) &&
		(sortMode == MediaSortNameAsc || sortMode == MediaSortNewest || sortMode == MediaSortReleaseYear || sortMode == MediaSortRating) &&
		!opts.IncludeStale && opts.Health == "" && opts.Guide == nil
	switch {
	case vodPage:
		// Only the media filters determine this page. Apply OFFSET before the
		// stream/episode joins and genre projection so skipped rows cost no
		// enrichment. Repeat the order outside the subquery for stable delivery.
		page = " LIMIT " + strconv.Itoa(opts.Limit+1)
		if opts.Offset > 0 {
			page += " OFFSET " + strconv.Itoa(opts.Offset)
		}
		if opts.Genre != "" && len(categoryClauses) == 0 {
			ids, err := smallGenreMediaIDs(ctx, readTx, activeGeneration, opts)
			if err != nil {
				return nil, "", 0, err
			}
			if ids != nil {
				if len(ids) == 0 {
					where, args = " WHERE 1=0", nil
				} else {
					// Keep the planner on primary-key lookups even for a rare
					// genre with fewer rows than the requested page.
					from = "(WITH eligible AS MATERIALIZED (SELECT * FROM media WHERE id IN (" +
						placeholders(len(ids)) + ")) SELECT * FROM eligible) m"
					where, args = "", stringArguments(ids)
				}
			}
		}
		if opts.Offset > 0 || from != "media m" {
			from = "(SELECT m.* FROM " + from + where + order + page + ") m"
			where, page = "", ""
		}
	case opts.Offset == 0 && (sortMode == MediaSortNewest || sortMode == MediaSortRating):
		// A known small limit avoids a parallel generic plan on other rails.
		page = " LIMIT " + strconv.Itoa(opts.Limit+1)
	default:
		args = append(args, opts.Limit+1, opts.Offset)
	}
	episodeJoin := "m.type='SERIES' AND ec.series_id=m.id AND ec.source_hash=m.source_hash"
	if opts.Type == ContentMovie {
		// A generic plan can still probe the episode cache for every movie.
		// Its columns are always NULL for this type.
		episodeJoin = "1=0"
	}
	query := `
		SELECT ` + mediaSelectColumns + `
		FROM ` + from + `
		JOIN providers p ON p.id=m.provider_id
		LEFT JOIN stream_checks sc ON sc.media_id=m.id
		LEFT JOIN episode_cache ec ON ` + episodeJoin +
		where + order + page
	rows, err := readTx.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, "", 0, err
	}
	var out []Media
	for rows.Next() {
		media, err := scanMedia(rows)
		if err != nil {
			_ = rows.Close()
			return nil, "", 0, err
		}
		out = append(out, media)
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return nil, "", 0, err
	}
	if err := rows.Close(); err != nil {
		return nil, "", 0, err
	}
	next := ""
	if len(out) > opts.Limit {
		out = out[:opts.Limit]
		next = encodeMediaCursor(activeGeneration, opts.Offset+opts.Limit, orderingBinding)
	}
	if err := attachBrowseExactWork(ctx, readTx, out); err != nil {
		return nil, "", 0, err
	}
	if err := readTx.Commit(); err != nil {
		return nil, "", 0, err
	}
	return out, next, activeGeneration, nil
}

func (s *Store) MediaByID(ctx context.Context, id string) (*Media, error) {
	row := s.db.QueryRowContext(ctx, `
		SELECT `+mediaSelectColumns+`
		FROM media m
		JOIN providers p ON p.id=m.provider_id
		LEFT JOIN stream_checks sc ON sc.media_id=m.id
		LEFT JOIN episode_cache ec ON m.type='SERIES' AND ec.series_id=m.id AND ec.source_hash=m.source_hash
		WHERE m.id=?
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

type CheckCandidate struct {
	MediaID   string
	StreamURL string
	Headers   map[string]string
}

func (s *Store) DueCheckCandidates(ctx context.Context, limit int, interval time.Duration) ([]CheckCandidate, error) {
	cutoff := time.Now().UTC().Add(-interval).UnixMilli()
	rows, err := s.db.QueryContext(ctx, `
		SELECT m.id, m.stream_url, m.headers_json
		FROM media m
		JOIN providers p ON p.id=m.provider_id
		LEFT JOIN stream_checks sc ON sc.media_id=m.id
		WHERE m.provider_id=?
			AND m.generation=p.generation
			AND m.stream_url <> ''
			AND (sc.checked_at IS NULL OR sc.checked_at < ?)
		ORDER BY
			CASE COALESCE(sc.status, 'unknown')
				WHEN 'unknown' THEN 0
				WHEN 'warning' THEN 1
				WHEN 'error' THEN 2
				ELSE 3
			END,
			COALESCE(sc.checked_at, 0),
			m.id
		LIMIT ?
	`, defaultProviderID, cutoff, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []CheckCandidate
	for rows.Next() {
		var c CheckCandidate
		var rawHeaders string
		if err := rows.Scan(&c.MediaID, &c.StreamURL, &rawHeaders); err != nil {
			return nil, err
		}
		c.Headers = parseStringMap(rawHeaders)
		out = append(out, c)
	}
	return out, rows.Err()
}

func (s *Store) UpdateCheck(ctx context.Context, mediaID string, health Health) error {
	s.checkMu.Lock()
	defer s.checkMu.Unlock()

	var httpStatus any
	if health.HTTPStatus != nil {
		httpStatus = *health.HTTPStatus
	}
	var latency any
	if health.LatencyMS != nil {
		latency = *health.LatencyMS
	}
	checkedAt := time.Now().UTC().UnixMilli()
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO stream_checks(media_id, status, http_status, content_type, error, checked_at, latency_ms, consecutive_failures)
		VALUES(?, ?, ?, ?, ?, ?, ?, CASE WHEN ? IN ('ok', 'unknown') THEN 0 ELSE 1 END)
		ON CONFLICT(media_id) DO UPDATE SET
			status=excluded.status,
			http_status=excluded.http_status,
			content_type=excluded.content_type,
			error=excluded.error,
			checked_at=excluded.checked_at,
			latency_ms=excluded.latency_ms,
			consecutive_failures=CASE
				WHEN excluded.status='ok' THEN 0
				-- An inconclusive probe is not a failure of the stream.
				WHEN excluded.status='unknown' THEN stream_checks.consecutive_failures
				ELSE stream_checks.consecutive_failures + 1
			END
	`, mediaID, health.Status, httpStatus, health.ContentType, health.Error, checkedAt, latency, health.Status)
	return err
}

func (s *Store) Counts(ctx context.Context) (map[string]int64, map[string]int64, error) {
	counts := map[string]int64{}
	healthCounts := map[string]int64{}
	rows, err := s.db.QueryContext(ctx, `
		SELECT dimension, value, item_count
		FROM catalog_status_counts
		WHERE provider_id=?
	`, defaultProviderID)
	if err != nil {
		return nil, nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var dimension, key string
		var count int64
		if err := rows.Scan(&dimension, &key, &count); err != nil {
			return nil, nil, err
		}
		switch dimension {
		case "media_type":
			counts[key] = count
		case "health":
			healthCounts[key] = count
		default:
			return nil, nil, fmt.Errorf("unknown catalog status count dimension %q", dimension)
		}
	}
	if err := rows.Err(); err != nil {
		return nil, nil, err
	}
	return counts, healthCounts, nil
}

const mediaSelectColumns = `
	m.id, m.provider_id, m.remote_id, m.type, m.category_remote_id, m.name, m.stream_url,
	m.logo_url, m.backdrop_url, m.plot, m.cast_names, m.director, m.genre, m.release_date,
	m.year, m.rating, m.duration_ms, m.added_at, m.container_extension, m.epg_channel_id,
	m.channel_number, m.has_catchup, m.catchup_source, m.catchup_days, m.headers_json, m.metadata_json,
	m.source_hash, m.hidden, m.locked, CASE WHEN m.generation>=p.generation THEN 1 ELSE 0 END AS active,
	m.generation, m.created_at, m.updated_at, m.last_seen_at,
	COALESCE(sc.status, 'unknown'), sc.http_status, COALESCE(sc.content_type, ''), COALESCE(sc.error, ''),
	sc.checked_at, sc.latency_ms, COALESCE(sc.consecutive_failures, 0),
	sc.video_width, sc.video_height, sc.video_observed_at, COALESCE(sc.video_source, ''),
	sc.audio_tracks_json, sc.subtitle_tracks_json, sc.tracks_observed_at,
	COALESCE(ec.technical_info_json, '{}'), ec.fetched_at,
	` + liveOffAirSelectColumn + `,
	` + liveKindSelectColumn + `,
	` + mediaGenresSelectColumn + `,
	` + mediaWorkTitleColumn + `
`

type rowScanner interface {
	Scan(dest ...any) error
}

func scanMedia(row rowScanner) (Media, error) {
	var m Media
	var year sql.NullInt64
	var rating sql.NullFloat64
	var duration sql.NullInt64
	var added sql.NullInt64
	var channel sql.NullInt64
	var hasCatchup, hidden, locked, active int
	var rawHeaders, rawMetadata string
	var createdAt, updatedAt, lastSeenAt int64
	var healthStatus string
	var healthHTTP sql.NullInt64
	var healthContentType, healthError string
	var healthChecked sql.NullInt64
	var healthLatency sql.NullInt64
	var videoWidth, videoHeight, videoObservedAt sql.NullInt64
	var videoSource string
	var audioTracks, subtitleTracks sql.NullString
	var tracksObservedAt sql.NullInt64
	var rawTechnicalInfo string
	var technicalFetchedAt sql.NullInt64
	var offAirAt sql.NullInt64
	var liveKind, genres, workTitle, englishEdition sql.NullString
	if err := row.Scan(
		&m.ID, &m.ProviderID, &m.RemoteID, &m.Type, &m.CategoryRemoteID, &m.Name, &m.StreamURL,
		&m.LogoURL, &m.BackdropURL, &m.Plot, &m.Cast, &m.Director, &m.Genre, &m.ReleaseDate,
		&year, &rating, &duration, &added, &m.ContainerExtension, &m.EPGChannelID,
		&channel, &hasCatchup, &m.CatchupSource, &m.CatchupDays, &rawHeaders, &rawMetadata,
		&m.SourceHash, &hidden, &locked, &active, &m.Generation,
		&createdAt, &updatedAt, &lastSeenAt,
		&healthStatus, &healthHTTP, &healthContentType, &healthError, &healthChecked, &healthLatency, &m.Health.ConsecutiveFailures,
		&videoWidth, &videoHeight, &videoObservedAt, &videoSource,
		&audioTracks, &subtitleTracks, &tracksObservedAt,
		&rawTechnicalInfo, &technicalFetchedAt, &offAirAt, &liveKind, &genres, &workTitle, &englishEdition,
	); err != nil {
		return Media{}, err
	}
	if year.Valid {
		value := int(year.Int64)
		m.Year = &value
	}
	if rating.Valid {
		value := rating.Float64
		m.Rating = &value
	}
	if duration.Valid {
		value := duration.Int64
		m.DurationMS = &value
	}
	if added.Valid {
		t := time.UnixMilli(added.Int64).UTC()
		m.AddedAt = &t
	}
	if channel.Valid {
		value := int(channel.Int64)
		m.ChannelNumber = &value
	}
	m.HasCatchup = intBool(hasCatchup)
	m.Headers = parseStringMap(rawHeaders)
	m.Metadata = parseStringMap(rawMetadata)
	m.Hidden = intBool(hidden)
	m.Locked = intBool(locked)
	m.Active = intBool(active)
	m.CreatedAt = time.UnixMilli(createdAt).UTC()
	m.UpdatedAt = time.UnixMilli(updatedAt).UTC()
	m.LastSeenAt = time.UnixMilli(lastSeenAt).UTC()
	m.Health.Status = healthStatus
	if healthHTTP.Valid {
		value := int(healthHTTP.Int64)
		m.Health.HTTPStatus = &value
	}
	m.Health.ContentType = healthContentType
	m.Health.Error = healthError
	if healthChecked.Valid {
		t := time.UnixMilli(healthChecked.Int64).UTC()
		m.Health.CheckedAt = &t
	}
	if healthLatency.Valid {
		value := healthLatency.Int64
		m.Health.LatencyMS = &value
	}
	m.Health.OffAirAt = freshLiveOffAir(offAirAt, time.Now())
	m.LiveKind = liveKind.String
	m.VideoMetadata = storedVideoMetadata(videoWidth, videoHeight, videoObservedAt, videoSource,
		audioTracks, subtitleTracks, tracksObservedAt, time.Now())
	var technicalObservedAt time.Time
	if technicalFetchedAt.Valid {
		technicalObservedAt = time.UnixMilli(technicalFetchedAt.Int64).UTC()
	}
	technicalInfo, err := parseTechnicalInfoJSON(rawTechnicalInfo, technicalObservedAt)
	if err != nil {
		return Media{}, fmt.Errorf("decode cached series technical info: %w", err)
	}
	if technicalInfo != nil && technicalInfo.ExpiresAt != nil && time.Now().UTC().Before(*technicalInfo.ExpiresAt) {
		m.TechnicalInfo = technicalInfo
	}
	populateMediaDerived(&m)
	m.Presentation.DisplayTitle = resolvedDisplayTitle(workTitle.String, englishEdition.String, m.Presentation.DisplayTitle)
	m.Genres = parseStoredMediaGenres(genres.String)
	fillMediaGenreDisplay(&m)
	return m, nil
}

func parseCursor(value string) int {
	if value == "" {
		return 0
	}
	offset, err := strconv.Atoi(value)
	if err != nil || offset < 0 {
		return 0
	}
	return offset
}

func parseLimit(value string, fallback int) int {
	if value == "" {
		return fallback
	}
	limit, err := strconv.Atoi(value)
	if err != nil || limit <= 0 {
		return fallback
	}
	return limit
}

func validateHealth(value string) (string, error) {
	if value == "" {
		return "", nil
	}
	switch value {
	case "unknown", "ok", "warning", "error":
		return value, nil
	default:
		return "", fmt.Errorf("invalid health %q", value)
	}
}

func parseMediaSort(value string) (MediaSort, error) {
	value = strings.ToLower(strings.TrimSpace(value))
	if value == "" {
		return MediaSortProviderOrder, nil
	}
	mode := MediaSort(value)
	switch mode {
	case MediaSortProviderOrder, MediaSortNameAsc, MediaSortNameDesc, MediaSortNewest, MediaSortReleaseYear, MediaSortRating:
		return mode, nil
	default:
		return "", fmt.Errorf("invalid sort %q", value)
	}
}

func mediaSortOrder(mode MediaSort) (string, error) {
	switch mode {
	case MediaSortProviderOrder:
		return "m.channel_number IS NULL, m.channel_number, lower(m.name), m.id", nil
	case MediaSortNameAsc:
		return "lower(m.name), m.id", nil
	case MediaSortNameDesc:
		return "lower(m.name) DESC, m.id DESC", nil
	case MediaSortReleaseYear:
		// Some providers supply the year only in the name. Its parsed year is
		// already stored with the media's content identity.
		return "COALESCE(NULLIF(m.year, 0), (SELECT i.release_year FROM content_identity_snapshots i WHERE i.media_id=m.id), 0) DESC, lower(m.name), m.id", nil
	case MediaSortNewest:
		return "m.added_at IS NULL, m.added_at DESC, lower(m.name), m.id", nil
	case MediaSortRating:
		return "m.rating IS NULL, m.rating DESC, lower(m.name), m.id", nil
	default:
		return "", fmt.Errorf("unsupported media sort %q", mode)
	}
}
